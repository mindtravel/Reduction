"""Source selection, capture and restore shared by CI and internal builds on Linux/WSL."""
import argparse
import collections
import contextlib
from concurrent.futures import ThreadPoolExecutor
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import re
import stat
import subprocess
import tarfile
import tempfile
import threading
from zipfile import ZipFile

from android_transport import require, sha
from source_layout import version_file


def model_input_paths(android):
    assets = f"{android}/resources/assets" if android == "platform/android" else f"{android}/src/main/assets"
    names = [f"{android}/libs/sherpa-onnx-arm64.aar", f"{assets}/vad/silero_vad.onnx"]
    for group in ("kws", "kws-en"):
        names.extend(f"{assets}/{group}/{name}" for name in
                     ("encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt", "keywords.txt"))
    return names


# The model recipe produces these ignored compiler inputs under the current checkout layout.
MODEL_INPUTS = set(model_input_paths("platform/android"))
# What a build leaves behind inside a snapshot. Two tracked folders are themselves named `build`.
GENERATED_DIRS = {"build", "node_modules", "__pycache__", ".gradle", ".git", ".kotlin"}
TRACKED_BUILD_DIRS = ("dev/build/", "dev/checks/dev/build/")
# Reading independent source files from a Windows-mounted tree is latency-bound; a small
# pool keeps the same checks while overlapping file reads.
SOURCE_READ_WORKERS = 4


def _map_reads(read, names, workers=None):
    """Read names with bounded concurrency, returning results in input order."""
    names = list(names)
    if not names:
        return []
    bound = max(1, min(workers or SOURCE_READ_WORKERS, len(names)))
    with ThreadPoolExecutor(max_workers=bound) as pool:
        return list(pool.map(read, names))


def safe_name(name):
    path = PurePosixPath(name)
    return (not path.is_absolute() and bool(path.parts) and str(path) == name and ".." not in path.parts
            and not any(ch in name for ch in "\\:\r\n\0"))


def selected(name):
    """Source is what git tracks. This only tells a snapshot's build output apart from it."""
    require(safe_name(name), "Invalid Git input path")
    for prefix in TRACKED_BUILD_DIRS:
        if name.startswith(prefix):
            name = name[len(prefix):]
    return not GENERATED_DIRS.intersection(PurePosixPath(name).parts[:-1])


def git(repo, *args):
    return subprocess.check_output(["git", "--no-optional-locks", "-c", "core.fsmonitor=false", *args],
                                   cwd=repo, env={**os.environ, "GIT_TERMINAL_PROMPT": "0"})


@contextlib.contextmanager
def source_reader(repo):
    """Pin directory handles during the scan; a renamed directory cannot redirect a read outside the tree."""
    with contextlib.ExitStack() as stack:
        flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
        handles = {(): os.open(repo, flags)}
        stack.callback(os.close, handles[()])
        lock = threading.RLock()

        def directory(parts):
            with lock:
                if parts not in handles:
                    parent = directory(parts[:-1])
                    try:
                        fd = os.open(parts[-1], flags, dir_fd=parent)
                    except NotADirectoryError:
                        if stat.S_ISLNK(os.stat(parts[-1], dir_fd=parent, follow_symlinks=False).st_mode):
                            raise ValueError(f"Linked input directory: {'/'.join(parts)}") from None
                        raise FileNotFoundError("Tracked source directory removed") from None
                    handles[parts] = fd
                    stack.callback(os.close, fd)
                return handles[parts]

        def read(name):
            path = PurePosixPath(name)
            try:
                fd = os.open(path.name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK,
                             dir_fd=directory(path.parts[:-1]))
            except FileNotFoundError:
                return None  # deleted but still tracked
            with os.fdopen(fd, "rb") as f:
                before = os.fstat(fd)
                require(stat.S_ISREG(before.st_mode), f"Non-regular build input: {name}")
                data = f.read()
                after = os.fstat(fd)
                require((before.st_size, before.st_mtime_ns, before.st_ctime_ns) ==
                        (after.st_size, after.st_mtime_ns, after.st_ctime_ns), f"Input changed: {name}")
            require(not re.search(rb"(?m)^-----BEGIN (?:[A-Z0-9]+ )*PRIVATE KEY-----", data),
                    f"Private key material in build input: {name}")
            mode = 0o755 if name == "gradlew" or path.suffix == ".sh" or data.startswith(b"#!") else 0o644
            return data, mode

        yield read


