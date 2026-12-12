# Reduction 响应时间基线

2026 年 11 月 28 日实测。CARD 浏览器、桌面导出、工单读写和本机音频处理都使用合成数据。每次计时衡量一个具体动作，随后核对实际结果。原始 JSON 包含每次样本和运行环境。桌面与音频报告还记录所用 JAR 的 SHA-256。

## CARD 打开和编辑

WSL2、Linux x64、Intel Core Ultra X7 358H、16 逻辑核、Chrome 151。样卡约 150 KB，含 900 段文字、400×6 的表格、180 行图表数据及一张原图。浏览器测试核对可见内容、提交的源码、原件引用以及无关节点是否被改动。

| 动作 | 次数 | P50 | P90 | P95 | 最大值 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 预热后挂载、解码和布局 | 11 | 74.5 ms | 77.8 ms | 95.4 ms | 95.4 ms |
| 局部更新一格表格 | 25 | 1.20 ms | 1.80 ms | 1.80 ms | 2.00 ms |
| 局部重绘大图表 | 25 | 3.50 ms | 4.20 ms | 4.60 ms | 6.70 ms |
| 编辑大图表到源码提交回调 | 25 | 2.00 ms | 2.30 ms | 2.40 ms | 2.70 ms |
| 编辑大图表到布局完成 | 25 | 3.50 ms | 3.80 ms | 4.30 ms | 8.10 ms |
| 编辑大图表到下一次动画帧回调 | 25 | 16.60 ms | 16.90 ms | 16.90 ms | 17.10 ms |

布局终点为读取末段几何位置，动画帧回调发生在绘制前。正式保存和屏幕呈现各需独立测量。下次先拆开首次挂载的清洗、iframe 就绪、组件处理、媒体和布局，再看客户端冷开卡。现有大卡的局部编辑预算已通过。[测试](../../../../plugin/standard/cards/format/test/js/performance.test.mjs) · CARD 浏览器逐次样本](../../../dev/verification/performance-20261128/card-browser.json)

## 桌面 CARD 导出

同一张样卡实导六种格式。样卡含 681 字节正文及 303 字节公开原件，还有应被过滤的私密内容。计时从调用桌面导出工具到返回路径，每次都在计时结束后打开产物，核对格式、正文、隐私、原件或图像。首次样本来自已打开过预览的同一 JVM。每种格式跳过随后两次预热，再计时 12 次。

| 格式 | 首次 | 热态 P50 | 热态 P90 | 最大值 |
| --- | ---: | ---: | ---: | ---: |
| ZIP | 44.02 ms | 12.02 ms | 14.47 ms | 15.62 ms |
| Markdown 附件包 | 565.35 ms | 160.28 ms | 193.99 ms | 232.74 ms |
| HTML | 5.66 s | 4.91 s | 5.54 s | 7.27 s |
| PNG | 8.22 s | 5.24 s | 5.69 s | 7.70 s |
| JPG | 5.54 s | 5.42 s | 7.36 s | 8.01 s |
| PDF | 8.76 s | 7.85 s | 9.02 s | 9.47 s |

先量 PDF 和其他视觉导出的浏览器启动、正文与原件加载、截图或打印、提交文件四段。它们每次都启动浏览器。这个基线记录的是总耗时，具体慢在哪一段还需要计时。当前数字来自 WSL 上运行的桌面分发库和系统 Chromium，小样卡结果仅用于对照同一场景。[复跑脚本](../../../../dev/checks/platform/windows/performance/card-exports.mjs) · 逐次样本](../../../dev/verification/performance-20261128/card-exports.json) · 视觉导出入口](../../../platform/desktop-common/card/render/export.mjs#L29)

### 优化后对照

分段计时表明，WSL 从 Windows 工作区加载 Puppeteer 模块树用了 **3.66–4.54 秒**。小样卡的 PDF 打印调用约 **17–31 毫秒**。Linux 安装时复用 Windows 包的打包脚本生成单文件依赖，载入该文件耗时 **144–206 毫秒**。摘要中每种格式前后各计三次热态，使用同一份桌面和 CARD JAR 及同一张样卡，逐件打开产物验收。原模块树分段](../../../dev/verification/performance-20261128/visual-stages/before-worker.json) · 单文件分段](../../../dev/verification/performance-20261128/visual-stages/after-worker.json)

| 格式 | 原热态 P50 | 优化后 P50 |
| --- | ---: | ---: |
| HTML | 4.63 s | 0.92 s |
| PNG | 4.31 s | 0.74 s |
| JPG | 4.99 s | 1.13 s |
| PDF | 5.33 s | 1.25 s |

另用 16 MiB 未被正文引用的随附原件对照静态 PNG，提前读取时总耗时为 **1.75–2.21 秒**，改为按引用读取后为 **0.87–0.92 秒**，四份 PNG 的 SHA-256 一致。最终渲染器通过六种导出格式和独立 Markdown 验收。另用同等大小的文件核对，PNG 与 PDF 无需读取正文未引用的原件，PDF 仍显示文件名，HTML 可完整下载原件。已有 Linux 安装可以执行安装脚本的 CARD 依赖命令生成单文件。[安装入口](../../../../platform/wsl/install.sh) · 主流程前后数据](../../../dev/verification/performance-20261128/visual-stages/before-desktop.json) · 单文件后数据](../../../dev/verification/performance-20261128/visual-stages/after-desktop.json) · 大随附原件对照](../../../dev/verification/performance-20261128/visual-stages/static-sidecar-probe.json)

