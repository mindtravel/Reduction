import base64
import csv
import io
import json
import os
from pathlib import Path
import re
import select
import shutil
import subprocess
import sys
import tempfile
import time


IMAGE = "python:3.12-bookworm"
RUNTIME = Path("/run/reduction")
MAX_OUTPUT = {"stdout": 1 << 20, "stderr": 1 << 16}


def directory(value):
    path = Path(value)
    if not path.is_absolute() or path.resolve(strict=True) != path or not path.is_dir() or path == Path("/"):
        raise ValueError("工作目录必须是实际的绝对目录")
    return path


def bind(args, source, target, writable=False):
    # Docker 按 CSV 读取挂载参数，文件名中的逗号和引号必须保留。
    fields = ["type=bind", f"src={source}", f"dst={target}"]
    if not writable:
        fields.append("readonly")
    row = io.StringIO()
    csv.writer(row).writerow(fields)
    args.extend(["--mount", row.getvalue().rstrip("\r\n")])


def mask(args, staging, source, relative, target):
    if relative.is_absolute() or not relative.parts or ".." in relative.parts:
        raise ValueError("无效的工作区排除路径")
    location = source / relative
    if location.resolve(strict=True) != location:
        raise ValueError("排除路径已变化")
    empty = staging / ("empty-directory" if location.is_dir() else "empty-file")
    bind(args, empty, target / relative)


def shell_command(args, data, staging):
    inputs = directory(data["input"])
    work = directory(data["work"])
    workspace = directory(data["workspace"])
    writable = data["workspaceWritable"]
    if not isinstance(writable, bool) or (writable and inputs == workspace):
        raise ValueError("无效的工作区读写权限")
    if data["nativeWork"]:
        tools = directory(data["privateTools"])
        if inputs.parent != tools or tools.is_relative_to(work) or work.is_relative_to(tools):
            raise ValueError("工单目录和工具目录重叠")
    elif inputs.parent != work.parent or work.name != "shell":
        raise ValueError("无效的工单挂载位置")
    if not inputs.name.startswith(".shell-input-"):
        raise ValueError("无效的工单输入目录")
    bind(args, inputs, "/input")
    bind(args, work, "/work", True)
    bind(args, workspace, "/workspace", writable)
    if data["nativeWork"]:
        bind(args, work, work, True)
    for item in data["excluded"]:
        mask(args, staging, workspace, Path(item["path"]), Path("/workspace"))
    cwd = ("/workspace" if writable else str(work)) if data["nativeWork"] else "/work"
    args.extend(["--workdir", cwd])
    (staging / "task").write_text(data["command"], encoding="utf-8")
    if "cli" in data:
        cli = staging / "bin" / "reduction"
        cli.write_text(data["cli"], encoding="utf-8")
        cli.chmod(0o500)
    # 文件描述符 3 和 4 只传递 CARD 请求和回执，执行输出使用单独的管道。
    return ["/bin/bash", "--noprofile", "--norc", "-c",
            "exec 3<&0 4>&1; exec </dev/null >&2; printf '%s\\n' \"$1\"; "
            "echo READY >&4; exec /bin/bash --noprofile --norc /run/reduction/task",
            "reduction", data["outputMarker"]]


def workspace_command(args, data, staging):
    cwd = directory(data["cwd"])
    mounts = {directory(item["path"]): item["writable"] for item in data["mounts"]}
    if len(mounts) != len(data["mounts"]) or not any(cwd.is_relative_to(root) for root in mounts):
        raise ValueError("执行目录超出工作区授权")
    for root, writable in mounts.items():
        if not isinstance(writable, bool):
            raise ValueError("无效的工作区授权")
        bind(args, root, root, writable)
    for path in map(Path, data["excluded"]):
        root = next(root for root in mounts if path.is_relative_to(root))
        mask(args, staging, root, path.relative_to(root), root)
    args.extend(["--workdir", str(cwd)])
    return data["argv"]


