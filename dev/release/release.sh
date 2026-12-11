#!/usr/bin/env bash
# One release entry point: doctor -> internal -> prepare -> desktop install -> promote -> public readback.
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
    local index line
    say "timing: ship stage wall times"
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
ENV_PROMOTE=(REDUCTION_POWERSHELL)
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
channel_prefix() {
    case "$1" in
        beta) printf 'beta/' ;;
        stable) printf '' ;;
        *) die "channel must be beta or stable" ;;
    esac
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
public_manifest() {
    local prefix
    prefix="$(channel_prefix "$1")"
    curl -fsS --proto '=https' --proto-redir '=https' --max-time 30 -H 'Cache-Control: no-cache' \
        "https://ai.7-sunday.com/Reduction/${prefix}manifest.json"
}
public_download_contract() {
    local prefix
    prefix="$(channel_prefix "$1")"
    curl -fsS --proto '=https' --proto-redir '=https' --max-time 30 \
        "https://ai.7-sunday.com/Reduction/${prefix}downloads-contract.json"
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
        suffix="; nothing was published"
    fi
    printf 'ship: %s failed: %s%s; resume: bash %s ship %s %s\n' \
        "$stage" "${reason:0:2000}" "$suffix" "$ROOT/dev/release/release.sh" "$channel" "$version" >&2
    timing_table
    exit 1
}

