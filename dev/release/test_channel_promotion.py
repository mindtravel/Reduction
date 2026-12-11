import json
import contextlib
import io
import sys
import tarfile
import os
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import shutil
import subprocess
import tempfile
import threading
import unittest
from unittest.mock import Mock, patch
from urllib.request import ProxyHandler, Request, build_opener

import build_once
import channels
from android_publish import save
from android_transport import Transport, parse_android_update_manifest, windows_release_name
from release_protocol import publication_manifest, ROUTE_TOOL_SOURCES
from channels import fingerprint, publish_sealed


class TestHost:
    host = "fixture"

    def __init__(self, channel):
        self.channel = channel
        self.directory = "/files" if channel == "stable" else "/files/beta"
        self.manifest_url = "https://example.test" + self.directory + "/manifest.json"
        self.live = None
        self.files = {}
        self.uploads = 0
        self.fail_readback = False

    def manifest_or_none(self):
        return (self.live, json.loads(self.live)) if self.live is not None else None

    def manifest(self):
        return self.manifest_or_none()

    def windows_release(self, raw, manifest):
        return manifest.get("windows")

    def upload(self, folder, baseline, raw, manifest, session, *, seal):
        actual = fingerprint(self.live) if self.live is not None else None
        if actual != baseline:
            raise ValueError("Channel moved")
        self.uploads += 1
        names = [manifest["apk"]]
        patch = manifest.get("patch") or {}
        if "apk" in patch:
            names.append(patch["apk"])
        if manifest.get("assetsZip"):
            names.append(manifest["assetsZip"])
        if "windows" in seal:
            name = windows_release_name(manifest)
            names.extend([json.loads((folder / name).read_bytes())["windows"]["zip"], name])
        for entry in (seal.get("publication") or {}).get("artifacts", []):
            if (entry.get("kind") != "manifest" and entry["name"] not in names
                    and (folder / entry["name"]).is_file()):
                names.append(entry["name"])
        for name in names:
            self.files[name] = (folder / name).read_bytes()
        self.live = raw

    def download(self, name, digest, destination, *, expected_size=None, context=None):
        if self.fail_readback:
            raise OSError("network")
        save(destination, self.files[name])


def candidate(parent, host, *, android_only=False, legacy=False, patch_bytes=None, version="1.2.3", code=19,
              windows_bytes=b"windows", assets_bytes=None):
    folder = parent / host.channel / version
    folder.mkdir(parents=True)
    apk, archive = f"Reduction-v{version}.apk", f"Reduction-Windows-x64-v{version}.zip"
    files = {apk: b"android"}
    if not android_only:
        files[archive] = windows_bytes
    patch_name = f"patch-{code-1}-{code}.bin"
    if patch_bytes is not None:
        files[patch_name] = patch_bytes
    for name, data in files.items():
        save(folder / name, data)
    m = dict(versionCode=code, versionName=version, apk=apk, sha256=fingerprint(files[apk]))
    if patch_bytes is not None:
        m["patch"] = dict(fromVersionCode=code-1, apk=patch_name, sha256=fingerprint(patch_bytes))
    if assets_bytes is not None:
        web = "web-assets-" + version + ".zip"
        save(folder / web, assets_bytes)
        m.update(assetsVersion=version, assetsZip=web, assetsSha256=fingerprint(assets_bytes), assetsMinVersionCode=1)
    origin = dict(channel=host.channel, manifestUrl=host.manifest_url, sourceVersion="7" * 64)
    windows = None if android_only else dict(zip=archive, sha256=fingerprint(files[archive]), size=len(files[archive]))
    if legacy:
        m.update(origin)
        if android_only:
            m["releasePlatforms"] = ["android"]
        else:
            m["windows"] = windows
    save(folder / "manifest.json", m)
    seal = dict(candidate="f" * 64, manifest=fingerprint((folder / "manifest.json").read_bytes()),
                channel=host.channel, version=version, code=code, url=host.manifest_url, source=origin["sourceVersion"],
                android=m["sha256"], host=host.host, directory=host.directory,
                baseline=fingerprint(host.live) if host.live is not None else None)
    concurrency = folder / channels.DEEPSEEK_CONCURRENCY_RECEIPT
    save(concurrency, dict(status="passed", childOverlapNs=250_000_000))
    seal["superAgentDeepSeekConcurrencySha256"] = fingerprint(concurrency.read_bytes())
    if android_only:
        seal["platforms"] = ["android"]
    else:
        seal["windows"] = windows["sha256"]
        if not legacy:
            metadata = folder / windows_release_name(m)
            save(metadata, dict(schema=1, versionName=m["versionName"], versionCode=m["versionCode"],
                                manifestSha256=seal["manifest"], windows=windows, **origin))
            seal["windowsMetadata"] = fingerprint(metadata.read_bytes())
    if not legacy:
        seal["publication"] = publication_manifest(host, folder, (folder / "manifest.json").read_bytes(), m, seal)
    save(folder / "seal.json", seal)
    return folder


