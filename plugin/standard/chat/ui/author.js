import { state } from '../../core/state.js';

const DEFAULT_ASSISTANT_NAME = 'Reduction';
const UNNAMED_USER = '你';

function configured(value) {
  return typeof value === 'string' ? value.trim() : '';
}

export function assistantDisplayName() {
  return configured(state.settings.assistantName) || DEFAULT_ASSISTANT_NAME;
}

export function userDisplayName() {
  return configured(state.settings.pcUser) || UNNAMED_USER;
}

export function messageAuthor(message) {
  return message && message.role === 'user' ? userDisplayName() : assistantDisplayName();
}
