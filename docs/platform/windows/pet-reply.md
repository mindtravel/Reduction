# 桌宠回复的皮肤与布局

桌宠说出一段回复后，文字所在的小窗应与当前皮肤一致。用户把皮肤从信笺切到深色，已经打开的回复直接换色，选中的文字和阅读位置仍保留；不会重新转换正文，也不会闪出另一份回复。长内容在窗口内滚动，回复框避开桌宠，不叠在它身上，也不缩成只能看到一条文字的窄带。

本约定覆盖原生文字与回复网页两层。语音转写及定稿、网页尚未回报高度或网页失败时，同一个原生文字框顶着；其余时候正文交给网页渲染。网页里仍是外层回复页和 CARD iframe；文字、卡片点击、外部链接沿用现有边界。链接和卡片点击只由网页层处理；原生文字层显示的是同一份文字的纯文本。

## 从摘要打开原回复

工单完成后，桌宠和聊天面板展示同一段摘要。点卡名看卡，点「展开」跳到聊天面板里的原消息。只有正文和摘要不同才显示「展开」。朗读继续使用口播稿。

```mermaid
stateDiagram-v2
    state "已保存" as Saved
    state "摘要" as Preview
    state "已打开正文" as Open
    state "已移除" as Missing
    state "短回复" as Plain
    [*] --> Saved
    Saved --> Preview: PR01 显示已保存的摘要
    Preview --> Open: PR02 按消息标识展开
    Preview --> Missing: PR03 消息已移除
    Open --> Open: PR04 再次定位
    Saved --> Plain: PR05 无额外正文
    Missing --> [*]
    Plain --> [*]
```

PR01 原先普通回复取完成事件的全文，工单取口播稿，导致全文挤占气泡或卡片入口丢失。现在保存成功后从同一条消息取可见摘要和已核实链接，播放标识只控制朗读。PR02 和 PR04 检查同摘要的两条消息中只有目标正文可见。PR03 提示找不到消息，禁止按文字猜测。PR05 用下一轮短回复检查按钮和目标均已清空。

## 回复下方的卡片链接

回复的摘要或正文提到卡片，或者工单交付留下了已核实成品时，回复下面固定多一行卡片链接。对话页里的消息和桌宠气泡都从同一条回复记录取这些卡片，用同一个渲染函数画出这一行；点一下直接打开对应的卡片。回复没有涉及卡片时，这一行不显示，也不留空白。卡片改名后仍按稳定 ID 打开当前卡片，删除后提示无法定位。旧气泡里的「引用卡片」选卡按钮保持删除。

| 编号 | 状态与证据 |
| --- | --- |
| CL01 | 回复记录接受新的较新回复后，从语音摘要、正文里的 `#card=` 链接和已核实成品取出卡片，按首次出现顺序去重；对话页与气泡显示同一组标题和地址 |
| CL02 | 回复记录没有本地卡片链接时，对话页与气泡都不渲染链接行 |
| CL03 | 点击链接行的卡片，对话页与气泡都按链接里的稳定 ID 打开卡片；卡片已删除时显示无法定位，不跳到同名新卡 |

## 主题来源与消息

长回答还在朗读时，即使气泡的普通展示时间已到，也要等这条回答读完。手动关闭一直有效。朗读其他内容不会替旧回答续时。开始录音会静默停播，这时不会收到界面停止通知，所以宿主直接读取语音控制器当前播放的身份。

```mermaid
stateDiagram-v2
    state "无播放" as quiet
    state "正在播放" as playing
    [*] --> quiet
    quiet --> playing: PA01 播放器实际开始
    playing --> quiet: PA02 播放器完成<br/>PA03 停止或重置<br/>PA04 播放失败
    playing --> playing: PA05 忽略旧播放回调
```

PA03 的旧实现依赖界面事件，静默停播后仍显示朗读中。用隔离播放器触发开始、结束和静默停止，读取播放身份。`SpeechController.playingId` 是唯一事实：宿主在页面事件和快照里给出它的投影，页面 `state.speaking` 只是该投影的派生值，桌宠 `readingLine` 直接读取宿主按播放身份算出的投影，都不另存一份状态。同一行重新朗读时旧回调迟到也不能清掉新的播放身份。窗口在同一行仍被朗读时暂停自动收起，结束后沿用原截止时间。

