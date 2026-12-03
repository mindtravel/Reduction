"""Release verified Android and Windows packages from the same private development snapshot."""
import argparse
from contextlib import nullcontext
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
from source_archive import unpack_source
from source_layout import source_layout
from public_projection import PUBLIC_DOWNLOAD_PROTOCOL, add_descriptor, published_root
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import uuid
from release_state import sync_directory
import trial_soak

from android_publish import DEEPSEEK_CONCURRENCY_RECEIPT, locked, read, save
from android_transport import (ANDROID_UPDATE_KEYS, PublicReadbackContext, Transport, assets, check_windows_package,
                               parse_android_update_manifest, parse_manifest, require, sealed_windows_assets,
                               sha, windows_release_name)
from release_protocol import (publication_manifest, validated_publication, sealed_route_update,
                              store_route_tools, verify_route_tools)

ROOT = Path(__file__).resolve().parents[2]
STATE = Path.home() / ".local/state/reduction/channels"
DIGEST = re.compile(r"[a-f0-9]{64}")
VERSION = re.compile(r"(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}")
REVIEW_SCRIPT = ROOT / "dev/release/confirm-channel.ps1"
MAX_VERSION_CODE = 2**31 - 1


def check_minimum_version_code(value):
    require(type(value) is int and 1 <= value <= MAX_VERSION_CODE,
            "Invalid minimum version code: expected an integer from 1 to 2147483647")
    return value


def parse_minimum_version_code(raw):
    if not re.fullmatch(r"[1-9][0-9]*", raw):
        raise argparse.ArgumentTypeError("minimum version code must be a positive decimal integer")
    try:
        return check_minimum_version_code(int(raw))
    except ValueError as error:
        raise argparse.ArgumentTypeError("minimum version code must be from 1 to 2147483647") from error


def timestamp():
    return datetime.now(timezone.utc).isoformat()


def fingerprint(data):
    return hashlib.sha256(data).hexdigest()


def prompt_owner(review, folder):
    # No switch, environment variable or input stream substitutes for the desktop decision.
    request = folder / "review.json"
    save(request, review)
    request_hash = fingerprint(request.read_bytes())
    native = lambda path: subprocess.check_output(["wslpath", "-w", str(path)], text=True).strip()
    powershell = "/mnt/c/Windows/System32/WindowsPowerShell/v1.0/powershell.exe"
    result = subprocess.run([powershell, "-NoProfile", "-STA", "-ExecutionPolicy", "Bypass", "-File",
                             native(REVIEW_SCRIPT), "-ReviewFile", native(request)], capture_output=True)
    if result.returncode == 2:
        raise ValueError("已取消发布。候选文件仍可复核。")
    require(result.returncode == 0, "无法取得桌面用户确认，请从发布机的已登录桌面发起")
    answer = json.loads(result.stdout)
    require(fingerprint(request.read_bytes()) == request_hash and answer.get("reviewSha256") == request_hash and
            answer.get("manifest") == review["manifest"] and answer.get("channel") == review["channel"]
            and answer.get("windowsMetadata") == review.get("windowsMetadata")
            and re.fullmatch(r"S-1-[0-9-]+", answer.get("sid", "")), "Approval identity mismatch")
    return answer["sid"]


def baseline(net):
    result = net.manifest_or_none()
    if result is None:
        require(net.channel in ("beta", "trial"), "Missing stable release baseline")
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


def iter_reservations(state):
    """Yield valid sealed version codes for every channel in this state directory."""
    for path in Path(state).glob("*/*/seal.json"):
        owner, version = path.parent.parent.name, path.parent.name
        if not VERSION.fullmatch(version):
            continue  # Archived seals no longer reserve a release folder.
        require(not path.parent.is_symlink() and path.is_file() and not path.is_symlink(),
                f"Invalid release reservation: {version}")
        seal = read(path)
        require(isinstance(seal, dict) and seal.get("version") == version and seal.get("channel") == owner
                and type(seal.get("code")) is int and seal["code"] > 0,
                f"Invalid release reservation: {version}")
        yield path, seal


def require_unused_version_code(state, channel, code):
    """Reject a release whose versionCode already names another channel's seal."""
    for _, seal in iter_reservations(state):
        if seal["channel"] != channel and seal["code"] == code:
            raise ValueError(f"Version code {code} is already sealed for {seal['channel']} "
                             f"{seal['version']}; the same version code cannot appear in two channels")


