# Reduction Development Notes

[中文](DEVELOPMENT.md) · English

For people reading and changing the code: feature details, code structure, builds, tests, and releases. For the product introduction, see `README.en.md` in the repository root. Current version v1.0.126.

## Find the code

| What you are changing | Where to start |
|---|---|
| Android, Windows desktop or Apple host integration, permissions and installation | [Android](../../platform/android) · [Windows desktop](../../platform/windows) · `platform/apple/` is reserved |
| Shared conversation UI, personal library sync, cards, media or storage | [Runtime](../../runtime) · [data](../../data) · [standard plugins](../../plugin/standard) |
| Agent capabilities | [Core contracts](../../runtime/api), [prompts](../../plugin/skill), [tools](../../plugin/tool), [skills](../../plugin/skill) and [task execution](../../plugin/harness) |
| Accounts, device authorization or authenticated sync forwarding | [services/account/](../../services/account) |
| Build the Android APK or start the WSL/Linux desktop backend | [Android build](../../dev/build/build-android.sh) · [WSL/Linux launcher](../../dev/maintenance/start-wsl.sh) |
| Builds, checks, fixtures, maintenance, releases and verification records | [dev/](../../dev) |
| Design decisions, data locations and regression checks | [Architecture](../overview/architecture.md) · [Engineering contracts](../overview/engineering-contracts.md) |

For example, the phone scanner belongs to the [Android host](../../platform/android). The pairing protocol used by both QR and manual entry belongs to the [personal library](../../data). The [role manifest](../../plugin/skill/prompt-pack.json) lists the bundled prompts. Gradle keeps the existing task prefixes, including `:platform:android`, `:platform:windows` and `:plugin:skill`. Their physical directories are mapped in [settings.gradle.kts](../../settings.gradle.kts).

## Local Android development

Use a dedicated worktree and the host's own toolchain, either Windows PowerShell or a Linux shell. Set `JAVA_HOME` to JDK 17 and `ANDROID_HOME` to an SDK with Platform 35, Build Tools and Platform Tools. Keep Node.js, npm and Python on the host's PATH and use the SDK's own `adb`. Windows and Linux/WSL use separate worktrees and Gradle outputs. See [Building from source](#building-from-source) for the speech models and AAR needed on a fresh checkout.

From the repository root on Windows, run the commands below. On Linux, use `./gradlew` and `adb` with the same tasks and arguments.

```powershell
.\gradlew.bat :platform:android:testDebugUnitTest :platform:android:lintDebug :platform:android:assembleDebug
& "$env:ANDROID_HOME\platform-tools\adb.exe" devices -l
```

Start with focused tests for the changed module. For Android handoff, record the unit test, lint and build results separately. The debug application ID is `com.mindtravel.deepseekassistant.debug`. The default APK is `platform/android/build/outputs/apk/debug/android-debug.apk`. Select a disposable emulator or a dedicated test phone that supports the APK's native ABI. Substitute its serial below.

```powershell
& "$env:ANDROID_HOME\platform-tools\adb.exe" -s 'test-device-serial' install -r platform/android/build/outputs/apk/debug/android-debug.apk
```

Verify the affected behavior through its normal entry point. For pairing and task delivery, use a test library and test pairing to verify submission from Android, desktop confirmation, return to the original conversation and deduplication after reconnect. Use the existing `node dev/checks/integration/pairing/joint-debug.mjs` entry point for Windows and Android integration and confirm the configured test device before running it. Test the affected entry point for speech, cold-start and WebView changes. Record the source commit or patch, APK SHA-256, device and Android version, rerun command, observations and any test still pending.

Keep shared behavior in its owning module. Android device, permission and UI integration lives under `platform/android`. Android and desktop communicate through the pairing protocol. Follow the existing workflow for signing, versions and release candidates. [Release workflow](release-workflow.md)

## Branches, preview and handoff

| Role | Workflow |
|---|---|
| `main` | Integrate validated features and refactors. Use a single, identifiable source snapshot for acceptance and sealing. |
| Feature and refactor | Use short-lived branches and separate worktrees. Assign one owner per file during overlapping work. Keep pure moves in separate commits and deliver behavior changes with their regression results. |
| Desktop preview | Use the shared launcher and fixed address `http://127.0.0.1:18881/`. Record the current source or candidate so reviewers can reproduce it. |
| Local Android validation | Use the debug variant in the feature worktree or an isolated build copy. Report device and artifact evidence. |
| Release | Freeze a validated candidate and carry its digest through later stages. Use a short-lived release branch when a release-specific fix needs one. Development can continue in a separate worktree. |

Before local cleanup, check that another integration branch, remote ref or tag retains the commits. Check the affected worktrees for local edits and active builds. Keep any historical release worktree needed for reproduction pinned to its original commit. Manage remote branch changes independently. [Release workflow](release-workflow.md)

## Interaction

- **Hands-free mode (experimental, off by default)**: Say “Hi Reduction” to wake it, then speak directly; it sends only after you say “完毕” or tap “End”. After the answer it returns to waiting for the wake word; to speak again, first say “Hi Reduction”.
- Microphone at the bottom center:
  - Tap: switch to text input and bring up the keyboard.
  - Long press: after holding for 360ms, recording starts; release to send (kept as a fallback).
- The long-press message menu appears at the finger's position; sliding up lets you directly choose “Copy / Read aloud”; assistant messages can be read aloud.
- When outputting to headphones, during playback/generation you can directly say “Hi Reduction” to interrupt the current answer; when playing through the phone speaker, the wake word is paused to avoid TTS triggering itself.

## Features

