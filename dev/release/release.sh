#!/usr/bin/env bash
# One release entry point: doctor -> internal -> prepare -> desktop install.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
. "$ROOT/dev/build/env.sh"
STATE="${HOME}/.local/state/reduction/channels"

say() { printf '%s\n' "$*"; }
die() { printf 'release: %s\n' "$*" >&2; exit 1; }
now_ns() { date +%s%N; }
seconds_since() { awk -v n="$1" 'BEGIN { printf "%.3f", n / 1000000000 }'; }
# Stage wall times live here; internal and prepare phases come from the
# release_timing journal their workers write to REDUCTION_TIMING_EVIDENCE.
SHIP_TIMING_NAMES=()
SHIP_TIMING_SECONDS=()
SHIP_TIMING_DETAILS=()
timing_phase_lines() {
    local journal="${REDUCTION_TIMING_EVIDENCE:-}/phases.jsonl"
    [ -f "$journal" ] || return 0
    python3 -B - "$journal" <<'PY'
import json, sys
try:
    with open(sys.argv[1], encoding="utf-8") as stream:
        rows = [json.loads(line) for line in stream if line.strip()]
except (OSError, ValueError):
    raise SystemExit(0)
for row in rows:
    if row.get("event") == "phase.end":
        print(f'{row.get("name")} {float(row.get("durationSeconds", 0)):.3f}s')
PY
}
timing_record() {
    local stage="$1" started="$2" seconds detail line
    seconds="$(seconds_since "$(( $(now_ns) - started ))")"
    detail="$(timing_phase_lines || true)"
    SHIP_TIMING_NAMES+=("$stage")
    SHIP_TIMING_SECONDS+=("$seconds")
    SHIP_TIMING_DETAILS+=("$detail")
    say "timing: $stage ${seconds}s"
    if [ -n "$detail" ]; then
        while IFS= read -r line; do say "timing:   $line"; done <<<"$detail"
    fi
}
timing_skip() {
    SHIP_TIMING_NAMES+=("$1")
    SHIP_TIMING_SECONDS+=("skipped")
    SHIP_TIMING_DETAILS+=("")
    say "timing: $1 skipped"
}
timing_table() {
    local label="${1:-ship}" index line
    say "timing: $label stage wall times"
    for index in "${!SHIP_TIMING_NAMES[@]}"; do
        printf '  %-10s %10s\n' "${SHIP_TIMING_NAMES[$index]}" "${SHIP_TIMING_SECONDS[$index]}"
        if [ -n "${SHIP_TIMING_DETAILS[$index]}" ]; then
            while IFS= read -r line; do printf '    %s\n' "$line"; done <<<"${SHIP_TIMING_DETAILS[$index]}"
        fi
    done
}
timing_root() {
    SHIP_TIMING_ROOT="$(mktemp -d "${TMPDIR:-/tmp}/reduction-ship-timing.XXXXXX")"
    trap 'rm -rf "$SHIP_TIMING_ROOT"' EXIT
}
ship_timed_stage() {
    local stage="$1"
    shift
    REDUCTION_TIMING_EVIDENCE="${SHIP_TIMING_ROOT}/${stage}"
    export REDUCTION_TIMING_EVIDENCE
    ship_run "$stage" "$@"
    unset REDUCTION_TIMING_EVIDENCE
}
release_lock_path() {
    local path
    path="$(git -C "$ROOT" rev-parse --git-path reduction-release.lock 2>/dev/null || true)"
    if [ -z "$path" ]; then
        printf '%s\n' "$ROOT/.git/reduction-release.lock"
    elif [[ "$path" = /* ]]; then
        printf '%s\n' "$path"
    else
        printf '%s\n' "$ROOT/$path"
    fi
}
release_lock_dir() {
    local dir
    dir="$(dirname "$(release_lock_path)")"
    mkdir -p "$dir" || die "cannot create release lock directory: $dir"
}
acquire_release_lock() {
    local path
    release_lock_dir
    path="$(release_lock_path)"
    exec 9>"$path"
    flock -n 9 || die "a release is running; do not modify the tree"
}
require_release_lock_free() {
    local path
    release_lock_dir
    path="$(release_lock_path)"
    flock -n "$path" -c true 2>/dev/null || die "a release is running; do not modify the tree"
}
. "$ROOT/dev/build/build-lock.sh"
env_require() {
    local exported
    local -a require=()
    [ "$#" -gt 0 ] && require=(--require "$@")
    exported="$("${PYTHON:-python3}" -B "$ROOT/dev/release/requirements.py" --root "$ROOT" --export "${require[@]}")" ||
        exit 1
    eval "$exported"
    say "env: ${REQUIREMENTS_VALUE_COUNT} values, ${REQUIREMENTS_LOCAL_COUNT} from local"
}
ENV_INTERNAL=(REDUCTION_WINDOWS_JAVA_HOME REDUCTION_POWERSHELL)
ENV_PREPARE=(REDUCTION_WINDOWS_JAVA_HOME REDUCTION_POWERSHELL)
ENV_INSTALL=(REDUCTION_POWERSHELL REDUCTION_WINDOWS_TEMP)
ENV_RELEASE=(REDUCTION_WINDOWS_JAVA_HOME REDUCTION_POWERSHELL REDUCTION_WINDOWS_TEMP)
seal_path() { printf '%s/%s/%s/seal.json' "$STATE" "$1" "$2"; }
validate_channel() {
    case "$1" in
        beta|stable) ;;
        *) die "channel must be beta or stable" ;;
    esac
}
validate_target() {
    validate_channel "$1"
    [[ "$2" =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]] || die "version must be explicit X.Y.Z"
}
promotion_args() {
    [ "$#" -ge 5 ] && [ "$4" = --candidate ] ||
        die "usage: release.sh $1 CHANNEL VERSION --candidate SHA256 [--minimum-version-code CODE]"
    channel="$2" version="$3" candidate="$5"
    validate_target "$channel" "$version"
    [[ "$candidate" =~ ^[a-f0-9]{64}$ ]] || die "candidate must be an explicit SHA-256"
    promotion_options=(--candidate "$candidate")
    prepare_options=(--candidate "$candidate")
    shift 5
    while [ "$#" -gt 0 ]; do
        case "$1" in
            --minimum-version-code)
                [ "$#" -ge 2 ] && [[ "$2" =~ ^[1-9][0-9]*$ ]] &&
                    [ "${#2}" -le 10 ] && [ "$2" -le 2147483647 ] ||
                    die "minimum version code must be an integer from 1 to 2147483647"
                promotion_options+=(--minimum-version-code "$2")
                prepare_options+=(--minimum-version-code "$2")
                shift 2 ;;
            *) die "usage: release.sh $1 CHANNEL VERSION --candidate SHA256 [--minimum-version-code CODE]" ;;
        esac
    done
}
lock_free() { flock -n "$ROOT/dist/.publish.lock" -c true >/dev/null 2>&1; }
seal_candidate() {
    python3 -B - "$1" <<'PY'
import json,re,sys
from pathlib import Path
try: seal=json.loads(Path(sys.argv[1]).read_bytes())
except (OSError, ValueError): raise SystemExit(1)
candidate=seal.get("candidate") if isinstance(seal, dict) else None
if not isinstance(candidate, str) or not re.fullmatch(r"[a-f0-9]{64}", candidate): raise SystemExit(1)
print(candidate)
PY
}
latest_internal_candidate() {
    python3 -B - "$STATE/internal/latest.json" <<'PY'
import json,re,sys
from pathlib import Path
try: record=json.loads(Path(sys.argv[1]).read_bytes())
except (OSError, ValueError): raise SystemExit(1)
candidate=record.get("candidate") if isinstance(record, dict) else None
if not isinstance(candidate, str) or not re.fullmatch(r"[a-f0-9]{64}", candidate): raise SystemExit(1)
print(candidate)
PY
}
current_internal_candidate() {
    python3 -B - "$ROOT" <<'PY' 2>/dev/null
import sys
from pathlib import Path
root=Path(sys.argv[1])
sys.path.insert(0, str(root/"dev/release"))
import internal_build, source_archive
internal_build.trusted_branch(root)
print(internal_build.source_id(source_archive.inventory(root)))
PY
}
log_candidate() {
    python3 -B - "$1" <<'PY'
import json,re,sys
from pathlib import Path
lines=[line for line in Path(sys.argv[1]).read_text(errors="replace").splitlines() if line.strip()]
for line in reversed(lines):
    try: record=json.loads(line)
    except ValueError: continue
    candidate=record.get("candidate") if isinstance(record, dict) else None
    if isinstance(candidate, str) and re.fullmatch(r"[a-f0-9]{64}", candidate):
        print(candidate)
        raise SystemExit(0)
raise SystemExit(1)
PY
}
log_gate_reused() {
    python3 -B - "$1" <<'PY'
import json,sys
from pathlib import Path
for line in reversed(Path(sys.argv[1]).read_text(errors="replace").splitlines()):
    try: record=json.loads(line)
    except ValueError: continue
    reused=record.get("gateReused") if isinstance(record, dict) else None
    if isinstance(reused, str) and reused:
        print(reused)
        raise SystemExit(0)
raise SystemExit(1)
PY
}
ship_receipt_matches() {
    python3 -B - "$1" "$2" "$3" <<'PY'
import json,sys
from pathlib import Path
stage, receipt, seal = sys.argv[1], Path(sys.argv[2]), Path(sys.argv[3])
try:
    record=json.loads(receipt.read_bytes()); expected=json.loads(seal.read_bytes())
except (OSError, ValueError): raise SystemExit(1)
if not isinstance(record, dict) or not isinstance(expected, dict): raise SystemExit(1)
keys=("channel","version","candidate","manifest","code")
if any(record.get(key) != expected.get(key) for key in keys): raise SystemExit(1)
if record.get("stage", stage) != stage: raise SystemExit(1)
PY
}
ship_write_receipt() {
    python3 -B - "$1" "$2" "$3" <<'PY'
import json,os,sys,tempfile
from pathlib import Path
stage, receipt, seal = sys.argv[1], Path(sys.argv[2]), Path(sys.argv[3])
expected=json.loads(seal.read_bytes())
keys=("channel","version","candidate","manifest","code")
payload={"schema":1,"stage":stage,**{key:expected[key] for key in keys}}
receipt.parent.mkdir(mode=0o700,parents=True,exist_ok=True)
fd,name=tempfile.mkstemp(dir=str(receipt.parent))
try:
    with os.fdopen(fd,"w",encoding="utf-8") as stream:
        json.dump(payload,stream);stream.write("\n")
    os.chmod(name,0o600);os.replace(name,receipt)
finally:
    Path(name).unlink(missing_ok=True)
PY
}
ship_run() {
    local stage="$1" started status reason log suffix
    shift
    log="$STATE/ship-$stage.log"
    mkdir -p "$STATE" || exit 1
    started="$(now_ns)"
    if ( "$@" ) >"$log" 2>&1; then
        timing_record "$stage" "$started"
        return 0
    fi
    status=$?
    timing_record "$stage" "$started"
    reason="$(awk 'NF{line=$0} END{print line}' "$log" 2>/dev/null | tr -d '\r' | tr '\n' ' ')"
    [ -n "$reason" ] || reason="exit status $status"
    suffix=""
    if [ "$stage" = install ]; then
        suffix="; nothing was installed"
    fi
    printf 'ship: %s failed: %s%s; resume: bash %s ship %s %s\n' \
        "$stage" "${reason:0:2000}" "$suffix" "$ROOT/dev/release/release.sh" "$channel" "$version" >&2
    timing_table
    exit 1
}

doctor() {
    local channel="${1:-beta}"
    validate_channel "$channel"
    command -v unzip >/dev/null || die "unzip is required"
    command -v python3 >/dev/null || die "python3 is required"
    [ -f "${REDUCTION_ANDROID_KEYSTORE_PROPERTIES:-$ROOT/dev/local/keystore.properties}" ] ||
        die "missing configured Android keystore properties"
    mkdir -p "$ROOT/dist" || die "cannot create release lock directory: $ROOT/dist"
    lock_free || die "another release or local build holds dist/.publish.lock"
    [ -n "${REDUCTION_WINDOWS_JAVA_HOME:-}" ] || die "set REDUCTION_WINDOWS_JAVA_HOME for Windows acceptance"
    bash "$ROOT/dev/build/check-toolchain.sh" >/dev/null ||
        die "toolchain check failed; run bash dev/build/check-toolchain.sh or bash dev/build/bootstrap-dev.sh"
    python3 "$ROOT/dev/release/preflight.py" || die "preflight failed; fix the names above before packaging"
    say "doctor: ok"
}

prepare_worker() {
    promotion_args prepare "$@"
    doctor "$channel"
    say "prepare: $channel $version"
    exec bash "$ROOT/dev/release/channels.sh" prepare "$channel" "$version" "${promotion_options[@]}"
}

prepare_phase() {
    python3 -B "$ROOT/dev/release/prepare_run.py" "$STATE" "$ROOT/dev/release/release.sh" "$@"
}

background() {
    local phase="$1" digest unit state
    local -a branch_env=()
    case "$phase" in
        internal)
            [ "$#" -eq 1 ] || die "usage: release.sh background internal"
            env_require "${ENV_INTERNAL[@]}"
            branch_env+=("--setenv=REDUCTION_INTERNAL_BRANCH=${REDUCTION_INTERNAL_BRANCH:-main}") ;;
        prepare)
            promotion_args "$@"
            env_require "${ENV_PREPARE[@]}"
            if [ -n "${REDUCTION_TEST_DEEPSEEK_AUTH_FILE:-}" ]; then
                branch_env+=("--setenv=REDUCTION_TEST_DEEPSEEK_AUTH_FILE")
            fi ;;
        *) die "usage: release.sh background {internal|prepare CHANNEL VERSION --candidate SHA256}" ;;
    esac
    # systemd --user does not inherit the developer shell PATH. Carry the
    # resolved toolchain and the machine-specific release settings into the
    # worker so every child sees the same tools. Only variables the build and
    # publication scripts actually read are forwarded; unset ones are skipped.
    for name in PATH PYTHON NODE JAVA_HOME ANDROID_HOME ANDROID_SDK_ROOT GRADLE GRADLE_USER_HOME \
                REDUCTION_MODEL_CACHE REDUCTION_TEST_JAVA CHROME_PATH REDUCTION_TEST_CADDY \
                REDUCTION_WINDOWS_JAVA_HOME REDUCTION_WINDOWS_JAVA_RUNTIME \
                REDUCTION_WINDOWS_POWERSHELL REDUCTION_WINDOWS_CARD_PYTHON REDUCTION_WINDOWS_CARD_NODE \
                REDUCTION_WINDOWS_WEBVIEW2_PACKAGE REDUCTION_WINDOWS_WORK_DIR \
                REDUCTION_POWERSHELL REDUCTION_WINDOWS_CMD REDUCTION_WINDOWS_TEMP \
                REDUCTION_ANDROID_CERT_SHA256 REDUCTION_ANDROID_KEYSTORE_PROPERTIES \
                WSL_INTEROP WSL_DISTRO_NAME; do
        [ -n "${!name:-}" ] && branch_env+=("--setenv=$name=${!name}")
    done
    digest="$(printf '%s\0' "$ROOT" "${branch_env[@]}" "$@" | sha256sum)"
    unit="reduction-stage-${phase}-${digest:0:64}.service"
    state="$(systemctl --user show "$unit" -p ActiveState --value 2>/dev/null || true)"
    case "$state" in active|activating) say "background: existing $unit"; return ;; esac
    if ! systemd-run --user --quiet --collect --unit="$unit" --property=Type=exec \
        --property=KillMode=control-group --property="WorkingDirectory=$ROOT" \
        --setenv="REDUCTION_RELEASE_UNIT=$unit" "${branch_env[@]}" -- /bin/bash "$ROOT/dev/release/release.sh" "$@"; then
        state="$(systemctl --user show "$unit" -p ActiveState --value 2>/dev/null || true)"
        case "$state" in active|activating) say "background: existing $unit"; return ;; esac
        die "could not submit $unit"
    fi
    say "background: submitted $unit"
}

desktop_data_directory() {
    local install_name="$1" windows
    windows="$("$REDUCTION_POWERSHELL" -NoProfile -NonInteractive -Command "
        \$configPath=Join-Path (Join-Path \$env:LOCALAPPDATA '$install_name') 'installation.json'
        if(!(Test-Path -LiteralPath \$configPath -PathType Leaf)){ exit 1 }
        (Get-Content -LiteralPath \$configPath -Raw | ConvertFrom-Json).DataDir
    ")" || return 1
    # PowerShell ends its line with CR LF; a kept CR would name a different directory.
    windows="${windows//$'\r'/}"
    [ -n "$windows" ] || return 1
    wslpath -u "$windows"
}

# Build one small inventory on the filesystem that owns the release receipts.
# Only a sealed install reaches here, after the desktop and phone update both succeeded.
retire_windows_bundles() {
    local script="$ROOT/dev/release/windows-retention.ps1" channel="$1" release="$2" manifest="$3"
    [ -f "$script" ] || return 0
    [ "$INSTALLED_RELEASE" = "$release" ] && [ -n "$manifest" ] || return 1
    python3 -B - "$STATE" "$channel" <<'PY' |
import json, sys
from pathlib import Path
state,channel = Path(sys.argv[1]),sys.argv[2]
records = []
for root,quick in ((state/channel,False),(state/"internal"/"quick",True)):
    for path in root.glob("*/windows-receipt.json"):
        if path.parent.name.startswith("."): continue
        receipt=json.loads(path.read_bytes())
        if receipt.get("channel")!=channel: continue
        record=path.with_name("candidate.json" if quick else "seal.json")
        if not record.is_file(): continue
        owner=json.loads(record.read_bytes())
        digest=owner["windows"]["sha256"] if quick else owner["windows"]
        if owner["channel"]!=channel or (quick and not owner.get("quick")) or digest!=receipt["packageSha256"]: continue
        records.append(dict(releaseId=receipt["releaseId"],manifestSha256=receipt["manifestSha256"],
                            code=0 if quick else owner["code"]))
print(json.dumps(records))
PY
        "$REDUCTION_POWERSHELL" -NoProfile -NonInteractive -ExecutionPolicy Bypass \
            -File "$(wslpath -w "$script")" "$channel" "$release" "$manifest"
}

place_update_files() {
    local channel="$1" version="$2" install_name="$3" release="$4" manifest="$5" data
    data="$(desktop_data_directory "$install_name")" || die "cannot read the desktop data directory"
    python3 -B "$ROOT/dev/release/update_placement.py" --seal "$(seal_path "$channel" "$version")" \
        --source "$STATE/$channel/$version" --destination "$data/updates/$channel" ||
        die "cannot place the phone update files"
    retire_windows_bundles "$channel" "$release" "$manifest" ||
        say "warning: Windows bundle cleanup incomplete; installation succeeded"
}

desktop_probe() {
    # One machine probe for both the pre-install skip check and the post-install
    # health check. It reads installation.json and asks the running backend for its
    # identity; $2 is the number of identity requests before giving up.
    local install_name="$1" attempts="$2"
    "$REDUCTION_POWERSHELL" -NoProfile -NonInteractive -Command "
        \$dir=Join-Path \$env:LOCALAPPDATA '$install_name'
        \$configPath=Join-Path \$dir 'installation.json'
        if(!(Test-Path -LiteralPath \$configPath -PathType Leaf)){ Write-Error 'desktop installation receipt is missing'; exit 1 }
        \$config=Get-Content -LiteralPath \$configPath -Raw | ConvertFrom-Json
        \$installed=[string]\$config.Package.releaseId
        \$manifest=[string]\$config.Package.manifestSha256
        \$pending=[bool](Test-Path -LiteralPath (Join-Path \$dir '.activation-recovery') -PathType Container)
        \$port=[int]\$config.BackendPort
        for(\$i=0;\$i -lt $attempts;\$i++){
            try { \$r=Invoke-WebRequest -UseBasicParsing -Uri ('http://127.0.0.1:'+\$port+'/runtime-identity.json') -TimeoutSec 3
                  if(\$r.StatusCode -eq 200){
                      @{installed=\$installed;manifestSha256=\$manifest;pendingRecovery=\$pending;port=\$port;identity=(\$r.Content | ConvertFrom-Json)} | ConvertTo-Json -Depth 8 -Compress
                      exit 0 } } catch {}
            if(\$i -lt ($attempts-1)){ Start-Sleep -Seconds 2 }
        }
        Write-Error 'desktop backend did not become ready'
        exit 1
    "
}

resolve_quick_windows() {
    # Print the Windows ZIP of an unsealed quick candidate after checking its receipt.
    python3 -B - "$STATE" "$1" "$2" "$3" <<'PY'
import hashlib,json,sys
from pathlib import Path
state,candidate,channel,version=sys.argv[1:5]
folder=Path(state)/"internal"/"quick"/candidate
try: record=json.loads((folder/"candidate.json").read_bytes())
except (OSError,ValueError): raise SystemExit(f"unknown quick candidate: {candidate}")
if not (isinstance(record,dict) and record.get("candidate")==candidate and record.get("quick") is True):
    raise SystemExit(f"not a quick candidate: {candidate}")
if record.get("channel","internal")!=channel:
    raise SystemExit(f"quick candidate packaged for {record.get('channel')}, not {channel}")
if record.get("versionName")!=version:
    raise SystemExit(f"quick candidate version differs: {record.get('versionName')}")
windows=record.get("windows")
if not isinstance(windows,dict) or not isinstance(windows.get("name"),str) or not isinstance(windows.get("sha256"),str):
    raise SystemExit("quick candidate has no Windows package")
package=folder/windows["name"]
if not package.is_file() or package.is_symlink(): raise SystemExit(f"missing quick Windows ZIP: {package}")
digest=hashlib.sha256()
with package.open("rb") as stream:
    for block in iter(lambda: stream.read(1024*1024), b""): digest.update(block)
if digest.hexdigest()!=windows["sha256"]: raise SystemExit("quick Windows ZIP digest differs from its receipt")
print(package)
PY
}

install_desktop() {
    local channel="$1" version="$2" source="${3:-sealed}"
    local zip temp installer install_name health sealed_release sealed_manifest release install_release
    if [ "$source" = sealed ]; then
        zip="$STATE/$channel/$version/Reduction-Windows-x64-v$version.zip"
        [ -f "$zip" ] || die "missing Windows ZIP: $zip"
    else
        # An unsealed candidate comes from the quick directory; everything below it
        # still uses the same installer, health check and recovery as a sealed install.
        zip="$(resolve_quick_windows "$source" "$channel" "$version")" ||
            die "cannot use quick candidate $source for $channel"
    fi
    if [ "$source" = sealed ]; then
    python3 - "$(seal_path "$channel" "$version")" "$zip" "$channel" "$version" "$STATE" <<'PY'
import hashlib,json,sys
from pathlib import Path
seal_path=Path(sys.argv[1])
if not seal_path.is_file(): raise SystemExit("missing seal: " + str(seal_path))
seal=json.loads(seal_path.read_bytes())
if seal["channel"]!=sys.argv[3] or seal["version"]!=sys.argv[4]:
    raise SystemExit("installation target differs from seal")
for path in Path(sys.argv[5]).glob("*/*/seal.json"):
    other=json.loads(path.read_bytes())
    if (isinstance(other,dict) and other.get("channel")!=sys.argv[3]
            and type(other.get("code")) is int and other["code"]==seal["code"]):
        raise SystemExit(f"version code {seal['code']} is already sealed for channel "
                         f"{other.get('channel')} version {other.get('version')}; "
                         "the same version code cannot appear in two channels")
digest=hashlib.sha256()
with open(sys.argv[2], "rb") as package:
    for block in iter(lambda: package.read(1024*1024), b""): digest.update(block)
if digest.hexdigest()!=seal["windows"]: raise SystemExit("Windows ZIP digest differs from seal")
PY
    fi
    install_name="Reduction"
    [ "$channel" = stable ] || install_name="Reduction-$channel"
    # The seal pins the ZIP digest; read the release identity and manifest digest
    # from that verified ZIP without unpacking it. install_desktop then requires the
    # installed receipt to name the same manifest before treating it as sealed.
    sealed_release=""
    if sealed_release="$(unzip -p "$zip" bundle/release-id.txt 2>/dev/null | tr -d '\r\n')" &&
            [ -n "$sealed_release" ]; then
        :
    else
        sealed_release=""
    fi
    sealed_manifest=""
    if sealed_manifest="$(unzip -p "$zip" bundle/release-manifest.json 2>/dev/null |
            sha256sum | cut -d' ' -f1)" && [ -n "$sealed_manifest" ]; then
        :
    else
        sealed_manifest=""
    fi
    if health="$(desktop_probe "$install_name" 1 2>/dev/null)"; then
        if release="$(python3 - "$version" "$sealed_release" "$sealed_manifest" "$health" <<'PY'
import json,sys
version,sealed_release,sealed_manifest=sys.argv[1],sys.argv[2],sys.argv[3]
try: payload=json.loads(sys.argv[4])
except ValueError: raise SystemExit(1)
if not isinstance(payload,dict): raise SystemExit(1)
installed=str(payload.get("installed") or "")
identity=payload.get("identity") or {}
running=str(identity.get("releaseId") or "") if isinstance(identity,dict) else ""
manifest=str(payload.get("manifestSha256") or "")
pending=payload.get("pendingRecovery") is True
if not installed.startswith(version+"-"): raise SystemExit(1)
if running!=installed: raise SystemExit(1)
if pending: raise SystemExit(1)
if not sealed_release or installed!=sealed_release: raise SystemExit(1)
if not sealed_manifest or manifest!=sealed_manifest: raise SystemExit(1)
print(installed)
PY
        )"; then
            remember_installed_release "$release"
            say "install: skipped ($release is installed and running)"
            if [ "$source" = sealed ]; then
                place_update_files "$channel" "$version" "$install_name" "$sealed_release" "$sealed_manifest"
                rm -f "$STATE/$channel/try.json"
            fi
            return 0
        fi
    fi
    temp="${REDUCTION_WINDOWS_TEMP%/}/Reduction-$version"
    rm -rf "$temp" && mkdir -p "$temp"
    unzip -q "$zip" -d "$temp"
    installer="$(wslpath -w "$temp/install-package.ps1")"
    say "install: $channel $version"
    # The installer's own bounded waits, one after another: 60 s installation lock, 15 s pet
    # stop and 15 s backend stop, the 60 s launcher lock, 10 s backend readiness, 10 s page,
    # 10 s identity, 2 s pet startup check and the 5 s transactional rename.
    installer_timeout="${REDUCTION_INSTALL_TIMEOUT_SECONDS:-187}"
    local status=0
    timeout --kill-after=30 "$installer_timeout" \
        "$REDUCTION_POWERSHELL" -NoProfile -ExecutionPolicy Bypass -File "$installer" || status=$?
    if [ "$status" -ne 0 ]; then
        if [ "$status" -eq 124 ] || [ "$status" -eq 137 ]; then
            health="$(desktop_probe "$install_name" 1 2>/dev/null || true)"
            if [ -n "$health" ]; then
                say "installer did not exit; health probe: $health"
            else
                say "installer did not exit; health probe returned no result"
            fi
            die "installer did not exit after ${installer_timeout}s"
        fi
        say "install: activation failed; running recovery once"
        "$REDUCTION_POWERSHELL" -NoProfile -ExecutionPolicy Bypass -File "$installer" -Recover ||
            die "desktop activation failed; recovery remains pending"
        die "desktop activation failed; recovery completed but target installation is not complete"
    fi
    health="$(desktop_probe "$install_name" 60)" || die "desktop backend health check failed"
    install_release="$(python3 - "$version" "$health" <<'PY'
import json,sys
version=sys.argv[1]
try: payload=json.loads(sys.argv[2])
except ValueError: raise SystemExit("desktop backend health check returned no identity")
installed=str(payload.get("installed") or "")
identity=payload.get("identity") or {}
running=str(identity.get("releaseId") or "") if isinstance(identity,dict) else ""
if not installed.startswith(version+"-"):
    raise SystemExit(f"installed release {installed or '<unknown>'} does not match version {version}")
if running!=installed:
    raise SystemExit(f"running backend release {running or '<unknown>'} does not match "
                     f"installed release {installed}; expected version {version}")
print(installed)
PY
    )" || exit 1
    remember_installed_release "$install_release"
    if [ "$source" = sealed ]; then
        place_update_files "$channel" "$version" "$install_name" "$sealed_release" "$sealed_manifest"
        rm -f "$STATE/$channel/try.json"
    fi
}

