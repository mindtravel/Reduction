// BEGIN GENERATED CARD RESOURCE IDENTITY
export const attachmentIdPattern = "[0-9a-f]{32}|m[0-9a-f]{12}\\.[a-z0-9]{2,5}";
export const attachmentIdExpression = new RegExp("^(?:" + attachmentIdPattern + ")$");
export const resourceHosts = new Set(["localhost","127.0.0.1","[::1]","appassets.androidplatform.net"]);
// END GENERATED CARD RESOURCE IDENTITY

// CARD resource identity. Call only for resource attributes, never for visible source text.
const id = attachmentIdExpression;
const hosts = resourceHosts;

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
