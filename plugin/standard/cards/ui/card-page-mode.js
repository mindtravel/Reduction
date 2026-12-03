export const CARD_PAGE_EVENTS = Object.freeze({
  openCard: 'open-card',
  openSource: 'open-source',
  startNew: 'start-new',
  startEdit: 'start-edit',
  close: 'close',
});

export const CARD_PAGE_TRANSITIONS = Object.freeze([
  Object.freeze({id: 'PM01', event: CARD_PAGE_EVENTS.openCard, from: 'closed', to: 'read'}),
  Object.freeze({id: 'PM02', event: CARD_PAGE_EVENTS.openCard, from: 'read', to: 'read'}),
  Object.freeze({id: 'PM03', event: CARD_PAGE_EVENTS.openCard, from: 'edit', to: 'read'}),
  Object.freeze({id: 'PM04', event: CARD_PAGE_EVENTS.openCard, from: 'source', to: 'read'}),
  Object.freeze({id: 'PM05', event: CARD_PAGE_EVENTS.openSource, from: 'closed', to: 'source'}),
  Object.freeze({id: 'PM06', event: CARD_PAGE_EVENTS.openSource, from: 'read', to: 'source'}),
  Object.freeze({id: 'PM07', event: CARD_PAGE_EVENTS.openSource, from: 'edit', to: 'source'}),
  Object.freeze({id: 'PM08', event: CARD_PAGE_EVENTS.openSource, from: 'source', to: 'source'}),
  Object.freeze({id: 'PM09', event: CARD_PAGE_EVENTS.startNew, from: 'closed', to: 'new'}),
  Object.freeze({id: 'PM10', event: CARD_PAGE_EVENTS.startNew, from: 'read', to: 'new'}),
  Object.freeze({id: 'PM11', event: CARD_PAGE_EVENTS.startEdit, from: 'read', to: 'edit'}),
  Object.freeze({id: 'PM12', event: CARD_PAGE_EVENTS.startEdit, from: 'new', to: 'edit'}),
  Object.freeze({id: 'PM13', event: CARD_PAGE_EVENTS.close, from: 'read', to: 'closed'}),
  Object.freeze({id: 'PM14', event: CARD_PAGE_EVENTS.close, from: 'edit', to: 'closed'}),
  Object.freeze({id: 'PM15', event: CARD_PAGE_EVENTS.close, from: 'new', to: 'closed'}),
  Object.freeze({id: 'PM16', event: CARD_PAGE_EVENTS.close, from: 'source', to: 'closed'}),
]);

const KEY = '\u0000';

export function createCardPageMode() {
  let state = 'closed';
  const byEvent = new Map(CARD_PAGE_TRANSITIONS.map(edge => [edge.from + KEY + edge.event, edge]));
  return Object.freeze({
    get state() { return state; },
    edge(event) { return byEvent.get(state + KEY + event) ?? null; },
    transition(event) {
      const edge = byEvent.get(state + KEY + event);
      if (!edge) throw new Error('No card page mode transition for ' + event + ' from ' + state);
      state = edge.to;
      return state;
    },
  });
}
