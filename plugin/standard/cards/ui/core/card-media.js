import { attachmentId, assetStoreId } from '../../plugins/card/components.js';

export const cardMediaRoot = '/card-media/';

/** Current originals have opaque IDs. Legacy originals carry their media extension. */
export function cardMediaPath(reference, legacyExtension) {
  const id = assetStoreId(reference) || attachmentId(reference);
  if (!id) return undefined;
  if (!id.includes('.')) return cardMediaRoot + 'file/' + id;
  if (legacyExtension && !id.endsWith('.' + legacyExtension)) return undefined;
  return cardMediaRoot + id;
}
