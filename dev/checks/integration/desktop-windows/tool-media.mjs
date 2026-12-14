import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';
const root=new URL('../../../../',import.meta.url);
const checks=[
  [
    "docs/plugin/tool/mcp.md",
    "工具回图",
    {
      "VI01": "图片可用",
      "VI02": "缺图或格式不支持"
    }
  ],
  [
    "docs/plugin/tool/search.md",
    "桌面搜索入口",
    {
      "WS01": "本机已启用",
      "WS02": "关闭或未获授权"
    }
  ],
  [
    "docs/platform/android/pet-voice.md",
    "录音优先级",
    {
      "MP01": "保护音乐或指定手机",
      "MP02": "允许耳机且连接成功",
      "MP03": "耳机不可用"
    }
  ]
];
for (const [path,section,labels] of checks) {
  const {machine}=await readDocumentedMachine(new URL(path,root),{section,labels});
  const report=path.includes('android')?
    'platform/android/build/test-results/testReleaseUnitTest/TEST-com.mindtravel.reduction.platform.android.audio.WakeMicrophoneTest.xml':
    'app/desktop-host/build/test-results/test/TEST-com.mindtravel.reduction.app.desktophost.host.DesktopMcpTest.xml';
  const xml=await readFile(new URL(report,root),'utf8');
  if (!xml.includes('failures="0"')) throw Error(report);
  const traces=Object.keys(labels).map(event=>[{event,state:xml.match(new RegExp(event+'=([A-Za-z]+)'))?.[1]}]);
  machine.verifyCoverage(traces);
  console.log(section,'verified');
}


const {machine}=await readDocumentedMachine(new URL('docs/plugin/standard/voice/doubao-realtime.md',root),{
  section:'输入法定稿交付',labels:{IM01:'输入法定稿',IM02:'普通对话',IM03:'整理成功',IM04:'失败或空白'}
});
const xml=await readFile(new URL(
  'app/desktop-host/build/test-results/test/TEST-com.mindtravel.reduction.app.desktophost.host.DictationTest.xml',root),'utf8');
if (!xml.includes('failures="0"')) throw Error('DictationTest');
const traces=[...xml.matchAll(/IME_TRACE ([A-Za-z0-9= ]+)/g)].map(([,line])=>line.trim().split(' ').map(pair=>{
  const [event,state]=pair.split('=');
  return {event,state};
}));
machine.verifyCoverage(traces);
console.log('IM01–IM04 verified');
