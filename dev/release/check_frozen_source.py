"""Reproduce the release stages in a frozen source snapshot.

`release.sh check` freezes the source into an archive, extracts it without a `.git`
directory and runs the release tests with only the environment the pipeline forwards.
A test that quietly needs the checkout, a git repository or a machine variable can pass
in development and fail only there. Run this from a git checkout before a release:

    python3 dev/release/check_frozen_source.py
    python3 dev/release/check_frozen_source.py --stage python-tests

The stages come from `dev/release/stages.json`: the surfaces marked `frozen` run by
default, and `--stage` can run any other stage in the same snapshot.
"""
import argparse
import os
from pathlib import Path
import subprocess
import sys
import tempfile

import internal_build
import source_archive
import stages


def stage_surface(row):
    for surface in ("frozen", "gate", "release", "windows"):
        if surface in row["entries"]:
            return surface
    raise stages.ManifestError(f"Stage {row['id']} has no executor")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--repo", type=Path, default=Path(__file__).resolve().parents[2])
    parser.add_argument("--stage", action="append", default=[])
    options, extra = parser.parse_known_args(argv)
    if extra and extra[0] == "--":
        extra = extra[1:]
    repo = options.repo.resolve()
    if not (repo / ".git").exists():
        parser.error("run this from a git checkout; a frozen snapshot cannot be re-frozen")
    data = stages.load()
    selected = options.stage or stages.frozen_stages(data)
    if not selected:
        parser.error("no stages are marked frozen")
    rows = [stages.find(name, data) for name in selected]
    with tempfile.TemporaryDirectory(prefix="frozen-source-", dir="/tmp") as temporary:
        root = Path(temporary)
        records = source_archive.inventory(repo)
        archive = root / "source.tar"
        source_archive.write_source_archive(repo, archive, records)
        work, internal = root / "work", root / "internal"
        work.mkdir()
        internal.mkdir()
        snapshot = work / "source"
        snapshot.mkdir()
        source_archive.unpack_source(archive, snapshot, source_archive.sha(archive))
        env = internal_build.build_environment(work, internal)
        env["PYTHONPATH"] = str(snapshot)
        env.pop("PYTHONHOME", None)
        print(f"frozen source: {len(records)} files; no .git; "
              f"caddy forwarded: {'REDUCTION_TEST_CADDY' in env}; stages: {', '.join(selected)}")
        for row in rows:
            command = stages.entry(row["id"], stage_surface(row), data)
            executable = snapshot / command[0]
            if command[0].endswith(".py"):
                argv = [sys.executable, "-B", str(executable), *command[1:], *extra]
            else:
                argv = [str(executable), *command[1:], *extra]
            result = subprocess.run(argv, cwd=snapshot, env=env)
            if result.returncode != 0:
                return result.returncode
        return 0


if __name__ == "__main__":
    raise SystemExit(main())
