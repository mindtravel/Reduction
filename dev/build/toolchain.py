#!/usr/bin/env python3
"""Read dev/build/toolchain.json and check the shared development toolchain."""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
MANIFEST = ROOT / "dev/build/toolchain.json"
IMPORT_NAMES = {
    "beautifulsoup4": "bs4",
    "pillow": "PIL",
    "pymupdf": "fitz",
    "pypandoc-binary": "pypandoc",
    "pyyaml": "yaml",
    "python-dateutil": "dateutil",
}


def load():
    return json.loads(MANIFEST.read_text(encoding="utf-8"))


def field(document, path):
    value = document
    for part in path.split("."):
        if not isinstance(value, dict) or part not in value:
            raise SystemExit(f"toolchain.json is missing {path}")
        value = value[part]
    return value


def resolve_version(value):
    if not isinstance(value, str) or not value:
        raise SystemExit("toolchain.json version entries must name a file or a version")
    candidate = ROOT / value
    if candidate.is_file() and not candidate.is_symlink():
        text = candidate.read_text(encoding="utf-8").strip()
        if text:
            return text
    return value


def version_parts(value):
    return tuple(int(part) for part in re.findall(r"[0-9]+", str(value)))


def version_matches(actual, expected):
    actual_parts, expected_parts = version_parts(actual), version_parts(expected)
    return bool(expected_parts) and actual_parts[:len(expected_parts)] == expected_parts


def package_name(value):
    if isinstance(value, dict):
        return str(value.get("name", ""))
    return re.split(r"[<>=!~\[ ;]", str(value).strip(), maxsplit=1)[0]


def import_name(value):
    if isinstance(value, dict) and value.get("import"):
        return str(value["import"])
    name = package_name(value)
    return IMPORT_NAMES.get(name.lower(), re.sub(r"[-.]+", "_", name))


def command_args(entry):
    check = entry.get("check")
    if isinstance(check, list) and check:
        return [str(part) for part in check]
    if isinstance(check, str) and check.strip():
        return ["bash", "-c", check]
    raise SystemExit(f"toolchain.json command {entry.get('name')!r} has no check command")


def succeeds(args):
    try:
        return subprocess.run(args, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                              timeout=30).returncode == 0
    except (OSError, subprocess.SubprocessError):
        return False


def output(args):
    try:
        return subprocess.check_output(args, stderr=subprocess.DEVNULL, text=True, timeout=30).strip()
    except (OSError, subprocess.SubprocessError):
        return None


def python_package_present(python, package):
    code = "import importlib,sys\nimportlib.import_module(sys.argv[1])\n"
    try:
        if subprocess.run([python, "-c", code, import_name(package)],
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                          timeout=60).returncode != 0:
            return False
        pin = re.search(r"==\s*([A-Za-z0-9_.+!-]+)", package) if isinstance(package, str) else None
        if pin:
            metadata = "import importlib.metadata,sys\nassert importlib.metadata.version(sys.argv[1]) == sys.argv[2]\n"
            return subprocess.run([python, "-c", metadata, package_name(package), pin.group(1)],
                                  stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                  timeout=60).returncode == 0
        return True
    except (OSError, subprocess.SubprocessError):
        return False


