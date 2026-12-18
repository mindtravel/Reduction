"""Release verified Android and Windows packages from the same private development snapshot."""
import argparse
from contextlib import contextmanager, nullcontext
from datetime import datetime, timedelta, timezone
import fcntl
import json
import os
from pathlib import Path
from source_archive import unpack_source
from source_layout import source_layout
import re
import shutil
import subprocess
import sys
import tempfile
import time
from xml.etree import ElementTree
from release_state import atomic_json, sync_directory

import release_failure

import build_once
from android_publish import LIVE_CASES_RECEIPT, LIVE_CASES_REPORT, locked, read, save
from android_transport import (ANDROID_UPDATE_KEYS, assets, parse_android_update_manifest,
                               parse_manifest, require, sha, windows_release_name)
from release_protocol import sha256_bytes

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
    seals = _seal_records(channel)
    if failure and failure.get("candidate") and failure.get("version"):
        for _, version, seal in reversed(seals):
            if version == failure["version"] and seal.get("candidate") == failure["candidate"]:
                return f"release.sh install {channel} {version}"
        return f"release.sh prepare {channel} {failure['version']} --candidate {failure['candidate']}"
    if seals:
        return f"release.sh install {channel} {seals[-1][1]}"
    latest = read(STATE / "internal/latest.json")
    if latest and latest.get("candidate") and latest.get("versionName"):
        return f"release.sh prepare {channel} {latest['versionName']} --candidate {latest['candidate']}"
    return None


def fingerprint(data):
    return sha256_bytes(data)


def local_baseline(channel, version):
    """The latest sealed manifest for this channel, kept beside its verified APK."""
    for _, sealed_version, seal in reversed(_seal_records(channel)):
        if sealed_version == version or "manifest" not in seal:
            continue
        folder = STATE / channel / sealed_version
        manifest_path = folder / "manifest.json"
        if not manifest_path.is_file() or manifest_path.is_symlink():
            continue
        raw = manifest_path.read_bytes()
        if fingerprint(raw) != seal["manifest"]:
            continue
        return raw, parse_manifest(raw), folder, seal
    return None, None, None, None


def copy_baseline_apk(old, folder, destination):
    source = folder / old["apk"]
    require(source.is_file() and not source.is_symlink(), "Sealed baseline APK is missing")
    shutil.copyfile(source, destination)
    require(sha(destination) == old["sha256"], "Baseline APK SHA-256 mismatch")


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


def next_version_code(channel, minimum):
    """Allocate above this channel's seals while avoiding codes sealed in any channel."""
    require(type(minimum) is int and minimum > 0, "Invalid minimum Android version code")
    code = minimum
    used = set()
    for _, seal in iter_reservations(STATE):
        used.add(seal["code"])
        if seal["channel"] == channel:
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


def check_quick_install(channel, candidate_id):
    """Refuse a quick install that the channel's fallback could not read (CH04)."""
    from quick_build import quick_root, verify_quick_stored
    folder = quick_root(STATE) / candidate_id
    entry = verify_quick_stored(folder, read(folder / "candidate.json"))
    require(entry.get("channel", "internal") == channel, "This quick candidate was built for another install channel")
    if channel == "beta":
        import formats
        refused = formats.refused_for_beta(STATE, folder / "source.tar")
        require(not refused, "Stable cannot read what this release writes; ship the reader to Stable first: "
                + "; ".join(refused))
    return entry


def _write_result(result_path, record):
    if result_path is None:
        return
    path = Path(result_path)
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    atomic_json(path, record)
    os.chmod(path, 0o600)


@contextmanager
def _quick_record_lock(folder):
    from quick_build import quick_root
    checks = quick_root(STATE) / ".checks" / folder.name
    checks.mkdir(mode=0o700, parents=True, exist_ok=True)
    lock_path = checks / "update.lock"
    with lock_path.open("a+b") as handle:
        fcntl.flock(handle, fcntl.LOCK_EX)
        try:
            yield checks
        finally:
            fcntl.flock(handle, fcntl.LOCK_UN)


