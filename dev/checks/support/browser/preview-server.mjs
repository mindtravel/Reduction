import http from 'node:http';
import path from 'node:path';
import {currentAssets} from './read-asset.mjs';

export const contentTypes = {
  '.html':'text/html; charset=utf-8', '.js':'text/javascript', '.mjs':'text/javascript',
  '.css':'text/css', '.json':'application/json', '.svg':'image/svg+xml', '.png':'image/png',
  '.webp':'image/webp', '.jpg':'image/jpeg', '.woff2':'font/woff2', '.woff':'font/woff',
  '.ttf':'font/ttf', '.wasm':'application/wasm'
};

export function previewTaskActivity(startedAt) {
  const states = ['待执行', '执行中', '受阻', '待返工', '待验收'];
  const runs = startedAt === undefined ? [] : [{
    number:7, kind:'验收', title:'核对输入框', write:false, bound:false, finished:false, status:'进行中',
    startedAt, endedAt:0, updatedAt:startedAt, folder:'', label:'', attemptCount:1,
    result:'', evidence:'', dispatchError:'', recoveryBlock:'', reviewer:0, reviewVerdict:'', reviewEvidence:[],
  }];
  const backlog = {
    counts:Object.fromEntries([...states,'已验收','已取消'].map(name => [name,0])),
    open:Object.fromEntries(states.map(name => [name,[]])), attempts:0, unclassifiedLegacyParents:[],
  };
  const kinds = runs.length ? [{kind:'验收', count:runs.length}] : [];
  return JSON.stringify({total:runs.length, kinds, runs, workflows:[], backlog});
}

export function resolveExecutablePath() {
  return process.env.CHROME_PATH || process.env.REDUCTION_TEST_BROWSER ||
    (process.platform === 'win32' ? path.join(process.env['ProgramFiles(x86)'] || 'C:/Program Files (x86)',
      'Microsoft/Edge/Application/msedge.exe') : '/usr/bin/google-chrome');
}

export async function startPreviewServer() {
  // Serve the current sources, assembled by the same scripts the build uses.
  const assets = await currentAssets();
  const server = http.createServer((req, res) => {
    try {
      const route = new URL(req.url, 'http://localhost').pathname;
      if (req.method === 'POST' && route === '/exit/work') {
        req.resume();
        return res.writeHead(200, {'Content-Type':'application/json'}).end('{"ok":true}');
      }
      if (req.method !== 'GET') return res.writeHead(405).end();
      const name = decodeURIComponent(route);
      if (name === '/favicon.ico') return res.writeHead(204).end();
      const url = name === '/' ? 'index.html' : name.replace(/^\/+/, '');
      const bytes = assets.get(url);
      if (!bytes) return res.writeHead(404).end();
      res.writeHead(200, {'Content-Type':contentTypes[path.extname(url)] || 'application/octet-stream'}).end(bytes);
    } catch (error) {
      res.writeHead(error.code === 'ENOENT' ? 404 : 400).end();
    }
  });
  await new Promise((resolve, reject) => server.once('error', reject).listen(0, '127.0.0.1', resolve));
  return {
    origin: 'http://127.0.0.1:' + server.address().port,
    close: () => new Promise(resolve => server.close(resolve)),
  };
}
