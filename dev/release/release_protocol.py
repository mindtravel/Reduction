"""Release-owned channel, manifest, artifact and approval protocol. No network or config writes."""
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
from urllib.parse import urljoin, urlsplit

# The fixed download names one host rule serves. The versioned artefacts and the download
# contract are the public files; manifest.json is switched beside the channel and is not part
# of the wide download route. The publisher and the route retirement share these patterns.
VERSION_PATTERN = r"[0-9]+[.][0-9]+[.][0-9]+"
SERVED_ARTIFACT_PATTERNS = (
    r"downloads-contract[.]json",
    rf"Reduction-v{VERSION_PATTERN}[.]apk",
    rf"patch-[0-9]+-[0-9]+[.]bin",
    rf"Reduction-Windows-x64-v{VERSION_PATTERN}[.]zip",
    rf"release-{VERSION_PATTERN}[.]json",
)
MANIFEST_PATTERN = r"manifest[.]json"

def require(ok, message):
    if not ok:
        raise ValueError(message)


def sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f,"sha256").hexdigest()


def sha256_bytes(data):
    return hashlib.sha256(data).hexdigest()


def sftp_path(path):
    require(not any(char in path for char in "\r\n\0"), "Invalid SFTP path")
    return '"' + path.replace("\\", "\\\\").replace('"', '\\"') + '"'


def parse_manifest(raw):
    m = json.loads(raw)
    version,code = m["versionName"],m["versionCode"]
    require(re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+",version) and type(code) is int and code>0,
            "Invalid Android version")
    require(m["apk"]==f"Reduction-v{version}.apk" and re.fullmatch(r"[a-f0-9]{64}",m["sha256"]),
            "Invalid APK name or SHA-256")
    patch=m.get("patch")
    if patch:
        old=patch["fromVersionCode"]
        require(type(old) is int and 0<old<code and patch["apk"]==f"patch-{old}-{code}.bin"
                and re.fullmatch(r"[a-f0-9]{64}",patch["sha256"]),"Invalid Android patch")
    return m


def assets(manifest):
    files = [(m["apk"],m["sha256"]) for m in (manifest,manifest.get("patch")) if m]
    if "assetsZip" in manifest:
        files.append((manifest["assetsZip"], manifest["assetsSha256"]))
    return files


ANDROID_ASSET_KEYS = frozenset(("assetsVersion", "assetsZip", "assetsSha256", "assetsMinVersionCode"))
ANDROID_UPDATE_KEYS = frozenset(("versionName", "versionCode", "apk", "sha256", "patch")) | ANDROID_ASSET_KEYS


def parse_android_update_manifest(raw):
    m = parse_manifest(raw)
    require(m.keys() <= ANDROID_UPDATE_KEYS and m["versionCode"] <= 2**31 - 1,
            "Public Android manifest is incompatible with installed apps")
    if "patch" in m:
        patch = m["patch"]
        require(isinstance(patch, dict) and patch.keys() == {"fromVersionCode", "apk", "sha256"},
                "Invalid Android patch fields")
    if ANDROID_ASSET_KEYS & m.keys():
        require(ANDROID_ASSET_KEYS <= m.keys() and
                isinstance(m["assetsVersion"], str) and
                re.fullmatch(r"[A-Za-z0-9_-][A-Za-z0-9._-]*", m["assetsVersion"]) and
                isinstance(m["assetsZip"], str) and m["assetsZip"].strip() and
                isinstance(m["assetsSha256"], str) and re.fullmatch(r"[a-f0-9]{64}", m["assetsSha256"]) and
                type(m["assetsMinVersionCode"]) is int and 0 < m["assetsMinVersionCode"] <= 2**31 - 1,
                "Invalid Android asset bundle fields")
    return m


def windows_release_name(manifest):
    return f"release-{manifest['versionName']}.json"


def check_windows_package(manifest, windows):
    require(isinstance(windows, dict) and windows.keys() == {"zip", "size", "sha256"} and
            windows["zip"] == f"Reduction-Windows-x64-v{manifest['versionName']}.zip" and
            type(windows["size"]) is int and windows["size"] > 0 and
            re.fullmatch(r"[0-9a-f]{64}", str(windows["sha256"])), "Invalid Windows archive identity")
    return windows


def parse_windows_release(net, raw, manifest, manifest_raw):
    release = json.loads(raw)
    require(isinstance(release, dict) and release.keys() == {
        "schema", "channel", "manifestUrl", "manifestSha256", "sourceVersion", "versionName", "versionCode", "windows"
    } and release["schema"] == 1 and release["channel"] == net.channel and
            release["manifestUrl"] == net.manifest_url and
            release["manifestSha256"] == hashlib.sha256(manifest_raw).hexdigest() and
            release["versionName"] == manifest["versionName"] and release["versionCode"] == manifest["versionCode"] and
            re.fullmatch(r"[0-9a-f]{64}", str(release["sourceVersion"])), "Windows metadata belongs to another release")
    check_windows_package(manifest, release["windows"])
    return release


