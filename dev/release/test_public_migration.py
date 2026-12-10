"""Controlled retirement of the actual historical wide fragment, with real Caddy HTTPS."""
import copy
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import channels

from dev.deploy.proxy_config import CaddyBackend
from public_migration import LEGACY_FRAGMENT_SHA256, prepare_plan, route_paths
from public_projection import descriptor_bytes
from release_protocol import ROUTE_TOOL_SOURCES, verify_route_tools, store_route_tools
from test_channel_promotion import candidate, TestHost
from test_release_downloads import DownloadServer, Publication

ROOT=Path(__file__).resolve().parents[2]
TX="c"*32
SID="S-1-5-21-4242"
digest=lambda data:hashlib.sha256(data).hexdigest()


class CountingBackend(CaddyBackend):
    def __init__(self,server,executable=None):
        binary=executable or server.caddy
        super().__init__(binary,admin_url=f"http://127.0.0.1:{server.admin_port}/config/",
            reload_command=[binary,"reload","--adapter","caddyfile","--config",str(server.config),
                            "--address",f"127.0.0.1:{server.admin_port}"],environment=server.environment)
        self.reloads=0
    def reload(self):
        self.reloads+=1
        return super().reload()


class MigrationFixture:
    def __init__(self,root,cleanup=None):
        self.root=root
        self.server=DownloadServer(root,os.environ["REDUCTION_TEST_CADDY"],downloads=False)
        server=self.server
        if cleanup is not None:cleanup(server.stop)
        # Known legacy URLs remain exact; the production wide fragment is the only broad download reader.
        prior=server.config.read_text()
        wildcard=(" @legacyApks path_regexp legacyApks ^/Reduction/.*[.]apk$\n"
                  f' handle @legacyApks {{\n  root * {json.dumps(str(server.legacy))}\n'
                  "  uri strip_prefix /Reduction\n  file_server\n }\n")
        assert prior.count(wildcard)==1
        prior=prior.replace(wildcard,"")
        self.fragment=ROOT/"dev/release/fixtures/legacy-published-downloads.fragment"
        original=self.fragment.read_bytes()
        assert digest(original)==LEGACY_FRAGMENT_SHA256
        fragment=original.decode().replace('"{$REDUCTION_RELEASE_PUBLIC_ROOT:/var/www/Reduction.published}"',
                                            json.dumps(str(server.public)))
        block="    # BEGIN Reduction published downloads\n    # Public projection "+json.dumps(str(server.public))+"\n"
        block+="".join("    "+line+"\n" for line in fragment.splitlines())+"    # END Reduction published downloads\n"
        anchor=f"https://localhost:{server.port} {{\n"
        assert prior.count(anchor)==1
        server.config.write_text(prior.replace(anchor,anchor+block)+
            f'https://other.localhost:{server.port} {{\n bind 127.0.0.1\n tls internal\n respond "other-site-unchanged"\n}}\n')
        server.public.mkdir(mode=0o755)
        marker=dict(schema=1,legacyRoot=str(server.legacy),publicRoot=str(server.public),config=str(server.config))
        (server.public/".release-downloads-root.json").write_text(json.dumps(marker))
        for suffix in ("Reduction","Reduction/beta"):
            folder=server.public/suffix;folder.mkdir(parents=True,exist_ok=True)
            (folder/"downloads-contract.json").write_bytes(descriptor_bytes(str(server.public)))
        self.histories=[]
        self.expected={}
        for channel,version,code,projected in (("stable","0.0.2",3,True),("beta","0.0.1",2,False)):
            legacy=server.legacy/("beta" if channel=="beta" else "")
            legacy.mkdir(exist_ok=True)
            from types import SimpleNamespace
            host=SimpleNamespace(channel=channel,host="isolated-fixture",directory=str(legacy),
                manifest_url=server.base+"/Reduction/"+("beta/" if channel=="beta" else "")+"manifest.json",live=None)
            folder=candidate(root/"history",host,version=version,code=code,patch_bytes=b"historical patch")
            seal=json.loads((folder/"seal.json").read_bytes())
            del seal["publication"]
            if projected:
                seal.update(downloadProtocol="reduction-public-downloads-v1",publicRoot=str(server.public))
            (folder/"seal.json").write_text(json.dumps(seal,indent=2)+"\n")
            approval=dict(review=copy.deepcopy(seal),sid=SID,transaction=("a" if channel=="stable" else "b")*32)
            (folder/"approved.json").write_text(json.dumps(approval,indent=2)+"\n")
            verified={k:seal[k] for k in ("version","code","channel","url","manifest","candidate")}
            (folder/"verified.json").write_text(json.dumps(verified,indent=2)+"\n")
            destination=server.public/"Reduction"/("beta" if channel=="beta" else "") if projected else legacy
            for file in folder.iterdir():
                if file.name in ("seal.json","approved.json","verified.json","manifest.json",
                                  channels.DEEPSEEK_CONCURRENCY_RECEIPT):continue
                shutil.copyfile(file,destination/file.name)
                self.expected["/Reduction/"+("beta/" if channel=="beta" else "")+file.name]=file.read_bytes()
            shutil.copyfile(folder/"manifest.json",legacy/"manifest.json")
            self.histories.append(folder)
        self.old_json={str(path):path.read_bytes() for folder in self.histories for path in folder.glob("*.json")}
        self.before=server.config.read_bytes()
        self.snapshot=root/"Caddyfile.snapshot";self.snapshot.write_bytes(self.before)
        server.start()
        self.publication=Publication(server,root,"beta","9.0.1",100,register_routes=False)
        self.seal=copy.deepcopy(self.publication.seal)
        bundle=root/"frozen-route-tools";bundle.mkdir(mode=0o700)
        for name,relative in ROUTE_TOOL_SOURCES.items():
            file=bundle/name;file.write_bytes((ROOT/relative).read_bytes());file.chmod(0o600)
        self.seal["routeUpdate"]=dict(schema=1,helper=str(bundle/"publish-routes.py"),
            configSha256=digest(self.before),tools={name:digest((bundle/name).read_bytes()) for name in ROUTE_TOOL_SOURCES})
        self.request=root/"migration-request.json"
        self.request.write_text(json.dumps(dict(schema=1,config=str(self.snapshot),fragment=str(self.fragment),
                                               historical=list(map(str,self.histories)))))
        self.seal["migration"]=prepare_plan(self.request,self.seal)
        self.approval=dict(review=copy.deepcopy(self.seal),sid=SID,transaction=TX)
        self.evidence=root/"migration-execution"
        spec=importlib.util.spec_from_file_location("frozen_migration_program",bundle/"publish-routes.py")
        self.helper=importlib.util.module_from_spec(spec);spec.loader.exec_module(self.helper)
        self.helper.CONFIG,self.helper.LOCK=server.config,root/"proxy.lock"
        self.backend=CountingBackend(server)

    def observe_old_urls(self,test):
        for path,data in self.expected.items():
            for method in ("GET","HEAD"):
                status,headers,body=self.server.request(path,method)
                test.assertEqual(status,200,path)
                test.assertEqual(int(headers["Content-Length"]),len(data),path)
                test.assertEqual(body,data if method=="GET" else b"",path)
            status,headers,body=self.server.request(path,headers={"Range":"bytes=1-3"})
            test.assertEqual((status,body,headers["Content-Range"]),(206,data[1:4],f"bytes 1-3/{len(data)}"),path)
        test.assertEqual(self.server.request("/Reduction/account/fixture")[2],b"account-unchanged")
        test.assertEqual(self.server.request("/",headers={"Host":"other.localhost"})[2],b"other-site-unchanged")

    def original_bytes_unchanged(self,test):
        for name,data in self.old_json.items():test.assertEqual(Path(name).read_bytes(),data,name)

    def preview(self):
        return self.helper.preflight_routes(self.seal,None,None,self.evidence,backend=self.backend,preview=True)

    def apply(self,approval=None,transaction=TX):
        return self.helper.preflight_routes(self.seal,self.approval if approval is None else approval,
            transaction,self.evidence,backend=self.backend,initialize=True)

    def close(self):
        self.server.stop()


