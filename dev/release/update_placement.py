"""Place a sealed phone release in the desktop's local update directory.

The install stage copies the manifest's APK, patch and asset bundle first, verifies each
SHA-256, and only then atomically replaces ``manifest.json``. A failure leaves the previous
manifest and the old version usable. Files referenced by the current and previous manifests
are kept; older files are removed.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import tempfile
import uuid

MANIFEST = "manifest.json"
NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]*")


def sha(path):
    digest = hashlib.sha256()
    with Path(path).open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def referenced_files(manifest):
    files = []
    def add(name, digest):
        require(isinstance(name, str) and NAME.fullmatch(name), "Invalid update file name")
        require(isinstance(digest, str) and re.fullmatch(r"[a-f0-9]{64}", digest),
                "Invalid update file digest")
        for existing, existing_digest in files:
            if existing == name:
                require(existing_digest == digest, "Conflicting duplicate update file")
                return
        files.append((name, digest))
    add(manifest.get("apk"), manifest.get("sha256"))
    patch = manifest.get("patch")
    if patch is not None:
        require(isinstance(patch, dict), "Invalid patch entry")
        add(patch.get("apk"), patch.get("sha256"))
    if "assetsZip" in manifest:
        add(manifest.get("assetsZip"), manifest.get("assetsSha256"))
    windows = manifest.get("windows")
    if windows is not None:
        require(isinstance(windows, dict), "Invalid windows entry")
        add(windows.get("zip"), windows.get("sha256"))
    entries = manifest.get("files")
    if entries is not None:
        require(isinstance(entries, list), "Invalid files list")
        for entry in entries:
            require(isinstance(entry, dict), "Invalid file entry")
            add(entry.get("name"), entry.get("sha256"))
    require(len({name for name, _ in files}) == len(files), "Duplicate update file name")
    return files


def file_entries(files, source):
    """Every placed manifest names each file with its size, so the phone can check the bytes."""
    return [{"name": name, "size": (Path(source) / name).stat().st_size, "sha256": digest}
            for name, digest in files]


def require(ok, message):
    if not ok:
        raise ValueError(message)


def _atomic_file(destination, name, source, digest):
    temporary = destination / f".{name}.{uuid.uuid4().hex}.tmp"
    try:
        shutil.copyfile(source, temporary)
        require(sha(temporary) == digest, f"Update file digest differs: {name}")
        os.chmod(temporary, 0o600)
        os.replace(temporary, destination / name)
    finally:
        temporary.unlink(missing_ok=True)


def _replace_manifest(destination, raw):
    temporary = destination / f".{MANIFEST}.{uuid.uuid4().hex}.tmp"
    try:
        with temporary.open("wb") as stream:
            stream.write(raw)
            stream.flush()
            os.fsync(stream.fileno())
        os.chmod(temporary, 0o600)
        os.replace(temporary, destination / MANIFEST)
        directory = os.open(destination, os.O_RDONLY)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
    finally:
        temporary.unlink(missing_ok=True)


def place(seal_path, source, destination):
    seal_path, source, destination = Path(seal_path), Path(source), Path(destination)
    seal = json.loads(seal_path.read_bytes())
    raw = (source / MANIFEST).read_bytes()
    require(sha(source / MANIFEST) == seal["manifest"], "Sealed manifest changed")
    manifest = json.loads(raw)
    require(manifest["versionName"] == seal["version"] and manifest["versionCode"] == seal["code"],
            "Sealed manifest identity differs from the seal")
    files = referenced_files(manifest)
    previous_raw = (destination / MANIFEST).read_bytes() if (destination / MANIFEST).is_file() else None
    previous = referenced_files(json.loads(previous_raw)) if previous_raw is not None else []

    destination.mkdir(mode=0o700, parents=True, exist_ok=True)
    os.chmod(destination, 0o700)
    for name, digest in files:
        origin = source / name
        require(origin.is_file() and not origin.is_symlink(), f"Missing sealed update file: {name}")
        require(sha(origin) == digest, f"Sealed update file digest differs: {name}")
        if (destination / name).is_file() and sha(destination / name) == digest:
            continue
        _atomic_file(destination, name, origin, digest)
        require(sha(destination / name) == digest, f"Placed update file digest differs: {name}")

    entries = file_entries(files, source)
    if manifest.get("files") != entries:
        placed = dict(manifest)
        placed["files"] = entries
        raw = (json.dumps(placed, ensure_ascii=False) + "\n").encode()

    # The manifest is the switch; until it is replaced the old version stays selected.
    _replace_manifest(destination, raw)

    keep = {MANIFEST} | {name for name, _ in files} | {name for name, _ in previous}
    removed = []
    for path in destination.iterdir():
        if path.name in keep or path.is_dir():
            continue
        if path.is_file() and not path.is_symlink():
            path.unlink()
            removed.append(path.name)
    return {"channel": seal["channel"], "version": seal["version"], "files": [name for name, _ in files],
            "removed": sorted(removed)}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seal", type=Path, required=True)
    parser.add_argument("--source", type=Path, required=True)
    parser.add_argument("--destination", type=Path, required=True)
    args = parser.parse_args(argv)
    print(json.dumps(place(args.seal, args.source, args.destination), ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
