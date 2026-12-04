#!/usr/bin/env python3
"""Seconds-long release preflight.

Catches, before the multi-minute Windows packaging stage, the defects that the
release pipeline used to discover one at a time:

* names hardcoded in release and Windows scripts (jars, entry classes,
  resource paths) that no longer exist in the built desktop distribution;
* generated files (release settings, CARD capabilities and contracts) that are
  stale against their sources;
* packaged Python dependencies that fail to import or write to stdout, which
  corrupts the card worker's JSON protocol;
* PowerShell scripts that Windows PowerShell 5.1 cannot parse;
* packaged files whose installed path would exceed the Windows MAX_PATH budget.

Usage: python3 dev/release/preflight.py [--distribution DIR] [--skip-powershell]
Exit code 0 means every check passed; each failure prints one line.
"""
import argparse
import os
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

from requirements import load_requirements

ROOT = Path(__file__).resolve().parents[2]
DEFAULT_DISTRIBUTION = ROOT / "platform/windows/build/install/reduction"
SCRIPT_GLOBS = ("dev/release/*.py", "dev/release/*.ps1", "dev/release/*.sh",
                "platform/windows/*.ps1", "dev/checks/platform/windows/*.ps1",
                "dev/checks/platform/windows/*.java")
POWERSHELL_GLOBS = ("dev/release/*.ps1", "platform/windows/*.ps1", "dev/checks/platform/windows/*.ps1")
# Longest install root the installer uses: %LOCALAPPDATA%\Reduction-<channel>\bundles\<releaseId>\
INSTALL_ROOT_BUDGET = len(r"C:\Users\aaaaaaaaaaaaaaaaaaaa\AppData\Local\Reduction-internal\bundles\1.0.000-" + "0" * 32 + "\\")
MAX_PATH = 259
# Historic names the scripts still accept on purpose, so older installs keep working.
LEGACY_ALLOWED = {"application.jar", "desktop.jar", "card.jar"}
LEGACY_CLASSES = {"com.mindtravel.reduction.desktop.MainKt", "com.mindtravel.reduction.app.desktop.DesktopEntryKt"}

JAR_NAME = re.compile(r"""["'/\\]([a-z][a-z0-9-]*\.jar)["']""")
ENTRY_CLASS = re.compile(r"com\\?\.mindtravel\\?\.reduction(?:\\?\.[A-Za-z_][A-Za-z0-9_]*)+Kt\b")


def script_files():
    seen = set()
    for pattern in SCRIPT_GLOBS:
        for path in sorted(ROOT.glob(pattern)):
            if path.name.startswith("test_") or path in seen:
                continue
            seen.add(path)
            yield path


def distribution_index(distribution):
    lib = distribution / "lib"
    jars = {path.name for path in lib.glob("*.jar")}
    classes = set()
    for jar in lib.glob("*.jar"):
        try:
            with zipfile.ZipFile(jar) as archive:
                for name in archive.namelist():
                    if name.endswith("Kt.class") and name.startswith("com/mindtravel/"):
                        classes.add(name[:-6].replace("/", "."))
        except zipfile.BadZipFile:
            continue
    return jars, classes


def check_names(distribution, failures):
    if not (distribution / "lib").is_dir():
        failures.append(f"names: no built distribution at {distribution} (run :platform:windows:installDist)")
        return
    jars, classes = distribution_index(distribution)
    for script in script_files():
        text = script.read_text(encoding="utf-8", errors="replace")
        relative = script.relative_to(ROOT)
        for match in JAR_NAME.finditer(text):
            name = match.group(1)
            if name not in jars and name not in LEGACY_ALLOWED:
                line = text.count("\n", 0, match.start()) + 1
                failures.append(f"names: {relative}:{line} references {name}, which the distribution does not ship")
        for match in ENTRY_CLASS.finditer(text):
            name = match.group(0).replace("\\.", ".").replace("\\", "")
            if name not in classes and name not in LEGACY_CLASSES:
                line = text.count("\n", 0, match.start()) + 1
                failures.append(f"names: {relative}:{line} references class {name}, which no shipped jar contains")


# Distribution names -> the module that must import cleanly in the packaged Python runtime.
RUNTIME_MODULES = {
    "beautifulsoup4": "bs4",
    "soupsieve": "soupsieve",
    "typing_extensions": "typing_extensions",
    "pillow": "PIL",
    "pypandoc_binary": "pypandoc",
    "pymupdf": "pymupdf",
}
REQUIREMENTS = ROOT / "dev/release/windows-runtime-requirements.txt"


