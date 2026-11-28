import { callBridge } from '../../core/bridge.js';
import { DEFAULT_SETTINGS } from '../../core/settings-defaults.js';
import { decodeSettings } from '../../core/host-payload.js';

export { DEFAULT_SETTINGS };
export let settingsNeedConfiguration = false;

export function loadSettings() {
  const raw = callBridge('loadSettings');
  settingsNeedConfiguration = raw === '';
  if (raw === undefined || settingsNeedConfiguration) {
    return { ...DEFAULT_SETTINGS };
  }
  const data = JSON.parse(raw);
  return decodeSettings(data);
}
export function saveSettings(settings, original) {
  const validated = decodeSettings(settings);
  const edit = original ? {settings:validated, original:decodeSettings(original)} : validated;
  const saved = callBridge('saveSettings', JSON.stringify(edit));
  if (saved === true) settingsNeedConfiguration = false;
  return { ok: saved === true, settings: saved === true ? loadSettings() : validated };
}