def update_quick_record(folder, *, changes=None, checks=None):
    """Merge post-install outcomes into a quick candidate receipt under one lock."""
    import internal_build as ib
    from quick_build import quick_root
    folder = Path(folder)
    with _quick_record_lock(folder):
        path = folder / "candidate.json"
        record = read(path)
        require(isinstance(record, dict), "Invalid quick candidate receipt")
        if changes:
            record.update(changes)
        if checks:
            current = record.get("checks") if isinstance(record.get("checks"), dict) else {}
            current.update(checks)
            record["checks"] = current
        ib.atomic_json(path, record)
        os.chmod(path, 0o400)
        latest_path = quick_root(STATE) / "latest.json"
        latest = read(latest_path)
        if isinstance(latest, dict) and latest.get("candidate") == folder.name:
            ib.atomic_json(latest_path, record)
    return record


def run_quick_check_group(candidate_id, group, log_path=None, result_path=None):
    """Run one post-install check group on a quick candidate's frozen source and artifacts."""
    require(group in ("frontend", "windows"), "Unknown quick check group: " + str(group))
    import internal_build as ib
    from quick_build import extract_package_library, quick_root, restore_web_assets, verify_quick_stored
    folder = quick_root(STATE) / candidate_id
    entry = verify_quick_stored(folder, read(folder / "candidate.json"))
    checks_dir = quick_root(STATE) / ".checks" / candidate_id
    checks_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
    work = checks_dir / group
    if work.exists() or work.is_symlink():
        require(work.is_dir() and not work.is_symlink(), "Invalid quick check directory")
        shutil.rmtree(work)
    work.mkdir(mode=0o700)
    log = Path(log_path) if log_path is not None else checks_dir / (group + ".log")
    snapshot = work / "source"
    snapshot.mkdir()
    package = folder / entry["windows"]["name"]
    require(sha(package) == entry["windows"]["sha256"], "Stored quick Windows package is damaged")
    try:
        unpack_source(folder / "source.tar", snapshot, entry["sourceTarSha256"])
        if group == "frontend":
            ib.materialize_inputs(snapshot, ROOT)
            distribution = extract_package_library(package, work / "dist")
            restore_web_assets(folder, entry, snapshot)
            attempts = quick_root(STATE) / "frontend-evidence" / candidate_id
            attempts.mkdir(parents=True, mode=0o700, exist_ok=True)
            attempt = Path(tempfile.mkdtemp(prefix=time.strftime("%Y%m%dT%H%M%SZ-", time.gmtime()),
                                            dir=attempts))
            evidence = attempt / "journey"
            evidence.mkdir(mode=0o700)
            env = ib.build_environment(work, STATE / "internal")
            try:
                frontend_sha, quick_sha = ib.verify_frontend(snapshot, distribution, evidence, env)
            except Exception as error:
                npm_log = evidence.parent / "npm.log"
                chosen = npm_log if npm_log.is_file() and npm_log.stat().st_size else log
                described = release_failure.describe(chosen, task="frontend", error=str(error))
                failure = {"task": described["task"] or "frontend", "message": described["message"]}
                update_quick_record(folder, checks={"frontend": {
                    "task": "frontend", "outcome": "failed", "log": str(chosen),
                    "error": str(error)[:500]}})
                result = {"candidate": candidate_id, "group": "frontend", "task": failure["task"],
                          "outcome": "failed", "log": str(chosen), "failures": [failure],
                          "error": str(error)[:500]}
            else:
                quick = quick_root(STATE)
                npm_log = evidence.parent / "npm.log"
                chosen = npm_log if npm_log.is_file() and npm_log.stat().st_size else log
                update_quick_record(folder, changes={
                    "frontendEvidence": evidence.relative_to(quick).as_posix(),
                    "frontendReportSha256": frontend_sha,
                    "uiRegressionEvidence": evidence.with_name("ui-regression").relative_to(quick).as_posix(),
                    "uiRegressionReportSha256": quick_sha,
                }, checks={"frontend": {"task": "frontend", "outcome": "passed", "log": str(chosen)}})
                result = {"candidate": candidate_id, "group": "frontend", "task": "frontend",
                          "outcome": "passed", "log": str(chosen), "failures": []}
        else:
            from windows_candidate import check_built_package
            failures, details = check_built_package(package, snapshot, state=STATE.parent,
                                                    evidence=work / "evidence")
            if failures:
                records = []
                for check_id, detail in zip(failures, details):
                    message = detail[len(check_id) + 2:] if detail.startswith(check_id + ": ") else detail
                    records.append({"task": check_id, "message": message})
                for row in records:
                    print(f"{row['task']}: {row['message']}", flush=True)
                error_text = "; ".join(details)
                update_quick_record(folder, checks={"windows": {
                    "task": "windows-checks", "outcome": "failed", "log": str(log),
                    "error": error_text[:500]}})
                result = {"candidate": candidate_id, "group": "windows", "task": "windows-checks",
                          "outcome": "failed", "log": str(log), "failures": records}
            else:
                update_quick_record(folder, checks={"windows": {
                    "task": "windows-checks", "outcome": "passed", "log": str(log)}})
                result = {"candidate": candidate_id, "group": "windows", "task": "windows-checks",
                          "outcome": "passed", "log": str(log), "failures": []}
    finally:
        if work.exists() and not work.is_symlink():
            shutil.rmtree(work, ignore_errors=True)
    _write_result(result_path, result)
    return result


