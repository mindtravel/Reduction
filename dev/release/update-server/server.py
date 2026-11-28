#!/usr/bin/env python3
import argparse
from functools import partial
from pathlib import Path
from http.server import HTTPServer, SimpleHTTPRequestHandler
from socketserver import ThreadingMixIn


class UpdateHandler(SimpleHTTPRequestHandler):
    def end_headers(self):
        self.send_header("Cache-Control", "no-store")
        super().end_headers()


class ThreadingHTTPServer(ThreadingMixIn, HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def main():
    parser = argparse.ArgumentParser(description="Serve a local update directory behind an HTTPS reverse proxy.")
    parser.add_argument("--directory", type=Path, default=Path("dist"))
    parser.add_argument("--port", type=int, default=8080)
    args = parser.parse_args()
    if not args.directory.is_dir():
        parser.error("The update directory does not exist")
    handler = partial(UpdateHandler, directory=str(args.directory.resolve()))
    with ThreadingHTTPServer(("127.0.0.1", args.port), handler) as server:
        server.serve_forever()


if __name__ == "__main__":
    main()
