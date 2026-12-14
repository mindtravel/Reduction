#!/usr/bin/env python3
"""Atomically enable or roll back Android downloads on the pinned v3 relay."""
import argparse
import contextlib
import fcntl
import hashlib
import json
import os
from pathlib import Path
import stat
import sys
import tempfile

TARGET = Path("/usr/local/libexec/reduction-public-sync/phone-command.py")
OLD = "6f9c28a0ae016fc17f51458980c206cc3092790b1371dd80d146bf2a5c06b7d2"
NEW = "c3e071e6361919ef53bf6e5bf13fcdce502e9d7c8cf13a6c0ad436b8fe8f311a"


def require(ok, message):
    if not ok:
        raise ValueError(message)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def read_program(path):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "rb") as source:
        props = os.fstat(fd)
        require(stat.S_ISREG(props.st_mode), f"Expected a regular file: {path}")
        require(props.st_size <= 65536, f"Unexpected program size: {path}")
        attrs = {key: os.getxattr(fd, key) for key in os.listxattr(fd)}
        return source.read(), (props.st_uid, props.st_gid, stat.S_IMODE(props.st_mode), attrs)


def validate_routes(data, updates):
    # Only the two pinned byte strings reach exec. Do not run __main__, curl or an SSH command.
    script = {"__name__": "fixed_command_check"}
    exec(compile(data, "phone-command.py", "exec"), script)
    prefix, body = script["PREFIX"], script["JSON_BODY"]
    host, relay, command = script["HOST"], script["RELAY"], script["command"]
    for path, options in (("/personal/health", []), ("/personal/join", body),
                          ("/personal/exchange", body), ("/control/exchange", body),
                          ("/personal/parts", body)):
        request = [*prefix, *options, host + path]
        result = command(request)
        expected = ["curl", "--disable", "--silent", "--show-error", "--config", script["CONFIG"],
                    "--max-time", "60", "--noproxy", "*", *script["HEADERS"], *options, relay + path]
        require(result == expected, f"Unexpected forwarding command for {path}")
        require(command([*request, "--output", "/tmp/file"]) is None, "Extra curl arguments accepted")
    for path in ("/personal/pair", "/sync", "/personal/parts?extra=1"):
        require(command([*prefix, *body, host + path]) is None, f"Forbidden route accepted: {path}")
    require(command([*prefix, host + "/personal/parts"]) is None, "GET accepted for an original part")
    query = [*prefix, "-S", "-w", r"\n%{http_code}", host + "/update/manifest"]
    require(bool(command(query)) == updates, "Unexpected update command policy")
    require(command(query + ["-L"]) is None, "Extra flags accepted")


def versions():
    # Keep the installed host and reverse tunnel fixed, independent of SSH environment.
    template = read_program(Path(__file__).with_name("phone-command.py"))[0]
    new = (template[:template.index(b'HOST = ')] +
           b'HOST = "http://127.0.0.1:8780"\nRELAY = "http://127.0.0.1:18782"' +
           template[template.index(b'\n\ndef command'):])
    old = (new[:new.index(b'    # Rebuild only')] +
           new[new.index(b'    # /personal/pair'):]).replace(b'import re\n', b'')
    require(digest(old) == OLD and digest(new) == NEW, "Deployment template differs from pinned digests")
    validate_routes(old, False)
    validate_routes(new, True)
    return old, new


@contextlib.contextmanager
def staged(directory, data, metadata):
    fd, name = tempfile.mkstemp(prefix=".phone-command-stage-", dir=directory)
    path = Path(name)
    try:
        with os.fdopen(fd, "wb") as out:
            out.write(data)
            out.flush()
            uid, gid, mode, attrs = metadata
            props = os.fstat(fd)
            if (props.st_uid, props.st_gid) != (uid, gid):
                os.fchown(fd, uid, gid)
            os.fchmod(fd, mode)
            for key in set(os.listxattr(fd)) - attrs.keys():
                os.removexattr(fd, key)
            for key, value in attrs.items():
                if key not in os.listxattr(fd) or os.getxattr(fd, key) != value:
                    os.setxattr(fd, key, value)
            os.fsync(fd)
        require(read_program(path) == (data, metadata), "Staged bytes, owner, mode or xattrs differ")
        yield path
    finally:
        try:
            path.unlink()
        except FileNotFoundError:
            pass


