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


SHELL_TOKEN = re.compile(r"[A-Za-z0-9-]{1,128}")
WORKSPACE_ALSO = "/workspace-also/"


def mount_component(target):
    """Return the single name after /workspace-also/, rejecting anything that could escape it."""
    if type(target) is not str or not target.startswith(WORKSPACE_ALSO):
        raise ValueError("Invalid workspace mount path")
    name = target[len(WORKSPACE_ALSO):]
    if not name or name in (".", "..") or any(
            character in "/\\\0" or ord(character) < 0x20 or ord(character) == 0x7f for character in name):
        raise ValueError("Invalid workspace mount path")
    if len(name.encode("utf-8")) > 255:
        raise ValueError("Invalid workspace mount path")
    return name


def overlaps(first, second):
    return first == second or first.is_relative_to(second) or second.is_relative_to(first)


def frame(data):
    """The one parser for both host frames: argv commands and the ticket Shell."""
    if not isinstance(data, dict):
        raise ValueError("Invalid workspace frame")
    if "reconcile" in data:
        return "reconcile"
    if "exitToken" in data or "outputMarker" in data:
        token = data.get("exitToken")
        if not isinstance(token, str) or not SHELL_TOKEN.fullmatch(token):
            raise ValueError("Invalid Shell control token")
        if not isinstance(data.get("command"), str) or not data["command"].strip():
            raise ValueError("Empty Shell command")
        if not isinstance(data.get("outputMarker"), str) or not data["outputMarker"]:
            raise ValueError("Invalid Shell output marker")
        timeout = data.get("timeoutSeconds", 35)
        if type(timeout) is not int or not 1 <= timeout <= 300:
            raise ValueError("Invalid Shell command deadline")
        return "shell"
    if not isinstance(data.get("argv"), list):
        raise ValueError("Unsupported Windows workspace executable")
    return "command"


def shell_environment(data, drive):
    environment = data.get("environment", {})
    if type(environment) is not dict:
        raise ValueError("Invalid execution environment")
    public = {}
    for name, value in environment.items():
        if type(name) is not str or not re.fullmatch(r"[A-Za-z_][A-Za-z_0-9]*", name) or type(value) is not str:
            raise ValueError("Invalid execution environment")
        if re.search("KEY|PASSWORD|SECRET|TOKEN", name, re.I):
            continue
        public[name] = value
    public.update(PATH=str(drive / "bin"), HOME=str(drive / "tmp"), TMP=str(drive / "tmp"),
                  TEMP=str(drive / "tmp"), PWD="/workspace",
                  GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL="NUL")
    if "DSH_SUPERAGENT_DIR" in public:
        public["DSH_SUPERAGENT_DIR"] = str(drive / "work")
    return public


def private_state(data):
    raw = data.get("stateRoot") or data.get("stagingRoot")
    root = local(raw) if raw else Path(tempfile.gettempdir(), "reduction-workspace-state")
    root.mkdir(parents=True, exist_ok=True)
    return root


def manifest_path(state, key):
    digest = identity_guid(key).hex
    return state / ("grants-" + digest + ".json")


def read_manifest(target):
    try:
        value = json.loads(target.read_text(encoding="utf-8"))
        if isinstance(value, dict) and isinstance(value.get("grants"), dict):
            return value
    except (OSError, ValueError, TypeError):
        pass
    return None


def load_manifest(state, key):
    value = read_manifest(manifest_path(state, key))
    if value is None:
        return {}
    try:
        return {Path(path): int(level) for path, level in value["grants"].items()}
    except (TypeError, ValueError):
        return {}


def write_manifest(target, workspace, grants):
    payload = json.dumps({"schema": 3, "workspace": str(workspace) if workspace is not None else None,
                          "grants": {str(path): level for path, level in grants.items()}},
                         ensure_ascii=False)
    temporary = target.with_name(target.name + "." + str(os.getpid()) + ".tmp")
    temporary.write_text(payload, encoding="utf-8")
    os.replace(temporary, target)


