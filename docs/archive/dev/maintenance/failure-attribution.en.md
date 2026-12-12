# Failure retrospective attribution rules

[中文](failure-attribution.md) · English

This document only specifies “how to record, how to attribute, and what to change”; it does not change any prompt, nor any card locked by the user. Actual records are written in `docs/dev/maintenance/failure-ledger.en.md`.

## 1. Fields of a failure record

Every failure record must have the following fields. For fields without evidence, write “not found”; do not fill in inference as fact.

| Field | Requirement |
|---|---|
| `id` | Fixed number, e.g. `F-001`. Append-only; never change. |
| `Time` | Local time when the failure occurred, with time zone, precise to the second; also retain the UTC time from the original log. |
| `Tool` | Tool name, or write “the assistant's own reply”. When multiple tools are involved, write the primary tool. |
| `Input summary` | Summary of the command, parameters, or task card actually sent. Keys, tokens, and passwords are always masked. |
| `Verbatim failure` | Copy the error, exit code, tool return, or assistant's original words verbatim. Do not rewrite or summarize. |
| `Evidence source` | Session id, message/part id, absolute path and line number of the log file, path of the command output file. At least one place must be directly openable for verification. |
| `Attribution category` | One of `prompt`, `protocol`, `environment`; when there are genuinely multiple causes, write “primary: X; secondary: Y”. |
| `Reasoning` | Explain why it is attributed to this category; must cite the verbatim failure above. |
| `Suggested fix` | Specific to the file, line number, field, or configuration item. Write suggestions only; do not change automatically. |
| `Disposition status` | `to fix`, `fixed pending verification`, `verified`, `won't fix`. |
| `Verification method` | What command, test, or raw output proves the problem is gone after the fix. |

## 2. Attribution triage rules

For a process with a documented state machine, record the first divergent edge, its document, the event sequence, and the expected and observed evidence. For example, H03 returned the named card body and the second model request at H05 contained only its title. If the diagram omits the case, record the last known state and the missing event, then add the transition and its test. [State machine tests and failure locations](../../../../dev/checks/support/model/README.md)

First ask one question: **If this happened again, which layer would need to change for it not to recur?**

- **prompt**: The tool itself works normally, and the model has enough information, but the system prompt, tool description, or task-card wording causes the model to say the wrong thing, do the wrong thing, or omit something. Change the prompt, tool description text, or task-card template. Do not change cards already locked by the user.
- **protocol**: The tool lacks fields, lacks precondition checks, errors cannot be read structurally, or the return value makes it impossible to tell success/failure/in progress. Change tool parameter definitions, parameter validation, error codes, return structure, and corresponding tests. Changing only the explanatory text is not enough.
- **environment**: Missing login state, missing configuration file, no network, missing permission, read-only directory, runtime does not exist. Record it in environment configuration or runtime prerequisites; do not work around it by changing the prompt.

Rule details:

1. When multiple causes coexist, split into multiple records; if it is truly one chain, mark “primary/secondary” and do not merge it into a vague conclusion.
2. Attribution looks at “direct evidence”, not who sounds more reasonable. Whichever layer the verbatim failure points to is the layer it belongs to.
3. Environment issues should also be recorded, but the record must clearly state “what is missing, where to configure it, and how to verify it”; do not write the key itself.
4. Protocol issues must include an executable validation or test suggestion; merely writing “the description is unclear” still counts as prompt.
5. When the original record cannot be found, write “not found” and list which sessions, logs, files, and time ranges were checked. Do not use “probably” to fill in the original text.
6. Records are append-only. The verbatim failure in old records is not changed; subsequent conclusions go in “follow-up” or a new record.

## 3. Where to write

- Human-readable records and the to-fix list: `docs/dev/maintenance/failure-ledger.en.md`.
- Environment prerequisites: the instructions for `docs/dev/DEVELOPMENT.en.md`, `dev/local/local.env.example`, `~/.config/reduction/development.json`; do not write real keys.
- Prompt suggestions: only write “which file and which section to change”; do not directly change `SystemPrompt.kt` or locked cards.
- Protocol suggestions: clearly state the target file, fields, validation, and tests; do not automatically change the implementation.
- Do not copy raw evidence to multiple places; give paths and line numbers in the record to avoid distortion from retyping.

## 4. Handling order for a new failure

1. Save the verbatim failure, command, exit code, time, and session location on the spot.
2. Determine whether it is really a failure: user cancellation, expected rejection, and intentional failures in tests do not count.
3. Attribute according to Section 2; split multiple causes.
4. Append to `docs/dev/maintenance/failure-ledger.en.md` and update the to-fix list.
5. Submit suggestions only; changes are executed separately after human confirmation.
6. After the fix, change the status to “verified” and attach verification output.

## 5. Record template

````markdown
### F-XXX 一句话标题

- 时间：
- 工具：
- 输入摘要：
- 失败原文：
  ```
  原文
  ```
- 证据出处：
- State machine (when applicable): document and edge ID / event sequence / expected / observed
- 归因分类：
- 判断理由：
- 建议改法：
- 处置状态：
- 验证方式：
- 题述核对：命中 / 部分命中 / 未查到（写明查过的范围）
````