def sealed_windows_assets(net, stage, raw, manifest, seal):
    name = windows_release_name(manifest)
    metadata = (stage / name).read_bytes()
    digest = hashlib.sha256(metadata).hexdigest()
    release = parse_windows_release(net, metadata, manifest, raw)
    windows = release["windows"]
    require(seal.get("windowsMetadata") == digest and seal.get("windows") == windows["sha256"] and
            seal["source"] == release["sourceVersion"] and (stage / windows["zip"]).stat().st_size == windows["size"],
            "Sealed Windows release changed")
    return [(windows["zip"], windows["sha256"]), (name, digest)]


def channel_manifest_url(channel):
    require(channel != "trial", "The trial release channel has been removed; trial releases are not supported")
    require(channel in ("beta", "stable"), "Expected beta or stable channel")
    base = os.environ.get("REDUCTION_UPDATE_MANIFEST", "")
    url = urlsplit(base)
    require(url.scheme == "https" and url.hostname and url.username is None and
            not url.fragment and not url.query and url.path.endswith("/manifest.json"),
            "Configure an HTTPS release manifest")
    if channel == "stable":
        return base
    return urljoin(base, channel + "/manifest.json")



# This declaration belongs to the release; transports and proxy adapters consume it.
ROUTE_TOOL_SOURCES = {
    "publish-routes.py": "dev/release/publish-routes.py",
    "release_protocol.py": "dev/release/release_protocol.py",
    "public_routes.py": "dev/release/public_routes.py",
    "proxy_config.py": "dev/deploy/proxy_config.py",
    "public_projection.py": "dev/release/public_projection.py",
    "public_migration.py": "dev/release/public_migration.py",
}


def artifact_files(net, stage, raw, manifest, seal, *, new_projection=False):
    """Interpret old seals without changing them; return the same immutable asset list."""
    files = assets(manifest)
    if "downloadProtocol" in seal:
        from public_projection import DESCRIPTOR_NAME, declaration, descriptor_bytes, published_root
        declaration(seal)
        require(seal["publicRoot"] == published_root(net), "Sealed public projection changed")
        # Historical projection seals never included the infrastructure descriptor as an artifact.
        # New preparations opt in explicitly; approved declarations keep that exact artifact set.
        if new_projection or "publication" in seal:
            body = descriptor_bytes(seal["publicRoot"])
            require((stage / DESCRIPTOR_NAME).read_bytes() == body, "Sealed projection descriptor changed")
            files.append((DESCRIPTOR_NAME, hashlib.sha256(body).hexdigest()))
    if seal.get("platforms") == ["android"]:
        require(net.channel == "stable" and "windows" not in seal and "windowsMetadata" not in seal,
                "Invalid Android-only release")
    elif "windows" in manifest:
        require("platforms" not in seal and "releasePlatforms" not in manifest,
                "Invalid legacy release platform selection")
        windows = check_windows_package(manifest, manifest["windows"])
        require(seal.get("windows") == windows["sha256"]
                and (stage / windows["zip"]).stat().st_size == windows["size"],
                "Windows artifact identity mismatch")
        files.append((windows["zip"], windows["sha256"]))
    else:
        require("platforms" not in seal, "Invalid release platform selection")
        files.extend(sealed_windows_assets(net, stage, raw, manifest, seal))
    names = [name for name, _ in files]
    require(len(names) == len(set(names)), "Duplicate release artifact")
    for name, digest in files:
        require(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*", name) and name != "manifest.json",
                "Invalid exact release artifact name")
        path = stage / name
        require(path.is_file() and not path.is_symlink() and path.stat().st_size > 0 and sha(path) == digest,
                f"Candidate bytes changed: {name}")
    return files


def publication_manifest(net, stage, raw, manifest, seal, *, new_projection=False):
    require(parse_manifest(raw) == manifest, "Release manifest interpretation differs")
    url = urlsplit(net.manifest_url)
    require(url.scheme in ("https", "http") and url.hostname and not url.username and not url.query and
            not url.fragment and url.path.endswith("/manifest.json"), "Invalid release channel URL")
    # HTTP is only used by the isolated transport fixtures; real Transport construction requires HTTPS.
    require(url.scheme == "https" or url.hostname in ("localhost", "127.0.0.1", "::1"),
            "Public releases require HTTPS")
    prefix = url.path.removesuffix("manifest.json")
    require(re.fullmatch(r"/[A-Za-z0-9_./-]*", prefix) and "//" not in prefix and
            ".." not in PurePosixPath(prefix).parts, "Invalid public release prefix")
    require(net.channel != "trial",
            "The trial release channel has been removed; trial seals are not supported")
    require(net.channel in ("stable", "beta"), "Invalid release channel")
    if net.channel == "beta":
        require(prefix.endswith("/beta/"),
                "Beta artifacts must use their own channel prefix")
    else:
        require(not prefix.endswith("/beta/"),
                "Stable artifacts cannot use a channel prefix")
    kinds = {manifest["apk"]: "android"}
    if "downloadProtocol" in seal:
        kinds["downloads-contract.json"] = "download-contract"
    if manifest.get("patch"):
        kinds[manifest["patch"]["apk"]] = "patch"
    if manifest.get("assetsZip"):
        kinds[manifest["assetsZip"]] = "web-assets"
    files = artifact_files(net, stage, raw, manifest, seal, new_projection=new_projection)
    entries = [dict(kind="manifest", name="manifest.json", sha256=hashlib.sha256(raw).hexdigest(),
                    size=len(raw), path=prefix + "manifest.json")]
    for name, digest in files:
        kind = kinds.get(name, "windows-metadata" if name == windows_release_name(manifest) else "windows")
        entries.append(dict(kind=kind, name=name, sha256=digest, size=(stage / name).stat().st_size,
                            path=prefix + name))
    return dict(schema=1, channel=net.channel, version=manifest["versionName"], url=net.manifest_url,
                artifacts=entries)


