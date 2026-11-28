"""Loopback backend for the native Windows relay activation contract."""
import json
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

port, root = int(sys.argv[1]), Path(sys.argv[2])
assert (root / "isolated-fixture").is_file()

class Backend(BaseHTTPRequestHandler):
    def reply(self, obj):
        body = json.dumps(obj).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path != "/personal/health" or self.headers.get("X-Reduction") != "1":
            self.send_error(404)
            return
        self.reply({"protocol": (root / "version").read_text().strip(), "library": "fixture-library"})

    def do_POST(self):
        if self.path not in {"/personal/exchange", "/personal/parts"} or self.headers.get("X-Reduction") != "1":
            self.send_error(404)
            return
        packet = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        (root / "last-route").write_text(self.path)
        if (root / "hold-request").exists():
            (root / "request-started").touch()
            for _ in range(450):
                if (root / "finish-request").exists():
                    break
                time.sleep(0.1)
        self.reply(packet)

    def log_message(self, *args):
        pass

ThreadingHTTPServer(("127.0.0.1", port), Backend).serve_forever()
