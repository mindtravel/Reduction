import { detailKey, taskNumber, attemptNumber } from '../../../../../../plugin/standard/tasks/ui/activity/activity-entries.js';

detailKey({ kind: 'task', number: taskNumber(17) });
detailKey({ kind: 'attempt', number: attemptNumber(17) });
// @ts-expect-error Wire IDs are integers.
detailKey({ kind: 'attempt', number: '17' });
detailKey({ kind: 'node', planId: 'main', nodeId: 'review' });

// @ts-expect-error Node identities are scoped to a workflow.
detailKey({ kind: 'node', nodeId: 'review' });
// @ts-expect-error A workflow reference cannot address an execution attempt.
detailKey({ kind: 'attempt', planId: 'main', nodeId: 'review' });
// @ts-expect-error The bridge accepts only the declared detail kinds.
detailKey({ kind: 'review', number: 17 });

import type { NativeHandlers } from '../../../../../../plugin/standard/ui/contracts/native-events.js';
import type { HistoryLine, Settings } from '../../../../../../plugin/standard/ui/contracts/host-payload.js';
import { statusClass } from '../../../../../../plugin/standard/tasks/ui/activity/activity-entries.js';
declare const receiver: NativeHandlers;
receiver.onAsrResult('utterance', true, 'ok');
// @ts-expect-error A string cannot grant microphone permission.
receiver.onMicPermission('true');
// @ts-expect-error A duration and success flag belong in distinct positions.
receiver.onToolFinished('turn','tool',true,12,'done');
// @ts-expect-error Staff evidence cannot impersonate a human chat line.
const forged: HistoryLine['role'] = 'staff';
// @ts-expect-error Unknown model profiles are invalid.
const profile: Settings['roleModels']['assistant']['plugin'] = 'typo';
// @ts-expect-error A model profile must be decoded against the catalog.
const orchestrator: Settings['roleModels']['orchestrator']['plugin'] = 'legacy';
// @ts-expect-error Unknown workflow states must be handled by the decoder.
statusClass('constructor');

// @ts-expect-error A valid attempt identifier does not identify an accountable task.
detailKey({kind:'task', number:attemptNumber(17)});
