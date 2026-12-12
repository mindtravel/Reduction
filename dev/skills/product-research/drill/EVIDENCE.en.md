# Public glasses interface minimal drill: MentraOS / @mentra/miniapp

[中文](EVIDENCE.md) · English

Research date: 2026-11-21. Scope: public docs, original repository, npm package, README product images; no real-device testing; not published.

## Basis

### 1. Sources and saved files

| Type | URL | Access result | Local file |
| --- | --- | --- | --- |
| Documentation index | https://docs.mentraglass.com/llms.txt | 200, 10049 B | `raw/llms.txt` |
| SDK overview | https://docs.mentraglass.com/app-devs/getting-started/overview.md | 200, 5608 B | `raw/app-devs-getting-started-overview.md` |
| Quickstart | https://docs.mentraglass.com/app-devs/getting-started/quickstart.md | 200, 6489 B | `raw/app-devs-getting-started-quickstart.md` |
| Session | https://docs.mentraglass.com/app-devs/core-concepts/session.md | 200, 8721 B | `raw/app-devs-core-concepts-session.md` |
| Photos | https://docs.mentraglass.com/app-devs/core-concepts/camera/photos.md | 200, 7275 B | `raw/app-devs-core-concepts-camera-photos.md` |
| Display | https://docs.mentraglass.com/app-devs/core-concepts/display/layouts.md | 200, 8889 B | `raw/app-devs-core-concepts-display-layouts.md` |
| Glasses status | https://docs.mentraglass.com/app-devs/core-concepts/glasses.md | 200, 3408 B | `raw/app-devs-core-concepts-glasses.md` |
| OEM Engine | https://docs.mentraglass.com/glasses-oems/engine.md | 200, 20476 B | `raw/glasses-oems-engine.md` |
| Bluetooth SDK | https://docs.mentraglass.com/bluetooth-sdk/overview.md | 200, 3933 B | `raw/bluetooth-sdk-overview.md` |
| Original repository README | https://raw.githubusercontent.com/Mentra-Community/MentraOS/main/README.md | 200, 7662 B | `raw/repo-readme.md` |
| Repository reference point | `refs/heads/main` = `b231569b73b28c8eae96bd37d06c897c71d114bf`; `HEAD` = `refs/heads/dev` = `12683aa66a3c7dc39b4b0c4eaf73ad1d64bfb5dc` | `git ls-remote --symref` | `raw/http-check.txt` |
| npm package | `@mentra/miniapp@3.4.0` | version 3.4.0, Apache-2.0, modified 2026-11-20T12:04:33Z | `raw/measured-output.txt` |
| npm tarball | https://registry.npmjs.org/@mentra/miniapp/-/miniapp-3.4.0.tgz | sha256 `535ece4d4a4266d5b00591375f77a67cca8cbe69d9224985ba189385769a2aec` | `raw/sdk/tarball.sha256` |

All HTTP statuses and sizes are in `raw/http-check.txt`.

### 2. Original excerpts

Repository README (`raw/repo-readme.md`):

> :37 `Every component is open source under the Apache License 2.0, giving you privacy, freedom, and control.`

> :39 `## Supported Smart Glasses`

> :41 `MentraOS works across a growing ecosystem of smart glasses.`

> :49-51 product image `./images/glasses/mentra-live.png`, name `Mentra Live`
>
> :55-57 `./images/glasses/even-realities-g2.png`, name `Even Realities G2`
>
> :61-63 `./images/glasses/vuzix-z100.png`, name `Vuzix Z100`
>
> :67-69 `./images/glasses/even-realities-g1.png`, name `Even Realities G1`
>
> :73-75 `./images/glasses/nimo.png`, name `NIMO (Coming Soon)`

> :86 `- **Hardware Access:** Use displays, microphones, cameras, speakers, and everything else smart glasses expose from one API.`

> :147 `Apache License 2.0`

SDK overview (`raw/app-devs-getting-started-overview.md`):

> :11-13 `Mentra Miniapp SDK beta` / `The SDK is in beta, so its APIs may change before general availability.`

> :29-32 `MentraOS is the operating system for smart glasses. A **miniapp** is an app that runs on the user's phone, inside the Mentra App, and drives the glasses through the Mentra Miniapp SDK (`@mentra/miniapp`).`

