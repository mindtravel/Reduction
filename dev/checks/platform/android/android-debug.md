# Android 真机与皮肤回归

## Mika 模拟器验收

在 Windows 电脑上，从 WSL 的仓库根目录运行。配置文件指向已经准备好的独立 `ReductionMikaQA` AVD、Android SDK、JDK、Mika CLI、宿主 JAR 和测试产物目录。当前设备对应的本机配置位于 `/mnt/d/Reduction-review/mika-device-20261202/staged/dev/checks/platform/android/mika-qa-local.json`。

```sh
python3 dev/checks/platform/android/mika-emulator.py run --config /mnt/d/Reduction-review/mika-device-20261202/staged/dev/checks/platform/android/mika-qa-local.json
```

入口先核对独立 AVD、ADB 端口与已安装 APK 的身份和摘要。回归通过 Reduction 的工具注册表和 Mika CLI 打开 QA Notes，输入并保存文本，再重新打开并读回。它还验证设置页内返回、取消、停用插件及设备掉线。每次运行在配置指定的证据目录生成 `result.json`、任务回执和截图。用同一入口的 `status` 可读取当前设备状态。


## 手机与 Windows 联调

在 Windows 的项目根目录执行一次命令。固定配置位于 `dev/checks/integration/pairing/joint-debug.json`，其中可改 USB 端口、目标手机、Windows 工具路径和要执行的检查。选择 `auto-usb` 时自动使用唯一一台已授权的 USB 真机。配置与调试入口放在一起，修改本机路径不会改变产品包的资源。

```powershell
node dev/checks/integration/pairing/joint-debug.mjs
```

已有验证过的构建时，先用 `node dev/checks/integration/pairing/joint-debug.mjs --reuse-build --only usb-link` 测通连接。这个命令启动隔离的电脑后端，直接从手机核对连接，无需启动手机应用或麦克风。

默认命令从同一份工作树构建调试 APK、测试 APK 和 Windows 主程序 JAR，核对两端内置来源与文件摘要，再安装独立的调试包。本机 Windows 的 ADB、aapt2、Java 和 apksigner 已集中在 `%LOCALAPPDATA%/ReductionDebug/tools`。其他机器按各自的 Android SDK、JDK 17、Python（含 Pillow）、Node 及带 WebView2 的 Reduction 安装位置调整配置，WSL 构建需要项目的 Gradle 缓存和 Android SDK。桌宠外观测试需要为「Reduction 调试版」开启悬浮窗。构建工具的离线依赖与签名说明见 `bash dev/checks/integration/pairing/build-joint-debug.sh --help`。

| 配置中的检查 | 直接核对的内容 |
| --- | --- |
| `usb-link` | 从真机访问本轮 Windows 后端，核对 HTTP 200、协议和库标识，再验证 USB 映射已回收；此项无需安装测试插件 |
| `frontend` | 两种屏幕尺寸的交互、控件、连接页、设计和无障碍规则，以及浏览器与桌面后端的交互 |
| `windows-logo` | 隔离 Windows WPF/WebView2 客户端内实际绘制的顶栏 Logo、切肤和重启 |
| `android-runtime` | USB 手机冷启动、后台返回、前台页面、帧、内存和本轮崩溃 |
| `android-logo` | 手机 WebView 顶栏、Android 桌面图标和悬浮桌宠的实际图像，切换、重启和恢复 |
| `two-way-sync` | 手机和 Windows 通过 USB 反向端口使用应用的加密同步协议；双向传卡片和附件，核对改名、文件摘要、中断重试、去重及重启后持久化 |

Windows 使用一次性测试资料目录，手机同步使用调试包缓存中的临时 SQLite 库。USB 映射只转发本轮临时服务的同步路由。这个用例覆盖同步内容和协议，SSH 的主机指纹、局域网发现等连接过程由各自的测试覆盖。

要复测相同构件，可执行 `node dev/checks/integration/pairing/joint-debug.mjs --reuse-build`。要只跑数据传输，加 `--only two-way-sync`。每轮的 `%LOCALAPPDATA%/ReductionDebug/runs/<run>/report.json` 都列出各项状态、用时、独立证据和日志。构建失败或缺少手机会记录为失败或受阻。设备阶段会保留主调试包并清理本轮新增的测试包。

配置中 `connection.windowsPort` 和 `connection.phonePort` 默认填 0，让系统分配空闲端口；需要固定端口时可填写未使用的端口号。每轮报告记录实际端口，结束时核实 USB 转发已移除。中途可以按 Ctrl+C，也可以在另一个终端执行 `node dev/checks/integration/pairing/joint-debug.mjs --stop`。进程会停止安排后续步骤并完成清理，最终结果见同一份报告。手机正在录音时不会接管当前会话；手机测试结束要从系统侧连续两次确认录音和语音服务均已释放。

