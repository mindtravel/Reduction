"""Disposable deployment of the production ciphertext relay, with two transport cut points."""
import fcntl
import importlib.util
import json
import os
from pathlib import Path
import secrets
import shlex
import shutil
import subprocess
import sys
from http.server import ThreadingHTTPServer

lab = Path(sys.argv[2] if sys.argv[1] == "--serve" else sys.argv[1])
relay_src = Path(os.environ["REDUCTION_ROOT"]) / "platform/windows" / "public-sync"


def module(name, file):
    spec = importlib.util.spec_from_file_location(name, relay_src / file)
    value = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(value)
    return value


def serve():
    adapter = module("personal_relay", "serve.py")
    auth = secrets.token_hex(32)
    with open(lab / "relay-curl.conf", "x", opener=lambda p, f: os.open(p, f, 0o600)) as config:
        config.write('header = "Authorization: Bearer ' + auth + '"\n')
    with ThreadingHTTPServer(("127.0.0.1", 0), adapter.SyncOnlyHandler) as http:
        http.token = auth.encode()
        http.windows_port = int(sys.argv[3])
        http.windows_curl = shutil.which("curl")
        (lab / "relay.port").write_text(str(http.server_port))
        http.serve_forever()


def record_part(direction, request_bytes, reply_bytes):
    # The authenticated peers choose each offset. The relay only counts the two sizes of ciphertext.
    with (lab / "parts.jsonl").open("a+") as trace:
        fcntl.flock(trace, fcntl.LOCK_EX)
        trace.seek(0)
        count = 1 + sum(json.loads(line)["direction"] == direction for line in trace)
        arm = lab / ("cut-" + direction)
        cut = arm.exists() and count == 3
        trace.write(json.dumps(dict(direction=direction, request=request_bytes, reply=reply_bytes, dropped=cut)) + "\n")
        trace.flush()
        if cut:
            (lab / "offline").touch()
            arm.rename(lab / (direction + "-lost"))
        return cut


def forward():
    if (lab / "offline").exists():
        return 1
    allowed = module("personal_command", "phone-command.py")
    allowed.CONFIG = str(lab / "relay-curl.conf")
    allowed.RELAY = "http://127.0.0.1:" + (lab / "relay.port").read_text()
    arguments = shlex.split(os.environ.get("SSH_ORIGINAL_COMMAND", ""))
    fixed = allowed.command(arguments)
    if fixed is None:
        return 1
    body = sys.stdin.buffer.read() if "--data-binary" in fixed else b""
    reply = subprocess.run(fixed, input=body, stdout=subprocess.PIPE, timeout=70, check=True).stdout
    if fixed[-1].endswith("/personal/parts") and (lab / "measure-parts").exists():
        assert max(len(body), len(reply)) <= 2 * 1024 * 1024
        assert json.loads(reply)["protocol"] == "personal-original-v1"
        if record_part("upload" if len(body) > len(reply) else "download", len(body), len(reply)):
            return 1
    sys.stdout.buffer.write(reply)
    return 0


if __name__ == "__main__":
    if sys.argv[1] == "--serve":
        serve()
    else:
        sys.exit(forward())
