import { collectWebAssets } from '../../../build/assemble-web-assets.mjs';
import { skinAssets } from '../../../build/build-skins.mjs';
import { documentCatalog } from '../../../build/build-document-catalog.mjs';

let pending;
export function currentAssets() {
  pending ??= collectWebAssets().then(({ assets }) => new Map([
    ...assets, ...Object.entries({ ...skinAssets(), ...documentCatalog() })
  ]));
  return pending;
}
