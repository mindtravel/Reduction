# 用到的第三方组件

中文 · [English](THIRD_PARTY.en.md)

仓库里直接带着或在构建时取用的别人的东西。各自的许可证以其上游为准；下表是整理时的理解，发布前请对照上游核实。

| 组件 | 用在哪 | 上游 | 许可证 |
| --- | --- | --- | --- |
| MediaPipe Hands 0.4.1675469240 | Offline hand landmark tracking | @mediapipe/hands (Google) | Apache-2.0 |
| sherpa-onnx（`platform/android/libs/sherpa-onnx-arm64.aar`，不入库，`dev/build/models/fetch-models.sh` 取） | 本地唤醒词、结束词、人声检测的运行库 | k2-fsa/sherpa-onnx v2.0.1 | Apache-2.0 |
| 关键词模型（`assets/kws`、`assets/kws-en`，不入库，同上） | 认“完毕”和“Hi Reduction” | sherpa-onnx 发布的 zipformer KWS 模型（wenetspeech mobile、gigaspeech） | Apache-2.0 |
| Silero VAD（`assets/vad/silero_vad.onnx`，不入库，同上） | 判断有没有人在说话 | snakers4/silero-vad | MIT |
| marked | Markdown 渲染 | markedjs/marked | MIT |
| pdf-lib 1.17.1 | 将多语言批注写入 PDF 附件 | Hopding/pdf-lib | MIT |
| DOMPurify | 渲染前清洗 HTML | cure53/DOMPurify | Apache-2.0 或 MPL-2.0 |
| KaTeX | 数学公式 | KaTeX/KaTeX | MIT |
| PDF.js 4.10.38 | 把卡片里的 PDF 渲染成逐页图片（`vendor/pdfjs`，含字符映射和标准字体） | mozilla/pdf.js | Apache-2.0 |
| mermaid（`docs/overview/mermaid.min.js`） | 架构图里的状态图 | mermaid-js/mermaid | MIT |
| OkHttp | 网络请求 | square/okhttp | Apache-2.0 |
| Gson 2.10.1 | 桌面桥接请求的 JSON 参数读取 | google/gson | Apache-2.0 |
| SQLite JDBC 3.46.1.3 | Windows 和 WSL 宿主上的任务账本与验收回执 | xerial/sqlite-jdbc | Apache-2.0 |
| JSch（mwiede 分支） | SSH | mwiede/jsch | BSD |
| Apache Commons Compress | 解更新包 | apache/commons-compress | Apache-2.0 |
| org.json、kotlinx.coroutines、AndroidX | 基础库 | 各自上游 | 见各自上游 |

随包自带的提示音里，“好的”和几句失败提示是用开源中文语音模型（piper 的 huayan）合成的备用录音；乐音是程序生成的。

插件页的知乎、arXiv、alphaXiv 图标取自各自官网发布的原始图像。[知乎](https://static.zhihu.com/heifetz/assets/apple-touch-icon-152.81060cab.png) · [arXiv](https://arxiv.org/static/browse/0.3.4/images/icons/apple-touch-icon.png) · [alphaXiv](https://www.alphaxiv.org/assets/pwa/alphaxiv_app_1024.png)

手写信笺的离线字体与官网小字库取自霞鹜文楷 Lite 常规体，按 SIL Open Font License 1.1 分发。[字体原版](https://github.com/lxgw/LxgwWenKai-Lite/tree/f87f49eb22d8c87d48982c2a19414e21a0b3ce0b)

春日花笺使用博物馆公开的花卉图版局部，裁切后随包离线显示。[芝加哥艺术博物馆《Various Spring Flowers》](https://www.artic.edu/artworks/81378) · [《Violets and Dandelions》](https://www.artic.edu/artworks/32140) · [克利夫兰艺术博物馆《Florilegium》第十三叶](https://www.clevelandart.org/art/1963.594.13.b)

千里江山图皮肤以王希孟原卷为风格参考，界面中的横屏与竖屏山水均为 AI 辅助绘制的新构图。[故宫藏品](https://www.dpm.org.cn/collection/paint/228354.html) · [数字图与 PD-Art 标记](https://commons.wikimedia.org/wiki/Special:Redirect/page/15830038)
