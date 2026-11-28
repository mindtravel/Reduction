"""Exercise the production Caddy download fragment and publication transaction in isolation."""
from concurrent.futures import ThreadPoolExecutor
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import secrets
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
from android_transport import DownloadRouteUnavailable, Transport, published_root
from test_channel_promotion import candidate

ROOT = Path(__file__).resolve().parents[2]
FRAGMENT = ROOT / "services/account/deploy/Caddyfile.downloads"
DOC = "docs/dev/release-downloads.md"
_deployment_spec = importlib.util.spec_from_file_location("release_download_routes", ROOT / "services/account/deploy/release_downloads.py")
deployment = importlib.util.module_from_spec(_deployment_spec)
_deployment_spec.loader.exec_module(deployment)

def digest(data):
    return hashlib.sha256(data).hexdigest()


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
        imported = f" import {json.dumps(str(FRAGMENT))}\n" if downloads else ""
        imported += (
            " @legacyDownloads path /Reduction/manifest.json /Reduction/Reduction-v0.0.1.apk /Reduction/beta/manifest.json /Reduction/beta/Reduction-v0.0.1.apk /Reduction/beta/Reduction-Windows-x64-v0.0.1.zip /Reduction/beta/release-0.0.1.json /Reduction/beta/patch-1-2.bin\n"
            f' handle @legacyDownloads {{\n  root * {json.dumps(str(self.legacy))}\n'
            "  uri strip_prefix /Reduction\n  file_server\n }\n")
        imported += (
            " @legacyApks path_regexp legacyApks ^/Reduction/.*[.](apk|zip)$\n"
            f' handle @legacyApks {{\n  root * {json.dumps(str(self.legacy))}\n'
            "  uri strip_prefix /Reduction\n  file_server\n }\n")
        self.config.write_text(
            f"{{\n admin 127.0.0.1:{self.admin_port}\n auto_https disable_redirects\n skip_install_trust\n}}\n"
            f"https://localhost:{self.port} {{\n bind 127.0.0.1\n tls internal\n"
            + imported +
            ' handle /Reduction/account/fixture {\n  respond "account-unchanged"\n }\n'
            ' handle {\n  respond "missing" 404\n }\n}\n'
        )
        if downloads:
            deployment.initialize_public_root(str(self.public), str(self.legacy), self.config)

    def start(self):
        if not FRAGMENT.is_file():
            raise AssertionError(f"PUB01 production download configuration is missing: {FRAGMENT}")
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
    def __init__(self, server, root, channel, version, code, windows_bytes=b"windows"):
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
                                patch_bytes=b"synthetic patch payload", windows_bytes=windows_bytes)
        self.raw = (self.folder / "manifest.json").read_bytes()
        seal = json.loads((self.folder / "seal.json").read_text())
        seal["downloadProtocol"] = "reduction-public-downloads-v1"
        seal["publicRoot"] = str(server.public)
        (self.folder / "seal.json").write_text(json.dumps(seal))
        self.manifest = json.loads(self.raw)
        self.metadata_name = f"release-{version}.json"
        self.windows_name = f"Reduction-Windows-x64-v{version}.zip"
        self.names = [self.manifest["apk"], self.manifest["patch"]["apk"],
                      self.windows_name, self.metadata_name]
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

    def remote(self, command, capture=False):
        self.remote_calls += 1
        result = subprocess.run(["/bin/sh", "-c", command], check=True, capture_output=True)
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

    def public_download(self, name, digest, destination, *, expected_size=None):
        if self.corrupt_windows and name == self.windows_name:
            data = (self.public / name).read_bytes()
            (self.public / name).write_bytes(bytes([data[0] ^ 255]) + data[1:])
            self.corrupt_windows = False
        result = self.download(name, digest, destination, expected_size=expected_size)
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
    def test_public_projection_cannot_overlap_private_staging(self):
        with tempfile.TemporaryDirectory(prefix="release-layout-", dir="/tmp") as temporary:
            root = Path(temporary)
            root.chmod(0o755)
            legacy = root / "legacy"
            legacy.mkdir()
            config = root / "Caddyfile"
            config.write_text("fixture")
            host = SimpleNamespace(directory=str(legacy), channel="stable")
            private = Path(str(legacy) + ".staging")
            for public in (private, private / "published"):
                with self.subTest(root=str(public), entry="publisher"), \
                        patch.dict(os.environ, {"REDUCTION_UPDATE_PUBLIC_DIR": str(public)}):
                    with self.assertRaisesRegex(ValueError, "projection"):
                        published_root(host)
                with self.subTest(root=str(public), entry="deployment"):
                    with self.assertRaisesRegex(ValueError, "projection"):
                        deployment.initialize_public_root(str(public), str(legacy), config)

    def test_production_routes_and_documented_publication_edges(self):
        caddy = os.environ.get("REDUCTION_TEST_CADDY") or shutil.which("caddy")
        self.assertTrue(caddy and Path(caddy).is_file(),
                        "Set REDUCTION_TEST_CADDY to the actual Caddy binary")
        traces = []
        scenarios = [self.install_routes, self.random_versions, self.upload_resume, self.corrupt_windows,
                     self.readback_resume, self.competing_publishers, self.changed_seal, self.legacy_collision,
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

    def publication(self, server, root, channel="beta", offset=0):
        number = secrets.randbelow(100000) + 1000 + offset
        return Publication(server, root, channel, f"7.3.{number}", number)

    def install_routes(self, server, root):
        deployment = []
        public = server.seed("beta")
        hidden_metadata = public / "release-1.0.142.json"
        hidden_bytes = b"existing unpublished metadata"
        hidden_metadata.write_bytes(hidden_bytes)
        private_apk = public / (".release-" + "b" * 32) / "Reduction-v7.3.999.apk"
        private_apk.parent.mkdir()
        private_apk.write_bytes(b"unfinished private bytes")
        private_zip = private_apk.with_name("Reduction-Windows-x64-v7.3.999.zip")
        private_zip.write_bytes(b"unfinished private Windows bytes")
        private_urls = ["/Reduction/beta/" + file.parent.name + "/" + file.name for file in (private_apk, private_zip)]
        before = server.config.read_bytes()
        self.assertEqual(server.request("/Reduction/beta/manifest.json")[0], 200)
        self.assertEqual(server.request("/Reduction/beta/release-1.0.142.json")[0], 404)
        for private_url in private_urls:
            for method in ("GET", "HEAD"):
                self.assertEqual(server.request(private_url, method)[0], 200, "Legacy wildcard did not reproduce the private-stage exposure")
        publication = self.publication(server, root)
        with self.assertRaises((ValueError, subprocess.CalledProcessError)):
            publication.publish()
        self.assertEqual(publication.remote_calls, 0, "PUB10 missing fixed routes uploaded a candidate")
        self.assertFalse((publication.folder / "approved.json").exists())
        helper = ROOT / "services/account/deploy/release_downloads.py"
        args = [sys.executable, "-B", str(helper), "--config", server.config.name,
                "--site", f"https://localhost:{server.port}", "--public-root", str(server.public),
                "--legacy-root", str(server.legacy),
                "--caddy", server.caddy, "--admin", f"http://127.0.0.1:{server.admin_port}",
                "--expected-sha256", digest(before), "--evidence", str(root / "route-evidence")]
        def run_helper(command):
            result = subprocess.run(command, cwd=root, env=server.environment, capture_output=True)
            if result.returncode and os.environ.get("REDUCTION_RELEASE_TEST_EVIDENCE"):
                debug = Path(os.environ["REDUCTION_RELEASE_TEST_EVIDENCE"]).parent / "deployment-diagnostic"
                debug.mkdir(exist_ok=True)
                for proof in (root / "route-evidence").glob("*/*.json"):
                    shutil.copy2(proof, debug / proof.name)
            self.assertEqual(result.returncode, 0, result.stderr.decode())
            return json.loads(result.stdout)
        self.assertEqual(run_helper(args)["status"], "validated")
        self.assertEqual(server.config.read_bytes(), before)
        deployment.append({"event": "ROUTE01", "state": "Validated"})
        # A mixed old root cannot become the generic public file server.
        mixed_args = list(args)
        mixed_args[mixed_args.index("--public-root") + 1] = str(server.legacy)
        mixed = subprocess.run(mixed_args + ["--apply"], cwd=root, env=server.environment, capture_output=True)
        self.assertNotEqual(mixed.returncode, 0)
        self.assertEqual(server.config.read_bytes(), before)
        server.public.mkdir()
        unowned = server.public / "release-9.9.9.json"
        unowned.write_bytes(b"unapproved")
        mixed = subprocess.run(args + ["--apply"], cwd=root, env=server.environment, capture_output=True)
        self.assertNotEqual(mixed.returncode, 0)
        self.assertEqual(unowned.read_bytes(), b"unapproved")
        unowned.unlink()
        root.chmod(0o700)
        inaccessible = subprocess.run(args + ["--apply"], cwd=root, env=server.environment, capture_output=True)
        root.chmod(0o755)
        self.assertNotEqual(inaccessible.returncode, 0)
        self.assertIn(b"reader traversal", inaccessible.stderr)
        self.assertEqual(server.config.read_bytes(), before)
        failing_caddy = root / "caddy-fail-first-reload"
        failed_once = root / "reload-failure-injected"
        failing_caddy.write_text(f"#!{sys.executable}\n" +
            "import os,pathlib,sys\n" +
            f"marker=pathlib.Path({str(failed_once)!r})\n" +
            "if sys.argv[1]=='reload' and not marker.exists():\n marker.write_text('failed')\n sys.exit(19)\n" +
            f"os.execv({server.caddy!r},[{server.caddy!r},*sys.argv[1:]])\n")
        failing_caddy.chmod(0o700)
        failure_args = list(args)
        failure_args[failure_args.index("--caddy") + 1] = str(failing_caddy)
        with self.assertRaises(subprocess.CalledProcessError):
            subprocess.run(failure_args + ["--apply"], cwd=root, env=server.environment, check=True, capture_output=True)
        self.assertEqual(server.config.read_bytes(), before)
        self.assertEqual(server.request("/Reduction/beta/manifest.json")[0], 200)
        self.assertEqual(server.request("/Reduction/account/fixture")[2], b"account-unchanged")
        failed = [json.loads(path.read_text()) for path in (root / "route-evidence").glob("*/receipt.json")]
        self.assertTrue(any(row.get("rollback") == "confirmed" for row in failed))
        deployment.append({"event": "ROUTE02", "state": "Validated"})
        self.assertEqual(run_helper(args + ["--apply"])["status"], "applied")
        self.assertEqual(server.request("/Reduction/beta/release-1.0.142.json")[0], 404,
                         "Route installation exposed an existing unpublished artifact")
        self.assertEqual(hidden_metadata.read_bytes(), hidden_bytes)
        for private_url in private_urls:
            for suffix in (private_url, private_url.replace(".release-", "%2erelease-")):
                for method in ("GET", "HEAD"):
                    self.assertEqual(server.request(suffix, method)[0], 404)
        self.assertEqual(private_apk.read_bytes(), b"unfinished private bytes")
        for directory in (server.public.parent, server.public, server.public / "Reduction", server.public / "Reduction/beta"):
            self.assertTrue(directory.stat().st_mode & 0o001, str(directory))
        for descriptor in server.public.glob("**/downloads-contract.json"):
            self.assertTrue(descriptor.stat().st_mode & 0o004, str(descriptor))
        self.assertEqual(server.request("/Reduction/beta/manifest.json")[2], (public / "manifest.json").read_bytes())
        self.assertEqual(server.request("/Reduction/account/fixture")[2], b"account-unchanged")
        deployment.append({"event": "ROUTE03", "state": "Active"})
        after = server.config.read_bytes()
        args[args.index("--expected-sha256") + 1] = digest(after)
        redirected = list(args)
        redirected[redirected.index("--public-root") + 1] = str(root / "other projection")
        result = subprocess.run(redirected + ["--apply"], cwd=root, env=server.environment, capture_output=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(server.config.read_bytes(), after)
        self.assertEqual(run_helper(args + ["--apply"])["status"], "unchanged")
        self.assertEqual(server.config.read_bytes(), after)
        deployment.append({"event": "ROUTE04", "state": "Active"})
        args[args.index("--expected-sha256") + 1] = "0" * 64
        with self.assertRaises(subprocess.CalledProcessError):
            subprocess.run(args + ["--apply"], cwd=root, env=server.environment, check=True, capture_output=True)
        self.assertEqual(server.config.read_bytes(), after)
        deployment.append({"event": "ROUTE05", "state": "Active"})
        publication.publish()
        report = publication.evidence("route-preflight")
        report["deploymentRecords"] = deployment
        return [report]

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
                self.assertEqual(server.request(prefix + "Reduction-v0.0.1.apk")[2], old_bytes)
                traces.append(publication.evidence("random-" + channel))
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
        publication = Publication(server, root, "beta", "0.0.1", 2)
        seal_path = publication.folder / "seal.json"
        seal = json.loads(seal_path.read_bytes())
        del seal["downloadProtocol"]
        del seal["publicRoot"]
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