def update(action, target):
    require(target.is_absolute() and target.name == TARGET.name, "Supply an absolute phone-command.py path")
    directory = target.parent
    backup = directory / (".phone-command.py.before-" + OLD)
    dirfd = os.open(directory, os.O_RDONLY | os.O_DIRECTORY)
    try:
        fcntl.flock(dirfd, fcntl.LOCK_SH if action == "check" else fcntl.LOCK_EX)
        original, metadata = read_program(target)
        require(metadata[2] & 0o111, "The installed forced command lacks execute permission")
        old, new = versions()
        require(original in (old, new), f"Unrecognized installed SHA-256 {digest(original)}")
        try:
            archived, _ = read_program(backup)
            require(archived == old, "Backup exists with a different digest")
        except FileNotFoundError:
            archived = None
        if action == "apply" and archived is None:
            require(original == old, "Already upgraded without this verified backup")
            with staged(directory, old, metadata) as tmp:
                os.link(tmp, backup)
                os.fsync(dirfd)
            archived, _ = read_program(backup)
            require(archived == old, "Backup verification failed")
        wanted = original if action == "check" else new if action == "apply" else old
        if wanted != original:
            require(archived == old, "Verified rollback backup required")
            with staged(directory, wanted, metadata) as tmp:
                require(read_program(target) == (original, metadata), "Installed file changed before replacement")
                os.replace(tmp, target)
                os.fsync(dirfd)
        result, checked_meta = read_program(target)
        require(result == wanted and checked_meta == metadata, "Installed bytes or security metadata changed")
        validate_routes(result, result == new)
        return dict(action=action, before=digest(original), after=digest(result),
                    updates=result == new, direct_pair=False, rollback_ready=archived == old,
                    backup=str(backup) if archived == old else None)
    finally:
        os.close(dirfd)


def rehearse():
    baseline, candidate = versions()
    with tempfile.TemporaryDirectory(prefix="reduction-forced-command-") as tmp:
        directory = Path(tmp)
        target = directory / TARGET.name
        target.write_bytes(baseline)
        target.chmod(0o750)
        os.setxattr(target, "user.reduction_rehearsal", b"preserve")
        metadata = read_program(target)[1]
        protected = {}
        for name in ("authorized_keys", "phone-curl.conf", "sshd_config", "account-record"):
            sentinel = directory / name
            sentinel.write_bytes(("isolated sentinel: " + name).encode())
            protected[name] = read_program(sentinel)
        files = set(directory.iterdir())
        require(not update("check", target)["updates"] and set(directory.iterdir()) == files, "Check modified fixture")
        target.write_bytes(baseline + b"\n")
        try:
            update("apply", target)
        except ValueError:
            pass
        else:
            raise ValueError("Unknown digest was accepted")
        require(target.read_bytes() == baseline + b"\n" and set(directory.iterdir()) == files, "Unknown bytes modified")
        target.write_bytes(baseline)
        applied = update("apply", target)
        backup = Path(applied["backup"])
        require(read_program(target) == (candidate, metadata) and read_program(backup) == (baseline, metadata),
                "Install or backup changed security metadata")
        require(update("apply", target)["before"] == NEW and update("check", target)["updates"], "Apply retry failed")
        backup.write_bytes(baseline + b"\n")
        try:
            update("rollback", target)
        except ValueError:
            pass
        else:
            raise ValueError("Modified rollback backup was accepted")
        require(read_program(target) == (candidate, metadata), "Failed rollback changed target")
        backup.write_bytes(baseline)
        require(update("rollback", target)["after"] == OLD and update("rollback", target)["before"] == OLD,
                "Rollback or retry failed")
        require(read_program(target) == (baseline, metadata), "Rollback lost original bytes or metadata")
        require(set(directory.iterdir()) == files | {backup}, "Unexpected fixture files")
        require(all(read_program(directory / name) == value for name, value in protected.items()), "Sentinel changed")
        return dict(action="rehearse", old=OLD, new=NEW, rollback=OLD, direct_pair=False,
                    metadata_preserved=True, sentinels_preserved=True, foreign_digests_rejected=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("check", "apply", "rollback", "rehearse"))
    parser.add_argument("--target", type=Path, default=TARGET, help="use another absolute path for a rehearsal")
    args = parser.parse_args()
    try:
        result = rehearse() if args.action == "rehearse" else update(args.action, args.target)
        print(json.dumps(result, sort_keys=True))
    except (OSError, ValueError) as error:
        sys.exit(str(error))