def inventory(repo):
    paths = git(repo, "ls-files", "--cached", "--others", "--exclude-standard", "-z").decode("utf-8")
    # --exclude-standard filters untracked files in the first listing; apply it to indexed paths too.
    ignored = git(repo, "ls-files", "--cached", "--ignored", "--exclude-standard", "-z").decode("utf-8")
    candidates = set(paths.split("\0")).difference(ignored.split("\0")) | MODEL_INPUTS
    names = sorted(name for name in candidates if name and selected(name))
    with source_reader(repo) as read:
        def inspect(name):
            item = read(name)
            if item is None:
                return name, None
            data, mode = item
            return name, [hashlib.sha256(data).hexdigest(), mode]

        rows = _map_reads(inspect, names)
    records = {name: record for name, record in rows if record is not None}
    require(version_file(repo).relative_to(repo).as_posix() in records and "settings.gradle.kts" in records,
            "Incomplete Reduction sources")
    require(len({n.casefold() for n in records}) == len(records), "Case-colliding input names on Windows")
    return records


def source_paths(root):
    """List the source files the release carries, from a checkout or a frozen snapshot.

    A git checkout answers from the index so ignored build output stays out. A frozen
    snapshot is the extracted archive of these same files and has no repository, so the
    same answer comes from walking it and applying `selected` to each regular file.
    """
    root = Path(root)
    if (root / ".git").exists():
        return sorted(inventory(root))
    found = []
    for directory, dirnames, filenames in os.walk(root):
        dirnames[:] = sorted(d for d in dirnames if d != ".git")
        for name in sorted(filenames):
            path = Path(directory) / name
            if path.is_symlink() or not path.is_file():
                continue
            relative = path.relative_to(root).as_posix()
            if selected(relative):
                found.append(relative)
    return sorted(found)


def manifest_paths(root):
    """The installed fingerprint's production source, without tests, docs or checks."""
    excluded = ("docs/", "dev/checks/", "tests/")
    excluded_parts = {"test", "tests", "androidTest", "instrumentation", "testFixtures"}
    return [name for name in source_paths(root)
            if not name.startswith(excluded)
            and not excluded_parts.intersection(PurePosixPath(name).parts[:-1])
            and not re.search(r"\.(?:test|type-test)\.", PurePosixPath(name).name)]


def verify_compiled_inputs(manifest, source_hashes):
    entries = {}
    for line in manifest.decode("utf-8").splitlines():
        digest, name = line.split("  ", 1)
        require(re.fullmatch(r"[0-9a-f]{64}", digest) and safe_name(name) and name not in entries,
                "Invalid build manifest")
        require(name in source_hashes, f"Build input missing or excluded from source archive: {name}")
        require(source_hashes[name] == digest, f"Build input changed after compilation: {name}")
        entries[name] = digest
    require(entries, "Empty build manifest")
    return entries


def worktree_identity(repo):
    """Record the commit and a content digest of every uncommitted path."""
    try:
        head = git(repo, "rev-parse", "--verify", "--quiet", "HEAD").decode("utf-8").strip()
    except subprocess.CalledProcessError:
        head = ""
    status = git(repo, "status", "--porcelain=v1", "-z", "--untracked-files=all")
    records = {}
    entries = status.split(b"\0")
    index = 0
    while index < len(entries):
        entry = entries[index]
        index += 1
        if not entry:
            continue
        code = entry[:2].decode("ascii", "replace")
        name = entry[3:].decode("utf-8", "surrogateescape")
        if code[:1] in ("R", "C") and index < len(entries):
            name = entries[index].decode("utf-8", "surrogateescape")
            index += 1
        path = Path(repo) / name
        try:
            if path.is_symlink():
                content = hashlib.sha256(b"link\0" + os.readlink(path).encode("utf-8", "surrogateescape")).hexdigest()
            elif path.is_file():
                content = sha(path)
            else:
                content = None
        except OSError:
            content = None
        records[name] = [code, content]
    digest = hashlib.sha256(json.dumps(records, sort_keys=True,
                                       separators=(",", ":")).encode("utf-8")).hexdigest()
    return {"head": head, "dirty": digest, "paths": records}


