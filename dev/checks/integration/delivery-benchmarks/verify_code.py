"""Recheck only the two Python deliveries in a Linux network namespace."""
import csv
import io
import json
from pathlib import Path
import subprocess
import sys

RANGES = [
    ([], []),
    ([2, 2, 2], [[2, 2]]),
    ([-1, -2, 0, 2], [[-2, 0], [2, 2]]),
    ([10**24, -10**24], [[-10**24, -10**24], [10**24, 10**24]]),
    ([6, 3, 1, 5, 2], [[1, 3], [5, 6]]),
]
TOTALS = [
    ("", []),
    ("x,8\nx,-8", [["x", "0"]]),
    ('"a,b",4\n\n茶,-5\n"a,b",10', [["a,b", "14"], ["茶", "-5"]]),
    ("z,0\na,-7", [["a", "-7"], ["z", "0"]]),
    ("a,999999999999999999999\na,1", [["a", "1000000000000000000000"]]),
]


def sandbox(root, name):
    command = [
        "bwrap", "--unshare-all", "--die-with-parent", "--new-session",
        "--ro-bind", "/usr", "/usr", "--symlink", "usr/lib", "/lib",
        "--symlink", "usr/lib64", "/lib64", "--symlink", "usr/bin", "/bin",
        "--proc", "/proc", "--dev", "/dev", "--tmpfs", "/tmp",
        "--dir", "/work", "--chdir", "/work", "--clearenv", "--setenv", "PATH", "/usr/bin",
    ]
    for filename in (name + ".py", "test_" + name + ".py"):
        path = root / "delivery" / "workspace" / filename
        if path.resolve() != path or not path.is_file() or not path.stat().st_size:
            raise ValueError(f"Missing or invalid delivery: {filename}")
        command.extend(["--ro-bind", str(path), "/work/" + filename])
    return command + [
        "--", "/usr/bin/timeout", "-k", "1", "20", "prlimit", "--as=268435456",
        "--cpu=10", "--", "python3", "-B",
    ]


def verify(root, name, samples):
    command = sandbox(root, name)
    subprocess.run(command + ["-m", "unittest", "test_" + name],
                   input=b"", timeout=25, check=True)
    for index, (data, expected) in enumerate(samples, 1):
        ranges = name == "ranges"
        stdin = json.dumps(data) if ranges else "category,cents\n" + data + "\n"
        result = subprocess.run(command + [name + ".py"], input=stdin, text=True,
                                stdout=subprocess.PIPE, timeout=5, check=True)
        actual = json.loads(result.stdout) if ranges else list(csv.reader(io.StringIO(result.stdout)))
        if actual != expected:
            raise ValueError(f"{name} independent input {index} failed")
    print(f"{name}: {len(samples)} independent checks passed")


if __name__ == "__main__":
    run = Path(sys.argv[1]).resolve(strict=True)
    verify(run / "06-sandbox-totals", "totals", TOTALS)
    verify(run / "07-sandbox-ranges", "ranges", RANGES)
