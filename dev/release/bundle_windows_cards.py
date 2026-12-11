"""Stage the private Windows runtime for card editing and export.

Run with a Windows x64 CPython 3.11+ containing beautifulsoup4, soupsieve,
typing_extensions, Pillow and pypandoc_binary. The renderer uses npm ci and
the checked-in lock file. No dependencies are installed on the end user's PC.
"""
import hashlib
from importlib import metadata
import json
import os
from pathlib import Path, PurePosixPath
import platform
import re
import shutil
import subprocess
import sys
import tempfile
import uuid
from zipfile import ZipFile

import dependency_preparation as dependencies
from source_layout import recorded_layout

REPO = Path(__file__).resolve().parents[2]

# Packaged JARs the packager reads resources out of. The values say what each one
# contributes, so these names live in one table instead of scattered literals.
RESOURCE_JARS = {
    "application.jar": "grouped-layout release settings and model catalog",
    "config.jar": "standard-layout release settings",
    "api.jar": "standard-layout model catalog and desktop defaults",
    "core.jar": "workflow resources, prompts and skills",
    "permissions.jar": "permission workflow resources",
    "ui.jar": "compiled Web renderer assets",
    "desktop.jar": "recorded source manifest and legacy configuration",
    "desktop-host.jar": "separated desktop host recovery implementation",
    "desktop-common.jar": "grouped desktop-common recovery implementation",
}
ENTRY_POINTS_BUNDLE = "entry-points.json"
RELAY_BUNDLE = "relay"
RELAY_PROGRAM_JARS = ("relay-supervisor.jar", "api.jar", "json-20240303.jar",
                      "kotlin-stdlib-2.0.21.jar", "annotations-13.0.jar")


def copy(src, dest):
    dest.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(src, dest)


def bundle_python(runtime):
    if sys.version_info < (3, 11) or sys.platform != "win32" or platform.machine().upper() != "AMD64" or sys.maxsize <= 2**32:
        raise ValueError("Supply a Windows x64 CPython 3.11+ via -CardPython")
    base = Path(sys.base_prefix)
    target = runtime / "python"
    for src in [base / "python.exe", base / "LICENSE.txt", *base.glob("*.dll")]:
        copy(src, target / src.name)
    shutil.copytree(base / "DLLs", target / "DLLs")
    shutil.copytree(base / "Lib", target / "Lib", ignore=shutil.ignore_patterns(
        "site-packages", "__pycache__", "*.pyc", "test", "idlelib", "turtledemo", "ensurepip"))
    # _pth keeps the packaged interpreter independent of PYTHONPATH, user site and registry entries.
    major, minor = sys.version_info[:2]
    (target / f"python{major}{minor}._pth").write_text(
        ".\nLib\nDLLs\nLib/site-packages\n../desktop/card\n", encoding="ascii")
    for name in ("beautifulsoup4", "soupsieve", "typing_extensions", "Pillow", "PyMuPDF"):
        dist = metadata.distribution(name)
        for item in dist.files or ():
            if (".." in item.parts or item.is_absolute() or "__pycache__" in item.parts
                    or "mupdf-devel" in item.parts):
                continue
            copy(dist.locate_file(item), target / "Lib/site-packages" / item)
    pandoc = Path(metadata.distribution("pypandoc_binary").locate_file("pypandoc/files"))
    copy(pandoc / "pandoc.exe", runtime / "pandoc/pandoc.exe")
    copy(pandoc / "COPYRIGHT.txt", runtime / "pandoc/COPYRIGHT.txt")


RENDER_INSTALL_FLAGS = ("--include=dev", "--ignore-scripts", "--no-bin-links",
                        "--no-audit", "--no-fund", "--prefer-offline")
RENDER_OUTPUTS = ("puppeteer.cjs", "NOTICES.txt")
RENDER_NOTICE_NAMES = {"license", "licence", "notice", "copying"}
RENDER_RECIPE = {
    "schema": 1,
    "installer": "npm-ci-scratch",
    "flags": list(RENDER_INSTALL_FLAGS),
    "bundle": "npm run bundle",
    "noticeRule": "sorted-license-notice-copying-text-v1",
    "outputs": list(RENDER_OUTPUTS),
}


def _render_cache_root(env):
    configured = env.get("REDUCTION_RENDER_CACHE")
    return Path(configured) if configured else Path.home() / ".cache/reduction-render"


def _which(name, env):
    return shutil.which(name, path=env.get("PATH", os.environ.get("PATH")))


def _render_runner(env):
    if sys.platform == "win32":
        npm = _which("npm.cmd", env)
        return [npm] if npm else ["wsl.exe", "--exec", "npm"]
    return ["npm"]


def _runner_label(runner):
    return [Path(runner[0]).name, *runner[1:]] if runner else []


def _render_source_files(source):
    source = Path(source).resolve()
    files = {}

    def skip(relative):
        return relative.split("/", 1)[0] in {"node_modules", "build"}

    for directory, directories, names in os.walk(source, topdown=True, followlinks=False):
        directories.sort()
        names.sort()
        base = Path(directory)
        for name in list(directories):
            path = base / name
            relative = path.relative_to(source).as_posix()
            if skip(relative):
                directories.remove(name)
                continue
            if path.is_symlink():
                raise ValueError(f"Linked renderer source: {relative}")
        for name in names:
            path = base / name
            relative = path.relative_to(source).as_posix()
            if skip(relative):
                continue
            if path.is_symlink() or not path.is_file():
                raise ValueError(f"Linked renderer source: {relative}")
            files[relative] = path.read_bytes()
    for name in RENDER_INPUTS:
        if name not in files:
            raise ValueError(f"Missing renderer input: {name}")
    return files


