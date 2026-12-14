# CARD 附件、渲染与导出路径

把附件插入卡片时，手机和电脑先保存原始字节，再由输入规则选择组件。只挂载文件时，原件直接进入卡片清单。打开卡片可查看作者正文，对外交付先确定本次可公开的正文和原件。

```mermaid
flowchart LR
  original["保存原件与稳定 ID"]
  sidecar["只挂原件，保留在清单"]
  body["CARD 正文及原件清单"]
  read["作者视图（同一渲染核心）"]
  public["公开正文与获准交付的原件"]
  components["共享组件渲染"]
  still["静态媒体、图注与海报"]
  semantic["从正文转换 Markdown"]
  archive["按 PDF 渲染并打包允许交付的原件"]
  html["交回演示附件原网页并写入已保存修改"]
  in_pdf["PDF · .pdf"]
  in_image["图片 · .png / .jpg"]
  in_audio["音频 · .mp3 / .m4a"]
  in_video["视频 · .mp4 / .webm"]
  in_markdown["Markdown 文稿 · .md / .markdown"]
  in_source["源代码 · .c / .h / .cc / .cpp"]
  in_text["文本 · .txt / .log"]
  in_file["其他文件 · 原件链接"]
  out_zip["ZIP · 含附件"]
  out_png["PNG · 长图"]
  out_jpg["JPG · 高清长图"]
  out_pdf["PDF · 文档"]
  out_html["HTML · 演示网页"]
  out_markdown["Markdown · 文本（含附件时为 ZIP）"]
  template_article["模板 · article"]
  profile_article["文章长图 PNG"]
  original --> in_pdf
  in_pdf --> body
  original --> in_image
  in_image --> body
  original --> in_audio
  in_audio --> body
  original --> in_video
  in_video --> body
  original --> in_markdown
  in_markdown --> body
  original --> in_source
  in_source --> body
  original --> in_text
  in_text --> body
  original --> in_file
  in_file --> body
  body --> public
  public --> components
  components --> still
  still --> archive
  archive --> out_zip
  still --> out_png
  still --> out_jpg
  still --> out_pdf
  public --> html
  html --> out_html
  public --> semantic
  semantic --> out_markdown
  still --> template_article
  template_article --> profile_article
  original --> sidecar
  sidecar --> body
  body --> read
  classDef input fill:#edf4fa,stroke:#7094ae,color:#17364b
  classDef policy fill:#fff0ce,stroke:#a4742b,color:#443117
  classDef output fill:#e8f4ec,stroke:#6b9679,color:#214b32
  class in_pdf,in_image,in_audio,in_video,in_markdown,in_source,in_text,in_file input
  class public,body policy
  class out_zip,out_png,out_jpg,out_pdf,out_html,out_markdown,profile_article output
```

## 附件如何进入 CARD

从上到下匹配。文本解码失败时，正文显示可取回的原件。已有 CARD 通过附件 ID 继续读取原件。

| 输入条件 | 正文组件 |
| --- | --- |
| `application/pdf`、`.pdf` | PDF |
| `image/*` | 图片 |
| `audio/*` | 音频 |
| `video/*` | 视频 |
| `text/markdown`、`.md`、`.markdown` | Markdown 文稿 |
| `.c`、`.h`、`.cc`、`.cpp`、`.cxx`、`.hpp`、`.rs`、`.go`、`.java`、`.kt`、`.kts`、`.swift`、`.py`、`.js`、`.mjs`、`.cjs`、`.ts`、`.tsx`、`.jsx`、`.css`、`.html`、`.htm`、`.xml`、`.json`、`.yaml`、`.yml`、`.toml`、`.sql`、`.sh`、`.ps1`、`.rb`、`.cs` | 源代码 |
| `text/*`、`.txt`、`.log` | 文本 |
| `.png`、`.jpg`、`.jpeg`、`.gif`、`.webp`、`.svg`、`.avif`、`.bmp`（扩展名用于 空 MIME 或 `application/octet-stream`） | 图片 |
| `.mp3`、`.m4a`、`.aac`、`.wav`、`.ogg`、`.flac`（扩展名用于 空 MIME 或 `application/octet-stream`） | 音频 |
| `.mp4`、`.webm`、`.mov`、`.m4v`（扩展名用于 空 MIME 或 `application/octet-stream`） | 视频 |
| 前面的规则均未匹配 | 其他文件 |

已有 Markdown 媒体引用的扩展名兼容项为 `.webm` → `audio`、`.m4v` → `image`。

## 同一张卡可以交付什么

| 请求格式 | 支持的设备 | 公开快照之后的处理 |
| --- | --- | --- |
| `zip` | Windows、Android | 共享组件渲染 → 静态媒体、图注与海报 → 按 PDF 渲染并打包允许交付的原件 |
| `png` | Windows、Android | 共享组件渲染 → 静态媒体、图注与海报 |
| `jpg` | Windows | 共享组件渲染 → 静态媒体、图注与海报 |
| `pdf` | Windows、Android | 共享组件渲染 → 静态媒体、图注与海报 |
| `html` | Windows | 交回演示附件原网页并写入已保存修改 |
| `markdown` | Windows | 从正文转换 Markdown |
| 文章长图 PNG | 独立模板 `article` | 共享组件渲染 → 静态媒体、图注与海报 → 模板 → `png` |

一张 CARD 一个交付单位。ZIP 导出先按 PDF 路径渲染，再把 PDF 与允许交付的原件装入压缩包；PDF 的附件链接使用包内相对路径，包内不含卡片源码或卡片正文 HTML。HTML 导出只用于带演示附件的卡片：先经过公开快照与隐私投影，再把演示附件原网页交回，并写入卡片保存的改字；播放程序保持不变。Markdown 交付含原件时，将转换后的文稿与允许交付的原件装入 ZIP。设备在发布临时文件前再次校验版本和公开范围。Android 使用 WebView 和系统 PDF 写入器，Windows 使用 Chromium 打印与截图。

## 维护规则

给已有组件增加扩展名或 MIME 时，只改[输入匹配表](resources/com/mindtravel/reduction/plugin/standard/cards/format/attachment-routes.json)并加入原件样例。新增交付格式时，在[导出路由表](resources/com/mindtravel/reduction/plugin/standard/cards/format/export-routes.json)登记处理方式、设备和 MIME，并实现及验证最终编码。设备菜单和工具从该表取值。添加一种真正不同的处理阶段时，同时登记它允许调用的出口并加入绕行失败用例。

执行 `node plugin/standard/cards/format/routes.mjs --write` 更新本图。`./gradlew :plugin:standard:cards:format:standaloneCheck` 检查登记冲突、公开路径、生产出口与文档一致性，并将 SVG 写入 `plugin/standard/cards/format/build/card-suite/routes.svg`。
