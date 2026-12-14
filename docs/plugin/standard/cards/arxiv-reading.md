# 从 arXiv 打开中英对照

在电脑的设置里打开「插件 → 工具 → PaperHelper」，展开说明，粘贴 arXiv 编号或官方链接，点「下载并中英对照」。新卡保留英文原件，阅读器把论文文字发给你配置的翻译模型。翻译完成后可以逐页查看左右对照。原有的目录导入仍然可用。

## 下载与阅读

```mermaid
stateDiagram-v2
  state "等待编号" as Ready
  state "读取原件" as Loading
  state "保留原件" as Saved
  state "翻译中" as Translating
  state "中英对照" as Reading
  [*] --> Ready
  Ready --> Loading: AR01 请求下载
  Loading --> Ready: AR02 下载失败
  Loading --> Saved: AR03 写入论文卡
  Saved --> Translating: AR04 首次打开
  Translating --> Reading: AR05 译文对应原页
  Translating --> Saved: AR06 翻译失败
  Saved --> Saved: AR07 普通重开
  Reading --> [*]
```

AR01–03 核对宿主请求、附件原始字节及卡片内引用。仅允许官方地址，宿主检查 arXiv 插件开关并固定论文版本。下载失败不写入附件。AR04–07 核对真实阅读器发出的翻译请求、逐页保存和失败提示。自动翻译只属于这次新建的附件和随机分组，普通重开不触发。翻译失败可在卡片中手动点击对照重试。

## 再次打开同一篇论文

再次输入同一编号，已有原件通过核对就直接打开。未指定版本时仍需查最新版本。若你刚刚翻译过，阅读器直接读取卡里的译文。翻译过程中重复点「对照」只切换画面，需要中止时使用阅读选项里的「停止翻译」。

```mermaid
stateDiagram-v2
  state "提交编号" as Ready
  state "核对版本" as Checking
  state "发现冲突" as Conflict
  state "新建并翻译" as Translating
  state "读取已存卡" as Existing
  state "显示对照" as Reading
  [*] --> Ready
  Ready --> Checking: PR01 请求论文
  Checking --> Checking: PR02 合并并发请求
  Checking --> Translating: PR03 新版本首次导入
  Translating --> Translating: PR04 重复点击对照
  Translating --> Reading: PR05 保存译文
  Checking --> Existing: PR06 核对通过
  Existing --> Reading: PR07 复用已存译文
  Checking --> Conflict: PR08 同名卡或原件异常
  Checking --> Conflict: PR09 个人库已切换
  Checking --> Conflict: PR10 插件已关闭
  Reading --> [*]
  Conflict --> [*]
```

首次定位 PR06 时，用户已保存论文，宿主仍先下载原文，前端随后才拒绝同名卡。PR04 原先会取消正在进行的翻译。PR01–05 核对同一页面的主机请求数、实际卡片内容、翻译批次和取消次数。PR06–10 先检查插件开关，再查固定版本的完整路径。校验分组记录的编号与摘要、指向附件的链接、个人库中附件的摘要与实际 PDF 字节。缺失证明的旧卡、损坏的原件和用户自己创建的同名卡都保留，不重写或发起翻译。已切换个人库则不打开任何卡。检查通过只返回卡片编号和名称，普通重开不会自动使用模型。用例见 `arxiv-reuse.mjs` 和 `ArxivReuseTest`。
