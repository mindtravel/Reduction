# Evolving tests with the source layout

When a feature moves from the shared web layer to the Windows host, its script tests move with it. After that change, a developer should be able to infer the test location from the production directory and run the same regression through its updated entry point.

Existing `src/test`, `src/androidTest`, `commonTest` and `jvmTest` directories stay inside their modules. Central scripts live in [dev/checks](../../../../dev/checks/README.md), where the first two levels mirror the source layout:

| Production owner | Central script directory | Examples |
| --- | --- | --- |
| `plugin/standard/ui` | `dev/checks/plugin/standard/ui` | Shared web pages, drafts and bridge behavior |
| `runtime` | `dev/checks/integration/application` | Application tool rounds, original reads and export transactions |
| `plugin/standard/cards/format` | `dev/checks/plugin/standard/cards/format` | CARD privacy rules and shared parsing |
| `platform/windows` | `dev/checks/platform/windows` | Desktop host, sealed packages and native exports |
| `platform/android` | `dev/checks/platform/android` | Native controllers, emulators and device flows |
| `plugin/harness` | `dev/checks/plugin/harness` | Harness processes, permissions and workspaces |
| `plugin/skill` | `dev/checks/plugin/skill` | Prompt packaging and resource digests |
| `dev/build` | `dev/checks/dev/build` | Build generators such as skins and document catalogs |

This table explains ownership; it is not a fixed module registry. A new owner must have a matching root directory and first-level module in the source tree. Add or move its tests when that module changes. Existing tests beside `dev/release`, `dev/maintenance`, service and build tools continue to live beside those tools.

## Choose the owner from the behavior

The execution environment determines how a test runs. A Node test of a Windows host script belongs under `platform/windows`; an end-to-end flow from a shared browser reader to native copying can belong under `integration`. The location of a state-machine document does not determine the adapter's owner either: traces from a registered desktop tool follow that tool, while generic graph algorithms belong under `support/model`.

`integration` contains flows across modules and aggregate entry points. `support` contains general frameworks, repository discovery and fixtures reused across modules. These are explicit exceptions to the mirror rule. Independent module tests continue to follow their owner.

Scripts that test a retained historical implementation belong under its `dev/fixtures` owner and describe the compatibility behavior they prove. Manual analysis scripts document their input format and prerequisites. Reading an old report does not prove that a current production flow passes.

## Update these together

1. Establish the new production owner, then move its tests, dedicated fixtures, visual baselines and expected samples.
2. Update relative imports, generator inputs, Gradle test inputs, npm entry points and CI commands. External samples read during a test must also be declared as build inputs so stale cached results cannot satisfy it.
3. Update commands in engineering documents, state-machine adapters and skill files. Preserve historical verification records: their commands describe the version tested at that time.
4. Run the layout check and affected regressions. Documentation changes also require the documentation build, links, section anchors and browser rendering checks.

When only ownership changes, preserve the existing success, failure and rejection cases. Behavior changes still follow the [engineering contracts](../../overview/engineering-contracts.md): establish the states and observable evidence before changing implementation and regression tests.

## Dependencies, paths and outputs

`dev/checks/package.json` and its lockfile manage Node test dependencies centrally. Module scripts use this one dependency set. CI, native Windows tests and frozen source archives prepare dependencies there.

Use [repositoryRoot](../../../../dev/checks/support/repository.cjs) to read source across directories. Starting from the script's own absolute path or `file:` URL, it looks for `settings.gradle.kts` and `dev/release/version.properties` beneath the same ancestor. Older sealed sources may retain `version.properties` in the root. This also works in source snapshots without `.git` and does not depend on the current working directory.

Samples and baseline images follow their owner. Generated screenshots, reports and caches go to ignored output directories or the evidence directory selected for the task. `dev/verification` holds historical verification records. A layout migration does not rewrite them or substitute them for actual results from the migrated tests.

## Check the layout

```sh
node dev/checks/support/check-layout.mjs
node --test dev/checks/support/repository.test.mjs dev/checks/support/check-layout.test.mjs
```

The checker reads the repository directories and verifies that `dev/checks/<root>/<module>` has a matching production directory. The top level permits mirrored owners, `integration`, `support` and required metadata; dependencies and generated outputs are skipped. Adding an unowned top-level `tests` directory fails. Moving a production module while leaving its tests at the old path also fails. The checker has no per-file ownership table; test code and engineering contracts describe the actual coverage.

An old directory may contain only generated caches such as `node_modules` or `__pycache__`. The checker recursively inspects directories outside those caches, confirms that no other files remain and explicitly lists the caches as ignored. It does not remove them. Source files outside the caches, or an empty directory without an owner, still fail the check.

## Per-file line budget

New hand-written frontend scripts or tests may not exceed 400 lines; `test:layout` rejects them. In `dev/checks/support/line-budget.json`, `scopes` selects managed files, `exclude` skips third-party, generated and build output, and each `allowed` entry records `max`, `target` and `deadline` (a bare number is still read as `max`). `max` may only be lowered: a file below it is an error, so the ledger must be lowered in the same change. `target` is the size the file should reach by the UTC `deadline`; missing it after that date is an error, while before the deadline the check prints a HINT with the remaining days. The top-level `total` is the sum of ledger `max` values, so lowering a file also requires lowering the total. `dev/checks/support/check-line-budget.mjs` enforces this through `npm run test:layout`, with unit tests in `dev/checks/support/check-line-budget.test.mjs`.
