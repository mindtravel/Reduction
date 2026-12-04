"""Build a private internal candidate from a stable, dirty development worktree (WSL/Linux)."""
import fcntl
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shlex
import shutil
import subprocess
import tempfile
import time
from contextlib import nullcontext
from zipfile import ZipFile

from android_transport import require, sha
import dependency_preparation
from verify_frontend_report import verify as verify_frontend_report
from source_layout import source_path, source_layout, recorded_layout, version_file
import source_archive
from release_state import atomic_json, sync_directory, worker_identity

MODELS = {
    "sherpa-onnx-2.0.1.aar": "device/android/libs/sherpa-onnx-arm64.aar",
    "silero_vad.onnx": "device/android/src/main/assets/vad/silero_vad.onnx",
    "kws-english.tar.bz2": None,
    "kws-chinese.tar.bz2": None,
}
HASH = re.compile(r"[0-9a-f]{64}")
QUICK_UI_STAGES_V1 = ("web-contracts", "themed-controls", "phone-connection", "mika-settings", "design", "accessibility")
QUICK_UI_STAGES_V2 = (*QUICK_UI_STAGES_V1, "chat-composer")
QUICK_UI_STAGES = ("preview", "web-contracts", "themed-controls", "phone-connection", "chat-composer",
                   "question-inbox", "shared-model-settings", "mika-settings", "design", "accessibility", "pet-reply")
QUICK_UI_STAGES_V4 = (*QUICK_UI_STAGES, "card-directory")
QUICK_UI_STAGE_SCHEMAS = {1: QUICK_UI_STAGES_V1, 2: QUICK_UI_STAGES_V2, 3: QUICK_UI_STAGES, 4: QUICK_UI_STAGES_V4}


