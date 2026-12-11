"""Release verified Android and Windows packages from the same private development snapshot."""
import argparse
from contextlib import contextmanager, nullcontext
from datetime import datetime, timedelta, timezone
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
from xml.etree import ElementTree
from release_state import atomic_json, sync_directory

import build_once
import publish_files
from android_publish import DEEPSEEK_CONCURRENCY_RECEIPT, locked, read, save
from android_transport import (ANDROID_UPDATE_KEYS, PublicReadbackContext, Transport, assets, check_windows_package,
                               parse_android_update_manifest, parse_manifest, require, sealed_windows_assets,
                               sha, windows_release_name)
from release_protocol import (publication_manifest, validated_publication, sealed_route_update,
                              store_route_tools, verify_route_tools)
from requirements import load_requirements

ROOT = Path(__file__).resolve().parents[2]
STATE = Path.home() / ".local/state/reduction/channels"
DIGEST = re.compile(r"[a-f0-9]{64}")
VERSION = re.compile(r"(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}")
MAX_VERSION_CODE = 2**31 - 1


def reject_removed_channel(channel, version=None):
    """Historical seals may name the retired trial channel; refuse them explicitly."""
    if channel == "trial":
        detail = f" ({version})" if version else ""
        raise ValueError("The trial release channel has been removed; trial seals are not supported" + detail)


def files_publisher_selected():
    """The cutover setting for publishing by placing files in the channel directory."""
    return os.environ.get("REDUCTION_UPDATE_PUBLISH") == "files"


def publishes_with_files(seal):
    """New file-placement seals only; historical route seals keep their original reader."""
    return (files_publisher_selected() and "publication" in seal
            and "routeUpdate" not in seal and seal.get("metadataRoute") is None)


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


def stage_timing():
    """Open the caller-provided timing journal; manual stage runs stay untimed."""
    evidence = os.environ.get("REDUCTION_TIMING_EVIDENCE", "").strip()
    if not evidence:
        return None
    from release_timing import Timing
    return Timing(Path(evidence))


def seal_stage_timing(timing, stage, status):
    if timing is None:
        return
    try:
        timing.seal(required=[stage], status=status, identity={"stage": stage})
    except Exception as error:  # Timing evidence must never turn a completed stage into a failure.
        print(f"timing: could not seal {stage} receipt: {error}", file=sys.stderr)
    finally:
        timing.close()


def _private_directory(path):
    path = Path(path)
    missing = []
    current = path
    while not current.exists():
        missing.append(current)
        current = current.parent
    for directory in reversed(missing):
        directory.mkdir(mode=0o700)
        os.chmod(directory, 0o700)
    os.chmod(path, 0o700)
    return path


def _copy_private_file(source, destination):
    if source.is_symlink() or not source.is_file():
        return
    _private_directory(destination.parent)
    shutil.copyfile(source, destination)
    os.chmod(destination, 0o600)


def _copy_private_tree(source, destination):
    if source.is_symlink() or not source.is_dir():
        return
    _private_directory(destination)
    for child in source.iterdir():
        if child.is_symlink():
            continue
        if child.is_dir():
            _copy_private_tree(child, destination / child.name)
        elif child.is_file():
            _copy_private_file(child, destination / child.name)


def _test_results(staged):
    if not staged.is_dir():
        return []
    results = []
    for path in staged.rglob("*.xml"):
        if path.is_symlink() or not path.is_file():
            continue
        parts = path.relative_to(staged).parts
        for index in range(len(parts) - 1):
            if parts[index:index + 2] == ("build", "test-results"):
                results.append((path, parts[:index]))
                break
    return results


def _failing_tests(staged):
    failures = []
    for path, module in _test_results(staged):
        try:
            root = ElementTree.parse(path).getroot()
        except (ElementTree.ParseError, OSError):
            continue
        for case in root.iter("testcase"):
            for kind in ("failure", "error"):
                for problem in case.findall(kind):
                    message = problem.get("message") or problem.text or ""
                    failures.append({"module": "/".join(module),
                                     "classname": case.get("classname", ""),
                                     "name": case.get("name", ""),
                                     "message": message[:500]})
    return failures


