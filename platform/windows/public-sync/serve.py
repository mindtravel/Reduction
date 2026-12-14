#!/usr/bin/env python3
"""Loopback relay for public health information and end-to-end encrypted library packets."""
import argparse
import base64
import hmac
import json
import re
import shutil
import subprocess
import tempfile
from contextlib import closing
from http.client import HTTPConnection, HTTPException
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

def phone_manifest(raw):
    """Only publish the Android fields, even if desktop metadata is present."""
    record = json.loads(raw, object_pairs_hook=no_duplicates)
    def artifact(item, key, pattern):
        if not isinstance(item, dict) or not re.fullmatch(pattern, item["apk"]) or not re.fullmatch(
                r"[0-9a-fA-F]{64}", item["sha256"]) or type(item[key]) is not int or item[key] <= 0:
            raise ValueError("invalid update")
        return {name: item[name] for name in (key, "apk", "sha256")}
    result = artifact(record, "versionCode", r"Reduction-v[0-9]+\.[0-9]+\.[0-9]+\.apk")
    if record["apk"] != f"Reduction-v{record['versionName']}.apk":
        raise ValueError("version mismatch")
    result["versionName"] = record["versionName"]
    if record.get("patch") is not None:
        result["patch"] = artifact(record["patch"], "fromVersionCode", r"patch-[0-9]+-[0-9]+\.bin")
    return result

class SyncOnlyHandler(BaseHTTPRequestHandler):
    def authorized(self):
        return (self.headers.get_all("X-Reduction") == ["1"]
                and len(self.headers.get_all("Authorization", [])) == 1
                and hmac.compare_digest(self.headers["Authorization"].encode(), b"Bearer " + self.server.token))

    def do_GET(self):
        if self.path.startswith("/update/"):
            return self.update()
        self.forward("/personal/health", False)

    def update(self):
        if not self.authorized():
            return self.send_error(403)
        manifest = self.path == "/update/manifest"
        prefix = "/update/file?name="
        if not manifest and not self.path.startswith(prefix):
            return self.send_error(404)
        ranges = self.headers.get_all("Range", [])
        headers = {"X-Reduction": "1"}
        if ranges:
            if manifest or len(ranges) != 1 or not re.fullmatch(r"bytes=[0-9]{1,18}-", ranges[0]):
                return self.send_error(416)
            headers["Range"] = ranges[0]
        self.connection.settimeout(65)
        # Never send the tunnel token to the app. The desktop also checks the current
        # manifest on each file request, including a resume after an upgrade.
        with closing(HTTPConnection("127.0.0.1", self.server.windows_port, timeout=60)) as app:
            try:
                app.request("GET", "/update/manifest", headers={"X-Reduction": "1"})
                with app.getresponse() as response:
                    if response.status == 404:
                        return self.send_error(404)
                    if response.status != 200:
                        return self.send_error(502)
                    raw = response.read(65537)
                    if len(raw) > 65536:
                        return self.send_error(502)
                    current = phone_manifest(raw)
                if manifest:
                    return self.reply_manifest(current)
                if self.path[len(prefix):] not in (current["apk"], current.get("patch", {}).get("apk")):
                    return self.send_error(404)
                app.request("GET", self.path, headers=headers)
                data = app.getresponse()
                if data.status in (404, 416):
                    return self.send_error(data.status)
                length = data.length
                if data.status != (206 if ranges else 200) or length is None or not 0 < length <= 512 * 1024**2:
                    return self.send_error(502)
                if ranges:
                    start = int(ranges[0][6:-1])
                    expected = f"bytes {start}-{start+length-1}/{start+length}"
                    if data.getheader("Content-Range") != expected:
                        return self.send_error(502)
            except (OSError, HTTPException, ValueError, KeyError, TypeError, RecursionError):
                return self.send_error(502)
            with data:
                self.send_response(data.status)
                if ranges:
                    self.send_header("Content-Range", expected)
                self.send_header("Content-Length", str(length))
                self.send_header("Content-Type", "application/octet-stream")
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                shutil.copyfileobj(data, self.wfile, length=65536)

    def reply_manifest(self, current):
        body = json.dumps(current).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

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
