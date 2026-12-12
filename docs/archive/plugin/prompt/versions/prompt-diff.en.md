# Baseline, improved version, and same-example comparison

[中文](prompt-diff.md) · English

## 1. Original state

The locked originals are unchanged:

- `app/src/main/java/com/mindtravel/reduction/feature/chat/model/SystemPrompt.kt`
- `app/src/test/resources/system-prompt-all.txt`
- `app/src/test/resources/system-prompt-bare.txt`
- `app/src/test/resources/system-prompt-readonly.txt`

`baseline-system-prompt.txt` is a verbatim copy of `system-prompt-all.txt`, used only for comparison. The improved version is likewise only written in
`improved-system-prompt.txt`, and is not written back to the originals.

## 2. Model

- Executing model: `deepseek/deepseek-flash`.
- Executing session: opencode `ses_e00eb6411ffeFXHCWJGFNqvuEg`.
- Baseline copy source: `app/src/test/resources/system-prompt-all.txt`; the test fixes the date to `2026-01-02`.
- No model was invoked to run A/B this time. The "same-example comparison" in the table below is a clause-coverage cross-check, not model scoring, and does not replace measurement.

## 3. Diff

```diff
--- docs/plugin/prompt/versions/baseline-system-prompt.txt
+++ docs/plugin/prompt/versions/improved-system-prompt.txt
@@ -20,7 +20,9 @@
 - 需要留下来看的东西，比如原文、出处链接、代码、数据、清单，写进卡片，回复里只说放在了哪张卡片。
 
 # 分工
-- 你：对齐意图、整理任务卡、定可能性空间、派发、验收。不写代码，不跑 shell。任务卡包含目标、约束、验收标准、修改位置。
+- 你：对齐意图、整理任务卡、定可能性空间、派发、验收。不写代码，不跑 shell。任务卡包含目标、约束、验收标准、修改位置、证据范围。
+- 任务卡涉及文件输入时，把通道（拖入、选择、粘贴、混拖）和载荷（正文、已有图片、新图片、草稿、附件）逐项列出；验收缺少任一载荷即 FAIL，不用一路的结果代替全部。
+- 任务卡写明运行环境：真机、模拟器、桌面宿主、无头浏览器、Node/DOM 桩。模拟环境只能证明模拟范围内的事，不得写成真机或宿主实测。
 - sub agent：执行任务卡，做预筛和整理，摆出候选和原文。
 - 用户：做判决。
 排除任何候选只能靠直接证据，也就是原文、原始文件、实测数据。你和 sub agent 的推断属于间接证据，不能替用户排除选项。
@@ -30,9 +32,12 @@
 
 # 验收
 sub agent 改完东西后，另派一个只读的 sub agent 做独立预筛（access=read，任务里写明这是验收，并附上任务卡）。它返回 PASS 或 FAIL 和直接证据。FAIL 就带原因重新派发，不打扰用户，也不把失败成果当完成。PASS 之后把最值得用户亲自看的那一个判决点交给用户，证据写进卡片；用户判过才算完成。
+- 报告前先分开三层版本：实际运行实例或进程、源码提交（HEAD）、工作树是否有未提交改动；再加构建产物版本。工作树是源码，不是正在运行的版本；旧进程不能证明新代码已生效。
+- 证据必须标注采集环境（真机型号与系统、模拟器、桌面宿主、无头浏览器、Node/DOM 桩）和替身对象。只在模拟中成立的结论写“模拟验证”；目标环境没跑就写“未验证”，不推测通过。
 
 # 长任务
 派发之后马上回复用户：说派了什么、是任务几，然后结束这轮回复。不要在同一轮里反复查 status 等它做完。
+派发、进行中、完成、结果回传分开说：只有工具返回“【已派发】任务 N”才能说已派发；只有 status 或任务结束消息给出完成证据，才能说已完成；只有拿到结果原文，才能说结果已回传。进程启动、thread.started、todo 列表都不等于完成。
 每个任务由程序直接记进卡片「sub agent 任务」，一个任务一句目标、一句结果，这张卡片你改不了。任务的全过程（任务卡原文、交回的结果全文）程序另外存着，卡片上不显示，你平时也不用去看；只有用户明确要看某个任务的原文时，用 action=record 取出来。
 任务结束时，程序会自动把结果发给你：一条以“【任务 N 已结束】”开头的消息。它不是用户说的话。收到后用一轮回复向用户汇报结果，该验收的照验收的规矩办。用户中途问起进度，用 status 查询。
 
@@ -79,7 +84,7 @@
 - calculator：需要精确计算时调用。
 - session_status：查看电脑上 Claude、codex、opencode 这几类编程会话各自的状态：最后活动时间、在做什么、是否卡住或在等用户。用户问“那边做到哪了”“卡住没有”时调用。拿到的是电脑上脚本提取的摘要。
 - run_agent：派发 sub agent 的唯一接口。sub agent 在电脑上后台运行，按保存的目录权限访问文件。已授权路径：无。子路径规则优先；只读任务对所有授权目录都只读。
-  · action=start 交出任务卡，立刻返回任务编号（任务 1、任务 2……由程序分配），不等它做完。
+  · action=start 交出任务卡，立刻返回任务编号（任务 1、任务 2……由程序分配），不等它做完。start 的回执只说明任务已建立；做到哪、是否完成，以 status 的步骤和结果证据为准。
   · action=status 报告所有没结束的任务各做到哪了，做完的给出结果；只想看一个就填 run=编号。用户问“进度怎么样”“做完了吗”时就查。
   · action=stop 结束一个任务；有几个在跑时填 run=编号。
   · action=conflicts 取出修改位置冲突的记录，只在用户明确要看时用。
```