def _preserve_prepare_failure(temp, folder, version, candidate, stage, error):
    temp = Path(temp)
    stamp = datetime.now(timezone.utc)
    destination = folder.parent / "failures" / version / stamp.strftime("%Y%m%dT%H%M%S")
    while destination.exists():
        stamp += timedelta(seconds=1)
        destination = folder.parent / "failures" / version / stamp.strftime("%Y%m%dT%H%M%S")
    _private_directory(destination)
    staged = temp / "source"
    atomic_json(destination / "failure.json", {
        "error": f"Subprocess exited {error.returncode}" if isinstance(error, subprocess.CalledProcessError) else str(error)[:500],
        "stage": stage,
        "version": version,
        "candidate": candidate,
        "at": timestamp(),
        "failingTests": _failing_tests(staged),
    })
    output = temp / "output"
    if output.is_dir() and not output.is_symlink():
        _copy_private_tree(output, destination / "output")
    for path, module in _test_results(staged):
        target = destination / "test-results"
        for part in module:
            target = target / part
        _copy_private_file(path, target / path.name)
    for path in temp.rglob("*.log"):
        if path.is_symlink() or not path.is_file():
            continue
        _copy_private_file(path, destination / "logs" / path.relative_to(temp))
    return destination


@contextmanager
def _preserve_on_error(handler):
    try:
        yield
    except BaseException as error:
        handler(error)
        raise


def _last_failure(channel):
    paths = [path for path in (STATE / channel / "failures").glob("*/*/failure.json")
             if path.is_file() and not path.is_symlink()]
    if not paths:
        return None
    path = max(paths, key=lambda item: (item.parent.name, item.stat().st_mtime_ns))
    record = read(path) or {}
    return {"version": record.get("version", path.parents[1].name),
            "candidate": record.get("candidate"),
            "at": record.get("at"),
            "error": record.get("error"),
            "failingTests": record.get("failingTests", []),
            "evidence": str(path.parent)}


def _seal_records(channel):
    records = []
    for path in (STATE / channel).glob("*/seal.json"):
        version = path.parent.name
        if not VERSION.fullmatch(version) or not path.is_file() or path.is_symlink():
            continue
        seal = read(path)
        if isinstance(seal, dict):
            records.append((path.stat().st_mtime_ns, version, seal))
    return sorted(records, key=lambda item: item[0])


def _next_command(channel, failure=None):
    latest_path = STATE / channel / "latest.json"
    latest = read(latest_path)
    latest_time = latest_path.stat().st_mtime_ns if latest_path.is_file() else 0
    failure_path = None
    failure_time = 0
    if failure:
        paths = list((STATE / channel / "failures").glob(f"{failure['version']}/*/failure.json"))
        if paths:
            failure_path = max(paths, key=lambda item: item.stat().st_mtime_ns)
            failure_time = failure_path.stat().st_mtime_ns
    seals = _seal_records(channel)
    newest = seals[-1] if seals else None
    if failure_time and failure_time >= max(latest_time, newest[0] if newest else 0):
        for _, version, seal in reversed(seals):
            if version == failure["version"] and seal.get("candidate") == failure.get("candidate"):
                return f"release.sh promote {channel} {version} --candidate {failure['candidate']}"
        if failure.get("candidate") and failure.get("version"):
            return f"release.sh prepare {channel} {failure['version']} --candidate {failure['candidate']}"
    if latest and latest.get("version"):
        if newest and latest.get("version") == newest[1] and latest.get("candidate") == newest[2].get("candidate"):
            return f"release.sh install {channel} {latest['version']}"
        if not newest or latest_time >= newest[0]:
            return f"release.sh install {channel} {latest['version']}"
    if newest:
        _, version, seal = newest
        if seal.get("candidate"):
            return f"release.sh promote {channel} {version} --candidate {seal['candidate']}"
        return f"release.sh promote {channel} {version}"
    source = failure
    if not source:
        try:
            from prepare_run import latest as prepare_latest
            source = prepare_latest(STATE, channel)
        except (OSError, ValueError, KeyError):
            source = None
    candidate = (source or {}).get("candidate")
    version = (source or {}).get("version") or (source or {}).get("versionName")
    if not (candidate and version):
        internal = read(STATE / "internal/latest.json")
        if internal:
            candidate = candidate or internal.get("candidate")
            version = version or internal.get("versionName")
    if candidate and version:
        return f"release.sh prepare {channel} {version} --candidate {candidate}"
    return None


