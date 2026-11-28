from configparser import ConfigParser
import os
from pathlib import Path
import shlex
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import install_internal_timer as timer


class InstalledTimerTest(unittest.TestCase):
    def test_reinstall_replaces_legacy_worker_and_dispatches_to_relocated_checkout(self):
        with TemporaryDirectory() as temp:
            home = Path(temp) / "user home"
            repo = Path(temp) / "development checkout"
            release = repo / "dev/release"
            release.mkdir(parents=True)
            subprocess.run(["git", "init", "-q", "-b", "main", str(repo)], check=True)
            shutil.copyfile(timer.ROOT / "dev/release/watch-internal.sh", release / "watch-internal.sh")
            (release / "channels.sh").write_text(
                'printf "%s\\n" "$1" "$REDUCTION_INTERNAL_BRANCH" >> "$HOME/calls"\n'
            )
            worker = home / ".local/state/reduction/channels/bin/watch-internal.sh"
            worker.parent.mkdir(parents=True)
            worker.write_text('exec /bin/bash "$1/tools/release/channels.sh" internal\n')
            env = {**os.environ, "HOME": str(home)}
            stale = subprocess.run(["bash", str(worker), str(repo), "main"], env=env, capture_output=True)
            self.assertNotEqual(stale.returncode, 0)
            self.assertFalse((home / "calls").exists())

            old_mask = os.umask(0o077)
            try:
                with patch.dict(os.environ, {"HOME": str(home)}), patch.object(timer, "ROOT", repo), \
                        patch.object(timer, "systemctl") as systemctl, patch.object(sys, "argv", ["install_internal_timer"]):
                    timer.main()
                systemctl.assert_any_call("daemon-reload")
            finally:
                os.umask(old_mask)

            service = home / ".config/systemd/user" / (timer.UNIT + ".service")
            unit = ConfigParser(interpolation=None)
            unit.read(service)
            condition = shlex.split(unit["Service"]["ExecCondition"].replace("$$", "$"))
            command = shlex.split(unit["Service"]["ExecStart"])
            self.assertFalse(worker.exists())
            subprocess.run(condition, env=env, check=True)
            subprocess.run(command, env=env, check=True)
            self.assertEqual((home / "calls").read_text().splitlines(), ["internal", "main"])
            subprocess.run(["git", "-C", str(repo), "symbolic-ref", "HEAD", "refs/heads/other"], check=True)
            self.assertEqual(subprocess.run(condition, env=env).returncode, 1)


if __name__ == "__main__":
    unittest.main()
