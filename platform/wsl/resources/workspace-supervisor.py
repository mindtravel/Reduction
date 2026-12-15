"""The one trusted Linux/WSL supervisor: one request in, the command's exit code out.

A single JSON request arrives on stdin (the field table in
``docs/plugin/harness/command-execution.md``). The supervisor binds the whole host
filesystem read-only and overlays the approved writable folders (and an independent
writable mount for a protected ``.git``), or runs directly as the user when the
primary workspace is full-permission. The command's own stdout/stderr flow straight
to the host pipes and its exit code is the command's exit code. Nothing is written
back as a text receipt.

If the sandbox cannot be prepared, no command runs: the supervisor exits 125 and writes
exactly one line of JSON on stderr, ``{"stage":"prepare","code":...,"message":...,"path":...}``.
"""
import ctypes
import json
import os
from pathlib import Path
import re
import resource
import select
import shutil
import signal
import stat
import subprocess
import sys
import tempfile
import time

# The same 2 GB the system scope that starts this script is given (MemoryMax=2G).
MEMORY_LIMIT = 2 << 30
MAX_PIDS = 32
SHELL_PATH = os.environ.get("PATH") or "/usr/local/bin:/usr/bin:/bin"
RESERVED_TARGETS = ("/usr", "/bin", "/sbin", "/lib", "/lib64", "/proc", "/dev", "/sys", "/run", "/etc")
REFUSED_EXIT = 125
HARD_GRACE_MS = 15_000


class PrepareError(Exception):
    """A refusal the host must read as "the command never started"."""

    def __init__(self, code, message, path=None):
        super().__init__(message)
        self.code = code
        self.message = message
        self.path = path


def field(name, what):
    return PrepareError("invalid_request", "Request field " + name + " " + what)


def host_tool(variable, name, fallback=None):
    configured = os.environ.get(variable)
    if configured:
        return configured
    found = shutil.which(name)
    if found:
        return found
    if fallback and os.path.isabs(fallback) and os.path.exists(fallback):
        return fallback
    raise PrepareError("runtime_unavailable", name + " is unavailable; set " + variable)


def host_directory(raw, name):
    """Resolve an approved host folder, keeping the original text for a refusal."""
    if type(raw) is not str or not raw:
        raise field(name, "must be a non-empty path")
    if not os.path.isabs(raw):
        try:
            raw = subprocess.check_output(
                [host_tool("REDUCTION_WSLPATH", "wslpath", "/usr/bin/wslpath"), "-a", raw],
                text=True, stderr=subprocess.DEVNULL
            ).rstrip("\n")
        except (OSError, subprocess.CalledProcessError) as failure:
            raise PrepareError("folder_missing", "Workspace folder is no longer available: " + str(raw), str(raw)) from failure
    path = Path(raw)
    try:
        resolved = path.resolve(strict=True)
    except OSError as failure:
        raise PrepareError("folder_missing", "Workspace folder is no longer available: " + str(raw), str(raw)) from failure
    if not path.is_absolute() or not resolved.is_dir() or path.is_symlink() or path != resolved:
        raise PrepareError("folder_missing", "Workspace folder is no longer available: " + str(raw), str(raw))
    return resolved


def sandbox_path(raw, name="mount"):
    """A normalized absolute path inside the sandbox namespace."""
    if type(raw) is not str or not raw.startswith("/"):
        raise field(name, "must be an absolute sandbox path")
    if any(ord(character) < 0x20 or ord(character) == 0x7f for character in raw):
        raise field(name, "contains a control character")
    if raw == "/" or "//" in raw or raw.endswith("/") or any(part in (".", "..") for part in raw.split("/")):
        raise field(name, "is not a normalized sandbox path")
    if len(raw.encode("utf-8")) > 4096:
        raise field(name, "is too long")
    return Path(raw)


def overlaps(first, second):
    return first == second or first.is_relative_to(second) or second.is_relative_to(first)


