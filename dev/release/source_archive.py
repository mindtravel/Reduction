"""Source selection, capture and restore shared by CI and internal builds on Linux/WSL."""
import argparse
import contextlib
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
from zipfile import ZipFile

from android_transport import require, sha
from source_layout import source_layout, version_file


def model_input_paths(android):
    assets = f"{android}/resources/assets" if android == "platform/android" else f"{android}/src/main/assets"
    names = [f"{android}/libs/sherpa-onnx-arm64.aar", f"{assets}/vad/silero_vad.onnx"]
    for group in ("kws", "kws-en"):
        names.extend(f"{assets}/{group}/{name}" for name in
                     ("encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt", "keywords.txt"))
    return names


# The model recipe produces these ignored compiler inputs under either supported checkout layout.
MODEL_INPUTS = set(model_input_paths("platform/android") + model_input_paths("device/android") + model_input_paths("app"))
LEGACY_ROOT_FILES = {"build.sh", "desktop.sh", "version.properties", "device/android/build.gradle.kts"}
ROOT_FILES = {
    "LICENSE",
    "build.gradle.kts", "settings.gradle.kts", "gradle.properties", "dev/release/version.properties",
    "gradlew", "gradlew.bat",
    "docs/plugin/standard/tasks/question-inbox.md", "docs/platform/windows/pet-reply.md",
    # Read by behaviour checks that build against the frozen source.
    "docs/plugin/standard/cards/card-directory.md", "docs/overview/mermaid.min.js",
    "docs/plugin/standard/settings/shared-model-settings.md",
    "docs/data/sync/model-settings.md",
    "docs/plugin/harness/harness-loop-contract.md", "docs/overview/agent-workflow.md",
    "docs/plugin/harness/model-harness-protocol.md",
    "docs/plugin/model/model-harness-boundary.md",
    "docs/plugin/standard/settings/model-resolution.md",
    "docs/overview/task-result-delivery.md",
    "docs/plugin/standard/chat/chat-composer.md", "docs/plugin/standard/chat/chat-stream-recovery.md",
    "docs/plugin/standard/chat/attachments.md",
    "docs/plugin/standard/chat/chat-input-performance.md",
    "docs/plugin/standard/voice/gpt-realtime.md",
    "docs/plugin/standard/settings/plugin-pages.md",
    "docs/data/storage/card-management.md",
    "docs/plugin/standard/cards/card-lookup.md", "docs/plugin/standard/cards/format/copy-selection.md",
    "docs/logging/diagnostics/README.md",
    "docs/plugin/harness/agent-company/superagent-sessions.md",
    "docs/plugin/harness/agent-company/superagent-runtime.md",
    "docs/plugin/harness/agent-company/superagent-management-api.md",
    "docs/plugin/harness/agent-company/superagent-management.md",
    "docs/plugin/standard/tasks/superagent-management.md",
    "docs/plugin/standard/tasks/superagent-workspace-ui.md",
    "docs/plugin/harness/agent-company/superagent-desktop-host.md",
    "docs/plugin/harness/agent-company/superagent-conversation-delivery.md",
    "docs/plugin/harness/agent-company/superagent-assistant-tools.md",
    "docs/plugin/harness/agent-company/superagent-tools.md",
    "docs/platform/windows/superagent-workspaces.md",
    "docs/platform/android/assistant-workspaces.md",
    "docs/platform/android/update.md", "docs/platform/windows/microphone.md", "docs/platform/windows/pen-annotation.md",
    "services/account/deploy/publish-proxy.py", "services/account/deploy/test_publish_proxy.py",
    "services/account/deploy/Caddyfile.fragment", "dev/deploy/proxy_config.py",
    "docs/dev/release-downloads.md", "docs/dev/release-boundary.md", "docs/dev/release-migration.md",
    "docs/platform/android/ssh-transport.md",
    "docs/platform/android/computer-connection.md",
    "docs/platform/android/phone-control-retry.md",
    "dev/checks/package.json", "dev/checks/package-lock.json",
    # The committed profile example is the shape the desktop and benchmark start from;
    # it is the only tracked path under dev/local (everything else there is secret or local state).
    "dev/local/profile-template.example/integrations.json", "dev/local/profile-template.example/settings.json", "dev/local/profile-template.example/workflow/tools.json", "dev/local/profile-template.example/workflow/workspaces.json",
}
APP_MODULE_DIRS = ("app/desktop-host/", "app/desktop-superagent-host/", "app/desktop-common/")
SOURCE_DIRS = APP_MODULE_DIRS + (
    "device/android/src/", "config/", "plugin/core/src/",
    "shared/web/", "device/windows/src/",
    "device/windows/card/", "device/windows/public-sync/", "plugin/prompt/", "plugin/skill/",
    "plugin/harness/", "plugin/tool/", "dev/checks/", "dev/fixtures/", "dev/build/", "dev/release/", "tests/",
    "dev/maintenance/", "dev/device/", "dev/workflow/",
    "platform/",
    "runtime/", "data/", "logging/", "plugin/standard/", "plugin/model/", "plugin/device/", "plugin/skin/",
    "docs/overview/", "docs/dev/", "services/account/",
)
SKIP_DIRS = {
    "build", "dist", "out", "node_modules", "target", "__pycache__", "backup", "backups", "keystore",
    "runtime", "runtime-data", "venv", "secrets", "credentials", "userdata", "user-data", "captures", "staging", "logs", "personal-log", "native-agent-runs",
}
SECRET_NAMES = {"local.env", "local.properties", "keystore.properties", "auth.json", "credentials.json",
                "service-account.json", "secrets.json", "secrets.yml", "secrets.yaml", "credentials.yml", "credentials.yaml",
                "id_rsa", "id_ed25519", "id_ecdsa", "known_hosts", "authorized_keys"}