def changed_worktree_path(before, after):
    old, new = before.get("paths", {}), after.get("paths", {})
    for name in sorted(set(old) | set(new)):
        if old.get(name) != new.get(name):
            return name
    return None


def require_worktree_identity(repo, identity):
    current = worktree_identity(repo)
    if current["head"] == identity["head"] and current["dirty"] == identity["dirty"]:
        return current
    changed = changed_worktree_path(identity, current)
    detail = f" (changed: {changed})" if changed else ""
    raise ValueError(f"Development inputs changed during capture; retry the new snapshot{detail}")


def write_source_archive(repo, archive, records, identity=None):
    """Publish a reproducible tar only after its bytes and the final worktree inventory agree."""
    if identity is None:
        identity = worktree_identity(repo)
    with tempfile.TemporaryDirectory(dir=archive.parent) as temp:
        staged = Path(temp) / "source.tar"
        with source_reader(repo) as read, tarfile.open(staged, "w", format=tarfile.PAX_FORMAT) as tar:
            items = sorted(records.items())

            def load(item):
                name, (digest, mode) = item
                require(selected(name), f"Excluded source archive input: {name}")
                read_item = read(name)
                require(read_item is not None, f"Input removed while freezing: {name}")
                data, actual_mode = read_item
                require(actual_mode == mode and hashlib.sha256(data).hexdigest() == digest,
                        f"Input changed while freezing: {name}")
                return name, data, mode

            workers = max(1, min(SOURCE_READ_WORKERS, len(items)))
            pending = collections.deque()
            iterator = iter(items)
            with ThreadPoolExecutor(max_workers=workers) as pool:
                def fill():
                    while len(pending) < workers:
                        try:
                            item = next(iterator)
                        except StopIteration:
                            return
                        pending.append(pool.submit(load, item))

                fill()
                while pending:
                    name, data, mode = pending.popleft().result()
                    info = tarfile.TarInfo(name)
                    info.size, info.mode = len(data), mode
                    tar.addfile(info, io.BytesIO(data))
                    fill()
        require(inventory(repo) == records, "Development inputs changed during capture; retry the new snapshot")
        require_worktree_identity(repo, identity)
        staged.replace(archive)
    return identity


def unpack_source(archive, target, expected):
    require(sha(archive) == expected, "Frozen source archive changed")
    with tarfile.open(archive) as files:
        for entry in files:
            require(entry.isfile() or entry.isdir(), "Unexpected link or special file in source archive")
            files.extract(entry, target, filter="data")


def write_ci_inputs(root, distribution, output):
    records = inventory(root)
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as directory:
        stage = Path(directory)
        with tarfile.open(stage / "desktop.tar", "w") as archive:
            archive.add(distribution, arcname="distribution")
        # Validate the JAR that will actually be handed to the Windows job.
        with tarfile.open(stage / "desktop.tar") as archive:
            with archive.extractfile("distribution/lib/desktop.jar") as member, ZipFile(member) as jar:
                manifest = jar.read("reduction-source-manifest.txt")
        verify_compiled_inputs(manifest, {name: digest for name, (digest, _) in records.items()})

        write_source_archive(root, stage / "source.tar", records)
        receipt = {"schema": 1, "sourceVersion": hashlib.sha256(manifest).hexdigest()}
        for name in ("source.tar", "desktop.tar"):
            receipt[name] = sha(stage / name)
        (stage / "inputs.json").write_text(json.dumps(receipt, indent=2) + "\n", encoding="utf-8")
        output.mkdir(exist_ok=True)
        for name in ("source.tar", "desktop.tar", "inputs.json"):
            (stage / name).replace(output / name)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--distribution", type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--list-production", type=Path, metavar="ROOT",
                        help="print the production source names Gradle fingerprints under ROOT")
    args = parser.parse_args()
    if args.list_production is not None:
        for name in manifest_paths(args.list_production.resolve()):
            print(name)
    else:
        if args.distribution is None or args.output is None:
            parser.error("--distribution and --output are required")
        write_ci_inputs(Path(__file__).resolve().parents[2], args.distribution.resolve(), args.output.resolve())
