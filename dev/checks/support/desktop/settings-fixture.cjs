// Current-format settings setup. Only source tests use the JVM fixture; package tests use the bridge.
const {spawnSync} = require('node:child_process');
const path = require('node:path');
const repo = path.resolve(__dirname,'../../../..');

async function saveSettings(call, settings) {
  const original = JSON.parse(await call('loadSettings',[]));
  const raw = await call('saveSettings',[JSON.stringify({original,settings})]);
  if (typeof raw !== 'string') throw Error('Settings setup requires a JSON receipt');
  let receipt;
  try { receipt = JSON.parse(raw); } catch { throw Error('Settings setup receipt is not valid JSON'); }
  if (receipt?.version !== 1 || typeof receipt.ok !== 'boolean') throw Error('Settings setup receipt has an invalid shape');
  if (!receipt.ok) return false;
  const library = original.settingsContext?.libraryId;
  if (!library || receipt.settings?.settingsContext?.libraryId !== library) return false;
  const current = JSON.parse(await call('loadSettings',[]));
  if (current.settingsContext?.libraryId !== library) return false;
  return requestedValuesPersisted(settings, current);
}

function requestedValuesPersisted(requested, current) {
  if (Array.isArray(requested)) {
    if (!Array.isArray(current) || requested.length !== current.length) return false;
    return requested.every((value, index) => requestedValuesPersisted(value, current[index]));
  }
  if (requested !== null && typeof requested === 'object') {
    if (current === null || typeof current !== 'object' || Array.isArray(current)) return false;
    return Object.entries(requested).every(([key, value]) =>
      // The save form strips these host-derived observations, so only writable fields are proof.
      key === 'settingsContext' || key === 'modelSettings' || key === 'pairedApi' ||
      key === 'revision' || key === 'key' || key === 'apiKey' ||
      (Object.prototype.hasOwnProperty.call(current, key) && requestedValuesPersisted(value, current[key])));
  }
  return Object.is(requested, current);
}

function fixture(operation,configDir,dataDir,settings,options={}) {
  const library = options.library || process.env.REDUCTION_TEST_LIBRARY || path.join(repo,'platform/windows/build/install/reduction/lib');
  const java = options.java || process.env.REDUCTION_TEST_JAVA || (process.env.JAVA_HOME
    ? path.join(process.env.JAVA_HOME,'bin',process.platform==='win32'?'java.exe':'java') : 'java');
  const classpath = [path.join(repo,'dev/checks/integration/desktop-windows/build/classes/kotlin/test'),process.env.REDUCTION_TEST_CLASSES,path.join(library,'*')]
    .filter(Boolean).join(path.delimiter);
  const result = spawnSync(java,['-Dfile.encoding=UTF-8','-cp',classpath,
    'com.mindtravel.reduction.checks.desktopwindows.support.SettingsFixture',operation,path.resolve(configDir),path.resolve(dataDir)],{
      cwd:repo,windowsHide:true,encoding:'utf8',timeout:30000,maxBuffer:2*1024*1024,
      input:operation==='write'?JSON.stringify(settings):'',
      env:{...process.env,DEEPSEEK_API_KEY:'',REDUCTION_ROOT:repo,REDUCTION_CONFIG_DIR:path.resolve(configDir),REDUCTION_DATA_DIR:path.resolve(dataDir)}
    });
  if(result.error)throw result.error;
  if(result.status!==0)throw Error('Current settings fixture failed: '+result.stderr);
  return JSON.parse(result.stdout);
}
module.exports = {
  saveSettings,
  writeSettings:(configDir,dataDir,settings,options)=>fixture('write',configDir,dataDir,settings,options),
  readSettings:(configDir,dataDir,options)=>fixture('read',configDir,dataDir,undefined,options),
};
