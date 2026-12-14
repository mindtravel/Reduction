"""Resolve release tool locations through one committed environment contract."""
import argparse
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import sys

class Requirements:
    """Resolved values plus the origin of each value."""

    def __init__(self, values, sources):
        self.values = values
        self.sources = sources

    def __getitem__(self, name):
        return self.values[name]

    def __contains__(self, name):
        return bool(self.values.get(name))

    def get(self, name, default=None):
        return self.values.get(name, default)

    def require(self, names):
        missing = [name for name in names if not self.values.get(name)]
        if missing:
            raise ValueError("Missing release requirements: " + ", ".join(missing))
        return self

    @property
    def value_count(self):
        return sum(1 for value in self.values.values() if value)

    @property
    def local_count(self):
        return sum(1 for name, value in self.values.items() if value and self.sources.get(name) == "local")

    def summary(self):
        return f"env: {self.value_count} values, {self.local_count} from local"


def _read_env(path):
    values = {}
    for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        if line.startswith("export "):
            line = line[len("export "):].lstrip()
        if "=" not in line:
            raise ValueError(f"{path}:{number}: expected NAME=value")
        name, value = line.split("=", 1)
        name = name.strip()
        if not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", name):
            raise ValueError(f"{path}:{number}: invalid variable name {name!r}")
        value = value.strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in "'\"":
            value = value[1:-1]
        values[name] = value
    return values


CONTRACT_NAMES = tuple(_read_env(Path(__file__).with_name("requirements.env")))


def _run(argv):
    try:
        return subprocess.run(argv, capture_output=True, timeout=15)
    except (OSError, subprocess.SubprocessError):
        return None


def _find_windows_cmd():
    found = shutil.which("cmd.exe")
    if found:
        return found
    mounts = Path("/mnt")
    if not mounts.is_dir():
        return ""
    for mount in sorted(mounts.iterdir(), key=lambda path: path.name):
        candidate = mount / "Windows/System32/cmd.exe"
        if candidate.is_file():
            return str(candidate)
    return ""


def _to_posix(path):
    if not path:
        return ""
    if path.startswith("/"):
        return path
    wslpath = shutil.which("wslpath")
    if not wslpath:
        return ""
    result = _run([wslpath, "-u", path])
    if result is None or result.returncode:
        return ""
    value = result.stdout.decode("utf-8", errors="replace").strip()
    return value if value.startswith("/") else ""


def _cmd_output(cmd, expression):
    # /u keeps non-ASCII user paths readable, and Windows may emit its UNC warning on stderr.
    result = _run([cmd, "/u", "/c", f"echo {expression}"])
    if result is None or result.returncode:
        return ""
    lines = [line.strip() for line in result.stdout.decode("utf-16-le", errors="replace").splitlines()
             if line.strip()]
    return lines[-1] if lines else ""


def _derive(values, sources):
    cmd = values.get("REDUCTION_WINDOWS_CMD", "")
    if not cmd:
        cmd = _find_windows_cmd()
        if cmd:
            values["REDUCTION_WINDOWS_CMD"] = cmd
            sources["REDUCTION_WINDOWS_CMD"] = "derived"

    if not values.get("REDUCTION_POWERSHELL") and cmd:
        powershell = Path(cmd).parent / "WindowsPowerShell/v1.0/powershell.exe"
        if not powershell.is_file():
            system_root = _to_posix(_cmd_output(cmd, "%SystemRoot%"))
            if system_root:
                powershell = Path(system_root) / "System32/WindowsPowerShell/v1.0/powershell.exe"
        if powershell.is_file() or powershell.parent.is_dir():
            values["REDUCTION_POWERSHELL"] = str(powershell)
            sources["REDUCTION_POWERSHELL"] = "derived"

    if not values.get("REDUCTION_WINDOWS_TEMP") and cmd:
        temp = _to_posix(_cmd_output(cmd, "%TEMP%"))
        if temp:
            values["REDUCTION_WINDOWS_TEMP"] = temp
            sources["REDUCTION_WINDOWS_TEMP"] = "derived"


def windows_environment(env, **forward):
    """Overrides for Windows children. WSL otherwise restores the calling pwsh module path."""
    if env.get("WSL_DISTRO_NAME") or env.get("WSL_INTEROP"):
        # An explicit empty value lets Windows PowerShell resolve its own built-in modules.
        forward["PSModulePath"] = ""
    if os.name != "nt" and forward:
        replaced = {key.casefold() for key in forward}
        names = [item for item in env.get("WSLENV", "").split(":")
                 if item and item.partition("/")[0].casefold() not in replaced]
        forward["WSLENV"] = ":".join(names + [key + "/w" for key in forward])
    return forward


def load_requirements(root):
    root = Path(root)
    values = {}
    sources = {}
    # dev/local/local.env is the machine contract the build shell already uses; the release
    # resolver must read the same file, or exporting defaults would clear its values.
    sources_in_order = ((root / "dev/release/requirements.env", "template", False),
                        (root / "dev/local/local.env", "local", True),
                        (root / "dev/local/requirements.env", "local", False))
    for path, source, contract_only in sources_in_order:
        if not path.is_file():
            continue
        for name, value in _read_env(path).items():
            if contract_only and name not in CONTRACT_NAMES:
                continue
            if contract_only and not value and values.get(name):
                continue
            values[name] = value
            sources[name] = source
    for name, value in os.environ.items():
        if name in values or name in CONTRACT_NAMES:
            values[name] = value
            sources[name] = "environment"
    for name in CONTRACT_NAMES:
        values.setdefault(name, "")
        sources.setdefault(name, "default")
    _derive(values, sources)
    return Requirements(values, sources)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[2])
    parser.add_argument("--require", nargs="+", default=[], metavar="NAME")
    parser.add_argument("--export", action="store_true", help="emit shell assignments for the release entry point")
    args = parser.parse_args(argv)
    requirements = load_requirements(args.root).require(args.require)
    if args.export:
        # Empty entries are defaults, not decisions: exporting them would clear a value the
        # caller already holds (for example from dev/local/local.env).
        for name in sorted(requirements.values):
            if requirements.values[name]:
                print(f"export {name}={shlex.quote(requirements.values[name])}")
        for name, value in windows_environment(os.environ).items():
            print(f"export {name}={shlex.quote(value)}")
        print(f"REQUIREMENTS_VALUE_COUNT={requirements.value_count}")
        print(f"REQUIREMENTS_LOCAL_COUNT={requirements.local_count}")
    else:
        print(requirements.summary())
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except ValueError as error:
        sys.exit(f"requirements: {error}")
