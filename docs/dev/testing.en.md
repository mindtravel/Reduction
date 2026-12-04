# Testing

Tests evolve with the modules they verify. Existing unit and instrumentation tests stay in their modules; centralized scripts are filed by top-level directory and module, cross-module journeys go to integration, and shared frameworks plus isolated fixtures go to support.

## Choose the owner from the behavior

Ownership depends on the production code being verified, not on script language, machine, or report format.

| Behavior under test | Owner |
| --- | --- |
| Rules inside one Gradle module | That module's own test directory |
| Platform host, native input, installation | The matching `platform/<device>` check area |
| Runtime, data, logging | The matching top-level directory and module |
| Plugins, prompts, harness | The matching `plugin/<module>` |
| A journey requiring several modules | Integration |
| Shared state-machine framework or browser fixtures | Shared area |

The first two levels of every check area map to real module directories in the repository. When a module moves, splits, or is deleted, migrate tests, fixtures, baselines, commands, and documentation links in the same change. Historical acceptance records keep their original paths and contents.

## When to add a regression

Add a regression when adding or changing:

- stateful interaction, tool calls, or ticket flow;
- release, recording, sync, or persistence;
- permissions, revocation, cancellation, or resource release;
- card writes, export, and delivery;
- model requests, tool receipts, and delivery to the original conversation.

When the same problem reproduces through another entry, add that entry to the same behavior group. Tests check return values, persisted results, or actual process exit, not only a sample JSON object.

## Write the state machine first

For a stateful flow, write in the project documentation:

1. initial and terminal states;
2. events;
3. a stable identifier for every edge;
4. successful and failing destinations;
5. observable evidence that distinguishes those results.

Then connect normal operations and key counterexamples to the shared state-machine suite, and implement against the diagram. Tests read results from the actual UI, model request, host receipt, or storage instead of assuming a target state.

When debugging, locate the first deviating edge and record the document, edge identifier, expected result, and actual result. If the diagram already states the expectation, add a reproduction and fix the implementation. If the diagram lacks the case or product behavior changed, update the diagram and examples first, then tests and implementation.

## Isolation

- Use isolated configuration, temporary databases, and named artifacts; do not connect to the personal library.
- Browser tests use isolated profiles and controlled services; real-model checks are marked separately.
- Native process tests check actual exit, not log text or a status field.
- Fixtures, visual baselines, and expected results stay with their module; generated screenshots, temporary files, and reports go to ignored output directories.

## Do not

- Do not delete, skip, or relax existing assertions to pass.
- Do not test only implementation details while missing user-visible results.
- Do not treat one pass as proof for every platform, entry, or installation transition.
- Do not copy test paths or class names into docs; docs describe behavior and design, and tests follow their own layout.
- Do not create top-level test buckets without a clear owner.

## Check scope

| Scope | Entry |
| --- | --- |
| Android, desktop, shared modules, and card contracts | Root Gradle release gate |
| Centralized scripts and module ownership | Central layout check |
| Documentation links, sections, and module paths | Documentation check |
| Real networked model | Official DeepSeek `deepseek-flash`, only when required |

Full release stages and failure recovery are in the [standard release workflow](release-workflow.md).
