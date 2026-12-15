import contextlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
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

    def write_package(self, path, source_version, payload, changed=None):
        manifest = json.dumps(dict(schema=2, releaseId="1.0.0-" + "a" * 32,
                                   sourceVersion=source_version, files={})).encode()
        entries = {
            "bundle/release-manifest.json": manifest,
            "payload.bin": payload,
            "install-package.ps1": b"installer",
            "bundle/lib/desktop.jar": b"jar",
            "bundle/card-runtime/node/node.exe": b"node",
            "bundle/card-runtime/python/python.exe": b"python",
            "bundle/java/bin/java.exe": b"java",
            "bundle/java/release": b"release",
            "bundle/shell/ReductionPet.exe": b"pet",
            "bundle/shell/ReductionWorkspace.exe": b"workspace",
        }
        entries.update(changed or {})
        with ZipFile(path, "w") as archive:
            for name, data in sorted(entries.items()):
                archive.writestr(name, data)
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

    def run_checks(self, *, package=None, only=None, failed=False, report=None):
        self.active_package = package or self.package
        return windows_checks.run(self.active_package, self.source, state=self.state,
                                  evidence=self.evidence, only=only, failed=failed,
                                  powershell="powershell.exe", timeout=5, execute=self.fake(),
                                  report=report)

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

    def test_a_different_package_sha_reruns_only_checks_whose_inputs_changed(self):
        self.run_checks()
        self.calls.clear()
        self.assertEqual(self.run_checks(package=self.other), [])
        self.assertEqual(self.calls, [])
        frontend = self.root / "frontend.zip"
        self.write_package(frontend, "source-v1", b"first",
                           {"bundle/lib/desktop.jar": b"jar-next"})
        self.assertEqual(self.run_checks(package=frontend), [])
        self.assertEqual(set(self.calls), {"CARD01", "WORKSPACEHOST01", "REPLY01"})

    def test_one_failure_does_not_stop_the_others_and_lists_exactly_that_id(self):
        self.failures.add("CAPTURE01")
        failures = self.run_checks()
        self.assertEqual(failures, ["CAPTURE01"])
        self.assertEqual(set(self.calls), {check.id for check in windows_checks.CHECKS})
        record = json.loads((self.store() / "CAPTURE01.failed.json").read_text())
        self.assertEqual(len(record["output"]), windows_checks.FAILED_LINES)
        self.assertEqual(record["output"][-1], "line 49")

    def test_failure_keeps_bounded_report_files_beside_the_receipt(self):
        def execute(check, evidence, command, env, timeout):
            self.calls.append(check.id)
            (evidence / "service-diagnostics").mkdir(parents=True)
            (evidence / "service-diagnostics" / "report.json").write_text('{"status":"failed"}')
            (evidence / "checks").mkdir(parents=True)
            (evidence / "checks" / (check.id + ".json")).write_text("{}")
            (evidence / "tmp" / "scratch.json").write_text("{}")
            (evidence / "candidate-deadbeef").mkdir()
            (evidence / "candidate-deadbeef" / "payload.json").write_text("{}")
            (evidence / "reply.out.log").write_text("log\n")
            (evidence / "oversized.json").write_text(
                "x" * (windows_checks.FAILURE_REPORT_MAX_FILE_BYTES + 1))
            return 1, "boom\n"

        printed = io.StringIO()
        with contextlib.redirect_stdout(printed):
            failures = windows_checks.run(self.package, self.source, state=self.state,
                                          evidence=self.evidence, only=["SHELL01"],
                                          powershell="powershell.exe", timeout=5, execute=execute)
        self.assertEqual(failures, ["SHELL01"])
        kept = self.store() / ("SHELL01" + windows_checks.FAILURE_EVIDENCE_SUFFIX)
        self.assertTrue((kept / "service-diagnostics/report.json").is_file())
        self.assertTrue((kept / "checks/SHELL01.json").is_file())
        self.assertTrue((kept / "reply.out.log").is_file())
        self.assertFalse((kept / "tmp").exists())
        self.assertFalse((kept / "candidate-deadbeef").exists())
        self.assertFalse((kept / "oversized.json").exists())
        self.assertLessEqual(sum(path.stat().st_size for path in kept.rglob("*") if path.is_file()),
                             windows_checks.FAILURE_REPORT_MAX_TOTAL_BYTES)
        record = json.loads((self.store() / "SHELL01.failed.json").read_text())
        self.assertEqual(record["evidence"]["path"], str(kept))
        self.assertIn(str(kept), record["output"][-1])
        self.assertIn(str(kept), printed.getvalue())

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
        card = next(check for check in windows_checks.CHECKS if check.id == "CARD01")
        digest = windows_checks.check_inputs_sha256(self.package, self.source, card)
        (self.store() / "CARD01.json").unlink()
        (self.state / "windows-checks" / "inputs" / digest / "CARD01.json").unlink()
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
        (self.store() / "SHELL01.json").unlink()
        with self.assertRaisesRegex(ValueError, "SHELL01"):
            windows_checks.suite_receipts(self.package, self.source, state=self.state)

    def test_receipt_with_edited_inputs_is_ignored(self):
        self.run_checks()
        card = next(check for check in windows_checks.CHECKS if check.id == "CARD01")
        digest = windows_checks.check_inputs_sha256(self.package, self.source, card)
        for path in (self.store() / "CARD01.json",
                     self.state / "windows-checks" / "inputs" / digest / "CARD01.json"):
            record = json.loads(path.read_text())
            record["checkInputsSha256"] = "0" * 64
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

    def test_shared_desktop_checks_do_not_overlap(self):
        spans = {}
        def execute(check, evidence, command, env, timeout):
            started = time.monotonic()
            try:
                time.sleep(0.15)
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
        self.assertEqual(windows_checks.run(
            self.package, self.source, state=self.state, evidence=self.evidence,
            only=["WORKSPACEHOST01", "REPLY01"], powershell="powershell.exe",
            timeout=5, execute=execute), [])
        first, second = spans["WORKSPACEHOST01"], spans["REPLY01"]
        self.assertTrue(first[1] <= second[0] or second[1] <= first[0])

    def test_parallel_failures_keep_the_check_order(self):
        self.failures.update({"REPLY01", "CARD01", "CAPTURE01"})
        self.assertEqual(self.run_checks(), ["CARD01", "CAPTURE01", "REPLY01"])

    def test_report_names_the_reused_and_ran_checks(self):
        self.run_checks()
        reported = []
        self.assertEqual(self.run_checks(report=lambda reused, ran: reported.append((reused, ran))), [])
        self.assertEqual(reported, [([check.id for check in windows_checks.CHECKS], [])])

    def test_failure_summary_names_each_failed_check_with_its_last_output_lines(self):
        self.failures.update({"CAPTURE01", "INSTALL01"})
        self.assertEqual(self.run_checks(), ["CAPTURE01", "INSTALL01"])
        self.assertEqual(windows_checks.failure_summary(
            self.package, ["CAPTURE01", "INSTALL01"], state=self.state),
            ["CAPTURE01: line 47 / line 48 / line 49", "INSTALL01: line 47 / line 48 / line 49"])


