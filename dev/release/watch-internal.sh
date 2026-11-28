#!/usr/bin/env bash
# The unit checks the selected branch before entering the checkout.
set -euo pipefail
umask 077
export REDUCTION_INTERNAL_BRANCH="$1"
state="$HOME/.local/state/reduction/channels"
mkdir -p -- "$state"
log="$state/internal-worker.log"
if [[ -e "$log" && $(stat -c %s "$log") -gt 2097152 ]]; then mv -f -- "$log" "$log.previous"; fi
exec >> "$log" 2>&1
date --utc --iso-8601=seconds
exec /bin/bash "$(dirname "${BASH_SOURCE[0]}")/channels.sh" internal
