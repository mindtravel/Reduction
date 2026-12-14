"""Build a private internal candidate from a stable, dirty development worktree (WSL/Linux)."""
import fcntl
import hashlib
import json
import os
from datetime import datetime, timezone
from pathlib import Path, PurePosixPath
import platform
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import threading
import time
from contextlib import nullcontext
from zipfile import ZipFile

from android_transport import require, sha
import build_once
import dependency_preparation
import installed_http_check
from requirements import windows_environment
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
QUICK_UI_MANIFEST = Path(__file__).resolve().parents[2] / "dev/checks/integration/ui-stages.json"


def quick_stage_manifest(path=QUICK_UI_MANIFEST):
    """The one quick UI stage list; the pipeline and this verifier both read it."""
    path = Path(path)
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as error:
        raise ValueError("Cannot read quick UI stage list {}: {}".format(path, error)) from error
    versions = data.get("versions") if isinstance(data, dict) else None
    legacy = data.get("legacy") if isinstance(data, dict) else None
    current = data.get("current") if isinstance(data, dict) else None
    require(type(current) is int and isinstance(versions, dict) and isinstance(legacy, list)
            and all(type(number) is int for number in legacy)
            and str(current) in versions and {str(number) for number in legacy} <= set(versions)
            and all(isinstance(rows, list) and rows and len(set(rows)) == len(rows)
                    and all(isinstance(stage, str) and stage for stage in rows)
                    for rows in versions.values()),
            "Invalid quick UI stage list: " + str(path))
    return data


RANK = {"unpack": 0, "materialize": 1, "gradle": 2, "platformVerification": 3,
        "frontend": 4, "windows": 5, "seal": 6}
