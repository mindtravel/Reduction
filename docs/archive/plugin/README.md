# 插件协议审阅

从这里逐项检查插件怎样接入、如何获得权限以及失败后由谁处理。以下链接分别说明现行接口、运行约定和仍待实现的设计。协议字段和代码示例在中英文页面中保持同名。

## 审阅顺序

| 顺序 | 需要判断的事 | 当前入口 | 状态 |
| --- | --- | --- | --- |
| 1 | 一个扩展包能声明什么，安装、启用、更新和撤权怎样发生 | [能力包接口 v1](../runtime/loading/capability-packages.md) | 现行接口 |
| 2 | 模型怎样收到指令、工具、参数及回执 | [模型 harness 协议 v1](harness/model-harness-protocol.md) · [模型与 Harness 边界](model/model-harness-boundary.md) | 现行接口及适配器状态图 |
| 3 | Assistant、Chief、Staff 的工具范围与写入责任 | [角色与工具](tool/agent-tools.md) | 现行装配说明；不是完整工具开发参考 |
| 4 | 任务交接、恢复、交付和最终通知应保留哪些证据 | [阶段输入与权限](harness/harness-loop-contract.md) · [已知缺口](harness/harness-loop-cases.md) | 目标规范与实现核查并列；各节标注状态 |
| 5 | 独立 OpenCode 会话怎样启动、停止和恢复 | [OpenCode Harness](harness/opencode.md) | 独立会话协议；与 Company 工单不同 |
| 6 | 提示词和 Skill 怎样按角色装配 | [资源装配](harness/harness.md#阶段一资源和状态) · [包声明](../../../plugin/skill/prompt-pack.json) | 随包资源；不是可安装 JSON 扩展包 |
| 7 | 界面皮肤怎样声明完整控件样式并跨端打包 | [表单控件视觉约定](skin/form-controls.md) · [皮肤接入](../dev/DEVELOPMENT.md#添加界面皮肤) · [校验器](../../../dev/build/build-skins.mjs) | 构建期接口 |

查看 `runtime/api` 的公共契约、`app/assembly` 的装配或 `runtime/lifecycle` 的通用循环时，从[代码归属与会话边界](model/model-harness-boundary.md#代码归属)进入。

## 每份协议要审什么

1. 用途、调用方和执行方是否明确。
2. 输入输出是否有完整示例，字段是否与实际声明一致。
3. 权限范围是否传给模型；宿主是否在执行和提交时重新核验。
4. 取消、失败、重试和结果未知时，是否有明确去向和操作身份。
5. 交付是否有可读原件、版本及回执；通知是否回到原对话。
6. 对应测试是否从生产入口观察结果，而不是仅检查一份示例 JSON。

## 当前仍需补齐的参考

工具实现的 `ChatToolProvider` 发现方式、可重复操作、`ToolExecution` 状态、错误码、图片与回执仍散在源码中。角色表不能替代这些约定。[工具接口](../../../runtime/loading/src/tool/ChatTool.kt) · 提供方接口](../../runtime/loading/src/tool/ChatToolProvider.kt)

文档站会显示译文是否与当前中文原稿同步。待核对或缺译提示不改变协议状态；审阅现行行为时同时查看实现与测试。[文档语言规则](../dev/documentation-languages.md)