网页加载应用的 `css/app.css` 基础 token、生成的 `css/skins.css` 和 `js/core/skin-catalog.js`。皮肤 ID 从安装目录解析，未安装或无效的 ID 使用目录声明的 `fallback`，不修改用户已经保存的偏好。外层背景、文字与边框使用该皮肤已有的 `pet.surface`、`pet.ink`、`pet.border`；其余排版和 CARD 样式仍由皮肤包提供，不另建颜色对照表。

外层维护 `document.documentElement.dataset.skin`，CARD 使用现有主题绑定随它更新。不得对 iframe 写死 `color-scheme: dark`，也不得用重新挂载正文实现换肤。

| 边界 | 数据与处理 |
| --- | --- |
| 宿主 `GET /pet` | 保留已有字段，附加 `replyTheme: {surface, ink, border}`；三个值均为 `#RRGGBB`。`skin` 与颜色从同一份皮肤选择快照解析 |
| 新正文 | `{version, words, skin}`；`version` 是安全整数且大于当前正文版本，`words` 是字符串。旧消息没有 `skin` 时保留已确认主题 |
| 仅换肤 | `{type: 'skin', skin, version}`；只接受当前版本，初始无正文时可接受版本 0。不增加正文版本，不发 `importCard` 请求 |
| 网页回执 | 继续使用 `ready`、`height:<version>:<height>`、`fallback:<version>`；过期回执不影响新回复 |
| 点击回执 | 继续使用 `card:<version>:<reference>` 和 `external:<version>:<url>`，只接受当前正文中的可信用户点击 |

`InstalledSkins.petAppearance` 提供原生三色。原生在显示回复前应用 `replyTheme`，并在已显示时更新原生文字、边框及 WebView 背景。仅换肤不重新调用发送正文的入口，不改回复版本、文本、选区或渲染状态。

## 回复渲染状态机

本图描述当前正文在网页层的渲染状态；原生窗口的显示与收起仍由原生宿主管理，原生文字只是网页未就绪或失败时的同一层。无效版本、旧内容结果、旧换肤消息或未来版本的单独换肤消息不触发状态转换，也不能覆盖当前正文或主题。

```mermaid
%%{init: {"layout":"elk","state":{"useMaxWidth":false,"rankSpacing":90,"nodeSpacing":90}}}%%
stateDiagram-v2
    direction LR
    state "等待正文" as idle
    state "原生文字顶着，转换当前正文" as loading
    state "网页显示当前正文" as shown
    state "原生文字显示，网页不可用" as fallback
    [*] --> idle
    idle --> loading: RP01 接受首个新版本正文
    loading --> shown: RP02 当前正文渲染成功
    loading --> fallback: RP03 当前正文转换失败
    shown --> loading: RP04 接受较新版本正文
    fallback --> loading: RP05 回退后接受新正文
    loading --> loading: RP06 新版本取代在途正文<br/>RP08 转换期间仅更新当前主题
    shown --> shown: RP07 换肤保留正文和阅读状态<br/>RP11 可信点击交给宿主<br/>RP12 内容或显示条件变化后重新布局
    idle --> idle: RP09 初始化已安装皮肤
    fallback --> fallback: RP10 更新回退主题
```

| 编号 | 实际证据 |
| --- | --- |
| RP01 | 接受较新版本，按该版本发出一次 `importCard` 请求；转换期间不会把旧正文当作当前回复 |
| RP02 | 当前版本的实际 CARD iframe 可读，回报该版本的内容高度；外层与 iframe 都使用当前安装皮肤 |
| RP03 | HTTP 失败、响应无有效正文或当前渲染失败时，发出当前版本 `fallback`，网页收起，同一个原生文字框显示同一份文字 |
| RP04 | 显示中收到更高版本，接受新文字；旧版本的点击与高度回执不再生效 |
| RP05 | 回退后收到更高版本可再次渲染；旧失败回执不能压过新正文 |
| RP06 | 两个转换先后在途，后一个先完成时只显示后一个；较早请求随后成功或失败均不能覆盖它 |
| RP07 | 遍历安装目录中的全部皮肤：实际 iframe 节点不变、选中文字不变、滚动位置保留，`importCard` 次数不增加；外层三色与目录 `pet` token 一致，iframe 保留同皮肤普通 CARD 挂载的纸面与文字样式 |
| RP08 | 转换期间收到同版本皮肤消息，完成后直接使用最新主题，不重新发起正文转换 |
| RP09 | 无正文时解析目录默认或指定已安装皮肤；未知皮肤回退到同目录的默认项，没有独立颜色表 |
| RP10 | 原生文字显示期间换肤只改变主题，不清空文字、重置版本或再次请求 `importCard` |
| RP11 | 网页层里真实用户点击当前版本的卡片或 HTTP(S) 链接产生对应宿主消息；脚本合成点击、非法协议和旧版本点击的宿主消息数为零。原生文字层不生成链接 |
| RP12 | HTML 内容高度、字体、DPI 或工作区变化后取得实际尺寸；回复框仍在工作区内、与桌宠留有间距，长内容可滚动 |

