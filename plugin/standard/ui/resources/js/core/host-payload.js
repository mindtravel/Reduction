import { MODEL_PROFILES } from './settings-defaults.js';
function invalid(path, expected) { throw new TypeError(path + ' requires ' + expected); }
function object(value, path) {
    if (value === null || typeof value !== 'object' || Array.isArray(value))
        invalid(path, 'an object');
    return value;
}
const text = (v, p) => typeof v === 'string' ? v : invalid(p, 'a string');
const flag = (v, p) => typeof v === 'boolean' ? v : invalid(p, 'a boolean');
function integer(min, max) {
    return (v, p) => typeof v === 'number' && Number.isSafeInteger(v) && v >= min && v <= max ? v : invalid(p, 'an integer in range');
}
function choice(...allowed) {
    return (v, p) => typeof v === 'string' && allowed.includes(v) ? v : invalid(p, allowed.join(' | '));
}
function array(decode) {
    return (v, p) => Array.isArray(v) ? v.map((item, i) => decode(item, p + '[' + i + ']')) : invalid(p, 'an array');
}
function fields(schema) {
    return (value, path) => {
        const input = object(value, path);
        for (const key of Object.keys(input)) {
            if (!Object.prototype.hasOwnProperty.call(schema, key))
                invalid(path + '.' + key, 'a declared field');
        }
        // Each declared field is validated by its own decoder before the mapped result is returned.
        return Object.fromEntries(Object.entries(schema).map(([key, decode]) => [key, decode(input[key], path + '.' + key)]));
    };
}
const version = fields({ id: text, model: text, text });
export const decodeCardSuggestions = array(fields({
    id: text, card: text, quote: text, before: text, after: text, note: text, resolved: flag,
    updated: integer(0, Number.MAX_SAFE_INTEGER)
}));
const library = fields({ versions: array(version), assistantId: text });
const directory = fields({ path: text, writable: flag, projectId: (v, p) => v === undefined ? undefined : text(v, p) });
const modelUrl = (value, path) => {
    const address = text(value, path);
    if (address.trim() === '')
        return address;
    if (!/^https?:\/\/[^/?#]+/.test(address) || /[\s\\?#]/.test(address) || address.split('/')[2].includes('@')) {
        return invalid(path, 'an HTTP API base URL');
    }
    try {
        new URL(address);
    }
    catch {
        return invalid(path, 'an HTTP API base URL');
    }
    return address;
};
const modelApiFields = fields({ baseUrl: modelUrl, model: text, key: text, pluginOptions: optional(object) });
const modelApi = (value, path) => {
    const { pluginOptions, ...api } = modelApiFields(value, path);
    return pluginOptions === undefined ? api : { ...api, pluginOptions };
};
function modelId(value, path) {
    const id = text(value, path);
    if (!/^[a-z][a-z0-9-]{0,95}$/.test(id) || ['plugin', 'constructor', 'prototype'].includes(id))
        invalid(path, 'a model profile ID');
    return id;
}
function roleModel(value, path) {
    const input = object(value, path);
    const apis = {};
    for (const [key, entry] of Object.entries(input)) {
        if (key !== 'plugin')
            apis[modelId(key, path)] = modelApi(entry, path + '.' + key);
    }
    for (const profile of Object.values(MODEL_PROFILES)) {
        if (!profile.model && !Object.prototype.hasOwnProperty.call(apis, profile.id))
            apis[profile.id] = { baseUrl: '', model: '', key: '' };
    }
    return { ...apis, plugin: modelId(input.plugin, path + '.plugin') };
}
const settings = fields({
    roleModels: fields({ assistant: roleModel, chief: roleModel, staff: roleModel }),
    assistantName: text, wakePhrase: text, apiKey: text,
    voice: choice('stella', 'tide', 'android-system'), autoSpeak: flag,
    pcHost: text, pcPort: integer(1, 65535), pcUser: text, webSearchEnabled: flag, calculatorEnabled: flag,
    wakeWordEnabled: flag, bargeInEnabled: flag, headsetMicEnabled: flag, opencodeEnabled: flag,
    opencodeWriteEnabled: flag, opencodeSessionId: text, pcProject: text, agentDirectories: array(directory),
    promptLibrary: library
});
export function decodeSettings(value) {
    const result = settings(value, 'settings');
    const { versions, assistantId } = result.promptLibrary;
    const ids = new Set(versions.map(v => v.id));
    if (versions.some(v => !v.id.trim()) || ids.size !== versions.length ||
        (assistantId !== '' && !ids.has(assistantId))) {
        invalid('settings.promptLibrary', 'unique versions and valid selections');
    }
    if (result.agentDirectories.some(d => !d.path.trim()))
        invalid('settings.agentDirectories', 'nonempty paths');
    return result;
}
const historyLine = fields({
    id: text, at: integer(0, Number.MAX_SAFE_INTEGER), role: choice('user', 'assistant'), content: text,
    diagnostic: optional(fields({ conversationId: text, originMessageId: text, contentDigest: (value, path) => {
            const hash = text(value, path);
            return /^[a-f0-9]{64}$/.test(hash) ? hash : invalid(path, 'a SHA-256 digest');
        } })),
    attachments: optional(array(fields({ id: text, name: text, mime: text }))),
    retryTaskAnswer: (v, p) => v === undefined ? undefined : flag(v, p),
});
export function decodeHistory(value) {
    return array(historyLine)(value, 'history').map(({ attachments, retryTaskAnswer, diagnostic, ...line }) => ({
        ...line, ...(attachments ? { attachments } : {}), ...(retryTaskAnswer === undefined ? {} : { retryTaskAnswer }),
        ...(diagnostic ? { diagnostic } : {})
    }));
}
const count = integer(0, Number.MAX_SAFE_INTEGER);
const relayCheck = fields({ checkedAt: count });
export const decodePcInfo = fields({ hostname: text, os: text, user: text, ips: array(text), time: text, hostKey: text, relay: optional(relayCheck) });
export const decodeCardList = array(fields({ id: text, name: text, label: optional(text), purpose: text, chars: count, updatedAt: count, locked: flag, prompt: flag }));
export const decodeShortcuts = array(fields({ folder: text, label: text }));
export const decodeDirectory = array(fields({ name: text, directory: flag }));
const sourceFields = { folder: text, relative: text, name: text, language: text, size: count };
const fileView = fields({ ...sourceFields, format: choice('text', 'markdown'), text, revision: optional(text) });
const pdfView = fields({ ...sourceFields, format: choice('pdf') });
const fileError = fields({ error: text });
export function decodeSource(value) {
    const input = object(value, 'source');
    if ('error' in input)
        return fileError(input, 'source');
    return input.format === 'pdf' ? pdfView(input, 'source') : fileView(input, 'source');
}
export const decodeSourceSave = (value) => choice('saved', 'conflict', 'read-only', 'limit', 'failed')(value, 'sourceSave');
const memos = array(fields({ id: integer(1, Number.MAX_SAFE_INTEGER), text, done: flag, due: text, part: text, empty: flag, overdue: flag }));
const reminderCapabilities = fields({ exact: flag, notify: flag });
export const decodeMemoView = fields({ today: memos, future: memos, undated: memos,
    reminders: (v, p) => v === null ? null : reminderCapabilities(v, p) });
function optional(decode) {
    return (v, p) => v === undefined ? undefined : decode(v, p);
}
export const decodeAppearance = fields({
    language: optional(fields({ value: choice('zh', 'en') })),
    skin: optional(fields({ value: (v, p) => {
            const id = text(v, p);
            return id.trim() === id && /^[a-z][a-z0-9-]{0,39}$/.test(id) ? id : invalid(p, 'a skin ID');
        } }))
});
export const decodeVoice = fields({ state: choice('IDLE', 'PREPARING', 'LISTENING', 'TURN_ACK', 'REPLYING') });
export const decodeAppInfo = fields({
    version: text, android: text, sdk: integer(1, 2147483647), device: text, model: text, voice: text, hasKey: flag,
    pcHost: text, pcPort: integer(1, 65535), pcUser: text, cacheMb: (v, p) => typeof v === 'number' && Number.isFinite(v) && v >= 0 ? v : invalid(p, 'a nonnegative size')
});
export const decodeClosedFolders = array(text);
export const decodeCardExportFormats = array(fields({ format: text, label: text }));
export const decodeReviewOrder = fields({ order: array(text), index: count });
export const decodeDraft = fields({ original: fields({ text, path: text, revision: optional(text), scope: optional(text) }),
    name: text, text, rejected: optional(text), stagedAttachments: optional(array(text)) });
export const decodeTemplate = fields({ template: text, style: text, problem: (v, p) => v === null ? null : text(v, p) });
export const decodePrivacyRule = fields({ attribute: text, pattern: text });
const notice = fields({ notice: text });
const publishError = fields({ active: choiceFalse, step: choice('失败'), log: optional(text) });
function choiceFalse(v, p) { return v === false ? false : invalid(p, 'false'); }
const progress = fields({ active: flag, startedAt: count, number: count, kind: choice('发布'), title: text, step: text, version: text, log: text });
export function decodePublication(value) {
    const row = object(value, 'publication');
    if ('notice' in row)
        return { kind: 'notice', ...notice(row, 'publication') };
    if ('startedAt' in row)
        return { kind: 'progress', data: progress(row, 'publication') };
    return { kind: 'failure', data: publishError(row, 'publication') };
}
const askForMerge = fields({ ask: text });
const mergedFields = fields({ merged: array(text) });
export function decodeConflictReview(value) {
    const row = object(value, 'card conflict');
    if ('ask' in row)
        return { kind: 'question', ...askForMerge(row, 'card conflict') };
    return { kind: 'merge', ...mergedFields(row, 'card conflict') };
}
const audio = fields({ signal: choice('audio'), session: count, pcm: text, playbackGeneration: optional(text) });
const audioEnd = fields({ signal: choice('audioEnd'), session: count, playbackGeneration: optional(text) });
const audioStop = fields({ signal: choice('audioStop'), session: optional(count), playbackGeneration: optional(text) });
const gazeSelection = fields({
    signal: choice('gazeSelection'), id: text, epoch: text
});
const approval = fields({ signal: choice('approval'), id: text, title: text, message: text });
export function decodeDesktopSignal(value) {
    const row = object(value, 'desktop signal');
    switch (row.signal) {
        case 'audio': return audio(row, 'audio');
        case 'audioEnd': return audioEnd(row, 'audioEnd');
        case 'audioStop': return audioStop(row, 'audioStop');
        case 'gazeSelection': return gazeSelection(row, 'gazeSelection');
        case 'approval': return approval(row, 'approval');
        default: return invalid('desktop signal', 'a supported signal');
    }
}
