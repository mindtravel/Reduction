"""Publish a sealed release by placing versioned files in the channel directory.

The host is reached through a tiny transport interface so the complete state
machine runs against a local-directory fake in tests:

* ``run`` executes one POSIX shell command on the host and returns its result.
* ``put`` copies one local file to an absolute path on the host.
* ``get`` fetches a public URL and returns its status and body.
* ``head`` fetches a public URL's headers and returns its status and length.

Nothing here mutates the live manifest before every upload has been verified
with the host's own ``sha256sum``.  See docs/dev/release-publish.md.
"""
from dataclasses import dataclass
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import shlex
import subprocess
import time
from urllib.parse import urljoin, urlsplit

from release_protocol import (MANIFEST_PATTERN, SERVED_ARTIFACT_PATTERNS, VERSION_PATTERN,
                              parse_manifest, parse_android_update_manifest, require, sha)

DOC = "docs/dev/release-publish.md"
MANIFEST = "manifest.json"
CONTRACT = "downloads-contract.json"
# The update host serves exactly these names from a channel directory (one fixed rule in its
# download service, see DOC); a name outside it is not reachable, so it is refused here too.
VERSION = VERSION_PATTERN
SERVED = re.compile("|".join(SERVED_ARTIFACT_PATTERNS + (MANIFEST_PATTERN,)))
# A name the rule serves and no release can ever carry: version 0.0.0 is never published.
ABSENT = "Reduction-v0.0.0.apk"
DIGEST = re.compile(r"[a-f0-9]{64}")


class PublishRefused(ValueError):
    """A named edge refused the publish; the live manifest is untouched."""

    def __init__(self, edge, message):
        super().__init__(f"{edge}: {message}")
        self.edge = edge


class CommandResult:
    def __init__(self, returncode, stdout=b"", stderr=b""):
        self.returncode = returncode
        self.stdout = stdout
        self.stderr = stderr


class GetResult:
    def __init__(self, status, body=b""):
        self.status = status
        self.body = body


class HeadResult:
    def __init__(self, status, length=None):
        self.status = status
        self.length = length


@dataclass(frozen=True)
class Target:
    """The public channel directory and its non-public sibling for backups."""

    channel: str
    manifest_url: str
    #: Where the versioned files are served from.
    directory: str
    private_directory: str
    #: Where the channel manifest is served from. A host may serve it from another directory
    #: than the files (the update host does); both are on one filesystem, so the rename is atomic.
    manifest_directory: str = ""

    def __post_init__(self):
        require(self.channel in ("beta", "stable"), "Expected beta or stable channel")
        url = urlsplit(self.manifest_url)
        require(url.scheme == "https" and url.path.endswith("/" + MANIFEST),
                "Expected the HTTPS channel manifest URL")
        if not self.manifest_directory:
            object.__setattr__(self, "manifest_directory", self.directory)
        for path in (self.directory, self.private_directory, self.manifest_directory):
            parsed = PurePosixPath(path)
            require(parsed.is_absolute() and str(parsed) == path and ".." not in parsed.parts
                    and not any(char in path for char in "\r\n\0"), "Invalid host directory")
        require(self.directory != self.private_directory
                and self.private_directory not in (self.directory, str(PurePosixPath(self.directory).parent)),
                "Private backup directory must stay outside the public channel directory")


def target_for(net):
    """Build the target from the existing channel transport, using its real paths."""
    from public_projection import published_directory
    return Target(channel=net.channel, manifest_url=net.manifest_url,
                  directory=published_directory(net), private_directory=net.staging_directory,
                  manifest_directory=net.directory)


def fingerprint(data):
    return hashlib.sha256(data).hexdigest()


def _prefix_digest(path, size):
    """Return the SHA-256 of the first ``size`` local bytes for a resume decision."""
    digest = hashlib.sha256()
    remaining = size
    with Path(path).open("rb") as source:
        while remaining:
            block = source.read(min(remaining, 1024 * 1024))
            if not block:
                _refuse("PB03", f"Candidate became shorter while resuming {Path(path).name}")
            digest.update(block)
            remaining -= len(block)
    return digest.hexdigest()


def _refuse(edge, message):
    raise PublishRefused(edge, message)


