#!/usr/bin/env python3
"""Seconds-long release preflight.

Catches, before the multi-minute Windows packaging stage, the defects that the
release pipeline used to discover one at a time:

* generated files (release settings, CARD capabilities and contracts) that are
  stale against their sources;
* packaged Python dependencies that fail to import or write to stdout, which
  corrupts the card worker's JSON protocol;
* the Android signing keystore, alias and certificate expiry;
* missing Windows PowerShell SHA-256 support and script syntax errors;
* packaged files whose installed path would exceed the Windows MAX_PATH budget.

Usage: python3 dev/release/preflight.py [--distribution DIR] [--skip-powershell]
Exit code 0 means every check passed; each failure prints one line.
"""
import argparse
from datetime import datetime, timedelta, timezone
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

import bundle_windows_cards
from package_inputs import DISTRIBUTION_MODULES, normalize_distribution
from requirements import load_requirements, windows_environment

ROOT = Path(__file__).resolve().parents[2]
DEFAULT_DISTRIBUTION = ROOT / "platform/windows/build/install/reduction"
DEFAULT_KEYSTORE_PROPERTIES = ROOT / "dev/local/keystore.properties"
POWERSHELL_GLOBS = ("dev/release/*.ps1", "platform/windows/*.ps1", "dev/checks/platform/windows/*.ps1")
# Longest install root the installer uses: %LOCALAPPDATA%\Reduction-<channel>\bundles\<releaseId>\
INSTALL_ROOT_BUDGET = len(r"C:\Users\aaaaaaaaaaaaaaaaaaaa\AppData\Local\Reduction-internal\bundles\1.0.000-" + "0" * 32 + "\\")
MAX_PATH = 259
CERTIFICATE_WARNING_DAYS = 30
KEYTOOL_EXPIRY = re.compile(r"Valid from:.*?until:\s*([^\r\n]+)")


def properties(path):
    """Read the simple Java properties file Gradle uses for the signing identity."""
    values = {}
    pending = ""
    for raw in Path(path).read_text(encoding="latin-1").splitlines():
        line = pending + raw
        pending = ""
        if line.endswith("\\") and not line.endswith("\\\\"):
            pending = line[:-1]
            continue
        stripped = line.lstrip()
        if not stripped or stripped[0] in "#!":
            continue
        match = re.match(r"((?:\\.|[^=:\s])+)\s*[=:\s]\s*(.*)$", stripped)
        if not match:
            continue
        key, value = match.group(1), match.group(2)
        key = re.sub(r"\\(.)", lambda m: {"t": "\t", "n": "\n", "r": "\r"}.get(m.group(1), m.group(1)), key)
        value = re.sub(r"\\(u[0-9a-fA-F]{4}|.)", lambda m: (chr(int(m.group(1)[1:], 16))
                       if m.group(1).startswith("u") else
                       {"t": "\t", "n": "\n", "r": "\r"}.get(m.group(1), m.group(1))), value)
        values[key] = value
    return values


def signing_properties_path():
    configured = os.environ.get("REDUCTION_ANDROID_KEYSTORE_PROPERTIES", "").strip()
    return Path(configured).expanduser() if configured else DEFAULT_KEYSTORE_PROPERTIES, bool(configured)


def keytool_path():
    java_home = os.environ.get("JAVA_HOME", "")
    bundled = Path(java_home) / "bin/keytool" if java_home else None
    if bundled and bundled.is_file() and os.access(bundled, os.R_OK | os.X_OK):
        return str(bundled)
    return shutil.which("keytool")


def redact(text, password):
    return text.replace(password, "<redacted>") if password else text


def parse_expiry(text):
    match = KEYTOOL_EXPIRY.search(text)
    if not match:
        return None
    value = " ".join(match.group(1).split())
    for pattern in ("%a %b %d %H:%M:%S %Z %Y", "%a %b %d %H:%M:%S %z %Y"):
        try:
            parsed = datetime.strptime(value, pattern)
        except ValueError:
            continue
        return parsed.replace(tzinfo=parsed.tzinfo or timezone.utc)
    return None


