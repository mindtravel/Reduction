"""The one trusted Linux/WSL supervisor: one request in, the command's exit code out.

A single JSON request arrives on stdin (the field table in
``docs/plugin/harness/command-execution.md``). The supervisor binds the approved folders
into Bubblewrap, runs ``argv`` as the sandbox's process-tree root, and lets the command's
own stdout/stderr flow straight to the host pipes. Its exit code is the command's exit
code. Nothing is written back as a text receipt.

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
import time

# The same 2 GB the system scope that starts this script is given (MemoryMax=2G).
MEMORY_LIMIT = 2 << 30
MAX_PIDS = 32
SYSTEM_ROOTS = ("/usr/bin", "/usr/lib", "/usr/lib64", "/bin", "/lib", "/lib64")
# Programs share the host's system installation, including their data and font configuration.
SHELL_ROOTS = SYSTEM_ROOTS + ("/usr/local/bin", "/usr/local/lib", "/usr/local/share", "/usr/share",
                              "/etc/fonts", "/etc/paperspecs", "/etc/texmf", "/var/lib/texmf", "/var/cache/fontconfig")
LOCAL = Path.home() / ".local"
LOCAL_TOOLS = tuple(path for path in (
    LOCAL / "bin", LOCAL / "lib/node_modules", LOCAL / "share/pnpm/global",
    *LOCAL.glob("lib/python*/site-packages"),
) if path.is_dir() and path.resolve() == path)
SHELL_PATH = f"{LOCAL}/bin:/usr/local/bin:/usr/bin:/bin"
RESERVED_TARGETS = ("/usr", "/bin", "/sbin", "/lib", "/lib64", "/proc", "/dev", "/sys", "/run", "/etc")
NETWORK_FILES = ("/etc/hosts", "/etc/resolv.conf", "/etc/nsswitch.conf", "/etc/gai.conf",
                 "/etc/services", "/etc/ssl/certs", "/etc/ssl/openssl.cnf")
REFUSED_EXIT = 125
HARD_GRACE_MS = 15_000
CARD_SOCKET = "/run/card"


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


def input_file(name, content):
    fd = os.memfd_create(name)
    with os.fdopen(os.dup(fd), "wb") as writer:
        writer.write(content.encode())
    os.lseek(fd, 0, 0)
    return fd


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
            raise PrepareError("directory_unavailable", "Sandbox directory unavailable", str(raw)) from failure
    path = Path(raw)
    try:
        resolved = path.resolve(strict=True)
    except OSError as failure:
        raise PrepareError("directory_unavailable", "Sandbox directory unavailable", str(raw)) from failure
    if not path.is_absolute() or not resolved.is_dir() or path.is_symlink() or path != resolved:
        raise PrepareError("directory_unavailable", "Sandbox directory unavailable", str(raw))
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
    for mount_target, source, writable in mounts:
        if target == mount_target or target.is_relative_to(mount_target):
            if chosen is None or len(mount_target.parts) > len(chosen[0].parts):
                chosen = (mount_target, source, writable)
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


def base_args(path=None):
    if path is None:
        path = SHELL_PATH
    bwrap = host_tool("REDUCTION_BWRAP", "bwrap", "/usr/bin/bwrap")
    return [bwrap,
            "--die-with-parent", "--new-session", "--unshare-all", "--share-net", "--unshare-user", "--disable-userns",
            "--cap-drop", "ALL", "--clearenv", "--tmpfs", "/", "--dir", "/usr", "--dev", "/dev", "--proc", "/proc",
            "--size", str(32 * 1024 * 1024), "--tmpfs", "/tmp",
            "--setenv", "HOME", "/tmp", "--setenv", "PATH", path, "--setenv", "LANG", "C.UTF-8"]


def add_system(args, roots=SHELL_ROOTS):
    for directory in LOCAL_TOOLS:
        args.extend(("--ro-bind", str(directory), str(directory)))
    # WSL and systemd-resolved can put the resolver outside the mounted directories.
    # Bind its target, without exposing the rest of /etc, /run or /mnt/wsl.
    for path in NETWORK_FILES:
        if os.path.exists(path):
            args.extend(("--ro-bind", os.path.realpath(path), path))
    for path in roots:
        real = os.path.realpath(path)
        if os.path.islink(path):
            args.extend(("--symlink", os.readlink(path), path))
        elif os.path.exists(real):
            args.extend(("--ro-bind", real, path))


def blocked_args(args, environment, descriptors):
    # Native SuperAgent command policy is read for each invocation. One immutable
    # shim plus symlinks keeps this independent of the number of blocked names.
    blocked = environment.get("DSH_SUPERAGENT_BLOCKED_COMMANDS", "").split()
    if any(not re.fullmatch(r"[A-Za-z0-9._-]+", name) or name in (".", "..", "gh", "git", "lark-cli")
           for name in blocked):
        raise PrepareError("invalid_request", "Invalid blocked command name")
    if blocked:
        shim = input_file("blocked-command",
                          "#!/bin/sh\necho 'This command is blocked in this workspace.' >&2\nexit 1\n")
        descriptors.append(shim)
        args.extend(("--dir", "/run/blocked", "--perms", "0555", "--ro-bind-data", str(shim), "/run/blocked-command"))
        for name in sorted(set(blocked)):
            args.extend(("--symlink", "../blocked-command", "/run/blocked/" + name))
        args.extend(("--setenv", "PATH", "/run/blocked:" + environment.get("PATH", SHELL_PATH)))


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
    sources = {}
    targets = set()
    folded = set()
    draft_pair = {"/workspace", "/work"}
    for entry in raw_mounts:
        if type(entry) is not dict or type(entry.get("writable")) is not bool:
            raise field("mounts", "entries need path, source and a boolean writable")
        target = sandbox_path(entry.get("path"), "mounts")
        if any(overlaps(target, path) for path in LOCAL_TOOLS):
            raise PrepareError("invalid_mount", "Workspace overlaps an installed program")
        if target == Path("/tmp") or any(target == Path(root) or target.is_relative_to(root)
                                         for root in RESERVED_TARGETS):
            raise PrepareError("invalid_mount", "Invalid workspace mount path")
        if str(target) in targets or str(target).casefold() in folded:
            raise PrepareError("invalid_mount", "Invalid workspace mount path")
        source = host_directory(entry.get("source"), "mounts")
        # A ticket without a main workspace hands the same draft folder to /workspace and
        # /work. A worker also sees its draft at its real path so $DSH_SUPERAGENT_DIR works.
        # Any other repeat would expose a folder that the request already granted.
        allowed = draft_pair | {str(source)}
        if source in sources and (sources[source] | {str(target)}) - allowed:
            raise PrepareError("invalid_mount", "Workspace mount duplicates a reserved directory")
        if any(overlaps(source, Path(os.path.realpath(root))) for root in SYSTEM_ROOTS):
            raise PrepareError("invalid_mount", "Approved mount overlaps the runtime")
        targets.add(str(target))
        folded.add(str(target).casefold())
        sources.setdefault(source, set()).add(str(target))
        mounts.append((target, source, entry["writable"]))
    access = {}
    for target, source, writable in mounts:
        access[source] = access.get(source, False) or writable
    writable_roots = [target for target, source, writable in mounts if writable]
    readonly_roots = [target for target, source, writable in mounts if not writable]
    if any(other == root or other.is_relative_to(root) for root in writable_roots for other in readonly_roots):
        raise PrepareError("invalid_mount", "A writable workspace contains a read-only mount")
    return sorted(mounts, key=lambda item: len(item[0].parts))


def request_environment(data):
    environment = data.get("environment", {})
    if type(environment) is not dict or any(
            type(key) is not str or not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", key) or
            type(value) is not str or "\0" in value for key, value in environment.items()):
        raise field("environment", "must be a name to string map")
    return {key: value for key, value in environment.items()
            if not re.search(r"KEY|PASSWORD|SECRET|TOKEN", key, re.I)}


def request_callback(data, args, environment):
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
    directory = os.path.dirname(name)
    args.extend(("--dir", "/run", "--dir", CARD_SOCKET, "--ro-bind", directory, CARD_SOCKET))
    environment["REDUCTION_CARD_SOCKET"] = CARD_SOCKET + "/" + os.path.basename(name)
    environment["REDUCTION_CARD_TOKEN"] = token


def prepare(data):
    if type(data) is not dict:
        raise field("request", "must be a JSON object")
    if type(data.get("identity")) is not str or not data.get("identity"):
        raise field("identity", "must be a non-empty string")
    timeout_ms = data.get("timeoutMs")
    if type(timeout_ms) is not int or timeout_ms <= 0:
        raise field("timeoutMs", "must be a positive integer")
    limit = data.get("outputLimitBytes")
    if type(limit) is not int or limit <= 0:
        raise field("outputLimitBytes", "must be a positive integer")
    argv = data.get("argv")
    if type(argv) is not list or not argv or any(type(item) is not str or not item for item in argv):
        raise field("argv", "must be a non-empty list of strings")
    adopt_orphans()
    verify_scope()
    mounts = request_mounts(data)
    cwd_raw = data.get("cwd")
    cwd = sandbox_path(cwd_raw, "cwd")
    chosen = deepest(cwd, mounts)
    if chosen is None:
        raise PrepareError("directory_unavailable", "Sandbox directory unavailable", str(cwd_raw))
    cwd_mount, cwd_source, _ = chosen
    host_cwd = cwd_source / cwd.relative_to(cwd_mount)
    try:
        host_cwd = host_cwd.resolve(strict=True)
    except OSError as failure:
        raise PrepareError("directory_unavailable", "Sandbox directory unavailable", str(cwd_raw)) from failure
    if not host_cwd.is_dir():
        raise PrepareError("directory_unavailable", "Sandbox directory unavailable", str(cwd_raw))
    excluded = data.get("excluded", [])
    if type(excluded) is not list:
        raise field("excluded", "must be a list")

    environment = request_environment(data)
    descriptors = []
    args = base_args()
    add_system(args)
    # A real-path mount under /tmp exposes its own folder writable, but the empty ancestor
    # tree beside it must not become a writable stand-in for private host state. The top
    # directory under /tmp becomes its own tmpfs, then read-only; the bind at the mount
    # target is a submount and stays writable.
    scaffolds = {Path("/tmp") / target.parts[2] for target, _, _ in mounts
                 if str(target).startswith("/tmp/") and len(target.parts) > 3}
    created = {"/", "/usr", "/tmp", "/dev", "/proc"}
    for target, source, writable in mounts:
        for parent in reversed(target.parents):
            path = str(parent)
            if path not in created and not any(path == str(other) or path.startswith(str(other) + "/")
                                               for other, _, _ in mounts if other != target):
                args.extend(("--tmpfs", path) if Path(path) in scaffolds else ("--dir", path))
                created.add(path)
        args.extend(("--bind" if writable else "--ro-bind", str(source), str(target)))
        created.add(str(target))
    for scaffold in sorted(scaffolds, key=lambda path: len(path.parts), reverse=True):
        args.extend(("--remount-ro", str(scaffold)))
    for raw in excluded:
        target = sandbox_path(raw, "excluded")
        chosen = deepest(target, mounts)
        if chosen is None or target == chosen[0]:
            raise PrepareError("invalid_exclusion", "Invalid workspace exclusion", str(raw))
        host = chosen[1] / target.relative_to(chosen[0])
        if host.is_dir():
            args.extend(("--tmpfs", str(target), "--remount-ro", str(target)))
        else:
            args.extend(("--ro-bind", "/dev/null", str(target)))
    if "cli" in data:
        cli = data["cli"]
        if type(cli) is not str or not cli:
            raise field("cli", "must be the reduction CLI text")
        fd = input_file("reduction-cli", cli)
        descriptors.append(fd)
        args.extend(("--dir", "/run/bin", "--perms", "0555", "--ro-bind-data", str(fd), "/run/bin/reduction"))
        environment["PATH"] = "/run/bin:" + environment.get("PATH", SHELL_PATH)
    request_callback(data, args, environment)
    for key, value in environment.items():
        args.extend(("--setenv", key, value))
    blocked_args(args, environment, descriptors)
    args.extend(("--chdir", str(cwd), "--remount-ro", "/", "--", *argv))
    return args, timeout_ms, descriptors


def stop_tree(proc):
    # Signal the command tree below Bubblewrap first; signalling Bubblewrap itself would
    # tear down the namespace before a TERM handler inside the command could run.
    for pid in reversed(tree(proc.pid)):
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
    for limit, maximum in ((resource.RLIMIT_NOFILE, 128),
                           (resource.RLIMIT_CPU, timeout_seconds), (resource.RLIMIT_AS, MEMORY_LIMIT)):
        _, hard = resource.getrlimit(limit)
        value = maximum if hard < 0 else min(maximum, hard)
        resource.setrlimit(limit, (value, value))


def launch(args, timeout_ms, descriptors):
    timeout_seconds = (timeout_ms + HARD_GRACE_MS) // 1000
    limit_resources(timeout_seconds)
    stopping = {"signal": None}

    def interrupt(signum, _frame):
        stopping["signal"] = signum

    signal.signal(signal.SIGTERM, interrupt)
    signal.signal(signal.SIGINT, interrupt)
    try:
        proc = subprocess.Popen(args, stdin=subprocess.DEVNULL, pass_fds=descriptors)
    except OSError as failure:
        raise PrepareError("runtime_unavailable", "Sandbox runtime is unavailable: " + str(failure)) from failure
    for fd in descriptors:
        os.close(fd)
    deadline = time.monotonic() + (timeout_ms + HARD_GRACE_MS) / 1000
    timed_out = False
    while proc.poll() is None:
        if stopping["signal"] is not None:
            break
        if time.monotonic() >= deadline:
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
            stop_tree(proc)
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
        args, timeout_ms, descriptors = prepare(data)
        return launch(args, timeout_ms, descriptors)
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
