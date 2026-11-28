# 公开眼镜接口最小演练：MentraOS / @mentra/miniapp

中文 · [English](EVIDENCE.en.md)

调研日期：2026-11-21。范围：公开文档、原始仓库、npm 包、README 产品图；不做真机测试；不发布。

## 依据

### 1. 来源与落盘

| 类型 | URL | 访问结果 | 本地文件 |
| --- | --- | --- | --- |
| 文档索引 | https://docs.mentraglass.com/llms.txt | 200, 10049 B | `raw/llms.txt` |
| SDK 总览 | https://docs.mentraglass.com/app-devs/getting-started/overview.md | 200, 5608 B | `raw/app-devs-getting-started-overview.md` |
| Quickstart | https://docs.mentraglass.com/app-devs/getting-started/quickstart.md | 200, 6489 B | `raw/app-devs-getting-started-quickstart.md` |
| Session | https://docs.mentraglass.com/app-devs/core-concepts/session.md | 200, 8721 B | `raw/app-devs-core-concepts-session.md` |
| 照片 | https://docs.mentraglass.com/app-devs/core-concepts/camera/photos.md | 200, 7275 B | `raw/app-devs-core-concepts-camera-photos.md` |
| 显示 | https://docs.mentraglass.com/app-devs/core-concepts/display/layouts.md | 200, 8889 B | `raw/app-devs-core-concepts-display-layouts.md` |
| 眼镜状态 | https://docs.mentraglass.com/app-devs/core-concepts/glasses.md | 200, 3408 B | `raw/app-devs-core-concepts-glasses.md` |
| OEM Engine | https://docs.mentraglass.com/glasses-oems/engine.md | 200, 20476 B | `raw/glasses-oems-engine.md` |
| 蓝牙 SDK | https://docs.mentraglass.com/bluetooth-sdk/overview.md | 200, 3933 B | `raw/bluetooth-sdk-overview.md` |
| 原始仓库 README | https://raw.githubusercontent.com/Mentra-Community/MentraOS/main/README.md | 200, 7662 B | `raw/repo-readme.md` |
| 仓库引用点 | `refs/heads/main` = `b231569b73b28c8eae96bd37d06c897c71d114bf`；`HEAD` = `refs/heads/dev` = `12683aa66a3c7dc39b4b0c4eaf73ad1d64bfb5dc` | `git ls-remote --symref` | `raw/http-check.txt` |
| npm 包 | `@mentra/miniapp@3.4.0` | version 3.4.0, Apache-2.0, modified 2026-11-20T12:04:33Z | `raw/measured-output.txt` |
| npm tarball | https://registry.npmjs.org/@mentra/miniapp/-/miniapp-3.4.0.tgz | sha256 `535ece4d4a4266d5b00591375f77a67cca8cbe69d9224985ba189385769a2aec` | `raw/sdk/tarball.sha256` |

全部 HTTP 状态与大小见 `raw/http-check.txt`。

### 2. 原文摘录

仓库 README（`raw/repo-readme.md`）：

> :37 `Every component is open source under the Apache License 2.0, giving you privacy, freedom, and control.`

> :39 `## Supported Smart Glasses`

> :41 `MentraOS works across a growing ecosystem of smart glasses.`

> :49-51 产品图 `./images/glasses/mentra-live.png`，名称 `Mentra Live`
>
> :55-57 `./images/glasses/even-realities-g2.png`，名称 `Even Realities G2`
>
> :61-63 `./images/glasses/vuzix-z100.png`，名称 `Vuzix Z100`
>
> :67-69 `./images/glasses/even-realities-g1.png`，名称 `Even Realities G1`
>
> :73-75 `./images/glasses/nimo.png`，名称 `NIMO (Coming Soon)`

> :86 `- **Hardware Access:** Use displays, microphones, cameras, speakers, and everything else smart glasses expose from one API.`

> :147 `Apache License 2.0`

SDK 总览（`raw/app-devs-getting-started-overview.md`）：

> :11-13 `Mentra Miniapp SDK beta` / `The SDK is in beta, so its APIs may change before general availability.`

> :29-32 `MentraOS is the operating system for smart glasses. A **miniapp** is an app that runs on the user's phone, inside the Mentra App, and drives the glasses through the Mentra Miniapp SDK (`@mentra/miniapp`).`

> :50-57 `Every miniapp has **two layers**:` … `Background: an always-on JavaScript context (no DOM)` … `UI: an on-demand WebView (React + your styles)` … `It has no direct hardware access; it talks to the background layer over a typed message bus.`

