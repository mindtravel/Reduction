# 手写板圈画批注

在论文里圈住一个数字，同时问“我圈的是几？”。点圈旁的 ✓ 后，当前 Assistant 收到一条消息，里面有带笔迹的局部截图和这句话。回答跟随这次圈画，也保存在对话里。

在 Windows「设置 → 插件」中启用设备「屏幕圈画输入」和 Skill「圈画批注」。右键桌宠选择「圈画批注」进入。设备插件负责冻结底图、笔迹与本地录音，Skill 为本轮 Assistant 请求提供读图指令。

要用板键启动，在桌宠的「快捷键…」里设置 `annotate = Ctrl+Shift+F8`，再把手写板驱动中的一个板键映射到同一个组合。快捷键默认留空，可自行选择组合。

也可以在「屏幕圈画输入」中打开「M6 落笔自动启动」。让桌宠留在屏幕上，把笔移到要圈画的位置再落笔。桌宠会打开圈画层，从这笔开始录音。写完可以继续说，点 ✓ 会停止录音、转写语音并发送图文。这个开关默认关闭。

## M6 落笔自动启动

```mermaid
stateDiagram-v2
    direction LR
    state "等待落笔" as Ready
    state "圈画并录音" as Draft
    state "已确认" as Confirmed
    state "已取消" as Cancelled

    [*] --> Ready
    Ready --> Ready: INK01 忽略悬停和非目标输入<br/>INK02 自动启动未开启时落笔
    Ready --> Draft: INK03 M6 笔尖落笔
    Draft --> Draft: INK04 抬笔或再次落笔
    Draft --> Confirmed: INK05 确认图文
    Draft --> Cancelled: INK06 取消并释放录音
    Confirmed --> [*]
    Cancelled --> [*]
```

自动启动要求「屏幕圈画输入」和「圈画批注」均启用。仅在目标手写笔的笔尖接触时启动。第一笔与后续笔迹进入同一张图，重复报告、抬笔和补画沿用同一段本地录音。点 ✓ 前语音服务和模型都没有请求。取消后释放麦克风并丢弃草稿。

使用高漫驱动时，Windows 可能把前台笔事件标成虚拟设备。桌宠可以从同一块 M6 的设备接口读取笔尖和位置报告，并用该板的 Windows Ink 映射核对坐标。监听需由「M6 落笔自动启动」开关授予，停用或拔掉手写板时结束。开启监听时若笔已按住，先等它抬起，下次落笔才开始圈画。

原窗口可能同时收到触发启动的第一笔。圈画层开启后接管后续书写。若设备坐标无法对应到显示器，可以从桌宠菜单手动进入圈画。

验收使用合成笔报告、底图和录音，观察实际画层里的第一笔、麦克风开始和释放次数，以及确认时交给宿主的图文。宿主收到后，继续遵循下面的确认与答复流程。

实物验收从监听尚无笔尖接触时开始。在测试白框内悬停、落笔、画短线并抬起，检查第一次接触和之后的抬起都能被接收，屏幕坐标与白框一致。再用隔离宿主确认这次笔迹进入同一个草稿，确认前没有转写或模型请求。

## 操作

| 操作 | 可观察的结果 |
| --- | --- |
| 进入圈画，落下第一笔 | 屏幕成为固定底图，从第一笔开始采集本地语音。 |
| 抬笔、再画、撤销 | 抬笔后可以继续讲话；撤销移除最后一笔。 |
| 按 Esc 或点 × | 关闭画层，释放录音，丢弃这次草稿。语音服务与模型的请求计数均为零。 |
| 点圈旁的 ✓ | 停录，以笔迹范围加少量上下文裁图，将笔迹画入 PNG。按钮和浮层工具栏位于送模图像之外。 |
| 读到回答 | 圈旁显示本次裁图的缩略图和回答。对话里可重新查看图、问题和答复。 |

## 确认与答复

状态图从本地已有一份草稿开始。原生层用同一草稿 ID 关联图片、声音、确认和答复。用户重试时保留原图。

```mermaid
stateDiagram-v2
    direction LR
    state "本地草稿" as Draft
    state "已送图文，等待回复" as Sent
    state "保留草稿，待补字" as Recoverable
    state "已收到本轮批注" as Answered
    state "插件停用" as Denied
    [*] --> Draft
    Draft --> Sent: PEN01 确认圈图与口述
    Sent --> Sent: PEN02 重复确认同一草稿
    Sent --> Answered: PEN03 收到对应答复
    Draft --> Recoverable: PEN04 转写失败
    Recoverable --> Sent: PEN05 保留原图并补字
    Draft --> Denied: PEN06 缺少已启用的设备或 Skill
    Answered --> [*]
    Denied --> [*]
```

判定“已送图文”要核对模型接收的一条用户消息中的真实 PNG 字节和文字。判定“已收到本轮批注”要核对与草稿关联的答复和会话记录。重复确认不得产生第二次转写或用户消息。缺少任一插件时，确认在转写和调用模型之前被拒绝。

## 运行模拟

从源码构建 `:platform:windows:installDist` 后，在 Windows 的仓库根目录运行：

```powershell
$env:REDUCTION_TEST_ANNOTATION_PNG = Join-Path $env:TEMP ("circled-" + [guid]::NewGuid() + ".png")
node --test dev/checks/platform/windows/pen-annotation-native.mjs
if ($LASTEXITCODE -eq 0) { node --test dev/checks/platform/windows/pen-annotation-host.mjs }
```

原生用例在私有 Windows 桌面上生成包含 7 和 3 的假画面，通过正式画层圈住 7，核对裁剪、笔迹及圈旁答复。第二个用例把上一步的 PNG 送进隔离的 Reduction 宿主，使用回环语音和 GPT 服务检查请求内容、调用次数、转写凭据及所选模型。宿主重启后，用例按原消息 ID 下载图片原件，核对字节和回复，再发普通消息检查 Skill 的作用范围。[原生模拟](../../../../dev/checks/platform/windows/pen-annotation-native.mjs) · [宿主联合模拟](../../../../dev/checks/platform/windows/pen-annotation-host.mjs)
