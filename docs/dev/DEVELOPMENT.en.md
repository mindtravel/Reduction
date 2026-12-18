# Development

For people reading and changing code: repository layout, build, run, and release entry points. The product overview is in the repository root `README.md`.

## Repository layout

| Directory | Contents |
| --- | --- |
| `app/` | Host composition: desktop host, shared assembly |
| `runtime/` | api, chat, config, http, loading, lifecycle |
| `data/` | Personal library, cards, sync, storage |
| `logging/` | Diagnostics and audit |
| `platform/` | android, windows, wsl, desktop-common |
| `plugin/harness/` | SuperAgent and the historical executor |
| `plugin/model/`, `plugin/tool/`, `plugin/skill/`, `plugin/device/` | Models, tools, skills, devices |
| `plugin/standard/` | chat, cards, settings, tasks, voice |
| `plugin/skin/` | Skin resources |
| `services/` | Account and release services |
| `dev/` | Build, checks, release, and maintenance tools |

Gradle modules are registered from directories by `build.gradle.kts`; the module name is its path. For example, `:plugin:harness:superagent:runtime` maps to `plugin/harness/superagent/runtime`.

## Environment

Install or repair the repo-owned toolchain (`.venv`, `.tools/node`, Python packages and self-referential links):

```sh
bash dev/build/bootstrap-dev.sh
```

Check only, without installing:

```sh
bash dev/build/bootstrap-dev.sh --check
```

Versions and packages are declared in `dev/build/toolchain.json`; the Python and Node versions reference `.python-version` and `.node-version`. Missing commands or packages print a runnable repair command, and `release.sh doctor` uses the same manifest.

Load the toolchain in the shell:

```sh
. dev/build/env.sh
```

The same check verifies JDK 17, Node.js 22 or newer, and the target platform tools. Android builds also need the Android SDK. Desktop browser checks use an installed Chrome or Edge.

## Build and run

```sh
./gradlew :platform:windows:installDist          # desktop backend distribution
./gradlew :platform:android:assembleDebug        # Android debug package (beta package name; cannot sit beside beta)
./gradlew :crossDeviceCheck                      # Cross-device check: computer and phone pair, sync and recover in the JVM
```

Desktop development preview starts the backend and page with an isolated profile; see [Desktop host](../app/desktop.md). Android packages are written under `platform/android/build/outputs/apk/debug/`.

Web assets are assembled by `assembleWebAssets` into `build/generated/webAssets`; every end packs from that fixed layout. Do not copy assets into end directories by hand.

## Module boundaries

- Plugins depend only on contracts such as `runtime/*`, `data`, and `logging`, not on other plugins or a specific end.
- Platform adapters translate capabilities and do not interpret task, ticket, or card rules.
- One responsibility has one owner; business rules are not copied into hosts or UI.
- When adding or moving a module, update build declarations, tests, resources, cache inputs, and documentation links together.
- When an old implementation leaves production, remove callers, migrate tests, and update docs in the same change.

See [Architecture](../overview/architecture.md) and [Plugin architecture](../overview/plugin-architecture.md).

## Common changes

| What you are changing | Start here |
| --- | --- |
| Workspace, dispatch, delivery | [SuperAgent workspace](../plugin/harness/superagent.md) · [Delivery and handoff](../plugin/harness/superagent-delivery.md) |
| Models, tools, skills | [Models](../plugin/model.en.md) · [Tools](../plugin/tool.md) · [Skills](../plugin/skill.en.md) |
| Chat, cards, settings, tasks | [Chat](../plugin/standard/chat.md) · [Cards](../plugin/standard/cards.en.md) · [Settings](../plugin/standard/settings.md) · [Tasks](../plugin/standard/tasks.md) |
| Android, Windows, desktop host | [Android](../platform/android.md) · [Windows](../platform/windows.md) · [Desktop host](../app/desktop.md) |
| Personal library, sync, transactions | [Storage and sync](../data/storage.md) |
| Phone relay | [Relay service](../services/account.md) |
| Skins and form control styling | [Skins](../plugin/skin.en.md) |

## Add an interface skin

1. Add a skin directory under `plugin/skin/` with `skin.json` and resources.
2. Declare id, display name, colors, fonts, spacing, and control variables.
3. Run the skin builder to generate the shared directory; every end uses that output.
4. Check default, hover, focus, disabled, and error states in a real browser and on device.
5. Update the visual contract, generation checks, and documentation links together.

## Testing and release

Tests live with the module they verify and do not pile up across modules. When adding or changing stateful interaction, tool calls, or ticket flows, write the state machine and observable evidence in the docs first, then implement and add regressions. [Testing](testing.en.md)

Release through the [standard release workflow](release-workflow.md). Preparation and installation must explicitly use the same candidate digest; report verification, sealing, and local installation from their own receipts.

## Documentation

Project docs use Markdown and Mermaid, filed by source module. Chinese is the source of truth; English versions keep the same structure, and untranslated pages are reported by the documentation check. After editing docs, follow [Documentation](documentation.en.md).

## Boundaries

- Do not change prompt bodies, root READMEs, upstream prototypes, or release scripts unless the task explicitly asks.
- Do not add direct dependencies between plugins; use contracts or the composition layer.
- Do not delete, skip, or relax existing assertions to make a check pass.
- Do not read or write credential directories, and do not use the personal library as a test write target.
