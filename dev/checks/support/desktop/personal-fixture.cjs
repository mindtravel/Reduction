// Seed only records in an already-created current database. No legacy import or schema creation.
const {DatabaseSync} = require('node:sqlite');
function seedMemos(database,entries) {
  const db = new DatabaseSync(database);
  try {
    db.exec('PRAGMA busy_timeout=5000');
    if(db.prepare('PRAGMA user_version').get().user_version!==3)throw Error('Expected current personal database');
    db.exec('BEGIN IMMEDIATE');
    try {
      const record=db.prepare('INSERT INTO records(kind,id,deleted) VALUES(?,?,0)');
      const part=db.prepare('INSERT INTO content_parts(kind,id,part,body) VALUES(?,?,0,?)');
      for(const memo of entries){
        record.run('memo',memo.uid);
        part.run('memo',memo.uid,JSON.stringify([memo.text,memo.due??null,memo.part??null,Boolean(memo.done),memo.createdAt??1,memo.doneAt??0,memo.updatedAt??1]));
        part.run('device','memo.number.'+memo.uid,String(memo.id));
        part.run('device','memo.reminder.'+memo.uid,memo.remindedOn??'');
      }
      db.prepare("DELETE FROM content_parts WHERE kind='device' AND id='memo.next'").run();
      part.run('device','memo.next',String(Math.max(0,...entries.map(e=>e.id))+1));
      db.exec('COMMIT');
    }catch(error){db.exec('ROLLBACK');throw error;}
  }finally{db.close();}
}
function blockWrite(database,event,kind) {
  if(!['INSERT','DELETE','UPDATE'].includes(event)||!['memo','message','device','setting'].includes(kind))throw Error('Unknown failure injection');
  const db=new DatabaseSync(database);
  db.exec('PRAGMA busy_timeout=5000');
  const row=event==='DELETE'?'OLD':'NEW';
  db.exec(`CREATE TRIGGER fixture_write_failure BEFORE ${event} ON content_parts WHEN ${row}.kind='${kind}' BEGIN SELECT RAISE(ABORT,'fixture write failure'); END`);
  return ()=>{try{db.exec('DROP TRIGGER fixture_write_failure');}finally{db.close();}};
}
module.exports={seedMemos,blockWrite};
