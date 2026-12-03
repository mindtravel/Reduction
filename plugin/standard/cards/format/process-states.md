# CARD 子状态转移图 · 审阅稿

## 总览 · 从哪里读起

```mermaid
flowchart TD
  A["原件和文字"] -->|放进卡片| C["CARD · 在这里编辑和标注"]
  C -->|只导出可以公开的内容| F["发给别人的文件"]
  style C fill:#184e50,stroke:#103e40,color:#ffffff,stroke-width:3px,font-weight:bold
```

比如，把一张照片放进卡片，写上图注，再给自己留一句私密备注。发给别人的 PDF 里有照片和图注，私密备注留在卡片里。保存、移动、删除和恢复使用同一种写入请求。阅读与交付使用同一套附件引用规则。公开文件经过已登记的格式、公开快照和发布前复核。

## 01 · 附件怎样进入正文

把照片拖进卡片时，应用先存好原图，再把图片插进草稿。遇到其他格式或文字解码失败时，应用生成原件链接，仍走同一个插入步骤。

```mermaid
flowchart TD
  A["选中文件"] -->|读取并暂存| B["原件已暂存"]
  B -->|按格式转换| C["正文内容或原件链接"]
  C -->|插入| D["附件已进入草稿"]
  classDef main fill:#e8f3f1,stroke:#28615d,stroke-width:2px,color:#153d3b,font-size:20px,font-weight:bold
  classDef result fill:#184e50,stroke:#103e40,stroke-width:3px,color:#ffffff,font-size:20px,font-weight:bold
  class A,B,C main
  class D result
  linkStyle 0,1,2 stroke:#28615d,stroke-width:3px
```

**插在哪里？** 指定了位置就插在那里，否则加在末尾。空卡只有一个空段落时，附件替换这个空段落。

**什么时候停下来？** 文件超限、读取失败、插入位置失效或暂存失败，本次插入就停止。原件已经暂存，但转换或插入出错时，应用会请求释放它。PDF 的缩略图是在插入后生成的，即使缩略图失败，原件仍在。

**只想把文件随卡带上？** 在文件工具里选挂载。权限和文件检查通过后，原件会进入附件清单，正文保持原样。[格式规则](routes.md) · [附件转换](../ui/attachment-insertion.js) · [编辑器插入](../ui/cards.js) · [文件挂载](../../../harness/agent-company/jvm/src/cards/CardFiles.kt)

## 02 · 暂存原件何时归卡或释放

把照片插进草稿时，应用先替你存着原图。卡片保存成功，原图才成为这张卡的附件。

```mermaid
flowchart TD
  A["原图已暂存"] -->|02.1 插入照片| B["草稿用到了原图"]
  B -->|02.2 回执确认已随卡保存| C["已随卡保存"]
  B -.->|02.3 撤销后已无引用| R["等待清理暂存"]
  A -.->|02.4 插入失败| R
  R -.->|02.5 清理成功| X["暂存已释放"]
  classDef main fill:#e8f3f1,stroke:#28615d,stroke-width:2px,color:#153d3b,font-size:20px,font-weight:bold
  classDef result fill:#184e50,stroke:#103e40,stroke-width:3px,color:#ffffff,font-size:20px,font-weight:bold
  classDef detail fill:#f6f7f8,stroke:#939d9e,stroke-width:1px,color:#465454,font-size:15px
  class A,B main
  class C result
  class R,X detail
  linkStyle 0,1 stroke:#28615d,stroke-width:3px
  linkStyle 2,3,4 stroke:#849191,stroke-width:1.3px
```

**撤销后还能找回吗？** 当前草稿、撤销记录、已存的草稿或待提交的请求只要还有一处引用原图，就先保留暂存。保存失败时也保留它。没有引用时才请求清理。没收到清理确认，下次会再核对。

回执确认归卡后，可用卡片附件清单及原件字节核对。清理前读取实际附件引用，代码块或注释里的附件 ID 字样只作为文字。关闭后重开草稿，要继续保留它仍引用的暂存原件。[草稿保留规则](../ui/attachment-insertion.js) · [原件随卡保存](../src/CardRepository.kt)

