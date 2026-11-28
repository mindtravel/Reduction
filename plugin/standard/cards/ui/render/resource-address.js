// CARD resource identity. Call only for resource attributes, never for visible source text.
const id = /^(?:[0-9a-f]{32}|m[0-9a-f]{12}\.[a-z0-9]{2,5})$/;
const hosts = new Set(['localhost', '127.0.0.1', '[::1]', 'appassets.androidplatform.net']);
export function attachmentId(address) {
  if (typeof address !== 'string') return null;
  const cleaned = address.replace(/^[\x00-\x20]+|[\x00-\x20]+$/g, '').replace(/[\t\r\n]/g, '');
  try {
    if (/^media:/i.test(cleaned)) {
      const value = decodeURIComponent(cleaned.slice(6));
      return id.test(value) ? value : null;
    }
    const url = new URL(cleaned, 'http://localhost/');
    if (!['http:', 'https:'].includes(url.protocol) || !hosts.has(url.hostname.toLowerCase())) return null;
    const path = decodeURIComponent(url.pathname);
    if (!path.startsWith('/card-media/')) return null;
    const value = path.slice(12).replace(/^file\//, '');
    return id.test(value) ? value : null;
  } catch { return null; }
}
