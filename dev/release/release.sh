#!/usr/bin/env bash
# One release entry point: doctor -> prepare -> promote -> public readback -> desktop update.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
. "$ROOT/dev/build/env.sh"
STATE="${HOME}/.local/state/reduction/channels"
POWERSHELL="/mnt/c/Windows/System32/WindowsPowerShell/v1.0/powershell.exe"

say() { printf '%s\n' "$*"; }
die() { printf 'release: %s\n' "$*" >&2; exit 1; }
seal_path() { printf '%s/%s/%s/seal.json' "$STATE" "$1" "$2"; }
validate_target() {
    [ "$1" = beta ] || [ "$1" = stable ] || die "channel must be beta or stable"
    [[ "$2" =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]] || die "version must be explicit X.Y.Z"
}
promotion_args() {
    { [ "$#" -eq 5 ] || [ "$#" -eq 7 ]; } && [ "$4" = --candidate ] ||
        die "usage: release.sh $1 CHANNEL VERSION --candidate SHA256 [--minimum-version-code CODE]"
    channel="$2" version="$3" candidate="$5"
    validate_target "$channel" "$version"
    [[ "$candidate" =~ ^[a-f0-9]{64}$ ]] || die "candidate must be an explicit SHA-256"
    promotion_options=(--candidate "$candidate")
    if [ "$#" -eq 7 ]; then
        [ "$6" = --minimum-version-code ] && [[ "$7" =~ ^[1-9][0-9]*$ ]] &&
            [ "${#7}" -le 10 ] && [ "$7" -le 2147483647 ] ||
            die "minimum version code must be an integer from 1 to 2147483647"
        promotion_options+=(--minimum-version-code "$7")
    fi
}
public_manifest() {
    local prefix=""
    [ "$1" != beta ] || prefix="beta/"
    curl -fsS --proto '=https' --proto-redir '=https' --max-time 30 -H 'Cache-Control: no-cache' \
        "https://ai.7-sunday.com/Reduction/${prefix}manifest.json"
}
lock_free() { flock -n "$ROOT/dist/.publish.lock" -c true >/dev/null 2>&1; }

doctor() {
    command -v curl >/dev/null || die "curl is required"
    command -v unzip >/dev/null || die "unzip is required"
    command -v python3 >/dev/null || die "python3 is required"
    [ -n "${REDUCTION_UPDATE_ROUTE_HELPER:-}" ] || die "set REDUCTION_UPDATE_ROUTE_HELPER in dev/local/local.env"
    [ -n "${REDUCTION_UPDATE_ROUTE_CONFIG_SHA256:-}" ] || die "set REDUCTION_UPDATE_ROUTE_CONFIG_SHA256 in dev/local/local.env"
    [ -f "$ROOT/dev/local/keystore.properties" ] || die "missing dev/local/keystore.properties"
    mkdir -p "$ROOT/dist" || die "cannot create release lock directory: $ROOT/dist"
    lock_free || die "another release or local build holds dist/.publish.lock"
    public_manifest beta >/dev/null || die "public beta manifest is unreachable"
    curl -fsS --proto '=https' --proto-redir '=https' --max-time 30 \
        "https://ai.7-sunday.com/Reduction/beta/downloads-contract.json" >/dev/null ||
        die "public download contract is unreachable; deploy the frozen route bundle first"
    [ -n "${REDUCTION_WINDOWS_JAVA_HOME:-}" ] || die "set REDUCTION_WINDOWS_JAVA_HOME for Windows acceptance"
    say "doctor: ok"
}

prepare_phase() {
    local channel="$1" version="$2"
    shift 2
    say "prepare: $channel $version"
    bash "$ROOT/dev/release/channels.sh" prepare "$channel" "$version" "$@"
}

