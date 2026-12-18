"""Build a quick local candidate by running only the lanes the change touches."""
import fcntl
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import shlex
import shutil
import tarfile
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor

from android_transport import require, sha
import internal_build as ib
import lanes
import source_archive

QUICK_LANES = lanes.LANES
GATE_NOT_RUN = {"task": ":verifyRelease", "outcome": "not-run"}
CROSS_DEVICE_TASK = ":crossDeviceCheck"


def next_version(version):
    major, minor, patch = (int(part) for part in version.split("."))
    return f"{major}.{minor}.{patch + 1}"


def sealed_version(state, channel):
    """The newest official version recorded by this channel's seals."""
    rows = []
    for seal in (Path(state) / channel).glob("*/seal.json"):
        try:
            record = ib.receipt(seal)
        except (OSError, ValueError):
            continue
        if isinstance(record, dict) and isinstance(record.get("version"), str):
            rows.append((seal.stat().st_mtime_ns, record["version"]))
    return max(rows, default=(0, None))[1]


class LaneFailure(Exception):
    """A lane failed; keep the lane name and its log with the error."""

    def __init__(self, lane, log, error):
        self.lane, self.log, self.error = lane, log, error
        super().__init__(f"{lane} lane failed; log: {log}: {error}")


def quick_root(state):
    return Path(state) / "internal" / "quick"


def _candidate_folder(state, record):
    """Find where a stored record lives: sealed candidates first, then quick ones."""
    root = quick_root(state) if record.get("quick") else Path(state) / "internal"
    return root / record["candidate"]


def _previous(state):
    """The newest sealed or quick candidate we can read a frozen source from."""
    options = []
    for pointer in (Path(state) / "internal/latest.json", quick_root(state) / "latest.json"):
        record = ib.receipt(pointer)
        if not isinstance(record, dict) or not isinstance(record.get("candidate"), str):
            continue
        folder = _candidate_folder(state, record)
        if (folder / "source.tar").is_file() and not (folder / "source.tar").is_symlink():
            options.append((pointer.stat().st_mtime_ns, record))
    return max(options, default=(0, None), key=lambda item: item[0])[1]


def _source_hashes(archive):
    hashes = {}
    with tarfile.open(archive) as files:
        for entry in files:
            if entry.isfile():
                with files.extractfile(entry) as stream:
                    hashes[entry.name] = hashlib.file_digest(stream, "sha256").hexdigest()
    return hashes


def changed_paths(state, previous, current_inputs):
    """Paths whose bytes differ from the previous candidate, or None without one."""
    if previous is None:
        return None
    folder = _candidate_folder(state, previous)
    archive = folder / "source.tar"
    require(archive.is_file() and not archive.is_symlink()
            and sha(archive) == previous.get("sourceTarSha256"),
            "Previous candidate source archive is missing or changed")
    old = _source_hashes(archive)
    current = {name: record[0] for name, record in current_inputs.items()}
    return {name for name in set(old) | set(current) if old.get(name) != current.get(name)}


def lane_plan(state, previous, current_inputs, desktop_only=False, channel="internal"):
    """Return (run, reuse, laneInputs) for this source against the previous candidate."""
    hashes = {name: record[0] for name, record in current_inputs.items()}
    current = lanes.lane_inputs(hashes)
    changed = changed_paths(state, previous, current_inputs)
    selected = set(lanes.ALL_LANES) if changed is None else lanes.lanes_for(changed)
    if desktop_only:
        selected.discard("android")
    # The Windows package carries its install channel, so a different target must repack it.
    if previous is not None and previous.get("channel", "internal") != channel:
        selected.add("windows-package")
    previous_inputs = previous.get("laneInputs") if isinstance(previous, dict) else None
    previous_inputs = previous_inputs if isinstance(previous_inputs, dict) else {}
    run, reuse = set(), set()
    for lane in QUICK_LANES:
        if lane == "android" and desktop_only:
            continue
        if lane in selected:
            run.add(lane)
        elif previous_inputs.get(lane) == current[lane]:
            reuse.add(lane)
        else:
            run.add(lane)
    # Only reuse lane artifacts the previous record actually has.
    for lane in list(reuse):
        if not _has_artifacts(previous, lane):
            reuse.discard(lane)
            run.add(lane)
    # A Windows package embeds the desktop JAR, so a rebuilt desktop forces a repack.
    if "desktop" in run:
        run.add("windows-package")
        reuse.discard("windows-package")
    # Without a previous Windows package there is no JAR to extract, so rebuild it.
    if ({"windows-package", "frontend"} & run) and "desktop" in reuse \
            and not _has_artifacts(previous, "windows-package"):
        reuse.discard("desktop")
        run.add("desktop")
        run.add("windows-package")
        reuse.discard("windows-package")
    return run, reuse, current


