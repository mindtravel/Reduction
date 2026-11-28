"""Authenticated release-host transport and independent public HTTPS reads."""
from concurrent.futures import ThreadPoolExecutor
from public_migration import route_paths
from public_projection import (PUBLIC_DOWNLOAD_PROTOCOL, PUBLIC_DOWNLOAD_DESCRIPTOR, published_root,
                               published_directory, descriptor_bytes)

class DownloadRouteUnavailable(ValueError):
    """The approved public download route is not ready."""

import hashlib
import ipaddress
import json
import os
from pathlib import Path, PurePosixPath
import re
import shlex
import shutil
import subprocess
import tempfile
import time
from urllib.parse import urljoin, urlsplit
import uuid
from release_protocol import (require, sha, parse_manifest, assets, ANDROID_ASSET_KEYS, ANDROID_UPDATE_KEYS,
    parse_android_update_manifest, windows_release_name, check_windows_package, parse_windows_release,
    sealed_windows_assets, channel_manifest_url, artifact_files, validated_publication,
    validated_route_update, approved_release, verify_route_tools)


def prefix_sha(path, size):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        while size:
            block = source.read(min(size, 1024 * 1024))
            require(block, "Sealed artifact became shorter")
            digest.update(block)
            size -= len(block)
    return digest.hexdigest()


def sftp_path(path):
    require(not any(char in path for char in "\r\n\0"), "Invalid SFTP path")
    return '"' + path.replace("\\", "\\\\").replace('"', '\\"') + '"'


def verify_remote_file(name, digest):
    quoted = shlex.quote(str(name))
    return (f'(test -f {quoted} && test ! -L {quoted} && '
            f'set -- $(sha256sum < {quoted}) && test "$1" = "{digest}")')


