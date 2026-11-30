"""One verified npm dependency preparation owner for a frozen source tree.

The install lives in the tree that consumes it (``<package>/node_modules``) and a
receipt binds the exact package inputs, tool binaries and install recipe to every
file in that install.  A warm path re-hashes the recorded files instead of trusting
the directory name, a lockfile version or a timestamp.  New installs are produced
in a sibling staging directory and swapped in only after they verify, so ``npm ci``
never rewrites the directory that a consumer is reading.

Only the download cache is shared between trees.  Installed modules are not.
"""
from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import subprocess
import sys
import struct
import tempfile
import uuid
from contextlib import contextmanager

SCHEMA = 2
RECEIPT_NAME = ".reduction-install.json"
INSTALL_FLAGS = ("--ignore-scripts", "--prefer-offline", "--no-audit", "--no-fund")
RECIPE = {
    "schema": SCHEMA,
    "installer": "npm-ci-staging-swap",
    "receipt": RECEIPT_NAME,
    "verification": "full-file-manifest",
}
NOFOLLOW = getattr(os, "O_NOFOLLOW", 0)
CONFIG_KEYS = (
    "NPM_CONFIG_REGISTRY",
    "NPM_CONFIG_OFFLINE",
    "NPM_CONFIG_PREFER_OFFLINE",
    "NPM_CONFIG_PACKAGE_LOCK",
    "NPM_CONFIG_IGNORE_SCRIPTS",
    "NPM_CONFIG_AUDIT",
    "NPM_CONFIG_FUND",
    "NPM_CONFIG_ENGINE_STRICT",
    "NPM_CONFIG_LEGACY_PEER_DEPS",
    "NPM_CONFIG_STRICT_PEER_DEPS",
    "NPM_CONFIG_INSTALL_STRATEGY",
)

try:
    import fcntl
except ImportError:
    fcntl = None
try:
    import msvcrt
except ImportError:
    msvcrt = None


class Installed:
    def __init__(self, package_dir, key, identity, receipt, status, reason, cache_root):
        self.package_dir = Path(package_dir)
        self.key = key
        self.identity = identity
        self.receipt = receipt
        self.status = status
        self.reason = reason
        self.cache_root = Path(cache_root)

    @property
    def lock_path(self):
        return _lock_path(self.cache_root, self.package_dir, self.key)


def sha256_file(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def sha256_bytes(data):
    return hashlib.sha256(data).hexdigest()


def canonical(value):
    return json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def key_digest(identity):
    return hashlib.sha256(canonical(identity)).hexdigest()


def _default_cache_root(env):
    configured = env.get("REDUCTION_DEPENDENCY_CACHE")
    if configured:
        return Path(configured)
    return Path.home() / ".cache/reduction-dependencies"


def _lock_path(cache_root, package_dir, key=None):
    tree = hashlib.sha256(str(Path(package_dir).resolve()).encode("utf-8")).hexdigest()[:32]
    return Path(cache_root) / "locks" / f"{tree}.lock"


@contextmanager
def _lock_file(path, shared=False):
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    descriptor = os.open(path, os.O_RDWR | os.O_CREAT | NOFOLLOW, 0o600)
    try:
        if fcntl is not None:
            fcntl.flock(descriptor, fcntl.LOCK_SH if shared else fcntl.LOCK_EX)
        elif msvcrt is not None:
            if os.fstat(descriptor).st_size == 0:
                os.write(descriptor, b"\0")
            os.lseek(descriptor, 0, os.SEEK_SET)
            msvcrt.locking(descriptor, msvcrt.LK_LOCK, 1)
        yield descriptor
    finally:
        try:
            if fcntl is not None:
                fcntl.flock(descriptor, fcntl.LOCK_UN)
            elif msvcrt is not None:
                os.lseek(descriptor, 0, os.SEEK_SET)
                msvcrt.locking(descriptor, msvcrt.LK_UNLCK, 1)
        finally:
            os.close(descriptor)


def file_lock(path, shared=False):
    return _lock_file(path, shared)


def _command_path(command):
    if isinstance(command, (str, os.PathLike)):
        name = os.fspath(command)
        found = shutil.which(name)
        return Path(found) if found else Path(name)
    if command:
        return _command_path(command[0])
    return None


def _command_output(command, env):
    process = subprocess.Popen(list(command), env=env, text=True, stdout=subprocess.PIPE,
                               stderr=subprocess.DEVNULL)
    output, _ = process.communicate()
    if process.returncode:
        raise subprocess.CalledProcessError(process.returncode, command)
    return output.strip()


def tool_identity(npm_command, node_command, env):
    npm_file, node_file = _command_path(npm_command), _command_path(node_command)

    def binary(path):
        if path and path.is_file() and not path.is_symlink():
            return sha256_file(path)
        if path and path.is_symlink() and path.exists():
            return sha256_file(path.resolve())
        return None

    return {
        "nodeVersion": _command_output([*_as_command(node_command), "--version"], env),
        "npmVersion": _command_output([*_as_command(npm_command), "--version"], env),
        "nodeBinarySha256": binary(node_file),
        "npmBinarySha256": binary(npm_file),
    }


def _as_command(command):
    if isinstance(command, (str, os.PathLike)):
        return [os.fspath(command)]
    return list(command)


def config_identity(env):
    normalized = {key.upper(): value for key, value in env.items() if key.upper().startswith("NPM_CONFIG_")}
    config = {key: normalized.get(key) for key in CONFIG_KEYS}
    userconfig = normalized.get("NPM_CONFIG_USERCONFIG")
    if userconfig and Path(userconfig).is_file() and not Path(userconfig).is_symlink():
        config["userConfigSha256"] = sha256_file(userconfig)
    else:
        config["userConfigSha256"] = None
    return config


def platform_identity():
    return {
        "platform": sys.platform,
        "machine": os.uname().machine if hasattr(os, "uname") else os.environ.get("PROCESSOR_ARCHITECTURE"),
        "pointerBits": 8 * struct.calcsize("P"),
    }


def _regular_bytes(path, label):
    path = Path(path)
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"Missing or linked dependency input: {label}")
    return path.read_bytes()