doctor() {
    local channel="${1:-beta}"
    validate_channel "$channel"
    command -v curl >/dev/null || die "curl is required"
    command -v unzip >/dev/null || die "unzip is required"
    command -v python3 >/dev/null || die "python3 is required"
    if [ "${REDUCTION_UPDATE_PUBLISH:-}" != files ]; then
        [ -n "${REDUCTION_UPDATE_ROUTE_HELPER:-}" ] || die "set REDUCTION_UPDATE_ROUTE_HELPER in dev/local/local.env"
        [ -n "${REDUCTION_UPDATE_ROUTE_CONFIG_SHA256:-}" ] || die "set REDUCTION_UPDATE_ROUTE_CONFIG_SHA256 in dev/local/local.env"
        # The helper normally lives on the update host; publishing then needs that host's interpreter.
        [ -e "$REDUCTION_UPDATE_ROUTE_HELPER" ] 2>/dev/null || [ -n "${REDUCTION_SANDBOX_PYTHON:-}" ] ||
            die "set REDUCTION_SANDBOX_PYTHON in dev/local/local.env (the update host's Python for the route helper)"
    fi
    [ -f "${REDUCTION_ANDROID_KEYSTORE_PROPERTIES:-$ROOT/dev/local/keystore.properties}" ] ||
        die "missing configured Android keystore properties"
    mkdir -p "$ROOT/dist" || die "cannot create release lock directory: $ROOT/dist"
    lock_free || die "another release or local build holds dist/.publish.lock"
    public_manifest "$channel" >/dev/null || die "public $channel manifest is unreachable"
    if [ "${REDUCTION_UPDATE_PUBLISH:-}" != files ]; then
        public_download_contract "$channel" >/dev/null ||
            die "public $channel download contract is unreachable; deploy the frozen route bundle first"
    fi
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
                REDUCTION_SANDBOX_PYTHON \
                REDUCTION_UPDATE_MANIFEST REDUCTION_UPDATE_HOST REDUCTION_UPDATE_DIR REDUCTION_UPDATE_PUBLIC_DIR \
                REDUCTION_UPDATE_WINDOWS_INTERFACE REDUCTION_UPDATE_WINDOWS_BIN REDUCTION_UPDATE_HTTPS_ORIGIN_IP \
                REDUCTION_ANDROID_CERT_SHA256 REDUCTION_ANDROID_KEYSTORE_PROPERTIES \
                REDUCTION_UPDATE_ROUTE_HELPER REDUCTION_UPDATE_ROUTE_CONFIG_SHA256 \
                REDUCTION_UPDATE_PUBLISH \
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

promote_phase() {
    local channel="$1" version="$2"
    shift 2
    if [ ! -f "$(seal_path "$channel" "$version")" ]; then
        die "no seal for $channel $version; run prepare first"
    fi
    say "promote: publishing $channel $version"
    bash "$ROOT/dev/release/channels.sh" promote "$channel" "$version" "$@"
}

verify_phase() {
    local channel="$1" version="$2"
    # Preserve the complete response bytes, including trailing newlines. This is
    # an identity check; promote still owns the full public artifact readback.
    public_manifest "$channel" | python3 -c '
import hashlib,json,sys
seal=json.load(open(sys.argv[1], encoding="utf-8"))
raw=sys.stdin.buffer.read()
public=json.loads(raw)
checks=(
    (seal["channel"]==sys.argv[2], "seal channel differs from request"),
    (seal["version"]==sys.argv[3], "seal version differs from request"),
    (hashlib.sha256(raw).hexdigest()==seal["manifest"], "public manifest digest differs from seal"),
    (public["versionName"]==seal["version"], "public version differs from seal"),
    (public["versionCode"]==seal["code"], "public code differs from seal"),
    (public["sha256"]==seal["android"], "public APK digest differs from seal"),
)
for valid,message in checks:
    if not valid: raise SystemExit(message)
' "$(seal_path "$channel" "$version")" "$channel" "$version"
    say "verify: public $channel $version matches seal"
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

install_desktop() {
    local channel="$1" version="$2"
    local zip temp installer install_name health sealed_release sealed_manifest release
    zip="$STATE/$channel/$version/Reduction-Windows-x64-v$version.zip"
    [ -f "$zip" ] || die "missing Windows ZIP: $zip"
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
            say "install: skipped ($release is installed and running)"
            return 0
        fi
    fi
    temp="${REDUCTION_WINDOWS_TEMP%/}/Reduction-$version"
    rm -rf "$temp" && mkdir -p "$temp"
    unzip -q "$zip" -d "$temp"
    installer="$(wslpath -w "$temp/install-package.ps1")"
    say "install: $channel $version"
    # The installer's own bounded waits, one after another: 60 s installation lock, two 68 s
    # relay drains, the 120 s relay pause operation, the 75 s supervisor stop wait, 15 s pet
    # stop and 15 s backend stop, the 60 s launcher lock, 10 s backend readiness, 10 s page,
    # 10 s identity, 2 s pet startup check, the 120 s relay activate operation, the 35 s relay
    # health wait and the 5 s transactional rename. They add up to 673 s.
    installer_timeout="${REDUCTION_INSTALL_TIMEOUT_SECONDS:-673}"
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
    python3 - "$version" "$health" <<'PY' || exit 1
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
PY
}

ship() {
    local channel="$1" version="$2" seal candidate current verified
    seal="$(seal_path "$channel" "$version")"
    verified="$STATE/$channel/$version/verified.json"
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
    if ship_receipt_matches promote "$verified" "$seal"; then
        say "promote: skipped (verified receipt matches seal)"
        timing_skip promote
    else
        ship_run promote promote_phase "$channel" "$version" --candidate "$candidate"
        say "promote: ok"
    fi
    if ship_receipt_matches verify "$STATE/$channel/$version/ship-verify.json" "$seal"; then
        say "verify: skipped (receipt matches seal)"
        timing_skip verify
    else
        ship_run verify verify_phase "$channel" "$version"
        ship_write_receipt verify "$STATE/$channel/$version/ship-verify.json" "$seal"
        say "verify: ok"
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
        reason="$(awk 'NF{line=$0} END{print line}' "$log" 2>/dev/null | tr -d '\r' | tr '\n' ' ')"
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
    check|internal|quick|ship|prepare|promote|verify|install|release|rollback) acquire_release_lock ;;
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
    release)
        promotion_args "$@"
        env_require "${ENV_RELEASE[@]}"
        say "release: $channel $version"
        with_build_lock prepare_phase "$channel" "$version" "${prepare_options[@]}"
        install_desktop "$channel" "$version"
        promote_phase "$channel" "$version" "${promotion_options[@]}"
        verify_phase "$channel" "$version"
        ;;
    prepare)
        promotion_args "$@"
        env_require "${ENV_PREPARE[@]}"
        with_build_lock prepare_phase "$channel" "$version" "${promotion_options[@]}" ;;
    promote)
        promotion_args "$@"
        env_require "${ENV_PROMOTE[@]}"
        doctor "$channel"
        promote_phase "$channel" "$version" "${promotion_options[@]}" ;;
    verify|install)
        [ "$#" -eq 3 ] || die "usage: release.sh $cmd CHANNEL VERSION"
        channel="$2" version="$3"; validate_target "$channel" "$version"
        if [ "$cmd" = verify ]; then
            env_require
            verify_phase "$channel" "$version"
        else
            env_require "${ENV_INSTALL[@]}"
            install_desktop "$channel" "$version"
        fi
        ;;
    rollback)
        [ "$#" -eq 2 ] || die "usage: release.sh rollback CHANNEL"
        channel="$2"; validate_channel "$channel"
        env_require
        bash "$ROOT/dev/release/channels.sh" rollback "$channel" ;;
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
    *) die "usage: release.sh {doctor|status|check|internal|quick|ship|release|prepare|promote|verify|install|rollback|prune|stage|background}" ;;
esac
