"""Check the inputs that become the installed Windows package before it is built.

The Windows package copies a Python runtime, a compiled launcher and the
CARD workers into one installed directory.  A missing runtime dependency, a
changed import name, or a launcher that no longer recognises the shipped
entry class only fails after the package and its native contract suites have
run.  These checks read the same sources and built distribution first, so the
release does not spend a version on a package that cannot work.
"""
import argparse
import ast
from pathlib import Path
import re
import sys
from zipfile import BadZipFile, ZipFile

ROOT = Path(__file__).resolve().parents[2]
REQUIREMENTS = "dev/release/windows-runtime-requirements.txt"
BUNDLE = "dev/release/bundle_windows_cards.py"
CARD_SOURCE = "app/desktop-host/card"
LAUNCHER = "platform/windows/windows-release.ps1"

# Normalized distribution names -> the import name that proves they reached the runtime.
DISTRIBUTION_MODULES = {
    "beautifulsoup4": "bs4",
    "soupsieve": "soupsieve",
    "typing-extensions": "typing_extensions",
    "pillow": "PIL",
    "pypandoc-binary": "pypandoc",
    "pymupdf": "pymupdf",
    "pyyaml": "yaml",
    "python-dateutil": "dateutil",
}
# Requirements whose files are copied with their own layout instead of site-packages.
SPECIAL_BUNDLE_COPIES = {"pypandoc-binary"}
# Modules provided by the optional CARD reader prefix, not by the bundled interpreter.
EXTERNAL_CARD_MODULES = {"xlrd"}
# Import names that mean the worker is calling a package through a removed alias.
REMOVED_ALIASES = {"fitz": "pymupdf"}


def normalize_distribution(name):
    return re.sub(r"[-_.]+", "-", name).lower()


def requirement_names(root):
    path = Path(root) / REQUIREMENTS
    names = set()
    if not path.is_file():
        return names
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.split("#", 1)[0].strip()
        if not line or line.startswith(("-", "git+", "http:", "https:")):
            continue
        name = re.split(r"[=<>!~\[; ]", line, maxsplit=1)[0]
        if name:
            names.add(normalize_distribution(name))
    return names


def bundled_distributions(root):
    path = Path(root) / BUNDLE
    if not path.is_file():
        return set()
    tree = ast.parse(path.read_text(encoding="utf-8"), filename=str(path))
    candidates = []
    for node in ast.walk(tree):
        if not isinstance(node, ast.FunctionDef) or node.name != "bundle_python":
            continue
        for child in ast.walk(node):
            if not isinstance(child, ast.For):
                continue
            values = child.iter.elts if isinstance(child.iter, (ast.Tuple, ast.List, ast.Set)) else ()
            if values and all(isinstance(value, ast.Constant) and isinstance(value.value, str) for value in values):
                candidates.append({normalize_distribution(value.value) for value in values})
    return max(candidates, key=len) if candidates else set()


def card_imports(root):
    directory = Path(root) / CARD_SOURCE
    local = {path.stem for path in directory.glob("*.py")}
    found = {}
    for path in sorted(directory.rglob("*.py")):
        try:
            tree = ast.parse(path.read_text(encoding="utf-8"), filename=str(path))
        except (SyntaxError, UnicodeDecodeError):
            continue
        for node in ast.walk(tree):
            names = []
            if isinstance(node, ast.Import):
                names = [(alias.name.split(".")[0], node.lineno) for alias in node.names]
            elif isinstance(node, ast.ImportFrom) and node.level == 0 and node.module:
                names = [(node.module.split(".")[0], node.lineno)]
            for module, line in names:
                if module in local:
                    continue
                found.setdefault(module, (path.relative_to(root).as_posix(), line))
    return found


def shipped_entry_classes(distribution):
    classes = set()
    for jar in sorted((Path(distribution) / "lib").glob("*.jar")):
        try:
            with ZipFile(jar) as archive:
                names = archive.namelist()
        except (BadZipFile, OSError):
            continue
        for name in names:
            if name.startswith("com/mindtravel/") and name.endswith(("MainKt.class", "EntryKt.class")):
                classes.add(name[:-len(".class")].replace("/", "."))
    return classes


def check_runtime_dependencies(root):
    failures = []
    requirements = requirement_names(root)
    bundled = bundled_distributions(root)
    for name in sorted(bundled - requirements):
        failures.append(f"package: {BUNDLE} copies {name}, but {REQUIREMENTS} does not declare it")
    for name in sorted(requirements - bundled - SPECIAL_BUNDLE_COPIES):
        failures.append(f"package: {REQUIREMENTS} declares {name}, but bundle_python does not copy it")
    provided = {DISTRIBUTION_MODULES[name] for name in requirements if name in DISTRIBUTION_MODULES}
    for module, (path, line) in sorted(card_imports(root).items()):
        if module in sys.stdlib_module_names or module in EXTERNAL_CARD_MODULES or module in provided:
            continue
        alias = REMOVED_ALIASES.get(module)
        if alias:
            failures.append(f"package: {path}:{line} imports {module!r}; the packaged runtime provides "
                            f"{alias!r}, so use `import {alias}`")
        else:
            failures.append(f"package: {path}:{line} imports {module!r}, but no packaged dependency "
                            "in windows-runtime-requirements.txt provides it")
    return failures


def check_launcher_entry_classes(root, distribution):
    path = Path(root) / LAUNCHER
    if not path.is_file():
        return [f"package: {LAUNCHER} is missing; the Windows installer cannot identify its backend"]
    text = path.read_text(encoding="utf-8", errors="replace").replace("\\", "")
    failures = []
    for name in sorted(shipped_entry_classes(distribution)):
        short = name.removeprefix("com.mindtravel.reduction.")
        if short not in text:
            failures.append(f"package: {LAUNCHER} does not accept shipped entry class {name}; "
                            "an upgraded installation cannot find its backend")
    return failures


def check_package_inputs(root=ROOT, distribution=None):
    root = Path(root)
    failures = check_runtime_dependencies(root)
    if distribution is not None:
        failures.extend(check_launcher_entry_classes(root, distribution))
    return failures


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--root", type=Path, default=ROOT)
    parser.add_argument("--distribution", type=Path)
    args = parser.parse_args()
    failures = check_package_inputs(args.root, args.distribution)
    for failure in failures:
        print(failure)
    print(f"package-inputs: {'ok' if not failures else str(len(failures)) + ' problem(s)'}")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