class ChannelPromotion(unittest.TestCase):
    def setUp(self):
        self.enterContext(patch.dict(os.environ, {"REDUCTION_UPDATE_PUBLISH": ""}))

    def test_standard_publisher_accepts_a_seal_without_a_live_deepseek_receipt(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            save(root / "platform/windows/build.gradle.kts", b"standard layout")
            host = TestHost("beta")
            folder = candidate(root, host)
            seal = json.loads((folder / "seal.json").read_bytes())
            seal.pop("superAgentDeepSeekConcurrencySha256")
            seal["liveAcceptance"] = "not-run"
            save(folder / "seal.json", seal)
            (folder / channels.DEEPSEEK_CONCURRENCY_RECEIPT).unlink()
            verified = channels.publish_sealed(host, folder, lambda review, folder: "S-1-5-12345")
            self.assertEqual(verified["candidate"], seal["candidate"])
            self.assertEqual(host.uploads, 1)
            self.assertFalse((folder / channels.DEEPSEEK_CONCURRENCY_RECEIPT).exists())

    def test_promotion_rejects_a_changed_deepseek_receipt_before_approval(self):
        with tempfile.TemporaryDirectory() as temp:
            host = TestHost("beta")
            folder = candidate(Path(temp), host)
            receipt = folder / channels.DEEPSEEK_CONCURRENCY_RECEIPT
            save(receipt, dict(status="passed", childOverlapNs=250_000_000))
            seal = json.loads((folder / "seal.json").read_bytes())
            seal["superAgentDeepSeekConcurrencySha256"] = fingerprint(receipt.read_bytes())
            save(folder / "seal.json", seal)
            save(receipt, dict(status="passed", childOverlapNs=1))
            confirm = Mock()
            with self.assertRaisesRegex(ValueError, "Sealed SuperAgent DeepSeek concurrency receipt"):
                channels.publish_sealed(host, folder, confirm)
            confirm.assert_not_called()

    def check_public_reads_before_cutover(self, *, corrupt=False, unavailable=False, android_failure=None, windows_corrupt=False):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            public = root / "www"
            public.mkdir()
            pointer = public / "manifest.json"
            old = dict(versionCode=18, versionName="1.2.2", apk="Reduction-v1.2.2.apk",
                       sha256=fingerprint(b"old APK"))
            save(pointer, old)
            baseline = pointer.read_bytes()
            host = TestHost("stable")
            host.directory = str(public)
            host.live = baseline
            requests = []
            android_paths = ("/Reduction-v1.2.3.apk", "/patch-18-19.bin")

            class Handler(SimpleHTTPRequestHandler):
                def do_OPTIONS(self):
                    declared = {"/manifest.json", *android_paths, "/Reduction-Windows-x64-v1.2.3.zip", "/release-1.2.3.json"}
                    if self.path not in declared:
                        self.send_error(404)
                        return
                    self.send_response(405)
                    self.send_header("Allow", "GET, HEAD")
                    self.send_header("Content-Length", "0")
                    self.end_headers()

                def do_HEAD(self):
                    if unavailable and self.path == "/release-1.2.3.json":
                        self.send_error(405)
                    else:
                        super().do_HEAD()

                def do_GET(self):
                    if self.path in android_paths and not self.headers.get("X-Fixture-Origin"):
                        requests.append((self.path, self.headers.get("Range")))
                        if android_failure == (self.path, "206"):
                            data = (public / self.path.removeprefix("/")).read_bytes()
                            self.send_response(206)
                            self.send_header("Content-Length", str(len(data)))
                            self.send_header("Content-Range", f"bytes 0-{len(data)-1}/{len(data)}")
                            self.end_headers()
                            self.wfile.write(data)
                            return
                    if unavailable and self.path == "/release-1.2.3.json":
                        self.send_error(404)
                    else:
                        super().do_GET()

                def copyfile(self, source, output):
                    if windows_corrupt and self.path == "/Reduction-Windows-x64-v1.2.3.zip" and not self.headers.get("X-Fixture-Origin"):
                        data = source.read()
                        output.write(bytes([data[0] ^ 255]) + data[1:])
                        return
                    if android_failure and self.path == android_failure[0] and not self.headers.get("X-Fixture-Origin"):
                        data = source.read()
                        if android_failure[1] == "wrong":
                            output.write(bytes([data[0] ^ 255]) + data[1:])
                            return
                        if android_failure[1] == "truncated":
                            output.write(data[:-1])
                            return
                    if corrupt and self.path == "/release-1.2.3.json" and not self.headers.get("X-Fixture-Origin"):
                        # Keep the valid JSON and the length advertised by HEAD, but change its source digest.
                        output.write(source.read().replace(b"7" * 64, b"8" * 64, 1))
                    else:
                        super().copyfile(source, output)

                def log_message(self, *args):
                    pass

            handler = partial(Handler, directory=str(public))
            with ThreadingHTTPServer(("127.0.0.1", 0), handler) as server:
                host.manifest_url = f"http://127.0.0.1:{server.server_port}/manifest.json"
                stage = candidate(root, host, patch_bytes=b"synthetic patch")
                raw = (stage / "manifest.json").read_bytes()
                manifest = json.loads(raw)
                seal = json.loads((stage / "seal.json").read_bytes())
                sidecar = stage / windows_release_name(manifest)
                self.assertEqual(sidecar.read_bytes().count(b"7" * 64), 1)
                transport = Transport.__new__(Transport)
                transport.channel, transport.host, transport.manifest_url = host.channel, host.host, host.manifest_url
                transport.base_directory = transport.directory = host.directory
                transport.windows = False
                transport.public_curl = ["curl", "--proto", "=http", "--noproxy", "*", "--fail", "--silent", "--show-error"]
                transport.curl = transport.public_curl + ["-H", "X-Fixture-Origin: 1"]
                transport.upload_attempts = 1

                # Exercise the actual checksum checks and pointer rename in an isolated local publication root.
                def local_shell(command):
                    return subprocess.run(["/bin/sh", "-c", command], check=True, capture_output=True).stdout

                def local_copy(preflight, nonce, source, digest, *, immutable):
                    shutil.copyfile(source, Path(transport.staging_directory) / nonce / source.name)

                thread = threading.Thread(target=server.serve_forever, daemon=True)
                thread.start()
                try:
                    with patch.dict(os.environ, REDUCTION_UPDATE_VERIFY_PUBLIC="1"), \
                            patch.object(transport, "remote", local_shell), patch.object(transport, "stage_file", local_copy):
                        rejected = None
                        try:
                            transport.upload(stage, fingerprint(baseline), raw, manifest, "a" * 32, seal=seal)
                        except ValueError as error:
                            rejected = error
                    if unavailable:
                        self.assertEqual(pointer.read_bytes(), baseline)
                        self.assertIn("exact GET/HEAD", str(rejected))
                        self.assertIn("/release-1.2.3.json", str(rejected))
                        return
                    if windows_corrupt:
                        self.assertEqual(pointer.read_bytes(), baseline,
                                         "PUB04 same-length corrupt public Windows ZIP switched the manifest")
                        self.assertIsNotNone(rejected, "Corrupt public Windows ZIP must reject publication")
                        return
                    if android_failure:
                        failed_path, fault = android_failure
                        self.assertEqual(pointer.read_bytes(), baseline, "Unusable public Android GET switched the live manifest")
                        self.assertTrue((Path(transport.staging_directory) / (".release-" + "a" * 32) / "manifest.json").is_file())
                        self.assertEqual((public / failed_path.removeprefix("/")).read_bytes(),
                                         (stage / failed_path.removeprefix("/")).read_bytes())
                        self.assertEqual(requests, [(name, None) for name in android_paths[:android_paths.index(failed_path) + 1]])
                        self.assertIn("Public Android full download", str(rejected))
                        self.assertIn(failed_path.removeprefix("/"), str(rejected))
                        if fault == "206":
                            self.assertIn("206", str(rejected))
                        return
                    # Read the served fixture independently, including after a rejected publication.
                    public_client = build_opener(ProxyHandler({}))
                    url = host.manifest_url.removesuffix("manifest.json") + sidecar.name
                    with public_client.open(Request(url, method="HEAD"), timeout=3) as head:
                        self.assertEqual(head.status, 200)
                        self.assertEqual(int(head.headers["Content-Length"]), sidecar.stat().st_size)
                    with public_client.open(url, timeout=3) as body:
                        observed = body.read()
                        self.assertEqual(len(observed), sidecar.stat().st_size)
                        self.assertEqual(fingerprint(observed) != seal["windowsMetadata"], corrupt)
                    if corrupt:
                        self.assertEqual(pointer.read_bytes(), baseline, "Corrupt public GET switched the live manifest")
                        self.assertIsNotNone(rejected, "Corrupt public metadata must reject publication")
                    else:
                        self.assertIsNone(rejected)
                        self.assertEqual(pointer.read_bytes(), raw)
                        self.assertEqual(requests, [(name, None) for name in android_paths])
                finally:
                    server.shutdown()
                    thread.join()

    def test_matching_public_windows_metadata_allows_cutover(self):
        self.check_public_reads_before_cutover()

    def test_same_length_wrong_public_windows_metadata_preserves_previous_pointer(self):
        self.check_public_reads_before_cutover(corrupt=True)

    def test_same_length_wrong_public_windows_zip_preserves_previous_pointer(self):
        self.check_public_reads_before_cutover(windows_corrupt=True)

    def test_missing_metadata_route_preserves_pointer_and_names_the_exact_route_command(self):
        self.check_public_reads_before_cutover(unavailable=True)

    def test_android_full_get_failure_preserves_previous_pointer(self):
        for path in ("/Reduction-v1.2.3.apk", "/patch-18-19.bin"):
            for fault in ("wrong", "truncated", "206"):
                with self.subTest(path=path, fault=fault):
                    self.check_public_reads_before_cutover(android_failure=(path, fault))

    def test_historical_metadata_route_is_read_only_even_with_its_original_approval(self):
        with tempfile.TemporaryDirectory() as temp:
            stage = Path(temp)
            source = b'{"fixture":true}'
            name = "release-1.2.3.json"
            (stage / name).write_bytes(source)
            helper = stage / "publish-proxy.py"
            helper.write_text("raise AssertionError('historical helper must not execute')\n")
            t = Transport.__new__(Transport)
            t.channel, t.directory = "stable", "/var/www/Reduction"
            t.manifest_url = "https://ai.7-sunday.com/Reduction/manifest.json"
            t.windows, t.curl, t.upload_attempts = False, ["fixture-curl"], 1
            session = "9" * 32
            seal = {"version": "1.2.3", "windowsMetadata": fingerprint(source), "baseline": "b" * 64,
                    "metadataRoute": {"helper": str(helper), "configSha256": "c" * 64,
                                      "helperSha256": fingerprint(helper.read_bytes())}}
            missing = subprocess.CalledProcessError(22, "fixture-curl")
            with patch.object(t, "download"), patch.object(t, "remote") as remote:
                t.verify_metadata_before_switch(stage, name, fingerprint(source), seal, session)
                remote.assert_not_called()
            for approved in (False, True):
                if approved:
                    save(stage / "approved.json", {"review": seal, "transaction": session, "sid": "S-1-5-21"})
                original = helper.read_bytes()
                for status in (b"404", b"405"):
                    with self.subTest(approved=approved, status=status), patch.object(t, "download", side_effect=missing), \
                            patch("android_transport.subprocess.check_output", return_value=status), \
                            patch.object(t, "remote") as remote, self.assertRaisesRegex(ValueError, "Historical.*read-only"):
                        t.verify_metadata_before_switch(stage, name, fingerprint(source), seal, session)
                    remote.assert_not_called()
                    self.assertEqual(helper.read_bytes(), original)
            for status in (b"403", b"500"):
                with self.subTest(status=status), patch.object(t, "download", side_effect=missing), \
                        patch("android_transport.subprocess.check_output", return_value=status), \
                        patch.object(t, "remote") as remote, self.assertRaisesRegex(ValueError, "metadata HTTP"):
                    t.verify_metadata_before_switch(stage, name, fingerprint(source), seal, session)
                remote.assert_not_called()
            approval = (stage / "approved.json").read_bytes()
            helper.write_text(helper.read_text() + "# drift after sealing\n")
            with patch.object(t, "download", side_effect=missing), \
                    patch("android_transport.subprocess.check_output", return_value=b"404"), \
                    patch.object(t, "remote") as remote, self.assertRaisesRegex(ValueError, "Historical.*read-only"):
                t.verify_metadata_before_switch(stage, name, fingerprint(source), seal, session)
            remote.assert_not_called()
            self.assertEqual((stage / "approved.json").read_bytes(), approval)

    def test_readback_context_uses_a_fresh_epoch_for_reverification(self):
        with tempfile.TemporaryDirectory() as temp:
            host = TestHost("beta")
            folder = candidate(Path(temp), host)
            contexts = []
            original = host.download

            def capture(name, digest, destination, *, expected_size=None, context=None):
                contexts.append(context)
                return original(name, digest, destination, expected_size=expected_size, context=context)

            host.download = capture
            publish_sealed(host, folder, lambda *args: "S-1-5-12345")
            first = [context for context in contexts if context is not None]
            self.assertTrue(first)
            contexts.clear()
            publish_sealed(host, folder, lambda *args: self.fail("Readback must not request write approval"))
            second = [context for context in contexts if context is not None]
            self.assertTrue(second)
            self.assertEqual({context.transaction for context in first + second},
                             {first[0].transaction})
            self.assertFalse({context.epoch for context in first} & {context.epoch for context in second})
            self.assertNotEqual({context.purpose for context in first},
                                {context.purpose for context in second})

    def test_reverification_requires_public_bytes_and_keeps_the_last_good_receipt(self):
        with tempfile.TemporaryDirectory() as temp:
            host = TestHost("beta")
            folder = candidate(Path(temp), host)
            publish_sealed(host, folder, lambda *args: "S-1-5-12345")
            receipt = (folder / "verified.json").read_bytes()
            latest = (folder.parent / "latest.json").read_bytes()
            previous_files = {p.name: p.read_bytes() for p in (folder / "readback").iterdir()}
            transport = Transport.__new__(Transport)
            transport.manifest_url = host.manifest_url
            def missing(name):
                raise OSError("Public file missing: " + name)
            transport.length = missing
            with patch.object(host, "download", transport.download), self.assertRaisesRegex(OSError, "Public file missing"):
                publish_sealed(host, folder, lambda *args: self.fail("Readback must not request write approval"))
            self.assertEqual((folder / "verified.json").read_bytes(), receipt)
            self.assertEqual((folder.parent / "latest.json").read_bytes(), latest)
            self.assertEqual({p.name: p.read_bytes() for p in (folder / "readback").iterdir()}, previous_files)
            self.assertEqual(host.uploads, 1)

    def test_prepare_only_reuses_a_verified_copy_of_the_current_public_apk(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            host = TestHost("stable")
            host.live = b'{"versionCode":18}'
            folder = candidate(root, host)
            receipt = publish_sealed(host, folder, lambda *args: "S-1-5-12345")
            raw, old = host.manifest()
            cached = folder / "readback" / old["apk"]
            destination = root / old["apk"]
            expected = host.files[old["apk"]]
            for case in ("valid", "corrupt", "missing", "symlink", "directory", "bad-json", "missing-receipt",
                         "manifest", "version", "code", "channel", "url"):
                with self.subTest(case=case), patch.object(channels, "STATE", root), \
                        patch.object(host, "download", wraps=host.download) as download:
                    record = dict(receipt)
                    if case in ("version", "code", "channel", "url"):
                        record[case] = {"version": "1.2.2", "code": 18, "channel": "beta", "url": "https://elsewhere.test"}[case]
                    save(folder / "verified.json", record)
                    if case == "missing-receipt":
                        (folder / "verified.json").unlink()
                    if case == "bad-json":
                        (folder / "verified.json").write_bytes(b"{")
                    if cached.is_dir():
                        cached.rmdir()
                    else:
                        cached.unlink(missing_ok=True)
                    if case == "directory":
                        cached.mkdir()
                    elif case == "symlink":
                        cached.symlink_to(folder / old["apk"])
                    elif case != "missing":
                        cached.write_bytes(b"changed" if case == "corrupt" else expected)
                    # A new wire manifest may retain the old APK, version and URL.
                    digest = fingerprint(raw + b" " if case == "manifest" else raw)
                    channels.prepare_baseline_apk(host, old, digest, destination)
                    if case == "valid":
                        download.assert_not_called()
                        self.assertFalse(destination.samefile(cached))
                    else:
                        download.assert_called_once_with(old["apk"], old["sha256"], destination)
                    self.assertEqual(destination.read_bytes(), expected)
                    destination.unlink()

    def prepare_minimum_fixture(self, root, floor, expected, reservation=None, live=True, distribution=None):
        """Exercise the production prepare orchestrator; only platform builds and public transport are fixtures."""
        host = TestHost("beta")
        old = dict(versionName="1.0.151", versionCode=157, apk="Reduction-v1.0.151.apk",
                   sha256=fingerprint(b"public baseline APK"))
        host.files[old["apk"]] = b"public baseline APK"
        host.live = json.dumps(old).encode()
        identity, source = "f" * 64, "7" * 64
        internal = root / "internal" / identity
        internal.mkdir(parents=True)
        archive = internal / "source.tar"
        with tarfile.open(archive, "w") as frozen:
            for name in ("platform/windows/build.gradle.kts", "dev/release/android_publish.py",
                         "dev/release/run-windows-candidate.ps1"):
                content = ("frozen fixture " + name).encode()
                info = tarfile.TarInfo(name)
                info.size = len(content)
                frozen.addfile(info, io.BytesIO(content))
        record = dict(candidate=identity, sourceTarSha256=fingerprint(archive.read_bytes()),
                      sourceVersion=source, versionCode=209)
        if distribution == "matching":
            built = root / "fixture-distribution" / "lib"
            built.mkdir(parents=True)
            (built / "desktop.jar").write_bytes(b"fixture desktop distribution")
            record["desktopDistribution"] = build_once.retain_distribution(
                internal, root / "fixture-distribution", identity)
        elif distribution == "other":
            record["desktopDistribution"] = {"name": build_once.DISTRIBUTION,
                                             "sha256": "0" * 64, "sourceId": "0" * 64}
        save(internal / "candidate.json", record)
        if reservation is not None:
            candidate(root, host, version="1.0.152", code=reservation)
        allocated = []
        commands = []

        def prepare_android(command, **kwargs):
            commands.append(list(command))
            code = int(command[command.index("--code") + 1])
            allocated.append(code)
            self.assertEqual(code, expected)
            self.assertEqual(Path(command[command.index("--gate-receipt") + 1]), internal / "candidate.json")
            baseline = Path(command[command.index("--baseline") + 1])
            self.assertEqual((baseline / "manifest.json").read_bytes(), host.live)
            self.assertEqual((baseline / old["apk"]).read_bytes(), host.files[old["apk"]])
            output = Path(command[command.index("--output") + 1])
            apk = output / "Reduction-v1.0.153.apk"
            save(apk, f"fixture Android code {code}".encode())
            delta = output / f"patch-157-{code}.bin"
            save(delta, f"fixture patch 157 to {code}".encode())
            m = dict(versionName="1.0.153", versionCode=code, apk=apk.name, sha256=fingerprint(apk.read_bytes()),
                     channel="beta", manifestUrl=host.manifest_url, sourceVersion=source,
                     patch=dict(fromVersionCode=157, apk=delta.name, sha256=fingerprint(delta.read_bytes())))
            save(output / "manifest.json", m)
            receipt = dict(channel="beta", manifestUrl=host.manifest_url,
                 sourceVersion=source, apkSha256=m["sha256"],
                 manifestSha256=fingerprint((output / "manifest.json").read_bytes()),
                 baselineManifestSha256=fingerprint(host.live),
                 liveAcceptance="passed" if live else "not-run")
            if live:
                concurrency = output / channels.DEEPSEEK_CONCURRENCY_RECEIPT
                save(concurrency, dict(status="passed", childOverlapNs=250_000_000))
                receipt["superAgentDeepSeekConcurrencySha256"] = fingerprint(concurrency.read_bytes())
            save(output / "android-receipt.json", receipt)

        def prepare_windows(frozen, distribution, output, version, channel, source_version, keep=None):
            self.assertEqual((frozen / "dev/release/android_publish.py").read_bytes(),
                             b"frozen fixture dev/release/android_publish.py")
            self.assertEqual(source_version, source)
            self.assertEqual((version, channel), ("1.0.153", "beta"))
            if distribution == "matching":
                self.assertEqual((frozen / "platform/windows/build/install/reduction/lib/desktop.jar").read_bytes(),
                                 b"fixture desktop distribution")
            result = output / "Reduction-Windows-x64-v1.0.153.zip"
            save(result, b"fixture Windows package")
            return result

        with patch.object(channels, "STATE", root), \
                patch.dict(os.environ, {"REDUCTION_UPDATE_ROUTE_HELPER": "", "REDUCTION_UPDATE_ROUTE_CONFIG_SHA256": ""}), \
                patch("internal_build.materialize_inputs"), \
                patch.object(channels.subprocess, "run", side_effect=prepare_android), \
                patch("windows_candidate.build_windows", side_effect=prepare_windows):
            folder = channels.prepare_candidate(host, "1.0.153", identity, minimum_version_code=floor)
        self.assertEqual(allocated, [expected])
        self.last_prepare_commands = commands
        public = parse_android_update_manifest((folder / "manifest.json").read_bytes())
        seal = json.loads((folder / "seal.json").read_bytes())
        windows = json.loads((folder / "release-1.0.153.json").read_bytes())
        self.assertEqual(public["versionCode"], expected)
        self.assertEqual(public["patch"]["fromVersionCode"], 157)
        self.assertEqual((seal["code"], windows["versionCode"]), (expected, expected))
        self.assertEqual(windows["manifestSha256"], fingerprint((folder / "manifest.json").read_bytes()))
        self.assertEqual(seal["candidate"], identity)
        self.assertEqual(host.uploads, 0)
        if reservation is None:
            # Local installation of code158 is represented by the explicit floor, never by a fabricated seal.
            self.assertFalse((root / "beta/1.0.152/seal.json").exists())
        return folder

    def test_prepare_explicit_minimum_avoids_a_locally_installed_unpublished_code(self):
        with tempfile.TemporaryDirectory() as temp:
            self.prepare_minimum_fixture(Path(temp), 159, 159)

    def test_prepare_omitted_or_lower_minimum_preserves_existing_allocation_and_accepts_android_max(self):
        for floor, expected in ((None, 158), (1, 158), (2**31 - 1, 2**31 - 1)):
            with self.subTest(floor=floor), tempfile.TemporaryDirectory() as temp:
                self.prepare_minimum_fixture(Path(temp), floor, expected)

    def test_prepare_minimum_cannot_undercut_a_real_channel_seal(self):
        with tempfile.TemporaryDirectory() as temp:
            self.prepare_minimum_fixture(Path(temp), 159, 162, reservation=161)

    def test_ic17_prepare_reuses_a_sealed_desktop_distribution_for_the_same_source(self):
        with tempfile.TemporaryDirectory() as temp:
            self.prepare_minimum_fixture(Path(temp), 159, 159, distribution="matching")
        command = self.last_prepare_commands[0]
        self.assertIn("--reuse-desktop-distribution", command)

    def test_ic18_prepare_does_not_reuse_a_distribution_from_another_source_id(self):
        with tempfile.TemporaryDirectory() as temp:
            self.prepare_minimum_fixture(Path(temp), 159, 159, distribution="other")
        command = self.last_prepare_commands[0]
        self.assertNotIn("--reuse-desktop-distribution", command)

    def test_prepare_records_not_run_and_still_promotes_without_a_live_receipt(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            folder = self.prepare_minimum_fixture(root, 159, 159, live=False)
            seal = json.loads((folder / "seal.json").read_bytes())
            self.assertEqual(seal["liveAcceptance"], "not-run")
            self.assertNotIn("superAgentDeepSeekConcurrencySha256", seal)
            self.assertFalse((folder / channels.DEEPSEEK_CONCURRENCY_RECEIPT).exists())
            host = TestHost("beta")
            old = dict(versionName="1.0.151", versionCode=157, apk="Reduction-v1.0.151.apk",
                       sha256=fingerprint(b"public baseline APK"))
            host.live = json.dumps(old).encode()
            host.verify_download_route = lambda seal: None
            # Promotion reads the same candidate without requiring live model evidence.
            verified = channels.publish_sealed(host, folder, lambda review, folder: "S-1-5-12345")
            self.assertEqual(verified["candidate"], seal["candidate"])

    def test_prepare_seals_android_and_windows_from_the_same_local_build(self):
        with tempfile.TemporaryDirectory() as temp:
            folder = self.prepare_minimum_fixture(Path(temp), 159, 159)
            seal = json.loads((folder / "seal.json").read_bytes())
            manifest = parse_android_update_manifest((folder / "manifest.json").read_bytes())
            apk = folder / manifest["apk"]
            metadata = json.loads((folder / windows_release_name(manifest)).read_bytes())
            package = folder / metadata["windows"]["zip"]
            self.assertTrue(apk.is_file() and package.is_file())
            self.assertEqual(manifest["sha256"], fingerprint(apk.read_bytes()))
            self.assertEqual(seal["android"], fingerprint(apk.read_bytes()))
            self.assertEqual(metadata["windows"]["sha256"], fingerprint(package.read_bytes()))
            self.assertEqual(seal["windows"], fingerprint(package.read_bytes()))
            published = {entry["name"] for entry in seal["publication"]["artifacts"]}
            self.assertIn(apk.name, published)
            self.assertIn(package.name, published)
            self.assertIn(windows_release_name(manifest), published)

    def test_existing_seal_below_explicit_minimum_is_never_rewritten(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            host = TestHost("beta")
            folder = candidate(root, host, version="1.0.153", code=159)
            before = {p.relative_to(folder).as_posix(): p.read_bytes() for p in folder.rglob("*") if p.is_file()}
            with patch.object(channels, "STATE", root), \
                    patch.object(channels, "baseline", side_effect=AssertionError("No network for an existing seal")), \
                    patch.object(channels.subprocess, "run", side_effect=AssertionError("No rebuild for an existing seal")):
                for floor in (None, 158, 159):
                    self.assertEqual(channels.prepare_candidate(host, "1.0.153", "f" * 64,
                                                               minimum_version_code=floor), folder)
                with self.assertRaisesRegex(ValueError, "below.*minimum"):
                    channels.prepare_candidate(host, "1.0.153", "f" * 64, minimum_version_code=160)
            self.assertEqual({p.relative_to(folder).as_posix(): p.read_bytes() for p in folder.rglob("*") if p.is_file()}, before)

    def test_invalid_minimum_is_rejected_before_candidate_or_network_work(self):
        for floor in (0, -1, 2**31, True, 159.0, "159", [], {}):
            with self.subTest(floor=floor), tempfile.TemporaryDirectory() as temp:
                root = Path(temp)
                with patch.object(channels, "STATE", root), \
                        patch.object(channels, "baseline", side_effect=AssertionError("No network for invalid floor")), \
                        self.assertRaisesRegex(ValueError, "minimum version code"):
                    channels.prepare_candidate(TestHost("beta"), "1.0.153", "f" * 64, minimum_version_code=floor)
                self.assertEqual(list(root.iterdir()), [])

    def test_cli_minimum_is_strict_and_forwarded_for_prepare_and_promote(self):
        for action in ("prepare", "promote"):
            with self.subTest(action=action), tempfile.TemporaryDirectory() as temp:
                state = Path(temp)
                with patch.object(channels, "STATE", state), \
                        patch.object(channels, "Transport", return_value=TestHost("beta")), \
                        patch.object(channels, "prepare_candidate", return_value=state / "beta/1.0.153") as prepare, \
                        patch.object(channels, "publish_sealed", return_value={"code": 159}), \
                        patch.object(channels, "locked", return_value=contextlib.nullcontext()), \
                        patch.object(channels.os, "umask"), contextlib.redirect_stdout(io.StringIO()), \
                        patch.object(sys, "argv", ["channels.py", action, "beta", "1.0.153", "--candidate", "f"*64,
                                                  "--minimum-version-code", "159"]):
                    channels.main()
                self.assertEqual(prepare.call_args.kwargs["minimum_version_code"], 159)
                self.assertIs(type(prepare.call_args.kwargs["minimum_version_code"]), int)
        for value in ("0", "-1", "+159", "0159", "159.0", "1e3", "True", " 159 ", str(2**31)):
            with self.subTest(value=value), tempfile.TemporaryDirectory() as temp:
                state = Path(temp) / "must-not-be-created"
                with patch.object(channels, "STATE", state), patch.object(channels, "Transport") as transport, \
                        contextlib.redirect_stderr(io.StringIO()), \
                        patch.object(sys, "argv", ["channels.py", "prepare", "beta", "1.0.153", "--minimum-version-code", value]), \
                        self.assertRaises(SystemExit) as rejected:
                    channels.main()
                self.assertEqual(rejected.exception.code, 2)
                transport.assert_not_called()
                self.assertFalse(state.exists())

    def test_reuse_checks_the_bytes_of_a_modern_seal(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            host = TestHost("beta")
            folder = candidate(root, host)
            seal = json.loads((folder/"seal.json").read_bytes())
            raw = (folder/"manifest.json").read_bytes()
            manifest = json.loads(raw)
            seal["publication"] = publication_manifest(host, folder, raw, manifest, seal)
            save(folder / "seal.json", seal)
            apk = folder / manifest["apk"]
            original = apk.read_bytes()
            apk.write_bytes(bytes([original[0] ^ 1]) + original[1:])
            with patch.object(channels, "STATE", root), self.assertRaisesRegex(ValueError, "Candidate bytes changed"):
                channels.prepare_candidate(host, seal["version"], seal["candidate"])

    def test_existing_seal_keeps_its_version_code(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            host = TestHost("stable")
            folder = candidate(root, host)
            existing = (folder / "seal.json").read_bytes()
            save(root / "stable/1.2.4/seal.json", dict(channel="stable", version="1.2.4", code=20))
            with patch.object(channels, "STATE", root), patch.object(channels, "baseline",
                    side_effect=AssertionError("Existing seals do not allocate a new code")):
                self.assertEqual(channels.prepare_candidate(host, "1.2.3", "f" * 64), folder)
            self.assertEqual((folder / "seal.json").read_bytes(), existing)

    def test_version_code_reservations_are_channel_local(self):
        with tempfile.TemporaryDirectory() as temp, patch.object(channels, "STATE", Path(temp)):
            host = TestHost("beta")
            self.assertEqual(channels.next_version_code(host, 182), 182)
            save(Path(temp) / "stable/1.0.142/seal.json", dict(channel="stable", version="1.0.142", code=200))
            beta = Path(temp) / "beta/1.0.142/seal.json"
            save(beta, dict(channel="beta", version="1.0.142", code=182))
            self.assertEqual(channels.next_version_code(host, 182), 183)
            self.assertEqual(channels.next_version_code(host, 184), 184)
            save(beta, dict(channel="beta", version="1.0.142", code=True))
            with self.assertRaisesRegex(ValueError, "Invalid release reservation"):
                channels.next_version_code(host, 182)

    def test_removed_trial_seal_is_rejected_with_a_clear_message(self):
        with tempfile.TemporaryDirectory() as temp, patch.object(channels, "STATE", Path(temp)):
            save(Path(temp) / "trial/1.0.142/seal.json",
                 dict(channel="trial", version="1.0.142", code=182))
            with self.assertRaisesRegex(ValueError, "trial release channel has been removed"):
                channels.next_version_code(TestHost("beta"), 182)

    def test_version_code_allocation_skips_codes_already_sealed_in_another_channel(self):
        with tempfile.TemporaryDirectory() as temp, patch.object(channels, "STATE", Path(temp)):
            host = TestHost("beta")
            save(Path(temp) / "stable/1.0.140/seal.json", dict(channel="stable", version="1.0.140", code=182))
            self.assertEqual(channels.next_version_code(host, 182), 183)
            save(Path(temp) / "stable/1.0.141/seal.json", dict(channel="stable", version="1.0.141", code=183))
            self.assertEqual(channels.next_version_code(host, 182), 184)
            self.assertEqual(channels.next_version_code(host, 190), 190)

    def test_existing_seal_rejects_a_code_already_sealed_in_another_channel(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            host = TestHost("beta")
            folder = candidate(root, host, code=19)
            before = (folder / "seal.json").read_bytes()
            save(root / "stable/1.0.150/seal.json",
                 dict(channel="stable", version="1.0.150", code=19))
            with patch.object(channels, "STATE", root), \
                    patch.object(channels, "baseline", side_effect=AssertionError("No network for a rejected seal")), \
                    patch.object(channels.subprocess, "run", side_effect=AssertionError("No rebuild for a rejected seal")):
                with self.assertRaisesRegex(ValueError, "same version code cannot appear in two channels"):
                    channels.prepare_candidate(host, "1.2.3", "f" * 64)
            self.assertEqual((folder / "seal.json").read_bytes(), before)

    def test_prepare_projects_signed_candidate_into_an_android_compatible_public_manifest(self):
        for channel, android_only in (("stable", True), ("stable", False), ("beta", False)):
            with self.subTest(channel=channel, android_only=android_only), tempfile.TemporaryDirectory() as temp:
                root = Path(temp)
                host = TestHost(channel)
                if channel == "stable":
                    host.manifest_url = "https://ai.7-sunday.com/Reduction/manifest.json"
                    host.directory = "/var/www/Reduction"
                host.files["Reduction-v1.2.2.apk"] = b"previous APK"
                old = dict(versionName="1.2.2", versionCode=18, apk="Reduction-v1.2.2.apk",
                           sha256=fingerprint(host.files["Reduction-v1.2.2.apk"]))
                host.live = json.dumps(old).encode()
                candidate_id, source = "f" * 64, "7" * 64
                save(root / "internal" / candidate_id / "candidate.json",
                     dict(candidate=candidate_id, sourceTarSha256="a" * 64, sourceVersion=source))
                save(root / channel / "1.2.3/seal.json", dict(channel=channel, version="1.2.3", code=19))

                def prepare_android(command, **kwargs):
                    self.assertEqual(command[command.index("--code") + 1], "20")
                    baseline_dir = Path(command[command.index("--baseline") + 1])
                    self.assertEqual((baseline_dir / "manifest.json").read_bytes(), host.live)
                    self.assertEqual((baseline_dir / old["apk"]).read_bytes(), host.files[old["apk"]])
                    output = Path(command[command.index("--output") + 1])
                    apk = output / "Reduction-v1.2.4.apk"
                    save(apk, b"signed APK")
                    delta = output / "patch-18-20.bin"
                    save(delta, b"signed APK patch")
                    m = dict(versionName="1.2.4", versionCode=20, apk=apk.name, sha256=fingerprint(apk.read_bytes()),
                             channel=channel, manifestUrl=host.manifest_url, sourceVersion=source,
                             patch=dict(fromVersionCode=18, apk=delta.name, sha256=fingerprint(delta.read_bytes())))
                    private = output / "manifest.json"
                    save(private, m)
                    concurrency = output / channels.DEEPSEEK_CONCURRENCY_RECEIPT
                    save(concurrency, dict(status="passed", childOverlapNs=250_000_000))
                    save(output / "android-receipt.json", dict(channel=channel, manifestUrl=host.manifest_url,
                         sourceVersion=source, apkSha256=m["sha256"], manifestSha256=fingerprint(private.read_bytes()),
                         superAgentDeepSeekConcurrencySha256=fingerprint(concurrency.read_bytes()),
                         baselineManifestSha256=fingerprint(host.live)))

                def prepare_windows(frozen, distribution, output, version, channel, source_version, keep=None):
                    self.assertEqual(distribution, frozen / "platform/windows/build/install/reduction")
                    result = output / f"Reduction-Windows-x64-v{version}.zip"
                    save(result, b"signed Windows ZIP")
                    return result

                route_env = {"REDUCTION_UPDATE_ROUTE_HELPER": "/private/fixture/publish-routes.py",
                             "REDUCTION_UPDATE_ROUTE_CONFIG_SHA256": "6" * 64}
                def unpack_fixture(archive, src, expected):
                    save(src / "platform/windows/build.gradle.kts", b"frozen standard layout")
                    for name, relative in ROUTE_TOOL_SOURCES.items():
                        save(src / relative, ("frozen " + name).encode())
                    save(src / "dev/release/android_publish.py", b"frozen current recipe")
                    save(src / "dev/release/run-windows-candidate.ps1", b"frozen current Windows recipe")
                with patch.dict(os.environ, route_env), patch.object(channels, "STATE", root), \
                        patch.object(channels, "unpack_source", unpack_fixture), \
                        patch("internal_build.materialize_inputs"), patch.object(channels.subprocess, "run", prepare_android), \
                        patch("windows_candidate.build_windows", prepare_windows):
                    folder = channels.prepare_candidate(host, "1.2.4", candidate_id, android_only)
                raw = (folder / "manifest.json").read_bytes()
                wire = parse_android_update_manifest(raw)
                self.assertEqual(wire["versionCode"], 20)
                self.assertEqual(wire["patch"]["fromVersionCode"], 18)
                seal = json.loads((folder / "seal.json").read_bytes())
                self.assertEqual(seal["source"], source)
                self.assertEqual(seal["superAgentDeepSeekConcurrencySha256"],
                                 fingerprint((folder / channels.DEEPSEEK_CONCURRENCY_RECEIPT).read_bytes()))
                self.assertEqual(seal["downloadProtocol"], "reduction-public-downloads-v1")
                self.assertEqual(seal["manifest"], fingerprint(raw))
                metadata = folder / windows_release_name(wire)
                self.assertEqual(metadata.is_file(), not android_only)
                self.assertNotIn("metadataRoute", seal)
                self.assertEqual(seal["routeUpdate"], {"schema": 1,
                    "helper": route_env["REDUCTION_UPDATE_ROUTE_HELPER"], "configSha256": "6" * 64,
                    "tools": {name: fingerprint(("frozen " + name).encode()) for name in ROUTE_TOOL_SOURCES}})
                self.assertEqual(seal["publication"], publication_manifest(host, folder, raw, wire, seal))
                if not android_only:
                    self.assertEqual(seal["windowsMetadata"], fingerprint(metadata.read_bytes()))
                    self.assertEqual(json.loads(metadata.read_bytes())["manifestSha256"], seal["manifest"])


    def test_new_preparation_does_not_execute_historical_tool_paths(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            host = TestHost("beta")
            old = dict(versionName="1.2.2", versionCode=18, apk="Reduction-v1.2.2.apk", sha256=fingerprint(b"old"))
            host.live = json.dumps(old).encode()
            identity = "f" * 64
            saved_source = root / "internal" / identity / "source.tar"
            save(saved_source, b"historical archive bytes")
            save(saved_source.parent / "candidate.json", dict(candidate=identity, sourceTarSha256=fingerprint(saved_source.read_bytes()),
                                                             sourceVersion="7" * 64, versionCode=18))
            def unpack(archive, target, expected):
                self.assertEqual(archive.read_bytes(), b"historical archive bytes")
                save(target / "tools/release/android_publish.py", b"historical tool must not execute")
            with patch.object(channels, "STATE", root), patch.object(channels, "unpack_source", unpack), \
                    patch("internal_build.materialize_inputs") as materialize, \
                    patch.object(channels.subprocess, "run") as run, \
                    self.assertRaisesRegex(ValueError, "current frozen release layout"):
                channels.prepare_candidate(host, "1.2.3", identity)
            materialize.assert_not_called()
            run.assert_not_called()
            self.assertEqual(saved_source.read_bytes(), b"historical archive bytes")
            self.assertFalse((root / "beta/1.2.3").exists())

    def test_android_only_scope_is_reviewed_and_verified_independently(self):
        with tempfile.TemporaryDirectory() as temp:
            stable = TestHost("stable")
            stable.live = b'{"versionCode":18}'
            folder = candidate(Path(temp), stable, android_only=True)
            def confirm(review, folder):
                self.assertEqual(review["platforms"], ["android"])
                self.assertNotIn("windows", review)
                return "S-1-5-12345"
            verified = publish_sealed(stable, folder, confirm)
            manifest = parse_android_update_manifest(stable.live)
            self.assertEqual(verified["platforms"], ["android"])
            self.assertEqual(set(stable.files), {manifest["apk"]})

    def test_legacy_metadata_can_only_be_read_back_after_cutover_and_approval(self):
        for channel, android_only in (("stable", True), ("beta", False)):
            with self.subTest(channel=channel), tempfile.TemporaryDirectory() as temp:
                host = TestHost(channel)
                if android_only:
                    host.live = b'{"versionCode":18}'
                folder = candidate(Path(temp), host, android_only=android_only, legacy=True)
                deny = lambda *args: self.fail("An old sealed manifest must never request a new approval")
                with self.assertRaisesRegex(ValueError, "Historical seals.*read-only"):
                    publish_sealed(host, folder, deny)
                raw = (folder / "manifest.json").read_bytes()
                host.live = raw
                with self.assertRaisesRegex(ValueError, "Historical seals require their original approval"):
                    publish_sealed(host, folder, deny)
                seal = json.loads((folder / "seal.json").read_bytes())
                save(folder / "approved.json", dict(review=seal, sid="S-1-5-12345", transaction="3" * 32))
                host.files = {path.name: path.read_bytes() for path in folder.iterdir() if path.suffix in {".apk", ".zip"}}
                self.assertEqual(publish_sealed(host, folder, deny)["manifest"], fingerprint(raw))
                self.assertEqual(host.uploads, 0)

    def test_decline_is_private_and_both_channels_need_separate_consent(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            beta = TestHost("beta")
            b = candidate(root, beta)
            def deny(*args):
                raise ValueError("declined")
            with self.assertRaisesRegex(ValueError, "declined"):
                publish_sealed(beta, b, deny)
            self.assertIsNone(beta.live)
            self.assertFalse((b / "approved.json").exists())
            shown = []
            def yes(review, folder):
                shown.append((review["channel"], review["android"], review["windows"]))
                return "S-1-5-12345"
            publish_sealed(beta, b, yes)
            self.assertEqual(parse_android_update_manifest(beta.live)["versionName"], "1.2.3")
            self.assertIn("release-1.2.3.json", beta.files)
            stable = TestHost("stable")
            stable.live = b'{"versionCode":18}'
            s = candidate(root, stable)
            with self.assertRaisesRegex(ValueError, "declined"):
                publish_sealed(stable, s, deny)
            self.assertEqual(stable.uploads, 0)
            publish_sealed(stable, s, yes)
            self.assertEqual([v[0] for v in shown], ["beta", "stable"])
            self.assertEqual(stable.uploads, 1)
            self.assertEqual(beta.uploads, 1)

    def test_timeout_after_cutover_only_resumes_readback_and_changed_candidate_fails(self):
        with tempfile.TemporaryDirectory() as temp:
            host = TestHost("beta")
            folder = candidate(Path(temp), host)
            host.fail_readback = True
            with self.assertRaisesRegex(OSError, "network"):
                publish_sealed(host, folder, lambda *args: "S-1-5-12345")
            self.assertFalse((folder / "verified.json").exists())
            host.fail_readback = False
            record = publish_sealed(host, folder, lambda *args: self.fail("Already approved"))
            self.assertEqual(record["manifest"], fingerprint(host.live))
            self.assertEqual(host.uploads, 1)
            (folder / json.loads(host.live)["apk"]).write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "bytes changed"):
                publish_sealed(host, folder, lambda *args: self.fail("Changed artifact"))

    def test_different_baseline_destination_or_review_cannot_be_reused(self):
        with tempfile.TemporaryDirectory() as temp:
            host = TestHost("beta")
            folder = candidate(Path(temp), host)
            host.live = b'{"versionCode":20}'
            with self.assertRaisesRegex(ValueError, "baseline moved"):
                publish_sealed(host, folder, lambda *args: self.fail("Stale version"))
            host.live = None
            save(folder / "approved.json", dict(review={"channel": "stable"}, sid="S-1-5-12345"))
            with self.assertRaisesRegex(ValueError, "Approval belongs"):
                publish_sealed(host, folder, lambda *args: self.fail("Foreign approval"))
            host.directory += "/different"
            with self.assertRaisesRegex(ValueError, "destination changed"):
                publish_sealed(host, folder, lambda *args: self.fail("Redirected"))
            self.assertEqual(host.uploads, 0)

    def test_receipt_on_disk_cannot_authorize_a_write_or_republish_a_rollback(self):
        with tempfile.TemporaryDirectory() as temp:
            host = TestHost("beta")
            folder = candidate(Path(temp), host)
            seal = json.loads((folder / "seal.json").read_bytes())
            save(folder / "approved.json", dict(review=seal, sid="S-1-5-12345", transaction="3" * 32))
            def deny(*args):
                raise ValueError("declined")
            with self.assertRaisesRegex(ValueError, "declined"):
                publish_sealed(host, folder, deny)
            self.assertEqual(host.uploads, 0)
            publish_sealed(host, folder, lambda *args: "S-1-5-12345")
            host.live = None
            with self.assertRaisesRegex(ValueError, "no longer live"):
                publish_sealed(host, folder, lambda *args: self.fail("Retired candidate"))
            self.assertEqual(host.uploads, 1)

    def test_ic13_sealed_candidate_is_not_refused_by_the_quick_guard(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            identity = "a" * 64
            save(root / "internal" / identity / "candidate.json", dict(candidate=identity))
            with patch.object(channels, "STATE", root):
                channels.require_not_quick_candidate(identity)

    def test_ic14_prepare_refuses_a_quick_candidate_and_says_run_ship(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            identity = "a" * 64
            save(root / "internal/quick" / identity / "candidate.json",
                 dict(candidate=identity, quick=True))
            with patch.object(channels, "STATE", root), \
                    self.assertRaisesRegex(ValueError, "run release.sh ship"):
                channels.prepare_candidate(TestHost("beta"), "1.0.153", identity)

    def test_ic14_gate_receipt_refuses_quick_and_not_run_records(self):
        from android_publish import require_gate_receipt
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp) / ("a" * 64)
            folder.mkdir()
            (folder / "source.tar").write_bytes(b"source")
            for change in ({"quick": True}, {"gate": {"task": ":verifyRelease", "outcome": "not-run"}}):
                receipt = dict(candidate=folder.name,
                               sourceTarSha256=fingerprint(b"source"),
                               windowsReceiptSha256="b" * 64, desktopJarSha256="c" * 64,
                               android={}, windows={}, **change)
                save(folder / "candidate.json", receipt)
                with self.subTest(change=change), self.assertRaisesRegex(ValueError, "run release.sh ship"):
                    require_gate_receipt(folder / "candidate.json", folder.name)

    def test_ic15_promote_refuses_a_quick_candidate_and_says_run_ship(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            identity = "a" * 64
            save(root / "internal/quick" / identity / "candidate.json",
                 dict(candidate=identity, quick=True))
            folder = root / "beta/1.2.3"
            folder.mkdir(parents=True)
            save(folder / "seal.json", dict(candidate=identity, channel="beta", version="1.2.3"))
            with patch.object(channels, "STATE", root), \
                    self.assertRaisesRegex(ValueError, "run release.sh ship"):
                publish_sealed(TestHost("beta"), folder, lambda *args: "S-1-5-21")