def _has_artifacts(previous, lane):
    if not isinstance(previous, dict):
        return False
    if lane == "android":
        return isinstance(previous.get("android"), dict)
    checks = previous.get("checks") if isinstance(previous.get("checks"), dict) else {}
    if lane == "windows-package":
        entry = checks.get("windows")
        if isinstance(entry, dict) and entry.get("outcome") != "passed":
            return False
        return isinstance(previous.get("windows"), dict)
    if lane == "frontend":
        entry = checks.get("frontend")
        if isinstance(entry, dict) and entry.get("outcome") != "passed":
            return False
        return all(isinstance(previous.get(key), str)
                   for key in ("frontendEvidence", "uiRegressionEvidence",
                               "frontendReportSha256", "uiRegressionReportSha256"))
    return True


def _lane_log(run_dir, name):
    path = run_dir / f"{name}.log"
    path.touch(mode=0o600)
    return path


def _quick_gradle(snapshot, version, code, env, log_path, tasks, timing=None):
    command = shlex.split(os.environ.get("GRADLE", "")) or ["bash", str(snapshot / "gradlew")]
    command = [str(snapshot / "gradlew") if Path(arg).name == "gradlew" else arg for arg in command]
    args = ["--console=plain", f"-PappVersionName={version}", f"-PappVersionCode={code}",
            f"-PappDisplayVersion={version}-preview", "-PupdateManifestUrl=", *tasks]
    if timing is None:
        with Path(log_path).open("a", encoding="utf-8") as log:
            import subprocess
            subprocess.run([*command, *args], cwd=snapshot, env=env, check=True,
                           stdout=log, stderr=subprocess.STDOUT)
    else:
        timing.subprocess("quick.gradle", [*command, *args], parent="quick", cwd=snapshot, env=env,
                          stdout_path=log_path, stderr_path=log_path)


def extract_package_library(package, distribution):
    """Restore the desktop library carried inside a Windows package for frontend checks."""
    from zipfile import ZipFile
    distribution = Path(distribution)
    with ZipFile(package) as archive:
        for name in archive.namelist():
            if name.startswith("bundle/lib/"):
                relative = name[len("bundle/"):]
                require(source_archive.safe_name(relative), "Unsafe Windows package path: " + name)
                target = distribution / relative
                require(not target.is_symlink(), "Linked desktop distribution path")
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(archive.read(name))
    require((distribution / "lib/desktop.jar").is_file(), "Windows package has no desktop JAR")
    return distribution


def _extract_distribution(state, previous, work):
    folder = _candidate_folder(state, previous)
    archive = folder / previous["windows"]["name"]
    require(archive.is_file() and not archive.is_symlink()
            and sha(archive) == previous["windows"]["sha256"],
            "Previous Windows package is missing or changed")
    return extract_package_library(archive, work / "dist")


