#!/usr/bin/env python3
"""Restricted SSH relay for a registered phone. Library keys remain on the endpoints."""
import os
import shlex
import sys

CONFIG = "/etc/reduction-public-sync/phone-curl.conf"
HEADERS = ["-H", "X-Reduction: 1"]
JSON_BODY = ["-H", "Content-Type: application/json", "--data-binary", "@-"]
PREFIX = ["curl", "-s", "-m", "60", "--noproxy", "*", *HEADERS]
HOST = os.environ.get("REDUCTION_BACKEND_URL", "http://127.0.0.1:" + os.environ.get("REDUCTION_PORT", "8780"))
RELAY = os.environ.get("REDUCTION_RELAY_URL", "http://127.0.0.1:" + os.environ.get("REDUCTION_RELAY_PORT", "18782"))

def command(args):
    # /personal/pair is direct SSH only. Neither the key nor the clear library crosses this relay.
    for path, options in [("/personal/health", []), ("/personal/exchange", JSON_BODY), ("/personal/parts", JSON_BODY), ("/control/exchange", JSON_BODY), ("/personal/join", JSON_BODY)]:
        if args == [*PREFIX, *options, HOST + path]:
            return ["curl", "--disable", "--silent", "--show-error", "--config", CONFIG,
                    "--max-time", "60", "--noproxy", "*", *HEADERS, *options, RELAY + path]
    return None

if __name__ == "__main__":
    try:
        incoming = shlex.split(os.environ.get("SSH_ORIGINAL_COMMAND", ""))
    except ValueError:
        incoming = []
    fixed = command(incoming)
    if fixed is not None:
        os.execv("/usr/bin/curl", fixed)
    if incoming == [*PREFIX, *JSON_BODY, HOST + "/sync"]:
        print('{"error":"Upgrade Reduction on both devices"}')
        sys.exit(1)
    identity = {("hostname",): "Reduction public sync", ("whoami",): "reduction-sync",
                ("ver",): "Reduction sync relay", ("uname", "-a"): "Reduction sync relay"}
    if tuple(incoming) in identity:
        print(identity[tuple(incoming)])
        sys.exit(0)
    sys.stderr.write("This identity is limited to Reduction encrypted personal library sync.\n")
    sys.exit(1)
