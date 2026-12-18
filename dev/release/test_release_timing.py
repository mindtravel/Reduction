import json, os, signal, subprocess, sys, tempfile, threading, time, unittest
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
from release_timing import Timing, TimingError, environment_identity


class Clock:
    def __init__(self, values): self.values = list(values)
    def __call__(self): return self.values.pop(0)


class TimingTest(unittest.TestCase):
    def run_dir(self, base):
        return str(Path(base) / "run")

    def test_phase_records_success_and_rejects_monotonic_backwards(self):
        with tempfile.TemporaryDirectory(prefix="timing-test-") as d:
            t = Timing(self.run_dir(d), clock=Clock([10.0, 12.0]), wall_clock=Clock([20.0, 19.0]))
            with t.phase("compile", parent="root"):
                pass
            row = json.loads(Path(t.evidence_dir, "phases.jsonl").read_text().splitlines()[-1])
            self.assertEqual(row["status"], "completed"); self.assertEqual(row["durationSeconds"], 2.0)
            with tempfile.TemporaryDirectory(prefix="timing-test-") as e:
                u = Timing(self.run_dir(e), clock=Clock([10.0, 9.0]))
                with self.assertRaises(TimingError):
                    with u.phase("bad"): pass
                self.assertEqual(u.seal(required=[], status="failed")["status"], "failed")

    def test_active_phase_and_failed_phase_cannot_seal_passed(self):
        with tempfile.TemporaryDirectory(prefix="timing-test-") as d:
            t = Timing(self.run_dir(d))
            with t.phase("required"): pass
            with t.phase("still-running"):
                self.assertRaises(TimingError, t.seal, required=["required"], status="passed")
            with self.assertRaises(RuntimeError):
                with t.phase("failed"): raise RuntimeError("x")
            self.assertRaises(TimingError, t.seal, required=["required"], status="passed")
            self.assertEqual(t.seal(required=["required"], status="failed")["status"], "failed")

    @unittest.skipUnless(sys.platform.startswith("linux"), "subreaper is Linux-only")
    def test_dead_orphans_adopted_as_subreaper_are_reaped(self):
        # A grandchild orphaned below the timing process and then dead must not stay a zombie:
        # ancestors such as a JVM count an unreaped zombie as alive.
        script = ("import os, subprocess, sys, time\n"
                  "subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(0.3)'], start_new_session=True)\n"
                  "time.sleep(0.05)\n")
        with tempfile.TemporaryDirectory(prefix="timing-test-") as d:
            t = Timing(self.run_dir(d))
            if not t._subreaper:
                self.skipTest("prctl unavailable")
            t.subprocess("orphaner", [sys.executable, "-c", script])
            t.subprocess("wait", [sys.executable, "-c", "import time; time.sleep(1.5)"])
            me = os.getpid()
            zombies = [row for row in (t._proc_table() or {}).values() if row["ppid"] == me and row["state"] == "Z"]
            self.assertEqual([], zombies)

    def test_running_child_nonzero_child_and_orphan_cannot_seal_passed(self):
        with tempfile.TemporaryDirectory(prefix="timing-test-") as d:
            t = Timing(self.run_dir(d)); done = threading.Event(); errors = []
            def run(): 
                try: t.subprocess("long", [sys.executable, "-c", "import time; time.sleep(30)"])
                except BaseException as e: errors.append(e)
                finally: done.set()
            thread = threading.Thread(target=run); thread.start()
            for _ in range(200):
                if t.live: break
                time.sleep(0.01)
            self.assertRaises(TimingError, t.seal, required=[], status="passed")
            record=next(iter(t.live.values()))
            os.killpg(record["processGroup"], signal.SIGKILL)
            thread.join(5)
        with tempfile.TemporaryDirectory(prefix="timing-test-") as d:
            t = Timing(self.run_dir(d))
            with self.assertRaises(subprocess.CalledProcessError):
                t.subprocess("bad", [sys.executable, "-c", "raise SystemExit(3)"])
            self.assertRaises(TimingError, t.seal, required=[], status="passed")
        with tempfile.TemporaryDirectory(prefix="timing-test-") as d:
            t = Timing(self.run_dir(d))
            t.subprocess("parent", [sys.executable, "-c", "import subprocess,sys; p=subprocess.Popen([sys.executable,'-c','import time;time.sleep(20)']); print(p.pid, flush=True)"])
            self.assertRaises(TimingError, t.seal, required=[], status="passed")
            for name, pids in t.orphans.items():
                for pid in pids:
                    try: os.kill(pid, signal.SIGKILL)
                    except ProcessLookupError: pass

    def test_input_pipe_timeout_and_evidence_claim_and_reserved_fields(self):
        with tempfile.TemporaryDirectory(prefix="timing-test-") as d:
            t = Timing(self.run_dir(d))
            with self.assertRaises(subprocess.TimeoutExpired):
                t.subprocess("blocked", [sys.executable, "-c", "import time;time.sleep(30)"], timeout=0.3, input_data=b"x"*(4*1024*1024))
            self.assertRaises(TimingError, Timing, t.evidence_dir)
            with self.assertRaises(TimingError):
                with t.phase("reserved", status="completed"): pass

    def test_identity_binding_and_environment_redaction(self):
        with tempfile.TemporaryDirectory(prefix="timing-test-") as d:
            t = Timing(self.run_dir(d), candidate="a"*64, source="b"*64, recipe="c"*64)
            with t.phase("freeze"): pass
            receipt = t.seal(required=["freeze"], status="passed")
            self.assertEqual(receipt["candidate"], "a"*64); self.assertEqual(receipt["source"], "b"*64)
            self.assertEqual(receipt["recipe"], "c"*64)
        identity = environment_identity({"PATH": "/bin", "SECRET": "s"})
        self.assertIn("PATH", identity); self.assertNotIn("SECRET", identity)
        self.assertNotEqual(identity["PATH"], "/bin")

    @unittest.skipUnless(sys.platform.startswith("linux") and Path("/proc/self/stat").is_file(),
                         "requires Linux /proc")
    def test_grandchild_orphans_by_group_and_new_session_cannot_seal_passed(self):
        script = ("import subprocess, sys\n"
                  "subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(30)'], "
                  "start_new_session=%s)\n")
        for escape in (False, True):
            with self.subTest(new_session=escape), tempfile.TemporaryDirectory(prefix="timing-orphan-") as d:
                t = Timing(self.run_dir(d))
                try:
                    with t.phase("required"): pass
                    t.subprocess("parent", [sys.executable, "-c", script % escape])
                    self.assertTrue(t.orphans.get("parent"), t.orphans)
                    self.assertRaises(TimingError, t.seal, required=["required"], status="passed")
                finally:
                    pids = [pid for group in t.orphans.values() for pid in group]
                    for pid in pids:
                        try: os.kill(pid, signal.SIGKILL)
                        except ProcessLookupError: pass
                    for pid in pids:
                        try: os.waitpid(pid, 0)
                        except ChildProcessError: pass
                    t.close()

    def test_zero_exit_after_timeout_or_cancel_cannot_seal_passed(self):
        # The child says when its handler is installed. A fixed short timeout loses that race on
        # a busy machine, and a child stopped before the handler exists dies with the signal.
        script = ("import pathlib, signal, sys, time\n"
                  "signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))\n"
                  "pathlib.Path(sys.argv[1]).touch()\n"
                  "time.sleep(30)\n")
        def stop_when_ready(folder):
            ready = Path(folder) / "ready"
            cancel = threading.Event()
            def watch():
                deadline = time.monotonic() + 20
                while not ready.exists() and time.monotonic() < deadline: time.sleep(0.01)
                cancel.set()
            threading.Thread(target=watch, daemon=True).start()
            return ready, cancel
        with tempfile.TemporaryDirectory(prefix="timing-zero-") as d:
            t = Timing(self.run_dir(d))
            ready = Path(d) / "ready"
            try:
                with t.phase("required"): pass
                with self.assertRaises(subprocess.TimeoutExpired):
                    # Long enough for the interpreter to start; the assertions below still
                    # require that the stop came from the timeout.
                    t.subprocess("timeout", [sys.executable, "-c", script, str(ready)], timeout=3)
                self.assertTrue(ready.exists(), "the child was stopped before it was ready")
                self.assertEqual(t.children["timeout"]["exitCode"], 0)
                self.assertTrue(t.children["timeout"]["timedOut"])
                self.assertRaises(TimingError, t.seal, required=["required"], status="passed")
            finally:
                t.close()
        with tempfile.TemporaryDirectory(prefix="timing-zero-") as d:
            t = Timing(self.run_dir(d))
            ready, cancel = stop_when_ready(d)
            try:
                with t.phase("required"): pass
                with self.assertRaises(KeyboardInterrupt):
                    t.subprocess("cancel", [sys.executable, "-c", script, str(ready)], cancel=cancel)
                self.assertTrue(ready.exists(), "the child was stopped before it was ready")
                self.assertEqual(t.children["cancel"]["exitCode"], 0)
                self.assertTrue(t.children["cancel"]["cancelled"])
                self.assertRaises(TimingError, t.seal, required=["required"], status="passed")
            finally:
                t.close()

    def test_blocked_stdin_is_bounded_and_cannot_seal_passed(self):
        with tempfile.TemporaryDirectory(prefix="timing-stdin-") as d:
            t = Timing(self.run_dir(d))
            try:
                with t.phase("required"): pass
                started = time.monotonic()
                with self.assertRaises(subprocess.TimeoutExpired):
                    t.subprocess("stall", [sys.executable, "-c", "import time;time.sleep(30)"],
                                 timeout=0.3, input_data=b"x" * (8 * 1024 * 1024))
                self.assertLess(time.monotonic() - started, 5)
                self.assertTrue(t.children["stall"]["timedOut"])
                self.assertRaises(TimingError, t.seal, required=["required"], status="passed")
            finally:
                t.close()

    def test_wall_clock_reversal_uses_monotonic_duration_without_clamping(self):
        with tempfile.TemporaryDirectory(prefix="timing-wall-") as d:
            t = Timing(self.run_dir(d), clock=Clock([10.0, 13.0]), wall_clock=Clock([100.0, 50.0]))
            try:
                with t.phase("required"): pass
                receipt = t.seal(required=["required"], status="passed")
                phase = receipt["phases"][0]
                self.assertEqual(phase["durationSeconds"], 3.0)
                self.assertLess(phase["endUtc"], phase["startUtc"])
                self.assertEqual(receipt["status"], "passed")
            finally:
                t.close()

    def test_all_reserved_fields_are_rejected_before_the_body(self):
        values = {"status": "completed", "runId": "forged", "event": "forged", "failure": None,
                  "durationSeconds": 0, "clock": 0, "exitCode": 0, "timedOut": False, "cancelled": False}
        for key, value in values.items():
            with self.subTest(field=key), tempfile.TemporaryDirectory(prefix="timing-reserved-") as d:
                t = Timing(self.run_dir(d))
                try:
                    with self.assertRaises(TimingError):
                        with t.phase("required", **{key: value}):
                            raise RuntimeError("body must not run")
                finally:
                    t.close()

    def test_existing_empty_evidence_directory_cannot_be_claimed_twice(self):
        with tempfile.TemporaryDirectory(prefix="timing-claim-") as d:
            evidence = Path(d) / "run"
            evidence.mkdir()
            self.assertRaises(TimingError, Timing, evidence)


if __name__ == "__main__":
    unittest.main()
