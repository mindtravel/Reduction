// Puppeteer serializes this function into a browser fixture. Keep its dependencies inside it.
export function installPreviewCardWrites() {
  if (window !== window.top) return;
  const scope = localStorage.getItem('fixture.cardWriteScope') ?? 'a'.repeat(64);
  const key = 'fixture.cardLibrary:' + scope;
  const published = window.__cards ?? {};
  const state = JSON.parse(localStorage.getItem(key) ?? 'null') ?? {
    cards: published, trash: {}, receipts: {}, nextRevision: 0,
  };
  for (const [name, card] of Object.entries(published)) {
    if (card.locked === true) state.cards[name] = card;
  }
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
  const program = reference => reference === '/task-ledger' || catalog().some(({card}) =>
    card.locked === true && (card.id === reference || card.path === reference));
  const occupied = (path, id) => catalog().some(({card}) => card.locked !== true && card.path === path && card.id !== id);
  const insert = card => { state.cards[Object.hasOwn(state.cards, card.path) ? card.id : card.path] = card; };
  const cleanName = raw => {
    if (typeof raw !== 'string') return null;
    const name = raw.trim();
    if (!name || name.length > 60 || /[\u0000-\u001f\u007f-\u009f]/.test(name)) return null;
    const parts = name.split('/').map(part => part.trim());
    return parts.some(part => !part || part === '.' || part === '..' || part.includes('\\')) ? null : parts.join('/');
  };

  function apply(request) {
    const {action, cardId, trashId, content, purpose, rejectExistingPath} = request;
    const path = request.path === undefined ? undefined : cleanName(request.path);
    if (request.path !== undefined && (!path || program(path))) return receipt('invalid');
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
      if (card.locked === true || program(card.id) || program(card.path)) return receipt('invalid');
      const destination = path ?? card.path;
      if (occupied(destination, card.id)) return receipt('path_conflict');
      card.path = destination;
      insert(card);
      delete state.trash[trashId];
      return receipt('restored', card);
    }
    const entry = find(cardId);
    // Program cards are published by the host, not rows in the writable personal library.
    if (!entry || entry.card.id !== cardId || entry.card.locked === true) return receipt('not_found');
    const card = entry.card;
    if (program(card.id) || program(card.path)) return receipt('invalid');
    if (revision(card) !== request.revision) return receipt('version_conflict');
    if (action === 'delete') {
      const trashId = crypto.randomUUID();
      state.trash[trashId] = {card, deletedAt:Date.now()};
      delete state.cards[entry.key];
      return {status:'deleted', cardId, trashId};
    }
    if (action !== 'move' && action !== 'save') return receipt('invalid');
    if (action === 'save') {
      if (request.path !== undefined || typeof content !== 'string') return receipt('invalid');
      card.text = content;
      if (purpose !== undefined) card.purpose = purpose;
      return receipt('saved', card);
    }
    if (path === undefined) return receipt('invalid');
    if (path !== card.path && occupied(path, card.id)) return receipt('path_conflict');
    if (path !== card.path) {
      delete state.cards[entry.key];
      card.path = path;
      insert(card);
    }
    return receipt('moved', card);
  }

  function applyRename(request) {
    const {cardId, path: rawPath} = request;
    const path = cleanName(rawPath);
    if (!path) return receipt('invalid');
    const entry = find(cardId);
    if (!entry || entry.card.id !== cardId) return receipt('not_found');
    const card = entry.card;
    if (card.locked === true || program(card.id) || program(card.path) || program(path))
      return {status:'forbidden', cardId:card.id, reason:'内置卡片不能改名'};
    if (revision(card) !== request.revision) return receipt('version_conflict');
    if (path !== card.path && occupied(path, card.id)) {
      const other = catalog().find(({card: candidate}) => candidate.path === path && candidate.id !== card.id)?.card;
      return {status:'path_conflict', cardId:card.id, to:path, existingPath:other?.path ?? path,
        ...(other ? {existingCardId:other.id} : {})};
    }
    const from = card.path;
    if (path !== card.path) {
      delete state.cards[entry.key];
      card.path = path;
      insert(card);
    }
    return {...receipt('renamed', card), from, to:path};
  }

  function publicCardCopy(raw) {
    try {
      const request = JSON.parse(raw);
      if (typeof request.card !== 'string' || typeof request.source !== 'string' ||
          request.kind !== 'whole' || Object.hasOwn(request, 'selection') || Object.hasOwn(request, 'fragment'))
        throw Error('Preview only supports whole public fixture cards; native component-copy tests verify selection privacy');
      if (request.card && !find(request.card)) throw Error('卡片不存在');
      // PublicCardPrivacy.clipboard returns plain text. wholeText preserves authored text
      // nodes and BR newlines; it does not add visual paragraph spacing like innerText.
      const html = /^\s*(?:<!doctype\s+html\b|<html\b)/i.test(request.source) ? request.source :
        window.marked.parse(request.source, {gfm:true, breaks:true});
      const body = new DOMParser().parseFromString(html, 'text/html').body;
      if (body.querySelector('card-private,[data-card-privacy],[data-card-private]'))
        throw Error('Preview copy accepts synthetic public cards only');
      body.querySelectorAll('script,style,template,[hidden],[aria-hidden="true"]').forEach(node => node.remove());
      function wholeText(node) {
        if (node.nodeType === Node.TEXT_NODE) return node.textContent;
        if (node.nodeType !== Node.ELEMENT_NODE) return '';
        if (node.tagName === 'BR') return '\n';
        return Array.from(node.childNodes, wholeText).join('');
      }
      for (const table of Array.from(body.querySelectorAll('table')).reverse()) {
        const cellText = node => wholeText(node).replace(/[\t\r\n]+/g, ' ').trim();
        const lines = [];
        const caption = Array.from(table.children).find(node => node.tagName === 'CAPTION');
        if (caption) lines.push(cellText(caption));
        for (const row of table.querySelectorAll('tr')) {
          if (row.closest('table') !== table) continue;
          lines.push(Array.from(row.children).filter(node => ['TH', 'TD'].includes(node.tagName)).map(cellText).join('\t'));
        }
        table.replaceWith(document.createTextNode('\n' + lines.join('\n') + '\n'));
      }
      return JSON.stringify({text:wholeText(body).trim()});
    } catch (error) { return JSON.stringify({error:error.message}); }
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
    canShareCard: reference => Boolean(find(reference)),
    publicCardCopy,
    cardWriteScope: () => scope,
    cardEditorSnapshot: id => {
      const card = find(id)?.card;
      return card?.id === id ? JSON.stringify(snapshot(card)) : '';
    },
    listTrashedCards: () => JSON.stringify(Object.entries(state.trash).map(([trashId, {card, deletedAt}]) => ({
      id:card.id, trashId, path:card.path, deletedAt,
    }))),
    deleteCardFolder: raw => {
      let request;
      try { request = JSON.parse(raw); } catch { return JSON.stringify({status:'invalid'}); }
      if (!request || !/^[0-9a-f-]{36}$/.test(request.operationId ?? '')) return JSON.stringify({status:'invalid'});
      if (request.scope !== scope) return JSON.stringify({status:'scope_changed'});
      const previous = state.receipts[request.operationId];
      if (previous) return previous.raw === raw ? previous.reply : JSON.stringify({status:'operation_conflict'});
      const mode = window.__folderDelete?.mode ?? '';
      if (mode === 'fail') throw new Error('folder delete receipt lost');
      const folder = typeof request.folder === 'string' ? cleanName(request.folder) : null;
      if (!folder) return JSON.stringify({status:'invalid'});
      const entries = catalog().filter(({card}) => card.path === folder || card.path.startsWith(folder + '/'));
      let reply;
      if (mode === 'locked') reply = JSON.stringify({status:'locked', folder});
      else if (request.editing && entries.some(({card}) => card.path === request.editing))
        reply = JSON.stringify({status:'editing', folder, path:request.editing});
      else if (entries.some(({card}) => card.locked === true || program(card.id) || program(card.path)))
        reply = JSON.stringify({status:'locked', folder});
      else {
        const trashIds = [];
        for (const {key, card} of entries) {
          const trashId = crypto.randomUUID();
          state.trash[trashId] = {card, deletedAt:Date.now()};
          delete state.cards[key];
          trashIds.push(trashId);
        }
        reply = JSON.stringify({status:'deleted-folder', folder, count:trashIds.length, trashIds});
      }
      state.receipts[request.operationId] = {raw, reply};
      localStorage.setItem(key, JSON.stringify({...state,
        cards:Object.fromEntries(catalog().filter(({card}) => card.locked !== true).map(({key, card}) => [key, card])),
      }));
      return reply;
    },
    undoCard: raw => {
      let request;
      try { request = JSON.parse(raw); } catch { return JSON.stringify(receipt('invalid')); }
      if (!request || typeof request.cardId !== 'string' || typeof request.revision !== 'string') return JSON.stringify(receipt('invalid'));
      if (request.scope && request.scope !== scope) return JSON.stringify(receipt('scope_changed'));
      const entry = find(request.cardId);
      if (!entry || entry.card.id !== request.cardId || entry.card.locked === true) return JSON.stringify(receipt('not_found'));
      if (revision(entry.card) !== request.revision) return JSON.stringify(receipt('version_conflict'));
      if (typeof request.content !== 'string') return JSON.stringify(receipt('not_found'));
      entry.card.text = request.content;
      const reply = JSON.stringify(receipt('saved', entry.card));
      localStorage.setItem(key, JSON.stringify({...state,
        cards:Object.fromEntries(catalog().filter(({card}) => card.locked !== true).map(({key, card}) => [key, card])),
      }));
      return reply;
    },
    submitCardWrite: raw => {
      let request;
      try { request = JSON.parse(raw); } catch { return JSON.stringify(receipt('invalid')); }
      if (!request || !/^[0-9a-f-]{36}$/.test(request.operationId ?? '')) return JSON.stringify(receipt('invalid'));
      if (request.scope !== scope) return JSON.stringify(receipt('scope_changed'));
      const previous = state.receipts[request.operationId];
      if (previous) return previous.raw === raw ? previous.reply : JSON.stringify(receipt('operation_conflict'));
      const reply = JSON.stringify(apply(request));
      state.receipts[request.operationId] = {raw, reply};
      localStorage.setItem(key, JSON.stringify({...state,
        cards:Object.fromEntries(catalog().filter(({card}) => card.locked !== true).map(({key, card}) => [key, card])),
      }));
      return reply;
    },
    renameCard: raw => {
      let request;
      try { request = JSON.parse(raw); } catch { return JSON.stringify(receipt('invalid')); }
      if (!request || !/^[0-9a-f-]{36}$/.test(request.operationId ?? '')) return JSON.stringify(receipt('invalid'));
      if (request.scope !== scope) return JSON.stringify(receipt('scope_changed'));
      const previous = state.receipts[request.operationId];
      if (previous) return previous.raw === raw ? previous.reply : JSON.stringify(receipt('operation_conflict'));
      const reply = JSON.stringify(applyRename(request));
      state.receipts[request.operationId] = {raw, reply};
      localStorage.setItem(key, JSON.stringify({...state,
        cards:Object.fromEntries(catalog().filter(({card}) => card.locked !== true).map(({key, card}) => [key, card])),
      }));
      return reply;
    },
  });
}