要定位某一版的回归，用 `--build <构建目录名>` 选择工作目录下已封存的构建。入口会重新核对构建清单中的包身份与各文件 SHA-256，再把这份构建设为后续 `--reuse-build` 使用的版本。

## 安装和性能采样

在 Windows 上运行 `android-device-sample.ps1`。输入完整 APK、渠道给出的 SHA-256、应用包名和证据目录。用 Android SDK 的 `adb` 连接手机，`aapt2` 读取包信息，`apksigner.jar` 校验签名。

```powershell
.\tools\mobile-check\android-device-sample.ps1 -AdbPath $adb -AdbPort 25037 `
  -AaptPath $aapt2 -ApkSignerJar $apkSignerJar -JavaPath $java `
  -ApkPath $apk -ApkSha256 $expectedSha256 -PackageName $package `
  -OutputDirectory $evidence -LaunchTimeoutSeconds 45 -SampleOnly
```

`-SampleOnly` 适合反复测量已经安装的同一 APK。去掉这个参数可做同签名覆盖安装。目标包原先未安装时使用 `-AllowFreshInstall`。每次运行生成独立的 `evidence.json`。比较冷启动和后台返回时，分别看 Android 报告的 Activity 时间、首次观察到可用内容的时间、目标进程 PSS、帧样本数和本轮崩溃记录。界面观察时间包含自动化轮询耗时。

在使用 WSL 的电脑上，可给 Windows 原生 ADB 单独选一个空闲端口。一些荣耀机型的 WinUSB 接口需要 libusb 后端。启动这个专用服务后，在解锁的手机上允许调试。

```powershell
$env:ADB_LIBUSB = '1'
& $adb -P 25037 start-server
& $adb -P 25037 devices -l
```

## 皮肤设计验收

构建 `:platform:android:assembleDebug` 和 `:platform:android:assembleDebugAndroidTest`。在独立 AVD 上运行下列命令，指定实际的 AVD 名称和串号。

```sh
python3 dev/checks/platform/android/ui-webview.py --case skin-appearance \
  --serial "$serial" --avd-name "$avd" --apk "$apk" --test-apk "$test_apk" --output "$evidence"
```

在真机复测时，先安装同一对调试 APK，并在手机设置中允许「Reduction 调试版」显示悬浮窗。使用 `--installed-usb --serial "$serial"` 替换 AVD 参数，按需传 `--adb` 与 `--adb-port`。运行器会校验手机上的两个 APK，把切肤操作限定到该调试包。

在空白 AVD 上加 `--previous-apk "$old_debug_apk"` 可测同签名覆盖升级。它会记录旧桌面入口，升级后再次打开该入口并核对应用 UID，再运行切肤测试。

测试通过 WebView 的皮肤选择控件切换，从 Android 桌面启动器接口取图标，并从已挂载的桌宠窗口读取绘制结果。第二个进程检查重启恢复和切回信笺。证据目录保存两次 instrumentation 输出、每种外观的 PNG、像素比较结果和 `skin-comparison.png`。

## 网页更新的端到端验收

在 Linux 或 WSL 的仓库根目录运行。需要 Node.js 22 或更新版本、OpenSSL、Python 3、Android SDK、可用于 Gradle 的依赖和 Android 35 Google APIs x86_64 模拟器镜像。测试新建一次性模拟器、调试签名和隔离资料库。

```sh
node dev/checks/platform/android/android-update-e2e.mjs \
  --sdk /path/to/android-sdk --output /path/to/new-evidence
```

两份调试 APK 编入本轮本地 HTTPS 地址。临时证书只由本轮调试包信任，签名补丁基于实际安装的旧 APK 生成。测试通过旧版前台启动触发检查，再通过应用弹窗和 Android 安装窗口完成升级。冷启动后核对系统版本、安装文件摘要和旧版测试卡 ID 及正文。

默认验证仅用补丁升级、补丁返回 404 后改下整包、整包流在 3% 中断后重开续传、拒绝同长度的损坏 APK，以及取消安装后使用原有 APK 再次安装。可用 `--scenario patch`、`--scenario fallback`、`--scenario resume`、`--scenario corrupt` 或 `--scenario cancel` 单独复测。Gradle 可读取网络依赖，已有完整本地缓存时可设 `REDUCTION_E2E_GRADLE_OFFLINE=1`。每轮在 `report.json` 记录状态图边、请求及字节偏移，在 `build.log` 和 `emulator.log` 保留运行证据。[Android 应用更新状态机](../../../../docs/platform/android/update.md)
