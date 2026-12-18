// A free web page runs as written, so it is kept away from the app: an opaque origin with
// scripts and nothing else. The host adds the page's own no-network policy as a response header.
export const SOURCE_HTML_SANDBOX = 'allow-scripts';

// The page's policy cannot stop it from navigating its own frame, which would be a way out to
// the network. A shell between the app and the page can: its frame-src admits this file only.
export const shellPolicy = (url, nonce) =>
  "default-src 'none'; frame-src " + url + "; script-src 'nonce-" + nonce + "'; style-src 'unsafe-inline'";

function shell(url) {
  const nonce = crypto.randomUUID();
  const relay = 'const page=document.querySelector("iframe");' +
    'addEventListener("message",event=>{const href=event.data&&event.data.reductionSourceLink;' +
    'if(event.source===page.contentWindow&&typeof href==="string")parent.postMessage({reductionSourceLink:href},"*");});' +
    'document.addEventListener("securitypolicyviolation",event=>{if(event.effectiveDirective!=="frame-src")return;' +
    'page.remove();document.body.textContent="这个网页试图跳转到别处，已拦截。重新打开文件可继续阅读。";});';
  return '<!doctype html><meta charset="utf-8">' +
    '<meta http-equiv="Content-Security-Policy" content="' + shellPolicy(url, nonce) + '">' +
    '<style>html,body{height:100%;margin:0}iframe{display:block;width:100%;height:100%;border:0}</style>' +
    '<iframe sandbox="' + SOURCE_HTML_SANDBOX + '" src="' + url + '"></iframe>' +
    '<script nonce="' + nonce + '">' + relay + '</script>';
}

function mountSourceHtml(target, source) {
  if (!/^[0-9a-f]{32}$/.test(source.ticket || '')) {
    target.textContent = '此设备无法打开网页。';
    return undefined;
  }
  const frame = document.createElement('iframe');
  frame.className = 'card-html-frame source-html';
  frame.title = source.name;
  frame.setAttribute('sandbox', SOURCE_HTML_SANDBOX);
  frame.srcdoc = shell(location.origin + '/card-source/html/' + source.ticket);
  // The page may ask for any address, so only the web opens, and only on a click the user just
  // made inside the page: opening the file is a click too, but it leaves the focus outside.
  const openLink = event => {
    const href = event.source === frame.contentWindow ? event.data?.reductionSourceLink : null;
    if (typeof href !== 'string' || !/^https?:\/\//i.test(href)) return;
    if (document.activeElement !== frame || !navigator.userActivation?.isActive) return;
    window.open(href, '_blank', 'noopener,noreferrer');
  };
  window.addEventListener('message', openLink);
  target.replaceChildren(frame);
  // Removing the frame is what frees a page that can be tens of megabytes.
  return () => { window.removeEventListener('message', openLink); frame.remove(); };
}

export default {
  id: 'source-html', label: '网页', formats: ['html'], priority: 0,
  mount: mountSourceHtml,
};
