function compactUrl(href) {
  try {
    const url = new URL(href);
    const host = url.hostname.replace(/^www\./i, '');
    const first = url.pathname.split('/').filter(Boolean)[0];
    const label = first ? host + '/' + first : host;
    return label.length > 34 ? label.slice(0, 33) + '…' : label;
  } catch {
    return href;
  }
}

export function formatChatLinks(bubble) {
  for (const anchor of bubble.querySelectorAll('a[href]')) {
    const href = anchor.getAttribute('href');
    const label = anchor.textContent.trim();
    if (!anchor.childElementCount && (/^https?:\/\//i.test(label) || label === href)) anchor.textContent = compactUrl(href);
    anchor.target = '_blank';
    anchor.rel = 'noopener noreferrer';
    anchor.title = href;
  }
}