def prune_quick_gates(keep, failed_kept=2):
    """Drop gate work folders of other candidates: passed ones keep only their log, and only the newest
    failed snapshots stay for diagnosis. A gate folder whose candidate is gone is removed whole."""
    from quick_build import quick_root
    gates = quick_root(STATE) / ".gate"
    if not gates.is_dir():
        return
    failed = []
    for work in gates.iterdir():
        if work.name == keep or work.is_symlink() or not work.is_dir():
            continue
        if not (quick_root(STATE) / work.name).is_dir():
            shutil.rmtree(work, ignore_errors=True)
        elif (work / "source").is_dir():
            failed.append(work)
    for work in sorted(failed, key=lambda w: w.stat().st_mtime, reverse=True)[failed_kept:]:
        shutil.rmtree(work / "source", ignore_errors=True)


def run_quick_gate(candidate_id, result_path=None):
    """Run :verifyRelease on a quick candidate's frozen source and record the conclusion."""
    from quick_build import quick_root, verify_quick_stored
    import internal_build as ib
    from source_archive import unpack_source
    folder = quick_root(STATE) / candidate_id
    entry = verify_quick_stored(folder, read(folder / "candidate.json"))
    work = quick_root(STATE) / ".gate" / candidate_id
    if work.exists() or work.is_symlink():
        require(work.is_dir() and not work.is_symlink(), "Invalid quick gate directory")
        shutil.rmtree(work)
    work.mkdir(mode=0o700, parents=True)
    log = work / "gate.log"
    snapshot = work / "source"
    snapshot.mkdir()
    unpack_source(folder / "source.tar", snapshot, entry["sourceTarSha256"])
    ib.materialize_inputs(snapshot, ROOT)
    env = ib.build_environment(work, STATE / "internal")
    outcome, status = "passed", 0
    failures = []
    try:
        with log.open("w", encoding="utf-8") as stream:
            ib.gradle(snapshot, entry["versionName"], entry["versionCode"], env, stream, verify_gate=True)
    except subprocess.CalledProcessError as error:
        outcome, status = "failed", error.returncode or 1
        summary = ib.gate_summary(snapshot)
        if isinstance(summary, dict):
            for row in summary.get("failed", []) or []:
                if isinstance(row, dict) and row.get("task"):
                    failures.append({"task": str(row["task"]), "message": str(row.get("message", ""))})
        if not failures:
            described = release_failure.describe(log, summary=summary, task=ib.GATE_TASK,
                                                  error=str(error))
            failures.append({"task": described["task"] or ib.GATE_TASK,
                             "message": described["message"]})
    if outcome == "passed":
        # The frozen source and its build outputs are ~1.4 GB per candidate; only the log is kept.
        shutil.rmtree(snapshot, ignore_errors=True)
    prune_quick_gates(keep=candidate_id)
    gate = {"task": ib.GATE_TASK, "outcome": outcome, "log": str(log)}
    update_quick_record(folder, changes={"gate": gate},
                        checks={"verifyRelease": {"task": ib.GATE_TASK, "outcome": outcome, "log": str(log)}})
    result = {"candidate": candidate_id, "group": "verifyRelease", "task": ib.GATE_TASK,
              "outcome": outcome, "log": str(log), "failures": failures if outcome == "failed" else []}
    _write_result(result_path, result)
    return status