def _retain_web_assets(snapshot, publish):
    source = Path(snapshot) / "build/generated/webAssets"
    require(source.is_dir() and not source.is_symlink(), "Quick build did not generate web assets")
    files = []
    for path in sorted(source.rglob("*")):
        require(not path.is_symlink(), f"Linked web asset: {path.relative_to(source).as_posix()}")
        if path.is_file():
            files.append(path)
        else:
            require(path.is_dir(), f"Unexpected web asset entry: {path.relative_to(source).as_posix()}")
    require(files, "Quick build generated no web assets")
    target = Path(publish) / "web-assets.tar"
    with tarfile.open(target, "w", format=tarfile.PAX_FORMAT) as archive:
        for path in files:
            name = path.relative_to(source).as_posix()
            info = archive.gettarinfo(str(path), arcname=name)
            info.mtime, info.uid, info.gid = 0, 0, 0
            info.uname = info.gname = ""
            with path.open("rb") as stream:
                archive.addfile(info, stream)
    return {"name": target.name, "sha256": sha(target)}


def restore_web_assets(folder, entry, snapshot):
    """Put the retained generated web assets back into a frozen source snapshot."""
    assets = entry.get("webAssets")
    require(isinstance(assets, dict) and assets.get("name") == "web-assets.tar"
            and isinstance(assets.get("sha256"), str), "Quick candidate has no retained web assets")
    archive = Path(folder) / assets["name"]
    require(archive.is_file() and not archive.is_symlink() and sha(archive) == assets["sha256"],
            "Stored quick web assets are damaged")
    target = Path(snapshot) / "build/generated/webAssets"
    target.mkdir(parents=True, exist_ok=True)
    with tarfile.open(archive) as files:
        for item in files:
            require(item.isfile() and source_archive.safe_name(item.name),
                    "Unexpected entry in quick web assets")
            files.extract(item, target, filter="data")
    return target


def _copy_previous_frontend(state, previous, quick, candidate):
    folder = _candidate_folder(state, previous)
    source = folder.parent / previous["frontendEvidence"]
    require(source.is_dir() and not source.is_symlink(), "Previous frontend evidence is missing")
    attempts = quick / "frontend-evidence" / candidate
    attempts.mkdir(parents=True, mode=0o700, exist_ok=True)
    attempt = Path(tempfile.mkdtemp(prefix=time.strftime("%Y%m%dT%H%M%SZ-", time.gmtime()), dir=attempts))
    shutil.copytree(source, attempt / "journey")
    quick_source = folder.parent / previous["uiRegressionEvidence"]
    require(quick_source.is_dir() and not quick_source.is_symlink(), "Previous quick UI evidence is missing")
    shutil.copytree(quick_source, attempt / "ui-regression")
    return (attempt / "journey", previous["frontendReportSha256"],
            attempt / "ui-regression", previous["uiRegressionReportSha256"])


def _copy_previous_windows(state, previous, publish):
    folder = _candidate_folder(state, previous)
    package = folder / previous["windows"]["name"]
    proof = folder / "windows-receipt.json"
    for source, digest, target in ((package, previous["windows"]["sha256"], publish / package.name),
                                   (proof, previous["windowsReceiptSha256"], publish / "windows-receipt.json")):
        require(source.is_file() and not source.is_symlink() and sha(source) == digest,
                "Previous Windows artifact is missing or changed")
        shutil.copyfile(source, target)
    return previous["windows"]["name"], previous["windows"]["sha256"], previous["windowsReceiptSha256"]


