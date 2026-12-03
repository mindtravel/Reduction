"""Trial-channel soak records and promotion gates.

A trial seal carries an ISO-8601 ``sealedAt`` timestamp.  Promoting that same
candidate to beta requires the seal to be at least the configured number of
hours old and to still be the newest trial candidate.
"""
from datetime import datetime, timezone
import json
import math
import os
from pathlib import Path
import re

DEFAULT_SOAK_HOURS = 24.0
SOAK_HOURS_ENV = "REDUCTION_TRIAL_SOAK_HOURS"
PUBLIC_CHANNELS = ("beta", "stable", "trial")
VERSION = re.compile(r"(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}")


def require(ok, message):
    if not ok:
        raise ValueError(message)


def parse_soak_hours(raw):
    if isinstance(raw, bool):
        raise ValueError("soak hours must be a non-negative number")
    try:
        value = float(raw)
    except (TypeError, ValueError) as error:
        raise ValueError("soak hours must be a non-negative number") from error
    require(math.isfinite(value) and value >= 0,
            "soak hours must be a finite non-negative number")
    return value


def configured_soak_hours(explicit=None):
    if explicit is not None:
        return parse_soak_hours(explicit)
    raw = os.environ.get(SOAK_HOURS_ENV)
    if raw is None or raw == "":
        return DEFAULT_SOAK_HOURS
    return parse_soak_hours(raw)


def _read(path):
    if path.is_symlink() or not path.is_file():
        return None
    try:
        return json.loads(path.read_bytes())
    except (OSError, ValueError):
        return None


def _seal(path, channel):
    seal = _read(path)
    version = path.parent.name
    if (not isinstance(seal, dict) or seal.get("channel") != channel or
            seal.get("version") != version or not VERSION.fullmatch(version) or
            type(seal.get("code")) is not int or seal["code"] <= 0):
        return None
    return seal


def seal_timestamp(seal):
    require(isinstance(seal, dict), "Missing trial seal")
    raw = seal.get("sealedAt")
    require(isinstance(raw, str) and raw, "Trial seal has no soak timestamp")
    try:
        value = datetime.fromisoformat(raw.replace("Z", "+00:00"))
    except ValueError as error:
        raise ValueError("Trial seal has an invalid soak timestamp") from error
    if value.tzinfo is None:
        value = value.replace(tzinfo=timezone.utc)
    return value.astimezone(timezone.utc)


def latest_trial_seal(state):
    root = Path(state) / "trial"
    seals = []
    if not root.is_dir() or root.is_symlink():
        return None
    for path in root.glob("*/seal.json"):
        if path.parent.is_symlink():
            continue
        seal = _seal(path, "trial")
        if seal is not None:
            seals.append((seal["code"], seal["version"], seal))
    return max(seals, key=lambda row: (row[0], tuple(map(int, row[1].split("."))))) if seals else None


def trial_source_seal(state, version, candidate):
    """Return the trial seal only when promotion actually starts from that candidate."""
    path = Path(state) / "trial" / version / "seal.json"
    if path.parent.is_symlink():
        return None
    seal = _seal(path, "trial")
    if seal is None or seal.get("candidate") != candidate:
        return None
    return seal


def check_trial_soak(state, channel, version, candidate, hours=None, now=None):
    if channel != "beta":
        return
    seal = trial_source_seal(state, version, candidate)
    if seal is None:
        return
    latest = latest_trial_seal(state)
    require(latest is not None and latest[1] == version and
            latest[2].get("candidate") == candidate and
            latest[2].get("manifest") == seal.get("manifest"),
            "This trial candidate has been replaced; promote the current trial seal")
    hours = configured_soak_hours(hours)
    sealed_at = seal_timestamp(seal)
    current = now or datetime.now(timezone.utc)
    if current.tzinfo is None:
        current = current.replace(tzinfo=timezone.utc)
    elapsed = (current.astimezone(timezone.utc) - sealed_at).total_seconds()
    required = hours * 3600
    require(elapsed >= required,
            f"Trial candidate must soak at least {hours:g} hours before beta promotion "
            f"(sealed {elapsed / 3600:g} hours ago)")


def used_version_codes(state, channel):
    """Codes a new seal in ``channel`` must not reuse.

    Trial is isolated from both production channels.  Existing beta/stable
    cross-channel reservations remain untouched by this new rule.
    """
    used = {}
    for other in PUBLIC_CHANNELS:
        if other == channel:
            continue
        if channel != "trial" and other != "trial":
            continue
        root = Path(state) / other
        if not root.is_dir() or root.is_symlink():
            continue
        for path in root.glob("*/seal.json"):
            if path.parent.is_symlink():
                continue
            seal = _seal(path, other)
            if seal is not None:
                used.setdefault(seal["code"], (other, seal["version"]))
    return used


def check_promotion_version(state, channel, version, code):
    """Reject a promotion whose target or trial channel already uses this code."""
    require(type(code) is int and code > 0, "Invalid Android version code")
    for other in PUBLIC_CHANNELS:
        if other == channel or (channel != "trial" and other != "trial"):
            continue
        root = Path(state) / other
        if not root.is_dir() or root.is_symlink():
            continue
        for path in root.glob("*/seal.json"):
            if path.parent.is_symlink():
                continue
            seal = _seal(path, other)
            if seal is not None and seal["code"] == code:
                raise ValueError(f"Android versionCode {code} already exists in channel {other} "
                                 f"({path.parent.name})")
    root = Path(state) / channel
    if not root.is_dir() or root.is_symlink():
        return
    for path in root.glob("*/seal.json"):
        if path.parent.is_symlink() or path.parent.name == version:
            continue
        seal = _seal(path, channel)
        if seal is not None and seal["code"] >= code:
            raise ValueError(f"Target channel {channel} already has versionCode {seal['code']} "
                             f"at or above {code} ({path.parent.name})")