def prepare_candidate(channel, version, candidate_id, android_only=False,
                      minimum_version_code=None, progress=lambda phase, staging=None: None, timing=None):
    if minimum_version_code is not None:
        check_minimum_version_code(minimum_version_code)
    require(VERSION.fullmatch(version), "Expected version X.Y.Z")
    require(not android_only or channel == "stable", "Android-only publication requires the stable phone channel")
    folder = STATE / channel / version
    stage = ["candidate"]
    def mark(phase, staging=None):
        stage[0] = phase
        progress(phase, staging)
    def phase(name):
        return timing.phase(name, parent="prepare") if timing is not None else nullcontext()
    mark("candidate")
    existing = read(folder / "seal.json")
    if existing:
        require((existing.get("platforms") == ["android"]) == android_only,
                "This version is sealed for a different set of platforms")
        require(candidate_id is None or existing["candidate"] == candidate_id,
                "This version already names a different sealed candidate")
        require(type(existing.get("code")) is int and 1 <= existing["code"] <= MAX_VERSION_CODE,
                "Invalid sealed version code")
        require_unused_version_code(STATE, channel, existing["code"])
        if minimum_version_code is not None:
            require(existing["code"] >= minimum_version_code,
                    "Existing sealed version code is below requested minimum; use a new version")
        mark("verify-seal")
        raw = (folder / "manifest.json").read_bytes()
        require(fingerprint(raw) == existing["manifest"], "Sealed manifest changed")
        parse_android_update_manifest(raw)
        if "liveCasesReceiptSha256" in existing:
            proof = folder / LIVE_CASES_RECEIPT
            require(proof.is_file() and not proof.is_symlink()
                    and sha(proof) == existing["liveCasesReceiptSha256"],
                    "Sealed live acceptance receipt is missing or changed")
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
    if channel == "beta":
        # CH04: Stable is the fallback, so it must already read everything this release writes.
        import formats
        refused = formats.refused_for_beta(STATE, internal / "source.tar")
        require(not refused, "Stable cannot read what this release writes; ship the reader to Stable first: "
                + "; ".join(refused))
    mark("baseline")
    with phase("prepare.baseline"):
        raw, old, baseline_folder, baseline_seal = local_baseline(channel, version)
    if android_only:
        require(old is not None and "windows" not in baseline_seal,
                "This channel already shares a Windows release; preserve its published version")
    if old is not None:
        require(tuple(map(int, version.split("."))) > tuple(map(int, old["versionName"].split("."))),
                "This channel requires a higher version")
    minimum = old["versionCode"] + 1 if old else candidate["versionCode"]
    if minimum_version_code is not None:
        minimum = max(minimum, minimum_version_code)
    code = next_version_code(channel, minimum)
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
        output = temp / "output"
        command = ["python3", "-B", str(src / "dev/release/android_publish.py"), "prepare",
                   "--channel", channel, "--version", version, "--code", str(code), "--output", str(output),
                   "--gate-receipt", str(internal / "candidate.json")]
        if reuse_distribution is not None:
            command.append("--reuse-desktop-distribution")
        if old:
            base = temp / "baseline"
            base.mkdir()
            save(base / "manifest.json", raw)
            copy_baseline_apk(old, baseline_folder, base / old["apk"])
            command.extend(["--baseline", str(base)])
        mark("android")
        with phase("prepare.android"):
            subprocess.run(command, cwd=src, check=True,
                           env={**os.environ, "REDUCTION_LIVE_CASES_RECEIPT": str(ROOT / LIVE_CASES_REPORT)})
        receipt = read(output / "android-receipt.json")
        require(receipt["baselineManifestSha256"] == base_hash and receipt["sourceVersion"] == candidate["sourceVersion"]
                and receipt["channel"] == channel,
                "Signed Android files do not match the approved development source")
        manifest_file = output / "manifest.json"
        original = manifest_file.read_bytes()
        require(fingerprint(original) == receipt["manifestSha256"], "Android manifest changed")
        m = parse_manifest(original)
        require(m["versionName"] == version and m["versionCode"] == code and m["sha256"] == receipt["apkSha256"],
                "Android release identity mismatch")
        m = {key: value for key, value in m.items() if key in ANDROID_UPDATE_KEYS}
        save(manifest_file, m)
        public_raw = manifest_file.read_bytes()
        parse_android_update_manifest(public_raw)
        seal = dict(candidate=candidate_id, manifest=fingerprint(public_raw), channel=channel,
                    version=version, code=code, baseline=base_hash,
                    source=candidate["sourceVersion"], android=m["sha256"])
        if source_layout(src).standard and receipt.get("channel") != "beta":
            live_acceptance = receipt.get("liveAcceptance")
            live_digest = receipt.get("liveCasesReceiptSha256")
            proof = output / LIVE_CASES_RECEIPT
            require(live_acceptance == "passed" and proof.is_file() and not proof.is_symlink()
                    and sha(proof) == live_digest,
                    "The Android receipt needs its passed live acceptance receipt")
            seal.update(liveAcceptance=live_acceptance, liveCasesReceiptSha256=live_digest)
        if android_only:
            seal["platforms"] = ["android"]
        else:
            mark("windows")
            from windows_candidate import build_windows
            distribution = source_layout(src).distribution(src)
            with phase("prepare.windows"):
                package = build_windows(src, distribution, output, version, channel,
                                        source_version=candidate["sourceVersion"],
                                        keep=folder.parent / ".windows-packages")
            require(package == output / f"Reduction-Windows-x64-v{version}.zip", "Unexpected Windows ZIP path")
            windows = dict(zip=package.name, size=package.stat().st_size, sha256=sha(package))
            metadata = output / windows_release_name(m)
            save(metadata, dict(schema=1, versionName=version, versionCode=code, channel=channel,
                                manifestSha256=seal["manifest"], sourceVersion=seal["source"], windows=windows))
            seal.update(windows=windows["sha256"], windowsMetadata=sha(metadata))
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
                require_unused_version_code(STATE, channel, code)
                output.rename(folder)
            sync_directory(temp)
            sync_directory(folder.parent)
    failures = folder.parent / "failures" / version
    if failures.is_dir() and not failures.is_symlink():
        shutil.rmtree(failures)
    return folder


