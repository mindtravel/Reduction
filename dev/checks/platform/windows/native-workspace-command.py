"""Exercise the packaged Windows workspace helper using isolated, disposable files.

``ReductionWorkspace.exe`` records the folder grants at settings reconciliation and runs
each command under a restricted token. Its stdout/stderr are the command's pipes and its
exit code is the command's exit code.

Shell success, non-zero, timeout, cancellation, Git, real-path read/write, the read-only
workspace, the loopback network and the card callback live in ``HostCommandContract.java``.
This file keeps the grant/revoke and restricted-token cases the helper owns.
"""
import argparse
import base64
import ctypes
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import uuid

parser = argparse.ArgumentParser()
parser.add_argument("--shell", type=Path, required=True)
parser.add_argument("--git", type=Path)
parser.add_argument("--trace", type=Path)
args, remaining = parser.parse_known_args()
HELPER = args.shell.resolve() / "ReductionWorkspace.exe"
def _run(op, request, cancel_marker=None, timeout=30):
    """Send one control request and return (exit code, stdout bytes, stderr bytes)."""
    child = subprocess.Popen([str(HELPER), op], stdin=subprocess.PIPE,
                             stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    out, err = [], []
    readers = [
        threading.Thread(target=lambda: out.append(child.stdout.read())),
        threading.Thread(target=lambda: err.append(child.stderr.read())),
    ]
    for reader in readers:
        reader.start()
    child.stdin.write(json.dumps(request).encode() + b"\n")
    child.stdin.flush()
    if cancel_marker is not None:
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline and not Path(cancel_marker).exists() and child.poll() is None:
            time.sleep(0.02)
        child.stdin.close()
    try:
        code = child.wait(timeout=timeout)
    finally:
        if child.poll() is None:
            child.kill()
            child.wait()
        try:
            child.stdin.close()
        except OSError:
            pass
        for reader in readers:
            reader.join(5)
        for stream in (child.stdout, child.stderr):
            try:
                stream.close()
            except OSError:
                pass
    return code, (out[0] if out else b""), (err[0] if err else b"")


class NativeWorkspaceContract(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.base = Path(folder.name).resolve()
        # Python's tempfile creates an OWNER RIGHTS-only DACL. A real user folder carries the
        # user's ACE, and the restricted token reads through that; give the fixture the same shape.
        icacls = Path(os.environ["SystemRoot"], "System32/icacls.exe")
        user = os.environ.get("USERDOMAIN", "") + "\\" + os.environ.get("USERNAME", "")
        subprocess.run([icacls, str(self.base), "/grant", user + ":(OI)(CI)F"], check=True,
                       stdout=subprocess.DEVNULL, creationflags=subprocess.CREATE_NO_WINDOW)
        self.work = self.base / "工单"
        self.work.mkdir()
        self.readonly = self.base / "read only"
        self.readonly.mkdir()
        self.private = self.work / "private"
        self.private.mkdir()
        (self.private / "only.txt").write_text("excluded")
        (self.readonly / "only.txt").write_text("readable")
        self.workspace = self.base / "主工作区"
        self.workspace.mkdir()
        (self.workspace / "alpha.txt").write_text("alpha", encoding="utf-8")
        self.also = self.base / "旁 边"
        self.also.mkdir()
        (self.also / "beta.txt").write_text("beta", encoding="utf-8")
        self.state = self.base / "state"
        self.state.mkdir()
        self.input = self.state / ".shell-input-1"
        self.input.mkdir()

    # ---- Stable capability identity of a real path ----

    def sid_for(self, path):
        digest = hashlib.sha256(str(Path(path).resolve()).lower().encode("utf-8")).digest()
        parts = [int.from_bytes(digest[index:index + 4], "little") for index in (0, 4, 8, 12)]
        return "S-1-5-21-" + "-".join(str(part) for part in parts)

    def acl(self, path):
        icacls = Path(os.environ["SystemRoot"], "System32/icacls.exe")
        return subprocess.check_output([icacls, str(path)], text=True)

    def reconcile(self, roots, private=None):
        request = {"op": "reconcile", "stateRoot": str(self.state),
                   "roots": roots, "privatePaths": private or []}
        code, out, err = _run("reconcile", request)
        self.assertEqual(0, code, err.decode("utf-8", "replace"))
        return json.loads(out) if out.strip() else {}

    def execute(self, command, cwd=None, writable=None, environment=None,
                timeout_ms=20000, cancel_marker=None):
        writable = writable if writable is not None else [str(self.workspace), str(self.work)]
        request = {"op": "execute", "cwd": str(cwd or self.workspace),
                   "argv": ["/bin/sh", "-c", command], "environment": environment or {},
                   "timeoutMs": timeout_ms, "outputLimitBytes": 1048576,
                   "writable": writable, "stateRoot": str(self.state),
                   "bin": str(self.state / "bin"), "scratch": str(self.work / ".tmp")}
        return _run("execute", request, cancel_marker=cancel_marker)

    def shell(self, command, **options):
        code, out, err = self.execute(command, **options)
        self.assertEqual(0, code, err.decode("utf-8", "replace"))
        return (out + err).decode("utf-8", "replace")

    # ---- restricted-token grant and command cases through the helper ----

    def test_reconcile_registers_and_revokes_without_a_command(self):
        sid = self.sid_for(self.workspace)
        self.reconcile([{"path": str(self.workspace), "writable": True},
                        {"path": str(self.work), "writable": True}])
        self.assertIn(sid, self.acl(self.workspace))
        self.shell('printf one > "' + str(self.workspace / "one.txt").replace("\\", "/") + '"')
        self.reconcile([])
        self.assertNotIn(sid, self.acl(self.workspace))
        self.assertEqual("one", (self.workspace / "one.txt").read_text(encoding="utf-8"))
        self.assertEqual([], json.loads((self.state / "grants.json").read_text(encoding="utf-8"))["roots"])

    def test_ticket_draft_registration_and_revocation(self):
        draft = self.work / "ticket-a"
        other = self.work / "ticket-b"
        draft.mkdir()
        other.mkdir()
        sid = self.sid_for(draft)

        def register(path):
            return _run("register-draft", {"op": "register-draft", "stateRoot": str(self.state),
                                           "cwd": str(path)})

        traces = [[], []]
        def observe(index, event, state, expected):
            traces[index].append({"event": event, "state": state})
            self.assertEqual(expected, state, "windows-workspace-sandbox.md " + event)

        self.reconcile([{"path": str(self.work), "writable": True}])
        code, _, err = register(draft)
        observe(0, "WD02", "Refused" if code == 125 and sid not in self.acl(draft)
                and json.loads(err)["code"] == "draft_not_authorized" else "Created", "Refused")
        roots = [{"path": str(self.work), "writable": True, "draftParent": True}]
        self.reconcile(roots)
        code, _, _ = register(draft)
        observe(1, "WD01", "Ready" if code == 0 and sid in self.acl(draft) else "Created", "Ready")
        self.assertEqual(0, register(other)[0])
        self.reconcile(roots)
        self.assertIn(sid, self.acl(draft))
        self.assertEqual(0, register(draft)[0])
        # The shell receives only this ticket's SID, never the parent's.
        self.work = draft
        def write(relative):
            return self.execute("printf ok > " + relative, cwd=draft, writable=[str(draft)])[0]

        observe(1, "WD03", "Ready" if write("own") == 0 and (draft / "own").read_bytes() == b"ok"
                else "Refused", "Ready")
        observe(1, "WD04", "Ready" if write("../ticket-b/foreign") == 1
                and not (other / "foreign").exists() else "Leaked", "Ready")
        self.reconcile([])
        other.rmdir()
        other.mkdir()
        self.assertEqual(125, register(other)[0], "windows-workspace-sandbox.md WD05")
        self.assertNotIn(self.sid_for(other), self.acl(other))
        observe(1, "WD05", "Revoked" if sid not in self.acl(draft) and write("late") == 1
                and not (draft / "late").exists() else "Ready", "Revoked")
        if args.trace:
            args.trace.write_text(json.dumps(traces), encoding="utf-8")

    def test_readonly_workspace_reads_but_does_not_write(self):
        self.reconcile([{"path": str(self.workspace), "writable": False},
                        {"path": str(self.work), "writable": True}])
        output = self.shell('cat "' + str(self.workspace / "alpha.txt").replace("\\", "/") + '"; '
                            'printf blocked > "' + str(self.workspace / "blocked.txt").replace("\\", "/") + '" 2>/dev/null && echo WROTE || echo DENIED; '
                            'printf work > "' + str(self.work / "ok.txt").replace("\\", "/") + '"')
        self.assertIn("alpha", output)
        self.assertIn("DENIED", output)
        self.assertFalse((self.workspace / "blocked.txt").exists())
        self.assertEqual("work", (self.work / "ok.txt").read_text(encoding="utf-8"))

    def test_outside_read_is_allowed_and_outside_write_is_denied(self):
        self.reconcile([{"path": str(self.workspace), "writable": True},
                        {"path": str(self.work), "writable": True}])
        outside = self.base / "outside"
        outside.mkdir()
        (outside / "secret.txt").write_text("outside-secret", encoding="utf-8")
        output = self.shell('cat "' + str(outside / "secret.txt").replace("\\", "/") + '"; '
                            'printf x > "' + str(outside / "blocked.txt").replace("\\", "/") + '" 2>/dev/null && echo WROTE || echo DENIED')
        self.assertIn("outside-secret", output)
        self.assertIn("DENIED", output)
        self.assertFalse((outside / "blocked.txt").exists())

    def test_missing_workspace_is_refused_with_its_path(self):
        missing = self.base / "gone"
        code, out, err = self.execute("printf ran", cwd=missing, writable=[str(missing)])
        self.assertEqual(125, code, err.decode("utf-8", "replace"))
        receipt = json.loads(err.decode("utf-8", "replace").strip().splitlines()[-1])
        self.assertEqual("prepare", receipt["stage"])
        self.assertEqual("folder_missing", receipt["code"])
        self.assertIn(str(missing), receipt.get("path", ""))

    def test_multicommand_runs_each_child_to_completion(self):
        self.reconcile([{"path": str(self.workspace), "writable": True},
                        {"path": str(self.work), "writable": True}])
        output = self.shell("printf first; echo; printf second; echo; echo completed")
        self.assertIn("first", output)
        self.assertIn("second", output)
        self.assertIn("completed", output)

    def test_cancelled_command_tree_exits(self):
        self.reconcile([{"path": str(self.workspace), "writable": True},
                        {"path": str(self.work), "writable": True}])
        marker = self.workspace / "started"
        code, out, err = self.execute(
            'printf started > "' + str(marker).replace("\\", "/") + '"; while :; do :; done',
            timeout_ms=60000, cancel_marker=str(marker))
        self.assertNotEqual(0, code)
        self.assertTrue(marker.exists())


if __name__ == "__main__":
    unittest.main(argv=[sys.argv[0], *remaining])
