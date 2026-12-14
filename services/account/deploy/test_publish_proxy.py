"""Account deployment owns account routes and cannot publish release downloads."""
import copy
import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("account_publish_proxy", Path(__file__).with_name("publish-proxy.py"))
proxy = importlib.util.module_from_spec(spec)
spec.loader.exec_module(proxy)


class AccountRoutes(unittest.TestCase):
    def test_account_render_preserves_download_rules_and_is_idempotent(self):
        old = b"\nai.7-sunday.com {\n    handle /Reduction/release-1.2.3.json {\n        respond existing\n    }\n}\n"
        proposed = proxy.render_account(old)
        self.assertIn(b"handle /Reduction/release-1.2.3.json", proposed)
        self.assertIn(b"respond existing", proposed)
        self.assertIn(b"handle /Reduction/account/*", proposed)
        self.assertIn(b"handle /Reduction/relay/*", proposed)
        self.assertNotIn(b"file_server", proposed)
        self.assertEqual(proxy.render_account(proposed), proposed)
        self.assertNotIn("version", __import__("inspect").signature(proxy.publish).parameters)
        self.assertNotIn("--sidecar-version", Path(proxy.__file__).read_text())

    def test_account_semantics_reject_file_serving_and_unrelated_changes(self):
        existing = {"match": [{"path": ["/other"]}], "handle": [{"handler": "static_response", "body": "unchanged"}]}
        before = {"match": [{"host": [proxy.site]}], "routes": [existing]}
        added = [
            {"match": [{"path": ["/Reduction/account"]}], "handle": [{"handler": "static_response"}]},
            {"match": [{"path": ["/Reduction/account/*"]}], "handle": [{"handler": "reverse_proxy"}]},
            {"match": [{"path": ["/Reduction/relay"]}], "handle": [{"handler": "static_response"}]},
            {"match": [{"path": ["/Reduction/relay/*"]}], "handle": [{"handler": "reverse_proxy"}]},
        ]
        after = {"match": [{"host": [proxy.site]}], "routes": [*copy.deepcopy(added), copy.deepcopy(existing)]}
        self.assertEqual(proxy.verify_account(before, after, Path("before"), Path("after"))["paths"],
                         proxy.account_paths)
        after["routes"][-1]["handle"][0]["body"] = "changed"
        with self.assertRaisesRegex(RuntimeError, "outside"):
            proxy.verify_account(before, after, Path("before"), Path("after"))
        after["routes"][0]["handle"] = [{"handler": "file_server"}]
        with self.assertRaisesRegex(RuntimeError, "cannot publish files"):
            proxy.verify_account(before, after, Path("before"), Path("after"))

    def test_account_render_replaces_the_legacy_account_only_fragment(self):
        legacy = b"""\nai.7-sunday.com {
    redir /Reduction/account /Reduction/account/ 308
    handle /Reduction/account/* {
        reverse_proxy 127.0.0.1:18794 {
            header_up X-Real-IP {remote_host}
        }
    }
}
"""
        proposed = proxy.render_account(legacy)
        self.assertIn(b"handle /Reduction/account/*", proposed)
        self.assertIn(b"handle /Reduction/relay/*", proposed)
        self.assertEqual(proposed.count(b"reverse_proxy 127.0.0.1:18794"), 2)

    def test_failed_account_health_cannot_start_config_transaction(self):
        with tempfile.TemporaryDirectory() as temporary:
            evidence = Path(temporary) / "not-created"
            with patch.object(proxy.local, "open", side_effect=OSError("account is not ready")), \
                    patch.object(proxy.ConfigTransaction, "run") as run, self.assertRaises(OSError):
                proxy.publish("0" * 64, evidence)
            run.assert_not_called()
            self.assertFalse(evidence.exists())


if __name__ == "__main__":
    unittest.main()
