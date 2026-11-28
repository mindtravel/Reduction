"""Stage the private Windows runtime for card editing and export.

Run with a Windows x64 CPython 3.11+ containing beautifulsoup4, soupsieve,
typing_extensions, Pillow and pypandoc_binary. The renderer uses npm ci and
the checked-in lock file. No dependencies are installed on the end user's PC.
"""
import hashlib
from importlib import metadata
import json
from pathlib import Path, PurePosixPath
import platform
import shutil
import subprocess
import sys
import tempfile
from zipfile import ZipFile

from source_layout import recorded_layout

REPO = Path(__file__).resolve().parents[2]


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
    for name in ("beautifulsoup4", "soupsieve", "typing_extensions", "Pillow"):
        dist = metadata.distribution(name)
        for item in dist.files or ():
            if ".." in item.parts or item.is_absolute() or "__pycache__" in item.parts:
                continue
            copy(dist.locate_file(item), target / "Lib/site-packages" / item)
    pandoc = Path(metadata.distribution("pypandoc_binary").locate_file("pypandoc/files"))
    copy(pandoc / "pandoc.exe", runtime / "pandoc/pandoc.exe")
    copy(pandoc / "COPYRIGHT.txt", runtime / "pandoc/COPYRIGHT.txt")


def install_renderer(source, render):
    # Build dependencies in scratch. Both desktop layouts consume the same two files.
    runner = ["npm"]
    if sys.platform == "win32":
        npm = shutil.which("npm.cmd")
        runner = [npm] if npm else ["wsl.exe", "--exec", "npm"]
    with tempfile.TemporaryDirectory(prefix="rd-render-") as temp:
        build = Path(temp)
        for name in ("package.json", "package-lock.json", "bundle.cjs"):
            copy(source / name, build / name)
        subprocess.run([*runner, "ci", "--include=dev", "--ignore-scripts", "--no-bin-links",
                        "--no-audit", "--no-fund", "--prefer-offline"], cwd=build, check=True)
        subprocess.run([*runner, "run", "bundle"], cwd=build, check=True)
        target = render / "build"
        notices = []
        for path in sorted((build / "node_modules").rglob("*"), key=lambda item: item.relative_to(build).as_posix()):
            if path.is_file() and path.name.lower().split(".")[0] in {"license", "licence", "notice", "copying"}:
                notices.append(f"{path.relative_to(build).as_posix()}\n{path.read_text(encoding='utf-8', errors='replace')}")
        target.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(prefix=".install-", dir=target) as staging:
            staged = Path(staging)
            copy(build / "build/puppeteer.cjs", staged / "puppeteer.cjs")
            (staged / "NOTICES.txt").write_bytes("\n\n".join(notices).encode("utf-8"))
            (staged / "NOTICES.txt").replace(target / "NOTICES.txt")
            (staged / "puppeteer.cjs").replace(target / "puppeteer.cjs")

CARD_FILES = (
    "files.py", "privacy.py", "card_privacy.py", "markdown_export.py",
    "render/export.mjs", "render/modules.json",
)
EXPORT_ROUTES = "shared/card/src/main/resources/com/mindtravel/reduction/card/export-routes.json"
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
                    "dev/release/build-windows-shell.ps1", "dev/release/source_layout.py")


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
        if source not in hashes:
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
        "plugin/core/src/jvmMain/resources/workflow/": ("core-jvm.jar", "workflow/"),
        "plugin/skill/resources/workflow/": ("core-jvm.jar", "workflow/"),
        "plugin/prompt/workflow/": ("core-jvm.jar", "workflow/prompts/"),
        "plugin/skill/alphaxiv-research/": ("core-jvm.jar", "workflow/skills/alphaxiv-research/"),
    }
    layout = recorded_layout(hashes)
    release_owners = {
        "dev/release/config/settings.json": "settings.jar",
        "dev/release/config/model-plugins.json": "application.jar",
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
            resources[resource] = ("core-jvm.jar", hashes[source], source)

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
    targets = {
        # Installed CARD workers retain their stable internal runtime layout.
        layout.export_routes: bundle / "card-runtime" / EXPORT_ROUTES,
        **{f"{layout.windows}/{name}": bundle / name for name in SHELL_FILES},
        layout.windows + "/install-package.ps1": bundle.parent / "install-package.ps1",
        **{f"{layout.windows}/card/{name}": bundle / "card-runtime/desktop/card" / name for name in CARD_FILES},
        **{f"{layout.windows}/card/render/{name}": source / "render" / name for name in RENDER_INPUTS},
        **{layout.native_source(name): source / layout.native_source(name) for name in NATIVE_INPUTS},
        **{name: source / name for name in PACKAGING_INPUTS},
    }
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
    runtime = bundle / "card-runtime"
    card = runtime / "desktop/card"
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
    install_renderer(source / "render", card / "render")


def seal_bundle(bundle, channel="stable"):
    if channel not in ("internal", "beta", "stable"):
        raise ValueError("Invalid Windows installation channel")
    for name in SHELL_OUTPUTS:
        path = bundle / "shell" / name
        if not path.is_file() or not path.stat().st_size:
            raise ValueError(f"Missing compiled shell output: {name}")
    if not (bundle / "shell/ReductionPet.exe").read_bytes().startswith(b"MZ"):
        raise ValueError("Invalid compiled Windows shell")
    with ZipFile(bundle / "lib/desktop.jar") as jar:
        source_version, hashes = verified_build(jar, bundle / "lib")
        layout = recorded_layout(hashes)
        helper = layout.recovery_source
        entry = "com/mindtravel/reduction/desktop/WindowsLibraryRecovery.class"
        if hashes.get(helper) != digest((REPO / helper).read_bytes()) or entry not in jar.namelist():
            raise ValueError("Desktop JAR lacks the matching personal SQLite recovery helper")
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
        with ZipFile(bundle / "lib/desktop.jar") as jar:
            source = bundle.parent / ".build-inputs"
            stage_build_inputs(bundle, jar, source)
            bundle_cards(bundle, Path(sys.argv[3]).resolve(), source, jar)
    elif action == "seal":
        seal_bundle(bundle, sys.argv[3])
    else:
        raise ValueError(f"Unknown packager action: {action}")
