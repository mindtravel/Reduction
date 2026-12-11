"""Run the real Linux/WSL ticket sandbox for the workspace contract.

The desktop host starts platform/wsl/resources/workspace-supervisor.py inside a
systemd user scope. These cases do the same with disposable directories, then read
the files the user would see. They cover TW05-TW09, the rejection cases and the
Git rule from docs/plugin/harness/ticket-workspace.md.
"""
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import threading
import unittest

HERE = Path(__file__).resolve()
ROOT = HERE.parents[4]
SUPERVISOR = ROOT / "platform/wsl/resources/workspace-supervisor.py"
GIT_RUNTIME = ROOT / "platform/wsl/src/WslGitRuntime.kt"
SYSTEMD_RUN = shutil.which("systemd-run")
PYTHON = sys.executable

READY = "READY"
EXIT = "EXIT "
REJECTED = "NOT_STARTED "


def sandbox_command():
    return [SYSTEMD_RUN, "--user", "--scope", "--quiet",
            "--property=TasksMax=32", "--property=MemoryMax=2G",
            PYTHON, "-I", "-B", str(SUPERVISOR)]


def run_shell(frame, timeout=45):
    """Start the real supervisor, keep its control input open, and read one Shell result."""
    process = subprocess.Popen(sandbox_command(), stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                               stderr=subprocess.PIPE, text=True)
    stderr = []
    reader = threading.Thread(target=lambda: stderr.append(process.stderr.read()))
    reader.start()
    stdout = []
    try:
        process.stdin.write(json.dumps(frame, ensure_ascii=False) + "\n")
        process.stdin.flush()
        out_reader = threading.Thread(target=lambda: stdout.extend(process.stdout.readlines()))
        out_reader.start()
        out_reader.join(timeout)
        if out_reader.is_alive():
            process.kill()
            process.wait()
            raise AssertionError("The supervisor did not produce a terminal frame")
        terminal = [line for line in stdout if line.startswith(EXIT) or line.startswith(REJECTED)]
        if not terminal:
            raise AssertionError("No EXIT or NOT_STARTED frame: " + "".join(stdout))
        try:
            process.stdin.close()
        except OSError:
            pass
        process.wait(timeout=timeout)
        reader.join(timeout)
        return process.returncode, "".join(stdout), stderr[0] if stderr else ""
    finally:
        if process.poll() is None:
            process.kill()
            process.wait()
        for stream in (process.stdin, process.stdout, process.stderr):
            try:
                stream.close()
            except OSError:
                pass


def run_command(frame, timeout=60):
    """Run an argv command frame (Git verification) through the same supervisor."""
    process = subprocess.Popen(sandbox_command(), stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                               stderr=subprocess.PIPE, text=True)
    stdout, stderr = process.communicate(json.dumps(frame, ensure_ascii=False) + "\n", timeout=timeout)
    return process.returncode, stdout, stderr


def prepare_git_script():
    """Read the production Git script so the test follows WslGitRuntime, not a copy."""
    text = GIT_RUNTIME.read_text(encoding="utf-8")
    marker = 'private val prepareGit = """'
    start = text.index(marker) + len(marker)
    end = text.index('""".trimIndent()', start)
    return text[start:end].replace("${'$'}", "$")


@unittest.skipUnless(sys.platform.startswith("linux") and SYSTEMD_RUN,
                     "These cases need a Linux host with systemd-run and Bubblewrap")
