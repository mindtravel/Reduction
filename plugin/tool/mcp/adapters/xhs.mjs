import {existsSync, readFileSync} from 'node:fs';
import {dirname} from 'node:path';
import {createServer} from 'node:net';
import {randomBytes, createHash} from 'node:crypto';
import {StreamableHTTPClientTransport} from '@modelcontextprotocol/sdk/client/streamableHttp.js';
import {pictureFromBytes, PICTURE_LIMIT} from '../media.mjs';
async function freePort() {
  const listener = createServer(); await new Promise((resolve, reject) => listener.once('error', reject).listen(0, '127.0.0.1', resolve));
  const {port} = listener.address(); await new Promise(resolve => listener.close(resolve)); return port;
}
function transport(port, headers) {
  return new StreamableHTTPClientTransport(new URL('http://127.0.0.1:' + port + '/mcp'), {requestInit: {redirect: 'error', headers},
    fetch: (url, init) => fetch(url, {...init, redirect: 'error', signal: AbortSignal.any([AbortSignal.timeout(20000), ...(init.signal ? [init.signal] : [])])})});
}
function asset(server, name) {
  const file = server.assets?.[name];
  if (!file?.path || !file.sha256) throw Error('missing asset');
  if (createHash('sha256').update(readFileSync(file.path)).digest('hex') !== file.sha256) throw Error('invalid asset');
  return file;
}
async function start(server, context) {
  const binary = asset(server, 'server'), port = await freePort(), token = randomBytes(32).toString('hex');
  const process = context.service({file: binary.path, args: ['-port', '127.0.0.1:' + port], cwd: dirname(binary.path),
    wait: 'output', env: {AUTH_TOKEN: token, COOKIES_PATH: server.account.files.cookies}});
  try {
    await process.ready; const headers = {Authorization: 'Bearer ' + token};
    const status = async () => {
      const res = await fetch('http://127.0.0.1:' + port + '/api/v1/login/status', {headers, redirect: 'error', signal: AbortSignal.timeout(25000)});
      if (!res.ok) return 'offline';
      const {data, success} = await res.json();
      return !success || typeof data?.is_logged_in !== 'boolean' ? 'offline' : data.is_logged_in ? 'ready' : 'required';
    };
    return {transport: transport(port, headers), status, dispose: process.dispose};
  } catch (error) { await process.dispose(); throw error; }
}
function imageUrl(entry) {
  const url = new URL(entry.urlDefault || entry.urlPre);
  if (!['https:', 'http:'].includes(url.protocol) || url.username || url.password || url.port || !/^sns-webpic(?:-[a-z0-9]+)?\.xhscdn\.com$/.test(url.hostname)) return null;
  url.protocol = 'https:'; return url;
}
async function download(url, request) {
  const res = await request(url, {redirect: 'error', signal: AbortSignal.timeout(6500)});
  if (!res.ok || Number(res.headers.get('content-length')) > PICTURE_LIMIT) { await res.body?.cancel(); return null; }
  const parts = []; let size = 0;
  for await (const part of res.body) { size += part.length; if (size > PICTURE_LIMIT) return null; parts.push(part); }
  return Buffer.concat(parts);
}
export async function gallery({method, arguments: args, content, request = fetch}) {
  const first = args.picture_start ?? 1;
  if (!Number.isSafeInteger(first) || first < 1) throw Error('Invalid picture index');
  if (method !== 'get_feed_detail') return [];
  const entries = content.filter(item => item.type === 'image').map(entry => ({content: entry}));
  for (const part of content.filter(item => item.type === 'text')) {
    let list; try { list = JSON.parse(part.text)?.data?.note?.imageList; } catch { continue; }
    if (Array.isArray(list)) entries.push(...list.map(item => ({urlDefault: item?.urlDefault, urlPre: item?.urlPre})));
  }
  const pictures = await Promise.all(entries.slice(first - 1, first + 3).map(async (entry, offset) => {
    const index = first - 1 + offset;
    if (entry.content) {
      if (typeof entry.content.data !== 'string' || entry.content.data.length > PICTURE_LIMIT * 4 / 3) return null;
      return pictureFromBytes(Buffer.from(entry.content.data, 'base64'), index);
    }
    const url = imageUrl(entry); if (!url) return null;
    const bytes = await download(url, request).catch(() => null);
    return bytes ? pictureFromBytes(bytes, index) : null;
  }));
  const total = entries.length, kept = pictures.filter(Boolean);
  let suffix = total ? '\n工具配图共 ' + total + ' 张，已附 ' + kept.length + ' 张。未附的图片内容无法核实。' : '';
  if (total && first + 4 <= total) suffix += ' 继续看图可传 picture_start=' + (first + 4) + '。';
  return {pictures: kept, textSuffix: suffix};
}
export default {
  async open({server, context}) { return start(server, context); },
  async account({server, operation, context}) {
    if (operation !== 'check') return 'failed';
    const cookies = server.account.files.cookies; if (!existsSync(cookies)) return 'required';
    let session;
    try { session = await start(server, context); return await session.status(); }
    catch { return 'offline'; } finally { await session?.dispose(); }
  },
  async result(input) { return gallery(input); }
};
