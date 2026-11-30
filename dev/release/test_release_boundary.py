"""Release ownership, exact routes, immutable approvals and proxy recovery with actual Caddy adaptation."""
import copy
import hashlib
import importlib.util
import json
import os
import re
import shlex
from pathlib import Path
import shutil
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from release_protocol import (approved_release, artifact_files, publication_manifest, route_config,
                              sealed_route_update, validated_publication, validated_route_update)
from public_routes import ReleaseRoutes
from dev.deploy.proxy_config import CaddyBackend, ConfigTransaction, ProxyTransactionError

ROOT = Path(__file__).resolve().parents[2]
sha = lambda value: hashlib.sha256(value).hexdigest()
SID = "S-1-5-21"
TX = "a" * 32


def write(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data if isinstance(data, bytes) else (json.dumps(data, indent=2) + "\n").encode())
    path.chmod(0o600)


def release(root, channel="beta", *, version="1.2.3", code=19, web=True, android_only=False):
    stage = root / ("release-" + channel + "-" + version)
    stage.mkdir()
    net = SimpleNamespace(channel=channel, host="fixture", directory=str(stage),
        manifest_url="https://example.test/Reduction/" + ("beta/" if channel == "beta" else "") + "manifest.json")
    apk, patch_name = f"Reduction-v{version}.apk", f"patch-{code-1}-{code}.bin"
    manifest = dict(versionName=version, versionCode=code, apk=apk, sha256=sha(b"APK"))
    write(stage / apk, b"APK")
    write(stage / patch_name, b"patch")
    manifest["patch"] = dict(fromVersionCode=code-1, apk=patch_name, sha256=sha(b"patch"))
    if web:
        write(stage / "web-assets.zip", b"web assets")
        manifest.update(assetsVersion="fixture-1", assetsZip="web-assets.zip",
                        assetsSha256=sha(b"web assets"), assetsMinVersionCode=1)
    write(stage / "manifest.json", manifest)
    raw = (stage / "manifest.json").read_bytes()
    seal = dict(candidate="f" * 64, source="7" * 64, channel=channel, version=version, code=code,
                url=net.manifest_url, host=net.host, directory=net.directory, baseline="b" * 64,
                manifest=sha(raw), android=manifest["sha256"])
    if android_only:
        seal["platforms"] = ["android"]
    else:
        win = f"Reduction-Windows-x64-v{version}.zip"
        write(stage / win, b"Windows")
        windows = dict(zip=win, size=7, sha256=sha(b"Windows"))
        name = f"release-{version}.json"
        write(stage / name, dict(schema=1, versionName=version, versionCode=code, channel=channel,
             manifestUrl=net.manifest_url, manifestSha256=sha(raw), sourceVersion=seal["source"], windows=windows))
        seal.update(windows=windows["sha256"], windowsMetadata=sha((stage / name).read_bytes()))
    seal["publication"] = publication_manifest(net, stage, raw, manifest, seal)
    write(stage / "seal.json", seal)
    approval = dict(review=copy.deepcopy(seal), sid=SID, transaction=TX, approvedAt="fixture")
    write(stage / "approved.json", approval)
    return net, stage, raw, manifest, seal, approval


class LiveFixture(CaddyBackend):
    """Real Caddy parse/validate with a controlled reload endpoint for failure injection."""
    def __init__(self, root, config):
        executable = os.environ.get("REDUCTION_TEST_CADDY")
        if not executable or not Path(executable).is_file():
            raise AssertionError("Set REDUCTION_TEST_CADDY to the actual Caddy binary")
        super().__init__(executable, environment={**os.environ, "XDG_DATA_HOME": str(root / "data"),
                                                 "XDG_CONFIG_HOME": str(root / "config")})
        self.config = config
        self.live = self.adapt(config)
        self.reloads = 0
        self.fail_once = False
        self.concurrent_bytes = None
        self.after_validate = None
        self.during_validate = None

    def active(self):
        return copy.deepcopy(self.live)

    def validate(self, path):
        super().validate(path)
        if self.during_validate:
            self.during_validate()
        if self.after_validate:
            self.config.write_bytes(self.after_validate)

    def reload(self):
        self.reloads += 1
        if self.fail_once:
            self.fail_once = False
            if self.concurrent_bytes is not None:
                self.config.write_bytes(self.concurrent_bytes)
                self.live = self.adapt(self.config)
            raise RuntimeError("injected reload failure")
        self.live = self.adapt(self.config)


