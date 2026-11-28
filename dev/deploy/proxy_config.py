"""Generic proxy configuration transaction. Contains no product, channel or route policy."""
import copy
import fcntl
import hashlib
import json
import os
from pathlib import Path
import stat
import subprocess
import tempfile
import urllib.request


def check(value, message):
    if not value:
        raise RuntimeError(message)


def digest(value):
    return hashlib.sha256(value).hexdigest()


def comparable(value, source):
    """Normalize adapter-generated group IDs and references to the input config file."""
    value = copy.deepcopy(value)
    groups = {}
    occurrences = {}
    def count(item):
        if isinstance(item, list):
            for child in item:
                count(child)
        elif isinstance(item, dict):
            if "group" in item:
                occurrences[item["group"]] = occurrences.get(item["group"], 0) + 1
            for child in item.values():
                count(child)
    count(value)
    def visit(item):
        if isinstance(item, list):
            for child in item:
                visit(child)
        elif isinstance(item, dict):
            if "group" in item:
                # A group with only one member cannot suppress a competing route.
                if occurrences[item["group"]] == 1:
                    item.pop("group")
                else:
                    item["group"] = groups.setdefault(item["group"], len(groups))
            if item.get("handler") == "file_server" and "hide" in item:
                item["hide"] = ["<configuration-file>" if path == str(source) else path for path in item["hide"]]
            for key in sorted(item):
                visit(item[key])
    visit(value)
    return value


