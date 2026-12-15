# P1–P13 performance evaluation contract

evaluatePerformance({schema:2,cases,referenceCases:[],environment:{},reference:{frozen:true,sha256}}) returns a JSON-safe report. formatMarkdown(report), formatConsole(report) and formatJson(report) return strings. These functions never read files, run a browser or change budgets. Schema 1 is accepted only with the same normalized case shape; the older phone probe's runs[].phases[] is not silently treated as a complete gate.

Each measured case has id, producer (browser or native), a descriptive name, predeclared workload, correctness.checks (a nonempty array of {name,passed:true}), and metrics. P11 and P12 require both producer facets. P13 measures three browser desktop workloads: resize, resize-pdf and toggle. P7 additionally requires a real draft-save facet (recordChatDraft), without fake batch timings, and native batch workloads of 100 and 10000 events; P8 requires histories of 20 and 100 messages with the same target-body UTF-8 size.

A metric is:

~~~json
{
  "unit": "ms",
  "observationStatus": "observed",
  "sampleCount": 2,
  "samples": [1.2, 1.4],
  "evidence": {"probeActive": true, "stimulusCount": 2}
}
~~~

Counters can use observedValue instead of samples. Raw sample arrays must be nonempty, finite and nonnegative, and their length must equal sampleCount. Both observed and measured observationStatus values mean an actual observation. Counts/bytes must be safe nonnegative integers. A count of zero needs an active probe and a positive stimulus or positive-control count. Missing, unsupported, failed, NaN and infinity never pass. Native syscall metrics additionally require evidence.nativeObservation:true; P12 requires taskAttributed:true on both metrics. A synthetic host's zero is not evidence of native fsync absence.

Timing arrays are mandatory for handlerMs, taskMs, forcedLayoutMs, batchNs, and ackNs. Nanosecond arrays are explicitly converted to milliseconds for reporting. Quantiles use nearest rank. P3 uses actual main-thread task durations, not an empty Long Task list converted to zero.

| Case | Required metric keys | Workload |
|---|---|---|
| P1 | handlerMs, syncBridgeCalls, draftCalls, chatPageStateCalls | durationMs |
| P2 | handlerMs, hashBytes, storageReads, storageWrites | durationMs, finalUtf8Bytes |
| P3 | taskMs, addedNodes, removedNodes, mutationTextBytes, processedCodeUnits; scrollHeightReads/MO/LoAF observations | chunks, finalUtf8Bytes, appendedCodeUnits |
| P4 | newNodes, digestCalls | messages |
| P5 | handlerMs; forcedLayoutMs = per-key forced style + layout interval union | fixed key workload |
| P6 | changedRows, bridgeCalls | changed |
| P7 | batchNs, appForceCalls, appFdSyncCalls, osFsyncCalls, osFdatasyncCalls, indexWritesCompleted, evidenceFilesCreated | events = 100 and 10000 (batch); facet=draft-save for the real single call; facet=event-batch for scale cases |
| P8 | ackNs, historyJsonCalls, historyEncodes, bodyDigestCalls | historyMessages = 20 and 100, bodyUtf8Bytes identical |
| P9 | loadCalls, saveCalls | fixed lifecycle workload |
| P10 | readyInputMs hard comparison; other paired metrics are diagnostics | identical producer/name/facet/workload |
| P11 browser | containerBytes, pendingEvents | payloadUtf8Bytes |
| P11 native | pendingEvents (raw samples, maximum) | submitted workload |
| P12 browser | syncBridgeCalls, flushCalls | real same-task attribution |
| P12 native | fsyncCalls | real same-episode native observation |
| P13 browser | handlerCalls, viewportFitCalls, chatPageStateCalls; layoutCount (toggle); maxTaskMs, longTaskMs (resize/toggle) | resize / resize-pdf: steps = 20 with 100 messages, 300 cards and an open long card (PDF card for resize-pdf); toggle: toggles = 2 with the long card open |

durationMs is the planned input schedule, excluding settle time and extra time caused by blocking. Size/K/N values come from declared synthetic inputs, never from observed write, hash, container or queue counts. Every formula produces a finite bound at the actual declared size. P3 coefficients 16/2/128, P7's additional per-event ratio, and P11's fixed 1024-byte allowance are recorded engineering constants; a bad result does not increase them.

