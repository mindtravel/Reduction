// These signatures are checked against EventSink.kt in the web contract build.
export const events = {
  onAppearanceChanged: ['string'],
  onMicPermission: ['boolean'],
  onRecordingStart: ['string'],
  onCaptureDiscarded: ['string', 'string'],
  onCaptureText: ['string', 'string', 'string'],
  onRecordingLimit: ['string'],
  onAsrResult: ['string', 'boolean', 'string'],
  onVoiceState: ['string'],
  onVoicePartial: ['string', 'string'],
  onVoiceError: ['string'],
  onStatus: ['string', 'string'],
  onReplyBegin: ['string', 'string'],
  onAgentReplyBegin: ['string'],
  onMessageMerged: ['string', 'string'],
  onUserMessageEcho: ['string', 'string'],
  onUserMessageAccepted: ['string', 'string'],
  onChatToken: ['string', 'string'],
  onToolStarted: ['string', 'string', 'string', 'string'],
  onToolFinished: ['string', 'string', 'long', 'boolean', 'string'],
  onChatSpeech: ['string', 'string', 'string'],
  onChatDone: ['string', 'string'],
  onChatError: ['string', 'string'],
  onChatAborted: ['string'],
  onTtsStart: ['string'],
  onTtsDone: ['string'],
  onTtsError: ['string', 'string'],
  onTtsStopped: ['string'],
  onUpdateState: ['string', 'string', 'int'],
  onCardConflictReview: ['string', 'string'],
  onPersonalConflict: ['int'],
  onTaskRead: ['string', 'string'],
  onCardExport: ['string'],
  onCardJobDone: ['string', 'string'],
  onCardsChanged: ['string'],
  onAgentActivity: ['string'],
  onTasksChanged: [],
  onOpenCard: ['string'],
  onHistoryChanged: [],
  onMemosChanged: [],
  onAssetsUpdated: ['string'],
  onPcConnection: ['string'],
  onPcLibraryState: [],
  onPcTaskModelsChanged: [],
  onUpdateError: ['string'],
  onPcHostVerified: ['string'],
  onPcInfo: ['string', 'string'],
  onPcStatus: ['string', 'string'],
  onPcError: ['string', 'string'],
  onPointerHold: ['boolean'],
  onError: ['string', 'string'],
} as const;
type Field = 'string' | 'long' | 'int' | 'boolean';
type FieldValue<F> = F extends 'string' ? string : F extends 'boolean' ? boolean : number;
type Values<T extends readonly Field[]> = { -readonly [I in keyof T]: FieldValue<T[I]> };
export type NativeHandlers = { [K in keyof typeof events]: (...args: Values<typeof events[K]>) => void };

export function bindNativeEvents(handlers: NativeHandlers): NativeHandlers {
  const wrapped = Object.create(null) as NativeHandlers;
  function bind<K extends keyof typeof events>(name: K) {
    const fields = events[name];
    const fn = handlers[name];
    if (typeof fn !== 'function') throw new TypeError('Missing handler ' + name);
    const checked = (...args: unknown[]) => {
      if (args.length !== fields.length) throw new TypeError('Wrong argument count for ' + name);
      for (let i = 0; i < fields.length; i++) {
        const type = fields[i], value = args[i];
        const valid = type === 'int' || type === 'long'
          ? typeof value === 'number' && Number.isSafeInteger(value) && (type !== 'int' || (value >= -2147483648 && value <= 2147483647))
          : typeof value === type;
        if (!valid) throw new TypeError(name + ' argument ' + i + ' requires ' + type);
      }
      Reflect.apply(fn, undefined, args);
    };
    wrapped[name] = checked;
  }
  for (const name of Object.keys(events) as (keyof typeof events)[]) bind(name);
  for (const name of Object.keys(handlers)) if (!(name in wrapped)) throw new TypeError('Unknown native handler ' + name);
  return Object.freeze(wrapped);
}
