#!/usr/bin/env bash
# One machine-wide lock for local builds. Release gates run timing-sensitive
# tests, so a parallel Gradle build makes the gate fail; builds wait here.
set -euo pipefail

build_lock_path() {
    printf '%s\n' "${XDG_STATE_HOME:-$HOME/.local/state}/reduction/build.lock"
}

with_build_lock() {
    local path status fd previous
    if [ "$#" -eq 0 ]; then
        printf 'usage: with_build_lock COMMAND [ARG...]\n' >&2
        return 2
    fi
    # A release stage already holding the lock must not wait on itself.
    if [ -n "${REDUCTION_BUILD_LOCK_HELD:-}" ]; then
        "$@"
        return
    fi
    path="$(build_lock_path)"
    mkdir -p "$(dirname "$path")"
    exec {fd}>"$path"
    if ! flock -n "$fd"; then
        printf 'build-lock: waiting for another build to release %s\n' "$path" >&2
        flock "$fd"
    fi
    previous="${REDUCTION_BUILD_LOCK_HELD:-}"
    export REDUCTION_BUILD_LOCK_HELD="$path"
    if "$@"; then status=0; else status=$?; fi
    if [ -n "$previous" ]; then
        export REDUCTION_BUILD_LOCK_HELD="$previous"
    else
        unset REDUCTION_BUILD_LOCK_HELD
    fi
    exec {fd}>&-
    return "$status"
}

if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
    case "${1:-}" in
        path) build_lock_path ;;
        with_build_lock) shift; with_build_lock "$@" ;;
        *) with_build_lock "$@" ;;
    esac
fi
