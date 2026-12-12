"""The standalone Windows Git verification helper.

The command path no longer uses this module: the host launches ReductionWorkspace.exe,
which owns authorization and execution. This module keeps the one operation that must
read a project's .git metadata in the trusted process and run Git on a sparse staged copy.
"""
"""Trusted dispatcher for the Windows AppContainer workspace command.

Commands execute directly in the authorized folder. One stable AppContainer identity
per workspace path receives inheritable ACLs on the ticket's folders, and a private
junction tree supplies the fixed /workspace, /work, /input and /workspace-also names.
"""
import base64
import contextlib
import ctypes
from ctypes import wintypes
import json
import os
from pathlib import Path
import re
import shutil
import string
import subprocess
import sys
import tempfile
import threading
import uuid

# -I omits the script directory. Load only our sealed sibling modules.
sys.path.insert(0, str(Path(__file__).resolve().parent))
from workspace_paths import bundled_git_executable, reachable_through_mounts
from workspace_stage import GitMetadataMount

SYSTEM = Path(os.environ["SystemRoot"], "System32")
HERE = Path(__file__).resolve().parent
NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0)
ICACLS = SYSTEM / "icacls.exe"
IDENTITY_NAMESPACE = uuid.UUID("6c5b7f43-0f0e-4f0b-9d0f-1d7a0a7d8e11")


class InvalidGitMetadata(ValueError):
    pass


def local(raw):
    p = Path(raw)
    if not re.fullmatch("[A-Za-z]:", p.drive) or not p.is_absolute() or ".." in p.parts:
        raise ValueError("Expected an absolute local Windows path")
    return p


def exists(path):
    try:
        return path.exists()
    except OSError:
        return False


def within(path, root):
    return path == root or path.is_relative_to(root)


def resolved(path):
    return path.resolve(strict=True)


def identity_guid(key):
    return uuid.uuid5(IDENTITY_NAMESPACE, os.path.normcase(str(key)))


@contextlib.contextmanager
def staging_drive(path):
    # A transient drive maps the private junction tree without exposing host ancestors.
    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    kernel.DefineDosDeviceW.argtypes = [wintypes.DWORD, wintypes.LPCWSTR, wintypes.LPCWSTR]
    target = "\\??\\" + str(path)
    name = None
    mutex = kernel.CreateMutexW
    mutex.argtypes = [wintypes.LPVOID, wintypes.BOOL, wintypes.LPCWSTR]
    mutex.restype = wintypes.HANDLE
    handle = mutex(None, False, "Local\\ReductionWorkspaceDrive")
    if not handle:
        raise ctypes.WinError(ctypes.get_last_error())
    kernel.WaitForSingleObject.argtypes = [wintypes.HANDLE, wintypes.DWORD]
    kernel.ReleaseMutex.argtypes = [wintypes.HANDLE]
    kernel.CloseHandle.argtypes = [wintypes.HANDLE]
    try:
        if kernel.WaitForSingleObject(handle, 15000) not in (0, 0x80):
            raise TimeoutError("Temporary workspace drive is busy")
        try:
            used = kernel.GetLogicalDrives()
            for i in range(25, 2, -1):
                if used & (1 << i):
                    continue
                candidate = string.ascii_uppercase[i] + ":"
                if kernel.DefineDosDeviceW(9, candidate, target):
                    name = candidate
                    break
        finally:
            kernel.ReleaseMutex(handle)
        if name is None:
            raise OSError("No temporary Windows drive is available")
        yield Path(name + "\\")
    finally:
        kernel.CloseHandle(handle)
        if name and not kernel.DefineDosDeviceW(15, name, target):
            raise ctypes.WinError(ctypes.get_last_error())


def acl(path, *arguments):
    subprocess.run([ICACLS, path, *arguments], check=True,
                   stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, creationflags=NO_WINDOW)


def junction(link, target):
    """Point one staged name at another without copying; the command reads the real folder."""
    subprocess.run([SYSTEM / "cmd.exe", "/c", "mklink", "/J", str(link), str(target)], check=True,
                   stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, creationflags=NO_WINDOW)


def bundled_git():
    """The Git executable declared by the packaged runtime manifest."""
    return bundled_git_executable(HERE / "git")