class ReleaseBoundary(unittest.TestCase):
    initial = b'{\n admin off\n auto_https off\n}\nexample.test {\n handle /unchanged {\n  respond "before"\n }\n}\n'

    def config_fixture(self, root, seal):
        config = root / "Caddyfile"
        write(config, self.initial)
        backend = LiveFixture(root, config)
        policy = ReleaseRoutes(seal, seal["publication"])
        txn = ConfigTransaction(config, root / "proxy.lock", backend)
        return config, backend, policy, txn, root / "evidence"

    def test_channels_and_all_artifacts_share_one_immutable_declaration(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            for channel, android_only in (("stable", False), ("beta", False), ("stable", True)):
                net, folder, raw, manifest, seal, approval = release(
                    root, channel, version="1.2." + str(3 + len(list(root.iterdir()))), android_only=android_only)
                expected = {"manifest", "android", "patch", "web-assets"}
                if not android_only:
                    expected |= {"windows", "windows-metadata"}
                plan = validated_publication(net, folder, raw, manifest, seal)
                self.assertEqual({row["kind"] for row in plan["artifacts"]}, expected)
                self.assertEqual({row["name"] for row in plan["artifacts"] if row["kind"] != "manifest"},
                                 {name for name, _ in artifact_files(net, folder, raw, manifest, seal)})
                prefix = "/Reduction/beta/" if channel == "beta" else "/Reduction/"
                self.assertTrue(all(row["path"] == prefix + row["name"] for row in plan["artifacts"]))
                config, backend, policy, txn, evidence = self.config_fixture(folder, seal)
                before = config.read_bytes()
                result = txn.run(sha(before), policy.render, policy.verify, evidence)
                self.assertEqual(result["status"], "applied")
                self.assertIn(b'method GET HEAD', config.read_bytes())
                self.assertIn(b'not method GET HEAD', config.read_bytes())
                self.assertNotIn(b"path_regexp", config.read_bytes())
                self.assertNotIn(b"path /Reduction/*", config.read_bytes())
                self.assertEqual(policy.render(config.read_bytes()), config.read_bytes())
                self.assertEqual(approval["review"], seal)

    def test_changed_inputs_never_become_new_route_authority(self):
        with tempfile.TemporaryDirectory() as temporary:
            net, folder, raw, manifest, seal, approval = release(Path(temporary))
            mutations = [
                lambda row: row["publication"]["artifacts"][0].update(path="/Reduction/account/*"),
                lambda row: row["publication"]["artifacts"][1].update(sha256="0" * 64),
                lambda row: row["publication"]["artifacts"][1].update(size=999),
                lambda row: row["publication"].update(channel="stable"),
            ]
            for mutate in mutations:
                changed = copy.deepcopy(seal)
                mutate(changed)
                with self.assertRaisesRegex(ValueError, "publication.*changed"):
                    validated_publication(net, folder, raw, manifest, changed)
                with self.assertRaisesRegex(ValueError, "desktop approval"):
                    approved_release(changed, approval, TX)
            with self.assertRaisesRegex(ValueError, "desktop approval"):
                approved_release(seal, approval, "b" * 32)
            original = (folder / manifest["apk"]).read_bytes()
            (folder / manifest["apk"]).write_bytes(original + b"drift")
            with self.assertRaisesRegex(ValueError, "Candidate bytes changed"):
                validated_publication(net, folder, raw, manifest, seal)

    def test_renderer_refuses_changed_handler_methods_and_wildcards(self):
        with tempfile.TemporaryDirectory() as temporary:
            _, folder, _, _, seal, _ = release(Path(temporary))
            policy = ReleaseRoutes(seal, seal["publication"])
            accepted = policy.render(self.initial)
            for old, new in ((b"method GET HEAD\n", b"method GET HEAD POST\n"),
                             (b"file_server", b"reverse_proxy 127.0.0.1:9999"),
                             (seal["publication"]["artifacts"][0]["path"].encode(), b"/Reduction/beta/*")):
                with self.subTest(new=new), self.assertRaises(ValueError):
                    policy.render(accepted.replace(old, new, 1))
            changed = copy.deepcopy(seal["publication"])
            changed["artifacts"][1]["name"] = "../private"
            changed["artifacts"][1]["path"] = "/Reduction/beta/../private"
            with self.assertRaises(ValueError):
                ReleaseRoutes(seal, changed)

    def test_proxy_outcomes_have_independent_state_evidence(self):
        traces = []
        def recorded(name, *events):
            traces.append(dict(name=name, transitions=[dict(event=event, state=state) for event, state in events]))
        def reviewed(root):
            net, folder, raw, manifest, seal, approval = release(root)
            validated_publication(net, folder, raw, manifest, seal)
            approved_release(seal, approval, TX)
            return net, folder, raw, manifest, seal, approval

        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            _, folder, _, _, seal, _ = reviewed(root)
            config, backend, policy, txn, evidence = self.config_fixture(root, seal)
            original = config.read_bytes()
            result = txn.run(sha(original), policy.render, policy.verify, evidence)
            self.assertEqual(result["status"], "applied")
            installed = config.read_bytes()
            reloads = backend.reloads
            retry = txn.run(sha(original), policy.render, policy.verify, evidence)
            self.assertEqual((retry["status"], retry["readOnly"], retry["replay"]), ("already-configured", True, True))
            self.assertEqual((config.read_bytes(), backend.reloads), (installed, reloads))
            recorded("apply-and-replay", ("RTE01", "Reviewed"), ("RTE04", "Validated"),
                     ("RTE07", "Ready"), ("RTE10", "Ready"))
            existing = txn.run(sha(installed), policy.render, policy.verify, root / "unused")
            self.assertTrue(existing["readOnly"])
            self.assertFalse((root / "unused").exists())
            recorded("already-exact", ("RTE01", "Reviewed"), ("RTE03", "Ready"))

        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            net, folder, raw, manifest, seal, approval = reviewed(root)
            bad = copy.deepcopy(approval)
            bad["review"]["source"] = "0" * 64
            with self.assertRaises(ValueError):
                approved_release(seal, bad, TX)
            self.assertEqual(json.loads((folder / "approved.json").read_bytes()), approval)
            recorded("approval-drift", ("RTE02", "Rejected"))
            from android_transport import Transport
            transport = Transport.__new__(Transport)
            transport.__dict__.update(vars(net), windows=False, curl=["fixture-curl"])
            with patch("android_transport.subprocess.check_output", return_value=b"404"), \
                    patch.object(transport, "remote") as remote, self.assertRaisesRegex(ValueError, "Missing approved"):
                transport.ensure_public_routes(folder, raw, manifest, seal, TX, "", "", "", "")
            remote.assert_not_called()
            recorded("no-route-authority", ("RTE01", "Reviewed"), ("RTE06", "Rejected"))
            historical = copy.deepcopy(seal)
            historical.pop("publication")
            historical["metadataRoute"] = dict(helper="/frozen/historical/publish-proxy.py",
                                                 helperSha256="1" * 64, configSha256="2" * 64)
            before = json.dumps(historical, sort_keys=True)
            self.assertEqual(validated_publication(net, folder, raw, manifest, historical), seal["publication"])
            self.assertEqual(json.dumps(historical, sort_keys=True), before)
            with patch.object(transport, "download"), patch.object(transport, "remote") as remote:
                transport.verify_metadata_before_switch(folder, f"release-{seal['version']}.json",
                    seal["windowsMetadata"], historical, TX)
            remote.assert_not_called()
            recorded("historical-read", ("RTE12", "Historical"))

        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            _, _, _, _, seal, _ = reviewed(root)
            config, backend, policy, txn, evidence = self.config_fixture(root, seal)
            original = config.read_bytes()
            with self.assertRaisesRegex(RuntimeError, "differs from preflight"):
                txn.run("0" * 64, policy.render, policy.verify, evidence)
            self.assertEqual(config.read_bytes(), original)
            self.assertEqual(backend.reloads, 0)
            recorded("preflight-drift", ("RTE01", "Reviewed"), ("RTE05", "Conflict"))
            backend.after_validate = self.initial.replace(b'"before"', b'"concurrent"')
            with self.assertRaisesRegex(RuntimeError, "changed after validation"):
                txn.run(sha(original), policy.render, policy.verify, evidence)
            self.assertEqual(config.read_bytes(), backend.after_validate)
            self.assertEqual(backend.reloads, 0)

        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            _, _, _, _, seal, _ = reviewed(root)
            config, backend, policy, txn, evidence = self.config_fixture(root, seal)
            original = config.read_bytes()
            outside_change = lambda old: policy.render(old).replace(b'"before"', b'"unapproved"')
            with self.assertRaisesRegex(ValueError, "outside"):
                txn.run(sha(original), outside_change, policy.verify, evidence)
            self.assertEqual(config.read_bytes(), original)
            self.assertEqual(backend.reloads, 0)
            recorded("semantic-rejection", ("RTE01", "Reviewed"), ("RTE13", "Rejected"))

        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            _, _, _, _, seal, _ = reviewed(root)
            config, backend, policy, txn, evidence = self.config_fixture(root, seal)
            original = config.read_bytes()
            backend.fail_once = True
            with self.assertRaises(ProxyTransactionError) as failed:
                txn.run(sha(original), policy.render, policy.verify, evidence)
            self.assertEqual(failed.exception.outcome, "rolled-back")
            self.assertEqual(config.read_bytes(), original)
            self.assertEqual(backend.active(), backend.adapt(config))
            result = txn.run(sha(original), policy.render, policy.verify, evidence)
            self.assertEqual(result["status"], "applied")
            recorded("rollback-and-retry", ("RTE01", "Reviewed"), ("RTE04", "Validated"),
                     ("RTE08", "RolledBack"), ("RTE11", "Validated"), ("RTE07", "Ready"))

        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            _, _, _, _, seal, _ = reviewed(root)
            config, backend, policy, txn, evidence = self.config_fixture(root, seal)
            original = config.read_bytes()
            backend.fail_once = True
            backend.concurrent_bytes = self.initial.replace(b'"before"', b'"external editor"')
            with self.assertRaises(ProxyTransactionError) as failed:
                txn.run(sha(original), policy.render, policy.verify, evidence)
            self.assertEqual(failed.exception.outcome, "conflict")
            self.assertEqual(config.read_bytes(), backend.concurrent_bytes)
            recorded("preserve-external-edit", ("RTE01", "Reviewed"), ("RTE04", "Validated"),
                     ("RTE09", "Conflict"))

        with tempfile.TemporaryDirectory() as temporary:
            output = Path(os.environ.get("REDUCTION_ROUTE_TEST_EVIDENCE") or Path(temporary) / "routes.json")
            output.parent.mkdir(parents=True, exist_ok=True)
            output.write_text(json.dumps(traces, indent=2) + "\n")
            subprocess.run(["node", str(ROOT / "dev/checks/dev/release/routes.mjs"), str(output)], check=True)


    def test_frozen_program_uses_original_approval_and_rechecks_inputs_before_commit(self):
        from release_protocol import ROUTE_TOOL_SOURCES, store_route_tools
        from android_transport import Transport
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            net, folder, raw, manifest, seal, approval = release(root)
            config, backend, policy, txn, evidence = self.config_fixture(root, seal)
            original = config.read_bytes()
            bundle = root / "program"
            bundle.mkdir(mode=0o700)
            for name, relative in ROUTE_TOOL_SOURCES.items():
                write(bundle / name, (ROOT / relative).read_bytes())
            route = dict(schema=1, helper=str(bundle / "publish-routes.py"), configSha256=sha(original),
                         tools={name: sha((bundle / name).read_bytes()) for name in ROUTE_TOOL_SOURCES})
            seal["routeUpdate"] = route
            approval["review"] = copy.deepcopy(seal)
            write(folder / "seal.json", seal)
            write(folder / "approved.json", approval)
            store_route_tools(ROOT, folder, route)
            spec = importlib.util.spec_from_file_location("route_program_fixture", bundle / "publish-routes.py")
            helper = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(helper)
            helper.CONFIG, helper.LOCK = config, root / "proxy.lock"

            preflight = helper.preflight_routes(seal, approval, TX, evidence, backend=backend)
            self.assertEqual(preflight["status"], "validated-only")
            self.assertEqual((config.read_bytes(), backend.reloads), (original, 0))
            transport = Transport.__new__(Transport)
            transport.__dict__.update(vars(net), windows=False, curl=["fixture-curl"])
            env = {"REDUCTION_UPDATE_ROUTE_HELPER": route["helper"],
                   "REDUCTION_UPDATE_ROUTE_CONFIG_SHA256": route["configSha256"]}
            with patch.dict(os.environ, env), patch.object(transport, "remote",
                    return_value=json.dumps(preflight).encode()) as remote:
                transport.preflight_public_routes(folder, raw, manifest, seal, TX)
            self.assertIn("--preflight", remote.call_args.args[0])
            self.assertNotIn("publish-proxy.py", remote.call_args.args[0])
            self.assertEqual(json.loads(remote.call_args.kwargs["input_data"]), {"seal": seal, "approval": approval})
            forged = dict(preflight, paths=["/private"])
            with patch.dict(os.environ, env), patch.object(transport, "remote",
                    return_value=json.dumps(forged).encode()), self.assertRaisesRegex(ValueError, "preflight differs"):
                transport.preflight_public_routes(folder, raw, manifest, seal, TX)

            apply = lambda: helper.apply_routes(folder / "seal.json", folder / "approved.json",
                folder / "manifest.json", folder, TX, evidence, backend=backend)
            targets = [(folder / manifest["apk"], "Candidate bytes changed"),
                       (folder / "approved.json", "input changed"),
                       (bundle / "release_protocol.py", "tool changed")]
            for target, expected in targets:
                before = target.read_bytes()
                def drift(target=target, before=before):
                    target.write_bytes(before + b" ")
                backend.during_validate = drift
                with self.subTest(target=target.name), self.assertRaisesRegex(ValueError, expected):
                    apply()
                self.assertEqual(config.read_bytes(), original)
                self.assertEqual(backend.reloads, 0)
                self.assertEqual(target.read_bytes(), before + b" ", "The helper must not overwrite a foreign input edit")
                target.write_bytes(before)
                backend.during_validate = None
            approved_bytes = (folder / "approved.json").read_bytes()
            result = apply()
            self.assertEqual(result["status"], "applied")
            self.assertEqual(result["paths"], [entry["path"] for entry in seal["publication"]["artifacts"]])
            self.assertEqual((folder / "approved.json").read_bytes(), approved_bytes)
            reloads = backend.reloads
            self.assertTrue(apply()["readOnly"])
            self.assertEqual(backend.reloads, reloads)

    def test_route_commands_require_python311_for_preview_preflight_initialization_and_apply(self):
        from android_transport import Transport
        from public_migration import route_paths
        from public_projection import add_descriptor
        from release_protocol import ROUTE_TOOL_SOURCES, store_route_tools
        for mode in ("preview", "preflight", "initialize", "apply"):
            with self.subTest(mode=mode), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                net, folder, raw, manifest, seal, approval = release(root)
                net.base_directory = net.directory
                if mode in ("initialize", "apply"):
                    net.public_root = str(root / "projection")
                    seal.update(downloadProtocol="reduction-public-downloads-v1", publicRoot=net.public_root)
                    add_descriptor(folder, seal)
                    seal["publication"] = publication_manifest(net, folder, raw, manifest, seal, new_projection=True)
                bundle = root / "program"
                bundle.mkdir()
                for name, relative in ROUTE_TOOL_SOURCES.items():
                    write(bundle / name, (ROOT / relative).read_bytes())
                helper = str(bundle / "publish-routes.py")
                route = dict(schema=1, helper=helper, configSha256=sha(b"current config"),
                             tools={name: sha((bundle / name).read_bytes()) for name in ROUTE_TOOL_SOURCES})
                seal["routeUpdate"] = route
                approval["review"] = copy.deepcopy(seal)
                write(folder / "seal.json", seal)
                write(folder / "approved.json", approval)
                store_route_tools(ROOT, folder, route)
                before = {p.relative_to(folder): p.read_bytes() for p in folder.rglob("*") if p.is_file()}
                transport = Transport.__new__(Transport)
                transport.__dict__.update(vars(net), windows=False, curl=["fixture-curl"])
                response = dict(status="validated-only", manifestSha256=seal["manifest"],
                                transaction=None if mode == "preview" else TX, paths=route_paths(seal))
                environment = {"REDUCTION_UPDATE_ROUTE_HELPER": helper,
                               "REDUCTION_UPDATE_ROUTE_CONFIG_SHA256": route["configSha256"]}

                def invoke():
                    if mode == "preview":
                        return transport.preview_public_routes(seal)
                    if mode in ("preflight", "initialize"):
                        return transport.preflight_public_routes(folder, raw, manifest, seal, TX)
                    return transport.ensure_public_routes(folder, raw, manifest, seal, TX,
                                                          "fixture-preflight", ".release-" + TX, "set -eu; ", "true")

                def invocation(command):
                    arguments = shlex.split(command)
                    self.assertEqual(arguments.count("/usr/bin/python3.11"), 1)
                    self.assertNotIn("/usr/bin/python3", arguments)
                    first = arguments.index("/usr/bin/python3.11")
                    self.assertEqual(arguments[first:first + 4], ["/usr/bin/python3.11", "-I", "-B", helper])
                    return arguments[first + 4:]

                with patch.dict(os.environ, environment), patch.object(transport, "remote",
                        return_value=json.dumps(response).encode()) as remote, patch.object(transport, "stage_file") as stage:
                    result = invoke()
                remote.assert_called_once()
                command = remote.call_args.args[0]
                arguments = invocation(command)
                # A command that merely falls back to the legacy interpreter must fail this contract.
                with self.assertRaises(AssertionError):
                    invocation(command.replace("/usr/bin/python3.11", "/usr/bin/python3"))
                for digest in route["tools"].values():
                    self.assertIn(digest, command)
                if mode == "preview":
                    self.assertIn("--preview", arguments)
                    self.assertNotIn("--transaction", arguments)
                    self.assertEqual(json.loads(remote.call_args.kwargs["input_data"]), seal)
                    stage.assert_not_called()
                elif mode in ("preflight", "initialize"):
                    self.assertIn("--initialize" if mode == "initialize" else "--preflight", arguments)
                    self.assertEqual(arguments[arguments.index("--transaction") + 1], TX)
                    self.assertEqual(json.loads(remote.call_args.kwargs["input_data"]), {"seal": seal, "approval": approval})
                    stage.assert_not_called()
                else:
                    self.assertEqual(result, ["seal.json", "approved.json"])
                    self.assertEqual([call.args[2].name for call in stage.call_args_list], result)
                    for option in ("--seal", "--approval", "--manifest", "--directory", "--transaction", "--evidence"):
                        self.assertIn(option, arguments)
                    self.assertEqual(arguments[arguments.index("--transaction") + 1], TX)
                self.assertEqual({p.relative_to(folder): p.read_bytes() for p in folder.rglob("*") if p.is_file()}, before)

                # Missing 3.11 is a real failure, never a retry with the incompatible default Python.
                with patch.dict(os.environ, environment), patch.object(transport, "stage_file"), \
                        patch.object(transport, "remote", side_effect=subprocess.CalledProcessError(
                            127, ["/usr/bin/python3.11"])) as failed, self.assertRaises(Exception):
                    invoke()
                failed.assert_called_once()
                invocation(failed.call_args.args[0])

    def test_preflight_capabilities_fail_before_any_upload(self):
        from android_transport import Transport
        with tempfile.TemporaryDirectory() as temporary:
            net, folder, raw, manifest, seal, approval = release(Path(temporary))
            transport = Transport.__new__(Transport)
            transport.__dict__.update(vars(net), windows=False, curl=["fixture-curl"])
            accepted = b"HTTP/1.1 405 Method Not Allowed\r\nAllow: GET, HEAD\r\n\r\n\n405"
            with patch("android_transport.subprocess.check_output", return_value=accepted) as http, \
                    patch.object(transport, "remote") as remote, patch.object(transport, "stage_file") as upload:
                transport.preflight_public_routes(folder, raw, manifest, seal, TX)
            self.assertEqual(http.call_count, len(seal["publication"]["artifacts"]))
            remote.assert_not_called()
            upload.assert_not_called()
            for answer in (b"HTTP/1.1 404\r\n\r\n\n404",
                           b"HTTP/1.1 405\r\nAllow: GET, HEAD, POST\r\n\r\n\n405",
                           b"HTTP/1.1 405\r\nAllow: POST\r\nAllow: GET, HEAD\r\n\r\n\n405"):
                with self.subTest(answer=answer), patch("android_transport.subprocess.check_output", return_value=answer), \
                        patch.object(transport, "remote") as remote, patch.object(transport, "stage_file") as upload, \
                        self.assertRaisesRegex(ValueError, "not ready before upload"):
                    transport.preflight_public_routes(folder, raw, manifest, seal, TX)
                remote.assert_not_called()
                upload.assert_not_called()

    def test_opaque_group_normalization_preserves_competition(self):
        from dev.deploy.proxy_config import comparable
        shared = {"routes": [{"group": "a", "handle": [{"handler": "fixture"}]},
                             {"group": "a", "handle": [{"handler": "fixture"}]}]}
        renamed = copy.deepcopy(shared)
        for row in renamed["routes"]:
            row["group"] = "renamed"
        independent = copy.deepcopy(shared)
        independent["routes"][1]["group"] = "other"
        self.assertEqual(comparable(shared, Path("config")), comparable(renamed, Path("config")))
        self.assertNotEqual(comparable(shared, Path("config")), comparable(independent, Path("config")))

    def test_native_approval_is_bound_to_all_review_bytes(self):
        import channels
        from release_protocol import ROUTE_TOOL_SOURCES
        script=(ROOT/"dev/release/confirm-channel.ps1").read_text(encoding="utf-8-sig")
        listed=re.search(r"\$toolNames=@\(([^\n]+)\)",script)
        self.assertEqual(set(re.findall(r"'([^']+)'",listed[1])),set(ROUTE_TOOL_SOURCES))
        self.assertIn("@($route.tools.PSObject.Properties).Count -ne $toolNames.Count",script)
        with tempfile.TemporaryDirectory() as temporary:
            folder = Path(temporary)
            review = dict(channel="beta", manifest="1" * 64, windowsMetadata="2" * 64,
                          publication={"artifacts": [{"path": "/Reduction/beta/only-this.zip"}]})
            def answer(*args, **kwargs):
                raw = (folder / "review.json").read_bytes()
                payload = dict(manifest=review["manifest"], channel="beta", windowsMetadata="2" * 64,
                               reviewSha256=sha(raw), sid=SID)
                return SimpleNamespace(returncode=0, stdout=json.dumps(payload).encode())
            with patch.object(channels.subprocess, "check_output", return_value="fixture.ps1\n"), \
                    patch.object(channels.subprocess, "run", side_effect=answer):
                self.assertEqual(channels.prompt_owner(review, folder), SID)
            def drift(*args, **kwargs):
                result = answer()
                (folder / "review.json").write_bytes((folder / "review.json").read_bytes() + b" ")
                return result
            with patch.object(channels.subprocess, "check_output", return_value="fixture.ps1\n"), \
                    patch.object(channels.subprocess, "run", side_effect=drift), self.assertRaisesRegex(ValueError, "Approval identity"):
                channels.prompt_owner(review, folder)
            self.assertFalse((folder / "approved.json").exists())


    def test_different_reload_failures_keep_both_observations(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            _, _, _, _, seal, _ = release(root)
            config, backend, policy, txn, evidence = self.config_fixture(root, seal)
            original = config.read_bytes()
            phase = {"error": None}
            real_reload = backend.reload
            def flaky():
                error = phase["error"]
                phase["error"] = None
                if error:
                    raise RuntimeError(error)
                real_reload()
            with patch.object(backend, "reload", side_effect=flaky):
                for error in ("reload unavailable", "reload timed out"):
                    phase["error"] = error
                    with self.assertRaises(ProxyTransactionError) as failed:
                        txn.run(sha(original), policy.render, policy.verify, evidence)
                    self.assertEqual(failed.exception.outcome, "rolled-back")
                    self.assertEqual(config.read_bytes(), original)
                failures = {path.name: path.read_bytes() for path in evidence.glob("failure-*.json")}
                self.assertEqual(len(failures), 2)
                self.assertEqual(sorted(json.loads(data)["error"] for data in failures.values()),
                                 ["reload timed out", "reload unavailable"])
                self.assertEqual(txn.run(sha(original), policy.render, policy.verify, evidence)["status"], "applied")
                self.assertEqual({path.name: path.read_bytes() for path in evidence.glob("failure-*.json")}, failures)


    def test_route_program_stays_outside_both_channel_public_roots(self):
        for channel, directory in (("stable", "/srv/releases"), ("beta", "/srv/releases/beta")):
            net = SimpleNamespace(channel=channel, directory=directory, base_directory="/srv/releases")
            for helper in ("/srv/releases/publish-routes.py", "/srv/releases/tools/publish-routes.py",
                           "/srv/releases/beta/publish-routes.py"):
                with self.subTest(channel=channel, helper=helper), patch.dict(os.environ, {
                        "REDUCTION_UPDATE_ROUTE_HELPER": helper,
                        "REDUCTION_UPDATE_ROUTE_CONFIG_SHA256": "a" * 64}), self.assertRaises(ValueError):
                    route_config(net)
            with patch.dict(os.environ, {"REDUCTION_UPDATE_ROUTE_HELPER": "/private/tools/publish-routes.py",
                                         "REDUCTION_UPDATE_ROUTE_CONFIG_SHA256": "a" * 64}):
                self.assertEqual(route_config(net)["helper"], "/private/tools/publish-routes.py")

    def test_account_entry_has_no_release_option(self):
        script = ROOT / "services/account/deploy/publish-proxy.py"
        result = subprocess.run([os.sys.executable, "-B", str(script), "--help"], capture_output=True, text=True)
        self.assertEqual(result.returncode, 0)
        self.assertNotIn("--sidecar-version", result.stdout)
        self.assertNotIn("--seal", result.stdout)


if __name__ == "__main__":
    unittest.main()
