"""Prepare failures keep their staged test evidence before the temporary tree disappears."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import channels


CANDIDATE = "a" * 64
SOURCE = "c" * 64
JUNIT = """<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="fixture" tests="2" failures="1" errors="1">
  <testcase classname="com.example.CalculatorTest" name="adds">
    <failure message="{message}">stack trace</failure>
  </testcase>
  <testcase classname="com.example.CalculatorTest" name="subtracts">
    <error message="boom">trace</error>
  </testcase>
</testsuite>
""".format(message="x" * 600)


class Host:
    channel = "beta"
    host = "fixture"
    directory = "/files/beta"
    manifest_url = "https://example.test/files/beta/manifest.json"

    def manifest_or_none(self):
        return None

    def windows_release(self, raw, manifest):
        return None


class PrepareEvidenceTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.state = self.root / "state"
        self.state.mkdir(mode=0o700)
        self.enter = patch.object(channels, "STATE", self.state)
        self.enter.start()
        self.addCleanup(self.enter.stop)

    def unpack_fixture(self, archive, source, expected):
        for name in ("dev/release/android_publish.py", "dev/release/run-windows-candidate.ps1"):
            path = source / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("fixture")

    def test_failed_android_step_keeps_failure_receipt_tests_output_and_logs(self):
        internal = self.state / "internal" / CANDIDATE
        channels.save(internal / "candidate.json", {
            "candidate": CANDIDATE, "sourceTarSha256": "b" * 64,
            "sourceVersion": SOURCE, "versionCode": 42})

        def failed_android(command, *, cwd, check):
            source = Path(cwd)
            results = source / "shared/application/build/test-results/testReleaseUnitTest"
            results.mkdir(parents=True)
            (results / "TEST-com.example.CalculatorTest.xml").write_text(JUNIT)
            output = Path(command[command.index("--output") + 1])
            output.mkdir()
            (output / "android-receipt.json").write_text("{}")
            (source / "prepare.log").write_text("android failed\n")
            raise subprocess.CalledProcessError(7, command)

        with patch.dict(os.environ, {"REDUCTION_UPDATE_ROUTE_HELPER": "",
                                     "REDUCTION_UPDATE_ROUTE_CONFIG_SHA256": ""}), \
                patch.object(channels, "unpack_source", self.unpack_fixture), \
                patch("internal_build.materialize_inputs"), \
                patch.object(channels.subprocess, "run", failed_android):
            with self.assertRaises(subprocess.CalledProcessError):
                channels.prepare_candidate(Host(), "1.2.3", CANDIDATE)

        receipts = list((self.state / "beta/failures/1.2.3").glob("*/failure.json"))
        self.assertEqual(len(receipts), 1)
        evidence = receipts[0].parent
        failure = json.loads(receipts[0].read_text())
        self.assertEqual(failure["version"], "1.2.3")
        self.assertEqual(failure["candidate"], CANDIDATE)
        self.assertEqual(failure["stage"], "android")
        self.assertEqual(failure["error"], "Subprocess exited 7")
        self.assertEqual(failure["failingTests"], [
            {"module": "shared/application", "classname": "com.example.CalculatorTest",
             "name": "adds", "message": "x" * 500},
            {"module": "shared/application", "classname": "com.example.CalculatorTest",
             "name": "subtracts", "message": "boom"},
        ])
        self.assertTrue((evidence / "output/android-receipt.json").is_file())
        self.assertTrue((evidence / "test-results/shared/application/TEST-com.example.CalculatorTest.xml").is_file())
        self.assertTrue((evidence / "logs/source/prepare.log").is_file())
        self.assertEqual(evidence.stat().st_mode & 0o777, 0o700)
        self.assertEqual(list((self.state / "beta").glob(".prepare-*")), [])


    def test_successful_prepare_removes_the_versions_failure_evidence(self):
        folder = self.state / "beta/1.2.3"
        channels.save(folder / "seal.json", {
            "channel": "beta", "version": "1.2.3", "candidate": CANDIDATE, "code": 43})
        channels.save(folder.parent / "failures/1.2.3/20260101T000000/failure.json", {
            "version": "1.2.3", "candidate": CANDIDATE, "error": "old failure"})
        self.assertEqual(channels.prepare_candidate(Host(), "1.2.3", CANDIDATE), folder)
        self.assertFalse((folder.parent / "failures/1.2.3").exists())


if __name__ == "__main__":
    unittest.main()