> :50-57 `Every miniapp has **two layers**:` … `Background: an always-on JavaScript context (no DOM)` … `UI: an on-demand WebView (React + your styles)` … `It has no direct hardware access; it talks to the background layer over a typed message bus.`

Photos docs (`raw/app-devs-core-concepts-camera-photos.md`):

> :29-31 `` `session.camera.takePhoto` captures a still on glasses that have a camera, like Mentra Live. ``

> :48 `` Check `session.capabilities.hasCamera` before calling so you don't fire a request the glasses can't satisfy. ``

> :55 `signed download URL with a short TTL (about 30 minutes)`

Display docs (`raw/app-devs-core-concepts-display-layouts.md`):

> :29 `` `session.display.render()` draws to the glasses HUD. Each call describes the whole frame: everything that should be on screen right now. ``

> :61-66 `| Glasses | Canvas | Positioned elements |` … `| Even Realities G2 | 576 × 288 | Yes |` / `| NIMO | 500 × 220 | Yes |` / `| Even Realities G1 | 640 × 200 panel | Text fallback |` / `| Vuzix Z100 | 640 × 480 panel | Text fallback |`

> :68-72 `We recommend designing your layout for 500 × 220.` … `Boxes that run past the edge are clamped, and elements past the device's budget are dropped tail-first.`

> :76 `` `session.capabilities.display` carries it, populated on the `"ready"` event ``

> :87-94 `Even Realities G1 and Vuzix Z100 show text but can't place elements at coordinates, and their displays can't show bitmaps.` … `image and rect elements are dropped.`

> :93-99 `` `session.capabilities.display.canPosition` tells you up front which kind of device you're on. `` … `check `canPosition` and render a text-only variant for these devices.`

> :123-127 `` `result.status` — "displayed" (sent to the device) or "blocked" `` … `result.degraded` — true when the phone adjusted the scene for the device `` … `result.dropped` — ids of elements the phone had to drop ``

npm package type definitions (`raw/sdk/session.d.ts`):

> :52-62 `export interface DisplayCapabilities {` / `resolution?: { width: number; height: number; };` … `width?: number; height?: number;` … `canPosition?: boolean;`

> :78-79 `export interface GlassesCapabilities {` / `/** Display block — null/absent on displayless devices (e.g. Mentra Live). */`

> :241 `capabilities: GlassesCapabilities | null;`

npm package type definitions (`raw/sdk/modules/camera.d.ts`):

> :128 `get hasPermission(): boolean;`

> :136 `setFov(request: CameraFovRequest): Promise<CameraFovResult>;`

> :146 `takePhoto(options?: TakePhotoOptions): Promise<PhotoTaken>;`

> :172 `startVideoRecording(options?: StartVideoRecordingOptions): Promise<VideoRecordingStarted>;`

npm package type definitions (`raw/sdk/modules/display.d.ts`):

> :137 `render(elements: RenderElement[], options?: RenderOptions): Promise<RenderResult>;`

### 3. Product images and hashes

Fixed image source base: `https://raw.githubusercontent.com/Mentra-Community/MentraOS/b231569b73b28c8eae96bd37d06c897c71d114bf/images/glasses/`

| Model | Local file | Pixels | sha256 | Image source |
| --- | --- | --- | --- | --- |
| Even Realities G2 | `img/even-realities-g2.png` | 2039×644 | `3f5739eb38841e4e58ce0ccd3d530924c038824a6264c63054ebe3ddf90ee87e` | base + `even-realities-g2.png` (README :55) |
| Even Realities G1 | `img/even-realities-g1.png` | 512×167 | `c290415afd0bd24b8fd340aa5c2ec9e7aa0383b0111c75f627458b678e152c0f` | base + `even-realities-g1.png` (README :67) |
| Vuzix Z100 | `img/vuzix-z100.png` | 272×89 | `dc764af15be737bd947b1cfdbb9e57a3b718ce2354b844d16a16746c15ff3a22` | base + `vuzix-z100.png` (README :61) |
| Mentra Live | `img/mentra-live.png` | 512×170 | `965da1fb948e451b767aa0f868669fe8bba768b1697cda239c6f267b663bd5d9` | base + `mentra-live.png` (README :49) |

