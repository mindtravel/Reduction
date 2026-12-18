import os
from pathlib import Path
import tempfile
import time
import unittest
from unittest.mock import patch

import channels


class GatePruneTest(unittest.TestCase):
    def test_old_gate_snapshots_are_dropped_and_logs_kept(self):
        with tempfile.TemporaryDirectory() as tmp:
            state = Path(tmp)
            quick = state / "internal" / "quick"
            gates = quick / ".gate"
            for index, name in enumerate(["current", "fail1", "fail2", "fail3", "orphan"]):
                if name != "orphan":
                    (quick / name).mkdir(parents=True)
                (gates / name / "source").mkdir(parents=True)
                (gates / name / "gate.log").write_text("log")
                stamp = time.time() - 100 + index
                os.utime(gates / name, (stamp, stamp))
            with patch.object(channels, "STATE", state):
                channels.prune_quick_gates(keep="current")
            self.assertTrue((gates / "current" / "source").is_dir())
            self.assertFalse((gates / "orphan").exists())
            self.assertFalse((gates / "fail1" / "source").exists())
            self.assertTrue((gates / "fail1" / "gate.log").is_file())
            self.assertTrue((gates / "fail2" / "source").is_dir())
            self.assertTrue((gates / "fail3" / "source").is_dir())


if __name__ == "__main__":
    unittest.main()