class Transport:
    upload_attempts = 4
    upload_timeout = 300

    @property
    def staging_directory(self):
        return str(PurePosixPath(self.base_directory + ".staging") / self.channel)

    def verify_download_route(self, seal):
        # Older sealed transactions retain the route contract they were approved with.
        if "downloadProtocol" not in seal:
            return
        require(seal["downloadProtocol"] == PUBLIC_DOWNLOAD_PROTOCOL, "Unknown sealed download protocol")
        require(seal.get("publicRoot") == published_root(self), "Sealed public projection changed")
        if "routeUpdate" in seal:
            self.preview_public_routes(seal)
            return
        descriptor = dict(PUBLIC_DOWNLOAD_DESCRIPTOR, rootSha256=hashlib.sha256(seal["publicRoot"].encode()).hexdigest())
        url = urljoin(self.manifest_url, "downloads-contract.json")
        client = self.asset_client(public=True)
        options = ["--max-time", "15", "--max-filesize", "4096", "--write-out", "\n%{http_code}", url]
        try:
            body, status = subprocess.check_output([*client, *options]).rsplit(b"\n", 1)
            require(status == b"200" and json.loads(body) == descriptor,
                    "Unexpected public download contract")
            head = subprocess.check_output([*client, "--head", *options])
            require(head.rsplit(b"\n", 1)[-1] == b"200", "Public download HEAD is unavailable")
        except (ValueError, subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
            raise DownloadRouteUnavailable(
                f"Public download route is not ready: {url}. Deploy the frozen dev/release/publish-routes.py bundle before promotion.") from error

    def __init__(self, channel="stable"):
        self.channel = channel
        self.manifest_url = channel_manifest_url(channel)
        url=urlsplit(self.manifest_url)
        self.host=os.environ.get("REDUCTION_UPDATE_HOST","")
        require(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.@-]*",self.host),"Configure REDUCTION_UPDATE_HOST")
        self.directory=os.environ.get("REDUCTION_UPDATE_DIR","")
        require(self.directory.startswith("/") and self.directory!="/" and ".." not in Path(self.directory).parts,
                "Configure an absolute REDUCTION_UPDATE_DIR")
        self.base_directory = self.directory.rstrip("/")
        self.directory = self.base_directory + ("/beta" if channel == "beta" else "")
        self.windows=bool(os.environ.get("REDUCTION_UPDATE_WINDOWS_INTERFACE"))
        self.curl=["curl","--proto","=https","--proto-redir","=https","-fsS","--connect-timeout","12",
                   "--retry","2","-H","Cache-Control: no-cache"]
        self.ssh="ssh";self.sftp="sftp"
        self.options=["-o","BatchMode=yes","-o","StrictHostKeyChecking=yes","-o","ConnectTimeout=12",
                      "-o","ServerAliveInterval=15","-o","ServerAliveCountMax=2"]
        if self.windows:
            bind=os.environ["REDUCTION_UPDATE_WINDOWS_INTERFACE"]
            sysdir=Path(os.environ.get("REDUCTION_UPDATE_WINDOWS_BIN","/mnt/c/Windows/System32"))
            ps=sysdir/"WindowsPowerShell/v1.0/powershell.exe"
            require(re.fullmatch(r"[\w .-]+",bind),"Invalid Windows network interface")
            cmd=f"$ErrorActionPreference='Stop';(Get-NetIPConfiguration -InterfaceAlias '{bind}').IPv4Address.IPAddress|Select-Object -First 1"
            address=str(ipaddress.IPv4Address(subprocess.check_output(
                [str(ps),"-NoProfile","-NonInteractive","-Command",cmd]).decode().strip()))
            self.ssh=str(sysdir/"OpenSSH/ssh.exe");self.sftp=str(sysdir/"OpenSSH/sftp.exe")
            self.options+=["-o","BindAddress="+address]
            self.curl[0]=str(sysdir/"curl.exe")
            self.public_curl = self.curl.copy()
            origin=os.environ.get("REDUCTION_UPDATE_HTTPS_ORIGIN_IP")
            if origin:
                self.curl+=["--interface",address,"--noproxy","*","--resolve",
                            f"{url.hostname}:{url.port or 443}:{ipaddress.IPv4Address(origin)}"]

    def http(self, url, *args, timeout=45):
        return subprocess.check_output([*self.curl,"--max-time",str(timeout),*args,url])

    def manifest(self):
        raw=self.http(self.manifest_url)
        return raw,parse_manifest(raw)

    def manifest_or_none(self):
        """Only a real HTTPS 404 may bootstrap the independent beta channel."""
        if self.channel != "beta":
            return self.manifest()
        result = self.http(self.manifest_url, "--no-fail", "--write-out", "\n%{http_code}")
        raw, status = result.rsplit(b"\n", 1)
        if status == b"404":
            return None
        require(status == b"200", f"Beta manifest HTTP status {status!r}")
        return raw, parse_manifest(raw)

    def windows_release(self, raw, manifest):
        if "windows" in manifest:
            return check_windows_package(manifest, manifest["windows"])
        if manifest.get("releasePlatforms") == ["android"]:
            return None
        url = urljoin(self.manifest_url, windows_release_name(manifest))
        result = self.http(url, "--no-fail", "--write-out", "\n%{http_code}")
        metadata, status = result.rsplit(b"\n", 1)
        if status == b"404":
            return None
        require(status == b"200", f"Windows metadata HTTP status {status!r}")
        return parse_windows_release(self, metadata, manifest, raw)["windows"]

    def asset_client(self, *, public=False):
        # Uploads and pointer comparisons use the origin. Verify immutable downloads through the readers' route.
        return (getattr(self, "public_curl", self.curl)
                if public or os.environ.get("REDUCTION_UPDATE_VERIFY_PUBLIC") == "1" else self.curl)

    def length(self,name):
        headers = subprocess.check_output([*self.asset_client(), "--max-time", "45", "-I",
                                           urljoin(self.manifest_url, name)]).decode("iso-8859-1")
        sizes=re.findall(r"(?im)^content-length:\s*(\d+)\s*$",headers)
        require(sizes and int(sizes[-1])>0,f"Missing size on public file: {name}")
        return int(sizes[-1])

    def verify_android_download_before_switch(self, stage, name, expected):
        """Prove that an installed updater can read the whole asset with a regular GET."""
        size = (stage / name).stat().st_size
        with tempfile.TemporaryDirectory(dir=stage.parent) as probe:
            destination = Path(probe) / name
            output = str(destination)
            if self.windows:
                output = subprocess.check_output(["wslpath", "-w", output], text=True).strip()
            try:
                status = subprocess.check_output([*self.asset_client(public=True),
                    "--location", "--max-redirs", "20", "--retry", "0", "--max-time", "600",
                    "--speed-limit", "1", "--speed-time", "120", "-H", "Accept-Encoding: identity",
                    "--max-filesize", str(size), "--output", output, "--write-out", "%{http_code}",
                    urljoin(self.manifest_url, name)]).strip()
            except subprocess.CalledProcessError as error:
                raise ValueError(f"Public Android full download failed: {name} (curl {error.returncode})") from error
            require(status == b"200", f"Public Android full download HTTP {status!r}: {name}")
            require(destination.stat().st_size == size and sha(destination) == expected,
                    f"Public Android full download size or SHA-256 differs: {name}")

    def download(self,name,expected,dest,*,expected_size=None):
        url = urljoin(self.manifest_url, name)
        length = self.length(name) if expected_size is None else expected_size
        chunk = 512 * 1024
        dest.parent.mkdir(parents=True, exist_ok=True)
        cache = dest.parent / f".ranges-{expected}-{chunk}"
        parts = [cache / str(start) for start in range(0, length, chunk)]
        client = self.asset_client(public=expected_size is not None)

        if length <= 8 * 1024 * 1024:
            with tempfile.TemporaryDirectory(dir=dest.parent) as temp:
                joined = Path(temp) / "download"
                output = str(joined)
                if self.windows:
                    output = subprocess.check_output(["wslpath", "-w", output], text=True).strip()
                subprocess.run([*client, "--max-time", "300", "--retry-all-errors",
                                "--max-filesize", str(length), "--output", output, url], check=True)
                require(joined.stat().st_size == length and sha(joined) == expected,
                        f"Public SHA-256 mismatch: {name}")
                os.replace(joined, dest)
            return

        cache.mkdir(exist_ok=True)
        def fetch(part):
            start = int(part.name)
            end = min(length, start + chunk) - 1
            if part.is_file() and part.stat().st_size == end - start + 1:
                return part
            with tempfile.NamedTemporaryFile(dir=cache, delete=False) as staged:
                staged_path = Path(staged.name)
            try:
                output = str(staged_path)
                if self.windows:
                    output = subprocess.check_output(["wslpath", "-w", output], text=True).strip()
                status = subprocess.check_output([*client, "--max-time", "55", "--retry-all-errors",
                    "--speed-limit", "8192", "--speed-time", "12", "-H", "Accept-Encoding: identity",
                    "--range", f"{start}-{end}", "--output", output, "--write-out", "%{http_code}", url])
                require(status.strip() == b"206" and staged_path.stat().st_size == end-start+1,
                        "Server did not return the requested public range")
                os.replace(staged_path, part)
            finally:
                staged_path.unlink(missing_ok=True)
            return part

        with tempfile.TemporaryDirectory(dir=dest.parent) as temp:
            joined = Path(temp) / "download"
            with ThreadPoolExecutor(max_workers=5) as pool, joined.open("wb") as out:
                for part in pool.map(fetch, parts):
                    with part.open("rb") as inp:
                        shutil.copyfileobj(inp, out)
            valid = joined.stat().st_size == length and sha(joined) == expected
            if valid:
                os.replace(joined, dest)
            # A transfer error above keeps completed ranges for resume. A bad complete
            # hash must discard those ranges so the next attempt reads fresh bytes.
            for part in parts:
                part.unlink(missing_ok=True)
            try:
                cache.rmdir()
            except OSError:
                pass
            require(valid, f"Public SHA-256 mismatch: {name}")

    def remote(self,command,capture=False,*,input_data=None):
        return subprocess.run([self.ssh,*self.options,self.host,command],check=True,
                              stdout=subprocess.PIPE if capture else None, input=input_data, timeout=self.upload_timeout).stdout

    def retry_upload(self, operation):
        for attempt in range(self.upload_attempts):
            try:
                return operation()
            except subprocess.TimeoutExpired:
                if attempt + 1 == self.upload_attempts:
                    raise ValueError("Release transport timed out; its staged objects were retained") from None
            except subprocess.CalledProcessError as error:
                sftp_failure = error.returncode == 1 and error.cmd[0] == self.sftp
                if (error.returncode != 255 and not sftp_failure) or attempt + 1 == self.upload_attempts:
                    raise
            time.sleep(2 ** attempt)

    def staged_file(self, begin, nonce, name, digest, immutable):
        transaction = shlex.quote(f"{self.staging_directory}/{nonce}")
        staged = shlex.quote(f"{self.staging_directory}/{nonce}/{name}")
        command = f"{begin}test -d {transaction}; test ! -L {transaction}; "
        if immutable:
            command += (f'if test -e {name} || test -L {name}; then '
                        f'{verify_remote_file(name,digest)}; echo live; exit 0; fi; ')
        command += (f'if test -e {staged} || test -L {staged}; then '
                    f'test -f {staged}; test ! -L {staged}; '
                    f'set -- $(sha256sum < {staged}); printf "%s %s\n" "$(wc -c < {staged})" "$1"; '
                    'else echo "0 -"; fi')
        reply = self.remote(command,capture=True).split()
        if reply == [b"live"]:
            return None
        require(len(reply) == 2 and re.fullmatch(rb"[0-9]+", reply[0])
                and re.fullmatch(rb"[a-f0-9]{64}|-", reply[1]), "Invalid upload checkpoint")
        return int(reply[0]), reply[1].decode("ascii")

    def stage_file(self, begin, nonce, local, digest, immutable):
        name = local.name
        size = local.stat().st_size
        file = str(local)
        cwd = None
        if self.windows:
            # A Win32 child can open an explicit UNC path even when its working directory
            # must be on a native drive. Do not copy the release to another local folder.
            file = subprocess.check_output(["wslpath", "-m", file], text=True).strip()
            cwd = Path(self.sftp).parent
        remote_path = f"{self.staging_directory}/{nonce}/{name}"

        def transfer():
            state = self.staged_file(begin, nonce, name, digest, immutable)
            if state is None or state == (size, digest):
                return
            offset, prefix = state
            method = "reput" if 0 < offset < size and prefix_sha(local, offset) == prefix else "put"
            batch = f"{method} {sftp_path(file)} {sftp_path(remote_path)}\n"
            subprocess.run([self.sftp,*self.options,"-q","-b","-",self.host],
                           input=batch.encode("utf-8"), stdout=subprocess.DEVNULL, cwd=cwd,
                           check=True, timeout=self.upload_timeout)
            state = self.staged_file(begin, nonce, name, digest, immutable)
            require(state is None or state == (size, digest), f"Staged SHA-256 mismatch: {name}")

        self.retry_upload(transfer)

    def preview_public_routes(self, seal):
        """No approval or public write: prove the sealed route plan can be validated before prompting."""
        route = validated_route_update(self, seal)
        helper = PurePosixPath(route["helper"])
        evidence = helper.parent / ("preview-" + seal["manifest"])
        guards = [verify_remote_file(str(helper.parent / name), digest) for name, digest in route["tools"].items()]
        command = ("set -eu; " + "; ".join(guards) + "; /usr/bin/python3 -I -B " +
                   shlex.quote(str(helper)) + " --preview --evidence " + shlex.quote(str(evidence)))
        try:
            result = json.loads(self.remote(command, capture=True, input_data=json.dumps(seal).encode()))
            require(result.get("status") in ("validated-only", "already-configured") and
                    result.get("manifestSha256") == seal["manifest"] and result.get("transaction") is None and
                    result.get("paths") == route_paths(seal),
                    "Unapproved route preview differs from the sealed plan")
        except (ValueError, subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
            raise DownloadRouteUnavailable("Frozen release route preview failed before confirmation") from error

    def preflight_public_routes(self, stage, raw, manifest, seal, release_id):
        if "publication" not in seal:
            return
        publication = validated_publication(self, stage, raw, manifest, seal)
        if "routeUpdate" in seal:
            route = validated_route_update(self, seal)
            verify_route_tools(stage, seal)
            approval = json.loads((stage / "approved.json").read_bytes())
            approved_release(seal, approval, release_id)
            helper = PurePosixPath(route["helper"])
            evidence = helper.parent / f"route-{self.channel}-{seal['version']}-{release_id}"
            guards = [verify_remote_file(str(helper.parent / name), digest) for name, digest in route["tools"].items()]
            command = ("set -eu; " + "; ".join(guards) + "; /usr/bin/python3 -I -B " +
                       shlex.quote(str(helper)) + (" --initialize" if "downloadProtocol" in seal else " --preflight") +
                       " --transaction " + shlex.quote(release_id) +
                       " --evidence " + shlex.quote(str(evidence)))
            payload = json.dumps(dict(seal=seal, approval=approval), separators=(",", ":")).encode()
            result = json.loads(self.retry_upload(lambda: self.remote(command, capture=True, input_data=payload)))
            require(result.get("status") in ("validated-only", "already-configured", "applied") and
                    result.get("transaction") == release_id and result.get("manifestSha256") == seal["manifest"] and
                    result.get("paths") == route_paths(seal),
                    "Public download route preflight differs from the approved release")
            return
        # OPTIONS advertises the exact read rule even when the future file does not exist.
        # It is not a substitute for the later complete public GET and SHA-256 check.
        for entry in publication["artifacts"]:
            answer = subprocess.check_output([
                *self.asset_client(public=True), "--no-fail", "--max-time", "45", "--max-filesize", "65536",
                "--request", "OPTIONS", "--dump-header", "-", "--output", "NUL" if self.windows else os.devnull,
                "--write-out", "\n%{http_code}", urljoin(self.manifest_url, entry["name"])])
            headers, status = answer.rsplit(b"\n", 1)
            allowed = re.findall(rb"(?im)^allow:\s*([^\r\n]+)", headers)
            methods = sorted(item.strip() for value in allowed for item in value.split(b","))
            require(status.strip() == b"405" and methods == [b"GET", b"HEAD"],
                    f"Public download routes are not ready before upload: {entry['path']}")

    def ensure_public_routes(self, stage, raw, manifest, seal, release_id, preflight, nonce, locked, check):
        publication = validated_publication(self, stage, raw, manifest, seal)
        if "routeUpdate" not in seal:
            if "publication" not in seal:
                return []  # Historical declarations never gain new route-write authority.
            missing = []
            for entry in publication["artifacts"]:
                if entry["kind"] == "manifest":
                    continue  # A first beta pointer does not exist until the later CAS.
                # The existing full-GET checks below verify content once; probe HEAD availability here.
                for method in ("HEAD",):
                    status = subprocess.check_output([
                        *self.asset_client(public=True), "--no-fail", "--max-time", "45", "--head",
                        "--request", method, "--output", "NUL" if self.windows else os.devnull,
                        "--write-out", "%{http_code}", urljoin(self.manifest_url, entry["name"])]).strip()
                    if status in (b"404", b"405"):
                        missing.append((entry["path"], method))
                    else:
                        require(status == b"200", f"Public artifact {method} HTTP {status!r}: {entry['name']}")
            require(not missing, "Missing approved exact GET/HEAD routes: " + repr(missing))
            return []
        route = validated_route_update(self, seal)
        approval_path = stage / "approved.json"
        require(approval_path.is_file() and not approval_path.is_symlink(), "Missing desktop approval")
        approval = json.loads(approval_path.read_bytes())
        approved_release(seal, approval, release_id)
        # Copies inside the existing private upload transaction are requests, never another approval ledger.
        private_records = ["seal.json", "approved.json"]
        for name in private_records:
            require((stage / name).is_file() and not (stage / name).is_symlink(), "Missing route input")
            self.stage_file(preflight, nonce, stage / name, sha(stage / name), immutable=False)
        helper = PurePosixPath(route["helper"])
        transaction = PurePosixPath(self.staging_directory) / nonce
        evidence = helper.parent / f"route-{self.channel}-{seal['version']}-{release_id}"
        guards = [verify_remote_file(str(helper.parent / name), digest) for name, digest in route["tools"].items()]
        guards.extend(verify_remote_file(str(transaction / name), sha(stage / name)) for name in
                      ["seal.json", "approved.json", "manifest.json"])
        destination = published_directory(self) if "downloadProtocol" in seal else self.directory
        guards.extend(verify_remote_file(str(PurePosixPath(destination)/entry["name"]), entry["sha256"]) for entry in
                      publication["artifacts"] if entry["kind"] != "manifest")
        arguments = ["--seal", str(transaction / "seal.json"), "--approval", str(transaction / "approved.json"),
                     "--manifest", str(transaction / "manifest.json"), "--directory", destination,
                     "--transaction", release_id, "--evidence", str(evidence)]
        command = (locked + check + "; " + "; ".join(guards) + "; /usr/bin/python3 -I -B " +
                   shlex.quote(str(helper)) + " " + " ".join(shlex.quote(value) for value in arguments))
        self.retry_upload(lambda: self.remote(command))
        return private_records

    def verify_metadata_before_switch(self, stage, name, digest, seal, release_id):
        size = (stage / name).stat().st_size
        with tempfile.TemporaryDirectory(dir=stage.parent) as probe:
            try:
                self.download(name, digest, Path(probe) / name, expected_size=size)
                return
            except subprocess.CalledProcessError as error:
                if error.returncode != 22:
                    raise
            status = subprocess.check_output([
                *self.asset_client(public=True), "--no-fail", "--max-time", "45", "--max-filesize", "65536",
                "--output", "NUL" if self.windows else os.devnull, "--write-out", "%{http_code}",
                urljoin(self.manifest_url, name)]).strip()
            if status in (b"404", b"405"):
                if "metadataRoute" in seal:
                    raise ValueError("Historical metadata route approval is read-only; use its original frozen publisher")
                raise ValueError(f"Public metadata unavailable: {name}; prepare the exact release GET/HEAD routes")
            require(status == b"200", f"Public metadata HTTP {status!r}: {name}")
            self.download(name, digest, Path(probe) / name, expected_size=size)

    def upload(self,stage,baseline_hash,raw,manifest,session=None,*,seal):
        """Immutable version files first. Compare-and-swap the live manifest last."""
        stage=stage.resolve()
        release_id=session or uuid.uuid4().hex
        require(re.fullmatch(r"[0-9a-f]{32}",release_id) and
                ((self.channel == "beta" and baseline_hash is None) or
                 isinstance(baseline_hash, str) and re.fullmatch(r"[0-9a-f]{64}",baseline_hash)),
                "Invalid release transaction")
        require(parse_android_update_manifest(raw) == manifest and seal.get("channel") == self.channel and
                seal.get("url") == self.manifest_url and seal.get("host") == self.host and
                seal.get("directory") == self.directory and seal.get("baseline") == baseline_hash and
                seal.get("manifest") == hashlib.sha256(raw).hexdigest() and
                seal.get("android") == manifest["sha256"] and seal.get("version") == manifest["versionName"] and
                seal.get("code") == manifest["versionCode"] and
                re.fullmatch(r"[0-9a-f]{64}", str(seal.get("source"))), "Sealed manifest belongs to another release")
        publication = validated_publication(self, stage, raw, manifest, seal)
        android_assets = dict(assets(manifest))
        names = [(entry["name"], entry["sha256"]) for entry in publication["artifacts"] if entry["kind"] != "manifest"]
        if seal.get("platforms") == ["android"]:
            require(self.channel == "stable" and "windows" not in seal and "windowsMetadata" not in seal,
                    "Invalid Android-only release")
            prior, previous = self.manifest()
            require(hashlib.sha256(prior).hexdigest() == baseline_hash and self.windows_release(prior, previous) is None,
                    "Android-only promotion requires its original Android-only baseline")
        require((stage/"manifest.json").read_bytes() == raw and
                all(sha(stage/name) == digest for name,digest in names), "Sealed artifacts changed")
        self.verify_download_route(seal)
        self.preflight_public_routes(stage, raw, manifest, seal, release_id)
        destination = published_directory(self) if "downloadProtocol" in seal else self.directory
        nonce=".release-"+release_id
        manifest_hash=hashlib.sha256(raw).hexdigest()
        check = (f'echo "{baseline_hash}  manifest.json" | sha256sum --status -c -' if baseline_hash is not None
                 else "test ! -e manifest.json; test ! -L manifest.json")
        begin = f"set -eu; cd {shlex.quote(self.base_directory)}; "
        if self.channel == "beta":
            begin += "mkdir -p -- beta; test ! -L beta; cd -- beta; "
        locked=begin+"exec 9<.; flock -w 45 9; "
        private_root = shlex.quote(self.base_directory + ".staging")
        private_channel = shlex.quote(self.staging_directory)
        transaction_path = f"{self.staging_directory}/{nonce}"
        transaction = shlex.quote(transaction_path)
        destination_quoted = shlex.quote(destination)
        # Both layouts represent the same immutable URL. A projection cannot replace
        # bytes still addressed by an older client or an already approved old seal.
        existing_checks = []
        for directory in sorted({self.directory, published_directory(self)}):
            for name, digest in names:
                path = str(PurePosixPath(directory) / name)
                quoted = shlex.quote(path)
                existing_checks.append(f'if test -e {quoted} || test -L {quoted}; then {verify_remote_file(path, digest)}; fi')
        immutable_checks = "; ".join(existing_checks)
        allowed_names = "|".join([name for name, _ in names] + ["manifest.json"])
        legacy_contents = (
            f'for old_file in {nonce}/* {nonce}/.[!.]* {nonce}/..?*; do '
            'if test ! -e "$old_file" && test ! -L "$old_file"; then continue; fi; '
            f'case "${{old_file##*/}}" in {allowed_names}) test -f "$old_file"; test ! -L "$old_file";; '
            '*) echo "Unknown file in legacy release staging" >&2; exit 1;; esac; done; ')
        prepare_staging = (
            f"test -d {destination_quoted}; test ! -L {destination_quoted}; "
            f'test "$(stat -c %d .)" = "$(stat -c %d {destination_quoted})"; '
            f"umask 077; test ! -L {private_root}; mkdir -p -- {private_root}; test -d {private_root}; "
            f"test ! -L {private_channel}; mkdir -p -- {private_channel}; test -d {private_channel}; "
            f'test "$(stat -c %d .)" = "$(stat -c %d {private_channel})"; '
            f"if test -e {nonce} || test -L {nonce}; then test -d {nonce}; test ! -L {nonce}; "
            + legacy_contents +
            f'test "$(stat -c %d {nonce})" = "$(stat -c %d {private_channel})"; '
            f"test ! -e {transaction}; test ! -L {transaction}; mv -T -- {nonce} {transaction}; fi; "
            f"mkdir -p -- {transaction}; test -d {transaction}; test ! -L {transaction}; "
            f'test "$(stat -c %d .)" = "$(stat -c %d {transaction})"')
        self.retry_upload(lambda: self.remote(
            locked+check+"; "+immutable_checks+"; "+prepare_staging))
        preflight = begin + check + f"; cd {destination_quoted}; "
        for n,h in names:
            self.stage_file(preflight, nonce, stage/n, h, immutable=True)
        self.stage_file(preflight, nonce, stage/"manifest.json", manifest_hash, immutable=False)
        cmds=[f"test -d {transaction}; test ! -L {transaction}"]
        for n,h in names:
            staged = f"{transaction_path}/{n}"
            target = str(PurePosixPath(destination) / n)
            quoted_target = shlex.quote(target)
            cmds += [f'if test ! -e {quoted_target} && test ! -L {quoted_target}; then {verify_remote_file(staged,h)}; '
                     f'chmod 644 {shlex.quote(staged)}; mv -n -- {shlex.quote(staged)} {quoted_target}; fi', verify_remote_file(target,h)]
        self.retry_upload(lambda: self.remote(locked+check+"; "+immutable_checks+"; "+"; ".join(cmds)))
        private_records = self.ensure_public_routes(stage, raw, manifest, seal, release_id, preflight, nonce, locked, check)
        if "downloadProtocol" in seal:
            self.verify_download_route({k:v for k,v in seal.items() if k != "routeUpdate"})
        for n,h in names:
            if n == windows_release_name(manifest):
                # This small document is the Windows client's public pointer. Compare its actual GET before cutover.
                self.verify_metadata_before_switch(stage, n, h, seal, release_id)
            elif n not in android_assets:
                require(self.length(n)==(stage/n).stat().st_size,f"Public file size differs: {n}")
                with tempfile.TemporaryDirectory(dir=stage.parent) as probe:
                    self.download(n, h, Path(probe) / n, expected_size=(stage/n).stat().st_size)
        for n,h in android_assets.items():
            self.verify_android_download_before_switch(stage, n, h)
        # A lost SSH exit acknowledgement after the rename can safely retry the
        # readback. A genuinely different live manifest must still win the CAS.
        verified_assets="; ".join(verify_remote_file(str(PurePosixPath(destination)/n),h) for n,h in names)
        leftovers=" ".join(shlex.quote(f"{transaction_path}/{n}") for n in [*(name for name, _ in names), "manifest.json", *private_records])
        staged_manifest = f"{transaction_path}/manifest.json"
        self.retry_upload(lambda: self.remote(
            locked+immutable_checks+"; "+verified_assets+"; "
            f'if ! ( {verify_remote_file("manifest.json",manifest_hash)} ); then '
            f'{check}; test -d {transaction}; test ! -L {transaction}; {verify_remote_file(staged_manifest,manifest_hash)}; '
            f'chmod 644 {shlex.quote(staged_manifest)}; mv -fT -- {shlex.quote(staged_manifest)} manifest.json; fi; '
            f'{verify_remote_file("manifest.json",manifest_hash)}; '
            f'if test -d {transaction}; then test ! -L {transaction}; rm -f -- {leftovers}; '
            f'rmdir --ignore-fail-on-non-empty {transaction}; fi'))