def fingerprint(data):
    return hashlib.sha256(data).hexdigest()


def record_operator(review, folder):
    """Name the Windows account that ran the release command.

    Running `ship` or `promote` is the decision to publish; nothing asks again. The record
    keeps who ran it, for the audit trail and for the route program on the update host.
    """
    request = folder / "review.json"
    save(request, review)
    powershell = os.environ.get("REDUCTION_POWERSHELL") or load_requirements(ROOT)["REDUCTION_POWERSHELL"]
    require(powershell, "Set REDUCTION_POWERSHELL to record who runs the release")
    result = subprocess.run([powershell, "-NoProfile", "-NonInteractive", "-Command",
                             "[Security.Principal.WindowsIdentity]::GetCurrent().User.Value"],
                            capture_output=True, stdin=subprocess.DEVNULL)
    sid = result.stdout.decode("ascii", "replace").strip()
    require(result.returncode == 0 and re.fullmatch(r"S-1-[0-9-]+", sid),
            "Cannot read the Windows account running the release")
    return sid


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


def iter_reservations(state):
    """Yield valid sealed version codes for every channel in this state directory."""
    for path in Path(state).glob("*/*/seal.json"):
        owner, version = path.parent.parent.name, path.parent.name
        if not VERSION.fullmatch(version):
            continue  # Archived seals no longer reserve a release folder.
        require(not path.parent.is_symlink() and path.is_file() and not path.is_symlink(),
                f"Invalid release reservation: {version}")
        seal = read(path)
        reject_removed_channel(seal.get("channel") if isinstance(seal, dict) else None, version)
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


def stored_internal_candidate(state, candidate_id):
    """Find a sealed candidate first, then a quick one, so callers can refuse it explicitly."""
    sealed = Path(state) / "internal" / candidate_id
    record = read(sealed / "candidate.json") if sealed.is_dir() else None
    if record is not None:
        return sealed, record
    quick = Path(state) / "internal" / "quick" / candidate_id
    record = read(quick / "candidate.json") if quick.is_dir() else None
    return (quick, record) if record is not None else (sealed, None)


def require_not_quick_candidate(candidate_id):
    """A quick candidate skipped the release gate; only ship can produce a promotable one."""
    if not isinstance(candidate_id, str):
        return
    record = read(Path(STATE) / "internal" / "quick" / candidate_id / "candidate.json")
    require(not (isinstance(record, dict) and record.get("quick")),
            "Refusing to promote a quick candidate built without the release gate; "
            "run release.sh ship CHANNEL VERSION to build a sealed candidate")


