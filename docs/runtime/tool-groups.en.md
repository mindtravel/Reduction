# Tool groups and the one authorization decision

Install a search plugin and the worker can search at once; the main session is read-only, so it never receives the card-writing or shell groups, but it does receive the workspace-reading group. A plugin says which tools it offers and whether each is a read or a write; the host collects them into groups. When a ticket is accepted it carries group names, not a second copy of the tool list. Before anything runs, one function answers: "given this ticket grant, this workspace grant and this tool, may it run?"

This page starts with what a person sees, then explains how groups are named, how the decision flows and how old data is read. Code changes stay under `runtime/**`; moving plugins, the desktop host and Android to these interfaces belongs to the follow-up tasks.

## From registration to a decision

```mermaid
flowchart TB
  P["Plugin hands over tools<br/>provider + risk + name"] ==> G["Host groups by provider + read/write"]
  T["Ticket accepted<br/>stores group names"] ==> D{"One decision function"}
  G ==> D
  W["Workspace grant<br/>denyTools and the rest"] ==> D
  D ==>|group granted and workspace allows| Y["Allow"]
  D ==>|workspace denies| N["Deny: workspace beats the group"]
  D ==>|group not granted or unknown| N2["Deny: group not granted"]
  classDef main fill:#174c4c,color:#fff,stroke:#123f3f,stroke-width:3px;
  class G,T,D main;
```

The list the model sees and the call that actually runs ask the same decision: `WorkspaceToolCatalog.enabled` asks `requireEnabled` for each name, and execution asks again. A group only connects "what the plugin provides" with "what the ticket was granted"; there is no third list.

## Group names

- **Ordinary providers: `<provider>.read` or `<provider>.mutate`.** A read risk goes to `read`; mutate and irreversible go to `mutate`. Examples are `card.read`, `card.mutate`, `workspace.read` and `plugin.mutate`.
- **Reads and writes of one provider are always two groups.** The main session carries exactly the read groups `harness.main.read`, `card.read` and `workspace.read`, so it cannot reach `card.mutate` or `workspace.mutate`. `search_cards`/`read_card` are in `card.read`; `card`/`card_files`/`organize_cards` are in `card.mutate`; `read`/`workspace_summary` are in `workspace.read`; `shell` is in `workspace.mutate`.
- **Harness groups come with the role: `harness.<role>.read|mutate`.** The main session and the worker each get the groups of their own role; no second copy of the orchestration tool names is kept.
- **One MCP server is its own groups: `mcp.<server>.read|mutate`.** The server name is part of the id, so two servers do not merge just because both are `mcp`.
- **The registering party supplies the members.** `ToolGroup.of(tools)` reads provider and risk from each `ChatTool.metadata`; the members are those tools' own names. No second handwritten membership table is allowed. `ToolGroupCatalog` keeps one membership per group id and refuses a conflicting re-registration.
- **An unknown group is always refused.** The decision takes the set of registered group ids; a group named by a ticket or a tool that was never registered does not pass just because the name looks familiar.

## The main session reads workspaces

The main session and the worker share `WorkspaceReadTool`, `WorkspaceSummaryTool` and the `workspace.read` group. Only the scope differs: a worker reads and writes the workspaces its ticket names, while the main session reads **every authorized folder read-only**. It has no `shell`, `card`, `todo` or `workspace.mutate`; writing and running commands still go through a ticket.

The main session names a workspace the same way it names one when dispatching; no disk path is exposed. The root reference stays `workspace/source`:

- The root `workspace/source` lists workspace names (40 per page with `nextOffset`). Each entry is a directory with a ref like `workspace/source/path/<workspace>`.
- Directories and files keep the same shape: `workspace/source/path/<workspace>/<relative path>`. Continue with the returned `workspace/source/version/<digest>/<workspace>/…`.
- A missing or unauthorized name answers "workspace missing or unauthorized"; it never falls back to another folder.
- Application-private folders and credential-shaped files keep the `WorkspaceSourcePages` exclusions (`.git`, `.ssh`, `.env` except samples, `*.key`, `*.pem`, `*.sqlite3` and so on): they are neither listed nor readable by reference.
- When a drive root (`C:\`, `D:\`) is authorized, listing shows one level in pages and never scans recursively. Several authorized folders appear side by side by name.

This adds no state-machine edge: the main session's start, dispatch and fork states are unchanged; only `READ_ONLY_GROUPS` gains the already-registered `workspace.read`.

## Old format and downgrade

`TicketGrant` gains `groups`; the retired `capabilities` field stays and is still read:

- An old row with only `capabilities` still opens. `LEGACY_ALL` (`*`) still means "keep the old workspace gate", so the result is exactly the pre-upgrade one.
- The new format writes `groups` when it is non-empty. The old `capabilities` field is never rewritten.
- **An old release cannot read a new row that contains `groups`.** `fromJson` strictly refuses unknown top-level keys, so `TicketGrantStore.readEntriesStrict` throws instead of silently reading an empty grant. As the task requires, no downgrade migration is added; to roll back, back up the file and rebuild the ticket grants in the old shape.
- An old row has no `groups`, so a migrated old ticket can still be written back in the old shape; freshly accepted tickets write groups.

## Test

`runtime/tool/test/registry/ToolAuthorizationTest.kt` drives the real `ToolGroup`, `TicketGrant` and decision function to produce the TG01–TG08 records in `runtime/tool/build/tool-groups-trace.json`. [`dev/checks/runtime/tool/tool-groups.mjs`](../../dev/checks/runtime/tool/tool-groups.mjs) reads the state diagram from the Chinese page's "授权判定" section and feeds the records to the [generic state-machine suite](../../dev/checks/support/model/README.md); `verifyCoverage` checks every reachable edge, and one deliberately wrong observation proves the comparator rejects it.

`runtime/loading/test/tool/ToolGroupTest.kt` covers group ids, the read/write split, harness roles, MCP servers and membership that only comes from registration. `runtime/permissions/test/TicketGrantTest.kt` covers the old format, unknown keys and group serialization. `app/desktop-superagent-host/test/BetaDispatchIntegrationTest.kt` drives a real beta master request: `read`/`workspace_summary` are offered, a file is read by workspace name, write groups still answer `GROUP_NOT_GRANTED`, unauthorized folders and private files stay unreadable, and a drive-root listing is paged.
