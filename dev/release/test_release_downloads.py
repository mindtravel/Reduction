"""Exercise the production Caddy download fragment and publication transaction in isolation."""
from concurrent.futures import ThreadPoolExecutor
import copy
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import secrets
import shlex
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time
from types import SimpleNamespace
import unittest
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.request import HTTPSHandler, ProxyHandler, Request, build_opener

import channels
from android_transport import DownloadRouteUnavailable, Transport
from test_channel_promotion import candidate
from release_protocol import publication_manifest, ROUTE_TOOL_SOURCES, store_route_tools
from public_projection import add_descriptor
from dev.deploy.proxy_config import CaddyBackend, ProxyTransactionError

ROOT = Path(__file__).resolve().parents[2]
ROUTE_POLICY = ROOT / "dev/release/public_routes.py"
DOC = "docs/dev/release-downloads.md"

def digest(data):
    return hashlib.sha256(data).hexdigest()


def caddy_binary():
    """The real Caddy these live checks adapt; without it they are a recorded not-run."""
    configured = os.environ.get("REDUCTION_TEST_CADDY") or shutil.which("caddy")
    if not configured or not Path(configured).is_file():
        raise unittest.SkipTest(
            "not-run: caddy not configured (set REDUCTION_TEST_CADDY to the Caddy binary)")
    return configured


class DownloadServer:
    def __init__(self, root, caddy, downloads=True):
        self.root = root
        self.root.chmod(0o755)
        self.legacy = root / "legacy files"
        self.legacy.mkdir()
        self.public = Path(str(self.legacy) + ".published")
        self.caddy = caddy
        self.process = None
        self.log = None
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            self.port = listener.getsockname()[1]
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            self.admin_port = listener.getsockname()[1]
        self.base = f"https://localhost:{self.port}"
        self.ca = root / "data/caddy/pki/authorities/local/root.crt"
        self.config = root / "Caddyfile"
        # The legacy control exposes only an already-published pointer and APK.
        # It never adds routes for the randomized candidate being tested.
        self.downloads = downloads
        imported = ""
        imported += (
            " @legacyDownloads path /Reduction/manifest.json /Reduction/Reduction-v0.0.1.apk /Reduction/beta/manifest.json /Reduction/beta/Reduction-v0.0.1.apk /Reduction/beta/Reduction-Windows-x64-v0.0.1.zip /Reduction/beta/release-0.0.1.json /Reduction/beta/patch-1-2.bin\n"
            f' handle @legacyDownloads {{\n  root * {json.dumps(str(self.legacy))}\n'
            "  uri strip_prefix /Reduction\n  file_server\n }\n")
        imported += (
            " @legacyApks path_regexp legacyApks ^/Reduction/.*[.]apk$\n"
            f' handle @legacyApks {{\n  root * {json.dumps(str(self.legacy))}\n'
            "  uri strip_prefix /Reduction\n  file_server\n }\n")
        self.config.write_text(
            f"{{\n admin 127.0.0.1:{self.admin_port}\n auto_https disable_redirects\n skip_install_trust\n}}\n"
            f"https://localhost:{self.port} {{\n bind 127.0.0.1\n tls internal\n"
            + imported +
            ' handle /Reduction/account/fixture {\n  respond "account-unchanged"\n }\n'
            ' handle {\n  respond "missing" 404\n }\n}\n'
        )

    def register(self, original, *, validate_only=False, caddy=None, expected=None, public_root=None):
        seal = copy.deepcopy(original)
        if public_root is not None and str(public_root) != seal["publicRoot"]:
            raise ValueError("Sealed public projection changed")
        bundle = self.root / "frozen-route-tools"
        bundle.mkdir(exist_ok=True)
        for name, relative in ROUTE_TOOL_SOURCES.items():
            destination = bundle / name
            content = (ROOT / relative).read_bytes()
            if destination.exists():
                assert destination.read_bytes() == content
            else:
                destination.write_bytes(content)
                destination.chmod(0o600)
        helper = bundle / "publish-routes.py"
        seal["routeUpdate"] = dict(schema=1, helper=str(helper),
            configSha256=expected or digest(self.config.read_bytes()),
            tools={name:digest((bundle/name).read_bytes()) for name in ROUTE_TOOL_SOURCES})
        tx=digest(json.dumps(seal["publication"], sort_keys=True).encode())[:32]
        approval=dict(review=copy.deepcopy(seal), sid="S-1-5-21-4242", transaction=tx)
        spec=importlib.util.spec_from_file_location("isolated_release_routes",helper)
        module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)
        module.CONFIG, module.LOCK = self.config, self.root/"proxy.lock"
        actual=caddy or self.caddy
        backend=CaddyBackend(actual,admin_url=f"http://127.0.0.1:{self.admin_port}/config/",
            reload_command=[actual,"reload","--adapter","caddyfile","--config",str(self.config),
                            "--address",f"127.0.0.1:{self.admin_port}"],environment=self.environment)
        evidence=self.root/"route-evidence"/tx
        evidence.parent.mkdir(mode=0o700,exist_ok=True)
        return module.preflight_routes(seal,approval,tx,evidence,backend=backend,initialize=not validate_only)

    def start(self):
        if not ROUTE_POLICY.is_file():
            raise AssertionError(f"PUB01 production exact-route policy is missing: {ROUTE_POLICY}")
        self.environment = {**os.environ, "XDG_DATA_HOME": str(self.root / "data"),
               "XDG_CONFIG_HOME": str(self.root / "config"),
               "REDUCTION_RELEASE_PUBLIC_ROOT": str(self.public)}
        self.log = (self.root / "caddy.log").open("ab")
        self.process = subprocess.Popen(
            [self.caddy, "run", "--adapter", "caddyfile", "--config", str(self.config)],
            env=self.environment, stdout=self.log, stderr=subprocess.STDOUT)
        try:
            deadline = time.monotonic() + 12
            while time.monotonic() < deadline:
                if self.process.poll() is not None:
                    raise RuntimeError((self.root / "caddy.log").read_text())
                if self.ca.is_file():
                    try:
                        if self.request("/Reduction/account/fixture")[0] == 200:
                            return
                    except (OSError, ssl.SSLError):
                        pass
                time.sleep(.05)
            raise TimeoutError("Isolated Caddy did not become reachable")
        except BaseException:
            self.stop()
            raise

    def stop(self):
        if self.process is not None:
            if self.process.poll() is None:
                self.process.terminate()
                try:
                    self.process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    self.process.kill()
                    self.process.wait(timeout=5)
            self.process = None
        if self.log is not None:
            self.log.close()
            self.log = None

    def request(self, path, method="GET", headers=None, data=None):
        context = ssl.create_default_context(cafile=str(self.ca))
        opener = build_opener(ProxyHandler({}), HTTPSHandler(context=context))
        try:
            response = opener.open(Request(self.base + path, method=method,
                                           headers=headers or {}, data=data), timeout=5)
        except HTTPError as error:
            response = error
        with response:
            return response.status, dict(response.headers), response.read()

    def seed(self, channel):
        folder = self.legacy / ("beta" if channel == "beta" else "")
        folder.mkdir(exist_ok=True)
        name = "Reduction-v0.0.1.apk"
        data = b"previous public version"
        (folder / name).write_bytes(data)
        (folder / "manifest.json").write_text(json.dumps(
            dict(versionName="0.0.1", versionCode=1, apk=name, sha256=digest(data))))
        return folder


