# Android 真机与皮肤回归

连手机之前先运行 `node dev/device/phone.mjs doctor`；它诊断并修复连接，后续 adb 操作都经它进行。说明见[连接手机调试](../../../../docs/platform/android/phone-link.md)。

## 手机与电脑联调

不连手机先跑跨端测试 `./gradlew :crossDeviceCheck`，说明见[跨端测试](../../../../docs/dev/release-workflow.md#跨端测试)。原来的 USB 联调脚本（`joint-debug.mjs`、`joint-sync.mjs`、`paired-media-sync.mjs`）装的是与 beta 并排的 `.debug` 包，已随该包删除。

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

构建 `:platform:android:assembleDebug` 和 `:platform:android:assembleDebugAndroidTest`。调试包与 beta 同包名（`com.mindtravel.deepseekassistant.beta`），用调试签名，不能和 beta 并排装在同一台手机上。在独立 AVD 上运行下列命令，指定实际的 AVD 名称和串号。

```sh
python3 dev/checks/platform/android/ui-webview.py --case skin-appearance \
  --serial "$serial" --avd-name "$avd" --apk "$apk" --test-apk "$test_apk" --output "$evidence"
```

在真机复测时，先卸载手机上的 beta，再安装同一对调试 APK，并在手机设置中允许 Reduction 显示悬浮窗。使用 `--installed-usb --serial "$serial"` 替换 AVD 参数，按需传 `--adb` 与 `--adb-port`。运行器会校验手机上的两个 APK，把切肤操作限定到该调试包。

在空白 AVD 上加 `--previous-apk "$old_debug_apk"` 可测同签名覆盖升级。它会记录旧桌面入口，升级后再次打开该入口并核对应用 UID，再运行切肤测试。

测试通过 WebView 的皮肤选择控件切换，从 Android 桌面启动器接口取图标，并从已挂载的桌宠窗口读取绘制结果。第二个进程检查重启恢复和切回信笺。证据目录保存两次 instrumentation 输出、每种外观的 PNG、像素比较结果和 `skin-comparison.png`。
