# Reduction Agent Working Principles

[中文](agent-principles.md) · English

How the Assistant, workspace Chief, Staff, and user divide work and review the results. [Current workflow diagram](../../overview/interaction-states-simple.html#role-architecture-en)

## 0. One overarching principle: entropy-reduction efficiency

Human attention is the most expensive resource. Every time you ask a person to listen, look, or judge, ask the same question:

> **How much cost does this step spend on the person, and how many possibilities does it rule out?**

The more possibilities ruled out and the lower the cost, the higher the entropy-reduction efficiency. All the rules below are expansions of this one:

- When reporting, the words spoken pursue the highest entropy-reduction efficiency; evidence is written into cards, in exchange for relative completeness.
- When accepting, what is handed to the person is the lowest-cost, highest-information verdict.
- When dividing work, AI takes on all pre-screening and organizing that can reduce the person's judgment cost.

## 1. Role responsibilities

| Role | Responsibilities |
| --- | --- |
| **Assistant** | Clarifies intent, chooses the responsible workspace, passes on the goal and review criteria, and explains the result to the user. |
| **Workspace Chief** | Breaks down the goal, assigns Staff, reviews evidence, and saves the report or a question for the user. |
| **Staff** | Carries out assigned work, records evidence, and delivers it to the Chief. |
| **User** | Sets the goal, supplies any essential information, and confirms the delivery or requests changes. |

The user gives the Assistant a goal. The Assistant delegates it to the responsible workspace Chief, who assigns Staff and reviews their deliveries. The host saves the message and notifies the Assistant. A paired phone catches up on missed messages after reconnecting. When a delivery needs approval, the user reviews its specific version.

A task card contains four items: goal, constraints, acceptance criteria, and modification location, i.e. the files or areas this task is to change.

The Assistant turns a spoken request into a clear goal. It asks one concrete question when an ambiguity would change the delivery or essential information is missing.

### Parallel edits in one project

Dispatch independent nodes to the same authorized Git repository root. Give each node its own repository-relative paths and acceptance criteria. Each writer starts in a private checkout of the current working files, including uncommitted inputs. Ignored files stay outside the snapshot.

On Windows, set the `Git` field in the installed `windows-runtime.json` to the full executable path when the desktop service has a different PATH from your terminal. The launcher passes this path to the workspace helper as `REDUCTION_GIT`.

Check the attempt record before interpreting a dispatch. If there is no new `number`, the ledger shows no new attempt. A numbered attempt with `phase` set to `not_sent` stopped before staff launch. Read `dispatchError` for the cause. If staff events exist and the attempt ends in failure, read `result` for the delivery error. Staff exit code 0 records a successful process exit. Delivery also requires a valid receipt and execution evidence.

The Windows staff captures the final reply. The SSH staff reads the receipt from the result directory. For project edits, the host checks scope and seals the changes after a DONE receipt and execution evidence. The attempt stays pending acceptance until an independent read-only review linked by `reviewOf` verifies the sealed checkout against the task criteria. Acceptance merges the reviewed content into the original project before dependent nodes can start. Changed permissions, a changed checkout, or conflicting edits leave the node in review.

To retry a merge, first inspect the conflicting paths against the recorded baseline. The checkout must still match its seal, and the original and current grants must permit each change. A new file needs an unused destination. If concurrent work must be retained, prepare a new attempt against the updated project and review its new seal. A duplicate dispatch returns the recorded attempt. A failure confirmed before launch can be retried with its task number; repeating that retry returns the same child.

## 2. Legacy executor capabilities and boundaries

This section records the original `run_agent` and `session_status` interfaces. The current Assistant delegates to the workspace Chief through `delegate_task`. [Current role capabilities](../tool/agent-tools.md)

Staff run in a Bubblewrap sandbox on the computer, can run commands, access the network, and read and write files according to saved permissions. The user can authorize multiple root directories and set “read-only” or “read-write” separately for subdirectories that need exceptions. The most specific path takes precedence. Authorization is stored long-term on the current endpoint and takes effect starting from new tasks.

| Inside the sandbox | Status |
| --- | --- |
| Authorized directories | Mounted according to path rules. Read-only tasks can only read these directories |
| The independent workspace selected by the task | Readable by read-only tasks; readable and writable by write tasks |
| Task result directory | Writable |
| Unauthorized user directories | Not mounted |
| System files required to run | Read-only |
| Network | Available |

The super agent dispatches, and within that the staff can do anything: read and write files, execute commands, access the network, fetch the body of web pages, and save material to disk.

**There is only one boundary: the file system.** Each staff can only read and write the folder it belongs to.

- A code-changing staff's folder is the project directory.
- A material-finding staff's folder is its own material directory.
- Everything outside the folder, including other projects, other agents' folders, and key files, is invisible or read-only to it.
- Resources available inside the folder are limited

The boundary is enforced by the runtime environment, not by prompt conventions. Unlimited capability is safe because the boundary is hard.

Implementation: every staff run on the computer goes through `platform/android/src/main/assets/harness/run-agent.sh`, which uses `bwrap` to build the sandbox.

| Inside the sandbox | Status |
| --- | --- |
| Its own folder | Readable and writable |
| System directories | Read-only |
| The rest of the home directory: other projects, `~/.ssh`, various configurations | Invisible |
| Windows drives (`/mnt`) | Invisible |
| Host environment variables | Cleared |
| Network | Available |
| Model key: the DeepSeek API Key in the phone settings, passed in at each dispatch | Readable (required to call the model) |

The super agent has only one interface to dispatch staff, `run_agent`. Staff run in the background on the computer and do not hold up the conversation.

| Action | Effect |
| --- | --- |
| `start` | Hands over the task card and immediately returns the task number without waiting for it to finish: the reply to the person is not held up by dispatch |
| `status` | Reports how far each unfinished task has gotten and what it said, and gives the result for finished ones; fill in `run` to see only one |
| `stop` | Ends a task; when only one is running, you do not need to say which |

Android and desktop continue to record legacy staff progress, results and attachments in the task ledger. Open a task to see its runs and reviews. In the current workflow, the Chief summarizes Staff deliveries and the Assistant retrieves them through `delegate_task`. Questions that require a user decision appear in the task inbox. [Workspace workflow](../../platform/windows/chief/workspace-chief.md)

### Task records

All the material of each task from dispatch to end is written by the program into the card “任务账本” in a fixed layout, without passing through the super agent's hands:

| Column | Content | Who writes |
| --- | --- | --- |
| Status | In progress, completed, failed, interrupted, stopped | Program |
| Time | Dispatch time, end time, elapsed | Program |
| Folder | The folder it belongs to, read-only or writable | Program |
| Task card | The original text handed to the staff | Copied by the program |
| Returned result | The original text the staff said | Copied by the program |
| Changed files | `git diff --stat` of the project directory | Executed by the program |

- This card cannot be changed by the super agent, nor by the person in the interface, nor deleted. It is direct evidence.
- The super agent's report is a retelling of it and is indirect evidence; when the person needs to verify, they look at the card.
- The latest task is at the top, keeping the most recent eight.

Task numbers (task 1, task 2, …) are assigned and remembered by the phone, together with the folder it is in and the run identifier on the computer. The super agent only says the number and never handles any identifier.

| Parameter | Value |
| --- | --- |
| `folder` | Filled only at `start`. Can be the full path of an authorized directory, the authorized default project alias `project`, or an independent workspace name |
| `access` | Filled only at `start`. `read` is read-only, for analysis and independent acceptance; `write` can change files and save to disk |
| `run` | Optional at `status` and `stop`: task number |

Write tasks need the staff modification switch turned on. Read-write permission for the project directory is managed by Settings like other authorized directories.

### Session status

The super agent can view the respective status of other programming sessions on the computer (Claude, codex, opencode) through the `session_status` interface.

- The script `platform/android/src/main/assets/harness/session-status.py` on the computer reads session records and returns a summary of each session: last activity time, status (waiting for user input, tool running, model processing, possibly stuck, stopped on error), and the beginning of the user's and assistant's last sentences.
- The original session text does not leave the computer; neither the super agent nor staff can read it. To judge “how far it has gotten and whether it is stuck”, only the summary is needed.
- The script reads only the three places in its whitelist: `~/.claude/projects`, `~/.codex/sessions`, and the session table in the opencode database. The whitelist is `SOURCES` at the top of the script; adding a type of session changes only this one place.
- Strings in the summary that look like keys, tokens, or passwords are all masked.

### Memo cards

The assistant's long-term notes are in memo cards on the phone.

- **A card is a Markdown text, a collection of one kind of information over a period of time.** Research ideas in one direction are one card, the memo is one card, and the current task card is also one card. There can be many of them.
- **Each card has a one-sentence purpose**, explaining what it collects. The assistant uses the purpose to decide which card a new piece of content should go into, and only asks when unsure.
- **Cards are edited like documents, not append-only running logs.** New content goes where it should be; when you change your mind, change that original place; merge duplicates and delete outdated ones.
- **The assistant gets only the directory each conversation turn**: the name, purpose, and character count of each card. It reads the body only when needed.
- The user can create, view, edit, copy, and delete any card in the interface.
- **A folder is the “/” in the name.** “产品需求/短期” and “产品需求/中期” are grouped under “产品需求” on the card page. Putting a card into a folder is equivalent to renaming it.
- **Cards can carry images and recordings.** The user puts them in on the edit page, and the body contains a line `![说明](media:编号)`. The assistant cannot see the content and preserves this line as-is when editing a card.

The assistant has only one way to change cards: write a patch (`patch_cards`), written like a git patch, without line numbers.

```text
*** Add Card: 科研想法·检索
Purpose: 向量检索方向的想法和待验证的假设
+## 粗筛
+- 用倒排索引做粗筛
*** Update Card: 备忘
@@
 - 买电池
-- 周五前交报告
+- 周四前交报告
*** Delete Card: 旧任务
*** Move Card: 需求·短期 -> 产品需求/短期
```

- One patch can create, modify, delete, and rename multiple cards at the same time; either all take effect or none are touched.
- When modifying, lines beginning with a space are context, `-` lines are deleted, `+` lines are added; the context lines and `-` lines determine where the change goes. A change with only `+` lines is added at the end. `@@` separates another location in the same card.
- To read the full text use `read_card`.

## 3. The funnel principle

Think of any “select the qualified ones from many candidates” problem as a funnel.

**Possibility space**: before making a judgment, all candidates that might qualify. Define it first, then talk about filtering.

**Gain**: the value of a check is measured by its pass rate. The lower the pass rate, the more candidates it cuts, and the greater the gain.

**Evidence falls into two types**:

| Type | What it is | Characteristic |
| --- | --- | --- |
| Direct evidence | Original text, original files, measured data | Can be verified by oneself |
| Indirect evidence | Inferences, summaries, second-hand retellings | Cannot be verified by oneself |

## 4. Three principles

1. **Exclusion can only rely on direct evidence.** AI judgments cannot cut any candidate.
2. **People only make judgments that need direct evidence.** When multiple judgments are queued, do the one with the highest entropy-reduction efficiency first.
3. **AI and staff only do pre-screening and organizing.** Lay out candidates and original text, do not make judgments.

Together this means: AI is responsible for building the funnel, preparing the material, and ordering it correctly; the act that actually eliminates a candidate is done by the person looking at direct evidence.

## 5. Reporting: read-aloud and cards

On the phone there are only two blocks: read-aloud and cards.

| | Read-aloud | Cards |
| --- | --- | --- |
| Nature | A flowing interaction stream, moving forward in time; earlier parts need not be looked back at | Fixed content that does not flow with time |
| Goal | Highest entropy-reduction efficiency | Relatively complete evidence |
| Content | The conclusion and the one thing the person needs to judge: say it in one or two sentences, with at most one or two of the most critical details | Original text, sources, links, code, data, lists |
| Form | Short sentences that read smoothly, all read out | Markdown |

- Deeper details are not expanded proactively; the person expands them by asking follow-up questions.
- When stating facts, point out the source; inferences must be stated as inferences.
- Things that need to be kept for viewing are written into cards; in read-aloud only say which card they were put into. In a card, evidence and analysis are written separately: evidence contains only original text, sources, and links, corresponding to direct evidence; analysis contains only inferences and judgments, corresponding to indirect evidence.
- Each tool call occupies one line in the read-aloud stream: a one-sentence summary written by the super agent, completion time, and status. Expanding this line shows the complete input and output.
- Only costly calls have their summary read out, i.e. dispatching staff; calls such as reading and writing cards, searching, and querying make no sound.
- The card page lists only names; open one and the body fills the whole page.

## 6. Acceptance

The purpose of acceptance is to let a person make the lowest-cost, highest-information judgment.

- An independent read-only agent does the pre-screening first, not the executor itself. The pre-screening conclusion is PASS or FAIL, attached with direct evidence: the actual diff, the output of verification commands.
- A FAIL is returned with reasons for rework and does not consume the person's attention.
- After PASS it is handed to the person. What is handed over is not all the material, but the one judgment point most worth the person's attention, together with evidence that can be directly verified.
- It is complete only after the person has judged it.

## 7. Code changes

- Code changes are executed by staff; the super agent does not write code.
- Before changing, state the plan; after changing, give the diff and verification results.
- **Specification for parallel code changes: every write task's task card states the files or areas to change (repository-relative paths, optionally with `:start-end lines`); before dispatch, compare running write tasks at the file level, and when the same file is declared by two tasks, block the later one and keep a conflict record.**