def dependency_identity(package_dir, *, node=None, npm=None, flags=INSTALL_FLAGS, env=None, schema=SCHEMA):
    package_dir = Path(package_dir)
    env = dict(os.environ if env is None else env)
    node = node or shutil.which("node") or "node"
    npm = npm or (shutil.which("npm.cmd") if sys.platform == "win32" else shutil.which("npm")) or "npm"
    package = _regular_bytes(package_dir / "package.json", "package.json")
    lock = _regular_bytes(package_dir / "package-lock.json", "package-lock.json")
    npmrc = package_dir / ".npmrc"
    return {
        "schema": schema,
        "recipe": RECIPE,
        "packageJson": sha256_bytes(package),
        "packageLock": sha256_bytes(lock),
        "npmrc": (sha256_bytes(_regular_bytes(npmrc, ".npmrc")) if npmrc.exists() or npmrc.is_symlink() else None),
        "tools": tool_identity(npm, node, env),
        "platform": platform_identity(),
        "flags": list(flags),
        "config": config_identity(env),
    }


def _expects_packages(package_dir):
    try:
        value = json.loads((Path(package_dir) / "package-lock.json").read_bytes())
    except (OSError, ValueError):
        return True
    if isinstance(value, dict) and isinstance(value.get("packages"), dict):
        return any(name not in ("",) for name in value["packages"])
    return bool(value.get("dependencies")) if isinstance(value, dict) else True


def _manifest(root):
    root = Path(root)
    resolved_root = root.resolve()
    entries = []

    def safe_link(path, relative, target):
        if not target or os.path.isabs(target) or "\0" in target:
            raise ValueError(f"Unsafe dependency link target: {relative}")
        target_path = (path.parent / target).resolve(strict=False)
        if not target_path.is_relative_to(resolved_root):
            raise ValueError(f"Dependency link escapes its tree: {relative}")

    for directory, directories, files in os.walk(root, topdown=True, followlinks=False):
        directories.sort()
        files.sort()
        base = Path(directory)
        for name in list(directories):
            path = base / name
            relative = path.relative_to(root).as_posix()
            if path.is_symlink():
                target = os.readlink(path)
                safe_link(path, relative, target)
                entries.append([relative, "link", target])
                directories.remove(name)
        for name in files:
            path = base / name
            relative = path.relative_to(root).as_posix()
            if relative == RECEIPT_NAME:
                continue
            if path.is_symlink():
                target = os.readlink(path)
                safe_link(path, relative, target)
                entries.append([relative, "link", target])
            elif path.is_file():
                entries.append([relative, "file", path.stat().st_size, sha256_file(path)])
            else:
                raise ValueError(f"Unsupported dependency entry: {relative}")
    return entries


def _verify_manifest(root, expected):
    if not isinstance(expected, list):
        raise ValueError("Dependency manifest is not a list")
    if _manifest(root) != expected:
        raise ValueError("Dependency install contents differ from their receipt")


def _read_receipt(path):
    if path.is_symlink() or not path.is_file():
        raise ValueError("Missing or linked dependency receipt")
    value = json.loads(path.read_bytes())
    if not isinstance(value, dict) or value.get("schema") != SCHEMA:
        raise ValueError("Unsupported dependency receipt schema")
    return value


def _check_target(target, key, identity):
    if target.is_symlink():
        return "linked install"
    if not target.is_dir():
        return "missing install"
    try:
        receipt = _read_receipt(target / RECEIPT_NAME)
        if receipt.get("key") != key or receipt.get("identity") != identity:
            return "receipt key changed"
        _verify_manifest(target, receipt.get("manifest"))
    except (OSError, ValueError, json.JSONDecodeError) as error:
        return f"invalid install: {error}"
    return None