parse_quick_receipt() {
    python3 -B - "$1" <<'PY'
import json,sys
from pathlib import Path
try:
    lines=Path(sys.argv[1]).read_text(errors="replace").splitlines()
except OSError:
    raise SystemExit(1)
for line in reversed(lines):
    try: record=json.loads(line)
    except ValueError: continue
    if isinstance(record,dict) and isinstance(record.get("candidate"),str) and isinstance(record.get("versionName"),str):
        print(record["candidate"]); print(record["versionName"]); raise SystemExit(0)
raise SystemExit(1)
PY
}

describe_failure_text() {
    local log="$1" summary="${2:-}" task="${3:-}" error="${4:-}"
    local -a args=(--log "$log" --format)
    [ -n "$summary" ] && args+=(--summary "$summary")
    [ -n "$task" ] && args+=(--task "$task")
    [ -n "$error" ] && args+=(--error "$error")
    python3 -B "$ROOT/dev/release/release_failure.py" "${args[@]}" 2>/dev/null ||
        printf 'unknown task: release failed; log: %s\n' "$log"
}

print_result_failures() {
    local group="$1" result="$2" fallback_log="$3" reason
    if [ ! -s "$result" ]; then
        reason="$(describe_failure_text "$fallback_log" "" "$group" "")"
        printf 'try: %s failed: %s\n' "$group" "$reason" >&2
        return 0
    fi
    python3 -B - "$group" "$result" "$fallback_log" <<'PY'
import json,sys
from pathlib import Path
group,result_path,fallback=sys.argv[1:4]
record=None
if result_path:
    try: record=json.loads(Path(result_path).read_bytes())
    except (OSError,ValueError): record=None
if not isinstance(record,dict):
    print(f"try: {group} failed: no result receipt; log: {fallback}",file=sys.stderr)
    raise SystemExit(0)
failures=record.get("failures") or []
log=record.get("log") or fallback
if not failures:
    message=record.get("error") or "no error text"
    print(f"try: {group} failed: {record.get('task') or group}: {message}; log: {log}",file=sys.stderr)
for row in failures[:1]:
    task=row.get("task") or record.get("task") or group
    message=row.get("message") or record.get("error") or "no error text"
    print(f"try: {group} failed: {task}: {message}; log: {log}",file=sys.stderr)
if len(failures)>1:
    print(f"try: {group} failed: {len(failures)-1} more failure(s) in the same log",file=sys.stderr)
PY
}

