"""Private release-state primitives shared by internal builds and prepare runs."""
import json
import os
from pathlib import Path
import re
import tempfile

VERSION = re.compile(r"(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}")


def next_release(state):
    """Version and lowest code after the newest Beta seal; seals are the only version record."""
    newest = ((0, 0, 0), 0)
    for path in (Path(state) / "beta").glob("*/seal.json"):
        if not VERSION.fullmatch(path.parent.name) or path.is_symlink():
            continue
        try:
            seal = json.loads(path.read_bytes())
        except (OSError, ValueError):
            continue
        if isinstance(seal, dict) and type(seal.get("code")) is int:
            newest = max(newest, (tuple(map(int, path.parent.name.split("."))), seal["code"]))
    (major, minor, patch), code = newest
    return f"{major}.{minor}.{patch + 1}", code + 1


def build_dir(state):
    """The Beta build directory; a legacy internal/ folder is renamed once on first use."""
    state = Path(state)
    build, legacy = state / "build", state / "internal"
    if legacy.is_dir() and not legacy.is_symlink() and not os.path.lexists(build):
        os.rename(legacy, build)
        sync_directory(state)
    return build


def sync_directory(path):
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def atomic_json(path, value):
    fd, tmp = tempfile.mkstemp(prefix=".receipt-", dir=path.parent)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(value, f, ensure_ascii=False, indent=2)
            f.write("\n")
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, path)
        sync_directory(path.parent)
    finally:
        Path(tmp).unlink(missing_ok=True)


def worker_identity(pid):
    # PID alone is ambiguous after a worker exits or the release machine reboots.
    if type(pid) is not int or pid < 1:
        return None
    try:
        boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
        fields = Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()
        return None if fields[0] in ("Z", "X") else f"{boot}:{fields[19]}"
    except OSError:
        return None
