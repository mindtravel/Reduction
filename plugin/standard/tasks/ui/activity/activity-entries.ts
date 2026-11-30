// Build from the repository root with TypeScript 5.9.3: tsc -p dev/build/activity-view
type StatusClass = 'running' | 'environment' | 'ready' | 'review' | 'done' | 'failed' | 'stopped' | 'pending';

const classes = {
  '启动中': 'running', '进行中': 'running', '等待环境': 'environment', '待补交接': 'environment',
  '等待恢复条件': 'environment', '可派发': 'ready', '待验收': 'review', '已验收': 'done',
  '完成': 'done', '失败': 'failed', '没有拿到内容': 'failed', '中断': 'stopped',
  '已停止': 'stopped', '超时': 'stopped', '待开始': 'pending',
} as const satisfies Record<string, StatusClass>;

type ActivityStatus = keyof typeof classes;
function isStatus(value: unknown): value is ActivityStatus {
  return typeof value === 'string' && Object.prototype.hasOwnProperty.call(classes, value);
}

export function statusClass(status: ActivityStatus): StatusClass {
  if (!isStatus(status)) throw new TypeError('Unknown activity status: ' + status);
  return classes[status];
}

const rank: Record<StatusClass, number> = {
  running: 0, environment: 1, stopped: 1, failed: 1, review: 2, pending: 3, ready: 3, done: 4,
};

interface Run {
  number: number | `T${number}`;
  bound: boolean;
  finished: boolean;
  status: ActivityStatus;
  updatedAt?: number;
  endedAt?: number;
  startedAt?: number;
}

interface WorkflowNode {
  runNumber?: number;
  status: ActivityStatus;
  updatedAt?: number;
}

interface Plan {
  nodes?: WorkflowNode[];
}

type Entry =
  | { kind: 'run'; run: Run; rank: number; at: number }
  | { kind: 'node'; plan: Plan; node: WorkflowNode; rank: number; at: number };

export function activityEntries(plans: Plan[], runs: Run[]): Entry[] {
  const entries: Entry[] = [];
  for (const plan of plans) {
    for (const node of plan.nodes ?? []) {
      entries.push({ kind: 'node', plan, node, rank: rank[statusClass(node.status)], at: node.updatedAt ?? 0 });
    }
  }
  for (const run of runs) {
    if (typeof run.bound !== 'boolean' || typeof run.finished !== 'boolean') {
      throw new TypeError('Task rows require boolean bound and finished fields');
    }
    if (run.bound) continue;
    entries.push({
      kind: 'run', run, rank: run.finished ? rank[statusClass(run.status)] : 0,
      at: run.updatedAt || run.endedAt || run.startedAt || 0,
    });
  }
  return entries.sort((a, b) => a.rank - b.rank || b.at - a.at);
}

/** Validate the tagged lookup before crossing the native bridge. */
declare const taskIdentity: unique symbol;
declare const attemptIdentity: unique symbol;
export type TaskNumber = number & { readonly [taskIdentity]: true };
export type AttemptNumber = number & { readonly [attemptIdentity]: true };

function positiveId(value:unknown): number {
  const id = integer(value, 'ledger ID', 1);
  if (id > 2147483647) throw new TypeError('Ledger ID exceeds host range');
  return id;
}
export const taskNumber = (raw: unknown): TaskNumber => positiveId(raw) as TaskNumber;
export const attemptNumber = (raw: unknown): AttemptNumber => positiveId(raw) as AttemptNumber;

export type DetailTarget =
  | { kind: 'task'; number: TaskNumber }
  | { kind: 'attempt'; number: AttemptNumber }
  | { kind: 'node'; planId: string; nodeId: string };

export function detailKey(target: DetailTarget): DetailTarget {
  switch (target.kind) {
    case 'node':
      if (typeof target.planId !== 'string' || !target.planId.trim() ||
          typeof target.nodeId !== 'string' || !target.nodeId.trim()) {
        throw new TypeError('Workflow details require both plan and node IDs');
      }
      return target;
    case 'task':
    case 'attempt': {
      const id = target.number;
      if (typeof id !== 'number' || !Number.isSafeInteger(id) || id <= 0 || id > 2147483647) {
        throw new TypeError('Task and attempt details require a positive integer ID');
      }
      return target;
    }
    default: {
      const unsupported: never = target;
      throw new TypeError('Unknown detail target: ' + JSON.stringify(unsupported));
    }
  }
}

function record(value: unknown): Record<string, unknown> {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) throw new TypeError('Expected an activity record');
  return value as Record<string, unknown>;
}
function integer(value: unknown, field: string, min = 0): number {
  if (typeof value !== 'number' || !Number.isSafeInteger(value) || value < min) throw new TypeError('Invalid ' + field);
  return value;
}
function string(value: unknown, field: string): string {
  if (typeof value !== 'string') throw new TypeError('Invalid ' + field);
  return value;
}
function flag(value: unknown, field: string): boolean {
  if (typeof value !== 'boolean') throw new TypeError('Invalid ' + field);
  return value;
}
function list(value: unknown, field: string): unknown[] {
  if (!Array.isArray(value)) throw new TypeError('Invalid ' + field);
  return value;
}
function state(value: unknown): ActivityStatus {
  if (!isStatus(value)) throw new TypeError('Unknown activity status: ' + value);
  return value;
}

