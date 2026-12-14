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
import urllib.request


IMAGE = "python:3.12-bookworm"
RUNTIME = Path("/run/reduction")


def directory(value):
    path = Path(value)
    if not path.is_absolute() or path.resolve(strict=True) != path or not path.is_dir() or path == Path("/"):
        raise ValueError("工作目录必须是实际的绝对目录")
    return path


def target(value):
    path = Path(value)
    if not path.is_absolute() or path == Path("/") or ".." in path.parts or path.is_relative_to("/run"):
        raise ValueError("无效的工作区挂载位置")
    return path


def bind(args, source, location, writable=False):
    fields = ["type=bind", f"src={source}", f"dst={location}"]
    if not writable:
        fields.append("readonly")
    row = io.StringIO()
    csv.writer(row).writerow(fields)
    args.extend(["--mount", row.getvalue().rstrip("\r\n")])


def mount_workspace(args, data, staging):
    mounts = {}
    for item in data["mounts"]:
        root = target(item["path"])
        if root in mounts or not isinstance(item["writable"], bool):
            raise ValueError("工作区挂载重复或读写权限无效")
        mounts[root] = directory(item["source"])
        bind(args, mounts[root], root, item["writable"])
    cwd = target(data["cwd"])
    if not any(cwd.is_relative_to(root) for root in mounts):
        raise ValueError("执行目录超出工作区授权")
    for value in data["excluded"]:
        path = target(value)
        roots = [root for root in mounts if path.is_relative_to(root)]
        if not roots or path in mounts:
            raise ValueError("无效的排除目录")
        root = max(roots, key=lambda p: len(p.parts))
        location = mounts[root] / path.relative_to(root)
        if location.resolve(strict=True) != location:
            raise ValueError("排除路径已变化")
        empty = staging / ("empty-directory" if location.is_dir() else "empty-file")
        bind(args, empty, path)
    args.extend(["--workdir", str(cwd)])


def create(docker, data, staging):
    args = [docker, "create", "--pull=never", "--init", "--interactive", "--network=none", "--read-only",
            "--cap-drop=ALL", "--security-opt=no-new-privileges", "--memory=2g", "--pids-limit=32",
            "--user", f"{os.getuid()}:{os.getgid()}", "--tmpfs", "/run/scratch:rw,nosuid,nodev,size=32m,mode=1777"]
    (staging / "empty-directory").mkdir()
    (staging / "empty-file").touch()
    tools = staging / "bin"
    tools.mkdir()
    mount_workspace(args, data, staging)
    env = data["environment"]
    for key, value in env.items():
        if not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", key) or not isinstance(value, str):
            raise ValueError("无效的工作区环境变量")
        if not re.search("KEY|PASSWORD|SECRET|TOKEN|REDUCTION_CARD_", key, re.I):
            args.extend(["--env", f"{key}={value}"])
    for name in set(env.get("DSH_SUPERAGENT_BLOCKED_COMMANDS", "").split()):
        if not re.fullmatch(r"[A-Za-z0-9._-]+", name) or name in (".", "..", "gh", "git", "lark-cli"):
            raise ValueError("无效的禁用命令")
        blocked = tools / name
        blocked.write_text("#!/bin/sh\necho 'This command is blocked in this workspace.' >&2\nexit 1\n", encoding="utf-8")
        blocked.chmod(0o500)
    command = data["argv"]
    if "callback" in data:
        cli = tools / "reduction"
        cli.write_text(data["cli"], encoding="utf-8")
        cli.chmod(0o500)
        bind(args, Path(__file__).resolve(), "/run/reduction-channel.py")
        command = ["python3", "-I", "-B", "/run/reduction-channel.py", "channel", *command]
    bind(args, staging, RUNTIME)
    args.extend(["--env", "HOME=/run/scratch", "--env", "TMPDIR=/run/scratch",
                 "--env", "PATH=/run/reduction/bin:/usr/local/bin:/usr/bin:/bin", IMAGE, *command])
    result = subprocess.run(args, capture_output=True, text=True, timeout=12)
    if result.returncode:
        raise RuntimeError(result.stderr.strip() or "Docker 未能创建工作区")
    return result.stdout.strip()


