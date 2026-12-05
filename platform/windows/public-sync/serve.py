#!/usr/bin/env python3
"""Loopback relay for public health information and end-to-end encrypted library packets."""
import argparse
import base64
import hmac
import json
import subprocess
import tempfile
from pathlib import Path
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

CATALOG_LIMIT = 64 * 1024 * 1024

def sealed(packet, protocol="personal-catalog-v1"):
    if not isinstance(packet, dict) or set(packet) != {"protocol", "nonce", "body"}:
        return False
    if packet["protocol"] != protocol:
        return False
    try:
        return (len(base64.b64decode(packet["nonce"], validate=True)) == 12
                and len(base64.b64decode(packet["body"], altchars=b"-_" if protocol == "personal-original-v1" else None,
                                         validate=True)) >= 16)
    except (ValueError, TypeError):
        return False

def no_duplicates(pairs):
    obj = dict(pairs)
    if len(obj) != len(pairs):
        raise ValueError("duplicate JSON field")
    return obj

class SyncOnlyHandler(BaseHTTPRequestHandler):
    def authorized(self):
        return (self.headers.get_all("X-Reduction") == ["1"]
                and len(self.headers.get_all("Authorization", [])) == 1
                and hmac.compare_digest(self.headers["Authorization"].encode(), b"Bearer " + self.server.token))

    def do_GET(self):
        self.forward("/personal/health", False)

    def do_POST(self):
        path = self.path if self.path in {"/control/exchange", "/personal/join", "/personal/parts"} else "/personal/exchange"
        self.forward(path, True)

    def forward(self, path, with_body):
        if not self.authorized():
            self.send_error(HTTPStatus.FORBIDDEN)
            return
        if self.path == "/sync":
            self.send_error(HTTPStatus.UPGRADE_REQUIRED, "Upgrade Reduction on both devices")
            return
        if self.path != path:
            self.send_error(HTTPStatus.NOT_FOUND)
            return
        protocol = {"/control/exchange": "workspace-control-sealed-v1", "/personal/join": "personal-invitation-v1",
                    "/personal/parts": "personal-original-v1"}.get(path, "personal-catalog-v1")
        # Every route has a limit. The catalog exchange uses the one the account proxy enforces,
        # so a paired phone reaching this relay directly cannot fill the disk either.
        limit = {"/control/exchange": 17 * 1024 * 1024, "/personal/join": 4096,
                 "/personal/parts": 2 * 1024 * 1024}.get(path, CATALOG_LIMIT)
        self.connection.settimeout(65)
        options = [self.server.windows_curl, "--disable", "--silent", "--fail", "--noproxy", "*",
                   "--connect-timeout", "4", "--max-time", "60", "--header", "X-Reduction: 1"]
        with tempfile.TemporaryFile() as request, tempfile.TemporaryFile() as response:
            if with_body:
                if self.headers.get_content_type() != "application/json":
                    self.send_error(HTTPStatus.UNSUPPORTED_MEDIA_TYPE)
                    return
                lengths = self.headers.get_all("Content-Length", [])
                if self.headers.get("Transfer-Encoding") or len(lengths) != 1 or not lengths[0].isascii() or not lengths[0].isdecimal():
                    self.send_error(HTTPStatus.LENGTH_REQUIRED)
                    return
                remaining = int(lengths[0])
                if remaining > limit:
                    self.send_error(HTTPStatus.REQUEST_ENTITY_TOO_LARGE)
                    return
                while remaining:
                    chunk = self.rfile.read(min(remaining, 65536))
                    if not chunk:
                        self.send_error(HTTPStatus.BAD_REQUEST)
                        return
                    request.write(chunk)
                    remaining -= len(chunk)
                request.seek(0)
                try:
                    packet = json.load(request, object_pairs_hook=no_duplicates)
                    if not sealed(packet, protocol):
                        raise ValueError("encrypted packet required")
                except (UnicodeError, ValueError, TypeError, RecursionError):
                    self.send_error(HTTPStatus.BAD_REQUEST, "Expected encrypted personal packet")
                    return
                del packet
                request.seek(0)
                options += ["--header", "Content-Type: application/json", "--data-binary", "@-"]
            try:
                result = subprocess.run([*options, f"http://127.0.0.1:{self.server.windows_port}{path}"],
                                        stdin=request, stdout=response, stderr=subprocess.DEVNULL,
                                        check=False, timeout=65)
                if result.returncode:
                    raise OSError("desktop refused request")
                if response.seek(0, 2) > limit:
                    raise ValueError("oversized desktop reply")
                response.seek(0)
                packet = json.load(response, object_pairs_hook=no_duplicates)
                valid = sealed(packet, protocol) if with_body else (
                    isinstance(packet, dict) and set(packet) == {"protocol", "library"}
                    and packet["protocol"] == "personal-library-v3" and isinstance(packet["library"], str))
                if not valid:
                    raise ValueError("invalid desktop reply")
                del packet
            except (OSError, UnicodeError, ValueError, TypeError, RecursionError, subprocess.TimeoutExpired):
                self.send_error(HTTPStatus.BAD_GATEWAY, "Invalid or unavailable desktop")
                return
            length = response.seek(0, 2)
            response.seek(0)
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(length))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            while chunk := response.read(65536):
                self.wfile.write(chunk)

    def log_request(self, code="-", size="-"):
        self.log_message("personal relay %s (%s)", self.command, code)

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--curl", required=True)
    parser.add_argument("--windows-port", type=int, default=8780)
    parser.add_argument("--listen-port", type=int, default=8780)
    parser.add_argument("--token-file", required=True)
    args = parser.parse_args()
    token = Path(args.token_file).read_bytes().strip()
    if len(token) < 32:
        parser.error("Invalid relay token")
    with ThreadingHTTPServer(("127.0.0.1", args.listen_port), SyncOnlyHandler) as server:
        server.token = token
        server.windows_curl = args.curl
        server.windows_port = args.windows_port
        server.serve_forever()
