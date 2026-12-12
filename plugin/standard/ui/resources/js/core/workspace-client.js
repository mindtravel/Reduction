import { callBridge } from './bridge.js';

async function post(path, args) {
  const response = await fetch(path, {
    method: 'POST', headers: { 'X-Reduction': '1', 'Content-Type': 'application/json' },
    body: JSON.stringify(args),
  });
  const result = await response.json();
  if (!response.ok) throw Error(result.error || '请求失败');
  return result;
}

export function createWorkspaceClient(desktop) {
  const pending = new Map();
  if (!desktop) window.addEventListener('reduction-task-read', event => {
    const { id, payload } = event.detail;
    const request = pending.get(id);
    if (!request) return;
    pending.delete(id);
    clearTimeout(request.timer);
    try {
      const result = JSON.parse(payload);
      if (result.error) throw Error(result.error);
      request.resolve(result.value);
    } catch (error) {
      request.reject(error);
    }
  });

  function request(action, args = {}) {
    if (desktop) return Promise.resolve(window.reductionDesktopPaint).then(() => post('/chief/' + action, args));
    return new Promise((resolve, reject) => {
      const id = crypto.randomUUID();
      const timer = setTimeout(() => {
        pending.delete(id);
        reject(Error('电脑任务查询超时'));
      }, 65000);
      pending.set(id, { resolve, reject, timer });
      try {
        callBridge('taskRead', id, action, JSON.stringify(args));
      } catch (error) {
        clearTimeout(timer);
        pending.delete(id);
        reject(error);
      }
    });
  }

  async function api(action, args = {}) {
    const result = await request(action, args);
    if (action === 'directory' && result?.protocol === 'superagent-workspace-v1') {
      return result.workspaces.map(row => ({...row, id:row.project, bound:Boolean(row.scope), protocol:result.protocol}));
    }
    return result;
  }

  function workspaceArgs(binding, args = {}) {
    return desktop && binding.protocol !== 'superagent-workspace-v1' ? { ...args, project: binding.id } :
      { ...args, project: binding.id, scope: binding.scope };
  }

  async function record(binding, key) {
    if (!desktop) return api('record', workspaceArgs(binding, key));
    const result = await post('/bridge/agentActivityDetail', [JSON.stringify(key)]);
    return JSON.parse(result.result || '{}');
  }

  return { api, workspaceArgs, record };
}