## 03 · 正文渲染、媒体预览与原件取回

打开一张带照片的卡，你可以看正文，也可以点原件链接取回照片。图片预览和原件下载各自读取文件，其中一项失败时，另一项仍可能成功。

```mermaid
flowchart TD
  A["卡片正文"] -->|打开卡片| B["正文已显示"]
  B -->|找到附件地址| C["找到附件地址"]
  C -->|读原件成功| D["已取回原件"]
  C -.->|媒体解码成功| P["可以预览"]
  classDef main fill:#e8f3f1,stroke:#28615d,stroke-width:2px,color:#153d3b,font-size:20px,font-weight:bold
  classDef result fill:#184e50,stroke:#103e40,stroke-width:3px,color:#ffffff,font-size:20px,font-weight:bold
  classDef detail fill:#f6f7f8,stroke:#939d9e,stroke-width:1px,color:#465454,font-size:15px
  class A,B,C main
  class D result
  class P detail
  linkStyle 0,1,2 stroke:#28615d,stroke-width:3px
  linkStyle 3 stroke:#849191,stroke-width:1.3px
```

**只看到文件名，能取回文件吗？** 即使不能预览，只要原件链接有效，仍可点开。附件引用无效或设备找不到地址时，其余正文照常显示。测试会读出原件、核对字节，另行检查图片和音视频能否解码。

旧式媒体地址在读入时归入同一套附件引用。正文净化、渲染和导出沿用归一后的引用，宿主按本次可读的原件提供资源。打开正文时，应用先检查并清理页面内容。缺少清理工具时会报错。阅读框在加载中被换掉，则结束这次显示。[渲染器](../ui/render/renderer.js) · [附件地址](../ui/render/components.js) · [读取原件的测试](test/js/attachment-formats.test.mjs)

## 04 · 编辑、标注与只读重开

把图注从“周一”改成“周二”，保存后再打开，应该能在原处读到“周二”。用输入法打字时，要等选字确定，草稿才跟着改。

```mermaid
flowchart TD
  A["正在读卡"] -->|点编辑| B["正文可编辑"]
  B -->|改字或标注| C["草稿已更新"]
  C -->|保存成功后重开| D["读到新正文"]
  B -.->|用输入法打字| I["选字中"]
  I -.->|确定新的文字| C
  classDef main fill:#e8f3f1,stroke:#28615d,stroke-width:2px,color:#153d3b,font-size:20px,font-weight:bold
  classDef result fill:#184e50,stroke:#103e40,stroke-width:3px,color:#ffffff,font-size:20px,font-weight:bold
  classDef detail fill:#f6f7f8,stroke:#939d9e,stroke-width:1px,color:#465454,font-size:15px
  class A,B,C main
  class D result
  class I detail
  linkStyle 0,1,2 stroke:#28615d,stroke-width:3px
  linkStyle 3,4 stroke:#849191,stroke-width:1.3px
```

**什么时候更新？** 选字期间只在屏幕上显示临时文字。确定的内容与原文相同，就留在编辑状态。继续改表格时，编辑器只重画受影响的图表。

工具添加隐私或日期标注时，需要在允许标注的范围内找到唯一一处原文。目标无效或有多处匹配，正文保持原样。保存的是作者写的正文与附件引用。重开时再生成图表和复制按钮，编辑工具条只在编辑时显示。[字段与输入法](../ui/html-fields.js) · [标注匹配](src/CardAnnotation.kt) · [编辑与重开测试](test/js/edit-roundtrip.test.mjs)

## 05 · PDF 版本与译文附件

同一张卡可以放两版 PDF。选中其中一版看译文时，应用按这一版的原件和页码核对，核对通过才显示译文。

