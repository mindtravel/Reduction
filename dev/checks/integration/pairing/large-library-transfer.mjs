import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import {createWriteStream} from 'node:fs';
import path from 'node:path';
import {spawn} from 'node:child_process';
import {pipeline} from 'node:stream/promises';

export async function readPhoneDatabase({adb,adbPath,serial,packageName,lab},readSnapshot) {
  // Force-stop first, then copy the database and any sidecars. The app's files are only opened for reading.
  adb('shell','am','force-stop',packageName);
  const source=adb('shell','run-as',packageName,'find','files','-name','personal.sqlite3').trim();
  assert(/^files\/(?:[a-zA-Z0-9_.-]+\/)*personal\.sqlite3$/.test(source));
  const root=await fs.mkdtemp(path.join(lab,'phone-db-'));
  const destination=path.join(root,'personal.sqlite3');
  try {
    const names=adb('shell','run-as',packageName,'ls','-1',path.posix.dirname(source)).split(/\s+/);
    for(const suffix of ['','-wal','-journal']) {
      if(suffix && !names.includes('personal.sqlite3'+suffix)) continue;
      const child=spawn(adbPath,['-s',serial,'exec-out','run-as',packageName,'cat',source+suffix],{stdio:['ignore','pipe','inherit']});
      const done=new Promise((resolve,reject)=>{child.once('error',reject);child.once('close',code=>code===0?resolve():reject(Error('fixture database copy failed '+code)));});
      await Promise.all([pipeline(child.stdout,createWriteStream(destination+suffix,{flags:'wx',mode:0o600})),done]);
    }
    return await readSnapshot(destination);
  } finally {
    assert.equal(path.dirname(await fs.realpath(root)),await fs.realpath(lab));
    await fs.rm(root,{recursive:true});
  }
}
