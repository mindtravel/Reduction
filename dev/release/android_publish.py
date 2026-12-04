#!/usr/bin/env python3
"""Build, publish, verify and recover a local signed Android release."""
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

from android_transport import Transport, assets, channel_manifest_url, parse_android_update_manifest, parse_manifest, require, sha
from verify_windows_receipts import verify_windows_seal


from source_layout import source_layout, version_file

ROOT=Path(__file__).resolve().parents[2]
DIST=ROOT/"dist"
STATE=Path(os.environ.get("REDUCTION_ANDROID_RELEASE_STATE") or
           (Path.home()/".local/state/reduction/android-release")).expanduser().resolve()
PENDING=STATE/"request.json"
ACTIVE=STATE/"transaction.json"
LAST=STATE/"last.json"
UNIT="reduction-android-release.service"
VERSION=re.compile(r"[0-9]+\.[0-9]+\.[0-9]+")
DEEPSEEK_CONCURRENCY_RECEIPT = "superagent-deepseek-concurrency.json"
DEEPSEEK_LIVE_TASK = ":dev:checks:integration:desktop-windows:runSuperAgentDeepSeekConcurrency"
DEEPSEEK_AUTH_FILE = "REDUCTION_TEST_DEEPSEEK_AUTH_FILE"
GATE_TASK = ":verifyRelease"


def save(path,data):
    payload=data if isinstance(data,bytes) else (json.dumps(data,ensure_ascii=False,indent=2)+"\n").encode()
    path.parent.mkdir(mode=0o700,parents=True,exist_ok=True)
    fd,name=tempfile.mkstemp(dir=path.parent)
    try:
        with os.fdopen(fd,"wb") as f:
            f.write(payload); f.flush(); os.fsync(f.fileno())
        if path.exists():
            os.chmod(name,path.stat().st_mode & 0o777)
        else:
            os.chmod(name,0o600)
        os.replace(name,path)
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
    require(receipt.get("candidate") == candidate,
            f"Internal gate receipt belongs to candidate {receipt.get('candidate')}, not {candidate}")
    archive = path.parent / "source.tar"
    require(archive.is_file() and not archive.is_symlink()
            and sha(archive) == receipt.get("sourceTarSha256"),
            "Internal gate source archive does not match its receipt")
    explicit = receipt.get("gate")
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
    path.parent.mkdir(parents=True,exist_ok=True)
    with path.open("a+b") as f:
        try:
            fcntl.flock(f,fcntl.LOCK_EX|fcntl.LOCK_NB)
        except BlockingIOError:
            raise ValueError("已有发布正在执行")
        yield


def gradle(args,m,extra_env=None,manifest_url=None):
    command=shlex.split(os.environ["GRADLE"])
    env = {**os.environ, **(extra_env or {})}
    if args != [DEEPSEEK_LIVE_TASK]:
        env.pop("DEEPSEEK_API_KEY", None)
        env.pop(DEEPSEEK_AUTH_FILE, None)
    elif env.get(DEEPSEEK_AUTH_FILE, "").strip():
        env.pop("DEEPSEEK_API_KEY", None)
    subprocess.run([*command,"--console=plain","-PappVersionName="+m["versionName"],
                    "-PappVersionCode="+str(m["versionCode"]),
                    "-PupdateManifestUrl="+(manifest_url if manifest_url is not None else os.environ["REDUCTION_UPDATE_MANIFEST"]),*args],
                   cwd=ROOT,env=env,check=True)


def tests_passed():
    reports=list((ROOT/source_layout(ROOT).android/"build/test-results/testReleaseUnitTest").glob("TEST-*.xml"))
    suites=[ET.parse(p).getroot() for p in reports]
    counts={k:sum(int(s.get(k,0)) for s in suites) for k in ("dev", "checks", "tests", "skipped", "errors","failures")}
    require(counts["tests"]>counts["skipped"] and counts["errors"]==counts["failures"]==0,
            f"Release unit tests: {counts}")
    lint=ET.parse(ROOT/source_layout(ROOT).android/"build/reports/lint-results-release.xml").getroot()
    require(not [i for i in lint.findall("issue") if i.get("severity") in ("Fatal","Error")],"Release lint errors")
    print("Release tests:",counts,"lint errors: 0",flush=True)