def prepare_candidate(net, version, candidate_id, android_only=False, migration_request=None, minimum_version_code=None, progress=lambda phase, staging=None: None, timing=None):
    if minimum_version_code is not None:
        check_minimum_version_code(minimum_version_code)
    require(VERSION.fullmatch(version), "Expected version X.Y.Z")
    require(not android_only or net.channel == "stable", "Android-only publication requires the stable phone channel")
    folder = STATE / net.channel / version
    stage = ["candidate"]
    def mark(phase, staging=None):
        stage[0] = phase
        progress(phase, staging)
    def phase(name):
        return timing.phase(name, parent="prepare") if timing is not None else nullcontext()
    mark("candidate")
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
            mark("verify-seal")
            raw = (folder / "manifest.json").read_bytes()
            require(fingerprint(raw) == existing["manifest"], "Sealed manifest changed")
            validated_publication(net, folder, raw, parse_manifest(raw), existing)
            verify_route_tools(folder, existing)
            if "superAgentDeepSeekConcurrencySha256" in existing:
                proof = folder / DEEPSEEK_CONCURRENCY_RECEIPT
                require(proof.is_file() and not proof.is_symlink()
                        and sha(proof) == existing["superAgentDeepSeekConcurrencySha256"],
                        "Sealed SuperAgent DeepSeek concurrency receipt is missing or changed")
        failures = folder.parent / "failures" / version
        if failures.is_dir() and not failures.is_symlink():
            shutil.rmtree(failures)
        return folder
    latest = read(STATE / "internal/latest.json")
    if candidate_id is None:
        require(latest, "No successful internal build is available")
        candidate_id = latest["candidate"]
    require(DIGEST.fullmatch(candidate_id), "Expected the internal candidate digest")
    internal, candidate = stored_internal_candidate(STATE, candidate_id)
    require(candidate and candidate.get("candidate") == candidate_id, "Unknown internal candidate")
    require(not candidate.get("quick"),
            "This is a quick candidate built without the release gate; "
            "run release.sh ship CHANNEL VERSION to seal it before preparing")
    if net.channel == "beta":
        # CH04: Stable is the fallback, so it must already read everything this release writes.
        import formats
        refused = formats.refused_for_beta(STATE, internal / "source.tar")
        require(not refused, "Stable cannot read what this release writes; ship the reader to Stable first: "
                + "; ".join(refused))
    mark("baseline")
    with phase("prepare.baseline"):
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
    with tempfile.TemporaryDirectory(dir=folder.parent, prefix=".prepare-") as name, \
            _preserve_on_error(lambda error: _preserve_prepare_failure(
                name, folder, version, candidate_id, stage[0], error)):
        temp = Path(name)
        src = temp / "source"
        src.mkdir()
        mark("unpack", temp)
        with phase("prepare.unpack"):
            unpack_source(internal / "source.tar", src, candidate["sourceTarSha256"])
        required = ["dev/release/android_publish.py"] + ([] if android_only else ["dev/release/run-windows-candidate.ps1"])
        require(all((src / name).is_file() and not (src / name).is_symlink() for name in required),
                "New publications require the current frozen release layout; historical tools are read-only")
        from internal_build import materialize_inputs
        with phase("prepare.materialize"):
            materialize_inputs(src, ROOT)
        reuse_distribution = None if android_only else build_once.reusable(internal, candidate, candidate_id)
        if reuse_distribution is not None:
            mark("distribution")
            with phase("prepare.distribution"):
                build_once.restore(internal, reuse_distribution,
                                   source_layout(src).distribution(src))
        route = None if files_publisher_selected() else sealed_route_update(net, src)
        output = temp / "output"
        command = ["python3", "-B", str(src / "dev/release/android_publish.py"), "prepare",
                   "--channel", net.channel, "--version", version, "--code", str(code), "--output", str(output),
                   "--gate-receipt", str(internal / "candidate.json")]
        if reuse_distribution is not None:
            command.append("--reuse-desktop-distribution")
        if old:
            base = temp / "baseline"
            base.mkdir()
            save(base / "manifest.json", raw)
            prepare_baseline_apk(net, old, base_hash, base / old["apk"])
            command.extend(["--baseline", str(base)])
        mark("android")
        with phase("prepare.android"):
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
        if source_layout(src).standard:
            concurrency = output / DEEPSEEK_CONCURRENCY_RECEIPT
            concurrency_digest = receipt.get("superAgentDeepSeekConcurrencySha256")
            live_acceptance = receipt.get("liveAcceptance", "not-run")
            require(live_acceptance in ("passed", "not-run"),
                    "Invalid live acceptance state in the Android receipt")
            if concurrency_digest is not None:
                require(concurrency.is_file() and sha(concurrency) == concurrency_digest,
                        "SuperAgent DeepSeek concurrency receipt is missing or changed")
                seal["superAgentDeepSeekConcurrencySha256"] = concurrency_digest
            require(live_acceptance != "passed" or concurrency_digest is not None,
                    "The Android receipt claims live acceptance without its concurrency receipt")
            seal["liveAcceptance"] = live_acceptance
        add_descriptor(output, seal)
        if android_only:
            seal["platforms"] = ["android"]
        else:
            mark("windows")
            from windows_candidate import build_windows
            distribution = source_layout(src).distribution(src)
            with phase("prepare.windows"):
                package = build_windows(src, distribution, output, version, net.channel,
                                        source_version=candidate["sourceVersion"],
                                        keep=folder.parent / ".windows-packages")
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
        mark("seal")
        with phase("prepare.seal"):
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
    failures = folder.parent / "failures" / version
    if failures.is_dir() and not failures.is_symlink():
        shutil.rmtree(failures)
    return folder


