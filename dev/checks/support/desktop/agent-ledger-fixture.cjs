// Synthetic SQLite ledger input/readback for desktop behavior checks.
const {DatabaseSync} = require('node:sqlite');
const {createHash, randomUUID} = require('node:crypto');

function seedAgentLedger(file, snapshot) {
  if (snapshot.schemaVersion !== 1) throw Error('Fixture must use the current ledger snapshot schema');
  const database = new DatabaseSync(file);
  try {
    database.exec(`BEGIN;
      CREATE TABLE ledger(id INTEGER PRIMARY KEY CHECK(id=1), authority TEXT NOT NULL, generation INTEGER NOT NULL, metadata TEXT NOT NULL);
      CREATE TABLE attempts(number INTEGER PRIMARY KEY, digest TEXT NOT NULL);
      CREATE TABLE payload(number INTEGER NOT NULL, part INTEGER NOT NULL, body TEXT NOT NULL, PRIMARY KEY(number,part));
      CREATE TABLE evidence_wakes(proof INTEGER PRIMARY KEY, source INTEGER NOT NULL, revision INTEGER NOT NULL, item INTEGER NOT NULL, handled INTEGER NOT NULL DEFAULT 0);
      CREATE TABLE user_reviews(id TEXT PRIMARY KEY, request TEXT NOT NULL, result TEXT NOT NULL);
      PRAGMA user_version=1;`);
    const {runs, ...metadata} = snapshot;
    database.prepare('INSERT INTO ledger VALUES(1,?,1,?)').run(randomUUID(), JSON.stringify(metadata));
    for (const run of runs) {
      if (!['reserved','sending','observed','not_sent','archived'].includes(run.phase)) {
        throw Error('Fixture attempt must specify its dispatch phase: ' + run.number);
      }
      const body = JSON.stringify(run);
      database.prepare('INSERT INTO attempts VALUES(?,?)').run(run.number, createHash('sha256').update(body).digest('hex'));
      database.prepare('INSERT INTO payload VALUES(?,0,?)').run(run.number, body);
    }
    database.exec('COMMIT');
  } finally { database.close(); }
}

function readAgentLedger(file) {
  const database = new DatabaseSync(file, {readOnly:true});
  try {
    const snapshot = JSON.parse(database.prepare('SELECT metadata FROM ledger WHERE id=1').get().metadata);
    const bodies = new Map();
    for (const row of database.prepare('SELECT number,body FROM payload ORDER BY number,part').all()) {
      bodies.set(row.number, (bodies.get(row.number) || '') + row.body);
    }
    return {...snapshot, runs:[...bodies.values()].map(body => JSON.parse(body))};
  } finally { database.close(); }
}

module.exports = {seedAgentLedger, readAgentLedger};
