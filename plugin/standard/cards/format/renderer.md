# CARD 浏览器渲染器

附件识别、公开交付、共享渲染和各设备的导出格式可在同一张图中查看。[CARD 路径图与格式表](routes.md)

将压缩包解开，用本地 HTTP 服务提供目录。页面加载包内的 DOMPurify 后，可以直接把 CARD 正文挂载到一个容器。可在同一目录创建以下 HTML 来查看一张卡。

```html
<!doctype html>
<meta charset="utf-8">
<style>.card-html-frame { display: block; width: 100%; height: 80vh; border: 0 }</style>
<div id="card"></div>
<script src="./purify.min.js"></script>
<script type="module">
  import { mountCard } from './renderer.js';

  const source = '<!doctype html><html><body><h1>观测记录</h1><p>水位上升 8 厘米。</p></body></html>';
  mountCard(document.getElementById('card'), source);
</script>
```

带原件的组件使用 `data-attachment="media:附件ID"`。调用方可传入 `resolveAttachment(id)`，用已经获得的原件生成 blob URL、data URL 或返回允许访问的地址。通过 HTTP 提供原件时，在 `mediaSources` 中声明允许的资源目录。显示作者视图或公开视图之前，调用方先决定本次允许展示的正文和原件。私密卡的授权检查在宿主执行。

`mountCard(target, source, options)` 返回隔离的 iframe。需要读取组件 DOM 时使用 `options.ready(doc)`；读取图片尺寸或截图前再等待图片解码和字体加载。编辑器可以调用 `updateCardBlock(block, html)` 更新已挂载的单个组件。

`renderer.js` 负责净化文档、隔离、附件解析和组件装配。`styles.js`、`chart-table.js`、`text-tables.js` 提供基础样式、图表和文本表格布局。Android、Windows 的点击、复制、编辑、皮肤与文件存取在宿主适配器内接入。

`privacy.js` 是 CARD 的隐私子组件，随包附带离线 HTML 解析器和许可证。`inspectHtml` 校验容器边界，`projectHtml` 从作者正文生成公开正文，保留其他原始内容；Markdown 适配显式接收调用方的 `marked` 实例。带原件的公开交付还须由宿主核对附件范围，正文投影本身不授予原件分享权限。编辑器通过同一规则执行「设为私密／解除这组私密」。[容器协议和验收](privacy.md)

在仓库中执行 `./gradlew :plugin:standard:cards:format:rendererZip` 生成 `plugin/standard/cards/format/build/distributions/card-renderer.zip`。执行 `node --test plugin/standard/cards/format/test/js/standalone-renderer.test.mjs` 可单独验证浏览器渲染与局部更新。附件转换器在 `:plugin:standard:cards:format` 的 JVM 库中，可将单个附件转换成 CARD 组件再交给渲染器。PDF 版本链接使用同一个附件解析函数；应用在读卡页额外挂载 PDF 全文和译文阅读控件。

## 桌面出图

Windows 安装包和 WSL 安装流程都生成 `render/build/puppeteer.cjs`。桌面宿主从自己的 JAR 读取渲染资源，按清单交给编码器。本地源码验收也通过桌面宿主，安装或更新渲染依赖时在仓库根目录运行以下命令。构建依赖安装在临时目录。

```sh
python3 -B dev/release/bundle_windows_cards.py install-renderer platform/desktop-common/card/render
```

安装包用包内解释器和浏览器依赖验收五种格式。压缩包里的浏览器渲染器可以独立挂载组件。两种验收读取各自交付产物的实际内容。[桌面安装脚本](../../../../platform/wsl/install.sh) · [Windows 包内验收](../../../../dev/checks/platform/desktop-common/card-export-matrix.ps1)

旧的 `platform/desktop-common/card/check.py`、`check_privacy.py` 已并入正式验收并移除。断言按实际入口归档：