def verify_quick_stored(folder, entry):
    """Check a stored quick candidate without claiming any release gate passed."""
    folder = Path(folder)
    require(isinstance(entry, dict) and entry.get("candidate") == folder.name and entry.get("quick") is True,
            "Invalid stored quick candidate")
    gate = entry.get("gate")
    require(isinstance(gate, dict) and gate.get("task") == GATE_NOT_RUN["task"]
            and gate.get("outcome") in ("not-run", "passed", "failed"),
            "Quick candidate must record a release gate outcome")
    require(entry.get("channel", "internal") in ("internal", "beta"),
            "Quick candidate must name an install channel")
    require(sha(folder / "source.tar") == entry["sourceTarSha256"], "Stored quick source archive is damaged")
    require(sha(folder / "windows-receipt.json") == entry["windowsReceiptSha256"],
            "Stored quick Windows receipt is damaged")
    require(sha(folder / entry["windows"]["name"]) == entry["windows"]["sha256"],
            "Stored quick Windows package is damaged")
    if entry.get("desktopOnly") is True:
        require("android" not in entry, "A desktop-only quick candidate must not name an Android APK")
    else:
        require(isinstance(entry.get("android"), dict)
                and sha(folder / entry["android"]["name"]) == entry["android"]["sha256"],
                "Stored quick Android APK is damaged")
    for key, relative in (("frontendEvidence", entry.get("frontendEvidence")),
                          ("uiRegressionEvidence", entry.get("uiRegressionEvidence"))):
        if relative is None:
            continue
        parts = PurePosixPath(relative).parts
        require(isinstance(relative, str) and source_archive.safe_name(relative)
                and len(parts) == 4 and parts[:2] == ("frontend-evidence", folder.name),
                f"Invalid stored quick {key} path")
        evidence = folder.parent / relative
        require(evidence.is_dir() and evidence.resolve() == evidence,
                f"Missing or linked stored quick {key}")
    if "webAssets" in entry:
        assets = entry["webAssets"]
        require(isinstance(assets, dict) and assets.get("name") == "web-assets.tar"
                and isinstance(assets.get("sha256"), str),
                "Invalid stored quick web assets receipt")
        archive = folder / assets["name"]
        require(archive.is_file() and not archive.is_symlink() and sha(archive) == assets["sha256"],
                "Stored quick web assets are damaged")
    checks = entry.get("checks")
    if checks is not None:
        require(isinstance(checks, dict) and set(checks) <= {"frontend", "windows", "verifyRelease"},
                "Invalid stored quick check outcomes")
        for group, record in checks.items():
            require(isinstance(record, dict) and isinstance(record.get("task"), str)
                    and record.get("outcome") in ("not-run", "passed", "failed"),
                    f"Invalid stored quick {group} check outcome")
        frontend = checks.get("frontend")
        if isinstance(frontend, dict) and frontend.get("outcome") == "passed":
            require(entry.get("frontendEvidence") is not None,
                    "A passed quick frontend check needs its stored evidence")
    return entry


def _candidate_version_code(state, base_code):
    previous = max(((ib.receipt(folder / "candidate.json") or {}).get("versionCode", 0)
                    for folder in (Path(state) / "internal").iterdir()
                    if folder.is_dir() and ib.HASH.fullmatch(folder.name)), default=0)
    quick = max(((ib.receipt(folder / "candidate.json") or {}).get("versionCode", 0)
                 for folder in quick_root(state).iterdir()
                 if folder.is_dir() and ib.HASH.fullmatch(folder.name)), default=0)
    return max(base_code, previous + 1, quick + 1)


