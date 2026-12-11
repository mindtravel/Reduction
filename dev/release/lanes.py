"""Choose which internal build lanes a set of changed source paths needs.

The table is the contract: a path belongs to the lanes that depend on it. A path
outside the table is never treated as "nothing changed"; it selects every lane.
"""
import hashlib

LANES = ("desktop", "android", "windows-package", "frontend", "models")
ALL_LANES = frozenset(LANES)

# Longest matching prefix wins. Directory prefixes end with "/", file rules are exact.
# windows-package embeds the desktop JAR, so its input hash also includes the desktop
# lane (see lane_inputs); the table itself only names what the path directly affects.
LANE_RULES = (
    ("dev/build/models/", frozenset({"models", "desktop"})),
    ("dev/release/config/model-plugins.json", frozenset({"models"})),
    ("platform/android/resources/assets/", frozenset({"models", "android"})),
    ("platform/android/libs/", frozenset({"models", "android"})),
    ("device/android/src/main/assets/", frozenset({"models", "android"})),
    ("device/android/libs/", frozenset({"models", "android"})),
    ("app/src/main/assets/", frozenset({"models", "android"})),
    ("platform/android/", frozenset({"android"})),
    ("device/android/", frozenset({"android"})),
    ("platform/windows/", frozenset({"desktop", "windows-package"})),
    ("device/windows/", frozenset({"desktop", "windows-package"})),
    ("app/", frozenset({"desktop", "android"})),
    ("shared/web/", frozenset({"frontend", "desktop"})),
    ("plugin/skin/", frozenset({"frontend", "desktop"})),
    ("plugin/harness/superagent/panel/", frozenset({"frontend", "desktop"})),
    ("dev/build/assemble-web-assets.mjs", frozenset({"frontend", "desktop"})),
    ("dev/build/web-layout.json", frozenset({"frontend", "desktop"})),
    ("dev/build/build-skins.mjs", frozenset({"frontend", "desktop"})),
    ("dev/build/build-document-catalog.mjs", frozenset({"frontend", "desktop"})),
    ("dev/release/build-windows-package.ps1", frozenset({"windows-package"})),
    ("dev/release/build-windows-shell.ps1", frozenset({"windows-package"})),
    ("dev/release/bundle_windows_cards.py", frozenset({"windows-package"})),
    ("dev/release/windows_candidate.py", frozenset({"windows-package"})),
    ("dev/release/windows_checks.py", frozenset({"windows-package"})),
    ("dev/release/run-windows-candidate.ps1", frozenset({"windows-package"})),
    ("dev/release/installed_http_check.py", frozenset({"frontend", "desktop"})),
    ("dev/release/internal_build.py", frozenset({"frontend", "desktop"})),
    ("dev/release/run_release_gate.py", frozenset({"frontend", "desktop"})),
    ("dev/release/verify_frontend_report.py", frozenset({"frontend", "desktop"})),
    ("dev/release/verify_windows_receipts.py", frozenset({"windows-package"})),
    ("dev/checks/", frozenset({"frontend"})),
    ("platform/desktop-common/", frozenset({"desktop"})),
    ("platform/wsl/", frozenset({"desktop"})),
    ("shared/", frozenset({"desktop"})),
    ("runtime/", frozenset({"desktop"})),
    ("data/", frozenset({"desktop"})),
    ("logging/", frozenset({"desktop"})),
    ("plugin/", frozenset({"desktop"})),
    ("dev/release/", frozenset({"desktop"})),
    ("dev/build/", frozenset({"desktop"})),
    ("tests/", frozenset({"desktop", "android"})),
    ("dev/release/version.properties", ALL_LANES),
    ("version.properties", ALL_LANES),
    ("build.gradle.kts", ALL_LANES),
    ("settings.gradle.kts", ALL_LANES),
    ("gradle.properties", ALL_LANES),
    (".gitattributes", ALL_LANES),
    (".github/workflows/", ALL_LANES),
    ("gradlew", frozenset({"desktop", "android"})),
    ("gradlew.bat", frozenset({"desktop", "android"})),
)


def _matches(name, prefix):
    return name.startswith(prefix) if prefix.endswith("/") else name == prefix


def lanes_for(changed_paths):
    """Return the union of lanes for every path, or all lanes if any path is unknown."""
    result = set()
    for name in changed_paths:
        match = None
        for prefix, lanes in LANE_RULES:
            if _matches(name, prefix) and (match is None or len(prefix) > len(match[0])):
                match = (prefix, lanes)
        if match is None:
            return set(ALL_LANES)
        result.update(match[1])
    return result


def lane_inputs(file_hashes):
    """Hash the file versions each lane depends on, so a later run can reuse safely.

    ``file_hashes`` maps a source path to its SHA-256. A lane whose digest matches the
    previous candidate can reuse that candidate's artifacts; otherwise the lane must run.
    """
    rows = {lane: [] for lane in LANES}
    for name in sorted(file_hashes):
        for lane in lanes_for({name}):
            rows[lane].append(f"{name}\t{file_hashes[name]}")
    # A Windows package contains the desktop JAR, so a desktop change invalidates it.
    rows["windows-package"] = sorted(set(rows["windows-package"]) | set(rows["desktop"]))
    return {lane: hashlib.sha256(("\n".join(rows[lane]) + "\n").encode()).hexdigest()
            for lane in LANES}