remember_installed_release() {
    INSTALLED_RELEASE="$1"
    if [ -n "${REDUCTION_INSTALL_RELEASE_FILE:-}" ]; then
        printf '%s\n' "$1" > "$REDUCTION_INSTALL_RELEASE_FILE"
    fi
}

write_try_receipt() {
    local channel="$1" candidate="$2" version="$3" release="$4"
    local build_outcome="$5" build_log="$6" install_outcome="$7"
    local frontend_result="$8" frontend_log="$9" frontend_status="${10}"
    local windows_result="${11}" windows_log="${12}" windows_status="${13}"
    local gate_result="${14}" gate_log="${15}" gate_status="${16}"
    python3 -B - "$STATE/$channel/try.json" "$channel" "$candidate" "$version" "$release" \
        "$build_outcome" "$build_log" "$install_outcome" \
        "$frontend_result" "$frontend_log" "$frontend_status" \
        "$windows_result" "$windows_log" "$windows_status" \
        "$gate_result" "$gate_log" "$gate_status" <<'PY'
import json,os,sys,tempfile
from datetime import datetime,timezone
from pathlib import Path
args=sys.argv[1:]
(path_s,channel,candidate,version,release,build_outcome,build_log,install_outcome,
 frontend_result,frontend_log,frontend_status,
 windows_result,windows_log,windows_status,
 gate_result,gate_log,gate_status)=args
def read_result(result_path,fallback_log,status,task):
    record=None
    if result_path:
        try: record=json.loads(Path(result_path).read_bytes())
        except (OSError,ValueError): record=None
    if isinstance(record,dict):
        outcome=record.get("outcome") or "not-run"
        if status not in ("","0") and outcome=="passed": outcome="failed"
        return {"task":record.get("task") or task,"outcome":outcome,
                "log":record.get("log") or fallback_log or None,
                "failures":record.get("failures") or [],"error":record.get("error")}
    outcome="failed" if status not in ("","0") else "not-run"
    return {"task":task,"outcome":outcome,"log":fallback_log or None,"failures":[],"error":None}
frontend=read_result(frontend_result,frontend_log,frontend_status,"frontend")
windows=read_result(windows_result,windows_log,windows_status,"windows-checks")
gate=read_result(gate_result,gate_log,gate_status,":verifyRelease")
gate_top={"task":":verifyRelease","outcome":gate["outcome"]}
if gate["log"]: gate_top["log"]=gate["log"]
def group_entry(row, task=None):
    entry={"task":task or row["task"],"outcome":row["outcome"]}
    if row["log"]: entry["log"]=row["log"]
    return entry
payload={"schema":1,"channel":channel,"candidate":candidate or None,"version":version or None,
         "quick":True,"sealed":False,"releaseId":release or None,
         "build":{"outcome":build_outcome},
         "install":{"outcome":install_outcome},
         "gate":gate_top,
         "checks":{"frontend":group_entry(frontend,"frontend"),
                   "windows":group_entry(windows,"windows-checks"),
                   "verifyRelease":group_entry(gate,":verifyRelease")},
         "status":"installed-unsealed" if install_outcome=="passed" else ("install-unverified" if install_outcome=="failed" else "not-installed"),
         "at":datetime.now(timezone.utc).isoformat()}
if build_log: payload["build"]["log"]=build_log
failures=[]
for group,row in (("frontend",frontend),("windows",windows),("verifyRelease",gate)):
    for failure in row.get("failures") or []:
        if isinstance(failure,dict):
            failures.append({"group":group,"task":failure.get("task"),
                             "message":failure.get("message"),"log":row.get("log")})
if failures: payload["failures"]=failures
path=Path(path_s)
path.parent.mkdir(mode=0o700,parents=True,exist_ok=True)
fd,name=tempfile.mkstemp(dir=str(path.parent))
try:
    with os.fdopen(fd,"w",encoding="utf-8") as stream:
        json.dump(payload,stream,ensure_ascii=False);stream.write("\n")
    os.chmod(name,0o600);os.replace(name,path)
finally:
    Path(name).unlink(missing_ok=True)
PY
}