P7 application calls and native syscall attempts remain separate. The <=1 flush/index gate applies to the real recordChatDraft episode only. The event-batch facets at 100/10000 events retain their whole-batch counters as observations and are subject to the per-event timing ratio, not the episode fsync<=1 limit. A syscall count includes successes and failures; failures cannot be discarded as zero work. Count arrays hold complete per-run/per-operation totals and are evaluated by maximum, never summed across independent test repetitions. Related count arrays must align when a combined count is evaluated. A timing pass and an instrumented counter pass may be separate, with the same source/input hashes in evidence.

P10 uses dedicated id:P10 cases. Reference matching uses producer, name, facet and the entire workload. The readyInputMs metric is the sole hard P10 comparison, using p95 and matching timing units. Other startup bridge/long-task metrics remain quantified observations; larger values do not silently create extra regression gates. The reference must have frozen:true and a 64-character lowercase SHA-256 identity. A cross-version asset reference is a comparison under the stated workload, not proof that one particular edit caused a speedup.

Every result row contains actual, limit, reference, delta, ratio, comparisonBase and status, plus the comparator, unit, formula/reason and evidence. Delta and ratio use the reference when present, otherwise the limit. A zero denominator has ratio:null and an explicit reason; a measured zero against a zero count limit is still checked normally. P8's required ratio needs a strictly positive reference statistic and cannot use this exception.

The production evaluator always requires all 13 IDs and both P11 facets, plus P7/P8 finite-scale pairs and the separate P7 real draft episode. It returns failures rather than silently dropping malformed observations. The caller collects every producer report before selecting its exit code. Negative controls must retain the rejected report; unit rejection of a mutated metric does not by itself prove that a runtime probe can observe the real injected fault.

P6 bridgeCalls and P9 saveCalls are exactly one, not upper bounds permitting zero. P3 processedCodeUnits has the predeclared derived allowance 4 * appendedCodeUnits: one incremental text pass, one terminal parse, and one terminal removal/insertion each. This coefficient is not tuned from results.

Exactly-one constraints apply to every independent workload observation, including minima; [0,1] fails. Related counter arrays are paired by repetition before maxima are taken; max(a)+max(b) is not an accepted substitute. The optional observationStatus spelling measured is accepted as observed.

Valid referenceCases are also matched for ordinary P1–P9/P11–P13 observations and derived aggregates using identical statistics. Their reference/delta/ratio are displayed, while the original fixed hard limits remain unchanged. An old reference exceeding a current budget does not fail the current run. Missing/invalid optional references remain null with referenceReason; P10 still requires a valid frozen reference for its ready-input gate.

For event-batch P7, evidenceFilesCreated is also bounded by events + fixedStartupEvidenceFiles. The fixed startup value must be explicitly declared before measurement, may be zero, and cannot be inferred from the observed growth. Draft-save evidence-file counts remain explanatory observations.

P5 forcedLayoutMs is the normalized compatibility name for the user-required forcedStyleAndLayoutDuration, including both forced style and layout. The collector must union nested/overlapping Layout and UpdateLayoutTree intervals within each key observation before reporting their duration. The hard gate remains maximum < 2 ms. Pure layout and pure style measurements can be separate diagnostics; neither replaces the combined gate.

P8 requires both historyJsonCalls = 0 and historyEncodes = 0. A cached full-history JSON read is still a forbidden historyJson call even if it avoids re-encoding; the counters are independent hard gates.

P13 handlerCalls counts actual resize listener invocations on the page; resize allows 2 per step and resize-pdf allows 4 per step because the PDF reader also listens to window and visualViewport resize. viewportFitCalls counts --usable-height writes from fitUsableHeight and allows steps + 2. toggle layoutCount counts Layout trace events and allows 2 per toggle + 2; layoutRecalcs stays a diagnostic observation. chatPageStateCalls must be 0 in all three, resize and toggle keep the longest main-thread task under 80 ms and longTaskMs (tasks of at least 50 ms) at most 120 ms, and PDF timings remain diagnostic. The check records pane classes, card iframe identity, scroll position, drafts and PDF page presence as correctness checks. P13 is collected by dev/checks/plugin/standard/ui/resize-panes-performance.mjs as a browser stage alongside the P1–P12 producers.
