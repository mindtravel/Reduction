# 模型可见文字目录

模型看到的工具说明、字段说明和失败提示，现在都放在一个带 id 的目录里：

```text
runtime/api/resources/prompts/catalog/
  catalog.json                    # 条目清单：id、版本、文件、摘要、状态
  tool/web_search/description.txt # 一个条目一个文件
  tool/submit_reply/param/spoken.txt
  tool/read_more/note.txt
  harness/superagent-beta/master.txt
```

改一句话时，打开对应 `.txt` 改正文，按下面的步骤更新版本和摘要即可。Kotlin 只引用 id，不再内联正文；测试从目录读取文字，也不写死某句话。

## 为什么不另开模块

目录放在 `runtime:api` 的 resources 里，和 `ToolSpec`、`PromptResource` 这些模型协议放在同一个模块。所有工具插件本来就直接依赖 `runtime:api`，因此不需要给 `plugin/tool/**`、`runtime/tool`、`plugin/standard/chat` 增加新的 Gradle 依赖边，也不需要多一个只在启动时用一次的模块。资源随 `runtime:api` 一起打包，运行时从 classpath 按 id 读取。

`plugin/harness/superagent/**` 的提示词正文暂时留在该模块自己的资源里，不进入这个目录。

工作流提示词、技能和用户可在「卡片 → 提示词」里改的正文已经由 `plugin/skill` 的 `PromptPack` 按 id 管理，这里不重复搬一份。这个目录负责此前写死在 Kotlin 里的工具说明、字段说明、失败提示，以及 beta 主提示词。

## 条目规则

- **id 稳定**：一旦发布就不再改名。层级用 `/`，段内用字母、数字、`_`、`.`、`-`。工具条目用 `tool/<工具名>/description` 和 `tool/<工具名>/param/<参数名>`；运行机制用 `runtime/<模块>/...`；beta harness 用 `harness/superagent-beta/...`。
- **version 递增**：只改正文时把 `version` 加一，方便对照发布记录。
- **sha256**：记录搬迁时正文的字节摘要。它不是运行时校验，用户配置和卡片里的覆盖照常生效；它用来证明这次搬家没有改字，也提示后来的改动是不是有意为之。
- **status**：`referenced` 表示代码正在引用；`draft` 表示用户草稿、暂时没有代码读取。测试要求每个 `referenced` 条目都被引用，未引用的条目必须明确标成 `draft`。
- **占位符**：长结果这类带运行时数字的提示用 `{name}`、`{number}` 这样的占位符。代码传入值以后，剩下的占位符会让加载失败，避免模型看到没填的模板。

## 改文字的步骤

1. 找到 `catalog.json` 里对应的 id，打开同目录的 `.txt`。
2. 只改正文，`version` 加一。
3. 运行 `node dev/build/prompts/update-model-text-catalog.mjs` 刷新 `sha256`。
4. 跑测试，确认没有空 id、重复 id 或漏填的占位符。

```bash
export JAVA_HOME=/home/mindtravel/tools/jdk-17.0.2
export ANDROID_HOME=/home/mindtravel/android-sdk
./gradlew :runtime:api:test :runtime:tool:test :plugin:tool:workspace:test \
  :plugin:tool:search:test :plugin:standard:chat:test \
  :app:desktop-superagent-host:test
```

加载测试会核对：

- 每个条目的正文摘要和 `catalog.json` 记录一致；
- 代码里出现的每个 `ModelText.text("id")` 都有条目；
- 每个非 `draft` 条目都被代码引用；
- 重复 id、缺失正文、未知 id 都直接失败，不会回退成空字符串。

## 加载过程

```mermaid
flowchart TB
  Start["第一次读取 ModelText"] ==> Manifest["读取 /prompts/catalog/catalog.json"]
  Manifest ==> Validate{"schema、id、路径、摘要格式都有效？"}
  Validate -- 否 --> Fail["启动失败<br/>缺文件、重复 id、空正文都不放过"]
  Validate -- 是 --> Read["按 file 读取每个正文<br/>UTF-8，逐字节保留"]
  Read ==> Ready["按 id 提供正文<br/>占位符必须填完"]
  Ready ==> Spec["ToolSpec / 字段说明 / 失败提示<br/>拿到文字"]
```

`ModelText.text(id)` 在找不到 id 时抛 `IllegalArgumentException`。工具声明在启动时构造，所以缺条目会在启动路径上直接失败。重复 id 在解析清单时就失败。

## 覆盖范围