previous_sealed_version() {
    python3 -B - "$STATE/$1" <<'PY'
import json,sys
from pathlib import Path
rows=[]
for seal in Path(sys.argv[1]).glob("*/seal.json"):
    try: record=json.loads(seal.read_bytes())
    except (OSError,ValueError): continue
    if isinstance(record,dict) and isinstance(record.get("version"),str):
        rows.append((seal.stat().st_mtime_ns,record["version"]))
print(max(rows)[1] if rows else "")
PY
}

try_candidate() {
    local channel=beta candidate version="" reason previous doctor_log started
    local quick_log quick_parsed failure_task failure_log failure_error failure_candidate
    local install_status install_release_file
    local frontend_result frontend_log windows_result windows_log gate_result gate_log
    local frontend_status windows_status gate_status started_checks started_gate p_frontend p_windows
    say "try: quick desktop candidate -> $channel install -> checks"
    mkdir -p "$STATE"
    timing_root
    doctor_log="$STATE/ship-doctor.log"
    started="$(now_ns)"
    if ! doctor "$channel" >"$doctor_log" 2>&1; then
        timing_record doctor "$started"
        timing_table try
        reason="$(awk 'NF{line=$0} END{print line}' "$doctor_log" 2>/dev/null | tr -d '\r' | tr '\n' ' ')"
        [ -n "$reason" ] || reason="doctor failed"
        printf 'try: doctor failed: %s; fix it and rerun: bash %s try\n' \
            "${reason:0:2000}" "$ROOT/dev/release/release.sh" >&2
        exit 1
    fi
    timing_record doctor "$started"
    say "doctor: ok"
    quick_log="$STATE/ship-try-quick.log"
    REDUCTION_TIMING_EVIDENCE="${SHIP_TIMING_ROOT}/quick"
    export REDUCTION_TIMING_EVIDENCE
    started="$(now_ns)"
    if ! bash "$ROOT/dev/release/channels.sh" quick --desktop-only --channel "$channel" --defer-checks \
            >"$quick_log" 2>&1; then
        timing_record quick "$started"
        unset REDUCTION_TIMING_EVIDENCE
        failure_task="quick"
        failure_log="$quick_log"
        failure_error=""
        failure_candidate=""
        if [ -f "$STATE/internal/quick/last-failure.json" ]; then
            eval "$(python3 -B - "$STATE/internal/quick/last-failure.json" <<'PY'
import json,shlex,sys
try: record=json.loads(open(sys.argv[1],encoding='utf-8').read())
except Exception: record={}
print("failure_task="+shlex.quote(str(record.get("lane") or "quick")))
print("failure_log="+shlex.quote(str(record.get("log") or "")))
print("failure_error="+shlex.quote(str(record.get("error") or "")))
print("failure_candidate="+shlex.quote(str(record.get("candidate") or "")))
PY
)"
        fi
        [ -n "$failure_log" ] || failure_log="$quick_log"
        write_try_receipt "$channel" "$failure_candidate" "" "" failed "$failure_log" not-run \
            "" "" "" "" "" "" "" "" ""
        timing_table try
        reason="$(describe_failure_text "$failure_log" "" "$failure_task" "$failure_error")"
        printf 'try: quick build failed: %s\n' "$reason" >&2
        exit 1
    fi
    timing_record quick "$started"
    unset REDUCTION_TIMING_EVIDENCE
    quick_parsed="$(parse_quick_receipt "$quick_log")" || die "try: quick build returned no candidate"
    candidate="$(printf '%s\n' "$quick_parsed" | sed -n '1p')"
    version="$(printf '%s\n' "$quick_parsed" | sed -n '2p')"
    [ -n "$candidate" ] || die "try: quick build returned no candidate"
    [ -n "$version" ] || die "try: quick build returned no version"
    say "try: quick candidate $candidate"
    if ! bash "$ROOT/dev/release/channels.sh" quick-check "$channel" "$candidate"; then
        die "try: quick candidate $candidate cannot be installed into $channel; nothing was installed"
    fi
    write_try_receipt "$channel" "$candidate" "$version" "" passed "$quick_log" not-run \
        "" "" "" "" "" "" "" "" ""
    say "try: installing unsealed candidate $candidate"
    install_release_file="$SHIP_TIMING_ROOT/installed-release"
    started="$(now_ns)"
    install_status=0
    ( REDUCTION_INSTALL_RELEASE_FILE="$install_release_file" \
        install_desktop "$channel" "$version" "$candidate" ) || install_status=$?
    timing_record install "$started"
    if [ "$install_status" -ne 0 ]; then
        write_try_receipt "$channel" "$candidate" "$version" "" passed "$quick_log" failed \
            "" "" "" "" "" "" "" "" ""
        timing_table try
        # The installer may already have replaced files before its health or identity check failed.
        previous="$(previous_sealed_version "$channel" || true)"
        if [ -n "$previous" ]; then
            printf 'try: install failed; the program on this machine may be replaced and is not verified; restore: bash %s install %s %s\n' \
                "$ROOT/dev/release/release.sh" "$channel" "$previous" >&2
        else
            printf 'try: install failed; the program on this machine may be replaced and is not verified; no sealed %s version is available to restore\n' \
                "$channel" >&2
        fi
        exit 1
    fi
    INSTALLED_RELEASE="$(cat "$install_release_file" 2>/dev/null || true)"
    write_try_receipt "$channel" "$candidate" "$version" "${INSTALLED_RELEASE:-}" passed "$quick_log" passed \
        "" "" "" "" "" "" "" "" ""
    say "预览已装好，可以测了"
    frontend_result="$STATE/ship-try-frontend.json"
    frontend_log="$STATE/ship-try-frontend.log"
    windows_result="$STATE/ship-try-windows.json"
    windows_log="$STATE/ship-try-windows.log"
    gate_result="$STATE/ship-try-gate.json"
    gate_log="$STATE/ship-try-gate.log"
    rm -f "$frontend_result" "$windows_result" "$gate_result"
    say "try: running post-install checks (frontend, windows)"
    frontend_status=0
    windows_status=0
    started_checks="$(now_ns)"
    ( bash "$ROOT/dev/release/channels.sh" quick-checks "$candidate" frontend \
        --log "$frontend_log" --result "$frontend_result" >"$frontend_log" 2>&1 ) &
    p_frontend=$!
    ( bash "$ROOT/dev/release/channels.sh" quick-checks "$candidate" windows \
        --log "$windows_log" --result "$windows_result" >"$windows_log" 2>&1 ) &
    p_windows=$!
    wait "$p_frontend" || frontend_status=$?
    wait "$p_windows" || windows_status=$?
    timing_record frontend "$started_checks"
    timing_record windows "$started_checks"
    say "try: running the release gate after install"
    started_gate="$(now_ns)"
    gate_status=0
    ( bash "$ROOT/dev/release/channels.sh" quick-gate "$candidate" \
        --result "$gate_result" >"$gate_log" 2>&1 ) || gate_status=$?
    timing_record gate "$started_gate"
    write_try_receipt "$channel" "$candidate" "$version" "${INSTALLED_RELEASE:-}" passed "$quick_log" passed \
        "$frontend_result" "$frontend_log" "$frontend_status" \
        "$windows_result" "$windows_log" "$windows_status" \
        "$gate_result" "$gate_log" "$gate_status"
    if [ "$frontend_status" -eq 0 ] && [ "$windows_status" -eq 0 ] && [ "$gate_status" -eq 0 ]; then
        say "try: gate passed; frontend and windows checks passed; ${INSTALLED_RELEASE:-the unsealed candidate} remains installed"
        timing_table try
        return 0
    fi
    timing_table try
    [ "$frontend_status" -eq 0 ] || print_result_failures frontend "$frontend_result" "$frontend_log"
    [ "$windows_status" -eq 0 ] || print_result_failures windows "$windows_result" "$windows_log"
    [ "$gate_status" -eq 0 ] || print_result_failures verifyRelease "$gate_result" "$gate_log"
    previous="$(previous_sealed_version "$channel" || true)"
    if [ -n "$previous" ]; then
        printf 'try: failed; the unsealed install is kept; restore: bash %s install %s %s\n' \
            "$ROOT/dev/release/release.sh" "$channel" "$previous" >&2
    else
        printf 'try: failed; the unsealed install is kept; no sealed %s version is available to restore\n' \
            "$channel" >&2
    fi
    exit 1
}

