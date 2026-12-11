"""The one trusted Linux/WSL supervisor: argv commands and the ticket Shell.

The frame's shape selects the mode. A command frame carries ``argv``; a Shell frame
carries ``command`` and the marker/token pair the host reads back. Both modes share
the command block, cgroup verification, process-tree collection and reaping.
"""
import base64
import ctypes
import json
import os
from pathlib import Path
import re
import resource
import select
import shlex
import shutil
import signal
import subprocess
import sys
import time

# The same 2 GB the system scope that starts this script is given (MemoryMax=2G).
MEMORY_LIMIT = 2 << 30
MAX_PIDS = 32
SYSTEM_ROOTS = ("/usr/bin", "/usr/lib", "/usr/lib64", "/bin", "/lib", "/lib64")
SHELL_ROOTS = SYSTEM_ROOTS + ("/usr/share/tesseract-ocr", "/usr/share/poppler")


class UnavailableDirectory(ValueError):
    def __init__(self, field):
        super().__init__("Sandbox directory unavailable")
        self.field = field


def host_tool(variable, name, fallback=None):
    configured = os.environ.get(variable)
    if configured:
        return configured
    found = shutil.which(name)
    if found:
        return found
    if fallback and os.path.isabs(fallback) and os.path.exists(fallback):
        return fallback
    raise RuntimeError(name + " is unavailable; set " + variable + " to its executable path")


def input_file(name, content):
    fd = os.memfd_create(name)
    with os.fdopen(os.dup(fd), "wb") as writer:
        writer.write(content.encode())
    os.lseek(fd, 0, 0)
    return fd


def native(raw):
    if not os.path.isabs(raw):
        raw = subprocess.check_output(
            [host_tool("REDUCTION_WSLPATH", "wslpath", "/usr/bin/wslpath"), "-a", raw], text=True
        ).strip()
    candidate = Path(os.path.abspath(raw))
    resolved = candidate.resolve(strict=True)
    if candidate != resolved:
        raise ValueError("Command path changed through a link")
    return str(resolved)


def host_directory(raw, field="mount"):
    if not os.path.isabs(raw):
        raw = subprocess.check_output(
            [host_tool("REDUCTION_WSLPATH", "wslpath", "/usr/bin/wslpath"), "-a", raw], text=True
        ).rstrip("\n")
    path = Path(raw)
    if not path.is_absolute() or not path.is_dir() or path.is_symlink():
        raise UnavailableDirectory(field)
    return path.resolve(strict=True)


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
        raise RuntimeError("An unprivileged worker identity is required")
    if ctypes.CDLL(None, use_errno=True).prctl(36, 1, 0, 0, 0) != 0:
        raise OSError(ctypes.get_errno(), "subreaper")


def base_args(path=None):
    if path is None:
        path = "/usr/bin:/bin"
    return [host_tool("REDUCTION_BWRAP", "bwrap", "/usr/bin/bwrap"),
            "--die-with-parent", "--new-session", "--unshare-all", "--unshare-user", "--disable-userns",
            "--cap-drop", "ALL", "--clearenv", "--tmpfs", "/", "--dir", "/usr", "--dev", "/dev", "--proc", "/proc",
            "--size", str(32 * 1024 * 1024), "--tmpfs", "/tmp",
            "--setenv", "HOME", "/tmp", "--setenv", "PATH", path, "--setenv", "LANG", "C.UTF-8"]


def add_system(args, roots=SYSTEM_ROOTS, protected=()):
    protected_paths = [os.path.realpath(path) for path in protected if os.path.isabs(path)]
    for path in roots:
        real = os.path.realpath(path)
        if any(os.path.commonpath([real, secret]) in (real, secret) for secret in protected_paths):
            raise RuntimeError("Sandbox runtime overlaps a protected directory")
        if os.path.islink(path):
            args.extend(("--symlink", os.readlink(path), path))
        elif os.path.isdir(path):
            args.extend(("--ro-bind", path, path))


def blocked_args(args, environment, descriptors, enabled):
    # Native SuperAgent command policy is read for each invocation. One immutable
    # shim plus symlinks keeps this independent of the number of blocked names.
    blocked = environment.get("DSH_SUPERAGENT_BLOCKED_COMMANDS", "").split() if enabled else []
    if any(not re.fullmatch(r"[A-Za-z0-9._-]+", name) or name in (".", "..", "gh", "git", "lark-cli")
           for name in blocked):
        raise ValueError("Invalid blocked command name")
    if blocked:
        shim = input_file("blocked-command",
                          "#!/bin/sh\necho 'This command is blocked in this workspace.' >&2\nexit 1\n")
        descriptors.append(shim)
        args.extend(("--dir", "/run/blocked", "--perms", "0555", "--ro-bind-data", str(shim), "/run/blocked-command"))
        for name in sorted(set(blocked)):
            args.extend(("--symlink", "../blocked-command", "/run/blocked/" + name))
        args.extend(("--setenv", "PATH", "/run/blocked:" + environment.get("PATH", "/usr/bin:/bin")))