def validated_publication(net, stage, raw, manifest, seal):
    current = publication_manifest(net, stage, raw, manifest, seal)
    declared = seal.get("publication")
    if declared is not None:
        require(isinstance(declared, dict) and type(declared.get("schema")) is int and declared == current,
                "Sealed publication paths or artifacts changed")
    return current


def approved_release(seal, approval, transaction):
    require(isinstance(approval, dict) and approval.get("review") == seal and
            approval.get("transaction") == transaction and re.fullmatch(r"[a-f0-9]{32}", str(transaction)) and
            re.fullmatch(r"S-1-[0-9-]+", str(approval.get("sid", ""))),
            "The exact release routes require this candidate's desktop approval")


def route_config(net):
    helper = os.environ.get("REDUCTION_UPDATE_ROUTE_HELPER", "")
    before = os.environ.get("REDUCTION_UPDATE_ROUTE_CONFIG_SHA256", "")
    if not (helper or before):
        return None
    return checked_route_config(net, helper, before)


def checked_route_config(net, helper, before):
    from public_projection import published_root
    public_root = getattr(net, "base_directory",
                          net.directory.removesuffix("/" + net.channel)
                          if net.channel == "beta" else net.directory)
    path = PurePosixPath(helper)
    require(path.is_absolute() and str(path) == helper and not helper.startswith("//")
            and ".." not in path.parts and path.name == "publish-routes.py"
            and re.fullmatch(r"/[A-Za-z0-9_./-]+", helper)
            and not helper.startswith(public_root.rstrip("/") + "/")
            and not helper.startswith(published_root(net).rstrip("/") + "/")
            and not helper.startswith("/var/www/")
            and re.fullmatch(r"[a-f0-9]{64}", before),
            "Configure the release route helper and the reviewed proxy configuration SHA-256")
    return dict(helper=helper, configSha256=before)


def sealed_route_update(net, source):
    configured = route_config(net)
    if configured is None:
        return None
    tools = {}
    for name, relative in ROUTE_TOOL_SOURCES.items():
        path = source / relative
        require(path.is_file() and not path.is_symlink(), f"Frozen release route tool is absent: {relative}")
        tools[name] = sha(path)
    return dict(schema=1, **configured, tools=tools)


def validated_route_update(net, seal, *, configured=None):
    route = seal.get("routeUpdate")
    configured = route_config(net) if configured is None else checked_route_config(net, configured["helper"], configured["configSha256"])
    require(isinstance(route, dict) and route.keys() == {"schema", "helper", "configSha256", "tools"} and
            type(route.get("schema")) is int and route["schema"] == 1 and configured is not None and
            {k: route.get(k) for k in configured} == configured and
            isinstance(route.get("tools"), dict) and route["tools"].keys() == ROUTE_TOOL_SOURCES.keys() and
            all(re.fullmatch(r"[a-f0-9]{64}", str(value)) for value in route["tools"].values()) and
            "publication" in seal and "metadataRoute" not in seal,
            "Missing or changed approved release route program")
    return route

def store_route_tools(source, output, route):
    folder = output / "route-tools"
    folder.mkdir(mode=0o700)
    for name, relative in ROUTE_TOOL_SOURCES.items():
        original = source / relative
        require(original.is_file() and not original.is_symlink() and sha(original) == route["tools"][name],
                "Frozen route tool changed during build: " + name)
        data = original.read_bytes()
        require(hashlib.sha256(data).hexdigest() == route["tools"][name], "Frozen route tool drifted: " + name)
        descriptor = os.open(folder / name, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o400)
        with os.fdopen(descriptor, "wb") as target:
            target.write(data)


def verify_route_tools(stage, seal):
    route = seal.get("routeUpdate")
    if route is None:
        return
    known = (set(ROUTE_TOOL_SOURCES), set(ROUTE_TOOL_SOURCES) - {"public_migration.py"})
    require(isinstance(route.get("tools"), dict) and set(route["tools"]) in known,
            "Invalid frozen route program list")
    folder = stage / "route-tools"
    require(folder.is_dir() and not folder.is_symlink(), "Missing frozen route program bundle")
    for name, digest in route["tools"].items():
        path = folder / name
        require(path.is_file() and not path.is_symlink() and sha(path) == digest,
                "Frozen route program bundle changed: " + name)
