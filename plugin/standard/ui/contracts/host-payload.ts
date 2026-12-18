import { MODEL_PROFILES } from './settings-defaults.js';

type Decoder<T> = (value: unknown, path: string) => T;
type Fields = Readonly<Record<string, Decoder<unknown>>>;
type Decoded<F extends Fields> = { [K in keyof F]: ReturnType<F[K]> };

/** @returns {never} */
function invalid(path: string, expected: string): never { throw new TypeError(path + ' requires ' + expected); }
function object(value: unknown, path: string): Record<string, unknown> {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) invalid(path, 'an object');
  return value as Record<string, unknown>;
}
const text: Decoder<string> = (v, p) => typeof v === 'string' ? v : invalid(p, 'a string');
const flag: Decoder<boolean> = (v, p) => typeof v === 'boolean' ? v : invalid(p, 'a boolean');
function integer(min: number, max: number): Decoder<number> {
  return (v,p) => typeof v === 'number' && Number.isSafeInteger(v) && v >= min && v <= max ? v : invalid(p,'an integer in range');
}
function choice<const T extends readonly string[]>(...allowed: T): Decoder<T[number]> {
  return (v,p) => typeof v === 'string' && allowed.includes(v) ? v : invalid(p, allowed.join(' | '));
}
function array<T>(decode: Decoder<T>): Decoder<T[]> {
  return (v,p) => Array.isArray(v) ? v.map((item,i) => decode(item, p + '[' + i + ']')) : invalid(p,'an array');
}
function fields<F extends Fields>(schema: F): Decoder<Decoded<F>> {
  return (value,path) => {
    const input = object(value,path);
    for (const key of Object.keys(input)) {
      if (!Object.prototype.hasOwnProperty.call(schema,key)) invalid(path + '.' + key,'a declared field');
    }
    // Each declared field is validated by its own decoder before the mapped result is returned.
    return Object.fromEntries(Object.entries(schema).map(([key,decode]) => [key,decode(input[key],path + '.' + key)])) as Decoded<F>;
  };
}
const version = fields({id:text, model:text, text});
export const decodeCardSuggestions = array(fields({
  id:text, card:text, quote:text, before:text, after:text, note:text, resolved:flag,
  updated:integer(0, Number.MAX_SAFE_INTEGER)
}));
const library = fields({versions:array(version), assistantId:text});
const directory = fields({path:text, access:choice('read','write','full'), protectGit:(v: unknown,p: string) => v === undefined ? true : flag(v,p), projectId:(v: unknown,p: string) => v === undefined ? undefined : text(v,p), executor:(v: unknown,p: string) => v === undefined ? undefined : text(v,p)});
const modelUrl: Decoder<string> = (value,path) => {
  const address = text(value,path);
  if (address.trim() === '') return address;
  if (!/^https?:\/\/[^/?#]+/.test(address) || /[\s\\?#]/.test(address) || address.split('/')[2].includes('@')) {
    return invalid(path, 'an HTTP API base URL');
  }
  try { new URL(address); } catch { return invalid(path, 'an HTTP API base URL'); }
  return address;
};
const modelApiSchema = {baseUrl:modelUrl, model:text, key:text, pluginOptions:optional(object),
  protocol:optional(text), headers:optional(object), sessionHeader:optional(text)};
const modelApiFields = fields(modelApiSchema);
// Fields a newer release wrote are passed on untouched, so reading never fails and saving keeps them.
function unknownFields(input: Record<string, unknown>, known: (key: string) => boolean): Record<string, unknown> {
  const kept = Object.entries(input).filter(([key]) => !known(key));
  for (const [key] of kept) if (['__proto__','constructor','prototype'].includes(key)) invalid(key, 'a field name');
  return Object.fromEntries(kept);
}
const knownApiField = (key: string) => Object.prototype.hasOwnProperty.call(modelApiSchema, key);
// An absent optional field stays absent, so an entry that uses none is passed on key for key.
const modelApi = (value: unknown, path: string) => {
  const input = object(value, path);
  const {baseUrl, model, key, ...extra} = modelApiFields(unknownFields(input, key => !knownApiField(key)), path);
  return {...unknownFields(input, knownApiField), baseUrl, model, key,
    ...Object.fromEntries(Object.entries(extra).filter(([, field]) => field !== undefined))};
};
declare const registeredModelProfile: unique symbol;
type ModelProfileId = string & { readonly [registeredModelProfile]: true };
function modelId(value: unknown, path: string): ModelProfileId {
  const id = text(value, path);
  if (!/^[a-z][a-z0-9-]{0,95}$/.test(id) || ['plugin','constructor','prototype'].includes(id)) invalid(path, 'a model profile ID');
  return id as ModelProfileId;
}
// An entry is an object under a profile ID with an entry field; any other key came from a newer release.
function isModelEntry(key: string, entry: unknown) {
  return key !== 'plugin' && /^[a-z][a-z0-9-]{0,95}$/.test(key) && !['constructor','prototype'].includes(key) &&
    entry !== null && typeof entry === 'object' && !Array.isArray(entry) &&
    ['baseUrl','model','key'].some(field => Object.prototype.hasOwnProperty.call(entry, field));
}
function roleModel(value: unknown, path: string, defaults = true) {
  const input = object(value, path);
  const apis: Record<string, ReturnType<typeof modelApi>> = {};
  for (const [key, entry] of Object.entries(input)) {
    if (isModelEntry(key, entry)) apis[modelId(key, path)] = modelApi(entry, path + '.' + key);
  }
  // Kept opaque and passed back unchanged; the settings form reads only entries and plugin.
  const kept = unknownFields(input, key => key === 'plugin' || isModelEntry(key, input[key])) as typeof apis;
  for (const profile of defaults ? Object.values(MODEL_PROFILES) : []) {
    if (!profile.model && !Object.prototype.hasOwnProperty.call(apis,profile.id)) apis[profile.id] = {baseUrl:'', model:'', key:''};
  }
  return {...kept, ...apis, plugin:modelId(input.plugin, path + '.plugin')};
}
const nonempty: Decoder<string> = (v,p) => { const value=text(v,p); return value.trim() ? value : invalid(p,'a nonempty string'); };
const roleName = choice('assistant','orchestrator','worker');
const roleRevisions = fields({assistant:text,orchestrator:text,worker:text});
export const decodeSettingsContext = fields({libraryId:nonempty,roleRevisions});
const modelStatus = fields({
  role:roleName, configured:flag, revision:text,
  syncState:choice('local','pending','synced','conflict','unavailable'),
  confirmationState:choice('local','pending','synced','unavailable'),
  confirmedPeers:array(nonempty),pendingPeers:array(nonempty),conflictIds:array(nonempty),
  code:optional((v,p)=>v===null?null:text(v,p))
});
const sharedModels = fields({scope:choice('personal_library'),roles:fields({
  assistant:modelStatus,orchestrator:modelStatus,worker:modelStatus
})});
const settings = fields({
  roleModels:(value: unknown, path: string) => {
    // A role added by a newer release is left out here; the host keeps it when this form saves.
    const input = object(value, path);
    return fields({assistant:roleModel, orchestrator:roleModel, worker:roleModel})(
      Object.fromEntries(['assistant','orchestrator','worker'].map(role => [role, input[role]])), path);
  },
  assistantName:text, wakePhrase:text, apiKey:text,
  voice:choice('stella','tide','android-system'), autoSpeak:flag,
  pcHost:text, pcPort:integer(1,65535), pcUser:text, webSearchEnabled:flag,
  wakeWordEnabled:flag, bargeInEnabled:flag, headsetMicEnabled:flag,
  summaryBeforeCut:flag, summaryFolder:text, agentDirectories:array(directory),
  promptLibrary:library,
  settingsContext:optional(decodeSettingsContext),modelSettings:optional(sharedModels)
});
export type Settings = Omit<ReturnType<typeof settings>, "settingsContext" | "modelSettings"> & {
  settingsContext?: ReturnType<typeof decodeSettingsContext>; modelSettings?: ReturnType<typeof sharedModels>;
};
export function decodeSettings(value: unknown): Settings {
  const result = settings(value,'settings');
  const {versions,assistantId} = result.promptLibrary;
  const ids = new Set(versions.map(v => v.id));
  if (versions.some(v => !v.id.trim()) || ids.size !== versions.length ||
      (assistantId !== '' && !ids.has(assistantId))) {
    invalid('settings.promptLibrary','unique versions and valid selections');
  }
  if (result.agentDirectories.some(d => !d.path.trim())) invalid('settings.agentDirectories','nonempty paths');
  const {settingsContext,modelSettings,...configuration}=result;
  if ((settingsContext===undefined)!==(modelSettings===undefined)) invalid('settings','paired context and model status');
  if (settingsContext && modelSettings) {
    for (const role of ['assistant','orchestrator','worker'] as const) {
      const status=modelSettings.roles[role];
      if (status.role!==role || status.revision!==settingsContext.roleRevisions[role]) invalid('settings.modelSettings.roles.'+role,'the same role and revision as settingsContext');
      if (status.syncState==='synced' && (status.confirmationState!=='synced' || !status.confirmedPeers.length || status.pendingPeers.length))
        invalid('settings.modelSettings.roles.'+role,'an actual peer confirmation');
    }
    return {...configuration,settingsContext,modelSettings};
  }
  return configuration;
}
const receiptVersion: Decoder<1> = (v,p) => v===1 ? 1 : invalid(p,'version 1');
const receiptFailure = fields({version:receiptVersion,ok:(v:unknown,p:string)=>v===false?false as const:invalid(p,'false'),code:nonempty,message:text});
function actualSettings(value: unknown, path: string): Settings {
  const settings=decodeSettings(value);
  if (!settings.settingsContext || !settings.modelSettings) invalid(path,'a current library snapshot');
  return settings;
}
export function decodeSettingsSaveReceipt(value: unknown) {
  const input=object(value,'settings receipt');
  if (input.ok===false) return receiptFailure(input,'settings receipt');
  return fields({version:receiptVersion,ok:(v,p)=>v===true?true as const:invalid(p,'true'),
    settings:actualSettings})(input,'settings receipt');
}
export function decodeModelSettingsConflict(value: unknown) {
  const input=object(value,'model conflict receipt');
  if (input.ok===false) return receiptFailure(input,'model conflict receipt');
  const configuration=(v:unknown,p:string)=>roleModel(v,p,false);
  const result=fields({version:receiptVersion,ok:(v,p)=>v===true?true as const:invalid(p,'true'),role:roleName,
    current:fields({id:(v,p)=>v===null?null:invalid(p,'null'),configuration}),
    candidates:array(fields({id:nonempty,configuration})),settingsContext:decodeSettingsContext})(input,'model conflict receipt');
  if(new Set(result.candidates.map(row=>row.id)).size!==result.candidates.length)invalid('model conflict receipt.candidates','unique candidate IDs');
  return result;
}
const replyCard = fields({title:text, href:text});
const replyUndo = fields({title:text, href:text, beforeRevision:text});
const positiveInteger: Decoder<number> = (v,p) => typeof v === 'number' && Number.isSafeInteger(v) && v > 0 ? v : invalid(p,'a positive integer');
const pointerContext = fields({
  cardId:nonempty, cardName:nonempty,
  kind:choice('heading','paragraph','list-item','table','table-cell','chart','image','audio','video','pdf-page','slide-page'),
  block:optional(positiveInteger), ref:optional(nonempty),
  text:optional(text), row:optional(positiveInteger), column:optional(positiveInteger),
  rowLabel:optional(text), columnLabel:optional(text), page:optional(positiveInteger)
});
const historyLine = fields({
  id:text, at:integer(0,Number.MAX_SAFE_INTEGER), role:choice('user','assistant'), content:text,
  diagnostic:optional(fields({conversationId:text, originMessageId:text, contentDigest:(value:unknown,path:string) => {
    const hash = text(value,path);
    return /^[a-f0-9]{64}$/.test(hash) ? hash : invalid(path,'a SHA-256 digest');
  }})),
  attachments:optional(array(fields({id:text, name:text, mime:text}))),
  speech:optional(text),
  spoken:optional(text),
  merged:optional(flag),
  failed:optional(flag),
  cards:optional(array(replyCard)),
  undos:optional(array(replyUndo)),
  pointer:optional(pointerContext),
});
export type HistoryLine = Omit<ReturnType<typeof historyLine>, 'attachments' | 'diagnostic' | 'speech' | 'spoken' | 'merged' | 'failed' | 'cards' | 'undos' | 'pointer'> & {
  attachments?: {id:string;name:string;mime:string}[];
  diagnostic?: {conversationId:string;originMessageId:string;contentDigest:string};
  speech?: string; spoken?: string; merged?: boolean; failed?: boolean;
  cards?: {title:string;href:string}[];
  undos?: {title:string;href:string;beforeRevision:string}[];
  pointer?: ReturnType<typeof pointerContext>;
};
export function decodeHistory(value: unknown): HistoryLine[] {
  return array(historyLine)(value,'history').map(({attachments, diagnostic, speech, spoken, merged, failed, cards, undos, pointer, ...line}) => ({
    ...line, ...(attachments ? {attachments} : {}),
    ...(diagnostic ? {diagnostic} : {}), ...(speech === undefined ? {} : {speech}), ...(spoken === undefined ? {} : {spoken}),
    ...(merged === undefined ? {} : {merged}), ...(failed === undefined ? {} : {failed}), ...(cards === undefined ? {} : {cards}),
    ...(undos === undefined ? {} : {undos}),
    ...(pointer === undefined ? {} : {pointer: Object.fromEntries(Object.entries(pointer).filter(([, value]) => value !== undefined)) as ReturnType<typeof pointerContext>})
  }));
}

const count = integer(0,Number.MAX_SAFE_INTEGER);
const relayCheck = fields({checkedAt:count});
export const decodePcInfo = fields({hostname:text, os:text, user:text, ips:array(text), time:text, hostKey:text, relay:optional(relayCheck)});
export const decodeCardList = array(fields({id:text, name:text, label:optional(text), purpose:text, chars:count, updatedAt:count, locked:flag, prompt:flag}));
export const decodeShortcuts = array(fields({folder:text, label:text}));
export const decodeDirectory = array(fields({name:text, directory:flag}));
const sourceFields = {folder:text, relative:text, name:text, language:text, size:count};
const fileView = fields({...sourceFields, format:choice('text','markdown'), text, revision:optional(text)});
const pdfView = fields({...sourceFields, format:choice('pdf')});
const htmlView = fields({...sourceFields, format:choice('html'), ticket:text});
const fileError = fields({error:text});
export function decodeSource(value: unknown) {
  const input = object(value,'source');
  if ('error' in input) return fileError(input,'source');
  if (input.format === 'html') return htmlView(input,'source');
  return input.format === 'pdf' ? pdfView(input,'source') : fileView(input,'source');
}
export const decodeSourceSave = (value: unknown) =>
  choice('saved','conflict','read-only','limit','failed')(value,'sourceSave');
const memos = array(fields({id:integer(1,Number.MAX_SAFE_INTEGER), text, done:flag, due:text, part:text, repeat:text, empty:flag, overdue:flag}));
const reminderCapabilities = fields({exact:flag, notify:flag});
export const decodeMemoView = fields({today:memos, future:memos, undated:memos,
  reminders:(v,p) => v === null ? null : reminderCapabilities(v,p)});
function optional<T>(decode: Decoder<T>): Decoder<T | undefined> {
  return (v,p) => v === undefined ? undefined : decode(v,p);
}
export const decodeAppearance = fields({
  language:optional(fields({value:choice('zh','en')})),
  skin:optional(fields({value:(v,p) => {
    const id = text(v,p);
    return id.trim() === id && /^[a-z][a-z0-9_-]{0,39}$/.test(id) ? id : invalid(p, 'a skin ID');
  }}))
});

export const decodeVoice = fields({state:choice('IDLE','PREPARING','LISTENING','TURN_ACK','REPLYING')});
export const decodeAppInfo = fields({
  version:text, android:text, sdk:integer(1,2147483647), device:text, model:text, voice:text, hasKey:flag,
  pcHost:text, pcPort:integer(1,65535), pcUser:text, cacheMb:(v:unknown,p:string) =>
    typeof v === 'number' && Number.isFinite(v) && v >= 0 ? v : invalid(p,'a nonnegative size')
});
export const decodeClosedFolders = array(text);
export const decodeCardExportFormats = array(fields({format:text, label:text}));
const cardChangeLabel: Decoder<string> = (v,p) => {
  const value = text(v,p);
  if (!value || value.trim() !== value || [...value].length > 20 || /[\u0000-\u001f\u007f-\u009f]/.test(value))
    invalid(p,'a short label');
  return value;
};
const cardChangeSourceFields = fields({kind:choice('self','assistant','device','import'), label:optional(cardChangeLabel)});
export const decodeCardChangeSource = (value: unknown, path = 'source') => {
  const result = cardChangeSourceFields(value,path);
  if (result.label === undefined) delete (result as {label?: unknown}).label;
  return result;
};
const cardChange = fields({revision:text, source:(v,p) => decodeCardChangeSource(v,p)});
export function decodeCardChange(value: unknown, path = 'card change') {
  if (typeof value === 'string') return {revision:value};
  const input = object(value,path);
  if (!Object.prototype.hasOwnProperty.call(input,'source')) return fields({revision:text})(input,path);
  return cardChange(input,path);
}
const blockStamp = fields({by:text, at:count, label:optional(text), from:optional(text)});
const cardSnapshotFields = fields({cardId:text, path:text, revision:text, scope:text, content:text,
  display:optional(text), source:optional((v,p) => decodeCardChangeSource(v,p)),
  stamps:optional(array((v,p) => v === null ? null : blockStamp(v,p)))});
export function decodeCardSnapshot(value: unknown, path = 'card snapshot') {
  const result = cardSnapshotFields(value,path);
  const cleaned = {...result} as typeof result;
  if (cleaned.source === undefined) delete (cleaned as {source?: unknown}).source;
  if (cleaned.display === undefined) delete (cleaned as {display?: unknown}).display;
  if (cleaned.stamps === undefined) delete (cleaned as {stamps?: unknown}).stamps;
  return cleaned;
}
export const decodeReviewOrder = fields({order:array(text), index:count});
export const decodeDraft = fields({original:fields({text,path:text,revision:optional(text),scope:optional(text)}),
  name:text, text, rejected:optional(text), stagedAttachments:optional(array(text))});
export const decodeTemplate = fields({template:text, style:text, problem:(v:unknown,p:string) => v === null ? null : text(v,p)});
export const decodePrivacyRule = fields({attribute:text, pattern:text});
const audio = fields({signal:choice('audio'), session:count, pcm:text, playbackGeneration:optional(text)});
const audioEnd = fields({signal:choice('audioEnd'), session:count, playbackGeneration:optional(text)});
const audioStop = fields({signal:choice('audioStop'),session:optional(count),playbackGeneration:optional(text)});
const gazeSelection = fields({
  signal:choice('gazeSelection'), id:text, epoch:text
});
const approval = fields({signal:choice('approval'), id:text, title:text, message:text});
const approvalResolved = fields({signal:choice('approvalResolved'), id:text,
  outcome:choice('approved','denied','cancelled','expired')});
const streamIdentity: Decoder<string> = (value,path) => {
  const id = text(value,path);
  return id.trim() ? id : invalid(path,'a nonempty identity');
};
const streamToolFields = fields({name:text, summary:text, argumentsJson:text,
  state:choice('running','done','failed'), durationMs:optional(count), result:optional(text)});
const streamTool = (value: unknown,path: string) => {
  const {durationMs,result,...tool} = streamToolFields(value,path);
  if (tool.state === 'running') {
    if (durationMs !== undefined || result !== undefined) invalid(path,'an unfinished tool without a receipt');
    return tool;
  }
  if (durationMs === undefined || result === undefined) invalid(path,'a finished tool receipt');
  return {...tool,durationMs,result};
};
const activeReply = fields({id:streamIdentity, originMessageId:text, content:text,
  phase:choice('thinking','tools','text'), status:text, tools:array(streamTool)});
const chatSnapshot = fields({signal:choice('chatSnapshot'), epoch:streamIdentity, sequence:count,
  history:decodeHistory, active:(v,p) => v === null ? null : activeReply(v,p),
  playingId:(v,p) => v === null ? null : text(v,p)});
export function decodeChatSnapshot(value: unknown) {
  const result = chatSnapshot(value,'chatSnapshot');
  if (result.active?.originMessageId && !result.history.some(line =>
    line.id === result.active!.originMessageId && line.role === 'user')) {
    invalid('chatSnapshot.active.originMessageId','a user message in the supplied history');
  }
  return result;
}
const desktopNative = fields({fn:text,
  args:(v:unknown,p:string) => Array.isArray(v) ? v as unknown[] : invalid(p,'an argument array'),
  epoch:streamIdentity, sequence:integer(1,Number.MAX_SAFE_INTEGER), originMessageId:optional(text),
  playingId:(v,p) => v === null ? null : text(v,p)});
export function decodeDesktopNative(value: unknown, path: string) {
  const result = desktopNative(value, path);
  if (result.originMessageId === undefined) delete (result as {originMessageId?: unknown}).originMessageId;
  return result;
}
export function decodeDesktopSignal(value:unknown) {
  const row = object(value,'desktop signal');
  switch (row.signal) {
    case 'audio': return audio(row,'audio');
    case 'audioEnd': return audioEnd(row,'audioEnd');
    case 'audioStop': return audioStop(row,'audioStop');
    case 'gazeSelection': return gazeSelection(row,'gazeSelection');
    case 'approval': return approval(row,'approval');
    case 'approvalResolved': return approvalResolved(row,'approvalResolved');
    case 'chatSnapshot': return decodeChatSnapshot(row);
    default: return invalid('desktop signal','a supported signal');
  }
}
