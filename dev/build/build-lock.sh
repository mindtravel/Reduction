#!/usr/bin/env bash
# One machine-wide lock for local builds. Release gates run timing-sensitive
# tests, so a parallel Gradle build makes the gate fail; builds wait here.
set -euo pipefail

build_lock_path() {
    printf '%s\n' "${XDG_STATE_HOME:-$HOME/.local/state}/reduction/build.lock"
}

build_slots() {
    printf '%s\n' "${REDUCTION_TASK_BUILD_SLOTS:-2}"
}

sanitize_command() {
    printf '%s' "$*" | tr '\r\n\t' '   '
}

process_alive() {
    local pid="$1" stat rest state
    [[ "$pid" =~ ^[0-9]+$ ]] || return 1
    kill -0 "$pid" 2>/dev/null || return 1
    [ -r "/proc/$pid/stat" ] || return 0
    if ! stat="$(<"/proc/$pid/stat")"; then
        return 1
    fi
    rest="${stat##*) }"
    state="${rest%% *}"
    [ "$state" != Z ]
}

report_metadata_holders() {
    local path="$1" skip="$2" kind pid rest found=1
    [ -r "$path" ] || return 1
    while read -r kind pid rest || [ -n "${kind:-}" ]; do
        case "$kind" in
            exclusive|exclusive-waiting|shared|slot) ;;
            *) continue ;;
        esac
        [ -n "${pid:-}" ] || continue
        [ "$pid" = "$skip" ] && continue
        process_alive "$pid" || continue
        printf 'build-lock: held by pid %s: %s\n' "$pid" "${rest:-}" >&2
        found=0
    done < "$path"
    return "$found"
}

report_proc_lock_holders() {
    local path="$1" skip="$2"
    python3 - "$path" "$skip" >&2 <<'PY'
import os
import sys
path, skip = sys.argv[1], int(sys.argv[2]) if sys.argv[2] else -1
try:
    info = os.stat(path)
except OSError:
    raise SystemExit(1)
target = f"{os.major(info.st_dev):02x}:{os.minor(info.st_dev):02x}:{info.st_ino}"
try:
    lines = open("/proc/locks", encoding="utf-8").read().splitlines()
except OSError:
    lines = []
rows = []
seen = set()


def command_of(pid):
    try:
        return open(f"/proc/{pid}/cmdline", "rb").read().replace(b"\0", b" ").decode(errors="replace").strip()
    except OSError:
        return "unknown"


for line in lines:
    parts = line.split()
    if "FLOCK" not in parts or "->" in parts or target not in parts:
        continue
    try:
        pid = int(parts[parts.index(target) - 1])
    except (ValueError, IndexError):
        continue
    if pid == skip or pid in seen:
        continue
    seen.add(pid)
    rows.append((pid, command_of(pid)))
if not rows:
    resolved = os.path.realpath(path)
    for entry in os.listdir("/proc"):
        if not entry.isdigit():
            continue
        pid = int(entry)
        if pid == skip or pid == os.getpid() or pid in seen:
            continue
        try:
            fds = os.listdir(f"/proc/{pid}/fd")
        except OSError:
            continue
        for fd in fds:
            try:
                if os.path.realpath(f"/proc/{pid}/fd/{fd}") != resolved:
                    continue
            except OSError:
                continue
            seen.add(pid)
            rows.append((pid, command_of(pid)))
            break
for pid, command in rows:
    print(f"build-lock: held by pid {pid}: {command}")
raise SystemExit(0 if rows else 1)
PY
}

report_file_holders() {
    local path="$1" skip="$2"
    if report_metadata_holders "$path" "$skip"; then
        return 0
    fi
    if report_proc_lock_holders "$path" "$skip"; then
        return 0
    fi
    printf 'build-lock: holder pid unknown for %s\n' "$path" >&2
    return 1
}

report_slot_holders() {
    local state="$1" slots="$2" i path any=1
    for i in $(seq 1 "$slots"); do
        path="$state/task-build.$i.lock"
        if report_metadata_holders "$path" "$$"; then
            any=0
        fi
    done
    if [ "$any" -eq 1 ]; then
        for i in $(seq 1 "$slots"); do
            path="$state/task-build.$i.lock"
            if report_proc_lock_holders "$path" "$$"; then
                any=0
            fi
        done
    fi
    if [ "$any" -eq 1 ]; then
        printf 'build-lock: holder pid unknown for task build slots\n' >&2
    fi
}

exclusive_marker_live() {
    local path="$1" skip="$2" kind pid rest
    [ -r "$path" ] || return 1
    while read -r kind pid rest || [ -n "${kind:-}" ]; do
        case "$kind" in
            exclusive|exclusive-waiting) ;;
            *) continue ;;
        esac
        [ "$pid" = "$skip" ] && continue
        process_alive "$pid" && return 0
    done < "$path"
    return 1
}

