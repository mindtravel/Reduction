import http from 'node:http';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import {promisify} from 'node:util';
import {readAsset} from './read-asset.mjs';
import {collectWebAssets} from '../../../build/assemble-web-assets.mjs';

export const assets = fileURLToPath(new URL('../../../../build/generated/webAssets', import.meta.url));
const loadAsset = promisify(readAsset);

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

export async function startPreviewServer({sourceAssets = false} = {}) {
  // Review current sources without replacing another build's generated assets.
  // CI keeps exercising the packaged assets unless explicitly opted in.
  const source = sourceAssets ? await collectWebAssets() : null;
  const server = http.createServer(async (req, res) => {
    try {
      const name = decodeURIComponent(new URL(req.url, 'http://localhost').pathname);
      if (req.method !== 'GET') return res.writeHead(405).end();
      if (name === '/favicon.ico') return res.writeHead(204).end();
      const file = path.resolve(assets, '.' + (name === '/' ? '/index.html' : name));
      if (!file.startsWith(assets + path.sep)) return res.writeHead(403).end();
      const url = path.relative(assets, file).split(path.sep).join('/');
      const bytes = source?.assets.get(url) ?? await loadAsset(assets, file);
      res.writeHead(200, {'Content-Type':contentTypes[path.extname(file)] || 'application/octet-stream'}).end(bytes);
    } catch (error) {
      res.writeHead(error.code === 'ENOENT' ? 404 : 400).end();
    }
  });
  await new Promise((resolve, reject) => server.once('error', reject).listen(0, '127.0.0.1', resolve));
  return {
    origin: 'http://127.0.0.1:' + server.address().port,
    assetMode: source ? 'current-source' : 'generated',
    close: () => new Promise(resolve => server.close(resolve)),
  };
}
