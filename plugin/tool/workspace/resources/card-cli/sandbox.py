"""Trusted supervisor. User text becomes a file in a fresh, disconnected Bubblewrap namespace."""
import ctypes
import json
import os
from pathlib import Path
import resource
import re
import select
import shlex
import shutil
import signal
import subprocess
import sys
import time

# The same 2 GB the scope that starts this script is given (MemoryMax=2G).
MEMORY_LIMIT = 2 << 30


def input_file(name, content):
    fd = os.memfd_create(name)
    with os.fdopen(os.dup(fd), "wb") as writer:
        writer.write(content.encode())
    os.lseek(fd, 0, 0)
    return fd

class UnavailableDirectory(ValueError):
    def __init__(self, field):
        super().__init__("Sandbox directory unavailable")
        self.field = field


def host_tool(variable, name):
    configured = os.environ.get(variable)
    if configured:
        return configured
    found = shutil.which(name)
    if found:
        return found
    raise RuntimeError(name + " is unavailable; set " + variable + " to its executable path")


def host_directory(raw, field="mount"):
    if not os.path.isabs(raw):
        raw = subprocess.check_output([host_tool("REDUCTION_WSLPATH", "wslpath"), "-a", raw], text=True).rstrip("\n")
    path = Path(raw)
    if not path.is_absolute() or not path.is_dir() or path.is_symlink():
        raise UnavailableDirectory(field)
    return path.resolve(strict=True)

def hidden_from_mount(path, source, excluded):
    """True when the mount rooted at source does not expose path."""
    try:
        relative = path.relative_to(source)
    except ValueError:
        return True
    if not relative.parts:
        return False
    for entry in excluded:
        try:
            entry_path = Path(entry["path"])
        except (KeyError, TypeError):
            continue
        if relative == entry_path or relative.is_relative_to(entry_path):
            return True
    return False


def children(pid):
    try:
        return [int(value) for value in Path(f"/proc/{pid}/task/{pid}/children").read_text().split()]
    except FileNotFoundError:
        return []

def observe_tree(pid, observed):
    for child in children(pid):
        if len(observed) >= 128:
            return
        observed.add(child)
        observe_tree(child, observed)

