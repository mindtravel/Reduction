import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile

import package_inputs


class PackageInputsTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.write("dev/release/windows-runtime-requirements.txt",
                   "beautifulsoup4==4\nPillow==13\nPyMuPDF==1\npypandoc_binary==1\n")
        self.write("dev/release/bundle_windows_cards.py", '''def bundle_python(runtime):
    for name in ("beautifulsoup4", "Pillow", "PyMuPDF"):
        pass
    metadata.distribution("pypandoc_binary")
''')
        self.write("app/desktop-host/card/files.py",
                   "from PIL import Image\nimport pymupdf\nfrom pypandoc import get_pandoc_path\n")

    def write(self, name, text):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
        return path

    def distribution(self, entry="app.desktophost.DesktopEntryKt"):
        library = self.root / "distribution/lib"
        library.mkdir(parents=True)
        with ZipFile(library / "desktop-host.jar", "w") as archive:
            archive.writestr("com/mindtravel/reduction/" + entry.replace(".", "/") + ".class", b"fixture")
        return self.root / "distribution"

    def launcher(self, entries=("app\\.desktophost\\.DesktopEntryKt",)):
        alternation = "|".join(entries)
        self.write("platform/windows/windows-release.ps1",
                   "$mainArg = '\\scom\\.mindtravel\\.reduction\\.(?:" + alternation + ")\\s+' + $port\n")

    def test_current_tree_declares_every_bundled_runtime_dependency(self):
        repo = Path(__file__).resolve().parents[2]
        self.assertEqual(package_inputs.check_runtime_dependencies(repo), [])

    def test_every_windows_runtime_requirement_has_an_import_name(self):
        missing = package_inputs.requirement_names(package_inputs.ROOT) - set(package_inputs.DISTRIBUTION_MODULES)
        self.assertEqual(missing, set())

    def test_requirements_and_bundle_must_describe_the_same_packages(self):
        self.write("dev/release/windows-runtime-requirements.txt", "beautifulsoup4==4\nPillow==13\npypandoc_binary==1\n")
        self.assertIn("copies pymupdf", "\n".join(package_inputs.check_runtime_dependencies(self.root)))
        self.write("dev/release/windows-runtime-requirements.txt", "beautifulsoup4==4\nPillow==13\nxlrd==2\n")
        self.assertIn("does not copy it", "\n".join(package_inputs.check_runtime_dependencies(self.root)))

    def test_card_worker_must_import_the_packaged_module_name(self):
        self.write("app/desktop-host/card/files.py", "import fitz\n")
        self.assertIn("imports 'fitz'", "\n".join(package_inputs.check_runtime_dependencies(self.root)))
        self.write("app/desktop-host/card/files.py", "import pymupdf\n")
        self.assertEqual(package_inputs.check_runtime_dependencies(self.root), [])

    def test_external_reader_modules_are_not_required_in_the_bundle(self):
        self.write("app/desktop-host/card/files.py", "import xlrd\n")
        self.assertEqual(package_inputs.check_runtime_dependencies(self.root), [])

    def test_launcher_must_accept_every_shipped_entry_class(self):
        distribution = self.distribution()
        self.launcher()
        self.assertEqual(package_inputs.check_launcher_entry_classes(self.root, distribution), [])
        self.launcher(("desktop\\.MainKt",))
        failures = package_inputs.check_launcher_entry_classes(self.root, distribution)
        self.assertEqual(len(failures), 1)
        self.assertIn("app.desktophost.DesktopEntryKt", failures[0])


if __name__ == "__main__":
    unittest.main()