def save_manifest(state, key, grants):
    write_manifest(manifest_path(state, key), key, grants)


def explicit_aces(path, sid):
    output = subprocess.run([ICACLS, path], check=True, stdin=subprocess.DEVNULL,
                            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                            creationflags=NO_WINDOW).stdout.decode("utf-8", "replace")
    found = []
    for line in output.splitlines():
        if sid not in line:
            continue
        flags = set(re.findall(r"\(([A-Z]+)\)", line))
        if "I" in flags:
            continue
        found.append(flags)
    return found


def grant_entry(path, sid, writable):
    """Add one inheritable grant on a directory, or one exact grant on a file."""
    inherit = path.is_dir()
    wanted = ({"OI", "CI"} if inherit else set()) | {"M" if writable else "RX"}
    if wanted in explicit_aces(path, sid):
        return False
    mask = ("(OI)(CI)" if inherit else "") + ("M" if writable else "RX")
    acl(path, "/grant:r", "*" + sid + ":" + mask)
    return True


def grant_local(path, sid, writable):
    """Grant one object without letting the entry reach its children."""
    wanted = {"M" if writable else "RX"}
    if wanted in explicit_aces(path, sid):
        return False
    # Removing the explicit ACE also withdraws the copies descendants inherited from it.
    acl(path, "/remove:g", "*" + sid)
    acl(path, "/grant:r", "*" + sid + (":M" if writable else ":RX"))
    return True


def revoke(path, sid, recursive=False):
    if not exists(path):
        return
    try:
        acl(path, "/remove:g", "*" + sid, *(["/T"] if recursive else []))
    except subprocess.CalledProcessError:
        pass


def children(path):
    try:
        with os.scandir(path) as entries:
            return [Path(entry.path) for entry in entries]
    except OSError:
        return []


def apply_access(roots, holes, sid):
    """Grant each root without taking the inherited ACL away from a protected folder.

    A root with no protected or stricter descendant receives one inheritable ACE. When
    the root contains a protected folder, or a read-only workspace inside a writable
    one, the root only receives a non-inheriting grant and every first-level child is
    granted on its own; the branch that leads to the protected path is skipped. The
    protected folder keeps the ACL it inherited from the person's own tree, and the
    sandbox never receives an entry on it.
    """
    for root in sorted(roots, key=lambda path: len(path.parts)):
        if not exists(root):
            continue
        level = roots[root]
        writable = level >= 3
        inside = [hole for hole in holes if hole != root and within(hole, root)]
        stricter = [other for other, child_level in roots.items()
                    if other != root and within(other, root) and child_level < level]
        if not inside and not stricter:
            grant_entry(root, sid, writable)
            continue
        grant_local(root, sid, writable)
        for child in children(root):
            if any(within(hole, child) for hole in inside) or any(within(other, child) for other in stricter):
                # A nested authorized workspace is granted at its own root below.
                if child not in roots:
                    revoke(child, sid, recursive=True)
                continue
            grant_entry(child, sid, writable)


def derive_sid(helper, identity):
    try:
        sid = subprocess.check_output([helper, "--derive", identity], text=True,
                                      stdin=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                      creationflags=NO_WINDOW).strip()
    except (OSError, subprocess.CalledProcessError):
        return None
    return sid if re.fullmatch(r"S-1-15-2-(?:\d+-){6}\d+", sid) else None


def delete_profile(helper, identity):
    result = subprocess.run([helper, "--delete", identity], stdin=subprocess.DEVNULL,
                            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                            creationflags=NO_WINDOW)
    return result.returncode == 0