def _host_directories(target, transport):
    """Create the public channel directory and its non-public backup sibling."""
    channel = shlex.quote(target.directory)
    pointer = shlex.quote(target.manifest_directory)
    private = shlex.quote(target.private_directory)
    command = (f"set -eu; umask 022; mkdir -p -- {channel}; test -d {channel}; test ! -L {channel}; "
               f"chmod 755 -- {channel}; test -d {pointer}; test ! -L {pointer}; "
               # The manifest is renamed into place from a temporary file beside it.
               f"test \"$(stat -c %d -- {channel})\" = \"$(stat -c %d -- {pointer})\"; "
               f"umask 077; mkdir -p -- {private}; test -d {private}; "
               f"test ! -L {private}; chmod 700 -- {private}")
    _ok(transport, command, "PB01", "The host channel directory is not writable")


def _ok(transport, command, edge, message):
    try:
        result = transport.run(command)
    except Exception as error:
        _refuse(edge, f"{message}: {error}")
    if result.returncode != 0:
        detail = result.stderr.decode("utf-8", "replace").strip()
        _refuse(edge, f"{message}: {detail}" if detail else message)
    return result


def _put(transport, local, remote, edge, message, offset=0):
    try:
        transport.put(local, remote, offset=offset)
    except Exception as error:
        _refuse(edge, f"{message}: {error}")


def _request(transport, method, url, edge, message):
    try:
        return getattr(transport, method)(url)
    except Exception as error:
        _refuse(edge, f"{message}: {error}")


def _state(transport, path):
    """Return (size, sha256) for a regular remote file, None when absent."""
    quoted = shlex.quote(path)
    command = (f'if test -e {quoted} || test -L {quoted}; then '
               f'if test -f {quoted} && test ! -L {quoted}; then '
               f'size=$(wc -c < {quoted}); printf "FILE %s " "$size"; '
               f'sha256sum < {quoted} | cut -d" " -f1; '
               f'else printf "INVALID\\n"; fi; '
               f'else printf "MISSING\\n"; fi')
    result = _ok(transport, command, "PB01", f"Cannot inspect host file {path}")
    words = result.stdout.decode("ascii", "replace").split()
    if words == ["MISSING"]:
        return None
    if words == ["INVALID"]:
        _refuse("PB01", f"Host path is not a regular file: {path}")
    if len(words) == 3 and words[0] == "FILE" and words[1].isdigit() and DIGEST.fullmatch(words[2]):
        return int(words[1]), words[2]
    _refuse("PB01", f"Unexpected host file state for {path}")


def _allowed(name):
    return SERVED.fullmatch(name) is not None


def _inventory(folder, target, seal, raw, manifest):
    """Validate the sealed publication and return manifest plus immutable artifacts."""
    require(DIGEST.fullmatch(str(seal.get("manifest", ""))) and fingerprint(raw) == seal["manifest"],
            "Sealed release manifest changed")
    require(seal.get("channel") == target.channel and seal.get("url") == target.manifest_url,
            "Sealed release belongs to another channel")
    require(seal.get("version") == manifest["versionName"] and seal.get("code") == manifest["versionCode"]
            and seal.get("android") == manifest["sha256"], "Sealed release identity differs from its manifest")
    if "patch" in manifest:
        patch = manifest["patch"]
        require(patch["apk"] == f"patch-{patch['fromVersionCode']}-{manifest['versionCode']}.bin",
                "Invalid Android patch name")
    publication = seal.get("publication")
    require(isinstance(publication, dict) and publication.get("schema") == 1
            and publication.get("channel") == target.channel
            and publication.get("version") == manifest["versionName"]
            and publication.get("url") == target.manifest_url,
            "Sealed publication belongs to another release")
    prefix = urlsplit(target.manifest_url).path.removesuffix(MANIFEST)
    entries = publication.get("artifacts")
    require(isinstance(entries, list) and entries, "Sealed publication has no artifacts")
    files = []
    names = set()
    manifest_entry = None
    for entry in entries:
        require(isinstance(entry, dict) and set(("kind", "name", "sha256", "size", "path")) <= set(entry),
                "Invalid sealed publication entry")
        name, digest, size = entry["name"], entry["sha256"], entry["size"]
        require(isinstance(name, str) and _allowed(name), f"Sealed artifact name is outside the host pattern: {name!r}")
        require(name not in names, f"Duplicate sealed artifact: {name}")
        names.add(name)
        require(DIGEST.fullmatch(str(digest)) and type(size) is int and size >= 0,
                f"Invalid sealed artifact identity: {name}")
        require(entry["path"] == prefix + name, f"Sealed artifact path is not a sibling: {name}")
        path = folder / name
        require(path.is_file() and not path.is_symlink() and path.stat().st_size == size
                and sha(path) == digest, f"Candidate bytes changed: {name}")
        if entry["kind"] == "manifest":
            require(name == MANIFEST and digest == fingerprint(raw) and size == len(raw),
                    "Sealed manifest entry differs from manifest.json")
            manifest_entry = entry
        else:
            files.append((name, digest, size))
    require(manifest_entry is not None, "Sealed publication does not name manifest.json")
    require(MANIFEST not in [name for name, _, _ in files], "Manifest cannot be an immutable artifact")
    if CONTRACT not in [name for name, _, _ in files]:
        _refuse("PB01", f"Sealed release does not include {CONTRACT}; the host readiness probe cannot succeed")
    return files


