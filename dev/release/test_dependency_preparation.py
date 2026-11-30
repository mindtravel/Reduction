"""The frozen tree owns one verified npm install; readers never share a writer's directory."""
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

import dependency_preparation as dependencies


FAKE_NPM = """#!/bin/sh
if [ "$1" = "--version" ]; then echo "9.9.9"; exit 0; fi
if [ "$1" = "ci" ]; then
    printf 'ci\\n' >> "$FAKE_NPM_LOG"
    if [ -f "$FAKE_NPM_FAIL" ]; then echo 'install failed' >&2; exit 7; fi
    if [ -n "$FAKE_NPM_SLEEP" ]; then sleep "$FAKE_NPM_SLEEP"; fi
    mkdir -p node_modules/pkg node_modules/.bin
    { cat package.json; cat package-lock.json; } > node_modules/pkg/index.js
    printf 'fixture license\\n' > node_modules/pkg/LICENSE
    ln -sf ../pkg/index.js node_modules/.bin/pkg-link
    exit 0
fi
exit 2
"""

FAKE_NODE = """#!/bin/sh
if [ "$1" = "--version" ]; then echo "v26.0.0"; exit 0; fi
exit 2
"""


@unittest.skipIf(os.name == "nt", "fixture npm uses POSIX shell tools")
class DependencyPreparationTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.npm = self.root / "fake-npm"
        self.node = self.root / "fake-node"
        self.npm.write_text(FAKE_NPM)
        self.node.write_text(FAKE_NODE)
        self.npm.chmod(0o755)
        self.node.chmod(0o755)
        self.package = self.root / "checks"
        self.package.mkdir()
        (self.package / "package.json").write_text('{"name":"fixture","version":"1.0.0"}\n')
        (self.package / "package-lock.json").write_text('{"name":"fixture","lockfileVersion":3,"packages":{}}\n')
        self.log = self.root / "installs.log"
        self.cache = self.root / "cache"
        self.env = {"PATH": os.environ["PATH"], "HOME": str(self.root),
                    "FAKE_NPM_LOG": str(self.log), "FAKE_NPM_FAIL": str(self.root / "fail")}

    def ensure(self, **overrides):
        env = dict(self.env)
        env.update(overrides.pop("env", {}))
        return dependencies.ensure(self.package, cache_root=self.cache, env=env,
                                   node=str(self.node), npm=str(self.npm), **overrides)

    def installs(self):
        return len(self.log.read_text().splitlines()) if self.log.exists() else 0

    def write(self, name, value):
        path = self.package / name
        path.write_bytes(value if isinstance(value, bytes) else value.encode())

    def test_cold_then_verified_warm_installs_once_and_reuses_the_same_receipt(self):
        first = self.ensure()
        self.assertEqual(("miss", "missing install"), (first.status, first.reason))
        self.assertEqual(1, self.installs())
        receipt = json.loads((self.package / "node_modules" / dependencies.RECEIPT_NAME).read_text())
        self.assertEqual(first.key, receipt["key"])
        self.assertEqual(first.identity, receipt["identity"])
        self.assertEqual(receipt["manifest"], dependencies._manifest(self.package / "node_modules"))

        second = self.ensure()
        self.assertEqual(("hit", "verified install"), (second.status, second.reason))
        self.assertEqual(first.key, second.key)
        self.assertEqual(1, self.installs())

    def test_missing_corrupt_or_extra_content_forces_a_full_reinstall(self):
        first = self.ensure()
        installed = self.package / "node_modules"
        faults = {
            "corrupt": lambda: (installed / "pkg/index.js").write_bytes(b"changed"),
            "missing": lambda: (installed / "pkg/index.js").unlink(),
            "extra": lambda: (installed / "pkg/extra.js").write_bytes(b"extra"),
            "receipt": lambda: (installed / dependencies.RECEIPT_NAME).unlink(),
        }
        for name, damage in faults.items():
            with self.subTest(fault=name):
                self.ensure()
                damage()
                result = self.ensure()
                self.assertEqual("miss", result.status)
                self.assertGreaterEqual(self.installs(), 2)
                self.assertTrue((installed / "pkg/index.js").is_file())
                self.assertTrue((installed / dependencies.RECEIPT_NAME).is_file())

    def test_a_link_that_escapes_the_install_is_never_a_verified_hit(self):
        self.ensure()
        outside = self.root / "outside.js"
        outside.write_bytes(b"outside")
        link = self.package / "node_modules/pkg/index.js"
        link.unlink()
        link.symlink_to(outside)
        result = self.ensure()
        self.assertEqual("miss", result.status)
        self.assertFalse(link.is_symlink())

    def test_lockfile_package_flags_and_tool_identity_are_part_of_the_key(self):
        baseline = self.ensure()
        self.write("package-lock.json", '{"name":"fixture","lockfileVersion":3,"packages":{"x":{}}}\n')
        lock = self.ensure()
        self.assertNotEqual(baseline.key, lock.key)
        self.write("package.json", '{"name":"fixture","version":"1.0.1"}\n')
        package = self.ensure()
        self.assertNotEqual(lock.key, package.key)
        flags = self.ensure(flags=("--ignore-scripts",))
        self.assertNotEqual(package.key, flags.key)
        self.npm.write_text(FAKE_NPM + "# rebuilt npm\n")
        npm = self.ensure()
        self.assertNotEqual(flags.key, npm.key)
        other_node = self.root / "other-node"
        other_node.write_text(FAKE_NODE.replace("v26.0.0", "v22.0.0"))
        other_node.chmod(0o755)
        node = dependencies.ensure(self.package, cache_root=self.cache, env=self.env,
                                   node=str(other_node), npm=str(self.npm))
        self.assertNotEqual(npm.key, node.key)

    def test_failed_install_leaves_the_previous_verified_install_untouched(self):
        first = self.ensure()
        installed = self.package / "node_modules"
        before = {path.relative_to(installed).as_posix(): path.read_bytes()
                  for path in installed.rglob("*") if path.is_file()}
        self.write("package-lock.json", '{"name":"fixture","lockfileVersion":3,"packages":{"new":{}}}\n')
        (self.root / "fail").write_text("fail")
        with self.assertRaises(subprocess.CalledProcessError):
            self.ensure()
        after = {path.relative_to(installed).as_posix(): path.read_bytes()
                 for path in installed.rglob("*") if path.is_file()}
        self.assertEqual(before, after)
        receipt = json.loads((installed / dependencies.RECEIPT_NAME).read_text())
        self.assertEqual(first.key, receipt["key"])

    def test_concurrent_callers_wait_for_one_writer_then_verify_the_same_install(self):
        script = (
            "import sys; sys.path.insert(0, sys.argv[1]); "
            "import dependency_preparation as d; "
            "r = d.ensure(sys.argv[2], cache_root=sys.argv[3], env=dict(__import__('os').environ), "
            "node=sys.argv[4], npm=sys.argv[5]); "
            "print(r.status)"
        )
        env = {**os.environ, **{key: value for key, value in self.env.items() if key != "PATH"}}
        env["PATH"] = os.environ["PATH"]
        env["FAKE_NPM_SLEEP"] = "0.5"
        command = [sys.executable, "-B", "-c", script, str(Path(dependencies.__file__).parent),
                   str(self.package), str(self.cache), str(self.node), str(self.npm)]
        processes = [subprocess.Popen(command, env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
                     for _ in range(2)]
        results = [process.communicate(timeout=30) for process in processes]
        for process, (out, error) in zip(processes, results):
            self.assertEqual(0, process.returncode, out + error)
        self.assertEqual(1, self.installs())
        self.assertTrue((self.package / "node_modules" / dependencies.RECEIPT_NAME).is_file())


if __name__ == "__main__":
    unittest.main()