def verify_scope():
    group = next(line.strip().split(":", 2)[2] for line in Path("/proc/self/cgroup").read_text().splitlines()
                 if line.startswith("0::"))
    scope = Path("/sys/fs/cgroup") / group.lstrip("/")
    for field, limit in (("pids.max", MAX_PIDS), ("memory.max", MEMORY_LIMIT)):
        value = (scope / field).read_text().strip()
        if value == "max" or int(value) > limit:
            raise RuntimeError("Worker cgroup limit missing: " + field)


def command_args(data):
    cwd = native(data["cwd"])
    mounts = [(native(mount["path"]), mount["writable"]) for mount in data["mounts"]]
    for mount, writable in mounts:
        if type(writable) is not bool or not Path(mount).is_dir():
            raise ValueError("Invalid approved mount")
        if any(os.path.commonpath([mount, os.path.realpath(path)]) in [mount, os.path.realpath(path)]
               for path in SYSTEM_ROOTS):
            raise ValueError("Approved mount overlaps the runtime")
    args = base_args()
    add_system(args)
    created = {"/", "/usr", "/tmp", "/dev", "/proc"}
    for mount, writable in sorted(mounts, key=lambda item: len(Path(item[0]).parts)):
        for parent in reversed(Path(mount).parents):
            path = str(parent)
            if path not in created and not any(path == other or path.startswith(other + "/")
                                               for other, _ in mounts if other != mount):
                args.extend(("--dir", path))
                created.add(path)
        args.extend(("--bind" if writable else "--ro-bind", mount, mount))
        created.add(mount)
    for raw in data["excluded"]:
        path = native(raw)
        if Path(path).is_dir():
            args.extend(("--tmpfs", path, "--remount-ro", path))
        else:
            args.extend(("--ro-bind", "/dev/null", path))
    return args, cwd, data["argv"]