def reconcile(data):
    """Withdraw grants and profiles that the current settings no longer authorize.

    The manifests written by the command paths stay the only record of which folders
    received an entry. Each one is checked against the current authorization; a folder
    outside it is revoked, a downgraded folder is re-applied at its new level, and an
    identity whose workspace is gone loses its AppContainer profile.
    """
    if type(data) is not dict or type(data.get("stateRoot")) is not str:
        raise ValueError("Invalid Windows workspace reconciliation")
    state = local(data["stateRoot"])
    state.mkdir(parents=True, exist_ok=True)
    roots, holes = {}, set()
    entries = data.get("roots", [])
    if type(entries) is not list:
        raise ValueError("Invalid Windows workspace reconciliation")
    for entry in entries:
        if type(entry) is not dict or type(entry.get("path")) is not str or type(entry.get("writable")) is not bool:
            raise ValueError("Invalid Windows workspace reconciliation")
        path = local(entry["path"])
        roots[path] = 3 if entry["writable"] else 2
        excluded = entry.get("excluded", [])
        if type(excluded) is not list or any(type(raw) is not str for raw in excluded):
            raise ValueError("Invalid Windows workspace reconciliation")
        holes.update(local(raw) for raw in excluded)
    private = data.get("private", [])
    if type(private) is not list or any(type(raw) is not str for raw in private):
        raise ValueError("Invalid Windows workspace reconciliation")
    holes.update(local(raw) for raw in private)
    helper = HERE / "ReductionWorkspace.exe"
    revoked = 0
    for target in sorted(state.glob("grants-*.json")):
        value = read_manifest(target)
        if value is None:
            continue
        try:
            identity = uuid.UUID(hex=target.name[len("grants-"):-len(".json")])
        except ValueError:
            continue
        try:
            grants = {Path(path): int(level) for path, level in value["grants"].items()}
        except (TypeError, ValueError):
            continue
        try:
            workspace = local(value["workspace"]) if type(value.get("workspace")) is str else None
        except ValueError:
            workspace = None
        if workspace is None:
            workspace = next((path for path in grants if identity_guid(path) == identity), None)
        sid = derive_sid(helper, str(identity))
        if sid is None:
            continue
        remaining = {}
        for path, level in grants.items():
            if path not in roots:
                revoke(path, sid, recursive=True)
                revoked += 1
            else:
                remaining[path] = roots[path]
        if workspace is None or workspace not in roots:
            for path in remaining:
                revoke(path, sid, recursive=True)
                revoked += 1
            if delete_profile(helper, str(identity)):
                target.unlink(missing_ok=True)
            else:
                write_manifest(target, workspace, {})
            continue
        apply_access(remaining, holes, sid)
        write_manifest(target, workspace, remaining)
    return {"reconciled": revoked}


def safe_directory(path, label):
    if not exists(path) or not path.is_dir():
        raise FileNotFoundError(f"{label} is no longer available: {path}")
    return path


