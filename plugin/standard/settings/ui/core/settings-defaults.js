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

export function pluginReady(id, config) {
  const selection = MODEL_PROFILES[id];
  if (!selection) return false;
  if (selection.model) return true;
  if (!config?.baseUrl || !config.model) return false;
  try {
    const {hostname} = new URL(config.baseUrl);
    const needsKey = selection.credential === 'required' || hostname === 'api.openai.com';
    return !needsKey || Boolean(config.key);
  } catch { return false; }
}

let pairedApi;
export function setPairedApiAvailability(value) { pairedApi = value; }

export function pairedApiRoute(role, draft) {
  if (!pairedApi || (role !== 'assistant' && role !== 'chief')) return '';
  const config = draft[draft.plugin];
  const profile = MODEL_PROFILES[draft.plugin];
  if (!config?.model || profile?.model || (!profile && !draft.plugin.startsWith('ext-')) || pluginReady(draft.plugin, config)) return '';
  if (!pairedApi.roles) return 'check';
  const remote = pairedApi.roles[role];
  return remote?.profile === draft.plugin && remote.model === config.model ? 'desktop' : '';
}

export function assistantConfigured(settings) {
  const role = settings.roleModels.assistant;
  return pluginReady(role.plugin, role[role.plugin]) || Boolean(pairedApiRoute('assistant', role));
}

export { DEFAULT_SETTINGS } from './settings-template.js';
