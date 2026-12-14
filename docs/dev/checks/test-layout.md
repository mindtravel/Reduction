# 测试目录约定

## 检查不得在运行者的桌面上显示窗口

每个检查启动的进程都不显示窗口。需要真实窗口的检查只在私有桌面或 CI 机器上运行，绝不在运行检查的人当前登录的会话中打开窗口。

- 默认使用不显示窗口的启动参数，例如 `Start-Process` 的 `-WindowStyle Hidden` 或 `-NoNewWindow`。
- 必须在真实桌面上验证窗口、通知区或系统对话框时，放到私有桌面执行，或标记为只在 CI 运行。
- 静态检查 [window-rule.test.mjs](../../../dev/checks/support/window-rule.test.mjs) 读取已跟踪文件；例外必须带原因登记在测试的 allow-list 中。

A check starts every process without a window. A check that needs a real window runs it on a private desktop or on a CI machine, never in the session of the person running the checks.

## 模块边界规则

边界规则的编号、每条规则为什么读文字、哪些已经有结构替代，登记在 [模块边界检查清单](boundary-rules.md)。新增或替换规则时同步更新那张盘点表。
