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
