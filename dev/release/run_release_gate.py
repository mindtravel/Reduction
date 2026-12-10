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

import internal_build
import requirements


def _environment(repo, distribution, evidence):
    env = dict(os.environ)
    env.setdefault("CHROME_PATH", "/usr/bin/google-chrome")
    if distribution is not None:
        resolved = (repo / distribution).resolve()
        env["REDUCTION_TEST_LIBRARY"] = str(resolved / "lib")
        env["REDUCTION_TEST_JAVA"] = env.get("REDUCTION_TEST_JAVA") or (
            str(Path(env["JAVA_HOME"]) / "bin/java") if env.get("JAVA_HOME") else "java")
    if evidence is not None:
        env["REDUCTION_UI_EVIDENCE"] = str(evidence)
    env["REDUCTION_WEB_ASSETS"] = str(repo / "build/generated/webAssets")
    return env


def _windows_environment(repo, env):
    if env.get("SystemRoot"):
        return env
    powershell = requirements.load_requirements(repo).get("REDUCTION_POWERSHELL")
    if powershell:
        root = Path(powershell).parents[3]
        if root.is_dir():
            env["SystemRoot"] = str(root)
    return env


def quick(repo, evidence):
    target = evidence.resolve()
    if target.exists():
        shutil.rmtree(target)
    target.mkdir(parents=True)
    subprocess.run(internal_build.quick_ui_command(target), cwd=repo,
                   env=_environment(repo, None, None), check=True)
    internal_build.verify_quick_report(target)


def frontend(repo, distribution, evidence, allow_not_run):
    env = _windows_environment(repo, _environment(repo, distribution, evidence))
    reason = internal_build.frontend_platform_reason(env)
    if reason:
        print(reason)
        return 0 if allow_not_run else 1
    target = evidence.resolve()
    if target.exists():
        shutil.rmtree(target)
    target.mkdir(parents=True)
    subprocess.run(list(internal_build.FRONTEND_JOURNEY), cwd=repo, env=env, check=True)
    jar = (repo / distribution / "lib/desktop.jar").resolve()
    subprocess.run([sys.executable, "-B", str(repo / "dev/release/verify_frontend_report.py"),
                    "--require-chat", "--evidence", str(target), "--jar", str(jar)],
                   cwd=repo, env=env, check=True)
    return 0


def python_tests(repo):
    env = {**os.environ, "PYTHONPATH": str(repo)}
    env.pop("PYTHONHOME", None)
    return subprocess.run([sys.executable, "-m", "unittest", "discover", "-s", "dev/release",
                           "-p", "test_*.py"], cwd=repo, env=env).returncode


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
    args = parser.parse_args(argv)
    repo = args.repo.resolve()
    if args.command == "quick":
        quick(repo, args.evidence)
        return 0
    if args.command == "frontend":
        return frontend(repo, args.distribution, args.evidence, args.allow_not_run)
    return python_tests(repo)


if __name__ == "__main__":
    raise SystemExit(main())
