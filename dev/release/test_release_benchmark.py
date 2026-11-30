import json, os, sys, tempfile, unittest
from pathlib import Path
from unittest.mock import patch
sys.path.insert(0, str(Path(__file__).resolve().parent))
from release_benchmark import run_benchmark
from release_timing import TimingError

class BenchmarkIsolationTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="bench-")
        self.base = Path(self.tmp.name)
        self.home = self.base / "home"
        self.home.mkdir()
        self.live = self.home / ".local/state/reduction/channels"
        self.live.mkdir(parents=True)
        self.repo = self.base / "repo"
        self.repo.mkdir()
        self.state = self.base / "state"
        self.evidence = self.base / "evidence"
        self.env = patch.dict(os.environ, {"HOME": str(self.home)})
        self.env.start()

    def tearDown(self):
        self.env.stop(); self.tmp.cleanup()

    def builder(self, repo, state, timing):
        return {"candidate": "a"*64, "sourceVersion": "b"*64, "status": "passed"}

    def test_rejects_live_descendant_ancestor_symlink_and_evidence_before_side_effects(self):
        for state in (self.live / "beta/probe", self.home / ".local/state/reduction", self.repo / "nested/state"):
            with self.assertRaises(TimingError):
                run_benchmark(self.repo, state, self.evidence, builder=self.builder, allow_cache_hit=True)
            self.assertFalse(self.evidence.exists())
        link = self.base / "state-link"
        link.symlink_to(self.live / "beta", target_is_directory=True)
        with self.assertRaises(TimingError):
            run_benchmark(self.repo, link, self.evidence, builder=self.builder, allow_cache_hit=True)
        with self.assertRaises(TimingError):
            run_benchmark(self.repo, self.state, self.live / "proof", builder=self.builder, allow_cache_hit=True)
        self.assertFalse((self.live / "proof").exists())
        with self.assertRaises(TimingError):
            run_benchmark(self.repo, self.state, self.repo / "proof", builder=self.builder, allow_cache_hit=True)

    def test_valid_isolated_run_binds_identity_and_marks_cache_hit(self):
        receipt = run_benchmark(self.repo, self.state, self.evidence, builder=self.builder, allow_cache_hit=True)
        self.assertEqual(receipt["status"], "passed")
        self.assertEqual(receipt["identity"]["candidate"], "a"*64)
        self.assertEqual(receipt["identity"]["source"], "b"*64)
        self.assertTrue(receipt["identity"]["cacheHit"])
        self.assertFalse(receipt["identity"]["validForFullRebuild"])

    def test_cache_hit_without_opt_in_is_not_a_passed_measurement(self):
        receipt = run_benchmark(self.repo, self.state, self.evidence, builder=self.builder)
        self.assertEqual(receipt["status"], "cache-hit")
        self.assertFalse(receipt["identity"]["validForFullRebuild"])

    def test_candidate_mismatch_and_builder_failure_fail_closed(self):
        with self.assertRaises(TimingError):
            run_benchmark(self.repo, self.state, self.evidence, builder=self.builder, expected_candidate="c"*64)
        with tempfile.TemporaryDirectory(prefix="bench2-") as d:
            base = Path(d); (base/"repo").mkdir(); (base/"state").mkdir()
            with self.assertRaises(TimingError):
                run_benchmark(base/"repo", base/"state", base/"evidence", builder=lambda *_: (_ for _ in ()).throw(RuntimeError("boom")))

    def test_failed_inner_phase_cannot_produce_passed_full_measurement(self):
        def failing(repo, state, timing):
            with timing.phase("gradle", parent="internal"):
                raise RuntimeError("inner failure")
        with self.assertRaises(TimingError):
            run_benchmark(self.repo, self.state, self.evidence, builder=failing, allow_cache_hit=True)
        receipt = json.loads((self.evidence / "receipt.json").read_text())
        self.assertEqual(receipt["status"], "failed")
        self.assertIn("gradle", receipt["failedPhases"])
        self.assertFalse(receipt["identity"]["cacheHit"])
        self.assertFalse(receipt["identity"]["validForFullRebuild"])

    def test_missing_inner_phases_are_a_cache_hit_not_a_full_measurement(self):
        receipt = run_benchmark(self.repo, self.state, self.evidence, builder=self.builder)
        self.assertEqual(receipt["status"], "cache-hit")
        self.assertNotEqual(receipt["status"], "passed")
        self.assertTrue(receipt["identity"]["cacheHit"])
        self.assertFalse(receipt["identity"]["validForFullRebuild"])

    def test_incomplete_none_and_unknown_outcomes_are_not_full_measurements(self):
        def partial(repo, state, timing):
            with timing.phase("source.freeze", parent="internal"):
                pass
            return {"candidate": "a"*64, "sourceVersion": "b"*64, "status": "passed"}
        builders = (("partial", partial), ("none", lambda *_: None),
                    ("unknown", lambda *_: {"candidate": "a"*64, "sourceVersion": "b"*64,
                                            "status": "unknown-outcome"}))
        for label, builder in builders:
            with self.subTest(outcome=label), tempfile.TemporaryDirectory(prefix="bench-outcome-") as d:
                base = Path(d); (base/"repo").mkdir(); (base/"state").mkdir()
                receipt = run_benchmark(base/"repo", base/"state", base/"evidence",
                                        builder=builder, allow_cache_hit=True)
                self.assertNotEqual(receipt["status"], "passed")
                self.assertFalse(receipt["identity"]["validForFullRebuild"])


if __name__ == "__main__":
    unittest.main()
