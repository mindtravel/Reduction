"""Exercise the Android command shape through real curl and an isolated relay."""
from contextlib import closing
import json
import shlex
import subprocess
import tempfile
from pathlib import Path
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from test_personal_relay import serving, adapter, command, TOKEN

APK = 'Reduction-v1.0.192.apk'
PATCH = 'patch-249-250.bin'
FILES = {APK: bytes(range(256))*4096, PATCH: bytes(range(253))*50}
MANIFEST = dict(versionName='1.0.192', versionCode=250, apk=APK, sha256='1'*64,
                patch=dict(apk=PATCH, fromVersionCode=249, sha256='2'*64))

class Updates(BaseHTTPRequestHandler):
    def do_GET(self):
        assert self.headers.get('X-Reduction') == '1' and not self.headers.get('Authorization')
        if self.path == '/update/manifest':
            data = json.dumps(self.server.manifest).encode()
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
        else:
            data = FILES.get(self.path.split('=')[-1])
            if not data:
                self.send_error(404)
                return
            if 'Range' in self.headers:
                offset = int(self.headers['Range'][6:-1])
                if offset >= len(data):
                    self.send_error(416)
                    return
                self.send_response(206)
                self.send_header('Content-Range', f'bytes {offset}-{len(data)-1}/{len(data)}')
                data = data[offset:]
            else:
                self.send_response(200)
            self.send_header('Content-Type','application/octet-stream')
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *args):
        pass

def check():
    results = {}
    with tempfile.TemporaryDirectory() as temp, serving(ThreadingHTTPServer(('127.0.0.1',0),Updates)) as desktop, \
            serving(ThreadingHTTPServer(('127.0.0.1',0), adapter.SyncOnlyHandler)) as listener:
        desktop.manifest = MANIFEST
        listener.token, listener.windows_port = TOKEN, desktop.server_port
        command.CONFIG = str(Path(temp)/'curl.conf')
        Path(command.CONFIG).write_text('header = "Authorization: Bearer '+TOKEN.decode()+'"\n')
        command.RELAY = f'http://127.0.0.1:{listener.server_port}'
        def fixed(tail, timeout=600):
            raw = f'curl -s -m {timeout} --noproxy "*" -H "X-Reduction: 1" -S '+tail
            return command.command(shlex.split(raw))
        def request(path, auth=True, offset=None):
            with closing(HTTPConnection('127.0.0.1',listener.server_port,timeout=5)) as conn:
                headers = {'X-Reduction':'1'}
                if auth:
                    headers['Authorization']='Bearer '+TOKEN.decode()
                if offset:
                    headers['Range']='bytes='+offset
                conn.request('GET',path,headers=headers)
                response=conn.getresponse()
                return response.status, response.read(), response.getheader('Content-Range')
        manifest = '/update/manifest'
        download = '/update/file?name='
        query = fixed('-w "\\n%{http_code}" '+command.HOST+manifest,60)
        assert query, 'relay-supervisor.md RUP01: expected manifest forwarding, got refusal'
        body, code = subprocess.check_output(query).rsplit(b'\n',1)
        assert code==b'200' and json.loads(body)==MANIFEST
        results['RUP01']='Done'
        assert subprocess.check_output(fixed('-f '+command.HOST+download+APK))==FILES[APK]
        results['RUP02']='Done'
        assert subprocess.check_output(fixed('-f -r 1000- '+command.HOST+download+PATCH))==FILES[PATCH][1000:]
        size=len(FILES[PATCH])
        assert request(download+PATCH,offset='1000-')==(206,FILES[PATCH][1000:],f'bytes 1000-{size-1}/{size}')
        results['RUP03']='Done'
        for tail in ['-f '+command.HOST+download+APK+' --output unexpected', '-f '+command.HOST+'/personal/pair',
                     '-f '+command.HOST+download+'../other.apk','-f -r 1-2 '+command.HOST+download+APK]:
            assert fixed(tail) is None
        results['RUP04']='Denied'
        assert request(manifest,False)[0]==403 and request(download+APK,False)[0]==403
        results['RUP05']='Denied'
        assert request(download+'Reduction-v1.0.111.apk')[0]==404
        assert request(download+PATCH,offset='999999-')[0]==416
        assert request(download+PATCH,offset='1-2')[0] in (400,416)
        assert request(download+'desktop.zip')[0]==404
        results['RUP06']='Denied'
        desktop.manifest={'secret':'unrelated desktop data'}
        status, data, _ = request(manifest)
        assert status==502 and b'unrelated desktop data' not in data
        results['RUP07']='Failed'
    return results

if __name__=='__main__':
    print(json.dumps(check()))
