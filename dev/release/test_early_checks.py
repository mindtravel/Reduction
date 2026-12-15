"""Early branch checks read the existing module and Windows check manifests."""
import unittest

import early_checks
import stages


class EarlyChecksTest(unittest.TestCase):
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