def main(argv=None):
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
    quick.add_argument("--channel", choices=("internal", "beta"), default="internal",
                       help="install target packaged into the Windows candidate")
    quick.add_argument("--defer-checks", action="store_true",
                       help="build installable artifacts only; run acceptance checks after install")
    check = sub.add_parser("quick-check", help="refuse a quick candidate the channel's fallback cannot read")
    check.add_argument("channel", choices=("beta", "internal"))
    check.add_argument("candidate")
    group = sub.add_parser("quick-checks", help="run post-install checks on a quick candidate")
    group.add_argument("candidate")
    group.add_argument("group", choices=("frontend", "windows"))
    group.add_argument("--log", type=Path)
    group.add_argument("--result", type=Path)
    gate = sub.add_parser("quick-gate", help="run :verifyRelease on a quick candidate's frozen source")
    gate.add_argument("candidate")
    gate.add_argument("--result", type=Path)
    sub.add_parser("status")
    command = sub.add_parser("prepare")
    command.add_argument("channel", choices=("beta", "stable"))
    command.add_argument("version")
    command.add_argument("--candidate", help="internal candidate SHA-256; defaults to the latest successful build")
    command.add_argument("--minimum-version-code", type=parse_minimum_version_code,
                         help="minimum Android versionCode, including local-only installs; never rewrites an existing seal")
    command.add_argument("--android-only", action="store_true", help="update the existing Android-only stable feed")
    args = parser.parse_args(argv)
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
        attempt = read(STATE / "beta" / "try.json")
        if isinstance(attempt, dict):
            outcome = (attempt.get("gate") or {}).get("outcome", "not-run")
            labels = {"not-run": "未运行", "passed": "通过", "failed": "失败"}
            if (attempt.get("build") or {}).get("outcome") == "failed":
                summary = "试装构建失败，未安装"
            elif (attempt.get("install") or {}).get("outcome") == "failed":
                summary = "试装安装失败，未运行检查"
            else:
                summary = ("本机装的是未过门禁的候选，门禁结论："
                           + labels.get(outcome, str(outcome)))
                checks = attempt.get("checks")
                if isinstance(checks, dict):
                    parts = []
                    for key, label in (("frontend", "界面"), ("windows", "Windows 真机")):
                        entry = checks.get(key)
                        if isinstance(entry, dict):
                            parts.append(label + "：" + labels.get(entry.get("outcome", "not-run"),
                                                                 str(entry.get("outcome"))))
                    if parts:
                        summary += "；" + "，".join(parts)
            attempt["summary"] = summary
            records["betaTry"] = attempt
        print(json.dumps(records, indent=2, ensure_ascii=False))
        return
    if args.command == "quick-check":
        entry = check_quick_install(args.channel, args.candidate)
        print(json.dumps({"candidate": entry["candidate"], "channel": args.channel}))
        return
    if args.command == "quick-checks":
        result = run_quick_check_group(args.candidate, args.group, log_path=args.log,
                                       result_path=args.result)
        return 0 if result["outcome"] == "passed" else 1
    if args.command == "quick-gate":
        return run_quick_gate(args.candidate, result_path=args.result)
    if args.command == "quick":
        from quick_build import build_quick
        timing = stage_timing()
        status = "failed"
        try:
            with locked(STATE / "internal.lock"):
                if timing is None:
                    result = build_quick(ROOT, STATE, desktop_only=args.desktop_only, channel=args.channel,
                                         defer_checks=args.defer_checks)
                else:
                    with timing.phase("quick", parent=None):
                        result = build_quick(ROOT, STATE, desktop_only=args.desktop_only,
                                             timing=timing, channel=args.channel,
                                             defer_checks=args.defer_checks)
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
    # Separate channels can prepare independently. The same channel serializes staging and sealing.
    timing = stage_timing()
    status = "failed"
    try:
        with locked(STATE / (args.channel + ".lock")):
            options = {"minimum_version_code":args.minimum_version_code}
            if os.environ.get("REDUCTION_PREPARE_RUN_ID"):
                from prepare_run import phase_writer
                options["progress"] = phase_writer(STATE,args.channel,args.version,args.candidate)
            if timing is not None:
                options["timing"] = timing
                with timing.phase("prepare", parent=None):
                    folder = prepare_candidate(args.channel, args.version, args.candidate, args.android_only,
                                               **options)
            else:
                folder = prepare_candidate(args.channel, args.version, args.candidate, args.android_only,
                                           **options)
            print(folder)
        status = "passed"
    finally:
        seal_stage_timing(timing, "prepare", status)


if __name__ == "__main__":
    try:
        exit_status = main()
    except (OSError, ValueError, KeyError, subprocess.CalledProcessError) as error:
        sys.exit(f"Release failed: {error}")
    raise SystemExit(exit_status or 0)
