# 性能预算与测量报告

在长聊天里输入、翻页、接收流式回复或保存设置后，测试同时检查内容是否正确，以及执行了多少工作。P1–P12 使用固定工作量和明确数值预算；超标会保留完整实测报告并返回失败，不能通过减少样本、删除诊断事实或调整预算掩盖退化。

## 固定预算

### 桌面冷启动

`:platform:windows:desktopStartupPerformance` 启动真实桌面服务和 Chromium。空配置与四个已绑定工作区各冷启动三次，交替运行。进程启动到首页 HTTP 成功响应的中位数上限为 10 秒，到 Chromium 首次内容绘制的上限为 12 秒，四个工作区增加的首屏时间上限为 2 秒。

测试暂扣浏览器首屏回执，核对工作区注册库和旧任务账本均未打开，再放行回执，逐项核对恢复后的工作区绑定。恢复执行一次，随后空闲 3.1 秒内的周期刷新与唤醒均为零。构造、创建 Harness、首次 refresh、wake 和通知恢复的单调时钟耗时保存在 `platform/windows/build/reports/desktop-startup/samples.json`。无可见页面时，宿主在 HTTP 启动 30 秒后恢复后台投递。

### Android 进程冷启动与 CARD 表格

| 回归项目 | 固定工作量 | 失败条件 |
| --- | --- | --- |
| Android 冷启动 | API 35 独立模拟器；空目录、正常历史、异常退出各冷启动 3 次。两组历史均为 78 条 trace、390 段、1,560 条事件 | 每组同步诊断中位数超过 250 ms、系统首帧超过 6,000 ms 或首次实际设置点击响应超过 12,000 ms |
| 历史数据附加成本 | 同一 APK、同一模拟器交替重复三种场景，各组与空目录的中位数比较 | 首帧增量超过 1,500 ms，或点击响应增量超过 2,000 ms |
| Android 数据完整性 | 后台核查完成后逐文件比对历史字节，读取损坏、异常退出回执 | 原件变化、缺失、回执重复、丢失或虚报，任一项即失败。缺 APK 身份、样本、阶段或真实点击同样失败 |
| CARD 定向编辑 | 两张同名表、重复行；24 次已注册工具的目录读取和写入，覆盖 cellRef、数字坐标和表头坐标。每次读回整表 | p95 超过 250 ms、写错任何一格或未执行全部 24 次即失败；错误码及批量原子性由同一入口校验 |

Android 使用 Android 系统 `am start -W` 的 `TotalTime` 作为首帧。点击耗时从同次启动命令发出算到 WebView 接受输入且设置页可见状态切换，包含页面启动动画和采样往返。记录原始值、中位数及最慢样本；三次重复不用于估算 p95。CARD 的 p95 是 24 项升序排列后的第 23 项，包含本地目录读取和经过参数验证的写入，不含远端模型推理。

本地在一次性 AVD 安装待测 debug APK 后运行 `node tests/platform/android/startup/run.mjs --serial emulator-5554 --avd ReductionUiCheck --apk <同一APK> --output <新目录>`。CI 在 `android-webview` 作业复用已校验的 APK，上传 `startup.json` 和 `summary.md`。CARD 在 `:platform:windows:cardComponentOperationsCheck` 和发布检查中运行，结果写入 `card-suite/table-performance.json`。变更预算时需同时复核旧版和新版；不自动更新预算。

### 输入、页面与存储

以下毫秒上限采用本次要求的数值。报告必须同时记录浏览器、CPU 限速、运行平台、源码和资产摘要。旧版[输入响应回归](../../plugin/standard/chat/chat-input-performance.md)的慢存储、输入法和恢复合同继续单独验证。

| 编号 | 固定操作 | 数值约束 |
| --- | --- | --- |
| P1 | 200 次输入，含中文组词 | 输入任务同步桥 0；草稿桥次数 ≤ ceil(计划输入时长 / 400ms) + 2；输入期 chatPageState 0；handler p95 < 2ms |
| P2 | 50,000 字草稿后输入 100 字 | 每键 p95 < 4ms；正文摘要总输入字节 ≤ 2 × 最终正文 UTF-8 字节；读取、写入次数各 ≤ ceil(计划输入时长 / 400ms) + 2 |
| P3 | 每 25ms 输入 64 字，总计 10,000 字流 | 单次长任务 ≤ 50ms；增量 DOM 工作有界；最终 Markdown 正确 |
| P4 | 100 条、每条 2,400 字，传入相同历史 | 新建消息节点 0；正文摘要 ≤ 100 次；原节点与选区保留 |
| P5 | 100 条历史，↑/↓ 共 100 次 | 每键 p95 < 4ms；单键强制布局最大值 < 2ms |
| P6 | 500 张卡，仅修改一张 | 仅变化行被替换；cardSourceShortcuts 恰好 1 次；同时输出总处理时间与工作量 |
| P7 | 一次草稿保存；100 与 10,000 次固定大小诊断事件 | episode 系统 fsync/fdatasync ≤ 1；索引写 ≤ 1；大规模每事件耗时 / 小规模每事件耗时 ≤ 2 |
| P8 | 固定相同正文，历史 20 与 100 条时确认一次渲染 | 大 / 小耗时 < 2；history 编码 0；正文摘要 ≤ 1 次 |
| P9 | 保存一次设置 | loadSettings ≤ 2；saveSettings = 1 |
| P10 | 隔离浏览器上下文启动至首次可输入 | ready → 首次输入相对冻结资产的耗时比 ≤ 1；另报完整启动、同步桥及长任务 |
| P11 | 输入 2,000 字并检查恢复 | browser diagnostic.pending 峰值 ≤ 2；原生事实 outbox 也单列并按 2 条门槛检查；容器扣除正文后的增量 ≤ 1,024 字节 |
| P12 | 输入任务热路径哨兵 | 同任务（包含微任务）同步桥 0；真实可归属的同步落盘 0 |

