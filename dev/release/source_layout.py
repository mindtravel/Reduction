"""Paths of the one source layout every release is built from."""
from pathlib import Path


class SourceLayout:
    name = "standard-v1"
    android = "platform/android"
    windows = "platform/windows"
    android_task = ":platform:android"
    windows_task = ":platform:windows"
    export_routes = ("plugin/standard/cards/format/resources/"
                     "com/mindtravel/reduction/plugin/standard/cards/format/export-routes.json")
    card_source = "app/desktop-host/card"
    recovery_source = "app/desktop-host/src/host/LibraryRecovery.kt"

    def native_source(self, name):
        return self.windows + ("/native/" if name.endswith(".cs") else "/") + name

    def apk(self, root, variant):
        return Path(root) / self.android / f"build/outputs/apk/{variant}/android-{variant}.apk"

    def distribution(self, root):
        return Path(root) / self.windows / "build/install/reduction"


STANDARD = SourceLayout()
