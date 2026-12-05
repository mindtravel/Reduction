import base64
import importlib.util
import json
import shutil
import threading
import unittest
from contextlib import contextmanager
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

def module(name, path):
    spec = importlib.util.spec_from_file_location(name, Path(__file__).with_name(path))
    result = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(result)
    return result

adapter = module("personal_relay_adapter", "serve.py")
command = module("personal_ssh_command", "phone-command.py")
TOKEN = b"0" * 32
PACKET = {"protocol": "personal-catalog-v1", "nonce": base64.b64encode(bytes(12)).decode(),
          "body": base64.b64encode(bytes(range(64))).decode()}
HEALTH = {"protocol": "personal-library-v3", "library": "temporary-test-library"}

class Desktop(BaseHTTPRequestHandler):
    def do_GET(self):
        self.respond(HEALTH)

    def do_POST(self):
        packet = json.loads(self.rfile.read(int(self.headers.get("Content-Length", "0"))))
        self.respond({"secret": "clear"} if self.server.bad else packet)

    def respond(self, value):
        self.server.paths.append(self.path)
        body = json.dumps(value).encode()
        self.send_response(200)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass

@contextmanager
def serving(server):
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield server
    finally:
        server.shutdown()
        server.server_close()
        thread.join()

class PublicSyncTest(unittest.TestCase):
    def setUp(self):
        self.desktop = self.enterContext(serving(ThreadingHTTPServer(("127.0.0.1", 0), Desktop)))
        self.desktop.paths = []
        self.desktop.bad = False
        self.proxy = ThreadingHTTPServer(("127.0.0.1", 0), adapter.SyncOnlyHandler)
        self.proxy.token = TOKEN
        self.proxy.windows_curl = shutil.which("curl.exe") or shutil.which("curl")
        self.assertIsNotNone(self.proxy.windows_curl)
        self.proxy.windows_port = self.desktop.server_port
        self.enterContext(serving(self.proxy))

    def request(self, path, payload=None, authorized=True, length=None):
        sock = HTTPConnection("127.0.0.1", self.proxy.server_port, timeout=5)
        headers = {"X-Reduction": "1", "Content-Type": "application/json"}
        if length is not None:
            headers["Content-Length"] = str(length)
        if authorized:
            headers["Authorization"] = "Bearer " + TOKEN.decode()
        try:
            sock.request("GET" if payload is None else "POST", path,
                         None if payload is None else json.dumps(payload), headers)
            res = sock.getresponse()
            return res.status, res.read()
        finally:
            sock.close()

    def test_only_ciphertext_and_health_cross_relay(self):
        status, body = self.request("/personal/health")
        self.assertEqual(200, status)
        self.assertEqual(HEALTH, json.loads(body))
        status, body = self.request("/personal/exchange", PACKET)
        self.assertEqual(200, status)
        self.assertEqual(PACKET, json.loads(body))
        self.assertEqual(400, self.request("/personal/exchange", {"snapshot": "private"})[0])
        self.assertEqual(400, self.request("/personal/exchange", dict(PACKET, snapshot="private"))[0])
        self.assertEqual(404, self.request("/personal/pair", {"phone": "fake"})[0])
        self.assertEqual(403, self.request("/personal/health", authorized=False)[0])
        self.assertEqual(426, self.request("/sync", {})[0])
        self.assertEqual(["/personal/health", "/personal/exchange"], self.desktop.paths)
        self.desktop.bad = True
        status, body = self.request("/personal/exchange", PACKET)
        self.assertEqual(502, status)
        self.assertNotIn(b"secret", body)

    def test_the_catalog_exchange_refuses_a_body_over_its_limit_before_reading_it(self):
        before = list(self.desktop.paths)
        # Only the declared length is sent: the relay must answer without waiting for the body.
        self.assertEqual(413, self.request("/personal/exchange", PACKET, length=adapter.CATALOG_LIMIT + 1)[0])
        self.assertEqual(before, self.desktop.paths)
        self.assertEqual(200, self.request("/personal/exchange", PACKET)[0])

    def test_control_route_accepts_only_its_own_ciphertext(self):
        packet = dict(PACKET, protocol="workspace-control-sealed-v1")
        status, body = self.request("/control/exchange",packet)
        self.assertEqual(200,status)
        self.assertEqual(packet,json.loads(body))
        self.assertEqual(400,self.request("/control/exchange",PACKET)[0])
        self.assertEqual(400,self.request("/personal/exchange",packet)[0])
        self.assertEqual(400,self.request("/control/exchange",{"operation":"call"})[0])
        self.assertEqual(403,self.request("/control/exchange",packet,authorized=False)[0])
        cmd=[*command.PREFIX,*command.JSON_BODY,command.HOST+"/control/exchange"]
        self.assertEqual(command.RELAY+"/control/exchange",command.command(cmd)[-1])
        self.assertIsNone(command.command([*cmd,"--output","elsewhere"]))

    def test_original_parts_are_bounded_and_distinct_from_catalogs(self):
        path = "/personal/parts"
        packet = dict(PACKET, protocol="personal-original-v1")
        self.assertEqual(200, self.request(path, packet)[0])
        self.assertEqual(400, self.request(path, PACKET)[0])
        self.assertEqual(400, self.request("/personal/exchange", packet)[0])
        self.assertEqual(413, self.request(path, packet, length=2 * 1024 * 1024 + 1)[0])
        self.assertEqual(command.RELAY + path, command.command([*command.PREFIX, *command.JSON_BODY, command.HOST + path])[-1])

    def test_join_forwards_only_a_small_sealed_invitation(self):
        path = "/personal/join"
        packet = dict(PACKET, protocol="personal-invitation-v1")
        status, body = self.request(path, packet)
        self.assertEqual(200, status)
        self.assertEqual(packet, json.loads(body))
        self.assertEqual(400, self.request(path, {"code":"do-not-forward"})[0])
        self.assertEqual(413, self.request(path, dict(packet,body="A"*5000))[0])
        self.assertEqual(400, self.request(path, PACKET)[0])
        self.assertEqual(403, self.request(path, packet, authorized=False)[0])
        self.assertEqual(command.RELAY+path,command.command([*command.PREFIX,*command.JSON_BODY,command.HOST+path])[-1])

    def test_fixed_command_rebuilds_only_whitelisted_arguments(self):
        get = [*command.PREFIX, command.HOST + "/personal/health"]
        post = [*command.PREFIX, *command.JSON_BODY, command.HOST + "/personal/exchange"]
        self.assertEqual(command.RELAY + "/personal/health", command.command(get)[-1])
        self.assertEqual(command.RELAY + "/personal/exchange", command.command(post)[-1])
        for path in ("/sync", "/personal/pair", "/bridge/readCard", "/personal/exchange?extra=1"):
            self.assertIsNone(command.command([*post[:-1], command.HOST + path]))
        self.assertIsNone(command.command([*post, "--output", "elsewhere"]))

if __name__ == "__main__":
    unittest.main()
