"""Pure staging/mount and Git-runtime rules. Runs on Linux and Windows without the Windows API."""
import sys
import tempfile
from pathlib import Path
import unittest

NATIVE = Path(__file__).resolve().parents[2] / "platform/windows/native"
sys.path.insert(0, str(NATIVE))
from workspace_paths import (GIT_MISSING_EXIT, GIT_MISSING_MESSAGE, find_git_runtime,
                             git_runtime_layout, reachable_through_mounts)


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


class GitRuntimeSelectionTest(unittest.TestCase):
    def test_missing_git_has_a_plain_message(self):
        self.assertEqual(GIT_MISSING_EXIT, 127)
        self.assertEqual(GIT_MISSING_MESSAGE, "Git 未安装\n")

    def test_a_git_with_its_native_dlls_is_selected(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder) / "Git"
            binary = root / "mingw64" / "bin" / "git.exe"
            binary.parent.mkdir(parents=True)
            binary.write_text("")
            (binary.parent / "libcurl.dll").write_text("")
            entry = Path(folder) / "bin"
            entry.mkdir()
            self.assertEqual(find_git_runtime([str(entry)], which={str(entry / "git"): str(binary)}.get), binary)

    def test_a_bare_git_without_native_dlls_is_rejected(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder) / "Git"
            binary = root / "cmd" / "git.exe"
            binary.parent.mkdir(parents=True)
            binary.write_text("")
            self.assertIsNone(git_runtime_layout(binary))
            entry = Path(folder) / "bin"
            entry.mkdir()
            self.assertIsNone(find_git_runtime([str(entry)], which={str(entry / "git"): str(binary)}.get))

    def test_no_git_on_a_filtered_path_is_absent(self):
        self.assertIsNone(find_git_runtime(["", "/"], which=lambda name: None))


if __name__ == "__main__":
    unittest.main()