The four images were re-downloaded at the fixed commit, and their sha256 matches the local files. Copyright belongs to Mentra Labs / the respective vendors, from the public README.

The "pixels" in the table are the README artwork file dimensions, not the display canvas; the display canvas and layout limits are another set of official claims, see table 5.2.

### 4. Measured output

The full output is in `raw/measured-output.txt`, and the probe source is in `raw/sdk/probe.mjs`. Core results:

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

Execution conditions: node v26.7.0, npm 11.19.0, esbuild 0.25.0; after `npm install @mentra/miniapp@3.4.0`, `probe.mjs` was bundled with esbuild and run. The probe only does `new MiniappSession({transport:new MockTransport()})`, does not connect to a real device, and does not call `connect()`.

Package export subpaths (`raw/sdk/package.json`): `.`, `./background`, `./ui`, `./react`, `./protocol`, `./hardware`, `./package.json`.

### 5. Same-basis comparison table

#### 5.1 Capability basis: documentation claims / package-surface measurement / unverified

| Capability | Vendor docs or repository claim | This measurement (reproducible) | Unverified |
| --- | --- | --- | --- |
| Running location | miniapp runs inside the Mentra App on the phone (overview :29-32) | Package can be imported under Node; `MiniappSession` can be constructed | Real-device memory, power consumption, background survival |
| Package and license | `@mentra/miniapp` (overview :31); Apache-2.0 (README :37, :147) | npm 3.4.0, license Apache-2.0, 7 export subpaths | Compatibility matrix for each version of the Mentra App |
| Display canvas and layout | Docs give each model's canvas: G2 576×288 positionable; NIMO 500×220 positionable; G1 640×200 panel, Z100 640×480 panel, text fallback only, cannot show bitmaps; recommends designing for 500×220, out-of-bounds clipped, over-budget dropped (display :61-72, :87-94, :123-127) | Package surface has `session.display.render()`, `result.status/degraded/dropped`, and `DisplayCapabilities`'s `width`/`height`/`resolution`/`canPosition`/`maxImagePx` fields; concrete values are not obtainable under `MockTransport` (display.d.ts :137; session.d.ts :52-70) | Actual runtime `capabilities.display` values for each model; refresh rate, latency, viewing angle, actual readable font size |
| Camera | Only "glasses that have a camera", example Mentra Live (photos :29); check `hasCamera` before calling (photos :48) | `takePhoto`, `startVideoRecording`, `hasPermission`, `setFov` exist | Whether G1/G2/Z100 have a camera; image quality; upload latency |
| Microphone / speaker | "displays, microphones, cameras, speakers … from one API" (README :86) | `HardwareType` enum contains `MICROPHONE`, `SPEAKER`; session module contains `mic`, `speaker` | Each device's actual hardware, permissions, and audio quality |
| Device difference query | `GlassesCapabilities.display` may be empty; `DisplayCapabilities` contains `width`/`height`/`resolution`/`canPosition`; `canPosition` distinguishes positioning capability (session.d.ts :52-62, :78-79; display :93-99) | `DisplayCapabilities` and `GlassesCapabilities` exist in the types, `display` is optional | Concrete values returned by each model at runtime |
| Cross-device consistency | "Build one app that runs on supported smart glasses" (README :84) | No cross-device run was done | Behavioral consistency of the same miniapp on the four devices |
| Open-source scope | "Every component is open source" (README :37) | npm package and repository are visible; not audited item by item | Licenses and degree of openness of the dependency tree, firmware, cloud components |

#### 5.2 Model basis: the same set of columns