def check_signing(failures, properties_path=None, keytool=None, now=None):
    """Verify the configured keystore before Gradle spends a channel version signing with it."""
    configured_path, explicit = signing_properties_path()
    path = Path(properties_path) if properties_path else configured_path
    if not path.is_file():
        # doctor owns the "configure signing at all" check for the default location.
        if explicit or properties_path:
            failures.append(f"signing: keystore properties not found at {path}")
        return None
    try:
        values = properties(path)
    except OSError as error:
        failures.append(f"signing: cannot read keystore properties at {path}: {error.strerror}")
        return None
    missing = [name for name in ("storeFile", "storePassword", "keyAlias") if not values.get(name)]
    if missing:
        failures.append(f"signing: {path.name} is missing {', '.join(missing)}")
        return None
    store = Path(values["storeFile"]).expanduser()
    if not store.is_absolute():
        store = path.parent / store
    if not store.is_file():
        failures.append(f"signing: keystore file not found: {store}")
        return None
    if not os.access(store, os.R_OK):
        failures.append(f"signing: keystore file is not readable: {store}")
        return None
    tool = keytool or keytool_path()
    if not tool:
        failures.append("signing: keytool not found on PATH or under JAVA_HOME")
        return None
    command = [tool, "-J-Duser.language=en", "-J-Duser.country=US", "-J-Duser.timezone=UTC",
               "-list", "-v", "-keystore", str(store), "-storepass", values["storePassword"],
               "-alias", values["keyAlias"]]
    try:
        result = subprocess.run(command, capture_output=True, text=True, timeout=60)
    except (OSError, subprocess.TimeoutExpired) as error:
        failures.append(f"signing: keytool could not run: {error}")
        return None
    if result.returncode:
        detail = (result.stderr or result.stdout).strip().splitlines()
        message = redact(detail[-1], values["storePassword"]) if detail else "no output"
        failures.append(f"signing: keytool rejected {store.name}: {message[:200]}")
        return None
    expiry = parse_expiry(result.stdout)
    if expiry is None:
        failures.append(f"signing: keytool did not report a certificate expiry for alias {values['keyAlias']}")
        return None
    current = now or datetime.now(timezone.utc)
    remaining = (expiry - current).days
    if expiry <= current + timedelta(days=CERTIFICATE_WARNING_DAYS):
        failures.append(f"signing: certificate {values['keyAlias']} expires {expiry:%Y-%m-%d} "
                        f"({remaining} days); renew it before packaging")
        return None
    return f"{values['keyAlias']} valid until {expiry:%Y-%m-%d}"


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
        name = normalize_distribution(re.split(r"[=<>!\[; ]", line.strip(), maxsplit=1)[0])
        module = DISTRIBUTION_MODULES.get(name)
        if module:
            modules.append(module)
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
    powershell = (os.environ.get("REDUCTION_WINDOWS_POWERSHELL") or os.environ.get("REDUCTION_POWERSHELL")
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
        f"$files=@({listing});"
        "try {$hash=Get-FileHash -Algorithm SHA256 -LiteralPath $files[0];"
        "if($hash.Hash -notmatch '^[0-9a-f]{64}$'){throw 'invalid SHA256'}}"
        "catch {Write-Output ('Get-FileHash failed: '+$_.Exception.Message);exit 1};"
        "foreach($f in $files){$e=$null;"
        "[void][System.Management.Automation.Language.Parser]::ParseFile($f,[ref]$null,[ref]$e);"
        "foreach($x in $e){Write-Output ($f+':'+$x.Extent.StartLineNumber+' '+$x.Message)}}"
    )
    output = subprocess.run([powershell, "-NoProfile", "-NonInteractive", "-Command", command],
                            env={**os.environ, **windows_environment(os.environ)},
                            capture_output=True, text=True, encoding="utf-8", errors="replace")
    for line in output.stdout.splitlines():
        if line.strip():
            failures.append("powershell: " + line.strip())
    if output.returncode and not output.stdout.strip():
        failures.append(f"powershell: preflight exited {output.returncode}: {output.stderr.strip()[:200]}")


def check_path_budget(distribution, failures, extra_roots=()):
    budget = MAX_PATH - INSTALL_ROOT_BUDGET
    roots = [(distribution, ""), *((root, bundle_windows_cards.CARD_RUNTIME_DESKTOP + "/")
                                   for root in extra_roots)]
    for root, prefix in roots:
        if not root.is_dir():
            continue
        for path in root.rglob("*"):
            relative = prefix + path.relative_to(root).as_posix()
            if len(relative) > budget:
                failures.append(f"paths: {relative} is {len(relative)} chars; "
                                f"installed paths allow {budget}")
    for relative in sorted(bundle_windows_cards.bundle_paths()):
        if len(relative) > budget:
            failures.append(f"paths: {relative} is {len(relative)} chars; "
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
    parser.add_argument("--generated-only", action="store_true",
                        help="only check that committed generated files match their sources")
    args = parser.parse_args()
    failures = []
    check_generated(failures)
    if args.generated_only:
        # The daily gate runs this part, so a stale generated file is found before packaging.
        for failure in failures:
            print(failure)
        print(f"generated: {'ok' if not failures else str(len(failures)) + ' problem(s)'}")
        return 1 if failures else 0
    check_runtime_imports(failures)
    signing = check_signing(failures)
    if signing and not failures:
        print(f"signing: {signing}")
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