```mermaid
flowchart TD
  A["卡片里的 PDF"] -->|05.1 选择版本| B["已选定原件"]
  B -->|05.2 打开这版译文| C["核对译文页"]
  C -->|05.3 核对通过| D["显示这版译文"]
  C -.->|05.4 缺页或不匹配| F["译文读取失败"]
  classDef main fill:#e8f3f1,stroke:#28615d,stroke-width:2px,color:#153d3b,font-size:20px,font-weight:bold
  classDef result fill:#184e50,stroke:#103e40,stroke-width:3px,color:#ffffff,font-size:20px,font-weight:bold
  classDef detail fill:#f6f7f8,stroke:#939d9e,stroke-width:1px,color:#465454,font-size:15px
  class A,B,C main
  class D result
  class F detail
  linkStyle 0,1,2 stroke:#28615d,stroke-width:3px
  linkStyle 3 stroke:#849191,stroke-width:1.3px
```

**怎么加一版？** 可以选卡里已有的 PDF，也可以选新文件。新文件要能打开且在大小限制内，暂存成功后才把版本写进草稿。版本名重复，或同一个附件 ID 已经在组件里，会提示重新选择。旧图片式 PDF 和现代 PDF 组件用同一附件规则取得原件。

**译文怎么保存？** 长译文拆成几份附件，每份记下对应的原件和起始页。任何一份暂存失败，本轮已暂存的分片都会请求释放。读取时还会查分片版本、顺序、内容结构和总页数。旧式译文链接也能读取。切换 PDF 后，从新选的版本重新核对。[PDF 版本](../ui/multilingual-pdf/pdf-versions.js) · [译文分片](../ui/multilingual-pdf/pdf-translation-storage.js)

## 06 · 草稿保存、回执丢失与重试

写完一段话后断了线，卡库可能已经保存，编辑器却还没收到回执。点“重试”会核对刚才那一次保存。

```mermaid
flowchart TD
  D["本机草稿"] -->|06.1 提交保存| W["等待答复"]
  W -->|06.2 确认成功| Z["已保存"]
  W -.->|06.3 答复不明| P["结果待核对"]
  P -.->|06.4 原请求重试| W
  W -.->|06.5 写入冲突| K["保留草稿"]
  classDef main fill:#e8f3f1,stroke:#28615d,stroke-width:2px,color:#153d3b,font-size:20px,font-weight:bold
  classDef result fill:#184e50,stroke:#103e40,stroke-width:3px,color:#ffffff,font-size:20px,font-weight:bold
  classDef detail fill:#f6f7f8,stroke:#939d9e,stroke-width:1px,color:#465454,font-size:15px
  class D,W main
  class Z result
  class P,K detail
  linkStyle 0,1 stroke:#28615d,stroke-width:3px
  linkStyle 2,3,4 stroke:#849191,stroke-width:1.3px
```

**等待时还能继续写。** 应用在本机记下所属卡库、操作 ID 和完整请求，再发给宿主。保存、移动、删除和恢复都用这个提交入口。本机记录写入失败时，这次请求停在发送前。重试沿用原 ID 和请求内容。宿主已处理过就返回原回执，同一编号换参数会被拒绝。等待期间新写的文字留在草稿里，原回执应用后再单独保存。

**结果只确认到哪一步，就显示到哪一步。** 正文已存但改名被拒时，卡片留在原路径，名称仍待处理。新建成功却暂时找不到原卡时，编辑器保留草稿和原请求。切换了卡库，可以回到原库重试，也可以选“保留草稿，停止重试”。通常要等编辑器应用了回执，才清除原请求。[请求冻结](../ui/card-write.js) · [应用回执](../ui/cards.js) · [持久化回执](../../../../data/src/storage/library/PersonalTransaction.kt)

## 07 · 本机草稿遇到较新的卡片版本

多段文字同时变化时逐段建立同一份对应关系，再比较各段的文字节点。完整组件结构和顺序可核对时，可以同时产生多处分歧；远端保留的同一组件可以携带新位置或新原件。重复组件无法唯一对应、标签层级变化或发生无法确认的重排时，保留完整草稿进入整篇比较，不用猜测位置覆盖。

