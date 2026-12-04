# 能力包接口 v1

在本设备的设置 → 插件中选择“安装扩展包”，打开 UTF-8 JSON 文件，再启用。用同一 ID 导入更高版本即可更新。更新后需要重新启用。每次停用、更新或卸载都会使旧绑定失效。包仅提供声明的数据，模型密钥及实际文件操作由宿主掌握。

安装或更新会将已验证的声明存入个人库。已配对设备同步后可在「插件」中从个人库安装或更新，同步本身不会授予执行权限。本机卸载会保留库中副本；选择「移除库中副本」会将删除同步到已配对设备。本机启用状态和具体硬件标识保存在安装设备。停用、更新或卸载不会改动另一台设备选择的提供方。所选隐私扩展在本机不可用时，公开复制和导出会停止；可重新授权，或在设置里选择其他隐私规则。工作区也可以显式切回内置 Harness。

单个包声明一个提供方。以下例子供桌面 Chief 节点使用。它请求节点已获准的计算器工具，再把工具返回值交给 Chief。工具参数、成功与失败，以及经过核验的产物收据由原节点执行器记录。

```json
{
  "apiVersion": 1,
  "id": "ext-calculation",
  "version": 1,
  "kind": "harness",
  "name": "算术节点",
  "description": "通过节点计算器取得示例结果。",
  "provider": {
    "steps": [{"tool": "calculator", "arguments": {"expression": "2+2"}}],
    "result": "lastTool"
  }
}
```

ID 符合 `ext-[a-z][a-z0-9-]{0,40}`。单包上限为 48 KiB。其它字段会被拒绝。各类 provider 的字段如下。

| kind | provider 示例 | 宿主接口 |
| --- | --- | --- |
| model | `{"adapter":"completions"}` | 在角色模型设置中填写这个包独立的 Chat Completions 端点、模型名与凭据。 |
| tool | `{"tool":"ext_example","before":"[","after":"]"}` | 接受字符串参数 text，返回加过前后缀的文本。工具名为包 ID 的下划线形式。可加 operations 数组，按顺序执行最多 24 个纯文本操作。每项声明 op，可选 trim、uppercase、lowercase、sha256、field（额外 key 字段读取 JSON 文本中的字符串）或 replace（额外 from 与 to 字段做字面替换）。 |
| harness | 上例 | Chief 将节点上下文交给选中的 Harness。steps 按顺序执行，不设累计步骤或工具轮数上限，每一步仍核对当前授权与绑定版本。参数值可以用 `{"input":"assignment"}` 读取 assignment、role、deliverables、upstream 或 lastTool。result 允许 lastTool、assignment 或 model。model 收到最后一个步骤的结果后继续执行。是否续办、调整、暂停或停止，由 Chief 根据实际回执决定。 |
| privacy | `{"redact":["内部编号"]}` | 宿主先移除私密标记，再按顺序移除指定词。所有公开目的地共用投影。 |
| device | `{"type":"microphone","route":"RECOGNITION"}` | Android 音频采集，支持 DEFAULT、BUILT_IN、RECOGNITION、COMMUNICATION。设置也可直接选择具有稳定标识的已连接输入。只有临时总线地址或无法区分的同型号输入，可使用系统路由。 |
| device | `{"type":"reminder","hour":8,"minute":30}` | 使用 Android 的定时与通知权限在本地时间安排每日提醒。 |
| device | `{"type":"gaze","wasm":"…"}` | Windows 桌宠面板的眼动跟踪接口。用户显式选择摄像头并启动校准。 |

运行 `node dev/checks/platform/windows/storage-isolation.cjs --capability-packages` 可在临时配置、卡库和模型 HTTP 夹具上重现节点执行与权限回执。浏览器生命周期测试使用同一命令加 `--tool-plugins` 替代 `--capability-packages`。加 `--synced-providers` 可用独立 SQLite 对端发起加密同步，验证远端更新保留本机版本、隐私规则生效，以及目录轮询阻塞时桌面通过 SSE 释放摄像头。此用例需要 `:platform:windows:testClasses` 和 `:platform:windows:installDist`。Android instrumentation 用例名为 `capability-devices`，使用独立偏好和模拟输入验证提供方切换与重启读回。

眼动模块为 Base64 编码、最多 32 KiB 的 WebAssembly。独立 Worker 提供唯一导入 `host.pixels`，这是初始与最大均为 4 页的线性内存。地址 0 处为 64 × 48 单字节灰度画面，从上至下逐行排列。模块导出 `calibrate(i32 step, f64 x, f64 y)`、`track() -> i32`、`x() -> f64` 和 `y() -> f64`。校准收到 1 至 9 的目标序号及视口归一化坐标。跟踪返回非零时宿主读取两个 [0,1) 坐标，返回零表示跟踪丢失。Worker 对每次响应有两秒截止时间。切换或关闭提供方会终止 Worker 与本次摄像头流。
