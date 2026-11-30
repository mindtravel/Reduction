# Reduction Handoff Notes

[中文](HANDOFF.md) · English

For the person taking over this project. After reading this, you should know what the project is, where it is now, how to get started, and where it is easy to trip up. The complete feature description is in [DEVELOPMENT.en.md](../DEVELOPMENT.en.md); this document does not repeat it, only points the way.

Status as of 2026-11-18, repository `main` branch, commit `4e4ac5a`.

## 1. What this is

A portable voice assistant: speak to it, and it records, organizes into cards, and looks things up or does things when needed. Two endpoints:

| Endpoint | Form | Entry |
|---|---|---|
| Phone | Android app, package name `com.mindtravel.reduction` | Wake word “Hi Reduction”; say “完毕” when finished |
| Computer | A desktop pet on the Windows desktop, plus a panel | Hold Space to talk; click the pet to open the panel |

Models and speech all go through DeepSeek's interfaces (conversation, ASR, TTS, search). The wake word, end word, and whether someone is speaking are all determined locally on the phone (sherpa-onnx, Silero VAD).

## 2. The most important thing: one engine, two shells

Android and desktop both depend on `:dev:checks:integration:application` through Gradle. This module owns conversation, model routing, and the card and to-do use cases. Each host connects its system services. The desktop serves its UI operations over local HTTP.

The interface is also the **same set of web pages** (`plugin/standard/ui/assets`). The phone displays them with WebView, and the computer displays them with WebView2 inside the desktop pet. The page calls native through `window.Android`; on the computer, `platform/windows/resources/desktop.js` impersonates this object and turns calls into requests to the local service.

From this come three rules:

1. **Put shared business logic in `runtime/src/main/kotlin`.** Inject device, transport, and permission adapters at each host.
2. **When adding a native call to the page, change three places**: `ui/bridge/AndroidBridge.kt` (phone), `bridge()` in `platform/windows/.../Main.kt` (computer), and the fake bridge in `dev/checks/plugin/standard/ui/run.js` (preview).
3. **What is shared is code, not settings.** The two endpoints each have their own settings file and data directory. “A certain tool is missing” on the computer is most likely because the switch there is off, not because the code was not synced.

## 3. Current status

| Item | Status |
|---|---|
| Repository | `main` matches GitHub `mindtravel/Reduction`, working tree clean |
| Phone online version | 1.0.65 (versionCode 96), built on 2026-11-18 07:34 |
| Computer | Installed and running per the latest code |
| Tests | 240 unit tests pass, lint has no errors, page preview script has no errors |

**The phone online version is older than the repository.** The following two items are in the repository and on the computer, but not in 1.0.65; you need to release a phone version to get them:

- Tool results are not truncated; long results are read in pieces (`read_more`).
- Desktop panel changes (unrelated to the phone; listed here only to explain the commit history).

Before releasing, note: the release script runs an online update check, see Section 7.

## 4. Repository map

```
device/android/src/main/java/com/mindtravel/reduction/
  app/AppCore.kt            手机端总装配：谁依赖谁都在这里
  feature/voice/            语音状态机（VoiceMachine 是纯函数）、录音、提示音
  feature/memo/alarm/       Android alarms and notifications
  feature/sync/             手机与电脑之间的数据交换
  ui/bridge/                页面能调的原生方法
shared/application/src/main/kotlin/  Shared conversation, models, tools, cards and to-dos
device/windows/chief/                        Orders, question rules and frozen materials
shared/web/assets/        网页界面、文章模板、电脑上运行的脚本（harness/）
desktop/                    电脑端：Main.kt 是服务，pet.cs 是桌宠，install.sh 负责安装
tools/                      发版、取模型、页面预览、出长图
docs/                       本文、DEVELOPMENT.md、THIRD_PARTY.md
```

The Assistant delegates through the host to the workspace Chief. See the [role and tool reference](../../plugin/tool/agent-tools.md) for available tools and authorization.

## 5. Setting up, building, running

Requires JDK 17 and Android SDK (compileSdk 35). Machine-specific paths are written in `dev/local/local.env` (not in version control); fill it in according to `dev/local/local.env.example`.

