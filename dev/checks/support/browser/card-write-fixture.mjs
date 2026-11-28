// Puppeteer serializes this function into a browser fixture. Keep its dependencies inside it.
export function installPreviewCardWrites() {
  if (window !== window.top) return;
  const scope = localStorage.getItem('fixture.cardWriteScope') ?? 'a'.repeat(64);
  const key = 'fixture.cardLibrary:' + scope;
  const state = JSON.parse(localStorage.getItem(key) ?? 'null') ?? {
    cards: window.__cards, trash: {}, receipts: {}, nextRevision: 0,
  };
  window.__cards = state.cards;
  const revision = card => {
    const signature = JSON.stringify([card.path, card.text, card.purpose]);
    if (signature !== card.signature) {
      card.signature = signature;
      card.revision = (++state.nextRevision).toString(16).padStart(64, '0');
    }
    return card.revision;
  };
  const catalog = () => Object.entries(state.cards).map(([name, card]) => {
    card.id ??= name;
    card.path ??= name;
    return {key:name, card};
  });
  const find = reference => {
    const cards = catalog();
    const candidates = cards.filter(({card}) => card.path === reference);
    return cards.find(({card}) => card.id === reference) ??
      (candidates.length === 1 ? candidates[0] : undefined);
  };
  const snapshot = card => ({cardId:card.id, path:card.path, scope, revision:revision(card), content:card.text});
  const receipt = (status, card) => card ? {status, cardId:card.id, path:card.path, revision:revision(card)} : {status};
  const occupied = (path, id) => catalog().some(({card}) => card.path === path && card.id !== id);
  const insert = card => { state.cards[Object.hasOwn(state.cards, card.path) ? card.id : card.path] = card; };

  function apply(request) {
    const {action, cardId, trashId, path, content, purpose, rejectExistingPath} = request;
    if (path !== undefined && (typeof path !== 'string' || !path.trim())) return receipt('invalid');
    if ((purpose?.length ?? 0) > 120) return receipt('limit');
    if (action === 'create') {
      if (!path || typeof content !== 'string') return receipt('invalid');
      if (rejectExistingPath && occupied(path)) return receipt('path_conflict');
      const card = {id:crypto.randomUUID(), path, purpose:purpose ?? '', text:content};
      insert(card);
      return receipt('created', card);
    }
    if (action === 'restore') {
      const entry = state.trash[trashId];
      if (!entry) return receipt('not_found');
      const card = entry.card;
      const destination = path ?? card.path;
      if (occupied(destination, card.id)) return receipt('path_conflict');
      card.path = destination;
      insert(card);
      delete state.trash[trashId];
      return receipt('restored', card);
    }
    const entry = find(cardId);
    if (!entry || entry.card.id !== cardId) return receipt('not_found');
    const card = entry.card;
    if (revision(card) !== request.revision) return receipt('version_conflict');
    if (action === 'delete') {
      const trashId = crypto.randomUUID();
      state.trash[trashId] = {card, deletedAt:Date.now()};
      delete state.cards[entry.key];
      return {status:'deleted', cardId, trashId};
    }
    if (action !== 'move' && action !== 'save') return receipt('invalid');
    const blocked = path !== undefined && path !== card.path && occupied(path, card.id);
    if (action === 'move' && blocked) return receipt('path_conflict');
    if (action === 'save') {
      if (typeof content !== 'string') return receipt('invalid');
      card.text = content;
      if (purpose !== undefined) card.purpose = purpose;
    }
    if (path && !blocked && path !== card.path) {
      delete state.cards[entry.key];
      card.path = path;
      insert(card);
    }
    return receipt(blocked ? 'saved-move-rejected' : action === 'save' ? 'saved' : 'moved', card);
  }

  Object.assign(window.Android, {
    listCards: () => JSON.stringify(catalog().map(({card}) => ({
      id:card.id, name:card.path, purpose:card.purpose, chars:card.text.length, updatedAt:0,
      locked:card.locked === true, prompt:card.prompt === true,
    }))),
    readCard: reference => find(reference)?.card.text ?? '',
    importCard: source => source,
    cardPurpose: reference => find(reference)?.card.purpose ?? '',
    resolveCardLink: reference => find(reference)?.card.id ?? '',
    cardWriteScope: () => scope,
    cardEditorSnapshot: id => {
      const card = find(id)?.card;
      return card?.id === id ? JSON.stringify(snapshot(card)) : '';
    },
    listTrashedCards: () => JSON.stringify(Object.entries(state.trash).map(([trashId, {card, deletedAt}]) => ({
      id:card.id, trashId, path:card.path, deletedAt,
    }))),
    submitCardWrite: raw => {
      let request;
      try { request = JSON.parse(raw); } catch { return JSON.stringify(receipt('invalid')); }
      if (!request || !/^[0-9a-f-]{36}$/.test(request.operationId ?? '')) return JSON.stringify(receipt('invalid'));
      if (request.scope !== scope) return JSON.stringify(receipt('scope_changed'));
      const previous = state.receipts[request.operationId];
      if (previous) return previous.raw === raw ? previous.reply : JSON.stringify(receipt('operation_conflict'));
      const reply = JSON.stringify(apply(request));
      state.receipts[request.operationId] = {raw, reply};
      localStorage.setItem(key, JSON.stringify(state));
      return reply;
    },
  });
}
