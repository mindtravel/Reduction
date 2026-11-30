# Model and Harness boundaries

Switching a supervisor to DeepSeek must preserve its requirement to submit a validated plan. DeepSeek's default thinking mode does not accept forced tool selection. The model layer chooses a valid request, and the Harness continues to validate the actual result. Ordinary text does not satisfy a required tool result; correction is bounded.

This contract covers conversations, supervisor queries and submissions, material pages within a Staff attempt, and local or paired model endpoints. Model and thinking preferences come from configuration. Host tools remain subject to host authorization and execution.

```mermaid
flowchart TD
    B["Business role and selected model configuration"] ==> H["Harness · orchestration and result validation"]
    H ==> M["Shared model contract"]
    M ==> P["Model plugin · capabilities and private state"]
    P ==> W["Transport · requests, streams and cancellation"]
    H --> T["Tool port · authorization, execution and receipts"]
    T --> H
    H ==> R["Validated result"]
    classDef done fill:#174c4c,color:#fff,stroke:#123f3f,stroke-width:3px;
    class R done;
```

## Source ownership

| Location | Responsibility and dependencies |
| --- | --- |
| `runtime/api` | Messages, declarations, semantic requirements, sessions, capability decisions, errors and observation ports. No application, host, HTTP-client or provider implementation dependency. |
| `plugin/model/adapters` | Provider constraints, wire formats, stream parsing, private continuation and remote cleanup. Depends on shared contracts and declared foundational libraries, never on application or Harness implementations. |
| `runtime/lifecycle` | Tool loops, complete-response checks, result validation and bounded semantic correction. Uses model sessions and tool ports without interpreting settings or provider fields. |
| `runtime/assembly` and platform composition | Binds role configuration to models and connects tools, storage and diagnostics through module APIs. Owns task and node-attempt lifetimes. |

`:plugin:model:adapters` and `:runtime:lifecycle` are separate compiled modules and do not depend on each other; their shared contracts belong to `:runtime:api`. Host-specific glue belongs in `:runtime:assembly` or platform composition. Additional source directories, duplicate implementations, reflection and host class loaders cannot bypass these boundaries. Existing public entry points may retain thin adapters; request compatibility and loop behavior have one implementation.

## Requirements and capability decisions

Business code supplies messages, allowed tools and output requirements. Composition binds credentials and provider options to a session. The generic loop does not interpret those settings. The model layer resolves the call strategy before sending and preserves the semantic requirement for Harness validation.

| Combination | Wire behavior | Required observation |
| --- | --- | --- |
| DeepSeek default/enabled thinking with required tools | Preserve the mode and send `tool_choice=auto` | Only actual, declared, valid calls satisfy the requirement. |
| DeepSeek explicitly disabled thinking with required tools | Send native `tool_choice=required` | Still validate names, arguments, association and complete termination. |
| Optional tools | Use the provider's supported ordinary tool mode | Validate text and tool calls against the current contract. |
| Final reply without tools | Omit tool declarations | Use prior receipts and reject new tool calls. |
| Unsupported capabilities, parameters or binding | Reject before sending | Zero HTTP requests and zero tool effects. |

Capabilities describe combinations and effective defaults, not merely independent thinking/tool booleans. Common Chat Completions encoding can be reused while provider rules remain in their plugins. Selecting wire `auto` does not weaken required-tool semantics. Adapters do not add hidden inference rounds or execute tools.

### Model call state machine

```mermaid
stateDiagram-v2
    state "Semantic request received" as Input
    state "Binding and strategy resolved" as Ready
    state "Awaiting complete model response" as Awaiting
    state "Valid calls ready for handling" as Tools
    state "Output requires correction" as Correction
    state "Result validated" as Accepted
    state "Rejected or failed" as Rejected
    state "Local request cancelled" as Cancelled
    [*] --> Input
    Input --> Ready: MA01 Resolve binding and requirement
    Input --> Rejected: MA02 Reject unsupported request before send
    Ready --> Awaiting: MA03 Send native constraint<br/>MA04 Send host-validated constraint
    Awaiting --> Tools: MA05 Receive complete valid calls
    Awaiting --> Correction: MA06 Receive output violating the requirement
    Correction --> Ready: MA07 Correct within remaining budget
    Correction --> Rejected: MA08 Exhaust correction budget
    Awaiting --> Rejected: MA09 Observe incomplete stream
    Awaiting --> Cancelled: MA10 Cancel and end local request
    Tools --> Ready: MA11 Return actual tool receipts
    Awaiting --> Accepted: MA12 Accept an allowed final answer
    Tools --> Accepted: MA13 Accept a validated terminal form
    Accepted --> [*]
    Rejected --> [*]
    Cancelled --> [*]
```

MA01–MA04 inspect the binding, effective mode and actual outbound bytes. Unsupported combinations fail before HTTP. MA05 and MA09 require a terminal event: complete-looking JSON does not establish a complete stream. Unknown calls, duplicate IDs, invalid arguments and truncated output cannot cause tool effects. MA11 preserves actual result IDs and checks authorization before execution.

The shared `ModelLoop` advances supervisor queries, material pages and submission correction. Roles supply declarations, authorization, actual reads and business validation callbacks. MA11 appends an actual result under each valid call's original ID. Business rejection returns an error receipt; a submission or read postponed in a mixed batch returns an explicit deferred receipt. Invalid protocol output has no execution receipt. Material and correction context is appended without rewriting earlier user messages.

The entire supervisor stage has one correction budget, including all pages. Queries and material reads have no cumulative allowance: declarations remain available beyond the former 24 rounds, and Chief decides whether to continue or submit from actual receipts. The public model HTTP endpoint remains one inference; missing required calls are rejected and the caller owns correction. Assistant and Staff do not stop or trigger an extra no-tool reply because of accumulated rounds; explicitly tool-free requests retain their permission contract. Capability, output-contract and network failures have distinct categories and do not cause unlimited retries.