class TicketWorkspaceSandbox(unittest.TestCase):
    counter = 0

    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="reduction-ticket-workspace-")
        self.addCleanup(temporary.cleanup)
        self.base = Path(temporary.name).resolve()
        self.work = self.base / "work" / "ticket"
        self.work.mkdir(parents=True)
        self.private = self.base / "state"
        self.input = self.private / ".shell-input-fixture"
        self.input.mkdir(parents=True)
        self.workspace = self.base / "主工作区"
        self.workspace.mkdir()
        (self.workspace / "alpha.txt").write_text("alpha", encoding="utf-8")
        self.also = self.base / "旁 边"
        self.also.mkdir()
        (self.also / "beta.txt").write_text("beta", encoding="utf-8")

    def frame(self, command, workspace=None, writable=True, mounts=None, work=None,
              environment=None, input_directory=None):
        TicketWorkspaceSandbox.counter += 1
        return {
            "command": command,
            "input": str(input_directory or self.input),
            "work": str(work or self.work),
            "nativeWork": True,
            "privateTools": str(self.private),
            "environment": environment or {},
            "outputMarker": "MARKER-" + str(TicketWorkspaceSandbox.counter),
            "exitToken": "token-" + str(TicketWorkspaceSandbox.counter),
            "managedJob": True,
            "private": [str(self.private)],
            "timeoutSeconds": 30,
            "workspaceWritable": writable,
            "excluded": [],
            "workspace": str(workspace or self.workspace),
            "mounts": mounts or [],
        }

    def shell(self, command, **options):
        frame = self.frame(command, **options)
        code, stdout, stderr = run_shell(frame)
        self.assertEqual(0, code, "stdout=" + stdout + "\nstderr=" + stderr)
        self.assertIn(READY, stdout)
        self.assertIn(EXIT, stdout)
        marker = frame["outputMarker"] + "\n"
        self.assertTrue(stderr.startswith(marker), stderr)
        return stderr[len(marker):]

    def assert_rejected(self, mounts):
        frame = self.frame("printf ran > /workspace/should-not-exist", mounts=mounts)
        code, stdout, stderr = run_shell(frame)
        self.assertEqual(125, code, "stdout=" + stdout + "\nstderr=" + stderr)
        token = frame["exitToken"]
        self.assertTrue(stdout.startswith(REJECTED + token + " "), stdout)
        self.assertNotIn(READY, stdout)
        self.assertNotIn(EXIT, stdout)
        self.assertNotIn(frame["outputMarker"], stderr)
        self.assertFalse((self.workspace / "should-not-exist").exists())
        return json.loads(stdout[len(REJECTED + token + " "):])

    def test_tw05_executor_starts_at_the_main_workspace(self):
        output = self.shell(
            'pwd; printf "\\n--\\n"; ls -1 /workspace; printf "\\n--\\n"; '
            'cat "/workspace-also/旁 边/beta.txt"; printf "\\n"; ls -1 /workspace-also',
            mounts=[{"path": "/workspace-also/旁 边", "source": str(self.also),
                     "writable": False, "excluded": []}])
        lines = [line for line in output.splitlines() if line]
        self.assertEqual(["/workspace", "--", "alpha.txt", "--", "beta", "旁 边"], lines)

    def test_tw06_workspace_and_work_share_the_draft(self):
        (self.work / "draft.txt").write_text("draft", encoding="utf-8")
        output = self.shell(
            'printf written > /workspace/from-draft.txt; pwd; ls -1 /workspace; '
            'test ! -e /workspace-also && echo no-also',
            workspace=self.work, writable=False)
        lines = [line for line in output.splitlines() if line]
        self.assertEqual("/workspace", lines[0])
        self.assertIn("draft.txt", lines)
        self.assertIn("from-draft.txt", lines)
        self.assertIn("no-also", lines)
        self.assertEqual("written", (self.work / "from-draft.txt").read_text(encoding="utf-8"))

    def test_tw07_write_reaches_the_main_workspace(self):
        self.shell('printf new > /workspace/from-ticket.txt')
        self.assertEqual("new", (self.workspace / "from-ticket.txt").read_text(encoding="utf-8"))

    def test_tw08_read_only_workspace_and_also_refuse_writes(self):
        output = self.shell(
            'if (printf x > /workspace/blocked.txt) 2>/dev/null; then echo WROTE; else echo DENIED; fi',
            writable=False)
        self.assertEqual("DENIED", output.strip())
        self.assertFalse((self.workspace / "blocked.txt").exists())

        output = self.shell(
            'if (printf x > "/workspace-also/旁 边/blocked.txt") 2>/dev/null; '
            'then echo WROTE; else echo DENIED; fi',
            mounts=[{"path": "/workspace-also/旁 边", "source": str(self.also),
                     "writable": False, "excluded": []}])
        self.assertEqual("DENIED", output.strip())
        self.assertFalse((self.also / "blocked.txt").exists())
        self.assertEqual("beta", (self.also / "beta.txt").read_text(encoding="utf-8"))

    def test_tw09_unlisted_host_directory_is_unreachable(self):
        unlisted = self.base / "未列出的文件夹"
        unlisted.mkdir()
        (unlisted / "secret.txt").write_text("secret", encoding="utf-8")
        output = self.shell(
            'test ! -e "$UNLISTED/secret.txt" && test ! -e "$UNLISTED" && echo hidden',
            environment={"UNLISTED": str(unlisted)})
        self.assertEqual("hidden", output.strip())

    def test_old_targets_and_invalid_names_are_rejected_before_the_worker_starts(self):
        second = self.base / "第二个"
        second.mkdir()
        cases = [
            ("old numbered target", [{"path": "/workspace-roots/0", "source": str(self.also),
                                      "writable": False, "excluded": []}]),
            ("dot-dot name", [{"path": "/workspace-also/..", "source": str(self.also),
                               "writable": False, "excluded": []}]),
            ("name with a slash", [{"path": "/workspace-also/a/b", "source": str(self.also),
                                    "writable": False, "excluded": []}]),
            ("duplicate target", [{"path": "/workspace-also/dup", "source": str(self.also),
                                   "writable": False, "excluded": []},
                                  {"path": "/workspace-also/dup", "source": str(second),
                                   "writable": False, "excluded": []}]),
            ("case-only duplicate", [{"path": "/workspace-also/Lab", "source": str(self.also),
                                      "writable": False, "excluded": []},
                                     {"path": "/workspace-also/lab", "source": str(second),
                                      "writable": False, "excluded": []}]),
            ("source equals input", [{"path": "/workspace-also/input", "source": str(self.input),
                                      "writable": False, "excluded": []}]),
        ]
        for name, mounts in cases:
            with self.subTest(name=name):
                receipt = self.assert_rejected(mounts)
                self.assertEqual("before_worker_spawn", receipt["stage"])
                self.assertTrue(receipt["error"])
                self.assertGreater(receipt["supervisorLinuxPid"], 0)

    def test_chinese_name_with_space_can_be_read_and_written(self):
        experiment = self.base / "实验 室"
        experiment.mkdir()
        (experiment / "资料.txt").write_text("原始", encoding="utf-8")
        output = self.shell(
            'cat "/workspace-also/实验 室/资料.txt"; '
            'printf 新增 > "/workspace-also/实验 室/结果.txt"; '
            'printf "\\n"; cat "/workspace-also/实验 室/结果.txt"',
            mounts=[{"path": "/workspace-also/实验 室", "source": str(experiment),
                     "writable": True, "excluded": []}])
        self.assertEqual("原始\n新增", output.strip())
        self.assertEqual("新增", (experiment / "结果.txt").read_text(encoding="utf-8"))

    def test_git_is_created_only_in_the_draft_work_directory(self):
        frame = {
            "argv": ["/bin/sh", "-ec", prepare_git_script(), "workspace-git",
                     str(self.workspace), "write"],
            "cwd": str(self.work),
            "mounts": [{"path": str(self.workspace), "writable": True},
                       {"path": str(self.also), "writable": False},
                       {"path": str(self.work), "writable": True}],
            "excluded": [],
            "environment": {},
            "timeoutMs": 30_000,
        }
        code, stdout, stderr = run_command(frame)
        self.assertEqual(0, code, stderr)
        receipt = json.loads(stdout)
        self.assertIn(receipt["exitCode"], (0, 1), receipt)
        self.assertTrue((self.work / ".git/HEAD").is_file())
        self.assertFalse((self.workspace / ".git").exists())
        self.assertFalse((self.also / ".git").exists())


if __name__ == "__main__":
    unittest.main()
