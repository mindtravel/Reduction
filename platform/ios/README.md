# Reduction iOS

用 Xcode 打开 `platform/ios/Reduction.xcodeproj`，选择 Reduction 方案和 iPhone 或 iPad 模拟器。真机运行时使用原安装使用的开发团队和应用标识。覆盖安装会沿用应用容器、钥匙串和旧卡片。首次升级会在应用的资料目录保留 `reduction-before-beta.json`。请保留原有应用直到完成覆盖安装。

## 手机使用

在设置中配置 DeepSeek 官方 API，发送文字或图片，按住麦克风录音，松开发送。语音服务可以单独设置密钥。点击「卡片」打开本机卡库，点击「计划」管理待办。应用仅在前台同步。

在 Mac 上启动新版 Reduction，开启远程登录。用 iOS 的电脑面板复制手机公钥，将其加入目标账户的 SSH 授权列表。填写地址、端口和用户名，核对主机指纹后配对。点击「连接测试」，首次同步时确认合并资料。在桌面授权手机访问工作区后，任务页才可以读取该工作区。

手机与电脑通过 `personal-library-v3` 交换卡片、批注、附件、对话和待办。单个原件上限 20 MB。传输前核对个人库身份，原件分块传输并校验。模型密钥、SSH 私钥和配对材料保存在本机钥匙串。电脑任务的读取和操作使用 `workspace-control-v1`。手机对话里的远程子代理工具沿用选定的 Codex 或 OpenCode 执行器，写入任务需要确认。

## 构建和验证

需要 Xcode、JDK 17、Node.js 和 npm。最低部署版本是 iOS 17.4。本机工具路径可以在仓库的 `dev/local/local.env` 中指定。Xcode 通过 Swift Package Manager 获取锁定的依赖，渲染资源与桌面端共用。Gradle 负责构建日期框架、网页资源、皮肤及文档目录。

```bash
xcodebuild -project platform/ios/Reduction.xcodeproj -scheme Reduction \
  -destination 'generic/platform=iOS Simulator' -configuration Debug build
```

在 Xcode 按 Command-U 执行测试。要运行跨端测试，先在仓库根目录执行 `bash dev/checks/platform/ios/desktop.sh`，保持终端开启。它在本机 18780 端口启动独立 Mac 服务，默认读取已安装的 Reduction 桌面程序。测试结束按 Control-D 关闭。测试资料和正式个人库分开存放。

[卡片保存与电脑连接](../../docs/platform/ios.md) · [iOS 功能范围](TODO.md)
