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
seal_value() {
    python3 - "$(seal_path "$1" "$2")" "$3" <<'PY'
import json,sys
with open(sys.argv[1], encoding="utf-8") as f: data=json.load(f)
value=data
for part in sys.argv[2].split("."):
    value=value[part]
print(value)
PY
}
current_version() {
    bash "$ROOT/dev/release/channels.sh" status 2>/dev/null | python3 -c \
        'import json,sys; d=json.load(sys.stdin); print(d[sys.argv[1]]["version"])' "$1"
}
next_version() {
    python3 - "$1" <<'PY'
import sys
parts=[int(x) for x in sys.argv[1].split(".")]
parts[-1]+=1
print(".".join(map(str,parts)))
PY
}
public_manifest() {
    curl -fsS --proto '=https' --proto-redir '=https' --max-time 30 -H 'Cache-Control: no-cache' \
        "https://ai.7-sunday.com/Reduction/$1/manifest.json"
}
lock_free() { flock -n "$ROOT/dist/.publish.lock" -c true >/dev/null 2>&1; }

doctor() {
    command -v curl >/dev/null || die "curl is required"
    command -v unzip >/dev/null || die "unzip is required"
    command -v python3 >/dev/null || die "python3 is required"
    [ -n "${REDUCTION_UPDATE_ROUTE_HELPER:-}" ] || die "set REDUCTION_UPDATE_ROUTE_HELPER in dev/local/local.env"
    [ -n "${REDUCTION_UPDATE_ROUTE_CONFIG_SHA256:-}" ] || die "set REDUCTION_UPDATE_ROUTE_CONFIG_SHA256 in dev/local/local.env"
    [ -f "$ROOT/dev/local/keystore.properties" ] || die "missing dev/local/keystore.properties"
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
    if [ -f "$(seal_path "$channel" "$version")" ]; then
        say "prepare: existing seal for $channel $version"
        return
    fi
    say "prepare: $channel $version"
    bash "$ROOT/dev/release/channels.sh" prepare "$channel" "$version" ${3:-}
}

promote_phase() {
    local channel="$1" version="$2"
    if [ ! -f "$(seal_path "$channel" "$version")" ]; then
        die "no seal for $channel $version; run prepare first"
    fi
    say "promote: waiting for the desktop approval window"
    bash "$ROOT/dev/release/channels.sh" promote "$channel" "$version"
}

verify_phase() {
    local channel="$1" version="$2"
    local published
    published="$(public_manifest "$channel")"
    python3 - "$(seal_path "$channel" "$version")" "$published" <<'PY'
import json,sys
seal=json.load(open(sys.argv[1], encoding="utf-8")); public=json.loads(sys.argv[2])
assert public["versionName"]==seal["version"], "public version differs from seal"
assert public["versionCode"]==seal["code"], "public code differs from seal"
assert public["sha256"]==seal["android"], "public APK digest differs from seal"
assert public.get("channel")==seal["channel"], "public channel differs from seal"
PY
    say "verify: public $channel $version matches seal"
}

install_desktop() {
    local channel="$1" version="$2"
    local zip temp installer
    zip="$STATE/$channel/$version/Reduction-Windows-x64-v$version.zip"
    [ -f "$zip" ] || die "missing Windows ZIP: $zip"
    temp="/mnt/c/Users/mindtravel/AppData/Local/Temp/Reduction-$version"
    rm -rf "$temp" && mkdir -p "$temp"
    unzip -q "$zip" -d "$temp"
    installer="$(wslpath -w "$temp/install-package.ps1")"
    say "install: $channel $version"
    if ! "$POWERSHELL" -NoProfile -ExecutionPolicy Bypass -File "$installer"; then
        say "install: activation failed; running recovery once"
        "$POWERSHELL" -NoProfile -ExecutionPolicy Bypass -File "$installer" -Recover ||
            die "desktop activation failed; recovery remains pending"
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
    doctor) doctor ;;
    status) bash "$ROOT/dev/release/channels.sh" status ;;
    release)
        channel=${2:-beta}
        [ "$channel" = beta ] || die "this entry currently publishes beta only"
        doctor
        version=${3:-}
        [ -n "$version" ] || version="$(next_version "$(current_version "$channel")")"
        say "release: $channel $version"
        prepare_phase "$channel" "$version"
        promote_phase "$channel" "$version"
        verify_phase "$channel" "$version"
        install_desktop "$channel" "$version"
        ;;
    prepare) channel=${2:-beta}; version=${3:-$(next_version "$(current_version "$channel")")}; doctor; prepare_phase "$channel" "$version" ;;
    promote) channel=${2:-beta}; version=${3:?usage: release.sh promote beta VERSION}; doctor; promote_phase "$channel" "$version" ;;
    verify) channel=${2:-beta}; version=${3:?usage: release.sh verify beta VERSION}; verify_phase "$channel" "$version" ;;
    install) channel=${2:-beta}; version=${3:?usage: release.sh install beta VERSION}; install_desktop "$channel" "$version" ;;
    *) die "usage: release.sh {doctor|status|release|prepare|promote|verify|install}" ;;
esac
