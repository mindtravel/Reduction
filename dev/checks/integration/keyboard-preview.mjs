import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../support/model/documented-machine.mjs';

for (const [file, section, labels, path] of [
  ['ios','输入框与键盘',{KEY1:'聚焦输入框',KEY2:'收起键盘'},process.argv[2]],
  ['desktop-image-preview','图片预览',{PIC1:'打开图片',PIC2:'点击关闭',PIC3:'按下退出键',PIC4:'点击空白'},process.argv[3]]
]) {
  const {machine}=await readDocumentedMachine(new URL('../../../docs/platform/'+file+'.md',import.meta.url),{section,labels});
  const log=await readFile(path,'utf8');
  const steps=Array.from(log.matchAll(/REDUCTION_VIEW_TRACE ([A-Z]+\d+) (\w+)/g),([,event,state])=>({event,state}));
  console.log(section,machine.verifyCoverage([steps]));
}
