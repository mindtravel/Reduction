"""The one release-stage manifest and the executors it names.

Every stage must have a runnable entry, and every entry must be declared.  The same
manifest feeds release.sh, :verifyRelease, the frozen-source check and the Windows
acceptance runner.
"""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from zipfile import ZipFile

import run_release_gate
import stages
import windows_checks
from verify_windows_receipts import CHECKS_FILE


REPO = Path(__file__).resolve().parents[2]
SUPPORT = REPO / "dev/checks/support"


class StageManifestTest(unittest.TestCase):
    def setUp(self):
        self.data = stages.load()

    def test_every_stage_has_an_executor_and_every_executor_is_declared(self):
        self.assertEqual(stages.problems(self.data), [])

    def test_release_entries_are_dispatchable_release_subcommands(self):
        declared = {row["id"] for row in stages.stage_rows(self.data)
                    if "release" in row["entries"]}
        self.assertTrue({"doctor", "check", "internal", "prepare", "install", "promote", "verify"}
                        <= declared)
        for name in declared:
            self.assertEqual(stages.entry(name, "release", self.data),
                             ["dev/release/release.sh", name])

    def test_gate_entries_are_exactly_the_gate_executors(self):
        declared = {row["entries"]["gate"][1] for row in stages.stage_rows(self.data)
                    if "gate" in row["entries"]}
        self.assertEqual(declared, set(run_release_gate.GATE_COMMANDS))

    def test_gradle_gate_tasks_are_named_by_the_manifest(self):
        build = (REPO / "build.gradle.kts").read_text(encoding="utf-8")
        self.assertIn("dev/release/stages.json", build)
        for row in stages.stage_rows(self.data):
            task = row.get("gradleTask")
            if task is not None:
                with self.subTest(stage=row["id"]):
                    self.assertIn(f"val {task} by tasks.registering", build)

    def test_frozen_check_runs_the_declared_frozen_stages(self):
        self.assertIn("python-tests", stages.frozen_stages(self.data))
        self.assertIn("generated-sources", stages.frozen_stages(self.data))
        for name in stages.frozen_stages(self.data):
            command = stages.entry(name, "frozen", self.data)
            self.assertTrue((REPO / command[0]).is_file())
        source = (REPO / "dev/release/check_frozen_source.py").read_text(encoding="utf-8")
        self.assertIn("stages.frozen_stages", source)

    def test_windows_runner_reads_the_manifest_checks_file(self):
        self.assertEqual(windows_checks.windows_checks_file().resolve(), CHECKS_FILE.resolve())
        self.assertTrue(windows_checks.CHECKS)
        row = next(row for row in stages.stage_rows(self.data) if "windows" in row["entries"])
        self.assertEqual((REPO / row["checksFile"]).resolve(), CHECKS_FILE.resolve())

    def test_the_dev_entry_lists_the_one_stage_set(self):
        result = subprocess.run(["bash", str(REPO / "dev/release/release.sh"), "stage", "--list"],
                                cwd=REPO, capture_output=True, text=True, timeout=30)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.split(), [row["id"] for row in stages.stage_rows(self.data)])

    def test_the_frozen_entry_runs_one_stage_in_a_snapshot(self):
        # The dev entry takes a stage name; an unknown name is rejected by the manifest.
        with self.assertRaisesRegex(stages.ManifestError, "does-not-exist"):
            stages.find("does-not-exist", self.data)
        source = (REPO / "dev/release/check_frozen_source.py").read_text(encoding="utf-8")
        self.assertIn("--stage", source)
        self.assertIn("stages.entry", source)


class CandidateArtifactTest(unittest.TestCase):
    """The gate, Windows checks and install consume the artifact built for the candidate."""

    def test_windows_receipts_bind_the_package_that_was_checked(self):
        with tempfile.TemporaryDirectory() as temporary:
            package = Path(temporary) / "Reduction-Windows-x64-v1.2.3.zip"
            manifest = json.dumps(dict(schema=2, releaseId="1.2.3-" + "a" * 32,
                                       sourceVersion="b" * 64, files={})).encode()
            with ZipFile(package, "w") as archive:
                archive.writestr("bundle/release-manifest.json", manifest)
                archive.writestr("payload.bin", b"candidate")
            identity = windows_checks.package_identity(package)
            self.assertEqual(identity["packageSha256"], hashlib.sha256(package.read_bytes()).hexdigest())
            self.assertEqual(identity["manifestSha256"], hashlib.sha256(manifest).hexdigest())
            self.assertEqual(identity["releaseId"], "1.2.3-" + "a" * 32)
            self.assertEqual(identity["sourceVersion"], "b" * 64)

    def test_the_gate_frontend_checks_the_built_distribution(self):
        build = (REPO / "build.gradle.kts").read_text(encoding="utf-8")
        self.assertIn('dependsOn(assembleWebAssets, ":platform:windows:installDist")', build)
        self.assertIn('val distribution = layout.projectDirectory.dir("platform/windows/build/install/reduction")',
                      build)
        self.assertIn('"--distribution", distribution.asFile.absolutePath', build)


class CleanMachineFixtureTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="clean-machine-")
        self.addCleanup(self.temp.cleanup)
        self.base = Path(self.temp.name)
        sys.path.insert(0, str(SUPPORT / "env"))
        sys.path.insert(0, str(SUPPORT / "workspace"))
        import clean_machine
        import clean_ticket
        self.clean_machine = clean_machine
        self.clean_ticket = clean_ticket

    def package(self, complete=True):
        shell = self.base / "package"
        shell.mkdir()
        for name in ("busybox.exe", "ReductionWorkspace.exe"):
            (shell / name).write_bytes(b"MZfixture")
        git = shell / "git"
        git.mkdir()
        (git / "manifest.json").write_text(json.dumps({"schema": 1, "entry": "cmd/git.exe"}))
        if complete:
            executable = git / "cmd/git.exe"
            executable.parent.mkdir(parents=True)
            executable.write_bytes(b"MZfixture")
        return shell

    def test_clean_path_has_no_development_tools(self):
        env = self.clean_machine.environment(self.base)
        self.assertEqual(self.clean_machine.present_tools(env), [])
        for name in ("git", "gh", "python3", "node", "wsl"):
            with self.subTest(name=name):
                self.assertIsNone(shutil.which(name, path=env["PATH"]))

    def test_packaged_components_start_a_ticket_on_a_clean_machine(self):
        package = self.package()
        env = self.clean_machine.environment(self.base)
        result = self.clean_ticket.start_ticket(package, self.base / "workspace", env)
        self.assertEqual(result, "started")

    def test_a_missing_component_is_named(self):
        package = self.package(complete=False)
        env = self.clean_machine.environment(self.base)
        with self.assertRaisesRegex(self.clean_machine.CleanMachineError,
                                    "git/cmd/git\\.exe|git runtime"):
            self.clean_ticket.check(package, env)

    def test_a_development_override_is_not_needed(self):
        package = self.package()
        env = self.clean_machine.environment(self.base)
        self.assertNotIn("REDUCTION_GIT", env)
        self.assertIn("git", self.clean_ticket.check(package, env))


if __name__ == "__main__":
    unittest.main()
