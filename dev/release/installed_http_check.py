"""Prove an installed desktop distribution without a browser.

The Linux side computes the expected digests from the frozen checkout and writes
them beside the evidence. A Windows PowerShell process starts the packaged host on
its own loopback port, fetches the assets and calls the page bridge, then writes the
report the release gate verifies. No Node, no browser and no WSL/Windows relay are
involved.
"""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess

from android_transport import require, sha
from requirements import windows_environment

# The same assets the browser journey fetched. index.html is served with the
# desktop bridge, stylesheet and icon injected by the host.
ASSETS = (
    "index.html",
    "js/app.js",
    "js/features/cards/cards.js",
    "js/features/cards/card-lifecycle.js",
    "js/features/chat/chat.js",
    "js/features/chat/composer-drafts.js",
    "js/features/settings/tool-plugins.js",
    "js/core/settings-defaults.js",
    "js/features/settings/settings.js",
    "js/features/settings/settings-store.js",
)
INDEX_INJECTION = ('<link rel="icon" href="./icon.png" />\n'
                   '<link rel="stylesheet" href="./desktop.css" />\n'
                   '<script src="./desktop.js"></script>\n')
MANIFEST_NAME = "asset-manifest.json"
SCRIPT = Path("dev/checks/platform/windows/installed-http-check.ps1")


def _normalized_text(path):
    text = Path(path).read_text(encoding="utf-8").replace("\r\n", "\n")
    return text


def asset_manifest(source):
    """Expected served digests, matching the browser journey's checkAssets."""
    assets = {}
    for name in ASSETS:
        text = _normalized_text(Path(source) / "build/generated/webAssets" / name)
        if name == "index.html":
            text = text.replace("</head>", INDEX_INJECTION + "</head>")
        assets[name] = hashlib.sha256(text.encode("utf-8")).hexdigest()
    return assets


def manifest_digest(assets):
    encoded = json.dumps(assets, sort_keys=True, ensure_ascii=False,
                         separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(encoded).hexdigest()


def _windows_path(path):
    text = str(path)
    if os.name == "nt" or re.match(r"^[A-Za-z]:[\\/]", text) or text.startswith("\\\\"):
        return text
    try:
        return subprocess.check_output(["wslpath", "-w", text], text=True).strip()
    except (OSError, subprocess.CalledProcessError):
        return text


def powershell(env=None):
    env = os.environ if env is None else env
    return (env.get("REDUCTION_WINDOWS_POWERSHELL") or env.get("REDUCTION_POWERSHELL")
            or shutil.which("powershell.exe") or "powershell.exe")


def write_manifest(source, distribution, evidence):
    assets = asset_manifest(source)
    jar_sha = sha(Path(distribution) / "lib/desktop.jar")
    manifest = {"schema": 1, "assets": assets, "assetManifestSha256": manifest_digest(assets),
                "desktopJarSha256": jar_sha}
    target = Path(evidence) / MANIFEST_NAME
    target.write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    return manifest, jar_sha


def command(source, distribution, evidence, java, *, env=None, powershell_path=None):
    script = Path(source) / SCRIPT
    require(script.is_file(), "Missing browserless installed-package check script")
    executable = powershell_path or powershell(env)
    return [str(executable), "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
            "-File", _windows_path(script),
            "-Distribution", _windows_path(distribution),
            "-Manifest", _windows_path(Path(evidence) / MANIFEST_NAME),
            "-Evidence", _windows_path(evidence),
            "-Java", _windows_path(java),
            "-Root", _windows_path(source),
            "-WebAssets", _windows_path(Path(source) / "build/generated/webAssets")]


def run(source, distribution, evidence, java, *, env=None, timing=None, log_path=None,
        powershell_path=None):
    """Run the Windows HTTP check and return its report path and parsed manifest."""
    source, distribution, evidence = Path(source), Path(distribution), Path(evidence)
    evidence.mkdir(parents=True, exist_ok=True)
    manifest, jar_sha = write_manifest(source, distribution, evidence)
    child_env = dict(os.environ if env is None else env)
    child_env.update(windows_environment(child_env))
    # A packaged host must never see a credential from the build shell.
    child_env["DEEPSEEK_API_KEY"] = ""
    args = command(source, distribution, evidence, java, env=child_env,
                   powershell_path=powershell_path)
    if timing is not None:
        timing.subprocess("windows.http", args, parent="internal", cwd=source, env=child_env,
                          stdout_path=log_path, stderr_path=log_path, append=True)
    else:
        if log_path is not None:
            with open(log_path, "ab") as log:
                result = subprocess.run(args, cwd=source, env=child_env, stdout=log,
                                        stderr=subprocess.STDOUT)
        else:
            result = subprocess.run(args, cwd=source, env=child_env,
                                    capture_output=True, text=True, errors="replace")
        if result.returncode != 0:
            report = Path(evidence) / "report.json"
            detail = report.read_text(encoding="utf-8") if report.is_file() else ""
            output = (result.stdout or "") + (result.stderr or "")
            raise RuntimeError("Browserless installed-package check failed"
                               + ((": " + output.strip()) if output.strip() else "")
                               + (("\n" + detail) if detail else ""))
    report_path = evidence / "report.json"
    require(report_path.is_file(), "The browserless check did not write report.json")
    report = json.loads(report_path.read_text(encoding="utf-8"))
    require(report.get("desktopJarSha256") == jar_sha,
            "Browserless report differs from the frozen desktop JAR")
    require(report.get("assetManifestSha256") == manifest["assetManifestSha256"],
            "Browserless report used a different asset manifest")
    scenarios = report.get("scenarios")
    require(isinstance(scenarios, list) and len(scenarios) == 1
            and scenarios[0].get("assets") == manifest["assets"],
            "Served assets do not match the checkout manifest")
    return report_path, manifest
