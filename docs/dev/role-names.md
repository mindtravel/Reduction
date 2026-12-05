# Role names in the repository

Most places now say **assistant**, **orchestrator**, **worker** and **workspace**. A few still say `chief` and `staff` because those spellings are part of something older that has to keep working.

When you run the layout checks, one of them scans every tracked file (outside `archive/` and `docs/archive/`) for the words `chief` and `staff`, in both file contents and file paths. It looks for them as word parts, not only as separate words: `chiefReport`, `windowsApiStaff`, `staff_skills`, `staff-skills` and `staff2` all count. A letter before the word hides it, so `mischief` and `understaffed` do not count; a lowercase suffix does, so `staffing` still counts as `staff`. A hit is allowed only when the reason below says why it must stay. Every other hit must be renamed.

If an entry stops matching anything, the check fails too, so this table only keeps what is still needed.

## What the words mean now

| Old | Current |
| --- | --- |
| chief | orchestrator (the role that plans a workspace) or workspace (the thing it plans in) |
| staff | worker (a node that runs one part of the plan) |

The old words survive in two kinds of place:

- **Class A** — code, fixtures or text whose job is to read or describe an older release, an older prompt, or an already-registered client. Renaming these would make the old data unreadable or rewrite text the owner finalises.
- **Class B** — a name that crosses a wire or is stored: an HTTP path, a paired-phone operation, a tool argument, a ledger directory or key, a URL fragment, a prompt/profile lookup key, or a filename/label served to an installed web client. Changing these is a protocol or stored-data change, so another task owns it.

Everything else is class C and is renamed in normal code, tests and docs.

## Remaining occurrences

The table is generated from `dev/checks/docs/role-name-allowlist.json`. It is the same data the check reads.

