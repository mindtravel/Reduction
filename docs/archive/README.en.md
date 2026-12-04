# Reduction developer documentation

Reduction is a portable voice assistant that helps people control more AI with less effort. You describe a goal by voice; the assistant coordinates models and task executors, organizes their results, and returns decisions that need your judgment.

## Plugin architecture

Hardware, models, Harnesses, tools, and Skills connect through their own interfaces. The host assembles them according to device capabilities, user settings, and permissions. Start with the [plugin protocol review](plugin/README.md).

- **Hardware** provides microphones, cameras, pen input, and other device capabilities. [Device extension API](runtime/loading/capability-packages.md)
- **Models** provide inference for Assistant, Chief, and Staff using shared messages, tool declarations, and response formats. [Model protocol](plugin/harness/model-harness-protocol.md)
- **Harnesses** organize model and tool calls, task handoff, execution, and recovery. [Execution and acceptance](plugin/harness/harness.md) · [Stage inputs and permissions](plugin/harness/harness-loop-contract.md)
- **Tools** declare operations available to the model; the host validates arguments and authorization before execution. [Roles and tools](plugin/tool/agent-tools.md)
- **Skills** are reusable instructions for particular work. [Resource assembly](plugin/harness/harness.md#阶段一资源和状态) · [Skill sources](../../plugin/skill)

Declarations, installation, activation, and updates follow the rules of each interface. [Capability packages](runtime/loading/capability-packages.md) · [Architecture](overview/architecture.md)

## System architecture

### Multi-agent architecture — Agent Company

Assistant understands the user's goal and coordinates workspaces. Chief plans, schedules, and verifies delivery. Staff executes assigned work and returns results with evidence. Each handoff carries the necessary context, permissions, and acceptance criteria. [Role responsibilities](plugin/skill/agent-principles.md) · [Work orders](overview/agent-workflow.md) · [Workspaces](platform/windows/chief/workspace-chief.md)

### File management — the CARD protocol

CARD organizes text, tables, PDFs, images, and audiovisual originals through a shared document body and attachment references. It supports reading, editing, annotation, and public delivery. For example, attach a paper, circle a passage while asking a question, and export the resulting work. [Body and components](plugin/standard/cards/format/html-components.md) · [Attachments and export](../../plugin/standard/cards/format/routes.md) · [Reading and rendering](../../plugin/standard/cards/format/renderer.md)

Saving, moving, and recovering cards uses stable identities and commit receipts from the personal library. [Card management](data/storage/card-management.md)

### Data and synchronization

The personal library stores cards, conversations, tasks, suggestions, originals, and synchronizable settings with transactions and versions. Paired devices exchange this data. Local credentials, hardware choices, and execution grants remain under the relevant device's control. [Synchronization and saving](overview/architecture.md#个人库同步与卡片保存) · [Identity, versions, and receipts](data/storage/card-management.md#身份版本和回执) · [Data model](../../data/src/storage/library/PersonalTypes.kt)

## Supported platforms and devices

### Platforms

- **Android** provides mobile voice interaction, card reading and editing, and phone system capabilities. [Development](dev/DEVELOPMENT.md) · [Updates](platform/android/update.md)
- **Windows** provides the native desktop interface, companion pet, and workspace execution. [Build and run](plugin/harness/harness.md#从原生-windows-构建桌面版) · [Programming sessions](platform/windows/programming-sessions.md)
- **Linux / WSL** runs the desktop backend and Linux execution environment; its page can open in a browser. [Runtime](plugin/harness/harness.md) · [Launcher](../../dev/maintenance/start-wsl.sh)

### External hardware and interaction

- **Microphones and lavalier microphones (Android, Windows).** Select the device input, wired microphone, or USB receiver; recorded speech is then passed to the assistant. [Android microphones](platform/android/microphone-routing.md) · [Windows microphones](platform/windows/microphone.md)
- **Headset buttons and gestures (Android).** Start and stop recording through the play/pause button or assistant gesture, including interruption during spoken replies. [Headset interaction](dev/DEVELOPMENT.md#功能) · [Voice interaction](dev/DEVELOPMENT.md#交互)
- **Cameras and gaze input (Windows).** Select a camera, preview it, and calibrate before tracking gaze. [Camera and gaze API](runtime/loading/capability-packages.md)
- **Pen tablets and spoken annotation (Windows).** Mark screen content and ask a question; confirm the annotated image and audio before submission. Tablet buttons can start capture, and M6 supports optional pen-down activation. [Pen annotation](platform/windows/pen-annotation.md)
- **Keyboard shortcuts (Windows).** Start a conversation or dictation, open the panel, and stop speech. [Desktop shortcuts](dev/DEVELOPMENT.md#电脑端)

### Device connections

Pair phones and computers to synchronize personal data and collaborate within granted scopes. The connection documents explain accounts, host identity, connection codes, permissions, and revocation. [Account and computer](services/account/account-computer.md) · [Phone pairing](overview/device-pairing.md)

## Development guides

Start with build and runtime instructions, then follow the relevant module's design, source, and regression checks. [Development](dev/DEVELOPMENT.md) · [Historical handoff · 2026-11-18](dev/maintenance/HANDOFF.md)

### Workflow review

State diagrams describe success, failure, and retry before linking to implementation and observed evidence. [All workflows](overview/README.md) · [CARD diagrams](overview/card-lifecycle.md) · [CARD review evidence](dev/verification/card-state-review.md)

### Reading on the web

With Node.js 20 or later, run these commands from the repository root. Open the printed address, choose a document in the sidebar, and use the page outline for sections.

```sh
npm --prefix dev/docs-site ci
npm --prefix dev/docs-site run start
```

Edit the repository Markdown and Mermaid sources, not generated files. Rebuild with `npm --prefix dev/docs-site run build`. The language menu preserves the document identity. Translation notices distinguish reviewed, outdated, and missing English text.

### Checking documentation

Install browser test dependencies and run the site tests. The runner uses an installed Chrome or Edge; `npm ci` installs the driver, not the browser. For another executable location, set `CHROME_PATH` or `REDUCTION_TEST_BROWSER` (for example, `CHROME_PATH=/usr/bin/chromium npm --prefix dev/docs-site test` on Linux). They check links and section anchors, both languages, and CARD diagram rendering on desktop and mobile. Wide mobile diagrams must scroll inside their own container.

```sh
npm --prefix dev/checks ci
npm --prefix dev/docs-site test
```

Run `node dev/checks/integration/chat-and-harness.mjs` from the root to compare implementation behavior with state diagrams. It requires a desktop distribution. [State-machine tests](../../dev/checks/support/model/README.md)

Large cards, exports, task I/O, and local audio have repeatable timing baselines. [Performance baseline](dev/verification/performance-baseline.md)

### Find documentation by source directory

| Source area | Starting points |
| --- | --- |
| `plugin/skill` | [Role responsibilities](plugin/skill/agent-principles.md) · [Capability packages](runtime/loading/capability-packages.md) · [Historical prompt samples · 2026-11-21](plugin/prompt/versions/README.md) |
| `plugin/tool`, `plugin/harness` | [Roles and tools](plugin/tool/agent-tools.md) · [Model protocol](plugin/harness/model-harness-protocol.md) · [Execution](plugin/harness/harness.md) · [Stage contracts](plugin/harness/harness-loop-contract.md) · [Known cases](plugin/harness/harness-loop-cases.md) |
| `plugin/standard/cards/format` | [CARD body and components](plugin/standard/cards/format/html-components.md) · [Rendering tests](../../plugin/standard/cards/format/renderer.md) |
| `data` | [Saving, moving, and recovering cards](data/storage/card-management.md) |
| `runtime/api`, `app/assembly`, `runtime/lifecycle` | [Model, session and module boundaries](plugin/model/model-harness-boundary.en.md) · [Assistant tool rounds](plugin/harness/harness-loop-contract.md#assistant-工具轮次状态机) · ChatSession](../app/assembly/src/chat/ChatSession.kt) · [Conversation tests](../../dev/checks/integration/application/test/kotlin/feature/chat/ui/ConversationHistoryTest.kt) · [Request capture](../../dev/checks/integration/application/assistant-card-round.mjs) · [When to ask users](overview/user-questions.md) |
| `plugin/standard/ui` | [Composer state](plugin/standard/chat/chat-composer.md) |
| `platform/windows` | [Workspace Chief](platform/windows/chief/workspace-chief.md) · [Card organization](platform/windows/chief/card-organizer-staff.md) · [Programming sessions](platform/windows/programming-sessions.md) |
| `services/account` | [Account and computer](services/account/account-computer.md) · [Pairing](overview/device-pairing.md) |

### Development and maintenance

- Before changing a workflow, read [engineering behavior contracts](overview/engineering-contracts.md) and [task handoffs](overview/agent-workflow.md).
- For tests, first locate the owning module with the [test layout convention](dev/checks/test-layout.md), then use [UI interaction contracts](dev/checks/ui-interaction-contracts.md), [operation evidence](dev/checks/operation-coverage.md), and [state-machine testing](../../dev/checks/support/model/README.md).
- For previous failures, see [attribution](dev/maintenance/failure-attribution.md), [failure ledger](dev/maintenance/failure-ledger.md), [runtime redesign](dev/maintenance/runtime-contract-redesign.md), and [verification evidence](dev/verification/refactor-evidence.md). [Missing card links](dev/verification/card-delivery-links.md) is a concrete example.
- Public pages have their own site](site/index.html), [discoverability guide](dev/maintenance/DISCOVERABILITY.md), and [licenses](overview/THIRD_PARTY.md).

### Prompt samples and interface references

| Material | Entry |
| --- | --- |
| Compare historical prompt samples from 2026-11-21 | [Prompt comparison](plugin/prompt/versions/prompt-diff.md) |
| Check block-by-block source copying | [Source-copy evidence](plugin/prompt/versions/source-copy-evidence.md) |
| Repeat reading and export checks | [Run the checks](plugin/prompt/versions/verify/README.md) |
| Review phone, desktop, and website styling | Visual style](site/skills/reduction-visual-style/SKILL.md) |
