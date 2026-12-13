import {register} from 'node:module';
import {fileURLToPath} from 'node:url';

// Resolve imports of packaged page modules against the current source files, using the
// same URL layout the build uses for their relative imports.
register(new URL('./source-loader.mjs', import.meta.url));

export function importSource(url) {
  return import('reduction-src:///' + url);
}

// A filename for a vm script whose own relative imports still resolve through the layout.
export function sourceVmFile(name = 'desktop.js') {
  return fileURLToPath(new URL('./.source/' + name, import.meta.url));
}
