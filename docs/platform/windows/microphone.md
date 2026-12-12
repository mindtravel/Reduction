# Windows 麦克风

把领夹麦接收器插到电脑后，打开 Reduction 的「设置 → 插件 → 麦克风」，刷新列表并选择 Windows 显示的输入名称。例如接收器可能叫「麦克风 (USB2.0 Device)」。对话面板和桌宠的下一次录音都会使用这项选择。选「系统默认」会跟随 Windows 的默认输入。

## 输入选择状态机

```mermaid
stateDiagram-v2
  state "系统默认" as Default
  state "指定麦克风已连接" as Selected
  state "指定麦克风未连接" as Missing
  [*] --> Default
  Default --> Selected: WINMIC01 选择已连接的输入
  Selected --> Missing: WINMIC02 拔出指定输入
  Missing --> Selected: WINMIC03 同一输入重新连接
  Missing --> Default: WINMIC04 手动切回系统默认
```

| 边 | 验收证据 |
| --- | --- |
| WINMIC01 | 重读设置仍显示同一选择，录音子进程收到该输入标识。 |
| WINMIC02 | 重读列表继续显示该选择未连接，下一次录音报告无法使用，且没有启动其他输入。 |
| WINMIC03 | 重新枚举后同一标识可用，下一次录音打开该输入。 |
| WINMIC04 | 保存并重读为系统默认，下一次录音不指定输入。 |

选择保存在这台电脑的配置目录。开始录音时重新解析已选输入。如果 Windows 录音驱动返回了无法区分的同名输入，应使用系统默认并在 Windows 里选择设备。已经打开的录音保留它开始时的输入。
