#!/usr/bin/env bash
set -eu
here=$(cd "$(dirname "$0")" && pwd)
"$here/start.sh"
url="${REDUCTION_URL:-}"
if [[ -z $url ]]; then
  defaults="$here/../../runtime/api/resources/desktop-defaults.json"
  read -r host port < <(python3 -c 'import json, sys; d = json.load(open(sys.argv[1])); print(d["bindHost"], d["port"])' "$defaults")
  url="http://$host:${REDUCTION_PORT:-$port}"
fi
for attempt in {1..60}; do
  if curl -fsS --max-time 1 "$url/index.html" -o /dev/null; then
    for browser in google-chrome chromium chromium-browser; do
      if command -v "$browser" >/dev/null; then
        exec "$browser" --app="$url"
      fi
    done
    echo "Install Chrome or Chromium in Linux to open the Reduction panel." >&2
    exit 1
  fi
  sleep 0.5
done
echo "Reduction did not respond at $url" >&2
exit 1