计划输入时长由输入个数和预先设置的间隔决定，不包含等待保存或同步阻塞额外拖长的时间；报告同时保留实际耗时。P2 的两倍摘要字节上限及读取次数上限、P3 的每 chunk 常量与四倍解析量上限、P7 的二倍单事件成本上限、P11 的 1,024 字节元数据增量，是把复杂度目标转换为有限样本门禁时预先规定的数值。报告必须列出公式与常量，不能根据结果自动放宽。有限规模只能提供回归证据，不能证明所有输入下的渐近复杂度。

P3 同时记录 MutationObserver 记录、增加/删除节点、文字字节和 scrollHeight 读取，避免一次整树替换在记录数上看似便宜。预定上界为增加与删除节点总数 ≤ 16 × chunk 数、变更文字字节 ≤ 2 × 最终正文 UTF-8 字节 + 128 × chunk 数。解析处理的 UTF-16 code unit 总数另限制为实际追加量的 4 倍。scrollHeight、MutationObserver 和 Long Animation Frame 的原始计数也保留。版本化预算文件与报告须保持一致，并记录预算文件摘要。

## 观察范围与正确性

浏览器桥夹具用于观察实际前端调用次数；即时返回的耗时不能代表真实宿主 I/O。原生用隔离资料库调用实际 Conversation、HistoryRepository 和 DiagnosticLog，分别测量初始化、操作和关闭。逻辑 force/sync 与系统 fsync/fdatasync 分列，包含 SQLite 的系统调用不能只用 Java 计数代替。计数与计时采用同输入、同产物的独立轮次，避免探针开销污染比较。

计数器保持真实操作与返回值。采集失败、空样本、未启用探针或浏览器不支持指标，都不能填 0 后通过。每个指标保留采样数、来源和覆盖窗口。P11 同时检查浏览器容器和原生 outbox，两者的记录单位不同，报告分开列出；本套件保守地把原生事件峰值也限制为 2 条，这不意味着可以删除待交付事实。失败回执、离线和重启时保留必要事实，不能为队列上限丢弃事件。

输入耗时用明确的 handler/任务边界测量，粗粒度 Event Timing 时长不能证明 2ms 或 4ms 上限。微任务仍计入输入后的同一任务窗口。启动报告区分导航至 ready 和 ready 至首次输入；新浏览器上下文不等于手机冷启动。

## 运行与结果

从仓库根目录运行：

~~~sh
bash gradlew :platform:windows:installDist
npm run test:performance --prefix dev/checks -- --reference /absolute/frozen/assets --output /absolute/empty/evidence
npm run test:performance:unit --prefix dev/checks
~~~

冻结资产目录须有来源和逐文件摘要；报告记录实际资产摘要。--reference 在同一环境执行前后对照，不接受另一台机器的毫秒数直接作比。原生历史分发可单独提供；缺少旧原生产物时显示“无基线”，仍执行本轮规模比较和绝对预算，不能声称已证明前后优化。

报告逐项列出实测值、上限/公式、基线值、差值、比值、状态和原始样本位置。重复轮次的计数表示各自工作量，门禁逐轮检查上限，不将五次独立保存相加后当作一次保存；要求恰好一次时，每轮都必须是一次。计数类不因机器慢自动放宽；不通过反复重跑择优消除失败。全部场景收集完再决定退出状态，单项超标不能令后续项目失去报告。

负对照必须证明判定器能拒绝同步桥、逐键队列增长、全历史编码、空样本及缺失观察。负对照只在隔离夹具实施。功能断言包括输入与恢复逐字一致、中文选词不发送、最终 Markdown 正确、历史节点/选区保留和落盘读回。

优化前可用以下入口冻结当前资产及可选原生产物：

~~~sh
npm run freeze:performance --prefix dev/checks -- --output /absolute/new/reference --library /absolute/current/install/reduction/lib
~~~

输出目录必须不存在，防止覆盖旧基线。metadata.json 保存每份资产与 JAR 的 SHA-256；下一次运行将其 assets 目录作为 --reference，将 native/lib 目录作为可选 --reference-library。

完整的原生系统调用测量在 Linux／WSL 中运行，需要 JDK 和 strace。统一入口可用 --jdk 与 --strace 指定工具。缺少系统跟踪器会令相关指标显示缺测并失败，不能用 Java flush 计数代替系统调用。浏览器使用 CHROME_PATH 或测试环境配置的浏览器。

浏览器 flushCalls 字段统计 input 任务内真正的 localStorage/sessionStorage setItem、removeItem、clear API 尝试，包含微任务和所有键。仅调用名为 flush 的辅助函数不算 I/O；Storage API 尝试也不等于已发生系统 fsync，原生系统调用另行统计。统一入口还必须通过三个真实浏览器探针对照：没有待办、已经存在处理中的异步泵，以及含微任务和无关键的直接 Storage 调用。
