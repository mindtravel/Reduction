export const LEDGER_CARD = '/task-ledger';

export function applyCardPresentation(doc, name) {
  if (/^Reduction\/公众号文章\/(原文|CARD|模板)(\/|$)/.test(name)) doc.documentElement.dataset.cardTemplate = 'wechat';
  if (name === LEDGER_CARD) doc.documentElement.dataset.cardKind = 'ledger';
}