def deepest(target, mounts):
    chosen = None
    for mount_target, source, writable, protect in mounts:
        if target == mount_target or target.is_relative_to(mount_target):
            if chosen is None or len(mount_target.parts) > len(chosen[0].parts):
                chosen = (mount_target, source, writable, protect)
    return chosen


def children(pid):
    try:
        return [int(value) for value in Path(f"/proc/{pid}/task/{pid}/children").read_text().split()]
    except (FileNotFoundError, ProcessLookupError):
        return []


def tree(pid):
    result = []
    for child in children(pid):
        result.extend(tree(child))
        result.append(child)
    return result


def reap():
    while True:
        try:
            pid, _ = os.waitpid(-1, os.WNOHANG)
            if not pid:
                return
        except ChildProcessError:
            return


def adopt_orphans():
    if os.getuid() == 0:
        raise PrepareError("subreaper_unavailable", "An unprivileged worker identity is required")
    if ctypes.CDLL(None, use_errno=True).prctl(36, 1, 0, 0, 0) != 0:
        raise PrepareError("subreaper_unavailable", "Cannot adopt sandbox descendants")


def base_args():
    bwrap = host_tool("REDUCTION_BWRAP", "bwrap", "/usr/bin/bwrap")
    return [bwrap,
            "--die-with-parent", "--new-session", "--unshare-all", "--share-net", "--unshare-user", "--disable-userns",
            "--cap-drop", "ALL", "--clearenv", "--ro-bind", "/", "/", "--dev", "/dev", "--proc", "/proc"]


def verify_scope():
    try:
        group = next(line.strip().split(":", 2)[2] for line in Path("/proc/self/cgroup").read_text().splitlines()
                     if line.startswith("0::"))
        scope = Path("/sys/fs/cgroup") / group.lstrip("/")
        for name, limit in (("pids.max", MAX_PIDS), ("memory.max", MEMORY_LIMIT)):
            value = (scope / name).read_text().strip()
            if value == "max" or int(value) > limit:
                raise PrepareError("scope_limit_missing", "Worker cgroup limit missing: " + name)
    except PrepareError:
        raise
    except (OSError, StopIteration, ValueError) as failure:
        raise PrepareError("scope_limit_missing", "Worker cgroup limit is unreadable") from failure


def request_mounts(data):
    raw_mounts = data.get("mounts")
    if type(raw_mounts) is not list or not raw_mounts:
        raise field("mounts", "must be a non-empty list")
    mounts = []
    sources = set()
    targets = set()
    folded = set()
    for entry in raw_mounts:
        if type(entry) is not dict or type(entry.get("writable")) is not bool:
            raise field("mounts", "entries need path, source and a boolean writable")
        protect = entry.get("protectGit", True)
        if type(protect) is not bool:
            raise field("mounts", "protectGit must be a boolean")
        target = sandbox_path(entry.get("path"), "mounts")
        if target == Path("/tmp") or any(target == Path(root) or target.is_relative_to(root)
                                         for root in RESERVED_TARGETS):
            raise PrepareError("invalid_mount", "Invalid workspace mount path")
        if str(target) in targets or str(target).casefold() in folded:
            raise PrepareError("invalid_mount", "Invalid workspace mount path")
        source = host_directory(entry.get("source"), "mounts")
        if source in sources:
            raise PrepareError("invalid_mount", "Workspace mount duplicates a reserved directory")
        if not target.exists():
            raise PrepareError("invalid_mount", "Workspace mount target is missing: " + str(target), str(target))
        targets.add(str(target))
        folded.add(str(target).casefold())
        sources.add(source)
        mounts.append((target, source, entry["writable"], protect))
    return sorted(mounts, key=lambda item: len(item[0].parts))