## 布局边界

原生回复框采用明确的可读宽度，通常约 400 DIP（含内边距），并受当前工作区宽度约束。文本使用独立测量；不能从已折叠控件的 `DesiredSize` 推导窗口尺寸。HTML 的高度回执只决定当前版本的内容高度，再由原生工作区上限约束。

## 语音原位定稿

按住说话再松开，最后看到的就是复制或发送的文本。识别器可以修订用词和标点。听写复制到剪贴板，语音对话提交给助手，助手随后给出的回答才使用富文本。

```mermaid
stateDiagram-v2
    state "等待输入" as idle
    state "实时文字" as Listening
    state "最终文字" as Transcript
    [*] --> idle
    idle --> Listening: VT01 开始听写
    Listening --> Listening: VT02 更新暂定文字
    Listening --> Transcript: VT03 在原框定稿
    Transcript --> Transcript: VT04 忽略迟到的网页回执
    Transcript --> Listening: VT05 开始下一段
```

VT03 旧版把定稿当成新回答，切换正文控件并重置高度。验收读取实际窗口、文字控件、版本、位置与高度。没有收到暂定文字时直接建立原生文字框。识别失败沿用错误提示，不复制或提交失败提示。

按住说话时，小窗里的字一秒变好几次。这段时间小窗一打开就有三行高，先写「在听…」，随后直接换成听到的字：只用原生文字显示，不转换成 CARD，不换版本；字变多时只往高处长，一句被改短时不缩回去，位置和宽度不动。暂定文字不靠定时去问：桌宠在按住期间挂起一条 `GET /pet?after=<lineId>`，宿主出现新行立即返回，没有新行约 25 秒返回；松手、退出或连接丢失都中止这条请求。松手后仍在原框定稿。验证入口：`PetReplyCheck.exe <ReductionPet.exe> <service> --live-words`，逐条读取窗口的实际宽、高和位置。

桌宠边界、回复窗口及监视器工作区必须处于同一 DIP 坐标系。优先选择能容纳回复的桌宠上方或下方位置，必要时选择侧边；最终矩形既在工作区内，又不与桌宠矩形相交。覆盖屏幕四角、负坐标显示器和高 DPI；不得通过压扁内容区域来避免越界。

原生文字与 HTML 正文是互斥的显示方式，按钮和内容区各有实际布局空间。长正文在内容区内滚动，复制、选择和关闭入口仍可用。HTML 正文直接使用 CARD 编辑语义，修改只留在这次桌宠气泡里，不回写卡片或对话；原生“复制全文”复制编辑后的文字。换肤只更新样式，不能用重新载入网页、重新转换正文或重置窗口尺寸来替代主题更新。

## 实现与验收

[回复网页](../../../app/desktop-host/resources/pet-reply.html)与[消息处理](../../../app/desktop-host/resources/pet-reply.js)复用[现有 CARD 挂载与主题绑定](../../../plugin/standard/cards/ui/render/components/index.js)。[宿主颜色快照](../../../app/desktop-host/src/host/Desktop.kt)提供目录解析后的原生颜色，由 [HTTP 路由](../../../app/desktop-host/src/http/DesktopHttpRoutes.kt)返回；[原生桌宠](../../../platform/windows/native/pet.cs)负责显示前应用颜色、暂定文字的挂起请求以及窗口测量、定位。

原生气泡只用一张状态表决定显示哪一层和哪些控件可见：`text.Visibility`、`cardView.Visibility`、`expand.Visibility`、答题区可见性都从当前状态派生，不再另存 `fallback`、`cardReady` 或 `cardLoadFailed` 布尔量。网页装载进度另用 `PageState`（未打开/装载中/就绪/失败）记录。`Native` 合并了原先的失败回退和手动编辑：两者都只保留原生文字并忽略网页接管，无需再多一个状态。

