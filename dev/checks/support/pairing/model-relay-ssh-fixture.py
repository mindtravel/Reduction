"""A disposable SSH account for the Android relay fixture; no host user or sshd configuration is needed."""
import base64
import os
import shlex
from pathlib import Path
import socket
import subprocess
import sys
from threading import Thread

def other_model_instance(folder, command):
    if "/model/codex/responses" not in command and "8788/v1/responses" not in command:
        return None
    with (folder / "unsealed-model-route").open("a") as trace:
        trace.write("model-command\n")
    return b'{"error":{"message":"unbound fixture host"}}\nDOT_HTTP=404\n'


if sys.argv[1] == "--command":
    folder = Path(sys.argv[2])
    reply = other_model_instance(folder, os.environ.get("SSH_ORIGINAL_COMMAND", ""))
    if reply:
        sys.stdout.buffer.write(reply)
        sys.exit(0)
    os.execv(sys.executable, [sys.executable, str(folder / "forward.py"), str(folder), sys.argv[3]])

import paramiko

lab = Path(sys.argv[1])
host_key = paramiko.ECDSAKey.from_private_key_file(str(lab / "host"))
allowed_key = base64.b64decode((lab / "android.pub").read_text().split()[1])
hub_port = sys.argv[3]
login = sys.argv[4]


class SyncAccount(paramiko.ServerInterface):
    def get_allowed_auths(self, username):
        return "publickey"

    def check_auth_publickey(self, username, key):
        if username == login and key.asbytes() == allowed_key:
            return paramiko.AUTH_SUCCESSFUL
        return paramiko.AUTH_FAILED

    def check_channel_request(self, kind, channel_id):
        return (paramiko.OPEN_SUCCEEDED if kind == "session"
                else paramiko.OPEN_FAILED_ADMINISTRATIVELY_PROHIBITED)

    def check_channel_exec_request(self, channel, command):
        Thread(target=forward, args=(channel, command.decode("utf-8")), daemon=True).start()
        return True


def forward(channel, command):
    try:
        # An unsealed model command would hit another host instance in this fixture.
        reply = other_model_instance(lab, command)
        if reply:
            channel.sendall(reply)
            channel.send_exit_status(0)
            channel.shutdown_write()
            return
        # The same fixed command allowlist used by the OpenSSH fixture handles every request.
        data = channel.makefile("rb").read() if "--data-binary" in shlex.split(command) else b""
        result = subprocess.run([sys.executable, str(lab / "forward.py"), str(lab), hub_port],
                                env={**os.environ, "SSH_ORIGINAL_COMMAND": command}, input=data,
                                stdout=subprocess.PIPE, timeout=70)
        if result.stdout:
            channel.sendall(result.stdout)
        channel.send_exit_status(result.returncode)
        channel.shutdown_write()
    finally:
        channel.close()


def serve(client):
    with paramiko.Transport(client) as transport:
        transport.add_server_key(host_key)
        transport.start_server(server=SyncAccount())
        channels = []
        while transport.is_active():
            channel = transport.accept(1)
            channels = [ch for ch in channels if not ch.closed]
            if channel:
                channels.append(channel)


with socket.create_server(("127.0.0.1", int(sys.argv[2]))) as listener:
    while True:
        peer, _ = listener.accept()
        Thread(target=serve, args=(peer,), daemon=True).start()