照片文档（`raw/app-devs-core-concepts-camera-photos.md`）：

> :29-31 `` `session.camera.takePhoto` captures a still on glasses that have a camera, like Mentra Live. ``

> :48 `` Check `session.capabilities.hasCamera` before calling so you don't fire a request the glasses can't satisfy. ``

> :55 `signed download URL with a short TTL (about 30 minutes)`

显示文档（`raw/app-devs-core-concepts-display-layouts.md`）：

> :29 `` `session.display.render()` draws to the glasses HUD. Each call describes the whole frame: everything that should be on screen right now. ``

> :61-66 `| Glasses | Canvas | Positioned elements |` … `| Even Realities G2 | 576 × 288 | Yes |` / `| NIMO | 500 × 220 | Yes |` / `| Even Realities G1 | 640 × 200 panel | Text fallback |` / `| Vuzix Z100 | 640 × 480 panel | Text fallback |`

> :68-72 `We recommend designing your layout for 500 × 220.` … `Boxes that run past the edge are clamped, and elements past the device's budget are dropped tail-first.`

> :76 `` `session.capabilities.display` carries it, populated on the `"ready"` event ``

> :87-94 `Even Realities G1 and Vuzix Z100 show text but can't place elements at coordinates, and their displays can't show bitmaps.` … `image and rect elements are dropped.`

> :93-99 `` `session.capabilities.display.canPosition` tells you up front which kind of device you're on. `` … `check `canPosition` and render a text-only variant for these devices.`

> :123-127 `` `result.status` — "displayed" (sent to the device) or "blocked" `` … `result.degraded` — true when the phone adjusted the scene for the device `` … `result.dropped` — ids of elements the phone had to drop ``

npm 包类型定义（`raw/sdk/session.d.ts`）：

> :52-62 `export interface DisplayCapabilities {` / `resolution?: { width: number; height: number; };` … `width?: number; height?: number;` … `canPosition?: boolean;`

> :78-79 `export interface GlassesCapabilities {` / `/** Display block — null/absent on displayless devices (e.g. Mentra Live). */`

> :241 `capabilities: GlassesCapabilities | null;`

npm 包类型定义（`raw/sdk/modules/camera.d.ts`）：

> :128 `get hasPermission(): boolean;`

> :136 `setFov(request: CameraFovRequest): Promise<CameraFovResult>;`

> :146 `takePhoto(options?: TakePhotoOptions): Promise<PhotoTaken>;`

> :172 `startVideoRecording(options?: StartVideoRecordingOptions): Promise<VideoRecordingStarted>;`

npm 包类型定义（`raw/sdk/modules/display.d.ts`）：

> :137 `render(elements: RenderElement[], options?: RenderOptions): Promise<RenderResult>;`

### 3. 产品图与哈希

固定图源基址：`https://raw.githubusercontent.com/Mentra-Community/MentraOS/b231569b73b28c8eae96bd37d06c897c71d114bf/images/glasses/`

| 型号 | 本地文件 | 像素 | sha256 | 图源 |
| --- | --- | --- | --- | --- |
| Even Realities G2 | `img/even-realities-g2.png` | 2039×644 | `3f5739eb38841e4e58ce0ccd3d530924c038824a6264c63054ebe3ddf90ee87e` | 基址 + `even-realities-g2.png`（README :55） |
| Even Realities G1 | `img/even-realities-g1.png` | 512×167 | `c290415afd0bd24b8fd340aa5c2ec9e7aa0383b0111c75f627458b678e152c0f` | 基址 + `even-realities-g1.png`（README :67） |
| Vuzix Z100 | `img/vuzix-z100.png` | 272×89 | `dc764af15be737bd947b1cfdbb9e57a3b718ce2354b844d16a16746c15ff3a22` | 基址 + `vuzix-z100.png`（README :61） |
| Mentra Live | `img/mentra-live.png` | 512×170 | `965da1fb948e451b767aa0f868669fe8bba768b1697cda239c6f267b663bd5d9` | 基址 + `mentra-live.png`（README :49） |

四张图在固定 commit 下重新下载，sha256 与本地文件一致。版权归 Mentra Labs / 各厂商，来自公开 README。

表中的“像素”是 README 美术图文件尺寸，不是显示画布；显示画布与布局限制是另一组官方声明，见表 5.2。

