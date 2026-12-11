"""First install on the existing Reduction relay. Starts the relay service on loopback only."""
import argparse
import grp
import hashlib
import json
import os
import pwd
import re
import stat
import subprocess
import time
import urllib.request
import uuid
from pathlib import Path


def require(ok, why):
    if not ok:
        raise RuntimeError(why)


def private_file(path, data, gid, mode):
    if path.exists():
        info = path.lstat()
        require(stat.S_ISREG(info.st_mode) and info.st_uid == 0 and info.st_gid == gid and
                stat.S_IMODE(info.st_mode) == mode and path.read_bytes() == data, "Conflicting file " + str(path))
        return
    with path.open("xb") as f:
        os.fchown(f.fileno(), 0, gid)
        os.fchmod(f.fileno(), mode)
        f.write(data)
        f.flush()
        os.fsync(f.fileno())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--binary", required=True, type=Path)
    parser.add_argument("--sha256", required=True)
    args = parser.parse_args()
    require(os.geteuid() == 0, "Invalid service setup")
    binary = args.binary.read_bytes()
    require(binary.startswith(b"\x7fELF") and hashlib.sha256(binary).hexdigest() == args.sha256, "Binary differs from verified build")
    os.umask(0o077)
    local = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    # Use the existing fixed-command health path, exactly as deployed on this host.
    env = dict(os.environ, SSH_ORIGINAL_COMMAND="curl -s -m 60 --noproxy '*' -H 'X-Reduction: 1' http://127.0.0.1:8780/personal/health")
    reply = subprocess.check_output(["/usr/local/libexec/reduction-public-sync/phone-command.py"], env=env, timeout=12, stderr=subprocess.DEVNULL)
    health = json.loads(reply.decode())
    require(health.get("protocol") == "personal-library-v3", "Desktop relay unavailable")
    library = str(uuid.UUID(health["library"]))
    credential = Path("/etc/reduction-public-sync/phone-curl.conf")
    info = credential.lstat()
    require(stat.S_ISREG(info.st_mode) and info.st_uid == 0 and not info.st_mode & 0o027, "Unexpected relay credential permissions")
    header = re.fullmatch(rb'header = "Authorization: Bearer ([0-9a-f]{64})"\s*', credential.read_bytes())
    require(header is not None, "Unknown relay credential format")
    user = "reduction-account"
    try:
        service = pwd.getpwnam(user)
    except KeyError:
        subprocess.run(["/usr/sbin/useradd", "--system", "--user-group", "--no-create-home", "--home-dir",
                        "/var/lib/reduction-account", "--shell", "/usr/sbin/nologin", user], check=True)
        service = pwd.getpwnam(user)
    gid = grp.getgrnam(user).gr_gid
    require(service.pw_uid != 0 and service.pw_gid == gid and service.pw_shell.endswith("/nologin") and
            service.pw_dir == "/var/lib/reduction-account", "Unexpected existing service identity")
    bindir = Path("/usr/local/libexec/reduction-account")
    conf = Path("/etc/reduction-account")
    for directory, group, mode in [(bindir, 0, 0o755), (conf, gid, 0o750)]:
        directory.mkdir(exist_ok=True)
        info = directory.lstat()
        require(stat.S_ISDIR(info.st_mode) and info.st_uid == 0 and not info.st_mode & 0o022, "Unsafe directory " + str(directory))
        os.chown(str(directory), 0, group)
        os.chmod(str(directory), mode)
    private_file(bindir / "account", binary, 0, 0o755)
    token_path = conf / "relay.token"
    private_file(token_path, header.group(1) + b"\n", gid, 0o640)
    mapping = {"library": library, "port": 18782, "tokenFile": str(token_path)}
    private_file(conf / "sync.json", (json.dumps(mapping, sort_keys=True) + "\n").encode(), gid, 0o640)
    unit = Path("/etc/systemd/system/reduction-account.service")
    private_file(unit, Path(__file__).with_name(unit.name).read_bytes(), 0, 0o644)
    subprocess.run(["systemctl", "daemon-reload"], check=True, timeout=25)
    subprocess.run(["systemctl", "start", unit.name], check=True, timeout=25)
    for attempt in range(20):
        try:
            request = urllib.request.Request("http://127.0.0.1:18794/Reduction/account/healthz",
                                             headers={"X-Reduction-Relay": "reduction-relay-v2"})
            with local.open(request, timeout=2) as res:
                require(json.load(res).get("status") == "ok", "Unexpected relay health")
            break
        except OSError:
            if attempt == 19:
                raise
            time.sleep(0.5)
    subprocess.run(["systemctl", "enable", unit.name], check=True, timeout=15)
    print(json.dumps({"status":"healthy-on-loopback","sha256":args.sha256,"desktopProtocol":health["protocol"]}))


if __name__ == "__main__":
    main()