def _run_shell(data):
    token, marker = data["exitToken"], data["outputMarker"]
    timeout = data.get("timeoutSeconds", 35)
    managed = data.get("managedJob", False)
    if type(managed) is not bool:
        raise ValueError("Invalid managed Shell flag")
    environment = data.get("environment", {})
    if type(environment) is not dict:
        raise ValueError("Invalid execution environment")
    if environment.get("DSH_SUPERAGENT_BLOCKED_COMMANDS", "").strip():
        raise ValueError("Windows Shell with blocked applets requires a policy-aware shell")
    workspace = local(data["workspace"])
    work = local(data["work"])
    inputs = local(data["input"])
    writable = data.get("workspaceWritable", False)
    if type(writable) is not bool:
        raise ValueError("Invalid workspace access")
    # A ticket without a main workspace uses its draft folder for both /workspace and /work.
    same_draft = workspace == work
    if same_draft:
        writable = True
    if same_draft:
        roots = [
            ("workspace", work, True, data.get("excluded", [])),
            ("input", inputs, False, []),
        ]
    else:
        roots = [
            ("workspace", workspace, writable, data.get("excluded", [])),
            ("work", work, True, []),
            ("input", inputs, False, []),
        ]
    extra_mounts = data.get("mounts", [])
    if type(extra_mounts) is not list:
        raise ValueError("Invalid workspace mounts")
    granted = [(workspace, writable), (work, True)]
    seen_paths, seen_folded = set(), set()
    for mount in extra_mounts:
        if type(mount) is not dict or type(mount.get("writable")) is not bool:
            raise ValueError("Invalid workspace mount")
        target = mount.get("path")
        name = mount_component(target)
        folded = name.casefold()
        if target in seen_paths or folded in seen_folded:
            raise ValueError("Invalid workspace mount path")
        seen_paths.add(target)
        seen_folded.add(folded)
        source = local(mount["source"])
        if source in (workspace, work, inputs) or overlaps(source, inputs):
            raise ValueError("Workspace mount duplicates a reserved directory")
        granted.append((source, mount["writable"]))
        roots.append(("workspace-also/" + name, source, mount["writable"], mount.get("excluded", [])))
    access = {}
    for path, writable_root in granted:
        access[path] = access.get(path, False) or writable_root
    writable_roots = [path for path, can_write in access.items() if can_write]
    readonly_roots = [path for path, can_write in access.items() if not can_write]
    if any(other == root or other.is_relative_to(root)
           for root in writable_roots for other in readonly_roots):
        raise ValueError("A writable workspace contains a read-only mount")
    host_roots = [root for _, root, _, _ in roots]
    holes = set()
    for _, root, _, excluded in roots:
        for entry in excluded:
            if type(entry) is not dict or type(entry.get("path")) is not str or type(entry.get("directory")) is not bool:
                raise ValueError("Invalid workspace exclusion")
            relative = Path(entry["path"])
            if relative.is_absolute() or any(part in ("..", ".") for part in relative.parts) or not relative.parts:
                raise ValueError("Invalid workspace exclusion")
            holes.add(root / relative)
    private_roots = data.get("private", [])
    if type(private_roots) is not list or any(type(raw) is not str for raw in private_roots):
        raise ValueError("Invalid private roots")
    holes.update(local(raw) for raw in private_roots)
    private = local(data["privateTools"]) if data.get("privateTools") else None
    if private is not None and reachable_through_mounts(private, host_roots, holes):
        raise ValueError("Private tool state is reachable through the workspace mount")
    staging = local(data["stagingRoot"]) if data.get("stagingRoot") else None
    if staging is not None and reachable_through_mounts(staging, host_roots, holes):
        raise ValueError("Workspace mount overlaps private staging")
    for _, root, _, _ in roots:
        safe_directory(root, "Workspace folder")

    helper = HERE / "ReductionWorkspace.exe"
    uid = str(identity_guid(workspace))
    sid = subprocess.check_output([helper, "--sid", uid], text=True, creationflags=NO_WINDOW).strip()
    if not re.fullmatch(r"S-1-15-2-(?:\d+-){6}\d+", sid):
        raise RuntimeError("Invalid AppContainer identity")

    state = private_state(data)
    previous = load_manifest(state, workspace)
    persistent = {workspace: 3 if writable else 2}
    for name, root, can_write, _ in roots:
        if name.startswith("workspace-also/"):
            persistent[root] = 3 if can_write else 2
    temporary = {}
    if work != workspace:
        temporary[work] = 3
    temporary[inputs] = 2
    # A root without protected children reuses its exact ACE; a filtered root only
    # enumerates the path to a protected child, never the project body.
    apply_access({**persistent, **temporary}, holes, sid)
    for path in previous:
        if path not in persistent:
            revoke(path, sid, recursive=True)
    save_manifest(state, workspace, persistent)
    applied_temporary = [path for path in temporary if path not in persistent]
    with tempfile.TemporaryDirectory(prefix="reduction-command-") as folder:
        base = Path(folder).resolve()
        tree = base / "tree"
        tree.mkdir()
        tools = tree / "bin"
        tools.mkdir()
        for name in ("busybox.exe", "sh.exe", "bash.exe"):
            shutil.copyfile(HERE / "busybox.exe", tools / name)
        git = git_runtime()
        for src in [git, *git.parent.glob("*.dll")]:
            shutil.copyfile(src, tools / src.name)
        scratch = tree / "tmp"
        scratch.mkdir()
        script = scratch / "task"
        script.write_text("exec 1>&2\n" + data["command"] + "\n", encoding="utf-8")
        # Grant the private tree before creating junctions so propagation cannot reach a host folder.
        acl(tree, "/grant", "*" + sid + ":(OI)(CI)RX")
        acl(tools, "/grant", "*" + sid + ":(OI)(CI)RX")
        acl(scratch, "/grant", "*" + sid + ":(OI)(CI)M")
        for name, host, _, _ in roots:
            link = tree / name
            link.parent.mkdir(parents=True, exist_ok=True)
            junction(link, host)
        closed = threading.Event()
        def watch():
            os.read(0, 1)
            closed.set()
        threading.Thread(target=watch, daemon=True).start()
        sys.stderr.buffer.write((marker + "\n").encode("utf-8"))
        sys.stderr.buffer.flush()
        print("READY", flush=True)
        record = None
        try:
            try:
                with staging_drive(tree) as drive:
                    public = shell_environment(data, drive)
                    request = base / "request.json"
                    def invoke(command, at):
                        request.write_text(json.dumps(dict(cwd=str(at), argv=command,
                                                           environment=public, timeoutMs=timeout * 1000)),
                                           encoding="utf-8")
                        if closed.is_set():
                            raise InterruptedError("Workspace command authorization ended")
                        proc = subprocess.Popen([helper, "run-spec", uid, request], stdin=subprocess.PIPE,
                                                stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                                creationflags=NO_WINDOW)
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
                        receipt = json.loads(stdout)
                        if receipt.get("treeExited") is not True:
                            raise RuntimeError("Native process tree exit was not confirmed")
                        return receipt
                    record = invoke([str(drive / "bin/busybox.exe"), "sh", str(drive / "tmp/task")],
                                    drive / "workspace")
                    for stream in ("stderr", "stdout"):
                        sys.stderr.buffer.write(base64.b64decode(record[stream]))
                    sys.stderr.buffer.flush()
            finally:
                for path in applied_temporary:
                    revoke(path, sid, recursive=True)
        finally:
            observed = sorted(set(record["pids"])) if record else []
            if not observed:
                observed = [os.getpid()]
            receipt = {"supervisorLinuxPid": os.getpid(), "observedLinuxPids": observed,
                       "timedOut": bool(record and record["cancelled"])}
            print("EXIT " + token + " " + json.dumps(receipt), flush=True)
        return record


