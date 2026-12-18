type Argument = 'string' | 'boolean' | 'int';
type Result = Argument | 'void';
type Signature = readonly [result: Result, ...args: Argument[]];

export const bridgeMethods = {
  loadAppearance: ['string'],
  setAppearance: ['boolean', 'string', 'string'],
  resolveModelProfile: ['string', 'string', 'string'],
  capabilitySettings: ['string', 'string'],
  mikaPhoneSettings: ['string', 'string'],
  loadSettings: ['string'],
  saveSettings: ['string', 'string'],
  settingsGuideBlocked: ['void', 'boolean'],
  modelSettingsConflict: ['string', 'string'],
  loadHistory: ['string'],
  setPointerContext: ['void', 'string'],
  chatPageState: ['boolean', 'string'],
  acknowledgeChatRender: ['boolean', 'string'],
  recordChatDraft: ['boolean', 'string'],
  clearHistory: ['boolean'],
  requestMicPermission: ['void'],
  hasMicPermission: ['boolean'],
  beginCapture: ['void', 'string'],
  submitCapture: ['void', 'string'],
  discardCapture: ['void', 'string'],
  voiceState: ['string'],
  voiceFinish: ['void'],
  voiceCancel: ['void'],
  speak: ['void', 'string', 'string'],
  previewVoice: ['void', 'string', 'string', 'string'],
  stopSpeaking: ['void'],
  clearAudioCache: ['string'],
  agentActivity: ['string'],
  taskRead: ['void', 'string', 'string', 'string'],
  agentActivityHistory: ['string'],
  agentActivityDetail: ['string', 'string'],
  personalLog: ['string', 'string'],
  personalLogSessions: ['string'],
  personalLogCurrent: ['string'],
  personalLogLocation: ['string'],
  listCards: ['string'],
  startPdfTranslation: ['string', 'string'],
  cancelPdfTranslation: ['void', 'string'],
  startCardRewrite: ['string', 'string'],
  cancelCardRewrite: ['void', 'string'],
  importCard: ['string', 'string'],
  cardComponents: ['string', 'string'],
  cardSuggestions: ['string', 'string'],
  addCardSuggestion: ['string', 'string', 'string'],
  resolveCardSuggestion: ['boolean', 'string', 'string'],
  readCard: ['string', 'string'],
  readCardForPhone: ['string', 'string'],
  downloadCardAsset: ['string', 'string', 'string'],
  canShareCard: ['boolean', 'string'],
  cardPurpose: ['string', 'string'],
  exportCard: ['string', 'string', 'string'],
  cardExportFormats: ['string'],
  cardWriteScope: ['string'],
  cardEditorSnapshot: ['string', 'string'],
  submitCardWrite: ['string', 'string'],
  cardEditDiagnostic: ['boolean', 'string'],
  renameCard: ['string', 'string'],
  undoCard: ['string', 'string'],
  resolveCardLink: ['string', 'string'],
  deleteCardFolder: ['string', 'string'],
  listTrashedCards: ['string'],
  attachCardFile: ['boolean', 'string', 'string', 'string'],
  stageCardAttachment: ['string', 'string', 'string', 'string'],
  releaseCardAttachment: ['boolean', 'string'],
  attachTextFile: ['boolean', 'string', 'string', 'string'],
  articleTemplate: ['string'],
  projectPublicCard: ['string', 'string'],
  publicCardCopy: ['string', 'string'],
  publicCardPrivacy: ['string', 'string'],
  saveCardPage: ['boolean', 'string', 'int', 'string'],
  cardPages: ['int', 'string'],
  memoView: ['string'],
  setMemoDone: ['boolean', 'int', 'boolean'],
  askForExactAlarms: ['boolean'],
  askForNotifications: ['boolean'],
  openAssistantSettings: ['boolean'],
  floatingCard: ['string'],
  floatCard: ['boolean', 'string'],
  submitVoice: ['boolean', 'string', 'string', 'string'],
  submitText: ['boolean', 'string'],
  submitPictures: ['boolean', 'string', 'string'],
  retryMessage: ['boolean', 'string'],
  pcConnect: ['void'],
  pcConnected: ['boolean'],
  pcState: ['string'],
  pcConnectionStatus: ['string'],
  pcLibraryState: ['string'],
  pcLibraryStatus: ['string'],
  pcInfo: ['void', 'string'],
  pcPublicKey: ['string'],
  pcConfirmHostKey: ['void', 'string', 'string', 'int', 'string', 'string'],
  checkUpdate: ['void'],
  installUpdate: ['void'],
  updateState: ['string'],
  updateVersion: ['string'],
  vibrate: ['void', 'int'],
  requestBluetoothPermission: ['void'],
  copyText: ['void', 'string'],
  getAppInfo: ['string'],
  dataUsage: ['string'],
  cleanupDataNow: ['string'],
  detectModelEndpoint: ['string', 'string'],
  modelAccounts: ['string', 'string'],
  openExportsFolder: ['boolean'],
  shareDiagnostics: ['void'],
  setWakeWordEnabled: ['boolean', 'boolean'],
  cardDraftSnapshot: ['boolean', 'string', 'string', 'string'],
  cardSourceShortcuts: ['string'],
  cardSourceFolders: ['string'],
  listCardSource: ['string', 'string', 'string'],
  readCardSource: ['string', 'string', 'string'],
  saveCardSource: ['string', 'string', 'string', 'string', 'string'],
  showCardSource: ['boolean', 'string', 'string'],
  revealCardPath: ['boolean', 'string'],
} as const satisfies Record<string, Signature>;

