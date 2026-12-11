# Tool groups and the one authorization decision

Install a search plugin and the worker can search at once; the main session is read-only, so it never receives the card-writing group. A plugin says which tools it offers and whether each is a read or a write; the host collects them into groups. When a ticket is accepted it carries group names, not a second copy of the tool list. Before anything runs, one function answers: "given this ticket grant, this workspace grant and this tool, may it run?"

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
- **Reads and writes of one provider are always two groups.** The main session carries only read groups such as `card.read`, `workspace.read` and `harness.main.read`, so it cannot reach `card.mutate`. `search_cards`/`read_card` are in `card.read`; `card`/`card_files`/`organize_cards` are in `card.mutate`.
- **Harness groups come with the role: `harness.<role>.read|mutate`.** The main session and the worker each get the groups of their own role; no second copy of the orchestration tool names is kept.
- **One MCP server is its own groups: `mcp.<server>.read|mutate`.** The server name is part of the id, so two servers do not merge just because both are `mcp`.
- **The registering party supplies the members.** `ToolGroup.of(tools)` reads provider and risk from each `ChatTool.metadata`; the members are those tools' own names. No second handwritten membership table is allowed. `ToolGroupCatalog` keeps one membership per group id and refuses a conflicting re-registration.
- **An unknown group is always refused.** The decision takes the set of registered group ids; a group named by a ticket or a tool that was never registered does not pass just because the name looks familiar.

## Old format and downgrade

`TicketGrant` gains `groups`; the retired `capabilities` field stays and is still read:

- An old row with only `capabilities` still opens. `LEGACY_ALL` (`*`) still means "keep the old workspace gate", so the result is exactly the pre-upgrade one.
- The new format writes `groups` when it is non-empty. The old `capabilities` field is never rewritten.
- **An old release cannot read a new row that contains `groups`.** `fromJson` strictly refuses unknown top-level keys, so `TicketGrantStore.readEntriesStrict` throws instead of silently reading an empty grant. As the task requires, no downgrade migration is added; to roll back, back up the file and rebuild the ticket grants in the old shape.
- An old row has no `groups`, so a migrated old ticket can still be written back in the old shape; freshly accepted tickets write groups.

## Test

`runtime/tool/test/registry/ToolAuthorizationTest.kt` drives the real `ToolGroup`, `TicketGrant` and decision function to produce the TG01–TG08 records in `runtime/tool/build/tool-groups-trace.json`. [`dev/checks/runtime/tool/tool-groups.mjs`](../../dev/checks/runtime/tool/tool-groups.mjs) reads the state diagram from the Chinese page's "授权判定" section and feeds the records to the [generic state-machine suite](../../dev/checks/support/model/README.md); `verifyCoverage` checks every reachable edge, and one deliberately wrong observation proves the comparator rejects it.

`runtime/loading/test/tool/ToolGroupTest.kt` covers group ids, the read/write split, harness roles, MCP servers and membership that only comes from registration. `runtime/permissions/test/TicketGrantTest.kt` covers the old format, unknown keys and group serialization.