def shell_args(data, descriptors):
    inputs = host_directory(data["input"], "input")
    work = host_directory(data["work"], "work")
    workspace = host_directory(data["workspace"], "workspace") if "workspace" in data else inputs
    writable = data.get("workspaceWritable", False)
    timeout = data.get("timeoutSeconds", 35)
    managed_job = data.get("managedJob", False)
    native_work = data.get("nativeWork", False)
    if type(native_work) is not bool or type(managed_job) is not bool:
        raise ValueError("Invalid native working-directory mode")
    if type(writable) is not bool or type(timeout) is not int or not 1 <= timeout <= 300:
        raise ValueError("Invalid workspace access or command timeout")
    if writable and workspace == inputs:
        raise ValueError("Frozen inputs cannot be writable")
    # A ticket without a main workspace uses its draft folder for both /workspace and /work.
    if workspace == work:
        writable = True
    if native_work:
        private_tools = host_directory(data["privateTools"], "privateTools")
        if inputs.parent != private_tools or not inputs.name.startswith(".shell-input-") or \
                private_tools == work or private_tools.is_relative_to(work) or work.is_relative_to(private_tools):
            raise ValueError("Private tool state overlaps the execution root")
    elif inputs.parent != work.parent or not inputs.name.startswith(".shell-input-") or work.name != "shell":
        raise ValueError("Invalid ticket mount points")
    environment = data.get("environment", {})
    if type(environment) is not dict or any(type(k) is not str or not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", k) or
                                            type(v) is not str or "\0" in v for k, v in environment.items()):
        raise ValueError("Invalid execution environment")
    environment = {key: value for key, value in environment.items()
                   if not re.search(r"KEY|PASSWORD|SECRET|TOKEN", key, re.I)}
    if native_work and "DSH_SUPERAGENT_DIR" in environment:
        ticket_directory = host_directory(environment["DSH_SUPERAGENT_DIR"], "DSH_SUPERAGENT_DIR")
        if ticket_directory != work:
            raise ValueError("Ticket environment directory differs from the execution root")
        environment["DSH_SUPERAGENT_DIR"] = str(work)
    script = input_file("task", data["command"])
    descriptors.append(script)
    args = base_args("/run/bin:/usr/bin:/bin")
    args.extend(("--ro-bind", str(inputs), "/input",
                 "--bind" if writable else "--ro-bind", str(workspace), "/workspace",
                 "--bind", str(work), "/work"))
    native_scaffold = None
    if native_work:
        # /tmp remains useful scratch space. The sparse ancestor tree leading to the real
        # execution mount is separate and read-only so sibling host state cannot shadow it.
        if work.is_relative_to(Path("/tmp")) and len(work.parts) > 3:
            native_scaffold = Path("/tmp") / work.parts[2]
        for parent in reversed(work.parents):
            if parent != Path("/"):
                args.extend(("--tmpfs" if parent == native_scaffold else "--dir", str(parent)))
        args.extend(("--bind", str(work), str(work)))
    # Every executor starts at /workspace, whether it points at the main workspace or the draft folder.
    args.extend(("--chdir", "/workspace"))
    for key, value in environment.items():
        args.extend(("--setenv", key, value))
    blocked_args(args, environment, descriptors, native_work)
    for entry in data.get("excluded", []):
        relative = Path(entry["path"])
        if relative.is_absolute() or any(part in ("..", ".") for part in relative.parts) or not relative.parts:
            raise ValueError("Invalid workspace exclusion")
        target = str(Path("/workspace") / relative)
        if entry["directory"]:
            args.extend(("--tmpfs", target, "--remount-ro", target))
        else:
            args.extend(("--ro-bind", "/dev/null", target))
    extra_mounts = data.get("mounts", [])
    if type(extra_mounts) is not list:
        raise ValueError("Invalid workspace mounts")
    exposed = [(workspace, data.get("excluded", []))]
    granted = [(workspace, writable), (work, True)]
    if extra_mounts:
        args.extend(("--dir", "/workspace-also"))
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
            source = host_directory(mount["source"], "mounts")
            if source in (inputs, work, workspace) or overlaps(source, inputs):
                raise ValueError("Workspace mount duplicates a reserved directory")
            granted.append((source, mount["writable"]))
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
        access = {}
        for path, writable_root in granted:
            access[path] = access.get(path, False) or writable_root
        writable_roots = [path for path, can_write in access.items() if can_write]
        readonly_roots = [path for path, can_write in access.items() if not can_write]
        if any(other == root or other.is_relative_to(root)
               for root in writable_roots for other in readonly_roots):
            raise ValueError("A writable workspace contains a read-only mount")
    if native_work and any(not hidden_from_mount(private_tools, source, exclusions)
                           for source, exclusions in exposed):
        raise ValueError("Private tool state is reachable through the workspace mount")
    add_system(args, SHELL_ROOTS, data.get("private", []))
    if "cli" in data:
        cli = input_file("reduction-cli", data["cli"])
        descriptors.append(cli)
        args.extend(("--dir", "/run/bin", "--perms", "0555", "--ro-bind-data", str(cli), "/run/bin/reduction"))
    if native_scaffold is not None:
        args.extend(("--remount-ro", str(native_scaffold)))
    args.extend(("--perms", "0444", "--ro-bind-data", str(script), "/run/task", "--remount-ro", "/",
                 "/bin/bash", "--noprofile", "--norc", "-c",
                 "exec 3<&0 4>&1; exec </dev/null >&2; printf '%s\\n' " + shlex.quote(data["outputMarker"]) +
                 "; echo READY >&4; exec /bin/bash --noprofile --norc /run/task"))
    return args, timeout, managed_job


def limit_resources(timeout):
    # Resource limits are inherited only by this process and the isolated children it owns.
    for limit, maximum in ((resource.RLIMIT_NOFILE, 128),
                           (resource.RLIMIT_CPU, timeout), (resource.RLIMIT_AS, MEMORY_LIMIT)):
        _, hard = resource.getrlimit(limit)
        value = maximum if hard < 0 else min(maximum, hard)
        resource.setrlimit(limit, (value, value))


def run_command(data):
    adopt_orphans()
    args, cwd, argv = command_args(data)
    descriptors = []
    for key, value in data["environment"].items():
        args.extend(("--setenv", key, value))
    blocked_args(args, data["environment"], descriptors, True)
    verify_scope()
    args.extend(("--chdir", cwd, "--remount-ro", "/", "--", *argv))
    proc = subprocess.Popen(args, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                            pass_fds=descriptors)
    for fd in descriptors:
        os.close(fd)
    streams = {proc.stdout.fileno(): ("stdout", proc.stdout, 1 << 20),
               proc.stderr.fileno(): ("stderr", proc.stderr, 1 << 16)}
    collected = {"stdout": bytearray(), "stderr": bytearray()}
    cut = {"stdout": False, "stderr": False}
    seen = set()
    cancelled = False
    deadline = time.monotonic() + data["timeoutMs"] / 1000

    def consume(ready):
        for fd in ready:
            if fd == 0:
                continue
            name, stream, limit = streams[fd]
            chunk = os.read(fd, 8192)
            if not chunk:
                stream.close()
                del streams[fd]
                continue
            keep = min(len(chunk), limit - len(collected[name]))
            collected[name].extend(chunk[:keep])
            cut[name] |= keep < len(chunk)

    try:
        while proc.poll() is None or streams:
            seen.update(tree(os.getpid()))
            if time.monotonic() >= deadline:
                cancelled = True
                break
            ready, _, _ = select.select([0] + list(streams), [], [], 0.05)
            if 0 in ready:
                if not os.read(0, 4096):
                    cancelled = True
                    break
                raise RuntimeError("Unexpected command control input")
            consume(ready)
    finally:
        stop_tree(proc, streams, consume, seen, cancelled)
        for stream in streams.values():
            stream[1].close()
    print(json.dumps({"pid": os.getpid(), "pids": sorted(seen), "exitCode": proc.returncode,
                      "cancelled": cancelled, "treeExited": True,
                      "stdout": base64.b64encode(collected["stdout"]).decode(),
                      "stderr": base64.b64encode(collected["stderr"]).decode(),
                      "stdoutTruncated": cut["stdout"], "stderrTruncated": cut["stderr"]}), flush=True)