- Black-and-white flat icons: white background + black arc logo, no gradients
- Global black-and-white UI: the default “Black-and-white minimal” theme is white background with black text and thin borders; the original theme is black background with white text and gray-scale layers; neither adds color accents
- Response optimization: scrolling ASR, no extra latency for wake-up, TTS first chunk earlier, 360ms long press
- Voice start and end are determined frame by frame locally on the phone: a neural network voice activity detector (Silero VAD) determines whether someone is speaking; saying “完毕” ends a turn (local keyword detection, no network, takes effect immediately); however long a pause lasts mid-turn it does not end, and recording has no upper time limit; during recording a musical tone keeps sounding to remind you to say “完毕”; you can also tap “End” to finish manually; if no one speaks within 12 seconds after waking, it exits. Cloud real-time captions are only for display
- DeepSeek text chat, streaming replies
- DeepSeek ASR voice input, TTS read-aloud
- Streaming read-aloud + continuous AudioTrack playback + pre-synthesizing the next sentence, reducing pauses between short sentences
- Audio cache: the same text and voice reuse PCM
- Web search: DeepSeek Search API
- Calculator: local exact calculation
- Computer connection: SSH, RSA key login, pinned host key, persistent session
- Auto-update: checked once when connecting to the computer; while connected, the computer watches the manifest and pushes when the version changes; prefer applying an APK patch, fall back to the full APK on failure
- Hot asset updates: JS/CSS/HTML can be updated by downloading a small asset package without reinstalling the APK
- Update pushes depend on the app's SSH connection to the computer staying alive; if the app is killed or disconnected, check again on the next connection
- Interruption during playback only recognizes the wake word “Hi Reduction”; requires headphone output
- The Assistant delegates through the host to the workspace Chief. The Chief assigns Staff nodes and reports progress. The host configures the model and execution permissions.
- Diagnostic logs: while connected to the computer, the phone appends runtime logs to `~/reduction-agents/logs/phone.log` on the computer every 3 seconds
- Recording retention: each turn's speech, each push-to-talk utterance, and the audio of the 5 seconds before each wake-word trigger (the few seconds when the name was heard but it did not wake are also kept) are each saved as a WAV, and the recognized text is put in a text file of the same name; while connected to the computer they are sent to the computer's `~/reduction-agents/recordings/`, and after the file size on the computer is verified they are deleted from the phone; when not connected they stay on the phone, up to 300 MB, and when full the earliest are discarded first
- Tool process display: each tool call occupies one line in the read-aloud stream, showing a one-sentence summary written by the assistant, the completion time, and the status; tapping this line expands the tool name, the complete input and output, and the elapsed time. When dispatching a staff member the summary is read out; other calls make no sound
- Memo cards: a card is a Markdown text that collects one kind of information and accumulates over time (for example, one card for research ideas in each direction, plus a memo card); each card has a one-sentence purpose, and the assistant uses it to decide which card a dictated piece of content should modify; the assistant edits cards like documents: it writes a git patch-style patch (patch_cards), which can create, modify, and delete multiple cards at once, all taking effect together or not at all; read_card reads the full text; normally it only gets the directory
- Icon and launch animation: the icon is three circles of the same size, one in the middle and the other two each showing an arc behind it. At launch the middle circle appears first, the other two fly in from the sides, slide behind it, and assemble the icon, then shrink and drop into the icon frame in the top-left corner. The system launch screen is set to pure black with no icon, so the first thing you see when opening the app is this animation
- Wake word “Hi Reduction”: you can say it all in one breath, or pause after “Hi” and then say “Reduction” (pause up to 3 seconds); both wake it. A standalone “Reduction” or “reduction” appearing in a sentence does not wake it
- Two interface pages: 「Read aloud」 is a flowing conversation, and all replies are read out; 「Cards」 is fixed content, where the list shows only names, and after opening one the body fills the whole page, the top bar's “Copy all” copies it with one tap, and you can also edit and delete
- Headset microphone: a single click on the headset (play/pause button) starts a recording turn just like the wake word, and the phone can stay in your pocket; another single click during recording means you have finished speaking, and a single click while the answer is playing interrupts it and starts a new turn. Android gives this button to the app that most recently produced sound, so if you just listened to music in another app, a single click is still that app's play/pause. The headset's “voice assistant” gesture also works. Recordings started this way use the headset microphone
- Staff results come back on their own: after a task ends, the phone hands the result to the assistant, which reports it in one reply turn; if it is currently speaking or answering, it reports when free
- Input box accepts images: the image button to the left of the text input bar offers “Take photo” and “Album” on the phone, and opens a file picker on the computer; you can also paste an image from the clipboard directly into the input box. Images are arranged above the input box first (up to 4, removable one by one), their long side is scaled to 1600 pixels, and they are sent with the next message; they can be sent even without text. The assistant receives the image itself; the most recent 4 images remain visible in the following turns. Each sent image is also saved as an attachment, and the program-assigned number is written at the end of this message for the assistant; to put an image into a card, the assistant uses `patch_cards` to add a line `![说明](media:编号)` at the desired position. A patch containing a number the program did not assign is rejected in its entirety. Images not placed into any card are cleared after one hour. Images in the conversation stay only in memory: the record contains only that number line, and after a restart the assistant cannot see the image
- Card attachments: when editing a card, “Add attachment” accepts images (including SVG, saved as-is without compression), recordings, videos, and PDFs, each no larger than 20 MB. The program gives each attachment a number, and the card body contains a line `![说明](media:编号)`; the body itself does not contain the attachment content
  - When a PDF is attached, the PDF.js in the page renders it page by page into JPEG (long side 1600 pixels, up to 200 pages) and stores them together with the PDF. What the card displays is these pages, one after another; the phone and the computer use the same rendering. A PDF synced from another device comes together with its pages; if pages are missing, opening the card renders and stores them on the spot
  - When the assistant `read_card`s, the card's original text is returned as-is, followed by a note describing which attachments there are; images and PDF pages are given to the model as images immediately after the tool result (the tool result itself can only be text, so images go in a following “program supplement” message, within the same reply turn). A PDF is given 4 pages at a time, and one card read gives at most 6 images; to see later pages use the `pages` parameter
  - Recordings and videos can only be played on the card page; the assistant cannot see their content
  - For an attached SVG file, when the assistant `read_card`s it receives its source code (the model does not accept SVG as an image); to see how it looks when rendered, use `render_article` to produce an image
- Articles: any card can be laid out into the article template to see how it looks when published, and produced as a long image for publishing. The card's Markdown (or HTML) is the only source; layout only reads it and never writes back
  - **Layout has only one piece of code**: `ArticleBuild.page()` in `plugin/tool/article/ui/build.js`. The preview in the card, the assistant's image-production tool, and command-line image production all use it and the same template, so all three are the same page
  - **Template**: the built-in ones are `article/template.html` and `article.css`, with a 540-pixel-wide text column, rendered at 2x, so the long image is 1080 pixels wide; the title is taken from the first `# ` heading in the body. When the cards “文章模板/template.html” and “文章模板/article.css” exist, those in the cards are used; deleting the cards returns to the built-ins. The template has one each of `{{style}}` and `{{body}}`, and two of `{{title}}`; if that is not satisfied it falls back to the built-in template and says so
  - **SVG**: `<svg>…</svg>` written directly in the body, code blocks marked as svg, and .svg files attached to the card are all drawn as images. Scripts and event attributes in the images are removed before rendering, and `foreignObject` is not accepted. `<svg>` appearing in code blocks of other languages remains code as before. The same applies in the card's original-text view and the assistant's replies
  - **Preview**: the “Preview” button while reading a card; tap “Original text” again to return to the body. Opening a card always shows the original text; when the card is changed, the preview re-lays out accordingly
  - **Image production**: `ArticleBuilder` packs the library, layout script, template, styles (with formula fonts embedded), and the manuscript together with images into a self-contained page (`article/builder.html`), and hands it to `harness/render-article.sh` on the computer, which draws it using Chrome's command-line headless mode. Only Chrome or Chromium is needed on the computer. The image is saved at `~/reduction-agents/articles/<card name>.png`, alongside the page used to draw it
  - **The assistant's `render_article` tool**: `card` specifies the card, an image is produced in a few seconds, and the image is shown to the assistant with the tool result (for a long image, the beginning); `action=template` writes the built-in template into those two cards, without overwriting existing ones. To change the layout, the assistant uses `patch_cards` to modify these two cards and then produces the image again. This tool is available only when connected to the computer
  - **Command line**: `node dev/build/article/render.mjs 稿子.md -o 长图.png [--media 附件目录] [--html 页面.html] [--template 模板 --style 样式]`, using the same page and the same script. The same manuscript rendered twice produces byte-identical output
