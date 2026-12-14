// Convert only provider-owned picture entries into the tool result's formal pictures field.
export const PICTURE_LIMIT = 1536 * 1024;

export function pictureFromBytes(bytes, index) {
  if (!bytes?.length || bytes.length > PICTURE_LIMIT) return null;
  const magic = bytes.subarray(0, 12).toString('hex');
  const type = magic.startsWith('ffd8ff') ? 'jpeg' : magic.startsWith('89504e470d0a1a0a') ? 'png'
    : magic.startsWith('47494638') ? 'gif' : /^52494646.{8}57454250/.test(magic) ? 'webp' : null;
  if (!type) return null;
  return {name: '配图 ' + (index + 1), mediaType: 'image/' + type, base64: bytes.toString('base64')};
}

export function contentPictures(content) {
  return (content || [])
    .filter(item => item.type === 'image')
    .map((entry, index) => {
      if (typeof entry.data !== 'string' || entry.data.length > PICTURE_LIMIT * 4 / 3) return null;
      return pictureFromBytes(Buffer.from(entry.data, 'base64'), index);
    })
    .filter(Boolean);
}
