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
            "platform/android/build.gradle.kts": "fixture",
            "settings.gradle.kts": "fixture\n",
            "dev/release/stages.json": "{}\n",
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
        self.calls = {"gradle": 0, "tasks": [], "names": [], "materialize": 0, "windows": 0, "frontend": 0,
                      "windows_options": []}

    def git(self, *args):
        return subprocess.run(["git", *args], cwd=self.repo, check=True, capture_output=True)

    def write(self, path, content):
        target = self.repo / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(content.encode())

    def fake_materialize(self, snapshot, repo):
        self.calls["materialize"] += 1
        return {}

    def fake_gradle(self, snapshot, version, code, env, log_path, tasks, timing=None, name="quick.gradle"):
        self.calls["gradle"] += 1
        self.calls["names"].append(name)
        self.calls["tasks"].append(list(tasks))
        names = ("platform/android/build.gradle.kts", "dev/release/stages.json")
        manifest = "\n".join(builder.sha(snapshot / name) + "  " + name for name in names).encode()
        fingerprint = hashlib.sha256(manifest).hexdigest()
        for relative in ("platform/android/build/outputs/apk/debug/android-debug.apk",
                         "platform/windows/build/install/reduction/lib/desktop.jar"):
            target = snapshot / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            with ZipFile(target, "w") as archive:
                archive.writestr("reduction-source-manifest.txt", manifest)
                archive.writestr("reduction-source-version.txt", fingerprint)
        web = snapshot / "build/generated/webAssets"
        (web / "js").mkdir(parents=True, exist_ok=True)
        (web / "index.html").write_text("fixture index\n", encoding="utf-8")
        (web / "js/app.js").write_text("fixture app\n", encoding="utf-8")
        Path(log_path).write_text("fixture gradle\n")

    def fake_windows(self, source, distribution, output, version, channel, *, source_version,
                     checks=True, **kwargs):
        self.calls["windows"] += 1
        self.calls["windows_options"].append(checks)
        jar = distribution / "lib/desktop.jar"
        package = output / "fixture.zip"
        release_id = version + "-" + "a" * 32
        manifest = dict(schema=2, releaseId=release_id, sourceVersion=source_version,
                        channel=channel, files={"lib/desktop.jar": builder.sha(jar)})
        with ZipFile(package, "w") as archive:
            archive.write(jar, "bundle/lib/desktop.jar")
            archive.writestr("bundle/release-id.txt", release_id)
            archive.writestr("bundle/release-manifest.json", json.dumps(manifest))
        receipt = {"sourceVersion": source_version}
        if not checks:
            receipt["checksOutcome"] = "not-run"
        (output / "windows-receipt.json").write_text(json.dumps(receipt))
        return package

    def fake_frontend(self, snapshot, distribution, evidence, env, **kwargs):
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

    def build(self, *, desktop_only=False, window_error=None, channel="internal", defer_checks=False):
        windows = self.fake_windows
        if window_error is not None:
            def windows(*args, **kwargs):
                raise window_error
        with patch.object(builder, "materialize_inputs", side_effect=self.fake_materialize), \
                patch.object(qb, "_quick_gradle", side_effect=self.fake_gradle), \
                patch.object(builder, "verify_android_desktop", return_value="a" * 64), \
                patch.object(builder, "verify_frontend", side_effect=self.fake_frontend), \
                patch("windows_candidate.build_windows", side_effect=windows):
            return qb.build_quick(self.repo, self.state, desktop_only=desktop_only, channel=channel,
                                  defer_checks=defer_checks)

    def test_quick_gradle_displays_the_preview_version(self):
        with patch("subprocess.run") as run:
            qb._quick_gradle(self.repo, "1.2.4", 73, {}, self.root / "gradle.log", [])
        self.assertIn("-PappDisplayVersion=1.2.4-preview", run.call_args.args[0])

    def test_quick_candidate_is_the_next_version_after_the_latest_sealed_release(self):
        self.state.mkdir(mode=0o700)
        sealed = self.state / "beta" / "1.4.2"
        sealed.mkdir(parents=True)
        (sealed / "seal.json").write_text(json.dumps({"version": "1.4.2", "channel": "beta", "code": 90}))
        result = self.build(channel="beta")
        self.assertEqual(result["versionName"], "1.4.3")
        self.assertEqual(result["channel"], "beta")

    def test_beta_preview_runs_the_cross_device_check_before_anything_is_built(self):
        self.build(channel="beta")
        self.assertEqual(self.calls["tasks"][0], [qb.CROSS_DEVICE_TASK])
        self.assertNotIn(qb.CROSS_DEVICE_TASK, [task for tasks in self.calls["tasks"][1:] for task in tasks])

    def test_beta_gradle_runs_are_timed_under_distinct_names(self):
        self.build(channel="beta")
        self.assertEqual(len(self.calls["names"]), len(set(self.calls["names"])))

    def test_internal_quick_candidate_does_not_run_the_cross_device_check(self):
        self.build()
        self.assertNotIn(qb.CROSS_DEVICE_TASK, [task for tasks in self.calls["tasks"] for task in tasks])

    def test_failed_cross_device_check_stops_the_beta_preview_and_names_its_lane(self):
        original = self.fake_gradle

        def failing(snapshot, version, code, env, log_path, tasks, timing=None, name="quick.gradle"):
            if qb.CROSS_DEVICE_TASK in tasks:
                self.calls["tasks"].append(list(tasks))
                raise subprocess.CalledProcessError(1, ["gradle"])
            return original(snapshot, version, code, env, log_path, tasks, timing, name)

        self.fake_gradle = failing
        with self.assertRaises(qb.LaneFailure) as caught:
            self.build(channel="beta")
        self.assertEqual(caught.exception.lane, "cross-device")
        self.assertEqual(self.calls["tasks"], [[qb.CROSS_DEVICE_TASK]])
        self.assertEqual(self.calls["windows"], 0)
        failure = json.loads((qb.quick_root(self.state) / "last-failure.json").read_text())
        self.assertEqual(failure["lane"], "cross-device")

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

    def test_quick_build_checks_the_worktree_identity_once_before_and_after_capture(self):
        original = source_archive.worktree_identity
        calls = []

        def counting(repo):
            calls.append(repo)
            return original(repo)

        with patch.object(source_archive, "worktree_identity", side_effect=counting):
            self.build()
        self.assertEqual(len(calls), 2)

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
        self.assertFalse(any(task.endswith(":assembleDebug") for task in tasks))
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
        self.assertFalse(any(task.endswith(":assembleDebug") for task in tasks))
        self.assertTrue((self.folder(result) / result["windows"]["name"]).is_file())
        qb.verify_quick_stored(self.folder(result), result)

    def test_ic12_quick_record_says_the_gate_did_not_run(self):
        result = self.build()
        self.assertIs(result["quick"], True)
        self.assertEqual(result["gate"], {"task": ":verifyRelease", "outcome": "not-run"})
        self.assertEqual(set(result["laneInputs"]), set(qb.QUICK_LANES))
        self.assertEqual(self.latest(), result)

    def test_defer_checks_builds_installable_artifacts_without_running_checks(self):
        result = self.build(desktop_only=True, defer_checks=True)
        self.assertEqual(self.calls["frontend"], 0)
        self.assertEqual(self.calls["windows"], 1)
        self.assertEqual(self.calls["windows_options"], [False])
        self.assertNotIn("frontendEvidence", result)
        self.assertEqual(result["checks"]["frontend"]["outcome"], "not-run")
        self.assertEqual(result["checks"]["windows"]["outcome"], "not-run")
        self.assertEqual(result["webAssets"]["name"], "web-assets.tar")
        folder = self.folder(result)
        self.assertTrue((folder / "web-assets.tar").is_file())
        self.assertTrue((folder / result["windows"]["name"]).is_file())
        qb.verify_quick_stored(folder, result)
        tasks = self.calls["tasks"][-1]
        self.assertTrue(any(task.endswith(":installDist") for task in tasks))
        self.assertIn(":assembleWebAssets", tasks)

    def test_post_install_frontend_check_updates_the_quick_candidate(self):
        import channels
        result = self.build(desktop_only=True, defer_checks=True)
        candidate = result["candidate"]
        log = self.root / "frontend.log"
        outcome = self.root / "frontend.json"
        with patch.object(channels, "STATE", self.state), \
                patch.object(builder, "materialize_inputs", side_effect=self.fake_materialize), \
                patch.object(builder, "verify_frontend", side_effect=self.fake_frontend):
            record = channels.run_quick_check_group(candidate, "frontend", log_path=log, result_path=outcome)
        self.assertEqual(record["outcome"], "passed", record)
        self.assertEqual(self.calls["frontend"], 1)
        updated = builder.receipt(self.folder(result) / "candidate.json")
        self.assertEqual(updated["checks"]["frontend"]["outcome"], "passed")
        self.assertTrue(updated["frontendEvidence"].endswith("/journey"))
        self.assertEqual(json.loads(outcome.read_text())["outcome"], "passed")
        qb.verify_quick_stored(self.folder(result), updated)

    def test_post_install_frontend_failure_names_the_assertion_and_log(self):
        import channels
        result = self.build(desktop_only=True, defer_checks=True)
        candidate = result["candidate"]
        log = self.root / "frontend.log"
        outcome = self.root / "frontend.json"

        def failing(snapshot, distribution, evidence, env, **kwargs):
            log.write_text("✖ chat-composer (10ms)\n"
                           "  AssertionError [ERR_ASSERTION]: composer did not clear\n", encoding="utf-8")
            raise RuntimeError("fixture frontend failure")

        with patch.object(channels, "STATE", self.state), \
                patch.object(builder, "materialize_inputs", side_effect=self.fake_materialize), \
                patch.object(builder, "verify_frontend", side_effect=failing):
            record = channels.run_quick_check_group(candidate, "frontend", log_path=log, result_path=outcome)
        self.assertEqual(record["outcome"], "failed")
        self.assertEqual(record["failures"][0]["task"], "chat-composer")
        self.assertIn("composer did not clear", record["failures"][0]["message"])
        self.assertEqual(record["log"], str(log))
        updated = builder.receipt(self.folder(result) / "candidate.json")
        self.assertEqual(updated["checks"]["frontend"]["outcome"], "failed")
        self.assertNotIn("frontendEvidence", updated)
        self.assertEqual(json.loads(outcome.read_text())["outcome"], "failed")

    def test_post_install_windows_check_runs_on_the_built_package(self):
        import channels
        result = self.build(desktop_only=True, defer_checks=True)
        candidate = result["candidate"]
        log = self.root / "windows.log"
        outcome = self.root / "windows.json"
        seen = {}

        def passing(package, source, **kwargs):
            seen["package"] = Path(package)
            seen["source"] = Path(source)
            seen["has_version"] = (Path(source) / "dev/release/stages.json").is_file()
            return [], []

        with patch.object(channels, "STATE", self.state), \
                patch("windows_candidate.check_built_package", side_effect=passing):
            record = channels.run_quick_check_group(candidate, "windows", log_path=log, result_path=outcome)
        self.assertEqual(record["outcome"], "passed", record)
        self.assertEqual(seen["package"], self.folder(result) / result["windows"]["name"])
        self.assertTrue(seen["has_version"])
        updated = builder.receipt(self.folder(result) / "candidate.json")
        self.assertEqual(updated["checks"]["windows"]["outcome"], "passed")
        qb.verify_quick_stored(self.folder(result), updated)

    def test_post_install_windows_failure_names_the_failed_check(self):
        import channels
        result = self.build(desktop_only=True, defer_checks=True)
        candidate = result["candidate"]
        log = self.root / "windows.log"
        outcome = self.root / "windows.json"

        def failing(package, source, **kwargs):
            return ["CARD01"], ["CARD01: detail 1 / detail 2 / detail 3"]

        with patch.object(channels, "STATE", self.state), \
                patch("windows_candidate.check_built_package", side_effect=failing):
            record = channels.run_quick_check_group(candidate, "windows", log_path=log, result_path=outcome)
        self.assertEqual(record["outcome"], "failed")
        self.assertEqual(record["failures"][0]["task"], "CARD01")
        self.assertIn("detail 1 / detail 2 / detail 3", record["failures"][0]["message"])
        updated = builder.receipt(self.folder(result) / "candidate.json")
        self.assertEqual(updated["checks"]["windows"]["outcome"], "failed")

    def test_quick_gate_failure_records_the_failed_task_and_message(self):
        import channels
        import subprocess
        result = self.build(desktop_only=True, defer_checks=True)
        candidate = result["candidate"]
        outcome = self.root / "gate.json"

        def failing_gate(snapshot, version, code, env, stream, verify_gate=True):
            report = Path(snapshot) / "build/reports/verify-release/summary.json"
            report.parent.mkdir(parents=True)
            report.write_text(json.dumps({"passed": 2, "failed": [
                {"task": ":runtime:api:test", "message": "expected:<1> but was:<2>"}], "notRun": []}))
            raise subprocess.CalledProcessError(1, ["gradle"])

        with patch.object(channels, "STATE", self.state), \
                patch.object(builder, "materialize_inputs", side_effect=self.fake_materialize), \
                patch.object(builder, "gradle", side_effect=failing_gate):
            status = channels.run_quick_gate(candidate, result_path=outcome)
        self.assertNotEqual(status, 0)
        record = json.loads(outcome.read_text())
        self.assertEqual(record["outcome"], "failed")
        self.assertEqual(record["failures"][0]["task"], ":runtime:api:test")
        self.assertEqual(record["failures"][0]["message"], "expected:<1> but was:<2>")
        self.assertTrue(Path(record["log"]).is_file())
        updated = builder.receipt(self.folder(result) / "candidate.json")
        self.assertEqual(updated["gate"]["outcome"], "failed")
        self.assertEqual(updated["checks"]["verifyRelease"]["outcome"], "failed")

    def test_prepare_refuses_a_quick_candidate_whose_post_install_check_failed(self):
        import channels
        result = self.build(desktop_only=True, defer_checks=True)
        candidate = result["candidate"]
        with patch.object(channels, "STATE", self.state):
            with patch("windows_candidate.check_built_package",
                       return_value=(["CARD01"], ["CARD01: detail"])):
                record = channels.run_quick_check_group(candidate, "windows",
                                                        log_path=self.root / "windows.log")
            self.assertEqual(record["outcome"], "failed")
            with self.assertRaisesRegex(ValueError, "quick candidate"):
                channels.prepare_candidate("beta", "1.2.3", candidate)

    def test_status_reads_old_and_new_try_receipts(self):
        import channels
        import contextlib
        import io
        for folder in (self.state, self.state / "beta"):
            folder.mkdir(mode=0o700, parents=True, exist_ok=True)
            os.chmod(folder, 0o700)
        old = {"schema": 1, "channel": "beta", "candidate": "a" * 64, "version": "1.2.3",
               "quick": True, "sealed": False, "releaseId": "r", "status": "installed-unsealed",
               "gate": {"task": ":verifyRelease", "outcome": "passed"}, "at": "fixture"}
        (self.state / "beta" / "try.json").write_text(json.dumps(old))
        with patch.object(channels, "STATE", self.state), \
                contextlib.redirect_stdout(io.StringIO()) as out:
            channels.main(["status"])
        self.assertEqual(json.loads(out.getvalue())["betaTry"]["summary"],
                         "本机装的是未过门禁的候选，门禁结论：通过")
        new = {**old, "install": {"outcome": "passed"},
               "build": {"outcome": "passed"},
               "gate": {"task": ":verifyRelease", "outcome": "failed"},
               "checks": {"frontend": {"task": "frontend", "outcome": "failed"},
                          "windows": {"task": "windows-checks", "outcome": "passed"},
                          "verifyRelease": {"task": ":verifyRelease", "outcome": "failed"}}}
        (self.state / "beta" / "try.json").write_text(json.dumps(new))
        with patch.object(channels, "STATE", self.state), \
                contextlib.redirect_stdout(io.StringIO()) as out:
            channels.main(["status"])
        summary = json.loads(out.getvalue())["betaTry"]["summary"]
        self.assertIn("门禁结论：失败", summary)
        self.assertIn("界面：失败", summary)
        self.assertIn("Windows 真机：通过", summary)
        failed_install = {**new, "install": {"outcome": "failed"}}
        (self.state / "beta" / "try.json").write_text(json.dumps(failed_install))
        with patch.object(channels, "STATE", self.state), \
                contextlib.redirect_stdout(io.StringIO()) as out:
            channels.main(["status"])
        self.assertEqual(json.loads(out.getvalue())["betaTry"]["summary"],
                         "试装安装失败，未运行检查")

    def test_ic16_quick_never_updates_the_sealed_pointer(self):
        result = self.build()
        internal = self.state / "build"
        self.assertFalse((internal / "latest.json").exists())
        self.assertFalse((internal / result["candidate"]).exists())
        self.assertTrue((internal / "quick" / "latest.json").is_file())


if __name__ == "__main__":
    unittest.main()
