# Skills and prompts

Skills provide reusable operating guidance for specific work; prompts define agent responsibilities and constraints at each stage. Both ship with capability packages, are assembled by role and task, and do not copy bodies into each host.

## Prompt resources

`PromptPack` represents resources and versions with `PromptResource(id, sha256, source)` and `id@sha256`. A prompt identity has three parts:

| Name | Content | Constraint |
| --- | --- | --- |
| Definition | `promptId`, resource kind, required or optional, composition position, format | Generated from package declaration; rename does not change id |
| Version | `promptId@sha256`, source card id, immutable body | Same name may coexist; body has one editing source |
| Binding | `promptId → selected version` with binding version and basis | One official selection per library; conflicts list candidates |

Base guidance, user additions, orchestrator planning, worker execution, handoff, and skills stay independent so they can be edited, bound, and combined separately. Declarations distinguish ordinary prompts from skills; description is not used to guess the type.

The install package provides initial versions for a new library; the personal library records the adopted body and version. A new paired device reads the library version; upgrades provide candidates, while the library still selects the official version. Users save drafts on the existing page, and enabling validates the current selection and saves body plus new selection in one step.

At runtime, prompts are read from the personal library by `promptId`. When the body is not yet synced, show pending or unavailable; the executing process takes the saved version from the ticket. Role and task type choose prompts, while device and executor paths, permissions, and tools travel through task parameters and capability declarations.

## Skill assembly

Skills contain steps, checkpoints, common commands, and role boundaries. When assembling:

- send only the skills the current task needs;
- generate skill and tool declarations from the same package resources; do not hand-write copies in hosts;
- keep skill bodies verbatim, including protocol fields, code examples, and edge identifiers;
- file new skills with their module; when an old skill leaves packaging, keep its source and migration note.

## Working principles

### One overarching principle: entropy-reduction efficiency

Use as little change, communication, and waiting as possible to make system state clearer. Reuse existing implementations rather than starting another; check facts rather than guess; finish in one pass rather than splitting into multiple handoffs.

### Role boundaries

- **assistant** understands the user's goal, saves the original message, hands work to a workspace, and returns results to the original conversation.
- **orchestrator** reads the request, decides acceptance, plans, dispatches, verifies delivery, and brings decisions back to the user.
- **worker** uses approved models, tools, and directories for one round and returns results, evidence, and open questions.

Each role does only its own job. The orchestrator does not invent worker results; the worker does not widen workspace permissions; the assistant does not describe “queued” as “delivered”.

### Funnel principle

Broad to narrow:

1. Confirm the goal and deliverable before choosing a method.
2. Read existing material and directories before searching or creating.
3. Do the smallest verifiable step before expanding.
4. Check facts and receipts before concluding.
5. Narrow to the one result the user actually needs.

### Parallel edits in one project

When several workers change one project at once, divide by directory or file boundary. If edits must overlap, stop and report; the orchestrator adjusts order rather than resolving conflicts by overwriting.

## Reporting and acceptance

Give the usable result first, then evidence and limits:

- success: where the deliverable is, how to open it, what was verified;
- failure: the first deviating step, expected versus actual, next options;
- incomplete: list what was not done and why, without hiding gaps behind “mostly complete”.

Acceptance reads the actual UI, model request, host receipt, or storage. A passing test does not mean installation transitions, real models, or device journeys are complete; record those separately.

## Code changes

1. Locate the first deviating edge and record expected versus actual.
2. If the docs already state the expectation, add a reproduction and fix the implementation.
3. If the docs lack the case or product behavior changed, update docs and examples first, then tests and implementation.
4. Do not delete, skip, or relax existing assertions to pass; if the test itself is wrong, say so instead of changing it unilaterally.
5. Put tests where the owning module requires them, and move tests and documentation links together with code.