def compiled_patch_check(old,folder,m,manifest_url=None):
    if not m.get("patch"):
        return
    name="verifiedReleaseFilesApplyToTheInstalledApk"
    variant = {"beta": "Beta", "trial": "Trial"}.get(m.get("channel"), "Release")
    gradle([f"{source_layout(ROOT).android_task}:test{variant}UnitTest","--rerun","--tests","*UpdateFlowTest."+name],m,
           {"REDUCTION_INSTALLED_APK":str(old),"REDUCTION_RELEASE_FILES":str(folder)}, manifest_url=manifest_url)
    files=list((ROOT/source_layout(ROOT).android/f"build/test-results/test{variant}UnitTest").glob("TEST-*UpdateFlowTest.xml"))
    cases=[c for f in files for c in ET.parse(f).getroot().findall("testcase") if c.get("name")==name]
    require(len(cases)==1 and not list(cases[0]),"Android patch verification was skipped or failed")


def tool(name):
    root=Path(os.environ["ANDROID_HOME"])/"build-tools"
    versions=sorted((p for p in root.iterdir() if re.fullmatch(r"[0-9.]+",p.name) and (p/name).is_file()),
                    key=lambda p:tuple(map(int,p.name.split("."))))
    require(versions,f"Android build tools missing: {name}")
    return str(versions[-1]/name)


def signer(apk):
    out=subprocess.check_output([tool("apksigner"),"verify","--print-certs",str(apk)],text=True)
    cert=re.findall(r"(?m)^Signer #\d+ certificate SHA-256 digest:\s*([a-f0-9]{64})$",out)
    require(len(cert)==1,f"Expected one release certificate on {apk.name}")
    return cert[0]


def apk_identity(apk,m,cert,channel="stable"):
    actual=subprocess.check_output([tool("aapt"),"dump","badging",str(apk)],text=True)
    line=actual.splitlines()[0]
    require(channel in ("beta", "stable", "trial"), "Invalid public Android application identity")
    package = "com.mindtravel.deepseekassistant" + (
        "." + channel if channel in ("beta", "trial") else "")
    require(f"name='{package}'" in line
            and f"versionName='{m['versionName']}'" in line and f"versionCode='{m['versionCode']}'" in line,
            "APK package/version differs from manifest")
    require(signer(apk)==cert,"APK signing certificate differs from trusted baseline")


def embedded_channel(apk):
    """Read the field used by Android's UpdateController from the signed DEX."""
    descriptor = b"Lcom/mindtravel/reduction/BuildConfig;"
    field = re.compile(rb"(?m)^\s*name\s*: 'UPDATE_MANIFEST_URL'\s*\n"
                       rb"\s*type\s*: 'Ljava/lang/String;'\s*\n\s*access\s*: [^\n]+\n"
                       rb'\s*value\s*: "([^"\r\n]*)"')
    matches = []
    with ZipFile(apk) as archive, tempfile.TemporaryDirectory() as folder:
        for name in archive.namelist():
            if not re.fullmatch(r"classes(?:[0-9]+)?\.dex", name):
                continue
            data = archive.read(name)
            if descriptor not in data:
                continue
            dex = Path(folder)/name
            dex.write_bytes(data)
            dump = subprocess.check_output([tool("dexdump"), "-e", str(dex)])
            for block in dump.split(b"\nClass #"):
                if b"Class descriptor  : '" + descriptor + b"'" in block:
                    matches.extend(field.findall(block))
    require(len(matches) == 1, "Expected one signed Android update channel")
    return matches[0].decode("utf-8")


def embedded_source(apk):
    with ZipFile(apk) as archive:
        data = archive.read("reduction-source-manifest.txt")
        digest = hashlib.sha256(data).hexdigest()
        require(archive.read("reduction-source-version.txt").decode().strip() == digest,
                "Signed source manifest digest differs")
    for line in data.decode().splitlines():
        expected, name = line.split("  ", 1)
        path = (ROOT/name).resolve()
        require(path.is_relative_to(ROOT) and sha(path) == expected, f"Fixed build input changed: {name}")
    return digest


