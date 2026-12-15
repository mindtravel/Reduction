"""Early branch checks read the existing module and Windows check manifests."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
import unittest

import early_checks
import stages

REPO = Path(__file__).resolve().parents[2]


class EarlyChecksTest(unittest.TestCase):
    def test_two_early_checks_run_together_in_task_build_slots(self):
        work = tempfile.TemporaryDirectory(prefix="early-checks-")
        self.addCleanup(work.cleanup)
        root = Path(work.name) / "project"
        for name in ("dev/release", "dev/build", "module", "build/reports"):
            (root / name).mkdir(parents=True)
        shutil.copyfile(REPO / "dev/release/release.sh", root / "dev/release/release.sh")
        shutil.copyfile(REPO / "dev/release/early_checks.py", root / "dev/release/early_checks.py")
        shutil.copyfile(REPO / "dev/build/build-lock.sh", root / "dev/build/build-lock.sh")
        (root / "dev/build/env.sh").write_text("# fixture\n")
        (root / "dev/release/requirements.py").write_text(
            "def load_requirements(root):\n    return {}\n"
            "def windows_environment(env, **kwargs):\n    return dict(env)\n")
        (root / "dev/release/windows_checks.py").write_text("CHECKS = []\n")
        (root / "module/build.gradle.kts").write_text("// base\n")
        git_env = {**os.environ, "GIT_AUTHOR_NAME": "fixture", "GIT_AUTHOR_EMAIL": "f@localhost",
                   "GIT_COMMITTER_NAME": "fixture", "GIT_COMMITTER_EMAIL": "f@localhost"}
        subprocess.run(["git", "init", "-b", "main"], cwd=root, check=True,
                       capture_output=True, env=git_env)
        subprocess.run(["git", "add", "-A"], cwd=root, check=True, capture_output=True, env=git_env)
        subprocess.run(["git", "commit", "-m", "base"], cwd=root, check=True,
                       capture_output=True, env=git_env)
        (root / "module/build.gradle.kts").write_text("// base\n// changed\n")
        fake = root / "fake-gradle"
        fake.write_text("""#!/usr/bin/env bash
set -euo pipefail
for arg in "$@"; do
    if [ "$arg" = ":writeGateTaskList" ]; then
        printf '{"projects":{":module":["test"]}}\\n' > "$FIXTURE_ROOT/build/reports/gate-tasks.json"
        exit 0
    fi
    if [ "$arg" = "--dry-run" ]; then
        printf ':module:test SKIPPED\\n'
        exit 0
    fi
    if [ "$arg" = ":module:test" ]; then
        printf '%s\\n' "$TEST_ID" > "$TEST_STARTED"
        IFS= read -r _
        exit 0
    fi
done
exit 0
""")
        fake.chmod(0o755)
        state = Path(work.name) / "state"
        base_env = {key: value for key, value in os.environ.items()
                    if key not in ("REDUCTION_BUILD_LOCK_HELD", "REDUCTION_BUILD_SLOT_HELD",
                                   "REDUCTION_TASK_BUILD_SLOTS")}
        base_env.update({"XDG_STATE_HOME": str(state), "HOME": str(Path(work.name) / "home"),
                         "GRADLE": str(fake), "FIXTURE_ROOT": str(root),
                         "PYTHONPATH": str(root)})
        processes = []

        def start(name):
            started = Path(work.name) / f"{name}.started"
            env = {**base_env, "TEST_ID": name, "TEST_STARTED": str(started)}
            process = subprocess.Popen(
                ["bash", str(root / "dev/release/release.sh"), "early-checks", "--base", "HEAD"],
                cwd=root, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                stderr=subprocess.PIPE, text=True)
            processes.append(process)
            return process, started

        try:
            first, first_started = start("first")
            second, second_started = start("second")
            deadline = time.monotonic() + 20
            while (not first_started.exists() or not second_started.exists()) and time.monotonic() < deadline:
                if first.poll() is not None or second.poll() is not None:
                    break
                time.sleep(0.05)
            self.assertTrue(first_started.exists(), "the first early-checks never reached the module gate")
            self.assertTrue(second_started.exists(),
                            "the second early-checks waited for the first instead of sharing a slot")
            for process in (first, second):
                process.stdin.write("\n")
                process.stdin.flush()
            for process in (first, second):
                out, err = process.communicate(timeout=30)
                self.assertEqual(process.returncode, 0, out + err)
        finally:
            for process in processes:
                if process.poll() is None and process.stdin:
                    try:
                        process.stdin.write("\n")
                        process.stdin.flush()
                    except (BrokenPipeError, ValueError):
                        pass
            for process in processes:
                try:
                    process.communicate(timeout=15)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.communicate(timeout=10)
                for stream in (process.stdin, process.stdout, process.stderr):
                    if stream:
                        stream.close()

    def test_dev_check_script_maps_to_the_module_it_verifies(self):
        modules = early_checks.module_directories()
        projects = early_checks.projects_for(
            ["dev/checks/plugin/tool/workspace/local-agent.mjs"], modules)
        self.assertIn(":plugin:tool:workspace", projects)

    def test_csharp_pet_change_selects_the_pet_checks(self):
        selected = early_checks.early_windows_checks(["platform/windows/native/pet-reply.cs"])
        self.assertEqual(selected, ["CAPTURE01", "REPLY01"])

    def test_check_script_changes_select_their_windows_check(self):
        self.assertEqual(early_checks.early_windows_checks(
            ["dev/checks/platform/windows/CardPackageCheck.java"]), ["CARD01"])
        self.assertEqual(early_checks.early_windows_checks(
            ["dev/checks/platform/windows/PetReplyCheck.cs"]), ["REPLY01"])

    def test_frontend_change_does_not_select_pet_checks(self):
        self.assertEqual(early_checks.early_windows_checks(
            ["plugin/standard/ui/resources/js/ui/ui.js"]), [])

    def test_early_checks_is_a_fixed_release_stage(self):
        row = stages.find("early-checks")
        self.assertEqual(stages.entry("early-checks", "release"),
                         ["dev/release/release.sh", "early-checks"])


if __name__ == "__main__":
    unittest.main()
