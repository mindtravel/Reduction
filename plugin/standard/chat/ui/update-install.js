const blockers = new Set();

// Each live editor owns its unsaved contents. Installation may inspect, never submit them.
export function registerUpdateBlocker(readReason) {
  blockers.add(readReason);
  return () => blockers.delete(readReason);
}

export function prepareUpdateInstall({ attachments = [], loading = false, saveDraft }) {
  for (const readReason of blockers) {
    try { const reason = readReason(); if (reason) return reason; }
    catch (_) { return '未保存内容的状态无法确认，请稍后再点安装更新'; }
  }
  if (loading || attachments.length) return '请先发送或移除输入框中的附件，再安装更新';
  try { saveDraft(); }
  catch (_) { return '文字草稿暂时无法保存，请稍后再点安装更新'; }
  return null;
}
