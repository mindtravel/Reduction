"""Lane selection is a pure table lookup; its documented edges are pinned here."""
import unittest

import lanes


class LaneSelectionTest(unittest.TestCase):
    def test_unknown_path_selects_every_lane_instead_of_nothing(self):
        self.assertEqual(lanes.lanes_for({"unmapped/thing.kt"}), set(lanes.ALL_LANES))
        # One unknown path is enough; known paths cannot narrow it back down.
        self.assertEqual(lanes.lanes_for({"plugin/skin/black_minimal/skin.css", "mystery/file"}),
                         set(lanes.ALL_LANES))
        self.assertEqual(lanes.lanes_for({"README.md"}), set(lanes.ALL_LANES))

    def test_empty_change_set_selects_nothing(self):
        self.assertEqual(lanes.lanes_for(set()), set())

    def test_longer_prefix_wins_for_overlapping_rows(self):
        # A web-asset script is frontend work even though dev/build/ is otherwise desktop.
        self.assertEqual(lanes.lanes_for({"dev/build/assemble-web-assets.mjs"}),
                         {"frontend", "desktop"})
        # The model recipe is a model input, not a generic dev/build desktop input.
        self.assertEqual(lanes.lanes_for({"dev/build/models/fetch-models.sh"}),
                         {"models", "desktop"})
        # Version changes require every lane because every artifact names the version.
        self.assertEqual(lanes.lanes_for({"dev/release/version.properties"}), set(lanes.ALL_LANES))

    def test_changed_paths_are_unioned(self):
        changed = {"platform/android/build.gradle.kts", "plugin/skin/black_minimal/skin.css"}
        self.assertEqual(lanes.lanes_for(changed), {"android", "frontend", "desktop"})


class LaneInputHashTest(unittest.TestCase):
    def test_windows_package_digest_follows_the_desktop_jar_inputs(self):
        before = lanes.lane_inputs({"platform/desktop-common/src/main/A.kt": "a" * 64,
                                    "platform/windows/build.gradle.kts": "b" * 64})
        after = lanes.lane_inputs({"platform/desktop-common/src/main/A.kt": "c" * 64,
                                   "platform/windows/build.gradle.kts": "b" * 64})
        self.assertNotEqual(before["desktop"], after["desktop"])
        self.assertNotEqual(before["windows-package"], after["windows-package"])
        # A desktop change does not force the Android or frontend acceptance lane.
        self.assertEqual(before["android"], after["android"])
        self.assertEqual(before["frontend"], after["frontend"])

    def test_frontend_acceptance_hash_ignores_kotlin_changes(self):
        before = lanes.lane_inputs({"plugin/skin/black_minimal/skin.css": "a" * 64,
                                    "platform/desktop-common/src/main/A.kt": "b" * 64})
        after = lanes.lane_inputs({"plugin/skin/black_minimal/skin.css": "a" * 64,
                                   "platform/desktop-common/src/main/A.kt": "c" * 64})
        self.assertEqual(before["frontend"], after["frontend"])

    def test_unknown_path_reaches_every_lane_digest(self):
        first = lanes.lane_inputs({"mystery/file": "a" * 64})
        second = lanes.lane_inputs({"mystery/file": "b" * 64})
        for lane in lanes.LANES:
            with self.subTest(lane=lane):
                self.assertNotEqual(first[lane], second[lane])

    def test_digest_is_order_independent(self):
        one = lanes.lane_inputs({"platform/desktop-common/a.kt": "a" * 64,
                                 "plugin/skin/a.css": "b" * 64})
        two = lanes.lane_inputs({"plugin/skin/a.css": "b" * 64,
                                 "platform/desktop-common/a.kt": "a" * 64})
        self.assertEqual(one, two)


if __name__ == "__main__":
    unittest.main()
