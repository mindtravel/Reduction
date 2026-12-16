# 操作电脑与继续电脑上的对话

## 需要你定的事

1. **程序级同意放在哪里实现。** 现在通用确认只在每次「会修改」的工具调用前问一次（见[工具副作用的 C03–C07](../tool/mcp.md#工具副作用与确认)）。「先说程序和目的，同意一次，之后在这个程序里不再问；换程序再说明；『不用问我』只对当前任务有效」需要通用层记住本次任务同意过的程序，并在任务结束时清掉。这是通用能力，不写 Cua 专用判断，但目前代码还没有。要不要先补上？
2. **已定（2026-12-16）：怎样区分普通编辑和发送、保存、删除、关闭未保存内容。** 识别只靠模型在调用时声明的 `commits`，不做按键或按钮的硬规则清单。模型填 `false` 后仍要读回应用状态；发现未声明的保存、发送、删除或关闭未保存窗口变化时立刻停下报告。见[可能提交的工具](../tool/mcp.md#可能提交的工具)。
3. **通用 MCP 还要补三处基础能力。** Cua Driver 0.73.7 提供一个本机程序 `cua-driver.exe mcp`，通过标准输入输出说话；当前通用 MCP 转发只支持 Node worker 和 HTTP，桌面端也只按 Node、worker 模块和下载资源判断已安装。Cua 的输入声明含数组、对象、布尔和数字，当前清单只生成文本和正整数参数，无法原样保留完整 JSON Schema。Cua 是独立程序，安装路径也在插件目录之外。要不要先补「本机可执行文件的通用标准输入输出连接、完整输入 Schema 原样转发、本机已装程序发现」？
4. **用户自己动了鼠标或键盘怎样停下。** 焦点被抢、同名窗口、弹窗和锁屏可以从窗口列表与实际焦点核对；Cua 没有「用户刚刚自己输入」的事件，只能在下次读取时发现指针、焦点或内容变了。是接受下一次读取时停下并说明，还是要求通用层先提供可靠的用户输入信号？
5. **叫停时松开按键和鼠标。** 通用层已支持在取消后调用清单声明的收尾工具（见[工具叫停后的收尾工具](../tool/mcp.md#叫停后的收尾工具)）。已核对 Cua Driver 0.73.7 的工具清单和说明：没有专门的松开输入工具，也没有可查询仍按下状态的工具，结论是「未能证明」；详见下文「叫停时松开按键和鼠标的核查」。
6. **已定（2026-12-16）：「不用问我」的范围与确认放哪里。** 「不用问我」只解除当前任务里换程序再问这一步；发送、保存、删除、关闭未保存内容仍然每次都问；任务结束恢复。确认同时放在电脑确认框和待答列表里，手机也能答，任一处先回答另一处消失。见[确认项进入待答列表](../tool/mcp.md#确认项进入待答列表)。
7. **互斥组的默认项。** 同一组先放 Cua Driver，以后 DSH CUA 作为同组另一个插件。设置页沿用现有的单选互斥机制；装了 Cua 后是否默认选中它，还是等你点一次？

## 操作电脑

你说「把左边那个记事本移到右边，选中第二段，改成一句话，先别保存」。Reduction 先说明要操作哪个程序、做什么；你同意一次后，它在这个程序里看窗口和控件、找到第二段、移动真实鼠标和窗口、选中、输入，再读回窗口里的文字、位置和未保存状态，确认真的改对了才说完成。发送、保存、删除或关闭有未保存内容的窗口时，每次都要再问，并把具体内容给你看。每次确认除了桌面确认框，也会出现在待答列表里，手机上也能看到并回答；任一处先回答，另一处消失。你叫停后它不再发出动作；焦点被抢、出现同名窗口或弹窗、锁屏、你自己动了鼠标或键盘时，它会停下说明。换到另一个程序会重新说明并征得同意。

```mermaid
stateDiagram-v2
  state "等待说明" as Request
  state "等待程序同意" as Consent
  state "观察和动作" as Observe
  state "等待具体确认" as Confirm
  state "核对应用里的变化" as Verify
  state "完成" as Done
  state "停下说明" as Stopped
  [*] --> Request
  Request --> Consent: CU01 说明要操作的程序和目的
  Consent --> Observe: CU02 用户同意这个程序本次操作
  Consent --> Stopped: CU03 用户不同意、叫停或目标程序不唯一
  Request --> Stopped: CU12 用户叫停或没有可操作的目标
  Observe --> Observe: CU04 只读查看或已获同意的点击、输入、移动窗口
  Observe --> Confirm: CU06 发送、保存、删除或关闭未保存的窗口
  Confirm --> Observe: CU07 用户同意本次具体内容
  Confirm --> Stopped: CU08 用户拒绝、叫停或内容已变化
  Observe --> Verify: CU05 动作后读回应用状态
  Verify --> Observe: CU09 应用状态还没达到完成条件
  Verify --> Done: CU10 读回内容、位置和未保存状态都符合
  Verify --> Stopped: CU11 无法核对或应用状态与预期不符
  Observe --> Stopped: CU13 用户叫停，不再发动作并松开按键鼠标
  Observe --> Stopped: CU14 焦点被抢
  Observe --> Stopped: CU15 同名窗口或目标不唯一
  Observe --> Stopped: CU16 出现弹窗或锁屏
  Observe --> Stopped: CU17 用户自己动了鼠标或键盘
  Observe --> Request: CU18 目标换到另一个程序，重新说明并征得同意
  Done --> [*]
  Stopped --> [*]
```

| 动作 | 用户能核对的结果 | 实际证据 |
| --- | --- | --- |
| CU01、CU02 | 模型先说明程序与目的；只问这一次，之后同一程序内的点击、输入和移窗不再问 | 模型请求里的程序、窗口标识和目的；确认回执绑定当前任务、程序、进程和窗口；同程序后续动作没有再次弹确认 |
| CU03、CU12 | 没有可操作目标、用户不同意或叫停时，一个动作也不发出 | 工具调用次数不增加；窗口、指针、内容不变；回复写明为什么停下 |
| CU04 | 只读观察直接执行；已同意的点击、输入、移动窗口执行并留下回执 | 窗口、控件、截图的实际返回；指针位置、窗口位置和正文的前后值；动作次数、截图字节数和等待时间记录 |
| CU05、CU09 | 每次动作后读回应用里的真实变化；没达到完成条件就继续观察 | 从窗口控件和正文读回的位置、选中范围、文字与未保存标记；点击成功或驱动返回成功不算完成 |
| CU06、CU07、CU08 | 发送、保存、删除、关闭未保存窗口每次都显示具体内容并单独确认；拒绝或内容变了不执行 | 确认内容包含程序、窗口、具体文字或目标；同意前服务调用次数不增加；同意后只执行一次；等待期间内容或授权变化记入未执行 |
| CU10、CU11 | 只有应用里的实际变化符合任务才完成；无法核对或与预期不符就停下 | 读回的第二段正文、未保存状态、窗口坐标与另一窗口未变；核对失败时不再发出动作并说明差异 |
| CU13 | 用户叫停后不再发出动作，程序里按住的键和鼠标按钮松开 | 停止后工具调用次数不增加；输入状态回读确认没有仍按下的键或按钮；回复给出已停止的说明 |
| CU14、CU15、CU16、CU17 | 焦点被抢、同名窗口或目标不唯一、弹窗或锁屏、用户自己动了鼠标键盘时停下说明 | 窗口列表、实际焦点、弹窗或锁屏画面；同名窗口只列候选不猜；用户接管前后的指针、焦点或内容差异与下一次工具调用记录 |
| CU18 | 换到另一个程序时重新说明并等同意，不在新程序里沿用旧同意 | 目标进程、窗口标识或程序名与已同意项不同；换程序后到再次同意前的动作次数为零 |

### 靠现有通用能力还是靠清单数据

- **沿用现有通用能力**：工具声明与注册、授权核对、调用回执、取消信号、图片结果入口；任务期间复用同一个 MCP 连接并在结束或取消时核实进程退出（L01–L05）；回执丢失后的原身份核对与可重复调用判断（R01–R07）；按副作用声明确认（C01–C07）。模型按现场决定下一步，继续使用现有的模型图片输入和对话循环，不另建桌面专用循环。
- **只放在插件清单和设置目录里**：工具白名单（只暴露下面列出的 15 个），每个工具的说明、插件级使用须知（`usage`）、输入、默认值、风险等级与是否可重复，服务启动声明，以及设置页按 `exclusiveGroup` 画出的互斥单选。通用层不出现 Cua 名称或分支。
- **计划把确认界线落到数据上**：只读工具不问；会修改的工具按程序级同意；发送、保存、删除、关闭未保存内容每次问并显示具体内容。这需要上面前两条通用能力先补齐，不能靠在转发层加 Cua 特判。

### 先给模型的工具

本机清单按下面 15 个接入 Cua Driver 0.73.7（核对过它的 63 个工具声明、参数和自带 `annotations`）。会修改工具的同意范围取自调用参数 `pid`；`click`、`double_click`、`right_click`、`drag`、`press_key`、`hotkey` 标为「可能提交」。设置页把它们放在 `computer-use` 互斥组，装好后不默认选中，等用户点一次：

| 工具 | 用途 | 清单里的等级 | Cua 自带声明 |
| --- | --- | --- | --- |
| `list_windows` | 列出窗口、进程、窗口标识、标题和位置 | 只读 | 只读、可重复 |
| `get_window_state` | 读取一个窗口的控件树，按需附带该窗口截图 | 只读 | 只读、不可重复 |
| `zoom` | 放大窗口截图的局部以读小字 | 只读 | 只读、不可重复 |
| `verify_state` | 按窗口和控件条件核对实际状态 | 只读 | 只读、不可重复 |
| `set_window_frame` | 移动或调整指定窗口的位置和大小 | 会修改（程序级同意） | 可修改、可重复 |
| `click` | 点击窗口里的控件或位置 | 会修改（程序级同意） | 会破坏、不可重复 |
| `double_click` | 双击控件或位置 | 会修改（程序级同意） | 会破坏、不可重复 |
| `right_click` | 右键点击控件或位置 | 会修改（程序级同意） | 会破坏、不可重复 |
| `drag` | 按住拖动选中或移动 | 会修改（程序级同意） | 会破坏、不可重复 |
| `type_text` | 向窗口或控件输入文字 | 会修改（程序级同意） | 会破坏、不可重复 |
| `press_key` | 按一个键 | 会修改（程序级同意） | 会破坏、不可重复 |
| `hotkey` | 按快捷键组合 | 会修改（程序级同意） | 会破坏、不可重复 |
| `set_value` | 设置控件的值 | 会修改（程序级同意） | 会破坏、可重复 |
| `scroll` | 滚动窗口内容 | 会修改（程序级同意） | 可修改、不可重复 |
| `move_cursor` | 把真实鼠标指针移到指定位置 | 会修改（程序级同意） | 可修改、可重复 |

**不给的 48 个**：`list_apps`、`launch_app`、`kill_app`、`bring_to_front`、`invoke_menu`、`debug_window_info`、`clipboard_read`、`clipboard_write`、`get_screen_size`、`get_desktop_state`、`get_cursor_position`、`set_agent_cursor_enabled`、`set_agent_cursor_motion`、`get_agent_cursor_state`、`set_agent_cursor_theme`、`set_agent_cursor_badge`、`check_permissions`、`health_report`、`get_config`、`set_config`、`get_accessibility_tree`、`page`、`get_browser_state`、`browser_prepare`、`browser_navigate`、`browser_motion_policy`、`browser_click`、`browser_type`、`browser_select`、`browser_dialog`、`browser_set_input_files`、`browser_download`、`browser_pointer`、`start_recording`、`stop_recording`、`get_recording_state`、`replay_trajectory`、`install_ffmpeg`、`start_session`、`get_session`、`list_sessions`、`end_session`、`get_guide`、`run_steps`、`run_script`、`check_for_update`、`install_extension`、`parse_visual_regions`。

其中结束进程（`kill_app`）、运行脚本（`run_script`）、剪贴板（`clipboard_read`、`clipboard_write`）、装扩展（`install_extension`、`install_ffmpeg`）、改配置（`get_config`、`set_config`）、自更新（`check_for_update`）、自带浏览器工具（`page`、`get_browser_state`、所有 `browser_*`）明确不给。`run_steps` 会把多步动作合成一次调用，既绕过逐动作确认，输入也是数组，暂不给；`get_desktop_state` 会传整屏画面，不给；`launch_app`、`bring_to_front`、`invoke_menu`、录制与回放、会话管理和诊断工具不属于首轮安全清单。

### 通用层已补上的能力与仍缺的能力

- 本机独立程序经标准输入输出作为 MCP 服务：清单写相对路径和参数，`mcp.mjs` 与 `DesktopMcp.installed` 都支持；程序缺失、不能执行或启动失败时显示未安装或报「没装好」（见 [P01–P05](../tool/mcp.md#本机程序作为-mcp-服务)）。
- 工具的完整 `inputSchema` 原样交给模型并原样校验，布尔、数字、数组、对象和枚举不再改写成文本和正整数（见 [S01–S05](../tool/mcp.md#工具参数说明)）。
- 会修改的工具可按任务记住同意过的范围值，换范围再问，任务结束清掉，「不用问我」只解除本任务换范围再问；不可逆调用始终每次确认（见 [G01–G11](../tool/mcp.md#按任务记住同意过的对象)）。
- 可能提交的工具带必填 `commits` 布尔参数，填 `true` 按不可逆确认；这是靠模型声明的过渡方案，模型可能填错，所以填 `false` 后要读回状态，出现未声明的保存、发送、删除或关闭未保存窗口变化时立刻停下报告（见 [T01–T06](../tool/mcp.md#可能提交的工具)）。
- 取消后调用清单声明的收尾工具，再核实进程树退出（见 [E01–E05](../tool/mcp.md#叫停后的收尾工具)）。
- 仍缺：用户自己动了鼠标或键盘没有即时事件信号，只能在下次读回窗口、焦点或指针时发现；叫停后没有证据能证明按键和鼠标已松开（见上文核查）。

### 叫停时松开按键和鼠标的核查

已核对 Cua Driver 0.73.7 的 63 个工具（`cua-driver list-tools`）和逐个 `cua-driver describe`：

- 工具清单里没有单独的「松开按键/鼠标」或「释放全部输入」工具，也没有返回当前仍按住哪些键或鼠标按钮的查询工具；`get_cursor_position` 只报告指针位置，不报告按下状态。
- `end_session` 只执行光标、录制、配置和其他生命周期清理，不包含输入释放。
- `click`、`double_click`、`right_click` 在正常返回时是一次或多次完整的按下+松开；`press_key` 是按下并松开一个键；`drag` 是一次按下-拖动-松开；`type_text` 和 `set_value` 是写入文字或值。正常返回时不留下按住的键或按钮。
- 但取消可能发生在驱动执行一次调用（尤其是 `drag` 的修饰键、`hotkey` 的组合键或前台 `SendInput`）的中途，进程树被结束时无法证明已经发出的按下事件一定有对应的松开事件；驱动的错误文案也提到拖动失败时修饰键可能仍被按住。因此没有证据能证明叫停后没有按住的键和鼠标按钮，结论是**未能证明**，不把驱动返回成功当成已松开。
- Cua 清单因此不声明收尾工具。通用层的收尾调用已用假 MCP 服务验证；以后驱动提供释放或查询输入状态的工具时，只需在清单里声明收尾工具，不在通用层加名称特判。

### 行为规则已写入，位置与生效条件

工具用法全部写在工具自己的说明里：带同意范围或可能提交的工具，其通用参数说明由通用层加在对应参数上；本插件特有的结构化结果、窗口顺序、读回工具和真实鼠标等说明放在清单条目的 `usage` 字段，由通用层原样附在每个工具说明后面。三句行为规则已写入正式提示词目录 `runtime/api/resources/prompts/catalog/harness/superagent-beta/worker/computer-use.txt`，在 `catalog.json` 登记为 `harness/superagent-beta/worker/computer-use`。任务（worker）的系统提示只在本次任务的已选工具组含有清单里 `exclusiveGroup == "computer-use"` 的插件工具组时，把它附在交付规则之后；不带这一组时提示词与原来逐字节相同，主会话提示词不变。

> 只碰指定的窗口。每一步之后核对实际结果再继续。发现不对就停下说明。

## 接续一次

```mermaid
stateDiagram-v2
  state "等待选择" as Ready
  state "已选定" as Selected
  state "停止" as Stopped
  state "已接收" as Received
  state "待核对" as Unknown
  [*] --> Ready
  Ready --> Selected: DS01 本人选中唯一会话
  Ready --> Stopped: DS02 缺少选择或身份不完整
  Selected --> Stopped: DS03 窗口或会话已变化
  Selected --> Stopped: DS04 有草稿或正在处理
  Selected --> Stopped: DS05 无法核对或不支持条件投递
  Selected --> Received: DS06 原会话返回本次接收凭据
  Selected --> Unknown: DS07 回执丢失或不匹配
  Received --> Stopped: DS08 重复请求未投递
  Stopped --> [*]
  Unknown --> [*]
```

DS01–02 核对本机可信选择结果中的窗口、进程出生时间、应用、账户、项目和线程标识，标题相同不能代替线程标识。DS03–05 在下发前重新观察并核对编辑框身份、草稿状态与忙碌状态。发送端还必须在提交时原子复核以上条件，不能只靠两次独立的键鼠操作。DS06 核对应用确认的请求、线程和运行标识，收到消息只代表已接单。DS07–08 检查实际调用次数，回执未知只允许按原请求查证。单次选择一经使用即失效，跨进程恢复由工单保存原请求编号，不能为不确定的投递重新生成请求。

## 本机边界

- [Codex App Server](https://developers.openai.com/codex/app-server/) 提供 thread/resume 和 turn/start。需要从用户选定的桌面会话取得可信线程标识和可写状态。CLI 进程、相同标题、可恢复的历史记录都不能证明这一点。
- [Antigravity ACP](https://antigravity.google/docs/ide/extensions/acp/) 不能恢复桌面应用或 IDE 保存的会话。保留桌面选定流程，缺少可靠的会话证据时停止。
- 接续对话在本机只读取 [Cua Driver](https://github.com/trycua/cua) 工具声明和进程元数据。0.73.7 的 type_text 可以指定 PID、窗口和控件，不能同时确认线程、无草稿、空闲和接收凭据。这里只报告能力缺口，不读取对话、不截图、不点击或自动切前台；上面的电脑操作方案仍需先补齐列出的通用能力。Windows 的 Codex 应用程序可能名为 ChatGPT.exe，要区分 OpenAI.Codex 安装包和命令行进程。
- 真实投递暂不启用。单测用隔离的应用端验证比较后提交、丢失响应、误投防护和一次性选择等行为。显式提供本机驱动路径时，用例只执行 describe。
