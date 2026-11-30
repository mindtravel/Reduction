const fs = require('node:fs');
const path = require('node:path');
const {fileURLToPath} = require('node:url');

function stat(file) {
  try { return fs.statSync(file); }
  catch (error) {
    if (error.code === 'ENOENT' || error.code === 'ENOTDIR') return null;
    throw error;
  }
}

/** Locate a source checkout or frozen source archive from the caller's own file. */
function repositoryRoot(start) {
  let file;
  if (start instanceof URL) {
    if (start.protocol !== 'file:') throw new TypeError('repositoryRoot requires a file: URL');
    file = fileURLToPath(start);
  } else if (typeof start === 'string' && start.startsWith('file:')) {
    file = fileURLToPath(new URL(start));
  } else if (typeof start === 'string' && path.isAbsolute(start)) {
    file = start;
  } else {
    throw new TypeError('repositoryRoot requires an absolute file path or file: URL; pass __filename or import.meta.url');
  }
  let directory = stat(file)?.isDirectory() ? path.normalize(file) : path.dirname(file);
  while (true) {
    if (stat(path.join(directory, 'settings.gradle.kts'))?.isFile() &&
        (stat(path.join(directory, 'dev/release/version.properties'))?.isFile() ||
         stat(path.join(directory, 'version.properties'))?.isFile())) return directory;
    const parent = path.dirname(directory);
    if (parent === directory) break;
    directory = parent;
  }
  throw new Error(`Cannot locate repository from ${file}: expected settings.gradle.kts and version.properties (dev/release/ or legacy root) under the same ancestor`);
}

exports.repositoryRoot = repositoryRoot;