## 桌面工单

一个合成工单，经真实桌面 HTTP 接口写证据和读取最近五条。共 51 条写入均在宿主退出后用 SQLite 独立回读。冷启动每次新开 JVM，复用已经有数据的库和系统文件缓存。热请求串行运行。

| 动作 | 次数 | P50 | P90 | P95 | 最大值 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 启动新 JVM 到读回正确的证据页 | 10 | 1,748.80 ms | 2,375.67 ms | 2,458.94 ms | 2,458.94 ms |
| 宿主已就绪后的首个业务读请求 | 10 | 10.35 ms | 13.76 ms | 18.82 ms | 18.82 ms |
| 热状态写入一条证据 | 30 | 6.01 ms | 9.33 ms | 10.71 ms | 12.09 ms |
| 热状态写入后立即回读 | 30 | 47.22 ms | 52.89 ms | 55.39 ms | 56.66 ms |

初测的启动就绪探针中位数约 1,739 ms，时间含最多约 100 ms 的轮询粒度。写后回读的接收正文时间中位数为 42.36 ms，JSON 解析为 0.02 ms。请求换序并加入间隔后，同一读取中位数为 3.92 ms，P90 为 401 ms。下一轮同时记客户端和服务器的请求、响应头、正文首字节及结束时间，以便定位长尾。[复跑脚本](../../../../dev/checks/platform/windows/performance/desktop-requests.mjs) · 工单逐次样本](../../../dev/verification/performance-20261128/desktop-requests.json)

### 冷启动优化后对照

离线冷启动曾提前初始化默认 OkHttp 客户端。移到首次实际请求后，模型客户端构造阶段中位数从 **126.29 ms 降至 5.63 ms**。邮件、微信和知乎工具也在首次请求时取得共用的 JDK HTTP 客户端，集成构造阶段中位数从 **27.45 ms 降至 7.28 ms**。两个阶段在优化前后各测三次。显式注入的客户端仍按调用方配置使用。

在 WSL 按优化前、优化后、优化后、优化前各运行 5 个新 JVM。读到正确工单证据的中位数由 **1,438.28 ms 降至 1,335.54 ms**，P90 从 1,550.96 ms 到 1,548.96 ms。每段的 17 条证据均在宿主退出后独立回读。计时含最多约 100 ms 的就绪轮询。默认客户端初始化仍由首个联网请求承担。逐次样本与网络回归](../../../dev/verification/performance-20261128/desktop-startup-optimization.json)

## 本机音频

每例预热 8 次、测量 40 次。录音用 16 kHz 单声道合成 PCM 子进程。语音识别请求由本机拦截器返回固定内容。每次验证录音进程退出、WAV 与原 PCM 一致、请求分段数量及合并后的回执。

| 动作 | P50 | P95 |
| --- | ---: | ---: |
| 启动合成录音进程到第一块 PCM | 27.99 ms | 33.24 ms |
| 释放录音到子进程退出并取得 1 秒 WAV | 2.58 ms | 8.04 ms |
| 5 秒音频打包为 WAV | 0.10 ms | 0.18 ms |
| 5 秒音频整理请求并读取固定回包 | 0.32 ms | 1.79 ms |
| 127.86 秒音频打包为 WAV | 0.74 ms | 2.18 ms |
| 127.86 秒音频分两次请求并合并回包 | 3.24 ms | 5.80 ms |

从点击录音到用户听见回答还经过麦克风设备、网络、模型和播放。这些阶段需在隔离设备上单独采集，目前优先补齐设备响应数据。[复跑脚本](../../../../dev/checks/platform/windows/performance/audio-baseline.mjs) · 音频逐次样本](../../../dev/verification/performance-20261128/audio-baseline.json)

## 复跑

在仓库根目录准备 JDK 17、带 `node:sqlite` 的 Node.js 及 Chromium。本轮使用 Node.js 26.7.0。以下命令按顺序运行。桌面探针使用当前 `:desktop:installDist` 的产物，或用 `REDUCTION_TEST_LIBRARY` 指向待比较的分发库。采样前关闭其它并行基准，并用不同的输出文件留住对照。

```sh
source dev/build/env.sh
npm --prefix dev/checks ci
python3 -B dev/release/bundle_windows_cards.py install-renderer device/windows/card/render
./gradlew :desktop:installDist
mkdir -p /tmp/reduction-performance
CARD_PERF_REPORT=/tmp/reduction-performance/card-browser.json \
  node --test --test-concurrency=1 shared/card/src/test/js/performance.test.mjs
node dev/checks/device/windows/performance/card-exports.mjs --warm 12 --output /tmp/reduction-performance/card-exports.json
node dev/checks/device/windows/performance/desktop-requests.mjs --output /tmp/reduction-performance/desktop-requests.json
node dev/checks/device/windows/performance/audio-baseline.mjs > /tmp/reduction-performance/audio-baseline.json
```

比较优化前后时，固定机器、运行环境、数据量和时序。P50 是典型耗时，P90 或 P95 用于看慢的一端。十几次样本的高分位常与最大值相同，先重复整轮采样确认差异，再据此改预算。每次改动同时跑原有正确性用例，核对正文、文件和持久化结果。