def _render_identity(source, runner, node, env, flags):
    files = _render_source_files(source)
    recipe = {**RENDER_RECIPE, "flags": list(flags)}
    return {
        "schema": RENDER_RECIPE["schema"],
        "recipe": recipe,
        "inputs": {name: digest(files[name]) for name in RENDER_INPUTS},
        "resources": {name: digest(files[name]) for name in sorted(files)},
        "tools": dependencies.tool_identity(runner, node, env),
        "runner": _runner_label(runner),
        "platform": dependencies.platform_identity(),
        "config": dependencies.config_identity(env),
        "outputs": list(RENDER_OUTPUTS),
    }


def _render_notices(build):
    notices = []
    root = build / "node_modules"
    for directory, directories, names in os.walk(root, topdown=True, followlinks=False):
        directories.sort()
        names.sort()
        base = Path(directory)
        for name in list(directories):
            if (base / name).is_symlink():
                raise ValueError(f"Linked renderer dependency: {(base / name).relative_to(build).as_posix()}")
        for name in names:
            path = base / name
            if path.is_symlink():
                raise ValueError(f"Linked renderer dependency: {path.relative_to(build).as_posix()}")
            if path.is_file() and name.lower().split(".")[0] in RENDER_NOTICE_NAMES:
                notices.append((path.relative_to(build).as_posix(),
                                path.read_text(encoding="utf-8", errors="replace")))
    notices.sort()
    return "\n\n".join(f"{name}\n{text}" for name, text in notices).encode("utf-8")


def _render_outputs(build):
    puppeteer = build / "build/puppeteer.cjs"
    if puppeteer.is_symlink() or not puppeteer.is_file():
        raise ValueError("Renderer bundle did not produce puppeteer.cjs")
    outputs = {"puppeteer.cjs": puppeteer.read_bytes(), "NOTICES.txt": _render_notices(build)}
    for name, data in outputs.items():
        if not data:
            raise ValueError(f"Renderer did not produce a non-empty {name}")
    return outputs


def _output_hashes(outputs):
    return {name: {"sha256": digest(data), "size": len(data)} for name, data in outputs.items()}


def _path_leaked(data, paths):
    for path in paths:
        names = {str(path), str(path).replace("/", "\\")}
        for name in names:
            if name and (name.encode("utf-8") in data or os.fsencode(name) in data):
                return True
    return False


def _trusted_outputs(trusted, key):
    if trusted is None:
        return None, "no-trusted-output"
    if not isinstance(trusted, dict) or trusted.get("key") != key:
        return None, "trusted-key-mismatch"
    outputs = trusted.get("outputs", trusted)
    expected = {}
    for name in RENDER_OUTPUTS:
        value = outputs.get(name)
        if isinstance(value, dict):
            value = value.get("sha256")
        if not isinstance(value, str) or not re.fullmatch(r"[0-9a-f]{64}", value):
            raise ValueError(f"Invalid trusted renderer output: {name}")
        expected[name] = value
    return expected, "cache-miss"


def _entry_dir(cache_root, key):
    return Path(cache_root) / "entries" / key


def _quarantine(entry, cache_root):
    if entry.exists() or entry.is_symlink():
        quarantine = Path(cache_root) / "quarantine"
        quarantine.mkdir(parents=True, exist_ok=True, mode=0o700)
        os.replace(entry, quarantine / f"{entry.name}-{uuid.uuid4().hex}")


def _load_entry(entry, key, expected, recipe=RENDER_RECIPE):
    receipt = entry / "receipt.json"
    if receipt.is_symlink() or not receipt.is_file():
        raise ValueError("Missing or linked renderer cache receipt")
    record = json.loads(receipt.read_bytes())
    if (not isinstance(record, dict) or record.get("schema") != RENDER_RECIPE["schema"]
            or record.get("key") != key or record.get("recipe") != recipe):
        raise ValueError("Renderer cache receipt does not match this recipe")
    outputs = record.get("outputs")
    if not isinstance(outputs, dict) or set(outputs) != set(RENDER_OUTPUTS):
        raise ValueError("Renderer cache receipt lacks a required output")
    data = {}
    for name in RENDER_OUTPUTS:
        row = outputs[name]
        value = row.get("sha256") if isinstance(row, dict) else None
        if expected is not None and value != expected[name]:
            raise ValueError("Renderer cache output disagrees with the trusted binding")
        file = entry / name
        if file.is_symlink() or not file.is_file():
            raise ValueError(f"Missing or linked cached renderer output: {name}")
        content = file.read_bytes()
        if digest(content) != value or len(content) != row.get("size"):
            raise ValueError(f"Cached renderer output is damaged: {name}")
        data[name] = content
    return record, data


