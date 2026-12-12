"""Exercise metadata allowlist updates with temporary inputs, without a live Caddy service."""
import hashlib
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch


import legacy_routes as proxy


class MetadataAllowlist(unittest.TestCase):
    initial = b"\n" + proxy.site.encode() + b" {\n    reverse_proxy localhost:8787\n}\n"

    @staticmethod
    def path(version):
        return "/Reduction/release-" + version + ".json"

    def test_versions_share_one_get_head_matcher_and_existing_paths_stay_exact(self):
        first, second, third = map(self.path, ("1.0.137", "1.0.140", "1.0.141"))
        old = proxy.add_sidecar(proxy.add_sidecar(self.initial, first), second)
        new = proxy.add_sidecar(old, third)
        self.assertEqual(new, old.replace((first + " " + second).encode(), (first + " " + second + " " + third).encode()))
        self.assertEqual(new.count(b"@reductionAccountReleaseSidecar {"), 2)  # matcher and handle
        self.assertIn(b"method GET HEAD", new)
        for existing in (first, second, third):
            self.assertEqual(proxy.add_sidecar(new, existing), new)
        formatted = old.replace(b"    ", b"\t").replace(b"\t\tpath ", b"\t\t# Stable downloads\n\t\tpath ")
        self.assertEqual(proxy.add_sidecar(formatted, third), formatted.replace(second.encode(), (second + " " + third).encode()))

    def test_changed_methods_handler_and_wildcards_require_review(self):
        old = proxy.add_sidecar(self.initial, self.path("1.0.137"))
        for source, replacement in ((b"GET HEAD", b"GET HEAD POST"), (b"file_server", b"reverse_proxy localhost:8080"),
                                    (b"release-1.0.137.json", b"*")):
            with self.subTest(replacement=replacement), self.assertRaises(RuntimeError):
                proxy.add_sidecar(old.replace(source, replacement), self.path("1.0.140"))

    def test_semantic_comparison_preserves_the_other_paths_and_methods(self):
        first, second, third = map(self.path, ("1.0.137", "1.0.140", "1.0.141"))
        def adapted(paths, methods):
            matcher = {"path": paths, "method": methods}
            return {"match": [{"host": [proxy.site]}], "routes": [
                {"match": [matcher], "handle": [{"handler": "file_server"}]},
                {"match": [{"path": ["/Reduction/account/*"]}], "handle": [{"handler": "reverse_proxy"}]},
            ]}
        previous = adapted([first, second], ["GET", "HEAD"])
        revised = adapted([first, second, third], ["GET", "HEAD"])
        kept, added = proxy.equivalent(revised, proxy.config, [third])
        self.assertEqual((kept, added), (previous, [third]))
        changed = adapted([first, second, third], ["GET", "HEAD", "POST"])
        self.assertNotEqual(proxy.equivalent(changed, proxy.config, [third])[0], previous)

        with tempfile.TemporaryDirectory() as temp:
            config = Path(temp) / "Caddyfile"
            config.write_bytes(proxy.add_sidecar(proxy.add_sidecar(self.initial, first), second))
            prior_bytes = config.read_bytes()
            result = proxy.inspect_configuration(hashlib.sha256(prior_bytes).hexdigest(),
                                                 prior_bytes, previous, "1.0.140", source=config)
            before = proxy.add_sidecar(self.initial, first)
            retry = proxy.inspect_configuration(hashlib.sha256(before).hexdigest(),
                prior_bytes, previous, "1.0.140", original=before, source=config)
            with self.assertRaisesRegex(RuntimeError, "differs from preflight"):
                proxy.inspect_configuration("0" * 64, prior_bytes, previous, "1.0.140",
                                            original=before, source=config)
            self.assertEqual(result["status"], "already-configured")
            self.assertTrue(result["readOnly"] and retry["readOnly"])
            self.assertFalse(hasattr(proxy, "publish"))
            self.assertEqual(config.read_bytes(), prior_bytes)


if __name__ == "__main__":
    unittest.main()
