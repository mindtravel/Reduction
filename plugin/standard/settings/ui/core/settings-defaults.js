import { MODEL_PLUGIN_CATALOG } from './settings-template.js';

import { callBridge } from './bridge.js';

const profiles = providers => Object.fromEntries(providers.flatMap(
  ({id:provider, credential, defaultBaseUrl, defaultModel, profiles, officialBaseUrls, inputs}) => profiles.map(profile => [
    profile.id, Object.freeze({...profile, provider, credential, defaultBaseUrl, defaultModel, officialBaseUrls, inputs})
  ])
));
export const MODEL_PROFILES = profiles(MODEL_PLUGIN_CATALOG.providers);
export const CUSTOM_PROFILE = 'custom';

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