| 状态 | 谁进 | 谁出 | 可见内容 |
| --- | --- | --- | --- |
| `Hidden` | 初始或关闭 | `Say`/`ShowReply` 到 `Text`；`Hear`/`FinishSpeech` 到语音状态 | 窗口收起，原生文字和网页都折叠 |
| `Text` | 普通或摘要回复开始 | 当前版本网页高度到 `Card`；网页失败、超时或「编辑原文」到 `Native`；新回复重置；关闭到 `Hidden` | 原生文字；网页折叠，可被当前版本接管 |
| `Native` | `Text` 失败、超时或点「编辑原文」 | 新回复到 `Text`；下一段语音到 `Listening`；关闭到 `Hidden` | 原生文字；含编辑，网页不再接管，迟到高度忽略 |
| `Card` | `Text` 收到当前版本有效高度 | 新回复到 `Text`；关闭到 `Hidden` | CARD 网页，原生文字折叠 |
| `Listening` | `Hear` 开始或下一段语音 | `FinishSpeech` 到 `Transcript`；新回复或关闭 | 原生文字保留实时暂定文字和固定最小高度 |
| `Transcript` | `Listening` 收到定稿 `FinishSpeech` | 下一段 `Hear` 到 `Listening`；新回复或关闭 | 原生文字保留定稿，忽略迟到的网页回执 |

不能再少：`Hidden` 决定窗口和服务断开；`Card` 是唯一网页层；`Text` 要允许网页随后接管；`Native` 要让失败和手动编辑都不再被网页替换；`Listening` 与 `Transcript` 分别承担暂定文字可继续改写和定稿后不被下一页顶替，合成一个就要再加布尔量。语音定稿留在原生文字层，「展开」入口在摘要短于正文时保留。

浏览器回归使用 mock WebView 消息桥、真实 `mountHtml` 和安装皮肤全包，读取实际样式、iframe 身份、选区、滚动、请求次数与点击回执。原生回归使用可注入的桌宠边界和工作区，在隔离窗口中读取实际测量结果，不依赖已折叠控件的缓存尺寸；另用挂起的 `/pet?after` 夹具验证松手或退出时请求被中止、没有遗留等待线程。验收不安装、启动或重启用户正在使用的桌宠，也不读取或写入用户私人卡库。

[浏览器回归入口](../../../dev/checks/platform/windows/pet-reply-theme.mjs)直接在内存中装配当前资源，不覆盖共享生成目录。运行 `node dev/checks/platform/windows/pet-reply-theme.mjs <验收输出目录>`，得到逐皮肤截图、状态边和实际消息记录；可用 `CHROME_PATH` 指定隔离浏览器。

## 气泡内阅读卡片

卡片还没读完就关掉气泡，或者开始下一次录音，网页应立即撤销读取。即使旧请求随后失败，也不会弹出主面板。仅为打开外部链接而暂时隐藏时，保留原阅读位置。

原生窗口用更高的版本发送 `{type: "dismiss", version}`。阅读器取消正文转换与卡片请求，卸载两个页面并停止测量。迟到的关闭消息不能清空下一条回答。RC06 的旧实现只隐藏窗口，慢请求仍会挂载旧卡片。

点回答中的卡片名，就地展开只读正文。返回时保留原回答的选区和阅读位置。编辑仍交给主面板。宿主未提供预览、卡片已失效或读取失败时，沿用原有的卡片跳转。只接受当前回复中可信的点击，迟到的结果不能覆盖新回答。

```mermaid
stateDiagram-v2
    state "阅读回复" as reply
    state "读取卡片" as loading
    state "阅读卡片" as card
    state "已关闭" as closed
    [*] --> reply
    reply --> loading: RC01 点击卡片
    loading --> card: RC02 身份匹配并完成渲染
    loading --> reply: RC03 无法预览转交宿主
    card --> reply: RC04 返回原回复
    loading --> reply: RC05 新回复取代旧请求
    loading --> closed: RC06 关闭时取消读取
    card --> closed: RC07 关闭时卸载卡片
    closed --> reply: RC08 显示下一条回复
```

以真实点击、卡片 ID、原 iframe 身份、滚动位置、宿主回执及迟到响应后的正文为证据。切换皮肤不重新读取卡片。
