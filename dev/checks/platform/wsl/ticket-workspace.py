"""Run the real Linux/WSL ticket sandbox for the workspace contract.

The desktop host starts platform/wsl/resources/workspace-supervisor.py inside a
systemd user scope and sends the one documented request. These cases do the same with
disposable directories and read the files the user would see. They cover TW05-TW09,
the rejection cases and the Git rule from docs/plugin/harness/ticket-workspace.md.

The supervisor's exit code is the command's exit code; stdout carries the command
output and stderr carries a refusal. No READY/EXIT text signals exist.
"""
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

HERE = Path(__file__).resolve()
ROOT = HERE.parents[4]
SUPERVISOR = ROOT / "platform/wsl/resources/workspace-supervisor.py"
SYSTEMD_RUN = shutil.which("systemd-run")
PYTHON = sys.executable
NOT_STARTED = 125
OUTPUT_LIMIT = 1 << 20


def sandbox_command():
    return [SYSTEMD_RUN, "--user", "--scope", "--quiet",
            "--property=TasksMax=32", "--property=MemoryMax=2G",
            PYTHON, "-I", "-B", str(SUPERVISOR)]


def run(frame, timeout=60):
    """Start the real supervisor and read its two pipes to EOF.

    The request pipe stays open until the command exits: closing it tells the
    supervisor to stop the tree, the same signal the desktop host sends on cancel.
    """
    process = subprocess.Popen(sandbox_command(), stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                               stderr=subprocess.PIPE)
    process.stdin.write(json.dumps(frame, ensure_ascii=False).encode() + b"\n")
    process.stdin.flush()
    try:
        stdout = process.stdout.read()
        stderr = process.stderr.read()
        code = process.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        process.kill(); process.wait(); raise
    finally:
        process.stdin.close(); process.stdout.close(); process.stderr.close()
    return code, stdout, stderr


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

    def mounts(self, workspace=None, writable=True, extra=None):
        return [
            {"path": "/input", "source": str(self.input), "writable": False},
            {"path": "/workspace", "source": str(workspace or self.workspace), "writable": writable},
            {"path": "/work", "source": str(self.work), "writable": True},
        ] + (extra or [])

    def frame(self, command, workspace=None, writable=True, extra=None, environment=None, cwd="/workspace"):
        TicketWorkspaceSandbox.counter += 1
        return {
            "identity": "ticket-workspace-" + str(TicketWorkspaceSandbox.counter),
            "mounts": self.mounts(workspace, writable, extra),
            "excluded": [],
            "cwd": cwd,
            "argv": ["/bin/sh", "-c", command],
            "environment": environment or {},
            "timeoutMs": 30_000,
            "outputLimitBytes": OUTPUT_LIMIT,
        }

    def shell(self, command, **options):
        code, stdout, stderr = run(self.frame(command, **options))
        self.assertEqual(0, code, "stdout=" + stdout.decode("utf-8", "replace")
                         + "\nstderr=" + stderr.decode("utf-8", "replace"))
        return stdout.decode("utf-8")

    @unittest.skipUnless(shutil.which("pandoc") and shutil.which("xelatex"), "Requires the host document toolchain")
    def test_host_document_toolchain(self):
        self.shell("printf '# Report' | pandoc -f markdown --pdf-engine=xelatex -o report.pdf")
        self.assertTrue((self.workspace / "report.pdf").read_bytes().startswith(b"%PDF-"), "WP03")

    def assert_rejected(self, extra):
        frame = self.frame("printf ran > /workspace/should-not-exist", extra=extra)
        code, stdout, stderr = run(frame)
        self.assertEqual(NOT_STARTED, code, "stdout=" + stdout.decode("utf-8", "replace")
                         + "\nstderr=" + stderr.decode("utf-8", "replace"))
        self.assertEqual(b"", stdout)
        lines = stderr.decode("utf-8").splitlines()
        self.assertEqual(1, len(lines), stderr)
        receipt = json.loads(lines[0])
        self.assertEqual("prepare", receipt["stage"])
        self.assertTrue(receipt["code"])
        self.assertTrue(receipt["message"])
        self.assertFalse((self.workspace / "should-not-exist").exists())
        return receipt

    def test_tw05_executor_starts_at_the_main_workspace(self):
        output = self.shell(
            'pwd; printf "\\n--\\n"; ls -1 /workspace; printf "\\n--\\n"; '
            'cat "/workspace-also/旁 边/beta.txt"; printf "\\n"; ls -1 /workspace-also',
            extra=[{"path": "/workspace-also/旁 边", "source": str(self.also), "writable": False}])
        lines = [line for line in output.splitlines() if line]
        self.assertEqual(["/workspace", "--", "alpha.txt", "--", "beta", "旁 边"], lines)

    def test_tw06_workspace_and_work_share_the_draft(self):
        (self.work / "draft.txt").write_text("draft", encoding="utf-8")
        output = self.shell(
            'printf written > /workspace/from-draft.txt; pwd; ls -1 /workspace; '
            'test ! -e /workspace-also && echo no-also',
            workspace=self.work, writable=True)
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
            extra=[{"path": "/workspace-also/旁 边", "source": str(self.also), "writable": False}])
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

    def test_invalid_mounts_are_rejected_before_the_worker_starts(self):
        second = self.base / "第二个"
        second.mkdir()
        cases = [
            ("dot-dot name", [{"path": "/workspace-also/..", "source": str(self.also), "writable": False}]),
            ("duplicate target", [{"path": "/workspace-also/dup", "source": str(self.also), "writable": False},
                                  {"path": "/workspace-also/dup", "source": str(second), "writable": False}]),
            ("case-only duplicate", [{"path": "/workspace-also/Lab", "source": str(self.also), "writable": False},
                                     {"path": "/workspace-also/lab", "source": str(second), "writable": False}]),
            ("source equals input", [{"path": "/workspace-also/input", "source": str(self.input),
                                      "writable": False}]),
        ]
        for name, extra in cases:
            with self.subTest(name=name):
                receipt = self.assert_rejected(extra)
                self.assertIn(receipt["code"], ("invalid_mount", "invalid_request"))

    def test_chinese_name_with_space_can_be_read_and_written(self):
        experiment = self.base / "实验 室"
        experiment.mkdir()
        (experiment / "资料.txt").write_text("原始", encoding="utf-8")
        output = self.shell(
            'cat "/workspace-also/实验 室/资料.txt"; '
            'printf 新增 > "/workspace-also/实验 室/结果.txt"; '
            'printf "\\n"; cat "/workspace-also/实验 室/结果.txt"',
            extra=[{"path": "/workspace-also/实验 室", "source": str(experiment), "writable": True}])
        self.assertEqual("原始\n新增", output.strip())
        self.assertEqual("新增", (experiment / "结果.txt").read_text(encoding="utf-8"))

    def test_git_is_created_only_in_the_draft_work_directory(self):
        output = self.shell(
            'cd /work && git init -q && printf one > a.txt && git add a.txt && '
            'git -c user.name=Ticket -c user.email=ticket@example.invalid commit -q -m initial && '
            'git log --oneline -1 && test ! -e /workspace/.git && test ! -e "/workspace-also/旁 边/.git" && echo isolated',
            extra=[{"path": "/workspace-also/旁 边", "source": str(self.also), "writable": False}])
        self.assertIn("initial", output)
        self.assertTrue(output.strip().endswith("isolated"))
        self.assertTrue((self.work / ".git/HEAD").is_file())
        self.assertFalse((self.workspace / ".git").exists())
        self.assertFalse((self.also / ".git").exists())


if __name__ == "__main__":
    unittest.main()
