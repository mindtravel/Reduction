"""Exercise the packaged Windows workspace command using isolated, disposable files."""
import argparse
import base64
import http.server
import threading
import uuid
import contextlib
import ctypes
from ctypes import wintypes
import json
import msvcrt
import os
from pathlib import Path
import subprocess
import shutil
import sys
import tempfile
import time
import unittest

parser = argparse.ArgumentParser()
parser.add_argument("--shell", type=Path, required=True)
parser.add_argument("--git", type=Path, required=True)
parser.add_argument("--trace", type=Path)
args, remaining = parser.parse_known_args()
dispatcher = args.shell.resolve() / "workspace_command.py"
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
    helper = dispatcher.with_name("ReductionWorkspace.exe")
    for name in created:
        guid = name.rsplit(".", 1)[-1]
        try:
            identity = uuid.UUID(hex=guid)
        except ValueError:
            continue
        subprocess.run([str(helper), "--delete", str(identity)], stdin=subprocess.DEVNULL,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=30)
    remaining = appcontainer_profiles()
    if remaining != _PROFILES_BEFORE:
        raise AssertionError("AppContainer profiles leaked: before=%d after=%d"
                             % (len(_PROFILES_BEFORE), len(remaining)))

if args.trace:
    # Count real broker content opens and directory enumerations. The Git executable, PID and Job are real.
    sys.path.insert(0, str(dispatcher.parent))
    import workspace_command
    import workspace_stage
    data = json.loads(sys.stdin.buffer.readline())
    roots = [Path(m["path"]) for m in data["mounts"]]
    opened, enumerated = [], []
    checked_file = workspace_stage.checked_file
    def watched(path):
        return isinstance(path, (str, os.PathLike)) and any(Path(path).is_relative_to(root) for root in roots)
    @contextlib.contextmanager
    def observed_file(path):
        if watched(path):
            opened.append(str(path))
        with checked_file(path) as stream:
            yield stream
    workspace_stage.checked_file = observed_file
    def audit(event, values):
        if event in ("os.listdir", "os.scandir") and watched(values[0]):
            enumerated.append(str(values[0]))
        if event == "open" and watched(values[0]):
            opened.append(str(values[0]))
    sys.addaudithook(audit)
    try:
        print(json.dumps(workspace_command.run(data)))
    finally:
        args.trace.write_text(json.dumps(dict(opens=opened, enumerations=enumerated)), encoding="utf-8")
    sys.exit(0)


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

    def command(self, argv, env=None, cwd=None, cancel=False, timeout=8000, entry=dispatcher, mounts=None,
                excluded=None, staging=None, trace=None, process_env=None):
        request = dict(argv=argv, cwd=str(cwd or self.work), environment=env or {},
                       mounts=mounts or [dict(path=str(self.work), writable=True),
                               dict(path=str(self.readonly), writable=False)],
                       excluded=[str(self.private)] if excluded is None else excluded,
                       timeoutMs=timeout)
        if staging is not None:
            request["stagingRoot"] = str(staging)
        launcher = [__file__, "--shell", args.shell, "--git", args.git, "--trace", trace] if trace else [entry]
        child_env = None if process_env is None else {**os.environ, **process_env}
        child = subprocess.Popen([sys.executable, "-I", "-B", *launcher], stdin=subprocess.PIPE,
                                 stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=child_env)
        try:
            child.stdin.write(json.dumps(request).encode() + b"\n")
            child.stdin.flush()
            if cancel:
                # Wait for the native process to start before revoking the grant.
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
                    self.fail("The native command never reached its AppContainer job: "
                              + child.stderr.read().decode("utf-8", "replace"))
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

    def shell_request(self, command, workspace=None, writable=True, mounts=None, environment=None):
        return dict(command=command, input=str(self.input), work=str(self.work), nativeWork=True,
                    privateTools=str(self.state), environment=environment or {},
                    outputMarker=str(uuid.uuid4()), exitToken=str(uuid.uuid4()), managedJob=True,
                    private=[str(self.state)], timeoutSeconds=30, stateRoot=str(self.state),
                    workspaceWritable=writable, excluded=[],
                    workspace=str(workspace or self.workspace), mounts=mounts or [])

    def shell_raw(self, request, entry=dispatcher, timeout=60):
        child = subprocess.Popen([sys.executable, "-I", "-B", str(entry)], stdin=subprocess.PIPE,
                                 stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        error = []
        drainer = threading.Thread(target=lambda: error.append(child.stderr.read()))
        drainer.start()
        lines = []

        def read_stdout():
            for line in child.stdout:
                lines.append(line)
                if line.startswith(b"EXIT ") or line.startswith(b"NOT_STARTED "):
                    break

        reader = threading.Thread(target=read_stdout)
        try:
            child.stdin.write(json.dumps(request).encode() + b"\n")
            child.stdin.flush()
            reader.start()
            reader.join(timeout)
            if reader.is_alive():
                child.kill()
                child.wait()
                self.fail("The Windows supervisor did not produce a terminal frame")
            try:
                child.stdin.close()
            except OSError:
                pass
            child.wait(timeout=30)
            drainer.join(timeout)
            return child.returncode, b"".join(lines), error[0] if error else b""
        finally:
            if child.poll() is None:
                child.kill()
                child.wait()
            for stream in (child.stdin, child.stdout, child.stderr):
                try:
                    stream.close()
                except OSError:
                    pass

    def shell(self, command, **options):
        request = self.shell_request(command, **options)
        code, output, error = self.shell_raw(request)
        self.assertEqual(0, code, error.decode("utf-8", "replace"))
        marker = request["outputMarker"].encode() + b"\n"
        self.assertIn(b"READY", output)
        self.assertIn(b"EXIT ", output)
        self.assertTrue(error.startswith(marker), error)
        return error[len(marker):].decode("utf-8", "replace")

    def identity(self, path):
        module = globals().get("_workspace_module")
        if module is None:
            import importlib.util
            spec = importlib.util.spec_from_file_location("workspace_command_under_test", dispatcher)
            module = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(module)
            globals()["_workspace_module"] = module
        return module.identity_guid(path)

    def sid_for(self, path):
        helper = dispatcher.with_name("ReductionWorkspace.exe")
        return subprocess.check_output([str(helper), "--sid", str(self.identity(path))], text=True).strip()

    def acl(self, path):
        icacls = Path(os.environ["SystemRoot"], "System32/icacls.exe")
        return subprocess.check_output([icacls, path], text=True)

    def reconcile(self, roots, private=None):
        request = {"reconcile": {"stateRoot": str(self.state), "roots": roots, "private": private or []}}
        child = subprocess.run([sys.executable, "-I", "-B", str(dispatcher)],
                               input=json.dumps(request).encode() + b"\n", capture_output=True, timeout=60)
        self.assertEqual(0, child.returncode, child.stderr.decode("utf-8", "replace"))
        return json.loads(child.stdout)

    def assert_shell_rejected(self, mounts):
        request = self.shell_request("printf ran > /workspace/should-not-exist", mounts=mounts)
        code, output, error = self.shell_raw(request)
        self.assertEqual(125, code, error.decode("utf-8", "replace"))
        token = request["exitToken"].encode()
        self.assertTrue(output.startswith(b"NOT_STARTED " + token + b" "), output)
        self.assertNotIn(b"READY", output)
        self.assertNotIn(b"EXIT ", output)
        self.assertNotIn(request["outputMarker"].encode(), error)
        self.assertFalse((self.workspace / "should-not-exist").exists())
        return json.loads(output[len(b"NOT_STARTED " + token + b" "):])

    def test_shell_starts_at_the_main_workspace_and_mounts_the_also_directory(self):
        output = self.shell(
            'pwd; printf "\\n--\\n"; ls -1 /workspace; printf "\\n--\\n"; '
            'cat "/workspace-also/旁 边/beta.txt"; printf "\\n"; ls -1 /workspace-also',
            mounts=[dict(path="/workspace-also/旁 边", source=str(self.also), writable=False, excluded=[])])
        lines = [line for line in output.splitlines() if line]
        self.assertEqual(["/workspace", "--", "alpha.txt", "--", "beta", "旁 边"], lines)

    def test_shell_without_a_main_workspace_uses_the_draft(self):
        (self.work / "draft.txt").write_text("draft", encoding="utf-8")
        before = self.acl(self.workspace), self.acl(self.also)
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
        # A ticket that names no workspace never touches another authorized folder.
        self.assertEqual(before, (self.acl(self.workspace), self.acl(self.also)))

    def test_shell_writes_reach_the_main_workspace(self):
        self.shell('printf new > /workspace/from-ticket.txt')
        self.assertEqual("new", (self.workspace / "from-ticket.txt").read_text(encoding="utf-8"))

    def test_shell_read_only_workspace_and_also_refuse_writes(self):
        output = self.shell(
            'if (printf x > /workspace/blocked.txt) 2>/dev/null; then echo WROTE; else echo DENIED; fi',
            writable=False)
        self.assertEqual("DENIED", output.strip())
        self.assertFalse((self.workspace / "blocked.txt").exists())

        output = self.shell(
            'if (printf x > "/workspace-also/旁 边/blocked.txt") 2>/dev/null; '
            'then echo WROTE; else echo DENIED; fi',
            mounts=[dict(path="/workspace-also/旁 边", source=str(self.also), writable=False, excluded=[])])
        self.assertEqual("DENIED", output.strip())
        self.assertFalse((self.also / "blocked.txt").exists())
        self.assertEqual("beta", (self.also / "beta.txt").read_text(encoding="utf-8"))

    def test_shell_unlisted_host_directory_is_unreachable(self):
        unlisted = self.base / "未列出的文件夹"
        unlisted.mkdir()
        (unlisted / "secret.txt").write_text("secret", encoding="utf-8")
        output = self.shell(
            'test ! -e "$UNLISTED/secret.txt" && test ! -e "$UNLISTED" && echo hidden',
            environment={"UNLISTED": str(unlisted)})
        self.assertEqual("hidden", output.strip())

    def test_shell_rejects_old_targets_and_invalid_names_before_start(self):
        second = self.base / "第二个"
        second.mkdir()
        cases = [
            ("old numbered target", [dict(path="/workspace-roots/0", source=str(self.also),
                                          writable=False, excluded=[])]),
            ("dot-dot name", [dict(path="/workspace-also/..", source=str(self.also),
                                   writable=False, excluded=[])]),
            ("name with a slash", [dict(path="/workspace-also/a/b", source=str(self.also),
                                        writable=False, excluded=[])]),
            ("duplicate target", [dict(path="/workspace-also/dup", source=str(self.also),
                                       writable=False, excluded=[]),
                                  dict(path="/workspace-also/dup", source=str(second),
                                       writable=False, excluded=[])]),
            ("case-only duplicate", [dict(path="/workspace-also/Lab", source=str(self.also),
                                          writable=False, excluded=[]),
                                     dict(path="/workspace-also/lab", source=str(second),
                                          writable=False, excluded=[])]),
            ("source equals input", [dict(path="/workspace-also/input", source=str(self.input),
                                          writable=False, excluded=[])]),
        ]
        for name, mounts in cases:
            with self.subTest(name=name):
                receipt = self.assert_shell_rejected(mounts)
                self.assertEqual("before_worker_spawn", receipt["stage"])
                self.assertTrue(receipt["error"])

    def test_shell_chinese_name_with_space_can_be_read_and_written(self):
        experiment = self.base / "实验 室"
        experiment.mkdir()
        (experiment / "资料.txt").write_text("原始", encoding="utf-8")
        output = self.shell(
            'cat "/workspace-also/实验 室/资料.txt"; '
            'printf 新增 > "/workspace-also/实验 室/结果.txt"; '
            'printf "\\n"; cat "/workspace-also/实验 室/结果.txt"',
            mounts=[dict(path="/workspace-also/实验 室", source=str(experiment),
                         writable=True, excluded=[])])
        self.assertEqual("原始\n新增", output.strip())
        self.assertEqual("新增", (experiment / "结果.txt").read_text(encoding="utf-8"))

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
            shutil.copy2(dispatcher.parent / name, git_only / name)
        verified = self.command(["reduction-verify-git", str(self.work), "write"],
                                entry=git_only / dispatcher.name)
        self.assertEqual(verified["exitCode"], 1)
        self.assertTrue((self.work / ".git/HEAD").exists())

    def test_bundled_git_is_the_runtime_without_path_or_override(self):
        git_root = (dispatcher.parent / "git").resolve()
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
             str(dispatcher)],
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
        kernel.SetFilePointerEx.argtypes = [wintypes.HANDLE, ctypes.c_int64, ctypes.c_void_p, wintypes.DWORD]
        kernel.SetEndOfFile.argtypes = [wintypes.HANDLE]
        kernel.GetCompressedFileSizeW.argtypes = [wintypes.LPCWSTR, ctypes.POINTER(wintypes.DWORD)]
        kernel.GetCompressedFileSizeW.restype = wintypes.DWORD
        with large.open("wb") as file:
            native = wintypes.HANDLE(msvcrt.get_osfhandle(file.fileno()))
            returned = wintypes.DWORD()
            ok = kernel.DeviceIoControl(native,
                0x900c4, None, 0, None, 0, ctypes.byref(returned), None)  # FSCTL_SET_SPARSE
            self.assertTrue(ok, "The fixture requires an NTFS sparse file")
            # Windows CRT truncate may fill the extension with zeros even after FSCTL_SET_SPARSE.
            for logical_size in (1 << 20, size):
                self.assertTrue(kernel.SetFilePointerEx(native, logical_size, None, 0))
                self.assertTrue(kernel.SetEndOfFile(native))
                high = wintypes.DWORD()
                low = kernel.GetCompressedFileSizeW(str(large), ctypes.byref(high))
                self.assertLess((high.value << 32) | low, 1 << 20)
        self.assertEqual(large.stat().st_size, size)
        self.assertTrue(large.stat().st_file_attributes & 0x200)

        ticket = self.work / "ticket"
        ticket.mkdir()
        # A read attempt on the 17-GiB fixture immediately fails on the exclusive file handle.
        kernel.CreateFileW.argtypes = [wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD, wintypes.LPVOID,
                                      wintypes.DWORD, wintypes.DWORD, wintypes.HANDLE]
        kernel.CreateFileW.restype = wintypes.HANDLE
        kernel.CloseHandle.argtypes = [wintypes.HANDLE]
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
            print(f"{mode}: {size} logical bytes, {len(content)} body opens, 0 enumerations, "
                  f"{len(observed['opens'])} Git metadata opens, {len(rec['pids'])} observed PIDs")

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
        spec = importlib.util.spec_from_file_location("workspace_stage", dispatcher.with_name("workspace_stage.py"))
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

    def test_shell_link_to_unapproved_folder_is_unreadable(self):
        outside = self.base / "outside"
        outside.mkdir()
        (outside / "secret.txt").write_text("secret", encoding="utf-8")
        cmd = Path(os.environ["SystemRoot"], "System32/cmd.exe")
        subprocess.run([cmd, "/c", "mklink", "/J", str(self.workspace / "link"), str(outside)],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        output = self.shell(
            'cat link/secret.txt 2>/dev/null && echo READ || echo DENIED; '
            'test -f alpha.txt && echo ALPHA')
        self.assertIn("DENIED", output)
        self.assertIn("ALPHA", output)
        self.assertEqual("secret", (outside / "secret.txt").read_text(encoding="utf-8"))

    def test_shell_runs_in_a_source_checkout_with_links_and_many_files(self):
        # The shape that could never start under the copying launcher: a real checkout holds
        # thousands of files and tool folders full of links (node_modules/.bin, a virtualenv).
        for index in range(3000):
            folder = self.workspace / "src" / f"m{index // 300}"
            folder.mkdir(parents=True, exist_ok=True)
            (folder / f"f{index}.kt").write_text("x", encoding="utf-8")
        outside = self.base / "tool-store"
        outside.mkdir()
        (outside / "node.exe").write_text("outside", encoding="utf-8")
        tools = self.workspace / ".tools" / "node_modules" / ".bin"
        tools.mkdir(parents=True)
        cmd = Path(os.environ["SystemRoot"], "System32/cmd.exe")
        subprocess.run([cmd, "/c", "mklink", "/J", str(self.workspace / ".venv"), str(outside)],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        linked = subprocess.run([cmd, "/c", "mklink", str(tools / "node"), str(outside / "node.exe")],
                                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0
        began = time.monotonic()
        output = self.shell(
            'ls src | wc -l; cat src/m0/f0.kt; echo; printf made > src/new.kt && echo WROTE; '
            'cat .venv/node.exe 2>/dev/null && echo LINK_READ || echo link_denied')
        elapsed = time.monotonic() - began
        lines = [line.strip() for line in output.splitlines() if line.strip()]
        self.assertEqual(["10", "x", "WROTE", "link_denied"], lines)
        self.assertEqual("made", (self.workspace / "src" / "new.kt").read_text(encoding="utf-8"))
        self.assertLess(elapsed, 30, "the first command in a checkout must not scale like a copy")
        if not linked:
            self.skipTest("file symbolic links need a privilege this account lacks; the junction case ran")

    def test_shell_revocation_removes_a_dropped_workspace(self):
        mount = [dict(path="/workspace-also/旁 边", source=str(self.also), writable=False, excluded=[])]
        first = self.shell('cat "/workspace-also/旁 边/beta.txt"', mounts=mount)
        self.assertEqual("beta", first.strip())
        # The next command no longer names the folder: the stable grant is withdrawn first.
        self.shell("true")
        output = self.shell('cat "$OTHER/beta.txt" 2>/dev/null && echo READ || echo DENIED',
                            environment={"OTHER": str(self.also)})
        self.assertEqual("DENIED", output.strip())

    def test_shell_downgrade_to_read_only_denies_writes(self):
        self.shell("printf first > /workspace/w.txt && echo WROTE")
        output = self.shell('printf second > /workspace/w.txt 2>/dev/null && echo WROTE || echo DENIED',
                            writable=False)
        self.assertIn("DENIED", output)
        self.assertEqual("first", (self.workspace / "w.txt").read_text(encoding="utf-8"))

    def test_shell_missing_workspace_is_reported(self):
        missing = self.base / "gone"
        request = self.shell_request("true", workspace=str(missing))
        code, output, error = self.shell_raw(request)
        self.assertEqual(125, code, error.decode("utf-8", "replace"))
        self.assertTrue(output.startswith(b"NOT_STARTED " + request["exitToken"].encode() + b" "), output)
        self.assertIn(b"no longer available", output)
        self.assertNotIn(b"READY", output)

    def test_shell_large_workspace_is_not_walked_again(self):
        big = self.workspace / "big"
        big.mkdir()
        for index in range(20000):
            (big / (str(index) + ".txt")).write_text("x", encoding="utf-8")
        started = time.monotonic()
        self.shell("printf first > /workspace/one.txt")
        first = time.monotonic() - started
        started = time.monotonic()
        self.shell("printf second > /workspace/two.txt")
        second = time.monotonic() - started
        self.assertLess(first, 30.0)
        self.assertLess(second, 3.0)
        self.assertLess(second, first)

    def test_shell_stable_identity_reuses_the_same_acl(self):
        import importlib.util
        spec = importlib.util.spec_from_file_location("workspace_command", dispatcher)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        guid = module.identity_guid(self.workspace)
        helper = dispatcher.with_name("ReductionWorkspace.exe")
        sid = subprocess.check_output([str(helper), "--sid", str(guid)], text=True).strip()
        icacls = Path(os.environ["SystemRoot"], "System32/icacls.exe")
        self.shell("printf one > /workspace/one.txt")
        first = subprocess.check_output([icacls, self.workspace], text=True)
        self.shell("printf two > /workspace/two.txt")
        second = subprocess.check_output([icacls, self.workspace], text=True)
        self.assertIn(sid, first)
        self.assertEqual(first, second)

    def test_protected_subfolder_keeps_its_inherited_acl(self):
        sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "support/workspace"))
        from large_authorization import create
        fixture = create(self.base)
        before = self.acl(fixture.appdata)
        record = self.command(["/bin/sh", "-ec",
            'test ! -e "$APP_DATA_FILE" && test ! -e "$OTHER_STAGING" && echo hidden'],
            env={"APP_DATA_FILE": str(fixture.secret), "OTHER_STAGING": str(fixture.sentinel)},
            cwd=fixture.ticket, mounts=fixture.mounts(), excluded=fixture.excluded(),
            staging=fixture.staging, process_env={"TEMP": str(fixture.temp), "TMP": str(fixture.temp)})
        self.assertEqual(record["exitCode"], 0, record)
        self.assertEqual(before, self.acl(fixture.appdata))
        self.assertEqual("APP-DATA-SECRET", fixture.secret.read_text(encoding="utf-8"))

    def test_settings_change_revokes_without_a_command(self):
        self.shell("printf one > /workspace/one.txt")
        sid = self.sid_for(self.workspace)
        self.assertIn(sid, self.acl(self.workspace))
        self.reconcile([])
        self.assertNotIn(sid, self.acl(self.workspace))
        self.assertNotIn("reduction.workspace." + self.identity(self.workspace).hex,
                         appcontainer_profiles())
        self.assertEqual([], list(self.state.glob("grants-*.json")))
        # Revocation removes permissions, not the person's files.
        self.assertEqual("one", (self.workspace / "one.txt").read_text(encoding="utf-8"))

    def test_settings_downgrade_applies_without_a_command(self):
        self.shell("printf first > /workspace/w.txt")
        sid = self.sid_for(self.workspace)
        self.reconcile([dict(path=str(self.workspace), writable=False, excluded=[])])
        line = next(line for line in self.acl(self.workspace).splitlines() if sid in line)
        self.assertIn("(RX)", line)
        self.assertNotIn("(M)", line)
        self.assertEqual("first", (self.workspace / "w.txt").read_text(encoding="utf-8"))

    def test_writable_readonly_and_excluded_mounts(self):
        env = dict(READ_DIR=str(self.readonly))
        ok = self.command(["/bin/sh", "-ec",
            'test ! -e private/only.txt && test -f "$READ_DIR/only.txt" && printf completed > result'], env)
        self.assertEqual(ok["exitCode"], 0, ok)
        self.assertEqual((self.work / "result").read_text(), "completed")
        denied = self.command(["/bin/sh", "-ec", 'printf modified > "$READ_DIR/only.txt"'], env)
        self.assertNotEqual(denied["exitCode"], 0)
        self.assertEqual((self.readonly / "only.txt").read_text(), "readable")

    def test_broad_profile_keeps_staging_and_application_data_private(self):
        # A person may authorize their whole profile. The shared fixture contains the
        # system temp directory, the application data directory and two narrower folders.
        sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "support/workspace"))
        from large_authorization import create
        fixture = create(self.base)
        environment = {"APP_DATA_FILE": str(fixture.secret),
                       "OTHER_STAGING": str(fixture.sentinel),
                       "READ_ONLY_FILE": str(fixture.read_only_file),
                       "NARROW_WRITABLE": str(fixture.writable)}
        mounts, excluded = fixture.mounts(), fixture.excluded()
        process_env = {"TEMP": str(fixture.temp), "TMP": str(fixture.temp)}
        record = self.command(["/bin/sh", "-ec",
            'test ! -e "$APP_DATA_FILE" && test ! -e "$OTHER_STAGING" && test -f "$READ_ONLY_FILE" && '
            '! printf blocked > "$READ_ONLY_FILE.new" 2>/dev/null && '
            'printf written > "$NARROW_WRITABLE/result.txt" && printf broad > broad.txt'],
            env=environment, cwd=fixture.ticket, mounts=mounts, excluded=excluded,
            staging=fixture.staging, process_env=process_env)
        self.assertEqual(record["exitCode"], 0, record)
        self.assertEqual(fixture.secret.read_text(), "APP-DATA-SECRET")
        self.assertEqual(fixture.sentinel.read_text(), "STAGING-SENTINEL")
        self.assertEqual(fixture.read_only_file.read_text(), "readable")
        self.assertFalse((fixture.read_only / "only.txt.new").exists())
        self.assertEqual((fixture.writable / "result.txt").read_text(), "written")
        self.assertEqual((fixture.ticket / "broad.txt").read_text(), "broad")
        self.assertEqual([path.name for path in fixture.staging.glob("reduction-command-*")], [])

        # The same staging inside a broad mount is refused until the host excludes it.
        with self.assertRaisesRegex(RuntimeError, "overlaps private staging"):
            self.command(["/bin/sh", "-ec", "printf ran > ran"], cwd=fixture.ticket, mounts=mounts,
                         excluded=[], staging=fixture.staging, process_env=process_env)
        self.assertFalse((fixture.ticket / "ran").exists())

    def test_cancelled_command_tree_exits(self):
        result = self.command(["/bin/sh", "-ec", "echo pending > transient; while :; do :; done"], cancel=True)
        self.assertTrue(result["cancelled"])
        self.assertTrue(result["treeExited"])
        self.assertTrue(result["pids"])
        kernel = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel.OpenProcess.restype = ctypes.c_void_p
        kernel.WaitForSingleObject.argtypes = [ctypes.c_void_p, ctypes.c_uint]
        kernel.CloseHandle.argtypes = [ctypes.c_void_p]
        for pid in result["pids"]:
            handle = kernel.OpenProcess(0x100000, False, pid)
            if handle:
                try:
                    self.assertEqual(kernel.WaitForSingleObject(handle, 0), 0, f"Job PID {pid} is still active")
                finally:
                    kernel.CloseHandle(handle)

    def test_native_job_denies_loopback_and_owns_no_live_process_after_exit(self):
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
        helper = dispatcher.with_name("ReductionWorkspace.exe")
        applet = self.work / "busybox.exe"
        shutil.copyfile(dispatcher.with_name("busybox.exe"), applet)
        url = f"http://127.0.0.1:{server.server_port}"
        args = ["wget", "-Y", "off", "-q", "-O", "-"]
        control = subprocess.run([applet, *args, url + "/control"], capture_output=True, timeout=8)
        self.assertEqual(control.stdout, b"reachable", control.stderr)
        identity = str(uuid.uuid4())
        sid = subprocess.check_output([helper, "--sid", identity], text=True).strip()
        icacls = Path(os.environ["SystemRoot"], "System32/icacls.exe")
        subprocess.run([icacls, self.work, "/grant", "*" + sid + ":(OI)(CI)RX"],
                       check=True, stdout=subprocess.DEVNULL)
        with subprocess.Popen([helper, "run", identity, "6000", self.work, applet, *args, url + "/job"],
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
        # A denied connection may wait for the deadline instead of failing fast; either
        # way the server must never see the sandboxed request.
        self.assertTrue(receipt["cancelled"] or receipt["exitCode"] != 0)
        self.assertEqual(set(hits), {"/control"})
        kernel = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel.OpenProcess.restype = ctypes.c_void_p
        kernel.WaitForSingleObject.argtypes = [ctypes.c_void_p, ctypes.c_uint]
        kernel.CloseHandle.argtypes = [ctypes.c_void_p]
        for pid in receipt["pids"]:
            handle = kernel.OpenProcess(0x100000, False, pid)
            if handle:
                try:
                    self.assertEqual(kernel.WaitForSingleObject(handle, 0), 0, f"Job PID {pid} is still active")
                finally:
                    kernel.CloseHandle(handle)
            else:
                self.assertEqual(ctypes.get_last_error(), 87, f"Could not verify job PID {pid}")

    def test_multicommand_runs_each_child_to_completion(self):
        result = self.command(["/bin/sh", "-ec", "git --version; echo completed"])
        self.assertEqual(0, result["exitCode"], result)
        self.assertIn(b"git version", base64.b64decode(result["stdout"]))
        self.assertIn(b"completed", base64.b64decode(result["stdout"]))


if __name__ == "__main__":
    unittest.main(argv=[sys.argv[0], *remaining])

