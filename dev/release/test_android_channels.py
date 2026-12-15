"""Android preparation seals a signed local candidate without reading or writing a server."""
import contextlib
import io
import json
import os
from pathlib import Path
import shutil
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import android_publish as publisher
import channels
from android_transport import ANDROID_UPDATE_KEYS, assets


class AndroidChannelsTest(unittest.TestCase):
    def test_the_test_the_release_runs_by_name_exists(self):
        # Sealing runs one Android test by name. If that test is renamed or deleted the release
        # only fails at the sealing step, after the gate has already passed; fail here instead.
        source = (Path(__file__).resolve().parents[2] / publisher.PATCH_CHECK_SOURCE)
        self.assertTrue(source.is_file(), publisher.PATCH_CHECK_SOURCE)
        text = source.read_text(encoding="utf-8")
        self.assertIn("class " + publisher.PATCH_CHECK_CLASS, text)
        self.assertIn("fun " + publisher.PATCH_CHECK_TEST + "(", text)

    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name)
        self.project = self.base / "project"
        self.project.mkdir()
        self.enter(patch.dict(os.environ, {
            "REDUCTION_ANDROID_CERT_SHA256": "c" * 64,
            "REDUCTION_TEST_DEEPSEEK_AUTH_FILE": "",
        }))
        self.enter(patch.multiple(publisher, ROOT=self.project, DIST=self.project / "dist",
                                  STATE=self.base / "state"))
        self.gate = self.make_gate(self.base / ("c" * 64), "c" * 64)

    def enter(self, patcher):
        self.addCleanup(patcher.stop)
        return patcher.start()

    def make_gate(self, folder, candidate, source="a" * 64, gate=True, head="e" * 40):
        folder.mkdir(parents=True, exist_ok=True)
        archive = folder / "source.tar"
        archive.write_bytes(b"fixture frozen source")
        receipt = dict(candidate=candidate, sourceVersion=source, head=head,
                       sourceTarSha256=publisher.sha(archive))
        if gate:
            receipt["gate"] = {"task": ":verifyRelease", "outcome": "passed"}
        publisher.save(folder / "candidate.json", receipt)
        return folder / "candidate.json"

    def mock_build(self):
        def build(tasks, desired, extra_env=None):
            self.assertNotIn(":verifyRelease", tasks)
            layout = publisher.source_layout(self.project)
            variant = "beta" if layout.android_task + ":assembleBeta" in tasks else "release"
            apk = layout.apk(self.project, variant)
            apk.parent.mkdir(parents=True, exist_ok=True)
            apk.write_bytes(f"signed {variant} {desired['versionCode']} fixture".encode())
        setter = self.enter(patch.object(publisher, "gradle", side_effect=build))
        self.enter(patch.object(publisher, "apk_identity"))
        self.enter(patch.object(publisher, "embedded_source", return_value="a" * 64))
        update = self.project / "dev/release/make_update.py"
        update.parent.mkdir(parents=True)
        shutil.copyfile(Path(__file__).with_name("make_update.py"), update)
        return setter

    def test_private_prepare_bootstraps_beta_and_checks_next_patch_without_network(self):
        self.mock_build()
        with patch.object(publisher, "compiled_patch_check") as run_android:
            first = self.base / "first"
            r1 = publisher.prepare("beta", "1.0.1", 11, first, gate_receipt=self.gate)
            self.assertNotIn("manifestUrl", r1)
            self.assertIsNone(r1["baselineManifestSha256"])
            self.assertNotIn("patch", publisher.read(first / "manifest.json"))
            run_android.assert_not_called()
            nxt = self.base / "second"
            r2 = publisher.prepare("beta", "1.0.2", 12, nxt, first, gate_receipt=self.gate)
            self.assertEqual(r2["baselineManifestSha256"], publisher.sha(first / "manifest.json"))
            m = publisher.read(nxt / "manifest.json")
            self.assertEqual(m["patch"]["fromVersionCode"], 11)
            self.assertEqual(m["sourceVersion"], r2["sourceVersion"])
            self.assertEqual(r2["manifestSha256"], publisher.sha(nxt / "manifest.json"))
            self.assertEqual((nxt / "SHA256SUMS.txt").read_text(),
                             "".join(f"{digest}  {name}\n" for name, digest in assets(m)))
            run_android.assert_called_once()
            with self.assertRaisesRegex(ValueError, "empty private"):
                publisher.prepare("beta", "1.0.2", 12, nxt, first, gate_receipt=self.gate)
        self.assertFalse((self.project / "dist").exists())
        self.assertFalse((self.base / "state").exists())

    def test_prepare_reuses_the_internal_gate_and_refuses_mismatched_receipts(self):
        build = self.mock_build()
        output = self.base / "gate"
        publisher.prepare("beta", "1.0.1", 11, output, gate_receipt=self.gate)
        tasks = build.call_args_list[0].args[0]
        layout = publisher.source_layout(self.project)
        self.assertNotIn(":verifyRelease", tasks)
        for task in (layout.windows_task + ":installDist", layout.android_task + ":assembleBeta",
                     layout.android_task + ":testBetaUnitTest", layout.android_task + ":lintBeta"):
            self.assertIn(task, tasks)
        calls = build.call_count
        mismatch = self.make_gate(self.base / ("b" * 64), "b" * 64)
        receipt = publisher.read(mismatch)
        receipt["candidate"] = "d" * 64
        publisher.save(mismatch, receipt)
        with self.assertRaisesRegex(ValueError, "belongs to candidate"):
            publisher.prepare("beta", "1.0.1", 11, self.base / "mismatch", gate_receipt=mismatch)
        self.assertEqual(build.call_count, calls)
        self.assertFalse((self.base / "mismatch").exists())
        missing = self.make_gate(self.base / ("e" * 64), "e" * 64, gate=False)
        with self.assertRaisesRegex(ValueError, "does not record a passed"):
            publisher.prepare("beta", "1.0.1", 11, self.base / "missing", gate_receipt=missing)
        self.assertEqual(build.call_count, calls)
        with self.assertRaisesRegex(ValueError, "Missing internal gate receipt"):
            publisher.prepare("beta", "1.0.1", 11, self.base / "absent",
                              gate_receipt=self.base / ("f" * 64) / "candidate.json")

    def test_reused_distribution_runs_only_the_android_stamp(self):
        build = self.mock_build()
        layout = publisher.source_layout(self.project)
        publisher.prepare("beta", "1.0.1", 11, self.base / "reuse-beta",
                          gate_receipt=self.gate, reuse_distribution=True)
        self.assertEqual(build.call_args_list[0].args[0], [layout.android_task + ":assembleBeta"])

    def test_stable_baseline_can_be_absent_or_local(self):
        self.mock_build()
        first = self.base / "stable-first"
        with patch.object(publisher, "compiled_patch_check"):
            receipt = publisher.prepare("stable", "1.0.1", 11, first, gate_receipt=self.gate)
        self.assertIsNone(receipt["baselineManifestSha256"])
        self.assertNotIn("patch", publisher.read(first / "manifest.json"))
        with patch.object(publisher, "compiled_patch_check"):
            next_receipt = publisher.prepare("stable", "1.0.2", 12, self.base / "stable-next",
                                             first, gate_receipt=self.gate)
        self.assertEqual(next_receipt["baselineManifestSha256"], publisher.sha(first / "manifest.json"))
        self.assertEqual(publisher.read(self.base / "stable-next" / "manifest.json")["patch"]["fromVersionCode"], 11)

    def test_baseline_apk_must_match_its_manifest(self):
        self.mock_build()
        old = self.base / "old"
        old.mkdir()
        apk = old / "Reduction-v1.0.1.apk"
        apk.write_bytes(b"signed old stable fixture")
        raw = dict(versionName="1.0.1", versionCode=11, apk=apk.name, sha256=publisher.sha(apk))
        publisher.save(old / "manifest.json", raw)
        with patch.object(publisher, "compiled_patch_check"):
            publisher.prepare("stable", "1.0.2", 12, self.base / "stable-ok", old, gate_receipt=self.gate)
        apk.write_bytes(b"modified")
        with self.assertRaisesRegex(ValueError, "Baseline APK SHA"):
            publisher.prepare("stable", "1.0.3", 13, self.base / "broken", old, gate_receipt=self.gate)
        self.assertFalse((self.base / "broken").exists())

    def test_wrong_signature_leaves_no_candidate(self):
        self.mock_build()
        output = self.base / "candidate"
        with patch.object(publisher, "apk_identity", side_effect=ValueError("wrong signature")):
            with self.assertRaisesRegex(ValueError, "wrong signature"):
                publisher.prepare("beta", "1.0.2", 12, output, gate_receipt=self.gate)
        self.assertFalse(output.exists())

    def test_failed_product_gate_leaves_nothing_to_install(self):
        build = self.mock_build()
        build.side_effect = RuntimeError("desktop or shared contract failed")
        output = self.base / "failed"
        with self.assertRaisesRegex(RuntimeError, "contract failed"):
            publisher.prepare("beta", "1.0.1", 11, output, gate_receipt=self.gate)
        self.assertFalse(output.exists())
        self.assertFalse((self.project / "dist").exists())

    def standard_layout(self):
        layout = self.project / "platform/windows/build.gradle.kts"
        layout.parent.mkdir(parents=True)
        layout.touch()
        return self.project / publisher.LIVE_CASES_REPORT

    def live_receipt(self, commit="e" * 40, **overrides):
        run = dict(passed=True, blockingPassed=True, category=None, failure=None)
        value = dict(schema=1, commit=commit, complete=True, liveAcceptance="passed",
                     cases=[dict(id="01-orca-research", runs=[dict(run) for _ in range(3)])])
        value.update(overrides)
        return value

    def test_prepare_refuses_to_seal_without_a_passing_live_round(self):
        report = self.standard_layout()
        output = self.base / "candidate"
        build = self.mock_build()
        with self.assertRaisesRegex(ValueError, "passing round.s. of the live cases"):
            publisher.prepare("beta", "1.0.1", 11, output, gate_receipt=self.gate)
        build.assert_not_called()
        self.assertFalse(output.exists())
        self.assertFalse(report.exists())

    def test_prepare_copies_a_passing_live_receipt_and_records_it(self):
        report = self.standard_layout()
        publisher.save(report, self.live_receipt())
        output = self.base / "candidate"
        build = self.mock_build()
        result = publisher.prepare("beta", "1.0.1", 11, output, gate_receipt=self.gate)
        receipt = output / publisher.LIVE_CASES_RECEIPT
        self.assertEqual(receipt.read_bytes(), report.read_bytes())
        self.assertEqual(result["liveAcceptance"], "passed")
        self.assertEqual(result["liveCasesReceiptSha256"], publisher.sha(receipt))
        build.assert_called_once()

    def test_prepare_rejects_wrong_commit_short_runs_and_blocking_failures(self):
        report = self.standard_layout()
        output = self.base / "candidate"
        build = self.mock_build()
        bad = [
            self.live_receipt(commit="d" * 40),
            self.live_receipt(cases=[dict(id="01", runs=[])]),
            self.live_receipt(cases=[dict(id="01", runs=[dict(passed=False, blockingPassed=False, category="behavior")] * 3)]),
            self.live_receipt(complete=False),
        ]
        for value in bad:
            publisher.save(report, value)
            with self.assertRaisesRegex(ValueError, "passing round.s. of the live cases"):
                publisher.prepare("beta", "1.0.1", 11, output, gate_receipt=self.gate)
        build.assert_not_called()
        self.assertFalse(output.exists())
        # Beta seals after one passing round of every case; stable needs three.
        one_round = self.live_receipt(cases=[dict(id="01", runs=[dict(passed=True, blockingPassed=True, category=None)])])
        self.assertTrue(publisher.live_cases_passed(one_round, "e" * 40, "beta"))
        self.assertFalse(publisher.live_cases_passed(one_round, "e" * 40, "stable"))
        # Only the latest required rounds count: an older failure does not block a later pass.
        recovered = self.live_receipt(cases=[dict(id="01", runs=[
            dict(passed=False, blockingPassed=False, category="behavior"),
            dict(passed=True, blockingPassed=True, category=None)])])
        self.assertTrue(publisher.live_cases_passed(recovered, "e" * 40, "beta"))
        self.assertFalse(publisher.live_cases_passed(recovered, "e" * 40, "stable"))
        # Wording findings pass beta and block the stable channel.
        self.assertTrue(publisher.live_cases_passed(self.live_receipt(), "e" * 40, "stable"))
        self.assertFalse(publisher.live_cases_passed(self.live_receipt(cases=[dict(id="01", runs=[
            dict(passed=False, blockingPassed=True, category="interaction")] * 3)]), "e" * 40, "stable"))
        publisher.save(report, self.live_receipt(cases=[dict(id="01", runs=[
            dict(passed=False, blockingPassed=True, category="interaction")] * 3)]))
        result = publisher.prepare("beta", "1.0.1", 11, output, gate_receipt=self.gate)
        self.assertEqual(result["liveAcceptance"], "passed")

    def test_gradle_never_passes_a_server_manifest_address(self):
        with patch.dict(os.environ, {"GRADLE": "gradle"}), patch.object(publisher.subprocess, "run") as run:
            publisher.gradle([":verifyRelease"], {"versionName": "1.0.1", "versionCode": 11})
        command = run.call_args.args[0]
        self.assertIn("-PupdateManifestUrl=", command)
        self.assertFalse(any(str(part).startswith("-PupdateManifestUrl=https") for part in command))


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
        self.assertEqual(status["beta"]["next"], "release.sh install beta 1.2.4")
        self.assertEqual(status["next"], status["beta"]["next"])


if __name__ == "__main__":
    unittest.main()