### 4. 实测输出

完整输出见 `raw/measured-output.txt`，探针源码见 `raw/sdk/probe.mjs`。核心结果：

```text
import=ok
HardwareType=CAMERA,DISPLAY,MICROPHONE,SPEAKER,IMU,BUTTON,LIGHT,WIFI,EXIST
modules=display,camera,mic,speaker,glasses,input,led,imu,stream,transcription,translation,location,navigation,meeting
displayMethods=render
cameraMethods=hasPermission,setFov,takePhoto,warmUp,startVideoRecording,stopVideoRecording

$ npm view @mentra/miniapp version license repository.url time.modified
version = '3.4.0'
license = 'Apache-2.0'
repository.url = 'git+https://github.com/Mentra-Community/MentraOS.git'
time.modified = '2026-11-20T12:04:33.402Z'
```

执行条件：node v26.7.0、npm 11.19.0、esbuild 0.25.0；`npm install @mentra/miniapp@3.4.0` 后用 esbuild 打包 `probe.mjs` 并运行。探针只做 `new MiniappSession({transport:new MockTransport()})`，没有连接真机，也没有调用 `connect()`。

包导出子路径（`raw/sdk/package.json`）：`.`、`./background`、`./ui`、`./react`、`./protocol`、`./hardware`、`./package.json`。

### 5. 同口径对比表

#### 5.1 能力口径：文档声明 / 包面实测 / 未核实

| 能力 | 厂商文档或仓库声明 | 本次实测（可复现） | 未核实 |
| --- | --- | --- | --- |
| 运行位置 | miniapp 跑在手机 Mentra App 内（overview :29-32） | 包可在 Node 下 import；`MiniappSession` 可构造 | 真机内存、耗电、后台存活 |
| 包与许可 | `@mentra/miniapp`（overview :31）；Apache-2.0（README :37, :147） | npm 3.4.0，license Apache-2.0，7 个导出子路径 | 各版本 Mentra App 的兼容矩阵 |
| 显示画布与布局 | 文档给出各型号画布：G2 576×288 可定位；NIMO 500×220 可定位；G1 640×200 面板、Z100 640×480 面板，仅文本回退、不能显示位图；建议按 500×220 设计，越界裁剪、超预算丢弃（display :61-72、:87-94、:123-127） | 包面有 `session.display.render()`、`result.status/degraded/dropped` 与 `DisplayCapabilities` 的 `width`/`height`/`resolution`/`canPosition`/`maxImagePx` 字段；`MockTransport` 下取不到具体数值（display.d.ts :137；session.d.ts :52-70） | 各型号运行时 `capabilities.display` 实际值；刷新率、延迟、可视角度、真实可读字号 |
| 摄像头 | 仅“有摄像头的眼镜”，举例 Mentra Live（photos :29）；调用前查 `hasCamera`（photos :48） | `takePhoto`、`startVideoRecording`、`hasPermission`、`setFov` 存在 | G1/G2/Z100 是否带摄像头；画质；上传延迟 |
| 麦克风 / 扬声器 | “displays, microphones, cameras, speakers … from one API”（README :86） | `HardwareType` 枚举含 `MICROPHONE`、`SPEAKER`；session 模块含 `mic`、`speaker` | 每款设备的实际硬件、权限与音频质量 |
| 设备差异查询 | `GlassesCapabilities.display` 可为空；`DisplayCapabilities` 含 `width`/`height`/`resolution`/`canPosition`；`canPosition` 区分定位能力（session.d.ts :52-62、:78-79；display :93-99） | 类型中存在 `DisplayCapabilities` 与 `GlassesCapabilities`，`display` 可选 | 运行时各型号返回的具体值 |
| 跨设备一致 | “Build one app that runs on supported smart glasses”（README :84） | 未做跨设备运行 | 同一 miniapp 在四款设备上的行为一致性 |
| 开源范围 | “Every component is open source”（README :37） | npm 包与仓库可见；未逐项审计 | 依赖树、固件、云端组件的许可与开源程度 |

#### 5.2 型号口径：同一组列