def build_quick(repo, state, desktop_only=False, timing=None, channel="internal", defer_checks=False):
    repo, state = Path(repo).resolve(), Path(state).resolve()
    require(channel in ("internal", "beta"), "A quick candidate installs to internal or beta")
    branch = ib.trusted_branch(repo)
    require(not state.is_relative_to(repo), "Release state must be outside the development worktree")
    state.mkdir(mode=0o700, parents=True, exist_ok=True)
    require(state.stat().st_uid == os.getuid() and not state.stat().st_mode & 0o077,
            "Channel state must be user-private")
    internal = state / "internal"
    internal.mkdir(parents=True, mode=0o700, exist_ok=True)
    quick = quick_root(state)
    quick.mkdir(mode=0o700, exist_ok=True)
    require(not quick.is_symlink() and quick.stat().st_uid == os.getuid() and not quick.stat().st_mode & 0o077,
            "Quick candidate state must be user-private")
    with os.fdopen(os.open(internal / ".build.lock", os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600), "r+") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        inputs = source_archive.inventory(repo)
        candidate = ib.source_id(inputs)
        sealed = internal / candidate
        if sealed.exists() and not sealed.is_symlink():
            existing = ib.receipt(sealed / "candidate.json")
            ib.verify_stored(sealed, existing)
            return existing  # IC01: the same source already has a sealed candidate.
        folder = quick / candidate
        latest_path = quick / "latest.json"
        latest = ib.receipt(latest_path)
        if folder.exists() and not folder.is_symlink():
            existing = ib.receipt(folder / "candidate.json")
            verify_quick_stored(folder, existing)
            if existing.get("channel", "internal") == channel:
                if latest and existing.get("versionCode", 0) < latest.get("versionCode", 0):
                    newer = quick / latest["candidate"]
                    verify_quick_stored(newer, latest)
                    return latest
                if latest != existing:
                    ib.atomic_json(latest_path, existing)
                return existing
            # The same frozen source was packaged for another install target. The quick
            # candidate is disposable, so rebuild its Windows package for this one.
            shutil.rmtree(folder)
            if latest and latest.get("candidate") == candidate:
                latest_path.unlink(missing_ok=True)

        previous = _previous(state)
        run, reuse, lane_inputs = lane_plan(state, previous, inputs, desktop_only, channel)
        if defer_checks:
            # Preview installs before its acceptance checks run; the checks read the
            # candidate's frozen source and artifacts after installation.
            run.discard("frontend")
            reuse.discard("frontend")
        failure_path = quick / "last-failure.json"
        work = quick / ".work"
        if work.exists() or work.is_symlink():
            require(work.is_dir() and not work.is_symlink(), "Invalid quick build directory")
            shutil.rmtree(work)
        work.mkdir(mode=0o700)
        publish = work / "publish"
        publish.mkdir(mode=0o700)
        snapshot = work / "source"
        archive = publish / "source.tar"
        frontend_evidence = None
        run_receipt = None
        try:
            with (timing.phase("source.archive", parent="quick") if timing else _null()):
                identity = source_archive.write_source_archive(repo, archive, inputs)
                source_hash = sha(archive)
            with (timing.phase("source.unpack", parent="quick") if timing else _null()):
                snapshot.mkdir()
                source_archive.unpack_source(archive, snapshot, source_hash)
            version, base_code = ib.version_properties(snapshot)
            version = next_version(sealed_version(state, channel) or version)
            code = _candidate_version_code(state, base_code)
            env = ib.build_environment(work, internal)
            layout = ib.source_layout(snapshot)
            runs_dir = quick / "build-runs" / candidate
            runs_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
            run_id = f"{time.time_ns()}-{os.getpid()}"
            run_dir = runs_dir / run_id
            run_dir.mkdir(mode=0o700)
            run_receipt = run_dir / "run.json"
            ib.atomic_json(run_receipt, {"candidate": candidate, "branch": branch, "versionName": version,
                                         "versionCode": code, "lanes": sorted(run),
                                         "startedAt": int(time.time()), "outcome": "running"})

            sealed_inputs = {name: record[0] for name, record in inputs.items()}
            # A beta preview compiles the Android unit tests for the cross-device check, which needs the models.
            needs_models = channel == "beta" or bool(run & {"desktop", "android", "windows-package", "models"})
            if needs_models:
                models_log = _lane_log(run_dir, "models")
                try:
                    with (timing.phase("quick.models", parent="quick") if timing else _null()):
                        sealed_inputs.update(ib.materialize_inputs(snapshot, repo))
                except Exception as error:
                    raise LaneFailure("models", models_log, error) from error
                run.add("models")
                reuse.discard("models")

            if channel == "beta":
                # First gate of a beta preview, before anything is built: computer and phone pair, sync,
                # recover from a relay drop and share one conversation, in the JVM with fake models.
                cross_log = _lane_log(run_dir, "cross-device")
                try:
                    with (timing.phase("quick.cross-device", parent="quick") if timing else _null()):
                        _quick_gradle(snapshot, version, code, env, cross_log, [CROSS_DEVICE_TASK], timing)
                except Exception as error:
                    raise LaneFailure("cross-device", cross_log, error) from error

            tasks = []
            if "android" in run:
                tasks.append(layout.android_task + ":assembleDebug")
            if "desktop" in run:
                tasks.append(layout.windows_task + ":installDist")
            elif "frontend" in run:
                # The frontend checks read the assembled web assets from the snapshot; a reused
                # desktop distribution does not bring them, so they are generated here.
                tasks.append(":assembleWebAssets")
            if defer_checks and ":assembleWebAssets" not in tasks:
                tasks.append(":assembleWebAssets")
            gradle_log = _lane_log(run_dir, "gradle")
            if tasks:
                try:
                    with (timing.phase("quick.gradle", parent="quick") if timing else _null()):
                        _quick_gradle(snapshot, version, code, env, gradle_log, tasks, timing)
                except Exception as error:
                    lane = "desktop" if "desktop" in run else "android"
                    raise LaneFailure(lane, gradle_log, error) from error

            distribution = layout.distribution(snapshot)
            jar = distribution / "lib/desktop.jar"
            if not jar.is_file() and previous is not None and ({"windows-package", "frontend"} & run):
                distribution = _extract_distribution(state, previous, work)
                jar = distribution / "lib/desktop.jar"
            jar_source = ib.trace(jar)[1] if jar.is_file() else (previous or {}).get("sourceVersion")
            jar_sha = sha(jar) if jar.is_file() else (previous or {}).get("desktopJarSha256")

            results = {}
            if "windows-package" in run or "frontend" in run:
                def windows_lane():
                    log = _lane_log(run_dir, "windows-package")
                    try:
                        with (timing.phase("quick.windows-package", parent="quick") if timing else _null()):
                            out = work / "windows"
                            out.mkdir()
                            from windows_candidate import build_windows
                            options = {"timing": timing} if timing is not None else {}
                            package = build_windows(snapshot, distribution, out, version, channel,
                                                    source_version=jar_source, checks=not defer_checks,
                                                    **options)
                            require(package.is_file(), "Windows lane produced no package")
                            ib.verify_zip(package, jar_source, jar_sha, version, channel)
                            return package, out / "windows-receipt.json"
                    except Exception as error:
                        raise LaneFailure("windows-package", log, error) from error

                def frontend_lane():
                    attempts = quick / "frontend-evidence" / candidate
                    attempts.mkdir(parents=True, mode=0o700, exist_ok=True)
                    attempt = Path(tempfile.mkdtemp(prefix=time.strftime("%Y%m%dT%H%M%SZ-", time.gmtime()),
                                                    dir=attempts))
                    evidence = attempt / "journey"
                    evidence.mkdir(mode=0o700)
                    log = attempt / "npm.log"
                    try:
                        with (timing.phase("quick.frontend", parent="quick") if timing else _null()):
                            return evidence, ib.verify_frontend(snapshot, distribution, evidence, env)
                    except Exception as error:
                        raise LaneFailure("frontend", log, error) from error

                jobs = []
                if "windows-package" in run:
                    jobs.append(("windows-package", windows_lane))
                if "frontend" in run:
                    jobs.append(("frontend", frontend_lane))
                if len(jobs) > 1:
                    with ThreadPoolExecutor(max_workers=len(jobs)) as pool:
                        running = {name: pool.submit(job) for name, job in jobs}
                        for name, future in running.items():
                            results[name] = future.result()
                else:
                    for name, job in jobs:
                        results[name] = job()

            if "windows-package" in run:
                package, proof = results["windows-package"]
                windows_name = package.name
                windows_sha = sha(package)
                windows_receipt_sha = sha(proof)
                shutil.move(package, publish / windows_name)
                shutil.move(proof, publish / "windows-receipt.json")
            else:
                windows_name, windows_sha, windows_receipt_sha = _copy_previous_windows(state, previous, publish)

            if "android" in run:
                apk = layout.apk(snapshot, "debug")
                require(apk.is_file(), "Android lane produced no APK")
                if "desktop" in run:
                    with (timing.phase("quick.android", parent="quick") if timing else _null()):
                        ib.verify_android_desktop(snapshot, apk, jar, version, code, env, sealed_inputs)
                else:
                    ib.trace(apk)
                android_name = f"Reduction-internal-{version}-{code}.apk"
                android_sha = sha(apk)
                shutil.move(apk, publish / android_name)
            elif "android" in reuse and not desktop_only:
                prev_folder = _candidate_folder(state, previous)
                android_name = previous["android"]["name"]
                android_sha = previous["android"]["sha256"]
                require(sha(prev_folder / android_name) == android_sha, "Previous Android APK is damaged")
                shutil.copyfile(prev_folder / android_name, publish / android_name)
            else:
                android_name = android_sha = None

            if "frontend" in run:
                evidence, (frontend_sha, quick_sha) = results["frontend"]
                quick_evidence = evidence.with_name("ui-regression")
            elif "frontend" in reuse:
                evidence, frontend_sha, quick_evidence, quick_sha = _copy_previous_frontend(
                    state, previous, quick, candidate)
            else:
                evidence = quick_evidence = frontend_sha = quick_sha = None

            web_assets = _retain_web_assets(snapshot, publish) if defer_checks else None
            result = {"candidate": candidate, "quick": True, "gate": dict(GATE_NOT_RUN),
                      "channel": channel, "versionName": version, "versionCode": code,
                      "sourceTarSha256": source_hash, "sourceVersion": jar_source,
                      "branch": branch, "desktopOnly": bool(desktop_only),
                      "lanes": sorted(run), "reused": sorted(reuse), "laneInputs": lane_inputs,
                      "windowsName": windows_name, "windows": {"name": windows_name, "sha256": windows_sha},
                      "windowsReceiptSha256": windows_receipt_sha, "desktopJarSha256": jar_sha}
            if web_assets is not None:
                result["webAssets"] = web_assets
                result["checks"] = {
                    "frontend": {"task": "frontend", "outcome": "not-run"},
                    "windows": {"task": "windows-checks", "outcome": "not-run"},
                    "verifyRelease": {"task": ":verifyRelease", "outcome": "not-run"},
                }
            if android_name is not None:
                result["android"] = {"name": android_name, "sha256": android_sha}
            if evidence is not None:
                result["frontendEvidence"] = evidence.relative_to(quick).as_posix()
                result["frontendReportSha256"] = frontend_sha
                result["uiRegressionEvidence"] = quick_evidence.relative_to(quick).as_posix()
                result["uiRegressionReportSha256"] = quick_sha
            if identity.get("head") is not None:
                result["head"] = identity["head"]
            if identity.get("dirty") is not None:
                result["dirty"] = identity["dirty"]
            result["buildRun"] = run_receipt.relative_to(quick).as_posix()
            ib.atomic_json(publish / "candidate.json", result)
            for entry in publish.iterdir():
                entry.chmod(0o400)
                with entry.open("rb") as sealed:
                    os.fsync(sealed.fileno())
            ib.sync_directory(publish)
            os.rename(publish, folder)
            ib.sync_directory(quick)
            ib.atomic_json(latest_path, result)
            failure_path.unlink(missing_ok=True)
            ib.atomic_json(run_receipt, {"candidate": candidate, "outcome": "completed", "exitCode": 0,
                                         "completedAt": int(time.time()), "laneInputs": lane_inputs,
                                         "lanes": sorted(run), "reused": sorted(reuse)})
            return result
        except LaneFailure as error:
            ib.atomic_json(failure_path, {"candidate": candidate, "quick": True, "lane": error.lane,
                                          "log": str(error.log), "error": str(error.error)[:500]})
            if run_receipt is not None and run_receipt.exists():
                ib.atomic_json(run_receipt, {"candidate": candidate, "outcome": "failed", "lane": error.lane,
                                             "log": str(error.log), "completedAt": int(time.time())})
            raise
        except Exception as error:
            ib.atomic_json(failure_path, {"candidate": candidate, "quick": True,
                                          "error": str(error)[:500]})
            if run_receipt is not None and run_receipt.exists():
                ib.atomic_json(run_receipt, {"candidate": candidate, "outcome": "failed",
                                             "completedAt": int(time.time())})
            raise
        finally:
            if work.exists() and not work.is_symlink():
                shutil.rmtree(work)


class _null:
    def __enter__(self):
        return None

    def __exit__(self, *exc):
        return False
