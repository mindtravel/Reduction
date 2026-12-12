"""Android channel build and transport contracts use private temporary projects and a local web root."""
import contextlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import android_publish as publisher
import channels
from android_transport import (ANDROID_UPDATE_KEYS, Transport, assets, channel_manifest_url,
                               parse_android_update_manifest, windows_release_name)


class AndroidChannelsTest(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name)
        self.project = self.base/"project"
        self.project.mkdir()
        self.server = self.base/"server"
        self.server.mkdir()
        self.env = self.enter(patch.dict(os.environ, {
            "REDUCTION_UPDATE_MANIFEST":"https://example.invalid/releases/manifest.json",
            "REDUCTION_UPDATE_HOST":"fixture",
            "REDUCTION_UPDATE_DIR":str(self.server),
            "REDUCTION_ANDROID_CERT_SHA256":"c"*64,
            "REDUCTION_UPDATE_WINDOWS_INTERFACE":"",
            "REDUCTION_TEST_DEEPSEEK_AUTH_FILE":"",
        }))
        self.enter(patch.multiple(publisher, ROOT=self.project, DIST=self.project/"dist", STATE=self.base/"state"))
        self.gate = self.make_gate(self.base / ("c" * 64), "c" * 64)

    def enter(self, patcher):
        self.addCleanup(patcher.stop)
        return patcher.start()

    def make_gate(self, folder, candidate, source="a" * 64, gate=True, acceptance=False):
        folder.mkdir(parents=True, exist_ok=True)
        archive = folder / "source.tar"
        archive.write_bytes(b"fixture frozen source")
        receipt = dict(candidate=candidate, sourceVersion=source,
                       sourceTarSha256=publisher.sha(archive))
        if gate:
            receipt["gate"] = {"task": ":verifyRelease", "outcome": "passed"}
        if acceptance:
            receipt.update(windowsReceiptSha256="b" * 64, desktopJarSha256="d" * 64,
                           android={"name": "internal.apk", "sha256": "e" * 64},
                           windows={"name": "internal.zip", "sha256": "f" * 64})
        publisher.save(folder / "candidate.json", receipt)
        return folder / "candidate.json"

    def mock_build(self):
        def build(tasks, desired, manifest_url):
            self.assertEqual(manifest_url, channel_manifest_url("stable"))
            if tasks == [publisher.DEEPSEEK_LIVE_TASK]:
                return
            self.assertNotIn(":verifyRelease", tasks)
            layout = publisher.source_layout(self.project)
            variant = "beta" if layout.android_task + ":assembleBeta" in tasks else "release"
            apk = layout.apk(self.project, variant)
            apk.parent.mkdir(parents=True, exist_ok=True)
            apk.write_bytes(f"signed {variant} {desired['versionCode']} fixture".encode())
        setter = self.enter(patch.object(publisher, "gradle", side_effect=build))
        self.enter(patch.object(publisher, "tests_passed"))
        self.enter(patch.object(publisher, "apk_identity"))
        self.enter(patch.object(publisher, "embedded_source", return_value="a"*64))
        self.enter(patch.object(publisher, "embedded_channel", side_effect=lambda apk: channel_manifest_url(
            "beta" if b"beta" in apk.read_bytes() else "stable")))
        update = self.project/"dev/release/make_update.py"
        update.parent.mkdir(parents=True)
        shutil.copyfile(Path(__file__).with_name("make_update.py"), update)
        return setter

    def test_private_prepare_bootstraps_beta_and_checks_next_patch_without_network(self):
        self.mock_build()
        with patch.object(publisher, "Transport", side_effect=AssertionError("network")), \
                patch.object(publisher, "compiled_patch_check") as run_android:
            first = self.base/"first"
            r1 = publisher.prepare("beta", "1.0.1", 11, first, gate_receipt=self.gate)
            self.assertEqual(r1["manifestUrl"], "https://example.invalid/releases/beta/manifest.json")
            self.assertIsNone(r1["baselineManifestSha256"])
            self.assertNotIn("patch", publisher.read(first/"manifest.json"))
            run_android.assert_not_called()
            nxt = self.base/"second"
            r2 = publisher.prepare("beta", "1.0.2", 12, nxt, first, gate_receipt=self.gate)
            self.assertEqual(r2["baselineManifestSha256"], publisher.sha(first/"manifest.json"))
            m = publisher.read(nxt/"manifest.json")
            self.assertEqual(m["patch"]["fromVersionCode"],11)
            self.assertEqual(m["sourceVersion"],r2["sourceVersion"])
            self.assertEqual(r2["manifestSha256"],publisher.sha(nxt/"manifest.json"))
            self.assertEqual((nxt/"SHA256SUMS.txt").read_text(),
                             "".join(f"{digest}  {name}\n" for name,digest in assets(m)))
            run_android.assert_called_once()
            with self.assertRaisesRegex(ValueError, "empty private"):
                publisher.prepare("beta", "1.0.2", 12, nxt, first, gate_receipt=self.gate)
            with self.assertRaisesRegex(ValueError, "another channel"):
                publisher.prepare("stable", "1.0.3", 13, self.base/"cross", first, gate_receipt=self.gate)
        self.assertFalse((self.project/"dist").exists())
        self.assertFalse((self.base/"state").exists())

    def test_prepare_reuses_the_internal_gate_and_refuses_mismatched_receipts(self):
        build = self.mock_build()
        output = self.base/"gate"
        publisher.prepare("beta", "1.0.1", 11, output, gate_receipt=self.gate)
        tasks = build.call_args_list[0].args[0]
        layout = publisher.source_layout(self.project)
        self.assertNotIn(":verifyRelease", tasks)
        for task in (layout.windows_task + ":installDist", layout.android_task + ":assembleBeta",
                     layout.android_task + ":testBetaUnitTest", layout.android_task + ":lintBeta"):
            self.assertIn(task, tasks)
        calls = build.call_count
        mismatch = self.make_gate(self.base/("b"*64), "b"*64)
        receipt = publisher.read(mismatch)
        receipt["candidate"] = "d"*64
        publisher.save(mismatch, receipt)
        with self.assertRaisesRegex(ValueError, "belongs to candidate"):
            publisher.prepare("beta", "1.0.1", 11, self.base/"mismatch", gate_receipt=mismatch)
        self.assertEqual(build.call_count, calls)
        self.assertFalse((self.base/"mismatch").exists())
        missing = self.make_gate(self.base/("e"*64), "e"*64, gate=False, acceptance=False)
        with self.assertRaisesRegex(ValueError, "does not record a passed"):
            publisher.prepare("beta", "1.0.1", 11, self.base/"missing", gate_receipt=missing)
        self.assertEqual(build.call_count, calls)
        self.assertFalse((self.base/"missing").exists())
        with self.assertRaisesRegex(ValueError, "Missing internal gate receipt"):
            publisher.prepare("beta", "1.0.1", 11, self.base/"absent",
                              gate_receipt=self.base/("f"*64)/"candidate.json")
        self.assertEqual(build.call_count, calls)

    def test_ic19_prepare_with_a_reused_distribution_runs_only_the_android_stamp(self):
        build = self.mock_build()
        layout = publisher.source_layout(self.project)
        publisher.prepare("beta", "1.0.1", 11, self.base / "reuse-beta",
                          gate_receipt=self.gate, reuse_distribution=True)
        self.assertEqual(build.call_args_list[0].args[0], [layout.android_task + ":assembleBeta"])

    def test_ic19_prepare_without_a_reused_distribution_keeps_install_dist_and_beta_gate(self):
        build = self.mock_build()
        layout = publisher.source_layout(self.project)
        publisher.prepare("beta", "1.0.1", 11, self.base / "rebuild", gate_receipt=self.gate)
        tasks = build.call_args_list[0].args[0]
        for task in (layout.windows_task + ":installDist", layout.android_task + ":assembleBeta",
                     layout.android_task + ":testBetaUnitTest", layout.android_task + ":lintBeta"):
            self.assertIn(task, tasks)

    def test_stable_historical_baseline_is_preserved_and_bad_apk_is_rejected(self):
        self.mock_build()
        output = self.base/"out"
        with self.assertRaisesRegex(ValueError, "requires its HTTPS baseline"):
            publisher.prepare("stable", "1.0.2", 12, output, gate_receipt=self.gate)
        old = self.base/"old"
        old.mkdir()
        apk = old/"Reduction-v1.0.1.apk"
        apk.write_bytes(b"signed old stable fixture")
        raw = dict(versionName="1.0.1",versionCode=11,apk=apk.name,sha256=publisher.sha(apk))
        publisher.save(old/"manifest.json",raw)
        with patch.object(publisher,"compiled_patch_check"):
            r = publisher.prepare("stable","1.0.2",12,output,old,gate_receipt=self.gate)
        self.assertEqual(r["manifestUrl"],channel_manifest_url("stable"))
        self.assertEqual(r["signingCertificate"],"c"*64)
        apk.write_bytes(b"modified")
        with self.assertRaisesRegex(ValueError,"Baseline APK SHA"):
            publisher.prepare("stable","1.0.3",13,self.base/"broken",old,gate_receipt=self.gate)
        self.assertFalse((self.base/"broken").exists())

    def test_compatible_beta_baseline_keeps_its_embedded_channel_check(self):
        self.mock_build()
        first = self.base / "beta"
        publisher.prepare("beta", "1.0.1", 11, first, gate_receipt=self.gate)
        manifest = first / "manifest.json"
        publisher.save(manifest, {key: val for key, val in publisher.read(manifest).items() if key in ANDROID_UPDATE_KEYS})
        with patch.object(publisher, "compiled_patch_check"):
            result = publisher.prepare("beta", "1.0.2", 12, self.base / "next", first, gate_receipt=self.gate)
        self.assertEqual(result["baselineManifestSha256"], publisher.sha(manifest))
        with patch.object(publisher, "embedded_channel", return_value=channel_manifest_url("stable")):
            with self.assertRaisesRegex(ValueError, "Baseline APK belongs to another channel"):
                publisher.prepare("beta", "1.0.2", 12, self.base / "wrong", first, gate_receipt=self.gate)

    def test_wrong_embedded_url_and_wrong_signature_leave_no_candidate(self):
        self.mock_build()
        output = self.base/"candidate"
        with patch.object(publisher,"embedded_channel",return_value=channel_manifest_url("stable")):
            with self.assertRaisesRegex(ValueError,"different update channel"):
                publisher.prepare("beta","1.0.2",12,output,gate_receipt=self.gate)
        with patch.object(publisher,"apk_identity",side_effect=ValueError("wrong signature")):
            with self.assertRaisesRegex(ValueError,"wrong signature"):
                publisher.prepare("beta","1.0.2",12,output,gate_receipt=self.gate)
        self.assertFalse(output.exists())

    def test_failed_product_gate_leaves_nothing_to_promote(self):
        build = self.mock_build()
        build.side_effect = RuntimeError("desktop or shared contract failed")
        output = self.base/"failed"
        with patch.object(publisher, "Transport") as net, self.assertRaisesRegex(RuntimeError, "contract failed"):
            publisher.prepare("beta", "1.0.1", 11, output, gate_receipt=self.gate)
        net.assert_not_called()
        self.assertFalse(output.exists())
        self.assertFalse((self.project/"dist").exists())

    def standard_layout(self):
        layout = self.project/"platform/windows/build.gradle.kts"
        layout.parent.mkdir(parents=True)
        layout.touch()
        return self.project/"dev/checks/integration/desktop-windows/build/reports/superagent-deepseek-concurrency/live-result.json"

    def test_prepare_seals_without_a_live_receipt_and_records_not_run(self):
        report = self.standard_layout()
        output = self.base/"candidate"
        build = self.mock_build()
        with patch.dict(os.environ, {"DEEPSEEK_API_KEY": "", "REDUCTION_TEST_DEEPSEEK_AUTH_FILE":
                                     str(self.base/"missing.json")}):
            result = publisher.prepare("beta", "1.0.1", 11, output, gate_receipt=self.gate)
        self.assertEqual(result["liveAcceptance"], "not-run")
        self.assertNotIn("superAgentDeepSeekConcurrencySha256", result)
        self.assertFalse((output/publisher.DEEPSEEK_CONCURRENCY_RECEIPT).exists())
        self.assertNotIn([publisher.DEEPSEEK_LIVE_TASK], [call.args[0] for call in build.call_args_list])
        self.assertTrue((output/"android-receipt.json").is_file())
        self.assertFalse(report.exists())

    def test_prepare_copies_an_existing_passing_live_receipt_and_records_passed(self):
        report = self.standard_layout()
        live = dict(status="passed", childOverlapNs=315_000_000,
                    modelCalls=[dict(provider="deepseek", model="deepseek-flash",
                                     url="https://api.deepseek.com/chat/completions")])
        publisher.save(report, live)
        output = self.base/"candidate"
        build = self.mock_build()
        result = publisher.prepare("beta", "1.0.1", 11, output, gate_receipt=self.gate)
        receipt = output/publisher.DEEPSEEK_CONCURRENCY_RECEIPT
        self.assertEqual(receipt.read_bytes(), report.read_bytes())
        self.assertEqual(result["liveAcceptance"], "passed")
        self.assertEqual(result["superAgentDeepSeekConcurrencySha256"], publisher.sha(receipt))
        self.assertNotIn([publisher.DEEPSEEK_LIVE_TASK], [call.args[0] for call in build.call_args_list])

    def test_prepare_ignores_a_failed_live_receipt_instead_of_refusing_to_seal(self):
        report = self.standard_layout()
        publisher.save(report, dict(status="failed", childOverlapNs=0, modelCalls=[]))
        output = self.base/"candidate"
        self.mock_build()
        result = publisher.prepare("beta", "1.0.1", 11, output, gate_receipt=self.gate)
        self.assertEqual(result["liveAcceptance"], "not-run")
        self.assertFalse((output/publisher.DEEPSEEK_CONCURRENCY_RECEIPT).exists())

    def test_only_live_gradle_receives_the_explicit_credential_source(self):
        auth = str(self.base/"test-auth.json")
        with patch.dict(os.environ, {"GRADLE":"gradle", "DEEPSEEK_API_KEY":"unused-fixture",
                                     "REDUCTION_TEST_DEEPSEEK_AUTH_FILE":auth}), patch.object(publisher.subprocess, "run") as run:
            version = {"versionName":"1.0.1","versionCode":11}
            publisher.gradle([":verifyRelease"], version)
            ordinary = run.call_args.kwargs["env"]
            self.assertNotIn("DEEPSEEK_API_KEY", ordinary)
            self.assertNotIn("REDUCTION_TEST_DEEPSEEK_AUTH_FILE", ordinary)
            publisher.gradle([publisher.DEEPSEEK_LIVE_TASK], version)
            live = run.call_args.kwargs["env"]
            self.assertEqual(live["REDUCTION_TEST_DEEPSEEK_AUTH_FILE"], auth)
            self.assertNotIn("DEEPSEEK_API_KEY", live)

    def test_only_beta_http_404_has_no_baseline(self):
        t = Transport("beta")
        self.assertEqual(t.manifest_url,channel_manifest_url("beta"))
        with patch.object(t,"http",return_value=b"error\n404"):
            self.assertIsNone(t.manifest_or_none())
        with patch.object(t,"http",return_value=b"gateway error\n502"):
            with self.assertRaisesRegex(ValueError,"502"):
                t.manifest_or_none()
        with self.assertRaisesRegex(ValueError,"beta or stable"):
            Transport("internal")
        stable = Transport("stable")
        with patch.object(stable,"manifest",side_effect=OSError("404")):
            with self.assertRaises(OSError):
                stable.manifest_or_none()

    def transport_fixture(self):
        t = Transport("beta")
        ssh = self.base/"fixture-ssh"
        ssh.write_text('#!/bin/sh\nshift\nexec /bin/sh -c "$1"\n')
        sftp = self.base/"fixture-sftp"
        sftp.write_text(f"#!{sys.executable}\n" + '''
import contextlib
import io
import json
import os
from pathlib import Path
import shlex
import sys

method, incoming, outgoing = shlex.split(sys.stdin.read())
local, remote = Path(incoming), Path(outgoing)
transfers = Path(__file__).with_name("transfers.jsonl")
past = [json.loads(line) for line in transfers.read_text().splitlines()] if transfers.exists() else []
offset = remote.stat().st_size if method == "reput" else 0
payload = local.read_bytes()
with transfers.open("a") as log:
    log.write(json.dumps([method, local.name, offset]) + "\\n")
fault = os.environ.get("REDUCTION_SFTP_TEST_FAULT")
first = not any(row[1] == local.name for row in past)
if fault == "lost-ack" and first and local.suffix == ".apk":
    remote.write_bytes(payload)
    sys.exit(255)
if local.suffix == ".zip" and (fault == "always-disconnect" or fault == "disconnect" and first):
    with remote.open("ab" if offset else "wb") as stream:
        stream.write(payload[offset:offset+1])
    sys.exit(255)
if fault == "corrupt" and local.suffix == ".zip":
    remote.write_bytes(b"x" * len(payload))
else:
    with remote.open("ab" if offset else "wb") as stream:
        stream.write(payload[offset:])
''')
        ssh.chmod(0o700)
        sftp.chmod(0o700)
        t.options, t.ssh, t.sftp = [], str(ssh), str(sftp)
        self.enter(patch("android_transport.time.sleep"))
        t.length = lambda name: (self.server/"beta"/name).stat().st_size
        def read_fixture(name, digest, dest, *, expected_size):
            published = self.server / "beta" / name
            self.assertEqual(publisher.sha(published), digest)
            self.assertEqual(published.stat().st_size, expected_size)
            dest.write_bytes(published.read_bytes())
        t.download = read_fixture
        # These cases exercise SSH/SFTP and the final CAS. ChannelPromotion uses real HTTP for the public GET.
        def verify_android_get(stage, name, digest):
            published = Path(t.directory) / name
            self.assertEqual(published.stat().st_size, (stage / name).stat().st_size)
            self.assertEqual(publisher.sha(published), digest)
        t.verify_android_download_before_switch = verify_android_get
        stage = self.base/"stage with spaces"
        stage.mkdir()
        version = "1.0.2"
        apk = stage/f"Reduction-v{version}.apk"
        win = stage/f"Reduction-Windows-x64-v{version}.zip"
        apk.write_bytes(b"sealed apk")
        win.write_bytes(b"sealed windows zip")
        manifest = dict(versionName=version,versionCode=12,apk=apk.name,sha256=publisher.sha(apk))
        publisher.save(stage/"manifest.json",manifest)
        self.metadata = windows_release_name(manifest)
        self.windows = dict(zip=win.name, sha256=publisher.sha(win), size=win.stat().st_size)
        manifest_digest = publisher.sha(stage / "manifest.json")
        publisher.save(stage / self.metadata, dict(schema=1, versionName=version, versionCode=12, channel=t.channel,
                       manifestUrl=t.manifest_url, sourceVersion="b"*64, manifestSha256=manifest_digest, windows=self.windows))
        self.seal = dict(manifest=manifest_digest, channel=t.channel, url=t.manifest_url, host=t.host,
                         directory=t.directory, version=version, code=12, baseline=None, android=manifest["sha256"],
                         source="b"*64, windows=self.windows["sha256"], windowsMetadata=publisher.sha(stage/self.metadata))
        return t,stage,manifest

    def transfers(self):
        log = self.base/"transfers.jsonl"
        return [json.loads(line) for line in log.read_text().splitlines()] if log.is_file() else []

    def test_transaction_stages_outside_the_public_root_on_the_same_filesystem(self):
        t, stage, manifest = self.transport_fixture()
        raw = (stage / "manifest.json").read_bytes()
        private = Path(str(self.server) + ".staging") / "beta" / (".release-" + "a" * 32)
        previous = t.verify_android_download_before_switch
        def inspect_staging(*args):
            self.assertTrue((private / "manifest.json").is_file(), "PUB01 private manifest is absent")
            self.assertFalse(private.is_relative_to(self.server))
            self.assertEqual(private.stat().st_dev, self.server.stat().st_dev)
            self.assertFalse((self.server / "beta" / private.name).exists(), "PUB01 staging remains public")
            return previous(*args)
        t.verify_android_download_before_switch = inspect_staging
        t.upload(stage, None, raw, manifest, "a" * 32, seal=self.seal)
        self.assertEqual((self.server / "beta/manifest.json").read_bytes(), raw)

    def test_linked_private_staging_root_is_rejected_before_transfer(self):
        t, stage, manifest = self.transport_fixture()
        outside = self.base / "unrelated-directory"
        outside.mkdir()
        Path(str(self.server) + ".staging").symlink_to(outside, target_is_directory=True)
        with self.assertRaises(subprocess.CalledProcessError):
            t.upload(stage, None, (stage / "manifest.json").read_bytes(), manifest, "a" * 32, seal=self.seal)
        self.assertFalse(self.transfers())
        self.assertEqual(list(outside.iterdir()), [])

    def test_resume_previous_transaction_skips_verified_apk_and_resumes_windows_prefix(self):
        t, stage, m = self.transport_fixture()
        nonce = self.server/"beta"/(".release-"+"a"*32)
        nonce.mkdir(parents=True)
        apk, win = m["apk"], self.windows["zip"]
        (nonce/apk).write_bytes((stage/apk).read_bytes())
        (nonce/win).write_bytes((stage/win).read_bytes()[:7])
        raw = (stage/"manifest.json").read_bytes()
        t.upload(stage, None, raw, m, "a"*32, seal=self.seal)
        self.assertEqual(self.transfers(), [["reput", win, 7], ["put", self.metadata, 0], ["put", "manifest.json", 0]])
        self.assertEqual((nonce.parent/win).read_bytes(), (stage/win).read_bytes())
        self.assertEqual((nonce.parent/"manifest.json").read_bytes(), raw)
        self.assertFalse(nonce.exists())

    def test_failed_transfer_retries_within_same_call(self):
        t, stage, m = self.transport_fixture()
        raw = (stage/"manifest.json").read_bytes()
        win = self.windows["zip"]
        with patch.dict(os.environ, {"REDUCTION_SFTP_TEST_FAULT":"disconnect"}):
            t.upload(stage, None, raw, m, "a"*32, seal=self.seal)
        self.assertEqual(self.transfers(), [
            ["put", m["apk"], 0], ["put", win, 0], ["reput", win, 1], ["put", self.metadata, 0], ["put", "manifest.json", 0]
        ])
        self.assertEqual((self.server/"beta"/"manifest.json").read_bytes(), raw)

    def test_skips_exact_published_and_completed_without_transfer_ack(self):
        t, stage, m = self.transport_fixture()
        beta = self.server/"beta"
        beta.mkdir()
        win = self.windows["zip"]
        (beta/win).write_bytes((stage/win).read_bytes())
        raw = (stage/"manifest.json").read_bytes()
        with patch.dict(os.environ, {"REDUCTION_SFTP_TEST_FAULT":"lost-ack"}):
            t.upload(stage, None, raw, m, "a"*32, seal=self.seal)
        self.assertEqual(self.transfers(), [["put", m["apk"], 0], ["put", self.metadata, 0], ["put", "manifest.json", 0]])
        self.assertEqual((beta/"manifest.json").read_bytes(), raw)

    def test_invalid_prefix_is_replaced_and_wrong_complete_hash_refuses_cutover(self):
        t, stage, m = self.transport_fixture()
        nonce = self.server/"beta"/(".release-"+"a"*32)
        nonce.mkdir(parents=True)
        win = self.windows["zip"]
        (nonce/win).write_bytes(b"wrong")
        raw = (stage/"manifest.json").read_bytes()
        with patch.dict(os.environ, {"REDUCTION_SFTP_TEST_FAULT":"corrupt"}):
            with self.assertRaisesRegex(ValueError, "Staged SHA-256 mismatch"):
                t.upload(stage, None, raw, m, "a"*32, seal=self.seal)
        self.assertEqual(self.transfers(), [["put", m["apk"], 0], ["put", win, 0]])
        self.assertFalse((nonce.parent/"manifest.json").exists())

    def test_retry_limit_keeps_partial_without_switching_manifest(self):
        t, stage, m = self.transport_fixture()
        raw = (stage/"manifest.json").read_bytes()
        win = self.windows["zip"]
        with patch.dict(os.environ, {"REDUCTION_SFTP_TEST_FAULT":"always-disconnect"}):
            with self.assertRaises(subprocess.CalledProcessError):
                t.upload(stage, None, raw, m, "a"*32, seal=self.seal)
        self.assertEqual(self.transfers(), [
            ["put", m["apk"], 0], ["put", win, 0], *[["reput", win, i] for i in range(1, t.upload_attempts)]
        ])
        self.assertFalse((self.server/"beta"/"manifest.json").exists())
        partial = Path(t.staging_directory)/(".release-"+"a"*32)/win
        self.assertEqual(partial.read_bytes(), (stage/win).read_bytes()[:t.upload_attempts])

    def test_conflicting_public_artifact_and_linked_stage_are_not_overwritten(self):
        t, stage, m = self.transport_fixture()
        nonce = self.server/"beta"/(".release-"+"a"*32)
        nonce.mkdir(parents=True)
        apk = m["apk"]
        conflicting = nonce.parent/apk
        conflicting.write_bytes(b"another package")
        raw = (stage/"manifest.json").read_bytes()
        with self.assertRaises(subprocess.CalledProcessError):
            t.upload(stage, None, raw, m, "a"*32, seal=self.seal)
        self.assertEqual(conflicting.read_bytes(), b"another package")
        conflicting.unlink()
        self.assertTrue(nonce.is_dir(), "Collision detection moved the old private staging directory")
        private_nonce = Path(t.staging_directory) / nonce.name
        self.assertFalse(private_nonce.exists(), "Collision detection created new upload state")
        nonce.rmdir()  # This fixture's empty old directory; now test a linked file independently.
        nonce = private_nonce
        nonce.mkdir(parents=True)
        target = self.base/"outside"
        target.write_bytes(b"outside staged path")
        (nonce/apk).symlink_to(target)
        with self.assertRaises(subprocess.CalledProcessError):
            t.upload(stage, None, raw, m, "a"*32, seal=self.seal)
        self.assertFalse(self.transfers())
        self.assertEqual(target.read_bytes(), b"outside staged path")
        self.assertFalse((self.server / "beta/manifest.json").exists())

    def test_cutover_acknowledgement_loss_reconciles_matching_live_manifest(self):
        t, stage, m = self.transport_fixture()
        raw = (stage/"manifest.json").read_bytes()
        run = t.remote
        final_calls = []
        def disconnect(command, capture=False):
            response = run(command,capture=capture)
            if "mv -fT" in command:
                final_calls.append(command)
                if len(final_calls) == 1:
                    raise subprocess.CalledProcessError(255, [t.ssh])
            return response
        with patch.object(t, "remote", side_effect=disconnect):
            t.upload(stage, None, raw, m, "a"*32, seal=self.seal)
        self.assertEqual(len(final_calls),2)
        self.assertEqual((self.server/"beta"/"manifest.json").read_bytes(),raw)

    def test_bootstrap_installs_both_platforms_and_cas_isolated_from_stable(self):
        t,stage,m = self.transport_fixture()
        stable = self.server/"manifest.json"
        stable.write_bytes(b"legacy public pointer")
        raw = (stage/"manifest.json").read_bytes()
        t.upload(stage,None,raw,m,"a"*32, seal=self.seal)
        live = self.server/"beta/manifest.json"
        self.assertEqual(live.read_bytes(),raw)
        self.assertEqual(parse_android_update_manifest(raw), m)
        self.assertEqual(stable.read_bytes(),b"legacy public pointer")
        self.assertEqual((live.parent/self.windows["zip"]).read_bytes(),b"sealed windows zip")
        self.assertEqual((live.parent/self.metadata).read_bytes(), (stage/self.metadata).read_bytes())
        with self.assertRaises(subprocess.CalledProcessError):
            t.upload(stage,None,raw,m,"a"*32, seal=self.seal)
        self.assertEqual(live.read_bytes(),raw)
        self.assertEqual(stable.read_bytes(),b"legacy public pointer")

    def test_competing_first_beta_manifest_wins_final_cas(self):
        t,stage,m = self.transport_fixture()
        raw = (stage/"manifest.json").read_bytes()
        previous_length = t.length
        def concurrent_writer(name):
            (self.server/"beta/manifest.json").write_bytes(b"competing pointer")
            return previous_length(name)
        t.length = concurrent_writer
        with self.assertRaises(subprocess.CalledProcessError):
            t.upload(stage,None,raw,m,"a"*32, seal=self.seal)
        self.assertEqual((self.server/"beta/manifest.json").read_bytes(),b"competing pointer")

    def test_android_only_stable_upload_preserves_existing_windows_download_and_refuses_shared_feed(self):
        transport, stage, manifest = self.transport_fixture()
        transport.channel = "stable"
        transport.directory = transport.base_directory
        transport.manifest_url = channel_manifest_url("stable")
        seal = {key: val for key, val in self.seal.items() if key not in {"windows", "windowsMetadata"}}
        seal.update(channel=transport.channel, directory=transport.directory, url=transport.manifest_url, platforms=["android"])
        transport.length = lambda name: (self.server/name).stat().st_size
        pointer = self.server/"manifest.json"
        old = dict(versionName="1.0.1", versionCode=11, apk="Reduction-v1.0.1.apk", sha256="f"*64)
        previous_win = self.server/"Reduction-Windows-x64-v1.0.1.zip"
        previous_win.write_bytes(b"original Windows")
        win = dict(zip=previous_win.name, size=previous_win.stat().st_size, sha256=publisher.sha(previous_win))
        publisher.save(stage/"manifest.json", manifest)
        raw = (stage/"manifest.json").read_bytes()
        transport.manifest = lambda: (pointer.read_bytes(), json.loads(pointer.read_bytes()))
        publisher.save(pointer, {**old, "windows": win})
        seal["baseline"] = publisher.sha(pointer)
        with self.assertRaisesRegex(ValueError, "Android-only baseline"):
            transport.upload(stage, seal["baseline"], raw, manifest, seal=seal)
        publisher.save(pointer, old)
        seal["baseline"] = publisher.sha(pointer)
        old_metadata = dict(schema=1, channel=transport.channel, manifestUrl=transport.manifest_url,
                            manifestSha256=seal["baseline"], sourceVersion="d"*64,
                            versionName=old["versionName"], versionCode=old["versionCode"], windows=win)
        with patch.object(transport, "http", return_value=json.dumps(old_metadata).encode()+b"\n200"):
            with self.assertRaisesRegex(ValueError, "Android-only baseline"):
                transport.upload(stage, seal["baseline"], raw, manifest, seal=seal)
        with patch.object(transport, "http", return_value=b"missing\n503"):
            with self.assertRaisesRegex(ValueError, "metadata HTTP status"):
                transport.upload(stage, seal["baseline"], raw, manifest, seal=seal)
        with patch.object(transport, "http", return_value=b"missing\n404"):
            transport.upload(stage, seal["baseline"], raw, manifest, seal=seal)
        self.assertEqual(pointer.read_bytes(), raw)
        self.assertEqual((self.server/manifest["apk"]).read_bytes(), b"sealed apk")
        self.assertEqual(previous_win.read_bytes(), b"original Windows")
        self.assertFalse((self.server/self.windows["zip"]).exists())

    def test_upload_refuses_incomplete_wrong_channel_or_substituted_windows_before_remote(self):
        t,stage,m = self.transport_fixture()
        raw = (stage / "manifest.json").read_bytes()
        for bad in ({**self.seal, "windows": None}, {**self.seal, "channel": "stable"},
                    {**self.seal, "windows": "0"*64}, {**self.seal, "windowsMetadata": "0"*64}):
            with self.subTest(bad=bad), patch.object(t, "remote") as remote:
                with self.assertRaises(ValueError):
                    t.upload(stage, None, raw, m, seal=bad)
                remote.assert_not_called()
        with patch.object(t, "remote") as remote:
            incompatible = {**m, "channel": "beta"}
            with self.assertRaisesRegex(ValueError, "incompatible with installed apps"):
                t.upload(stage, None, json.dumps(incompatible).encode(), incompatible, seal=self.seal)
            remote.assert_not_called()
        stable = Transport("stable")
        with self.assertRaisesRegex(ValueError,"Invalid release transaction"):
            stable.upload(stage, None, raw, m, seal=self.seal)


