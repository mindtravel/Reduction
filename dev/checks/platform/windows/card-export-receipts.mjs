import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const {machine} = await readDocumentedMachine(new URL('../../../../docs/plugin/standard/cards.md', import.meta.url), {
  section: 'Windows 私密卡片导出 JPG',
  labels: {EJ01:'私密卡选择 JPG', EJ02:'可分享的卡片', EJ03:'其他私密导出', EJ04:'取消或关闭',
    EJ05:'确认一次', EJ06:'内容变化或渲染失败', EJ07:'复核后发布', EJ08:'写入图片与文件', EJ09:'剪贴板失败'},
});
const data = await readFile(process.argv[2]);
const log = data.toString(data[0] === 255 ? 'utf16le' : 'utf8');
assert.match(log, /^PASS export jpg /m);
const receipts = JSON.parse(log.match(/^JPG receipts (.+)$/m)?.[1] ?? 'null');
assert(Array.isArray(receipts), 'Missing CardPackageCheck receipts');
const step = (event,state) => ({event,state});
const confirm = step('EJ01','Confirm'), render = step('EJ05','Render'), saved = step('EJ07','Saved');
const traces = receipts.map(result => {
  switch (result) {
    case 'PublicCopied': return [step('EJ02','Render'),saved,step('EJ08','Copied')];
    case 'Private': return [step('EJ03','Refused')];
    case 'Cancelled': return [confirm,step('EJ04','Refused')];
    case 'Changed': return [confirm,render,step('EJ06','Refused')];
    case 'Copied': return [confirm,render,saved,step('EJ08',result)];
    case 'FileOnly': return [confirm,render,saved,step('EJ09',result)];
    default: throw new Error('Unknown receipt ' + result);
  }
});
console.log('PASS Windows JPG', machine.verifyCoverage(traces).sort().join(' '));
