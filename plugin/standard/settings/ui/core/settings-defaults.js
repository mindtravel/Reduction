import { MODEL_PLUGIN_CATALOG } from './settings-template.js';

import { callBridge } from './bridge.js';

const profiles = providers => Object.fromEntries(providers.flatMap(
  ({id:provider, credential, profiles}) => profiles.map(profile => [
    profile.id, Object.freeze({...profile, provider, credential})
  ])
));
export const MODEL_PROFILES = profiles(MODEL_PLUGIN_CATALOG.providers);
export function refreshModelProfiles(entries) {
  if (!entries) {
    try {
      const raw = callBridge('installedModelProviders');
      if (!raw) return;
      entries = JSON.parse(raw);
    } catch { return; }
  }
  if (!Array.isArray(entries)) return;
  for (const id of Object.keys(MODEL_PROFILES)) if (id.startsWith('ext-')) delete MODEL_PROFILES[id];
  for (const item of entries) {
    if (!/^ext-[a-z][a-z0-9-]{0,40}$/.test(item.id) || item.profiles?.[0]?.id !== item.id) continue;
    Object.assign(MODEL_PROFILES, profiles([item]));
  }
}
refreshModelProfiles();

export function modelResolution(role, draft) {
  const raw = callBridge('resolveModelProfile', role, JSON.stringify(draft));
  if (raw === undefined) return {known:false, localReady:false, route:'none', reason:'host_unavailable', model:''};
  const value = JSON.parse(raw);
  if (value.version !== 1 || value.plugin !== draft.plugin || typeof value.localReady !== 'boolean' || typeof value.known !== 'boolean'
      || typeof value.model !== 'string' || !['local','none','check','desktop'].includes(value.route) || value.localReady !== (value.route === 'local'))
    throw new TypeError('模型配置解析回执无效');
  return value;
}

export function pairedApiRoute(role, draft) {
  const route = modelResolution(role, draft).route;
  return route === 'desktop' || route === 'check' ? route : '';
}

export function assistantConfigured(settings) {
  return modelResolution('assistant', settings.roleModels.assistant).route !== 'none';
}

export { DEFAULT_SETTINGS } from './settings-template.js';
