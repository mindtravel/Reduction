#!/usr/bin/env bash
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
export PATH="/opt/homebrew/bin:/usr/local/bin:$PATH"
. "$HERE/../../dev/build/env.sh"
cd "$ROOT"

if [ -z "${JAVA_HOME:-}" ]; then
    JAVA_HOME="$(/usr/libexec/java_home -F -v 17)"
    export JAVA_HOME
fi

if [ "${OVERRIDE_KOTLIN_BUILD_IDE_SUPPORTED:-}" = "YES" ]; then
    exit 0
fi

"$GRADLE" :runtime:dates:embedAndSignAppleFrameworkForXcode :assembleWebAssets :buildReleaseSkins :buildDocumentCatalog