def request_environment(data):
    environment = data.get("environment", {})
    if type(environment) is not dict or any(
            type(key) is not str or not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", key) or
            type(value) is not str or "\0" in value for key, value in environment.items()):
        raise field("environment", "must be a name to string map")
    return {key: value for key, value in environment.items()
            if not re.search(r"KEY|PASSWORD|SECRET|TOKEN", key, re.I)}


def request_callback(data, environment):
    callback = data.get("callback")
    if callback is None:
        return
    if type(callback) is not dict or callback.get("kind") != "socket":
        raise field("callback", "must be a socket callback")
    name = callback.get("name")
    token = callback.get("token")
    if type(name) is not str or not os.path.isabs(name):
        raise field("callback", "needs an absolute socket path")
    if type(token) is not str or not re.fullmatch(r"[A-Za-z0-9-]{1,128}", token):
        raise field("callback", "needs a one-time token")
    try:
        if not stat.S_ISSOCK(os.stat(name).st_mode):
            raise OSError("not a socket")
    except OSError as failure:
        raise PrepareError("callback_unavailable", "Card callback socket is unavailable", name) from failure
    environment["REDUCTION_CARD_SOCKET"] = name
    environment["REDUCTION_CARD_TOKEN"] = token


def scratch_path(data, mounts):
    raw = data.get("scratch")
    if raw is None:
        return None, None
    if type(raw) is not str or not raw.startswith("/"):
        raise field("scratch", "must be an absolute path")
    if any(ord(character) < 0x20 or ord(character) == 0x7f for character in raw):
        raise field("scratch", "contains a control character")
    requested = Path(raw)
    if ".." in requested.parts or "." in raw.split("/"):
        raise field("scratch", "is not a normalized path")
    containing = [(target, source) for target, source, writable, _ in mounts
                  if writable and (requested == source or requested.is_relative_to(source))]
    if not containing:
        raise PrepareError("invalid_request", "The command scratch folder is not writable", raw)
    target, source = max(containing, key=lambda item: len(item[1].parts))
    try:
        resolved = requested.resolve(strict=False)
    except OSError as failure:
        raise PrepareError("invalid_request", "The command scratch folder is unavailable", raw) from failure
    if resolved != source and not resolved.is_relative_to(source):
        raise PrepareError("invalid_request", "The command scratch folder is not writable", raw)
    try:
        resolved.mkdir(parents=True, exist_ok=True)
    except OSError as failure:
        raise PrepareError("invalid_request", "The command scratch folder is unavailable", raw) from failure
    if not resolved.is_dir():
        raise PrepareError("invalid_request", "The command scratch folder is unavailable", raw)
    return resolved, target / resolved.relative_to(source)


def remove_path(path):
    try:
        if path.is_dir() and not path.is_symlink():
            shutil.rmtree(path, ignore_errors=True)
        else:
            path.unlink(missing_ok=True)
    except OSError:
        pass