process_holds_path() {
    local path="$1" target fd link
    target="$(readlink -f "$path" 2>/dev/null || printf '%s' "$path")"
    for fd in /proc/"$$"/fd/*; do
        [ -e "$fd" ] || continue
        link="$(readlink "$fd" 2>/dev/null || true)"
        [ "$link" = "$target" ] && return 0
        [ -n "$link" ] && [ "$(readlink -f "$link" 2>/dev/null || true)" = "$target" ] && return 0
    done
    return 1
}

wait_for_exclusive() {
    local path="$1" fd
    printf 'build-lock: waiting for another build to release %s\n' "$path" >&2
    report_file_holders "$path" "$$" || true
    exec {fd}<>"$path"
    flock -x "$fd"
    exec {fd}>&-
}

with_build_slot() {
    local path state slots gate fd slot_fd slot_path command status i
    if [ "$#" -eq 0 ]; then
        printf 'usage: with_build_slot COMMAND [ARG...]\n' >&2
        return 2
    fi
    if [ -n "${REDUCTION_BUILD_LOCK_HELD:-}" ] || [ -n "${REDUCTION_BUILD_SLOT_HELD:-}" ]; then
        "$@"
        return
    fi
    path="$(build_lock_path)"
    state="$(dirname "$path")"
    slots="$(build_slots)"
    command="$(sanitize_command "$@")"
    mkdir -p "$state"
    while :; do
        exec {gate}<>"$path"
        if ! flock -sn "$gate"; then
            printf 'build-lock: waiting for another build to release %s\n' "$path" >&2
            report_file_holders "$path" "$$" || true
            flock -s "$gate"
            exec {gate}>&-
            continue
        fi
        if exclusive_marker_live "$path" "$$"; then
            exec {gate}>&-
            wait_for_exclusive "$path"
            continue
        fi
        break
    done
    slot_fd=""
    for i in $(seq 1 "$slots"); do
        slot_path="$state/task-build.$i.lock"
        exec {fd}<>"$slot_path"
        if flock -n "$fd"; then
            slot_fd="$fd"
            break
        fi
        exec {fd}>&-
    done
    if [ -z "$slot_fd" ]; then
        printf 'build-lock: waiting for a task build slot to be released\n' >&2
        report_slot_holders "$state" "$slots"
        slot_path="$state/task-build.1.lock"
        exec {slot_fd}<>"$slot_path"
        flock "$slot_fd"
    fi
    printf 'slot %s %s\n' "$$" "$command" > "$slot_path"
    exec {gate}>&-
    export REDUCTION_BUILD_SLOT_HELD="$slot_path"
    if "$@"; then status=0; else status=$?; fi
    unset REDUCTION_BUILD_SLOT_HELD
    : > "$slot_path"
    exec {slot_fd}>&-
    return "$status"
}

with_build_lock() {
    local path state slots gate fd status i slot_path command
    local -a slot_fds=()
    if [ "$#" -eq 0 ]; then
        printf 'usage: with_build_lock COMMAND [ARG...]\n' >&2
        return 2
    fi
    if [ -n "${REDUCTION_BUILD_LOCK_HELD:-}" ]; then
        "$@"
        return
    fi
    path="$(build_lock_path)"
    state="$(dirname "$path")"
    slots="$(build_slots)"
    command="$(sanitize_command "$@")"
    mkdir -p "$state"
    printf 'exclusive-waiting %s %s\n' "$$" "$command" >> "$path"
    exec {gate}<>"$path"
    if ! flock -n -x "$gate"; then
        printf 'build-lock: waiting for another build to release %s\n' "$path" >&2
        report_file_holders "$path" "$$" || true
        flock -x "$gate"
    fi
    printf 'exclusive-waiting %s %s\n' "$$" "$command" > "$path"
    for i in $(seq 1 "$slots"); do
        slot_path="$state/task-build.$i.lock"
        if process_holds_path "$slot_path"; then
            continue
        fi
        exec {fd}<>"$slot_path"
        if ! flock -n "$fd"; then
            printf 'build-lock: waiting for a task build slot to be released %s\n' "$slot_path" >&2
            report_file_holders "$slot_path" "$$" || true
            flock "$fd"
        fi
        : > "$slot_path"
        slot_fds+=("$fd")
    done
    printf 'exclusive %s %s\n' "$$" "$command" > "$path"
    export REDUCTION_BUILD_LOCK_HELD="$path"
    if "$@"; then status=0; else status=$?; fi
    unset REDUCTION_BUILD_LOCK_HELD
    for fd in "${slot_fds[@]}"; do
        exec {fd}>&-
    done
    : > "$path"
    exec {gate}>&-
    return "$status"
}

if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
    case "${1:-}" in
        path) build_lock_path ;;
        with_build_lock) shift; with_build_lock "$@" ;;
        with_build_slot) shift; with_build_slot "$@" ;;
        *) with_build_lock "$@" ;;
    esac
fi
