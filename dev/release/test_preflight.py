"""Packaging failures are rejected before a channel version is spent."""
from datetime import datetime, timezone
from pathlib import Path
from tempfile import TemporaryDirectory
import os
import shutil
import subprocess
import sys
import unittest
from unittest.mock import patch

import preflight


class WindowsEnvironmentTest(unittest.TestCase):
    @unittest.skipUnless(os.name == "posix" and shutil.which("bash"), "release shell needs Bash")
    def test_shell_export_preserves_other_flags_and_resets_conflicting_modules(self):
        script = Path(preflight.__file__).with_name("requirements.py")
        env = dict(os.environ, WSL_DISTRO_NAME="Ubuntu", PSModulePath="pwsh7",
                   WSLENV="TEMP/w:psmodulepath/up:KEEP/l:PSModulePath/w")
        output = subprocess.check_output(["bash", "-ec",
            'eval "$("$1" "$2" --export)"; printf "%s|%s" "$WSLENV" "$PSModulePath"',
            "fixture", sys.executable, str(script)], env=env, text=True)
        self.assertEqual(output, "TEMP/w:KEEP/l:PSModulePath/w|")

    def test_doctor_reports_hash_failure_before_packaging(self):
        failures = []
        result = subprocess.CompletedProcess([], 1, "", "missing Get-FileHash")
        with patch.dict(os.environ, REDUCTION_WINDOWS_POWERSHELL="", REDUCTION_POWERSHELL=str(Path(__file__).resolve())), \
                patch("preflight.shutil.which", return_value=None), \
                patch("preflight.subprocess.run", return_value=result) as run:
            preflight.check_powershell(failures)
        self.assertIn("Get-FileHash -Algorithm SHA256", run.call_args.args[0][-1])
        self.assertIn("Get-FileHash", failures[0])

    def test_nonzero_exit_with_stdout_still_fails(self):
        failures = []
        result = subprocess.CompletedProcess([], 1, "parser output before failure\n", "unrelated stderr")
        with patch.dict(os.environ, REDUCTION_WINDOWS_POWERSHELL="", REDUCTION_POWERSHELL=str(Path(__file__).resolve())), \
                patch("preflight.shutil.which", return_value=None), \
                patch("preflight.subprocess.run", return_value=result):
            preflight.check_powershell(failures)
        self.assertTrue(any("powershell: parser output before failure" in failure for failure in failures), failures)
        self.assertTrue(any("powershell: preflight exited 1" in failure for failure in failures), failures)


class SigningPreflightTest(unittest.TestCase):
    def setUp(self):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.keystore = self.root / "release.jks"
        self.keystore.write_bytes(b"fixture keystore")
        self.properties = self.root / "keystore.properties"
        self.properties.write_text(
            "storeFile=release.jks\n"
            "storePassword=s3cret-password\n"
            "keyAlias=release\n"
            "keyPassword=another-secret\n",
            encoding="utf-8")

    def keytool_output(self, expiry):
        return (f"Alias name: release\n"
                f"Entry type: PrivateKeyEntry\n"
                f"Certificate chain length: 1\n"
                f"Certificate[1]:\n"
                f"Valid from: Fri Dec 02 00:00:00 UTC 2022 until: {expiry}\n")

    def run_signing(self, output, now=None):
        failures = []
        completed = subprocess.CompletedProcess([], 0, stdout=output, stderr="")
        with patch.object(preflight.subprocess, "run", return_value=completed):
            detail = preflight.check_signing(failures, properties_path=self.properties,
                                             keytool="/fixture/keytool", now=now)
        return failures, detail

    def test_expired_certificate_fails_before_signing(self):
        now = datetime(2026, 12, 4, tzinfo=timezone.utc)
        failures, detail = self.run_signing(self.keytool_output("Fri Dec 04 00:00:00 UTC 2026"), now)
        self.assertIsNone(detail)
        self.assertTrue(any("expires 2026-12-04" in failure for failure in failures), failures)
        self.assertFalse(any("s3cret-password" in failure for failure in failures), failures)

    def test_certificate_expiring_within_thirty_days_fails(self):
        now = datetime(2026, 12, 4, tzinfo=timezone.utc)
        failures, _ = self.run_signing(self.keytool_output("Tue Dec 29 00:00:00 UTC 2026"), now)
        self.assertTrue(any("renew it before packaging" in failure for failure in failures), failures)

    def test_valid_certificate_reports_alias_and_expiry_without_password(self):
        now = datetime(2026, 12, 4, tzinfo=timezone.utc)
        failures, detail = self.run_signing(self.keytool_output("Mon Dec 04 00:00:00 UTC 2028"), now)
        self.assertEqual(failures, [])
        self.assertEqual(detail, "release valid until 2028-12-04")
        self.assertNotIn("s3cret-password", detail)

    def test_missing_keystore_file_fails_without_running_keytool(self):
        self.keystore.unlink()
        failures = []
        with patch.object(preflight.subprocess, "run") as run:
            preflight.check_signing(failures, properties_path=self.properties,
                                    keytool="/fixture/keytool")
        run.assert_not_called()
        self.assertTrue(any("keystore file not found" in failure for failure in failures), failures)

    def test_missing_explicit_properties_fails(self):
        failures = []
        preflight.check_signing(failures, properties_path=self.root / "missing.properties",
                                keytool="/fixture/keytool")
        self.assertTrue(any("keystore properties not found" in failure for failure in failures), failures)


class PathBudgetPreflightTest(unittest.TestCase):
    def test_over_budget_bundled_path_fails(self):
        with TemporaryDirectory() as directory:
            distribution = Path(directory) / "reduction"
            (distribution / "lib").mkdir(parents=True)
            budget = preflight.MAX_PATH - preflight.INSTALL_ROOT_BUDGET
            name = "a" * (budget + 1) + ".jar"
            (distribution / "lib" / name).write_bytes(b"fixture")
            failures = []
            preflight.check_path_budget(distribution, failures)
        self.assertTrue(any("installed paths allow" in failure for failure in failures), failures)
        self.assertTrue(any("lib/" in failure and name in failure for failure in failures), failures)

    def test_pinned_git_longest_path_fits_the_install_budget(self):
        pin = preflight.bundle_windows_cards.git_pin()
        longest = f"{preflight.bundle_windows_cards.GIT_BUNDLE}/{pin['longestPath']}"
        budget = preflight.MAX_PATH - preflight.INSTALL_ROOT_BUDGET
        self.assertLessEqual(len(longest), budget)
        failures = []
        preflight.check_path_budget(Path("/nonexistent"), failures)
        self.assertFalse(any("shell/git/" in failure for failure in failures), failures)

    def test_packager_bundle_destinations_are_checked_even_before_staging(self):
        budget = preflight.MAX_PATH - preflight.INSTALL_ROOT_BUDGET
        long_name = "card-runtime/" + "b" * (budget + 1)
        failures = []
        with TemporaryDirectory() as directory, \
                patch.object(preflight.bundle_windows_cards, "bundle_paths", return_value={long_name}):
            preflight.check_path_budget(Path(directory) / "missing", failures)
        self.assertTrue(any(long_name in failure for failure in failures), failures)



if __name__ == "__main__":
    unittest.main()
