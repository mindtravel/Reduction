import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const document = new URL('../../../../docs/platform/windows/pet-reply.md', import.meta.url);
const {machine} = await readDocumentedMachine(document, {
  section: '语音原位定稿',
  labels: {
    VT01: '开始听写', VT02: '更新暂定文字', VT03: '在原框定稿',
    VT04: '忽略迟到的网页回执', VT05: '开始下一段',
  },
});
const log = await readFile(process.argv[2], 'utf8');
const trace = Array.from(log.matchAll(/^VOICE (VT\d+) (\w+)$/gm), ([, event, state]) => ({event, state}));
machine.verifyTrace(trace);
machine.verifyCoverage([trace]);
console.log('PASS Windows speech VT01–VT05');