class PublicMigrationTest(unittest.TestCase):
    traces=[]

    def setUp(self):
        self.enterContext(patch.dict(os.environ, {"REDUCTION_UPDATE_PUBLISH": ""}))
        self.temp=tempfile.TemporaryDirectory(prefix="controlled-migration-",dir="/tmp")
        self.addCleanup(self.temp.cleanup)
        self.fixture=MigrationFixture(Path(self.temp.name),self.addCleanup)
        self.addCleanup(self.fixture.close)

    def record(self,name,events):
        self.traces.append(dict(name=name,transitions=[dict(event=e,state=s) for e,s in events]))

    def test_plan_retirement_rollback_and_original_transaction_retry(self):
        f=self.fixture
        f.observe_old_urls(self)
        for parent in (f.server.legacy/"beta",f.server.public/"Reduction/beta"):
            private=parent/".release-private/private.apk";private.parent.mkdir();private.write_bytes(b"private original")
        other_private=f.server.public/"Reduction/private.json";other_private.write_bytes(b"unsealed")
        plan=f.seal["migration"]
        self.assertEqual(plan["config"]["sha256"],digest(f.before))
        self.assertEqual(plan["fragment"]["sha256"],LEGACY_FRAGMENT_SHA256)
        self.assertEqual(len(plan["history"]),2)
        preview=f.preview()
        self.assertEqual(preview["status"],"validated-only")
        self.assertEqual(preview["paths"],route_paths(f.seal))
        self.assertEqual(f.server.config.read_bytes(),f.before)
        self.assertFalse((f.server.public/"Reduction/beta/Reduction-v0.0.1.apk").exists(),
                         "Unapproved preview materialized historical assets")
        failing=f.root/"caddy-fail-first-reload";marker=f.root/"failed-reload"
        failing.write_text(f"#!{sys.executable}\nimport os,pathlib,sys\nmarker=pathlib.Path({str(marker)!r})\n"+
            "if sys.argv[1]=='reload' and not marker.exists():\n marker.write_text('failed')\n sys.exit(19)\n"+
            f"os.execv({f.server.caddy!r},[{f.server.caddy!r},*sys.argv[1:]])\n")
        failing.chmod(0o700);f.backend=CountingBackend(f.server,str(failing))
        with self.assertRaises(RuntimeError) as failure:f.apply()
        self.assertEqual(failure.exception.outcome,"rolled-back")
        self.assertEqual(f.server.config.read_bytes(),f.before)
        f.observe_old_urls(self);f.original_bytes_unchanged(self)
        self.assertTrue(list(f.evidence.glob("failure-rolled-back-*.json")))
        self.assertEqual(f.apply()["status"],"applied")
        after=f.server.config.read_bytes();mtime=f.server.config.stat().st_mtime_ns
        self.assertNotIn(b"reductionPublishedDownloads",after)
        self.assertNotIn(b"path_regexp",after)
        f.observe_old_urls(self)
        for path in ("/Reduction/beta/.release-private/private.apk",
                     "/Reduction/beta/%2erelease-private/private.apk","/Reduction/private.json"):
            self.assertEqual(f.server.request(path)[0],404,path)
        unsealed=f.server.public/"Reduction/beta/Reduction-v99.99.99.apk";unsealed.write_bytes(b"unapproved future object")
        for method in ("GET","HEAD"):
            self.assertEqual(f.server.request("/Reduction/beta/"+unsealed.name,method)[0],404)
        unsealed.unlink()  # Unknown files remain a preflight conflict, even after migration.
        reloads=f.backend.reloads
        replay=f.apply()
        self.assertEqual(replay["status"],"already-configured");self.assertTrue(replay["readOnly"])
        self.assertEqual((f.backend.reloads,f.server.config.read_bytes(),f.server.config.stat().st_mtime_ns),
                         (reloads,after,mtime))
        with self.assertRaises(ValueError):f.apply(transaction="d"*32)
        self.assertEqual(f.server.config.read_bytes(),after)
        f.original_bytes_unchanged(self)
        self.record("wide-to-exact-and-retry",[("MIG01","Bound"),("MIG03","Validated"),("MIG06","Validated"),
                    ("MIG05","Exact"),("MIG07","Exact")])

    def test_missing_original_approval_and_incomplete_history_are_rejected(self):
        f=self.fixture
        approval=f.histories[0]/"approved.json";raw=approval.read_bytes();approval.unlink()
        with self.assertRaisesRegex(ValueError,"Missing or linked"):prepare_plan(f.request,f.seal)
        approval.write_bytes(raw)
        request=json.loads(f.request.read_bytes());request["historical"]=request["historical"][1:]
        f.request.write_text(json.dumps(request))
        incomplete=dict(f.seal);incomplete["migration"]=prepare_plan(f.request,incomplete)
        original=f.seal;f.seal=incomplete
        with self.assertRaisesRegex(ValueError,"Missing trusted historical evidence"):f.preview()
        f.seal=original
        self.assertEqual(f.server.config.read_bytes(),f.before);f.original_bytes_unchanged(self)
        self.record("missing-original-approval",[("MIG02","Rejected")])
        self.record("incomplete-historical-inventory",[("MIG01","Bound"),("MIG04","Conflict")])

    def test_unknown_visible_file_and_file_drift_preserve_original_configuration(self):
        f=self.fixture
        unknown=f.server.public/"Reduction/Reduction-v88.88.88.apk";unknown.write_bytes(b"unproved")
        self.assertEqual(f.server.request("/Reduction/"+unknown.name)[0],200,
                         "Fixture must reproduce exposure through the old wide rule")
        with self.assertRaisesRegex(ValueError,"Missing trusted historical evidence"):f.preview()
        self.assertEqual(unknown.read_bytes(),b"unproved");unknown.unlink()
        target=f.server.public/"Reduction/Reduction-v0.0.2.apk";original=target.read_bytes()
        target.write_bytes(b"x"*len(original))
        with self.assertRaisesRegex(ValueError,"drifted"):f.preview()
        self.assertEqual(target.read_bytes(),b"x"*len(original))
        self.assertEqual(f.server.config.read_bytes(),f.before)
        target.write_bytes(original)
        real_validate=f.backend.validate
        def drift_during_validation(path):
            real_validate(path);target.write_bytes(original+b"external")
        f.backend.validate=drift_during_validation
        with self.assertRaisesRegex(ValueError,"drifted"):f.apply()
        self.assertEqual(f.server.config.read_bytes(),f.before);self.assertEqual(f.backend.reloads,0)
        self.assertEqual(target.read_bytes(),original+b"external");f.original_bytes_unchanged(self)
        self.record("unknown-or-drifted-file",[("MIG01","Bound"),("MIG04","Conflict")])

    def test_old_configuration_drift_and_missing_current_approval_are_rejected(self):
        f=self.fixture
        changed=f.before+b"\n# another operator\n";f.server.config.write_bytes(changed)
        with self.assertRaises(RuntimeError):f.preview()
        self.assertEqual(f.server.config.read_bytes(),changed);self.assertEqual(f.backend.reloads,0)
        f.server.config.write_bytes(f.before)
        with self.assertRaisesRegex(ValueError,"desktop approval"):f.apply(approval={})
        self.assertEqual(f.server.config.read_bytes(),f.before)
        f.original_bytes_unchanged(self)
        self.record("configuration-conflict",[("MIG01","Bound"),("MIG08","Conflict")])
        self.record("unapproved-migration",[("MIG01","Bound"),("MIG09","Rejected")])

    def test_prepare_seals_reviewable_migration_without_touching_old_inputs(self):
        f=self.fixture
        state=f.root/"preparation-state";candidate_id="f"*64;source="7"*64
        internal=state/"internal"/candidate_id;internal.mkdir(parents=True)
        (internal/"candidate.json").write_text(json.dumps(dict(candidate=candidate_id,
            sourceTarSha256="a"*64,sourceVersion=source,versionCode=10)))
        def unpack(archive,frozen,expected):
            for name,relative in ROUTE_TOOL_SOURCES.items():
                target=frozen/relative;target.parent.mkdir(parents=True,exist_ok=True)
                target.write_bytes((ROOT/relative).read_bytes())
            for name in ("dev/release/android_publish.py","dev/release/run-windows-candidate.ps1",
                         "platform/windows/build.gradle.kts"):
                target=frozen/name;target.parent.mkdir(parents=True,exist_ok=True);target.write_bytes(b"frozen fixture")
        def android(command,**kwargs):
            output=Path(command[command.index("--output")+1]);output.mkdir()
            version=command[command.index("--version")+1];code=int(command[command.index("--code")+1])
            apk=output/f"Reduction-v{version}.apk";apk.write_bytes(b"signed migration candidate")
            manifest=dict(versionName=version,versionCode=code,apk=apk.name,sha256=digest(apk.read_bytes()),
                          channel="beta",manifestUrl=f.publication.transport.manifest_url,sourceVersion=source)
            raw=json.dumps(manifest).encode();(output/"manifest.json").write_bytes(raw)
            concurrency = output/channels.DEEPSEEK_CONCURRENCY_RECEIPT
            concurrency.write_text(json.dumps(dict(status="passed", childOverlapNs=250_000_000)))
            (output/"android-receipt.json").write_text(json.dumps(dict(
                channel="beta",manifestUrl=manifest["manifestUrl"],sourceVersion=source,
                apkSha256=manifest["sha256"],manifestSha256=digest(raw),
                superAgentDeepSeekConcurrencySha256=digest(concurrency.read_bytes()),
                baselineManifestSha256=digest(f.publication.baseline))))
        def windows(frozen,distribution,output,version,channel,source_version,keep=None):
            self.assertEqual(distribution,frozen/"platform/windows/build/install/reduction")
            target=output/f"Reduction-Windows-x64-v{version}.zip";target.write_bytes(b"signed windows candidate")
            return target
        environment={"REDUCTION_UPDATE_ROUTE_HELPER":f.seal["routeUpdate"]["helper"],
                     "REDUCTION_SANDBOX_PYTHON":sys.executable,
                     "REDUCTION_UPDATE_ROUTE_CONFIG_SHA256":digest(f.before)}
        with patch.dict(os.environ,environment),patch.object(channels,"STATE",state), \
                patch.object(channels,"baseline",return_value=(f.publication.baseline,json.loads(f.publication.baseline))), \
                patch.object(channels,"unpack_source",unpack),patch("internal_build.materialize_inputs"), \
                patch.object(channels,"prepare_baseline_apk",lambda *_:None), \
                patch.object(channels.subprocess,"run",android),patch("windows_candidate.build_windows",windows):
            output=channels.prepare_candidate(f.publication.transport,"9.0.2",candidate_id,
                                              migration_request=f.request)
        sealed=json.loads((output/"seal.json").read_bytes())
        self.assertIn("migration",sealed)
        self.assertEqual(sealed["migration"]["config"]["sha256"],digest(f.before))
        self.assertEqual({row["seal"]["sha256"] for row in sealed["migration"]["history"]},
                         {digest((folder/"seal.json").read_bytes()) for folder in f.histories})
        self.assertEqual(sealed["migration"]["retained"],f.seal["migration"]["retained"])
        self.assertTrue(set(f.expected).issubset(route_paths(sealed)))
        self.assertFalse((output/"approved.json").exists())
        self.assertEqual(f.server.config.read_bytes(),f.before)
        f.original_bytes_unchanged(self)

    def test_current_promotion_reconciles_lost_migration_ack_with_one_approval(self):
        f=self.fixture
        publication=f.publication
        (publication.folder/"seal.json").write_text(json.dumps(f.seal))
        (publication.folder/"approved.json").write_text(json.dumps(f.approval))
        store_route_tools(ROOT,publication.folder,f.seal["routeUpdate"])
        helper=Path(f.seal["routeUpdate"]["helper"]);bundle=helper.parent
        launcher=f.root/"isolated-route-endpoints.py"
        launcher.write_text(
            "import importlib.util,sys\n"+f"sys.path.insert(0,{str(bundle)!r})\n"+
            f"spec=importlib.util.spec_from_file_location('frozen_route',{str(helper)!r})\n"+
            "module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)\nfrom pathlib import Path\n"+
            f"module.CONFIG=Path({str(f.server.config)!r});module.LOCK=Path({str(f.root/'proxy.lock')!r})\n"+
            "import proxy_config\noriginal=proxy_config.ConfigTransaction\n"+
            "def transaction(config,lock,backend=None):\n"+
            f" backend=backend or proxy_config.CaddyBackend({f.server.caddy!r},"+
            f"admin_url={'http://127.0.0.1:'+str(f.server.admin_port)+'/config/'!r},"+
            f"reload_command={[f.server.caddy,'reload','--adapter','caddyfile','--config',str(f.server.config),'--address','127.0.0.1:'+str(f.server.admin_port)]!r})\n"+
            " return original(config,lock,backend)\nproxy_config.ConfigTransaction=transaction\nmodule.main()\n")
        publication.route_helper=str(helper);publication.route_launcher=launcher
        actual_remote=publication.remote;initializations=[];confirmations=[]
        def remote(command,capture=False,input_data=None):
            result=actual_remote(command,capture=capture,input_data=input_data)
            if "--initialize" in command:
                record=json.loads(result)
                self.assertEqual(record["transaction"],TX)
                self.assertEqual(record["paths"],route_paths(f.seal))
                initializations.append(record)
                if len(initializations)==1:
                    raise subprocess.CalledProcessError(255,["isolated-ssh"])
            return result
        publication.transport.remote=remote
        publication.transport.upload_attempts=2
        def confirm(review,folder):
            self.assertEqual(review,f.seal)
            self.assertEqual(f.server.config.read_bytes(),f.before)
            confirmations.append(review)
            return SID
        environment={"REDUCTION_UPDATE_ROUTE_HELPER":str(helper),"REDUCTION_SANDBOX_PYTHON":sys.executable,
                     "REDUCTION_UPDATE_ROUTE_CONFIG_SHA256":digest(f.before)}
        with patch.dict(os.environ,environment),patch("android_transport.time.sleep"):
            result=channels.publish_sealed(publication.transport,publication.folder,confirm=confirm)
        self.assertEqual(len(confirmations),1)
        self.assertEqual([row["status"] for row in initializations],["applied","already-configured"])
        self.assertTrue(initializations[-1]["readOnly"])
        self.assertEqual(result["manifest"],digest(publication.raw))
        self.assertEqual((publication.legacy/"manifest.json").read_bytes(),publication.raw)
        self.assertEqual(json.loads((publication.folder/"approved.json").read_bytes())["transaction"],TX)
        for name in publication.names:
            self.assertEqual((publication.folder/"readback"/name).read_bytes(),(publication.folder/name).read_bytes())
        approvals=set(f.root.rglob("approved.json"))
        self.assertEqual(approvals,{publication.folder/"approved.json",*(folder/"approved.json" for folder in f.histories)})
        f.observe_old_urls(self);f.original_bytes_unchanged(self)

    def test_historical_five_program_bundle_is_read_only_and_byte_preserved(self):
        f=self.fixture
        legacy=set(ROUTE_TOOL_SOURCES)-{"public_migration.py"}
        folder=f.root/"historical-program-bundle";folder.mkdir()
        old_source=ROOT/"dev/release/fixtures/five-program-original"
        tools={}
        for name in legacy:
            relative=ROUTE_TOOL_SOURCES[name]
            data=(old_source/(name+".txt")).read_bytes()
            target=folder/"route-tools"/name;target.parent.mkdir(exist_ok=True)
            target.write_bytes(data);tools[name]=digest(data)
        seal=dict(routeUpdate={"tools":tools})
        before={name:(folder/"route-tools"/name).read_bytes() for name in tools}
        verify_route_tools(folder,seal)
        self.assertEqual(before,{name:(folder/"route-tools"/name).read_bytes() for name in tools})
        # Readback can validate the recorded program set; active use must reject it before execution.
        from release_protocol import validated_route_update
        full=copy.deepcopy(f.seal);full["routeUpdate"]["tools"]=tools
        with patch.dict(os.environ,{"REDUCTION_UPDATE_ROUTE_HELPER":full["routeUpdate"]["helper"],
                                   "REDUCTION_UPDATE_ROUTE_CONFIG_SHA256":full["routeUpdate"]["configSha256"]}):
            with self.assertRaisesRegex(ValueError,"Missing or changed"):
                validated_route_update(f.publication.transport,full)
        host=TestHost("beta");published=candidate(f.root/"old-channel",host)
        historical=json.loads((published/"seal.json").read_bytes())
        historical["routeUpdate"]=dict(full["routeUpdate"],tools=tools)
        (published/"seal.json").write_text(json.dumps(historical))
        shutil.copytree(folder/"route-tools",published/"route-tools")
        raw=(published/"manifest.json").read_bytes()
        host.live=raw
        for row in historical["publication"]["artifacts"]:
            if row["kind"] != "manifest":
                host.files[row["name"]]=(published/row["name"]).read_bytes()
        def no_new_approval(*_):
            self.fail("A historical frozen program requested a new approval")
        with self.assertRaisesRegex(ValueError,"original approval"):
            channels.publish_sealed(host,published,confirm=no_new_approval)
        original=json.dumps(dict(review=historical,sid=SID,transaction=TX)).encode()
        (published/"approved.json").write_bytes(original)
        seal_bytes=(published/"seal.json").read_bytes()
        channels.publish_sealed(host,published,confirm=no_new_approval)
        self.assertEqual((published/"approved.json").read_bytes(),original)
        self.assertEqual((published/"seal.json").read_bytes(),seal_bytes)
        host.live=raw+b" "
        with self.assertRaisesRegex(ValueError,"read-only"):
            channels.publish_sealed(host,published,confirm=no_new_approval)

    def test_z_documented_migration_edges(self):
        path=Path(os.environ.get("REDUCTION_MIGRATION_TEST_EVIDENCE",self.fixture.root/"migration-observations.json"))
        path.parent.mkdir(parents=True,exist_ok=True);path.write_text(json.dumps(self.traces,indent=2)+"\n")
        subprocess.run(["node",str(ROOT/"dev/checks/dev/release/migration.mjs"),str(path)],check=True)


if __name__=="__main__":
    unittest.main()
