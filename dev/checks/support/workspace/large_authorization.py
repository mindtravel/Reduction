"""A small profile that behaves like a user authorizing their whole home directory.

The workspace command keeps its private staging tree inside the application data
directory.  A person who authorizes their complete profile therefore also covers
that application data directory, which is exactly the case the production launcher
must refuse until the host excludes it.  Building this tree is cheap: it creates
files in a temporary directory and installs nothing, so the Windows native contract
and the Linux reachability tests share the same shape.
"""
from dataclasses import dataclass
from pathlib import Path

SECRET = "APP-DATA-SECRET"
SENTINEL = "STAGING-SENTINEL"
READABLE = "readable"


@dataclass(frozen=True)
class LargeAuthorization:
    profile: Path
    appdata: Path
    staging: Path
    other_staging: Path
    sentinel: Path
    secret: Path
    temp: Path
    read_only: Path
    read_only_file: Path
    writable: Path
    ticket: Path

    def mounts(self):
        return [dict(path=str(self.profile), writable=True),
                dict(path=str(self.read_only), writable=False),
                dict(path=str(self.writable), writable=True)]

    def excluded(self):
        return [str(self.appdata)]


def create(base):
    """Build the profile tree under ``base`` and return its named paths."""
    base = Path(base)
    profile = base / "profile"
    profile.mkdir()
    appdata = profile / "AppData/Local/Reduction-beta"
    appdata.mkdir(parents=True)
    staging = appdata / "command-staging"
    staging.mkdir()
    other = staging / "another-command"
    other.mkdir()
    sentinel = other / "sentinel.txt"
    sentinel.write_text(SENTINEL, encoding="utf-8")
    secret = appdata / "personal.sqlite3"
    secret.write_text(SECRET, encoding="utf-8")
    temp = profile / "Temp"
    temp.mkdir()
    read_only = profile / "read-only"
    read_only.mkdir()
    read_only_file = read_only / "only.txt"
    read_only_file.write_text(READABLE, encoding="utf-8")
    writable = profile / "narrow-writable"
    writable.mkdir()
    ticket = profile / "ticket"
    ticket.mkdir()
    return LargeAuthorization(profile=profile, appdata=appdata, staging=staging,
                              other_staging=other, sentinel=sentinel, secret=secret, temp=temp,
                              read_only=read_only, read_only_file=read_only_file,
                              writable=writable, ticket=ticket)
