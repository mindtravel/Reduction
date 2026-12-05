"""Reuse the sealed candidate's version-independent Gradle output while stamping a release.

The internal candidate already ran ``:platform:windows:installDist`` for the same frozen
source.  That distribution only carries the source manifest, never the release version or
channel, so ``prepare`` can restore the saved task output instead of compiling the desktop
JVM graph a second time.  Android output is deliberately not reused: its version and channel
are compiled into ``BuildConfig`` and the classes that read it.
"""
import os
from pathlib import Path, PurePosixPath
import tarfile
import tempfile

from android_transport import require, sha

DISTRIBUTION = "desktop-distribution.tar"
FIELD = "desktopDistribution"


def _archive(distribution, target):
    """Write a reproducible tar so the same task output always has the same digest."""
    with tarfile.open(target, "w", format=tarfile.PAX_FORMAT) as archive:
        for path in sorted(Path(distribution).rglob("*")):
            if path.is_symlink():
                continue
            relative = path.relative_to(distribution).as_posix()
            info = archive.gettarinfo(str(path), arcname=relative)
            info.mtime, info.uid, info.gid = 0, 0, 0
            info.uname = info.gname = ""
            if path.is_file():
                with path.open("rb") as stream:
                    archive.addfile(info, stream)
            else:
                archive.addfile(info)


def retain_distribution(publish, distribution, source_id):
    """Save ``installDist`` output under the sealed source id and return its receipt."""
    publish, distribution = Path(publish).resolve(), Path(distribution).resolve()
    target = publish / DISTRIBUTION
    if target.exists() or target.is_symlink():
        require(target.is_file() and not target.is_symlink(), "Invalid retained desktop distribution")
        digest = sha(target)
    else:
        require(distribution.is_dir() and distribution.resolve() == distribution,
                "Missing desktop distribution to retain")
        with tempfile.TemporaryDirectory(dir=publish, prefix=".distribution-") as directory:
            staged = Path(directory) / DISTRIBUTION
            _archive(distribution, staged)
            digest = sha(staged)
            os.replace(staged, target)
    return {"name": DISTRIBUTION, "sha256": digest, "sourceId": source_id}


def reusable(folder, record, source_id):
    """Return the retained distribution receipt only when it belongs to this sealed source."""
    entry = record.get(FIELD) if isinstance(record, dict) else None
    if not isinstance(entry, dict) or entry.get("sourceId") != source_id:
        return None
    name = entry.get("name")
    require(name == DISTRIBUTION, "Invalid retained desktop distribution name")
    archive = Path(folder) / name
    digest = entry.get("sha256")
    require(isinstance(digest, str) and len(digest) == 64 and archive.is_file() and not archive.is_symlink(),
            "Sealed desktop distribution is missing")
    require(sha(archive) == digest, "Sealed desktop distribution is damaged")
    return entry


def restore(folder, entry, target):
    """Extract the retained ``installDist`` output into a fresh frozen source tree."""
    archive = Path(folder) / entry["name"]
    require(archive.is_file() and not archive.is_symlink() and sha(archive) == entry["sha256"],
            "Sealed desktop distribution changed")
    target = Path(target)
    require(not target.exists() or (target.is_dir() and not any(target.iterdir())),
            "Refusing to overwrite a non-empty desktop distribution")
    target.mkdir(parents=True, exist_ok=True)
    with tarfile.open(archive) as files:
        for item in files:
            require(item.isfile() or item.isdir(), "Unexpected link or special file in desktop distribution")
            name = PurePosixPath(item.name)
            require(not name.is_absolute() and ".." not in name.parts
                    and "\\" not in item.name and ":" not in item.name,
                    "Unsafe path in desktop distribution")
        files.extractall(target, filter="data")


def verify_stored(folder, record):
    """Check a stored candidate's optional retained distribution without requiring it."""
    entry = record.get(FIELD) if isinstance(record, dict) else None
    if entry is None:
        return
    folder = Path(folder)
    require(isinstance(entry, dict) and entry.get("name") == DISTRIBUTION
            and entry.get("sourceId") == folder.name and isinstance(entry.get("sha256"), str),
            "Invalid stored desktop distribution receipt")
    require((folder / DISTRIBUTION).is_file() and not (folder / DISTRIBUTION).is_symlink()
            and sha(folder / DISTRIBUTION) == entry["sha256"],
            "Stored desktop distribution is damaged")