| File | Class | Why it stays |
| --- | --- | --- |
| `app/desktop-host/resources/gaze/panel.js` | B | HTTP path shared with deployed desktop/phone clients. |
| `app/desktop-host/resources/gaze/wasm-gaze.js` | B | HTTP path shared with deployed desktop/phone clients. |
| `app/desktop-host/src/host/Desktop.kt` | B | paired-phone operation name. |
| `app/desktop-host/src/http/DesktopHttpRoutes.kt` | B | HTTP path shared with deployed desktop/phone clients. |
| `app/desktop-host/src/integrations/ZhihuStaffMcp.kt` | A | Historical session/endpoint retained for already-registered clients; no current launcher is renamed. |
| `app/desktop-host/src/pairing/PhoneAssistantEndpoint.kt` | B | paired-phone operation name. |
| `app/desktop-host/test/host/ProfileTemplateTest.kt` | B | Fixture writes the version-1 tools.json shape this release still emits for Stable. |
| `build.gradle.kts` | A | Build comment explaining an already-archived legacy harness. |
| `data/src/storage/library/PersonalTypes.kt` | A | Migration or policy reader; the old names are the input it must recognise and convert. |
| `data/src/storage/library/RoleNameMigration.kt` | A | Migration or policy reader; the old names are the input it must recognise and convert. |
| `data/test/personal/RoleNameMigrationTest.kt` | A | Migration or policy reader; the old names are the input it must recognise and convert. |
| `dev/build/prompts/build-prompt-pack.mjs` | B | Prompt profile lookup key (staff/reviewer) that packaged prompts and edited cards are stored under. |
| `dev/build/web-layout.json` | B | served web-bundle filename/selector kept for installed clients. |
| `dev/checks/dev/fixtures/harness/runtime_isolation.py` | B | wire or stored name exercised by fixtures. |
| `dev/checks/dev/fixtures/harness/test_artifact_launcher.py` | B | wire or stored name exercised by fixtures. |
| `dev/checks/integration/application/build.gradle.kts` | A | Build comment explaining an already-archived legacy harness. |
| `dev/checks/integration/application/plugin-tools/github-feedback-card.cjs` | B | HTTP path shared with deployed desktop/phone clients; send_request tool argument. |
| `dev/checks/integration/application/plugin-tools/plugin-calls.cjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/integration/application/test/kotlin/feature/chat/data/CardRepositoryTest.kt` | B | wire or stored name exercised by fixtures. |
| `dev/checks/integration/application/test/kotlin/feature/chat/data/RetiredWorkflowPromptsTest.kt` | A | Negative regression: asserts the retired prompt text is absent from current output. |
| `dev/checks/integration/application/test/kotlin/feature/chat/model/SystemPromptTest.kt` | A | Negative regression: asserts the retired prompt text is absent from current output. |
| `dev/checks/integration/application/test/kotlin/feature/chat/ui/ConversationHistoryTest.kt` | B | stored URL fragment. |
| `dev/checks/integration/delivery-benchmarks/runner/BenchmarkChain.kt` | B | stored result id prefix. |
| `dev/checks/integration/desktop-phone-qr-contract.mjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/integration/desktop-superagent/test/superagent/DesktopSuperAgentWorkspaceHostTest.kt` | B | Stored legacy ledger filename kept to prove old libraries are not moved or rewritten. |
| `dev/checks/integration/desktop-windows/native_picture.py` | B | wire or stored name exercised by fixtures. |
| `dev/checks/integration/desktop-windows/test/host/DesktopSettingsMigrationContract.kt` | A | Migration or policy reader; the old names are the input it must recognise and convert. |
| `dev/checks/integration/desktop-windows/test/integration/workflow/SuperAgentDesktopEntryTest.kt` | A | Finalised prompt text owned by the user; wording is intentionally not edited. |
| `dev/checks/integration/desktop-windows/test/integration/workflow/WorkerRoleContract.kt` | A | Historical session/endpoint retained for already-registered clients; no current launcher is renamed. |
| `dev/checks/integration/desktop-windows/test/integration/workflow/WorkflowPromptCardContract.kt` | B | Prompt profile lookup key (staff/reviewer) that packaged prompts and edited cards are stored under. |
| `dev/checks/integration/desktop-windows/test/pairing/PhoneControlGrantContract.kt` | B | paired-phone operation name. |
| `dev/checks/integration/desktop-wsl/test/resources/previous-release-config/1.0.159/workflow/prompts/assistant-dialogue.txt` | A | Fixture copy of the 1.0.159 release config; proves old files and keys are still read. |
| `dev/checks/integration/desktop-wsl/test/resources/previous-release-config/1.0.159/workflow/prompts/assistant-legacy.txt` | A | Fixture copy of the 1.0.159 release config; proves old files and keys are still read. |
| `dev/checks/integration/desktop-wsl/test/resources/previous-release-config/1.0.159/workflow/prompts/consult.txt` | A | Fixture copy of the 1.0.159 release config; proves old files and keys are still read. |
| `dev/checks/integration/desktop-wsl/test/resources/previous-release-config/1.0.159/workflow/prompts/handoff.txt` | A | Fixture copy of the 1.0.159 release config; proves old files and keys are still read. |
| `dev/checks/integration/desktop-wsl/test/resources/previous-release-config/1.0.159/workflow/prompts/organize.txt` | A | Fixture copy of the 1.0.159 release config; proves old files and keys are still read. |
| `dev/checks/integration/desktop-wsl/test/resources/previous-release-config/1.0.159/workflow/prompts/plan.txt` | A | Fixture copy of the 1.0.159 release config; proves old files and keys are still read. |
| `dev/checks/integration/desktop-wsl/test/resources/previous-release-config/1.0.159/workflow/prompts/report.txt` | A | Fixture copy of the 1.0.159 release config; proves old files and keys are still read. |
| `dev/checks/integration/desktop-wsl/test/resources/previous-release-config/1.0.159/workflow/prompts/staff-skills.txt` | A | Fixture copy of the 1.0.159 release config; proves old files and keys are still read. |
| `dev/checks/integration/desktop-wsl/test/resources/previous-release-config/1.0.159/workflow/prompts/work.txt` | A | Fixture copy of the 1.0.159 release config; proves old files and keys are still read. |
| `dev/checks/integration/desktop-wsl/test/resources/previous-release-config/1.0.159/workflow/skills/alphaxiv-research/SKILL.md` | A | Fixture copy of the 1.0.159 release config; proves old files and keys are still read. |
| `dev/checks/integration/desktop-wsl/test/resources/previous-release-config/1.0.159/workflow/tools.json` | A | Fixture copy of the 1.0.159 release config; proves old files and keys are still read. |
| `dev/checks/integration/pairing/joint-sync.mjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/integration/pairing/large-library-transfer.mjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/integration/pairing/model-route.mjs` | B | HTTP path shared with deployed desktop/phone clients; send_request tool argument. |
| `dev/checks/integration/pairing/order-materials.mjs` | B | served web-bundle filename/selector kept for installed clients. |
| `dev/checks/integration/pairing/paired-media-sync.mjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/integration/pairing/phone-dot.mjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/integration/task-management/README.md` | A | Sealed historical test name recorded as evidence; renaming it would falsify the record. |
| `dev/checks/integration/workspace-tool-wire.mjs` | B | wire actor/route value mirrored by fixtures. |
| `dev/checks/integration/workspace-tool-wire.test.mjs` | B | wire actor/route value mirrored by fixtures. |
| `dev/checks/platform/windows/PetReplyCheck.cs` | B | served web-bundle filename/selector kept for installed clients. |
| `dev/checks/platform/windows/camera-debug.mjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/platform/windows/capability-packages.cjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/platform/windows/card-cli.cjs` | B | HTTP path shared with deployed desktop/phone clients; wire actor/route value mirrored by fixtures. |
| `dev/checks/platform/windows/card-delivery-links.cjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/platform/windows/card-organization-approval.cjs` | B | HTTP path shared with deployed desktop/phone clients; served web-bundle filename/selector kept for installed clients. |
| `dev/checks/platform/windows/card-organizer-ui.cjs` | B | wire or stored name exercised by fixtures. |
| `dev/checks/platform/windows/card-read-references.cjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/platform/windows/card-role-contract.cjs` | B | HTTP path shared with deployed desktop/phone clients; send_request tool argument; stored URL fragment; wire actor/route value mirrored by fixtures. |
| `dev/checks/platform/windows/conversation-diagnostics.cjs` | B | HTTP path shared with deployed desktop/phone clients; send_request tool argument; stored URL fragment; stored result id prefix. |
| `dev/checks/platform/windows/desktop-assistant-smoke.mjs` | B | HTTP path shared with deployed desktop/phone clients; send_request tool argument; wire actor/route value mirrored by fixtures. |
| `dev/checks/platform/windows/directory-overrides.cjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/platform/windows/order-paper-ui.cjs` | B | Served DOM selector kept for installed web clients. |
| `dev/checks/platform/windows/pen-annotation-host.mjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/platform/windows/performance/desktop-requests.mjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/platform/windows/phone-invitation-host.mjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/platform/windows/question-card-answer.cjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/platform/windows/saved-api-settings.cjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/platform/windows/saved-api-ui.cjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/platform/windows/source-documents-ui.mjs` | B | HTTP path shared with deployed desktop/phone clients; served web-bundle filename/selector kept for installed clients; wire actor/route value mirrored by fixtures. |
| `dev/checks/platform/windows/storage-isolation.cjs` | B | HTTP path shared with deployed desktop/phone clients; wire actor/route value mirrored by fixtures. |
| `dev/checks/platform/windows/superagent-desktop-entry.mjs` | B | wire or stored name exercised by fixtures. |
| `dev/checks/platform/windows/superagent-permission-save.cjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/platform/windows/synced-providers.mjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/platform/windows/task-result-delivery.cjs` | B | HTTP path shared with deployed desktop/phone clients; send_request tool argument; stored URL fragment; served web-bundle filename/selector kept for installed clients. |
| `dev/checks/platform/windows/ticket-lifecycle.mjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/platform/windows/tool-plugins-ui.mjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/platform/windows/verify-superagent-permission-save.mjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/platform/windows/windows-microphones-contract.mjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/platform/windows/windows-settings-upgrade.ps1` | B | wire actor/route value mirrored by fixtures. |
| `dev/checks/platform/windows/windows-workspace-upgrade.cjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/platform/windows/workspace-attempt-history.cjs` | B | HTTP path shared with deployed desktop/phone clients; served web-bundle filename/selector kept for installed clients. |
| `dev/checks/platform/windows/workspace-dag.cjs` | B | HTTP path shared with deployed desktop/phone clients; send_request tool argument; stored result id prefix; wire actor/route value mirrored by fixtures. |
| `dev/checks/platform/windows/workspace-delivery-contract.cjs` | B | HTTP path shared with deployed desktop/phone clients; send_request tool argument; wire actor/route value mirrored by fixtures. |
| `dev/checks/platform/windows/workspace-dot-budget.cjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/platform/windows/workspace-folder-handoff.mjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/platform/windows/workspace-paged-continuation.cjs` | B | wire actor/route value mirrored by fixtures. |
| `dev/checks/platform/windows/workspace-permissions-contract.cjs` | B | HTTP path shared with deployed desktop/phone clients; send_request tool argument. |
| `dev/checks/platform/windows/workspace-shell-permissions-contract.cjs` | B | wire actor/route value mirrored by fixtures. |
| `dev/checks/plugin/harness/agent-company/management.mjs` | B | wire actor/route value mirrored by fixtures. |
| `dev/checks/plugin/harness/opencode-entry-contract.cjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/plugin/harness/superagent/README.md` | A | Migration note naming the retired components it replaces. |
| `dev/checks/plugin/harness/superagent/verify-conversation-delivery.mjs` | B | stored result id prefix. |
| `dev/checks/plugin/harness/test_opencode_harness.py` | B | Asserts the retired stored directory name is not created. |
| `dev/checks/plugin/model/README.md` | A | Dev note about the already-archived legacy harness and removed observation script. |
| `dev/checks/plugin/model/model-combinations.mjs` | B | wire or stored name exercised by fixtures. |
| `dev/checks/plugin/skill/prompt-pack.test.mjs` | B | Prompt profile lookup key (staff/reviewer) that packaged prompts and edited cards are stored under. |
| `dev/checks/plugin/skill/workflow-policy.test.mjs` | B | Reads the bundled version-1 tools.json keys this release still writes. |
| `dev/checks/plugin/standard/settings/shared-model-settings-ui.mjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/plugin/standard/tasks/activity/activity-contract.type-test.ts` | B | wire actor/route value mirrored by fixtures. |
| `dev/checks/plugin/standard/tasks/question-inbox-contract.mjs` | B | served web-bundle filename/selector kept for installed clients; wire actor/route value mirrored by fixtures. |
| `dev/checks/plugin/standard/tasks/question-inbox-fixture.mjs` | B | HTTP path shared with deployed desktop/phone clients; wire actor/route value mirrored by fixtures. |
| `dev/checks/plugin/standard/ui/account-ui-contract.mjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/plugin/standard/ui/control-contract.mjs` | B | wire or stored name exercised by fixtures. |
| `dev/checks/plugin/standard/ui/design-regression.mjs` | B | served web-bundle filename/selector kept for installed clients. |
| `dev/checks/plugin/standard/ui/optional-model-setup-contract.mjs` | B | Served DOM selector kept for installed web clients. |
| `dev/checks/plugin/standard/ui/phone-invitation-reopen.mjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/plugin/standard/ui/phone-workspaces-contract.mjs` | B | served web-bundle filename/selector kept for installed clients. |
| `dev/checks/plugin/standard/ui/plugin-pages-contract.mjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/plugin/standard/ui/refactor-check.mjs` | B | served web-bundle filename/selector kept for installed clients. |
| `dev/checks/plugin/standard/ui/run.js` | B | served web-bundle filename/selector kept for installed clients. |
| `dev/checks/plugin/standard/ui/superagent-management-contract.mjs` | B | served web-bundle filename/selector kept for installed clients. |
| `dev/checks/plugin/standard/ui/superagent-management-fixture.mjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/plugin/standard/ui/superagent-workspace-contract.mjs` | B | HTTP path shared with deployed desktop/phone clients; served web-bundle filename/selector kept for installed clients. |
| `dev/checks/plugin/standard/ui/workspace-originals-contract.mjs` | B | HTTP path shared with deployed desktop/phone clients; served web-bundle filename/selector kept for installed clients. |
| `dev/checks/support/desktop/saved-api-fixture.cjs` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/checks/support/pairing/sync-fixture-forward.py` | B | HTTP path shared with deployed desktop/phone clients. |
| `dev/fixtures/harness/run-agent-fixture.sh` | B | wire or stored name exercised by fixtures. |
| `dev/local/profile-template.example/workflow/tools.json` | B | Version-1 tools.json template still writes the retired keys; this release reads both, and the first Beta after the Stable that reads both may write the new keys. |
| `dev/maintenance/convert-chief-ledger.py` | A | Offline converter for the retired chief ledger; the old name is its input domain. |
| `dev/maintenance/desktop-preview.mjs` | B | Browser client selector served to installed clients. |
| `dev/maintenance/test_chief_papers.py` | A | Offline converter for the retired chief ledger; the old name is its input domain. |
| `dev/release/test_internal_build.py` | B | wire or stored name exercised by fixtures. |
| `docs/data/storage/card-management.md` | B | HTTP path shared with deployed desktop/phone clients. |
| `docs/logging/diagnostics/README.md` | B | Diagnostic event and field names recorded by older traces. |
| `docs/overview/engineering-contracts.md` | B | wire or stored name exercised by fixtures. |
| `docs/overview/mermaid.min.js` | A | Vendored third-party bundle; the English word staff refers to parser threads, not a role. |
| `docs/platform/windows/superagent-permission-save.md` | B | HTTP path shared with deployed desktop/phone clients. |
| `docs/plugin/harness/agent-company/superagent-conversation-delivery.md` | B | stored result id prefix. |
| `docs/plugin/standard/settings/plugin-pages.md` | B | HTTP path shared with deployed desktop/phone clients. |
| `docs/plugin/standard/settings/shared-model-settings.md` | A | Documents the retired settings migration key and how it is read. |
| `docs/plugin/standard/tasks/question-inbox.md` | B | served web-bundle filename/selector kept for installed clients. |
| `docs/runtime/user-files.md` | A | Documents the retired names and the upgrade step that migrates them. |
| `logging/diagnostics/src/DiagnosticContract.kt` | B | Diagnostic event name recorded by older traces. |
| `logging/diagnostics/src/DiagnosticVerifier.kt` | B | Diagnostic event name recorded by older traces. |
| `logging/diagnostics/test/DiagnosticDeliveryTest.kt` | B | Diagnostic event name exercised by fixtures. |
| `platform/android/src/settings/data/LegacyAndroidSettings.kt` | A | Migration or policy reader; the old names are the input it must recognise and convert. |
| `platform/android/src/sync/PhoneWorkspaceControl.kt` | B | paired-phone operation name. |
| `platform/android/test/sync/PhoneTaskAuthorityTest.kt` | B | paired-phone operation name. |
| `platform/windows/native/pet.cs` | B | HTTP path shared with deployed desktop/phone clients. |
| `platform/windows/public-sync/README.md` | B | wire or stored name exercised by fixtures. |
| `platform/windows/src/WindowsAgentLauncher.kt` | A | Historical session/endpoint retained for already-registered clients; no current launcher is renamed. |
| `platform/windows/src/WindowsAttemptTermination.kt` | B | wire actor/route value mirrored by fixtures. |
| `plugin/skill/alphaxiv-research/SKILL.md` | A | Finalised prompt text owned by the user; wording is intentionally not edited. |
| `plugin/skill/prompt-pack.json` | B | Prompt profile lookup key (staff/reviewer) that packaged prompts and edited cards are stored under. |
| `plugin/skill/prompts/roles/staff.md` | A | Finalised prompt text owned by the user; wording is intentionally not edited. |
| `plugin/skill/prompts/workflow/handoff.txt` | A | Finalised prompt text owned by the user; wording is intentionally not edited. |
| `plugin/skill/prompts/workflow/organize.txt` | A | Finalised prompt text owned by the user; wording is intentionally not edited. |
| `plugin/skill/prompts/workflow/plan.txt` | A | Finalised prompt text owned by the user; wording is intentionally not edited. |
| `plugin/skill/prompts/workflow/question-wording.txt` | A | Finalised prompt text owned by the user; the field name is not edited. |
| `plugin/skill/prompts/workflow/staff-skills.txt` | A | Finalised prompt text owned by the user; wording is intentionally not edited. |
| `plugin/skill/prompts/workflow/work.txt` | A | Finalised prompt text owned by the user; wording is intentionally not edited. |
| `plugin/skill/src/common/PromptPack.kt` | B | Prompt profile lookup key (staff/reviewer) that packaged prompts and edited cards are stored under. |
| `plugin/skill/src/jvm/PromptSources.kt` | B | prompt lookup key. |
| `plugin/skill/src/jvm/WorkerSkillCatalog.kt` | B | prompt lookup key. |
| `plugin/skill/test/kotlin/harness/prompts/PromptPackTest.kt` | B | wire or stored name exercised by fixtures. |
| `plugin/skill/test/kotlin/harness/prompts/PromptSourcesConfigureTest.kt` | A | Migration or policy reader; the old names are the input it must recognise and convert. |
| `plugin/standard/cards/ui/cards.js` | B | stored URL fragment. |
| `plugin/standard/cards/ui/source-storage.js` | B | HTTP path shared with deployed desktop/phone clients. |
| `plugin/standard/chat/src/history/WorkspaceDeliveryNaming.kt` | B | stored URL fragment; stored result id prefix. |
| `plugin/standard/chat/src/model/WorkspaceReplySummary.kt` | A | Finalised prompt text owned by the user; wording is intentionally not edited. |
| `plugin/standard/settings/ui/desktop-phone-assistant.js` | B | HTTP path shared with deployed desktop/phone clients. |
| `plugin/standard/settings/ui/desktop-phone-invitation.js` | B | HTTP path shared with deployed desktop/phone clients. |
| `plugin/standard/settings/ui/local-api-settings.js` | B | HTTP path shared with deployed desktop/phone clients. |
| `plugin/standard/settings/ui/settings.js` | B | HTTP path shared with deployed desktop/phone clients. |
| `plugin/standard/settings/ui/tool-plugins.js` | B | HTTP path shared with deployed desktop/phone clients. |
| `plugin/standard/tasks/ui/activity/activity.js` | B | Served DOM selector kept for installed web clients. |
| `plugin/standard/tasks/ui/workspace/superagent-workspace.js` | B | served web-bundle filename/selector kept for installed clients. |
| `plugin/standard/tasks/ui/workspace/workspace-chief.js` | B | stored URL fragment; served web-bundle filename/selector kept for installed clients; wire actor/route value mirrored by fixtures. |
| `plugin/standard/tasks/ui/workspace/workspace-material-picker.js` | B | wire or stored name exercised by fixtures. |
| `plugin/standard/tasks/ui/workspace/workspace-mentions.js` | B | wire or stored name exercised by fixtures. |
| `plugin/standard/tasks/ui/workspace/workspace-organization-review.js` | B | wire or stored name exercised by fixtures. |
| `plugin/standard/tasks/ui/workspace/workspace-originals.js` | B | wire or stored name exercised by fixtures. |
| `plugin/standard/tasks/ui/workspace/workspace-reports.js` | B | stored URL fragment; served web-bundle filename/selector kept for installed clients. |
| `plugin/standard/ui/resources/css/app.css` | B | served web-bundle filename/selector kept for installed clients. |
| `plugin/standard/ui/resources/index.template.html` | B | served web-bundle filename/selector kept for installed clients. |
| `plugin/standard/ui/resources/js/app.js` | B | stored URL fragment. |
| `plugin/standard/ui/resources/js/core/appearance.js` | B | served web-bundle filename/selector kept for installed clients. |
| `plugin/standard/ui/resources/js/core/workspace-client.js` | B | HTTP path shared with deployed desktop/phone clients. |
| `runtime/api/src/capability/Capability.kt` | A | Reads the retired actor wire spellings from older clients and traces. |
| `runtime/api/src/io/RetiredNames.kt` | A | Migration or policy reader; the old names are the input it must recognise and convert. |
| `runtime/api/src/workflow/PhoneTaskOperations.kt` | B | paired-phone operation name. |
| `runtime/api/test/workflow/PhoneTaskOperationsTest.kt` | B | paired-phone operation name. |
| `runtime/permissions/resources/workflow/tools.json` | B | Bundled version-1 tools.json still writes the retired keys; this release reads both, and the first Beta after the Stable that reads both may write the new keys. |
| `runtime/permissions/src/WorkflowPolicy.kt` | B | wire or stored name exercised by fixtures. |
| `runtime/permissions/test/workflow/WorkflowPolicyTest.kt` | A | Migration or policy reader; the old names are the input it must recognise and convert. |
| `tests/plugin/harness/superagent/panel/superagent-panel-contract.mjs` | B | wire or stored name exercised by fixtures. |
