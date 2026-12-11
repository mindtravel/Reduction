"""Lane selection is a pure table lookup; every row and the fallback are pinned here."""
import unittest

import lanes


def sample(prefix):
    return prefix + "sample.kt" if prefix.endswith("/") else prefix


class LaneSelectionTest(unittest.TestCase):
    def test_every_declared_row_returns_exactly_its_lanes(self):
        for prefix, expected in lanes.LANE_RULES:
            with self.subTest(prefix=prefix):
                self.assertEqual(lanes.lanes_for({sample(prefix)}), set(expected))

    def test_unknown_path_selects_every_lane_instead_of_nothing(self):
        self.assertEqual(lanes.lanes_for({"unmapped/thing.kt"}), set(lanes.ALL_LANES))
        # One unknown path is enough; known paths cannot narrow it back down.
        self.assertEqual(lanes.lanes_for({"shared/web/page.js", "mystery/file"}), set(lanes.ALL_LANES))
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
        changed = {"platform/android/build.gradle.kts", "shared/web/page.js"}
        self.assertEqual(lanes.lanes_for(changed), {"android", "frontend", "desktop"})


class LaneInputHashTest(unittest.TestCase):
    def test_windows_package_digest_follows_the_desktop_jar_inputs(self):
        before = lanes.lane_inputs({"shared/application/src/main/A.kt": "a" * 64,
                                    "platform/windows/build.gradle.kts": "b" * 64})
        after = lanes.lane_inputs({"shared/application/src/main/A.kt": "c" * 64,
                                   "platform/windows/build.gradle.kts": "b" * 64})
        self.assertNotEqual(before["desktop"], after["desktop"])
        self.assertNotEqual(before["windows-package"], after["windows-package"])
        # A desktop change does not force the Android or frontend acceptance lane.
        self.assertEqual(before["android"], after["android"])
        self.assertEqual(before["frontend"], after["frontend"])

    def test_frontend_acceptance_hash_ignores_kotlin_changes(self):
        before = lanes.lane_inputs({"shared/web/page.js": "a" * 64,
                                    "shared/application/src/main/A.kt": "b" * 64})
        after = lanes.lane_inputs({"shared/web/page.js": "a" * 64,
                                   "shared/application/src/main/A.kt": "c" * 64})
        self.assertEqual(before["frontend"], after["frontend"])

    def test_unknown_path_reaches_every_lane_digest(self):
        first = lanes.lane_inputs({"mystery/file": "a" * 64})
        second = lanes.lane_inputs({"mystery/file": "b" * 64})
        for lane in lanes.LANES:
            with self.subTest(lane=lane):
                self.assertNotEqual(first[lane], second[lane])

    def test_digest_is_order_independent(self):
        one = lanes.lane_inputs({"shared/a.kt": "a" * 64, "shared/b.kt": "b" * 64})
        two = lanes.lane_inputs({"shared/b.kt": "b" * 64, "shared/a.kt": "a" * 64})
        self.assertEqual(one, two)


if __name__ == "__main__":
    unittest.main()
