import {mkdtempSync, rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import path from 'node:path';
import {spawnSync} from 'node:child_process';

const executable = process.env.REDUCTION_CLAUDE_EXE || process.env.CLAUDE_MEASURE_EXE || 'claude';
const prompt = '回复 ok';
const minimalSystemPrompt = '只回复 ok。';
const budget = 30;
const samplesArgument = process.argv.findIndex(argument => argument === '--samples');
const requestedSamples = samplesArgument >= 0 ? Number(process.argv[samplesArgument + 1]) : 1;
const samples = Number.isInteger(requestedSamples) && requestedSamples > 0 ? Math.min(requestedSamples, 3) : 1;

const configurations = [
  {id: 'default', args: []},
  {id: 'system-prompt', args: ['--system-prompt', minimalSystemPrompt]},
  {id: 'tools-empty', args: ['--tools', '']},
  {id: 'system-prompt-tools-empty', args: ['--system-prompt', minimalSystemPrompt, '--tools', '']},
  {id: 'exclude-dynamic-system-prompt-sections', args: ['--exclude-dynamic-system-prompt-sections']},
  {id: 'setting-sources-empty', args: ['--setting-sources', '']},
  {id: 'safe-mode', args: ['--safe-mode', '--setting-sources', '']},
  {id: 'target', args: ['--safe-mode', '--setting-sources', '', '--system-prompt', minimalSystemPrompt,
    '--tools', '', '--strict-mcp-config', '--no-chrome', '--disable-slash-commands']},
  {id: 'restricted', args: ['--restricted']}
];

function run(args, timeout) {
  return spawnSync(executable, args, {
    encoding: 'utf8',
    timeout,
    maxBuffer: 16 * 1024 * 1024,
    windowsHide: true
  });
}

function safeAuth(value) {
  return {
    loggedIn: value?.loggedIn === true,
    authMethod: typeof value?.authMethod === 'string' ? value.authMethod : '',
    apiKeySource: typeof value?.apiKeySource === 'string' ? value.apiKeySource : '',
    loginExpiresAt: value?.loginExpiresAt ?? null
  };
}

function unmeasured(reason, version, auth) {
  console.log(JSON.stringify({
    measured: false,
    reason,
    version,
    auth,
    requests: 0,
    budget,
    usage: '未量'
  }, null, 2));
}

const versionRun = run(['--version'], 10_000);
const version = versionRun.status === 0 ? versionRun.stdout.trim() : '';

const authRun = run(['auth', 'status', '--json'], 15_000);
let auth;
try {
  auth = safeAuth(JSON.parse(authRun.stdout));
} catch {
  unmeasured('无法读取 Claude Code 只读登录状态；未发送模型请求', version, null);
  process.exit(0);
}

if (authRun.status !== 0 || !auth.loggedIn) {
  unmeasured('没有已登录的 Claude 订阅；未发送模型请求', version, auth);
  process.exit(0);
}
if (auth.authMethod === 'api_key' || auth.apiKeySource) {
  unmeasured('当前是 API 密钥方式，不是 Claude 订阅登录；未发送模型请求', version, auth);
  process.exit(0);
}
if (!auth.authMethod) {
  unmeasured('无法确认订阅登录方式；未发送模型请求', version, auth);
  process.exit(0);
}

function numericUsage(value) {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return null;
  const result = {};
  for (const [key, entry] of Object.entries(value)) {
    if (typeof entry === 'number' && (key.includes('token') || key === 'cost_usd')) result[key] = entry;
  }
  return Object.keys(result).length ? result : null;
}

function findUsage(value, depth = 0) {
  if (!value || typeof value !== 'object' || depth > 4) return null;
  if (Array.isArray(value)) {
    for (const item of value) {
      const found = findUsage(item, depth + 1);
      if (found) return found;
    }
    return null;
  }
  if ('usage' in value) {
    const direct = numericUsage(value.usage);
    if (direct) return direct;
  }
  const nested = numericUsage(value);
  if (nested) return nested;
  for (const item of Object.values(value)) {
    const found = findUsage(item, depth + 1);
    if (found) return found;
  }
  return null;
}

const temporary = mkdtempSync(path.join(tmpdir(), 'reduction-claude-idle-'));
let requests = 0;
const results = [];
try {
  for (const configuration of configurations) {
    const runs = [];
    for (let sample = 0; sample < samples; sample += 1) {
      if (requests >= budget) break;
      requests += 1;
      const args = [
        '--print',
        '--output-format', 'json',
        '--no-session-persistence',
        '--permission-mode', 'manual',
        '--permission-prompts', 'none',
        ...configuration.args,
        '--',
        prompt
      ];
      const result = spawnSync(executable, args, {
        cwd: temporary,
        encoding: 'utf8',
        timeout: 120_000,
        maxBuffer: 16 * 1024 * 1024,
        windowsHide: true
      });
      if (result.error) {
        runs.push({exitCode: result.status, error: result.error.message, usage: null});
        continue;
      }
      let usage = null;
      let type = '';
      try {
        const parsed = JSON.parse(result.stdout);
        type = typeof parsed?.type === 'string' ? parsed.type : typeof parsed?.subtype === 'string' ? parsed.subtype : '';
        usage = findUsage(parsed);
      } catch {
        type = 'unparsed';
      }
      runs.push({
        exitCode: result.status,
        type,
        usage,
        stderr: result.status === 0 ? '' : result.stderr.trim().slice(0, 300)
      });
    }
    results.push({id: configuration.id, flags: configuration.args, runs});
  }
} finally {
  rmSync(temporary, {recursive: true, force: true});
}

console.log(JSON.stringify({
  measured: true,
  version,
  auth,
  requests,
  budget,
  samples,
  note: 'stream-json 常驻多轮和会话续接需要先确认本机消息格式，另行测量。',
  configurations: results
}, null, 2));