def reap_children():
    # Exiting Bubblewrap and PID-namespace init can orphan processes to this subreaper.
    deadline = time.monotonic() + 8
    while True:
        for pid in children(os.getpid()):
            try:
                os.kill(pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
        try:
            while os.waitpid(-1, os.WNOHANG)[0]:
                pass
        except ChildProcessError:
            return
        if time.monotonic() >= deadline:
            raise RuntimeError("Owned shell process tree did not exit")
        time.sleep(0.01)

def prepare(initial):
    if os.getuid() == 0:
        raise RuntimeError("An unprivileged Linux account is required for per-user process limits")
    if ctypes.CDLL(None, use_errno=True).prctl(36, 1, 0, 0, 0) != 0:
        raise OSError(ctypes.get_errno(), "Cannot adopt orphaned sandbox descendants")
    wrapper = host_tool("REDUCTION_BWRAP", "bwrap")
    if not os.access(wrapper, os.X_OK):
        raise RuntimeError("Bubblewrap is unavailable")
    inputs = host_directory(initial["input"], "input")
    work = host_directory(initial["work"], "work")
    workspace = host_directory(initial["workspace"], "workspace") if "workspace" in initial else inputs
    writable = initial.get("workspaceWritable", False)
    timeout = initial.get("timeoutSeconds", 35)
    managed_job = initial.get("managedJob", False)
    native_work = initial.get("nativeWork", False)
    if type(native_work) is not bool or type(managed_job) is not bool:
        raise ValueError("Invalid native working-directory mode")
    if type(writable) is not bool or type(timeout) is not int or not 1 <= timeout <= 300:
        raise ValueError("Invalid workspace access or command timeout")
    git_available = initial.get("gitAvailable", True)
    if type(git_available) is not bool:
        raise ValueError("Invalid Git availability")
    if writable and workspace == inputs:
        raise ValueError("Frozen inputs cannot be writable")
    if native_work:
        private_tools = host_directory(initial["privateTools"], "privateTools")
        if inputs.parent != private_tools or not inputs.name.startswith(".shell-input-") or \
                private_tools == work or private_tools.is_relative_to(work) or work.is_relative_to(private_tools):
            raise ValueError("Private tool state overlaps the execution root")
    elif inputs.parent != work.parent or not inputs.name.startswith(".shell-input-") or work.name != "shell":
        raise ValueError("Invalid ticket mount points")
    environment = initial.get("environment", {})
    if type(environment) is not dict or any(type(k) is not str or not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", k) or
            type(v) is not str or "\0" in v for k, v in environment.items()):
        raise ValueError("Invalid execution environment")
    environment = {k: v for k, v in environment.items() if not re.search(r"KEY|PASSWORD|SECRET|TOKEN", k, re.I)}
    if native_work and "DSH_SUPERAGENT_DIR" in environment:
        ticket_directory = host_directory(environment["DSH_SUPERAGENT_DIR"], "DSH_SUPERAGENT_DIR")
        if ticket_directory != work:
            raise ValueError("Ticket environment directory differs from the execution root")
        environment["DSH_SUPERAGENT_DIR"] = str(work)
    script = input_file("task", initial["command"])
    descriptors = [script]
    args = [wrapper, "--die-with-parent", "--new-session", "--unshare-all", "--unshare-user", "--disable-userns",
            "--cap-drop", "ALL", "--clearenv", "--tmpfs", "/", "--dir", "/usr",
            "--setenv", "HOME", "/tmp", "--setenv", "PATH", "/run/bin:/usr/bin:/bin",
            "--setenv", "LANG", "C.UTF-8", "--dev", "/dev", "--proc", "/proc",
            "--size", str(32 * 1024 * 1024), "--tmpfs", "/tmp",
            "--ro-bind", str(inputs), "/input",
            "--bind" if writable else "--ro-bind", str(workspace), "/workspace",
            "--bind", str(work), "/work"]
    native_scaffold = None
    if native_work:
        # /tmp remains useful scratch space. The sparse ancestor tree leading to
        # the real execution mount is separate and read-only, so sibling host
        # state cannot acquire misleading writable shadow files in that tree.
        if work.is_relative_to(Path("/tmp")) and len(work.parts) > 3:
            native_scaffold = Path("/tmp") / work.parts[2]
        for parent in reversed(work.parents):
            if parent != Path("/"):
                args.extend(("--tmpfs" if parent == native_scaffold else "--dir", str(parent)))
        args.extend(("--bind", str(work), str(work)))
    # Work that may write the user's folder starts in it; otherwise it starts in its own draft folder.
    args.extend(("--chdir", ("/workspace" if writable else str(work)) if native_work else "/work"))
    for key, value in environment.items():
        args.extend(("--setenv", key, value))
    # Native SuperAgent command policy is read for each invocation. One immutable
    # shim plus symlinks keeps this independent of the number of blocked names.
    blocked = environment.get("DSH_SUPERAGENT_BLOCKED_COMMANDS", "").split() if native_work else []
    if any(not re.fullmatch(r"[A-Za-z0-9._-]+", name) or name in (".", "..", "gh", "git", "lark-cli") for name in blocked):
        raise ValueError("Invalid blocked command name")
    if blocked:
        shim = input_file("blocked-command", "#!/bin/sh\necho 'This command is blocked in this workspace.' >&2\nexit 1\n")
        descriptors.append(shim)
        args.extend(("--dir", "/run/blocked", "--perms", "0555", "--ro-bind-data", str(shim), "/run/blocked-command"))
        for name in sorted(set(blocked)):
            args.extend(("--symlink", "../blocked-command", "/run/blocked/" + name))
        args.extend(("--setenv", "PATH", "/run/blocked:" + environment.get("PATH", "/run/bin:/usr/bin:/bin")))
    for entry in initial.get("excluded", []):
        relative = Path(entry["path"])
        if relative.is_absolute() or any(part in ("..", ".") for part in relative.parts) or not relative.parts:
            raise ValueError("Invalid workspace exclusion")
        target = str(Path("/workspace") / relative)
        if entry["directory"]:
            args.extend(("--tmpfs", target, "--remount-ro", target))
        else:
            args.extend(("--ro-bind", "/dev/null", target))
    # Additional authorized roots carry their own writable flag and exclusions. The bound
    # workspace stays at /workspace; each extra root gets its own namespace path.
    extra_mounts = initial.get("mounts", [])
    if type(extra_mounts) is not list:
        raise ValueError("Invalid workspace mounts")
    exposed = [(workspace, initial.get("excluded", []))]
    if extra_mounts:
        args.extend(("--dir", "/workspace-roots"))
        seen = set()
        for mount in extra_mounts:
            if type(mount) is not dict or type(mount.get("writable")) is not bool:
                raise ValueError("Invalid workspace mount")
            target = mount.get("path")
            if type(target) is not str or not re.fullmatch(r"/workspace-roots/[0-9]+", target) or target in seen:
                raise ValueError("Invalid workspace mount path")
            seen.add(target)
            source = host_directory(mount["source"], "mounts")
            if source in (inputs, work, workspace):
                raise ValueError("Workspace mount duplicates a reserved directory")
            exposed.append((source, mount.get("excluded", [])))
            args.extend(("--bind" if mount["writable"] else "--ro-bind", str(source), target))
            for entry in mount.get("excluded", []):
                relative = Path(entry["path"])
                if relative.is_absolute() or any(part in ("..", ".") for part in relative.parts) or not relative.parts:
                    raise ValueError("Invalid workspace exclusion")
                excluded = str(Path(target) / relative)
                if entry["directory"]:
                    args.extend(("--tmpfs", excluded, "--remount-ro", excluded))
                else:
                    args.extend(("--ro-bind", "/dev/null", excluded))
    if native_work and any(not hidden_from_mount(private_tools, source, exclusions) for source, exclusions in exposed):
        # A broad authorization may contain the application's state directory. The host must
        # carve the private staging tree out of every mounted root before the Shell may start.
        raise ValueError("Private tool state is reachable through the workspace mount")
    # Only system executables and their runtime libraries. No user, project, data, config, or drive mount.
    protected = [os.path.realpath(p) for p in initial["private"] if os.path.isabs(p)]
    for path in ("/usr/bin", "/usr/lib", "/usr/lib64", "/bin", "/lib", "/lib64",
                 "/usr/share/tesseract-ocr", "/usr/share/poppler"):
        if any(os.path.commonpath([os.path.realpath(path), private]) in (os.path.realpath(path), private) for private in protected):
            raise RuntimeError("Sandbox runtime overlaps a protected directory")
        if os.path.islink(path):
            args.extend(("--symlink", os.readlink(path), path))
        elif os.path.isdir(path):
            args.extend(("--ro-bind", path, path))
    if "cli" in initial or not git_available:
        args.extend(("--dir", "/run/bin", "--perms", "0555"))
    if "cli" in initial:
        cli = input_file("reduction-cli", initial["cli"])
        descriptors.append(cli)
        args.extend(("--ro-bind-data", str(cli), "/run/bin/reduction"))
    if not git_available:
        # No Git is offered to the worker. Shadow PATH and every system location the
        # sandbox otherwise exposes, so a Git call fails with one plain tool error.
        shim_content = "#!/bin/sh\nprintf '%s\\n' 'Git 未安装' >&2\nexit 127\n"
        shim_paths = ["/run/bin/git"]
        shim_paths.extend(path for path in ("/usr/bin/git", "/bin/git")
                          if os.path.exists(path) and not os.path.islink(path)
                          and not os.path.islink(os.path.dirname(path)))
        # bwrap consumes one data fd per bind, so every shadow path gets its own copy.
        for index, path in enumerate(shim_paths):
            shim = input_file("git-unavailable-" + str(index), shim_content)
            descriptors.append(shim)
            args.extend(("--perms", "0555", "--ro-bind-data", str(shim), path))
        if os.path.isdir("/usr/lib/git-core") and not os.path.islink("/usr/lib/git-core") \
                and not os.path.islink("/usr/lib"):
            args.extend(("--tmpfs", "/usr/lib/git-core"))
    if native_scaffold is not None:
        args.extend(("--remount-ro", str(native_scaffold)))
    args.extend(("--perms", "0444", "--ro-bind-data", str(script), "/run/task", "--remount-ro", "/",
                 "/bin/bash", "--noprofile", "--norc", "-c",
                 "exec 3<&0 4>&1; exec </dev/null >&2; printf '%s\\n' " + shlex.quote(initial["outputMarker"]) +
                 "; echo READY >&4; exec /bin/bash --noprofile --norc /run/task"))
    # Resource limits are inherited only by this process and the isolated children it owns.
    # How large a file the work may write is not limited here: a report, an archive or a data set
    # is ordinary output, and the folder it lands in is the user's own.
    for limit, maximum in ((resource.RLIMIT_NOFILE, 128),
                           (resource.RLIMIT_CPU, timeout), (resource.RLIMIT_AS, MEMORY_LIMIT)):
        _, hard = resource.getrlimit(limit)
        value = maximum if hard < 0 else min(maximum, hard)
        resource.setrlimit(limit, (value, value))
    # The user-systemd scope owns all descendants, including background commands.
    with open("/proc/self/cgroup") as cgroups:
        group = next(line.strip().split(":", 2)[2] for line in cgroups if line.startswith("0::"))
    root = os.path.join("/sys/fs/cgroup", group.lstrip("/"))
    for item, ceiling in (("pids.max", 32), ("memory.max", MEMORY_LIMIT)):
        with open(os.path.join(root, item)) as limit:
            value = limit.read().strip()
        if value == "max" or int(value) > ceiling:
            raise RuntimeError("Task cgroup did not enforce " + item)
    return args, descriptors, timeout, managed_job


def run():
    initial = json.loads(sys.stdin.buffer.readline())
    token = initial.get("exitToken") if isinstance(initial, dict) else None
    if not isinstance(token, str) or not re.fullmatch(r"[A-Za-z0-9-]{1,128}", token):
        raise ValueError("Invalid Shell control token")
    try:
        args, descriptors, timeout, managed_job = prepare(initial)
    except (OSError, ValueError, RuntimeError, subprocess.CalledProcessError, KeyError, TypeError) as exc:
        # This frame is only reachable before the call that creates the workload.
        rejection = {"supervisorLinuxPid": os.getpid(), "stage": "before_worker_spawn", "error": str(exc)[:2048]}
        if isinstance(exc, UnavailableDirectory):
            rejection["directoryField"] = exc.field
        print("NOT_STARTED " + token + " " + json.dumps(rejection), flush=True)
        print("Reduction Shell: " + str(exc), file=sys.stderr)
        return 125

    observed = set()
    timed_out = False
    interrupted = False
    proc = subprocess.Popen(args, stdin=subprocess.PIPE, pass_fds=descriptors)
    try:
        observed.add(proc.pid)
        for item in descriptors:
            os.close(item)
        fd = proc.stdin.fileno()
        os.set_blocking(fd, False)
        deadline = time.monotonic() + timeout
        queued = bytearray()
        while proc.poll() is None:
            observe_tree(os.getpid(), observed)
            if not managed_job and time.monotonic() >= deadline:
                timed_out = True
                break
            readers, writers, _ = select.select([0], [fd] if queued else [], [], 0.15)
            if readers:
                chunk = os.read(0, 65536)
                if not chunk:
                    interrupted = True
                    break
                queued += chunk
            if writers:
                del queued[:os.write(fd, queued[:65536])]
    finally:
        try:
            observe_tree(os.getpid(), observed)
        finally:
            if proc.poll() is None:
                proc.kill()
            proc.wait()
            reap_children()
        # The token stays in the supervisor. The script also has a card-RPC
        # descriptor and cannot be allowed to forge this terminal control frame.
        print("EXIT " + initial["exitToken"] + " " + json.dumps({
            "supervisorLinuxPid": os.getpid(), "observedLinuxPids": sorted(observed),
            "timedOut": timed_out,
        }), flush=True)
    return 124 if timed_out else 125 if interrupted else proc.returncode

try:
    sys.exit(run())
except (OSError, ValueError, RuntimeError, EOFError) as exc:
    print("Reduction Shell: " + str(exc), file=sys.stderr)
    sys.exit(125)
