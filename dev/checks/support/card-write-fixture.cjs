// Write synthetic fixture cards through the same revision-checked bridge used by the editor.
const {randomUUID} = require('node:crypto');

function fixtureCards(call) {
  async function submit(fields, expectedScope) {
    const scope = expectedScope ?? await call('cardWriteScope', []);
    const request = {scope, operationId:randomUUID(), ...fields};
    return JSON.parse(await call('submitCardWrite', [JSON.stringify(request)]));
  }
  async function snapshot(reference) {
    const id = await call('resolveCardLink', [reference]);
    if (!id) return null;
    const raw = await call('cardEditorSnapshot', [id]);
    if (!raw) throw Error('Fixture card is not editable: ' + reference);
    return JSON.parse(raw);
  }
  async function create(path, purpose, content) {
    return submit({action:'create', path, purpose, content});
  }
  async function put(reference, purpose, content) {
    const current = await snapshot(reference);
    if (!current) return (await create(reference, purpose, content)).status === 'created';
    const {cardId, revision, scope} = current;
    return (await submit({action:'save', cardId, revision, purpose, content}, scope)).status === 'saved';
  }
  async function move(reference, path) {
    const {cardId, revision, scope} = await snapshot(reference);
    return submit({action:'move', cardId, revision, path}, scope);
  }
  async function remove(reference) {
    const current = await snapshot(reference);
    if (!current) return false;
    const {cardId, revision, scope} = current;
    return (await submit({action:'delete', cardId, revision}, scope)).status === 'deleted';
  }
  return {submit, snapshot, create, put, move, remove};
}

const hostCards = host => fixtureCards((method,args) => host.call(method,args));
const postCards = post => fixtureCards(async (method,args) => (await post('/bridge/'+method,args)).result);
const phoneCards = evaluate => fixtureCards((method,args) =>
  evaluate('Android.' + method + '(...' + JSON.stringify(args) + ')'));

module.exports = {fixtureCards, hostCards, postCards, phoneCards};