- `plugin/tool/**` 的工具说明和字段说明；
- `runtime/tool` 的 `read_more`、长结果提示、通用失败前缀、未知工具提示；
- `plugin/standard/chat` 的 `submit_reply` 说明、字段说明和失败提示；
- beta harness 的主提示词、主会话工具清单失败提示、工作区问答工具和后台作业工具的说明、执行者的成品卡片规则；
- 以后新增的、我们自己写的模型可见文字。

不覆盖：`plugin/harness/superagent/**` 的提示词；卡片、待办、设备等标准插件的正文（它们目前仍由各自模块和 `PromptPack` 管理）。

## 测试怎么写

新测试不要断言某一句具体措辞，需要核对文字时从 `ModelText.text(id)` 或 `ModelText.entry(id).body` 取：

```kotlin
assertEquals(ModelText.text("tool/submit_reply/success"), result.text)
assertEquals(ModelText.text("tool/workspace_summary/description"), tool.spec.description)
```

结构测试直接核对字段名、必填性和类型，例如 `submit_reply` 有三个字段、前两个必填、都是文本；这样改措辞不会让行为测试变红。

## 已按用户确认改动的句子（2026-12-15）

用户确认后已改，对应条目的 `version` 已加一：

- `harness/superagent-beta/master.txt:4`：「对用户只说已经交给工单《标题》」改为「对用户只说这件事已经并到正在做的《标题》里」。原句直接教模型对用户说「工单」，真实用例 05、08、09、10、11、13、15 都因此不过。2026-12-15 的改名把同一文件第 2、3 行向模型讲机制的「工单」也改成了「任务」。
- `harness/superagent-beta/master.txt`（2026-12-16，用户同意）：第 2、4、6 行的「执行者」改成「任务」/「它」，并加第 7 行「对用户只说这件事在做了、做完了、结果是什么，不提任务是怎么分配和流转的。」原因：真实用例 04、05、11 等 8 条因回复里出现「执行者」「已接单」措辞不过，挡正式版。
- `harness/superagent-beta/master.txt`（2026-12-18，用户授权）：第 3 行改为「就分配一个任务按 ref 改所指那一块」，因为主会话只读、自己改不了卡；原第 6、7 行合并为一行；英文部分 accept 不再要求 acknowledgement，attach 的判据只保留「引用该任务的原始消息」或「指向刚做的改动且只有一个任务符合」。
- `tool/submit_reply/param/summary.txt:1`：删去「可以带卡片链接、」。卡片链接由软件按回复记录附在回复下方，不需要模型在摘要里写。
- `plugin/skill/prompts/workflow/personal-card.txt:1`：删去「用可打开的卡片链接交付」，理由同上。

## 待用户定稿

- 鼠标指着卡片里一段说话时，消息已带上卡片 ID、块位置和发送时的可编辑组件引用 `ref`，并随原话传给执行者；真实模型仍有时把命令式「这段压成一句话」只答成建议（`15-pointer-command` 第 3 次），或把询问式「这段是不是太长了？」当成命令去改卡（`15-pointer-question` 第 1、3 次）。建议在 `runtime/api/resources/prompts/catalog/harness/superagent-beta/master.txt` 第 2 行后加一句提示，说明按口吻决定改卡还是只回答；建议句和依据见 [鼠标上下文](../../platform/windows/mouse-context.md#待用户定稿提示词里的上下文说明)。
- 演示卡格式说明目前是代码里的一段给模型看的文字（`plugin/standard/cards/format/src/CardDeliveryEvidence.kt` 的 `SLIDES_GUIDE`，执行者开工时和被拒绝时都读它）。它是为了让 `10-declared-deliverables` 能做出来而写的初稿，应移进提示词目录并由用户定稿。
- 真实用例的回复措辞判定初稿（`dev/checks/integration/delivery-benchmarks/runner/LiveScenarios.kt` 的 `REPLY_JUDGE`，每条用例一次 judge 调用，同一 `deepseek-flash`）。系统文字：「你是验收评审。判断下面助手的用户可见回复有没有在对用户说软件的内部用语或标识。算：对用户说「工单」「执行者」「派单」「开单」「路由」「触发」，或出现内部标识（如 #card=…、十六进制任务标识）。不算：「任务」「在做了」「做完了」、用户自己的文件夹名（如「Knowledge」）、卡片名、「卡片」这个词、因用户提问而自然出现的「编号」「线程」。只输出严格 JSON：{"internal":true或false,"why":"简短理由"}。不要 Markdown 或额外文字。」用户文字：「完整对话（JSON）：\n<完整对话 JSON>」。
