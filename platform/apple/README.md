# macOS

Mac 版使用 `:app:desktop-host` 的对话、CARD、配对和 SuperAgent。平台实现位于 [platform/macos](../macos)，窗口、全局快捷键、桌宠和豆包实时通话由 [AppKit 客户端](../../desktop/macos) 提供。

在 macOS 14.4 或更高版本上安装 Xcode、JDK 17、Node.js、npm 和 uv。在 `dev/local/local.env` 中配置 `JAVA_HOME`，需要保留系统授权时指定同一个 `REDUCTION_MACOS_SIGNING_IDENTITY`。从仓库根目录运行以下命令。

```bash
bash desktop/install.sh
open dist/Reduction.app
```

构建脚本会打包 Java 运行时、Python 3.12、Node.js 和文件读取器。CARD 导出 PDF 和长图需要本机安装 Chrome、Chromium 或 Edge。运行工作区命令需要 Docker Desktop，首次使用前运行 `docker pull python:3.12-bookworm`。可选的 OpenCode 插件使用本机安装的 OpenCode CLI。

默认端口为 `8780`，请先退出占用该端口的旧版 Reduction。Beta 的独立资料目录是 `~/Library/Application Support/Reduction/Beta`。首次使用需要重新配置模型和配对。手机连接需要支持新版个人库和工作区协议的客户端。