def git_runtime():
    """Resolve Git: REDUCTION_GIT, then the packaged runtime.

    The package owns Git so a machine without Git works. An explicit REDUCTION_GIT
    still wins for development; a package without a usable manifest is incomplete.
    """
    configured = os.environ.get("REDUCTION_GIT")
    if configured:
        exe = local(configured).resolve(strict=True)
    else:
        exe = local(str(bundled_git())).resolve(strict=True)
    root = exe.parent.parent
    for folder in (root / "mingw64" / "bin", root / "ucrt64" / "bin", exe.parent):
        binary = folder / exe.name
        if binary.is_file() and any(folder.glob("*.dll")):
            return binary
    raise FileNotFoundError("The configured Windows Git runtime lacks its native DLLs")



def verify_git(argv, cwd, roots, mounts, mapped, execute):
    if len(argv) != 3 or argv[2] not in ("write", "read"):
        raise ValueError("Invalid native Git verification request")
    # Only the ticket directory is a Git repository. The optional workspace root is still
    # checked against the current grant, but it is never initialized or verified.
    if argv[1]:
        root = local(argv[1])
        if root not in roots or (argv[2] == "write" and not roots[root]):
            raise PermissionError("Git root is outside the current grant")

    def owner(path):
        parents = [root for root in mounts if path.is_relative_to(root)]
        if not parents:
            raise PermissionError("Git metadata is outside the current grant")
        return mounts[max(parents, key=lambda p: len(p.parts))]

    def capture(path):
        return owner(path).capture(path)

    def reference(raw, directory):
        value = Path(raw)
        if (value.drive and not value.is_absolute()) or (value.root and not value.drive):
            raise ValueError("Ambiguous Git metadata path")
        result = local(os.path.normpath(directory / value))
        if any(":" in part or part.endswith((" ", ".")) or Path(part).is_reserved() for part in result.parts[1:]):
            raise ValueError("Invalid Git metadata path")
        return result

    def directory_pointer(marker, data, prefix):
        try:
            text = data.decode("utf-8").rstrip("\r\n")
        except UnicodeDecodeError as error:
            raise InvalidGitMetadata("Git directory reference is not UTF-8") from error
        if not text.startswith(prefix) or not text[len(prefix):] or "\n" in text or "\r" in text:
            raise InvalidGitMetadata("Invalid Git directory reference")
        target = reference(text[len(prefix):], marker.parent)
        if capture(target) is not None:
            raise ValueError("Git metadata directory is missing")
        relative = os.path.relpath(mapped(str(target)), mapped(str(marker.parent))).replace("\\", "/")
        owner(marker).set_file(marker, (prefix + relative + "\n").encode("utf-8"))
        return target

    def intermediate_error(rec):
        # Only the final config query may use exit 1 to mean "no credentials".
        if rec["exitCode"] == 1:
            rec["exitCode"] = 2
        return rec

    initialized = None
    configs = []
    for at in (cwd,):
        if capture(at) is not None:
            raise ValueError("Git verification root is not a directory")
        marker = at / ".git"
        value = capture(marker)
        if value is False:
            mount = owner(marker)
            if not mount.writable:
                raise PermissionError("Git initialization requires write access to this directory")
            mount.new_markers.add(marker)
            rec = execute(Path(mapped(str(at))), "init", "--quiet", "--template=", ".")
            if rec["cancelled"] or rec["exitCode"]:
                return intermediate_error(rec)
            initialized = mount
            continue
        gitdir = marker if value is None else directory_pointer(marker, value, "gitdir: ")
        if not isinstance(capture(gitdir / "HEAD"), bytes):
            raise ValueError("Invalid Git HEAD in the workspace")
        common = gitdir
        pointer = gitdir / "commondir"
        data = capture(pointer)
        if data is not False:
            if not isinstance(data, bytes):
                raise ValueError("Invalid Git common directory reference")
            common = directory_pointer(pointer, data, "")
        for name in ("objects", "refs"):
            if capture(common / name) is not None:
                raise ValueError("Invalid Git repository metadata")
        for source in (common / "config", gitdir / "config.worktree"):
            value = capture(source)
            if value is None:
                raise ValueError("Git configuration is not a file")
            if value is not False:
                configs.append(source)

    work = Path(mapped(str(cwd)))
    # Ask Git's own parser for include directives. Never silently omit an included credential.
    scanned = set()
    while configs:
        source = configs.pop()
        if source in scanned:
            continue
        scanned.add(source)
        rec = execute(work, "config", "--file", mapped(str(source)), "--no-includes", "-z", "--get-regexp",
                      r"^(include\.path|includeif\..*\.path)$")
        if rec["cancelled"] or rec["exitCode"] not in (0, 1):
            return intermediate_error(rec)
        if rec["stdoutTruncated"]:
            raise ValueError("Git include declarations exceed the verification limit")
        for row in base64.b64decode(rec["stdout"]).split(b"\0")[:-1]:
            key, value = row.decode("utf-8").split("\n", 1)
            path = Path(value)
            if key.lower().startswith("includeif.gitdir") or path.anchor or value.startswith(("~", "%(")):
                raise ValueError("This Git include requires a host-specific path and cannot be verified in isolation")
            included = reference(value, source.parent)
            if Path(os.path.normpath(Path(mapped(str(source.parent))) / path)) != Path(mapped(str(included))):
                raise ValueError("Git include crosses an isolated mount boundary")
            contents = capture(included)
            if contents is None:
                raise ValueError("Git include is not a file")
            if contents is not False:
                configs.append(included)
    rec = execute(work, "rev-parse", "--show-toplevel")
    if rec["cancelled"] or rec["exitCode"]:
        return intermediate_error(rec)
    if Path(base64.b64decode(rec["stdout"]).decode("utf-8").strip()) != work:
        raise ValueError("Git working tree must match the Ticket directory")
    if initialized is not None:
        initialized.commit_new_markers()
    else:
        for mount in mounts.values():
            mount.verify()
    return execute(work, "config", "-z", "--show-scope", "--get-regexp", r"^(credential\..*|http\..*extraheader)$")


