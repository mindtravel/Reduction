import { callBridge } from '../../core/bridge.js';
import { decodeDirectory, decodeSource, decodeSourceSave } from '../../core/host-payload.js';

export function readSourceDirectory(folder, relative) {
  try {
    return decodeDirectory(JSON.parse(callBridge('listCardSource', folder, relative)), 'directory');
  } catch (_) {
    return null;
  }
}

export function readSourceFile(folder, relative) {
  try {
    return decodeSource(JSON.parse(callBridge('readCardSource', folder, relative)));
  } catch (_) {
    return { error: '读不了这个文件' };
  }
}

export function saveSourceFile(source, text) {
  try {
    return decodeSourceSave(callBridge('saveCardSource', source.folder, source.relative, source.revision, text));
  } catch (_) {
    return 'failed';
  }
}

async function readPdf(url, args, signal) {
  const response = await fetch(url, {
    method: 'POST',
    headers: { 'X-Reduction': '1', 'Content-Type': 'application/json' },
    body: JSON.stringify(args),
    signal,
  });
  if (!response.ok || response.headers.get('Content-Type') !== 'application/pdf') throw new Error('无法读取 PDF');
  return response.arrayBuffer();
}

export function readSourcePdf(source, signal) {
  return readPdf('/card-source/pdf', [source.folder, source.relative], signal);
}

export function readWorkspacePaper({ project, id, sha256 }, signal) {
  return readPdf('/chief/paper-original', { project, id, sha256 }, signal);
}
