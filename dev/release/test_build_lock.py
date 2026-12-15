"""Machine build lock: shared slots, exclusive queueing and holder reporting."""
import os
from pathlib import Path
import select
import shlex
import shutil
import subprocess
import tempfile
import time
import unittest

ROOT = Path(__file__).resolve().parents[2]
BUILD_LOCK = ROOT / "dev/build/build-lock.sh"


class Output:
    def __init__(self, stream):
        self.stream = stream
        self.buffer = b""

    def line(self, timeout=10):
        deadline = time.monotonic() + timeout
        while b"\n" not in self.buffer:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise AssertionError("timed out waiting for output")
            ready, _, _ = select.select([self.stream], [], [], remaining)
            if not ready:
                raise AssertionError("timed out waiting for output")
            chunk = os.read(self.stream.fileno(), 4096)
            if not chunk:
                if self.buffer:
                    break
                raise AssertionError("output closed before the expected line")
            self.buffer += chunk
        if b"\n" in self.buffer:
            line, self.buffer = self.buffer.split(b"\n", 1)
            return line.decode() + "\n"
        line, self.buffer = self.buffer, b""
        return line.decode()

    def ready(self, timeout=0.3):
        if b"\n" in self.buffer:
            return True
        ready, _, _ = select.select([self.stream], [], [], timeout)
        return bool(ready)


def release(process):
    process.stdin.write(b"\n")
    process.stdin.flush()


@unittest.skipUnless(os.name == "posix" and shutil.which("bash"), "Requires bash")
class BuildLockTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory(prefix="build-lock-")
        self.addCleanup(work.cleanup)
        self.work = Path(work.name)
        self.state = self.work / "state"
        self.env = {key: value for key, value in os.environ.items()
                    if key not in ("REDUCTION_BUILD_LOCK_HELD", "REDUCTION_BUILD_SLOT_HELD",
                                   "REDUCTION_TASK_BUILD_SLOTS")}
        self.env["XDG_STATE_HOME"] = str(self.state)
        self.env["HOME"] = str(self.work / "home")
        self.processes = []

    def tearDown(self):
        for process in self.processes:
            if process.poll() is None and process.stdin:
                try:
                    process.stdin.write(b"\n")
                    process.stdin.flush()
                except (BrokenPipeError, ValueError):
                    pass
        for process in self.processes:
            try:
                process.communicate(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.communicate(timeout=10)
            for stream in (process.stdin, process.stdout, process.stderr):
                if stream:
                    stream.close()

    def spawn(self, *args):
        process = subprocess.Popen(
            ["bash", str(BUILD_LOCK), *args], env=self.env,
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        process.out = Output(process.stdout)
        process.err = Output(process.stderr)
        self.processes.append(process)
        return process

    def hold(self, mode, name):
        process = self.spawn(mode, "bash", "-c",
                             f'printf "%s started\\n" {name}; IFS= read -r _')
        self.assertEqual(process.out.line(), f"{name} started\n")
        return process

    def test_two_task_builds_use_the_two_shared_slots_together(self):
        first = self.hold("with_build_slot", "first")
        second = self.hold("with_build_slot", "second")
        self.assertIsNone(first.poll())
        self.assertIsNone(second.poll())
        third = self.spawn("with_build_slot", "bash", "-c", 'printf "third started\\n"')
        self.assertFalse(third.out.ready(), "the third build took a slot while both were busy")
        self.assertIn("build-lock: waiting for a task build slot", third.err.line())
        release(first)
        self.assertEqual(third.out.line(), "third started\n")
        self.assertEqual(third.wait(timeout=10), 0)
        release(second)
        self.assertEqual(first.wait(timeout=10), 0)
        self.assertEqual(second.wait(timeout=10), 0)

    def test_exclusive_waiter_is_served_before_a_new_task_build(self):
        active = self.hold("with_build_slot", "active")
        exclusive = self.spawn("with_build_lock", "bash", "-c",
                               'printf "exclusive started\\n"; IFS= read -r _')
        self.assertIn("build-lock: waiting for a task build slot", exclusive.err.line())
        self.assertIn(f"pid {active.pid}", exclusive.err.line())

        queued = self.spawn("with_build_slot", "bash", "-c", 'printf "queued started\\n"')
        self.assertIn("build-lock: waiting for another build to release", queued.err.line())
        self.assertIn(f"pid {exclusive.pid}", queued.err.line())
        self.assertFalse(queued.out.ready(),
                         "the new task build jumped ahead of the waiting exclusive")
        self.assertIsNone(exclusive.poll())

        release(active)
        self.assertEqual(active.wait(timeout=10), 0)
        self.assertEqual(exclusive.out.line(), "exclusive started\n")
        self.assertFalse(queued.out.ready(),
                         "the task build started while the exclusive held the lock")
        release(exclusive)
        self.assertEqual(exclusive.wait(timeout=10), 0)
        self.assertEqual(queued.out.line(), "queued started\n")
        self.assertEqual(queued.wait(timeout=10), 0)

    def test_exclusive_stage_that_already_holds_slots_does_not_wait_on_itself(self):
        script = (
            f'. {shlex.quote(str(BUILD_LOCK))}; '
            'mkdir -p "$XDG_STATE_HOME/reduction"; '
            'for i in 1 2; do exec {fd}>"$XDG_STATE_HOME/reduction/task-build.$i.lock"; flock "$fd"; done; '
            'with_build_lock printf "exclusive ok\\n"')
        result = subprocess.run(["bash", "-c", script], env=self.env,
                                capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, "exclusive ok\n")

    def test_exclusive_waiting_on_shared_lock_queues_new_task_builds(self):
        lock = self.state / "reduction/build.lock"
        lock.parent.mkdir(parents=True, exist_ok=True)
        script = (f'. {shlex.quote(str(BUILD_LOCK))}; exec 7<>"$1"; flock -s 7; '
                  'printf "legacy started\\n"; IFS= read -r _')
        legacy = subprocess.Popen(
            ["bash", "-c", script, "bash", str(lock)], env=self.env,
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        legacy.out = Output(legacy.stdout)
        legacy.err = Output(legacy.stderr)
        self.processes.append(legacy)
        self.assertEqual(legacy.out.line(), "legacy started\n")
        exclusive = self.spawn("with_build_lock", "bash", "-c",
                               'printf "exclusive started\\n"; IFS= read -r _')
        self.assertIn("build-lock: waiting for another build to release",
                      exclusive.err.line())
        self.assertIn(f"pid {legacy.pid}", exclusive.err.line())
        queued = self.spawn("with_build_slot", "bash", "-c", 'printf "queued started\\n"')
        self.assertIn("build-lock: waiting for another build to release",
                      queued.err.line())
        self.assertIn(f"pid {exclusive.pid}", queued.err.line())
        self.assertFalse(queued.out.ready(),
                         "the new task build ignored the exclusive waiter marker")
        release(legacy)
        self.assertEqual(legacy.wait(timeout=10), 0)
        self.assertEqual(exclusive.out.line(), "exclusive started\n")
        self.assertFalse(queued.out.ready(),
                         "the task build started while the exclusive held the lock")
        release(exclusive)
        self.assertEqual(exclusive.wait(timeout=10), 0)
        self.assertEqual(queued.out.line(), "queued started\n")
        self.assertEqual(queued.wait(timeout=10), 0)


if __name__ == "__main__":
    unittest.main()