def channel(argv):
    # 容器内的 CLI 仍通过 3、4 号描述符收发请求。普通输出单独编码，避免被误读为卡片操作。
    output, writer = os.pipe()
    requests, sender = os.pipe()
    actions = [(os.POSIX_SPAWN_DUP2, writer, 1), (os.POSIX_SPAWN_DUP2, 0, 3),
               (os.POSIX_SPAWN_DUP2, sender, 4), (os.POSIX_SPAWN_OPEN, 0, os.devnull, os.O_RDONLY, 0)]
    pid = os.posix_spawnp(argv[0], argv, os.environ, file_actions=actions)
    os.close(writer)
    os.close(sender)
    streams = {output: "stdout", requests: "card"}
    while streams:
        for fd in select.select(list(streams), [], [])[0]:
            chunk = os.read(fd, 65536)
            if not chunk:
                del streams[fd]
                os.close(fd)
            else:
                print(json.dumps({streams[fd]: base64.b64encode(chunk).decode()}), flush=True)
    return os.waitstatus_to_exitcode(os.waitpid(pid, 0)[1])


def relay(process, callback):
    # 仅宿主持有本次调用的地址和凭据。容器始终禁用网络。
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    pending = bytearray()
    for line in process.stdout:
        message = json.loads(line)
        if "stdout" in message:
            sys.stdout.buffer.write(base64.b64decode(message["stdout"], validate=True))
            sys.stdout.buffer.flush()
            continue
        pending.extend(base64.b64decode(message["card"], validate=True))
        if len(pending) > 32 * 1024 * 1024:
            raise ValueError("卡片请求过大")
        while b"\n" in pending:
            raw, _, pending = pending.partition(b"\n")
            frame = json.loads(raw)
            frame["token"] = callback["token"]
            request = urllib.request.Request(callback["url"], json.dumps(frame).encode(),
                                             {"Content-Type": "application/json"})
            with opener.open(request, timeout=60) as response:
                process.stdin.write(response.read() + b"\n")
                process.stdin.flush()


def run():
    data = json.loads(sys.stdin.buffer.readline())
    docker = shutil.which("docker")
    with tempfile.TemporaryDirectory(prefix="reduction-worker-", dir=os.environ["TMPDIR"]) as folder:
        try:
            if not docker:
                raise RuntimeError("请安装并启动 Docker Desktop")
            container = create(docker, data, Path(folder))
        except (OSError, RuntimeError, ValueError, subprocess.TimeoutExpired) as error:
            print(json.dumps(dict(stage="prepare", code="prepare_failed", message=str(error))), file=sys.stderr)
            return 125
        try:
            callback = data.get("callback")
            process = subprocess.Popen([docker, "start", "-ai", container], stdin=subprocess.PIPE,
                                       stdout=subprocess.PIPE if callback else None)
            # SupervisedSandbox 关闭输入表示取消、超时或授权发生变化。
            if callback:
                import threading
                def forward():
                    try:
                        relay(process, callback)
                    finally:
                        process.stdin.close()
                pump = threading.Thread(target=forward, daemon=True)
                pump.start()
            else:
                process.stdin.close()
            while process.poll() is None:
                if select.select([sys.stdin], [], [], 0.05)[0]:
                    if os.read(sys.stdin.fileno(), 1):
                        raise ValueError("工作区控制通道收到未知命令")
                    break
        finally:
            subprocess.run([docker, "rm", "--force", container], check=True, stdout=subprocess.DEVNULL, timeout=8)
        status = process.wait(timeout=3)
        if callback:
            pump.join(timeout=1)
        return status


if __name__ == "__main__":
    sys.exit(channel(sys.argv[2:]) if sys.argv[1:2] == ["channel"] else run())