def _write_receipt(target, value):
    temporary = target / f".{RECEIPT_NAME}.{uuid.uuid4().hex}.tmp"
    data = json.dumps(value, sort_keys=True, indent=2).encode("utf-8") + b"\n"
    with temporary.open("xb") as stream:
        stream.write(data)
        stream.flush()
        os.fsync(stream.fileno())
    os.replace(temporary, target / RECEIPT_NAME)


def _sync_directory(path):
    try:
        descriptor = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
    except (AttributeError, OSError):
        return
    try:
        os.fsync(descriptor)
    finally:
        os.close(descriptor)


def _publish_install(package_dir, staging, target):
    old = None
    if target.exists() or target.is_symlink():
        old = package_dir / f".rd-node_modules-old-{uuid.uuid4().hex}"
        os.replace(target, old)
    try:
        os.replace(staging, target)
    except Exception:
        if old is not None:
            os.replace(old, target)
        raise
    _sync_directory(package_dir)
    if old is not None:
        if old.is_dir() and not old.is_symlink():
            shutil.rmtree(old, ignore_errors=True)
        else:
            old.unlink(missing_ok=True)


def _default_run_install(command, cwd, env):
    subprocess.run(command, cwd=cwd, env=env, check=True)


def ensure(package_dir, *, cache_root=None, env=None, node=None, npm=None, flags=INSTALL_FLAGS,
           schema=SCHEMA, run_install=None):
    package_dir = Path(package_dir).resolve()
    env = dict(os.environ if env is None else env)
    identity = dependency_identity(package_dir, node=node, npm=npm, flags=flags, env=env, schema=schema)
    key = key_digest(identity)
    cache_root = Path(cache_root or _default_cache_root(env)).resolve()
    cache_root.mkdir(parents=True, exist_ok=True, mode=0o700)
    target = package_dir / "node_modules"
    install = run_install or _default_run_install
    with _lock_file(_lock_path(cache_root, package_dir, key)):
        reason = _check_target(target, key, identity)
        if reason is None:
            receipt = _read_receipt(target / RECEIPT_NAME)
            return Installed(package_dir, key, identity, receipt, "hit", "verified install", cache_root)
        staging = Path(tempfile.mkdtemp(prefix=".rd-node_modules-", dir=package_dir))
        try:
            for name in ("package.json", "package-lock.json", ".npmrc"):
                source = package_dir / name
                if source.exists() or source.is_symlink():
                    if source.is_symlink() or not source.is_file():
                        raise ValueError(f"Missing or linked dependency input: {name}")
                    shutil.copyfile(source, staging / name)
            command = [*_as_command(npm if npm is not None else (
                shutil.which("npm.cmd") if sys.platform == "win32" else shutil.which("npm")) or "npm"),
                "ci", *flags]
            install(command, staging, env)
            installed = staging / "node_modules"
            expects_packages = _expects_packages(package_dir)
            if not installed.exists() and not expects_packages:
                installed.mkdir(mode=0o755)
            if installed.is_symlink() or not installed.is_dir():
                raise ValueError("npm ci did not produce a regular node_modules directory")
            manifest = _manifest(installed)
            if expects_packages and not manifest:
                raise ValueError("npm ci produced an empty node_modules directory")
            receipt = {
                "schema": schema,
                "recipe": RECIPE,
                "key": key,
                "identity": identity,
                "manifest": manifest,
                "fileCount": sum(1 for row in manifest if row[1] == "file"),
                "byteCount": sum(row[2] for row in manifest if row[1] == "file"),
            }
            _write_receipt(installed, receipt)
            _publish_install(package_dir, installed, target)
            _verify_manifest(target, manifest)
        finally:
            shutil.rmtree(staging, ignore_errors=True)
        return Installed(package_dir, key, identity, receipt, "miss", reason, cache_root)


class _Lease:
    def __init__(self, install):
        self.install = install

    def __enter__(self):
        self.handle = _lock_file(self.install.lock_path, shared=True)
        self.handle.__enter__()
        return self.install

    def __exit__(self, *exc):
        return self.handle.__exit__(*exc)


def read_lease(install):
    if not isinstance(install, Installed):
        raise TypeError("read_lease requires an Installed receipt")
    return _Lease(install)


def main(argv=None):
    import argparse

    parser = argparse.ArgumentParser(description=__doc__)
    subparsers = parser.add_subparsers(dest="action", required=True)
    prepare = subparsers.add_parser("ensure")
    prepare.add_argument("--package-dir", required=True)
    run = subparsers.add_parser("run")
    run.add_argument("--package-dir", required=True)
    run.add_argument("command", nargs=argparse.REMAINDER)
    options = parser.parse_args(argv)
    install = ensure(Path(options.package_dir))
    if options.action == "ensure":
        json.dump({"key": install.key, "status": install.status, "reason": install.reason},
                  sys.stdout, sort_keys=True)
        sys.stdout.write("\n")
        return 0
    command = list(options.command)
    if command and command[0] == "--":
        command = command[1:]
    if not command:
        parser.error("run requires a command after --")
    with read_lease(install):
        return subprocess.call(command, cwd=install.package_dir)


if __name__ == "__main__":
    raise SystemExit(main())
