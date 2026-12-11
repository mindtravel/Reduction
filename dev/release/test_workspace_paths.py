"""Pure staging/mount reachability rules. Runs on Linux and Windows without the Windows API."""
import json
import sys
from pathlib import Path
import tempfile
import unittest

NATIVE = Path(__file__).resolve().parents[2] / "platform/windows/native"
sys.path.insert(0, str(NATIVE))
from workspace_paths import bundled_git_executable, reachable_through_mounts


class StagingReachabilityTest(unittest.TestCase):
    def test_private_staging_outside_every_mount_is_not_reachable(self):
        base = Path("/profile")
        self.assertFalse(reachable_through_mounts(base / "staging", [], []))
        self.assertFalse(reachable_through_mounts(base / "staging", [base / "work"], []))

    def test_a_broad_mount_reaches_staging_unless_a_hole_covers_it(self):
        base = Path("/profile")
        staging = base / "AppData/Local/Reduction-beta/command-staging"
        self.assertTrue(reachable_through_mounts(staging, [base], []))
        self.assertFalse(reachable_through_mounts(staging, [base], [base / "AppData/Local/Reduction-beta"]))

    def test_a_nested_mount_is_still_reachable_inside_a_broad_hole(self):
        base = Path("/profile")
        nested = base / "AppData/Local/Reduction-beta"
        staging = nested / "command-staging"
        self.assertTrue(reachable_through_mounts(staging, [base, nested], [nested]),
                        "a narrower mount re-exposes its subtree")
        self.assertFalse(reachable_through_mounts(staging, [base, nested], [nested, staging]),
                         "the narrower mount may hide it as well")

    def test_a_hole_under_one_mount_does_not_cover_another_mount(self):
        base = Path("/profile")
        other = Path("/other")
        staging = other / "work/staging"
        self.assertTrue(reachable_through_mounts(staging, [base, other], [base / "AppData"]))


class LargeAuthorizationFixtureTest(unittest.TestCase):
    """The shared profile fixture: authorizing a whole profile must not expose staging."""

    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "checks/support/workspace"))
        from large_authorization import create
        self.profile = create(Path(folder.name))

    def test_application_data_and_staging_are_inside_the_authorized_profile(self):
        self.assertTrue(self.profile.appdata.is_relative_to(self.profile.profile))
        self.assertTrue(self.profile.staging.is_relative_to(self.profile.appdata))
        self.assertTrue(self.profile.temp.is_relative_to(self.profile.profile))

    def test_broad_authorization_only_hides_staging_when_the_host_excludes_appdata(self):
        self.assertTrue(reachable_through_mounts(self.profile.staging, [self.profile.profile], []),
                        "the whole-profile mount reaches application data until it is excluded")
        self.assertFalse(reachable_through_mounts(self.profile.staging, [self.profile.profile],
                                                  [self.profile.appdata]),
                         "the host-excluded application data keeps staging out of the command")

    def test_narrower_mounts_stay_reachable_inside_the_broad_authorization(self):
        mounts = [self.profile.profile, self.profile.read_only, self.profile.writable]
        for path in (self.profile.read_only_file, self.profile.writable, self.profile.temp):
            with self.subTest(path=path):
                self.assertTrue(reachable_through_mounts(path, mounts, [self.profile.appdata]))


class BundledGitManifestTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name) / "git"
        self.root.mkdir()

    def write(self, entry, executable=True):
        (self.root / "manifest.json").write_text(json.dumps({"schema": 1, "entry": entry}),
                                                 encoding="utf-8")
        if executable:
            path = self.root.joinpath(*entry.split("/"))
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(b"MZfixture")

    def test_missing_manifest_is_an_incomplete_package(self):
        with self.assertRaisesRegex(FileNotFoundError, "manifest is missing"):
            bundled_git_executable(self.root)

    def test_manifest_entry_must_stay_inside_the_runtime(self):
        for entry in ("../git", "/etc/passwd", "C:/Windows/git.exe", "cmd/../../escape", "cmd\\git.exe"):
            with self.subTest(entry=entry):
                self.write(entry, executable=False)
                with self.assertRaisesRegex(ValueError, "escapes its runtime"):
                    bundled_git_executable(self.root)

    def test_manifest_entry_must_exist(self):
        self.write("cmd/git.exe", executable=False)
        with self.assertRaisesRegex(FileNotFoundError, "executable is missing"):
            bundled_git_executable(self.root)

    def test_valid_manifest_returns_the_relative_executable(self):
        self.write("cmd/git.exe")
        self.assertEqual(bundled_git_executable(self.root), (self.root / "cmd/git.exe").resolve())


if __name__ == "__main__":
    unittest.main()
