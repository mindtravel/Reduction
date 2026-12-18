// Owns how a stored card version is rendered into reading views, including PDF/slide/image
// mounting and the external-change notice; never edits drafts or keeps its own card text or version.
import { state, LEDGER_CARD } from '../../core/state.js';
import * as ui from '../../ui/ui.js';
import { setLedgerView } from '../agents/activity.js';
import { mountHtml } from '../../components/html/index.js';
import { callBridge } from '../../core/bridge.js';
import { bindSuggestions } from './suggestions.js';
import { compareCardHtml } from './html-fields.js';
import { storeTranslationParts } from './multilingual-pdf/pdf-translation-storage.js';
import { mountCardPdfs } from './multilingual-pdf/pdf-inline-reader.js';
import { hasPrivateHtml } from '../../../plugins/card/privacy.js';
import { existingPdfAttachments } from './multilingual-pdf/pdf-card-protocol.js';
import { openMultilingualPdfDialog } from './multilingual-pdf/multilingual-pdf-dialog.js';
import { settleAttachments } from './attachment-insertion.js';
import { cardSnapshot, currentCardWriteScope, fetchCardSnapshot, forgetCardSnapshot, forgetCardWrite, needsCardDisplay, pendingCardWrite, rememberCardSnapshot, runCardWrite, undoCardChange, cardChangeSourceText } from './card-write.js';
import { cardWriteSucceeded } from './card-write-contract.js';
import { showBlockComparison } from './card-conflict.js';
import { createBlockNotice } from './card-block-notice.js';
import { cardBlockTable, replaceCardBlockAt } from './card-block-html.js';