def _already_live(transport, target, seal):
    result = _request(transport, "get", target.manifest_url, "PB01", "Cannot read the live manifest")
    if result.status == 404:
        if seal.get("baseline") is not None:
            _refuse("PB01", "The channel has no live manifest but the seal expects a baseline")
        return False
    if result.status != 200:
        _refuse("PB01", f"Cannot read the live channel manifest (HTTP {result.status}): {target.manifest_url}")
    current = fingerprint(result.body)
    if current == seal["manifest"]:
        return True
    if seal.get("baseline") != current:
        _refuse("PB01", "The channel baseline moved; inspect the published version before publishing")
    return False


def _probe_host(transport, target):
    contract = _request(transport, "head", urljoin(target.manifest_url, CONTRACT), "PB01", "Cannot reach the host")
    if contract.status != 200:
        _refuse("PB01", f"The host is not serving {CONTRACT} (HTTP {contract.status}); "
                        f"configure the channel directory as described in {DOC}")
    missing = _request(transport, "head", urljoin(target.manifest_url, ABSENT), "PB01", "Cannot probe the host pattern")
    if missing.status != 404:
        _refuse("PB01", f"The host is not using the fixed read-only pattern (HTTP {missing.status} for "
                        f"a missing file); configure the channel directory as described in {DOC}")


def _upload(transport, target, folder, files, skipped):
    for name, digest, size in files:
        final = str(PurePosixPath(target.directory) / name)
        temp = str(PurePosixPath(target.directory) / ("." + name + ".upload"))
        current = _state(transport, final)
        if current is not None:
            if current != (size, digest):
                _refuse("PB01", f"A file named {name} already exists on the host with different bytes; "
                                "refusing to overwrite it")
            _ok(transport, f"chmod 444 -- {shlex.quote(final)}", "PB02", f"Cannot make {name} read-only")
            skipped.add(name)
            continue
        staged = _state(transport, temp)
        if staged != (size, digest):
            # Resume only when the staged bytes are a true prefix of this source file. A
            # larger partial, a different file, or a corrupted prefix is removed and
            # transferred again from the start.
            offset = 0
            if staged is not None:
                staged_size, staged_digest = staged
                if staged_size < size and _prefix_digest(folder / name, staged_size) == staged_digest:
                    offset = staged_size
                else:
                    _ok(transport, f"rm -f -- {shlex.quote(temp)}", "PB03",
                        f"Cannot discard a partial upload of {name}")
            _put(transport, folder / name, temp, "PB02", f"Cannot upload {name}", offset=offset)
        staged = _state(transport, temp)
        if staged != (size, digest):
            _ok(transport, f"rm -f -- {shlex.quote(temp)}", "PB05", f"Digest mismatch for {name}")
            _refuse("PB05", f"Server-side SHA-256 or size differs for {name}; removed the temporary file "
                            "and left the manifest untouched")
        command = (f"set -eu; chmod 444 -- {shlex.quote(temp)}; "
                   f"mv -n -T -- {shlex.quote(temp)} {shlex.quote(final)}")
        _ok(transport, command, "PB02", f"Cannot expose uploaded file {name}")
        if _state(transport, final) != (size, digest):
            _refuse("PB01", f"Another writer exposed different bytes as {name}; refusing to continue")
        _ok(transport, f"chmod 444 -- {shlex.quote(final)}", "PB02", f"Cannot make {name} read-only")