## Sessions and continuation

A conversation run, a complete supervisor query/correction stage, and a Staff node attempt each own a session. Material pages, queries, corrections and the final no-tool reply borrow it without closing it. The owner closes it on success, failure or cancellation.

Provider reasoning and remote leases belong to private model-plugin state. Harness does not interpret `reasoning_content` or vendor lease fields. HTTP and paired endpoints forward opaque continuation values; the adapter validates provider, model and call association before sending. Changing model or importing unrelated state is rejected.

```mermaid
%%{init: {"layout":"elk","state":{"useMaxWidth":false,"rankSpacing":80,"nodeSpacing":80}}}%%
stateDiagram-v2
    direction LR
    state "No session yet" as Fresh
    state "Session active" as Active
    state "Local session closed" as Closed
    [*] --> Fresh
    Fresh --> Active: MS01 Open and bind session
    Active --> Active: MS02 Commit complete response state<br/>MS03 Import matching continuation<br/>MS04 Reuse across queries pages and correction<br/>MS05 Discard failed or truncated candidate state<br/>MS06 Reject mismatched continuation
    Active --> Closed: MS07 Close after success failure or cancellation
    Closed --> Closed: MS08 Close again without releasing twice<br/>MS09 Reject calls after closure
```

Only complete successful responses commit continuation state. Failure or truncation leaves the last valid state intact. Final no-tool replies may release an unneeded remote tool lease without destroying context required for that reply.

Close is idempotent and further calls fail. Cleanup failure remains observable and cannot be presented as confirmed remote termination. Preserve a primary failure together with any cleanup failure. Private reasoning is excluded from user-visible text, tool results and ordinary diagnostic text.

## Combination verification

1. A local HTTP/SSE fixture independently rejects invalid combinations. Cover default/enabled/disabled DeepSeek thinking against required/optional/no tools, inspecting actual bytes and unchanged mode preferences.
2. Run the same generic Harness tool flow with DeepSeek, DSH and Responses-family adapters; read back execution counts, IDs, receipts and answers.
3. Exercise the production supervisor entry through the same public driver for queries, card reads, structured submission and one correction. Compare its observed messages, call IDs and requirements with every model HTTP request. Material reads return the actual page under the original call ID. A business rejection of a valid call preserves that call and its real rejection receipt in the next request. Mixed query/read/submission batches execute only queries and explicitly defer the other calls. One correction budget spans the entire stage, including pagination; more than 24 actual queries still leave query and submission tools available with every real receipt preserved.
4. Exercise Staff pagination beyond the former allowance with retained receipts and continuation. Structured Chief supervision chooses continuation, adjustment or completion; user cancellation and revocation still take effect promptly.
5. Inject truncation, duplicate/unknown calls, invalid arguments, cancellation, model changes and cleanup failure. Observe HTTP calls, real effects and releases independently.
6. Check actual Gradle dependencies, compilation ownership and references, with negative controls for illegal dependencies, mixed source directories and provider-field leakage. Include the gate in `verifyRelease`.

The supervisor HTTP fixture covers all three DeepSeek thinking modes and Dot pagination, business correction and invalid-argument correction. Ordinary Responses messages explicitly use `type: message`; tool outputs must match actual pending calls, and appended user text cannot replace a tool receipt. After Dot rejects a candidate, one HTTP timeline proves that the old lease is released before a new lease is created, without replaying or fabricating a receipt for the invalid call. The checker parses actual responses and cross-checks them against emitted calls and driver observations. Negative controls remove or alter receipts, call IDs, material contents, deferred outcomes, correction budgets and release order.

Use isolated data and synthetic markers. The original HTTP 400 identifies the missing MA03/MA04 decision; personal reimbursement data is not replayed. The temporary disabled-thinking configuration remains a user setting. The implementation must independently pass default and enabled-thinking cases.

### Compiled module checks

Run `:verifyPluginBoundaries`. Gradle exports resolved production dependencies, compiler source roots and independent class outputs. The checker reads bytecode references without loading application classes. Tool implementations with build files under `plugin/tool` compile in their own modules and enter composition through public capabilities; there is no exception permitting their sources to be compiled in the application. Here core, model and harness mean `:runtime:api`, `:plugin:model:adapters` and `:runtime:lifecycle`.

The `sourceOwners` report lists `id`, `directory`, `sourceRoots` and `sourceFiles` for registered production modules. Gradle derives these from production Kotlin and Java source sets and `JavaCompile` inputs. Compiled classes establish ownership first; source ownership fills in the remaining types. An unresolved reference in the project namespace `com/mindtravel/reduction/` fails BM03 instead of being treated as an external dependency. Missing, duplicate or invalid owner entries reject the report before reference checks.

| ID | Observable rejection |
| --- | --- |
| BM01 | Core depends on HTTP or business modules, model and harness depend on one another, or a production configuration resolves another forbidden module transitively. |
| BM02 | Compiler sources belong to another module, or application srcDirs compile core, model or harness implementation sources again. |
| BM03 | Compiled type references cross the boundary, even when a dependency report omits that reference. |
| BM04 | Neutral modules contain provider wire fields or use reflection or dynamic class loading to bypass dependencies. |
| BM05 | Two modules emit the same production class. Missing independent outputs also fail closed. |

The negative controls in dev/checks/integration/module-boundaries.test.mjs inject these invalid graphs and bytecode references. The root gate runs both the real boundary check and its controls. Reports are written under build/reports/plugin-boundaries/.