RESUME_FIELDS = {
    "unpack": ("versionName", "versionCode"),
    "materialize": ("versionName", "versionCode", "sealedInputs"),
    "gradle": ("versionName", "versionCode", "sealedInputs"),
    "platformVerification": ("versionName", "versionCode", "sealedInputs", "androidSource"),
    "frontend": ("versionName", "versionCode", "sealedInputs", "androidSource",
                 "frontendReportSha256", "uiRegressionReportSha256", "frontendEvidence"),
    "windows": ("versionName", "versionCode", "sealedInputs", "androidSource",
                "frontendReportSha256", "uiRegressionReportSha256", "frontendEvidence",
                "windowsName", "desktopJarSha256"),
    "seal": ("versionName", "versionCode", "sealedInputs", "androidSource",
             "frontendReportSha256", "uiRegressionReportSha256", "frontendEvidence",
             "windowsName", "desktopJarSha256"),
}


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
            "REDUCTION_WINDOWS_JAVA", "REDUCTION_WINDOWS_JAVA_HOME", "REDUCTION_TEST_CADDY",
            "XDG_RUNTIME_DIR", "DBUS_SESSION_BUS_ADDRESS")
    env = {k: os.environ[k] for k in keys if k in os.environ}
    env.update(windows_environment(env))
    env.update(REDUCTION_DATA_DIR=str(work / "data"), REDUCTION_CONFIG_DIR=str(work / "config"),
               REDUCTION_ROOT=str(work / "source"), ANDROID_USER_HOME=str(internal / ".android-user"),
               XDG_CONFIG_HOME=str(work / "xdg-config"), XDG_DATA_HOME=str(work / "xdg-data"))
    env.update(NPM_CONFIG_USERCONFIG=os.devnull, GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1")
    return env


GATE_SCHEMA = 1
GATE_TASK = ":verifyRelease"
# The gate reads these through build_environment(). Work-directory variables are
# deliberately absent: they change on every attempt and never enter the source.
GATE_ENVIRONMENT_KEYS = (
    "PATH", "HOME", "LANG", "LC_ALL", "JAVA_HOME", "ANDROID_HOME", "ANDROID_SDK_ROOT",
    "GRADLE_USER_HOME", "GRADLE", "PYTHON", "NODE", "TMPDIR", "WSL_DISTRO_NAME",
    "SystemRoot", "USERPROFILE", "APPDATA", "LOCALAPPDATA",
)
GATE_WRAPPERS = ("dev/build/gradle/wrapper/gradle-wrapper.properties",
                 "gradle/wrapper/gradle-wrapper.properties")


def _command_version(command, env):
    result = subprocess.run(command, env=env, stdin=subprocess.DEVNULL,
                            capture_output=True, text=True)
    if result.returncode != 0:
        raise ValueError("Cannot measure " + " ".join(str(part) for part in command))
    return (result.stdout + result.stderr).strip()


def _java_version(env):
    executable = str(Path(env["JAVA_HOME"]) / "bin/java") if env.get("JAVA_HOME") else shutil.which("java")
    if not executable:
        raise ValueError("java is unavailable")
    return {"executable": executable, "version": _command_version([executable, "-version"], env)}


def _node_version(env):
    executable = env.get("NODE") or shutil.which("node")
    if not executable:
        raise ValueError("node is unavailable")
    return {"executable": executable, "version": _command_version([executable, "--version"], env)}


def _python_version(env):
    executable = env.get("PYTHON") or sys.executable
    if not executable:
        raise ValueError("python is unavailable")
    return {"executable": executable, "version": _command_version([executable, "--version"], env)}


def _android_sdk(env):
    for candidate in dict.fromkeys(value for value in
                                   (env.get("ANDROID_HOME"), env.get("ANDROID_SDK_ROOT")) if value):
        path = Path(candidate)
        if not path.is_dir():
            continue
        tools = path / "build-tools"
        platforms = path / "platforms"
        if not tools.is_dir() and not platforms.is_dir():
            continue
        return {"path": str(path.resolve()),
                "buildTools": sorted(child.name for child in tools.iterdir() if child.is_dir())
                if tools.is_dir() else [],
                "platforms": sorted(child.name for child in platforms.iterdir() if child.is_dir())
                if platforms.is_dir() else []}
    raise ValueError("Android SDK is unavailable")


def _gradle_wrapper(snapshot):
    for relative in GATE_WRAPPERS:
        path = Path(snapshot) / relative
        if path.is_file():
            values = {key.strip(): value.strip() for key, _, value in
                      (line.partition("=") for line in path.read_text(encoding="utf-8").splitlines())}
            url = values.get("distributionUrl", "").replace("\\:", ":")
            if not url:
                raise ValueError("Gradle wrapper distribution URL is missing")
            return {"properties": relative, "distributionUrl": url, "propertiesSha256": sha(path)}
    raise ValueError("Gradle wrapper is unavailable")


def _environment_values(env):
    return {key: env[key] if key in env else os.environ.get(key) for key in GATE_ENVIRONMENT_KEYS}


def gate_fingerprint(snapshot, env, sealed_inputs):
    """Measure everything that changes the :verifyRelease result but not the frozen source.

    Returns ``{"fingerprint": ..., "inputs": ...}``. Any input this host cannot measure
    makes the fingerprint unavailable, so the receipt is neither read nor written.
    """
    try:
        inputs = {
            "platform": {"system": platform.system(), "release": platform.release(),
                         "machine": platform.machine()},
            "java": _java_version(env),
            "gradleWrapper": _gradle_wrapper(snapshot),
            "androidSdk": _android_sdk(env),
            "node": _node_version(env),
            "python": _python_version(env),
            "modelInputs": {name: digest for name, digest in sorted(sealed_inputs.items())
                            if name in source_archive.MODEL_INPUTS},
            "environment": _environment_values(env),
        }
    except (OSError, ValueError, subprocess.SubprocessError):
        return None
    encoded = json.dumps(inputs, sort_keys=True, ensure_ascii=False, separators=(",", ":")).encode()
    return {"fingerprint": hashlib.sha256(encoded).hexdigest(), "inputs": inputs}


def gate_root(state):
    return Path(state).parent / "gates"


def gate_receipt_path(state, candidate, fingerprint):
    return gate_root(state) / candidate / (fingerprint + ".json")


def passed_gate_receipt(path, candidate, fingerprint):
    try:
        record = json.loads(Path(path).read_bytes())
    except (OSError, ValueError):
        return None
    if (isinstance(record, dict) and record.get("schema") == GATE_SCHEMA
            and record.get("candidate") == candidate and record.get("fingerprint") == fingerprint
            and record.get("status") == "passed" and record.get("task") == GATE_TASK):
        return record
    return None


def write_gate_receipt(path, candidate, identity, source_identity, source_hash, duration, log_path):
    path = Path(path)
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    os.chmod(path.parent, 0o700)
    record = {"schema": GATE_SCHEMA, "candidate": candidate, "fingerprint": identity["fingerprint"],
              "status": "passed", "task": GATE_TASK,
              "at": datetime.now(timezone.utc).isoformat(),
              "durationSeconds": round(duration, 3),
              "sourceIdentity": {**source_identity, "sourceTarSha256": source_hash},
              "log": str(log_path), "inputs": identity["inputs"]}
    atomic_json(path, record)
    return record


def gradle(snapshot, version, code, env, log, timing=None, verify_gate=True):
    command = shlex.split(os.environ.get("GRADLE", "")) or ["bash", str(snapshot / "gradlew")]
    command = [str(snapshot / "gradlew") if Path(arg).name == "gradlew" else arg for arg in command]
    args = ["--console=plain", "--continue", f"-PappVersionName={version}", f"-PappVersionCode={code}", "-PupdateManifestUrl="]
    if verify_gate:
        args.append(GATE_TASK)
    args.extend([source_layout(snapshot).android_task + ":assembleInternal",
                 source_layout(snapshot).windows_task + ":installDist"])
    try:
        if timing is None:
            subprocess.run([*command, *args], cwd=snapshot, env=env, check=True, stdout=log, stderr=subprocess.STDOUT)
        else:
            log_path = Path(log) if isinstance(log, (str, os.PathLike)) else Path(log.name)
            timing.subprocess("gradle", [*command, *args], parent="internal", cwd=snapshot, env=env,
                              stdout_path=log_path, stderr_path=log_path)
    except subprocess.CalledProcessError:
        print_gate_summary(gate_summary(snapshot))
        raise


def gate_summary(snapshot):
    path = Path(snapshot) / "build/reports/verify-release/summary.json"
    try:
        record = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None
    return record if isinstance(record, dict) else None


def print_gate_summary(record):
    if not record:
        return
    failed = record.get("failed") if isinstance(record.get("failed"), list) else []
    not_run = record.get("notRun") if isinstance(record.get("notRun"), list) else []
    print("gate summary: {} passed, {} failed, {} not run".format(
        record.get("passed", 0), len(failed), len(not_run)), flush=True)
    for row in failed:
        print("FAILED {}: {}".format(row.get("task"), row.get("message", "")), flush=True)
    for row in not_run:
        print("NOT RUN {}: {}".format(row.get("task"), row.get("reason", "")), flush=True)


def verify_quick_report(evidence, *, allow_legacy=False, manifest_path=None):
    path = evidence / "report.json"
    require(path.is_file() and path.resolve() == path, "Missing or linked quick UI report")
    raw = path.read_bytes()
    report = json.loads(raw)
    data = quick_stage_manifest(manifest_path or QUICK_UI_MANIFEST)
    versions = data["versions"]
    legacy = {str(number) for number in data["legacy"]}
    # Legacy mode is only for already sealed schema-2 candidates. New builds must prove the current matrix.
    allowed = legacy if allow_legacy else set(versions) - legacy
    require(isinstance(report, dict) and type(report.get("schema")) is int
            and str(report["schema"]) in allowed
            and report.get("mode") == "quick" and report.get("status") == "passed",
            "Expected a passing quick UI report")
    stages = report.get("stages")
    required = versions[str(report["schema"])]
    require(isinstance(stages, list) and len(stages) == len(required)
            and all(isinstance(step, dict) and step.get("id") in required
                    and step.get("status") == "passed" for step in stages)
            and {step["id"] for step in stages} == set(required),
            "Quick UI report must contain all required passing stages")
    return hashlib.sha256(raw).hexdigest()


FRONTEND_PLATFORM_NOT_RUN = "not-run: Windows Java required"


def quick_ui_command(evidence):
    """The release quick UI regression; the gate and the internal stage both call it."""
    return ["npm", "run", "test:ui", "--prefix", "dev/checks", "--", "--quick", "--output", str(evidence)]


class FrontendNotRun(RuntimeError):
    """The Windows desktop host cannot start here, so the journey was not run."""

    def __init__(self, reason, receipt):
        super().__init__(reason)
        self.reason = reason
        self.receipt = receipt


def windows_java(env):
    """Return the Windows Java executable that runs the shipped desktop host.

    The frontend journey exercises the Windows distribution, so it needs a Windows
    JVM. On WSL the configured home is a Windows path; its ``bin/java.exe`` is
    addressed through the mounted path. A native Windows host uses the path directly.
    """
    def mounted(value):
        if platform.system() != "Windows" and re.match(r"^[A-Za-z]:[\\/]", value) and shutil.which("wslpath"):
            try:
                return subprocess.run(["wslpath", "-u", value], check=True, capture_output=True,
                                      text=True).stdout.strip()
            except (OSError, subprocess.CalledProcessError):
                return ""
        return value

    explicit = str(env.get("REDUCTION_WINDOWS_JAVA") or "").strip()
    if explicit:
        return mounted(explicit)
    home = str(env.get("REDUCTION_WINDOWS_JAVA_HOME") or "").strip()
    if not home:
        # On native Windows the build shell's JDK is already a Windows JVM.
        if platform.system() == "Windows" and env.get("JAVA_HOME"):
            return str(Path(env["JAVA_HOME"]) / "bin" / "java.exe")
        return ""
    return mounted(str(Path(home) / "bin" / "java.exe"))


def windows_java_runs(java):
    if not java:
        return False
    executable = java if "/" in java or "\\" in java else shutil.which(java)
    if not executable or not Path(executable).is_file():
        return False
    try:
        return subprocess.run([executable, "-version"], check=True, capture_output=True, timeout=60).returncode == 0
    except (OSError, subprocess.SubprocessError):
        return False


def frontend_platform_reason(env):
    """Return the recorded reason the Windows desktop host cannot run, or None.

    The shipped host is the Windows distribution. It must start under a Windows Java,
    so this records not-run unless one is configured and actually runnable.
    """
    if not windows_java_runs(windows_java(env)):
        return FRONTEND_PLATFORM_NOT_RUN
    return None


def verify_frontend(snapshot, distribution, evidence, env, timing=None):
    desktop_jar = distribution / "lib/desktop.jar"
    jar_sha = sha(desktop_jar)
    java = windows_java(env)
    frontend_env = {**env, "REDUCTION_WEB_ASSETS": str(snapshot / "build/generated/webAssets"),
                    "REDUCTION_TEST_LIBRARY": str(distribution / "lib"),
                    "REDUCTION_WINDOWS_JAVA": java, "REDUCTION_TEST_JAVA": java,
                    "REDUCTION_UI_EVIDENCE": str(evidence),
                    "CHROME_PATH": os.environ.get("CHROME_PATH") or "/usr/bin/google-chrome"}
    reason = frontend_platform_reason(frontend_env)
    if reason:
        # Decide the platform condition here instead of letting the host die in its catch
        # block. The receipt names the missing host and the candidate is not sealed.
        receipt = evidence.parent / "frontend-platform.json"
        receipt.write_text(json.dumps({
            "schema": 1, "status": "not-run", "reason": reason, "host": "isolated-desktop",
            "desktopJarSha256": jar_sha,
            "platform": {"system": platform.system(), "release": platform.release()}}, indent=2,
            sort_keys=True) + "\n", encoding="utf-8")
        raise FrontendNotRun(reason, receipt)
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
            run(quick_ui_command(quick_evidence), "npm.ui", append=True)
            quick_sha = verify_quick_report(quick_evidence)
            installed_http_check.run(snapshot, distribution, evidence, java, env=frontend_env,
                                     timing=timing, log_path=npm_log)
    require(sha(desktop_jar) == jar_sha, "Frontend run modified the frozen desktop JAR")
    return verify_frontend_report(evidence, jar_sha, require_schema=3), quick_sha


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


def verify_zip(archive, source, jar_hash, version, channel="internal"):
    with ZipFile(archive) as z:
        names = z.namelist()
        for name in ("bundle/release-manifest.json", "bundle/lib/desktop.jar", "bundle/release-id.txt"):
            require(names.count(name) == 1, f"Missing or duplicate Windows entry: {name}")
        meta = json.loads(z.read("bundle/release-manifest.json"))
        release = z.read("bundle/release-id.txt").decode().strip()
        require(meta["schema"] == 2 and meta["sourceVersion"] == source and meta["channel"] == channel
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
    build_once.verify_stored(folder, entry)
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


RESUME_PREFIX = ".resume-"
RESUME_DIGITS = 16


def resume_name(candidate):
    """Folder that keeps a failed build's frozen source for the next attempt.

    Windows tools read this source through a \\\\wsl.localhost path and stop at 260 characters,
    so the folder carries a prefix of the candidate; stage.json inside holds the full value
    and is what a resume is checked against.
    """
    return RESUME_PREFIX + candidate[:RESUME_DIGITS]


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


def recoverable_checkpoint(checkpoint, live_inputs, stage):
    """Whether an interrupted checkpoint still froze the source now in the worktree.

    Recovery only continues the exact candidate the checkpoint recorded. An intact
    checkpoint whose candidate no longer matches live_inputs belongs to an older
    worktree, so this returns False and the caller forgets it and freezes the current
    source instead. Damage still fails closed here rather than being forgotten.
    """
    require(checkpoint.is_dir() and not checkpoint.is_symlink(), "Invalid internal checkpoint")
    require(all((checkpoint / name).is_file() and not (checkpoint / name).is_symlink()
                for name in ("stage.json", "inputs.json", "source.tar")), "Invalid internal checkpoint files")
    inputs = receipt(checkpoint / "inputs.json")
    require(isinstance(inputs, dict) and source_id(inputs) == stage["candidate"],
            "Internal checkpoint inventory changed")
    require(sha(checkpoint / "source.tar") == stage["sourceTarSha256"],
            "Interrupted internal candidate's frozen source archive changed")
    return source_id(live_inputs) == stage["candidate"]


def build_internal(repo: Path, state: Path, timing=None, reuse_gate=True):
    reuse_gate = reuse_gate and not os.environ.get("REDUCTION_NO_GATE_REUSE")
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
        retired_resume = internal / ".retired-resume"
        if retired.exists():
            require(retired.is_dir() and not retired.is_symlink(), "Invalid retired internal checkpoint")
            shutil.rmtree(retired)
        if retired_resume.exists():
            require(retired_resume.is_dir() and not retired_resume.is_symlink(), "Invalid retired resume directory")
            shutil.rmtree(retired_resume)

        def forget_checkpoint():
            if checkpoint.exists():
                checkpoint.rename(retired)
                sync_directory(internal)
                shutil.rmtree(retired)

        def retire_resume(path):
            require(path.is_dir() and not path.is_symlink(), "Invalid resumable internal build directory")
            path.rename(retired_resume)
            sync_directory(internal)
            shutil.rmtree(retired_resume)

        recovering = checkpoint.exists() or checkpoint.is_symlink()
        if recovering:
            require(checkpoint.is_dir() and not checkpoint.is_symlink(), "Invalid internal checkpoint")
            stage = receipt(checkpoint / "stage.json")
            require(stage and stage.get("checkout") == str(repo) and stage.get("branch") == branch,
                    "Internal checkpoint belongs to a different checkout")
            live_inputs = source_archive.inventory(repo)
            if recoverable_checkpoint(checkpoint, live_inputs, stage):
                inputs = receipt(checkpoint / "inputs.json")
            else:
                # The checkpoint froze an older worktree. Continuing it would build,
                # verify and seal bytes that no longer match the current source.
                print("checkpoint 属于旧源码，已放弃；按当前工作树重新冻结", flush=True)
                forget_checkpoint()
                recovering = False
                inputs = live_inputs
        else:
            inputs = source_archive.inventory(repo)
        candidate = source_id(inputs)
        folder = internal/candidate
        latest_path, failure_path = internal/"latest.json", internal/"last-failure.json"
        resume_dir = internal / resume_name(candidate)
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
                if resume_dir.exists() or resume_dir.is_symlink():
                    retire_resume(resume_dir)
                return latest  # reverting the working tree cannot downgrade the internal Android channel
            if latest != existing:
                atomic_json(latest_path, existing)  # resume an interrupted pointer switch
            forget_checkpoint()
            if resume_dir.exists() or resume_dir.is_symlink():
                retire_resume(resume_dir)
            return existing
        failure = receipt(failure_path) or {}

        resuming, resume_phase = False, None
        if resume_dir.exists() or resume_dir.is_symlink():
            require(resume_dir.is_dir() and not resume_dir.is_symlink(), "Invalid resumable internal build directory")
            item = receipt(resume_dir / "stage.json")
            resume_archive = resume_dir / "publish" / "source.tar"
            if not (isinstance(item, dict) and item.get("candidate") == candidate):
                # A resume folder may only continue the candidate the live inventory names.
                retire_resume(resume_dir)
            elif (item.get("checkout") == str(repo)
                    and item.get("branch") == branch
                    and item.get("phase") in RANK
                    and all(name in item for name in RESUME_FIELDS[item["phase"]])
                    and isinstance(item.get("sourceTarSha256"), str)
                    and HASH.fullmatch(item["sourceTarSha256"])
                    and resume_archive.is_file() and not resume_archive.is_symlink()
                    and sha(resume_archive) == item["sourceTarSha256"]):
                resuming, work, stage, resume_phase = True, resume_dir, item, item["phase"]
            else:
                retire_resume(resume_dir)
        if resuming:
            publish = work / "publish"
            require(publish.is_dir() and not publish.is_symlink(), "Invalid resumable internal build directory")
        else:
            if work.exists() or work.is_symlink():
                require(work.is_dir() and not work.is_symlink(), "Invalid abandoned internal build directory")
                shutil.rmtree(work)
            work = internal/".work"
            work.mkdir(mode=0o700)
            publish = work/"publish"
            publish.mkdir(mode=0o700)
        frontend_evidence = None
        run_receipt = None
        entered_build = False
        preserve_work = False
        try:
            snapshot = work/"source"
            archive = publish/"source.tar"
            source_identity = {}
            with (timing.phase("source.archive", parent="internal") if timing else nullcontext()):
                if resuming:
                    source_hash = stage["sourceTarSha256"]
                    source_identity = {key: stage.get(key) for key in ("head", "dirty")}
                    require(sha(archive) == source_hash, "Resumable source archive changed")
                elif recovering:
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
                if not resuming and recovering and stage.get("runId"):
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
                             attempt=stage["attempt"]+1,
                             phase=stage["phase"] if resuming else "archive",
                             startedAt=int(time.time()), outcome="running", exitCode=None, runId=run_id,
                             log=str(log_path), unit=os.environ.get("REDUCTION_RELEASE_UNIT"),
                             host=os.uname().nodename, runReceipt=str(run_receipt))
                if resuming:
                    stage["resumePhase"] = resume_phase
                atomic_json(run_receipt, stage)
                if resuming:
                    atomic_json(work / "stage.json", stage)
                else:
                    target = checkpoint if recovering else staged
                    atomic_json(target / "stage.json", stage)
                    atomic_json(work / "stage.json", stage)
                    if not recovering:
                        staged.rename(checkpoint)
                        sync_directory(internal)

            def write_stage():
                if checkpoint.is_dir():
                    atomic_json(checkpoint / "stage.json", stage)
                atomic_json(work / "stage.json", stage)
                atomic_json(run_receipt, stage)

            def phase(name, **outputs):
                require(name in RANK, "Unknown internal build phase")
                stage.update(outputs)
                stage["phase"] = name
                write_stage()

            def run(name):
                return resume_phase is None or RANK[name] > RANK[resume_phase]

            if run("unpack"):
                snapshot.mkdir()
                with (timing.phase("source.unpack", parent="internal") if timing else nullcontext()):
                    source_archive.unpack_source(archive, snapshot, source_hash)
                version, base_code = version_properties(snapshot)
                entered_build = True
                previous_code = max((receipt(p/"candidate.json")["versionCode"] for p in internal.iterdir()
                                     if HASH.fullmatch(p.name) and p.is_dir()), default=0)
                code = max(base_code, previous_code + 1)
                require(0 < code <= 2_100_000_000, "Android internal versionCode exhausted")
                phase("unpack", versionName=version, versionCode=code)
            else:
                entered_build = True
                version, code = stage["versionName"], stage["versionCode"]
            env = build_environment(work, internal)
            if run("materialize"):
                sealed_inputs = {name: record[0] for name, record in inputs.items()}
                with (timing.phase("source.materialize", parent="internal") if timing else nullcontext()):
                    sealed_inputs.update(materialize_inputs(snapshot, repo))
                phase("materialize", sealedInputs=sealed_inputs)
            else:
                sealed_inputs = dict(stage["sealedInputs"])
            if run("gradle"):
                gate_identity = gate_fingerprint(snapshot, env, sealed_inputs)
                gate_path = (gate_receipt_path(state, candidate, gate_identity["fingerprint"])
                             if gate_identity is not None else None)
                reused = bool(reuse_gate and gate_path is not None
                              and passed_gate_receipt(gate_path, candidate, gate_identity["fingerprint"]))
                if reused:
                    stage["gateReused"] = str(gate_path)
                else:
                    stage.pop("gateReused", None)
                write_stage()
                gate_started = time.monotonic()
                with (timing.phase("gradle", parent="internal") if timing else nullcontext()):
                    if timing is None:
                        with log_path.open("w", encoding="utf-8") as log:
                            gradle(snapshot, version, code, env, log, verify_gate=not reused)
                    else:
                        gradle(snapshot, version, code, env, log_path, timing=timing, verify_gate=not reused)
                if not reused and gate_identity is not None:
                    write_gate_receipt(gate_path, candidate, gate_identity, source_identity,
                                       source_hash, time.monotonic() - gate_started, log_path)
                phase("gradle")
            apk = source_layout(snapshot).apk(snapshot, "internal")
            distribution = source_layout(snapshot).distribution(snapshot)
            desktop_distribution = build_once.retain_distribution(publish, distribution, candidate)
            jar = distribution/"lib/desktop.jar"
            if run("platformVerification"):
                with (timing.phase("android.desktop.verify", parent="internal") if timing else nullcontext()):
                    source = verify_android_desktop(snapshot, apk, jar, version, code, env, sealed_inputs)
                phase("platformVerification", androidSource=source)
            else:
                source = stage["androidSource"]
            need_frontend, need_windows = run("frontend"), run("windows")
            parallel = need_frontend and need_windows
            frontend_result, windows_result = {}, {}

            def do_frontend():
                attempts_dir = internal / "frontend-evidence" / candidate
                attempts_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
                attempt = Path(tempfile.mkdtemp(prefix=time.strftime("%Y%m%dT%H%M%SZ-", time.gmtime()), dir=attempts_dir))
                evidence = attempt / "journey"
                evidence.mkdir(mode=0o700)
                frontend_result["evidence"] = evidence
                try:
                    with (timing.phase("frontend.verify", parent="internal") if timing else nullcontext()):
                        if parallel:
                            # Windows packaging is another child tree that this journal has not
                            # registered. Keep command-level timing on the serial path and
                            # record the parallel stage as one wall-clock phase instead.
                            frontend_result["report"] = verify_frontend(snapshot, distribution, evidence, env)
                        elif timing is None:
                            frontend_result["report"] = verify_frontend(snapshot, distribution, evidence, env)
                        else:
                            frontend_result["report"] = verify_frontend(snapshot, distribution, evidence, env,
                                                                        timing=timing)
                except BaseException as error:
                    frontend_result["error"] = error

            def do_windows():
                from windows_candidate import build_windows
                output = work/"windows"
                if output.exists() or output.is_symlink():
                    require(output.is_dir() and not output.is_symlink(), "Invalid internal Windows output directory")
                    shutil.rmtree(output)
                output.mkdir()
                windows_result["output"] = output
                try:
                    with (timing.phase("windows.build", parent="internal") if timing else nullcontext()):
                        windows_result["package"] = Path(build_windows(
                            snapshot, distribution, output, version, "internal", source_version=source)).resolve()
                except BaseException as error:
                    windows_result["error"] = error

            workers = [threading.Thread(target=target, name="internal-" + name)
                       for name, target, needed in (("frontend", do_frontend, need_frontend),
                                                    ("windows", do_windows, need_windows)) if needed]
            for worker in workers:
                worker.start()
            for worker in workers:
                worker.join()

            if need_frontend:
                frontend_evidence = frontend_result["evidence"]
                if "error" in frontend_result:
                    raise frontend_result["error"]
                frontend_report_sha, quick_report_sha = frontend_result["report"]
                phase("frontend", frontendReportSha256=frontend_report_sha,
                      uiRegressionReportSha256=quick_report_sha,
                      frontendEvidence=frontend_evidence.relative_to(internal).as_posix())
            else:
                frontend_report_sha = stage["frontendReportSha256"]
                quick_report_sha = stage["uiRegressionReportSha256"]
                relative = PurePosixPath(stage["frontendEvidence"])
                require(not relative.is_absolute() and ".." not in relative.parts and str(relative) == stage["frontendEvidence"],
                        "Invalid resumable frontend evidence path")
                frontend_evidence = internal / relative
                require(frontend_evidence.is_dir() and not frontend_evidence.is_symlink()
                        and frontend_evidence.resolve().is_relative_to(internal.resolve()),
                        "Missing resumable frontend evidence")
            android_target = publish / f"Reduction-internal-{version}-{code}.apk"
            windows_target = publish / "windows.zip"

            def relocate(source, target):
                if source.exists():
                    shutil.move(source, target)
                else:
                    require(target.is_file() and not target.is_symlink(),
                            f"Missing resumed candidate artifact: {target.name}")

            if need_windows:
                if "error" in windows_result:
                    raise windows_result["error"]
                windows = windows_result["package"]
                output = windows_result["output"]
                require(windows.is_relative_to(output) and windows.is_file() and windows.suffix.lower() == ".zip",
                        "Unexpected Windows candidate output")
                jar_hash = sha(jar)
                verify_zip(windows, source, jar_hash, version)
                proof = output/"windows-receipt.json"
                android_target = publish / f"Reduction-internal-{version}-{code}.apk"
                windows_target = publish / windows.name
                relocate(apk, android_target)
                relocate(windows, windows_target)
                relocate(proof, publish/"windows-receipt.json")
                phase("windows", windowsName=windows_target.name, desktopJarSha256=jar_hash)
            else:
                windows_target = publish / stage["windowsName"]
                jar_hash = stage["desktopJarSha256"]
                require(windows_target.is_file() and not windows_target.is_symlink(),
                        "Missing resumable Windows package")
                require(sha(jar) == jar_hash, "Frontend run modified the frozen desktop JAR")
                verify_zip(windows_target, source, jar_hash, version)
            for name, (expected, _) in inputs.items():
                require(not (snapshot/name).is_symlink() and sha(snapshot/name) == expected,
                        f"Frozen input was modified by a build step: {name}")
            proof = publish/"windows-receipt.json"
            require(proof.is_file() and not proof.is_symlink(), "Missing Windows verification receipt")
            require(android_target.is_file() and not android_target.is_symlink(), "Missing Android candidate")
            require(verify_quick_report(frontend_evidence.with_name("ui-regression")) == quick_report_sha,
                    "Quick UI report changed during the candidate build")
            result = {"windowsReceiptSha256":sha(proof),"candidate":candidate,"versionName":version,"versionCode":code,"sourceVersion":source,
                      "gate":{"task":":verifyRelease","outcome":"passed"},
                      "verificationSchema":3, "frontendEvidence":frontend_evidence.relative_to(internal).as_posix(),
                      "frontendReportSha256":frontend_report_sha,
                      "uiRegressionEvidence":frontend_evidence.with_name("ui-regression").relative_to(internal).as_posix(),
                      "uiRegressionReportSha256":quick_report_sha,
                      "sourceTarSha256":sha(publish/"source.tar"),"branch":branch,"desktopJarSha256":jar_hash,
                      "desktopDistribution":desktop_distribution,
                      "android":{"name":android_target.name,"sha256":sha(android_target)},
                      "windows":{"name":windows_target.name,"sha256":sha(windows_target)}}
            if source_identity.get("head") is not None:
                result["head"] = source_identity["head"]
            if source_identity.get("dirty") is not None:
                result["dirty"] = source_identity["dirty"]
            if "gateReused" in stage:
                result["gateReused"] = stage["gateReused"]
            require(result["sourceTarSha256"] == source_hash, "Frozen archive changed during internal build")
            result["buildRun"] = run_receipt.relative_to(internal).as_posix()
            atomic_json(publish/"candidate.json", result)
            for entry in publish.iterdir():
                entry.chmod(0o400)
                with entry.open("rb") as sealed:
                    os.fsync(sealed.fileno())
            sync_directory(publish)
            os.rename(publish, folder)
            sync_directory(internal)
            phase("seal")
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
                if isinstance(error, FrontendNotRun) and error.receipt.is_file():
                    failure_record["frontend"] = {
                        **json.loads(error.receipt.read_text(encoding="utf-8")),
                        "receipt": error.receipt.relative_to(internal).as_posix()}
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
            if stage is not None:
                atomic_json(work / "stage.json", stage)
            target = internal / resume_name(candidate)
            if work == target:
                sync_directory(internal)
                preserve_work = True
            elif work.exists() or work.is_symlink():
                require(work.is_dir() and not work.is_symlink(), "Invalid internal build directory")
                if target.exists() or target.is_symlink():
                    retire_resume(target)
                work.rename(target)
                sync_directory(internal)
                preserve_work = True
            if not folder.exists() and (not recovering or entered_build):
                forget_checkpoint()  # Preserve a recovered checkpoint if rebuilding hasn't begun.
            raise
        finally:
            if not preserve_work and (work.exists() or work.is_symlink()):
                shutil.rmtree(work)