def _switch(transport, target, folder, seal, already_live):
    if already_live:
        return
    digest = seal["manifest"]
    temp = str(PurePosixPath(target.manifest_directory) / (".manifest.json." + digest + ".tmp"))
    staged = _state(transport, temp)
    if staged is not None and staged != (len((folder / MANIFEST).read_bytes()), digest):
        _ok(transport, f"rm -f -- {shlex.quote(temp)}", "PB04", "Cannot discard a partial manifest upload")
        staged = None
    if staged is None:
        _put(transport, folder / MANIFEST, temp, "PB04", "Cannot upload the manifest")
    raw = (folder / MANIFEST).read_bytes()
    if _state(transport, temp) != (len(raw), digest):
        _refuse("PB04", "Uploaded manifest does not match the sealed manifest; the live manifest is untouched")
    baseline = seal.get("baseline")
    expected = baseline if baseline is not None else "MISSING"
    private = PurePosixPath(target.private_directory)
    backup = str(private / "manifest.previous.json")
    previous_temp = str(private / ".manifest.previous.tmp")
    script = f'''set -eu
cd -- {shlex.quote(target.manifest_directory)}
exec 9<.
flock -w 45 9
if test -e manifest.json || test -L manifest.json; then
  test -f manifest.json
  test ! -L manifest.json
  current=$(sha256sum < manifest.json | cut -d' ' -f1)
else
  current=MISSING
fi
if test "$current" = {shlex.quote(digest)}; then
  rm -f -- {shlex.quote(temp)}
  exit 0
fi
if test "$current" != {shlex.quote(expected)}; then
  echo "PB01_BASELINE $current" >&2
  exit 1
fi
test -f {shlex.quote(temp)}
test ! -L {shlex.quote(temp)}
set -- $(sha256sum < {shlex.quote(temp)})
test "$1" = {shlex.quote(digest)}
if test "$current" != MISSING; then
  umask 077
  mkdir -p -- {shlex.quote(str(private))}
  test -d {shlex.quote(str(private))}
  test ! -L {shlex.quote(str(private))}
  chmod 700 -- {shlex.quote(str(private))}
  cp -- manifest.json {shlex.quote(previous_temp)}
  chmod 600 -- {shlex.quote(previous_temp)}
  mv -f -T -- {shlex.quote(previous_temp)} {shlex.quote(backup)}
fi
chmod 444 -- {shlex.quote(temp)}
mv -f -T -- {shlex.quote(temp)} manifest.json
test "$(sha256sum < manifest.json | cut -d' ' -f1)" = {shlex.quote(digest)}
'''
    result = transport.run(script)
    if result.returncode != 0:
        detail = result.stderr.decode("utf-8", "replace")
        if "PB01_BASELINE" in detail:
            _refuse("PB01", "The channel baseline moved while files were uploading; "
                            "the live manifest is untouched")
        _refuse("PB04", "The atomic manifest rename failed; the live manifest is untouched: "
                        + detail.strip())


def _readback(transport, target, seal, files):
    result = _request(transport, "get", target.manifest_url, "PB06", "Cannot read the public manifest")
    if result.status != 200 or fingerprint(result.body) != seal["manifest"]:
        _refuse("PB06", f"Public manifest does not match the seal (HTTP {result.status}); "
                        f"rollback is available: release.sh rollback {target.channel}")
    checks = [(MANIFEST, len(result.body))]
    checks.extend((name, size) for name, _, size in files)
    for name, size in checks:
        url = urljoin(target.manifest_url, name)
        head = _request(transport, "head", url, "PB06", f"Cannot read the public HEAD for {name}")
        if head.status != 200:
            _refuse("PB06", f"Public HEAD {name} returned HTTP {head.status}; "
                            f"rollback is available: release.sh rollback {target.channel}")
        if head.length != size:
            _refuse("PB06", f"Public HEAD {name} length {head.length} != {size}; "
                            f"rollback is available: release.sh rollback {target.channel}")


def publish(target, folder, transport):
    """Run PB01-PB06 for one sealed release and return its verified receipt."""
    folder = Path(folder)
    try:
        seal = json.loads((folder / "seal.json").read_bytes())
        raw = (folder / MANIFEST).read_bytes()
        manifest = parse_android_update_manifest(raw)
        require(parse_manifest(raw) == manifest, "Sealed manifest interpretation differs")
        files = _inventory(folder, target, seal, raw, manifest)
    except PublishRefused:
        raise
    except (OSError, ValueError, KeyError, TypeError) as error:
        _refuse("PB01", f"The sealed release cannot be published: {error}")
    _host_directories(target, transport)
    _probe_host(transport, target)
    already_live = _already_live(transport, target, seal)
    skipped = set()
    if not already_live:
        _upload(transport, target, folder, files, skipped)
    else:
        for name, digest, size in files:
            final = str(PurePosixPath(target.directory) / name)
            if _state(transport, final) != (size, digest):
                _refuse("PB01", f"Manifest is live but {name} does not match its sealed bytes")
            _ok(transport, f"chmod 444 -- {shlex.quote(final)}", "PB02", f"Cannot make {name} read-only")
    _switch(transport, target, folder, seal, already_live)
    _readback(transport, target, seal, files)
    return dict(version=seal["version"], candidate=seal["candidate"], manifest=seal["manifest"],
                channel=target.channel, url=target.manifest_url, code=seal["code"],
                verifiedAt=datetime.now(timezone.utc).isoformat())


