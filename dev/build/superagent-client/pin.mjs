import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {readFile} from 'node:fs/promises';
import path from 'node:path';

export const PIN_SHA256='4afbea12bca798e956bcbb75aeb282f8a837bb4bd43cc14efe25dbe10e03d9d9';
const digest=bytes=>createHash('sha256').update(bytes).digest('hex');
export async function verifyUpstream(directory){
 const bytes=await readFile(path.join(directory,'upstream-pin.json'));
 assert.equal(digest(bytes),PIN_SHA256,'Upstream source pin changed');
 const pin=JSON.parse(bytes);
 assert.equal(pin.commit,'8c32a9dc5d72c033816c6a8110b37f40cf94fba4');
 assert.equal(pin.archive.sha256,'86b85ab27de52998833b38e5cbe9489cf2dd5e43cdd610a60547edf5ea9fc4d1');
 for(const file of pin.files){
  assert.ok(!file.path.split('/').includes('..')&&!path.isAbsolute(file.path));
  assert.equal(digest(await readFile(path.join(directory,file.path))),file.sha256,`Pinned upstream changed: ${file.path}`);
 }
 return{pin,bytes};
}
