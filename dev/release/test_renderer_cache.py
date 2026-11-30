"""Renderer output is reused only with a trusted binding and byte-verified outputs."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

import bundle_windows_cards as windows
import dependency_preparation as dependencies


FAKE_NPM = """#!/bin/sh
if [ "$1" = "--version" ]; then echo "${FAKE_RENDER_NPM_VERSION:-9.9.9}"; exit 0; fi
if [ "$1" = "ci" ]; then
    printf 'ci\\n' >> "$FAKE_RENDER_LOG"
    if [ -f "$FAKE_RENDER_FAIL" ]; then echo 'install failed' >&2; exit 7; fi
    mkdir -p node_modules/pkg
    cp package.json node_modules/pkg/package.json
    printf 'fixture license\\n' > node_modules/pkg/LICENSE
    printf 'module.exports = 1;\\n' > node_modules/pkg/index.js
    exit 0
fi
if [ "$1" = "run" ] && [ "$2" = "bundle" ]; then
    printf 'bundle\\n' >> "$FAKE_RENDER_LOG"
    mkdir -p build
    if [ -n "$FAKE_RENDER_LEAK" ]; then
        printf '%s\\n' "$PWD" > build/puppeteer.cjs
    else
        cat bundle.cjs package.json > build/puppeteer.cjs
    fi
    exit 0
