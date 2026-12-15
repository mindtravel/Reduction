// Browser globals provided by the JVM host around the packaged Web assets.
// The page scripts read and write these from `window`; the host injects them.

interface NativeHost {
  [fn: string]: (...args: any[]) => any;
}

interface AndroidHost {
  [method: string]: (...args: any[]) => any;
}

interface ChatStream {
  disconnected(): void;
  applyEvent(event: any): void;
  applySnapshot(event: any): void;
}

interface WebViewHost {
  postMessage(message: any): void;
  addEventListener(type: string, listener: (event: {data: any}) => void): void;
  removeEventListener(type: string, listener: (event: {data: any}) => void): void;
}

interface HostWindow {
  Native: NativeHost;
  Android?: AndroidHost;
  ReductionChatStream: ChatStream;
  ReductionDesktopStream: {readonly state: {phase: string; generation: number; epoch: string; sequence: number}};
  reductionDesktopPaint: Promise<void>;
  chrome?: {webview?: WebViewHost};
  webgazer?: any;
  webkitAudioContext?: typeof AudioContext;
  ReductionMarkdown: {render(text: string, options?: {breaks?: boolean}): string; blocks(source: string): Array<{raw: string; pending: boolean}>};
  prepareUpdateInstall: (...args: any[]) => any;
  onAndroidBack: () => boolean;
}

interface Window extends HostWindow {}

interface WindowEventMap {
  'open-settings': Event;
  'reduction-chat-ready': Event;
  'reduction-desktop-disconnected': Event;
  'reduction-desktop-reconnected': Event;
  'reduction-gaze-selection': CustomEvent<{id: string; epoch: string} | string>;
  'reduction-gaze-status': CustomEvent<{id: string; message: string; state: string}>;
  'reduction-plugins-updated': CustomEvent<any[]>;
  'reduction-task-read': CustomEvent<{id: string; payload: any}>;
  'reduction-tasks-changed': Event;
  'reduction-phone-workspace-access-changed': Event;
}