def rollback(target, transport):
    """PB08: rename the backed-up previous manifest back into the channel."""
    private = PurePosixPath(target.private_directory)
    backup = str(private / "manifest.previous.json")
    displaced = str(private / "manifest.displaced.json")
    script = f'''set -eu
cd -- {shlex.quote(target.manifest_directory)}
test -f {shlex.quote(backup)}
test ! -L {shlex.quote(backup)}
exec 9<.
flock -w 45 9
if test -e manifest.json || test -L manifest.json; then
  test -f manifest.json
  test ! -L manifest.json
  cp -- manifest.json {shlex.quote(displaced)}
  chmod 600 -- {shlex.quote(displaced)}
fi
mv -f -T -- {shlex.quote(backup)} manifest.json
sha256sum < manifest.json | cut -d' ' -f1
'''
    result = transport.run(script)
    if result.returncode != 0:
        _refuse("PB08", f"No previous manifest backup is available for {target.channel}")
    restored = result.stdout.decode("ascii", "replace").strip().splitlines()[-1]
    require(DIGEST.fullmatch(restored), "PB08: rollback did not expose a manifest")
    return dict(channel=target.channel, manifest=restored,
                url=target.manifest_url, rolledBackAt=datetime.now(timezone.utc).isoformat())


def _sftp_path(path):
    require(not any(char in path for char in "\r\n\0"), "Invalid SFTP path")
    return '"' + path.replace("\\", "\\\\").replace('"', '\\"') + '"'


class SshTransport:
    """The production adapter over the existing authenticated release transport."""

    def __init__(self, net):
        self.net = net

    def run(self, command):
        result = subprocess.run([self.net.ssh, *self.net.options, self.net.host, command],
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                stdin=subprocess.DEVNULL, timeout=self.net.upload_timeout)
        return CommandResult(result.returncode, result.stdout, result.stderr)

    def put(self, local, remote, offset=0):
        local, remote = str(local), str(remote)
        cwd = None
        if self.net.windows:
            local = subprocess.check_output(["wslpath", "-m", local], text=True).strip()
            cwd = Path(self.net.sftp).parent
        for attempt in range(self.net.upload_attempts):
            # ``reput`` continues at the host file's current size, so a retry after a
            # timeout keeps the bytes already transferred. ``put`` always rewrites.
            method = "reput" if offset or attempt else "put"
            batch = f"{method} {_sftp_path(local)} {_sftp_path(remote)}\n"
            try:
                subprocess.run([self.net.sftp, *self.net.options, "-q", "-b", "-", self.net.host],
                               input=batch.encode("utf-8"), stdout=subprocess.DEVNULL,
                               cwd=cwd, check=True, timeout=self.net.upload_timeout)
                return
            except subprocess.TimeoutExpired:
                if attempt + 1 == self.net.upload_attempts:
                    raise
            except subprocess.CalledProcessError as error:
                if attempt + 1 == self.net.upload_attempts or error.returncode not in (1, 255):
                    raise
            time.sleep(2 ** attempt)

    def get(self, url):
        result = self._curl(url, "--write-out", "\n%{http_code}")
        body, _, status = result.stdout.rpartition(b"\n")
        return GetResult(_status(status), body)

    def head(self, url):
        result = self._curl(url, "--head", "--write-out", "\n%{http_code}")
        headers, _, status = result.stdout.rpartition(b"\n")
        length = None
        for line in headers.splitlines():
            if line.lower().startswith(b"content-length:"):
                value = line.split(b":", 1)[1].strip()
                if value.isdigit():
                    length = int(value)
        return HeadResult(_status(status), length)

    def _curl(self, url, *options):
        client = self.net.asset_client(public=True)
        return subprocess.run([*client, "--no-fail", "--max-time", "45", *options, url],
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                              stdin=subprocess.DEVNULL, timeout=60)


def _status(value):
    require(value.isdigit(), "The public response did not report an HTTP status")
    return int(value)