- Tool results are not truncated: when any tool's result exceeds 6000 characters, the program splits it into pieces by line, stores the whole thing, gives the assistant the first piece, and notes at the end “long result N, total X characters, split into Y pieces”. The assistant uses `read_more` to fetch the rest: `piece` by piece number (can write 2-4), or `find` by keywords to fetch pieces containing all of them at once; at most two pieces' worth are given at a time, and pieces not fully given are named. The most recent 12 long results are stored, cleared after the app restarts
  - Tools themselves no longer truncate: reading cards, searching cards (full text of each hit, each line), staff progress and results, task cards and results in the task archive, and web search are all full text
  - `run-agent.sh status` on the computer returns the complete execution record and result file
- Card search: the assistant's `search_cards` tool searches the body of all cards by keyword and returns the card name, the original text of matching lines, the line number, and the containing section (the nearest heading). Multiple keywords are separated by spaces; by default a line must contain all of them to match, and `match=any` means any one of them; `folder` searches only a certain folder and its subfolders; case-insensitive; cards whose name contains a keyword are listed on a separate line
- How legacy executor progress reaches the ledger. `harness/run-agent.sh status` returns status, events, the result file and images. `AgentHarness.parse` reads the output into `Progress`. `AgentRunMonitor` checks every 15 seconds on Android and every 5 seconds on desktop to record progress, receipts and attachments. The Assistant retrieves Chief deliveries through `delegate_task`.
  - The legacy executor collects images from `~/.reduction-result/`. The final receipt and images stay with the task for later review.
- The Tasks page shows execution records, deliverables, and the original text of historical tasks. The host monitors unfinished legacy runs and preserves their receipts.
- Card folders: each “/” in a name is one folder level, with no limit on levels, for example “产品/开发排期/紧急项”; the card page draws it as a tree by level, indenting level by level, a folder shows how many cards it contains in total, and each level can be collapsed separately. When a card is opened, it appears below the “Read aloud / Cards” line, and this line does not move: the path follows “Cards” on the same line (“Cards › All › 产品 › 开发排期 › 紧急项”). The two tabs only switch pages and do not change the state of each page: tapping “Read aloud” goes to the conversation, the card stays open, and tapping “Cards” returns to it. To return to the list tap “All” in the path; tapping a folder returns to the list and expands it. When the path is too long you can scroll horizontally, and by default the end is shown. There is only one input box, shared below both pages: half-typed text, images waiting to be sent, and ongoing recording are all kept when switching pages, opening or closing a card, or reading aloud; when editing a card it gives up its place. Opening a card shows the body first; tapping the body enters editing. Buttons such as lock, copy all, and edit are below the path line.
- Refactor progress: at the top of the card page (the right column in desktop split view) there is a “重构进度” card listing the numbers, types (code change, read-only analysis, acceptance, release), titles, and elapsed time of running staff and Codex tasks; refreshed every second, tasks disappear when they end. Release tasks show the version and current step here.
- Images and recordings in cards: when editing a card tap “Add image or recording” and choose one from the phone or computer; images are scaled to a long side of 1600 pixels. In the card body it is a line `![说明](media:编号)`; when reading, images display directly and recordings can be played. Images and recordings no longer referenced by any card are cleared. The assistant cannot see their content and preserves this line as-is when editing a card
- Floating card: on the card reading page tap “Float”; after leaving the app this card floats above other apps. Normally it is a small bar showing the card name; tap it to expand the body, drag it anywhere, and tap “×” to collapse it; when the card content changes it follows. You need to allow “Display over other apps” in the system settings first; the app takes you to that page
- Consistent loudness: every read-aloud segment and “好的” are normalized to the same loudness before playback; “好的” is synthesized once with the current read-aloud voice and kept on the phone, and when there is no network the copy bundled with the app is used
- Battery alert: when the phone or a connected Bluetooth headset's battery drops to 20%, the assistant reminds you after answering; it reminds again only after charging and dropping again. It does not remind when the headset does not report battery
- Input cleaning: the assistant first removes filler words, merges repetitions, and joins fragmented sentences, then determines the intent; if there is a part it does not understand, it restates its overall understanding and asks once
- Never silent: if a request after a question fails to send, it automatically resends, three times in total; on the first resend it says “网络不太好，正在重试”; if all three fail it says “网络不通，没能回答，请稍后再说一遍”. There is also a sentence each for not hearing clearly, an error, and the microphone failing to open. These sentences are prepared in advance and can play without a network: synthesized with the current voice and kept on the phone, and when synthesis fails, the recording bundled with the app is used
- Recording cue: when the microphone opens, a faint, slowly undulating chord starts (a C 6/9 chord, weighted toward the low-mid range: C3 and G3 as the base, C4, E4, and G4 as the main body, D5 and A5 only for a touch of brightness; stereo, each note formed by two strings with a very small difference stacked left and right, slowly wandering between the two ears; a loudness peak travels from low to high every four seconds), and while it continues it means the microphone is still recording, and when recording stops it stops by itself; each time the microphone closes, “好的” is played (whether you finished speaking, no one spoke, it was cancelled, or an error occurred)
- To-dos and plans: underneath is a memo plugin (`feature/memo`); to-dos and times are stored only there, and both the interface and the assistant read and write only through it
  - When the user says something is a to-do, it is registered as a to-do through the assistant's only `todo` tool; those with dates fall into the timeline, and relative dates (“tomorrow”, “three days later”) are resolved into concrete dates at write time based on today's date
  - To-dos without a time hang at the top; when the user first speaks on a given day, the assistant mentions them once and asks the user to add a date
  - The review card “计划” is written by the program from the plugin, split into today, future, and no date; the date can be left blank, in which case it is `empty` in the program: the program treats it as happening tomorrow and reminds once every morning, with the reminder “这些没有标记时间，你要补齐吗？”, until a date is filled in. The meaning of `empty` exists only at the program layer; it is not in the assistant's prompt or tool descriptions; each entry shows content, time, and status; tap once to complete, tap again to reopen. Completed items are only removed from the reminder; the record is kept
  - To-dos are accurate to the day; besides the date there is a nullable time period: morning, forenoon, afternoon, evening. If not filled, it is that day; there is no clock time behind the period. If the user says a specific time, it is written in the to-do content
  - Reminders use the system alarm, once every day at 9 a.m., saying only today's matters: those due today, and those overdue and incomplete (once a day, until completed or rescheduled)
  - Exact alarms and notifications are both special/runtime permissions. Whichever is missing, the top of the card directly states the degraded situation (possible delays, no pop-ups, no guaranteed reminders after being killed) and provides an entry point to grant authorization, without promising what cannot be done