def stop_tree(proc, streams, consume, seen, cancelled):
    if cancelled:
        # Signal the command tree, keeping the outer Bubblewrap monitor alive until cleanup
        # or the grace deadline. Parents are notified before sleeps so interruption cannot
        # advance a shell whose default TERM handler has not received the signal yet.
        for pid in reversed(tree(proc.pid)):
            try:
                os.kill(pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
        grace = time.monotonic() + 2
        while proc.poll() is None and time.monotonic() < grace:
            seen.update(tree(os.getpid()))
            ready, _, _ = select.select(list(streams), [], [], min(.05, max(0, grace - time.monotonic())))
            consume(ready)
    seen.update(tree(os.getpid()))
    for pid in tree(os.getpid()):
        try:
            os.kill(pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
    proc.wait()
    end = time.monotonic() + 8
    while True:
        reap()
        remaining = tree(os.getpid())
        if not remaining:
            break
        for pid in remaining:
            try:
                os.kill(pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
        if time.monotonic() > end:
            raise RuntimeError("Owned command process tree did not exit")
        time.sleep(.01)
    # The last TERM handler writes may arrive after proc.poll observes exit.
    while streams:
        ready, _, _ = select.select(list(streams), [], [], .1)
        if not ready:
            raise RuntimeError("Owned command output did not close after process-tree exit")
        consume(ready)


def run_shell(data):
    token = data.get("exitToken") if isinstance(data, dict) else None
    if not isinstance(token, str) or not re.fullmatch(r"[A-Za-z0-9-]{1,128}", token):
        raise ValueError("Invalid Shell control token")
    adopt_orphans()
    descriptors = []
    try:
        args, timeout, managed_job = shell_args(data, descriptors)
    except (OSError, ValueError, RuntimeError, subprocess.CalledProcessError, KeyError, TypeError) as exc:
        # This frame is only reachable before the call that creates the workload.
        rejection = {"supervisorLinuxPid": os.getpid(), "stage": "before_worker_spawn", "error": str(exc)[:2048]}
        if isinstance(exc, UnavailableDirectory):
            rejection["directoryField"] = exc.field
        print("NOT_STARTED " + token + " " + json.dumps(rejection), flush=True)
        print("Reduction Shell: " + str(exc), file=sys.stderr)
        return 125
    verify_scope()
    limit_resources(timeout)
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
            for child in tree(os.getpid()):
                if len(observed) < 128:
                    observed.add(child)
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
        for child in tree(os.getpid()):
            if len(observed) < 128:
                observed.add(child)
        if proc.poll() is None:
            proc.kill()
        proc.wait()
        interrupt = time.monotonic() + 8
        while True:
            for pid in children(os.getpid()):
                try:
                    os.kill(pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
            try:
                while os.waitpid(-1, os.WNOHANG)[0]:
                    pass
                break
            except ChildProcessError:
                break
            if time.monotonic() >= interrupt:
                print("Reduction Shell: Owned shell process tree did not exit", file=sys.stderr)
                break
            time.sleep(.01)
        # The token stays in the supervisor. The script also has a card-RPC
        # descriptor and cannot be allowed to forge this terminal control frame.
        print("EXIT " + token + " " + json.dumps({
            "supervisorLinuxPid": os.getpid(), "observedLinuxPids": sorted(observed),
            "timedOut": timed_out,
        }), flush=True)
    return 124 if timed_out else 125 if interrupted else proc.returncode


def run():
    data = json.loads(sys.stdin.buffer.readline())
    if "argv" in data:
        run_command(data)
        return 0
    return run_shell(data)


try:
    sys.exit(run())
except (OSError, ValueError, RuntimeError, EOFError) as failure:
    print("Workspace command supervisor: " + str(failure), file=sys.stderr)
    sys.exit(125)