ship() {
    local channel="$1" version="$2" seal candidate current
    seal="$(seal_path "$channel" "$version")"
    candidate=""
    timing_root
    say "ship: $channel $version"
    ship_run doctor doctor "$channel"
    say "doctor: ok"

    if [ -f "$seal" ]; then
        candidate="$(seal_candidate "$seal" || true)"
        if [ -n "$candidate" ]; then
            # A seal belongs to one source tree. Reusing it after the tree moved would publish
            # content that was never gated for this version; that needs a new version instead.
            current="$(current_internal_candidate || true)"
            if [ -n "$current" ] && [ "$current" != "$candidate" ]; then
                die "ship: $channel $version is already sealed from candidate $candidate, but this tree is $current; bump the version instead of reusing a stale seal"
            fi
        fi
    fi
    if [ -n "$candidate" ]; then
        say "internal: skipped (seal already names candidate $candidate)"
        say "prepare: skipped (seal already names candidate $candidate)"
        timing_skip internal
        timing_skip prepare
    else
        current=""
        current="$(current_internal_candidate || true)"
        if [ -n "$current" ] && [ "$(latest_internal_candidate || true)" = "$current" ] &&
                [ -f "$STATE/internal/$current/candidate.json" ]; then
            candidate="$current"
            say "internal: skipped (receipt matches candidate $candidate)"
            timing_skip internal
        else
            ship_timed_stage internal bash "$ROOT/dev/release/channels.sh" internal
            candidate="$(log_candidate "$STATE/ship-internal.log" || true)"
            if [ -z "$candidate" ]; then
                printf 'ship: internal failed: no candidate in the build receipt; resume: bash %s ship %s %s\n' \
                    "$ROOT/dev/release/release.sh" "$channel" "$version" >&2
                timing_table
                exit 1
            fi
            say "internal: ok $candidate"
        fi
        if [ -f "$seal" ] && [ "$(seal_candidate "$seal" || true)" = "$candidate" ]; then
            say "prepare: skipped (seal matches candidate $candidate)"
            timing_skip prepare
        else
            ship_timed_stage prepare prepare_phase "$channel" "$version" --candidate "$candidate"
            say "prepare: ok"
        fi
    fi

    if ship_receipt_matches install "$STATE/$channel/$version/ship-install.json" "$seal"; then
        say "install: skipped (receipt matches seal)"
        timing_skip install
    else
        ship_run install install_desktop "$channel" "$version"
        ship_write_receipt install "$STATE/$channel/$version/ship-install.json" "$seal"
        say "install: ok"
    fi
    timing_table
}