class WindowsDigestParityTest(unittest.TestCase):
    """The two runners must hash the same script bytes from the one check list."""

    @classmethod
    def setUpClass(cls):
        cls.ps = Path(os.environ.get("REDUCTION_WINDOWS_POWERSHELL",
            "/mnt/c/Windows/System32/WindowsPowerShell/v1.0/powershell.exe"))
        if not cls.ps.is_file() or shutil.which("wslpath") is None:
            raise unittest.SkipTest("Digest parity requires Windows PowerShell through WSL")
        cls.repo = Path(__file__).resolve().parents[2]
        win_temp = subprocess.check_output([str(cls.ps), "-NoProfile", "-NonInteractive", "-Command",
            "[IO.Path]::GetTempPath()"], text=True).strip()
        posix_temp = subprocess.check_output(["wslpath", "-u", win_temp], text=True).strip()
        cls.temp = TemporaryDirectory(prefix="rd-digest-", dir=posix_temp)
        cls.addClassCleanup(cls.temp.cleanup)
        cls.folder = Path(cls.temp.name)
        # PowerShell cannot dot-source a \\wsl path reliably, so load the copy from the Windows drive.
        for name in ("windows-contracts.ps1", "checks.json"):
            shutil.copyfile(cls.repo / "dev/checks/platform/windows" / name, cls.folder / name)

    @staticmethod
    def native(path):
        return subprocess.check_output(["wslpath", "-w", str(path)], text=True).strip()

    def test_every_check_digest_matches_the_python_runner(self):
        command = (
            ". '" + self.native(self.folder / "windows-contracts.ps1") + "' "
            "-Package 'unused' -EvidenceDir 'unused';"
            "$definitions = @(Get-WindowsCheckDefinitions);"
            "$scripts = Get-WindowsCheckScripts '" + self.native(self.repo) + "';"
            "foreach ($definition in $definitions) {"
            "Write-Output ($definition.id + ' ' + (Get-ScriptsSha256 $scripts[$definition.id])) }")
        result = subprocess.run(
            [str(self.ps), "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
             "-Command", command],
            check=True, capture_output=True, text=True, errors="replace")
        actual = dict(line.split(" ", 1) for line in result.stdout.splitlines() if line.strip())
        expected = {check.id: windows_checks.scripts_sha256(self.repo, check.scripts)
                    for check in windows_checks.CHECKS}
        self.assertEqual(actual, expected)


if __name__ == "__main__":
    unittest.main()