promote_phase() {
    local channel="$1" version="$2"
    shift 2
    if [ ! -f "$(seal_path "$channel" "$version")" ]; then
        die "no seal for $channel $version; run prepare first"
    fi
    say "promote: waiting for the desktop approval window"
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

install_desktop() {
    local channel="$1" version="$2"
    local zip temp installer
    zip="$STATE/$channel/$version/Reduction-Windows-x64-v$version.zip"
    [ -f "$zip" ] || die "missing Windows ZIP: $zip"
    python3 - "$(seal_path "$channel" "$version")" "$STATE/$channel/$version/verified.json" "$zip" "$channel" "$version" <<'PY'
import hashlib,json,sys
from pathlib import Path
for name in sys.argv[1:3]:
    if not Path(name).is_file(): raise SystemExit("missing publication identity: " + name)
seal=json.loads(Path(sys.argv[1]).read_bytes())
verified=json.loads(Path(sys.argv[2]).read_bytes())
if seal["channel"]!=sys.argv[4] or seal["version"]!=sys.argv[5]:
    raise SystemExit("installation target differs from seal")
for key in ("candidate","manifest","channel","version","code"):
    if verified.get(key)!=seal[key]: raise SystemExit("publication receipt differs from seal: " + key)
digest=hashlib.sha256()
with open(sys.argv[3], "rb") as package:
    for block in iter(lambda: package.read(1024*1024), b""): digest.update(block)
if digest.hexdigest()!=seal["windows"]: raise SystemExit("Windows ZIP digest differs from seal")
PY
    temp="/mnt/c/Users/mindtravel/AppData/Local/Temp/Reduction-$version"
    rm -rf "$temp" && mkdir -p "$temp"
    unzip -q "$zip" -d "$temp"
    installer="$(wslpath -w "$temp/install-package.ps1")"
    say "install: $channel $version"
    if ! "$POWERSHELL" -NoProfile -ExecutionPolicy Bypass -File "$installer"; then
        say "install: activation failed; running recovery once"
        "$POWERSHELL" -NoProfile -ExecutionPolicy Bypass -File "$installer" -Recover ||
            die "desktop activation failed; recovery remains pending"
        die "desktop activation failed; recovery completed but target installation is not complete"
    fi
    "$POWERSHELL" -NoProfile -NonInteractive -Command '
        $dir=Join-Path $env:LOCALAPPDATA "Reduction-beta"
        $config=Get-Content (Join-Path $dir "installation.json") -Raw | ConvertFrom-Json
        $port=[int]$config.BackendPort
        for($i=0;$i -lt 60;$i++){
            try { $r=Invoke-WebRequest -UseBasicParsing -Uri ("http://127.0.0.1:"+$port+"/runtime-identity.json") -TimeoutSec 3
                  if($r.StatusCode -eq 200){ Write-Output ("desktop: ready on "+$port); exit 0 } } catch {}
            Start-Sleep -Seconds 2
        }
        Write-Error "desktop backend did not become ready"
    ' || die "desktop backend health check failed"
}

cmd=${1:-status}
case "$cmd" in
    doctor) [ "$#" -eq 1 ] || die "usage: release.sh doctor"; doctor ;;
    status) [ "$#" -le 1 ] || die "usage: release.sh status"; bash "$ROOT/dev/release/channels.sh" status ;;
    internal) [ "$#" -eq 1 ] || die "usage: release.sh internal"; bash "$ROOT/dev/release/channels.sh" internal ;;
    release)
        promotion_args "$@"
        [ "$channel" = beta ] || die "this entry currently publishes beta only"
        doctor
        say "release: $channel $version"
        prepare_phase "$channel" "$version" "${promotion_options[@]}"
        promote_phase "$channel" "$version" "${promotion_options[@]}"
        verify_phase "$channel" "$version"
        install_desktop "$channel" "$version"
        ;;
    prepare) promotion_args "$@"; doctor; prepare_phase "$channel" "$version" "${promotion_options[@]}" ;;
    promote) promotion_args "$@"; doctor; promote_phase "$channel" "$version" "${promotion_options[@]}" ;;
    verify|install)
        [ "$#" -eq 3 ] || die "usage: release.sh $cmd CHANNEL VERSION"
        channel="$2" version="$3"; validate_target "$channel" "$version"
        if [ "$cmd" = verify ]; then
            verify_phase "$channel" "$version"
        else
            [ "$channel" = beta ] || die "this entry currently installs beta only"
            install_desktop "$channel" "$version"
        fi
        ;;
    *) die "usage: release.sh {doctor|status|internal|release|prepare|promote|verify|install}" ;;
esac
