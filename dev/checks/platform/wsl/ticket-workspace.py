"""Run the real Linux/WSL ticket sandbox for the workspace contract.

The desktop host starts platform/wsl/resources/workspace-supervisor.py inside a
systemd user scope and sends the one documented request. These cases do the same with
disposable directories and read the files the user would see. They cover TW05-TW09,
the rejection cases and the Git rule from docs/plugin/harness/ticket-workspace.md.

The supervisor's exit code is the command's exit code; stdout carries the command
output and stderr carries a refusal. No READY/EXIT text signals exist.
"""
import json
import os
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


def run(frame, timeout=60, env=None):
    """Start the real supervisor and read its two pipes to EOF.

    The request pipe stays open until the command exits: closing it tells the
    supervisor to stop the tree, the same signal the desktop host sends on cancel.
    """
    process = subprocess.Popen(sandbox_command(), stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                               stderr=subprocess.PIPE, env={**os.environ, **(env or {})})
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
        primary = str(workspace or self.workspace)
        entries = []
        def add(path, source, can_write, protect):
            if any(entry["path"] == path for entry in entries):
                return
            entries.append({"path": path, "source": source, "writable": can_write, "protectGit": protect})
        add(str(self.input), str(self.input), False, False)
        add(primary, primary, writable, True)
        add(str(self.work), str(self.work), True, True)
        entries.extend(extra or [])
        return entries

    def frame(self, command, workspace=None, writable=True, extra=None, environment=None, cwd=None, hidden=None):
        TicketWorkspaceSandbox.counter += 1
        return {
            "identity": "ticket-workspace-" + str(TicketWorkspaceSandbox.counter),
            "mounts": self.mounts(workspace, writable, extra),
            "excluded": [],
            "hidden": sorted(str(path) for path in (hidden or [])),
            "cwd": str(cwd or workspace or self.workspace),
            "scratch": str(self.work / ".reduction-tmp"),
            "unrestricted": False,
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
        frame = self.frame("printf ran > '" + str(self.workspace / "should-not-exist") + "'", extra=extra)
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
            'pwd; printf "\\n--\\n"; ls -1 "' + str(self.workspace) + '"; printf "\\n--\\n"; '
            'cat "' + str(self.also) + '/beta.txt"; printf "\\n"; test -f "' + str(self.also) + '/beta.txt" && echo also-ok; '
            'test -f /etc/passwd && echo disk-read',
            extra=[{"path": str(self.also), "source": str(self.also), "writable": False, "protectGit": False}])
        lines = [line for line in output.splitlines() if line]
        self.assertEqual([str(self.workspace), "--", "alpha.txt", "--", "beta", "also-ok", "disk-read"], lines)

    def test_tw06_workspace_and_work_share_the_draft(self):
        (self.work / "draft.txt").write_text("draft", encoding="utf-8")
        output = self.shell(
            'printf written > "' + str(self.work) + '/from-draft.txt"; pwd; ls -1 "' + str(self.work) + '"; '
            'test ! -e "' + str(self.workspace) + '/from-draft.txt" && echo no-also',
            workspace=self.work, writable=True)
        lines = [line for line in output.splitlines() if line]
        self.assertEqual(str(self.work), lines[0])
        self.assertIn("draft.txt", lines)
        self.assertIn("from-draft.txt", lines)
        self.assertIn("no-also", lines)
        self.assertEqual("written", (self.work / "from-draft.txt").read_text(encoding="utf-8"))

    def test_tw07_write_reaches_the_main_workspace(self):
        self.shell('printf new > "' + str(self.workspace) + '/from-ticket.txt"')
        self.assertEqual("new", (self.workspace / "from-ticket.txt").read_text(encoding="utf-8"))

    def test_tw08_read_only_workspace_and_also_refuse_writes(self):
        output = self.shell(
            'if (printf x > "' + str(self.workspace) + '/blocked.txt") 2>/dev/null; then echo WROTE; else echo DENIED; fi',
            writable=False)
        self.assertEqual("DENIED", output.strip())
        self.assertFalse((self.workspace / "blocked.txt").exists())

        output = self.shell(
            'if (printf x > "' + str(self.also) + '/blocked.txt") 2>/dev/null; then echo WROTE; else echo DENIED; fi',
            extra=[{"path": str(self.also), "source": str(self.also), "writable": False, "protectGit": False}])
        self.assertEqual("DENIED", output.strip())
        self.assertFalse((self.also / "blocked.txt").exists())
        self.assertEqual("beta", (self.also / "beta.txt").read_text(encoding="utf-8"))

    def test_tw09_unlisted_host_directory_is_readable_but_not_writable(self):
        unlisted = self.base / "未列出的文件夹"
        unlisted.mkdir()
        (unlisted / "secret.txt").write_text("secret", encoding="utf-8")
        output = self.shell(
            'cat "' + str(unlisted) + '/secret.txt"; printf "\\n"; '
            'if (printf x > "' + str(unlisted) + '/new.txt") 2>/dev/null; then echo WROTE; else echo DENIED; fi; '
            'if rm -f "' + str(unlisted) + '/secret.txt" 2>/dev/null; then echo DELETED; else echo KEPT; fi')
        lines = output.strip().splitlines()
        self.assertEqual(["secret", "DENIED", "KEPT"], lines)
        self.assertFalse((unlisted / "new.txt").exists())
        self.assertEqual("secret", (unlisted / "secret.txt").read_text(encoding="utf-8"))

    def test_application_private_paths_are_unreadable_and_unwritable(self):
        private = self.base / "state" / "tool-state"
        private.mkdir(parents=True)
        sentinel = private / "secret.txt"
        sentinel.write_text("PRIVATE-SECRET", encoding="utf-8")
        config = self.base / "state" / "settings-key"
        config.write_text("CONFIG-SECRET", encoding="utf-8")
        output = self.shell(
            'cd "' + str(self.workspace) + '"; '
            'if cat "' + str(sentinel) + '" >/dev/null 2>&1; then echo READ_PRIVATE; else echo HIDDEN; fi; '
            'test ! -e "' + str(sentinel) + '"; '
            'if printf damaged > "' + str(private) + '/new.txt" 2>/dev/null; then echo WROTE; else echo DENIED; fi; '
            'if printf damaged > "' + str(config) + '" 2>/dev/null; then echo WROTE_CONFIG; else echo DENIED_CONFIG; fi; '
            'test ! -s "' + str(config) + '"',
            hidden=[private, config])
        self.assertEqual(["HIDDEN", "DENIED", "DENIED_CONFIG"], output.strip().splitlines())
        self.assertEqual("PRIVATE-SECRET", sentinel.read_text(encoding="utf-8"))
        self.assertEqual("CONFIG-SECRET", config.read_text(encoding="utf-8"))
        self.assertFalse((private / "new.txt").exists())

    def test_invalid_mounts_are_rejected_before_the_worker_starts(self):
        second = self.base / "第二个"
        second.mkdir()
        existing = self.base / "existing-target"
        existing.mkdir()
        upper = self.base / "Lab"
        lower = self.base / "lab"
        upper.mkdir()
        lower.mkdir()
        cases = [
            ("dot-dot name", [{"path": str(self.also) + "/..", "source": str(self.also), "writable": False}]),
            ("duplicate target", [{"path": str(existing), "source": str(self.also), "writable": False},
                                  {"path": str(existing), "source": str(second), "writable": False}]),
            ("case-only duplicate", [{"path": str(upper), "source": str(upper), "writable": False},
                                     {"path": str(lower), "source": str(lower), "writable": False}]),
            ("source equals input", [{"path": str(existing), "source": str(self.input), "writable": False}]),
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
            'cat "' + str(experiment) + '/资料.txt"; '
            'printf 新增 > "' + str(experiment) + '/结果.txt"; '
            'printf "\\n"; cat "' + str(experiment) + '/结果.txt"',
            extra=[{"path": str(experiment), "source": str(experiment), "writable": True, "protectGit": True}])
        self.assertEqual("原始\n新增", output.strip())
        self.assertEqual("新增", (experiment / "结果.txt").read_text(encoding="utf-8"))

    def test_git_is_created_only_in_the_draft_work_directory(self):
        output = self.shell(
            'cd "' + str(self.work) + '" && git init -q && printf one > a.txt && git add a.txt && '
            'git -c user.name=Ticket -c user.email=ticket@example.invalid commit -q -m initial && '
            'git log --oneline -1 && test ! -e "' + str(self.workspace) + '/.git" && '
            'test ! -e "' + str(self.also) + '/.git" && echo isolated',
            extra=[{"path": str(self.also), "source": str(self.also), "writable": False, "protectGit": False}])
        self.assertIn("initial", output)
        self.assertTrue(output.strip().endswith("isolated"))
        self.assertTrue((self.work / ".git/HEAD").is_file())
        self.assertFalse((self.workspace / ".git").exists())
        self.assertFalse((self.also / ".git").exists())

    def test_mcp_accounts_directory_is_not_readable(self):
        home = self.base / "home"
        accounts = home / ".reduction-mcp-accounts"
        accounts.mkdir(parents=True)
        (accounts / "secret.txt").write_text("token", encoding="utf-8")
        frame = self.frame('test ! -e "' + str(accounts) + '/secret.txt" && echo hidden', hidden=[accounts])
        code, stdout, stderr = run(frame, env={"HOME": str(home)})
        self.assertEqual(0, code, stderr.decode("utf-8", "replace"))
        self.assertEqual("hidden", stdout.decode("utf-8").strip())

if __name__ == "__main__":
    unittest.main()