def next_version_code(net, minimum):
    """Allocate above this channel's seals while avoiding codes sealed in any channel."""
    require(type(minimum) is int and minimum > 0, "Invalid minimum Android version code")
    code = minimum
    used = set()
    for _, seal in iter_reservations(STATE):
        used.add(seal["code"])
        if seal["channel"] == net.channel:
            code = max(code, seal["code"] + 1)
    while code in used:
        code += 1
    require(code <= MAX_VERSION_CODE, "Android version code space exhausted")
    return code


def prepare_candidate(net, version, candidate_id, android_only=False, migration_request=None, minimum_version_code=None, progress=lambda phase, staging=None: None):
    if minimum_version_code is not None:
        check_minimum_version_code(minimum_version_code)
    require(VERSION.fullmatch(version), "Expected version X.Y.Z")
    require(not android_only or net.channel == "stable", "Android-only publication requires the stable phone channel")
    folder = STATE / net.channel / version
    progress("candidate")
    existing = read(folder / "seal.json")
    if existing:
        require(migration_request is None or existing.get("migration", {}).get("requestSha256") == sha(migration_request),
                "Existing seal names another migration request")
        require((existing.get("platforms") == ["android"]) == android_only,
                "This version is sealed for a different set of platforms")
        require(candidate_id is None or existing["candidate"] == candidate_id,
                "This version already names a different sealed candidate")
        require(type(existing.get("code")) is int and 1 <= existing["code"] <= MAX_VERSION_CODE,
                "Invalid sealed version code")
        require_unused_version_code(STATE, net.channel, existing["code"])
        if minimum_version_code is not None:
            require(type(existing.get("code")) is int and 1 <= existing["code"] <= MAX_VERSION_CODE,
                    "Invalid sealed version code")
            require(existing["code"] >= minimum_version_code,
                    "Existing sealed version code is below requested minimum; use a new version")
        if "publication" in existing:
            progress("verify-seal")
            raw = (folder / "manifest.json").read_bytes()
            require(fingerprint(raw) == existing["manifest"], "Sealed manifest changed")
            validated_publication(net, folder, raw, parse_manifest(raw), existing)
            verify_route_tools(folder, existing)
            if "superAgentDeepSeekConcurrencySha256" in existing:
                proof = folder / DEEPSEEK_CONCURRENCY_RECEIPT
                require(proof.is_file() and not proof.is_symlink()
                        and sha(proof) == existing["superAgentDeepSeekConcurrencySha256"],
                        "Sealed SuperAgent DeepSeek concurrency receipt is missing or changed")
        return folder
    latest = read(STATE / "internal/latest.json")
    if candidate_id is None:
        require(latest, "No successful internal build is available")
        candidate_id = latest["candidate"]
    require(DIGEST.fullmatch(candidate_id), "Expected the internal candidate digest")
    internal = STATE / "internal" / candidate_id
    candidate = read(internal / "candidate.json")
    require(candidate and candidate.get("candidate") == candidate_id, "Unknown internal candidate")
    progress("baseline")
    raw, old = baseline(net)
    if android_only:
        require(old is not None and net.windows_release(raw, old) is None,
                "This channel already shares a Windows release; preserve its published version")
    if old is not None:
        require(tuple(map(int, version.split("."))) > tuple(map(int, old["versionName"].split("."))),
                "This channel requires a higher version")
    minimum = old["versionCode"] + 1 if old else candidate["versionCode"]
    if minimum_version_code is not None:
        minimum = max(minimum, minimum_version_code)
    code = next_version_code(net, minimum)
    base_hash = fingerprint(raw) if raw is not None else None
    folder.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=folder.parent, prefix=".prepare-") as name:
        temp = Path(name)
        src = temp / "source"
        src.mkdir()
        progress("unpack", temp)
        unpack_source(internal / "source.tar", src, candidate["sourceTarSha256"])
        required = ["dev/release/android_publish.py"] + ([] if android_only else ["dev/release/run-windows-candidate.ps1"])
        require(all((src / name).is_file() and not (src / name).is_symlink() for name in required),
                "New publications require the current frozen release layout; historical tools are read-only")
        from internal_build import materialize_inputs
        materialize_inputs(src, ROOT)
        route = sealed_route_update(net, src)
        output = temp / "output"
        command = ["python3", "-B", str(src / "dev/release/android_publish.py"), "prepare",
                   "--channel", net.channel, "--version", version, "--code", str(code), "--output", str(output)]
        if old:
            base = temp / "baseline"
            base.mkdir()
            save(base / "manifest.json", raw)
            prepare_baseline_apk(net, old, base_hash, base / old["apk"])
            command.extend(["--baseline", str(base)])
        progress("android")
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
        if net.channel == "trial":
            seal["sealedAt"] = timestamp()
        if source_layout(src).standard:
            concurrency = output / DEEPSEEK_CONCURRENCY_RECEIPT
            concurrency_digest = receipt.get("superAgentDeepSeekConcurrencySha256")
            require(concurrency.is_file() and sha(concurrency) == concurrency_digest,
                    "SuperAgent DeepSeek concurrency receipt is missing or changed")
            seal["superAgentDeepSeekConcurrencySha256"] = concurrency_digest
        add_descriptor(output, seal)
        if android_only:
            seal["platforms"] = ["android"]
        else:
            progress("windows")
            from windows_candidate import build_windows
            distribution = source_layout(src).distribution(src)
            package = build_windows(src, distribution, output, version, net.channel,
                                    source_version=candidate["sourceVersion"])
            require(package == output / f"Reduction-Windows-x64-v{version}.zip", "Unexpected Windows ZIP path")
            windows = dict(zip=package.name, size=package.stat().st_size, sha256=sha(package))
            metadata = output / windows_release_name(m)
            save(metadata, dict(schema=1, versionName=version, versionCode=code, channel=net.channel,
                                manifestUrl=net.manifest_url, manifestSha256=seal["manifest"],
                                sourceVersion=seal["source"], windows=windows))
            seal.update(windows=windows["sha256"], windowsMetadata=sha(metadata))
        seal["publication"] = publication_manifest(net, output, public_raw, m, seal, new_projection=True)
        if route is not None:
            store_route_tools(src, output, route)
            seal["routeUpdate"] = route
        if migration_request is not None:
            require(route is not None, "Migration requires this seal's frozen route program and configuration baseline")
            from public_migration import prepare_plan
            seal["migration"] = prepare_plan(migration_request, seal)
        progress("seal")
        save(output / "seal.json", seal)
        # All receipts and artifacts reach stable storage before the final name is exposed.
        for base, directories, names in os.walk(output, topdown=False):
            for name in directories + names:
                require(not (Path(base) / name).is_symlink(), "Linked prepare output")
            for name in names:
                artifact = Path(base) / name
                require(artifact.is_file(), "Unexpected special prepare output")
                with artifact.open("rb") as stream:
                    os.fsync(stream.fileno())
            sync_directory(base)
        # A channel lock alone cannot see a concurrent prepare for another
        # channel; take the shared code lock before the seal becomes visible.
        with locked(STATE / "version-code.lock"):
            require_unused_version_code(STATE, net.channel, code)
            output.rename(folder)
        sync_directory(temp)
        sync_directory(folder.parent)
    return folder