def safe_directory(path, label):
    if not exists(path) or not path.is_dir():
        raise FileNotFoundError(f"{label} is no longer available: {path}")
    return path


run = None


def run_verification(data):
    """Stage only the repository metadata the verifier needs and run Git in the sandbox."""
    closed = threading.Event()
    def watch():
        os.read(0, 1)
        closed.set()
    threading.Thread(target=watch, daemon=True).start()
    def check():
        if closed.is_set():
            raise InterruptedError("Workspace command authorization ended")

    roots = {local(m["path"]): m["writable"] for m in data["mounts"]}
    if len(roots) != len(data["mounts"]) or not roots or any(type(w) is not bool for w in roots.values()):
        raise ValueError("Invalid workspace mounts")
    cwd = local(data["cwd"])
    holes = {local(path) for path in data["excluded"]}
    if not any(cwd.is_relative_to(p) for p in roots) or any(cwd.is_relative_to(p) for p in holes):
        raise ValueError("Command directory is outside the current grant")
    if any(not any(p.is_relative_to(m) for m in roots) for p in holes):
        raise ValueError("Excluded path is outside the current grant")
    argv = data["argv"]
    if not argv or argv[0] != "reduction-verify-git":
        raise ValueError("Unsupported Windows workspace executable")
    if not isinstance(data["timeoutMs"], int) or not 1 <= data["timeoutMs"] <= 600000:
        raise ValueError("Invalid workspace command deadline")
    private = data.get("stagingRoot")
    if private is None:
        parent = None
    else:
        parent = local(private)
        if reachable_through_mounts(parent, roots.keys(), holes):
            raise ValueError("Workspace mount overlaps private staging")
        parent.mkdir(parents=True, exist_ok=True)
        parent = parent.resolve(strict=True)
        if not parent.is_dir():
            raise ValueError("Invalid private staging root")
    helper = HERE / "ReductionWorkspace.exe"
    identity = local(data["identity"]) if data.get("identity") else cwd
    uid = str(identity_guid(identity))
    sid = subprocess.check_output([helper, "--sid", uid], text=True, creationflags=NO_WINDOW).strip()
    if not re.fullmatch(r"S-1-15-2-(?:\d+-){6}\d+", sid):
        raise RuntimeError("Invalid AppContainer identity")
    for root in roots:
        safe_directory(root, "Workspace folder")
    with tempfile.TemporaryDirectory(prefix="reduction-command-", dir=parent) as folder:
        base = Path(folder).resolve()
        tree = base / "tree"
        tree.mkdir()
        tools = tree / "bin"
        tools.mkdir()
        git = git_runtime()
        for src in [git, *git.parent.glob("*.dll")]:
            check()
            shutil.copyfile(src, tools / src.name)
        scratch = tree / "tmp"
        scratch.mkdir()
        acl(tree, "/grant", "*" + sid + ":(OI)(CI)RX")
        acl(tools, "/grant", "*" + sid + ":(OI)(CI)RX")
        acl(scratch, "/grant", "*" + sid + ":(OI)(CI)M")
        mounts = {}
        metadata_holes = holes | set(roots)
        for index, (host, writable) in enumerate(roots.items()):
            stage = tree / ("mount-" + str(index))
            mounts[host] = GitMetadataMount(host, stage, writable,
                                            {p for p in metadata_holes if p != host and p.is_relative_to(host)},
                                            check)
            acl(stage, "/grant", "*" + sid + ":(OI)(CI)M")
        with staging_drive(tree) as drive:
            def mapped(value):
                p = Path(value)
                matches = [host for host in mounts if p.is_relative_to(host)]
                if not matches:
                    return value
                host = max(matches, key=lambda root: len(root.parts))
                names = list(mounts)
                index = names.index(host)
                relative = p.relative_to(host)
                return str(drive / ("mount-" + str(index)) / relative) if relative.parts else str(
                    drive / ("mount-" + str(index)))

            def invoke(command, at):
                request = base / "request.json"
                request.write_text(json.dumps(dict(cwd=str(at), argv=command,
                                                   environment={}, timeoutMs=data["timeoutMs"])), encoding="utf-8")
                check()
                proc = subprocess.Popen([helper, "run-spec", uid, request], stdin=subprocess.PIPE,
                                        stdout=subprocess.PIPE, stderr=subprocess.PIPE, creationflags=NO_WINDOW)
                result = []
                def drain():
                    result.append((proc.stdout.read(), proc.stderr.read()))
                reader = threading.Thread(target=drain)
                reader.start()
                try:
                    while proc.poll() is None:
                        if closed.wait(0.05):
                            proc.stdin.close()
                            proc.wait(10)
                            break
                finally:
                    proc.stdin.close()
                    if proc.poll() is None:
                        proc.kill()
                        proc.wait()
                    reader.join()
                stdout, stderr = result[0]
                if proc.returncode:
                    raise RuntimeError(stderr.decode("utf-8", "replace").strip() or "Native workspace launch failed")
                record = json.loads(stdout)
                if record.get("treeExited") is not True:
                    raise RuntimeError("Native process exit was not confirmed")
                return record

            work = Path(mapped(str(cwd)))
            git_exe = str(drive / "bin" / git.name)
            observed = set()
            def execute_git(at, *args):
                rec = invoke([git_exe, *args], at)
                observed.update(rec["pids"])
                rec["pids"] = sorted(observed)
                return rec
            try:
                record = verify_git(argv, cwd, roots, mounts, mapped, execute_git)
            except InvalidGitMetadata as error:
                detail = ("Invalid Git metadata: " + str(error) + "\n").encode("utf-8")
                return dict(exitCode=2, cancelled=closed.is_set(), treeExited=True,
                            pid=os.getpid(), pids=sorted(observed), stdout="",
                            stderr=base64.b64encode(detail).decode("ascii"),
                            stdoutTruncated=False, stderrTruncated=False)
            return record


run = run_verification


if __name__ == "__main__":
    try:
        result = run_verification(json.loads(sys.stdin.buffer.readline().decode("utf-8")))
        if result is not None:
            print(json.dumps(result))
    except Exception as error:
        sys.stderr.buffer.write(("Windows workspace verification: " + str(error) + "\n").encode("utf-8"))
        sys.exit(125)
