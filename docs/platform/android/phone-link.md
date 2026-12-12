# 连接手机调试

要往手机上装包、看日志或跑真机检查，先运行一条命令：

```sh
node dev/device/phone.mjs doctor
```

它会查清手机现在连没连上，能自己修的就修，修不了的说明卡在哪一步、该由谁动手。例如手机明明插着、也允许了调试，电脑却说没有设备：常见原因是后台那个 adb 服务是早先启动的，没用对 USB 后端。`doctor` 会发现"系统看得到手机的调试接口、adb 却列不出设备"，重启项目专用的 adb 服务后再查一次。

连上之后，所有 adb 操作都经同一个入口，保证用的是同一个服务、同一套设置：

```sh
node dev/device/phone.mjs adb shell getprop ro.build.version.release
node dev/device/phone.mjs install path/to/app.apk
```

遇到新的连接故障，把它加进这张图和 `phone.mjs`，不要在命令行里临时处理。

## 连接状态

```mermaid
stateDiagram-v2
    direction LR
    state "检查中" as Checking
    state "已重启专用服务" as Restarted
    state "可用" as Ready
    state "等手机上确认" as Unauthorized
    state "系统没看到手机" as NoUsb
    state "找不到 adb" as NoTool
    state "仍未识别" as Undetected
    [*] --> Checking
    Checking --> Ready: PL01 列出已授权的设备
    Checking --> Unauthorized: PL02 设备未授权
    Checking --> Restarted: PL03 没有可用设备而系统看到调试接口
    Checking --> NoUsb: PL04 没有设备且系统没看到调试接口
    Checking --> NoTool: PL05 找不到 adb
    Restarted --> Ready: PL06 重启后列出已授权的设备
    Restarted --> Unauthorized: PL07 重启后设备未授权
    Restarted --> Undetected: PL08 重启后仍没有设备
    Ready --> [*]
    Unauthorized --> [*]
    NoUsb --> [*]
    NoTool --> [*]
    Undetected --> [*]
```

| 结果 | 含义和下一步 |
| --- | --- |
| 可用 | 输出设备串号，可以继续 |
| 等手机上确认 | 解锁手机，在"允许 USB 调试"弹窗里点允许，再运行一次 |
| 系统没看到手机 | 检查数据线和 USB 模式；这一步工具修不了 |
| 找不到 adb | 在 `dev/local/phone.json` 填 adb 路径，或设置 `ANDROID_SDK_ROOT` |
| 仍未识别 | 重启过服务仍无设备；输出里附系统看到的接口和所用后端，按它排查驱动 |

## 约定

- 项目用一个专用的 adb 服务端口（默认 5038），只重启这一个，不动系统默认端口 5037 上别的工具的服务。
- 共用设置在 `dev/device/phone.json`：端口、USB 后端、识别手机用的厂商编号。本机路径和指定串号写在 `dev/local/phone.json`，不进仓库；样例见 `dev/local/phone.example.json`。
- 一些荣耀机型的调试接口用 WinUSB 驱动，adb 须以 libusb 后端启动。从 WSL 调用 Windows 的 adb 时，这个设置必须显式传过去，工具已处理。
- "系统是否看到调试接口"在 Windows 和 WSL 上通过设备管理器查询；查不到时按"看到了"处理，重启一次服务再判断。
- 每次只重启一次。重启后仍无设备就停下报告，不反复重试。
- 检查入口：`node --test dev/checks/dev/device/phone.test.mjs`，用替身 adb 逐条核对图上的边。