class Publication:
    def __init__(self, server, root, channel, version, code, windows_bytes=b"windows", *, register_routes=True, web=True):
        self.server = server
        self.root = root
        self.public = server.public / "Reduction" / ("beta" if channel == "beta" else "")
        self.legacy = server.legacy / ("beta" if channel == "beta" else "")
        if not (self.legacy / "manifest.json").exists():
            server.seed(channel)
        self.baseline = (self.legacy / "manifest.json").read_bytes()
        self.transport = Transport.__new__(Transport)
        t = self.transport
        t.channel, t.host = channel, "isolated-fixture"
        t.base_directory, t.directory = str(server.legacy), str(self.legacy)
        t.manifest_url = server.base + "/Reduction/" + ("beta/" if channel == "beta" else "") + "manifest.json"
        t.windows, t.options, t.upload_attempts = False, [], 1
        t.curl = ["curl", "--proto", "=https", "--proto-redir", "=https", "--fail",
                  "--silent", "--show-error", "--noproxy", "*", "--cacert", str(server.ca),
                  "--connect-timeout", "1", "--retry", "0"]
        t.public_curl = t.curl
        host = SimpleNamespace(channel=channel, host=t.host, directory=t.directory,
                               manifest_url=t.manifest_url, live=self.baseline)
        self.folder = candidate(root / "candidates", host, version=version, code=code,
                                patch_bytes=b"synthetic patch payload", windows_bytes=windows_bytes,
                                assets_bytes=b"synthetic web resources" if web else None)
        self.raw = (self.folder / "manifest.json").read_bytes()
        seal = json.loads((self.folder / "seal.json").read_text())
        seal["downloadProtocol"] = "reduction-public-downloads-v1"
        seal["publicRoot"] = str(server.public)
        add_descriptor(self.folder, seal)
        seal["publication"] = publication_manifest(t, self.folder, self.raw, json.loads(self.raw), seal)
        (self.folder / "seal.json").write_text(json.dumps(seal))
        self.seal=seal
        if server.downloads and register_routes:
            server.register(seal)
        self.manifest = json.loads(self.raw)
        self.metadata_name = f"release-{version}.json"
        self.windows_name = f"Reduction-Windows-x64-v{version}.zip"
        self.names = [self.manifest["apk"], self.manifest["patch"]["apk"],
                      self.windows_name, self.metadata_name, "downloads-contract.json"]
        if web:
            self.names.append(self.manifest["assetsZip"])
        self.records = []
        self.state = "Sealed"
        self.verified_names = set()
        self.corrupt_windows = False
        self.stop_after_switch = False
        self.barrier = None
        self.remote_calls = 0
        self.fault = root / ("sftp-fault-" + version)
        self.transfer_log = root / ("transfers-" + version + ".jsonl")
        sftp = root / ("sftp-" + version)
        sftp.write_text(f"#!{sys.executable}\n" + (
            "import json,pathlib,shlex,sys\n"
            f"fault=pathlib.Path({str(self.fault)!r})\n"
            f"log=pathlib.Path({str(self.transfer_log)!r})\n"
            "method,incoming,outgoing=shlex.split(sys.stdin.read())\n"
            "source,target=pathlib.Path(incoming),pathlib.Path(outgoing)\n"
            "offset=target.stat().st_size if method=='reput' else 0\n"
            "with log.open('a') as out: out.write(json.dumps([method,source.name,offset])+'\\n')\n"
            "data=source.read_bytes()[offset:]\n"
            "with target.open('ab' if offset else 'wb') as out: out.write(data[:3] if fault.exists() else data)\n"
            "sys.exit(255 if fault.exists() else 0)\n"))
        sftp.chmod(0o700)
        t.sftp = str(sftp)
        t.remote = self.remote
        self.download = t.download
        self.android_get = t.verify_android_download_before_switch
        t.download = self.public_download
        t.verify_android_download_before_switch = self.public_android_get

    def observe(self, event, state):
        self.records.append({"event": event, "state": state})
        self.state = state

    def remote(self, command, capture=False, input_data=None):
        self.remote_calls += 1
        if hasattr(self, "route_launcher"):
            command=command.replace(" -I -B "+shlex.quote(self.route_helper),
                " -I -B "+shlex.quote(str(self.route_launcher)))
        result = subprocess.run(["/bin/sh", "-c", command], check=True, capture_output=True,
                                input=input_data,env=self.server.environment)
        pointer = self.legacy / "manifest.json"
        if self.state == "Sealed" and all((self.public / name).is_file() and
                digest((self.public / name).read_bytes()) == digest((self.folder / name).read_bytes())
                for name in self.names):
            assert pointer.read_bytes() == self.baseline
            self.observe("PUB01", "FilesReady")
        if self.state == "PublicVerified" and pointer.read_bytes() == self.raw:
            self.observe("PUB05", "Published")
            if self.stop_after_switch:
                self.stop_after_switch = False
                self.server.stop()
        return result.stdout

    def observe_public(self, name):
        if self.state not in ("FilesReady", "PublicVerified"):
            return
        self.verified_names.add(name)
        if self.state == "FilesReady" and set(self.names) == self.verified_names:
            self.observe("PUB03", "PublicVerified")
            if self.barrier:
                self.barrier.wait(timeout=10)

    def public_download(self, name, digest, destination, *, expected_size=None, context=None):
        if self.corrupt_windows and name == self.windows_name:
            data = (self.public / name).read_bytes()
            (self.public / name).write_bytes(bytes([data[0] ^ 255]) + data[1:])
            self.corrupt_windows = False
        result = self.download(name, digest, destination, expected_size=expected_size, context=context)
        self.observe_public(name)
        return result

    def public_android_get(self, stage, name, digest):
        result = self.android_get(stage, name, digest)
        self.observe_public(name)
        return result

    def publish(self):
        before_transfers = self.transfer_log.read_bytes() if self.transfer_log.exists() else b""
        try:
            result = channels.publish_sealed(self.transport, self.folder, confirm=lambda *_: "S-1-5-21-4242")
            assert json.loads((self.folder / "verified.json").read_text()) == result
            assert (self.legacy / "manifest.json").read_bytes() == self.raw
            for name in self.names:
                assert digest((self.folder / "readback" / name).read_bytes()) == digest((self.folder / name).read_bytes())
            self.observe("PUB07", "Complete")
            return result
        except Exception as error:
            if isinstance(error, DownloadRouteUnavailable):
                self.observe("PUB10", "Sealed")
            elif self.state == "PublicVerified":
                assert (self.legacy / "manifest.json").read_bytes() not in (self.baseline, self.raw)
                self.observe("PUB06", "Conflict")
            elif self.state == "Published":
                self.observe("PUB08", "Published")
            elif self.state == "FilesReady":
                assert (self.legacy / "manifest.json").read_bytes() == self.baseline
                self.observe("PUB04", "FilesReady")
            else:
                now = self.transfer_log.read_bytes() if self.transfer_log.exists() else b""
                if now != before_transfers:
                    self.observe("PUB02", "Sealed")
                else:
                    self.observe("PUB09", "Rejected")
            raise

    def evidence(self, scenario):
        return {"scenario": scenario, "version": self.manifest["versionName"], "records": self.records}