def _publish_entry(cache_root, key, outputs, hashes, identity, recipe):
    entries = Path(cache_root) / "entries"
    temporary = Path(cache_root) / "tmp"
    entries.mkdir(parents=True, exist_ok=True, mode=0o700)
    temporary.mkdir(parents=True, exist_ok=True, mode=0o700)
    staging = Path(tempfile.mkdtemp(prefix=".entry-", dir=temporary))
    try:
        for name, data in outputs.items():
            target = staging / name
            with target.open("xb") as stream:
                stream.write(data)
                stream.flush()
                os.fsync(stream.fileno())
        receipt = {"schema": RENDER_RECIPE["schema"], "recipe": recipe, "key": key,
                   "identity": identity, "outputs": hashes}
        (staging / "receipt.json").write_bytes(
            json.dumps(receipt, sort_keys=True, indent=2).encode("utf-8") + b"\n")
        destination = _entry_dir(cache_root, key)
        if destination.exists() or destination.is_symlink():
            _quarantine(destination, cache_root)
        os.replace(staging, destination)
    finally:
        shutil.rmtree(staging, ignore_errors=True)


def _write_renderer(render, outputs, hashes):
    render = Path(render)
    render.mkdir(parents=True, exist_ok=True)
    staging = Path(tempfile.mkdtemp(prefix=".rd-render-target-", dir=render))
    old = None
    target = render / "build"
    try:
        for name, data in outputs.items():
            if digest(data) != hashes[name]["sha256"]:
                raise ValueError(f"Renderer output changed while copying: {name}")
            (staging / name).write_bytes(data)
        if target.exists() or target.is_symlink():
            old = render / f".rd-render-old-{uuid.uuid4().hex}"
            os.replace(target, old)
        try:
            os.replace(staging, target)
        except Exception:
            if old is not None:
                os.replace(old, target)
            raise
        if old is not None:
            shutil.rmtree(old, ignore_errors=True) if old.is_dir() and not old.is_symlink() else old.unlink(missing_ok=True)
    finally:
        shutil.rmtree(staging, ignore_errors=True)


def install_renderer(source, render, *, trusted=None, cache_root=None, runner=None, node=None, env=None, run=None,
                     flags=RENDER_INSTALL_FLAGS):
    source, render = Path(source).resolve(), Path(render).resolve()
    env = dict(os.environ if env is None else env)
    runner = (([os.fspath(runner)] if isinstance(runner, (str, os.PathLike)) else list(runner))
              if runner is not None else _render_runner(env))
    node = (([os.fspath(node)] if isinstance(node, (str, os.PathLike)) else list(node))
            if node is not None else ["node"])
    identity = _render_identity(source, runner, node, env, flags)
    key = dependencies.key_digest(identity)
    cache_root = Path(cache_root or _render_cache_root(env)).resolve()
    cache_root.mkdir(parents=True, exist_ok=True, mode=0o700)
    expected, reason = _trusted_outputs(trusted, key)
    command = run or (lambda args, cwd, environment: subprocess.run(args, cwd=cwd, env=environment, check=True))
    with dependencies.file_lock(cache_root / "locks" / f"{key}.lock"):
        if expected is not None:
            entry = _entry_dir(cache_root, key)
            if entry.exists() or entry.is_symlink():
                try:
                    receipt, outputs = _load_entry(entry, key, expected, identity["recipe"])
                    _write_renderer(render, outputs, receipt["outputs"])
                    return {**receipt, "cache": "hit", "reason": "verified trusted output"}
                except (OSError, ValueError, json.JSONDecodeError) as error:
                    _quarantine(entry, cache_root)
                    reason = f"invalid cache: {error}"
        temporary = cache_root / "tmp"
        temporary.mkdir(parents=True, exist_ok=True, mode=0o700)
        scratch = Path(tempfile.mkdtemp(prefix=".build-", dir=temporary))
        try:
            source_files = _render_source_files(source)
            for name, data in source_files.items():
                target = scratch / name
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(data)
            command([*runner, "ci", *flags], scratch, env)
            command([*runner, "run", "bundle"], scratch, env)
            outputs = _render_outputs(scratch)
            hashes = _output_hashes(outputs)
            if expected is not None and any(hashes[name]["sha256"] != expected[name] for name in RENDER_OUTPUTS):
                raise ValueError("Renderer output disagrees with the trusted receipt")
            leaked = any(_path_leaked(data, (scratch, source, cache_root, render)) for data in outputs.values())
            receipt = {"schema": RENDER_RECIPE["schema"], "recipe": identity["recipe"], "key": key,
                       "identity": identity, "outputs": hashes}
            if not leaked:
                _publish_entry(cache_root, key, outputs, hashes, identity, identity["recipe"])
            _write_renderer(render, outputs, hashes)
            return {**receipt, "cache": "miss", "reason": "path-leak" if leaked else reason}
        finally:
            shutil.rmtree(scratch, ignore_errors=True)

CARD_FILES = (
    "files.py", "privacy.py", "card_privacy.py", "markdown_export.py",
    "render/export.mjs", "render/modules.json",
)
EXPORT_ROUTES = "shared/card/src/main/resources/com/mindtravel/reduction/plugin/standard/cards/format/export-routes.json"
# Installed bundles keep a short path; Windows paths must stay under MAX_PATH.
EXPORT_ROUTES_BUNDLE = "card/export-routes.json"
RENDER_INPUTS = ("package.json", "package-lock.json", "bundle.cjs")
PRIVACY_ASSETS = (
    "plugins/card/privacy-cli.mjs", "plugins/card/privacy.js", "plugins/card/privacy-parser.js",
    "plugins/card/privacy-parser-LICENSE.txt", "plugins/card/package.json", "vendor/marked.umd.js",
    "plugins/card/resource-address.js",
)
SHELL_FILES = (
    "start-windows.ps1", "windows-release.ps1", "windows-installation.ps1",
    "public-sync/activation.ps1", "public-sync/serve.py", "public-sync/supervise.ps1", "public-sync/owner.ps1",
    "public-sync/install-windows.ps1", "public-sync/install-server.sh", "public-sync/phone-command.py", "public-sync/README.md",
)
NATIVE_INPUTS = ("pet.cs", "pet-capture.cs", "pet-gestures.cs", "pet-gaze.cs", "pet-annotation.cs", "pet-annotation-media.cs", "pet-m6-input.cs", "reduction.ico", "webview2-sdk.lock",
                 "gaze-native.json", "gaze-provider.py", "install-gaze-plugins.ps1")
