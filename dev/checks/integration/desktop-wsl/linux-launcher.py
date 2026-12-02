"""Exercise the Linux service entry with private mounts, sockets and profile directories."""
import json
from pathlib import Path
import shutil
import socket
import subprocess
from tempfile import TemporaryDirectory


ROOT = Path(__file__).resolve().parents[4]

with TemporaryDirectory(dir="/var/tmp", prefix="reduction-linux-launch-") as tmp:
    work = Path(tmp)
    program = work / "program"
    desktop = program / "platform/windows"
    desktop.mkdir(parents=True)
    (program / "dev/build").mkdir(parents=True)
    shutil.copy2(ROOT / "platform/wsl/start.sh", desktop)
    shutil.copy2(ROOT / "dev/build/env.sh", program / "dev/build")
    distribution = desktop / "build/install/reduction/bin"
    distribution.mkdir(parents=True)
    backend = distribution / "reduction"
    backend.write_text("""#!/usr/bin/python3
import json, os, sys
from pathlib import Path
Path(os.environ["REDUCTION_DATA_DIR"], "receipt.json").write_text(json.dumps([
    os.getenv("DISPLAY"), os.getenv("PULSE_SERVER"), os.getenv("REDUCTION_ROOT"), sys.argv[1:]
]))
""")
    backend.chmod(0o755)
    data = work / "selected volume"
    data.mkdir()
    runtime = work / "runtime"
    (runtime / "pulse").mkdir(parents=True)
    # Bind a real Linux socket into each test location. The launcher only discovers it.
    with socket.socket(socket.AF_UNIX) as sock:
        sock.bind(str(work / "socket"))
        for name, wslg, native_pulse, explicit, expected in (
            ("plain Linux", False, False, {}, [None, None]),
            ("WSLg user service", True, False, {}, [":0", "unix:/mnt/wslg/PulseServer"]),
            ("native session on WSL", True, True, {"DISPLAY": ":12"}, [":12", None]),
            ("explicit audio server", True, True, {"DISPLAY": ":14", "PULSE_SERVER": "unix:/custom/pulse"},
             [":14", "unix:/custom/pulse"]),
        ):
            args = ["bwrap", "--die-with-parent", "--unshare-net", "--ro-bind", "/", "/", "--tmpfs", "/mnt",
                    "--tmpfs", "/tmp", "--bind", str(work), str(work), "--bind", str(data), "/mnt/selected",
                    "--chdir", str(work)]
            if wslg:
                for dest in ("/mnt/wslg/PulseServer", "/mnt/wslg/.X11-unix/X0", "/tmp/.X11-unix/X0"):
                    args += ["--ro-bind", str(work / "socket"), dest]
            if native_pulse:
                args += ["--ro-bind", str(work / "socket"), str(runtime / "pulse/native")]
            receipt = data / "receipt.json"
            receipt.unlink(missing_ok=True)
            subprocess.run(args + ["bash", str(desktop / "start.sh"), "--serve"], check=True, timeout=6, env={
                "PATH": "/usr/bin:/bin", "HOME": tmp, "XDG_RUNTIME_DIR": str(runtime),
                "REDUCTION_DATA_DIR": "/mnt/selected", "REDUCTION_CONFIG_DIR": str(work / "settings"), **explicit,
            })
            assert json.loads(receipt.read_text()) == expected + [str(program), ["8780"]], name
            print("PASS " + name + " launched with the selected volume and expected display/audio")
