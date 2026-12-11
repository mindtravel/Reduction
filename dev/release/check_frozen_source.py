"""Reproduce the release Python gate in a frozen source snapshot.

`release.sh check` freezes the source into an archive, extracts it without a `.git`
directory and runs the release tests with only the environment the pipeline forwards.
A test that quietly needs the checkout, a git repository or a machine variable can pass
in development and fail only there. Run this from a git checkout before a release:

    python3 dev/release/check_frozen_source.py

It builds the same archive, unpacks it, forwards the same environment and runs
`python3 -m unittest discover -s dev/release -p 'test_*.py'` in the extracted tree.
"""
import argparse
import os
from pathlib import Path
import subprocess
import sys
import tempfile

import internal_build
import source_archive


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=Path(__file__).resolve().parents[2])
    args = parser.parse_args(argv)
    repo = args.repo.resolve()
    if not (repo / ".git").exists():
        parser.error("run this from a git checkout; a frozen snapshot cannot be re-frozen")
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
              f"caddy forwarded: {'REDUCTION_TEST_CADDY' in env}")
        result = subprocess.run([sys.executable, "-m", "unittest", "discover",
                                 "-s", "dev/release", "-p", "test_*.py"],
                                cwd=snapshot, env=env)
        return result.returncode


if __name__ == "__main__":
    raise SystemExit(main())