SHELL_OUTPUTS = ("ReductionPet.exe", "Microsoft.Web.WebView2.Core.dll", "Microsoft.Web.WebView2.Wpf.dll",
                 "WebView2Loader.dll", "reduction.ico", "gaze-native.json", "gaze-provider.py", "install-gaze-plugins.ps1")
PACKAGING_INPUTS = ("dev/release/build-windows-package.ps1", "dev/release/bundle_windows_cards.py",
                    "dev/release/build-windows-shell.ps1", "dev/release/source_layout.py",
                    # build-windows-shell.ps1 runs from the staged copy and loads this next to itself.
                    "dev/release/webview2-sdk.ps1")
CARD_RUNTIME_BUNDLE = "card-runtime"
CARD_RUNTIME_DESKTOP = CARD_RUNTIME_BUNDLE + "/desktop/card"
SHELL_BUNDLE = "shell"
GIT_BUNDLE = SHELL_BUNDLE + "/git"
GIT_LOCK = "platform/windows/git-shell.lock"
WORKSPACE_HELPERS = ("workspace_command.py", "workspace_stage.py", "workspace_paths.py")


def git_pin():
    """Read the one pinned MinGit archive the Windows shell stages."""
    rows = json.loads((REPO / GIT_LOCK).read_text(encoding="utf-8"))
    if not isinstance(rows, list) or len(rows) != 1 or not isinstance(rows[0], dict):
        raise ValueError("The Git runtime lock must name exactly one archive")
    row = rows[0]
    for name in ("file", "url", "sha256", "version", "release", "entry", "longestPath"):
        if not isinstance(row.get(name), str) or not row[name]:
            raise ValueError(f"Git runtime lock lacks {name}")
    if not re.fullmatch(r"[0-9a-f]{64}", row["sha256"]):
        raise ValueError("Git runtime lock has an invalid SHA-256")
    return row


def bundle_paths():
    """Bundle-relative destinations owned by the Windows packager.

    Preflight imports this list instead of keeping a second copy of the staging
    layout, so a new bundled file cannot silently escape the MAX_PATH budget.
    """
    pin = git_pin()
    paths = {
        "release-id.txt", "release-manifest.json", ENTRY_POINTS_BUNDLE,
        f"{CARD_RUNTIME_BUNDLE}/{EXPORT_ROUTES_BUNDLE}",
        *[f"{RELAY_BUNDLE}/lib/{name}" for name in RELAY_PROGRAM_JARS],
        *SHELL_FILES,
        *[f"{CARD_RUNTIME_DESKTOP}/{name}" for name in CARD_FILES],
        *[f"{CARD_RUNTIME_DESKTOP}/render/build/{name}" for name in RENDER_OUTPUTS],
        *[f"{CARD_RUNTIME_BUNDLE}/shared/web/assets/{name}" for name in PRIVACY_ASSETS],
        f"{CARD_RUNTIME_BUNDLE}/pandoc/pandoc.exe", f"{CARD_RUNTIME_BUNDLE}/pandoc/COPYRIGHT.txt",
        f"{CARD_RUNTIME_BUNDLE}/python/python.exe", f"{CARD_RUNTIME_BUNDLE}/node/node.exe",
        *[f"{SHELL_BUNDLE}/{name}" for name in SHELL_OUTPUTS],
        *[f"{SHELL_BUNDLE}/{name}" for name in WORKSPACE_HELPERS],
        f"{SHELL_BUNDLE}/ReductionWorkspace.exe",
        f"{GIT_BUNDLE}/LICENSE.txt",
        f"{GIT_BUNDLE}/manifest.json",
        *[f"{GIT_BUNDLE}/{name}" for name in
          {pin["entry"], "cmd/git.exe", "ucrt64/bin/git.exe", "mingw64/bin/git.exe",
           pin["longestPath"]}],
    }
    return paths


def validate_entry_points(data, path):
    if not isinstance(data, dict) or data.get("schema") != 1:
        raise ValueError(f"Unsupported entry points file: {path}")
    for program in ("desktop", "relaySupervisor"):
        row = data.get(program)
        if (not isinstance(row, dict) or not isinstance(row.get("mainClass"), str) or not row["mainClass"]
                or not isinstance(row.get("lib"), str) or not row["lib"]):
            raise ValueError(f"Entry points file does not describe {program}: {path}")
    return data


