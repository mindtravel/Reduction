import { callBridge } from '../../../../../../plugin/standard/ui/resources/js/core/bridge.js';

const count: number | undefined = callBridge('cardPages', 'pdf');
const accepted: boolean | undefined = callBridge('submitVoice', 'voice', '你好', '[]');
const detail: string | undefined = callBridge('agentActivityDetail', '{"kind":"attempt","number":701}');
const spoken: undefined = callBridge('speak', 'id', '你好');

// @ts-expect-error the old two-argument task detail call is invalid
callBridge('agentActivityDetail', 'attempt', '701');
// @ts-expect-error review detail takes a serialized target
callBridge('agentActivityDetail', {kind: 'attempt', number: 701});
// @ts-expect-error the bridge sends a numeric page
callBridge('saveCardPage', 'pdf', '1', 'jpeg');
// @ts-expect-error the bridge sends a boolean
callBridge('setMemoDone', 7, 'true');
// @ts-expect-error host method names are exact
callBridge('agentActivities');
// @ts-expect-error history takes no arguments
callBridge('loadHistory', 'old');
// @ts-expect-error submitCardWrite returns JSON text
const wrongResult: boolean | undefined = callBridge('submitCardWrite', '{}');

// @ts-expect-error appearance accepts only an explicit key/value, never a cache seed flag
callBridge('setAppearance', 'skin', 'black_minimal', true);

const settingsReceipt: string | undefined = callBridge('saveSettings', '{}');
const conflictReceipt: string | undefined = callBridge('modelSettingsConflict', '{}');
// @ts-expect-error settings saves return JSON receipt text, never a boolean
const oldSettingsResult: boolean | undefined = callBridge('saveSettings', '{}');
// @ts-expect-error conflict operations use one serialized request
callBridge('modelSettingsConflict', 'read', 'orchestrator');
