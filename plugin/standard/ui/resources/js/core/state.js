import { DEFAULT_SETTINGS } from './settings-defaults.js';

export const LONG_PRESS_MS = 360;
export const LEDGER_CARD = '/task-ledger';

/**
 * @typedef {Object} ChatMessage
 * @property {string} [role]
 * @property {string} [content]
 * @property {any} [id]
 * @property {boolean} [merged]
 * @property {any[]} [undos]
 */

/**
 * @typedef {Object} AppState
 * @property {any} settings
 * @property {ChatMessage[]} messages
 * @property {boolean} loadingAttachments
 * @property {string} page
 * @property {Array<{id?: string, name?: string, label?: string, locked?: boolean}>} cards
 * @property {string} cardName
 * @property {Record<string, string>} cardTexts
 * @property {Array<{folder: string, label: string}>} cardShortcuts
 * @property {Array<{format: string, label: string}>} cardExportFormats
 * @property {string} floatingCard
 * @property {object | null} memo
 * @property {boolean} busy
 * @property {boolean} recording
 * @property {string|null} playingId
 * @property {boolean} speaking
 * @property {boolean} micGranted
 * @property {string} voice
 * @property {any} recId
 * @property {any} chatId
 * @property {number} recStartedAt
 * @property {any} recTimer
 * @property {any} assistantMsg
 * @property {any} assistantBubble
 * @property {any} assistantTrace
 * @property {boolean} textMode
 * @property {any} longPressTimer
 * @property {boolean} longPressTriggered
 * @property {boolean} micPressed
 * @property {any[]} [pictures]
 */

/** @type {AppState} */
export const state = {
  settings: { ...DEFAULT_SETTINGS },
  messages: [],
  loadingAttachments: false,
  // Which of the two pages is showing: 'stream' or 'cards'.
  page: 'stream',
  // Memo cards: the directory, and the one that is open, if any.
  cards: [],
  cardName: '',
  // Facts the card page reads on every redraw. A user action or a host push writes them here;
  // drawing a page reads them and never asks the host again.
  cardTexts: {},
  cardShortcuts: [],
  cardExportFormats: [],
  floatingCard: '',
  memo: null,
  busy: false,
  recording: false,
  // Projection of the host SpeechController.playingId; speaking is derived, never assigned.
  playingId: null,
  get speaking() { return this.playingId !== null; },
  micGranted: false,
  // Hands-free state as reported by the app: IDLE, PREPARING, LISTENING, TURN_ACK or REPLYING.
  voice: 'IDLE',
  recId: null,
  chatId: null,
  recStartedAt: 0,
  recTimer: null,
  assistantMsg: null,
  assistantBubble: null,
  assistantTrace: null,
  textMode: false,
  longPressTimer: null,
  longPressTriggered: false,
  micPressed: false
};

export function uid() {
  return Math.random().toString(36).slice(2) + Date.now().toString(36);
}