class ChannelStatusTest(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.state = self.root / "state"
        self.state.mkdir(mode=0o700)
        patcher = patch.object(channels, "STATE", self.state)
        patcher.start()
        self.addCleanup(patcher.stop)

    def status(self):
        output = io.StringIO()
        with patch.object(sys, "argv", ["channels.py", "status"]), \
                patch.object(channels.os, "umask"), contextlib.redirect_stdout(output):
            channels.main()
        return json.loads(output.getvalue())

    def test_status_reports_last_failure_and_the_single_next_command(self):
        candidate = "a" * 64
        evidence = self.state / "beta/failures/1.2.3/20260101T000000"
        failure = {"version": "1.2.3", "candidate": candidate, "at": "2026-01-01T00:00:00+00:00",
                   "error": "Subprocess exited 7", "stage": "android",
                   "failingTests": [{"module": "shared/application", "classname": "Fixture",
                                     "name": "fails", "message": "boom"}]}
        publisher.save(evidence / "failure.json", failure)
        status = self.status()
        self.assertEqual(status["beta"]["lastFailure"],
                         {key: failure[key] for key in ("version", "candidate", "at", "error", "failingTests")}
                         | {"evidence": str(evidence)})
        self.assertEqual(status["beta"]["next"],
                         f"release.sh prepare beta 1.2.3 --candidate {candidate}")
        self.assertEqual(status["next"], status["beta"]["next"])

        shutil.rmtree(self.state / "beta")
        publisher.save(self.state / "beta/1.2.4/seal.json",
                       {"channel": "beta", "version": "1.2.4", "candidate": candidate, "code": 21})
        status = self.status()
        self.assertIsNone(status["beta"]["lastFailure"])
        self.assertEqual(status["beta"]["next"],
                         f"release.sh promote beta 1.2.4 --candidate {candidate}")
        self.assertEqual(status["next"], status["beta"]["next"])

        publisher.save(self.state / "beta/latest.json",
                       {"channel": "beta", "version": "1.2.4", "candidate": candidate, "code": 21})
        status = self.status()
        self.assertEqual(status["beta"]["next"], "release.sh install beta 1.2.4")
        self.assertEqual(status["next"], status["beta"]["next"])
