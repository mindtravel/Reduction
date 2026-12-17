"""Failure logs name the failed task and the first assertion in one place."""
import json
from pathlib import Path
import tempfile
import unittest

import release_failure


class ReleaseFailureTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)

    def log(self, text, name="run.log"):
        path = self.root / name
        path.write_text(text, encoding="utf-8")
        return path

    def test_gradle_task_failure_names_the_task_and_the_first_assertion(self):
        path = self.log("""\
> Task :plugin:standard:cards:format:verifyRoutes FAILED

FAILURE: Build failed with an exception.

* What went wrong:
Execution failed for task ':plugin:standard:cards:format:verifyRoutes'.
> Expected routes to match the catalog
> second detail line

* Try:
Run with --stacktrace option to get the stack trace.
""")
        failure = release_failure.describe(path)
        self.assertEqual(failure["task"], ":plugin:standard:cards:format:verifyRoutes")
        self.assertEqual(failure["message"], "Expected routes to match the catalog")
        self.assertEqual(failure["log"], str(path))

    def test_junit_test_failure_prefers_the_assertion_over_gradle_boilerplate(self):
        path = self.log("""\
com.example.CalculatorTest > adds FAILED
    java.lang.AssertionError: expected:<2> but was:<3>
        at org.junit.Assert.fail(Assert.java:89)

> Task :platform:android:testBetaUnitTest FAILED
Execution failed for task ':platform:android:testBetaUnitTest'.
""")
        failure = release_failure.describe(path)
        self.assertIn("CalculatorTest", failure["task"])
        self.assertIn("adds", failure["task"])
        self.assertEqual(failure["message"], "java.lang.AssertionError: expected:<2> but was:<3>")

    def test_node_stage_failure_names_the_stage_and_assertion(self):
        path = self.log("""\
✖ chat-composer (412ms)
  AssertionError [ERR_ASSERTION]: expected composer to clear
      at run (dev/checks/integration/ui-pipeline.mjs:12:3)

Failed: chat-composer (logs/chat-composer.log)
""")
        failure = release_failure.describe(path)
        self.assertEqual(failure["task"], "chat-composer")
        self.assertEqual(failure["message"], "AssertionError [ERR_ASSERTION]: expected composer to clear")

    def test_gate_summary_wins_when_it_lists_failed_tasks_and_messages(self):
        summary = self.root / "summary.json"
        summary.write_text(json.dumps({
            "passed": 4,
            "failed": [{"task": ":a:test", "message": "first failure"},
                       {"task": ":b:test", "message": "second failure"}],
            "notRun": [{"task": ":c:verify", "reason": "blocked by :a:test"}],
        }), encoding="utf-8")
        path = self.log("FAILURE: Build failed with an exception.\nExecution failed for task ':a:test'.\n")
        failure = release_failure.describe(path, summary=summary)
        self.assertEqual(failure["task"], ":a:test")
        self.assertEqual(failure["message"], "first failure")
        self.assertEqual(failure["log"], str(path))

    def test_windows_failure_lines_keep_the_check_id_and_detail(self):
        path = self.log("windows checks: reused none; ran CARD01, INSTALL01\nFAILED INSTALL01\n")
        failure = release_failure.describe(path, failures=[
            {"check": "INSTALL01", "detail": "detail 2 / detail 3 / detail 4"}])
        self.assertEqual(failure["task"], "INSTALL01")
        self.assertEqual(failure["message"], "detail 2 / detail 3 / detail 4")

    def test_missing_log_and_plain_error_still_produce_a_readable_reason(self):
        missing = self.root / "missing.log"
        failure = release_failure.describe(missing, task="desktop", error="Subprocess exited 1")
        self.assertEqual(failure["task"], "desktop")
        self.assertEqual(failure["message"], "Subprocess exited 1")
        self.assertEqual(failure["log"], str(missing))

    def test_cli_prints_json_for_the_shell_entry_point(self):
        path = self.log("Execution failed for task ':verifyRelease'.\n> fixture assertion\n")
        import contextlib
        import io
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            status = release_failure.main(["--log", str(path)])
        self.assertEqual(status, 0)
        record = json.loads(output.getvalue())
        self.assertEqual(record["task"], ":verifyRelease")
        self.assertEqual(record["message"], "fixture assertion")
        self.assertEqual(record["log"], str(path))


if __name__ == "__main__":
    unittest.main()
