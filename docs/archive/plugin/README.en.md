# Plugin protocol review

Review how each plugin connects to the host, obtains permissions, and handles failure. The links distinguish current interfaces, runtime conventions, and designs that still need implementation. Protocol fields and code examples keep the same names in both languages.

## Review order

| Order | Decision to review | Entry point | Status |
| --- | --- | --- | --- |
| 1 | What a package can declare; installation, activation, updates, and revocation | [Capability package API v1](../runtime/loading/capability-packages.md) | Current interface |
| 2 | How models receive instructions, tools, arguments, and receipts | [Model harness protocol v1](harness/model-harness-protocol.md) · [Model and Harness boundaries](model/model-harness-boundary.en.md) | Current interface and adapter state diagrams |
| 3 | Tool scope and write ownership for Assistant, Chief, and Staff | [Roles and tools](tool/agent-tools.md) | Current assembly guide; not a complete tool developer reference |
| 4 | Evidence preserved during handoff, recovery, delivery, and final notification | [Stage inputs and permissions](harness/harness-loop-contract.md) · [Known gaps](harness/harness-loop-cases.md) | Target specification alongside implementation checks; sections identify their status |
| 5 | Starting, stopping, and recovering a separate OpenCode session | [OpenCode Harness](harness/opencode.md) | Separate session protocol, distinct from Company work orders |
| 6 | How prompts and Skills are assembled for each role | [Resource assembly](harness/harness.md#阶段一资源和状态) · [Package declaration](../../../plugin/skill/prompt-pack.json) | Bundled resources, not installable JSON capability packages |
| 7 | Complete control styling and cross-platform skin packaging | [Form control visual contract](skin/form-controls.en.md) · [Adding a skin](../dev/DEVELOPMENT.en.md#adding-an-interface-skin) · [Validator](../../../dev/build/build-skins.mjs) | Build-time interface |

For shared contracts in `runtime/api`, composition in `app/assembly`, and the generic loop in `runtime/lifecycle`, start with [source ownership and session boundaries](model/model-harness-boundary.en.md#source-ownership).

## What to check in every protocol

1. Identify the purpose, caller, and executor.
2. Include complete request and response examples whose fields match actual declarations.
3. Pass the permission scope to the model and recheck it at execution and commit.
4. Define cancellation, failure, retry, and uncertain outcomes with stable operation identities.
5. Preserve readable artifacts, versions, and receipts, and return notifications to the original conversation.
6. Observe results through production entry points instead of testing only a sample JSON object.

## References still to be completed

Discovery through `ChatToolProvider`, repeatable operations, `ToolExecution` status, error codes, images, and receipts are still spread across source files. The role table does not replace these contracts. [Tool interface](../../../runtime/loading/src/tool/ChatTool.kt) · Provider interface](../../runtime/loading/src/tool/ChatToolProvider.kt)

The site indicates whether a translation matches the current Chinese source. A pending or missing translation does not change the protocol's status. Review current behavior against both implementation and tests. [Documentation language rules](../dev/documentation-languages.md)
