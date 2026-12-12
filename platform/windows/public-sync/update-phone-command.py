#!/usr/bin/env python3
"""Atomically add or roll back the one v3 route in an already installed Linux SSH forced command."""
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
OLD = "7b67cbbb013b45af6dd6fc1abe2cbb4f638e0f132e6bb142fb4d7694b81fa0a5"
NEW = "6f9c28a0ae016fc17f51458980c206cc3092790b1371dd80d146bf2a5c06b7d2"
ANCHOR = b'("/personal/exchange", JSON_BODY),'
WITH_PARTS = ANCHOR + b' ("/personal/parts", JSON_BODY),'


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


def validate_routes(data, has_parts):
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
        if path == "/personal/parts" and not has_parts:
            require(result is None, "Old program unexpectedly accepts the parts route")
        else:
            expected = ["curl", "--disable", "--silent", "--show-error", "--config", script["CONFIG"],
                        "--max-time", "60", "--noproxy", "*", *script["HEADERS"], *options, relay + path]
            require(result == expected, f"Unexpected forwarding command for {path}")
        require(command([*request, "--output", "/tmp/file"]) is None, "Extra curl arguments accepted")
    for path in ("/personal/pair", "/sync", "/personal/parts?extra=1"):
        require(command([*prefix, *body, host + path]) is None, f"Forbidden route accepted: {path}")
    require(command([*prefix, host + "/personal/parts"]) is None, "GET accepted for an original part")


def versions(data):
    actual = digest(data)
    if actual == OLD:
        require(data.count(ANCHOR) == 1, "Missing unique route anchor")
        old, new = data, data.replace(ANCHOR, WITH_PARTS, 1)
    elif actual == NEW:
        require(data.count(WITH_PARTS) == 1, "Missing unique parts route")
        old, new = data.replace(WITH_PARTS, ANCHOR, 1), data
    else:
        raise ValueError(f"Unrecognized installed SHA-256 {actual}")
    require(digest(old) == OLD and digest(new) == NEW, "Single-route change failed its pinned digest")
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
        old, new = versions(original)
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
                    parts=result == new, direct_pair=False, rollback_ready=archived == old,
                    backup=str(backup) if archived == old else None)
    finally:
        os.close(dirfd)


def rehearse(reference):
    baseline, candidate = versions(read_program(reference)[0])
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
        require(not update("check", target)["parts"] and set(directory.iterdir()) == files, "Check modified fixture")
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
        require(update("apply", target)["before"] == NEW and update("check", target)["parts"], "Apply retry failed")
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
        result = rehearse(args.target) if args.action == "rehearse" else update(args.action, args.target)
        print(json.dumps(result, sort_keys=True))
    except (OSError, ValueError) as error:
        sys.exit(str(error))
