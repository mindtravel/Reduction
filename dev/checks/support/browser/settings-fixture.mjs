import { readFileSync } from 'node:fs';

export function previewSettings(overrides = {}) {
  const settings = JSON.parse(readFileSync(new URL('../../../release/config/settings.json', import.meta.url), 'utf8'));
  settings.roleModels.assistant.deepseek.key = 'preview-key';
  return withSharedMetadata(Object.assign(settings, {
    apiKey: 'preview-key', pcHost: 'desktop.tailnet.ts.net', pcUser: 'user', wakeWordEnabled: true
  }, overrides));
}

// Explicit local-only metadata for browser hosts. This makes no claim of remote delivery.
function withSharedMetadata(settings) {
  const roles=['assistant','orchestrator','worker'];
  const roleRevisions=Object.fromEntries(roles.map(role=>[role,'fixture-'+role+'-1']));
  return {...settings,settingsContext:{libraryId:'fixture-shared-library',roleRevisions},
    modelSettings:{scope:'personal_library',roles:Object.fromEntries(roles.map(role=>[role,{
      role,configured:true,revision:roleRevisions[role],syncState:'local',confirmationState:'local',
      confirmedPeers:[],pendingPeers:[],conflictIds:[],code:null
    }]))}};
}

export function sharedSettingsFixture(overrides = {}) { return previewSettings(overrides); }