```bash
dev/build/models/fetch-models.sh   # 第一次：取本地语音模型，核对校验值
./dev/build/build-android.sh         # 手机安装包：dist/Reduction-v<版本>.apk
platform/windows/install.sh          # 电脑端：构建、编译桌宠、装图标、重启服务和桌宠
```

The computer runs in WSL, and the desktop pet is a Windows program. `install.sh` compiles `pet.cs` with the C# compiler built into Windows, fetches the WebView2 libraries from NuGet, and stops with an error if compilation fails. After changing anything on the computer side, rerun it.

Three things are not in version control; you must bring them yourself when changing machines: `dev/local/local.env`, `dev/local/keystore.properties`, and the signing files in `dev/local/keystore/`. **If the signing file is lost, installed phones can never be upgraded again.**

## 6. Verification

| What | Command |
|---|---|
| Unit tests and lint | `./gradlew :platform:android:testDebugUnitTest :platform:android:lintDebug` |
| Whether the computer compiles | `./gradlew :platform:windows:installDist` |
| Page behavior (fake bridge, no phone needed) | `node dev/checks/plugin/standard/ui/run.js` |
| Verify the Assistant prompt and upgrade compatibility | `./gradlew :platform:android:testDebugUnitTest --tests '*SystemPromptTest*'` |
| Produce an article long image | `node dev/build/article/render.mjs 稿子.md -o 图.png --media 附件目录` |

The system prompt is compared word by word: if you change `SystemPrompt.kt` without updating the reference text, the test will definitely fail. After updating, look at the differences of the three `system-prompt-*.txt` files to see whether they are what you want.

**To verify features with a real model, start a temporary instance and do not touch real data.** The desktop service honors `-Duser.home`:

```bash
JAVA_OPTS="-Duser.home=/某个临时目录" platform/windows/build/install/reduction/bin/reduction 8799
```

Put a settings file in `.config/reduction/settings.json` of that temporary directory, and you can drive it through `http://127.0.0.1:8799/bridge/<method>` (with the request header `X-Reduction: 1`). All “acceptance with the real model” in this round was done this way.

## 7. Release

```bash
dev/release/publish.sh          # 小版本号加一
dev/release/publish.sh minor    # 中版本号加一
dev/release/publish.sh major    # 大版本号加一
```

It changes the version number, runs tests and lint, builds, generates a patch from the previous version, uploads, finally replaces the manifest, and checks the online files with the app's own update code. The manifest is replaced last; failure at any earlier step means nothing is published.

- The update server address is in `dev/local/local.env`, the three `REDUCTION_UPDATE_*`.
- It needs the previous version's installation package in `dist/` to generate a patch. `dist/` is not in version control.
- After releasing, commit the changes to the version number files (`dev/release/version.properties`, `docs/dev/DEVELOPMENT.md`). The script does not do this step.
- The desktop has no version; after changing it, running `platform/windows/install.sh` is releasing it.

## 8. Where data and logs are

