"""Pure staging/mount reachability rules. Runs on Linux and Windows without the Windows API."""
import sys
from pathlib import Path
import unittest

NATIVE = Path(__file__).resolve().parents[2] / "platform/windows/native"
sys.path.insert(0, str(NATIVE))
from workspace_paths import reachable_through_mounts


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


if __name__ == "__main__":
    unittest.main()