- Streaming read-aloud: the first segment is cut at the first comma and synthesized first, then split by sentence, with a single segment of at most 200 characters, and subsequent segments pre-synthesized during playback
- Hands-free mode:
  - Foreground service + persistent notification
  - The phone microphone continuously listens for “Hi Reduction”
  - After waking, recording starts automatically, and ends when you say “完毕” or tap “End”; recording has no time limit
  - The microphone is opened only by the wake word or by pressing once on the headset: after the answer finishes, after not hearing clearly, or after cancellation, all return to waiting for the wake word
  - The notification bar can stop listening
  - When enabled, a system “ignore battery optimizations” authorization pops up; after allowing, it will not be put to sleep by the system even when the screen is locked
  - When the microphone is taken back by the system (the service is restarted in the background or occupied by another app), the notification bar shows “麦克风被系统收回，点此恢复监听”, and returning to the app restores it

Cards are organized in the background as usual. When the user wants to review a piece of content, the assistant opens the corresponding card with `open_card`, and card links in replies can also open it directly. Drafts are kept while editing; after saving or leaving editing, it can be opened again from the reply.

## Installation

1. Transfer `Reduction-v1.0.126.apk` to the phone.
2. Allow installing unknown apps and tap the APK to install.
3. On first launch, enter the DeepSeek API Key, choose the model `deepseek-flash`, choose a voice, and allow microphone permission.

The APK is about 38 MB, contains only `arm64-v8a`, and is suitable for modern Android phones. Minimum Android 8.0 (API 26).

## How to use hands-free mode

1. Settings → turn on “Hands-free mode (experimental)” → Save.
2. The system requests notification permission; allow it.
3. The notification bar shows “正在监听‘Hi Reduction’”.
4. Say “Hi Reduction”, and after hearing the musical tone speak directly.
5. Say “完毕” or tap “End” to finish; it then automatically recognizes and answers.
6. After answering it automatically returns to wake-word listening; to continue speaking, first say “Hi Reduction”. Saying “Hi Reduction” while the answer is playing interrupts it and starts a new turn.
7. “Stop listening” in the notification bar turns off the persistent listening, and the corresponding switch in Settings is also turned off.

Background policies on domestic systems are generally aggressive and need configuration (taking Honor MagicOS as an example):

- Settings → Apps → App launch management → Reduction → turn off automatic management → allow auto-launch, associated launch, and background activity
- Settings → Battery → Power consumption management → allow high power consumption in the background / no restrictions
- Lock the app in recent tasks and turn off power-saving mode

Otherwise the system may kill the persistent service when the screen is locked or after a while.

### Floating-pet interaction regression

Outside Reduction, the idle pet parks at the usable right edge with about 38% visible, clear of system gestures and the bottom navigation buttons. Hold the pet or pull it out from the edge. Slide to Voice or Screenshot, hold steady until the target is selected, then release. Releasing outside the targets dismisses the menu. In the app, the pet docks at the current header logo and returns to the right edge area on exit.

On Linux or WSL, build `:platform:android:assembleDebug` and `:platform:android:assembleDebugAndroidTest`, then run `node dev/checks/integration/pairing/paired-media-sync.mjs --pet-ui`. A disposable API 35 emulator checks right docking, bottom navigation clearance, the leftward pull, flight reversal, four known pixels in a system-approved screenshot, synthetic microphone input, cancellation and offline sending. The test uses the Android SDK, JDK, Pillow and HTTP/2-capable curl.

Run `node dev/checks/integration/pairing/paired-media-sync.mjs --pet-audio` for the microphone check alone. On WSLg, a PulseAudio initialization error and identical noise levels for both injected tones can indicate that the emulator could not load `libpulse.so.0` and its dependencies or reach `PULSE_SERVER`. This test keeps the physical microphone disabled.