| 型号 | README 支持状态 | 本机 README 图（文件像素，美术图） | 官方声明显示画布 | 官方声明布局限制 | 摄像头（官方声明） | 本机实测 | 证据等级 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| Mentra Live | 列出（README :49-51） | `img/mentra-live.png`，512×170 | 无显示（displayless，session.d.ts :79） | 无显示 | 文档以它作为“有摄像头”的示例（photos :29） | 仅包面，未连真机 | 厂商声明，未实测 |
| Even Realities G2 | 列出（README :55-57） | `img/even-realities-g2.png`，2039×644 | 576×288（display :63） | 可定位元素（Positioned: Yes） | 未核实 | 仅包面，未连真机 | 仅支持/规格声明 |
| Even Realities G1 | 列出（README :67-69） | `img/even-realities-g1.png`，512×167 | 640×200 面板（display :65） | 文本回退；不能定位、不能显示位图（display :65、:87-91） | 未核实 | 仅包面，未连真机 | 仅支持/规格声明 |
| Vuzix Z100 | 列出（README :61-63） | `img/vuzix-z100.png`，272×89 | 640×480 面板（display :66） | 文本回退；不能定位、不能显示位图（display :66、:87-91） | 未核实 | 仅包面，未连真机 | 仅支持/规格声明 |
| NIMO | Coming Soon（README :73-75） | 未下载 | 500×220（display :64） | 可定位元素（Positioned: Yes） | 未核实 | 未测 | 厂商声明（未上市） |

表内“文件像素”是 README 美术图尺寸，不是显示画布；画布与布局列全部来自 `display/layouts.md` 的厂商文档声明，不是本次真机实测。价格、重量、续航、Android 版本本轮未取各型号官网规格页，故未列入。

### 6. 给人看的图

`product-research-drill-contact.png`（相对本文件；1600×1000，335651 B，sha256 `b2256f164b02c9206e7a20e29c8db06cf97947311f1e7bdb579bfbe200d89c75`）：由 `img/` 四张已核对原图合成，标出 README 图文件像素、官方声明显示画布与布局限制、图源行号。合成图只做缩略排版，原图仍以原始分辨率保留在 `img/`。

![四款设备 README 原图与官方显示画布对照](product-research-drill-contact.png)

## 分析

- 文档把设备差异放进 `session.capabilities`，并提供 `hasCamera`、`display.canPosition` 这类运行时查询；这说明“同一套 API”不等于“每台眼镜硬件相同”。README :86 的显示/麦克风/摄像头/扬声器是生态级能力集合，不能逐字当成每款型号的配置表。依据：README :86；photos :29、:48；session.d.ts :78-79；display :93-99。
- 本次“实测”只覆盖包安装、导出面、类型定义、文档端点和图片哈希；`MockTransport` 没有建立真实会话，因此不能据此判断任何真机行为。依据：`raw/measured-output.txt`、`raw/sdk/probe.mjs`。
- 四张 README 图文件像素差异很大（G2 2039×644，Z100 272×89），用途更像列表缩略图，不适合比较外观细节、镜腿厚度或配色；这些数值也不等于显示画布。显示画布是另一组文档声明（G2 576×288、NIMO 500×220、G1 640×200 面板、Z100 640×480 面板）。依据：`img/` 的 `file` 输出；display :61-66。
- 文档把 G1/Z100 标为仅文本回退、不能定位、不能显示位图，把 G2/NIMO 标为可定位；因此同一 miniapp 若依赖图片或坐标布局，必须按 `canPosition` 分支。这些仍是厂商文档声明，不是本次真机实测。依据：display :61-66、:87-99；session.d.ts :52-62。
- 文档明确标注 SDK 仍为 beta，且仓库默认 `HEAD` 指向 `dev` 而本次引用 `main`；引用时应同时锁 npm 版本和 commit，否则文档与代码可能漂移。依据：overview :11-13；`raw/http-check.txt` 的 `git ls-remote --symref`。
- Apache-2.0、公开文档、npm 包三者齐备，使这个接口适合做可复核的最小演练样本；但许可只覆盖其声明范围，不能据此推断每款合作硬件的固件或云服务同样开源。依据：README :37、:147；`raw/sdk/package.json`。

## 待人工核实

- Even Realities G1/G2、Vuzix Z100 是否带摄像头；真机 `session.capabilities.display` 返回值是否与文档画布（G2 576×288、G1 640×200、Z100 640×480）一致。
- 四款型号的重量、价格、上市地区、Android/iOS 配套要求。
- 真机上的显示延迟、实际可读字号、佩戴体验、续航、麦克风/扬声器质量。
- `session.capabilities` 在各型号上的实际返回值，以及 beta API 与 Mentra App 版本的兼容矩阵。
- 产品图与截图的二次使用许可；本演练只在本地留档，未发布。