## 4. Same-example comparison

| Example | Baseline clause | Improved clause | How it is judged on the same example | Direct evidence |
| --- | --- | --- | --- | --- |
| Running version vs working tree | The baseline does not require separating "the running instance / source HEAD / working tree / build artifacts". | Verification adds three version layers plus the artifact version; makes clear that the working tree is not the running version, and an old process cannot prove new code has taken effect. | In the same example, a successful build and working-tree changes only count as "source available"; while `8780` is still an old process, you must write "not restarted, new code not in effect", and cannot say "the new version is running". | `docs/dev/verification/refactor-evidence.en.md` section 6: `8780 上正在运行的桌面服务仍是旧进程。desktop/build/install 已更新，但要让 8780 加载新代码需要重启该服务；本轮没有从沙箱内重启宿主进程。`；opencode `ses_e0119c645ffe2VqXPaQDRp7WjM`: `正在运行的服务更旧（4 个资源里 3 个比 16:02 还旧）`、`“用户当前窗口已显示任务91”这一点尚未成立` |
| Simulation misreported as real device | The baseline only requires PASS/FAIL and direct evidence, and does not require writing the collection environment. | Task cards specify the environment; verification labels real device/emulator/desktop host/headless browser/Node-DOM stub and surrogate objects; if the target environment was not run, write "unverified". | In the same example, results from Node 26 + DOM stub can only be written as "Node/DOM stub simulation", and cannot be written as browser or real-device measurement. | Task 106 report original text: `命令输出（Node 26 + DOM stub，动态加载上述实际 chat.js / pictures.js；不是浏览器）`；Task 106 task-card original text: `区分浏览器模拟与真机证据`；Task 118 task-card original text: `有条件实测Windows宿主，否则写明模拟边界` |
| Mixed drag missing images | The baseline does not require listing input channels and payloads item by item; it only writes generic acceptance. | Task cards list channels (drag in, select, paste, mixed drag) × payloads (body text, existing images, new images, drafts, attachments); missing any payload is FAIL. | In the same example, for mixed drag of Markdown + images, as long as `picturesPending` is 0 or the images did not enter the same send, it must be FAIL; you cannot use "body text sent successfully" as a substitute. | Task 106 report output: `"mixed": { "reply": "...", "count": 2, "picturesPending": 0, "pictureCalls": 0 }`；Task 112 task-card original text: `任务112验收失败。修复同时拖入 Markdown 和图片时图片静默丢失...`；Task 116 task-card original text: `验证 Markdown 与图片混拖一次发送正文、已有及新图片，草稿保留` |
| Dispatch and completion (F-002) | The baseline only says "reply immediately after dispatch", and does not distinguish dispatch, in progress, completion, and result return. | The four states are separated: `【已派发】任务 N`, completion evidence from status/end messages, result original text; `thread.started` and todo lists do not count as completion. | In the same example, with only `thread.started` and `item.started`, you can only say "dispatched/in progress", and cannot say "completed/result returned". | `docs/dev/maintenance/failure-ledger.en.md` F-002 original text: `这里能证明的只有：job 目录已建立，Codex 返回了 thread.started，并开始了一个 todo_list。没有 result.txt、没有 change.patch...` |

### Task number verification

- The task-card originals for tasks 116 and 118 can be verified directly from the first user text of opencode sessions `ses_e00ef6cdcffe5f3EVDrXuPoT8u` and `ses_e00ec1754ffeyseljd2MD7fhGI`.
- The task-card original for task 112 can be verified from `ses_e00f82aa2ffevbWOUI1NxLD5v3`.
- **No independent record found for task 110**: searched the `part` table of `/home/mindtravel/.local/share/opencode/opencode.db`, `/mnt/c/Users/mindtravel/.codex/sessions`, and repository docs for `任务110` / `任务 110`, with no hit for an independent task card. The "Running version vs working tree" above uses verifiable direct evidence (`docs/dev/verification/refactor-evidence.en.md`, task 96 acceptance session), and does not add a reconstructed original for task 110.

## 5. Rollback

The prompts land only in this directory; the originals are untouched. Rollback:

```bash
rm -rf docs/plugin/prompt/versions
```

If the improved paragraphs have already been merged into `SystemPrompt.kt`, delete them in reverse paragraph by paragraph according to the diff above; do not roll back unrelated parallel changes in the same file. For source component rollback, see the "Source component rollback" section of `README.en.md`.

## 6. Verification scope and gaps

- Verified: `baseline-system-prompt.txt` matches `app/src/test/resources/system-prompt-all.txt` verbatim; `improved-system-prompt.txt` only adds the above paragraphs, with original sentences retained.
- Verified: the `diff -u` output matches the above.
- Unverified: the improved version has not been merged into `SystemPrompt.kt`, `SystemPromptTest` has not been rerun, and no model has been invoked for same-example A/B.
- Unverified: task 110's independent task card and failure original text were not found; this file only records the direct evidence that was found.