require_clean_tree() {
    local dirty
    dirty="$(git -C "$ROOT" status --porcelain --untracked-files=all)" ||
        die "cannot read the working tree status"
    if [ -n "$dirty" ]; then
        printf 'release: check requires a clean tree; commit or discard these files:\n' >&2
        printf '%s\n' "$dirty" >&2
        exit 1
    fi
}

check() {
    local log="$STATE/check-internal.log" started status reason candidate gate_reused no_reuse="${1:-}"
    require_clean_tree
    env_require "${ENV_INTERNAL[@]}"
    mkdir -p "$STATE" || exit 1
    started="$(now_ns)"
    timing_root
    REDUCTION_TIMING_EVIDENCE="${SHIP_TIMING_ROOT}/check"
    export REDUCTION_TIMING_EVIDENCE
    say "check: gating the current clean source"
    local check_status
    if [ -n "$no_reuse" ]; then
        check_status=0
        bash "$ROOT/dev/release/channels.sh" internal --no-gate-reuse >"$log" 2>&1 || check_status=$?
    else
        check_status=0
        bash "$ROOT/dev/release/channels.sh" internal >"$log" 2>&1 || check_status=$?
    fi
    if [ "$check_status" -ne 0 ]; then
        status="$check_status"
        timing_record check "$started"
        if grep -q '^verifyRelease summary:' "$log" 2>/dev/null; then
            awk '/^verifyRelease summary:/{found=1} found' "$log" >&2
        fi
        reason="$(grep -m1 '^verifyRelease summary:' "$log" 2>/dev/null | tr -d '\r')"
        [ -n "$reason" ] || reason="$(awk 'NF{line=$0} END{print line}' "$log" 2>/dev/null | tr -d '\r' | tr '\n' ' ')"
        [ -n "$reason" ] || reason="exit status $status"
        printf 'check: failed: %s; log: %s\n' "${reason:0:500}" "$log" >&2
        timing_table
        exit 1
    fi
    timing_record check "$started"
    candidate="$(log_candidate "$log" || true)"
    [ -n "$candidate" ] || die "check finished without a candidate receipt"
    say "check: candidate $candidate sealed; a following ship reuses it"
    if gate_reused="$(log_gate_reused "$log" || true)" && [ -n "$gate_reused" ]; then
        say "check: gate reused $gate_reused"
    fi
    timing_table
}

