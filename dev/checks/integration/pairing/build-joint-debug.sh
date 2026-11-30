#!/usr/bin/env bash
# Build only. Arguments are WSL paths. No ADB commands are issued.
set -euo pipefail
exec python3 - "$0" "$@" <<'PY'
import argparse
import fcntl
import hashlib
import json
import os
import pathlib
import re
import shutil
import subprocess
import tempfile
import time
import zipfile
from collections import Counter

Path = pathlib.Path
parser = argparse.ArgumentParser(
    description="Build same-source Android debug/test APKs and a desktop lib in a new directory.",
    epilog="JAVA_HOME (JDK 17), ANDROID_SDK_ROOT, and GRADLE_BIN can select local build tools. "
           "REDUCTION_PREVIEW_STATE selects private WSL state. "
           "On first use REDUCTION_PREVIEW_DEBUG_KEY_SEED can supply an existing Android Debug keystore.")
parser.add_argument("script", help=argparse.SUPPRESS)
parser.add_argument("output", type=Path, help="new artifact directory, outside the source tree")
parser.add_argument("worktree", type=Path, nargs="?", help="defaults to the repo containing this script")
args = parser.parse_args()
source = (args.worktree or next(parent for parent in Path(args.script).resolve().parents
    if (parent / 'settings.gradle.kts').is_file() and any((parent / name).is_file()
        for name in ('dev/release/version.properties', 'version.properties')))).resolve(strict=True)
