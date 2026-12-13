// A transport receipt can establish connectivity. A pairing or grant cannot.
export function connectionState(state, receipt, requiresReceipt) {
  if (!requiresReceipt || !['connected', 'account-connected'].includes(state)) return state;
  return Number.isFinite(receipt?.checkedAt) && receipt.validForMs > 0 ? state : 'checking';
}

export function deviceStatus(entry) {
  const label = entry?.querySelector('[data-device-status]');
  return text => {
    if (label && label.textContent !== text) label.textContent = text;
  };
}