export function createCardReading({
  pageMode, planCard, editor, livePane, sourcePane, presentCard, suggestionsButton,
  getHtmlEditor, cardPath, storedCardText, createCardEditor, editing, editCard, recordInput,
  autoSave, hasUnsavedCardDraft, draftKey, refreshOpenCard, refreshWorkspace, renderPlan,
  setTitle, exists, bindFileDrop, browseAdjacentCard, openTaskOriginalLink, openReference,
  bindCardPointer, closeWorkspace, workspaceIsOpen, showBlockStamps,
}) {
  function refreshWindow(name, target) {
    if (name === LEDGER_CARD && document.getElementById('openTasks')) {
      window.dispatchEvent(new CustomEvent('mount-staff-directory',{detail:target}));
      return;
    }
    if (name === planCard) { renderPlan(target); return; }
    let snapshot = cardSnapshot(name);
    if (!snapshot || snapshot.stale || needsCardDisplay(name)) snapshot = fetchCardSnapshot(name, {display: true});
    const text = snapshot?.display ?? snapshot?.content ?? '';
    if (target.cardSource === text) return;
    target.cardSource = text;
    const previous = target.querySelector('iframe')?.contentDocument?.scrollingElement?.scrollTop || 0;
    mountHtml(target, text, doc => {
      if (doc.scrollingElement) doc.scrollingElement.scrollTop = previous;
      bindCardPointer(doc, name, target);
      mountCardPdfs(doc,{host:target});
      doc.addEventListener('click', event => {
        const link=event.target.closest('a');
        if (!link) return;
        event.preventDefault();
        if (openTaskOriginalLink(event,link.getAttribute('href')) && event.isTrusted) closeWorkspace();
      });
    }, name);
  }

  function renderOpenCard(options = {}) {
    setTitle(state.cardName);
    if (state.cardName === LEDGER_CARD && setLedgerView(ui.cardPaneActive())) return;
    if (state.cardName === planCard) {
      renderPlan();
      return;
    }
    ui.els.cardPlan.classList.add('hidden');
    ui.els.cardBody.classList.remove('hidden');
    // The phone shows asset placeholders; editing still opens the raw card source.
    const text = String(storedCardText(state.cardName)).trim();
    const frame = ui.els.cardBody.querySelector('iframe');
    if (!frame?.boundForEditing && frame?.contentDocument && frame.cardName === state.cardName && frame.cardSource === text) {
      frame.cardRawSource = cardSnapshot(state.cardName)?.content ?? frame.cardRawSource ?? '';
      frame.contentDocument.dispatchEvent(new Event('card-suggestions-changed'));
      return;
    }
    clearEditNotice();
    const external = options.external && frame?.cardName === state.cardName &&
      typeof frame.cardSource === 'string' && frame.cardSource !== text
      ? {cardId: state.cardName, previous: frame.cardRawSource, shown: frame.cardSource,
         revision: cardSnapshot(state.cardName)?.revision} : null;
    const editor = createCardEditor(text);
    renderHtmlCard(ui.els.cardBody, editor.html, undefined, text, editor, options.pdfComparison, external);

    const mounted = ui.els.cardBody.querySelector('iframe');
    if (mounted) {
      mounted.preparedEditor = editor;
      mounted.cardName = state.cardName;
      mounted.cardSource = text;
      mounted.cardRawSource = cardSnapshot(state.cardName)?.content ?? '';
    }
    ui.els.cardBody.scrollTop = 0;
  }

  function launchPdf(groupId, attachment, page) {
    if (pageMode.state === 'source') return;
    const editableCard = () => {
      const card = state.cards.find(item => item.id === state.cardName);
      return pageMode.state === 'new' || (card && !card.locked);
    };
    const writable = editableCard();
    if (writable && !editing()) editCard();
    const name = state.cardName;
    const draftName = pageMode.state === 'new' && ui.els.cardNameInput.value.trim();
    const readSource = () => editing() ? sourcePane.value : storedCardText(name);
    const parse = () => new DOMParser().parseFromString(readSource(), 'text/html');
    const find = doc => [...doc.querySelectorAll('section[data-pdf-group]')].find(el => el.dataset.pdfGroup === groupId);
    const doc = parse();
    let group = groupId && find(doc);
    if (groupId && !group) return;
    let saved = group?.outerHTML;
    if (!group) {
      group = doc.createElement('section');
      groupId = group.dataset.pdfGroup = crypto.randomUUID();
    }
    openMultilingualPdfDialog(group, attachment, page, writable && editing() ? next => {
      if (!editing() || !editableCard() || (state.cardName !== name && cardPath() !== draftName))
        throw Error('卡片已切换或锁定，请重新打开');
      const current = parse();
      const previous = find(current);
      if (previous?.outerHTML !== saved) throw Error('组件已有其他修改，请重新打开');
      if (previous) previous.replaceWith(next.cloneNode(true));
      else current.body.append(next.cloneNode(true));
      saved = next.outerHTML;
      sourcePane.value = '<!doctype html>\n' + current.documentElement.outerHTML;
      recordInput();
    } : null, existingPdfAttachments(doc));
  }

  function mountReadingBlocks(doc, target, pdfComparison) {
    const name = state.cardName;
    const writable = () => {
      const card = state.cards.find(item => item.id === state.cardName);
      return pageMode.state === 'new' || (card && !card.locked && pageMode.state !== 'source');
    };
    if(doc.querySelector('section[data-slides]')){
      const active=()=>state.cardName===name && doc.defaultView?.frameElement?.isConnected;
      void import('./slide-viewer.js').then(({mountSlides})=>{
        if(!active())return;
        mountSlides(doc,{
          canShare:()=>{
            if(!active()||!name||!callBridge('canShareCard',name))return false;
            const live=cardSnapshot(name) ?? fetchCardSnapshot(name);
            return !!live&&!hasPrivateHtml(live.content)&&(!editing()||!hasPrivateHtml(sourcePane.value));
          },
          save:writable()?change=>{
            if(!active()||!writable())throw Error('卡片已切换或锁定');
            if(!editing())editCard();
            if(!editing()||!active())throw Error('卡片已有变化，请重新选择');
            if(name){
              const snapshot=fetchCardSnapshot(name);
              if(!snapshot||snapshot.scope!==editor.base.scope||snapshot.revision!==editor.base.revision)
                throw Error('版本已变化，输入已保留');
            }
            getHtmlEditor().updateReadOnlyBlock(change);
          }:null,
        });
      });
    }
    mountCardPdfs(doc, {
      host: target,
      comparison: pdfComparison,
      editNotes: launchPdf,
      save: writable() ? ({group, reference, index}, ref, details, pages) => {
        const containerIn = source => group
          ? [...source.querySelectorAll('section[data-pdf-group]')].find(el => el.dataset.pdfGroup === group)
          : [...source.querySelectorAll('img[data-asset]')].filter(el => el.dataset.asset?.slice(2) === reference)[index]?.parentElement;
        const checkContainer = container => {
          if (!container || (group && ![...container.querySelectorAll('a[data-asset]')].some(a => a.dataset.asset?.slice(2) === ref)))
            throw Error('原 PDF 已从卡片移除');
        };
        const buildContent = base => {
          const source = new DOMParser().parseFromString(base, 'text/html');
          const container = containerIn(source);
          checkContainer(container);
          if ([...container.children].some(el => el.dataset.pdfTranslation === ref)) return null;
          const translated = base.length + details.outerHTML.length > 55000
            ? storeTranslationParts(source, ref, pages) : source.importNode(details, true);
          container.append(translated);
          return '<!doctype html>\n' + source.documentElement.outerHTML;
        };
        const keepTranslation = message => { ui.toast(message); return false; };
        const editingWithDraft = () => pageMode.state === 'edit' && state.cardName === name && hasUnsavedCardDraft();
        if (editingWithDraft())
          return keepTranslation('卡片正在编辑且有未保存稿，译文已保留，稍后再试');
        if (pageMode.state === 'new' && state.cardName === name) {
          const current = new DOMParser().parseFromString(sourcePane.value, 'text/html');
          const existing = containerIn(current);
          checkContainer(existing);
          if ([...existing.children].some(el => el.dataset.pdfTranslation === ref)) return true;
          getHtmlEditor().updateReadOnlyBlock(source => {
            const container = containerIn(source);
            checkContainer(container);
            const translated = source.documentElement.outerHTML.length + details.outerHTML.length > 55000
              ? storeTranslationParts(source, ref, pages) : details;
            container.append(source.importNode(translated, true));
          });
          autoSave();
          if (localStorage.getItem(draftKey())) throw Error('译文已保存在本机草稿，请核对卡片保存状态');
          return true;
        }
        const card = state.cards.find(item => item.id === name);
        if (!card || card.locked) return keepTranslation('卡片已切换或锁定，译文已保留');
        const key = 'pdf-translation:' + name + ':' + ref;
        const commit = (result, snapshot) => {
          const saved = result.request?.content;
          const scope = result.request?.scope ?? snapshot?.scope;
          const path = result.path ?? snapshot?.path ?? cardPath(name);
          if (typeof saved !== 'string' || !result.cardId || !result.revision || !scope) {
            forgetCardSnapshot(name);
            return false;
          }
          rememberCardSnapshot({cardId:name, path, revision:result.revision, scope, content:saved, presented:false});
          settleAttachments([saved], result.attachmentIds ?? [], scope);
          if (state.cardName === name && pageMode.state === 'edit' && !hasUnsavedCardDraft()) refreshOpenCard();
          return true;
        };
        const pending = pendingCardWrite(key);
        let snapshot = null, content = '', result;
        if (pending) {
          content = pending.content;
          result = runCardWrite(key, null, pending.scope);
        } else {
          snapshot = fetchCardSnapshot(name);
          if (!snapshot) return keepTranslation('暂时读不到卡片版本，译文已保留，稍后再试');
          try { content = buildContent(snapshot.content); }
          catch { return keepTranslation('原 PDF 已从卡片移除，译文未写入'); }
          if (content === null) return true;
          result = runCardWrite(key, {action:'save', cardId:name, revision:snapshot.revision, content}, snapshot.scope);
        }
        if (result.status === 'version_conflict') {
          forgetCardWrite(key, result.request);
          if (editingWithDraft()) return keepTranslation('卡片正在编辑且有未保存稿，译文已保留，稍后再试');
          snapshot = fetchCardSnapshot(name);
          if (!snapshot) return keepTranslation('暂时读不到卡片版本，译文已保留，稍后再试');
          try { content = buildContent(snapshot.content); }
          catch { return keepTranslation('原 PDF 已从卡片移除，译文未写入'); }
          if (content === null) return true;
          result = runCardWrite(key, {action:'save', cardId:name, revision:snapshot.revision, content}, snapshot.scope);
        }
        if (result.status === 'unavailable' || result.status === 'pending' || result.status === 'storage_error' || result.status === 'scope_changed')
          return keepTranslation('译文暂未写入卡片，已保留，稍后再试');
        if (!cardWriteSucceeded('save', result.status)) {
          forgetCardWrite(key, result.request);
          return keepTranslation('卡片版本或位置已变化，译文未写入，请稍后再试');
        }
        forgetCardWrite(key, result.request);
        if (!commit(result, snapshot)) return keepTranslation('译文暂未写入卡片，已保留，稍后再试');
        return true;
      } : null
    });
  }

  let editNoticeCleanup = null;

  function clearEditNotice() {
    const dispose = editNoticeCleanup;
    editNoticeCleanup = null;
    if (dispose) dispose();
  }

  function changedTopLevelBlocks(from, to) {
    const oldBlocks = [...new DOMParser().parseFromString(from, 'text/html').body.children];
    const newBlocks = [...new DOMParser().parseFromString(to, 'text/html').body.children];
    if (!oldBlocks.length || !newBlocks.length) return [];
    const signature = node => {
      let target = node;
      if (target.matches?.('.text-table-scroll,.card-copy-wrap')) {
        const inner = [...target.children].find(child => !child.matches?.('button,[data-card-copy]'));
        if (inner) target = inner;
      }
      const copy = target.cloneNode(true);
      copy.querySelectorAll('[data-card-copy],button,.card-copy,.card-source-head,.card-text-format,.card-margin-notes,.card-privacy-control').forEach(el => el.remove());
      return copy.localName + '|' + (copy.textContent || '').replace(/\s+/gu, ' ').trim();
    };
    if (oldBlocks.length === newBlocks.length) {
      const changed = [];
      for (let i = 0; i < oldBlocks.length; i++) if (signature(oldBlocks[i]) !== signature(newBlocks[i])) changed.push(i);
      return changed;
    }
    let prefix = 0;
    while (prefix < oldBlocks.length && prefix < newBlocks.length && signature(oldBlocks[prefix]) === signature(newBlocks[prefix])) prefix++;
    let suffix = 0;
    while (suffix < oldBlocks.length - prefix && suffix < newBlocks.length - prefix &&
      signature(oldBlocks[oldBlocks.length - 1 - suffix]) === signature(newBlocks[newBlocks.length - 1 - suffix])) suffix++;
    return Array.from({length: newBlocks.length - prefix - suffix}, (_, i) => prefix + i);
  }

  function showExternalChangeNotice(doc, cardId, previous, revision, shown = previous) {
    clearEditNotice();
    const currentRaw = cardSnapshot(cardId)?.content ?? doc.documentElement.outerHTML;
    const previousRaw = previous ?? shown ?? '';
    const beforeTable = cardBlockTable(previousRaw), afterTable = cardBlockTable(currentRaw);
    const changed = beforeTable.ok && afterTable.ok
      ? changedTopLevelBlocks(previousRaw, currentRaw)
      : changedTopLevelBlocks(shown, doc.documentElement.outerHTML);
    const elements = changed.map(index => doc.body.children[index]).filter(Boolean);
    if (!elements.length) return;
    for (const element of elements) element.classList.add('card-edit-just-changed');
    const applyReadingUndo = (content) => {
      const result = undoCardChange(cardId, revision, content);
      if (result.status !== 'saved') {
        ui.toast(result.status === 'version_conflict' ? '卡片已变化，未覆盖最新改动' : '撤销未完成，请重试');
        return false;
      }
      clearEditNotice();
      const scope = cardSnapshot(cardId)?.scope || currentCardWriteScope();
      if (result.cardId && result.revision && scope)
        rememberCardSnapshot({cardId: result.cardId, path: result.path ?? cardPath(cardId),
          revision: result.revision, scope, content});
      else forgetCardSnapshot(cardId);
      if (state.cardName === cardId && pageMode.state === 'read') renderOpenCard();
      if (workspaceIsOpen()) refreshWorkspace(new Set([cardId]));
      return true;
    };
    const first = elements[0];
    const button = doc.createElement('button');
    button.type = 'button';
    button.className = 'card-privacy-control card-edit-undo';
    button.textContent = '撤销';
    const place = () => {
      const rect = first.getBoundingClientRect();
      const width = doc.documentElement.clientWidth || 600;
      button.style.top = Math.max(4, rect.top) + 'px';
      button.style.left = Math.max(4, Math.min(rect.right - 48, width - 64)) + 'px';
    };
    place();
    doc.body.append(button);
    doc.defaultView?.addEventListener('scroll', place, true);
    const notice = createBlockNotice({
      doc, onDiff: showBlockComparison,
      onRevert: entry => {
        const latest = cardSnapshot(cardId);
        if (!latest) { ui.toast('暂时读不到这张卡片，请稍后再试'); return; }
        const restored = replaceCardBlockAt(latest.content, entry.index, entry.beforeHtml);
        applyReadingUndo(restored);
      },
    });
    if (beforeTable.ok && afterTable.ok) {
      notice.addMerged(changed.map(index => {
        const before = beforeTable.blocks[index]?.html ?? null;
        const after = afterTable.blocks[index]?.html ?? null;
        const target = doc.body.children[index] ?? null;
        return {
          id: 'reading-' + index + '-' + Date.now(), index, target,
          anchorPreview: target ?? doc.body.children[Math.max(0, index - 1)] ?? null,
          kind: before == null ? 'add' : after == null ? 'delete' : 'modify',
          beforeHtml: before, afterHtml: after, at: Date.now(),
          sourceLabel: cardChangeSourceText(cardSnapshot(cardId)?.source),
        };
      }));
    }
    const dispose = () => {
      doc.defaultView?.removeEventListener('scroll', place, true);
      for (const element of elements) element.classList.remove('card-edit-just-changed');
      notice.clear();
      button.remove();
    };
    editNoticeCleanup = dispose;
    button.onclick = () => applyReadingUndo(previousRaw || previous);
  }

  function renderHtmlCard(target, text, pictureIndex, authored, preparedEditor, pdfComparison, external = null) {
    const card = state.cardName;
    if (target === ui.els.cardBody) {
      presentCard.onclick = () => {
        const dialog = document.createElement('dialog');
        dialog.setAttribute('aria-label', '逐页演示');
        const frame = document.createElement('iframe');
        frame.title = '演示内容';
        frame.style.cssText = 'display:block;width:85vw;height:75vh;border:0';
        frame.onload = () => frame.contentWindow.showOverlayCard(state.cardName, text, true);
        frame.src = 'card-render.html';
        dialog.append(frame);
        for (const [label, direction] of [['上一页', -1], ['下一页', 1], ['关闭', 0]]) {
          const button = document.createElement('button');
          button.textContent = label;
          button.onclick = () => direction ? frame.contentWindow.turnCardPage?.(direction) : dialog.close();
          dialog.append(button);
        }
        dialog.onclose = () => dialog.remove();
        document.body.append(dialog);
        dialog.showModal();
      };
    }
    const positionKey = state.cardName && 'reduction.cardScroll.' + state.cardName;
    const pane = target === ui.els.cardBody ? livePane : target;
    ui.els.cardBody.querySelector(':scope > .card-margin-notes')?.remove();
    mountHtml(pane, text, doc => {
      preparedEditor?.bindCopies(doc);
      if (target === ui.els.cardBody && pageMode.state === 'read') {
        bindSuggestions(doc, state.cardName, suggestionsButton);
        showBlockStamps?.(doc, cardSnapshot(card)?.stamps);
      }
      bindFileDrop(doc);
      doc.addEventListener('keydown', event => {
        if (event.altKey && !event.ctrlKey && !event.metaKey && !event.shiftKey &&
            (event.key === 'ArrowUp' || event.key === 'ArrowDown')) {
          event.preventDefault();
          doc.scrollingElement.scrollBy({top:event.key === 'ArrowDown' ? 1 : -1, behavior:'instant'});
        } else browseAdjacentCard(event);
      });
      mountReadingBlocks(doc,pane,pdfComparison);
      if (target === ui.els.cardBody) {
        bindCardPointer(doc, card, target);
        if (external && external.cardId === card)
          showExternalChangeNotice(doc, card, external.previous, external.revision, external.shown);
      }
      doc.defaultView.frameElement.cardReady = true;
      doc.addEventListener('click', event => {
        const pdfLink = event.target.closest('section[data-pdf-group] a[data-asset]');
        if (pdfLink) {
          event.preventDefault();
          if (event.isTrusted) launchPdf(pdfLink.closest('section').dataset.pdfGroup, pdfLink.dataset.asset?.slice(2), Number(pdfLink.dataset.page) || 1);
          return;
        }
        const link = event.target.closest('a');
        if (link) {
          event.preventDefault();
          const ref=link.getAttribute('href') || '';
          if(openTaskOriginalLink(event,ref)) return;
          if(ref.startsWith('#card=')){
            if(event.isTrusted)openReference(ref);
            return;
          }
          if (link.hasAttribute('data-path')) {
            if (event.isTrusted && !callBridge('revealCardPath', link.dataset.path)) window.alert('此设备无法定位该路径');
            return;
          }
          if (link.hasAttribute('data-asset')) {
            if (event.isTrusted) {
              ui.toast('选择「ZIP」可取回这张卡的原件');
              const menu = document.getElementById('cardExport');
              menu.focus();
              try { menu.showPicker?.(); } catch { /* Keyboard users can open the focused select. */ }
            }
            return;
          }
          if (event.isTrusted && /^https?:\/\//i.test(link.getAttribute('href') || '')) window.open(link.href, '_blank', 'noopener,noreferrer');
        } else if (event.target.closest('audio,video,img')) return;
        else if (editing() || target === livePane || pageMode.state === 'source') return;
        else if (!doc.getSelection()?.toString()) {
          const heading = event.target.closest('h1,h2,h3,h4,h5,h6');
          const field = event.target.closest('[data-reduction-field]');
          if (field || !heading) {
            const caret = doc.caretRangeFromPoint(event.clientX, event.clientY);
            editCard();
            if (editing() && field?.isContentEditable && caret && field.contains(caret.startContainer)) {
              field.focus({preventScroll:true});
              const selection = doc.getSelection();
              selection.removeAllRanges(); selection.addRange(caret);
            }
            return;
          }
          editCard({
            index: [...doc.querySelectorAll(heading.localName)].indexOf(heading),
            tag: heading.localName, text: heading.textContent,
            screenTop: doc.defaultView.frameElement.getBoundingClientRect().top + heading.getBoundingClientRect().top
          });
        }
      });
      if (target === livePane) {
        // Attachment dimensions arrive after iframe load. Keep the requested viewport
        // instead of letting Chromium anchor it to a paragraph below a loading image.
        doc.documentElement.style.overflowAnchor = 'none';
        getHtmlEditor().bind(doc);
        doc.defaultView.frameElement.boundForEditing = true;
        if (pictureIndex && typeof pictureIndex === "object") {
          if (pictureIndex.left === undefined) doc.defaultView.focus();
          doc.scrollingElement.scrollLeft = pictureIndex.left || 0;
          doc.scrollingElement.scrollTop = pictureIndex.scroll;
        } else if (pictureIndex !== undefined) {
          const picture = doc.querySelector('[data-card-picture="' + pictureIndex + '"]');
          picture?.scrollIntoView({block:'nearest'});
          picture?.dispatchEvent(new MouseEvent('click',{bubbles:true}));
        }
      }
      if (positionKey) {
        const viewport = doc.scrollingElement;
        const visible = () => doc.defaultView?.frameElement?.getClientRects().length &&
          target.offsetHeight && (editing() || pageMode.state === 'read');
        const stored = Number(localStorage.getItem(positionKey)) || 0;
        const top = pictureIndex?.scroll ?? stored;
        let restoring = pictureIndex === undefined || typeof pictureIndex === 'object';
        const heading = pictureIndex?.heading;
        const anchor = heading && doc.querySelectorAll(heading.tag)[heading.index];
        const anchored = anchor && anchor.textContent === heading.text;
        let restoredTop = viewport.scrollTop;
        const restore = () => {
          if (!restoring || !visible()) return;
          if (anchored) {
            const frameTop = doc.defaultView.frameElement.getBoundingClientRect().top;
            viewport.scrollTop += frameTop + anchor.getBoundingClientRect().top - heading.screenTop;
          } else viewport.scrollTop = top;
          restoredTop = viewport.scrollTop;
        };
        const finish = () => { restoring = false; observer.disconnect(); };
        const observer = new ResizeObserver(restore);
        if (restoring) {
          doc.documentElement.style.overflowAnchor = 'none';
          observer.observe(doc.body);
          observer.observe(doc.documentElement);
          restore();
          for (const event of ['wheel','touchstart','pointerdown','keydown']) {
            doc.addEventListener(event, finish, {once:true, capture:true, passive:true});
          }
        }
        doc.addEventListener('scroll', () => {
          if (restoring && viewport.scrollTop !== restoredTop) finish();
          if (visible() && (!restoring || anchored || viewport.scrollTop === top))
            localStorage.setItem(positionKey, String(viewport.scrollTop));
        }, {passive:true});
        doc.defaultView.addEventListener('pagehide', finish, {once:true});
      }
      if (target === ui.els.cardBody && typeof authored === 'string') {
        const comparison = compareCardHtml(authored, doc.body);
        if (!comparison.equal) {
          try {
            callBridge('cardEditDiagnostic', JSON.stringify({event:'card.open.diverged', data:{
              screenLength: comparison.screenLength,
              savedLength: comparison.savedLength,
              blockCount: comparison.blockCount,
              firstDifferentBlock: comparison.firstDifferentBlock,
            }}));
          } catch { /* Diagnostics never interrupt reading. */ }
        }
      }
    }, card, {readCopy: () => ({
      card, source: state.cardName === card && editing() ? sourcePane.value : authored ?? text
    })});
  }

  return {refreshWindow, renderOpenCard, clearEditNotice, renderHtmlCard};
}
