"""Release-owned public projection; no account routing or separate authorization ledger."""
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
from urllib.parse import urlsplit

PUBLIC_DOWNLOAD_PROTOCOL = "reduction-public-downloads-v1"
PUBLIC_DOWNLOAD_DESCRIPTOR = {"protocol": PUBLIC_DOWNLOAD_PROTOCOL, "methods": ["GET", "HEAD"], "range": True}
DESCRIPTOR_NAME = "downloads-contract.json"


def require(value, message):
    if not value:
        raise ValueError(message)


def projection_root(legacy_root, public_root):
    public, legacy = PurePosixPath(public_root), PurePosixPath(legacy_root)
    require(public.is_absolute() and str(public) == public_root and public != legacy and
            public not in legacy.parents and legacy not in public.parents and ".." not in public.parts and
            not any(char in public_root for char in "\r\n\0"), "Public projection must be separate from the legacy directory")
    return public_root


def _legacy_root(directory, channel):
    return directory.removesuffix("/" + channel) if channel == "beta" else directory


def published_root(net):
    base = getattr(net, "base_directory", _legacy_root(net.directory, net.channel))
    return projection_root(base, getattr(net, "public_root", os.environ.get("REDUCTION_UPDATE_PUBLIC_DIR", base + ".published")))


def published_directory(net):
    return str(PurePosixPath(published_root(net)) / PurePosixPath(urlsplit(net.manifest_url).path.lstrip("/")).parent)


def descriptor_bytes(public_root):
    descriptor = dict(PUBLIC_DOWNLOAD_DESCRIPTOR, rootSha256=hashlib.sha256(public_root.encode()).hexdigest())
    return (json.dumps(descriptor, sort_keys=True) + "\n").encode()


def declaration(seal):
    require(seal.get("channel") != "trial",
            "The trial release channel has been removed; trial seals are not supported")
    require(seal.get("downloadProtocol") == PUBLIC_DOWNLOAD_PROTOCOL, "Unknown sealed download protocol")
    legacy = _legacy_root(seal["directory"], seal["channel"])
    public = projection_root(legacy, seal["publicRoot"])
    prefix = PurePosixPath(urlsplit(seal["url"]).path).parent
    require(prefix.is_absolute() and ".." not in prefix.parts, "Invalid projection URL prefix")
    return legacy, public, str(PurePosixPath(public) / str(prefix).lstrip("/"))


def add_descriptor(stage, seal):
    body = descriptor_bytes(seal["publicRoot"])
    (Path(stage) / DESCRIPTOR_NAME).write_bytes(body)


def initialize_projection(seal, config, *, validate_only=False):
    """Validate first; initialize only the current approved channel's descriptor."""
    legacy_name, public_name, directory_name = declaration(seal)
    legacy, public, directory = map(Path, (legacy_name, public_name, directory_name))
    require(legacy.is_dir() and legacy.resolve() == legacy, "Expected a regular legacy directory")
    require(public.resolve() == public and config.resolve() == config, "Linked projection or configuration path")
    for ancestor in public.parents:
        require(ancestor.is_dir() and ancestor.stat().st_mode & 0o001,
                "Public projection parent must allow reader traversal: " + str(ancestor))
    require((public if public.exists() else public.parent).stat().st_dev == legacy.stat().st_dev,
            "Public and legacy directories must share a filesystem")
    marker = public / ".release-downloads-root.json"
    identity = {"schema": 1, "legacyRoot": str(legacy), "publicRoot": str(public), "config": str(config)}
    if public.exists():
        require(public.is_dir() and not public.is_symlink(), "Expected a regular public projection")
        if any(public.iterdir()):
            require(marker.is_file() and not marker.is_symlink() and json.loads(marker.read_bytes()) == identity,
                    "Refusing an unowned or mixed public directory")
    require(directory.resolve() == directory, "Public channel cannot be a symbolic link")
    body = descriptor_bytes(str(public))
    destination = directory / DESCRIPTOR_NAME
    if destination.exists() or destination.is_symlink():
        require(destination.is_file() and not destination.is_symlink() and destination.read_bytes() == body,
                "Public download contract changed")
    expected = {"kind":"download-contract", "name":DESCRIPTOR_NAME,
                "sha256":hashlib.sha256(body).hexdigest(), "size":len(body),
                "path":urlsplit(seal["url"]).path.removesuffix("manifest.json")+DESCRIPTOR_NAME}
    require(expected in seal["publication"]["artifacts"], "Projection descriptor is absent from the sealed inventory")
    if validate_only:
        return {"status":"projection-validated", "publicRoot":str(public)}
    public.mkdir(mode=0o755, exist_ok=True)
    public.chmod(0o755)
    if not marker.exists():
        with marker.open("xb") as stream:
            stream.write((json.dumps(identity, sort_keys=True) + "\n").encode())
            stream.flush()
            os.fsync(stream.fileno())
        marker.chmod(0o600)
    current=public
    for part in directory.relative_to(public).parts:
        current=current/part
        require(not current.is_symlink(), "Public channel cannot be a symbolic link")
        current.mkdir(mode=0o755, exist_ok=True)
        current.chmod(0o755)
    if not destination.exists():
        with destination.open("xb") as stream:
            stream.write(body); stream.flush(); os.fsync(stream.fileno())
        destination.chmod(0o644)
    require(destination.read_bytes() == body, "Public download contract changed")
    return {"status":"projection-ready", "publicRoot":str(public)}