| Thing | Location |
|---|---|
| Desktop conversations, cards, to-dos, task archive | `~/.local/share/reduction/` |
| Desktop settings (including API Key) | `~/.config/reduction/settings.json` |
| Desktop service log | `~/.local/share/reduction/logs/desktop.log` |
| Runtime logs written over when the phone is connected to the computer | `~/reduction-agents/logs/phone.log` |
| Recordings and recognition results of each phone utterance | `~/reduction-agents/recordings/` |
| Staff working directory | `~/reduction-agents/<folder name>/` |
| Produced article long images | `~/reduction-agents/articles/` |
| Desktop pet position, panel size, shortcut configuration | Windows `%LOCALAPPDATA%\Reduction\` |

When the phone behaves wrongly, read `phone.log` and the corresponding recording first; do not guess.

## 9. Easy pitfalls

These have all really happened.

- **If the desktop service is not restarted it uses a mix of old and new code.** After rebuilding, the old process is still running, requests fail silently, and the symptom is “nothing pops up after I finish speaking”. `install.sh` now restarts it; after a manual build you must restart it yourself.
- **Do not write a placeholder that holds content in the page into its own comment.** `{{body}}` once appeared in an article template comment, the body was filled into the comment, and the long image was empty. Placeholders in the template and `builder.html` may each appear only the specified number of times; the code checks this.
- **The file name of a returned image may contain only letters, digits, dots, hyphens, and underscores.** Chinese names are dropped during parsing, and the assistant only gets the path and cannot see the image.
- **HTML sanitization libraries remove addresses and elements they do not recognize.** Custom addresses such as `media:` and SVG arrow markers have been removed by them. Attachment addresses must be replaced with real addresses before sanitization; draw arrows by drawing triangles directly.
- **When changing the card page script, do not use “delete from somewhere to somewhere” batch deletion.** Once more than a dozen functions were deleted by mistake. After deleting, check the function list and run the preview script.
- **A tool's answer can only be text.** To show the assistant an image, the image must go in a message immediately after it; the mechanism already exists (`ChatTool.pictures()`), and new tools use it the same way.
- **The conversation model must be able to see images.** `deepseek-flash` can; `deepseek-v4-pro` was measured to not see images and says “图片不可见”.
- **When verifying the interface, render only the program's own window; do not take screenshots.** Screenshots bring in other things on the user's screen.
- **Before writing the user's cards, read first, back up first, and when writing verify it has not been changed.** The user may be editing at the same time.

## 10. How the user works

This project is made by the user together with a programming assistant; the following are habits already established in the collaboration.

- **Write documentation as the current state, not as a change history.** Do not use phrases such as “no longer”, “changed to”, or “newly added”.
- **Acceptance must use real things.** Real models, really rendered images, really run commands. Parts not verified must be stated explicitly.
- **Do not add complexity on your own initiative.** The user rejected this twice: disk caching for long recordings; history retention for cards. His exact words were “自己实现一堆 bug”.
- **Make deterministic things into direct tools, do not dispatch staff.** Producing long images was decided this way.
- **Keys, server addresses, and personal paths do not go into the repository.** They are all in `dev/local/local.env` and `dev/local/keystore.properties`.
- **Images must have design, not just things arranged straight.** Article illustrations were reworked four times, and the final decision was black-and-white, inverted white blocks, thick straight arrows, and large numbers.
- The user's words are often speech transcriptions, with homophone typos and half sentences; understand them by meaning.

## 11. Unfinished and unverified

**Not verified on a real device** (the code has tests, but has not been run on a phone):

- Data sync initiated by the phone. The computer side was verified with simulated data; the part on the phone side that calls the computer service over SSH has not been run.
- Taking photos and choosing from the album in the input box, and pasting images from the clipboard.
- Attaching PDFs to cards on the phone and rendering them into pages, especially the speed and memory for large files.
- The morning reminder notification for to-dos.

**Cannot be verified by the program and needs a person to press** (computer side):

- Hold Space to talk, hold Ctrl+Space to dictate. The global key hook cannot receive program-simulated key presses.
- Dragging the panel edge to resize, F11 full screen.

**Limitations intentionally kept:**

- The conversation brings only the most recent 20 sentences to the model; images in the conversation stay only in memory, and after a restart the assistant cannot see them.
- Recordings and videos can be attached to cards and played, but the assistant cannot read their content.
- Article long images can only be produced on the computer; the phone only has preview. The preview and the long image are the same page, but the preview on the phone screen will not be pixel-for-pixel identical to the image produced on the computer.
- When the same card has been changed on both ends, the whole card takes the later change, without line-by-line merging.
- The goal and result on the “任务账本” card are the first sentence taken from the original text, not a summary written by the model.

**Raised by the user, not yet decided:**

- Whether articles should have a convention that “content after a certain marker does not go into the long image”, so that release notes can be left in the manuscript.
- The colors in article illustrations are hard-coded in the image and do not change when the template accent color changes.

## 12. What to do first after taking over

1. Run the four verification commands in Section 6 to confirm the environment is good.
2. Release a phone version (Section 7) to bring the piecewise reading along.
3. Go through the four items in “Not verified on a real device” in Section 11 on a real device, starting with data sync: connect to the computer, record a to-do on the phone, and see whether it appears in the “计划” card on the computer panel within a minute.
4. Read the “Code structure” and “Desktop” sections of `docs/dev/DEVELOPMENT.en.md`.