你在一处改了标题，另一处已经保存了新段落。再次保存时，编辑器把开始编辑时的原文、本机草稿和库中正文放到一起比较。

```mermaid
flowchart TD
  A["草稿遇到冲突"] -->|读取当前卡片| B["比较三个版本"]
  B -->|改动可合并| M["合并稿就绪"]
  M -->|确认版本仍有效| Z["提交合并稿"]
  B -.->|同一处改法不同| C["逐处选择"]
  C -.->|分歧已解决| M
  B -.->|段落结构对不上| H["比较整篇"]
  H -.->|选定一个版本| M
  classDef main fill:#e8f3f1,stroke:#28615d,stroke-width:2px,color:#153d3b,font-size:20px,font-weight:bold
  classDef result fill:#184e50,stroke:#103e40,stroke-width:3px,color:#ffffff,font-size:20px,font-weight:bold
  classDef detail fill:#f6f7f8,stroke:#939d9e,stroke-width:1px,color:#465454,font-size:15px
  class A,B,M main
  class Z result
  class C,H detail
  linkStyle 0,1,2 stroke:#28615d,stroke-width:3px
  linkStyle 3,4,5,6 stroke:#849191,stroke-width:1.3px
```

**哪里需要你选择？** 卡片已移到别处时，先点“核对当前位置”。同一处文字出现分歧，可以逐处选择。所有分歧都属于公开内容时，也能采用通过校验的建议。涉及私人标注的分歧留在本机选择。段落结构无法对齐时，可以整版选用，也可以回去继续编辑。

**什么时候重新比较？** 可选“稍后”保留草稿。应用合并稿前，编辑器再核对卡片身份、草稿、卡库和库中版本。期间有变化就放弃这次比较结果，保留最新改动。核对通过才按 06 保存。[合并规则](../ui/merge.js) · [核对与再次保存](../ui/cards.js)

### 本机文字合并验收状态

```mermaid
%%{init: {"state": {"useMaxWidth": false}}}%%
stateDiagram-v2
    state "三份正文已读取" as Ready
    state "存在逐处文字分歧" as Conflicts
    state "合并稿已形成" as Merged
    state "拒绝猜测组件对应" as Rejected
    [*] --> Ready
    Ready --> Merged: MG01 独立文字改动一起保留
    Ready --> Conflicts: MG02 多段分歧分别列出
    Ready --> Rejected: MG03 结构变化或重复组件无法定位
    Conflicts --> Merged: MG04 按逐处选择生成合并稿
    Merged --> [*]
    Rejected --> [*]
```

## 08 · 移动卡片

把卡片从“草稿”移到“归档”时，打开目录选择器只是选位置。收到移动成功的回执后，界面才在新目录打开原卡。

```mermaid
flowchart TD
  A["卡在原目录"] -->|读到卡片版本| B["选择目录"]
  B -->|确认新目录| W["等待答复"]
  W -->|移动成功| Z["原卡已移动"]
  W -.->|位置或版本冲突| F["移动被拒"]
  F -.->|重新选择| B
  W -.->|回执丢失| U["结果待核对"]
  U -.->|原请求重试| W
  classDef main fill:#e8f3f1,stroke:#28615d,stroke-width:2px,color:#153d3b,font-size:20px,font-weight:bold
  classDef result fill:#184e50,stroke:#103e40,stroke-width:3px,color:#ffffff,font-size:20px,font-weight:bold
  classDef detail fill:#f6f7f8,stroke:#939d9e,stroke-width:1px,color:#465454,font-size:15px
  class A,B,W main
  class Z result
  class F,U detail
  linkStyle 0,1,2 stroke:#28615d,stroke-width:3px
  linkStyle 3,4,5,6 stroke:#849191,stroke-width:1.3px
```

草稿未处理或版本读不到时，界面不会提交移动。关闭选择器或选回原目录也不会提交移动。移动成功后卡片 ID 保持不变，原先有效的历史路径仍指向同一张卡。宿主重放已有回执时不会再移动一次。[目录选择与待核对操作](../ui/card-lifecycle.js) · [真实移动用例](../../../../dev/checks/platform/desktop-common/card-lifecycle-ui.mjs)