class CaddyBackend:
    def __init__(self, executable="/usr/bin/caddy", *, admin_url="http://127.0.0.1:2019/config/", reload_command=None, environment=None):
        self.executable = executable
        self.admin_url = admin_url
        self.reload_command = reload_command or ["systemctl", "reload", "caddy"]
        self.environment = environment
        self.local = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def adapt(self, path):
        return json.loads(subprocess.check_output(
            [self.executable, "adapt", "--adapter", "caddyfile", "--config", str(path)],
            stderr=subprocess.DEVNULL, timeout=20, env=self.environment))

    def active(self):
        with self.local.open(self.admin_url, timeout=8) as response:
            return json.load(response)

    def validate(self, path):
        subprocess.run([self.executable, "validate", "--adapter", "caddyfile", "--config", str(path)],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=30, env=self.environment)

    def reload(self):
        subprocess.run(self.reload_command, check=True, timeout=25, env=self.environment, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


class ProxyTransactionError(RuntimeError):
    def __init__(self, message, outcome):
        super().__init__(message)
        self.outcome = outcome


class ConfigTransaction:
    def __init__(self, config, lock, backend=None):
        self.config, self.lock = Path(config), Path(lock)
        self.backend = backend or CaddyBackend()

    def replace(self, expected, replacement):
        info = self.config.lstat()
        check(stat.S_ISREG(info.st_mode) and info.st_uid == os.geteuid() and not info.st_mode & 0o022,
              "Unexpected proxy configuration permissions")
        fd, temporary = tempfile.mkstemp(prefix=".proxy-", dir=self.config.parent)
        try:
            with os.fdopen(fd, "wb") as output:
                os.fchown(output.fileno(), info.st_uid, info.st_gid)
                os.fchmod(output.fileno(), stat.S_IMODE(info.st_mode))
                output.write(replacement)
                output.flush()
                os.fsync(output.fileno())
            for attribute in os.listxattr(self.config):
                os.setxattr(temporary, attribute, os.getxattr(self.config, attribute))
            current = self.config.lstat()
            check((current.st_dev, current.st_ino, current.st_mode, current.st_uid, current.st_gid) ==
                  (info.st_dev, info.st_ino, info.st_mode, info.st_uid, info.st_gid) and
                  self.config.read_bytes() == expected, "Concurrent proxy configuration edit")
            os.replace(temporary, self.config)
            directory = os.open(self.config.parent, os.O_DIRECTORY)
            try:
                os.fsync(directory)
            finally:
                os.close(directory)
        finally:
            if os.path.exists(temporary):
                os.unlink(temporary)

    @staticmethod
    def private_evidence(folder):
        folder = Path(folder).absolute()
        check(folder.resolve() == folder, "Linked configuration evidence directory")
        folder.mkdir(mode=0o700, exist_ok=True)
        info = folder.lstat()
        check(stat.S_ISDIR(info.st_mode) and info.st_uid == os.geteuid() and not info.st_mode & 0o077,
              "Expected a private configuration evidence directory")
        return folder

    @staticmethod
    def keep(path, value):
        if path.exists() or path.is_symlink():
            check(path.is_file() and not path.is_symlink() and path.read_bytes() == value,
                  "Configuration evidence changed")
        else:
            fd = os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY | os.O_NOFOLLOW, 0o600)
            with os.fdopen(fd, "wb") as output:
                output.write(value)
                output.flush()
                os.fsync(output.fileno())

    def run(self, expected_hash, render, verify, evidence, *, validate_only=False, guard=lambda: None):
        """The policy supplies render/verify; this adapter owns only transaction mechanics."""
        check(len(expected_hash) == 64 and all(c in "0123456789abcdef" for c in expected_hash),
              "Invalid preflight configuration digest")
        fd = os.open(self.lock, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
        with os.fdopen(fd, "a+") as lock:
            info = os.fstat(lock.fileno())
            check(stat.S_ISREG(info.st_mode) and info.st_uid == os.geteuid() and not info.st_mode & 0o022,
                  "Unexpected proxy configuration lock")
            fcntl.flock(lock, fcntl.LOCK_EX)
            return self._locked(expected_hash, render, verify, evidence, validate_only, guard)

    def _locked(self, expected_hash, render, verify, evidence, validate_only, guard):
        guard()
        check(self.config.is_file() and not self.config.is_symlink(), "Missing or linked proxy configuration")
        old = self.config.read_bytes()
        before = Path(evidence) / "Caddyfile.before"
        replay = digest(old) != expected_hash
        original = old
        if replay:
            check(before.is_file() and not before.is_symlink(), "Proxy configuration differs from preflight")
            original = before.read_bytes()
            check(digest(original) == expected_hash and render(original) == old,
                  "Proxy configuration differs from preflight")
        previous = self.backend.adapt(self.config)
        check(self.backend.active() == previous, "Disk and live configuration differ")
        new = render(old)
        if new == old:
            baseline = self.backend.adapt(before) if replay else previous
            verify(baseline, previous, before if replay else self.config, self.config)
            guard()
            return dict(status="already-configured", readOnly=True, replay=replay, sha256=digest(old))
        check(not replay, "A retry cannot extend a different configuration edit")
        evidence = self.private_evidence(evidence)
        draft = evidence / "Caddyfile.proposed"
        self.keep(before, old)
        self.keep(draft, new)
        self.backend.validate(draft)
        proposed = self.backend.adapt(draft)
        observation = verify(previous, proposed, self.config, draft)
        guard()
        result = dict(beforeSha256=expected_hash, afterSha256=digest(new), observation=observation)
        if validate_only:
            return dict(status="validated-only", **result)
        check(self.config.read_bytes() == old and self.backend.active() == previous,
              "Proxy configuration changed after validation")
        self.replace(old, new)
        try:
            self.backend.reload()
            check(self.config.read_bytes() == new and
                  comparable(self.backend.active(), self.config) == comparable(proposed, draft),
                  "Proxy did not load the reviewed configuration")
        except Exception as error:
            outcome = "conflict"
            try:
                active = self.backend.active()
                same_live = (comparable(active, self.config) in
                             (comparable(previous, self.config), comparable(proposed, draft)))
                if self.config.read_bytes() == new and same_live:
                    self.replace(new, old)
                    self.backend.reload()
                    check(self.config.read_bytes() == old and
                          comparable(self.backend.active(), self.config) == comparable(previous, self.config),
                          "Proxy rollback was not confirmed")
                    outcome = "rolled-back"
            except Exception as rollback_error:
                outcome = "rollback-failed"
                result["rollbackError"] = str(rollback_error)
            failure = (json.dumps(dict(status=outcome, error=str(error), **result), sort_keys=True) + "\n").encode()
            # Execution observations are immutable; a new failure is not a new approval ledger.
            self.keep(evidence / ("failure-" + outcome + "-" + digest(failure) + ".json"), failure)
            raise ProxyTransactionError("Proxy reload failed: " + outcome, outcome) from error
        self.keep(evidence / "published.json",
                  (json.dumps(dict(status="applied", **result), sort_keys=True) + "\n").encode())
        return dict(status="applied", **result)
