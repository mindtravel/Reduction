"""Exercise the packaged Windows workspace helper using isolated, disposable files.

The command path is now ``ReductionWorkspace.exe``: authorization, ACL accounting and
the command itself run there, and its stdout/stderr are the command's pipes. The one
retained Python helper is the Git verifier, which reads only repository metadata in the
trusted process and runs Git in the AppContainer on a sparse staged copy.

Shell signal cases moved to ``HostCommandContract.java``. This file keeps the ACL,
Git and policy cases the helper owns.
"""
import argparse
import base64
import ctypes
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
parser.add_argument("--git", type=Path, required=True)
parser.add_argument("--trace", type=Path)
args, remaining = parser.parse_known_args()
HELPER = args.shell.resolve() / "ReductionWorkspace.exe"
VERIFIER = args.shell.resolve() / "workspace_command.py"
os.environ["REDUCTION_GIT"] = str(args.git.resolve())

_PROFILE_PREFIX = "reduction.workspace."
_PROFILES_BEFORE = None


def appcontainer_profiles():
    """The AppContainer profile names this user currently owns, lower-cased by Windows."""
    try:
        import winreg
    except ImportError:
        return set()
    storage = r"Software\Classes\Local Settings\Software\Microsoft\Windows\CurrentVersion\AppContainer\Storage"
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, storage) as key:
            names = set()
            index = 0
            while True:
                try:
                    names.add(winreg.EnumKey(key, index))
                except OSError:
                    break
                index += 1
    except OSError:
        return set()
    return {name for name in names if name.lower().startswith(_PROFILE_PREFIX)}


def setUpModule():
    global _PROFILES_BEFORE
    _PROFILES_BEFORE = appcontainer_profiles()


def tearDownModule():
    created = appcontainer_profiles() - _PROFILES_BEFORE
    for name in created:
        guid = name.rsplit(".", 1)[-1]
        try:
            identity = uuid.UUID(hex=guid)
        except ValueError:
            continue
        subprocess.run([str(HELPER), "--delete", str(identity)], stdin=subprocess.DEVNULL,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=30)
    remaining = appcontainer_profiles()
    if remaining != _PROFILES_BEFORE:
        raise AssertionError("AppContainer profiles leaked: before=%d after=%d"
                             % (len(_PROFILES_BEFORE), len(remaining)))


