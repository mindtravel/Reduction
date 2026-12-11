"""Manifest checks shared by the local release build and install stages."""
import hashlib
import json
import re


def require(ok, message):
    if not ok:
        raise ValueError(message)


def sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def sha256_bytes(data):
    return hashlib.sha256(data).hexdigest()


def parse_manifest(raw):
    m = json.loads(raw)
    version, code = m["versionName"], m["versionCode"]
    require(re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version) and type(code) is int and code > 0,
            "Invalid Android version")
    require(m["apk"] == f"Reduction-v{version}.apk" and re.fullmatch(r"[a-f0-9]{64}", m["sha256"]),
            "Invalid APK name or SHA-256")
    patch = m.get("patch")
    if patch:
        old = patch["fromVersionCode"]
        require(type(old) is int and 0 < old < code and patch["apk"] == f"patch-{old}-{code}.bin"
                and re.fullmatch(r"[a-f0-9]{64}", patch["sha256"]), "Invalid Android patch")
    return m


def assets(manifest):
    files = [(m["apk"], m["sha256"]) for m in (manifest, manifest.get("patch")) if m]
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
