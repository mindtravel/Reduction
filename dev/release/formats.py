"""Formats a release writes and reads, taken from its own source.

Beta and Stable are installed side by side and sync the same personal library, and going
back to Stable is the fallback when Beta breaks. So a release may only write what the
current Stable can already read: Stable learns to read first, then Beta starts to write.

The numbers come from the declarations in the source: every `UserFile`/`EntryFile` states
`writes` and `reads`, and the personal library states its schema version. Nothing is kept
by hand, and a release that predates the declarations reads version 1 of every user file.
"""
import json
import re
import subprocess
import tarfile
from pathlib import Path, PurePosixPath

LIBRARY = "personal library"
DECLARATION = re.compile(
    r"\b(?:UserFile|EntryFile)(?:<[^()]*>)?\(\s*name\s*=\s*\"([^\"]+)\",\s*"
    r"writes\s*=\s*(\d+),\s*reads\s*=\s*(\d+)\.\.(\d+)")
MENTION = re.compile(r"\b(?:UserFile|EntryFile)(?:<[^()]*>)?\(\s*name\s*=\s*\"")
LIBRARY_VERSION = re.compile(r"\bCURRENT_SCHEMA_VERSION\s*=\s*(\d+)")
DEFINITION = "runtime/api/src/io/UserFile.kt"


def production(name):
    parts = PurePosixPath(name).parts
    return (name.endswith(".kt") and "src" in parts and parts[0] not in ("archive", "dev")
            and "build" not in parts and "test" not in parts and name != DEFINITION)


def declared(sources):
    """`sources` yields (posix path, text). Returns {name: {"writes": n, "reads": n}}."""
    formats = {}
    for name, text in sources:
        if not production(name):
            continue
        found = DECLARATION.findall(text)
        if len(found) != len(MENTION.findall(text)):
            raise ValueError(f"{name}: a user file must state name, writes and reads as literals, in that order")
        for file_name, writes, _, reads in found:
            if file_name in formats:
                raise ValueError(f"{file_name} is declared twice")
            formats[file_name] = {"writes": int(writes), "reads": int(reads)}
        if PurePosixPath(name).name == "PersonalStore.kt":
            version = LIBRARY_VERSION.search(text)
            if version:
                formats[LIBRARY] = {"writes": int(version[1]), "reads": int(version[1])}
    if LIBRARY not in formats:
        raise ValueError("The personal library schema version was not found in this source")
    return formats


def from_tree(root):
    """Read the tracked sources of a checkout; walking build output would take minutes."""
    root = Path(root)
    listed = subprocess.check_output(["git", "ls-files", "-z", "--", "*.kt"], cwd=root).decode("utf-8").split("\0")
    return declared((name, (root / name).read_text(encoding="utf-8"))
                    for name in sorted(listed) if name and production(name) and (root / name).is_file())


def from_archive(archive):
    def members():
        with tarfile.open(archive) as source:
            for member in source:
                if member.isfile() and production(member.name):
                    yield member.name, source.extractfile(member).read().decode("utf-8")
    return declared(members())


def unreadable_by(candidate, stable):
    """Every format the candidate writes that the Stable release cannot read."""
    problems = []
    for name, numbers in sorted(candidate.items()):
        readable = stable.get(name, {"reads": 1})["reads"]
        if numbers["writes"] > readable:
            problems.append(f"{name}: this release writes version {numbers['writes']}, "
                            f"Stable reads up to {readable}")
    return problems


def refused_for_beta(state, candidate_archive):
    """Why this candidate may not go to Beta, judged against the Stable sealed on this machine.

    `state` is the release state directory. With no Stable release there is nothing to fall
    back to and nothing to check. A Stable whose sealed source is gone cannot be compared,
    and that is a refusal rather than a pass.
    """
    record = Path(state) / "stable" / "latest.json"
    if not record.is_file():
        return []
    stable = json.loads(record.read_text(encoding="utf-8"))
    archive = Path(state) / "internal" / str(stable.get("candidate")) / "source.tar"
    if not archive.is_file():
        return [f"the sealed source of Stable {stable.get('version')} is missing, so its readable formats are unknown"]
    return unreadable_by(from_archive(candidate_archive), from_archive(archive))
