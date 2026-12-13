"""Run the release checks that used to live only in the internal build.

The Gradle gate calls these subcommands so an exit 0 from :verifyRelease means the
same checks `release.sh check` runs have passed. The npm commands come from
internal_build so the gate and the frozen candidate stage share one definition.
"""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys

import installed_http_check
import internal_build


def _environment(repo, distribution, evidence):
    env = dict(os.environ)
    env.setdefault("CHROME_PATH", "/usr/bin/google-chrome")
    if distribution is not None:
        resolved = (repo / distribution).resolve()
        env["REDUCTION_TEST_LIBRARY"] = str(resolved / "lib")
    if evidence is not None:
        env["REDUCTION_UI_EVIDENCE"] = str(evidence)
    env["REDUCTION_WEB_ASSETS"] = str(repo / "build/generated/webAssets")
    return env


def quick(repo, evidence):
    target = evidence.resolve()
    if target.exists():
        shutil.rmtree(target)
    target.mkdir(parents=True)
    env = _environment(repo, None, None)
    # Quick UI reads the current sources; never let a stale generated tree win.
    env.pop("REDUCTION_WEB_ASSETS", None)
    subprocess.run(internal_build.quick_ui_command(target), cwd=repo,
                   env=env, check=True)
    internal_build.verify_quick_report(target)


def frontend(repo, distribution, evidence, allow_not_run):
    env = _environment(repo, distribution, evidence)
    java = internal_build.windows_java(env)
    env["REDUCTION_WINDOWS_JAVA"] = java
    env["REDUCTION_TEST_JAVA"] = java
    reason = internal_build.frontend_platform_reason(env)
    if reason:
        print(reason)
        return 0 if allow_not_run else 1
    target = evidence.resolve()
    if target.exists():
        shutil.rmtree(target)
    target.mkdir(parents=True)
    installed_http_check.run(repo, (repo / distribution).resolve(), target, java, env=env)
    jar = (repo / distribution / "lib/desktop.jar").resolve()
    subprocess.run([sys.executable, "-B", str(repo / "dev/release/verify_frontend_report.py"),
                    "--require-schema", "3", "--evidence", str(target), "--jar", str(jar)],
                   cwd=repo, env=env, check=True)
    return 0


def generated_sources(repo):
    env = {**os.environ, "PYTHONPATH": str(repo)}
    env.pop("PYTHONHOME", None)
    return subprocess.run([sys.executable, "-B", str(repo / "dev/release/preflight.py"),
                           "--generated-only"], cwd=repo, env=env).returncode


def python_tests(repo):
    env = {**os.environ, "PYTHONPATH": str(repo)}
    env.pop("PYTHONHOME", None)
    return subprocess.run([sys.executable, "-m", "unittest", "discover", "-s", "dev/release",
                           "-p", "test_*.py"], cwd=repo, env=env).returncode


# The gate stage names come from dev/release/stages.json; this mapping is the
# executor each one names. A manifest stage without a callable here fails
# `python3 dev/release/stages.py check`.
GATE_COMMANDS = {
    "quick": quick,
    "frontend": frontend,
    "python": python_tests,
    "generated": generated_sources,
}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=Path(__file__).resolve().parents[2])
    sub = parser.add_subparsers(dest="command", required=True)
    quick_parser = sub.add_parser("quick")
    quick_parser.add_argument("--evidence", type=Path, required=True)
    frontend_parser = sub.add_parser("frontend")
    frontend_parser.add_argument("--distribution", type=Path, default=Path("platform/windows/build/install/reduction"))
    frontend_parser.add_argument("--evidence", type=Path, required=True)
    frontend_parser.add_argument("--allow-not-run", action="store_true")
    sub.add_parser("python")
    sub.add_parser("generated")
    args = parser.parse_args(argv)
    repo = args.repo.resolve()
    if args.command == "quick":
        quick(repo, args.evidence)
        return 0
    if args.command == "frontend":
        return frontend(repo, args.distribution, args.evidence, args.allow_not_run)
    return GATE_COMMANDS[args.command](repo)


if __name__ == "__main__":
    raise SystemExit(main())