## 09 · 删除、回收站与恢复

误删一张卡，可以从回收站点“恢复”。每个回收站条目对应一次删除，恢复后仍能按原 ID 打开卡片和附件。

```mermaid
flowchart TD
  A["卡片在库中"] -->|确认删除| T["卡片在回收站"]
  T -->|核对凭据并恢复| Z["原卡可重开"]
  A -.->|版本不符或原件损坏| F["删除被拒"]
  T -.->|目标被占或原件不完整| T
  classDef main fill:#e8f3f1,stroke:#28615d,stroke-width:2px,color:#153d3b,font-size:20px,font-weight:bold
  classDef result fill:#184e50,stroke:#103e40,stroke-width:3px,color:#ffffff,font-size:20px,font-weight:bold
  classDef detail fill:#f6f7f8,stroke:#939d9e,stroke-width:1px,color:#465454,font-size:15px
  class A,T main
  class Z result
  class F detail
  linkStyle 0,1 stroke:#28615d,stroke-width:3px
  linkStyle 2,3 stroke:#849191,stroke-width:1.3px
```

**删除与恢复各查什么？** 删除时核对卡片版本和原件完整性。任一项未通过，这次删除不会更改卡库。恢复时核对本次删除凭据、目标路径和原件。目标被占时，恢复请求可以指定另一个可用位置。原件不完整则保留回收站条目。

**等不到回执怎么办？** 可以从回收站重试原来的删除或恢复，宿主先查这次操作的回执。卡片恢复后再次删除，会得到新的删除凭据。此时重放第一次恢复只会拿到第一次的结果。另起一次恢复也必须使用当前有效的删除凭据。[删除与恢复事务](../../../../data/src/storage/library/PersonalTransaction.kt) · [旧凭据、目标占用与损坏原件用例](../../../../data/test/personal/CardLifecycleTest.kt)

## 10 · 整理建议与逐卡确认

在桌面看到“把这一行改成标题”的建议时，先打开原文和建议对照。预览期间原卡保持原文，点“确认修改这张卡”才会核对并写回。

```mermaid
flowchart TD
  A["待审建议"] -->|打开对照| B["原文与建议"]
  B -->|确认修改这张卡| C["核对这条建议"]
  C -->|核对通过| Z["本卡已确认"]
  B -.->|要求修改建议| N["等待新批次"]
  N -.->|新建议就绪| A
  C -.->|批次失效或写回受阻| F["保留当前正文"]
  classDef main fill:#e8f3f1,stroke:#28615d,stroke-width:2px,color:#153d3b,font-size:20px,font-weight:bold
  classDef result fill:#184e50,stroke:#103e40,stroke-width:3px,color:#ffffff,font-size:20px,font-weight:bold
  classDef detail fill:#f6f7f8,stroke:#939d9e,stroke-width:1px,color:#465454,font-size:15px
  class A,B,C main
  class Z result
  class N,F detail
  linkStyle 0,1,2 stroke:#28615d,stroke-width:3px
  linkStyle 3,4,5 stroke:#849191,stroke-width:1.3px
```

**确认时查什么？** 系统核对当前批次、权限、卡片保护、未保存的草稿和正文。库中正文仍与提案原文一致才写入修改。已经是建议结果时，登记确认即可。正文另有变化时，保留作者当前版本。要求重新拟定后，旧批次的建议失效。

**同批有好几张卡呢？** 一次只确认一张，其余卡片仍可单独审阅。重复确认同一项会读取已有回执，重启后也能核对原确认结果。[桌面审批](../../../harness/agent-company/jvm/src/chief/ChiefOffice.kt) · [审批与重放用例](../../../../dev/checks/platform/desktop-common/card-organization-approval.cjs)

## 11 · 从作者视图取得公开快照

你写在卡片上的私密备注，自己能看见。点导出时，应用会重新确定别人能看到哪些正文、能拿到哪些原件。把这两样一起记下来，就是本次导出的「公开快照」。