def prepare(channel, version, code, output, baseline=None, gate_receipt=None):
    """Build a private, immutable input for the separately approved two-platform promotion."""
    url = channel_manifest_url(channel)
    require(VERSION.fullmatch(version) and type(code) is int and code > 0, "Invalid candidate version")
    require(baseline is not None or channel in ("beta", "trial"),
            "Stable preparation requires its HTTPS baseline")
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
    with locked(ROOT/".gradle/.android-prepare.lock"), tempfile.TemporaryDirectory(dir=output.parent) as temp:
        work = Path(temp)
        stage = work/"candidate"
        stage.mkdir(mode=0o700)
        old = None
        if baseline is not None:
            raw = (baseline/"manifest.json").read_bytes()
            live = parse_manifest(raw)
            android_wire = "channel" not in live and "manifestUrl" not in live
            if android_wire:
                parse_android_update_manifest(raw)
            require(android_wire or (live.get("channel") == channel and live.get("manifestUrl") == url),
                    "Baseline belongs to another channel")
            require(code > live["versionCode"] and tuple(map(int, version.split("."))) >
                    tuple(map(int, live["versionName"].split("."))), "Candidate must increase both version and code")
            baseline_hash = hashlib.sha256(raw).hexdigest()
            old = work/live["apk"]
            shutil.copyfile(baseline/live["apk"], old)
            require(sha(old) == live["sha256"], "Baseline APK SHA-256 mismatch")
            pin = pin or signer(old)
            apk_identity(old, live, pin, channel)
            if android_wire and channel in ("beta", "trial"):
                require(embedded_channel(old) == url, "Baseline APK belongs to another channel")
        require(re.fullmatch(r"[0-9a-f]{64}", pin), "Configure the trusted Android signing certificate")
        variant = channel if channel in ("beta", "trial") else "release"
        layout = source_layout(ROOT)
        tasks = [layout.windows_task + ":installDist", f"{layout.android_task}:assemble{variant.capitalize()}"]
        if channel in ("beta", "trial"):
            tasks.extend([layout.android_task + f":test{variant.capitalize()}UnitTest",
                          layout.android_task + f":lint{variant.capitalize()}"])
        if layout.standard:
            concurrency_report = ROOT/"dev/checks/integration/desktop-windows/build/reports/superagent-deepseek-concurrency/live-result.json"
            auth_file = os.environ.get(DEEPSEEK_AUTH_FILE, "")
            if auth_file.strip():
                require(Path(auth_file).is_absolute() and Path(auth_file).is_file() and os.access(auth_file, os.R_OK),
                        "Supply a readable absolute REDUCTION_TEST_DEEPSEEK_AUTH_FILE for live acceptance")
            else:
                require(os.environ.get("DEEPSEEK_API_KEY", "").strip(),
                        "DeepSeek live acceptance requires REDUCTION_TEST_DEEPSEEK_AUTH_FILE or DEEPSEEK_API_KEY")
            concurrency_report.unlink(missing_ok=True)
        stable_url = channel_manifest_url("stable")
        gradle(tasks, desired, manifest_url=stable_url)
        if layout.standard:
            # Only this task gets the credential source. Its JVM checks the OpenCode provider and authentication type.
            gradle([DEEPSEEK_LIVE_TASK], desired, manifest_url=stable_url)
            concurrency = read(concurrency_report)
            require(concurrency and concurrency.get("status") == "passed" and concurrency.get("childOverlapNs", 0) > 0
                    and concurrency.get("modelCalls") and all(
                        row.get("provider") == "deepseek" and row.get("model") == "deepseek-flash"
                        and row.get("url") == "https://api.deepseek.com/chat/completions"
                        for row in concurrency["modelCalls"]),
                    "Missing passing SuperAgent DeepSeek concurrency evidence")
            shutil.copyfile(concurrency_report, stage/DEEPSEEK_CONCURRENCY_RECEIPT)
        apk = stage/f"Reduction-v{version}.apk"
        shutil.copyfile(layout.apk(ROOT, variant), apk)
        apk_identity(apk, desired, pin, channel)
        require(embedded_channel(apk) == url, "Signed APK subscribes to a different update channel")
        source = embedded_source(apk)
        require(gate.get("sourceVersion") == source,
                "Built source identity differs from the internal gate receipt")
        digest = sha(apk)
        manifest = dict(**desired, apk=apk.name, sha256=digest)
        if old is not None:
            subprocess.run([sys.executable, str(ROOT/"dev/release/make_update.py"), "--from", str(old),
                            "--from-code", str(live["versionCode"]), "--to", str(apk), "--to-code", str(code),
                            "--to-name", version], check=True)
            manifest = parse_manifest((stage/"manifest.json").read_bytes())
            require(manifest["sha256"] == digest and manifest["patch"]["fromVersionCode"] == live["versionCode"]
                    and manifest["versionCode"] == code and manifest["versionName"] == version,
                    "Generated patch does not match the candidate")
        manifest.update(channel=channel, manifestUrl=url, sourceVersion=source)
        save(stage/"manifest.json", manifest)
        save(stage/"SHA256SUMS.txt", "".join(f"{h}  {n}\n" for n,h in assets(manifest)).encode())
        if old is not None:
            compiled_patch_check(old, stage, manifest, manifest_url=stable_url)
        receipt = dict(schema=1, channel=channel, manifestUrl=url, **desired, sourceVersion=source,
                       apkSha256=digest, signingCertificate=pin, manifestSha256=sha(stage/"manifest.json"),
                       baselineManifestSha256=baseline_hash)
        if layout.standard:
            receipt["superAgentDeepSeekConcurrencySha256"] = sha(stage/DEEPSEEK_CONCURRENCY_RECEIPT)
        save(stage/"android-receipt.json", receipt)
        stage.rename(output)
    print(f"Prepared private {channel} Android {version} ({code}) in {output}", flush=True)
    return receipt