def prepare(data):
    if type(data) is not dict:
        raise field("request", "must be a JSON object")
    if type(data.get("identity")) is not str or not data.get("identity"):
        raise field("identity", "must be a non-empty string")
    timeout_ms = data.get("timeoutMs")
    if timeout_ms is not None and (type(timeout_ms) is not int or timeout_ms <= 0):
        raise field("timeoutMs", "must be a positive integer")
    limit = data.get("outputLimitBytes")
    if type(limit) is not int or limit <= 0:
        raise field("outputLimitBytes", "must be a positive integer")
    argv = data.get("argv")
    if type(argv) is not list or not argv or any(type(item) is not str or not item for item in argv):
        raise field("argv", "must be a non-empty list of strings")
    unrestricted = data.get("unrestricted", False)
    if type(unrestricted) is not bool:
        raise field("unrestricted", "must be a boolean")
    adopt_orphans()
    verify_scope()
    mounts = request_mounts(data)
    cwd_raw = data.get("cwd")
    cwd = sandbox_path(cwd_raw, "cwd")
    chosen = deepest(cwd, mounts)
    if chosen is None:
        raise PrepareError("folder_missing", "Workspace folder is no longer available: " + str(cwd_raw), str(cwd_raw))
    cwd_mount, cwd_source, _, _ = chosen
    host_cwd = cwd_source / cwd.relative_to(cwd_mount)
    try:
        host_cwd = host_cwd.resolve(strict=True)
    except OSError as failure:
        raise PrepareError("folder_missing", "Workspace folder is no longer available: " + str(cwd_raw), str(cwd_raw)) from failure
    if not host_cwd.is_dir():
        raise PrepareError("folder_missing", "Workspace folder is no longer available: " + str(cwd_raw), str(cwd_raw))
    excluded = data.get("excluded", [])
    if type(excluded) is not list:
        raise field("excluded", "must be a list")
    hidden_raw = data.get("hidden", [])
    if type(hidden_raw) is not list:
        raise field("hidden", "must be a list")
    hidden = []
    for raw in hidden_raw:
        target = sandbox_path(raw, "hidden")
        if target not in hidden:
            hidden.append(target)

    environment = request_environment(data)
    scratch_host, scratch_sandbox = scratch_path(data, mounts)
    home = str(scratch_sandbox) if scratch_sandbox is not None else "/tmp"
    environment.setdefault("PATH", SHELL_PATH)
    environment["HOME"] = home
    environment["TMP"] = environment["TMPDIR"] = home
    environment.setdefault("LANG", "C.UTF-8")
    cleanup = []
    if "cli" in data:
        cli = data["cli"]
        if type(cli) is not str or not cli:
            raise field("cli", "must be the reduction CLI text")
        if scratch_host is None or scratch_sandbox is None:
            raise PrepareError("invalid_request", "The reduction CLI needs a writable scratch")
        bin_host = scratch_host / (".bin-" + str(os.getpid()))
        bin_host.mkdir(parents=True, exist_ok=True)
        program = bin_host / "reduction"
        program.write_text(cli, encoding="utf-8")
        program.chmod(0o755)
        cleanup.append(bin_host)
        environment["PATH"] = str(scratch_sandbox / bin_host.name) + ":" + environment["PATH"]
    blocked = environment.get("DSH_SUPERAGENT_BLOCKED_COMMANDS", "").split()
    if any(not re.fullmatch(r"[A-Za-z0-9._-]+", name) or name in (".", "..", "gh", "git", "lark-cli")
           for name in blocked):
        raise PrepareError("invalid_request", "Invalid blocked command name")
    if blocked:
        if scratch_host is None or scratch_sandbox is None:
            raise PrepareError("invalid_request", "Blocked commands need a writable scratch")
        shim_host = scratch_host / (".blocked-" + str(os.getpid()))
        shim_host.mkdir(parents=True, exist_ok=True)
        script = shim_host / "blocked-command"
        script.write_text("#!/bin/sh\necho 'This command is blocked in this workspace.' >&2\nexit 1\n", encoding="utf-8")
        script.chmod(0o555)
        for name in sorted(set(blocked)):
            os.symlink("blocked-command", shim_host / name)
        cleanup.append(shim_host)
        environment["PATH"] = str(scratch_sandbox / shim_host.name) + ":" + environment["PATH"]
    request_callback(data, environment)

    if unrestricted:
        return {"argv": argv, "cwd": str(host_cwd), "env": environment, "timeout_ms": timeout_ms,
                "descriptors": [], "cleanup": cleanup, "unrestricted": True}

    args = base_args()
    # Apply every mount, read-only overlay, and hidden mask in path-depth order. A hidden parent
    # is masked before a task mount below it, so only the task's own folders reappear; a hidden
    # child inside a mounted workspace is masked after its parent. At the same path an overlay
    # comes first and a hidden mask wins; active task mounts are never hidden.
    operations = []
    mount_paths = set()
    for target, source, writable, protect in mounts:
        mount_paths.add(str(target))
        mount_paths.add(str(source))
        operations.append((len(target.parts), 1,
                           ["--bind" if writable else "--ro-bind", str(source), str(target)]))
        if writable and protect:
            git_host = source / ".git"
            if git_host.is_dir() and not git_host.is_symlink():
                git_target = target / ".git"
                operations.append((len(git_target.parts), 1,
                                   ["--bind", str(git_host), str(git_target)]))
    targets = {str(target) for target, _, _, _ in mounts}
    for raw in excluded:
        target = sandbox_path(raw, "excluded")
        if str(target) in targets:
            continue
        chosen = deepest(target, mounts)
        if chosen is None:
            continue
        mount_target, source, writable, _ = chosen
        if not writable or target == mount_target:
            continue
        host = source / target.relative_to(mount_target)
        if host.exists():
            operations.append((len(target.parts), 2, ["--ro-bind", str(host.resolve()), str(target)]))
        else:
            operations.append((len(target.parts), 2, ["--ro-bind", "/dev/null", str(target)]))
    remount_read_only = []
    empty_file = None
    hidden_directories = set()
    for target in sorted(hidden, key=lambda path: len(path.parts)):
        if str(target) in mount_paths:
            continue
        try:
            is_directory = stat.S_ISDIR(os.lstat(target).st_mode)
        except OSError:
            continue
        covered = any(target != ancestor and target.is_relative_to(ancestor) and
                      not any(target == mount or target.is_relative_to(mount) and mount.is_relative_to(ancestor)
                              for mount in (Path(raw) for raw in mount_paths))
                      for ancestor in hidden_directories)
        if covered:
            continue
        if is_directory:
            hidden_directories.add(target)
            operations.append((len(target.parts), 3, ["--tmpfs", str(target)]))
            remount_read_only.append(target)
        else:
            if empty_file is None:
                descriptor, empty_file = tempfile.mkstemp(prefix="reduction-hidden-")
                os.close(descriptor)
                cleanup.append(Path(empty_file))
            operations.append((len(target.parts), 3, ["--ro-bind", empty_file, str(target)]))
    for _, _, operation in sorted(operations, key=lambda item: (item[0], item[1])):
        args.extend(operation)
    for target in sorted(remount_read_only, key=lambda path: len(path.parts), reverse=True):
        args.extend(("--remount-ro", str(target)))
    for key, value in environment.items():
        args.extend(("--setenv", key, value))
    args.extend(("--chdir", str(cwd), "--remount-ro", "/", "--", *argv))
    return {"argv": args, "cwd": None, "env": None, "timeout_ms": timeout_ms,
            "descriptors": [], "cleanup": cleanup, "unrestricted": False}