output = args.output.resolve()
state = Path(os.environ.get("REDUCTION_PREVIEW_STATE",
    Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache")) / "reduction-joint-debug")).resolve()
sdk = Path(os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME") or Path.home() / "android-sdk").resolve()
java_candidates = [Path("/usr/lib/jvm/java-17-openjdk-amd64"), Path.home() / "tools/jdk-17.0.2"]
java_default = next((p for p in java_candidates if (p / "bin/java").is_file()), java_candidates[0])
java = Path(os.environ.get("JAVA_HOME") or java_default).resolve()
default_gradle = Path.home() / "tools/gradle-8.9/bin/gradle"

def need(condition, message):
    if not condition:
        raise ValueError(message)

need(hasattr(hashlib, "file_digest"), "Python 3.11 or newer is required.")
need((java / "bin/java").is_file() and (sdk / "build-tools").is_dir(), "Set JAVA_HOME and ANDROID_SDK_ROOT.")
version = subprocess.run([str(java / "bin/java"), "-version"], capture_output=True, text=True, check=True)
need('version "17.' in version.stderr + version.stdout, "JDK 17 is required.")
need(not state.is_relative_to(Path("/mnt")) and not state.is_relative_to(source),
     "Build state must be private WSL storage outside the source tree.")
need(not output.exists() and not output.is_relative_to(source) and not output.is_relative_to(state),
     "Choose a new output directory outside the source and build state.")

os.umask(0o077)
state.mkdir(parents=True, exist_ok=True)
output.parent.mkdir(parents=True, exist_ok=True)
lock = (state / "build.lock").open("a+b")
until = time.monotonic() + 60
while True:
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        break
    except BlockingIOError:
        if time.monotonic() >= until:
            raise RuntimeError("The preview build state is occupied.")
        time.sleep(.25)

mirror, android_user = state / "source", state / "android-user"
marker = state / "managed-v1"
if not marker.exists():
    need(not mirror.exists() and not android_user.exists(), "Refusing unknown build state.")
    marker.touch()
for directory in (mirror, android_user):
    directory.mkdir(exist_ok=True)
    need(directory.resolve() == directory, "Linked build state is not supported.")

stage = Path(tempfile.mkdtemp(prefix=".joint-debug-", dir=output.parent))
print("Build diagnostics:", stage, flush=True)

def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()

def debug_signing():
    key = android_user / "debug.keystore"
    seed = os.environ.get("REDUCTION_PREVIEW_DEBUG_KEY_SEED")
    if not seed:
        return
    seed = Path(seed).resolve(strict=True)
    subprocess.run([str(java / "bin/keytool"), "-list", "-keystore", str(seed),
                    "-storepass", "android", "-alias", "androiddebugkey"], stdout=subprocess.DEVNULL, check=True)
    if key.exists():
        need(digest(seed) == digest(key), "The preview state already has a different debug key.")
    else:
        shutil.copyfile(seed, key)
        key.chmod(0o600)

roots = {"platform", "runtime", "data", "logging", "plugin", "docs"}
dev_inputs = {"build", "checks", "fixtures", "release"}
top = {"build.gradle.kts", "settings.gradle.kts", "gradle.properties", "gradlew", "gradlew.bat",
       "README.md", "README.en.md", "LICENSE"}
build_tools = {"dev/build/build-skins.mjs", "dev/build/build-android-launcher.mjs", "dev/build/build-document-catalog.mjs",
               "dev/build/release-settings.mjs", "dev/checks/plugin/skill/check-role-docs.mjs", "dev/release/build-windows-package.ps1",
               "dev/release/build-windows-shell.ps1", "dev/release/bundle_windows_cards.py"}
excluded_dirs = {".git", ".gradle", ".kotlin", ".idea", "build", "dist", "dev/verification", "node_modules", "__pycache__", "keystore"}
excluded_types = {".jks", ".keystore", ".p12", ".pfx", ".key", ".pem", ".sqlite", ".sqlite3", ".db", ".log", ".apk", ".aab"}
excluded_names = {"local.properties", "local.env", ".env", "keystore.properties", "secrets.properties"}

def accepted(rel):
    return (not rel.is_absolute() and ".." not in rel.parts and
            (rel.parts[0] in roots or rel.as_posix() in top | build_tools or
             (len(rel.parts) > 2 and rel.parts[0] == "dev" and rel.parts[1] in dev_inputs)) and
            not (set(rel.parts[2:-1] if rel.parts[:2] == ("dev", "build") else rel.parts[:-1]) & excluded_dirs) and
            rel.suffix.lower() not in excluded_types and rel.name.lower() not in excluded_names and
            not any(word in rel.name.lower() for word in ("credential", "secret", "signingpassword")))

def worktree_files():
    encoded = subprocess.check_output(["git", "-C", str(source), "ls-files", "-c", "-o", "--exclude-standard", "-z"])
    files = {Path(os.fsdecode(name)) for name in encoded.split(b"\0") if name}
    # Offline model assets are intentionally ignored by Git.
    files.add(Path("platform/android/libs/sherpa-onnx-arm64.aar"))
    for model in ("kws", "kws-en", "vad"):
        directory = source / "platform/android/resources/assets" / model
        if directory.is_dir():
            files.update(p.relative_to(source) for p in directory.rglob("*"))
    return {p for p in files if accepted(p) and (source / p).is_file() and
            not (source / p).is_symlink() and (source / p).resolve().is_relative_to(source)}

class SnapshotChanged(RuntimeError):
    pass


def copy_snapshot():
    files = worktree_files()
    need(Path("platform/android/libs/sherpa-onnx-arm64.aar") in files,
         "Missing offline model AAR; prepare it in the worktree with dev/build/models/fetch-models.sh.")
    inventory = {}
    for relative in sorted(files):
        original, target = source / relative, mirror / relative
        need(target.resolve().is_relative_to(mirror), "A copied path escaped the build mirror.")
        expected = digest(original)
        if not target.exists() or digest(target) != expected:
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(original, target)
            if digest(target) != expected:
                raise SnapshotChanged(f"File changed while copying: {relative}")
        inventory[relative.as_posix()] = expected
    changes = worktree_files() ^ files
    if changes:
        raise SnapshotChanged(f"Input paths changed: {', '.join(map(str, sorted(changes)[:6]))}")
    for relative, sha in inventory.items():
        if digest(source / relative) != sha:
            raise SnapshotChanged(f"Input changed: {relative}")
    # Include files from failed snapshots when removing stale mirrored inputs.
    for directory, subdirs, names in os.walk(mirror):
        subdirs[:] = [name for name in subdirs if name not in excluded_dirs]
        for name in names:
            stale = Path(directory) / name
            relative = stale.relative_to(mirror)
            if accepted(relative) and relative not in files:
                need(stale.resolve().is_relative_to(mirror), "A stale path escaped the build mirror.")
                stale.unlink()
    return inventory


def freeze():
    for attempt in range(1, 4):
        try:
            inventory = copy_snapshot()
            break
        except (SnapshotChanged, FileNotFoundError) as error:
            print(f"Snapshot {attempt}/3: {error}", flush=True)
            if attempt == 3:
                raise
    (mirror / "local.properties").write_text(f"sdk.dir={sdk}\n")
    inventory_file = state / "mirrored-sources.json"
    pending = inventory_file.with_suffix(".new")
    pending.write_text(json.dumps(inventory, indent=2, sort_keys=True) + "\n")
    pending.replace(inventory_file)
    return inventory

def embedded_trace(path):
    with zipfile.ZipFile(path) as archive:
        manifest = archive.read("reduction-source-manifest.txt")
        version = archive.read("reduction-source-version.txt").decode("ascii").strip()
    need(hashlib.sha256(manifest).hexdigest() == version, f"Invalid embedded source identity in {path.name}.")
    return version, manifest

def verify(inventory, env):
    app = mirror / "platform/android/build/outputs/apk/debug/app-debug.apk"
    test = mirror / "platform/android/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
    library = mirror / "platform/windows/build/install/reduction/lib"
    source_version, trace = embedded_trace(app)
    need((source_version, trace) == embedded_trace(library / "desktop.jar"), "Android and desktop source identities differ.")
    for line in trace.decode().splitlines():
        expected, relative = line.split("  ", 1)
        need(inventory.get(relative) == expected, f"Build input differs from mirror: {relative}")

    with zipfile.ZipFile(app) as apk, zipfile.ZipFile(library / "media.jar") as media:
        apk_entries = set(apk.namelist())
        # AAPT may shorten the resource paths in the APK. Match their contents.
        raw_wavs = Counter((info.file_size, hashlib.sha256(apk.read(info)).hexdigest())
                           for info in apk.infolist()
                           if info.filename.startswith("res/") and info.filename.endswith(".wav"))
        for name in ("ack_done.wav", "ack_hum.wav", "cue_failed.wav",
                     "cue_no_network.wav", "cue_not_heard.wav", "cue_retrying.wav"):
            expected = inventory[f"plugin/standard/voice/resources/android/raw/{name}"]
            need(name not in apk_entries, f"Duplicate classpath cue in Android APK: {name}")
            desktop_cue = media.read(name)
            need(hashlib.sha256(desktop_cue).hexdigest() == expected, f"Desktop cue differs from source: {name}")
            need(raw_wavs[len(desktop_cue), expected] == 1, f"Expected one Android raw resource for {name}")

    signers = [p for p in (sdk / "build-tools").glob("*/lib/apksigner.jar")
               if re.fullmatch(r"\d+\.\d+\.\d+", p.parent.parent.name)]
    need(signers, "Android SDK apksigner.jar is missing.")
    signer = max(signers, key=lambda p: tuple(map(int, p.parent.parent.name.split("."))))
    build_tools = signer.parent.parent
    aapt = build_tools / "aapt"
    use_aapt2 = not aapt.is_file()
    if use_aapt2:
        aapt = build_tools / "aapt2"

    def inspect(apk, instrumented=False):
        output_text = subprocess.check_output([str(aapt), "dump", "badging", str(apk)], env=env, text=True)
        package = re.search(r"^package: name='([^']+)' versionCode='(\d*)'", output_text, re.M)
        need(package and (instrumented or package.group(2)), f"Missing package metadata: {apk.name}")
        signed = subprocess.check_output([str(java / "bin/java"), "-jar", str(signer), "verify",
                                          "--print-certs", str(apk)], env=env, text=True)
        certificates = sorted(set(re.findall(r"certificate SHA-256 digest: ([0-9a-f]{64})", signed)))
        need(certificates, f"No signer: {apk.name}")
        info = {"package": package.group(1), "versionCode": int(package.group(2)) if package.group(2) else None,
                "certificateSha256": certificates}
        if instrumented:
            xml_args = ["--file", "AndroidManifest.xml", str(apk)] if use_aapt2 else [str(apk), "AndroidManifest.xml"]
            manifest = subprocess.check_output([str(aapt), "dump", "xmltree", *xml_args], env=env, text=True)
            node = re.search(r"^( +)E: instrumentation\b[^\n]*\n((?:\1 +A:[^\n]*\n)+)", manifest, re.M)
            need(node, f"Missing instrumentation declaration: {apk.name}")
            attributes = dict(re.findall(r'android:(name|targetPackage)\(0x[0-9a-f]+\)="([^"]+)"', node.group(2)))
            need(attributes.keys() == {"name", "targetPackage"}, f"Incomplete instrumentation declaration: {apk.name}")
            info.update(runner=attributes["name"], targetPackage=attributes["targetPackage"])
        return info

    app_info, test_info = inspect(app), inspect(test, instrumented=True)
    certificate = subprocess.check_output([str(java / "bin/keytool"), "-exportcert", "-keystore",
                                           str(android_user / "debug.keystore"), "-storepass", "android",
                                           "-alias", "androiddebugkey"], env=env)
    need(app_info["package"].endswith(".debug") and test_info["package"] == app_info["package"] + ".test" and
         test_info["targetPackage"] == app_info["package"] and
         test_info["certificateSha256"] == app_info["certificateSha256"] == [hashlib.sha256(certificate).hexdigest()],
         "Debug app and test APK identity or signer differs from the preview keystore.")
    remembered = state / "debug-certificates.json"
    if remembered.exists():
        need(json.loads(remembered.read_text()) == app_info["certificateSha256"], "The preview debug certificate changed.")

    shipped = {}
    (stage / "android").mkdir()
    for apk, name, info in ((app, "app", app_info), (test, "test", test_info)):
        relative = f"android/{name}.apk"
        dest = stage / relative
        shutil.copy2(apk, dest)
        need(digest(dest) == digest(apk), f"APK copy changes bytes: {relative}")
        shipped[name] = {"path": relative, "sha256": digest(dest), **info}
    desktop_files = {}
    (stage / "desktop/lib").mkdir(parents=True)
    for item in sorted(library.iterdir()):
        need(item.is_file() and not item.is_symlink(), "Unexpected path in desktop distribution.")
        relative = f"desktop/lib/{item.name}"
        shutil.copy2(item, stage / relative)
        desktop_files[relative] = digest(stage / relative)
        need(desktop_files[relative] == digest(item), f"Desktop copy changes bytes: {relative}")
    if not remembered.exists():
        remembered.write_text(json.dumps(app_info["certificateSha256"]) + "\n")
    artifacts = {info["path"]: info["sha256"] for info in shipped.values()} | desktop_files
    return {"schema": 1, "status": "verified", "sourceVersion": source_version, "artifacts": artifacts, "android": shipped,
            "desktop": {"library": "desktop/lib", "jarSha256": desktop_files["desktop/lib/desktop.jar"], "files": desktop_files}}

try:
    debug_signing()
    inventory = freeze()
    env = dict(os.environ)
    for key in ("ANDROID_SERIAL", "ADB_SERVER_SOCKET"):
        env.pop(key, None)
    env.update(JAVA_HOME=str(java), ANDROID_HOME=str(sdk), ANDROID_SDK_ROOT=str(sdk), ANDROID_USER_HOME=str(android_user),
               REDUCTION_ANDROID_KEYSTORE_PROPERTIES=str(state / "no-release-signing.properties"),
               npm_config_offline="true",
               PATH=f"{java}/bin:" + env["PATH"])
    need(not Path(env["REDUCTION_ANDROID_KEYSTORE_PROPERTIES"]).exists(), "Unexpected release signing configuration.")
    gradle = env.get("GRADLE_BIN") or (str(default_gradle) if default_gradle.is_file() else None)
    executable = [gradle] if gradle else ["bash", str(mirror / "gradlew")]
    command = executable + ["--offline", "--no-daemon", "--console=plain", "--max-workers=2",
        "-Dorg.gradle.jvmargs=-Xmx1800m -XX:+UseSerialGC -Dfile.encoding=UTF-8", "-PupdateManifestUrl=",
        ":platform:android:assembleDebug", ":platform:android:assembleDebugAndroidTest", ":platform:windows:installDist"]
    log = stage / "build.log"
    with log.open("wb") as stream:
        built = subprocess.run(command, cwd=mirror, env=env, stdin=subprocess.DEVNULL, stdout=stream, stderr=subprocess.STDOUT)
    if built.returncode:
        print("\n".join(log.read_text(errors="replace").splitlines()[-30:]), flush=True)
        built.check_returncode()
    receipt = verify(inventory, env)
    (stage / "manifest.json").write_text(json.dumps(receipt, indent=2) + "\n")
    need(not output.exists(), "Output was created by a different process.")
    subprocess.run(["mv", "-T", "--no-clobber", "--", str(stage), str(output)], check=True)
    need(not stage.exists(), "An output directory collision blocked promotion.")
    print(f"Verified preview bundle: {output}/manifest.json")
except BaseException:
    (stage / "build-status.txt").write_text("failed\n")
    raise
PY