def product_defaults():
    values = dict(line.split("=", 1) for line in version_file(ROOT).read_text().splitlines() if line and not line.startswith("#"))
    require(re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", values["versionName"]) is not None, "Invalid product version")
    return {"versionName": values["versionName"], "versionCode": int(values["versionCode"])}


def set_defaults(m):
    """Only replace product defaults; historical version notes remain intact."""
    version = version_file(ROOT)
    before_version = version.read_bytes()
    old=product_defaults()
    require(old["versionCode"]<=m["versionCode"],"Refusing to lower local product version")
    name=m["versionName"];code=str(m["versionCode"])
    updated = before_version.decode()
    for pattern, value in ((r"^(versionName=)[0-9.]+(\r?)$", name),
                           (r"^(versionCode=)[0-9]+(\r?)$", code)):
        updated, count = re.subn(pattern, lambda match: match[1] + value + match[2], updated, flags=re.M)
        require(count == 1, "Invalid or duplicate product version field")
    require(version_file(ROOT) == version and version.read_bytes() == before_version, "Concurrent edit in version.properties")
    if updated.encode() != before_version:
        save(version, updated.encode())
    for filename in ("docs/dev/DEVELOPMENT.md","docs/dev/DEVELOPMENT.en.md"):
        p=ROOT/filename
        if not p.exists():
            continue
        before=p.read_bytes();s=before.decode()
        # Interrupted publication may have already changed the build defaults.
        s=re.sub(r"(当前版本 v|Current version v)\d+\.\d+\.\d+",lambda x:x[1]+name,s)
        s=re.sub(r"(1\. 把 \x60Reduction-v|1\. (?:Transfer|Copy) \x60Reduction-v)\d+\.\d+\.\d+(?=\.apk)",lambda x:x[1]+name,s)
        s=re.sub(r"(必须不低于 |must not be lower than )\d+(?=（当前桥接协议| \(the starting version of the current bridge)",
                 lambda x:x[1]+code,s)
        if s.encode()!=before:
            require(p.read_bytes()==before,f"Concurrent edit in {filename}")
            save(p,s.encode())


def ensure_file(net,name,expected,dest,source=None):
    if dest.exists():
        require(sha(dest)==expected,f"Local version filename has different contents: {dest}")
    elif source is not None and (source/name).is_file():
        require(sha(source/name)==expected,f"Supplied file has a different SHA-256: {name}")
        save(dest,(source/name).read_bytes())
    else:
        net.download(name,expected,dest)


def previous_apk(m):
    patch=m.get("patch")
    if not patch:
        return None
    code=patch["fromVersionCode"]
    local=read(DIST/"manifest.json")
    if local and local["versionCode"]==code:
        old=DIST/local["apk"]
        require(old.is_file() and sha(old)==local["sha256"],"Installed baseline APK is missing or differs")
        return old
    # Recovery after the new manifest was copied to dist but bookkeeping had not finished.
    for old in sorted(DIST.glob("Reduction-v*.apk"),key=lambda p:p.stat().st_mtime,reverse=True):
        if old.name==m["apk"]:
            continue
        try:
            line=subprocess.check_output([tool("aapt"),"dump","badging",str(old)],text=True,stderr=subprocess.DEVNULL).splitlines()[0]
        except (subprocess.CalledProcessError,IndexError):
            continue
        if f"versionCode='{code}'" in line and "name='com.mindtravel.deepseekassistant'" in line:
            return old
    raise ValueError(f"Missing previous signed APK for versionCode {code}")


def finish(net,raw,m,source=None):
    """After HTTPS cutover, repair local state and verify the same published bytes."""
    last=read(LAST) or {}
    digest=hashlib.sha256(raw).hexdigest()
    current=read(DIST/"manifest.json")
    pin=os.environ.get("REDUCTION_ANDROID_CERT_SHA256","").lower()
    items=assets(m)
    for name,h in items:
        ensure_file(net,name,h,DIST/name,source)
    sums="".join(f"{h}  {n}\n" for n,h in items).encode()
    if last.get("manifestSha256")==digest and current==m and last.get("verified") is True:
        require(not pin or pin==last["signingCertificate"],"Configured signing identity changed")
        if (DIST/"manifest.json").read_bytes()!=raw:
            save(DIST/"manifest.json",raw)
        if not (DIST/"SHA256SUMS.txt").is_file() or (DIST/"SHA256SUMS.txt").read_bytes()!=sums:
            save(DIST/"SHA256SUMS.txt",sums)
        set_defaults(m)
        print(f"Already published and verified: {m['versionName']} ({m['versionCode']})",flush=True)
        return
    old=previous_apk(m)
    cert=pin or (signer(old) if old else None)
    require(cert,"Configure REDUCTION_ANDROID_CERT_SHA256 for the first verified release")
    if old:
        require(signer(old)==cert,"Previous APK signing identity changed")
    apk_identity(DIST/m["apk"],m,cert)
    print("== live check",flush=True)
    mirror=DIST/".android-release"/f"http-{m['versionCode']}"
    mirror.mkdir(parents=True,exist_ok=True)
    for name,h in items:
        net.download(name,h,mirror/name)
    save(mirror/"manifest.json",raw)
    compiled_patch_check(old,mirror,m)
    latest,_=net.manifest()
    require(latest==raw,"Public manifest moved during verification; inspect the newer release")
    save(DIST/"manifest.json",raw)
    save(DIST/"SHA256SUMS.txt",sums)
    set_defaults(m)
    save(LAST,{"versionName":m["versionName"],"versionCode":m["versionCode"],"manifestSha256":digest,
               "apkSha256":m["sha256"],"signingCertificate":cert,"verified":True})
    print(f"Published and verified {m['versionName']} ({m['versionCode']})",flush=True)


def claim_dist(path, tx, channel):
    """The advisory locks serialize live processes; this receipt survives their exit."""
    claim = {"state": str(ACTIVE.resolve()), "project": str(ROOT), "channel": channel}
    previous = read(path)
    if previous is not None:
        require(all(previous.get(k) == v for k, v in claim.items()),
                "Artifact directory belongs to another pending release; resume its original state")
        if tx is None:
            # The process can exit between deleting its verified transaction and removing this receipt.
            last = read(LAST) or {}
            digest = previous.get("candidate")
            require(digest and last.get("verified") and last.get("manifestSha256") == digest
                    and (DIST/"manifest.json").is_file() and sha(DIST/"manifest.json") == digest,
                    "Pending artifact owner lost its transaction before verification")
            path.unlink()
            return
        require(previous["session"] == tx.get("session") and previous["target"] == tx["target"]
                and (not previous.get("candidate") or previous["candidate"] == tx.get("candidate")),
                "Artifact directory belongs to a different release transaction")
    if tx is not None:
        claim.update(session=tx.get("session"), target=tx["target"], candidate=tx.get("candidate"))
        if previous != claim:
            save(path, claim)


def publish(requested,source=None):
    """Recover a legacy cutover. New public writes belong to the approved two-platform publisher."""
    require(requested == "resume", "New public releases require the approved beta/stable promotion")
    tx = read(ACTIVE)
    owner = DIST / ".android-release/owner.json"
    if tx is None and not owner.exists():
        print("No legacy Android transaction to resume", flush=True)
        return
    net = Transport()
    if tx is not None:
        require(tx.get("project") == str(ROOT) and tx.get("channel") == net.manifest_url
                and (tx.get("dist") == str(DIST.resolve()) or
                     "dist" not in tx and "verification" not in tx),
                "Pending transaction belongs to another project or channel, or another artifact directory")
        if "verification" in tx:
            require(re.fullmatch(r"[0-9a-f]{64}", str(tx["verification"])) and
                    re.fullmatch(r"[0-9a-f]{32}", str(tx.get("session"))), "Candidate has no sealed Windows verification")
    claim_dist(owner, tx, net.manifest_url)
    if tx is None:
        return
    raw, live = net.manifest()
    require(tx["target"] == live["versionName"] and tx.get("candidate") == hashlib.sha256(raw).hexdigest()
            and tx.get("code", live["versionCode"]) == live["versionCode"],
            "Legacy cutover has not been published or has different assets; use the approved promotion")
    if "verification" in tx:
        stage = DIST/".android-release"/f"v{tx['target']}-{tx['code']}-{tx['session']}"
        receipt = next((f for f in stage.glob("*.json") if sha(f) == tx["verification"]), stage/"verification.json")
        verify_windows_seal(stage/f"Reduction-v{tx['target']}.apk", receipt, tx["verification"])
    finish(net, raw, live, source)
    ACTIVE.unlink()
    owner.unlink(missing_ok=True)


def install_auto():
    unit=Path(os.environ.get("XDG_CONFIG_HOME") or Path.home()/".config")/"systemd/user"/UNIT
    def quote(s):
        return '"'+str(s).replace("\\","\\\\").replace('"','\\"').replace("%","%%").replace("$","$$")+'"'
    text=("[Unit]\nDescription=Publish a requested signed Reduction Android release\n"
          "[Service]\nType=oneshot\nTimeoutStartSec=infinity\n"
          f"ExecStart=/bin/bash {quote(ROOT/'dev/release/publish.sh')} consume\n"
          "[Install]\nWantedBy=default.target\n")
    save(unit,text.encode())
    subprocess.run(["systemctl","--user","daemon-reload"],check=True)
    subprocess.run(["systemctl","--user","enable",UNIT],check=True)
    print(f"Enabled {UNIT} for pending legacy cutover recovery.")


def main():
    if sys.argv[1:2] == ["prepare"]:
        parser = argparse.ArgumentParser(description=prepare.__doc__)
        parser.add_argument("--channel", required=True, choices=("beta", "stable", "trial"))
        parser.add_argument("--version", required=True)
        parser.add_argument("--code", required=True, type=int)
        parser.add_argument("--output", required=True, type=Path)
        parser.add_argument("--baseline", type=Path)
        parser.add_argument("--gate-receipt", required=True, type=Path)
        args = parser.parse_args(sys.argv[2:])
        return prepare(args.channel, args.version, args.code, args.output, args.baseline, args.gate_receipt)
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action",nargs="?",default="patch",
                        help="status | resume | consume | install-auto | prepare --help; external release requires approved promotion")
    parser.add_argument("version",nargs="?",help="exact published version for an automatic request")
    parser.add_argument("--artifacts",type=Path,help="reuse local APK/patch only when their hashes match the live manifest")
    args=parser.parse_args()
    if args.action=="install-auto":
        return install_auto()
    if args.action=="status":
        print(json.dumps({"requested":read(PENDING),"transaction":read(ACTIVE),"latest":read(LAST)},
                         ensure_ascii=False,indent=2));return
    require(args.action in ("resume", "consume"), "New public releases require the approved beta/stable promotion")
    require(args.version is None,"Unexpected extra version argument")
    with locked(STATE/".transaction.lock"), locked(DIST/".publish.lock"):
        if args.action=="consume":
            request=read(PENDING)
            if request is None:
                return
            require(request["project"]==str(ROOT),"Pending request belongs to another checkout")
            active = read(ACTIVE)
            require(active and active["target"] == request["version"],
                    "Legacy request requires an already-published transaction or approved promotion")
            publish("resume")
            with locked(STATE/".queue.lock"):
                if read(PENDING)==request:
                    PENDING.unlink()
        else:
            publish(args.action,args.artifacts.resolve() if args.artifacts else None)


if __name__=="__main__":
    try:
        main()
    except (KeyError,OSError,ValueError,BadZipFile,subprocess.CalledProcessError) as error:
        print("Android release failed:",error,file=sys.stderr)
        sys.exit(1)
