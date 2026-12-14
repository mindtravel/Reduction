import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const {machine}=await readDocumentedMachine(new URL('../../../../docs/platform/ios.md',import.meta.url),{
  section:'手机卡片保存', labels:{
    IOS1:'创建卡片',IOS2:'保存当前版本',IOS3:'拒绝旧版本',IOS4:'重发已保存的请求',
    IOS5:'移入回收站',IOS6:'恢复原卡片',IOS7:'重命名',IOS8:'拒绝其他资料库的写入'
  }
});
const log=await readFile(process.argv[2],'utf8');
const trace=Array.from(log.matchAll(/REDUCTION_CARD_TRACE (IOS\d+) (Live|Trash|Empty)/g),
  ([,event,state])=>({event,state}));
console.log(machine.verifyCoverage([trace]));
const sync=await readDocumentedMachine(new URL('../../../../docs/platform/ios.md',import.meta.url),{
  section:'电脑连接',labels:{LIB1:'验证配对回执',LIB2:'提交并读回资料',LIB3:'再次交换',LIB4:'拒绝不同的个人库'}
});
const transfer=Array.from(log.matchAll(/REDUCTION_CARD_TRACE (LIB\d+) (Paired|Synced)/g),
  ([,event,state])=>({event,state}));
console.log(sync.machine.verifyCoverage([transfer]));