def check_runtime_imports(failures):
    """The card worker speaks JSON on stdout; a dependency printing a warning there corrupts it.

    The bundled interpreter is the Windows CPython the packager runs under, so this only
    applies on that host; elsewhere the packager cannot run either.
    """
    if sys.platform != "win32":
        return
    if not REQUIREMENTS.is_file():
        return
    modules = []
    for line in REQUIREMENTS.read_text(encoding="utf-8").splitlines():
        name = re.split(r"[=<>!\[; ]", line.strip(), maxsplit=1)[0].lower()
        if name in RUNTIME_MODULES:
            modules.append(RUNTIME_MODULES[name])
    for module in modules:
        result = subprocess.run([sys.executable, "-c", f"import {module}"],
                                capture_output=True, text=True, timeout=120)
        if result.returncode:
            failures.append(f"runtime: import {module} failed in the packaged Python: "
                            f"{result.stderr.strip().splitlines()[-1][:160] if result.stderr.strip() else 'no output'}")
        elif result.stdout.strip() or result.stderr.strip():
            failures.append(f"runtime: import {module} writes to stdout/stderr; the card worker's JSON "
                            f"protocol breaks: {result.stdout.strip()[:80]!r} {result.stderr.strip()[:80]!r}")


def check_powershell(failures):
    powershell = (os.environ.get("REDUCTION_POWERSHELL")
                  or load_requirements(ROOT)["REDUCTION_POWERSHELL"]
                  or shutil.which("powershell.exe"))
    if not powershell or (not Path(powershell).exists() and not shutil.which(powershell)):
        failures.append("powershell: Windows PowerShell 5.1 not found; pass --skip-powershell on hosts without it")
        return
    scripts = sorted({path for pattern in POWERSHELL_GLOBS for path in ROOT.glob(pattern)})
    if not scripts:
        return
    windows = [subprocess.check_output(["wslpath", "-w", str(path)], text=True).strip()
               if shutil.which("wslpath") else str(path) for path in scripts]
    listing = ";".join("'" + path.replace("'", "''") + "'" for path in windows)
    command = (
        "$ErrorActionPreference='Stop';"
        f"foreach($f in @({listing})){{$e=$null;"
        "[void][System.Management.Automation.Language.Parser]::ParseFile($f,[ref]$null,[ref]$e);"
        "foreach($x in $e){Write-Output ($f+':'+$x.Extent.StartLineNumber+' '+$x.Message)}}"
    )
    output = subprocess.run([powershell, "-NoProfile", "-NonInteractive", "-Command", command],
                            capture_output=True, text=True, encoding="utf-8", errors="replace")
    for line in output.stdout.splitlines():
        if line.strip():
            failures.append("powershell: " + line.strip())
    if output.returncode:
        failures.append(f"powershell: parser exited {output.returncode}: {output.stderr.strip()[:200]}")


def check_path_budget(distribution, failures, extra_roots=()):
    roots = [distribution, *extra_roots]
    budget = MAX_PATH - INSTALL_ROOT_BUDGET
    for root in roots:
        if not root.is_dir():
            continue
        for path in root.rglob("*"):
            relative = path.relative_to(root).as_posix()
            if len(relative) > budget:
                failures.append(f"paths: {root.name}/{relative} is {len(relative)} chars; "
                                f"installed paths allow {budget}")


# Generators whose committed output must match their source before anything is frozen.
GENERATED_CHECKS = (
    "dev/build/release-settings.mjs",
    "dev/build/build-card-capabilities.mjs",
    "dev/build/build-card-resource-identity.mjs",
    "dev/build/generate-card-write-contract.mjs",
)


def check_generated(failures):
    node = shutil.which("node")
    if not node:
        failures.append("generated: node not found")
        return
    for script in GENERATED_CHECKS:
        result = subprocess.run([node, script, "--check"], cwd=ROOT, capture_output=True, text=True)
        if result.returncode:
            first = next((l for l in (result.stderr + result.stdout).splitlines() if "Error" in l or "stale" in l
                          or "Regenerate" in l), "output differs")
            failures.append(f"generated: {script} is stale ({first.strip()[:160]}); rerun it without --check")


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--distribution", type=Path, default=DEFAULT_DISTRIBUTION)
    parser.add_argument("--skip-powershell", action="store_true")
    args = parser.parse_args()
    failures = []
    check_names(args.distribution, failures)
    check_generated(failures)
    check_runtime_imports(failures)
    if not args.skip_powershell:
        check_powershell(failures)
    check_path_budget(args.distribution, failures,
                      extra_roots=[ROOT / "app/desktop-host/card"])
    for failure in failures:
        print(failure)
    print(f"preflight: {'ok' if not failures else str(len(failures)) + ' problem(s)'}")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
