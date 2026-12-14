import {existsSync} from 'node:fs';
import {join} from 'node:path';
import {spawn} from 'node:child_process';
import {getDefaultEnvironment} from '@modelcontextprotocol/sdk/client/stdio.js';

function environment(server, context) {
  const values = {};
  for (const [name, source] of Object.entries(server.launch?.environment || {})) {
    values[name] = source.startsWith('account.') ? server.account.files[source.slice(8)] : source;
  }
  return {...getDefaultEnvironment(), ...values};
}

function entry(server, context) {
  return join(context.home, 'node_modules', server.launch.module, server.launch.entry || 'dist/index.js');
}

function run(server, context, flags) {
  const args = [...(server.launch?.arguments || []), ...flags];
  const child = spawn(process.execPath, [entry(server, context), ...args], {
    cwd: server.account.dir, windowsHide: true, stdio: ['ignore', 'pipe', 'ignore'],
    env: environment(server, context)
  });
  let output = '';
  child.stdout.on('data', chunk => { if (output.length < 65536) output += chunk; });
  return new Promise((resolve, reject) => {
    child.once('error', reject);
    child.once('close', code => resolve({code, output}));
  });
}

export default {
  async account({server, operation, context}) {
    if (operation === 'check' && !existsSync(server.account.files.tokenCache)) return 'required';
    const flags = operation === 'login' ? ['--login', '--auth-browser']
      : operation === 'check' ? ['--verify-login'] : ['--logout'];
    let done;
    try { done = await run(server, context, flags); } catch { return 'offline'; }
    if (done.code !== 0) return operation === 'login' ? 'cancelled' : 'offline';
    if (operation !== 'check') return operation === 'login' ? 'completed' : 'required';
    try {
      const status = JSON.parse(done.output);
      return status.success === true ? 'ready' : 'required';
    } catch {
      return 'offline';
    }
  }
};