```mermaid
flowchart TD
  A["已选导出格式"] -->|设备支持该格式| B["检查能否分享"]
  B -->|筛选公开内容| C["公开正文就绪"]
  C -->|记录获准原件| D["快照已就绪"]
  A -.->|格式不支持| X["本次导出停止"]
  B -.->|整卡私密或读不到正文| X
  classDef main fill:#e8f3f1,stroke:#28615d,stroke-width:2px,color:#153d3b,font-size:20px,font-weight:bold
  classDef result fill:#184e50,stroke:#103e40,stroke-width:3px,color:#ffffff,font-size:20px,font-weight:bold
  classDef detail fill:#f6f7f8,stroke:#939d9e,stroke-width:1px,color:#465454,font-size:15px
  class A,B,C main
  class D result
  class X detail
  linkStyle 0,1,2 stroke:#28615d,stroke-width:3px
  linkStyle 3,4 stroke:#849191,stroke-width:1.3px
```

**草稿算哪一份？** 在界面点导出，先尝试保存。草稿还需要处理时，停在编辑器。桌面工具可以读取当前草稿，并记下它用到的暂存原件，留到交付前再核对。

**哪些原件会随卡交付？** 正文无需删减时，快照保留允许随卡交付的原件。隐私规则删减了正文时，只保留公开部分仍引用的原件。例如，只公开 PDF 里的一段摘录时，还要检查原 PDF 本身能否随摘录交付。[公开快照](../../../../plugin/standard/cards/privacy/src/CardExportSource.kt) · [隐私投影](../../../../plugin/standard/cards/privacy/src/PublicCardPrivacy.kt)

## 12 · 选定格式后怎样编码

同一张卡可以导出为图片、文档或归档包。你选一次格式，设备按登记表找到对应的处理程序，先把结果写到临时位置。

```mermaid
flowchart TD
  A["快照已就绪"] -->|按所选格式处理| B["正在生成文件"]
  B -->|编码成功| D["临时文件就绪"]
  classDef main fill:#e8f3f1,stroke:#28615d,stroke-width:2px,color:#153d3b,font-size:20px,font-weight:bold
  classDef result fill:#184e50,stroke:#103e40,stroke-width:3px,color:#ffffff,font-size:20px,font-weight:bold
  class A,B main
  class D result
  linkStyle 0,1 stroke:#28615d,stroke-width:3px
```

| 选择 | 设备 | 临时文件里有什么 |
| --- | --- | --- |
| ZIP | Windows、Android | 一张 CARD 一个交付单位：先用统一渲染器生成 PDF，再放入获准交付的原件和附件清单；PDF 的附件链接使用包内相对路径，不含 card.html 或任何卡片源码。 |
| Markdown | Windows | 没有随附原件时得到 `.md`。有原件时，文稿和原件装在同一个 ZIP 中。 |
| PNG、JPG、PDF | PNG、PDF 两端都有。JPG 仅 Windows | 共用静态画面，媒体显示图注或可用的海报。Windows 用 Chromium 打印 PDF。Android 把每页画成位图，再拼成长 PNG 或写成多页 PDF。Windows 的分享入口使用 PDF。 |

