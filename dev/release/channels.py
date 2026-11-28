"""Release verified Android and Windows packages from the same private development snapshot."""
import argparse
from contextlib import nullcontext
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
from source_archive import unpack_source
from source_layout import source_path
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import uuid

from android_publish import locked, read, save
from android_transport import (ANDROID_UPDATE_KEYS, PUBLIC_DOWNLOAD_PROTOCOL, Transport, assets, check_windows_package,
                               parse_android_update_manifest, parse_manifest, require, sealed_windows_assets,
                               sha, stable_route_config, windows_release_name, published_root)

ROOT = Path(__file__).resolve().parents[2]
STATE = Path.home() / ".local/state/reduction/channels"
DIGEST = re.compile(r"[a-f0-9]{64}")
VERSION = re.compile(r"(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}")
REVIEW_SCRIPT = ROOT / "dev/release/confirm-channel.ps1"


def timestamp():
    return datetime.now(timezone.utc).isoformat()


def fingerprint(data):
    return hashlib.sha256(data).hexdigest()


def prompt_owner(review, folder):
    # No switch, environment variable or input stream substitutes for the desktop decision.
    request = folder / "review.json"
    save(request, review)
    native = lambda path: subprocess.check_output(["wslpath", "-w", str(path)], text=True).strip()
    powershell = "/mnt/c/Windows/System32/WindowsPowerShell/v1.0/powershell.exe"
    result = subprocess.run([powershell, "-NoProfile", "-STA", "-ExecutionPolicy", "Bypass", "-File",
                             native(REVIEW_SCRIPT), "-ReviewFile", native(request)], capture_output=True)
    if result.returncode == 2:
        raise ValueError("已取消发布。候选文件仍可复核。")
    require(result.returncode == 0, "无法取得桌面用户确认，请从发布机的已登录桌面发起")
    answer = json.loads(result.stdout)
    require(answer.get("manifest") == review["manifest"] and answer.get("channel") == review["channel"]
            and answer.get("windowsMetadata") == review.get("windowsMetadata")
            and re.fullmatch(r"S-1-[0-9-]+", answer.get("sid", "")), "Approval identity mismatch")
    return answer["sid"]


def baseline(net):
    result = net.manifest_or_none()
    if result is None:
        require(net.channel == "beta", "Missing stable release baseline")
        return None, None
    return result


def prepare_baseline_apk(net, old, manifest_digest, destination):
    folder = STATE / net.channel / old["versionName"]
    receipt_path = folder / "verified.json"
    readback = folder / "readback"
    expected = dict(version=old["versionName"], code=old["versionCode"], channel=net.channel,
                    url=net.manifest_url, manifest=manifest_digest)
    try:
        if receipt_path.is_file() and not any(path.is_symlink() for path in (folder, receipt_path, readback)):
            receipt = read(receipt_path)
            if (isinstance(receipt, dict) and type(receipt.get("code")) is int
                    and all(receipt.get(k) == v for k, v in expected.items())):
                flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK
                with os.fdopen(os.open(readback / old["apk"], flags), "rb") as source:
                    if stat.S_ISREG(os.fstat(source.fileno()).st_mode):
                        with destination.open("wb") as output:
                            shutil.copyfileobj(source, output)
                        if sha(destination) == old["sha256"]:
                            return
    except (OSError, ValueError):
        pass  # A missing or unreadable local receipt or APK is a cache miss.
    destination.unlink(missing_ok=True)
    net.download(old["apk"], old["sha256"], destination)


def next_version_code(net, minimum):
    """Allocate above existing seals while the caller holds the channel lock."""
    require(type(minimum) is int and minimum > 0, "Invalid minimum Android version code")
    code = minimum
    for path in (STATE / net.channel).glob("*/seal.json"):
        version = path.parent.name
        if not VERSION.fullmatch(version):
            continue  # Archived seals no longer reserve a release folder.
        require(not path.parent.is_symlink() and path.is_file() and not path.is_symlink(),
                f"Invalid release reservation: {version}")
        seal = read(path)
        require(isinstance(seal, dict) and seal.get("version") == version and seal.get("channel") == net.channel
                and type(seal.get("code")) is int and seal["code"] > 0,
                f"Invalid release reservation: {version}")
        code = max(code, seal["code"] + 1)
    require(code <= 2**31 - 1, "Android version code space exhausted")
    return code