export type BridgeMethod = keyof typeof bridgeMethods;
type Field<T> = T extends 'int' ? number : T extends 'void' ? undefined : T extends 'string' ? string : boolean;
type Arguments<T> = T extends readonly [Result, ...infer Args] ? { [Index in keyof Args]: Field<Args[Index]> } : never;
export type BridgeArguments<M extends BridgeMethod> = Arguments<typeof bridgeMethods[M]>;
export type BridgeResult<M extends BridgeMethod> = Field<typeof bridgeMethods[M][0]>;

/** Methods shared by the two JVM desktops and absent from the Android WebView. */
export const desktopOnlyMethods = [
    'agentActivity', 'agentActivityHistory', 'agentActivityDetail',
  'setPointerContext', 'cardDraftSnapshot', 'cardSourceShortcuts', 'cardSourceFolders', 'listCardSource',
  'readCardSource', 'saveCardSource', 'showCardSource', 'revealCardPath',
  'dataUsage', 'cleanupDataNow', 'openExportsFolder', 'settingsGuideBlocked', 'detectModelEndpoint', 'modelAccounts',
] as const satisfies readonly BridgeMethod[];

/** Android capabilities with no equivalent desktop action. */
export const androidOnlyMethods = [
  'publicCardPrivacy', 'capabilitySettings', 'mikaPhoneSettings',
  'hasMicPermission', 'readCardForPhone', 'downloadCardAsset',
  'taskRead', 'askForExactAlarms', 'askForNotifications', 'openAssistantSettings', 'pcInfo', 'pcConfirmHostKey', 'pcLibraryState', 'pcLibraryStatus', 'pcConnectionStatus',
] as const satisfies readonly BridgeMethod[];

function isField(value: unknown, type: Result): boolean {
  if (type === 'int') return typeof value === 'number' && Number.isInteger(value)
    && value >= -2147483648 && value <= 2147483647;
  if (type === 'void') return value === undefined;
  return typeof value === type;
}

export function checkBridgeArgs(method: string, args: readonly unknown[]): void {
  if (!Object.prototype.hasOwnProperty.call(bridgeMethods, method)) throw new TypeError(`Unknown bridge method ${method}`);
  const [, ...fields]: Signature = bridgeMethods[method as BridgeMethod];
  if (fields.length !== args.length || fields.some((type, index) => !isField(args[index], type))) {
    throw new TypeError(`Invalid arguments for bridge method ${method}`);
  }
}

export function checkBridgeResult(method: BridgeMethod, result: unknown): void {
  if (!isField(result, bridgeMethods[method][0])) throw new TypeError(`Invalid result for bridge method ${method}`);
}
