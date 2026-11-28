"""Trusted supervisor. User text becomes a file in a fresh, disconnected Bubblewrap namespace."""
import json
import os
from pathlib import Path
import resource
import select
import shlex
import subprocess
import sys
import time

def input_file(name, content):
    fd = os.memfd_create(name)
    with os.fdopen(os.dup(fd), "wb") as writer:
        writer.write(content.encode())
    os.lseek(fd, 0, 0)
    return fd

def host_directory(raw):
    if not os.path.isabs(raw):
        raw = subprocess.check_output(["/usr/bin/wslpath", "-a", raw], text=True).rstrip("\n")
    path = Path(raw)
    if not path.is_absolute() or not path.is_dir() or path.is_symlink():
        raise ValueError("Sandbox directory unavailable")
    return path.resolve(strict=True)

def run():
    initial = json.loads(sys.stdin.buffer.readline())
    if os.getuid() == 0:
        raise RuntimeError("An unprivileged Linux account is required for per-user process limits")
    wrapper = "/usr/bin/bwrap"
    if not os.access(wrapper, os.X_OK):
        raise RuntimeError("Bubblewrap is unavailable")
    inputs = host_directory(initial["input"])
    work = host_directory(initial["work"])
    workspace = host_directory(initial["workspace"]) if "workspace" in initial else inputs
    writable = initial.get("workspaceWritable", False)
    timeout = initial.get("timeoutSeconds", 35)
    if type(writable) is not bool or type(timeout) is not int or not 1 <= timeout <= 300:
        raise ValueError("Invalid workspace access or command timeout")
    if writable and workspace == inputs:
        raise ValueError("Frozen inputs cannot be writable")
    if inputs.parent != work.parent or not inputs.name.startswith(".shell-input-") or work.name != "shell":
        raise ValueError("Invalid ticket mount points")
    script = input_file("task", initial["command"])
    descriptors = [script]
    args = [wrapper, "--die-with-parent", "--new-session", "--unshare-all", "--unshare-user", "--disable-userns",
            "--cap-drop", "ALL", "--clearenv", "--tmpfs", "/", "--dir", "/usr",
            "--setenv", "HOME", "/tmp", "--setenv", "PATH", "/run/bin:/usr/bin:/bin",
            "--setenv", "LANG", "C.UTF-8", "--dev", "/dev", "--proc", "/proc",
            "--size", str(32 * 1024 * 1024), "--tmpfs", "/tmp",
            "--ro-bind", str(inputs), "/input",
            "--bind" if writable else "--ro-bind", str(workspace), "/workspace",
            "--bind", str(work), "/work", "--chdir", "/work"]
    for entry in initial.get("excluded", []):
        relative = Path(entry["path"])
        if relative.is_absolute() or any(part in ("..", ".") for part in relative.parts) or not relative.parts:
            raise ValueError("Invalid workspace exclusion")
        target = str(Path("/workspace") / relative)
        if entry["directory"]:
            args.extend(("--tmpfs", target, "--remount-ro", target))
        else:
            args.extend(("--ro-bind", "/dev/null", target))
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
    if "cli" in initial:
        cli = input_file("reduction-cli", initial["cli"])
        descriptors.append(cli)
        args.extend(("--dir", "/run/bin", "--perms", "0555", "--ro-bind-data", str(cli), "/run/bin/reduction"))
    args.extend(("--perms", "0444", "--ro-bind-data", str(script), "/run/task", "--remount-ro", "/",
                 "/bin/bash", "--noprofile", "--norc", "-c",
                 "exec 3<&0 4>&1; exec </dev/null >&2; printf '%s\\n' " + shlex.quote(initial["outputMarker"]) +
                 "; echo READY >&4; exec /bin/bash --noprofile --norc /run/task"))
    # Resource limits are inherited only by this process and the isolated children it owns.
    for limit, maximum in ((resource.RLIMIT_FSIZE, 16 << 20), (resource.RLIMIT_NOFILE, 128),
                           (resource.RLIMIT_CPU, timeout), (resource.RLIMIT_AS, 384 << 20)):
        _, hard = resource.getrlimit(limit)
        value = maximum if hard < 0 else min(maximum, hard)
        resource.setrlimit(limit, (value, value))
    # The user-systemd scope owns all descendants, including background commands.
    with open("/proc/self/cgroup") as cgroups:
        group = next(line.strip().split(":", 2)[2] for line in cgroups if line.startswith("0::"))
    root = os.path.join("/sys/fs/cgroup", group.lstrip("/"))
    for item, ceiling in (("pids.max", 32), ("memory.max", 384 << 20)):
        with open(os.path.join(root, item)) as limit:
            value = limit.read().strip()
        if value == "max" or int(value) > ceiling:
            raise RuntimeError("Task cgroup did not enforce " + item)
    proc = subprocess.Popen(args, stdin=subprocess.PIPE, pass_fds=descriptors)
    for fd in descriptors:
        os.close(fd)
    fd = proc.stdin.fileno()
    os.set_blocking(fd, False)
    deadline = time.monotonic() + timeout
    queued = bytearray()
    try:
        while proc.poll() is None:
            if time.monotonic() >= deadline:
                print("TIMEOUT", flush=True)
                return 124
            readers, writers, _ = select.select([0], [fd] if queued else [], [], 0.15)
            if readers:
                chunk = os.read(0, 65536)
                if not chunk:
                    raise EOFError("Host closed the node")
                queued += chunk
            if writers:
                del queued[:os.write(fd, queued[:65536])]
        return proc.returncode
    finally:
        if proc.poll() is None:
            proc.kill()
        proc.wait()

try:
    sys.exit(run())
except (OSError, ValueError, RuntimeError, EOFError) as exc:
    print("Reduction Shell: " + str(exc), file=sys.stderr)
    sys.exit(125)