def publish_sealed(net, folder, confirm=record_operator):
    seal = read(folder / "seal.json")
    require_not_quick_candidate(seal.get("candidate"))
    reject_removed_channel(seal.get("channel"), seal.get("version"))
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
    require(net.channel in ("beta", "stable") and seal["channel"] == net.channel
            and seal["url"] == net.manifest_url
            and seal["host"] == net.host and seal["directory"] == net.directory, "Publication destination changed")
    require(fingerprint(raw) == seal["manifest"] and DIGEST.fullmatch(seal["source"])
            and seal["version"] == m["versionName"] and seal["code"] == m["versionCode"]
            and seal["android"] == m["sha256"],
            "The sealed release has changed")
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
    if publishes_with_files(seal):
        verified = publish_files.publish(publish_files.target_for(net), folder,
                                         publish_files.SshTransport(net))
        if seal.get("platforms") == ["android"]:
            verified["platforms"] = ["android"]
        save(folder / "verified.json", verified)
        save(folder.parent / "latest.json", verified)
        return verified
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
    # The record names who ran this command. A resumed cutover keeps its transaction and
    # records the operator again; an already-completed cutover is read-only.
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
    internal_parser = sub.add_parser(
        "internal", help="build and publish changed development inputs to this user's private directory")
    internal_parser.add_argument(
        "--no-gate-reuse", action="store_true",
        help="run :verifyRelease even when a matching passed gate receipt exists")
    quick = sub.add_parser("quick", help="build a local candidate from only the lanes the change touches")
    quick.add_argument("--desktop-only", action="store_true",
                       help="never build or require the Android lane")
    sub.add_parser("status")
    rollback = sub.add_parser("rollback", help="restore the previous channel manifest backed up by the file publisher")
    rollback.add_argument("channel", choices=("beta", "stable"))
    for action in ("prepare", "promote"):
        command = sub.add_parser(action)
        command.add_argument("channel", choices=("beta", "stable"))
        command.add_argument("version")
        command.add_argument("--candidate", help="internal candidate SHA-256; defaults to the latest successful build")
        command.add_argument("--minimum-version-code", type=parse_minimum_version_code,
                             help="minimum Android versionCode, including local-only installs; never rewrites an existing seal")
        command.add_argument("--migrate-downloads", type=Path,
                             help="explicit old configuration, fragment and trusted historical sealed directories")
        command.add_argument("--android-only", action="store_true", help="update the existing Android-only stable feed")
    args = parser.parse_args()
    os.umask(0o077)
    STATE.mkdir(mode=0o700, parents=True, exist_ok=True)
    require(STATE.stat().st_uid == os.getuid() and not STATE.stat().st_mode & 0o077, "Release state must be user-private")
    if args.command in (None, "status"):
        records = {ch: read(STATE / ch / "latest.json") for ch in ("internal", "beta", "stable")}
        from internal_build import pending_internal
        pending = pending_internal(STATE)
        if pending:
            records["internalPending"] = pending
        from prepare_run import latest
        preparations = {ch: record for ch in ("beta","stable") if (record := latest(STATE,ch))}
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
        primary = None
        for channel in ("beta", "stable"):
            channel_failure = _last_failure(channel)
            command = _next_command(channel, channel_failure)
            items = []
            for pattern in ("latest.json", "failures/*/*/failure.json", "*/seal.json"):
                items.extend(path for path in (STATE / channel).glob(pattern)
                             if path.is_file() and not path.is_symlink())
            activity = max((path.stat().st_mtime_ns for path in items), default=0)
            record = records.get(channel)
            if isinstance(record, dict):
                record["lastFailure"] = channel_failure
                record["next"] = command
            elif channel_failure is not None or command is not None:
                records[channel] = {"lastFailure": channel_failure, "next": command}
            if command and (primary is None or activity > primary[0]):
                primary = (activity, channel_failure, command)
        records["lastFailure"] = primary[1] if primary else None
        records["next"] = primary[2] if primary else None
        print(json.dumps(records, indent=2, ensure_ascii=False))
        return
    if args.command == "rollback":
        with locked(STATE / (args.channel + ".lock")):
            net = Transport(args.channel)
            result = publish_files.rollback(publish_files.target_for(net), publish_files.SshTransport(net))
        print(json.dumps(result, ensure_ascii=False))
        return
    if args.command == "quick":
        from quick_build import build_quick
        timing = stage_timing()
        status = "failed"
        try:
            with locked(STATE / "internal.lock"):
                if timing is None:
                    result = build_quick(ROOT, STATE, desktop_only=args.desktop_only)
                else:
                    with timing.phase("quick", parent=None):
                        result = build_quick(ROOT, STATE, desktop_only=args.desktop_only, timing=timing)
            status = "passed"
            print(json.dumps(result, ensure_ascii=False))
        finally:
            seal_stage_timing(timing, "quick", status)
        return
    if args.command == "internal":
        from internal_build import build_internal
        timing = stage_timing()
        status = "failed"
        try:
            with locked(STATE / "internal.lock"):
                if timing is None:
                    result = build_internal(ROOT, STATE, reuse_gate=not args.no_gate_reuse)
                else:
                    with timing.phase("internal", parent=None):
                        result = build_internal(ROOT, STATE, timing, reuse_gate=not args.no_gate_reuse)
            status = "passed"
            print(json.dumps(result, ensure_ascii=False))
        finally:
            seal_stage_timing(timing, "internal", status)
        return
    # Separate channels can prepare independently. The same channel serializes staging, consent and publication.
    timing = stage_timing() if args.command == "prepare" else None
    status = "failed"
    try:
        with locked(STATE / (args.channel + ".lock")):
            net = Transport(args.channel)
            options = {"minimum_version_code":args.minimum_version_code}
            if args.command == "prepare" and os.environ.get("REDUCTION_PREPARE_RUN_ID"):
                from prepare_run import phase_writer
                options["progress"] = phase_writer(STATE,args.channel,args.version,args.candidate)
            if timing is not None:
                options["timing"] = timing
                with timing.phase("prepare", parent=None):
                    folder = prepare_candidate(net, args.version, args.candidate, args.android_only,
                                               args.migrate_downloads, **options)
            else:
                folder = prepare_candidate(net, args.version, args.candidate, args.android_only,
                                           args.migrate_downloads, **options)
            if args.command == "prepare":
                print(folder)
            else:
                print(json.dumps(publish_sealed(net, folder), ensure_ascii=False))
        status = "passed"
    finally:
        seal_stage_timing(timing, "prepare", status)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError, subprocess.CalledProcessError) as error:
        sys.exit(f"Release failed: {error}")