class ReleaseDownloadsTest(unittest.TestCase):
    def setUp(self):
        self.enterContext(patch.dict(os.environ, {"REDUCTION_UPDATE_PUBLISH": ""}))

    def test_production_routes_and_documented_publication_edges(self):
        caddy = caddy_binary()
        traces = []
        scenarios = [self.install_routes, self.random_versions, self.upload_resume, self.corrupt_windows,
                     self.readback_resume, self.competing_publishers, self.changed_seal, self.missing_route, self.legacy_collision,
                     self.legacy_readback]
        for scenario in scenarios:
            with self.subTest(scenario=scenario.__name__), tempfile.TemporaryDirectory(prefix="release-http-", dir="/tmp") as temp:
                root = Path(temp)
                server = DownloadServer(root, caddy, downloads=scenario.__name__ != "install_routes")
                try:
                    server.start()
                    traces.extend(scenario(server, root))
                finally:
                    server.stop()
        with tempfile.TemporaryDirectory(prefix="release-traces-") as temp:
            report = Path(os.environ.get("REDUCTION_RELEASE_TEST_EVIDENCE") or Path(temp) / "observed.json")
            report.parent.mkdir(parents=True, exist_ok=True)
            report.write_text(json.dumps(traces, indent=2) + "\n")
            subprocess.run(["node", str(ROOT / "dev/checks/dev/release/publication.mjs"), str(report)], check=True)

    def test_approved_plan_bootstraps_projection_without_an_extra_authorization(self):
        caddy=caddy_binary()
        with tempfile.TemporaryDirectory(prefix="approved-projection-",dir="/tmp") as temp, patch.dict(os.environ):
            root=Path(temp);server=DownloadServer(root,caddy,downloads=False)
            server.public=root/"chosen projection root"
            os.environ["REDUCTION_UPDATE_PUBLIC_DIR"]=str(server.public)
            try:
                server.start()
                server.environment.pop("REDUCTION_UPDATE_PUBLIC_DIR",None)
                publication=Publication(server,root,"beta","9.3.400",400,register_routes=False)
                before=server.config.read_bytes()
                # Builds an isolated frozen bundle and runs a real read-only validation.
                server.register(publication.seal,validate_only=True)
                bundle=root/"frozen-route-tools";helper=bundle/"publish-routes.py"
                seal=publication.seal
                seal["routeUpdate"]=dict(schema=1,helper=str(helper),configSha256=digest(before),
                    tools={name:digest((bundle/name).read_bytes()) for name in ROUTE_TOOL_SOURCES})
                (publication.folder/"seal.json").write_text(json.dumps(seal))
                store_route_tools(ROOT,publication.folder,seal["routeUpdate"])
                launcher=root/"test-route-endpoints.py"
                launcher.write_text(
                    "import importlib.util,sys\n"+f"sys.path.insert(0,{str(bundle)!r})\n"+
                    f"spec=importlib.util.spec_from_file_location('frozen_route_program',{str(helper)!r})\n"+
                    "module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)\n"+
                    "from pathlib import Path\n"+
                    f"module.CONFIG=Path({str(server.config)!r});module.LOCK=Path({str(root/'proxy.lock')!r})\n"+
                    "import proxy_config\noriginal=proxy_config.ConfigTransaction\n"+
                    "def transaction(config,lock,backend=None):\n"+
                    f" backend=backend or proxy_config.CaddyBackend({caddy!r},admin_url={'http://127.0.0.1:'+str(server.admin_port)+'/config/'!r},"+
                    f"reload_command={[caddy,'reload','--adapter','caddyfile','--config',str(server.config),'--address','127.0.0.1:'+str(server.admin_port)]!r})\n"+
                    " return original(config,lock,backend)\n"+
                    "proxy_config.ConfigTransaction=transaction\nmodule.main()\n")
                publication.route_helper=str(helper);publication.route_launcher=launcher
                confirmations=[]
                def confirm(review,folder):
                    self.assertEqual(review,seal)
                    self.assertEqual(server.config.read_bytes(),before)
                    self.assertFalse(server.public.exists(),"Read-only preview created the projection before approval")
                    self.assertFalse((folder/"approved.json").exists())
                    confirmations.append(review)
                    return "S-1-5-21-4242"
                env={"REDUCTION_UPDATE_ROUTE_HELPER":str(helper),"REDUCTION_SANDBOX_PYTHON":sys.executable,
                     "REDUCTION_UPDATE_ROUTE_CONFIG_SHA256":digest(before)}
                with patch.dict(os.environ,env):
                    result=channels.publish_sealed(publication.transport,publication.folder,confirm=confirm)
                self.assertEqual(len(confirmations),1)
                self.assertEqual(result["manifest"],digest(publication.raw))
                self.assertEqual((publication.legacy/"manifest.json").read_bytes(),publication.raw)
                for name in publication.names:
                    self.assertEqual((publication.public/name).read_bytes(),(publication.folder/name).read_bytes())
                self.assertFalse((publication.public/"manifest.json").exists())
                approval=json.loads((publication.folder/"approved.json").read_bytes())
                self.assertEqual(approval["review"],seal)
                records=list(root.rglob("approved.json"))
                self.assertEqual(records,[publication.folder/"approved.json"],"Created a second approval ledger")
                self.assertEqual(server.request("/Reduction/account/fixture")[2],b"account-unchanged")
            finally:
                server.stop()

    def test_legacy_staging_rejects_unknown_files_then_resumes_only_sealed_names(self):
        caddy=caddy_binary()
        with tempfile.TemporaryDirectory(prefix="legacy-staging-",dir="/tmp") as temp:
            root=Path(temp);server=DownloadServer(root,caddy)
            try:
                server.start()
                publication=self.publication(server,root)
                tx="d"*32
                (publication.folder/"approved.json").write_text(json.dumps(
                    dict(review=publication.seal,sid="S-1-5-21-4242",transaction=tx)))
                legacy=publication.legacy/(".release-"+tx);legacy.mkdir()
                unknown=legacy/"unrelated.json";unknown.write_bytes(b"retain unknown private data")
                apk=legacy/publication.manifest["apk"];apk.write_bytes((publication.folder/apk.name).read_bytes()[:3])
                with self.assertRaises(subprocess.CalledProcessError):
                    publication.publish()
                self.assertEqual(unknown.read_bytes(),b"retain unknown private data")
                self.assertTrue(apk.is_file())
                self.assertFalse(publication.transfer_log.exists())
                self.assertEqual((publication.legacy/"manifest.json").read_bytes(),publication.baseline)
                self.assertEqual(server.request("/Reduction/beta/"+legacy.name+"/"+apk.name)[0],404)
                unknown.unlink()
                channels.publish_sealed(publication.transport,publication.folder,confirm=lambda *_:"S-1-5-21-4242")
                self.assertFalse(legacy.exists())
                self.assertEqual((publication.legacy/"manifest.json").read_bytes(),publication.raw)
                transfers=[json.loads(line) for line in publication.transfer_log.read_text().splitlines()]
                self.assertTrue(any(method=="reput" and name==apk.name and offset==3 for method,name,offset in transfers))
            finally:
                server.stop()

    def test_old_projected_seal_keeps_its_original_bytes_and_artifact_set(self):
        caddy=caddy_binary()
        with tempfile.TemporaryDirectory(prefix="old-projected-seal-",dir="/tmp") as temp:
            root=Path(temp);server=DownloadServer(root,caddy)
            try:
                server.start()
                publication=self.publication(server,root)
                seal=copy.deepcopy(publication.seal)
                del seal["publication"]
                seal_file=publication.folder/"seal.json"
                seal_file.write_text(json.dumps(seal))
                publication.names.remove("downloads-contract.json")
                (publication.folder/"downloads-contract.json").unlink()
                for name in publication.names:
                    shutil.copyfile(publication.folder/name,publication.public/name)
                (publication.legacy/"manifest.json").write_bytes(publication.raw)
                approval_file=publication.folder/"approved.json"
                approval_file.write_text(json.dumps(dict(review=seal,sid="S-1-5-21-4242",transaction="e"*32)))
                original=(seal_file.read_bytes(),approval_file.read_bytes())
                def no_confirm(*_):
                    self.fail("Historical projected readback asked for a new approval")
                result=channels.publish_sealed(publication.transport,publication.folder,confirm=no_confirm)
                self.assertEqual(result["manifest"],digest(publication.raw))
                self.assertEqual((seal_file.read_bytes(),approval_file.read_bytes()),original)
                self.assertEqual(publication.remote_calls,0)
                self.assertFalse((publication.folder/"downloads-contract.json").exists())
                self.assertFalse((publication.folder/"readback/downloads-contract.json").exists())
                for name in publication.names:
                    self.assertEqual((publication.folder/"readback"/name).read_bytes(),(publication.folder/name).read_bytes())
            finally:
                server.stop()

    def publication(self, server, root, channel="beta", offset=0):
        number = secrets.randbelow(100000) + 1000 + offset
        return Publication(server, root, channel, f"7.3.{number}", number)

    def install_routes(self, server, root):
        deployment=[]
        public=server.seed("beta")
        hidden_metadata=public/"release-1.0.142.json";hidden_bytes=b"existing unpublished metadata"
        hidden_metadata.write_bytes(hidden_bytes)
        private_apk=public/(".release-"+"b"*32)/"private.apk"
        private_apk.parent.mkdir();private_apk.write_bytes(b"unfinished private bytes")
        private_url="/Reduction/beta/"+private_apk.parent.name+"/private.apk"
        before=server.config.read_bytes()
        self.assertEqual(server.request("/Reduction/beta/manifest.json")[0],200)
        self.assertEqual(server.request("/Reduction/beta/release-1.0.142.json")[0],404)
        self.assertEqual(server.request(private_url)[0],200,"Legacy wildcard did not reproduce the private-stage exposure")
        publication=self.publication(server,root)
        with self.assertRaises((ValueError,subprocess.CalledProcessError)):
            publication.publish()
        self.assertEqual(publication.remote_calls,0,"PUB10 missing routes uploaded a candidate")
        self.assertFalse((publication.folder/"approved.json").exists())
        def apply(*, validate=False,caddy=None,expected=None,public_root=None):
            return server.register(publication.seal,validate_only=validate,caddy=caddy,
                                   expected=expected or digest(before),public_root=public_root)
        self.assertEqual(apply(validate=True)["status"],"validated-only")
        self.assertEqual(server.config.read_bytes(),before)
        deployment.append({"event":"ROUTE01","state":"Validated"})
        with self.assertRaises(ValueError):
            apply(public_root=server.legacy)
        self.assertEqual(server.config.read_bytes(),before)
        server.public.mkdir()
        unowned=server.public/"release-9.9.9.json";unowned.write_bytes(b"unapproved")
        with self.assertRaisesRegex(ValueError,"unowned or mixed"):
            apply()
        self.assertEqual(unowned.read_bytes(),b"unapproved");unowned.unlink()
        root.chmod(0o700)
        try:
            with self.assertRaisesRegex(ValueError,"reader traversal"):
                apply()
        finally:
            root.chmod(0o755)
        self.assertEqual(server.config.read_bytes(),before)
        failing_caddy=root/"caddy-fail-first-reload";failed_once=root/"reload-failure-injected"
        failing_caddy.write_text(f"#!{sys.executable}\n"+
            "import os,pathlib,sys\n"+f"marker=pathlib.Path({str(failed_once)!r})\n"+
            "if sys.argv[1]=='reload' and not marker.exists():\n marker.write_text('failed')\n sys.exit(19)\n"+
            f"os.execv({server.caddy!r},[{server.caddy!r},*sys.argv[1:]])\n")
        failing_caddy.chmod(0o700)
        with self.assertRaises(RuntimeError) as failure:
            apply(caddy=str(failing_caddy))
        self.assertEqual(failure.exception.outcome,"rolled-back")
        self.assertEqual(server.config.read_bytes(),before)
        self.assertEqual(server.request("/Reduction/beta/manifest.json")[0],200)
        self.assertEqual(server.request("/Reduction/account/fixture")[2],b"account-unchanged")
        failed=[json.loads(path.read_text()) for path in (root/"route-evidence").glob("*/failure-*.json")]
        self.assertTrue(any(row["status"]=="rolled-back" for row in failed))
        deployment.append({"event":"ROUTE02","state":"Validated"})
        self.assertEqual(apply()["status"],"applied")
        self.assertEqual(server.request("/Reduction/beta/release-1.0.142.json")[0],404,
                         "Route installation exposed an existing unpublished artifact")
        self.assertEqual(hidden_metadata.read_bytes(),hidden_bytes)
        for suffix in (private_url,private_url.replace(".release-","%2erelease-")):
            self.assertEqual(server.request(suffix)[0],404)
        self.assertEqual(private_apk.read_bytes(),b"unfinished private bytes")
        for directory in (server.public.parent,server.public,server.public/"Reduction",server.public/"Reduction/beta"):
            self.assertTrue(directory.stat().st_mode & 0o001,str(directory))
        for descriptor in server.public.glob("**/downloads-contract.json"):
            self.assertTrue(descriptor.stat().st_mode & 0o004,str(descriptor))
        self.assertEqual(server.request("/Reduction/beta/manifest.json")[2],(public/"manifest.json").read_bytes())
        self.assertEqual(server.request("/Reduction/account/fixture")[2],b"account-unchanged")
        deployment.append({"event":"ROUTE03","state":"Active"})
        after=server.config.read_bytes()
        with self.assertRaises(ValueError):
            apply(expected=digest(after),public_root=root/"other projection")
        self.assertEqual(server.config.read_bytes(),after)
        self.assertEqual(apply(expected=digest(after))["status"],"already-configured")
        self.assertEqual(server.config.read_bytes(),after)
        deployment.append({"event":"ROUTE04","state":"Active"})
        with self.assertRaisesRegex(RuntimeError, "differs from preflight"):
            apply(expected="0"*64)
        self.assertEqual(server.config.read_bytes(),after)
        deployment.append({"event":"ROUTE05","state":"Active"})
        publication.publish()
        report=publication.evidence("route-preflight");report["deploymentRecords"]=deployment
        return [report]

    def missing_route(self, server, root):
        # Descriptor exists, but this candidate's exact file routes have never been approved/installed.
        baseline=self.publication(server,root)
        publication=Publication(server,root,"beta","7.9.99999",99999,register_routes=False)
        with self.assertRaisesRegex(ValueError,"not ready before upload"):
            publication.publish()
        self.assertEqual(publication.remote_calls,0)
        self.assertFalse(publication.transfer_log.exists())
        self.assertEqual((publication.legacy/"manifest.json").read_bytes(),publication.baseline)
        return [publication.evidence("missing-exact-route")]

    def random_versions(self, server, root):
        traces = []
        for channel in ("stable", "beta"):
            old_folder = server.seed(channel)
            old_bytes = (old_folder / "Reduction-v0.0.1.apk").read_bytes()
            number = secrets.randbelow(100000) + 1000
            for index in range(2):
                code = number + index
                data = bytes(range(256)) * 32769 if index else b"windows"
                publication = Publication(server, root, channel, f"7.3.{code}", code, windows_bytes=data)
                publication.publish()
                prefix = "/Reduction/" + ("beta/" if channel == "beta" else "")
                for name in publication.names:
                    expected = (publication.folder / name).read_bytes()
                    status, headers, body = server.request(prefix + name)
                    self.assertEqual((status, body), (200, expected))
                    status, headers, body = server.request(prefix + name, "HEAD")
                    self.assertEqual((status, len(body), int(headers["Content-Length"])), (200, 0, len(expected)))
                    status, headers, body = server.request(prefix + name, headers={"Range": "bytes=1-3"})
                    self.assertEqual((status, body, headers["Content-Range"]), (206, expected[1:4], f"bytes 1-3/{len(expected)}"))
                    status, _, _ = server.request(prefix + name, "POST", data=b"not a write")
                    self.assertEqual(status, 405)
                    self.assertEqual((publication.public / name).read_bytes(), expected)
                    self.assertTrue((publication.public / name).stat().st_mode & 0o004, name)
                    for method in ("PUT", "PATCH", "DELETE", "OPTIONS"):
                        status, headers, _ = server.request(prefix + name, method)
                        self.assertEqual((status, headers.get("Allow")), (405, "GET, HEAD"))
                self.assertEqual(server.request(prefix + "Reduction-v0.0.1.apk")[2], old_bytes)
                traces.append(publication.evidence("random-" + channel))
        unsealed = server.public / "Reduction" / "Reduction-v999.999.999.apk"
        unsealed.write_bytes(b"unapproved but name-shaped file")
        for method in ("GET", "HEAD"):
            self.assertEqual(server.request("/Reduction/Reduction-v999.999.999.apk", method)[0], 404)
        self.assertEqual(server.request("/Reduction/account/fixture")[2], b"account-unchanged")
        return traces

    def upload_resume(self, server, root):
        publication = self.publication(server, root)
        publication.fault.write_text("interrupt")
        with self.assertRaises(subprocess.CalledProcessError):
            publication.publish()
        staged = Path(publication.transport.staging_directory)
        private_files = list(staged.glob(".release-*/*"))
        self.assertTrue(private_files)
        self.assertFalse(staged.is_relative_to(server.public))
        self.assertEqual(staged.stat().st_dev, server.public.stat().st_dev)
        for path in ("/Reduction/", "/Reduction/beta/", "/Reduction/beta/.release-private/file",
                     "/Reduction/beta/../../private", "/Reduction/%2e%2e/private"):
            self.assertEqual(server.request(path)[0], 404)
        for file in private_files:
            self.assertEqual(server.request("/Reduction/beta/" + file.parent.name + "/" + file.name)[0], 404)
        publication.fault.unlink()
        publication.publish()
        transfers = [json.loads(line) for line in publication.transfer_log.read_text().splitlines()]
        self.assertTrue(any(method == "reput" and offset == 3 for method, _, offset in transfers))
        return [publication.evidence("upload-resume")]

    def corrupt_windows(self, server, root):
        publication = self.publication(server, root)
        publication.corrupt_windows = True
        with self.assertRaisesRegex(ValueError, "SHA-256"):
            publication.publish()
        self.assertEqual((publication.legacy / "manifest.json").read_bytes(), publication.baseline)
        (publication.public / publication.windows_name).write_bytes((publication.folder / publication.windows_name).read_bytes())
        publication.publish()
        return [publication.evidence("corrupt-windows")]

    def readback_resume(self, server, root):
        publication = self.publication(server, root)
        publication.stop_after_switch = True
        with self.assertRaises(subprocess.CalledProcessError):
            publication.publish()
        self.assertEqual((publication.legacy / "manifest.json").read_bytes(), publication.raw)
        transfers = publication.transfer_log.read_bytes()
        server.start()
        publication.publish()
        self.assertEqual(publication.transfer_log.read_bytes(), transfers)
        return [publication.evidence("readback-resume")]

    def competing_publishers(self, server, root):
        first = self.publication(server, root)
        second = self.publication(server, root, offset=100000)
        barrier = threading.Barrier(2)
        first.barrier = second.barrier = barrier
        def publish(publication):
            try:
                return publication.publish()
            except (ValueError, subprocess.CalledProcessError):
                return None
        with ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(publish, (first, second)))
        self.assertEqual(sum(result is not None for result in results), 1)
        winner = first if results[0] is not None else second
        self.assertEqual((first.legacy / "manifest.json").read_bytes(), winner.raw)
        return [first.evidence("concurrent-a"), second.evidence("concurrent-b")]

    def changed_seal(self, server, root):
        publication = self.publication(server, root)
        (publication.folder / publication.manifest["apk"]).write_bytes(b"changed sealed bytes")
        with self.assertRaisesRegex(ValueError, "Candidate bytes changed"):
            publication.publish()
        self.assertEqual(publication.remote_calls, 0)
        self.assertEqual((publication.legacy / "manifest.json").read_bytes(), publication.baseline)
        return [publication.evidence("changed-seal")]

    def legacy_collision(self, server, root):
        old = server.seed("beta")
        old_bytes = (old / "Reduction-v0.0.1.apk").read_bytes()
        publication = Publication(server, root, "beta", "0.0.1", 2)
        with self.assertRaises(subprocess.CalledProcessError):
            publication.publish()
        self.assertEqual(server.request("/Reduction/beta/Reduction-v0.0.1.apk")[2], old_bytes)
        self.assertEqual((old / "Reduction-v0.0.1.apk").read_bytes(), old_bytes)
        self.assertFalse((publication.public / "Reduction-v0.0.1.apk").exists())
        self.assertEqual((old / "manifest.json").read_bytes(), publication.baseline)
        self.assertFalse(publication.transfer_log.exists())
        return [publication.evidence("legacy-url-immutable")]

    def legacy_readback(self, server, root):
        publication = Publication(server, root, "beta", "0.0.1", 2, register_routes=False, web=False)
        publication.names.remove("downloads-contract.json")
        seal_path = publication.folder / "seal.json"
        seal = json.loads(seal_path.read_bytes())
        del seal["downloadProtocol"]
        del seal["publicRoot"]
        del seal["publication"]
        seal_path.write_text(json.dumps(seal))
        approval = publication.folder / "approved.json"
        approval.write_text(json.dumps(dict(review=seal, transaction="a" * 32, sid="S-1-5-21-4242")))
        original_seal, original_approval = seal_path.read_bytes(), approval.read_bytes()
        for name in [*publication.names, "manifest.json"]:
            shutil.copyfile(publication.folder / name, publication.legacy / name)
        def no_confirmation(*_):
            self.fail("An already-published old seal requested another approval")
        result = channels.publish_sealed(publication.transport, publication.folder, confirm=no_confirmation)
        self.assertEqual(seal_path.read_bytes(), original_seal)
        self.assertEqual(approval.read_bytes(), original_approval)
        self.assertEqual(publication.remote_calls, 0)
        self.assertFalse(publication.transfer_log.exists())
        self.assertEqual(server.request("/Reduction/beta/manifest.json")[2], publication.raw)
        for name in publication.names:
            self.assertEqual((publication.folder / "readback" / name).read_bytes(), (publication.folder / name).read_bytes())
            self.assertFalse((publication.public / name).exists())
        if os.environ.get("REDUCTION_RELEASE_TEST_EVIDENCE"):
            path = Path(os.environ["REDUCTION_RELEASE_TEST_EVIDENCE"]).with_name("legacy-caddy-recovery.json")
            path.write_text(json.dumps(dict(passed=True, sealSha256=digest(original_seal),
                approvalSha256=digest(original_approval), remoteCalls=0, verified=result), indent=2) + "\n")
        return []


if __name__ == "__main__":
    unittest.main()
