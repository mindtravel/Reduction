"""Publish the relay service routes only. Download routes belong to dev/release."""
import argparse
import copy
import json
import os
from pathlib import Path
import sys
import urllib.request

here = Path(__file__).resolve().parent
adapter = here / "proxy_config.py"
if not adapter.is_file():
    adapter = here.parents[2] / "dev/deploy/proxy_config.py"
sys.path.insert(0, str(adapter.parent))
from proxy_config import ConfigTransaction, comparable

site = "ai.7-sunday.com"
config = Path("/etc/caddy/Caddyfile")
lock = Path("/run/reduction-account-route.lock")
local = urllib.request.build_opener(urllib.request.ProxyHandler({}))
account_paths = ["/Reduction/account", "/Reduction/account/*", "/Reduction/relay", "/Reduction/relay/*"]


def check(value, message):
    if not value:
        raise RuntimeError(message)


def render_account(old):
    anchor = ("\n" + site + " {\n").encode()
    fragment = here.joinpath("Caddyfile.fragment").read_bytes().strip(b"\r\n") + b"\n"
    check(old.count(anchor) == 1, "Ambiguous account site")
    if fragment in old:
        return old
    # The relay part is the last six lines: its redirect and its five-line handle block.
    legacy_fragment = b"\n".join(fragment.splitlines()[:-6]) + b"\n"
    if old.count(legacy_fragment) == 1:
        return old.replace(legacy_fragment, fragment, 1)
    check(all(path.encode() not in old for path in account_paths), "Unrecognized existing account routes")
    return old.replace(anchor, anchor + fragment, 1)


def account_remainder(data, source):
    retained = copy.deepcopy(data)
    removed = []
    def walk(item, inside=False):
        if isinstance(item, list):
            for child in item:
                walk(child, inside)
        elif isinstance(item, dict):
            inside = inside or any(row.get("host") == [site] for row in item.get("match", []))
            if inside and isinstance(item.get("routes"), list):
                keep = []
                for rule in item["routes"]:
                    match = rule.get("match")
                    if match and len(match) == 1 and set(match[0]) == {"path"} and any(
                            match[0]["path"] == [path] for path in account_paths):
                        # An account publication may not introduce static downloads.
                        encoded = json.dumps(rule)
                        check('"file_server"' not in encoded, "Account routes cannot publish files")
                        removed.extend(match[0]["path"])
                    else:
                        keep.append(rule)
                item["routes"] = keep
            for key in sorted(item):
                walk(item[key], inside)
    walk(retained)
    return comparable(retained, source), sorted(removed)


def verify_account(previous, proposed, previous_path, proposed_path):
    kept_before, _ = account_remainder(previous, previous_path)
    kept_after, added = account_remainder(proposed, proposed_path)
    check(added == account_paths and kept_before == kept_after, "Routes outside the account service would change")
    return dict(paths=added)


def publish(expected_hash, evidence, dry_run=False, *, backend=None):
    with local.open("http://127.0.0.1:18794/Reduction/relay/healthz", timeout=5) as response:
        check(response.status == 200, "Relay health failed")
    return ConfigTransaction(config, lock, backend).run(
        expected_hash, render_account, verify_account, evidence, validate_only=dry_run)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--expected-sha256", required=True)
    parser.add_argument("--evidence", required=True, type=Path)
    parser.add_argument("--validate-only", action="store_true")
    args = parser.parse_args()
    os.umask(0o077)
    print(json.dumps(publish(args.expected_sha256, args.evidence, args.validate_only), sort_keys=True))
