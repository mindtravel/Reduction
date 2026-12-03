# 基线、改进版与同例比较

中文 · [English](prompt-diff.en.md)

## 1. 原稿状态

锁定原稿未改：

- `app/src/main/java/com/mindtravel/reduction/feature/chat/model/SystemPrompt.kt`
- `app/src/test/resources/system-prompt-all.txt`
- `app/src/test/resources/system-prompt-bare.txt`
- `app/src/test/resources/system-prompt-readonly.txt`

`baseline-system-prompt.txt` 是 `system-prompt-all.txt` 的逐字副本，只用于对照。改进版也只写在
`improved-system-prompt.txt`，没有写回原稿。

## 2. 模型

- 执行模型：`deepseek/deepseek-flash`。
- 执行会话：opencode `ses_e00eb6411ffeFXHCWJGFNqvuEg`。
- 基准副本来源：`app/src/test/resources/system-prompt-all.txt`；测试把日期固定为 `2026-01-02`。
- 本次没有调用模型跑 A/B。下表的「同例比较」是条款覆盖对照，不是模型评分，也不替代实测。

## 3. 差异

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

## 4. 同例比较

| 例子 | 基线条款 | 改进条款 | 同例怎么判 | 直接证据 |
| --- | --- | --- | --- | --- |
| 运行版本与工作树 | 基线没有要求分开「正在运行的实例 / 源码 HEAD / 工作树 / 构建产物」。 | 验收新增三层版本加产物版本；明确工作树不是运行版本，旧进程不能证明新代码已生效。 | 同一例子中，构建成功与工作树改动只能算「源码可用」；`8780` 仍在旧进程时必须写「未重启，新代码未生效」，不能说「新版已运行」。 | `docs/dev/verification/refactor-evidence.md` 六：`8780 上正在运行的桌面服务仍是旧进程。desktop/build/install 已更新，但要让 8780 加载新代码需要重启该服务；本轮没有从沙箱内重启宿主进程。`；opencode `ses_e0119c645ffe2VqXPaQDRp7WjM`：`正在运行的服务更旧（4 个资源里 3 个比 16:02 还旧）`、`“用户当前窗口已显示任务91”这一点尚未成立` |
| 模拟误报真机 | 基线只要求 PASS/FAIL 和直接证据，没有要求写采集环境。 | 任务卡写明环境；验收标注真机/模拟器/桌面宿主/无头浏览器/Node-DOM 桩和替身对象；没跑目标环境就写「未验证」。 | 同一例子中，Node 26 + DOM stub 的结果只能写「Node/DOM 桩模拟」，不能写成浏览器或真机实测。 | 任务 106 报告原文：`命令输出（Node 26 + DOM stub，动态加载上述实际 chat.js / pictures.js；不是浏览器）`；任务 106 任务卡原文：`区分浏览器模拟与真机证据`；任务 118 任务卡原文：`有条件实测Windows宿主，否则写明模拟边界` |
| 混拖漏图 | 基线没有要求把输入通道和载荷逐项列出；只写通用验收。 | 任务卡列出通道（拖入、选择、粘贴、混拖）×载荷（正文、已有图片、新图片、草稿、附件）；缺任一载荷即 FAIL。 | 同一例子中，混拖 Markdown+图片只要 `picturesPending` 为 0 或图片没有进入同一次发送，就必须 FAIL，不能用「正文发送成功」代替。 | 任务 106 报告输出：`"mixed": { "reply": "...", "count": 2, "picturesPending": 0, "pictureCalls": 0 }`；任务 112 任务卡原文：`任务112验收失败。修复同时拖入 Markdown 和图片时图片静默丢失...`；任务 116 任务卡原文：`验证 Markdown 与图片混拖一次发送正文、已有及新图片，草稿保留` |
| 派发与完成（F-002） | 基线只写「派发之后马上回复」，没有区分派发、进行中、完成、结果回传。 | 四种状态分开：`【已派发】任务 N`、status/结束消息的完成证据、结果原文；`thread.started` 和 todo 列表不算完成。 | 同一例子中，只有 `thread.started` 和 `item.started` 时只能说「已派发/进行中」，不能说「已完成/结果已回传」。 | `docs/dev/maintenance/failure-ledger.md` F-002 原文：`这里能证明的只有：job 目录已建立，Codex 返回了 thread.started，并开始了一个 todo_list。没有 result.txt、没有 change.patch...` |

### 任务编号核对

- 任务 116、118 的任务卡原文可从 opencode 会话 `ses_e00ef6cdcffe5f3EVDrXuPoT8u`、`ses_e00ec1754ffeyseljd2MD7fhGI` 的首条用户文本直接核到。
- 任务 112 的任务卡原文可从 `ses_e00f82aa2ffevbWOUI1NxLD5v3` 核到。
- **任务 110 未找到独立记录**：在 `/home/mindtravel/.local/share/opencode/opencode.db` 的 `part` 表、`/mnt/c/Users/mindtravel/.codex/sessions` 和仓库文档中检索 `任务110` / `任务 110`，没有命中独立任务卡。上面的「运行版本与工作树」使用能核到的直接证据（`docs/dev/verification/refactor-evidence.md`、任务 96 验收会话），没有补写任务 110 的原文。

## 5. 回退

提示词只落在本目录，原稿未动。回退：

```bash
rm -rf docs/plugin/prompt/versions
```

如果已经把改进段落合入 `SystemPrompt.kt`，按上面的 diff 逐段反向删除；不要回滚同一文件里与本任务无关的并行改动。源码组件回退见 `README.md` 的「源码组件回退」。

## 6. 验证范围与缺口

- 已验证：`baseline-system-prompt.txt` 与 `app/src/test/resources/system-prompt-all.txt` 逐字一致；`improved-system-prompt.txt` 只增加上述段落，原句保留。
- 已验证：`diff -u` 输出与上面一致。
- 未验证：没有把改进版合入 `SystemPrompt.kt`，没有重跑 `SystemPromptTest`，没有调用模型做同例 A/B。
- 未验证：任务 110 的独立任务卡和失败原文没有找到；本文件只记录查到的直接证据。