def run_shell(data):
    token = data.get("exitToken") if isinstance(data, dict) else None
    try:
        return _run_shell(data)
    except Exception as error:
        print("NOT_STARTED " + str(token) + " " + json.dumps({
            "supervisorLinuxPid": os.getpid(), "stage": "before_worker_spawn", "error": str(error)[:2048]}), flush=True)
        sys.stderr.buffer.write(("Reduction Shell: " + str(error) + "\n").encode("utf-8"))
        sys.exit(125)


def run(data):
    mode = frame(data)
    if mode == "reconcile":
        return reconcile(data["reconcile"])
    if mode == "shell":
        run_shell(data)
        return None
    from workspace_stage import GitMetadataMount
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
    env = data["environment"]
    # BusyBox standalone applets take precedence over PATH shims.
    if data["argv"][:1] == ["/bin/sh"] and env.get("DSH_SUPERAGENT_BLOCKED_COMMANDS", "").strip():
        raise PermissionError("Windows command execution with blocked applets requires a policy-aware shell")
    if not isinstance(data["timeoutMs"], int) or not 1 <= data["timeoutMs"] <= 600000:
        raise ValueError("Invalid workspace command deadline")
    argv = data["argv"]
    if not argv or argv[0] not in ("/bin/sh", "git", "reduction-verify-git"):
        raise ValueError("Unsupported Windows workspace executable")
    # The command's private staging must never be reachable through an authorized mount.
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
    verifying = argv[0] == "reduction-verify-git"
    helper = HERE / "ReductionWorkspace.exe"
    identity = local(data["identity"]) if data.get("identity") else cwd
    uid = str(identity_guid(identity))
    sid = subprocess.check_output([helper, "--sid", uid], text=True, creationflags=NO_WINDOW).strip()
    if not re.fullmatch(r"S-1-15-2-(?:\d+-){6}\d+", sid):
        raise RuntimeError("Invalid AppContainer identity")
    for root in roots:
        safe_directory(root, "Workspace folder")
    levels = {root: 3 if writable else 2 for root, writable in roots.items()}
    # Git verification copies sparse metadata into the private tree and never lets the
    # sandbox open a host folder, so it must not touch or enumerate the person's folders.
    state = None
    previous = {}
    if not verifying:
        state = private_state(data) if (data.get("stateRoot") or data.get("stagingRoot")) else None
        previous = load_manifest(state, identity) if state is not None else {}
        apply_access(levels, holes, sid)
        if state is not None:
            for path in previous:
                if path not in levels:
                    revoke(path, sid, recursive=True)
            save_manifest(state, identity, levels)
    with tempfile.TemporaryDirectory(prefix="reduction-command-", dir=parent) as folder:
        base = Path(folder).resolve()
        tree = base / "tree"
        tree.mkdir()
        tools = tree / "bin"
        tools.mkdir()
        if not verifying:
            for name in ("busybox.exe", "sh.exe", "bash.exe"):
                shutil.copyfile(HERE / "busybox.exe", tools / name)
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
        if verifying:
            for index, (host, writable) in enumerate(roots.items()):
                stage = tree / ("mount-" + str(index))
                mounts[host] = GitMetadataMount(host, stage, writable,
                                                {p for p in metadata_holes if p != host and p.is_relative_to(host)},
                                                check)
                acl(stage, "/grant", "*" + sid + ":(OI)(CI)M")
        else:
            for index, (host, writable) in enumerate(roots.items()):
                junction(tree / ("mount-" + str(index)), host)
        with staging_drive(tree) as drive:
            def mapped(value):
                p = Path(value)
                matches = [host for host in mounts if p.is_relative_to(host)] if verifying else [
                    host for host in roots if p.is_relative_to(host)]
                if not matches:
                    return value
                host = max(matches, key=lambda root: len(root.parts))
                names = list(mounts if verifying else roots)
                index = names.index(host)
                relative = p.relative_to(host)
                return str(drive / ("mount-" + str(index)) / relative) if relative.parts else str(
                    drive / ("mount-" + str(index)))

            def invoke(command, at):
                request = base / "request.json"
                request.write_text(json.dumps(dict(cwd=str(at), argv=command,
                                                   environment=public, timeoutMs=data["timeoutMs"])), encoding="utf-8")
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

            command_env = {} if verifying else env
            public = {name: mapped(value) for name, value in command_env.items()
                      if re.fullmatch(r"[A-Za-z_][A-Za-z_0-9]*", name) and
                      not re.search("KEY|PASSWORD|SECRET|TOKEN", name, re.I)}
            public.update(PATH=str(drive / "bin"), HOME=str(drive / "tmp"), TMP=str(drive / "tmp"),
                          TEMP=str(drive / "tmp"), GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL="NUL")
            work = Path(mapped(str(cwd)))
            git_exe = str(drive / "bin" / git.name)
            if verifying:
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
            else:
                program = [str(drive / "bin/busybox.exe"), "sh"] if argv[0] == "/bin/sh" else [git_exe]
                arguments = [mapped(value) if Path(value).drive else value for value in argv[1:]]
                record = invoke(program + arguments, work)
            return record


if __name__ == "__main__":
    try:
        result = run(json.loads(sys.stdin.buffer.readline().decode("utf-8")))
        if result is not None:
            print(json.dumps(result))
    except Exception as error:
        sys.stderr.buffer.write(("Windows workspace command: " + str(error) + "\n").encode("utf-8"))
        sys.exit(125)
