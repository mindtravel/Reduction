#!/usr/bin/env python3
"""Build and seal a locally signed Android release for the phone update directory."""
import argparse
import contextlib
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
from zipfile import BadZipFile, ZipFile
from xml.etree import ElementTree as ET

from android_transport import assets, parse_android_update_manifest, parse_manifest, require, sha
from source_layout import STANDARD

ROOT = Path(__file__).resolve().parents[2]
DIST = ROOT / "dist"
STATE = Path(os.environ.get("REDUCTION_ANDROID_RELEASE_STATE") or
             (Path.home() / ".local/state/reduction/android-release")).expanduser().resolve()
VERSION = re.compile(r"[0-9]+\.[0-9]+\.[0-9]+")
DEEPSEEK_AUTH_FILE = "REDUCTION_TEST_DEEPSEEK_AUTH_FILE"
GATE_TASK = ":verifyRelease"


def save(path, data):
    payload = data if isinstance(data, bytes) else (json.dumps(data, ensure_ascii=False, indent=2) + "\n").encode()
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    fd, name = tempfile.mkstemp(dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(payload)
            f.flush()
            os.fsync(f.fileno())
        if path.exists():
            os.chmod(name, path.stat().st_mode & 0o777)
        else:
            os.chmod(name, 0o600)
        os.replace(name, path)
    finally:
        Path(name).unlink(missing_ok=True)


def read(path):
    return json.loads(path.read_bytes()) if path.exists() else None


def require_gate_receipt(path, candidate):
    """Prove this frozen source already passed the internal gate before rebuilding a channel."""
    path = Path(path)
    require(path.is_file() and not path.is_symlink(), f"Missing internal gate receipt: {path}")
    receipt = read(path)
    require(isinstance(receipt, dict), f"Invalid internal gate receipt: {path}")
    require(not receipt.get("quick"),
            "This is a quick candidate built without the release gate; "
            "run release.sh ship CHANNEL VERSION to build a sealed candidate")
    require(receipt.get("candidate") == candidate,
            f"Internal gate receipt belongs to candidate {receipt.get('candidate')}, not {candidate}")
    archive = path.parent / "source.tar"
    require(archive.is_file() and not archive.is_symlink()
            and sha(archive) == receipt.get("sourceTarSha256"),
            "Internal gate source archive does not match its receipt")
    explicit = receipt.get("gate")
    require(not (isinstance(explicit, dict) and explicit.get("outcome") == "not-run"),
            "The internal gate receipt says the release gate was not run; "
            "run release.sh ship CHANNEL VERSION to build a sealed candidate")
    recorded = (isinstance(explicit, dict) and explicit.get("task") == GATE_TASK
                and explicit.get("outcome") == "passed")
    legacy = (re.fullmatch(r"[0-9a-f]{64}", str(receipt.get("windowsReceiptSha256", ""))) is not None
              and re.fullmatch(r"[0-9a-f]{64}", str(receipt.get("desktopJarSha256", ""))) is not None
              and isinstance(receipt.get("android"), dict) and isinstance(receipt.get("windows"), dict))
    require(recorded or legacy,
            "Internal gate receipt does not record a passed :verifyRelease outcome; rebuild the candidate")
    return receipt


@contextlib.contextmanager
def locked(path):
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("a+b") as f:
        try:
            fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise ValueError("已有发布正在执行")
        yield


def gradle(args, m, extra_env=None):
    command = shlex.split(os.environ["GRADLE"])
    env = {**os.environ, **(extra_env or {})}
    env.pop("DEEPSEEK_API_KEY", None)
    env.pop(DEEPSEEK_AUTH_FILE, None)
    subprocess.run([*command, "--console=plain", "-PappVersionName=" + m["versionName"],
                    "-PappVersionCode=" + str(m["versionCode"]), "-PupdateManifestUrl=", *args],
                   cwd=ROOT, env=env, check=True)


# The one test the release runs by name while sealing. test_android_channels proves it exists.
PATCH_CHECK_CLASS = "UpdateFlowTest"
PATCH_CHECK_TEST = "verifiedReleaseFilesApplyToTheInstalledApk"
PATCH_CHECK_SOURCE = "platform/android/test/update/UpdateFlowTest.kt"


def compiled_patch_check(old, folder, m):
    if not m.get("patch"):
        return
    name = PATCH_CHECK_TEST
    gradle([f"{STANDARD.android_task}:testBetaUnitTest", "--rerun", "--tests",
            "*" + PATCH_CHECK_CLASS + "." + name], m,
           {"REDUCTION_INSTALLED_APK": str(old), "REDUCTION_RELEASE_FILES": str(folder)})
    files = list((ROOT / STANDARD.android / "build/test-results/testBetaUnitTest").glob("TEST-*" + PATCH_CHECK_CLASS + ".xml"))
    cases = [c for f in files for c in ET.parse(f).getroot().findall("testcase") if c.get("name") == name]
    require(len(cases) == 1 and not list(cases[0]), "Android patch verification was skipped or failed")


def tool(name):
    root = Path(os.environ["ANDROID_HOME"]) / "build-tools"
    versions = sorted((p for p in root.iterdir() if re.fullmatch(r"[0-9.]+", p.name) and (p / name).is_file()),
                      key=lambda p: tuple(map(int, p.name.split("."))))
    require(versions, f"Android build tools missing: {name}")
    return str(versions[-1] / name)


def signer(apk):
    out = subprocess.check_output([tool("apksigner"), "verify", "--print-certs", str(apk)], text=True)
    cert = re.findall(r"(?m)^Signer #\d+ certificate SHA-256 digest:\s*([a-f0-9]{64})$", out)
    require(len(cert) == 1, f"Expected one release certificate on {apk.name}")
    return cert[0]


def apk_identity(apk, m, cert):
    actual = subprocess.check_output([tool("aapt"), "dump", "badging", str(apk)], text=True)
    line = actual.splitlines()[0]
    require("name='com.mindtravel.deepseekassistant.beta'" in line
            and f"versionName='{m['versionName']}'" in line and f"versionCode='{m['versionCode']}'" in line,
            "APK package/version differs from manifest")
    require(signer(apk) == cert, "APK signing certificate differs from trusted baseline")


def embedded_source(apk):
    with ZipFile(apk) as archive:
        data = archive.read("reduction-source-manifest.txt")
        digest = hashlib.sha256(data).hexdigest()
        require(archive.read("reduction-source-version.txt").decode().strip() == digest,
                "Signed source manifest digest differs")
    for line in data.decode().splitlines():
        expected, name = line.split("  ", 1)
        path = (ROOT / name).resolve()
        require(path.is_relative_to(ROOT) and sha(path) == expected, f"Fixed build input changed: {name}")
    return digest


def prepare(channel, version, code, output, baseline=None, gate_receipt=None, reuse_distribution=False):
    """Build a private, immutable input for the desktop install stage."""
    require(VERSION.fullmatch(version) and type(code) is int and code > 0, "Invalid candidate version")
    require(gate_receipt is not None, "Prepare requires the internal candidate gate receipt")
    gate = require_gate_receipt(gate_receipt, Path(gate_receipt).parent.name)
    output = output.resolve()
    require(not output.is_relative_to(DIST.resolve()) and not output.is_relative_to(STATE.resolve()),
            "Candidate output must be separate from release artifacts and live transaction state")
    require(not output.exists() or (output.is_dir() and not any(output.iterdir())),
            "Use a new or empty private output directory")
    output.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    pin = os.environ.get("REDUCTION_ANDROID_CERT_SHA256", "").lower()
    baseline_hash = None
    desired = dict(versionName=version, versionCode=code)
    with locked(ROOT / ".gradle/.android-prepare.lock"), tempfile.TemporaryDirectory(dir=output.parent) as temp:
        work = Path(temp)
        stage = work / "candidate"
        stage.mkdir(mode=0o700)
        old = None
        if baseline is not None:
            raw = (baseline / "manifest.json").read_bytes()
            live = parse_manifest(raw)
            require(code > live["versionCode"] and tuple(map(int, version.split("."))) >
                    tuple(map(int, live["versionName"].split("."))), "Candidate must increase both version and code")
            baseline_hash = hashlib.sha256(raw).hexdigest()
            old = work / live["apk"]
            shutil.copyfile(baseline / live["apk"], old)
            require(sha(old) == live["sha256"], "Baseline APK SHA-256 mismatch")
            pin = pin or signer(old)
            apk_identity(old, live, pin)
        require(re.fullmatch(r"[0-9a-f]{64}", pin), "Configure the trusted Android signing certificate")
        tasks = [f"{STANDARD.android_task}:assembleBeta"]
        if not reuse_distribution:
            tasks = [STANDARD.windows_task + ":installDist", *tasks,
                     STANDARD.android_task + ":testBetaUnitTest", STANDARD.android_task + ":lintBeta"]
        gradle(tasks, desired)
        apk = stage / f"Reduction-v{version}.apk"
        shutil.copyfile(STANDARD.apk(ROOT, "beta"), apk)
        apk_identity(apk, desired, pin)
        source = embedded_source(apk)
        require(gate.get("sourceVersion") == source,
                "Built source identity differs from the internal gate receipt")
        digest = sha(apk)
        manifest = dict(**desired, apk=apk.name, sha256=digest)
        if old is not None:
            subprocess.run([sys.executable, str(ROOT / "dev/release/make_update.py"), "--from", str(old),
                            "--from-code", str(live["versionCode"]), "--to", str(apk), "--to-code", str(code),
                            "--to-name", version], check=True)
            manifest = parse_manifest((stage / "manifest.json").read_bytes())
            require(manifest["sha256"] == digest and manifest["patch"]["fromVersionCode"] == live["versionCode"]
                    and manifest["versionCode"] == code and manifest["versionName"] == version,
                    "Generated patch does not match the candidate")
        manifest.update(channel=channel, sourceVersion=source)
        save(stage / "manifest.json", manifest)
        save(stage / "SHA256SUMS.txt", "".join(f"{h}  {n}\n" for n, h in assets(manifest)).encode())
        if old is not None:
            compiled_patch_check(old, stage, manifest)
        receipt = dict(schema=1, channel=channel, **desired, sourceVersion=source,
                       apkSha256=digest, signingCertificate=pin, manifestSha256=sha(stage / "manifest.json"),
                       baselineManifestSha256=baseline_hash)
        save(stage / "android-receipt.json", receipt)
        stage.rename(output)
    print(f"Prepared private {channel} Android {version} ({code}) in {output}", flush=True)
    return receipt


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", nargs="?", default="prepare")
    parser.add_argument("--channel", choices=("beta",))
    parser.add_argument("--version")
    parser.add_argument("--code", type=int)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--baseline", type=Path)
    parser.add_argument("--gate-receipt", type=Path)
    parser.add_argument("--reuse-desktop-distribution", action="store_true")
    args = parser.parse_args()
    require(args.action == "prepare", "Only local preparation is supported")
    require(args.channel and args.version and args.code and args.output and args.gate_receipt,
            "prepare requires --channel, --version, --code, --output and --gate-receipt")
    return prepare(args.channel, args.version, args.code, args.output, args.baseline,
                   args.gate_receipt, args.reuse_desktop_distribution)


if __name__ == "__main__":
    try:
        main()
    except (KeyError, OSError, ValueError, BadZipFile, subprocess.CalledProcessError) as error:
        print("Android release failed:", error, file=sys.stderr)
        sys.exit(1)