def prepare_candidate(net, version, candidate_id, android_only=False):
    require(VERSION.fullmatch(version), "Expected version X.Y.Z")
    require(not android_only or net.channel == "stable", "Android-only publication requires the stable phone channel")
    folder = STATE / net.channel / version
    existing = read(folder / "seal.json")
    if existing:
        require((existing.get("platforms") == ["android"]) == android_only,
                "This version is sealed for a different set of platforms")
        require(candidate_id is None or existing["candidate"] == candidate_id,
                "This version already names a different sealed candidate")
        return folder
    latest = read(STATE / "internal/latest.json")
    if candidate_id is None:
        require(latest, "No successful internal build is available")
        candidate_id = latest["candidate"]
    require(DIGEST.fullmatch(candidate_id), "Expected the internal candidate digest")
    internal = STATE / "internal" / candidate_id
    candidate = read(internal / "candidate.json")
    require(candidate and candidate.get("candidate") == candidate_id, "Unknown internal candidate")
    raw, old = baseline(net)
    if android_only:
        require(old is not None and net.windows_release(raw, old) is None,
                "This channel already shares a Windows release; preserve its published version")
    if old is not None:
        require(tuple(map(int, version.split("."))) > tuple(map(int, old["versionName"].split("."))),
                "This channel requires a higher version")
    code = next_version_code(net, old["versionCode"] + 1 if old else candidate["versionCode"])
    base_hash = fingerprint(raw) if raw is not None else None
    folder.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=folder.parent, prefix=".prepare-") as name:
        temp = Path(name)
        src = temp / "source"
        src.mkdir()
        unpack_source(internal / "source.tar", src, candidate["sourceTarSha256"])
        from internal_build import materialize_inputs
        materialize_inputs(src, ROOT)
        output = temp / "output"
        command = ["python3", "-B", str(source_path(src, "dev/release/android_publish.py", "tools/release/android_publish.py")), "prepare",
                   "--channel", net.channel, "--version", version, "--code", str(code), "--output", str(output)]
        if old:
            base = temp / "baseline"
            base.mkdir()
            save(base / "manifest.json", raw)
            prepare_baseline_apk(net, old, base_hash, base / old["apk"])
            command.extend(["--baseline", str(base)])
        subprocess.run(command, cwd=src, check=True)
        receipt = read(output / "android-receipt.json")
        require(receipt["baselineManifestSha256"] == base_hash and receipt["sourceVersion"] == candidate["sourceVersion"]
                and receipt["manifestUrl"] == net.manifest_url and receipt["channel"] == net.channel,
                "Signed Android files do not match the approved development source or destination")
        manifest_file = output / "manifest.json"
        original = manifest_file.read_bytes()
        require(fingerprint(original) == receipt["manifestSha256"], "Android manifest changed")
        m = parse_manifest(original)
        require(m["versionName"] == version and m["versionCode"] == code and m["sha256"] == receipt["apkSha256"]
                and m.get("channel") == net.channel and m.get("manifestUrl") == net.manifest_url,
                "Android release identity mismatch")
        m = {key: value for key, value in m.items() if key in ANDROID_UPDATE_KEYS}
        save(manifest_file, m)
        public_raw = manifest_file.read_bytes()
        parse_android_update_manifest(public_raw)
        seal = dict(candidate=candidate_id, manifest=fingerprint(public_raw), channel=net.channel,
                    version=version, code=code, url=net.manifest_url, baseline=base_hash,
                    source=candidate["sourceVersion"], android=m["sha256"],
                    host=net.host, directory=net.directory, downloadProtocol=PUBLIC_DOWNLOAD_PROTOCOL,
                    publicRoot=published_root(net))
        if android_only:
            seal["platforms"] = ["android"]
        else:
            route = stable_route_config(net)
            if route:
                helper = src / "services/account/deploy/publish-proxy.py"
                require(helper.is_file() and not helper.is_symlink(), "Stable metadata helper is absent from frozen source")
                seal["metadataRoute"] = dict(route, helperSha256=sha(helper))
            from windows_candidate import build_windows
            distribution = source_path(src, "device/windows/build/install/reduction", "desktop/build/install/reduction")
            package = build_windows(src, distribution, output, version, net.channel,
                                    source_version=candidate["sourceVersion"])
            require(package == output / f"Reduction-Windows-x64-v{version}.zip", "Unexpected Windows ZIP path")
            windows = dict(zip=package.name, size=package.stat().st_size, sha256=sha(package))
            metadata = output / windows_release_name(m)
            save(metadata, dict(schema=1, versionName=version, versionCode=code, channel=net.channel,
                                manifestUrl=net.manifest_url, manifestSha256=seal["manifest"],
                                sourceVersion=seal["source"], windows=windows))
            seal.update(windows=windows["sha256"], windowsMetadata=sha(metadata))
        save(output / "seal.json", seal)
        output.rename(folder)
    return folder