if args.trace:
    # Count real broker content opens and directory enumerations for the Git verifier.
    sys.path.insert(0, str(VERIFIER.parent))
    import workspace_command
    import workspace_stage
    data = json.loads(sys.stdin.buffer.readline())
    roots = [Path(m["path"]) for m in data["mounts"]]
    opened, enumerated = [], []
    checked_file = workspace_stage.checked_file

    def watched(path):
        return isinstance(path, (str, os.PathLike)) and any(Path(path).is_relative_to(root) for root in roots)

    def observed_file(path):
        if watched(path):
            opened.append(str(path))
        return checked_file(path)

    workspace_stage.checked_file = observed_file

    def audit(event, values):
        if event in ("os.listdir", "os.scandir") and watched(values[0]):
            enumerated.append(str(values[0]))
        if event == "open" and watched(values[0]):
            opened.append(str(values[0]))

    sys.addaudithook(audit)
    try:
        print(json.dumps(workspace_command.run_verification(data)))
    finally:
        args.trace.write_text(json.dumps(dict(opens=opened, enumerations=enumerated)), encoding="utf-8")
    sys.exit(0)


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

    # ---- Git verification through the retained Python module ----

    def command(self, argv, env=None, cwd=None, cancel=False, timeout=8000, entry=VERIFIER, mounts=None,
                excluded=None, staging=None, trace=None, process_env=None):
        request = dict(argv=argv, cwd=str(cwd or self.work), environment=env or {},
                       mounts=mounts or [dict(path=str(self.work), writable=True),
                               dict(path=str(self.readonly), writable=False)],
                       excluded=[str(self.private)] if excluded is None else excluded,
                       timeoutMs=timeout)
        if staging is not None:
            request["stagingRoot"] = str(staging)
        launcher = [__file__, "--shell", str(args.shell), "--git", str(args.git), "--trace", str(trace)] if trace else [str(entry)]
        child_env = None if process_env is None else {**os.environ, **process_env}
        child = subprocess.Popen([sys.executable, "-I", "-B", *launcher], stdin=subprocess.PIPE,
                                 stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=child_env)
        try:
            child.stdin.write(json.dumps(request).encode() + b"\n")
            child.stdin.flush()
            if cancel:
                deadline = time.monotonic() + 12
                filter_child = f"ParentProcessId={child.pid} AND Name='ReductionWorkspace.exe'"
                query = f'Get-CimInstance Win32_Process -Filter "{filter_child}" | Select-Object -ExpandProperty CommandLine'
                powershell = Path(os.environ["SystemRoot"], "System32/WindowsPowerShell/v1.0/powershell.exe")
                while time.monotonic() < deadline:
                    row = subprocess.check_output([powershell, "-NoProfile", "-NonInteractive", "-Command", query])
                    if b"run-spec" in row:
                        break
                    time.sleep(0.05)
                else:
                    child.kill()
                    child.wait()
                    self.fail("The native verifier never reached its AppContainer job")
                child.stdin.close()
            child.wait(timeout=20)
            out, err = child.stdout.read(), child.stderr.read()
            if child.returncode:
                raise RuntimeError(err.decode("utf-8", "replace"))
            receipt = json.loads(out)
            self.assertTrue(receipt["treeExited"])
            self.assertTrue(receipt["pids"])
            return receipt
        finally:
            if child.poll() is None:
                child.kill()
                child.wait()
            child.stdin.close()
            child.stdout.close()
            child.stderr.close()

    def identity(self, path):
        return subprocess.check_output([str(HELPER), "--identity", str(path)], text=True).strip()

    def sid_for(self, path):
        return subprocess.check_output([str(HELPER), "--sid", str(path)], text=True).strip()

    def acl(self, path):
        icacls = Path(os.environ["SystemRoot"], "System32/icacls.exe")
        return subprocess.check_output([icacls, str(path)], text=True)

    # ---- the helper's authorize/execute/reconcile operations ----

    def mounts(self, workspace=None, writable=True, extra=None):
        rows = [dict(path="/workspace", source=str(workspace or self.workspace), writable=writable),
                dict(path="/work", source=str(self.work), writable=True),
                dict(path="/input", source=str(self.input), writable=False)]
        return rows + list(extra or [])

    def authorize(self, mounts=None, excluded=None, identity=None):
        request = dict(op="authorize", identity=str(identity or self.workspace),
                       mounts=mounts if mounts is not None else self.mounts(),
                       excluded=[str(self.private)] if excluded is None else excluded,
                       stateRoot=str(self.state))
        return _run("authorize", request)

    def execute(self, command, workspace=None, writable=True, extra=None, excluded=None,
                environment=None, timeout_ms=20000, cancel_marker=None):
        self.authorize(self.mounts(workspace, writable, extra), excluded)
        request = dict(op="execute", identity=str(workspace or self.workspace),
                       mounts=self.mounts(workspace, writable, extra),
                       excluded=[str(self.private)] if excluded is None else excluded,
                       cwd="/workspace", argv=["/bin/sh", "-c", command],
                       environment=environment or {}, timeoutMs=timeout_ms,
                       outputLimitBytes=1048576, stateRoot=str(self.state))
        return _run("execute", request, cancel_marker=cancel_marker)

    def shell(self, command, workspace=None, writable=True, extra=None, environment=None):
        code, out, err = self.execute(command, workspace, writable, extra, environment=environment)
        self.assertEqual(0, code, err.decode("utf-8", "replace"))
        return (out + err).decode("utf-8", "replace")

    def assert_refused(self, mounts):
        code, out, err = self.authorize(mounts)
        self.assertEqual(125, code, err.decode("utf-8", "replace"))
        line = err.decode("utf-8", "replace").strip().splitlines()[-1]
        receipt = json.loads(line)
        self.assertEqual("prepare", receipt["stage"])
        return receipt

    def reconcile(self, roots, private=None):
        request = {"op": "reconcile", "stateRoot": str(self.state), "roots": roots,
                   "privatePaths": private or []}
        code, out, err = _run("reconcile", request)
        self.assertEqual(0, code, err.decode("utf-8", "replace"))
        return json.loads(out) if out.strip() else {}

    # ---- Git cases ----

    def test_git_verifies_only_the_ticket_repository(self):
        ticket = self.work / "ticket"
        ticket.mkdir()
        argv = ["reduction-verify-git", str(self.work), "write"]
        empty = self.command(argv, cwd=ticket)
        self.assertEqual(empty["exitCode"], 1)
        self.assertFalse((self.work / ".git").exists())
        self.assertTrue((ticket / ".git/HEAD").is_file())
        with (ticket / ".git/config").open("a") as stream:
            stream.write("\n[credential]\n helper = example\n")
        credential = self.command(argv, cwd=ticket)
        self.assertEqual(credential["exitCode"], 0)
        self.assertEqual(base64.b64decode(credential["stdout"]), b"local\0credential.helper\nexample\0")

    def test_git_verification_can_run_without_a_shell_binary(self):
        git_only = self.base / "git-only"
        git_only.mkdir()
        for name in ("workspace_command.py", "workspace_stage.py", "workspace_paths.py", "ReductionWorkspace.exe"):
            (git_only / name).write_bytes((VERIFIER.parent / name).read_bytes())
        verified = self.command(["reduction-verify-git", str(self.work), "write"],
                                entry=git_only / "workspace_command.py")
        self.assertEqual(verified["exitCode"], 1)
        self.assertTrue((self.work / ".git/HEAD").exists())

    def test_bundled_git_is_the_runtime_without_path_or_override(self):
        git_root = (VERIFIER.parent / "git").resolve()
        manifest = json.loads((git_root / "manifest.json").read_text(encoding="utf-8"))
        bundled = (git_root / manifest["entry"]).resolve()
        self.assertTrue(bundled.is_file(), "the package must ship Git under shell/git")
        probe = subprocess.run(
            [sys.executable, "-I", "-B", "-c",
             "import importlib.util,sys;"
             "spec=importlib.util.spec_from_file_location('workspace_command', sys.argv[1]);"
             "module=importlib.util.module_from_spec(spec);"
             "spec.loader.exec_module(module);"
             "print(module.git_runtime())",
             str(VERIFIER)],
            capture_output=True, text=True, env={**os.environ, "REDUCTION_GIT": "", "PATH": ""})
        self.assertEqual(probe.returncode, 0, probe.stderr)
        resolved = Path(probe.stdout.strip()).resolve()
        self.assertTrue(resolved.is_relative_to(git_root), (resolved, git_root))
        ticket = self.work / "bundled-ticket"
        ticket.mkdir()
        record = self.command(["reduction-verify-git", str(self.work), "write"], cwd=ticket,
                              process_env={"REDUCTION_GIT": "", "PATH": ""})
        self.assertEqual(record["exitCode"], 1, record)
        self.assertFalse((self.work / ".git").exists())
        self.assertTrue((ticket / ".git/HEAD").is_file())

    def test_git_verification_never_reads_or_enumerates_large_project_contents(self):
        size = 17 << 30
        large = self.readonly / "unopened.bin"
        kernel = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel.SetFilePointerEx.argtypes = [ctypes.c_void_p, ctypes.c_int64, ctypes.c_void_p, ctypes.c_uint]
        kernel.SetEndOfFile.argtypes = [ctypes.c_void_p]
        kernel.GetCompressedFileSizeW.argtypes = [ctypes.c_wchar_p, ctypes.POINTER(ctypes.c_uint)]
        kernel.GetCompressedFileSizeW.restype = ctypes.c_uint
        import msvcrt
        with large.open("wb") as file:
            native = ctypes.c_void_p(msvcrt.get_osfhandle(file.fileno()))
            returned = ctypes.c_uint()
            self.assertTrue(kernel.DeviceIoControl(native, 0x900c4, None, 0, None, 0,
                                                    ctypes.byref(returned), None),
                            "The fixture requires an NTFS sparse file")
            for logical_size in (1 << 20, size):
                self.assertTrue(kernel.SetFilePointerEx(native, logical_size, None, 0))
                self.assertTrue(kernel.SetEndOfFile(native))
                high = ctypes.c_uint()
                low = kernel.GetCompressedFileSizeW(str(large), ctypes.byref(high))
                self.assertLess((high.value << 32) | low, 1 << 20)
        self.assertEqual(large.stat().st_size, size)
        self.assertTrue(large.stat().st_file_attributes & 0x200)

        ticket = self.work / "ticket"
        ticket.mkdir()
        kernel.CreateFileW.argtypes = [ctypes.c_wchar_p, ctypes.c_uint, ctypes.c_uint, ctypes.c_void_p,
                                       ctypes.c_uint, ctypes.c_uint, ctypes.c_void_p]
        kernel.CreateFileW.restype = ctypes.c_void_p
        kernel.CloseHandle.argtypes = [ctypes.c_void_p]
        handle = kernel.CreateFileW(str(large), 0x80000000, 0, None, 3, 0, None)
        self.assertNotEqual(handle, ctypes.c_void_p(-1).value)
        self.addCleanup(kernel.CloseHandle, handle)

        for mode in ("read", "write", "reuse"):
            writable = mode != "read"
            mounts = [dict(path=str(self.work), writable=True), dict(path=str(self.readonly), writable=writable)]
            report = self.base / (mode + ".json")
            prior = (ticket / ".git/HEAD").stat().st_ino if mode != "read" else None
            rec = self.command(["reduction-verify-git", str(self.readonly), "write" if writable else "read"],
                               cwd=ticket, mounts=mounts, trace=report)
            self.assertEqual(rec["exitCode"], 1, rec)
            self.assertTrue((ticket / ".git/HEAD").is_file())
            if prior is not None:
                self.assertEqual((ticket / ".git/HEAD").stat().st_ino, prior)
            self.assertFalse((self.readonly / ".git").exists())
            observed = json.loads(report.read_text(encoding="utf-8"))
            self.assertEqual(observed["enumerations"], [])
            content = [p for p in observed["opens"] if ".git" not in Path(p).parts]
            self.assertEqual(content, [], observed)
            if mode == "read":
                self.assertFalse(any(Path(p).is_relative_to(self.readonly) for p in observed["opens"]))
            print(f"{mode}: {size} logical bytes, {len(content)} body opens, 0 enumerations")

    def test_included_ticket_credentials_are_verified(self):
        argv = ["reduction-verify-git", str(self.work), "write"]
        self.assertEqual(self.command(argv)["exitCode"], 1)
        with (self.work / ".git/config").open("a") as config:
            config.write("\n[include]\n path = credential.cfg\n")
        (self.work / ".git/credential.cfg").write_text("[http]\n extraHeader = synthetic\n")
        rec = self.command(argv)
        self.assertEqual(rec["exitCode"], 0, rec)
        self.assertIn(b"local\0http.extraheader\nsynthetic\0", base64.b64decode(rec["stdout"]))

    def test_linked_ticket_reads_worktree_scoped_credentials(self):
        git = str(args.git.resolve())
        env = {**os.environ, "GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_GLOBAL": "NUL"}

        def run(*arguments):
            subprocess.run([git, *arguments], check=True, capture_output=True, env=env)

        run("init", "--quiet", "--template=", str(self.readonly))
        run("-C", str(self.readonly), "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
            "commit", "--quiet", "--no-gpg-sign", "--allow-empty", "-m", "fixture")
        ticket = self.work / "linked-ticket"
        run("-C", str(self.readonly), "worktree", "add", "--quiet", "--detach", str(ticket), "HEAD")
        run("-C", str(self.readonly), "config", "extensions.worktreeConfig", "true")
        run("-C", str(ticket), "config", "--worktree", "credential.helper", "synthetic")
        pointer = (ticket / ".git").read_bytes()
        rec = self.command(["reduction-verify-git", str(self.readonly), "read"], cwd=ticket)
        self.assertEqual(rec["exitCode"], 0, rec)
        self.assertIn(b"worktree\0credential.helper\nsynthetic\0", base64.b64decode(rec["stdout"]))
        self.assertEqual((ticket / ".git").read_bytes(), pointer)

    def test_excluded_config_and_readonly_initialization_are_denied(self):
        argv = ["reduction-verify-git", str(self.work), "write"]
        self.assertEqual(self.command(argv)["exitCode"], 1)
        with (self.work / ".git/config").open("a") as config:
            config.write("\n[include]\n path = ../private/only.txt\n")
        with self.assertRaisesRegex(RuntimeError, "excluded"):
            self.command(argv)
        with self.assertRaisesRegex(RuntimeError, "current grant"):
            self.command(["reduction-verify-git", str(self.readonly), "write"])
        self.assertFalse((self.readonly / ".git").exists())

    def test_metadata_change_or_revocation_invalidates_snapshot(self):
        import importlib.util
        spec = importlib.util.spec_from_file_location("workspace_stage", VERIFIER.with_name("workspace_stage.py"))
        stage = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(stage)
        metadata = self.work / ".git"
        metadata.mkdir()
        config = metadata / "config"
        config.write_bytes(b"[core]\n bare = false\n")
        active = True

        def check():
            if not active:
                raise InterruptedError("Grant withdrawn")

        snapshot = stage.GitMetadataMount(self.work, self.base / "metadata-stage", True, set(), check)
        snapshot.capture(config)
        config.write_bytes(b"[credential]\n helper = synthetic\n")
        with self.assertRaisesRegex(ValueError, "Concurrent Git metadata change"):
            snapshot.verify()
        active = False
        with self.assertRaisesRegex(InterruptedError, "Grant withdrawn"):
            snapshot.verify()

    # ---- ACL and policy cases through the helper ----

    def test_shell_stable_identity_reuses_the_same_acl(self):
        sid = self.sid_for(self.workspace)
        self.shell("printf one > /workspace/one.txt")
        first = self.acl(self.workspace)
        self.shell("printf two > /workspace/two.txt")
        second = self.acl(self.workspace)
        self.assertIn(sid, first)
        self.assertEqual(first, second)

    def test_settings_change_revokes_without_a_command(self):
        self.shell("printf one > /workspace/one.txt")
        sid = self.sid_for(self.workspace)
        self.assertIn(sid, self.acl(self.workspace))
        self.reconcile([])
        self.assertNotIn(sid, self.acl(self.workspace))
        self.assertNotIn("reduction.workspace." + self.identity(self.workspace),
                         appcontainer_profiles())
        self.assertEqual([], list(self.state.glob("grants-*.json")))
        self.assertEqual("one", (self.workspace / "one.txt").read_text(encoding="utf-8"))

    def test_settings_downgrade_applies_without_a_command(self):
        self.shell("printf first > /workspace/w.txt")
        sid = self.sid_for(self.workspace)
        self.reconcile([dict(path=str(self.workspace), writable=False)])
        line = next(line for line in self.acl(self.workspace).splitlines() if sid in line)
        self.assertIn("(RX)", line)
        self.assertNotIn("(M)", line)
        self.assertEqual("first", (self.workspace / "w.txt").read_text(encoding="utf-8"))

    def test_readonly_and_excluded_mounts(self):
        readonly = dict(path="/workspace-also/read", source=str(self.readonly), writable=False)
        code, out, err = self.execute(
            'test ! -e /work/private/only.txt && test -f "$READ_ONLY/only.txt" && printf completed > /workspace/result',
            extra=[readonly], environment={"READ_ONLY": str(self.readonly)})
        self.assertEqual(0, code, err.decode("utf-8", "replace"))
        self.assertEqual("completed", (self.workspace / "result").read_text(encoding="utf-8"))
        code, out, err = self.execute('printf blocked > "$READ_ONLY/only.txt"',
                                      environment={"READ_ONLY": str(self.readonly)})
        self.assertNotEqual(0, code)
        self.assertEqual("readable", (self.readonly / "only.txt").read_text(encoding="utf-8"))

    def test_shell_link_to_unapproved_folder_is_unreadable(self):
        outside = self.base / "outside"
        outside.mkdir()
        (outside / "secret.txt").write_text("secret", encoding="utf-8")
        cmd = Path(os.environ["SystemRoot"], "System32/cmd.exe")
        subprocess.run([cmd, "/c", "mklink", "/J", str(self.workspace / "link"), str(outside)],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        output = self.shell('cat link/secret.txt 2>/dev/null && echo READ || echo DENIED; '
                            'test -f alpha.txt && echo ALPHA')
        self.assertIn("DENIED", output)
        self.assertIn("ALPHA", output)
        self.assertEqual("secret", (outside / "secret.txt").read_text(encoding="utf-8"))

    def test_missing_workspace_is_refused_with_its_path(self):
        missing = self.base / "gone"
        receipt = self.assert_refused([dict(path="/workspace", source=str(missing), writable=True)])
        self.assertEqual("folder_missing", receipt["code"])
        self.assertIn(str(missing), receipt.get("path", ""))

    def test_multicommand_runs_each_child_to_completion(self):
        output = self.shell("printf first; echo; printf second; echo; echo completed")
        self.assertIn("first", output)
        self.assertIn("second", output)
        self.assertIn("completed", output)

    def test_cancelled_command_tree_exits(self):
        marker = self.workspace / "started"
        identity = str(self.workspace)
        request = dict(op="execute", identity=identity, mounts=self.mounts(), excluded=[str(self.private)],
                       cwd="/workspace", argv=["/bin/sh", "-c", "printf started > /workspace/started; while :; do :; done"],
                       environment={}, timeoutMs=60000, outputLimitBytes=1048576, stateRoot=str(self.state))
        self.authorize()
        code, out, err = _run("execute", request, cancel_marker=str(marker), timeout=30)
        self.assertNotEqual(0, code, err.decode("utf-8", "replace"))
        self.assertTrue(marker.exists())

    def test_native_job_denies_loopback_and_owns_no_live_process_after_exit(self):
        import http.server
        hits = []

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                hits.append(self.path)
                self.send_response(200)
                self.end_headers()
                self.wfile.write(b"reachable")

            def log_message(self, *_):
                pass

        server = http.server.HTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        applet = self.work / "busybox.exe"
        applet.write_bytes((HELPER.parent / "busybox.exe").read_bytes())
        url = f"http://127.0.0.1:{server.server_port}"
        args = ["wget", "-Y", "off", "-q", "-O", "-"]
        control = subprocess.run([str(applet), *args, url + "/control"], capture_output=True, timeout=8)
        self.assertEqual(control.stdout, b"reachable", control.stderr)
        identity = str(uuid.uuid4())
        sid = subprocess.check_output([str(HELPER), "--sid", identity], text=True).strip()
        icacls = Path(os.environ["SystemRoot"], "System32/icacls.exe")
        subprocess.run([str(icacls), str(self.work), "/grant", "*" + sid + ":(OI)(CI)RX"],
                       check=True, stdout=subprocess.DEVNULL)
        with subprocess.Popen([str(HELPER), "run", identity, "6000", str(self.work), str(applet), *args, url + "/job"],
                              stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE) as child:
            try:
                child.wait(timeout=15)
                self.assertEqual(child.returncode, 0, child.stderr.read())
                receipt = json.load(child.stdout)
            finally:
                if child.poll() is None:
                    child.kill()
                    child.wait()
        self.assertTrue(receipt["treeExited"])
        self.assertTrue(receipt["cancelled"] or receipt["exitCode"] != 0)
        self.assertEqual(set(hits), {"/control"})


if __name__ == "__main__":
    unittest.main(argv=[sys.argv[0], *remaining])