SECRET_SUFFIXES = {".env", ".jks", ".keystore", ".p12", ".pfx", ".pem", ".key", ".sqlite", ".sqlite3",
                   ".db", ".log", ".bak", ".apk", ".exe", ".pyc", ".class", ".header", ".ppk", ".p8", ".token"}


def safe_name(name):
    path = PurePosixPath(name)
    return (not path.is_absolute() and bool(path.parts) and str(path) == name and ".." not in path.parts
            and not any(ch in name for ch in "\\:\r\n\0"))


def selected(name):
    require(safe_name(name), "Invalid Git input path")
    if name in (".gitattributes", "dev/build/superagent-client/.gitattributes",
                "plugin/harness/superagent/panel/ui/.gitattributes"):
        return True  # Preserve the panel's pinned source bytes and checkout rules.
    if name in (".githooks/pre-commit", ".githooks/pre-push"):
        # The release checks exercise these hooks from the frozen tree too, where there is
        # no .git to supply them, so the hooks travel with the source.
        return True
    if name.startswith("runtime/api/resources/prompts/catalog/") and (
            name.endswith(".txt") or name.endswith(".json")):
        # Catalog ids may use a `runtime/` namespace. The catalog is source, not runtime data;
        # dropping its bodies makes ModelText fail at class initialization in the frozen tree.
        return True
    p = PurePosixPath(name)
    if name == "dev/release/requirements.env":
        return True  # The committed contract template is source, not a local .env secret.
    # A mirrored build-tool test directory is source, while its nested build outputs are not.
    workflow = p.parent == PurePosixPath(".github/workflows") and p.suffix in {".yml", ".yaml"}
    if p.parts[:4] == ("dev", "checks", "dev", "build"):
        source_parts = p.parts[4:]
    elif p.parts[:3] == ("dev", "checks", "runtime"):
        source_parts = p.parts[3:]
    elif p.parts[:4] == ("plugin", "harness", "superagent", "runtime"):
        source_parts = p.parts[4:]
    elif p.parts[:5] == ("tests", "plugin", "harness", "superagent", "runtime"):
        source_parts = p.parts[5:]
    elif re.fullmatch(r"runtime/[^/]+/(?:[^/]*\.gradle\.kts|(?:src|resources|test)/.+)", name):
        # The top-level runtime namespace is production source, not a user runtime-data directory.
        source_parts = p.parts[1:]
    else:
        source_parts = p.parts[2:] if workflow or p.parts[:2] == ("dev", "build") else p.parts
    if (any(part.startswith(".") or part.lower() in SKIP_DIRS for part in source_parts)
            or p.name.lower() in SECRET_NAMES or p.suffix.lower() in SECRET_SUFFIXES
            or ".local." in p.name.lower() or p.name.lower().startswith(("local.env", ".env"))
            or p.name.lower().endswith(("-wal", "-shm", "-journal"))):
        return False
    if name in ROOT_FILES or name in LEGACY_ROOT_FILES or name in MODEL_INPUTS or workflow:
        return True
    if p.parent == PurePosixPath("plugin/core") and p.name.endswith(".gradle.kts"):
        return True
    if p.parent in (PurePosixPath("dev/checks/shared/web/design-baselines"),
                     PurePosixPath("dev/checks/plugin/standard/ui/design-baselines")):
        return p.suffix == ".png"
    if p.parts[:2] == ("dev", "checks") and {
        "screenshots", "evidence"
    }.intersection(p.parts[2:-1]):
        return False
    if re.fullmatch(r"shared/[^/]+/(build\.gradle\.kts|src/.+)", name):
        return True
    if p.parent == PurePosixPath("buildSrc") and p.name.endswith(".gradle.kts"):
        return True
    if p.parts[:2] == ("device", "windows") and len(p.parts) == 3:
        return p.suffix in {".ps1", ".sh", ".cmd", ".cs", ".py", ".ico", ".lock", ".json"}
    # settings.gradle.kts discovers app modules by their build files.
    if re.fullmatch(r"app/[^/]+/(?:(?:build\.gradle(?:\.kts)?)|(?:src|resources|test)/.+)", name):
        return True
    return name.startswith(SOURCE_DIRS)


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

        def directory(parts):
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
    records = {}
    standard = source_layout(repo).standard
    retired_roots = ("device/", "shared/", "plugin/core/", "plugin/features/", "plugin/prompt/", "app/", "desktop/")
    with source_reader(repo) as read:
        for name in sorted(candidates):
            if not name or not selected(name):
                continue
            item = read(name)
            if item is not None:
                require(not standard or name.startswith(APP_MODULE_DIRS) or not name.startswith(retired_roots),
                        f"Retired production source still exists beside the standard layout: {name}")
                data, mode = item
                records[name] = [hashlib.sha256(data).hexdigest(), mode]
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


def write_source_archive(repo, archive, records):
    """Publish a reproducible tar only after its bytes and the final worktree inventory agree."""
    identity = worktree_identity(repo)
    with tempfile.TemporaryDirectory(dir=archive.parent) as temp:
        staged = Path(temp) / "source.tar"
        with source_reader(repo) as read, tarfile.open(staged, "w", format=tarfile.PAX_FORMAT) as tar:
            for name, (digest, mode) in sorted(records.items()):
                require(selected(name), f"Excluded source archive input: {name}")
                item = read(name)
                require(item is not None, f"Input removed while freezing: {name}")
                data, actual_mode = item
                require(actual_mode == mode and hashlib.sha256(data).hexdigest() == digest,
                        f"Input changed while freezing: {name}")
                info = tarfile.TarInfo(name)
                info.size, info.mode = len(data), mode
                tar.addfile(info, io.BytesIO(data))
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
    parser.add_argument("--distribution", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    write_ci_inputs(Path(__file__).resolve().parents[2], args.distribution.resolve(), args.output.resolve())
