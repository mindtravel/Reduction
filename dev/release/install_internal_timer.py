"""Install the internal build timer in the release owner's WSL user manager."""
import argparse
import os
from pathlib import Path
import subprocess

from android_publish import save

UNIT = "reduction-internal-build"
ROOT = Path(__file__).resolve().parents[2]


def systemctl(*args):
    subprocess.run(["systemctl", "--user", *args], check=True)


def quote(value):
    value = str(value)
    if any(ch in value for ch in "\0\r\n"):
        raise ValueError("Invalid path or branch in unit definition")
    return '"' + value.replace("\\", "\\\\").replace('"', '\\"').replace("%", "%%").replace("$", "$$") + '"'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--remove", action="store_true")
    parser.add_argument("--branch", default="main")
    args = parser.parse_args()
    os.umask(0o077)
    units = Path.home() / ".config/systemd/user"
    timer = UNIT + ".timer"
    service = UNIT + ".service"
    if args.remove:
        systemctl("disable", "--now", timer)
        for name in (timer, service):
            (units / name).unlink(missing_ok=True)
        systemctl("daemon-reload")
        return
    subprocess.run(["git", "check-ref-format", "refs/heads/" + args.branch], check=True)
    # Check the branch with installed commands before executing any code from the checkout.
    branch_check = 'test "$(git -c "safe.directory=$1" -C "$1" symbolic-ref -q HEAD)" = "refs/heads/$2"'
    condition = " ".join(map(quote, (branch_check, "check-branch", ROOT, args.branch)))
    worker = ROOT / "dev/release/watch-internal.sh"
    save(units / service, ("[Unit]\nDescription=Verify and publish a private Reduction development build\n"
         "[Service]\nType=oneshot\nTimeoutStartSec=infinity\nUMask=0077\n"
         f"ExecCondition=/bin/bash -c {condition}\nExecStart=/bin/bash {quote(worker)} {quote(args.branch)}\n").encode())
    save(units / timer, ("[Unit]\nDescription=Check Reduction development inputs every five minutes\n"
         "[Timer]\nOnCalendar=*-*-* *:00/5:00\nPersistent=true\nAccuracySec=15s\n"
         "[Install]\nWantedBy=timers.target\n").encode())
    systemctl("daemon-reload")
    (Path.home() / ".local/state/reduction/channels/bin/watch-internal.sh").unlink(missing_ok=True)
    systemctl("enable", "--now", timer)
    systemctl("start", "--no-block", service)
    print(f"Enabled {timer}; the first private build has been requested.")


if __name__ == "__main__":
    main()