# Source the worker functions without dispatching a second release command.
[[ "${BASH_SOURCE[0]}" == "$0" ]] || return 0

cmd=${1:-status}
case "$cmd" in
    check|internal|quick|ship|try|prepare|install) acquire_release_lock ;;
esac
case "$cmd" in
    background) shift; [ "$#" -gt 0 ] || die "expected a background phase"; require_release_lock_free; background "$@" ;;
    doctor)
        [ "$#" -le 2 ] || die "usage: release.sh doctor [CHANNEL]"
        env_require REDUCTION_WINDOWS_JAVA_HOME REDUCTION_POWERSHELL
        doctor "${2:-beta}" ;;
    status)
        if [ "$#" -le 1 ]; then bash "$ROOT/dev/release/channels.sh" status
        else
            [ "$#" -eq 6 ] && [ "$2" = prepare ] || die "usage: release.sh status [prepare CHANNEL VERSION --candidate SHA256]"
            shift; promotion_args "$@"
            python3 -B "$ROOT/dev/release/prepare_run.py" status "$STATE" "$channel" "$version" "$candidate"
        fi ;;
    internal)
        [ "$#" -eq 1 ] || die "usage: release.sh internal"
        env_require "${ENV_INTERNAL[@]}"
        with_build_lock bash "$ROOT/dev/release/channels.sh" internal ;;
    quick)
        [ "$#" -le 2 ] || die "usage: release.sh quick [--desktop-only]"
        desktop_only=()
        if [ "$#" -eq 2 ]; then
            [ "$2" = --desktop-only ] || die "usage: release.sh quick [--desktop-only]"
            desktop_only=(--desktop-only)
        fi
        env_require "${ENV_INTERNAL[@]}"
        with_build_lock bash "$ROOT/dev/release/channels.sh" quick "${desktop_only[@]}" ;;
    early-checks)
        shift
        "${PYTHON:-python3}" -B "$ROOT/dev/release/early_checks.py" "$@" ;;
    check)
        case "$#" in
            1) with_build_lock check ;;
            2) [ "$2" = --no-gate-reuse ] || die "usage: release.sh check [--no-gate-reuse]"
               with_build_lock check --no-gate-reuse ;;
            *) die "usage: release.sh check [--no-gate-reuse]" ;;
        esac ;;
    ship)
        [ "$#" -eq 3 ] || die "usage: release.sh ship CHANNEL VERSION"
        channel="$2" version="$3"; validate_target "$channel" "$version"
        env_require "${ENV_RELEASE[@]}"
        with_build_lock ship "$channel" "$version" ;;
    try)
        [ "$#" -eq 1 ] || die "usage: release.sh try"
        env_require "${ENV_RELEASE[@]}"
        with_build_lock try_candidate ;;
    prepare)
        promotion_args "$@"
        env_require "${ENV_PREPARE[@]}"
        with_build_lock prepare_phase "$channel" "$version" "${promotion_options[@]}" ;;
    install)
        [ "$#" -eq 3 ] || die "usage: release.sh install CHANNEL VERSION"
        channel="$2" version="$3"; validate_target "$channel" "$version"
        env_require "${ENV_INSTALL[@]}"
        install_desktop "$channel" "$version" ;;
    prune)
        [ "$#" -le 2 ] || die "usage: release.sh prune [--apply]"
        prune_args=()
        case "${2:-}" in
            "") ;;
            --apply) prune_args+=(--apply) ;;
            *) die "usage: release.sh prune [--apply]" ;;
        esac
        python3 -B "$ROOT/dev/release/state_retention.py" "${prune_args[@]}" "$STATE" ;;
    stage)
        # Run any stage from the one manifest the same way the release does.
        [ "$#" -ge 2 ] || die "usage: release.sh stage {--list|NAME [--frozen] [ARGS...]}"
        stage_request="$2"
        shift 2
        case "$stage_request" in
            --list) exec "${PYTHON:-python3}" -B "$ROOT/dev/release/stages.py" list ;;
        esac
        stage_frozen=0
        if [ "${1:-}" = --frozen ]; then stage_frozen=1; shift; fi
        if [ "${1:-}" = -- ]; then shift; fi
        if [ "$stage_frozen" -eq 1 ]; then
            exec "${PYTHON:-python3}" -B "$ROOT/dev/release/check_frozen_source.py" --stage "$stage_request" -- "$@"
        else
            exec "${PYTHON:-python3}" -B "$ROOT/dev/release/stages.py" run "$stage_request" -- "$@"
        fi ;;
    *) die "usage: release.sh {doctor|status|check|early-checks|internal|quick|try|ship|prepare|install|prune|stage|background}" ;;
esac
