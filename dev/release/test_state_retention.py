"""Prune old release state while every live, sealed and recent path survives."""
from contextlib import redirect_stdout
import fcntl
import io
import json
import os
from pathlib import Path
import tempfile
import time
import unittest

import state_retention

DAY = 24 * 60 * 60


class StateRetentionTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="state-retention-")
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name) / "channels"
        self.root.mkdir()
        self.now = time.time()

    def age(self, path, days):
        stamp = self.now - days * DAY
        os.utime(path, (stamp, stamp))

    def candidate(self, name, days, receipt=True):
        folder = self.root / "internal" / name
        folder.mkdir(parents=True)
        (folder / "artifact.bin").write_bytes(b"artifact" * 32)
        if receipt:
            (folder / "candidate.json").write_text(json.dumps(
                {"candidate": name, "versionName": "1.0.0", "versionCode": 1}))
            self.age(folder / "candidate.json", days)
        self.age(folder, days)
        return folder

    def related(self, kind, name, days):
        folder = self.root / "internal" / kind / name
        folder.mkdir(parents=True)
        (folder / "run.log").write_text("evidence\n")
        self.age(folder, days)
        return folder

    def quick_candidate(self, name, days):
        folder = self.root / "internal/quick" / name
        folder.mkdir(parents=True)
        (folder / "artifact.bin").write_bytes(b"quick" * 32)
        (folder / "candidate.json").write_text(json.dumps(
            {"candidate": name, "quick": True, "versionName": "1.0.0", "versionCode": 1}))
        self.age(folder / "candidate.json", days)
        self.age(folder, days)
        return folder

    def quick_related(self, kind, name, days):
        folder = self.root / "internal/quick" / kind / name
        folder.mkdir(parents=True)
        (folder / "run.log").write_text("evidence\n")
        self.age(folder, days)
        return folder

    def seal(self, channel, version, candidate):
        folder = self.root / channel / version
        folder.mkdir(parents=True)
        (folder / "seal.json").write_text(json.dumps(
            {"candidate": candidate, "channel": channel, "version": version, "code": 1}))
        return folder

    def identifier(self, digit):
        return digit * 64

    def test_sealed_latest_and_published_paths_survive(self):
        sealed = self.identifier("a")
        latest = self.identifier("b")
        stale = self.identifier("f")
        self.candidate(sealed, 10)
        self.candidate(latest, 9)
        self.candidate(self.identifier("c"), 4)
        self.candidate(self.identifier("d"), 3)
        self.candidate(self.identifier("e"), 2)
        self.candidate(stale, 5)
        sealed_runs = self.related("build-runs", sealed, 10)
        stale_runs = self.related("build-runs", stale, 5)
        self.seal("beta", "1.0.1", sealed)
        (self.root / "internal/latest.json").write_text(json.dumps({"candidate": latest}))
        published = self.root / "stable/1.0.0"
        published.mkdir(parents=True)
        (published / "verified.json").write_text(json.dumps({"channel": "stable", "version": "1.0.0"}))
        (published / "artifact.apk").write_bytes(b"published")
        archived = self.root / "superseded/beta-1.0.0-old"
        archived.mkdir(parents=True)
        (archived / "artifact.apk").write_bytes(b"archived")

        state_retention.run(self.root, apply=True, now=self.now)

        self.assertTrue((self.root / "internal" / sealed).is_dir())
        self.assertTrue((self.root / "internal" / latest).is_dir())
        self.assertTrue(sealed_runs.is_dir())
        self.assertFalse((self.root / "internal" / stale).exists())
        self.assertFalse(stale_runs.exists())
        self.assertTrue((published / "verified.json").is_file())
        self.assertTrue((published / "artifact.apk").is_file())
        self.assertTrue((archived / "artifact.apk").is_file())

    def test_three_newest_candidates_survive_with_their_evidence(self):
        names = [self.identifier(digit) for digit in "abcde"]
        for index, name in enumerate(names):
            self.candidate(name, 10 - index)
        removed_evidence = self.related("build-runs", names[0], 10)
        kept_evidence = self.related("frontend-evidence", names[-1], 6)

        result = state_retention.run(self.root, apply=True, now=self.now)

        for name in names[-3:]:
            self.assertTrue((self.root / "internal" / name).is_dir(), name)
        for name in names[:2]:
            self.assertFalse((self.root / "internal" / name).exists(), name)
        self.assertFalse(removed_evidence.exists())
        self.assertTrue(kept_evidence.is_dir())
        self.assertEqual(len(result["removals"]), 3)

    def test_stale_resume_removed_live_and_recent_resume_kept(self):
        stale = self.identifier("1")
        live = self.identifier("2")
        recent = self.identifier("3")
        for candidate in (stale, live, recent):
            folder = self.root / "internal" / (".resume-" + candidate[:16])
            folder.mkdir(parents=True)
            self.age(folder, 2)
        self.age(self.root / "internal" / (".resume-" + recent[:16]), 1 / 24)
        frozen = self.root / "internal/.frozen-checkout"
        frozen.mkdir()
        (frozen / "stage.json").write_text(json.dumps({"candidate": live}))

        state_retention.run(self.root, apply=True, now=self.now)

        self.assertFalse((self.root / "internal" / (".resume-" + stale[:16])).exists())
        self.assertTrue((self.root / "internal" / (".resume-" + live[:16])).is_dir())
        self.assertTrue((self.root / "internal" / (".resume-" + recent[:16])).is_dir())
        self.assertTrue(frozen.is_dir())

    def test_old_quick_candidates_are_pruned_with_their_evidence(self):
        names = [self.identifier(digit) for digit in "abcde"]
        for index, name in enumerate(names):
            self.quick_candidate(name, 10 - index)
        (self.root / "internal/quick/latest.json").write_text(json.dumps({"candidate": names[0]}))
        self.seal("beta", "1.0.1", names[0])
        removed_runs = self.quick_related("build-runs", names[1], 10)
        removed_evidence = self.quick_related("frontend-evidence", names[1], 10)
        kept_evidence = self.quick_related("frontend-evidence", names[-1], 6)

        result = state_retention.run(self.root, apply=True, now=self.now)

        quick = self.root / "internal/quick"
        self.assertFalse((quick / names[1]).exists())
        self.assertFalse(removed_runs.exists())
        self.assertFalse(removed_evidence.exists())
        self.assertTrue((quick / names[0]).is_dir())
        for name in names[2:]:
            self.assertTrue((quick / name).is_dir(), name)
        self.assertTrue(kept_evidence.is_dir())
        self.assertTrue((quick / "latest.json").is_file())
        self.assertIn("quick-candidate", {removal.kind for removal in result["removals"]})

    def test_failures_and_validation_logs_expire_after_two_weeks(self):
        old_failure = self.root / "beta/failures/1.0.0"
        new_failure = self.root / "beta/failures/1.0.1"
        for folder in (old_failure, new_failure):
            folder.mkdir(parents=True)
            (folder / "failure.json").write_text("{}")
        self.age(old_failure, 15)
        self.age(new_failure, 5)
        old_log = self.root / "internal-validation-old.log"
        new_log = self.root / "internal-validation-new.log"
        old_log.write_text("old")
        new_log.write_text("new")
        self.age(old_log, 15)
        self.age(new_log, 5)

        state_retention.run(self.root, apply=True, now=self.now)

        self.assertFalse(old_failure.exists())
        self.assertTrue(new_failure.is_dir())
        self.assertFalse(old_log.exists())
        self.assertTrue(new_log.is_file())

    def test_held_release_lock_refuses_the_prune(self):
        stale = self.identifier("a")
        self.candidate(stale, 10)
        lock_path = self.root / "internal/.build.lock"
        lock_path.parent.mkdir(parents=True, exist_ok=True)
        with lock_path.open("a+b") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            with self.assertRaises(state_retention.RetentionError) as caught:
                state_retention.run(self.root, apply=True, now=self.now)
            self.assertIn("locked", str(caught.exception))
            self.assertIn("internal/.build.lock", str(caught.exception))
        self.assertTrue((self.root / "internal" / stale).is_dir())

    def test_symlinked_candidate_is_refused(self):
        outside = Path(self.temporary.name) / "outside"
        outside.mkdir()
        marker = outside / "keep.txt"
        marker.write_text("outside")
        link = self.root / "internal" / self.identifier("a")
        (self.root / "internal").mkdir()
        link.symlink_to(outside, target_is_directory=True)

        with self.assertRaises(state_retention.RetentionError) as caught:
            state_retention.run(self.root, apply=True, now=self.now)

        self.assertIn("symlink", str(caught.exception))
        self.assertTrue(link.is_symlink())
        self.assertTrue(marker.is_file())

    def test_cli_default_is_a_dry_run(self):
        stale = self.identifier("a")
        folder = self.candidate(stale, 10)
        for digit, days in (("c", 5), ("d", 4), ("e", 3)):
            self.candidate(self.identifier(digit), days)
        output = io.StringIO()
        with redirect_stdout(output):
            state_retention.main([str(self.root)])
        self.assertIn("dry run", output.getvalue())
        self.assertIn("internal/" + stale, output.getvalue())
        self.assertTrue(folder.is_dir())

    def test_dry_run_reports_without_changing_anything(self):
        stale = self.identifier("a")
        folder = self.candidate(stale, 10)
        for digit, days in (("c", 5), ("d", 4), ("e", 3)):
            self.candidate(self.identifier(digit), days)
        resume = self.root / "internal" / (".resume-" + self.identifier("b"[:16]))
        resume.mkdir()
        self.age(resume, 10)

        result = state_retention.run(self.root, apply=False, now=self.now)

        self.assertFalse(result["applied"])
        self.assertIn("dry run", result["summary"])
        self.assertGreater(result["bytes"], 0)
        self.assertTrue(folder.is_dir())
        self.assertTrue(resume.is_dir())
        self.assertEqual(list((self.root / "internal").glob(".retired-prune-*")), [])
        state_retention.run(self.root, apply=True, now=self.now)
        self.assertFalse(folder.exists())
        self.assertFalse(resume.exists())
        self.assertEqual(list((self.root / "internal").glob(".retired-prune-*")), [])


if __name__ == "__main__":
    unittest.main()
