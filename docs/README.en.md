# Reduction developer documentation

Reduction is a personal assistant: the phone collects a request, a SuperAgent workspace on the desktop accepts it, dispatches workers, and returns the result to the conversation or a card. The current focus is reliable desktop delivery; plugins unrelated to that goal are not being iterated.

## SuperAgent workspace

A user states a goal from the phone or desktop. The assistant saves the original message and attachments and hands them to the selected workspace. The orchestrator decides whether to accept, attach to existing work, or ignore; a worker uses the approved model, tools, and directories for one round; the result returns to the original conversation with the original message identity, and voice may read a summary.

- **A CARD is one delivery unit.** Export a PDF plus hyperlinked attachments; the ZIP delivery package contains only the finished product and originals, not the card source.
- Each workspace owns its task records, settings, prompts, sessions, and receipts. Narrowing one workspace's permissions does not rewrite its history or stop another workspace.
- Tasks, decisions, and executions keep stable identities. Retries reuse the original operation; calls after revocation are rejected while old results remain checkable.
- See [SuperAgent workspace](plugin/harness/superagent.md) and [Delivery and handoff](plugin/harness/superagent-delivery.md).

## Architecture

Reduction is a modular monolith. `runtime/` holds shared contracts and mechanisms, `data/` holds the personal library and storage, `logging/` holds diagnostics, `plugin/` holds composable capabilities, and `platform/` plus `app/` hold device ends and host composition.

```mermaid
flowchart TB
  Phone["Phone collects a request"] ==> Assistant["Assistant saves the original message"]
  Assistant ==> Workspace["SuperAgent workspace<br/>orchestrator / worker"]
  Workspace ==> Tools["Models, tools, skills, directory permissions"]
  Workspace ==> Result["Result returns to chat or a card"]
  Result ==> Phone
```

- **Plugins** are grouped as harness, model, tool, device, skill, skin, and standard. They depend on contracts, not on other plugins or a specific end. [Plugin architecture](overview/plugin-architecture.md)
- **Runtime** provides model sessions, tool declarations, configuration, loading, and lifecycle. [Loading](runtime/loading.en.md) · [Lifecycle](runtime/lifecycle.md)
- **Standard components** provide chat, cards, settings, tasks, and voice. [Chat](plugin/standard/chat.md) · [Cards](plugin/standard/cards.en.md) · [Settings](plugin/standard/settings.md) · [Tasks](plugin/standard/tasks.md)
- **Data** stores cards, conversations, todos, suggestions, originals, and syncable settings, and is the single source for transactions, versions, and sync. [Storage and sync](data/storage.md)
- **Services** connect accounts, computers, and phone pairing. [Account and connection](services/account.md)

## CARD and file delivery

CARD organizes text, tables, PDFs, images, and media through one body plus attachment references. The body is the only source; attachments are stored by ID and digest. Reading, editing, annotation, public export, and ZIP delivery all use the same snapshot.

Delivering a CARD gives the user a PDF and hyperlinked original attachments. The ZIP delivery package contains the product and mounted originals, not the card source. Rename, move, and restore keep a stable card identity, so old links still open the same card. [Card protocol](plugin/standard/cards.en.md)

## Platforms

- **Android** provides handheld voice, card reading and editing, device connection, and updates.
- **Windows** provides the native desktop UI, pet, pen input, microphone, workspaces, and local programming sessions.
- **Linux / WSL** runs the desktop backend and execution environment; the page opens in a browser.

## Development

Start with [Development](dev/DEVELOPMENT.en.md) to build and run; use [Testing](dev/testing.en.md) when adding regressions; follow [Documentation](dev/documentation.en.md) for links and translations; release through the [release workflow](dev/release-workflow.md).

| What you are changing | Start here |
| --- | --- |
| Overall responsibilities, dependencies, and module boundaries | [Architecture](overview/architecture.md) |
| Behavior that easily regresses | [Engineering contracts](overview/engineering-contracts.md) |
| Workspace, dispatch, and delivery | [SuperAgent workspace](plugin/harness/superagent.md) · [Delivery and handoff](plugin/harness/superagent-delivery.md) |
| Models, tools, skills, or skins | [Models](plugin/model.en.md) · [Tools](plugin/tool.md) · [Skills](plugin/skill.en.md) · [Skins](plugin/skin.en.md) |
| Desktop, phone, or data layer | [Desktop host](app/desktop.md) · [Android](platform/android.md) · [Windows](platform/windows.md) · [Storage](data/storage.md) |

Chinese is the source of truth. The English entry keeps only synchronized content; the documentation check reports pages that are not translated.