def create(docker, data, shell, staging):
    args = [docker, "create", "--pull=never", "--init", "--interactive", "--network=none", "--read-only",
            "--cap-drop=ALL", "--security-opt=no-new-privileges", "--memory=2g", "--pids-limit=32",
            "--user", f"{os.getuid()}:{os.getgid()}", "--tmpfs", "/run/scratch:rw,nosuid,nodev,size=32m,mode=1777"]
    (staging / "empty-directory").mkdir()
    (staging / "empty-file").touch()
    tools = staging / "bin"
    tools.mkdir()
    command = shell_command(args, data, staging) if shell else workspace_command(args, data, staging)
    env = data["environment"]
    for key, value in env.items():
        if not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", key) or not isinstance(value, str):
            raise ValueError("无效的工作区环境变量")
        if not re.search("KEY|PASSWORD|SECRET|TOKEN", key, re.I):
            args.extend(["--env", f"{key}={value}"])
    for name in set(env.get("DSH_SUPERAGENT_BLOCKED_COMMANDS", "").split()):
        if not re.fullmatch(r"[A-Za-z0-9._-]+", name) or name in (".", "..", "gh", "git", "lark-cli"):
            raise ValueError("无效的禁用命令")
        blocked = tools / name
        blocked.write_text("#!/bin/sh\necho 'This command is blocked in this workspace.' >&2\nexit 1\n", encoding="utf-8")
        blocked.chmod(0o500)
    bind(args, staging, RUNTIME)
    args.extend(["--env", "HOME=/run/scratch", "--env", "TMPDIR=/run/scratch",
                 "--env", "PATH=/run/reduction/bin:/usr/local/bin:/usr/bin:/bin", IMAGE, *command])
    result = subprocess.run(args, capture_output=True, text=True, timeout=12)
    if result.returncode:
        raise RuntimeError(result.stderr.strip() or "Docker 未能创建工作区")
    return result.stdout.strip()


def supervise(docker, container, data, shell):
    timeout = data["timeoutSeconds"] if shell else data["timeoutMs"] / 1000
    deadline = None if data.get("managedJob") else time.monotonic() + timeout
    stopped = timed_out = False
    chunks = {"stdout": bytearray(), "stderr": bytearray()}
    truncated = {"stdout": False, "stderr": False}
    process = subprocess.Popen([docker, "start", "-ai", container], stdin=subprocess.PIPE,
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE, bufsize=0)
    streams = {process.stdout: "stdout", process.stderr: "stderr"}
    pending = bytearray()
    while streams or process.poll() is None:
        if not stopped and deadline is not None and time.monotonic() >= deadline:
            stopped = timed_out = True
        readers = list(streams)
        if not stopped:
            readers.append(sys.stdin)
        ready, writable, _ = select.select(readers, [process.stdin] if pending and not stopped else [], [], 0.1)
        for stream in ready:
            block = os.read(stream.fileno(), 65536)
            if stream == sys.stdin:
                if not block:
                    stopped = True
                elif shell:
                    pending.extend(block)
                else:
                    raise ValueError("工作区控制通道收到未知命令")
                continue
            if not block:
                del streams[stream]
                continue
            name = streams[stream]
            if shell:
                destination = getattr(sys, name).buffer
                destination.write(block)
                destination.flush()
            else:
                room = MAX_OUTPUT[name] - len(chunks[name])
                chunks[name].extend(block[:room])
                if len(block) > room:
                    truncated[name] = True
        if writable:
            del pending[:os.write(process.stdin.fileno(), pending[:4096])]
        if stopped:
            break
    return process, stopped, timed_out, chunks, truncated


def run():
    shell = sys.argv[1] == "shell"
    data = json.loads(sys.stdin.buffer.readline())
    docker = shutil.which("docker")
    with tempfile.TemporaryDirectory(prefix="reduction-worker-", dir=os.environ["TMPDIR"]) as folder:
        try:
            if not docker:
                raise RuntimeError("请安装并启动 Docker Desktop")
            container = create(docker, data, shell, Path(folder))
        except (OSError, RuntimeError, ValueError, subprocess.TimeoutExpired) as error:
            if not shell:
                raise
            rejection = dict(supervisorLinuxPid=os.getpid(), stage="before_worker_spawn", error=str(error))
            print("NOT_STARTED", data["exitToken"], json.dumps(rejection), flush=True)
            return 125
        try:
            process, stopped, timed_out, chunks, truncated = supervise(docker, container, data, shell)
        finally:
            # 移除容器得到确认后才能通知宿主该工作区的全部进程已退出。
            subprocess.run([docker, "rm", "--force", container], check=True, stdout=subprocess.DEVNULL, timeout=8)
        status = process.wait(timeout=3)
        if shell:
            receipt = dict(supervisorLinuxPid=os.getpid(), observedLinuxPids=[process.pid], timedOut=timed_out)
            print("EXIT", data["exitToken"], json.dumps(receipt), flush=True)
            return 124 if timed_out else 125 if stopped else status
        result = dict(pid=os.getpid(), pids=[process.pid], exitCode=status, cancelled=stopped, treeExited=True)
        for name in chunks:
            result[name] = base64.b64encode(chunks[name]).decode()
            result[name + "Truncated"] = truncated[name]
        print(json.dumps(result), flush=True)
        return 0


if __name__ == "__main__":
    sys.exit(run())
