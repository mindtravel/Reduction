"""Quick-candidate behaviour, one test per documented edge (IC01..IC16)."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

import internal_build as builder
import quick_build as qb
import source_archive
from test_internal_build import PNG, frontend_fixture, quick_ui_fixture


class QuickBuildTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.repo = self.root / "repo"
        self.repo.mkdir()
        self.state = self.root / "state"
        self.git("init", "-b", "main")
        for name, data in {
            "device/android/build.gradle.kts": "fixture",
            "settings.gradle.kts": "fixture\n",
            "version.properties": "versionName=1.2.3\nversionCode=73\n",
            "runtime/chat/src/A.kt": "before\n",
            "dev/checks/integration/frontend.mjs": "fixture\n",
            "LICENSE": "fixture\n",
            ".gitignore": "ignored.kt\n",
        }.items():
            self.write(name, data)
        self.git("add", ".")
        self.git("-c", "user.name=fixture", "-c", "user.email=fixture@localhost",
                 "-c", "commit.gpgSign=false", "commit", "-m", "baseline")
        env = patch.dict(os.environ, {"REDUCTION_INTERNAL_BRANCH": "main"})
        env.start()
        self.addCleanup(env.stop)
        self.calls = {"gradle": 0, "tasks": [], "materialize": 0, "windows": 0, "frontend": 0}

    def git(self, *args):
        return subprocess.run(["git", *args], cwd=self.repo, check=True, capture_output=True)

    def write(self, path, content):
        target = self.repo / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(content.encode())

    def fake_materialize(self, snapshot, repo):
        self.calls["materialize"] += 1
        return {}

    def fake_gradle(self, snapshot, version, code, env, log_path, tasks, timing=None):
        self.calls["gradle"] += 1
        self.calls["tasks"].append(list(tasks))
        names = ("device/android/build.gradle.kts", "version.properties")
        manifest = "\n".join(builder.sha(snapshot / name) + "  " + name for name in names).encode()
        fingerprint = hashlib.sha256(manifest).hexdigest()
        for relative in ("device/android/build/outputs/apk/internal/app-internal.apk",
                         "device/windows/build/install/reduction/lib/desktop.jar"):
            target = snapshot / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            with ZipFile(target, "w") as archive:
                archive.writestr("reduction-source-manifest.txt", manifest)
                archive.writestr("reduction-source-version.txt", fingerprint)
        Path(log_path).write_text("fixture gradle\n")

    def fake_windows(self, source, distribution, output, version, channel, *, source_version):
        self.calls["windows"] += 1
        jar = distribution / "lib/desktop.jar"
        package = output / "fixture.zip"
        release_id = version + "-" + "a" * 32
        manifest = dict(schema=2, releaseId=release_id, sourceVersion=source_version,
                        channel=channel, files={"lib/desktop.jar": builder.sha(jar)})
        with ZipFile(package, "w") as archive:
            archive.write(jar, "bundle/lib/desktop.jar")
            archive.writestr("bundle/release-id.txt", release_id)
            archive.writestr("bundle/release-manifest.json", json.dumps(manifest))
        (output / "windows-receipt.json").write_text(json.dumps({"sourceVersion": source_version}))
        return package

    def fake_frontend(self, snapshot, distribution, evidence, env):
        self.calls["frontend"] += 1
        jar_sha = builder.sha(distribution / "lib/desktop.jar")
        report = frontend_fixture(jar_sha, 2)
        for scenario in report["scenarios"]:
            for image in scenario["screenshots"]:
                (evidence / image).write_bytes(PNG)
        (evidence / "report.json").write_text(json.dumps(report))
        quick = evidence.with_name("ui-regression")
        quick.mkdir()
        (quick / "report.json").write_text(json.dumps(quick_ui_fixture()))
        return builder.verify_frontend_report(evidence, jar_sha), builder.verify_quick_report(quick)

    def build(self, *, desktop_only=False, window_error=None, channel="internal"):
        windows = self.fake_windows
        if window_error is not None:
            def windows(*args, **kwargs):
                raise window_error
        with patch.object(builder, "materialize_inputs", side_effect=self.fake_materialize), \
                patch.object(qb, "_quick_gradle", side_effect=self.fake_gradle), \
                patch.object(builder, "verify_android_desktop", return_value="a" * 64), \
                patch.object(builder, "verify_frontend", side_effect=self.fake_frontend), \
                patch("windows_candidate.build_windows", side_effect=windows):
            return qb.build_quick(self.repo, self.state, desktop_only=desktop_only, channel=channel)

    def test_preview_version_is_the_next_product_version(self):
        self.assertEqual(qb.next_version("1.0.187"), "1.0.188")

    def test_quick_gradle_displays_the_preview_version(self):
        with patch("subprocess.run") as run:
            qb._quick_gradle(self.repo, "1.2.4", 73, {}, self.root / "gradle.log", [])
        self.assertIn("-PappDisplayVersion=1.2.4-preview", run.call_args.args[0])

    def test_quick_candidate_is_the_next_version_after_the_latest_sealed_release(self):
        self.state.mkdir(mode=0o700)
        sealed = self.state / "beta" / "1.4.2"
        sealed.mkdir(parents=True)
        (sealed / "seal.json").write_text(json.dumps({"version": "1.4.2", "channel": "beta"}))
        self.assertEqual(qb.sealed_version(self.state, "beta"), "1.4.2")
        result = self.build(channel="beta")
        self.assertEqual(result["versionName"], "1.4.3")
        self.assertEqual(result["channel"], "beta")

    def latest(self):
        return builder.receipt(qb.quick_root(self.state) / "latest.json")

    def folder(self, record):
        return qb.quick_root(self.state) / record["candidate"]

    def test_ic01_same_source_reuses_the_existing_candidate(self):
        first = self.build()
        gradle_calls = self.calls["gradle"]
        second = self.build()
        self.assertEqual(first, second)
        self.assertEqual(self.calls["gradle"], gradle_calls)
        self.assertEqual(self.calls["windows"], 1)

    def test_ic02_freeze_records_the_source_archive(self):
        result = self.build()
        folder = self.folder(result)
        self.assertEqual(builder.sha(folder / "source.tar"), result["sourceTarSha256"])
        self.assertEqual(result["head"], self.git("rev-parse", "HEAD").stdout.decode().strip())

    def test_ic03_no_previous_candidate_runs_every_lane(self):
        result = self.build()
        self.assertEqual(set(result["lanes"]), set(qb.QUICK_LANES))
        self.assertEqual(result["reused"], [])

    def test_ic04_changed_paths_select_the_lanes_that_run(self):
        self.build()
        before = self.calls["gradle"]
        self.write("runtime/chat/src/A.kt", "after kotlin\n")
        result = self.build()
        self.assertIn("desktop", result["lanes"])
        self.assertIn("windows-package", result["lanes"])
        self.assertIn("android", result["reused"])
        self.assertIn("frontend", result["reused"])
        tasks = self.calls["tasks"][-1]
        self.assertTrue(any(task.endswith(":installDist") for task in tasks))
        self.assertFalse(any(task.endswith(":assembleInternal") for task in tasks))
        self.assertEqual(self.calls["gradle"], before + 1)

    def test_ic05_unknown_path_runs_every_lane_instead_of_nothing(self):
        self.build()
        self.write("LICENSE", "changed\n")
        result = self.build()
        self.assertEqual(set(result["lanes"]), set(qb.QUICK_LANES))

    def test_ic06_selected_lane_runs(self):
        self.build()
        self.write("dev/checks/integration/frontend.mjs", "changed\n")
        result = self.build()
        self.assertEqual(result["lanes"], ["frontend"])
        # The frontend checks need the assembled web assets even when the desktop is reused.
        self.assertEqual(self.calls["tasks"][-1], [":assembleWebAssets"])

    def test_ic07_matching_lane_input_is_reused_without_running_it(self):
        self.build()
        gradle_calls = self.calls["gradle"]
        frontend_calls = self.calls["frontend"]
        self.write("runtime/chat/src/A.kt", "only kotlin\n")
        result = self.build()
        self.assertIn("frontend", result["reused"])
        self.assertEqual(self.calls["frontend"], frontend_calls)
        self.assertIn("android", result["reused"])
        self.assertEqual(self.calls["gradle"], gradle_calls + 1)  # only the desktop union ran

    def test_ic08_unselected_lane_with_a_new_input_hash_is_rebuilt(self):
        first = self.build()
        self.write("runtime/chat/src/A.kt", "kotlin changed\n")
        inputs = source_archive.inventory(self.repo)
        previous = self.latest()
        run, reuse, lane_inputs = qb.lane_plan(self.state, previous, inputs)
        self.assertIn("windows-package", run)  # forced by its desktop-JAR input, not selected
        self.assertIn("android", reuse)
        self.assertIn("frontend", reuse)
        self.assertNotEqual(lane_inputs["windows-package"], lane_inputs["frontend"])
        self.assertEqual(first["candidate"], previous["candidate"])

    def test_ic09_lanes_join_into_one_candidate_with_all_install_artifacts(self):
        result = self.build()
        folder = self.folder(result)
        self.assertTrue((folder / result["windows"]["name"]).is_file())
        self.assertTrue((folder / "windows-receipt.json").is_file())
        self.assertTrue((folder / result["android"]["name"]).is_file())
        self.assertTrue((folder.parent / result["frontendEvidence"]).is_dir())
        qb.verify_quick_stored(folder, result)

    def test_ic10_failing_lane_fails_the_candidate_and_names_lane_and_log(self):
        with self.assertRaises(qb.LaneFailure) as caught:
            self.build(window_error=RuntimeError("fixture Windows check failed"))
        self.assertIn("windows-package", str(caught.exception))
        self.assertIn("windows-package.log", str(caught.exception))
        failure = builder.receipt(qb.quick_root(self.state) / "last-failure.json")
        self.assertEqual(failure["lane"], "windows-package")
        self.assertTrue(Path(failure["log"]).is_file())
        candidates = [p for p in qb.quick_root(self.state).iterdir()
                      if p.is_dir() and builder.HASH.fullmatch(p.name)]
        self.assertEqual(candidates, [])

    def test_ic11_desktop_only_never_runs_or_requires_android(self):
        result = self.build(desktop_only=True)
        self.assertTrue(result["desktopOnly"])
        self.assertNotIn("android", result)
        self.assertNotIn("android", result["lanes"])
        self.assertNotIn("android", result["reused"])
        tasks = self.calls["tasks"][-1]
        self.assertFalse(any(task.endswith(":assembleInternal") for task in tasks))
        self.assertTrue((self.folder(result) / result["windows"]["name"]).is_file())
        qb.verify_quick_stored(self.folder(result), result)

    def test_ic12_quick_record_says_the_gate_did_not_run(self):
        result = self.build()
        self.assertIs(result["quick"], True)
        self.assertEqual(result["gate"], {"task": ":verifyRelease", "outcome": "not-run"})
        self.assertEqual(set(result["laneInputs"]), set(qb.QUICK_LANES))
        self.assertEqual(self.latest(), result)

    def test_ic16_quick_never_updates_the_sealed_pointer(self):
        result = self.build()
        internal = self.state / "internal"
        self.assertFalse((internal / "latest.json").exists())
        self.assertFalse((internal / result["candidate"]).exists())
        self.assertTrue((internal / "quick" / "latest.json").is_file())


if __name__ == "__main__":
    unittest.main()
