# Performance budgets and measurements

The P1–P12 suite checks correct results and bounded work for typing, streaming, history navigation, card updates, diagnostics, render acknowledgements, settings and startup. Each value is reported with its limit, reference value, difference, ratio and observation scope. Budget violations remain visible and fail the command.

## Fixed budgets

### Desktop cold starts

`:platform:windows:desktopStartupPerformance` launches the packaged desktop JVM and Chromium three times each with zero and four configured workspaces. Median limits are 6 s for Desktop construction, 10 s for the first successful HTML response and 12 s for first contentful paint. Four workspaces may add at most 2 s to median paint time. The browser holds its paint acknowledgement while the check verifies that neither workspace recovery nor the legacy ledger opened. It then releases recovery and verifies the restored bindings and runtime databases. A 3.1 s idle interval catches the previous two-second polling loop. Raw measurements are saved in `platform/windows/build/reports/desktop-startup/samples.json`.

### Android cold starts and CARD table edits

The API 35 emulator runs three process-cold launches for each of three diagnostic histories: empty, healthy and interrupted. Each populated history contains 78 traces, 390 segments and 1,560 events. The median budgets are 250 ms for synchronous diagnostic initialization, 6,000 ms for Android's first displayed frame and 12,000 ms from launch to a confirmed settings button interaction. Against the same run's empty-history median, the latter two may increase by at most 1,500 ms and 2,000 ms respectively. The check verifies the installed APK hash, all historical files and recovery events. Raw observations and a Markdown summary are uploaded by the Android WebView job.

Run `node tests/platform/android/startup/run.mjs --serial emulator-5554 --avd ReductionUiCheck --apk <installed-debug-apk> --output <new-directory>` on a disposable test AVD. For the CARD check run `:platform:windows:cardComponentOperationsCheck`. It verifies 24 directory reads and edits with duplicate captions and row labels, zero wrong cells, and a local read-plus-write p95 of at most 250 ms. The JSON report is `card-suite/table-performance.json`.

### Input, page and storage checks

| Case | Workload | Required result |
| --- | --- | --- |
| P1 | 200 input events, including IME | Same-task synchronous bridge calls = 0; draft calls ≤ ceil(planned duration / 400ms) + 2; typing-time chatPageState calls = 0; handler p95 < 2ms |
| P2 | 50,000 characters plus 100 typed characters | Handler p95 < 4ms; hashed bytes ≤ 2 × final UTF-8 body bytes; each storage read/write count ≤ ceil(planned duration / 400ms) + 2 |
| P3 | 64 characters every 25ms, 10,000 total | No main-thread task above 50ms; bounded DOM/text/parse work; correct final Markdown |
| P4 | Repeat identical history, 100 × 2,400 characters | New message nodes = 0; digest calls ≤ 100; preserve nodes and selection |
| P5 | 100 up/down actions through 100 history rows | Handler p95 < 4ms; maximum per-key forced layout < 2ms |
| P6 | Change one of 500 cards | Replace only the changed row; cardSourceShortcuts calls = 1; report total processing time |
| P7 | One draft-save episode; 100/10,000 fixed-size events | Episode fsync/fdatasync ≤ 1; index writes ≤ 1; large/small per-event time ≤ 2 |
| P8 | Same body, histories of 20/100 messages | Large/small acknowledgement p95 < 2; no whole-history encoding; body digest calls ≤ 1 |
| P9 | Save settings once | loadSettings ≤ 2; saveSettings = 1 |
| P10 | Fresh browser context to first input | Ready-to-input p95 must not exceed the measured frozen reference; report navigation-to-ready separately |
| P11 | Enter 2,000 characters and recover | Browser pending peak ≤ 2; native fact outbox separately checked against a cap of 2; container ≤ canonical payload UTF-8 bytes + 1,024 |
| P12 | Same-task hot-path sentinel | Synchronous bridge calls and real attributable native flush calls = 0, including microtasks |

P3's finite bounds are added plus removed nodes ≤ 16 × chunks, mutated text bytes ≤ 2 × final UTF-8 bytes + 128 × chunks, and processed UTF-16 code units ≤ 4 × appended code units. MutationObserver records, scrollHeight reads and Long Animation Frame observations are also retained.

The P2 read/hash allowances, P3 coefficients, P7 additional per-event ratio and P11 fixed metadata allowance are declared engineering bounds. They are not calibrated upward from a failing run. Finite-size checks do not prove asymptotic complexity for every possible input. Planned typing duration excludes settle time and time added by blocking; actual event intervals are reported too.

Independent repetitions are evaluated per workload. Five runs that each save once do not constitute five saves in one operation. Exactly-one constraints require one in every repetition, including rejecting a zero-call run.

## Observation scope and correctness

Browser fixtures observe real frontend behavior but do not measure native disk latency. Native scenarios use actual Conversation, HistoryRepository and DiagnosticLog with isolated storage. Initialization, operation and close windows are separate. Logical force/sync and system fsync/fdatasync are separate metrics. Instrumented counts and uninstrumented native timings use matching inputs and artifacts.

Unsupported observations, inactive probes, empty samples and collection errors cannot become zero-valued passes. Browser and native queue observations are both required for P11. Their record units differ; the suite conservatively also caps native event records at two and reports that result separately. This never authorizes dropping pending facts. Failure, disconnection and restart must preserve necessary facts; meeting a queue cap cannot justify data loss.

The suite retains functional checks for exact text recovery, IME confirmation without submission, final Markdown, stable history nodes and selection, and native readback. Negative controls must reject synchronous bridges, growing queues, whole-history encoding and missing observations. The existing [input response contract](../../plugin/standard/chat/chat-input-performance.md) remains independent.

A context-cold browser is not a cold device boot. Coarse Event Timing durations cannot establish the 2ms/4ms handler limits; the suite records explicit handler/task boundaries.

## Running and results

Complete native syscall measurements require Linux/WSL, a JDK and strace. Browser runs use CHROME_PATH or the configured test browser. The unified entry accepts --jdk and --strace. A missing tracer fails the affected observations; Java flush counters are not substituted.

~~~sh
bash gradlew :platform:windows:installDist
npm run test:performance --prefix dev/checks -- --reference /absolute/frozen/assets --output /absolute/empty/evidence
npm run test:performance:unit --prefix dev/checks
~~~

Before changing an implementation, freeze the current assets and optional compiled native library:

~~~sh
npm run freeze:performance --prefix dev/checks -- --output /absolute/new/reference --library /absolute/current/install/reduction/lib
~~~

Existing output directories are rejected. Metadata records per-asset and per-JAR SHA-256 values. The assets directory becomes --reference; native/lib can be supplied as --reference-library.

The reference is rerun in the same environment. Reports include source, asset, runtime and test identities, raw samples, actual values, limits, reference values, differences and ratios. Missing historical native artifacts remain “no reference”; within-run scaling does not establish a before/after speedup. The suite collects all scenarios before deciding failure and does not discard failures through automatic retries.

The browser flushCalls field counts actual localStorage/sessionStorage setItem/removeItem/clear API attempts in the input task, including microtasks and all keys. It does not count calls to helpers named flush and does not claim that every browser Storage attempt is an OS fsync. Native fsync/fdatasync is observed separately. The unified run also requires three real-browser probe controls: no pending work, an already-running pump, and direct Storage API calls including a microtask and unrelated keys.