def stage_program_files(bundle, distribution):
    """Copy the generated entry points and the relay program into the bundle."""
    distribution = Path(distribution)
    entry = distribution / ENTRY_POINTS_BUNDLE
    if not entry.is_file():
        raise ValueError(f"Missing distribution entry points: {entry}")
    try:
        data = json.loads(entry.read_text(encoding="utf-8"))
    except ValueError as error:
        raise ValueError(f"Invalid distribution entry points: {entry}: {error}") from error
    validate_entry_points(data, entry)
    copy(entry, bundle / ENTRY_POINTS_BUNDLE)
    relay = distribution / RELAY_BUNDLE
    if not relay.is_dir():
        raise ValueError(f"Missing distribution relay program directory: {relay}")
    target = bundle / RELAY_BUNDLE
    if target.exists():
        shutil.rmtree(target)
    shutil.copytree(relay, target)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def source_bytes(hashes, name, root=None):
    part = PurePosixPath(name)
    if (part.is_absolute() or str(part) != name or ".." in part.parts or "\\" in name or ":" in name
            or not name or name not in hashes):
        raise ValueError(f"Unrecorded or invalid source input: {name}")
    base = Path(root or REPO).resolve()
    file = base / name
    if file.is_symlink() or not file.resolve().is_relative_to(base):
        raise ValueError(f"Linked package source: {name}")
    data = file.read_bytes()
    if hashes[name] != digest(data):
        raise ValueError(f"Desktop JAR and package input disagree: {name}. Rebuild the recorded desktop distribution.")
    return data


def classpath_asset(library, name, owner, expected):
    providers = []
    for file in sorted(Path(library).glob("*.jar")):
        with ZipFile(file) as member:
            for info in member.infolist():
                if info.filename == name:
                    providers.append((file.name, member.read(info)))
    if len(providers) != 1 or providers[0][0] != owner:
        raise ValueError(f"Asset expects a single provider in {owner}: {name}")
    content = providers[0][1]
    if digest(content) != expected:
        raise ValueError(f"Desktop classpath contains a renderer asset from another build: {name}")
    return content


def web_asset_sources(hashes):
    data = json.loads(source_bytes(hashes, "dev/build/web-layout.json"))
    if data.get("schemaVersion") != 1 or not isinstance(data.get("assets"), list):
        raise ValueError("Unsupported compiled Web layout")
    result = {}
    for row in data["assets"]:
        name, source = row["url"], row["source"]
        if (not isinstance(name, str) or name.startswith("/") or ".." in name.split("/")
                or "\\" in name or ":" in name or name in result):
            raise ValueError("Invalid or duplicate compiled Web URL")
        generated_panel = (
            "dev/build/superagent-client/build.mjs" in hashes
            and name.startswith("superagent-panel/")
            and source == "build/generated/" + name
        )
        if source not in hashes and not generated_panel:
            raise ValueError(f"Compiled Web source is not recorded: {source}")
        result[name] = row
    return result


def verified_build(jar, library=None, source_root=None):
    manifest = jar.read("reduction-source-manifest.txt")
    source_version = jar.read("reduction-source-version.txt").decode("ascii").strip()
    if digest(manifest) != source_version:
        raise ValueError("Desktop JAR source manifest digest is invalid")
    hashes = dict(reversed(line.split("  ", 1)) for line in manifest.decode("utf-8").splitlines())
    resource_prefixes = {
        "dev/release/config/": ("application.jar", "release/"),
        "plugin/core/src/jvmMain/resources/workflow/": ("core.jar", "workflow/"),
        "plugin/skill/resources/workflow/": ("core.jar", "workflow/"),
        "runtime/permissions/resources/workflow/": ("permissions.jar", "workflow/"),
        "plugin/prompt/workflow/": ("core.jar", "workflow/prompts/"),
        "plugin/skill/alphaxiv-research/": ("core.jar", "workflow/skills/alphaxiv-research/"),
    }
    layout = recorded_layout(hashes)
    release_owners = {
        "dev/release/config/settings.json": "config.jar",
        "dev/release/config/model-plugins.json": "api.jar",
    }
    resources = {}
    for path, expected in hashes.items():
        if path.startswith("config/"):
            # Source archives sealed before relocation shipped these resources in desktop.jar.
            if digest(jar.read(path.removeprefix("config/"))) != expected:
                raise ValueError(f"Desktop JAR contains a configuration from another build: {path}")
        for prefix, (owner, resource_root) in resource_prefixes.items():
            if path.startswith(prefix):
                if layout.standard and prefix == "dev/release/config/":
                    # Older shared/application builds retain their recorded single owner.
                    owner = release_owners.get(path)
                    if owner is None:
                        raise ValueError(f"Unowned release configuration input: {path}")
                resource = resource_root + path.removeprefix(prefix)
                if resource in resources:
                    raise ValueError(f"More than one configuration input maps to {resource}")
                resources[resource] = (owner, expected, path)
                break

    desktop_defaults = "runtime/api/resources/desktop-defaults.json"
    if desktop_defaults in hashes:
        source_bytes(hashes, desktop_defaults, source_root)
        resources["desktop-defaults.json"] = ("api.jar", hashes[desktop_defaults], desktop_defaults)

    prompt_manifest = "plugin/skill/prompt-pack.json"
    if prompt_manifest in hashes:
        declaration = json.loads(source_bytes(hashes, prompt_manifest, source_root))
        if declaration.get("schemaVersion") != 1 or not isinstance(declaration.get("workflowPrompts"), list):
            raise ValueError("Unsupported prompt source ownership declaration")
        for row in declaration["workflowPrompts"]:
            name, source = row["name"], row["source"]
            if (not isinstance(name, str) or not name or any(char not in "abcdefghijklmnopqrstuvwxyz0123456789-" for char in name)
                    or not isinstance(source, str) or not source.endswith("/" + name + ".txt")):
                raise ValueError("Invalid workflow prompt ownership")
            source_bytes(hashes, source, source_root)
            resource = "workflow/prompts/" + name + ".txt"
            if resource in resources:
                raise ValueError(f"More than one configuration input maps to {resource}")
            resources[resource] = ("core.jar", hashes[source], source)

    if resources:
        if library is None:
            raise ValueError("Relocated configuration requires the frozen desktop classpath")
        providers = {entry: [] for entry in resources}
        for file in sorted(Path(library).glob("*.jar")):
            with ZipFile(file) as member:
                for info in member.infolist():
                    if info.filename in resources:
                        providers[info.filename].append((file.name, digest(member.read(info))))
        for entry, (owner, expected, path) in resources.items():
            actual = providers[entry]
            if len(actual) != 1 or actual[0][0] != owner:
                raise ValueError(f"Configuration expects a single provider in {owner}: {entry}")
            if actual[0][1] != expected:
                raise ValueError(f"Desktop classpath contains a configuration from another build: {path}")
    return source_version, hashes