function decodeRun(value: unknown) {
  const row = record(value);
  const common = {
    title: string(row.title, 'title'), kind: string(row.kind, 'kind'), write: flag(row.write, 'write'),
    bound: flag(row.bound, 'bound'), finished: flag(row.finished, 'finished'),
    status: state(row.status), startedAt: integer(row.startedAt, 'startedAt'),
  };
  if (typeof row.number === 'string') {
    if (!/^T[1-9][0-9]*$/.test(row.number) || common.bound || common.finished || common.status !== '进行中')
      throw new TypeError('Invalid temporary activity');
    return { ...common, number: row.number as `T${number}` };
  }
  return { ...common, number: taskNumber(row.number), folder: string(row.folder, 'folder'),
    endedAt: integer(row.endedAt, 'endedAt'), updatedAt: integer(row.updatedAt, 'updatedAt'),
    label: string(row.label, 'label'), attemptCount: integer(row.attemptCount, 'attemptCount', 1),
    result: string(row.result, 'result'), evidence: string(row.evidence, 'evidence'),
    dispatchError: string(row.dispatchError, 'dispatchError'), recoveryBlock: string(row.recoveryBlock, 'recoveryBlock'),
    reviewer: integer(row.reviewer, 'reviewer'), reviewVerdict: string(row.reviewVerdict, 'reviewVerdict'),
    reviewEvidence: list(row.reviewEvidence, 'reviewEvidence').map(ref => string(ref, 'evidence reference')) };
}
function decodeNode(value: unknown) {
  const row = record(value);
  return { id: string(row.id, 'node id'), status: state(row.status), title: string(row.title, 'node title'),
    task: string(row.task, 'task'), deps: list(row.deps, 'deps').map(id => string(id, 'dependency')),
    runNumber: integer(row.runNumber, 'runNumber'), attempts: integer(row.attempts, 'attempts'),
    attemptCount: row.attemptCount === undefined ? undefined : integer(row.attemptCount, 'attemptCount'),
    taskNumber: row.taskNumber === undefined ? undefined : taskNumber(row.taskNumber),
    label: row.label === undefined ? undefined : string(row.label, 'label'), updatedAt: integer(row.updatedAt, 'updatedAt'),
    error: string(row.error, 'error'), result: string(row.result, 'result'), evidence: string(row.evidence, 'evidence') };
}
export function decodeActivity(value: unknown) {
  const payload = record(value);
  const workflows = list(payload.workflows, 'workflows').map(value => {
    const plan = record(value);
    return { id: string(plan.id, 'plan id'), title: string(plan.title, 'plan title'), nodes: list(plan.nodes, 'nodes').map(decodeNode) };
  });
  const kinds = list(payload.kinds, 'kinds').map(value => {
    const row = record(value);
    return { kind: string(row.kind, 'kind'), count: integer(row.count, 'count', 1) };
  });
  return { total: integer(payload.total, 'total'), kinds, workflows, backlog: decodeBacklog(payload.backlog), runs: list(payload.runs, 'runs').map(decodeRun) };
}

const openStates = ['待执行','执行中','受阻','待返工','待验收'] as const;
const backlogStates = [...openStates,'已验收','已取消'] as const;
type OpenTarget = Extract<DetailTarget, {kind:'task' | 'node'}>;
function decodeOpenTarget(value: unknown): OpenTarget {
  const target = record(value);
  if (target.kind === 'task' && Object.keys(target).length === 2) {
    const number = taskNumber(target.number);
    return {kind:'task',number};
  }
  if (target.kind === 'node' && Object.keys(target).length === 3) {
    const planId = string(target.planId,'plan ID'), nodeId = string(target.nodeId,'node ID');
    if (planId.trim() && nodeId.trim()) return {kind:'node',planId,nodeId};
  }
  throw new TypeError('Expected an accountable task or workflow node');
}
export function decodeBacklog(value: unknown) {
  const source = record(value), counts = record(source.counts), open = record(source.open);
  const seen = new Set<string>();
  if (Object.keys(counts).length !== backlogStates.length || Object.keys(open).length !== openStates.length) {
    throw new TypeError('Invalid backlog state set');
  }
  const groups = backlogStates.map(status => {
    const count = integer(counts[status],status);
    if (status === '已验收' || status === '已取消') return {status,count};
    const targets = list(open[status],status).map(decodeOpenTarget);
    if (targets.length !== count) throw new TypeError('Backlog count and members differ: ' + status);
    for (const target of targets) {
      const key = JSON.stringify(target);
      if (seen.has(key)) throw new TypeError('Duplicate backlog target');
      seen.add(key);
    }
    return {status,count,targets};
  });
  return {groups, attempts:integer(source.attempts,'attempts'),
    unclassifiedLegacyParents:list(source.unclassifiedLegacyParents,'unclassifiedLegacyParents').map(n=>integer(n,'parent ID',1))};
}