When recording starts, a lit ring and recording indicator appear. Tap the pet to stop and send the transcription, or tap Cancel recording above it to discard the take. A visible activity starts a microphone foreground service for that recording. The notification offers cancellation and disappears when capture ends. Diagnostics include aggregate PCM sample count and peak. [Android microphone foreground services](https://developer.android.com/develop/background-work/services/fgs/service-types#microphone) · [Android audio input sharing](https://developer.android.com/media/platform/sharing-audio-input)

On Linux, use a dedicated read-only Android 15 AVD with audio hardware enabled, the host microphone disabled, and a token-authenticated localhost gRPC port. Install the debug build, grant overlay and microphone permissions, set a fixture API key, turn off wake-word listening and disconnect the emulator from the network.

```sh
python3 dev/checks/platform/android/pet-microphone.py --adb "$ANDROID_SDK_ROOT/platform-tools/adb" --serial "$TEST_EMULATOR" --grpc-port "$TEST_GRPC_PORT" --check-send-offline
```

The test checks Android's silencing flag, streams two synthetic tones at different amplitudes, reads the app's sample statistics, and checks release after cancellation and offline send. The desktop browser suite, `node dev/checks/platform/windows/chief-dag.cjs --browser`, covers four-way docking, tab merging, independent scrolling, drag cancellation and restore after reload.

## TTS continuous playback

## Markdown and math

- Assistant replies are rendered as Markdown, supporting headings, lists, code blocks, tables, and links.
- Bare URLs are displayed as domain/short-path links, with the full URL placed in href/title, not shown directly.
- Mathematical formulas are rendered with KaTeX, supporting `$...$`, `$$...$$`, `\(...\)`, `\[...\]`.
- TTS first strips Markdown markup, code blocks, math blocks, and URLs, then reads the plain text.
- UI preview and simulated tests: `dev/checks/plugin/standard/ui/README.en.md`.

## Known limitations

- Interruption during playback is enabled only when headphone/Bluetooth headphone output is detected; when playing through the phone speaker the wake word is paused to avoid TTS triggering itself; you can tap the microphone or use the headset to interrupt.
- After interruption detection triggers, the current answer may have displayed only a part; this is expected behavior.
- After speech ends, the latest scrolling ASR result is used to send to the LLM; manual “End” adds one final full-segment ASR. Scrolling ASR repeatedly recognizes the growing whole audio, so traffic/cost is higher than with a streaming interface.
- When “完毕” was not said, it finishes on manual “End”; recording does not end by itself due to duration.
- The wake word uses the **phone microphone** persistently; after turning on “Headset microphone (experimental)” in Settings, recordings after waking will try to use the Bluetooth headset SCO, and fall back to the phone microphone on failure.
- Bluetooth headset microphone requires granting the “Nearby devices/Bluetooth” permission; SCO behavior may differ across Honor/headset combinations.
- Ordinary apps cannot do system-level lock-screen hotwords; if the app process is killed by the system, waking stops working.
- Honor MagicOS's background policy is relatively aggressive; you must whitelist the battery, and it may still need tuning on a real device.
- Wake-word accuracy is affected by distance, noise, and accent; for false wakes you can turn off hands-free mode in Settings.
- DeepSeek ASR is not a streaming interface and cannot return word-by-word results; here it uses full-segment recognition scrolling at 1-second intervals.
- DeepSeek TTS has only two voices, `stella` and `tide`.
- Web search and calculator are on by default; search incurs extra DeepSeek Search API costs.
- The audio cache is stored in the app cache directory; the system may clear it when space is low.
- Role-model API keys are encrypted in the personal library and synchronized to paired devices; use a separate low-quota key.
- SSH uses public-key login and pins a verified SHA256 fingerprint for each host and port. Existing global pins migrate after a successful key match. Pair new hosts or rotated keys explicitly in the computer panel.
- PC commands are raw shell by default and require a second click to confirm; auto-update only listens while connected to the computer.
- opencode writes currently use task-level confirmation; strict per-tool approval also needs opencode permission client support.

## Computer connection

The phone connects to your own computer over SSH: dispatching staff and sending back logs and recordings all go over this connection.

1. Run OpenSSH Server on the computer. When the phone and computer are not on the same network, solve reachability yourself: intranet penetration, reverse tunnels, or networking tools are all fine.
2. In the app, tap the computer icon in the top-right corner, “Copy public key”, and add the public key to `~/.ssh/authorized_keys` on the computer.
3. Enter the host, port and SSH user. Obtain the SHA256 host-key fingerprint from the server console or administrator, enter it and choose “Verify fingerprint and pair”. The phone saves the pin after successful verification.

### Start an internal build from the phone

Run `bash dev/release/release.sh internal` from the Reduction source checkout on the development computer. The app does not expose a build action or store a default development checkout path; it manages its own internal working directory for everyday tasks.

### Windows Codex host entry

`develop_reduction` calls the Windows Codex (`codex.exe`) on the computer through `dev/maintenance/session/develop.py`, using the Windows account's existing login and configuration, without copying credentials.

- Prerequisites: Windows Codex has logged in at least once; `codex.exe login status` does not show `Not logged in`.
- The source copy is placed at `/mnt/c/Users/Public/reduction-development`, readable and writable from both the Windows and Linux sides; paths submitted to Codex are converted with `wslpath -w`.
- Each task leaves behind `task.txt`, `events.jsonl`, `result.txt`, `change.patch`, and `meta.json`; the returned JSON distinguishes `ok`, `started`, `completed`, `session`, and `changed`, and it is considered done only when a completion event is received.

## Code structure

Platform entry points compose shared modules through public interfaces. Contracts, lifecycle behavior and implementations have separate production owners. [Workflow and code layering diagram](../overview/interaction-states-simple.html#role-architecture-en) · [Role responsibilities and review principles](../plugin/skill/agent-principles.en.md)

```text
platform/android/src/       Android composition, UI bridges, hands-free voice and devices
platform/windows/src/       Desktop HTTP, processes, windows and local execution
runtime/api/src/            Messages, tools, model sessions and host ports
runtime/assembly/src/       ChatSession, model routing and tool-lifetime composition
runtime/lifecycle/src/      Shared ModelLoop, tool-call accumulation and validation
plugin/model/adapters/src/  Provider requests, streams and private continuation
plugin/standard/chat/src/   Conversation, history and SystemPrompt
plugin/standard/cards/src/  CardRepository, body editing and card tools
plugin/standard/tasks/src/  To-do cards, reminders and storage
plugin/standard/voice/src/  Voice interfaces, cues, loudness and speech segmentation
plugin/standard/settings/src/ Settings transactions, role profiles and appearance
plugin/harness/             Company and OpenCode orchestration and execution
plugin/tool/                Independent tool modules and capability declarations
data/storage/src/           Personal-library transactions and entities
data/files/src/             File replacement, WAV and original-file primitives
data/sync/src/              Paired exchange, merging and model-settings sync
logging/                   Diagnostics, auditing and correlation
```

Frontend sources belong to each standard plugin’s `ui` directory, with the shared shell under `plugin/standard/ui`. `assembleWebAssets` follows the [asset manifest](../../dev/build/web-layout.json) to create `build/generated/webAssets`. The paths below are relative to that generated directory: packaged URLs, not source ownership.

```text
js/app.js                       Native 事件入口与 DOM 事件绑定
js/core/bridge.js, state.js
js/features/chat/chat.js, history-store.js   显示对话；历史和请求都在 App 里
js/features/cards/cards.js       卡片页：名称列表、整页阅读与编辑
js/features/voice/voice.js      渲染 onVoiceState；按住说话
js/features/settings/settings.js, settings-store.js
js/features/pc/pc.js
js/ui/ui.js, splash.js（启动动画落进图标框）
```

Bridging protocol for hands-free voice:

| Direction | Name | Meaning |
| --- | --- | --- |
| App → JS | `onVoiceState(state)` | State change: `IDLE` `PREPARING` `LISTENING` `TURN_ACK` `REPLYING` |
| App → JS | `onVoicePartial(text)` | Real-time captions while listening |
| App → JS | `onReplyBegin(id, text)` | A new question-and-answer has started (spoken or typed); the interface draws the user bubble and a reply placeholder |
| JS → App | `submitText(text)` | Submit the text obtained by typing or push-to-talk |
| App → JS | `onChatAborted(id)` | Reply interrupted by the wake word |
| JS → App | `voiceFinish()` / `voiceCancel()` | Finish this turn / exit hands-free conversation |
| JS → App | `voiceState()` | Read the current state when the page loads |
| JS → App | `speak(id, text)` / `stopSpeaking()` | Read a message aloud / stop reading aloud |

Key constraints:

- The voice state exists only in `VoiceMachine`, as a pure function; each transition is one line in the log: `Voice state + event -> new state [things to do]`. JS does not time, queue, or decide transitions.
- The conversation core does not depend on the interface: waking, recording, requests, and read-aloud all live in `AppCore` and keep working when the screen is off or the interface is reclaimed; when the interface returns it reads the current state and history.
- All sounds (cue tones, the musical tone during recording, read-aloud) are queued into `AudioQueue` and written to the same output stream: first in, first out, and the first sample of the next segment immediately follows the last sample of the previous one. There is no second player.
- Operations that would interrupt sound output (a Bluetooth headset switching between music mode and call mode) happen only before the musical tone starts and after “好的” finishes playing, never while any sound is playing.
- `VoiceMachineTest` checks each transition one by one, and verifies with arbitrary event orders: every recording that starts ends with exactly one “好的”, and when idle it is always listening for the wake word.
- Reply text is sent by the app to both the interface and read-aloud at the same time; JS does not participate in sentence splitting for read-aloud.
- The app reads the whole reply aloud and displays it on screen. The assistant writes evidence into cards for later reading. The tool's `summary` parameter supplies the activity line shown in the interface. `plugin/standard/chat/src/prompt/SystemPrompt.kt` assembles the system prompt. `SystemPromptTest` verifies the prompt used in conversation, upgrade compatibility and current tool exposure.
- Shared contracts, lifecycle code and model adapters do not depend on hosts or role-specific business implementations. Platforms compose their public APIs. Model sessions retain private provider continuation and are closed by their owner.
- The Linux and WSL launchers run staff through `assets/harness/run-agent.sh` with Bubblewrap and Python 3. Use `python3 dev/checks/dev/fixtures/harness/directories.py` to check directory grants. The native Windows launcher starts Codex through `WindowsAgentLauncher`. See the Windows staff sections below for configuration and working-directory checks.
- `content: null` in SSE does not become the string `"null"`.
- Tool parameters accept only string fragments; missing id/name fails directly.
- The protocol layer does not pass `JSONObject` to the business layer.
- `AssetUpdater` installs an interface asset pack when its `assetsMinVersionCode` matches the app’s bridge version. The current build uses the app’s own `versionCode` as its bridge version.
- Settings upgrades automatically migrate from old versions and will not lose the API Key.

Tests:

```bash
./gradlew testReleaseUnitTest                          # Kotlin 单测
node dev/checks/plugin/standard/ui/run.js                     # 前端截图 + 免按住状态渲染检查
node dev/checks/plugin/standard/ui/refactor-check.mjs         # 输入框常驻、草稿、重构进度卡
```

### Android and Windows release channels

On the release computer, run `dev/release/install-internal-trigger.ps1` in Windows PowerShell. While the release host’s WSL user service is running, its systemd timer checks the local development sources on `main` every five minutes, including uncommitted project changes. Identical sources reuse a successful build. The private APK and ZIP appear under `~/.local/state/reduction/channels/internal/` in WSL after the Android, desktop, shared and Windows package checks pass. See `latest.json` for the latest successful candidate. Pass `-Remove` to the installer to remove the trigger.

Follow the [standard testing and release workflow](release-workflow.md) through the existing `dev/release/release.sh` stage entry points. Run `bash dev/release/release.sh status` in WSL to view local release records. Configure the toolchain, signing identity and update host using `dev/local/local.env.example`. After `internal` returns a successful candidate, run `bash dev/release/release.sh prepare beta X.Y.Z --candidate CANDIDATE_SHA256`, replacing both placeholders with the intended version and full candidate digest. Use `stable` only when that channel was explicitly requested.

Run `bash dev/release/release.sh promote beta X.Y.Z --candidate CANDIDATE_SHA256` with the same channel, version and full candidate digest used during preparation. A confirmation on the signed-in Windows user's desktop displays the destination, version, source snapshot and both package digests. Each decision applies to that candidate and channel. Beta uses `beta/manifest.json`. Production uses the existing manifest URL. Upload verification covers both packages before the shared channel manifest switches. The publisher then reads back the files and verifies their digests. A matching `verified.json` records completed publication; report local installation separately.

The local Linux backend is managed by the user service `reduction-desktop.service`. Use `systemctl --user status reduction-desktop.service` to check its status. After the desktop package is updated, run `systemctl --user restart reduction-desktop.service` at the end of the current conversation and background tasks to load the new version.

Rerun the same promotion command to finish an interrupted upload or readback. It loads the sealed files. A completed cutover resumes readback. A new attempt to write the channel needs a fresh desktop confirmation. If the baseline or candidate changes, the operation stops. Use `dev/release/publish.sh resume` to finish a legacy Android transaction whose manifest has already switched.

Large APKs are verified in ranges. Resume reuses complete ranges and verifies the SHA-256 of the assembled file. Set `REDUCTION_UPDATE_VERIFY_PUBLIC=1` to check immutable downloads using ordinary public HTTPS routing. Uploads and manifest checks retain their configured route.

Unit tests cover SSE null, tool-call fragmentation, the tool loop, message serialization, the calculator, end-word detection, read-aloud text cleaning, read-aloud sentence splitting, cue-tone guarantees, tool summaries, recording retention, and more.

## Desktop

Android and desktop share production modules through Gradle dependencies, including `:runtime:assembly` and the standard plugins. Each module compiles its own sources. Loudness, speech segmentation and voice interfaces belong to `:plugin:standard:voice`; WAV/file primitives belong to `:data`. Run `./gradlew :plugin:standard:voice:test :data:test` for those checks. The desktop service listens only on `127.0.0.1` and serves the shared pages through the pet panel; `http://localhost:8780` opens the same interface in a browser.

```bash
bash platform/windows/install.sh    # Prepare CARD, build/start the Linux/WSL user service, and install audio tools and readers
bash dev/maintenance/start-wsl.sh          # Rebuild and restart the user service on port 8780
bash dev/maintenance/start-wsl.sh 8799     # Build and run the specified port in this terminal
```

For native Windows, build the packaged ZIP and run `install-package.ps1` from its extracted directory. See the [Windows build and installation steps](../plugin/harness/harness.md#从原生-windows-构建桌面版).

- **Desktop pet**: after logging into Windows, a small black hole appears in the bottom-right corner of the desktop, with the three circles from the icon in the middle, always on top. The screen behind it is really bent: the closer to it, the more the background is warped and dragged around it in a circle. When idle it breathes, occasionally blinks, and its two wings occasionally circle around the middle; when listening to you it opens its wings and glows, when thinking the wings circle and the background twists tighter, and when speaking the middle pulses with the voice; when the service is not up it is asleep.
  - **Hold Space to talk**; release to send, in any window, without moving the mouse onto it or opening any window. After release, the reply box above its head shows “Recognizing…”, the sentence it heard, and the answer in sequence; the answer also comes out of the speaker at the same time. A light tap of Space is still a normal space: releasing in less than 0.35 seconds, or pressing another key before releasing Space, passes it to the current window as-is; pressing it with Ctrl, Alt, Shift, or Win does not intercept it. “Hold Space to talk” in the right-click menu can turn this off.
  - **Hold Ctrl+Space for the voice input method**: what you say is organized into written text (smoothing word order, removing spoken-language fillers and repetitions, adding punctuation, without answering the questions in it), put on the clipboard, and displayed in the reply box at the same time, with the “Copy” button showing “Copied”. It does not type into any window: where to paste is decided by the user with Ctrl+V; after editing in the reply box and tapping “Copy” again, the clipboard contains the edited version. It does not enter the conversation and has no history, cards, or tools. A light tap of Ctrl+Space is still the original shortcut.
  - **The reply box** is a small card above the desktop pet's head: the text can be selected and edited, “Copy” copies the full text with one tap, the size flexes with the content, and you can drag the bottom-right corner to resize it. It does not steal the keyboard when it appears; it does not disappear by itself when the mouse rests on it, while editing, or after the content has been changed; tap × to close it.
  - **Shortcuts are written in one configuration file**: `%LOCALAPPDATA%\Reduction\keys.txt`, one `action = key` per line; leaving the right side empty means no shortcut; the right-click menu “Shortcuts…” opens it with Notepad, and it takes effect immediately after saving; lines it cannot understand are pointed out in the reply box. There are five actions: `talk` (hold to talk), `dictate` (hold to dictate), `panel` (toggle the panel), `close` (collapse the frontmost panel or reply box, effective only when they are frontmost; otherwise the key works as usual), `quiet` (stop read-aloud). The defaults are Space, Ctrl+Space, Ctrl+Shift+Space, Esc, and `quiet` has no key. There is also `full` (toggle the panel between full screen and card size, default F11, effective only when the panel is frontmost).
  - **Click the black circle itself** to pop up the panel (conversation, cards, settings), and click again to collapse. The refracted image around it does not trigger clicks. The panel is a card beside the desktop pet: no title bar or border, rounded corners, and it does not take up the taskbar. The default is 520×720; hold any edge or corner and drag to resize; the changed size is remembered in `%LOCALAPPDATA%\Reduction\panel-size.txt` and used next time, with a minimum of 340×420. The button in the top-right corner or F11 makes it fill the screen (leaving the taskbar), and pressing again returns to card size; when full screen, pressing Esc first returns to the card. It has no drag bar of its own: drag the pet and it follows; when full screen it does not follow. The page is drawn by WebView2 (the web engine built into Windows) in the desktop pet's own window, without launching a browser; collapsing just hides it, and reopening is instant. Links in cards open in the system default browser. `dev/release/build-windows-package.ps1` verifies the WebView2 SDK against `platform/windows/webview2-sdk.lock` and packages its runtime libraries with the compiled desktop pet.
  - Drag it anywhere and it stays there; the position is remembered; the right-click menu has options (make it quiet, hold a key to talk, shortcuts…, collapse the desktop pet).
- **Staff directory permissions** are stored long-term in the settings of the current endpoint. They take effect starting from new tasks. You can set “read-only” or “read-write” for multiple roots, and more specific subdirectory rules take precedence. In desktop settings, use the directory picker to add a subdirectory of an existing workspace and set its access level. [Save and restart test](../../dev/checks/platform/windows/directory-overrides.cjs) For read-only tasks and when the modification switch is off, authorized directories are read-only. The Linux and WSL runners enforce grants through directory mounts and check external Git worktree metadata. The native Windows command runner starts with minimal read access and applies the directory permissions bound to the task. Before starting the task, the host checks isolation using the same permission profile. [Role permissions](../plugin/tool/agent-tools.md)
- **The phone and computer share conversations, cards, and to-dos** (`data/sync`): each side keeps a copy and works offline on its own; while the phone is connected to the computer, the phone initiates the exchange—it sends its data to the service on the computer, the computer merges it and replies with the merged result, and the phone merges that. After a change on the phone side it exchanges about every 2.5 seconds, and once a minute otherwise; this is how changes on the computer reach the phone.
  - Conversations are merged by the number of each sentence, sorted by the time spoken; if one side clears, the other side clears too.
  - Cards are compared one by one, and the later change wins; deletions are propagated; the lock state follows the card; attachments retain their original IDs. Files larger than 6 MiB and up to 20 MiB use the paired peers’ `media-range-v1` protocol. Chunks of up to 512 KiB share the ordinary 6 MiB allowance per direction per round. Transfer resumes at the receiver’s durable offset. A complete file becomes visible after SHA-256 verification. Older peers can still exchange card text and small attachments. Program-written cards (“计划”, “任务账本”) are written separately and not transferred.
  - To-dos are compared one by one, and the later change wins; deletions are propagated; when both sides have emitted the same number, the computer's number prevails and the other one gets a new number. Reminder records belong to each device.
  - Complete Assistant, Chief and Staff model profiles and API credentials are encrypted in the personal library and synchronized over the paired channel. Conflicts select one complete role configuration. Computer connections, directory grants, separate voice credentials, CLI login caches and local encryption keys remain device-specific. [Shared model settings](../plugin/standard/settings/shared-model-settings.md)
- **Sound and microphone belong to the computer**: read-aloud comes out of the system speaker, and holding the microphone button records from the system default microphone, both directly connected to the audio system (`pacat`) by the service, not through a window. Inside WSL, these are Windows' default playback and recording devices.
- On first launch, enter the DeepSeek API Key in Settings; `DEEPSEEK_API_KEY` can supply a local runtime value. Current settings use encrypted records in `personal.sqlite3`. Legacy `~/.config/reduction/settings.json` is retained for explicit upgrades and rollback, not normal writes.
- Type a question, or hold the microphone button to speak and release to send.
- Cards, conversation history, and task records are stored in `~/.local/share/reduction/`, separate from those on the phone; Linux service logs are under `logs/desktop.log` in the data directory. Windows uses `logs/backend` and migrates only legacy log pairs whose startup record matches the current data and settings locations. Migrated logs stay in their data directory across launcher or runtime rollbacks. Linux installs optional audio tools and Office readers in `~/.local/lib/reduction` or `REDUCTION_TOOLS_DIR`. Explicit directory overrides persist for the user service.
- Staff run on the selected desktop backend. The native Windows backend uses a per-attempt Codex profile. Linux and WSL use `run-agent.sh`.
- Wake words, headset gestures, and floating cards are phone-only; the desktop does not provide them.

The bending is done by the graphics card: Windows hands the desktop image directly out of the graphics card (desktop duplication, excluding the desktop pet itself), and the desktop pet takes only the small area behind itself, reordering it with a pixel shader in a gravitational-lensing way. Background changes keep up within the same frame, and the desktop pet itself runs at 60 frames per second. The cost is that the desktop pet is not visible in screenshots or screen sharing. `ReductionPet.exe --snapshot file.png --pose thinking` draws it on a fake grid background and saves it as an image, for checking its appearance.

The Linux/WSL installer obtains audio tools from the system package sources and places them in `~/.local/lib/reduction/audio/`. `REDUCTION_TOOLS_DIR` or `REDUCTION_AUDIO_DIR` can select another location. The Windows installer manages program and data directories and shortcuts by channel, recording their locations in `installation.json` in the installation directory. Stable defaults to `%LOCALAPPDATA%/Reduction`, while internal and beta use `Reduction-internal` and `Reduction-beta`. The pet displays the panel through WebView2 and stores its local data at `PetDataDir`. When audio tools cannot be found, the window handles sound and recording.

There are only two channels between the page and the service: calls from the page to the service (`POST /bridge/<method>`, i.e. the calls the phone page makes to the app), and the event stream the service sends to the page (`GET /events`, including speech to play). Requests without the page-specific request header are rejected; other websites cannot command it.

`node dev/checks/platform/windows/run.mjs` takes the desktop through the whole flow with a fake model service: entering the Key, typing a question, read-aloud, tool calls, cards, hold-to-talk, and history still being there after a refresh; when audio tools are installed, it also goes through the system speaker and microphone (it will really play a very soft short sound). It costs nothing and needs no Key.

## Building from source

Requires JDK 17 and Android SDK (compileSdk 35, build-tools 35.0.0). Machine-specific things are written in `dev/local/local.env` (not in version control); fill it in according to `dev/local/local.env.example`:

```bash
cp dev/local/local.env.example dev/local/local.env     # 填 JAVA_HOME、ANDROID_HOME
./dev/build/build-android.sh         # dist/Reduction-v<版本>.apk
```

The runtime libraries and models for local speech are not in version control; fetch them once after cloning:

```bash
dev/build/models/fetch-models.sh       # 下载并核对 sha256，放到 App 需要的位置
```

For what is needed, where it comes from, and how to switch to other models, see [dev/build/models/README.en.md](../../dev/build/models/README.en.md). The wake word is `Hi Reduction`, and the end word is “完毕”.

Signing: generate a signing file yourself, and write the path and passwords into `dev/local/keystore.properties` (not in version control; the fields are `storeFile`, `storePassword`, `keyAlias`, `keyPassword`). Without this file, the build produces an unsigned package. Upgrade installations must always use the same signing file.

The IDE's local SDK configuration remains in `local.properties` at the repository root. Release versions are read from `dev/release/version.properties`; `gradlew` and `gradlew.bat` remain the root command entry points.

### Adding an interface skin

Add a directory under `plugin/skin/`; its name is the stable skin ID used across devices. Declare the skin's names, opaque colors and complete `controls` values in `skin.json`, and scope `skin.css` to its skin ID. See the [Letter Paper declaration](../../plugin/skin/letter-paper/skin.json) and [skin builder](../../dev/build/build-skins.mjs) for the declaration format.

Active skins follow the approved [form control visual contract](../plugin/skin/form-controls.en.md): `radius: 6`, `borderWidth: 1`, `borderStyle: "solid"` and `texture: "none"`, retaining existing bottom-composer corner exceptions. The builder rejects declarations that violate these structural values during generation; historical textures or border ranges are not current design choices. Optional `resources/` files are packaged under `skins/<ID>/`; skin CSS refers to them through `../skins/<ID>/`.

The current fallback is `letter-paper`; the release catalog also includes `minimal` and `classic`. A device without a selected skin retains its saved ID while showing the fallback, so installation can restore the user's selection.

## Next steps

- Persistent wake on the Bluetooth headset microphone
- Lower latency: TTS WebSocket streaming synthesis
- Wake-word false-wake/power tuning

### Phone sync through a public SSH relay

Android uses the SSH host, port and account in its computer settings. For native Windows deployments, the phone and desktop can both connect outbound to a public SSH relay. The existing sync protocol uses a dedicated SSH account with a fixed command. Both forwarding listeners bind to loopback. The desktop helper starts at sign-in and reconnects after network interruptions. Language and theme merge independently. Older clients continue exchanging history, cards and to-dos. See [public sync deployment](../../platform/windows/public-sync/README.md) for key verification, account restrictions and checks.

### Configuring the Windows staff model catalog

From an extracted Windows package for the same channel, run `./install-package.ps1 -InstallDir <existing-install-directory> -ModelCatalog <absolute-model-catalog-path>`. Use the model catalog JSON generated by your trusted Dot installation. The installer records the path in `installation.json` in that installation directory, and the launcher passes it to the Windows backend after activation. Rerunning the installer without this option preserves the saved path.

Verify that the staff can read the file and that its `models` array contains exactly one entry whose `slug` is `gpt-6.2-astra-dot`. The installer activates the backend with the saved setting. On the next dispatch, the staff validates the catalog and writes its path to the task profile as `model_catalog_json`.

### Checking the Windows staff preflight

In 1.0.122 the Windows launcher runs the preflight with the attempt’s working directory and permission profile before starting the staff process. Open `output-probe.log` in the directory for that attempt ID. The script checks host-file isolation and the declared tools. It creates and removes a probe file at each declared `result/` output path. An empty output list skips the output writes while the other checks still run. The write result covers only the paths tested. [Launcher](../../platform/windows/src/host/execution/WindowsAgentLauncher.kt) · [Probe script](../../platform/windows/resources/artifact-probe.ps1)

The launcher requires both exit code `0` and a line containing only `OUTPUT_PROBE_OK`. It reads the exit code from the process and keeps the process output in `output-probe.log`. For `OUTPUT_PROBE_DENIED`, check the attempt’s `blockReason` and dispatch error. Also consult the dispatch error after a timeout or a missing success marker. An empty log or an exit code alone leaves the write unverified. [Probe result markers](../../platform/windows/resources/artifact-probe.ps1#L50)

Older attempts used `workspace-check.json` and `workspace-check.log`. In that JSON, `cwd` is the historical working directory. `passed` means the probe created and removed a file there, `failed` means it failed to start or the check failed, and `skipped` means the check did not run for that attempt. Only a probe that exited has an `exitCode`. A missing record leaves the result unknown. Check the same attempt’s `prompt` for the marker the host appended after a successful preflight. A model-reported `BLOCKED` appears in `final-reply.md`. To establish that a particular write was denied, match the tool call with its error in that attempt’s `events`.