def stage_build_inputs(bundle, jar, source):
    _, hashes = verified_build(jar, bundle / "lib")
    layout = recorded_layout(hashes)
    card_source = layout.card_source
    if layout.standard and "app/desktop-host/build.gradle.kts" not in hashes:
        card_source = "platform/desktop-common/card"
    targets = {
        # Installed CARD workers retain their stable internal runtime layout.
        layout.export_routes: bundle / CARD_RUNTIME_BUNDLE / EXPORT_ROUTES_BUNDLE,
        **{f"{layout.windows}/{name}": bundle / name for name in SHELL_FILES},
        layout.windows + "/install-package.ps1": bundle.parent / "install-package.ps1",
        **{f"{card_source}/{name}": bundle / CARD_RUNTIME_DESKTOP / name for name in CARD_FILES},
        **{f"{card_source}/render/{name}": source / "render" / name for name in RENDER_INPUTS},
        **{layout.native_source(name): source / layout.native_source(name) for name in NATIVE_INPUTS},
        **{name: source / name for name in PACKAGING_INPUTS},
    }
    desktop_defaults = "runtime/api/resources/desktop-defaults.json"
    if desktop_defaults in hashes:
        targets[desktop_defaults] = source / desktop_defaults
    supervisor = layout.native_source("workspace-command.cs")
    if supervisor in hashes:
        targets[supervisor] = source / supervisor
        lock = layout.windows + "/workspace-shell.lock"
        targets[lock] = source / lock
        git_lock = layout.windows + "/git-shell.lock"
        targets[git_lock] = source / git_lock
        for name in WORKSPACE_HELPERS:
            helper = Path(supervisor).parent.as_posix() + "/" + name
            targets[helper] = source / helper
    # Copy only the exact bytes bound by the compiled manifest.
    for name, target in targets.items():
        data = source_bytes(hashes, name)
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
    source.mkdir(parents=True, exist_ok=True)
    (source / "source-layout.json").write_text(json.dumps({
        "schema": 1, "sourceLayout": layout.name, "windows": layout.windows,
        "native": layout.windows + ("/native" if layout.standard else "")
    }, sort_keys=True) + "\n", encoding="utf-8")


def bundle_cards(bundle, node, source, jar):
    runtime = bundle / CARD_RUNTIME_BUNDLE
    card = bundle / CARD_RUNTIME_DESKTOP
    # Public export workers use the same packaged CARD privacy parser as standalone commands.
    _, hashes = verified_build(jar, bundle / "lib")
    layout = recorded_layout(hashes)
    asset_sources = web_asset_sources(hashes) if layout.standard else None
    for entry in [*PRIVACY_ASSETS, *json.loads((card / "render/modules.json").read_text())]:
        name = entry.lstrip("/")
        if ".." in name.split("/") or "\\" in name or ":" in name:
            raise ValueError(f"Unexpected card asset {entry}")
        if layout.standard:
            declaration = asset_sources.get(name)
            if not declaration or declaration.get("template"):
                raise ValueError(f"Renderer asset requires one recorded source: {name}")
            if declaration["source"] not in hashes:
                raise ValueError(f"Renderer source is not recorded: {declaration['source']}")
            content = classpath_asset(bundle / "lib", name, "ui.jar", hashes[declaration["source"]])
        else:
            content = jar.read(name)
            if hashes.get(f"shared/web/assets/{name}") != digest(content):
                raise ValueError(f"Desktop JAR contains a renderer asset from another build: {name}")
        if name in PRIVACY_ASSETS:
            dest = runtime / "shared/web/assets" / name
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(content)
    bundle_python(runtime)
    identity = subprocess.check_output([str(node), "-p", "JSON.stringify([process.platform,process.arch,process.versions.node])"], text=True)
    os_name, arch, version = json.loads(identity)
    if (os_name, arch) != ("win32", "x64") or int(version.split(".")[0]) < 20:
        raise ValueError("Supply a Windows x64 Node 20+ executable via -CardNode")
    copy(node, runtime / "node/node.exe")
    for pattern in ("vcruntime*.dll", "msvcp*.dll", "concrt*.dll", "vccorlib*.dll"):
        for dll in node.parent.glob(pattern):
            copy(dll, runtime / "node" / dll.name)
    install_renderer(source / "render", card / "render", node=node)