| 内容 | 正式入口 |
| --- | --- |
| CSV 的 UTF-8 BOM、前导零、带引号的换行、空列；DOCX 读取；同名原件按 ID 读取；缺原件和重复 ID 拒绝 | 包内矩阵调用 [card-original-paths.py](../../../../dev/checks/platform/desktop-common/card-original-paths.py)，使用包内 Python 隔离模式及包内文档转换器 |
| ZIP 与 Markdown 的原件、图表和相对附件链接；PDF 可读取正文；PNG／JPG 媒体；同名附件清单与字节 | [CardPackageCheck](../../../../dev/checks/platform/windows/CardPackageCheck.java) 的五格式实际产物矩阵 |
| 私密正文在 HTML／Markdown／PDF 中消失；公开 PNG 与独立公开基线逐像素相同；超过 8000px 的长图保留最后一个组件 | 同一包内矩阵的隐私投影与长图场景，使用既有 Java ImageIO／PDFBox，无额外 Python 图像或 PDF 依赖 |
| 标记语法、损坏输入无产物、作者审计行号、各运行时一致性 | [隐私运行时测试](test/js/privacy-runtime.test.mjs)、[隐私组件协议](privacy.md) |

包内矩阵从空工作目录启动，不以开发机 `fitz`、Pillow 或 `pandoc` 的存在代替包内依赖验收。源码侧可复用同一测试入口与已配置的工具链；发布前仍以封存安装包的验收回执为准。

## 独立验收

在源码仓库根目录执行 `./gradlew :plugin:standard:cards:format:standaloneCheck`，Windows PowerShell 可用 `.\gradlew.bat :plugin:standard:cards:format:standaloneCheck`。首次准备 JDK 17、Node.js 22 或更新版本、Chrome 或 Edge，并执行 `npm ci --prefix dev/checks` 安装锁定的浏览器测试依赖。自定义浏览器路径用 `CHROME_PATH` 指定。CI 的 `CARD standalone contracts` 运行同一条命令。

| 门槛 | 验什么 |
| --- | --- |
| 格式与原件 | 生产转换器把每个输入单独插进空卡，ZIP 验文件名、类型、摘要和原始字节。浏览器直接读取 JVM 生成的卡片，核对文本、源码、Markdown、图像与音视频解码、PDF 版本链接，以及未知或损坏文件的原件取回。格式样本覆盖不同编码、空文件、无扩展名、误报 MIME 和固定种子的任意二进制。新增文件类型时，扩充 `CardAttachmentFixtures.kt` 即可同时覆盖转换、归档和浏览器验收。 |
| 编辑往返 | Chromium 在真实编辑器里输入中文和特殊字符，修改表格和图注，再用提交的源码重开。图表应反映新值，原件 ID、日期和隐私标注应保留，复制按钮与编辑控件只能出现在界面里。 |
| 性能 | 固定样卡含 900 段正文、400 行六列表格、8 项和 180 项图表以及图片。预热后分别测量首次挂载、局部重绘，以及实际输入到编辑器提交源码和完成布局的耗时。报告给出中位数、p90 和预算；越限、误改无关节点或重复加载原件都会失败。另用 18 万个值检查图表计算的大输入边界。 |

浏览器测试串行运行。渲染页只加载插件和净化库，编辑用例另外加载编辑器所需的模块；无需启动手机、桌面应用或打开个人卡库。结果写入 `plugin/standard/cards/format/build/card-suite/browser.xml` 和 `performance.json`，其中性能报告记录机器、浏览器、负载、耗时与预算。JVM 的转换和归档报告位于 `plugin/standard/cards/format/build/reports/tests/test/`。

## 图与状态机验收

独立套件用[通用模型测试组件](../../../../dev/checks/support/model/README.md)检查每种附件通向每个公开产物的唯一路径，并为每条可达边生成最短事件序列。宿主集成测试另在隔离卡库执行真正的 ZIP 导出，对照公开快照、实际暂存包、提交检查与交付目录。它验证正常发布，也验证快照失效、权限变化、编码失败及重新取快照后的发布。

在仓库根目录运行 `./gradlew :plugin:standard:cards:format:modelCheck` 可执行两层验收。只查真实导出时序可运行 `./gradlew :platform:windows:cardLifecycleCheck`。宿主执行记录保存为 `plugin/standard/cards/format/build/card-suite/export-lifecycle-observed.json`。通用组件自己的测试使用后台作业示例，直接运行 `node --test dev/checks/support/model/model.test.mjs` 即可。