def stop_tree(proc, include_root=False):
    # Signal the command tree below Bubblewrap first; signalling Bubblewrap itself would
    # tear down the namespace before a TERM handler inside the command could run.
    targets = list(reversed(tree(proc.pid)))
    if include_root:
        targets.insert(0, proc.pid)
    for pid in targets:
        try:
            os.kill(pid, signal.SIGTERM)
        except ProcessLookupError:
            pass
    grace = time.monotonic() + 2
    # Wait for the command tree: a TERM handler that needs a moment (or a child that
    # Bubblewrap already orphaned) still gets its grace before SIGKILL.
    while time.monotonic() < grace and (proc.poll() is None or tree(proc.pid)):
        time.sleep(.02)
    for pid in tree(os.getpid()):
        try:
            os.kill(pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
    try:
        proc.kill()
    except ProcessLookupError:
        pass
    proc.wait()
    end = time.monotonic() + 8
    while True:
        reap()
        remaining = tree(os.getpid())
        if not remaining:
            return
        for pid in remaining:
            try:
                os.kill(pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
        if time.monotonic() > end:
            raise RuntimeError("Owned command process tree did not exit")
        time.sleep(.01)


def limit_resources(timeout_seconds):
    # Resource limits are inherited only by this process and the isolated children it owns.
    limits = [(resource.RLIMIT_NOFILE, 128), (resource.RLIMIT_AS, MEMORY_LIMIT)]
    if timeout_seconds is not None:
        limits.append((resource.RLIMIT_CPU, timeout_seconds))
    for limit, maximum in limits:
        _, hard = resource.getrlimit(limit)
        value = maximum if hard < 0 else min(maximum, hard)
        resource.setrlimit(limit, (value, value))


def launch(prepared):
    timeout_ms = prepared["timeout_ms"]
    descriptors = prepared["descriptors"]
    timeout_seconds = None if timeout_ms is None else (timeout_ms + HARD_GRACE_MS) // 1000
    limit_resources(timeout_seconds)
    stopping = {"signal": None}

    def interrupt(signum, _frame):
        stopping["signal"] = signum

    signal.signal(signal.SIGTERM, interrupt)
    signal.signal(signal.SIGINT, interrupt)
    try:
        try:
            if prepared["unrestricted"]:
                proc = subprocess.Popen(prepared["argv"], stdin=subprocess.DEVNULL,
                                        cwd=prepared["cwd"], env=prepared["env"])
            else:
                proc = subprocess.Popen(prepared["argv"], stdin=subprocess.DEVNULL, pass_fds=descriptors)
        except OSError as failure:
            raise PrepareError("runtime_unavailable", "Sandbox runtime is unavailable: " + str(failure)) from failure
        for fd in descriptors:
            os.close(fd)
        descriptors = []
        deadline = None if timeout_ms is None else time.monotonic() + (timeout_ms + HARD_GRACE_MS) / 1000
        timed_out = False
        while proc.poll() is None:
            if stopping["signal"] is not None:
                break
            if deadline is not None and time.monotonic() >= deadline:
                timed_out = True
                break
            # The host stops a command by closing the request pipe (or signalling this process).
            # Either one ends the command tree the same graceful way; there is no text receipt.
            ready, _, _ = select.select([0], [], [], 0.05)
            if ready and not os.read(0, 4096):
                stopping["signal"] = signal.SIGTERM
                break
        if proc.poll() is None:
            try:
                stop_tree(proc, include_root=prepared["unrestricted"])
            except RuntimeError:
                # The command ran; this is not a prepare refusal. Host sees an unconfirmed exit.
                return REFUSED_EXIT
        else:
            reap()
        if timed_out:
            return 124
        if stopping["signal"] is not None:
            return 128 + stopping["signal"]
        code = proc.returncode
        return code if code >= 0 else 128 - code
    finally:
        for fd in descriptors:
            try:
                os.close(fd)
            except OSError:
                pass
        for path in prepared["cleanup"]:
            remove_path(path)


def read_request():
    raw = sys.stdin.buffer.readline()
    if not raw:
        raise field("request", "is missing")
    try:
        return json.loads(raw)
    except (ValueError, UnicodeDecodeError) as failure:
        raise PrepareError("invalid_request", "Request is not valid JSON") from failure


def main():
    try:
        data = read_request()
        prepared = prepare(data)
        return launch(prepared)
    except PrepareError as failure:
        record = {"stage": "prepare", "code": failure.code, "message": failure.message}
        if failure.path is not None:
            record["path"] = failure.path
        sys.stderr.buffer.write((json.dumps(record, ensure_ascii=False, separators=(",", ":")) + "\n").encode())
        sys.stderr.buffer.flush()
        return REFUSED_EXIT
    except (OSError, ValueError, RuntimeError, EOFError) as failure:
        record = {"stage": "prepare", "code": "prepare_failed", "message": str(failure)}
        sys.stderr.buffer.write((json.dumps(record, ensure_ascii=False, separators=(",", ":")) + "\n").encode())
        sys.stderr.buffer.flush()
        return REFUSED_EXIT


if __name__ == "__main__":
    sys.exit(main())
