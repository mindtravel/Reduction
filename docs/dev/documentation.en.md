# Documentation

Project docs use Markdown and Mermaid, filed by source module. Chinese is the source of truth. English versions keep the same structure; the documentation check lists untranslated pages instead of leaving half-finished English.

## Structure

Current docs keep only entry points, architecture, plugins, runtime, platforms, data, services, and development notes. Historical designs, legacy notes, and verification records go to the archive; entry points do not link the archive, and the archive does not point at deleted current paths.

Every first-level directory under `docs/` must match a real module directory in the repository. `overview`, `archive`, and `dev` are documentation-only exceptions. Add or adjust documentation directories when modules change; update links when modules move, split, or are deleted.

## Writing

When adding a design or explanation:

1. start with what the user encounters and what the system does;
2. use a short diagram when a cross-end or branching flow exists;
3. put terms, implementation notes, and acceptance details after the explanation.

For a set of flow diagrams, use an overview diagram for the core relationships, then one sub-diagram per topic. Make the common path large and solid; highlight completed states in a dark color. Draw failure, retry, or alternate paths with smaller text and thin dashed lines. Keep result-changing branches in the diagram; put format lists and platform details below it.

## Separate behavior from tests

Docs describe behavior, design, and state machines. Tests follow their own directory layout. The body does not reference centralized test directories, test class names, or test paths, and does not treat tests as the only audience.

When explaining how to verify, state the observable result and edge identifier so a reader can check the actual UI, model request, host receipt, or storage. Check locations are managed by the test layout and maintainers.

## Links

- Relative links must resolve to real files or anchors.
- Do not link moved or deleted paths; keep historical material in the archive and use plain text when needed.
- Keep external links at their original addresses; do not use shorteners or guessed URLs.
- Images and attachments stay with their module; do not pile resources at the docs root.

## Chinese and English

- Chinese sources and `.en.md` translations live together and keep matching structure.
- Protocol fields, code examples, edge identifiers, and file paths stay unchanged.
- When Chinese changes, mark the English version as needing synchronization; list untranslated pages in the documentation check.
- Do not present Chinese text as English. When synchronization is impossible, mark the missing translation instead of leaving half an English page.
- The English README keeps the same sections and entry order as the Chinese README.

## Checks

The documentation check runs from the centralized test entry and verifies at least:

1. every relative link resolves;
2. first-level paths under `docs/` match real module directories, except documentation-only directories;
3. current prose no longer uses the old company and role narrative; archive and migration notes are exempt;
4. untranslated pages are listed without failing current Chinese docs;
5. README and main entry sections stay aligned.

Run the check after editing docs. Fix failures by link, path, or wording; do not hide a broken link by deleting its text. A historical link that cannot be kept becomes plain text.

## Archive

The archive keeps historical designs, failure records, verification evidence, and old entry notes. Archived files may reference each other and describe paths from their time, but must not link to deleted current paths. Current entries, architecture, and development docs do not link the archive; when history matters, write “the archive keeps this record”.

Migration notes may keep old names and directories to explain data or behavior changes; current docs do not copy those names.
