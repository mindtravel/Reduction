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
        folder = self.root / "build" / name
        folder.mkdir(parents=True)
        (folder / "artifact.bin").write_bytes(b"artifact" * 32)
        if receipt:
            (folder / "candidate.json").write_text(json.dumps(
                {"candidate": name, "versionName": "1.0.0", "versionCode": 1}))
            self.age(folder / "candidate.json", days)
        self.age(folder, days)
        return folder

    def related(self, kind, name, days):
        folder = self.root / "build" / kind / name
        folder.mkdir(parents=True)
        (folder / "run.log").write_text("evidence\n")
        self.age(folder, days)
        return folder

    def quick_candidate(self, name, days):
        folder = self.root / "build/quick" / name
        folder.mkdir(parents=True)
        (folder / "artifact.bin").write_bytes(b"quick" * 32)
        (folder / "candidate.json").write_text(json.dumps(
            {"candidate": name, "quick": True, "versionName": "1.0.0", "versionCode": 1}))
        self.age(folder / "candidate.json", days)
        self.age(folder, days)
        return folder

    def quick_related(self, kind, name, days):
        folder = self.root / "build/quick" / kind / name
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
        old_sealed = self.identifier("9")
        sealed = self.identifier("a")
        latest = self.identifier("b")
        stale = self.identifier("f")
        self.candidate(old_sealed, 11)
        self.candidate(sealed, 10)
        self.candidate(latest, 9)
        self.candidate(self.identifier("c"), 4)
        self.candidate(stale, 5)
        sealed_runs = self.related("build-runs", sealed, 10)
        stale_runs = self.related("build-runs", stale, 5)
        self.seal("beta", "1.0.1", old_sealed)
        self.seal("beta", "1.0.10", sealed)
        (self.root / "build/latest.json").write_text(json.dumps({"candidate": latest}))
        published = self.root / "beta/1.0.1"
        archived = self.root / "superseded/beta-1.0.0-old"
        archived.mkdir(parents=True)
        (archived / "artifact.apk").write_bytes(b"archived")

        state_retention.run(self.root, apply=True, now=self.now)

        self.assertTrue((self.root / "build" / sealed).is_dir())
        self.assertTrue((self.root / "build" / latest).is_dir())
        self.assertTrue((self.root / "build" / self.identifier("c")).is_dir())
        self.assertTrue(sealed_runs.is_dir())
        self.assertFalse((self.root / "build" / old_sealed).exists())
        self.assertFalse((self.root / "build" / stale).exists())
        self.assertTrue((published / "seal.json").is_file())
        self.assertTrue((archived / "artifact.apk").is_file())

    def test_only_newest_candidate_survives_even_when_young(self):
        names = [self.identifier(digit) for digit in "abcde"]
        for index, name in enumerate(names):
            self.candidate(name, 0.1 - index / 100)

        state_retention.run(self.root, apply=True, now=self.now)

        self.assertEqual(sorted(path.name for path in (self.root / "build").iterdir()), [names[-1]])

    def test_newest_frontend_evidence_and_ten_build_runs_survive(self):
        names = [format(index, "x") * 64 for index in range(12)]
        self.candidate(names[0], 20)
        runs = [self.related("build-runs", name, 15 - index) for index, name in enumerate(names)]
        evidence = [self.related("frontend-evidence", name, 15 - index) for index, name in enumerate(names)]

        state_retention.run(self.root, apply=True, now=self.now)

        self.assertTrue(runs[0].is_dir())  # it belongs to the kept candidate
        self.assertFalse(runs[1].exists())
        self.assertTrue(all(run.is_dir() for run in runs[2:]))
        self.assertTrue(evidence[0].is_dir())
        self.assertTrue(evidence[-1].is_dir())
        self.assertFalse(any(path.exists() for path in evidence[1:-1]))

    def test_only_newest_and_live_resume_survive(self):
        stale = self.identifier("1")
        live = self.identifier("2")
        newest = self.identifier("3")
        for days, candidate in ((3, stale), (4, live), (1 / 24, newest)):
            folder = self.root / "build" / (".resume-" + candidate[:16])
            folder.mkdir(parents=True)
            self.age(folder, days)
        frozen = self.root / "build/.frozen-checkout"
        frozen.mkdir()
        (frozen / "stage.json").write_text(json.dumps({"candidate": live}))

        state_retention.run(self.root, apply=True, now=self.now)

        self.assertFalse((self.root / "build" / (".resume-" + stale[:16])).exists())
        self.assertTrue((self.root / "build" / (".resume-" + live[:16])).is_dir())
        self.assertTrue((self.root / "build" / (".resume-" + newest[:16])).is_dir())
        self.assertTrue(frozen.is_dir())

    def test_old_quick_candidates_are_pruned_with_their_evidence(self):
        names = [self.identifier(digit) for digit in "abcde"]
        for index, name in enumerate(names):
            self.quick_candidate(name, 10 - index)
        (self.root / "build/quick/latest.json").write_text(json.dumps({"candidate": names[0]}))
        removed_runs = self.quick_related("build-runs", names[1], 10)
        removed_evidence = self.quick_related("frontend-evidence", names[1], 10)
        kept_evidence = self.quick_related("frontend-evidence", names[-1], 6)

        result = state_retention.run(self.root, apply=True, now=self.now)

        quick = self.root / "build/quick"
        self.assertEqual(sorted(path.name for path in quick.iterdir() if path.name in names),
                         [names[0], names[-1]])
        self.assertTrue(removed_runs.is_dir())  # one of the ten newest build-run logs
        self.assertFalse(removed_evidence.exists())
        self.assertTrue(kept_evidence.is_dir())
        self.assertTrue((quick / "latest.json").is_file())
        self.assertIn("quick-candidate", {removal.kind for removal in result["removals"]})

    def test_legacy_internal_folder_is_planned_without_renaming(self):
        stale = self.identifier("a")
        legacy = self.root / "internal" / stale
        legacy.mkdir(parents=True)
        (legacy / "candidate.json").write_text("{}")
        self.age(legacy / "candidate.json", 5)
        newest = self.root / "internal" / self.identifier("b")
        newest.mkdir()
        (newest / "candidate.json").write_text("{}")

        result = state_retention.run(self.root, apply=False, now=self.now)

        self.assertEqual([removal.path for removal in result["removals"]], [legacy])
        self.assertFalse((self.root / "build").exists())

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
        lock_path = self.root / "build/.build.lock"
        lock_path.parent.mkdir(parents=True, exist_ok=True)
        with lock_path.open("a+b") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            with self.assertRaises(state_retention.RetentionError) as caught:
                state_retention.run(self.root, apply=True, now=self.now)
            self.assertIn("locked", str(caught.exception))
            self.assertIn("build/.build.lock", str(caught.exception))
        self.assertTrue((self.root / "build" / stale).is_dir())

    def test_symlinked_candidate_is_refused(self):
        outside = Path(self.temporary.name) / "outside"
        outside.mkdir()
        marker = outside / "keep.txt"
        marker.write_text("outside")
        link = self.root / "build" / self.identifier("a")
        (self.root / "build").mkdir()
        link.symlink_to(outside, target_is_directory=True)

        with self.assertRaises(state_retention.RetentionError) as caught:
            state_retention.run(self.root, apply=True, now=self.now)

        self.assertIn("symlink", str(caught.exception))
        self.assertTrue(link.is_symlink())
        self.assertTrue(marker.is_file())

    def test_cli_default_is_a_dry_run(self):
        stale = self.identifier("a")
        folder = self.candidate(stale, 10)
        self.candidate(self.identifier("c"), 3)
        output = io.StringIO()
        with redirect_stdout(output):
            state_retention.main([str(self.root)])
        self.assertIn("dry run", output.getvalue())
        self.assertIn("build/" + stale, output.getvalue())
        self.assertTrue(folder.is_dir())

    def test_dry_run_reports_without_changing_anything(self):
        stale = self.identifier("a")
        folder = self.candidate(stale, 10)
        self.candidate(self.identifier("c"), 3)
        resume = self.root / "build" / (".resume-" + self.identifier("b")[:16])
        resume.mkdir()
        self.age(resume, 10)
        newer_resume = self.root / "build" / (".resume-" + self.identifier("d")[:16])
        newer_resume.mkdir()

        result = state_retention.run(self.root, apply=False, now=self.now)

        self.assertFalse(result["applied"])
        self.assertIn("dry run", result["summary"])
        self.assertGreater(result["bytes"], 0)
        self.assertTrue(folder.is_dir())
        self.assertTrue(resume.is_dir())
        self.assertEqual(list((self.root / "build").glob(".retired-prune-*")), [])
        state_retention.run(self.root, apply=True, now=self.now)
        self.assertFalse(folder.exists())
        self.assertFalse(resume.exists())
        self.assertEqual(list((self.root / "build").glob(".retired-prune-*")), [])

    def test_build_dir_renames_legacy_internal_once(self):
        from release_state import build_dir
        (self.root / "internal/quick").mkdir(parents=True)
        (self.root / "internal/latest.json").write_text("{}")

        self.assertEqual(build_dir(self.root), self.root / "build")
        self.assertTrue((self.root / "build/latest.json").is_file())
        self.assertFalse((self.root / "internal").exists())
        (self.root / "internal").mkdir()
        self.assertEqual(build_dir(self.root), self.root / "build")
        self.assertTrue((self.root / "internal").is_dir())


if __name__ == "__main__":
    unittest.main()
