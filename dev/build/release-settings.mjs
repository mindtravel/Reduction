import assert from 'node:assert/strict';
import {readFileSync,writeFileSync} from 'node:fs';

const file=new URL('../release/config/settings.json',import.meta.url);
const catalogFile=new URL('../release/config/model-plugins.json',import.meta.url);
const desktopDefaultsFile=new URL('../../runtime/api/resources/desktop-defaults.json',import.meta.url);
const target=new URL('../../plugin/standard/settings/ui/core/settings-template.js',import.meta.url);
const value=JSON.parse(readFileSync(file,'utf8'));
const catalog=JSON.parse(readFileSync(catalogFile,'utf8'));
const desktopDefaults=JSON.parse(readFileSync(desktopDefaultsFile,'utf8'));
assert.equal(catalog.version,1);
const profiles=catalog.providers.flatMap(({ profiles })=>profiles);
const configurable=profiles.filter(profile=>!profile.model).map(profile=>profile.id);
assert.equal(new Set(catalog.providers.map(provider=>provider.id)).size,catalog.providers.length);
assert.equal(new Set(profiles.map(profile=>profile.id)).size,profiles.length);
assert.equal(value.apiKey,'');
for(const role of Object.values(value.roleModels)){
  assert(profiles.some(profile=>profile.id===role.plugin));
  for (const [id,config] of Object.entries(role)) if (id !== 'plugin') assert.equal(config.key,'');
  for (const id of configurable) role[id] ??= {baseUrl:'',model:'',key:''};
}
assert.deepEqual(value.agentDirectories,[]);
for(const key of ['pcHost','pcUser','opencodeSessionId','assistantName'])assert.equal(value[key],'');
assert.equal(Object.hasOwn(value,'pcProject'),false);
for(const key of ['opencodeEnabled','opencodeWriteEnabled'])assert.equal(value[key],false);
assert(Number.isSafeInteger(desktopDefaults.mikaPhonePort) &&
  desktopDefaults.mikaPhonePort >= 1024 && desktopDefaults.mikaPhonePort <= 65535);
const output='// Generated from config/release by tools/release-settings.mjs.\n'+
  'export const DEFAULT_SETTINGS = Object.freeze('+JSON.stringify(value,null,2)+');\n'+
  'export const MODEL_PLUGIN_CATALOG = Object.freeze('+JSON.stringify(catalog,null,2)+');\n'+
  'export const DESKTOP_DEFAULTS = Object.freeze('+
  JSON.stringify({mikaPhonePort:desktopDefaults.mikaPhonePort},null,2)+');\n';
if(process.argv.includes('--check')){
  assert.equal(readFileSync(target,'utf8').replaceAll('\r\n','\n'),output,'Regenerate with node dev/build/release-settings.mjs');
}else{
  writeFileSync(target,output);
}
