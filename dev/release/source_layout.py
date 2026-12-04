"""Resolve current source owners and paths recorded by older sealed inputs.

No Gradle aliases are created. A standard tree never falls back to an old copy.
"""
from dataclasses import dataclass
from pathlib import Path


VERSION_FILE = "dev/release/version.properties"


def version_file(root):
    """Use the version file actually present in this checkout or sealed snapshot."""
    root = Path(root)
    for name in (VERSION_FILE, "version.properties"):
        path = root / name
        if path.exists() or path.is_symlink():
            return path
    return root / VERSION_FILE


@dataclass(frozen=True)
class SourceLayout:
    name: str
    android: str
    windows: str

    @property
    def standard(self):
        return self.name == "standard-v1"

    @property
    def android_assets(self):
        return self.android + ("/resources/assets" if self.standard else "/src/main/assets")

    @property
    def android_task(self):
        return ":platform:android" if self.standard else ":app"

    @property
    def windows_task(self):
        return ":platform:windows" if self.standard else ":desktop"

    @property
    def export_routes(self):
        return ("plugin/standard/cards/format/resources/" if self.standard else "shared/card/src/main/resources/") + \
            "com/mindtravel/reduction/plugin/standard/cards/format/export-routes.json"

    @property
    def card_source(self):
        return "app/desktop-host/card" if self.standard else self.windows + "/card"

    @property
    def recovery_source(self):
        return self.windows + ("/platform-src/WindowsLibraryRecovery.kt" if self.standard else
                               "/src/main/kotlin/com/mindtravel/reduction/desktop/WindowsLibraryRecovery.kt")

    def recorded_recovery_source(self, records):
        """Choose the exact helper named by the JAR, never by checkout file existence."""
        allowed = {self.recovery_source}
        if self.standard:
            allowed.update({
                "app/desktop-host/src/host/LibraryRecovery.kt",
                self.windows + "/src/host/WindowsLibraryRecovery.kt",
                self.windows + "/src/WindowsLibraryRecovery.kt",
            })
        supported = {layout.recovery_source for layout in (STANDARD, GROUPED, LEGACY)}
        supported.update({
            "app/desktop-host/src/host/LibraryRecovery.kt",
            STANDARD.windows + "/src/host/WindowsLibraryRecovery.kt",
            STANDARD.windows + "/src/WindowsLibraryRecovery.kt",
        })
        helpers = [name for name in records if name in supported]
        if len(helpers) != 1 or helpers[0] not in allowed:
            raise ValueError("Desktop manifest must identify exactly one recovery helper for " + self.name)
        return helpers[0]

    def native_source(self, name):
        return self.windows + ("/native/" if self.standard and name.endswith(".cs") else "/") + name

    def apk(self, root, variant):
        name = "android" if self.standard else "app"
        return Path(root) / self.android / f"build/outputs/apk/{variant}/{name}-{variant}.apk"

    def distribution(self, root):
        return Path(root) / self.windows / "build/install/reduction"


STANDARD = SourceLayout("standard-v1", "platform/android", "platform/windows")
GROUPED = SourceLayout("grouped-v1", "device/android", "device/windows")
LEGACY = SourceLayout("legacy-v1", "app", "desktop")


def recorded_layout(records):
    """Read actual sealed input paths, independently of today's checkout."""
    names = tuple(records)
    if any(name.startswith(("platform/android/", "platform/windows/")) for name in names):
        return STANDARD
    if any(name.startswith(("device/android/", "device/windows/")) for name in names):
        return GROUPED
    if any(name.startswith(("app/", "desktop/")) for name in names):
        return LEGACY
    return GROUPED  # Configuration-only historical fixtures.


def source_layout(root):
    root = Path(root)
    if any((root / name).is_file() for name in
           ("platform/android/build.gradle.kts", "platform/windows/build.gradle.kts")):
        return STANDARD
    if any((root / name).exists() for name in ("device/android", "device/windows")):
        return GROUPED
    if any((root / name).exists() for name in ("app", "desktop")):
        return LEGACY
    return GROUPED


def source_path(root, current, legacy):
    root = Path(root)
    if source_layout(root).standard:
        prefixes = (
            ("device/android/src/main/assets", "platform/android/resources/assets"),
            ("device/android/src/main/res", "platform/android/resources/android"),
            ("device/android", "platform/android"), ("device/windows", "platform/windows"),
            ("dev/checks/device/", "dev/checks/platform/"),
        )
        for old, new in prefixes:
            if current == old or current.startswith(old if old.endswith("/") else old + "/"):
                return root / (new + current[len(old):])
        return root / current
    path, old = root / current, root / legacy
    return old if not path.exists() and old.exists() else path

