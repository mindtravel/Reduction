# Web interface tests

[中文](README.md) · English

This directory owns interface regressions, previews and visual baselines for `plugin/standard/ui`. Install shared dependencies at `dev/checks`; cross-module pipelines live in `integration` and browser fixtures in `support/browser`. Move tests with their production modules. See the [test layout convention](../../../../docs/dev/checks/test-layout.en.md).

## Browser regression against the desktop host

For everyday UI changes, install dependencies with `npm ci --prefix dev/checks` and run `npm run test:ui --prefix dev/checks -- --quick` from the repository root. Run `npm run test:ui --prefix dev/checks` with a current `:platform:windows:installDist` to include the real host. Both commands print the evidence directory with a per-check summary, logs and browser screenshots. [UI regression runbook](../../../../.agents/skills/reduction-ui-test/SKILL.md)

From the repository root, build `:platform:windows:installDist`, run `npm ci --prefix dev/checks`, then `npm run test:frontend --prefix dev/checks`. The runner opens separate test libraries for desktop mouse and narrow touch input, moves a card, trashes it, restores it and reloads the page. It checks the original ID, link and body, and prints the directory containing the JSON report and screenshots. CI and private internal builds use this entry point. [Runbook and failure reproduction](../../../../.agents/skills/reduction-ui-test/SKILL.md)

## Run

```bash
cd dev/checks
npm ci --ignore-scripts --no-audit --no-fund
npm run preview
```

Requires Chrome on the machine, default path `/usr/bin/google-chrome`. Can be overridden with `CHROME_PATH`.

## Screenshots

- `01-empty.png`
- `02-markdown-math.png`
- `03-settings.png`
- `04-pc.png`
- `05-wake-listening.png`

The script also checks for frontend JS runtime errors and prints the plain-text fragments passed to TTS. It is not an Android real-device test; it is only for quickly viewing the UI, Markdown/math rendering, and interaction states.

## Check subtask order at 390 CSS pixels

Each task has one row. Once an execution succeeds, the task stays complete. Expand it to inspect earlier attempts and reviews. Show what the user needs to know or act on now before information kept for later reference. In the task panel, show running tasks first, failures next and completed work last.

1. From the project root run `python -m http.server 8000 --bind 127.0.0.1 --directory platform/android/src/main`. Keep the terminal open and visit `http://127.0.0.1:8000/assets/index.html` in Edge or Chrome.
2. Press F12 and Ctrl+Shift+M, select Responsive, and set the viewport to 390 × 844 CSS pixels. Reload, wait for the page to load, and click Cards (卡片, `#tabCards`). Paste the entire block into the top-level page Console.

```js
const t = Date.now();
const payload = {
  total: 1, kinds: [{ kind: "QA", count: 1 }], workflows: [],
  runs: [
    { number: 31, kind: "QA", title: "Archive notes", status: "完成", finished: true, startedAt: t - 90000 },
    { number: 32, kind: "QA", title: "Check export", status: "失败", finished: true, startedAt: t - 60000 },
    { number: 33, kind: "QA", title: "Build preview", status: "进行中", finished: false, startedAt: t - 120000 }
  ]
};
window.Native.onAgentActivity(payload);
```

3. In the Cards progress panel click Subtasks (子任务, `.run-open-card`) to open “staff 任务”. Start at the top with QA expanded and task details collapsed. Before scrolling, record the first visible task name and capture the viewport. Scroll down and record each name and status in display order. Compare with Build preview (running) → Check export (failed) → Archive notes (completed). If no name is visible initially, record that observation.
4. Move the failed task’s start time earlier than the completed task’s and send the fixture again. Both runs should show Build preview first, Check export second and Archive notes last.