def publish_sealed(net, folder, confirm=prompt_owner):
    seal = read(folder / "seal.json")
    raw = (folder / "manifest.json").read_bytes()
    m = parse_manifest(raw)
    android_only = seal.get("platforms") == ["android"]
    legacy = bool(m.keys() - ANDROID_UPDATE_KEYS)
    if seal.get("metadataRoute") is not None:
        require(net.channel == "stable" and not android_only and not legacy, "Unexpected metadata route approval scope")
    require(net.channel in ("beta", "stable") and seal["channel"] == net.channel
            and seal["url"] == net.manifest_url
            and seal["host"] == net.host and seal["directory"] == net.directory, "Publication destination changed")
    if "downloadProtocol" in seal:
        require(seal.get("publicRoot") == published_root(net), "Sealed public projection changed")
    require(fingerprint(raw) == seal["manifest"] and DIGEST.fullmatch(seal["source"])
            and seal["version"] == m["versionName"] and seal["code"] == m["versionCode"]
            and seal["android"] == m["sha256"],
            "The sealed release has changed")
    if legacy:
        require(m.get("channel") == seal["channel"] and m.get("manifestUrl") == seal["url"]
                and m.get("sourceVersion") == seal["source"], "Legacy release identity differs from its seal")
    else:
        parse_android_update_manifest(raw)
    files = assets(m)
    if android_only:
        require(net.channel == "stable" and (not legacy or m.get("releasePlatforms") == ["android"])
                and "windows" not in m and "windows" not in seal and "windowsMetadata" not in seal,
                "Invalid Android-only release")
    elif legacy:
        win = check_windows_package(m, m["windows"])
        require("releasePlatforms" not in m and "platforms" not in seal and seal["windows"] == win["sha256"] and
                (folder / win["zip"]).stat().st_size == win["size"], "Windows artifact identity mismatch")
        files.append((win["zip"], win["sha256"]))
    else:
        require("platforms" not in seal, "Invalid release platform selection")
        files.extend(sealed_windows_assets(net, folder, raw, m, seal))
    for name, digest in files:
        require(sha(folder / name) == digest, f"Candidate bytes changed: {name}")
    prior, previous = baseline(net)
    if android_only:
        require(previous is not None and net.windows_release(prior, previous) is None, "Cannot replace a shared Windows release")
    reverify = (folder / "verified.json").exists()
    if reverify and prior != raw:
        raise ValueError("Previously verified release is no longer live. Preserve the channel's current selection.")
    require(prior == raw or (fingerprint(prior) if prior is not None else None) == seal["baseline"],
            "The channel baseline moved. Inspect the published version.")
    if prior != raw and "downloadProtocol" in seal:
        net.verify_download_route(seal)
    approval = read(folder / "approved.json")
    if legacy:
        require(prior == raw and approval is not None,
                "This sealed manifest is incompatible with installed Android apps; prepare a compatible release")
    if approval is not None:
        require(approval.get("review") == seal and re.fullmatch(r"S-1-[0-9-]+", approval.get("sid", ""))
                and re.fullmatch(r"[a-f0-9]{32}", approval.get("transaction", "")),
                "Approval belongs to a different release")
    # A disk receipt is an audit record, never authority to write a public pointer. If a prior
    # process exited before cutover, get fresh consent. An already-completed cutover is read-only.
    if prior != raw or approval is None:
        sid = confirm(seal, folder)
        transaction = approval["transaction"] if approval else uuid.uuid4().hex
        approval = dict(review=seal, sid=sid, approvedAt=timestamp(), transaction=transaction)
        save(folder / "approved.json", approval)
    if prior != raw:
        net.upload(folder, seal["baseline"], raw, m, session=approval["transaction"], seal=seal)
    require(net.manifest()[0] == raw, "Public channel has not switched to the approved manifest")
    readback = folder / "readback"
    # Resume an unfinished first read in place. Updating a completed receipt requires a new
    # set of public bytes and must not consume a previous run's completed files or ranges.
    with (tempfile.TemporaryDirectory(dir=folder) if reverify else nullcontext(readback)) as work:
        for name, digest in files:
            dest = Path(work) / name
            if name == windows_release_name(m):
                net.download(name, digest, dest, expected_size=(folder / name).stat().st_size)
            else:
                net.download(name, digest, dest)
            require(sha(dest) == digest, f"Public download mismatch: {name}")
        require(net.manifest()[0] == raw, "Channel moved during verification")
        if reverify:
            readback.mkdir(exist_ok=True)
            for name, _ in files:
                (Path(work) / name).replace(readback / name)
    verified = dict(version=seal["version"], candidate=seal["candidate"], manifest=seal["manifest"],
                    channel=net.channel, url=net.manifest_url, code=seal["code"], verifiedAt=timestamp())
    if android_only:
        verified["platforms"] = ["android"]
    save(folder / "verified.json", verified)
    save(folder.parent / "latest.json", verified)
    return verified


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command")
    sub.add_parser("internal", help="build and publish changed development inputs to this user's private directory")
    sub.add_parser("status")
    for action in ("prepare", "promote"):
        command = sub.add_parser(action)
        command.add_argument("channel", choices=("beta", "stable"))
        command.add_argument("version")
        command.add_argument("--candidate", help="internal candidate SHA-256; defaults to the latest successful build")
        command.add_argument("--android-only", action="store_true", help="update the existing Android-only stable feed")
    args = parser.parse_args()
    os.umask(0o077)
    STATE.mkdir(mode=0o700, parents=True, exist_ok=True)
    require(STATE.stat().st_uid == os.getuid() and not STATE.stat().st_mode & 0o077, "Release state must be user-private")
    if args.command in (None, "status"):
        records = {ch: read(STATE / ch / "latest.json") for ch in ("internal", "beta", "stable")}
        failure = read(STATE / "internal/last-failure.json")
        if failure:
            records["internalLastFailure"] = failure
        if records["stable"] is None:
            # Before the first dual-channel publication, display the inherited verified Android release.
            from android_publish import LAST
            previous = read(LAST)
            if previous and previous.get("verified") is True:
                records["stable"] = {"legacyAndroid": previous}
        print(json.dumps(records, indent=2, ensure_ascii=False))
        return
    if args.command == "internal":
        from internal_build import build_internal
        with locked(STATE / "internal.lock"):
            print(json.dumps(build_internal(ROOT, STATE), ensure_ascii=False))
        return
    # Separate channels can prepare independently. The same channel serializes staging, consent and publication.
    with locked(STATE / (args.channel + ".lock")):
        net = Transport(args.channel)
        folder = prepare_candidate(net, args.version, args.candidate, args.android_only)
        if args.command == "prepare":
            print(folder)
        else:
            print(json.dumps(publish_sealed(net, folder), ensure_ascii=False))


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError, subprocess.CalledProcessError) as error:
        sys.exit(f"Release failed: {error}")