def publish_sealed(net, folder, confirm=prompt_owner, soak_hours=None):
    seal = read(folder / "seal.json")
    concurrency_digest = seal.get("superAgentDeepSeekConcurrencySha256")
    if concurrency_digest is not None:
        concurrency = folder / DEEPSEEK_CONCURRENCY_RECEIPT
        require(concurrency.is_file() and sha(concurrency) == concurrency_digest,
                "Sealed SuperAgent DeepSeek concurrency receipt is missing or changed")
    raw = (folder / "manifest.json").read_bytes()
    m = parse_manifest(raw)
    android_only = seal.get("platforms") == ["android"]
    legacy = bool(m.keys() - ANDROID_UPDATE_KEYS)
    if seal.get("metadataRoute") is not None:
        require(net.channel == "stable" and not android_only and not legacy and "routeUpdate" not in seal,
                "Unexpected historical metadata route scope")
    require(net.channel in ("beta", "stable", "trial") and seal["channel"] == net.channel
            and seal["url"] == net.manifest_url
            and seal["host"] == net.host and seal["directory"] == net.directory, "Publication destination changed")
    require(fingerprint(raw) == seal["manifest"] and DIGEST.fullmatch(seal["source"])
            and seal["version"] == m["versionName"] and seal["code"] == m["versionCode"]
            and seal["android"] == m["sha256"],
            "The sealed release has changed")
    state = folder.parent.parent
    trial_soak.check_trial_soak(state, net.channel, seal["version"], seal["candidate"], soak_hours)
    trial_soak.check_promotion_version(state, net.channel, seal["version"], seal["code"])
    if legacy:
        require(m.get("channel") == seal["channel"] and m.get("manifestUrl") == seal["url"]
                and m.get("sourceVersion") == seal["source"], "Legacy release identity differs from its seal")
    else:
        parse_android_update_manifest(raw)
    if "downloadProtocol" in seal:
        require(seal.get("publicRoot") == published_root(net), "Sealed public projection changed")
    verify_route_tools(folder, seal)
    publication = validated_publication(net, folder, raw, m, seal)
    files = [(entry["name"], entry["sha256"]) for entry in publication["artifacts"] if entry["kind"] != "manifest"]
    if android_only:
        require(net.channel == "stable" and (not legacy or m.get("releasePlatforms") == ["android"])
                and "windows" not in m and "windows" not in seal and "windowsMetadata" not in seal,
                "Invalid Android-only release")
    elif legacy:
        win = check_windows_package(m, m["windows"])
        require("releasePlatforms" not in m and "platforms" not in seal and seal["windows"] == win["sha256"] and
                (folder / win["zip"]).stat().st_size == win["size"], "Windows artifact identity mismatch")
    else:
        require("platforms" not in seal, "Invalid release platform selection")
    for name, digest in files:
        require(sha(folder / name) == digest, f"Candidate bytes changed: {name}")
    prior, previous = baseline(net)
    if prior != raw and source_layout(ROOT).standard:
        require(concurrency_digest is not None,
                "This candidate predates the SuperAgent DeepSeek gate; prepare and seal a fresh candidate")
    historical_route_program = False
    if "routeUpdate" in seal:
        from release_protocol import ROUTE_TOOL_SOURCES
        historical_route_program = set(seal["routeUpdate"].get("tools", {})) != set(ROUTE_TOOL_SOURCES)
        if historical_route_program:
            require(prior == raw, "Historical frozen route programs are read-only; use their original publisher")
    if "publication" not in seal:
        require(prior == raw, "Historical seals are read-only in this publisher; use their original frozen tool")
    if seal.get("metadataRoute") is not None:
        require(prior == raw, "Historical metadata route seals are read-only in this publisher")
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
    if "publication" not in seal or historical_route_program:
        require(approval is not None, "Historical seals require their original approval for readback")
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
    readback_context = PublicReadbackContext(
        approval["transaction"], uuid.uuid4().hex if reverify else "publication-" + approval["transaction"],
        "reverification" if reverify else "publication")
    with (tempfile.TemporaryDirectory(dir=folder) if reverify else nullcontext(readback)) as work:
        for name, digest in files:
            dest = Path(work) / name
            if name == windows_release_name(m):
                net.download(name, digest, dest, expected_size=(folder / name).stat().st_size,
                             context=readback_context)
            else:
                net.download(name, digest, dest, context=readback_context)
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
        command.add_argument("channel", choices=("beta", "stable", "trial"))
        command.add_argument("version")
        command.add_argument("--candidate", help="internal candidate SHA-256; defaults to the latest successful build")
        command.add_argument("--minimum-version-code", type=parse_minimum_version_code,
                             help="minimum Android versionCode, including local-only installs; never rewrites an existing seal")
        command.add_argument("--soak-hours", type=trial_soak.parse_soak_hours,
                             help="required trial soak before beta promotion (default 24, or REDUCTION_TRIAL_SOAK_HOURS)")
        command.add_argument("--migrate-downloads", type=Path,
                             help="explicit old configuration, fragment and trusted historical sealed directories")
        command.add_argument("--android-only", action="store_true", help="update the existing Android-only stable feed")
    args = parser.parse_args()
    os.umask(0o077)
    STATE.mkdir(mode=0o700, parents=True, exist_ok=True)
    require(STATE.stat().st_uid == os.getuid() and not STATE.stat().st_mode & 0o077, "Release state must be user-private")
    if args.command in (None, "status"):
        records = {ch: read(STATE / ch / "latest.json") for ch in ("internal", "beta", "stable", "trial")}
        from internal_build import pending_internal
        pending = pending_internal(STATE)
        if pending:
            records["internalPending"] = pending
        from prepare_run import latest
        preparations = {ch: record for ch in ("beta","stable","trial") if (record := latest(STATE,ch))}
        if preparations:
            records["prepareRuns"] = preparations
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
        options = {"minimum_version_code":args.minimum_version_code}
        if args.command == "prepare" and os.environ.get("REDUCTION_PREPARE_RUN_ID"):
            from prepare_run import phase_writer
            options["progress"] = phase_writer(STATE,args.channel,args.version,args.candidate)
        folder = prepare_candidate(net, args.version, args.candidate, args.android_only, args.migrate_downloads,
                                   **options)
        if args.command == "prepare":
            print(folder)
        else:
            print(json.dumps(publish_sealed(net, folder, soak_hours=args.soak_hours), ensure_ascii=False))


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError, subprocess.CalledProcessError) as error:
        sys.exit(f"Release failed: {error}")