def trusted_branch(repo):
    require(Path(source_archive.git(repo, "rev-parse", "--show-toplevel").decode().strip()).resolve() == repo,
            "Internal source must be the repository root")
    expected = os.environ.get("REDUCTION_INTERNAL_BRANCH", "main")
    subprocess.run(["git", "check-ref-format", "--branch", expected], cwd=repo, check=True,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    require(source_archive.git(repo, "symbolic-ref", "--quiet", "HEAD").decode().strip() == "refs/heads/" + expected,
            "Internal builds require the selected trusted local development branch")
    return expected


def source_id(records):
    return hashlib.sha256(json.dumps(records, sort_keys=True, ensure_ascii=False,
                                     separators=(",", ":")).encode()).hexdigest()


def materialize_inputs(snapshot, repo):
    """Restore the ignored, checksum-pinned speech dependencies into an extracted source.tar."""
    snapshot, repo = Path(snapshot).resolve(), Path(repo).resolve()
    require(snapshot != repo, "Materialize only into an isolated source snapshot")
    caches = [Path(p) for p in (os.environ.get("REDUCTION_MODEL_CACHE"), repo / ".models",
                                Path.home() / ".cache/reduction-models") if p]
    script = source_path(snapshot, "dev/build/models/fetch-models.sh", "tools/models/fetch-models.sh")
    # The model script owns archive names, upstream pinning and extraction. Only its scratch cache is writable.
    found = []
    for folder in dict.fromkeys(caches):
        if folder.is_dir():
            found.append({p.name:p for p in folder.iterdir() if p.is_file() and
                          p.name.endswith((".aar", ".onnx", ".tar.bz2"))})
    source_inputs = {n:source_path(repo, rel, rel.replace("device/android/", "app/")) for n,rel in MODELS.items()
                     if rel and source_path(repo, rel, rel.replace("device/android/", "app/")).is_file()}
    # Try the configured cache first. Complete a partial cache from the other local sources.
    priorities = [*found, source_inputs]
    with tempfile.TemporaryDirectory(prefix="model-inputs-", dir=snapshot.parent) as directory:
        cache = Path(directory)
        for preferred in priorities:
            files = dict(source_inputs)
            for group in reversed(found):
                files.update(group)
            files.update(preferred)
            for name, path in files.items():
                shutil.copyfile(path, cache/name)
            script_env = {"PATH":os.environ["PATH"], "REDUCTION_MODEL_CACHE":str(cache)}
            # Older frozen recipes ignore --offline. Their --check refuses downloads,
            # so verify every cached input before invoking deployment in either version.
            checked = subprocess.run(["bash", str(script), "--check"], cwd=snapshot, env=script_env)
            if checked.returncode != 0:
                continue
            result = subprocess.run(["bash", str(script), "--offline"], cwd=snapshot,
                                    env=script_env)
            if result.returncode == 0:
                break
        else:
            raise ValueError("No local speech dependency set passed fetch-models.sh --offline")
    android = source_path(snapshot, "device/android", "app").relative_to(snapshot).as_posix()
    model_files = source_archive.model_input_paths(android)
    require(all((snapshot/name).is_file() and not (snapshot/name).is_symlink() and
                (snapshot/name).resolve().is_relative_to(snapshot) for name in model_files),
            "Model materialization did not produce regular inputs")
    return {name: sha(snapshot/name) for name in model_files}


def version_properties(snapshot):
    props = {}
    for row in version_file(snapshot).read_text(encoding="utf-8").splitlines():
        if "=" in row:
            k, v = row.split("=", 1)
            props[k.strip()] = v.strip()
    version = props.get("versionName", "")
    require(re.fullmatch(r"\d+\.\d+\.\d+", version) and props.get("versionCode", "").isdigit(),
            "Invalid version.properties")
    return version, int(props["versionCode"])


def build_environment(work, internal):
    # The Linux workspace supervisor starts a resource-limited scope on the current user bus.
    keys = ("PATH", "HOME", "LANG", "LC_ALL", "JAVA_HOME", "ANDROID_HOME", "ANDROID_SDK_ROOT", "GRADLE_USER_HOME",
            "PYTHON", "NODE", "TMPDIR", "XDG_RUNTIME_DIR", "DBUS_SESSION_BUS_ADDRESS", "WSL_INTEROP", "WSL_DISTRO_NAME", "SystemRoot", "USERPROFILE", "APPDATA", "LOCALAPPDATA",
            "XDG_RUNTIME_DIR", "DBUS_SESSION_BUS_ADDRESS")
    env = {k: os.environ[k] for k in keys if k in os.environ}
    env.update(REDUCTION_DATA_DIR=str(work / "data"), REDUCTION_CONFIG_DIR=str(work / "config"),
               REDUCTION_ROOT=str(work / "source"), ANDROID_USER_HOME=str(internal / ".android-user"),
               XDG_CONFIG_HOME=str(work / "xdg-config"), XDG_DATA_HOME=str(work / "xdg-data"))
    env.update(NPM_CONFIG_USERCONFIG=os.devnull, GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1")
    return env


def gradle(snapshot, version, code, env, log, timing=None):
    command = shlex.split(os.environ.get("GRADLE", "")) or ["bash", str(snapshot / "gradlew")]
    command = [str(snapshot / "gradlew") if Path(arg).name == "gradlew" else arg for arg in command]
    args = ["--console=plain", f"-PappVersionName={version}", f"-PappVersionCode={code}",
            "-PupdateManifestUrl=", ":verifyRelease", source_layout(snapshot).android_task + ":assembleInternal",
            source_layout(snapshot).windows_task + ":installDist"]
    if timing is None:
        subprocess.run([*command, *args], cwd=snapshot, env=env, check=True, stdout=log, stderr=subprocess.STDOUT)
    else:
        log_path = Path(log) if isinstance(log, (str, os.PathLike)) else Path(log.name)
        timing.subprocess("gradle", [*command, *args], parent="internal", cwd=snapshot, env=env,
                          stdout_path=log_path, stderr_path=log_path)


def verify_quick_report(evidence, *, allow_legacy=False):
    path = evidence / "report.json"
    require(path.is_file() and path.resolve() == path, "Missing or linked quick UI report")
    raw = path.read_bytes()
    report = json.loads(raw)
    # Legacy mode is only for already sealed schema-2 candidates. New builds must prove the current matrix.
    schemas = (1, 2) if allow_legacy else (3, 4)
    require(isinstance(report, dict) and type(report.get("schema")) is int
            and report["schema"] in schemas
            and report.get("mode") == "quick" and report.get("status") == "passed",
            "Expected a passing quick UI report")
    stages = report.get("stages")
    required = QUICK_UI_STAGE_SCHEMAS[report["schema"]]
    require(isinstance(stages, list) and len(stages) == len(required)
            and all(isinstance(step, dict) and step.get("id") in required
                    and step.get("status") == "passed" for step in stages)
            and {step["id"] for step in stages} == set(required),
            "Quick UI report must contain all required passing stages")
    return hashlib.sha256(raw).hexdigest()


def verify_frontend(snapshot, distribution, evidence, env, timing=None):
    desktop_jar = distribution / "lib/desktop.jar"
    jar_sha = sha(desktop_jar)
    java = os.environ.get("REDUCTION_TEST_JAVA") or (
        str(Path(env["JAVA_HOME"]) / "bin/java") if env.get("JAVA_HOME") else "java")
    frontend_env = {**env, "REDUCTION_WEB_ASSETS": str(snapshot / "build/generated/webAssets"),
                    "REDUCTION_TEST_LIBRARY": str(distribution / "lib"),
                    "REDUCTION_TEST_JAVA": java, "REDUCTION_UI_EVIDENCE": str(evidence),
                    "CHROME_PATH": os.environ.get("CHROME_PATH") or "/usr/bin/google-chrome"}
    npm_log = evidence.parent / "npm.log"
    log_context = npm_log.open("w", encoding="utf-8") if timing is None else nullcontext(None)
    with log_context as log:
        def run(command, name, append=False):
            if timing is None:
                subprocess.run(command, cwd=snapshot, env=frontend_env, check=True,
                               stdout=log, stderr=subprocess.STDOUT)
            else:
                timing.subprocess(name, command, parent="internal", cwd=snapshot, env=frontend_env,
                                  stdout_path=npm_log, stderr_path=npm_log, append=append)
        # One owner prepares this frozen tree's modules. Consumers hold a read lease while
        # they run, so a writer never runs npm ci inside the directory being read. npm's
        # download cache remains shared; the installed tree does not.
        def install_dependencies(command, cwd, environment):
            if timing is None:
                subprocess.run(command, cwd=cwd, env=environment, check=True,
                               stdout=log, stderr=subprocess.STDOUT)
            else:
                timing.subprocess("npm.ci", command, parent="internal", cwd=cwd, env=environment,
                                  stdout_path=npm_log, stderr_path=npm_log)

        installed = dependency_preparation.ensure(snapshot / "dev/checks", env=frontend_env,
                                                  run_install=install_dependencies)
        with dependency_preparation.read_lease(installed):
            quick_evidence = evidence.parent / "ui-regression"
            run(["npm", "run", "test:ui", "--prefix", "dev/checks", "--", "--quick", "--output",
                 str(quick_evidence)], "npm.ui", append=True)
            quick_sha = verify_quick_report(quick_evidence)
            run(["npm", "run", "test:frontend", "--prefix", "dev/checks"], "npm.frontend", append=True)
    require(sha(desktop_jar) == jar_sha, "Frontend run modified the frozen desktop JAR")
    return verify_frontend_report(evidence, jar_sha, require_chat=True), quick_sha


def trace(path):
    with ZipFile(path) as archive:
        names = archive.namelist()
        for name in ("reduction-source-manifest.txt", "reduction-source-version.txt"):
            require(names.count(name) == 1, f"Missing or duplicate source identity in {path.name}")
        manifest = archive.read("reduction-source-manifest.txt")
        version = hashlib.sha256(manifest).hexdigest()
        require(archive.read("reduction-source-version.txt").decode().strip() == version,
                f"Invalid embedded source fingerprint in {path.name}")
        return manifest, version


def verify_android_desktop(snapshot, apk, jar, version, code, env, sealed_inputs):
    manifest, source = trace(apk)
    require(trace(jar) == (manifest, source), "Android and desktop came from different inputs")
    entries = source_archive.verify_compiled_inputs(manifest, sealed_inputs)
    for name, digest in entries.items():
        path = snapshot / name
        require(not path.is_symlink() and path.resolve().is_relative_to(snapshot) and sha(path) == digest,
                f"Compiled source differs from the snapshot: {name}")
    require({recorded_layout(entries).android + "/build.gradle.kts",
             version_file(snapshot).relative_to(snapshot).as_posix()} <= entries.keys(),
            "Incomplete compiled source manifest")
    sdk = env.get("ANDROID_HOME") or env.get("ANDROID_SDK_ROOT")
    require(sdk, "Android SDK is unavailable")
    dirs = sorted((p for p in (Path(sdk)/"build-tools").iterdir() if re.fullmatch(r"\d+(?:\.\d+)*", p.name)),
                  key=lambda p: tuple(map(int, p.name.split("."))), reverse=True)
    tools = next((d for d in dirs if (d/"aapt").is_file() and (d/"apksigner").is_file()), None)
    require(tools is not None, "Android build tools are unavailable")
    info = subprocess.check_output([str(tools/"aapt"), "dump", "badging", str(apk)], env=env, text=True)
    header = info.splitlines()[0]
    require("name='com.mindtravel.deepseekassistant.internal'" in header and f"versionCode='{code}'" in header
            and f"versionName='{version}'" in header, "Internal APK identity or version differs")
    subprocess.run([str(tools/"apksigner"), "verify", str(apk)], env=env, check=True)
    return source


def verify_zip(archive, source, jar_hash, version):
    with ZipFile(archive) as z:
        names = z.namelist()
        for name in ("bundle/release-manifest.json", "bundle/lib/desktop.jar", "bundle/release-id.txt"):
            require(names.count(name) == 1, f"Missing or duplicate Windows entry: {name}")
        meta = json.loads(z.read("bundle/release-manifest.json"))
        release = z.read("bundle/release-id.txt").decode().strip()
        require(meta["schema"] == 2 and meta["sourceVersion"] == source and meta["channel"] == "internal"
                and meta["releaseId"] == release and re.fullmatch(re.escape(version) + r"-[a-f0-9]{32}", release)
                and meta["files"]["lib/desktop.jar"] == jar_hash, "Windows package receipt differs")
        with z.open("bundle/lib/desktop.jar") as embedded:
            require(hashlib.file_digest(embedded, "sha256").hexdigest() == jar_hash,
                    "Windows package contains a different desktop JAR")


def receipt(path):
    return json.loads(path.read_bytes()) if path.is_file() else None


def verify_stored(folder, entry):
    require(entry and entry["candidate"] == folder.name, "Invalid stored internal receipt")
    for asset in ("android", "windows"):
        name = entry[asset]["name"]
        require(source_archive.safe_name(name) and "/" not in name and sha(folder/name) == entry[asset]["sha256"],
                f"Stored {asset} artifact is damaged")
    require(sha(folder/"source.tar") == entry["sourceTarSha256"], "Stored source archive is damaged")
    require(sha(folder/"windows-receipt.json") == entry["windowsReceiptSha256"],
            "Stored Windows verification receipt is damaged")
    schema = entry.get("verificationSchema", 1)
    require(type(schema) is int and schema in (1, 2, 3), "Unknown internal candidate verification schema")
    if schema == 1:
        require("uiRegressionEvidence" not in entry and "uiRegressionReportSha256" not in entry,
                "Quick UI receipt fields require verification schema 2 or 3")
    if schema in (2, 3) or "frontendEvidence" in entry or "frontendReportSha256" in entry:
        relative = entry.get("frontendEvidence")
        require(isinstance(relative, str) and source_archive.safe_name(relative), "Invalid stored frontend evidence path")
        parts = PurePosixPath(relative).parts
        require(len(parts) == 4 and parts[:2] == ("frontend-evidence", folder.name) and parts[-1] == "journey",
                "Stored frontend evidence must belong to this candidate")
        evidence = folder.parent.resolve() / relative
        require(evidence.is_dir() and evidence.resolve() == evidence, "Missing or linked stored frontend evidence")
        require(verify_frontend_report(evidence, entry.get("desktopJarSha256")) == entry.get("frontendReportSha256"),
                "Stored frontend report digest differs")
        if schema in (2, 3):
            quick_relative = PurePosixPath(relative).with_name("ui-regression").as_posix()
            require(entry.get("uiRegressionEvidence") == quick_relative, "Invalid stored quick UI evidence path")
            require(verify_quick_report(evidence.with_name("ui-regression"), allow_legacy=(schema == 2)) == entry.get("uiRegressionReportSha256"),
                    "Stored quick UI report digest differs")


def pending_internal(state):
    result = []
    for folder in sorted((state / "internal").glob(".frozen-*")):
        try:
            item = receipt(folder / "stage.json")
        except FileNotFoundError:  # The sealed pointer won the race with this status query.
            continue
        if item:
            token = item.get("workerIdentity")
            result.append({**item, "workerRunning": bool(token and worker_identity(item.get("workerPid")) == token)})
    return result


def build_internal(repo: Path, state: Path, timing=None):
    repo, state = Path(repo).resolve(), Path(state).resolve()
    branch = trusted_branch(repo)
    require(not state.is_relative_to(repo), "Release state must be outside the development worktree")
    state.mkdir(mode=0o700, parents=True, exist_ok=True)
    require(state.stat().st_uid == os.getuid() and not state.stat().st_mode & 0o077,
            "Channel state must be user-private")
    internal = state / "internal"
    internal.mkdir(parents=True, mode=0o700, exist_ok=True)
    require(not internal.is_symlink() and internal.stat().st_uid == os.getuid() and not internal.stat().st_mode & 0o077,
            "Internal state must be user-private")
    with os.fdopen(os.open(internal/".build.lock", os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600),"r+") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        work = internal/".work"
        checkout = hashlib.sha256(os.fsencode(repo) + bytes([0]) + branch.encode()).hexdigest()
        checkpoint = internal / (".frozen-" + checkout)
        retired = internal / ".retired-freeze"
        if retired.exists():
            require(retired.is_dir() and not retired.is_symlink(), "Invalid retired internal checkpoint")
            shutil.rmtree(retired)

        def forget_checkpoint():
            if checkpoint.exists():
                checkpoint.rename(retired)
                sync_directory(internal)
                shutil.rmtree(retired)

        recovering = checkpoint.exists() or checkpoint.is_symlink()
        if recovering:
            require(checkpoint.is_dir() and not checkpoint.is_symlink(), "Invalid internal checkpoint")
            require(all((checkpoint / name).is_file() and not (checkpoint / name).is_symlink()
                        for name in ("stage.json", "inputs.json", "source.tar")), "Invalid internal checkpoint files")
            stage = receipt(checkpoint / "stage.json")
            require(stage and stage.get("checkout") == str(repo) and stage.get("branch") == branch,
                    "Internal checkpoint belongs to a different checkout")
            inputs = receipt(checkpoint / "inputs.json")
            require(isinstance(inputs, dict) and source_id(inputs) == stage["candidate"],
                    "Internal checkpoint inventory changed")
            require(sha(checkpoint / "source.tar") == stage["sourceTarSha256"],
                    "Interrupted internal candidate's frozen source archive changed")
        else:
            inputs = source_archive.inventory(repo)
        if work.exists():
            require(work.is_dir() and not work.is_symlink(), "Invalid abandoned internal build directory")
            shutil.rmtree(work)
        candidate = source_id(inputs)
        folder = internal/candidate
        latest_path, failure_path = internal/"latest.json", internal/"last-failure.json"
        latest = receipt(latest_path)
        if folder.exists():
            existing = receipt(folder/"candidate.json")
            verify_stored(folder, existing)
            if latest and existing["versionCode"] < latest["versionCode"]:
                require(isinstance(latest.get("candidate"), str) and HASH.fullmatch(latest["candidate"]),
                        "Invalid latest internal candidate ID")
                latest_folder = internal / latest["candidate"]
                require(receipt(latest_folder / "candidate.json") == latest, "Latest internal receipt differs")
                verify_stored(latest_folder, latest)
                forget_checkpoint()
                return latest  # reverting the working tree cannot downgrade the internal Android channel
            if latest != existing:
                atomic_json(latest_path, existing)  # resume an interrupted pointer switch
            forget_checkpoint()
            return existing
        failure = receipt(failure_path) or {}
        work.mkdir(mode=0o700)
        frontend_evidence = None
        run_receipt = None
        entered_build = False
        try:
            publish = work/"publish"
            publish.mkdir(mode=0o700)
            snapshot = work/"source"
            archive = publish/"source.tar"
            source_identity = {}
            with (timing.phase("source.archive", parent="internal") if timing else nullcontext()):
                if recovering:
                    shutil.copyfile(checkpoint / "source.tar", archive)
                    source_hash = stage["sourceTarSha256"]
                    source_identity = {key: stage.get(key) for key in ("head", "dirty")}
                else:
                    source_identity = source_archive.worktree_identity(repo)
                    source_archive.write_source_archive(repo, archive, inputs)
                    source_archive.require_worktree_identity(repo, source_identity)
                    source_hash = sha(archive)
                    staged = work / "checkpoint"
                    staged.mkdir(mode=0o700)
                    shutil.copyfile(archive, staged / "source.tar")
                    with (staged / "source.tar").open("rb") as frozen:
                        os.fsync(frozen.fileno())
                    atomic_json(staged / "inputs.json", inputs)
                    stage = {"candidate":candidate, "sourceTarSha256":source_hash, "checkout":str(repo),
                             "branch":branch, "firstWorkerPid":os.getpid(), "attempt":0,
                             "head":source_identity["head"], "dirty":source_identity["dirty"]}
                trusted_branch(repo)
                runs = internal / "build-runs" / candidate
                runs.mkdir(mode=0o700, parents=True, exist_ok=True)
                if recovering and stage.get("runId"):
                    previous = stage["runId"]
                    require(re.fullmatch(r"[0-9]+-[0-9]+", previous), "Invalid checkpoint run ID")
                    atomic_json(runs / previous / "run.json",
                                {**stage, "outcome":"interrupted", "exitCode":None,
                                 "interruptionObservedAt":int(time.time())})
                run_id = f"{time.time_ns()}-{os.getpid()}"
                run_dir = runs / run_id
                run_dir.mkdir(mode=0o700)
                run_receipt = run_dir / "run.json"
                log_path = run_dir / "gradle.log"
                log_path.touch(mode=0o600)
                # Old callers can still tail last-build.log; each attempt keeps its own inode.
                os.link(log_path, work / "log-link")
                os.replace(work / "log-link", internal / "last-build.log")
                stage.update(workerPid=os.getpid(), workerIdentity=worker_identity(os.getpid()),
                             attempt=stage["attempt"]+1, phase="unpack", startedAt=int(time.time()),
                             outcome="running", exitCode=None, runId=run_id, log=str(log_path),
                             unit=os.environ.get("REDUCTION_RELEASE_UNIT"), host=os.uname().nodename,
                             runReceipt=str(run_receipt))
                atomic_json(run_receipt, stage)
                atomic_json((checkpoint if recovering else staged) / "stage.json", stage)
                if not recovering:
                    staged.rename(checkpoint)
                    sync_directory(internal)

            def phase(name):
                stage["phase"] = name
                atomic_json(checkpoint / "stage.json", stage)
                atomic_json(run_receipt, stage)

            snapshot.mkdir()
            with (timing.phase("source.unpack", parent="internal") if timing else nullcontext()):
                source_archive.unpack_source(archive, snapshot, source_hash)
            version, base_code = version_properties(snapshot)
            entered_build = True
            previous_code = max((receipt(p/"candidate.json")["versionCode"] for p in internal.iterdir()
                                 if HASH.fullmatch(p.name) and p.is_dir()), default=0)
            code = max(base_code, previous_code + 1)
            require(0 < code <= 2_100_000_000, "Android internal versionCode exhausted")
            sealed_inputs = {name: record[0] for name, record in inputs.items()}
            phase("materialize")
            with (timing.phase("source.materialize", parent="internal") if timing else nullcontext()):
                sealed_inputs.update(materialize_inputs(snapshot, repo))
            env = build_environment(work, internal)
            with (timing.phase("gradle", parent="internal") if timing else nullcontext()):
                phase("gradle")
                if timing is None:
                    with log_path.open("w", encoding="utf-8") as log:
                        gradle(snapshot, version, code, env, log)
                else:
                    gradle(snapshot, version, code, env, log_path, timing=timing)
            apk = source_layout(snapshot).apk(snapshot, "internal")
            distribution = source_layout(snapshot).distribution(snapshot)
            jar = distribution/"lib/desktop.jar"
            phase("platformVerification")
            with (timing.phase("android.desktop.verify", parent="internal") if timing else nullcontext()):
                source = verify_android_desktop(snapshot, apk, jar, version, code, env, sealed_inputs)
            phase("frontend")
            attempts_dir = internal / "frontend-evidence" / candidate
            attempts_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
            attempt = Path(tempfile.mkdtemp(prefix=time.strftime("%Y%m%dT%H%M%SZ-", time.gmtime()), dir=attempts_dir))
            frontend_evidence = attempt / "journey"
            frontend_evidence.mkdir(mode=0o700)
            with (timing.phase("frontend.verify", parent="internal") if timing else nullcontext()):
                if timing is None:
                    frontend_report_sha, quick_report_sha = verify_frontend(snapshot, distribution, frontend_evidence, env)
                else:
                    frontend_report_sha, quick_report_sha = verify_frontend(snapshot, distribution, frontend_evidence, env, timing=timing)
            phase("windows")
            from windows_candidate import build_windows
            output = work/"windows"
            output.mkdir()
            with (timing.phase("windows.build", parent="internal") if timing else nullcontext()):
                windows = Path(build_windows(snapshot, distribution, output, version, "internal", source_version=source)).resolve()
            require(windows.is_relative_to(output) and windows.is_file() and windows.suffix.lower() == ".zip",
                    "Unexpected Windows candidate output")
            for name, (expected, _) in inputs.items():
                require(not (snapshot/name).is_symlink() and sha(snapshot/name) == expected,
                        f"Frozen input was modified by a build step: {name}")
            jar_hash = sha(jar)
            verify_zip(windows, source, jar_hash, version)
            require(verify_quick_report(frontend_evidence.with_name("ui-regression")) == quick_report_sha,
                    "Quick UI report changed during the candidate build")
            proof = output/"windows-receipt.json"
            result = {"windowsReceiptSha256":sha(proof),"candidate":candidate,"versionName":version,"versionCode":code,"sourceVersion":source,
                      "verificationSchema":3, "frontendEvidence":frontend_evidence.relative_to(internal).as_posix(),
                      "frontendReportSha256":frontend_report_sha,
                      "uiRegressionEvidence":frontend_evidence.with_name("ui-regression").relative_to(internal).as_posix(),
                      "uiRegressionReportSha256":quick_report_sha,
                      "sourceTarSha256":sha(publish/"source.tar"),"branch":branch,"desktopJarSha256":jar_hash,
                      "android":{"name":f"Reduction-internal-{version}-{code}.apk","sha256":sha(apk)},
                      "windows":{"name":windows.name,"sha256":sha(windows)}}
            if source_identity.get("head") is not None:
                result["head"] = source_identity["head"]
            if source_identity.get("dirty") is not None:
                result["dirty"] = source_identity["dirty"]
            shutil.move(apk, publish/result["android"]["name"])
            shutil.move(windows, publish/result["windows"]["name"])
            shutil.move(proof, publish/"windows-receipt.json")
            require(result["sourceTarSha256"] == source_hash, "Frozen archive changed during internal build")
            phase("seal")
            result["buildRun"] = run_receipt.relative_to(internal).as_posix()
            atomic_json(publish/"candidate.json", result)
            for entry in publish.iterdir():
                entry.chmod(0o400)
                with entry.open("rb") as sealed:
                    os.fsync(sealed.fileno())
            sync_directory(publish)
            os.rename(publish, folder)
            sync_directory(internal)
            atomic_json(latest_path, result)
            failure_path.unlink(missing_ok=True)
            atomic_json(run_receipt, {**stage, "outcome":"completed", "exitCode":0,
                                      "completedAt":int(time.time()), "candidateReceipt":str(folder / "candidate.json")})
            forget_checkpoint()
            return result
        except Exception as error:
            attempts = failure.get("attempts", 0) + 1 if failure.get("candidate") == candidate else 1
            failure_record = {"candidate":candidate,"attempts":attempts,
                              "error":f"Subprocess exited {error.returncode}" if isinstance(error, subprocess.CalledProcessError) else str(error)[:500]}
            if frontend_evidence is not None:
                attempt = frontend_evidence.parent
                if (frontend_evidence / "report.json").is_file():
                    failure_record["frontendEvidence"] = frontend_evidence.relative_to(internal).as_posix()
                if (attempt / "ui-regression").is_dir():
                    failure_record["uiRegressionEvidence"] = (attempt / "ui-regression").relative_to(internal).as_posix()
                if (attempt / "npm.log").is_file():
                    failure_record["frontendLog"] = (attempt / "npm.log").relative_to(internal).as_posix()
            atomic_json(failure_path, failure_record)
            if run_receipt is not None:
                atomic_json(run_receipt, {**stage, "outcome":"failed", "exitCode":getattr(error,"returncode",None),
                                          "completedAt":int(time.time()), "failureReceipt":str(failure_path)})
            if not folder.exists() and (not recovering or entered_build):
                forget_checkpoint()  # Preserve a recovered checkpoint if rebuilding hasn't begun.
            raise
        finally:
            shutil.rmtree(work)

