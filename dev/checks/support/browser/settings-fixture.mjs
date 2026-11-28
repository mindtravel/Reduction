import { readFileSync } from 'node:fs';

export function previewSettings(overrides = {}) {
  const settings = JSON.parse(readFileSync(new URL('../../../release/config/settings.json', import.meta.url), 'utf8'));
  settings.roleModels.assistant.deepseek.key = 'preview-key';
  return Object.assign(settings, {
    apiKey: 'preview-key', pcHost: 'desktop.tailnet.ts.net', pcUser: 'user', wakeWordEnabled: true
  }, overrides);
}
