# Web interface tests

[中文](README.md) · English

This directory owns interface regressions, previews and visual baselines for `plugin/standard/ui`. Install shared dependencies at `dev/checks`; cross-module pipelines live in `integration` and browser fixtures in `support/browser`. Move tests with their production modules. See the [test layout convention](../../../../../docs/dev/checks/test-layout.en.md).

Before changing skins, selectors or the bottom input, check the [form control visual contract](../../../../../docs/plugin/skin/form-controls.en.md) approved on 2026-11-30 and its in-repository visual references: solid fills, 1px solid edges and keyboard focus aligned with the edge, retaining existing composer corner exceptions. Focused checks use `skin-catalog.test.mjs` and `control-contract.mjs`; the `test:ui -- --quick` aggregate below also includes them.

## Browser regression against the desktop host

For everyday UI changes, install dependencies with `npm ci --prefix dev/checks` and run `npm run test:ui --prefix dev/checks -- --quick` from the repository root. Run `npm run test:ui --prefix dev/checks` with a current `:platform:windows:installDist` to include the real host. Both quick and full runs include a separate preview stage that executes the same main preview script, with a per-check summary, logs and browser screenshots. [UI regression runbook](../../../../../docs/dev/checks/ui-interaction-contracts.md)

From the repository root, build `:platform:windows:installDist`, run `npm ci --prefix dev/checks`, then `npm run test:frontend --prefix dev/checks`. The runner opens separate test libraries for desktop mouse and narrow touch input, moves a card, trashes it, restores it and reloads the page. It checks the original ID, link and body, and prints the directory containing the JSON report and screenshots. CI and private internal builds use this entry point. [Runbook and failure reproduction](../../../../../docs/dev/checks/ui-interaction-contracts.md)

## Run

```bash
npm ci --prefix dev/checks --ignore-scripts --no-audit --no-fund
node dev/build/assemble-web-assets.mjs build/generated/webAssets
npm run preview --prefix dev/checks
```

Run from the repository root. The shared browser fixture uses Edge on Windows and Chrome at `/usr/bin/google-chrome` on Linux. Override the executable with `CHROME_PATH` or `REDUCTION_TEST_BROWSER`. Screenshots default to `build/reports/ui-preview`; override this with `REDUCTION_UI_EVIDENCE`. The aggregate pipeline writes them to the current preview stage’s separate evidence directory, leaving tracked visual references unchanged.

## Screenshots

- `01-empty.png`
- `02-markdown-math.png`
- `03-settings.png`
- `04-pc.png`
- `05-wake-listening.png`

The script also checks for frontend JS runtime errors and each scenario’s assertions. It is not an Android real-device test; it is only for quickly viewing the UI, Markdown/math rendering, and interaction states.

## Check the current task page at 390 CSS pixels

The task page reads the authorized workspace directory, task list and selected task record through the host task interface. Run this focused browser regression from the repository root:

```bash
node dev/checks/plugin/standard/ui/phone-workspaces-contract.mjs
```

The fixture uses a 390 × 844 viewport and checks opening tasks, reading a completed task, returning to the list, filtering, changing workspace authorization, disconnecting and retrying. It verifies the requested workspace and scope, rejects stale replies after an authorization change, and requires errors to leave no stale task content. It uses synthetic receipts and does not execute user work.

The main `npm run preview --prefix dev/checks` entry also checks task status refresh, detail readback and preservation of the chat draft across the current task and card pages. Use the host journey above for persistence against an isolated real library. The retired Cards progress-panel console fixture (`.run-open-card` and direct `onAgentActivity` injection) no longer opens the current task page.
