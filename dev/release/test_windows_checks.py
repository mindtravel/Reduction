import contextlib
import io
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import time
import unittest
from unittest.mock import patch
from zipfile import ZipFile

import windows_checks
from verify_windows_receipts import verify


class WindowsCheckReceiptTest(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.source = self.root / "source"
        for check in windows_checks.CHECKS:
            for name in check.scripts:
                path = self.source / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(name + "\n")
        self.package = self.root / "candidate.zip"
        self.write_package(self.package, "source-v1", b"first")
        self.other = self.root / "other.zip"
        self.write_package(self.other, "source-v1", b"second")
        self.state = self.root / "state"
        self.evidence = self.root / "evidence"
        self.calls = []
        self.active_package = self.package
        self.failures = set()

    def write_package(self, path, source_version, payload):
        manifest = json.dumps(dict(schema=2, releaseId="1.0.0-" + "a" * 32,
                                   sourceVersion=source_version, files={})).encode()
        with ZipFile(path, "w") as archive:
            archive.writestr("bundle/release-manifest.json", manifest)
            archive.writestr("payload.bin", payload)
        return path

    def store(self):
        return windows_checks.store_dir(self.state, windows_checks.package_identity(self.package)["packageSha256"])

    def fake(self):
        def execute(check, evidence, command, env, timeout):
            self.calls.append(check.id)
            if check.id in self.failures:
                return 1, "".join("line %d\n" % number for number in range(50))
            identity = windows_checks.package_identity(self.active_package)
            digest = windows_checks.scripts_sha256(self.source, check.scripts)
            target = evidence / "checks"
            target.mkdir(parents=True, exist_ok=True)
            record = dict(schema=1, check=check.id, **identity, scriptsSha256=digest,
                          completedUtc="2026-12-04T00:00:00Z")
            (target / (check.id + ".json")).write_text(json.dumps(record))
            return 0, "PASS " + check.id
        return execute

    def run_checks(self, *, package=None, only=None, failed=False):
        self.active_package = package or self.package
        return windows_checks.run(self.active_package, self.source, state=self.state,
                                  evidence=self.evidence, only=only, failed=failed,
                                  powershell="powershell.exe", timeout=5, execute=self.fake())

    def test_passed_check_is_not_run_again_for_the_same_package_and_scripts(self):
        failures = self.run_checks()
        self.assertEqual(failures, [])
        self.assertEqual(set(self.calls), {check.id for check in windows_checks.CHECKS})
        self.calls.clear()
        self.assertEqual(self.run_checks(), [])
        self.assertEqual(self.calls, [])

    def test_changing_one_check_script_reruns_only_that_check(self):
        self.run_checks()
        self.calls.clear()
        (self.source / "dev/checks/platform/windows/pet-capture.ps1").write_text("changed\n")
        self.assertEqual(self.run_checks(), [])
        self.assertEqual(self.calls, ["CAPTURE01"])

    def test_a_different_package_sha_reruns_everything(self):
        self.run_checks()
        self.calls.clear()
        self.assertEqual(self.run_checks(package=self.other), [])
        self.assertEqual(set(self.calls), {check.id for check in windows_checks.CHECKS})

    def test_one_failure_does_not_stop_the_others_and_lists_exactly_that_id(self):
        self.failures.add("CAPTURE01")
        failures = self.run_checks()
        self.assertEqual(failures, ["CAPTURE01"])
        self.assertEqual(set(self.calls), {check.id for check in windows_checks.CHECKS})
        record = json.loads((self.store() / "CAPTURE01.failed.json").read_text())
        self.assertEqual(len(record["output"]), windows_checks.FAILED_LINES)
        self.assertEqual(record["output"][-1], "line 49")

    def test_cli_exit_lists_exactly_the_failed_ids(self):
        self.failures.add("SHELL01")
        output = io.StringIO()
        with patch.object(windows_checks, "_execute", self.fake()), contextlib.redirect_stdout(output):
            code = windows_checks.main(["run", "--package", str(self.package), "--source", str(self.source),
                                        "--state", str(self.state), "--evidence", str(self.evidence),
                                        "--timeout", "5"])
        self.assertEqual(code, 1)
        self.assertEqual(output.getvalue().strip(), "FAILED SHELL01")

    def test_failed_runs_only_the_ids_without_a_valid_receipt(self):
        self.run_checks()
        self.calls.clear()
        (self.store() / "CARD01.json").unlink()
        self.assertEqual(self.run_checks(failed=True), [])
        self.assertEqual(self.calls, ["CARD01"])

    def test_suite_receipts_satisfy_verify_and_missing_required_check_refuses(self):
        self.run_checks()
        self.assertTrue((self.store() / "INSTALL01.json").is_file())
        receipts = windows_checks.suite_receipts(self.package, self.source, state=self.state,
                                                evidence=self.evidence)
        self.assertEqual(set(verify(receipts)), {"schema", "packageSha256", "manifestSha256",
                                                 "sourceVersion", "releaseId", "checks", "runId",
                                                 "commit", "repository"})
        for suite in ("package", "interactive"):
            self.assertEqual(json.loads((self.evidence / (suite + ".json")).read_text())["schema"], 1)
        (self.store() / "RELAY01.json").unlink()
        with self.assertRaisesRegex(ValueError, "RELAY01"):
            windows_checks.suite_receipts(self.package, self.source, state=self.state)

    def test_receipt_with_edited_package_sha_is_ignored(self):
        self.run_checks()
        path = self.store() / "CARD01.json"
        record = json.loads(path.read_text())
        record["packageSha256"] = "0" * 64
        path.write_text(json.dumps(record))
        self.assertEqual([check.id for check in windows_checks.plan(self.package, self.source, state=self.state)],
                         ["CARD01"])
        self.calls.clear()
        self.assertEqual(self.run_checks(), [])
        self.assertEqual(self.calls, ["CARD01"])

    def test_independent_checks_overlap_in_the_bounded_pool(self):
        spans = {}
        def execute(check, evidence, command, env, timeout):
            started = time.monotonic()
            try:
                time.sleep(0.2)
                identity = windows_checks.package_identity(self.active_package)
                digest = windows_checks.scripts_sha256(self.source, check.scripts)
                target = evidence / "checks"
                target.mkdir(parents=True, exist_ok=True)
                (target / (check.id + ".json")).write_text(json.dumps(
                    dict(schema=1, check=check.id, **identity, scriptsSha256=digest,
                         completedUtc="2026-12-04T00:00:00Z")))
                return 0, "PASS " + check.id
            finally:
                spans[check.id] = (started, time.monotonic())
        start = time.monotonic()
        failures = windows_checks.run(self.package, self.source, state=self.state,
                                      evidence=self.evidence, only=["CARD01", "GESTURE01"],
                                      powershell="powershell.exe", timeout=5, execute=execute)
        elapsed = time.monotonic() - start
        self.assertEqual([], failures)
        self.assertEqual({"CARD01", "GESTURE01"}, set(spans))
        self.assertLess(elapsed, sum(end - begin for begin, end in spans.values()))
        self.assertTrue(spans["CARD01"][0] < spans["GESTURE01"][1]
                        and spans["GESTURE01"][0] < spans["CARD01"][1])

    def test_parallel_failures_keep_the_check_order(self):
        self.failures.update({"REPLY01", "CARD01", "CAPTURE01"})
        self.assertEqual(self.run_checks(), ["CARD01", "CAPTURE01", "REPLY01"])


if __name__ == "__main__":
    unittest.main()