SQLITE_NATIVE_ROOT = "org/sqlite/native/"


def _keeps_windows_sqlite_entry(name):
    if not name.startswith(SQLITE_NATIVE_ROOT):
        return True
    parts = name.split("/")
    return len(parts) >= 5 and parts[3:5] == ["Windows", "x86_64"]


def _trim_sqlite_jar(path):
    with ZipFile(path) as source:
        entries = source.infolist()
        kept = [(info, source.read(info)) for info in entries if _keeps_windows_sqlite_entry(info.filename)]
    removed = len(entries) - len(kept)
    if not removed:
        return 0
    temporary = path.with_name("." + path.name + ".trim")
    try:
        with ZipFile(temporary, "w") as target:
            for info, data in kept:
                target.writestr(info, data)
        os.replace(temporary, path)
    finally:
        temporary.unlink(missing_ok=True)
    return removed


def normalize_windows_libraries(library):
    """Trim jars that the Windows package owns; callers use the same bytes for identity checks."""
    removed = 0
    for jar in sorted(Path(library).glob("sqlite-jdbc-*.jar")):
        removed += _trim_sqlite_jar(jar)
    return removed


def normalize_windows_runtime(bundle):
    """Keep only files the Windows runtime can load; this is part of every stage."""
    bundle = Path(bundle)
    development = bundle / "card-runtime/python/Lib/site-packages/pymupdf/mupdf-devel"
    shutil.rmtree(development, ignore_errors=True)
    removed = normalize_windows_libraries(bundle / "lib")
    return {"sqliteNativeEntriesRemoved": removed, "pymupdfDevelopmentRemoved": not development.exists()}


def validate_windows_runtime(bundle):
    """Seal only a normalized Windows runtime, even if a caller skipped stage."""
    bundle = Path(bundle)
    java = bundle / "java"
    if java.is_dir():
        for name in ("bin/java.exe", "bin/server/jvm.dll", "lib/modules",
                     "conf/security/java.security", "release"):
            if not (java / name).is_file():
                raise ValueError(f"Windows Java runtime is incomplete: {name}")
        for name in ("jmods", "include", "lib/src.zip", "lib/ct.sym"):
            if (java / name).exists():
                raise ValueError(f"Windows Java runtime still contains build output: {name}")
    development = bundle / "card-runtime/python/Lib/site-packages/pymupdf/mupdf-devel"
    if development.exists():
        raise ValueError("Windows runtime still contains PyMuPDF development files")
    for jar in sorted((bundle / "lib").glob("sqlite-jdbc-*.jar")):
        with ZipFile(jar) as archive:
            foreign = [name for name in archive.namelist() if not _keeps_windows_sqlite_entry(name)]
        if foreign:
            raise ValueError(f"Windows runtime still contains foreign SQLite natives in {jar.name}")