fi
exit 2
"""

FAKE_NODE = """#!/bin/sh
if [ "$1" = "--version" ]; then echo "${FAKE_RENDER_NODE_VERSION:-v26.0.0}"; exit 0; fi
exit 2
"""


@unittest.skipIf(os.name == "nt", "fixture npm uses POSIX shell tools")
class RendererCacheTest(unittest.TestCase):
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
        self.source = self.root / "source"
        self.source.mkdir()
        (self.source / "package.json").write_text('{"name":"render","version":"1.0.0"}\n')
        (self.source / "package-lock.json").write_text('{"name":"render","lockfileVersion":3,"packages":{}}\n')
        (self.source / "bundle.cjs").write_text("fixture bundle\n")
        (self.source / "resource.mjs").write_text("export const resource = 1;\n")
        self.log = self.root / "renders.log"
        self.cache = self.root / "cache"
        self.env = {"PATH": os.environ["PATH"], "HOME": str(self.root),
                    "FAKE_RENDER_LOG": str(self.log), "FAKE_RENDER_FAIL": str(self.root / "fail")}

    def run_renderer(self, target, source=None, **overrides):
        env = dict(self.env)
        env.update(overrides.pop("env", {}))
        return windows.install_renderer(source or self.source, target, cache_root=self.cache,
                                        runner=[str(self.npm)], node=self.node, env=env, **overrides)

    def lines(self, prefix):
        return len([line for line in self.log.read_text().splitlines() if line == prefix]) if self.log.exists() else 0

    def outputs(self, target):
        build = Path(target) / "build"
        return {name: (build / name).read_bytes() for name in windows.RENDER_OUTPUTS}

    def trusted(self, receipt):
        return {"key": receipt["key"], "outputs": receipt["outputs"]}

    def entry(self, key):
        return self.cache / "entries" / key

    def test_cold_then_trusted_warm_reuses_identical_bytes_without_another_install(self):
        target1 = self.root / "target-1"
        cold = self.run_renderer(target1)
        self.assertEqual(("miss", "no-trusted-output"), (cold["cache"], cold["reason"]))
        self.assertEqual((1, 1), (self.lines("ci"), self.lines("bundle")))
        first = self.outputs(target1)

        target2 = self.root / "target-2"
        warm = self.run_renderer(target2, trusted=self.trusted(cold))
        self.assertEqual(("hit", "verified trusted output"), (warm["cache"], warm["reason"]))
        self.assertEqual((1, 1), (self.lines("ci"), self.lines("bundle")))
        self.assertEqual(first, self.outputs(target2))
        self.assertEqual(cold["key"], warm["key"])

    def test_corrupt_missing_or_receiptless_cache_entries_are_rebuilt(self):
        target = self.root / "target"
        cold = self.run_renderer(target)
        expected = self.outputs(target)
        entry = self.entry(cold["key"])
        faults = {
            "puppeteer": lambda: (entry / "puppeteer.cjs").write_bytes(b"damaged"),
            "notices": lambda: (entry / "NOTICES.txt").write_bytes(b"damaged"),
            "missing-notices": lambda: (entry / "NOTICES.txt").unlink(),
            "receipt": lambda: (entry / "receipt.json").unlink(),
        }
        for name, damage in faults.items():
            with self.subTest(fault=name):
                self.run_renderer(target, trusted=self.trusted(cold))
                damage()
                before = self.lines("ci")
                rebuilt = self.run_renderer(target, trusted=self.trusted(cold))
                self.assertEqual("miss", rebuilt["cache"])
                self.assertEqual(before + 1, self.lines("ci"))
                self.assertEqual(expected, self.outputs(target))
                self.assertTrue((entry / "puppeteer.cjs").is_file())
                self.assertTrue((entry / "NOTICES.txt").is_file())

    def test_without_a_trusted_binding_even_a_valid_cache_is_a_conservative_miss(self):
        target = self.root / "target"
        cold = self.run_renderer(target)
        self.assertTrue(self.entry(cold["key"]).is_dir())
        for _ in range(2):
            again = self.run_renderer(target)
            self.assertEqual(("miss", "no-trusted-output"), (again["cache"], again["reason"]))
        self.assertEqual(3, self.lines("ci"))

    def test_inputs_tools_flags_and_runner_shape_change_the_key(self):
        baseline = self.run_renderer(self.root / "target")
        (self.source / "package-lock.json").write_text('{"name":"render","lockfileVersion":3,"packages":{"x":{}}}\n')
        lock = self.run_renderer(self.root / "target")
        self.assertNotEqual(baseline["key"], lock["key"])
        (self.source / "package.json").write_text('{"name":"render","version":"1.0.1"}\n')
        package = self.run_renderer(self.root / "target")
        self.assertNotEqual(lock["key"], package["key"])
        (self.source / "bundle.cjs").write_text("other bundle\n")
        bundle = self.run_renderer(self.root / "target")
        self.assertNotEqual(package["key"], bundle["key"])
        flags = self.run_renderer(self.root / "target", flags=("--include=dev",))
        self.assertNotEqual(bundle["key"], flags["key"])
        npm = self.run_renderer(self.root / "target", env={"FAKE_RENDER_NPM_VERSION": "10.0.0"})
        self.assertNotEqual(flags["key"], npm["key"])
        other_node = self.root / "other-node"
        other_node.write_text(FAKE_NODE.replace("v26.0.0", "v22.0.0"))
        other_node.chmod(0o755)
        node = windows.install_renderer(self.source, self.root / "target", cache_root=self.cache,
                                        runner=[str(self.npm)], node=other_node, env=self.env)
        self.assertNotEqual(npm["key"], node["key"])
        identity = windows._render_identity(self.source, [str(self.npm)], [str(self.node)], self.env,
                                            windows.RENDER_INSTALL_FLAGS)
        changed = json.loads(json.dumps(identity))
        changed["runner"] = ["wsl.exe", "--exec", "npm"]
        self.assertNotEqual(dependencies.key_digest(identity), dependencies.key_digest(changed))

    def test_a_stale_trusted_key_is_an_explicit_miss_not_a_reuse(self):
        cold = self.run_renderer(self.root / "target")
        (self.source / "package-lock.json").write_text('{"name":"render","lockfileVersion":3,"packages":{"new":{}}}\n')
        changed = self.run_renderer(self.root / "target", trusted=self.trusted(cold))
        self.assertEqual(("miss", "trusted-key-mismatch"), (changed["cache"], changed["reason"]))
        self.assertNotEqual(cold["key"], changed["key"])
        self.assertEqual(2, self.lines("ci"))

    def test_a_trusted_output_that_the_rebuild_cannot_reproduce_is_rejected(self):
        cold = self.run_renderer(self.root / "target")
        expected = self.trusted(cold)
        expected["outputs"]["puppeteer.cjs"] = {"sha256": "0" * 64, "size": cold["outputs"]["puppeteer.cjs"]["size"]}
        (self.entry(cold["key"]) / "puppeteer.cjs").write_bytes(b"damaged")
        with self.assertRaisesRegex(ValueError, "trusted receipt"):
            self.run_renderer(self.root / "target", trusted=expected)

    def test_an_independent_checkout_gets_the_same_bytes_from_the_content_cache(self):
        target1 = self.root / "target-1"
        cold = self.run_renderer(target1)
        first = self.outputs(target1)
        other = self.root / "other-checkout"
        shutil.copytree(self.source, other)
        target2 = self.root / "target-2"
        warm = self.run_renderer(target2, source=other, trusted=self.trusted(cold))
        self.assertEqual("hit", warm["cache"])
        self.assertEqual(first, self.outputs(target2))
        self.assertEqual(1, self.lines("ci"))
        self.assertNotIn(str(self.root).encode(), (target2 / "build/puppeteer.cjs").read_bytes())

    def test_a_temporary_path_leak_is_not_published_for_reuse(self):
        leaked = self.run_renderer(self.root / "target", env={"FAKE_RENDER_LEAK": "1"})
        self.assertEqual(("miss", "path-leak"), (leaked["cache"], leaked["reason"]))
        self.assertFalse(self.entry(leaked["key"]).exists())
        self.assertIn(str(self.cache).encode(), (self.root / "target/build/puppeteer.cjs").read_bytes())

    def test_a_failed_install_publishes_neither_outputs_nor_a_cache_entry(self):
        (self.root / "fail").write_text("fail")
        with self.assertRaises(subprocess.CalledProcessError):
            self.run_renderer(self.root / "target")
        self.assertFalse((self.root / "target/build").exists())
        self.assertFalse(self.cache.joinpath("entries").exists() and any(self.cache.joinpath("entries").iterdir()))


if __name__ == "__main__":
    unittest.main()
