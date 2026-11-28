// Current-format settings setup. Only source tests use the JVM fixture; package tests use the bridge.
const {spawnSync} = require('node:child_process');
const path = require('node:path');
const repo = path.resolve(__dirname,'../../../..');

async function saveSettings(call, settings) {
  const original = JSON.parse(await call('loadSettings',[]));
  return call('saveSettings',[JSON.stringify({original,settings})]);
}

function fixture(operation,configDir,dataDir,settings,options={}) {
  const library = options.library || process.env.REDUCTION_TEST_LIBRARY || path.join(repo,'platform/windows/build/install/reduction/lib');
  const java = options.java || process.env.REDUCTION_TEST_JAVA || (process.env.JAVA_HOME
    ? path.join(process.env.JAVA_HOME,'bin',process.platform==='win32'?'java.exe':'java') : 'java');
  const classpath = [path.join(repo,'platform/windows/build/classes/kotlin/test'),process.env.REDUCTION_TEST_CLASSES,path.join(library,'*')]
    .filter(Boolean).join(path.delimiter);
  const result = spawnSync(java,['-Dfile.encoding=UTF-8','-cp',classpath,
    'com.mindtravel.reduction.desktop.SettingsFixture',operation,path.resolve(configDir),path.resolve(dataDir)],{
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
