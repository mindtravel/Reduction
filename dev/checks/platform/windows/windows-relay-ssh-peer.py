"""Loopback handshake stall for observing the real SSH client's lifecycle, without authentication."""
import socketserver
import sys
from pathlib import Path

port, root = int(sys.argv[1]), Path(sys.argv[2])
assert (root / "isolated-fixture").read_text() == "test"

class Hold(socketserver.BaseRequestHandler):
    def handle(self):
        self.request.settimeout(20)
        try:
            while self.request.recv(4096):
                pass
        except OSError:
            pass

class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True

with Server(("127.0.0.1", port), Hold) as server:
    server.serve_forever()
