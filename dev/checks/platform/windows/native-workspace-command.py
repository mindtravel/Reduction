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
import shutil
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

    def integrity_label(self, path):
        for line in self.acl(path).splitlines():
            if "Mandatory Label" in line:
                return line.strip()
        return ""

    def reconcile(self, roots, private=None):
        request = {"op": "reconcile", "stateRoot": str(self.state),
                   "roots": roots, "privatePaths": private or []}
        code, out, err = _run("reconcile", request)
        self.assertEqual(0, code, err.decode("utf-8", "replace"))
        return json.loads(out) if out.strip() else {}

    def execute(self, command, cwd=None, writable=None, environment=None,
                timeout_ms=20000, cancel_marker=None, scratch=None):
        writable = writable if writable is not None else [str(self.workspace), str(self.work)]
        request = {"op": "execute", "cwd": str(cwd or self.workspace),
                   "argv": ["/bin/sh", "-c", command], "environment": environment or {},
                   "outputLimitBytes": 1048576,
                   "writable": writable, "stateRoot": str(self.state),
                   "bin": str(self.state / "bin"), "scratch": str(scratch or (self.work / ".tmp"))}
        if timeout_ms is not None:
            request["timeoutMs"] = timeout_ms
        return _run("execute", request, cancel_marker=cancel_marker)

    def shell(self, command, **options):
        code, out, err = self.execute(command, **options)
        self.assertEqual(0, code, err.decode("utf-8", "replace"))
        return (out + err).decode("utf-8", "replace")

    # ---- restricted-token grant and command cases through the helper ----

    def protected_child(self):
        # Simulate a protected system file inside a read-only drive, entirely in the fixture.
        child = self.readonly / "protected.txt"
        child.write_bytes(b"original")
        # Generic read also asks for READ_CONTROL. Keep the original handle for verification.
        original = child.open("rb")
        self.addCleanup(original.close)
        acl = Path(os.environ["SystemRoot"], "System32/icacls.exe")
        subprocess.run([acl, str(child), "/deny", "*S-1-3-4:(RC)"], check=True,
                       stdout=subprocess.DEVNULL)
        self.assertNotEqual(0, subprocess.run([acl, str(child)], capture_output=True).returncode)
        return original

    def test_readonly_root_with_unreadable_child_does_not_block_registration(self):
        original = self.protected_child()
        roots = [{"path": str(self.readonly), "access": "read"},
                 {"path": str(self.workspace), "access": "write"},
                 {"path": str(self.work), "access": "write"}]
        self.reconcile(roots)
        manifest = json.loads((self.state / "grants.json").read_text(encoding="utf-8"))
        self.assertIn(str(self.workspace), manifest["verified"], "windows-workspace-sandbox.md WW01")
        self.shell("printf saved > proof.txt")
        self.reconcile(roots[2:])
        code, _, _ = self.execute("printf changed > proof.txt")
        self.assertNotEqual(0, code, "windows-workspace-sandbox.md WW09")
        self.assertEqual(b"saved", (self.workspace / "proof.txt").read_bytes())
        self.assertEqual(b"original", original.read())

    def test_readonly_drive_with_project_and_ticket_survives_restart_and_revocation(self):
        original = self.protected_child()
        project = self.readonly / "项目 A"
        project.mkdir()
        draft = self.work / "ticket-1"
        draft.mkdir()
        roots = [{"path": str(self.readonly), "access": "read"},
                 {"path": str(project), "access": "write"},
                 {"path": str(self.work), "access": "write", "protectGit": True}]
        self.reconcile(roots)
        self.reconcile(roots)  # Fresh helper reopens the persisted grants.
        self.work = draft
        access = dict(cwd=project, writable=[str(project), str(draft)])
        self.shell('printf saved > result && printf draft > "' + draft.as_posix() + '/note"', **access)
        self.assertEqual(b"draft", (draft / "note").read_bytes())
        self.assertNotEqual(0, self.execute("printf leaked > ../outside", **access)[0])
        self.assertFalse((self.readonly / "outside").exists())
        self.reconcile([roots[0]])
        self.assertNotEqual(0, self.execute("printf changed > result", **access)[0])
        self.assertEqual(b"saved", (project / "result").read_bytes())
        self.assertEqual(b"original", original.read())

    def test_readonly_child_becomes_writable_only_after_explicit_change(self):
        child = self.workspace / "reference"
        child.mkdir()
        note = child / "note"
        note.write_bytes(b"baseline")
        roots = [{"path": str(self.workspace), "access": "write"},
                 {"path": str(self.work), "access": "write"},
                 {"path": str(child), "access": "read"}]
        self.reconcile(roots)
        self.shell("printf ok > own")
        self.assertNotEqual(0, self.execute("printf leaked > reference/note")[0])
        self.assertEqual(b"baseline", note.read_bytes())
        child_label = self.integrity_label(child)
        self.assertIn("Medium Mandatory Level", child_label, "WD06")
        self.assertNotIn("(I)", child_label, "WD06 explicit Medium label")
        self.reconcile(roots[:2])
        self.assertIn("Low Mandatory Level", self.integrity_label(child), "WD07 inherited Low label")
        self.assertIn("(I)", self.integrity_label(child), "WD07 restores inheritance")
        self.shell("printf changed > reference/note")
        self.assertEqual(b"changed", note.read_bytes())
        self.reconcile(roots)
        self.assertNotEqual(0, self.execute("printf leaked > reference/note")[0])
        self.assertEqual(b"changed", note.read_bytes())

    def test_repeat_reconcile_keeps_existing_grant_without_acl_rewrite(self):
        # Watch only security changes. The registration probe may create/delete its own file.
        kernel = ctypes.WinDLL("kernel32", use_last_error=True)
        watch = kernel.FindFirstChangeNotificationW
        watch.argtypes = (ctypes.c_wchar_p, ctypes.c_int, ctypes.c_uint)
        watch.restype = ctypes.c_void_p
        handle = watch(str(self.base), False, 0x100)  # FILE_NOTIFY_CHANGE_SECURITY
        if handle == ctypes.c_void_p(-1).value:
            raise ctypes.WinError(ctypes.get_last_error())
        notification = ctypes.c_void_p(handle)
        self.addCleanup(kernel.FindCloseChangeNotification, notification)
        roots = [{"path": str(self.workspace), "access": "write"}]
        self.reconcile(roots)
        self.assertEqual(0, kernel.WaitForSingleObject(notification, 2000), "WW01 no ACL change")
        # The first registration writes both the ACL and the Low label; drain its notifications.
        while True:
            self.assertTrue(kernel.FindNextChangeNotification(notification))
            if kernel.WaitForSingleObject(notification, 100) == 258:
                break
        self.reconcile(roots)
        self.assertEqual(258, kernel.WaitForSingleObject(notification, 200),
                         "windows-workspace-sandbox.md WW06: repeated grant rewrote the ACL")
        self.assertIn(self.sid_for(self.workspace), self.acl(self.workspace))
        self.assertIn("Low Mandatory Level", self.acl(self.workspace))

    def test_in_progress_root_rewalks_whole_tree(self):
        deep = self.workspace / "deep"
        deep.mkdir()
        moved = deep / "deep.txt"
        moved.write_text("old", encoding="utf-8")
        roots = [{"path": str(self.workspace), "access": "write"}]
        self.reconcile(roots)
        outside = self.base / "outside-moved.txt"
        outside.write_text("outside", encoding="utf-8")
        moved.unlink()
        os.replace(outside, moved)
        self.assertNotIn("Low Mandatory Level", self.integrity_label(moved))
        manifest_path = self.state / "grants.json"
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        manifest["pending"] = [str(self.workspace)]
        manifest_path.write_text(json.dumps(manifest), encoding="utf-8")
        code, _, err = self.execute("printf x > deep/deep.txt")
        self.assertNotEqual(0, code)
        self.assertIn("sandbox_write_denied", err.decode("utf-8", "replace"))
        self.reconcile(roots)
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        self.assertEqual([], manifest.get("pending", []))
        self.assertIn("Low Mandatory Level", self.integrity_label(moved))
        self.assertIn(self.sid_for(self.workspace), self.acl(moved))
        self.shell("printf ok > deep/deep.txt")
        self.assertEqual("ok", moved.read_text(encoding="utf-8"))

    def test_reconcile_registers_and_revokes_without_a_command(self):
        sid = self.sid_for(self.workspace)
        self.reconcile([{"path": str(self.workspace), "access": "write"},
                        {"path": str(self.work), "access": "write"}])
        self.assertIn(sid, self.acl(self.workspace))
        self.assertIn("Low Mandatory Level", self.acl(self.workspace))
        self.shell('printf one > "' + str(self.workspace / "one.txt").replace("\\", "/") + '"')
        self.reconcile([])
        self.assertNotIn(sid, self.acl(self.workspace))
        self.assertNotIn("Low Mandatory Level", self.acl(self.workspace))
        self.assertEqual("one", (self.workspace / "one.txt").read_text(encoding="utf-8"))
        self.assertEqual([], json.loads((self.state / "grants.json").read_text(encoding="utf-8"))["roots"])

    def test_ticket_draft_uses_parent_reconcile_and_revokes_with_it(self):
        draft = self.work / "ticket-a"
        other = self.work / "ticket-b"
        draft.mkdir()
        other.mkdir()
        roots = [{"path": str(self.work), "access": "write"}]
        self.reconcile(roots)
        def write(path, relative):
            return self.execute("printf ok > " + relative, cwd=path, writable=[str(path)],
                                scratch=path / ".tmp")[0]
        self.assertEqual(0, write(draft, "own"))
        self.assertEqual(b"ok", (draft / "own").read_bytes())
        self.reconcile([])
        self.assertNotEqual(0, write(draft, "late"))
        self.assertFalse((draft / "late").exists())
        # Recreating the same directory does not bring the old grant back.
        shutil.rmtree(draft)
        draft.mkdir()
        self.assertNotEqual(0, write(draft, "again"))
        self.assertFalse((draft / "again").exists())

    def test_readonly_workspace_reads_but_does_not_write(self):
        self.reconcile([{"path": str(self.workspace), "access": "read"},
                        {"path": str(self.work), "access": "write"}])
        output = self.shell('cat "' + str(self.workspace / "alpha.txt").replace("\\", "/") + '"; '
                            'printf blocked > "' + str(self.workspace / "blocked.txt").replace("\\", "/") + '" 2>/dev/null && echo WROTE || echo DENIED; '
                            'printf work > "' + str(self.work / "ok.txt").replace("\\", "/") + '"')
        self.assertIn("alpha", output)
        self.assertIn("DENIED", output)
        self.assertFalse((self.workspace / "blocked.txt").exists())
        self.assertEqual("work", (self.work / "ok.txt").read_text(encoding="utf-8"))

    def test_host_path_and_packaged_document_conversion(self):
        self.reconcile([{"path": str(self.workspace), "access": "write"},
                        {"path": str(self.work), "access": "write"}])
        tools = self.base / "host tools"
        tools.mkdir()
        shutil.copyfile(Path(os.environ["SystemRoot"], "System32/whoami.exe"), tools / "host-probe.exe")
        from unittest.mock import patch
        with patch.dict(os.environ, {"PATH": str(tools), "HOST_PRIVATE_VALUE": "must-stay-out"}):
            expected = subprocess.check_output([tools / "host-probe.exe"]).strip()
            code, out, err = self.execute('test -z "$HOST_PRIVATE_VALUE" && host-probe.exe')
            self.assertEqual(0, code, "windows-workspace-sandbox.md WP01 " + repr(err))
            self.assertEqual(expected, out.strip())
            self.shell("printf '# Report' | pandoc -f markdown -t html -o result.html")
            self.assertIn(">Report</h1>", (self.workspace / "result.html").read_text(), "WP02")
            self.assertNotEqual(0, self.execute('printf x > "' + (tools / "fail").as_posix() + '"')[0])
            self.assertFalse((tools / "fail").exists(), "WP03")

    def test_outside_read_is_allowed_and_outside_write_is_denied(self):
        self.reconcile([{"path": str(self.workspace), "access": "write"},
                        {"path": str(self.work), "access": "write"}])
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
        self.reconcile([{"path": str(self.workspace), "access": "write"},
                        {"path": str(self.work), "access": "write"}])
        output = self.shell("printf first; echo; printf second; echo; echo completed")
        self.assertIn("first", output)
        self.assertIn("second", output)
        self.assertIn("completed", output)

    def test_command_without_timeout_ms_has_no_limit(self):
        self.reconcile([{"path": str(self.workspace), "access": "write"},
                        {"path": str(self.work), "access": "write"}])
        output = self.shell("printf unlimited", timeout_ms=None)
        self.assertIn("unlimited", output)
        code, _, err = self.execute("printf invalid", timeout_ms=0)
        self.assertEqual(125, code, err.decode("utf-8", "replace"))
        self.assertEqual("invalid_request", json.loads(err.decode("utf-8", "replace").strip())["code"])

    def test_cancelled_command_tree_exits(self):
        self.reconcile([{"path": str(self.workspace), "access": "write"},
                        {"path": str(self.work), "access": "write"}])
        marker = self.workspace / "started"
        code, out, err = self.execute(
            'printf started > "' + str(marker).replace("\\", "/") + '"; while :; do :; done',
            timeout_ms=60000, cancel_marker=str(marker))
        self.assertNotEqual(0, code)
        self.assertTrue(marker.exists())


if __name__ == "__main__":
    unittest.main(argv=[sys.argv[0], *remaining])