| Model | README support status | Local README image (file pixels, artwork) | Officially claimed display canvas | Officially claimed layout limits | Camera (official claim) | Local measurement | Evidence level |
| --- | --- | --- | --- | --- | --- | --- | --- |
| Mentra Live | Listed (README :49-51) | `img/mentra-live.png`, 512×170 | No display (displayless, session.d.ts :79) | No display | Docs use it as the "has a camera" example (photos :29) | Package surface only, no real device connected | Vendor claim, not measured |
| Even Realities G2 | Listed (README :55-57) | `img/even-realities-g2.png`, 2039×644 | 576×288 (display :63) | Positionable elements (Positioned: Yes) | Unverified | Package surface only, no real device connected | Support/spec claim only |
| Even Realities G1 | Listed (README :67-69) | `img/even-realities-g1.png`, 512×167 | 640×200 panel (display :65) | Text fallback; cannot position, cannot show bitmaps (display :65, :87-91) | Unverified | Package surface only, no real device connected | Support/spec claim only |
| Vuzix Z100 | Listed (README :61-63) | `img/vuzix-z100.png`, 272×89 | 640×480 panel (display :66) | Text fallback; cannot position, cannot show bitmaps (display :66, :87-91) | Unverified | Package surface only, no real device connected | Support/spec claim only |
| NIMO | Coming Soon (README :73-75) | Not downloaded | 500×220 (display :64) | Positionable elements (Positioned: Yes) | Unverified | Not measured | Vendor claim (not yet released) |

The "file pixels" in the table are the README artwork dimensions, not the display canvas; the canvas and layout columns all come from the vendor documentation claims in `display/layouts.md`, not from real-device measurement this time. Prices, weight, battery life, and Android version were not taken from each model's official spec page this round, so they are not listed.

### 6. Image for people to view

`product-research-drill-contact.png` (relative to this file; 1600×1000, 335651 B, sha256 `b2256f164b02c9206e7a20e29c8db06cf97947311f1e7bdb579bfbe200d89c75`): composed from the four verified original images in `img/`, marking the README image file pixels, the officially claimed display canvas and layout limits, and the image source line numbers. The composite only does thumbnail layout; the originals are still kept at their original resolution in `img/`.

![Four devices' README originals compared with official display canvases](product-research-drill-contact.png)

## Analysis

- The docs put device differences into `session.capabilities`, and provide runtime queries such as `hasCamera` and `display.canPosition`; this shows that "the same API" does not mean "every pair of glasses has the same hardware". The display/microphone/camera/speaker in README :86 is an ecosystem-level capability set and cannot be taken literally as each model's configuration table. Basis: README :86; photos :29, :48; session.d.ts :78-79; display :93-99.
- This "measurement" only covers package installation, the export surface, type definitions, documentation endpoints, and image hashes; `MockTransport` did not establish a real session, so no real-device behavior can be judged from it. Basis: `raw/measured-output.txt`, `raw/sdk/probe.mjs`.
- The four README image files differ greatly in pixel dimensions (G2 2039×644, Z100 272×89); they look more like list thumbnails and are not suitable for comparing appearance details, temple thickness, or color scheme; these values also do not equal the display canvas. The display canvas is another set of documentation claims (G2 576×288, NIMO 500×220, G1 640×200 panel, Z100 640×480 panel). Basis: the `file` output of `img/`; display :61-66.
- The docs mark G1/Z100 as text fallback only, unable to position, unable to show bitmaps, and G2/NIMO as positionable; therefore, if the same miniapp relies on images or coordinate layout, it must branch on `canPosition`. These are still vendor documentation claims, not real-device measurement this time. Basis: display :61-66, :87-99; session.d.ts :52-62.
- The docs explicitly mark the SDK as still beta, and the repository's default `HEAD` points to `dev` while this round references `main`; when citing, both the npm version and the commit should be pinned, otherwise the docs and code may drift. Basis: overview :11-13; the `git ls-remote --symref` in `raw/http-check.txt`.
- Apache-2.0, public docs, and the npm package are all present, making this interface suitable as a reviewable minimal drill sample; but the license only covers its declared scope, and one cannot infer from it that each partner device's firmware or cloud service is equally open source. Basis: README :37, :147; `raw/sdk/package.json`.

## To be manually verified

- Whether Even Realities G1/G2 and Vuzix Z100 have cameras; whether the real-device `session.capabilities.display` return values match the documented canvases (G2 576×288, G1 640×200, Z100 640×480).
- The weight, price, release regions, and Android/iOS companion requirements of the four models.
- Real-device display latency, actual readable font size, wearing experience, battery life, microphone/speaker quality.
- The actual return values of `session.capabilities` on each model, and the compatibility matrix between the beta API and Mentra App versions.
- The reuse license for product images and screenshots; this drill is only archived locally and not published.
