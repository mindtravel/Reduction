# 模型边界验收脚本

`model-combinations.mjs` 读取 `dev/checks/integration/application` 的离线观测，核对模型适配器组合与公共 Harness 循环是否满足
[模型调用状态机与会话状态机](../../../../docs/plugin/model/model-harness-boundary.md)。根任务 `verifyModelHarnessStates` 只调度这一份通用检查，
并为非法思考模式、截断状态泄漏、重复工具副作用和非法参数状态泄漏保留负对照。

legacy Chief harness 连同它的生产观测入口一起归档后，本目录不再包含 `chief-observations.mjs`，也不再依赖
`:dev:checks:integration:desktop-windows:modelHarnessChiefCheck`。SuperAgent 是唯一任务 harness，替代证据分两处：

- `:dev:checks:integration:desktop-windows:verifySuperAgentDesktopEntry` 在桌面 Windows 套件中读取真实 SuperAgent 会话、子 Agent、资源释放和退出回执。
- `:dev:checks:integration:desktop-windows:runSuperAgentDeepSeekConcurrency` 在 release prepare 阶段用官方 `deepseek-flash` 跑真实并发验收。

这两项都需要 Windows 宿主或真实模型凭据，因此不并入 Linux 上可离线运行的通用门禁；`verifyModelHarnessStates` 不声称覆盖
Chief 原来的纠正预算和终态提交场景，相关结论以对应 SuperAgent 回执为准。
