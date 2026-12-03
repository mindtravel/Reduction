"""Trial channel parsing, soak gate and cross-channel version conflicts."""
from datetime import datetime, timedelta, timezone
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch

import channels
from android_publish import save
from android_transport import Transport, channel_manifest_url
import trial_soak
from test_channel_promotion import TestHost, candidate


def write_trial(state, version, candidate_id, code, sealed_at, manifest="a" * 64):
    seal = dict(channel="trial", version=version, candidate=candidate_id, code=code,
                manifest=manifest, android="b" * 64,
                sealedAt=sealed_at.astimezone(timezone.utc).isoformat())
    save(Path(state) / "trial" / version / "seal.json", seal)
    return seal


class TrialChannelTest(unittest.TestCase):
    def test_trial_urls_mirror_beta_without_moving_existing_channels(self):
        with patch.dict(os.environ, {"REDUCTION_UPDATE_MANIFEST":
                                     "https://example.invalid/releases/manifest.json"}):
            self.assertEqual(channel_manifest_url("trial"),
                             "https://example.invalid/releases/trial/manifest.json")
            self.assertEqual(channel_manifest_url("beta"),
                             "https://example.invalid/releases/beta/manifest.json")
            self.assertEqual(channel_manifest_url("stable"),
                             "https://example.invalid/releases/manifest.json")

    def test_trial_transport_uses_its_own_prefix(self):
        with tempfile.TemporaryDirectory() as temp, patch.dict(os.environ, {
                "REDUCTION_UPDATE_MANIFEST": "https://example.invalid/releases/manifest.json",
                "REDUCTION_UPDATE_HOST": "fixture",
                "REDUCTION_UPDATE_DIR": str(Path(temp) / "files"),
                "REDUCTION_UPDATE_WINDOWS_INTERFACE": ""}):
            transport = Transport("trial")
        self.assertEqual(transport.manifest_url, "https://example.invalid/releases/trial/manifest.json")
        self.assertEqual(transport.directory, str(Path(temp) / "files/trial"))

    def test_default_and_overridden_soak_hours(self):
        with patch.dict(os.environ, {}, clear=True):
            self.assertEqual(trial_soak.configured_soak_hours(), 24.0)
        with patch.dict(os.environ, {trial_soak.SOAK_HOURS_ENV: "2.5"}):
            self.assertEqual(trial_soak.configured_soak_hours(), 2.5)
        with patch.dict(os.environ, {trial_soak.SOAK_HOURS_ENV: "2.5"}):
            self.assertEqual(trial_soak.configured_soak_hours(0), 0)
        for invalid in ("-1", "bad", "nan", "inf", True):
            with self.subTest(invalid=invalid):
                with self.assertRaisesRegex(ValueError, "soak hours"):
                    trial_soak.parse_soak_hours(invalid)

    def test_soak_accepts_an_old_current_trial_candidate(self):
        now = datetime(2026, 1, 1, tzinfo=timezone.utc)
        with tempfile.TemporaryDirectory() as temp:
            write_trial(temp, "1.2.3", "a" * 64, 19, now - timedelta(hours=25))
            trial_soak.check_trial_soak(temp, "beta", "1.2.3", "a" * 64, 24, now=now)

    def test_soak_rejects_a_young_trial_candidate(self):
        now = datetime(2026, 1, 1, tzinfo=timezone.utc)
        with tempfile.TemporaryDirectory() as temp:
            write_trial(temp, "1.2.3", "a" * 64, 19, now - timedelta(hours=23))
            with self.assertRaisesRegex(ValueError, "soak at least 24 hours"):
                trial_soak.check_trial_soak(temp, "beta", "1.2.3", "a" * 64, 24, now=now)

    def test_soak_uses_environment_hours_and_rejects_replaced_trial(self):
        now = datetime(2026, 1, 1, tzinfo=timezone.utc)
        with tempfile.TemporaryDirectory() as temp:
            write_trial(temp, "1.2.3", "a" * 64, 19, now - timedelta(hours=3))
            write_trial(temp, "1.2.4", "b" * 64, 20, now - timedelta(hours=1))
            with patch.dict(os.environ, {trial_soak.SOAK_HOURS_ENV: "2"}):
                with self.assertRaisesRegex(ValueError, "has been replaced"):
                    trial_soak.check_trial_soak(temp, "beta", "1.2.3", "a" * 64, now=now)

    def test_new_trial_allocation_skips_a_beta_version_code(self):
        with tempfile.TemporaryDirectory() as temp, patch.object(channels, "STATE", Path(temp)):
            save(Path(temp) / "beta/1.2.0/seal.json",
                 dict(channel="beta", version="1.2.0", code=182))
            self.assertEqual(channels.next_version_code(TestHost("trial"), 182), 183)

    def test_promotion_rejects_unsoaked_trial_candidate_before_approval(self):
        now = datetime.now(timezone.utc)
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            host = TestHost("beta")
            folder = candidate(root, host)
            write_trial(root, "1.2.3", "f" * 64, 18, now, "c" * 64)
            confirm = Mock()
            with self.assertRaisesRegex(ValueError, "soak at least 24 hours"):
                channels.publish_sealed(host, folder, confirm)
            confirm.assert_not_called()
            self.assertEqual(host.uploads, 0)

    def test_promotion_accepts_a_soaked_trial_candidate(self):
        now = datetime.now(timezone.utc)
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            host = TestHost("beta")
            folder = candidate(root, host)
            write_trial(root, "1.2.3", "f" * 64, 18, now - timedelta(hours=25), "c" * 64)
            record = channels.publish_sealed(host, folder, lambda *args: "S-1-5-12345")
            self.assertEqual(record["channel"], "beta")
            self.assertEqual(host.uploads, 1)

    def test_promotion_rejects_a_trial_version_code_in_another_channel(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            host = TestHost("beta")
            folder = candidate(root, host)
            write_trial(root, "1.2.2", "f" * 64, 19, datetime.now(timezone.utc), "c" * 64)
            with self.assertRaisesRegex(ValueError, "already exists in channel trial"):
                channels.publish_sealed(host, folder, Mock())

    def test_promotion_rejects_an_existing_target_code_at_or_above_the_candidate(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            host = TestHost("beta")
            folder = candidate(root, host)
            save(root / "beta/1.2.0/seal.json",
                 dict(channel="beta", version="1.2.0", code=20))
            with self.assertRaisesRegex(ValueError, "at or above 19"):
                channels.publish_sealed(host, folder, Mock())

    def test_trial_channel_publishes_from_an_empty_baseline(self):
        with tempfile.TemporaryDirectory() as temp:
            host = TestHost("trial")
            host.directory = "/files/trial"
            host.manifest_url = "https://example.test/files/trial/manifest.json"
            folder = candidate(Path(temp), host)
            record = channels.publish_sealed(host, folder, lambda *args: "S-1-5-12345")
            self.assertEqual(record["channel"], "trial")
            self.assertEqual(host.uploads, 1)


if __name__ == "__main__":
    unittest.main()