桌面启动视觉编码时，Windows 安装包和 WSL 加载同一具名 Puppeteer 单文件，并从宿主取得同一版 CARD 渲染资源。编码成功时转入图 13 复核并发布，失败时由同一张图说明如何清理。[图 13 交付与清理](#13--编码完成后怎样正式交付) · [格式与模板登记表](resources/com/mindtravel/reduction/plugin/standard/cards/format/export-routes.json) · [完整格式路径图](routes.md)

## 13 · 编码完成后怎样正式交付

假设文件做好时，你刚刚收回了分享权限。图中最后一次检查决定文件能否出现在交付目录或下载区。

```mermaid
flowchart TD
  A["正在写文件"] -->|13.1 编码完成| B["临时文件就绪"]
  B -->|13.2 准备发布| C["交付前核对"]
  C -->|13.3 核对通过并发布| D["文件已交付"]
  A -.->|编码失败| X["清理本次临时文件"]
  C -.->|13.4 复核或写入失败| X
  X -.->|重新导出| R["重取公开快照"]
  classDef main fill:#e8f3f1,stroke:#28615d,stroke-width:2px,color:#153d3b,font-size:20px,font-weight:bold
  classDef result fill:#184e50,stroke:#103e40,stroke-width:3px,color:#ffffff,font-size:20px,font-weight:bold
  classDef detail fill:#f6f7f8,stroke:#939d9e,stroke-width:1px,color:#465454,font-size:15px
  class A,B,C main
  class D result
  class X,R detail
  linkStyle 0,1,2 stroke:#28615d,stroke-width:3px
  linkStyle 3,4,5 stroke:#849191,stroke-width:1.3px
```

**Windows。** 在同一次卡库事务中，先核对正文、草稿、原件和公开范围，再把暂存文件移入交付目录。带工作区策略的工具调用还要核对工作区授权。此时撤权就停止交付。

**Android。** 编码完成先核对一次，把文件写入待发布的位置后再核对一次。Android 10 及以上通过 MediaStore 把待发布下载项设为可见。旧系统把临时副本移到下载目录。失败时清理本次暂存文件和待发布项。

用户重新导出时，从图 11 取得新快照。桌面 ZIP 的九个真实场景覆盖了成功交付、撤权、快照过期、编码失败和重试。[Windows 提交](../../../harness/agent-company/jvm/src/cards/CardFiles.kt) · [Android 提交](../../../../platform/android/src/web/CardExport.kt) · [桌面 ZIP 时序](test/js/export-lifecycle.test.mjs)

## 14 · 文章预览与长图

在应用里请文章工具出长图，它会把公开文章页发给电脑，用文章模板生成 PNG。只想看排版时，可以直接打开预览。手上是本地稿件时，也可以用命令行出图。

```mermaid
flowchart TD
  A["已选文章卡"] -->|核对公开内容| B["文章页已备好"]
  B -->|复核后发送| C["已发往电脑"]
  C -->|14.1 本次截图成功并发布| D["已生成长图"]
  A -.->|打开预览| X["看到预览"]
  Y["本地稿件"] -.->|在本机出图| D
  classDef main fill:#e8f3f1,stroke:#28615d,stroke-width:2px,color:#153d3b,font-size:20px,font-weight:bold
  classDef result fill:#184e50,stroke:#103e40,stroke-width:3px,color:#ffffff,font-size:20px,font-weight:bold
  classDef detail fill:#f6f7f8,stroke:#939d9e,stroke-width:1px,color:#465454,font-size:15px
  class A,B,C main
  class D result
  class X,Y detail
  linkStyle 0,1,2 stroke:#28615d,stroke-width:3px
  linkStyle 3,4 stroke:#849191,stroke-width:1.3px
```

**应用里的文章工具。** 模板使用已登记的静态 PNG 格式。工具只装入公开正文实际引用的随卡原件，逐一校验内容哈希。读取或校验失败就停止。最后一次快照复核发生在**发送给远端脚本之前**。截图先写入本次暂存。截图失败时返回错误，已有长图仍可打开。核对 14.1 时检查这次截图的退出状态和新增文件。快照已失效时，文章页不会发出。[文章工具](../../../tool/article/src/RenderArticleTool.kt)

**界面预览。** 先按当前隐私规则取得公开正文，再装入模板，等图片和字体就绪后显示页面。生成长图还需要截图。[文章预览](../../../tool/article/ui/feature/article.js)

**本地命令行。** 它读取你提供的稿件和原件，在本机按公开规则处理输入。读取解包的 CARD 时，会核对所用原件的路径、大小和哈希。遇到无法在本地核验的私密派生内容或附件校验失败，停止出图。清单里找不到所引用的附件时，会列出缺项并继续排版。模板排好后由本机浏览器截图。[本地出图](../../../../dev/build/article/render.mjs)