def check(document):
    errors = []
    optional = []
    python_version = resolve_version(field(document, "python.version"))
    node_version = resolve_version(field(document, "node.version"))

    for entry in document.get("commands", []):
        name = entry.get("name", "?")
        repair = entry.get("repair")
        if succeeds(command_args(entry)):
            continue
        message = f"missing command: {name}" + (f"; {repair}" if repair else "")
        (errors if entry.get("required", True) else optional).append(message)

    python = os.environ.get("PYTHON") or (
        str(ROOT / ".venv/bin/python3") if (ROOT / ".venv/bin/python3").is_file() else shutil.which("python3"))
    actual_python = output([python, "-c", "import sys; print('%d.%d.%d' % sys.version_info[:3])"]) if python else None
    if not python or actual_python is None:
        errors.append(f"Python {python_version} is required; run bash dev/build/bootstrap-dev.sh")
    elif not version_matches(actual_python, python_version):
        errors.append(f"Python {python_version} required, found {actual_python} at {python}; "
                      "run bash dev/build/bootstrap-dev.sh")
    else:
        for package in field(document, "python.packages"):
            if not python_package_present(python, package):
                errors.append(f"Python package {package_name(package)} is missing; "
                              "run bash dev/build/bootstrap-dev.sh")

    node = os.environ.get("NODE") or (
        str(ROOT / ".tools/node/node_modules/.bin/node")
        if (ROOT / ".tools/node/node_modules/.bin/node").is_file() else shutil.which("node"))
    actual_node = output([node, "-p", "process.versions.node"]) if node else None
    if not node or actual_node is None:
        errors.append(f"Node {node_version} is required; run bash dev/build/bootstrap-dev.sh")
    elif not version_matches(actual_node, node_version):
        errors.append(f"Node {node_version} required, found {actual_node} at {node}; "
                      "run bash dev/build/bootstrap-dev.sh")
    else:
        for package in field(document, "node.packages"):
            name = package_name(package)
            if name == "node":
                continue
            if not (ROOT / ".tools/node/node_modules" / name).exists():
                errors.append(f"Node package {name} is missing; run bash dev/build/bootstrap-dev.sh")

    java_home = os.environ.get("JAVA_HOME", "")
    java = Path(java_home) / "bin/java" if java_home else None
    if not java_home or not java or not os.access(java, os.X_OK):
        errors.append("JAVA_HOME must point at a JDK 17; set it in dev/local/local.env")
    else:
        first_line = output(["bash", "-c", f'"{java}" -version 2>&1 | head -1']) or ""
        if '"17.' not in first_line:
            errors.append(f"JDK 17 required, found {first_line or 'unknown'}; set JAVA_HOME to a JDK 17")

    gradle = os.environ.get("GRADLE") or str(ROOT / "gradlew")
    if gradle == str(ROOT / "gradlew"):
        wrapper = ROOT / "dev/build/gradle/wrapper/gradle-wrapper.properties"
        if not wrapper.is_file() or "gradle-8.9-" not in wrapper.read_text(encoding="utf-8"):
            errors.append("Gradle wrapper 8.9 is required")
    else:
        gradle_version = output([gradle, "--version"])
        found = None
        for line in (gradle_version or "").splitlines():
            if line.startswith("Gradle "):
                found = line.split()[1]
                break
        if found != "8.9":
            errors.append(f"Gradle 8.9 required, found {found or 'unknown'} at {gradle}")

    android_home = os.environ.get("ANDROID_HOME", "")
    if not android_home:
        errors.append("ANDROID_HOME is required; set it in dev/local/local.env")
    else:
        android = Path(android_home)
        if not (android / "platforms/android-35").is_dir():
            errors.append(f"Android platform 35 missing under {android_home}")
        if not (android / "build-tools/35.0.0").is_dir():
            errors.append(f"Android build-tools 35.0.0 missing under {android_home}")

    windows_java_home = os.environ.get("REDUCTION_WINDOWS_JAVA_HOME", "")
    if windows_java_home:
        native = output(["wslpath", "-u", windows_java_home])
        javac = Path(native) / "bin/javac.exe" if native else None
        if not native or not javac or not os.access(javac, os.X_OK):
            errors.append("REDUCTION_WINDOWS_JAVA_HOME does not contain javac.exe")

    if errors:
        print("toolchain check failed:", file=sys.stderr)
        for error in errors:
            print(f"  - {error}", file=sys.stderr)
        return 1
    print(f"toolchain: python {actual_python}, java 17, gradle 8.9, node {actual_node}, android 35")
    if optional:
        print("optional: " + ", ".join(optional))
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("check", "value", "list", "match",
                                            "has-python-package", "import-name"))
    parser.add_argument("argument", nargs="?")
    parser.add_argument("extra", nargs="?")
    args = parser.parse_args(argv)
    document = load()
    if args.command == "check":
        return check(document)
    if args.command == "value":
        print(resolve_version(field(document, args.argument)))
        return 0
    if args.command == "list":
        for value in field(document, args.argument):
            print(value.get("name", "") if isinstance(value, dict) else value)
        return 0
    if args.command == "match":
        return 0 if version_matches(args.extra, resolve_version(field(document, args.argument))) else 1
    if args.command == "import-name":
        print(import_name(args.argument))
        return 0
    if args.command == "has-python-package":
        return 0 if python_package_present(args.argument, args.extra) else 1
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