def seal_bundle(bundle, channel="stable"):
    if channel not in ("internal", "beta", "stable"):
        raise ValueError("Invalid Windows installation channel")
    validate_windows_runtime(bundle)
    for name in SHELL_OUTPUTS:
        path = bundle / "shell" / name
        if not path.is_file() or not path.stat().st_size:
            raise ValueError(f"Missing compiled shell output: {name}")
    if not (bundle / "shell/ReductionPet.exe").read_bytes().startswith(b"MZ"):
        raise ValueError("Invalid compiled Windows shell")
    with ZipFile(bundle / "lib/desktop.jar") as jar:
        source_version, hashes = verified_build(jar, bundle / "lib")
        layout = recorded_layout(hashes)
        if layout.native_source("workspace-command.cs") in hashes:
            supervisor = bundle / "shell/ReductionWorkspace.exe"
            if not supervisor.is_file() or supervisor.read_bytes()[:2] != b"MZ":
                raise ValueError("Missing compiled Windows workspace supervisor")
            for name in WORKSPACE_HELPERS:
                owner = layout.windows + "/native/" + name
                if digest((bundle / "shell" / name).read_bytes()) != hashes.get(owner):
                    raise ValueError(f"Windows workspace helper and recorded source disagree: {name}")
            lock = json.loads(source_bytes(hashes, layout.windows + "/workspace-shell.lock"))
            if {row["name"] for row in lock} != {"busybox.exe", "busybox-source.tgz"}:
                raise ValueError("Invalid Windows workspace shell dependencies")
            for row in lock:
                dependency = bundle / "shell" / row["name"]
                if not dependency.is_file() or digest(dependency.read_bytes()) != row["sha256"]:
                    raise ValueError(f"Windows workspace dependency differs from its pinned digest: {row['name']}")
            git_lock = json.loads(source_bytes(hashes, layout.windows + "/git-shell.lock"))
            if (not isinstance(git_lock, list) or len(git_lock) != 1 or not isinstance(git_lock[0], dict)
                    or not isinstance(git_lock[0].get("entry"), str) or not git_lock[0]["entry"]):
                raise ValueError("Invalid Windows workspace Git dependencies")
            pin = git_lock[0]
            for name in ("version", "release", "sha256", "longestPath"):
                if not isinstance(pin.get(name), str) or not pin[name]:
                    raise ValueError("Invalid Windows workspace Git dependencies")
            git_root = bundle / GIT_BUNDLE
            git_executable = git_root / pin["entry"]
            if not git_executable.is_file() or git_executable.read_bytes()[:2] != b"MZ":
                raise ValueError("Missing compiled Windows workspace Git runtime")
            if not (git_root / "LICENSE.txt").is_file():
                raise ValueError("Windows workspace Git runtime lacks its licence")
            manifest_path = git_root / "manifest.json"
            if not manifest_path.is_file():
                raise ValueError("Missing Windows workspace Git runtime manifest")
            try:
                git_manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
            except (OSError, ValueError) as error:
                raise ValueError("Invalid Windows workspace Git runtime manifest") from error
            if not isinstance(git_manifest, dict) or git_manifest.get("schema") != 1:
                raise ValueError("Invalid Windows workspace Git runtime manifest")
            for name in ("entry", "version", "release", "sha256", "archiveSha256"):
                if not isinstance(git_manifest.get(name), str) or not git_manifest[name]:
                    raise ValueError("Windows workspace Git runtime manifest lacks " + name)
            entry = git_manifest["entry"]
            if (entry.startswith("/") or "\\" in entry or ":" in entry or
                    any(part in ("", ".", "..") for part in entry.split("/"))):
                raise ValueError("Windows workspace Git runtime manifest escapes its root")
            if entry != pin["entry"]:
                raise ValueError("Windows workspace Git runtime manifest disagrees with the pinned entry")
            for name in ("version", "release"):
                if git_manifest[name] != pin[name]:
                    raise ValueError("Windows workspace Git runtime manifest disagrees with the pinned " + name)
            if git_manifest["archiveSha256"] != pin["sha256"]:
                raise ValueError("Windows workspace Git runtime manifest disagrees with the pinned archive")
            if digest(git_executable.read_bytes()) != git_manifest["sha256"]:
                raise ValueError("Windows workspace Git executable differs from its manifest")
            git_files = [path.relative_to(git_root).as_posix() for path in git_root.rglob("*")
                         if path.is_file() and path != manifest_path]
            if len(git_files) != pin.get("fileCount"):
                raise ValueError("Windows workspace Git runtime is incomplete")
            longest = max(git_files, key=len)
            if len(longest) != len(pin["longestPath"]):
                raise ValueError("Windows workspace Git runtime exceeds its recorded path budget")
        helper = layout.recorded_recovery_source(hashes)
        if helper == "app/desktop-host/src/host/LibraryRecovery.kt":
            source_bytes(hashes, helper, REPO)
            host = bundle / "lib/desktop-host.jar"
            if not host.is_file():
                raise ValueError("Desktop JAR lacks the matching personal SQLite recovery helper")
            with ZipFile(host) as host_jar:
                if "com/mindtravel/reduction/app/desktophost/host/LibraryRecovery.class" not in host_jar.namelist():
                    raise ValueError("Desktop JAR lacks the matching personal SQLite recovery helper")
        else:
            entry = "com/mindtravel/reduction/desktop/WindowsLibraryRecovery.class"
            if hashes.get(helper) != digest((REPO / helper).read_bytes()) or entry not in jar.namelist():
                raise ValueError("Desktop JAR lacks the matching personal SQLite recovery helper")
            common = bundle / "lib/desktop-common.jar"
            if common.exists():
                common_helper = "platform/desktop-common/src/LibraryRecovery.kt"
                source_bytes(hashes, common_helper, REPO)
                with ZipFile(common) as common_jar:
                    if "com/mindtravel/reduction/desktop/LibraryRecovery.class" not in common_jar.namelist():
                        raise ValueError("Desktop common JAR lacks the personal SQLite recovery implementation")
    files = {}
    for path in sorted(bundle.rglob("*")):
        if path.is_file() and path != bundle / "release-manifest.json":
            with path.open("rb") as stream:
                files[path.relative_to(bundle).as_posix()] = hashlib.file_digest(stream, "sha256").hexdigest()
    release_id = (bundle / "release-id.txt").read_text(encoding="ascii").strip()
    for name in SHELL_FILES:
        if name.startswith("public-sync/") and (name not in files or files[name] != hashes.get(layout.windows + "/" + name)):
            raise ValueError(f"Relay payload differs from the desktop source manifest: {name}")
    manifest = {"schema": 2, "channel": channel, "releaseId": release_id, "sourceVersion": source_version, "personalLibraryRecovery": 1,
                "publicRelayRecovery": 1, "files": files}
    if layout.standard:
        manifest["sourceLayout"] = layout.name
    (bundle / "release-manifest.json").write_text(json.dumps(manifest, sort_keys=True, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    action = sys.argv[1]
    bundle = Path(sys.argv[2]).resolve()
    if action == "install-renderer":
        install_renderer(bundle, bundle)
    elif action == "stage":
        distribution = Path(sys.argv[4]).resolve() if len(sys.argv) > 4 else None
        normalize_windows_runtime(bundle)
        with ZipFile(bundle / "lib/desktop.jar") as jar:
            source = bundle.parent / ".build-inputs"
            stage_build_inputs(bundle, jar, source)
            bundle_cards(bundle, Path(sys.argv[3]).resolve(), source, jar)
        if distribution is not None:
            stage_program_files(bundle, distribution)
    elif action == "seal":
        seal_bundle(bundle, sys.argv[3])
    else:
        raise ValueError(f"Unknown packager action: {action}")
