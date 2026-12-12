# Cards

CARD organizes content through one body and attachment references. Text, tables, PDFs, images, audio, and video can be read, edited, annotated, publicly exported, and delivered. **A CARD is one delivery unit: export a PDF plus hyperlinked attachments; the ZIP delivery package contains no card source.**

## Three parts

1. **Protocol** defines official components, fields, and writing rules.
2. **Card body** is the only source for each card: complete HTML, native SVG, and attachment references. The component catalog is generated from the source.
3. **Rendered result** is produced by the official renderer from body and attachments. Author view keeps private annotations; public export applies privacy filtering.

Markdown is for import and export only. Old bodies are converted to CARD HTML by the shared document converter before entering the component catalog, renderer, and editor; the first real edit saves the new format, and opening an old card does not rewrite it in bulk.

## Components

Cards store standard HTML. Components use native elements and a few data attributes; body and tables edit in place. Source stores content, units, and sources; graphics are generated in the preview document.

| Component | Source convention | Editing |
| --- | --- | --- |
| Native vector | svg inside figure; write field `svg` with text or tspan labels | show whole image; update text through source |
| Local file link | `<a data-path="...">` | desktop reveals the file in the file manager |
| Data table | table; caption states period and unit, th names columns or rows | edit title or cell directly |
| Share chart | `table data-chart="share"` | edit second column, recompute shares |
| Bar chart | `table data-chart="bar"` | edit second column, redraw by maximum |
| Image | `img data-attachment="media:ID"`, alt describes the image | write caption in figcaption |
| Audio | `audio controls preload="metadata" data-attachment="media:ID"` | caption source in figcaption |
| Video | `video controls playsinline preload="metadata" data-attachment="media:ID"` | caption source in figcaption |

Charts read only tbody, one label and one non-negative value per row, with the unit in the title. Empty, negative, all-zero, or non-two-column tables keep their original table. Ordinary tables may contain negatives and multiple columns. The host returns an attachment ID after saving a file.

## Attachment package

The attachment converter turns an original into a CARD body component that can be read on its own while keeping the original reference. Inserting into an empty card, an existing position, or the end uses the same rule. A card with only one attachment must display on the normal reading page.

| Input | Readable content |
| --- | --- |
| Word (.doc, .docx) | paragraphs, headings, tables in order |
| CSV, TSV | rows by encoding, delimiter, and quoting; keep empty fields, embedded newlines, leading zeros |
| Excel (.xls, .xlsx) | tables per sheet, keeping sheet names |
| PDF, plain text, Markdown, HTML | pages, body, or document structure by type |
| Images, audio, video, other | media components when supported; otherwise file name and original download |

A complete ZIP follows the card attachment list: card body, every mounted original under `attachments/`, and `manifest.json` with attachment ID, original name, relative path, size, and SHA-256. Attachments not inserted into the body are still included. Same-name attachments get different package paths while the manifest keeps original names. Package paths must not escape the target directory.

Dropping or selecting a local file mounts it. Mounting stores original bytes, original name, byte count, and media type. A file exists independently of the body; multiple references still point to the same attachment ID. A parse or preview failure still leaves the original readable and exportable.

Multilingual PDFs use `section[data-pdf-group]`; each version has a `p[data-pdf-version]` containing one attachment link. Page annotations use `blockquote[data-pdf-note]` with the attachment, page, optional quote, and editable annotation. PDF originals ship with the card package.

## Export

Desktop export runs through the `card` tool. Each export uses the same current body snapshot, including edits not yet auto-saved. Export is read-only and excludes toolbars, edit marks, cursors, and internal attachment IDs.

| Format | Delivery |
| --- | --- |
| HTML | standalone file with styles, tables, charts, and embedded attachments; media works offline |
| Markdown | UTF-8 `.md` with headings, lists, quotes, links, captions, and data tables; attachments in adjacent `assets`, packed as ZIP when needed |
| PDF | shared rendering paginated; searchable copyable text, repeated table headers across pages, static media |
| PNG | continuous long image by default; split vertically when above encoder limits, with no missing or overlapping pixel rows |

Local absolute path links work only on devices that own the path. Export keeps author-entered labels and does not read or pack link targets; files that must travel with the report should be card attachments. Missing attachments are reported by name instead of producing a seemingly complete deliverable.

## Private annotations

The author sees annotations on the original card with a gray background and dashed border. Share, body copy, and export remove annotations while keeping other text. HTML and Markdown share one inline form:

```html
<p>Finished the first test today.<span data-card-privacy="note">Remember to change earphones.</span></p>
```

`<card-date>` keeps the date text. `<card-private>` is the CARD privacy container and may wrap paragraphs, tables, images, audio, video, source, and PDF, including multiple lines and nesting; public output removes the whole private subtree and originals that cannot be delivered. Editing a component can mark it private or unmark the selected layer.

The local `.private-roots.json` stores private paths chosen by the author; each entry matches a full card name and every child path. Private scope wins over inline annotations. `.sharing-policy.json` uses `annotatedRoots`, `publicRoots`, and `publicCards` for first-level inheritance and explicit openings; every public output still filters annotated content.

## Identity, version, and receipts

| Data | Use |
| --- | --- |
| `CardId` | stable identity for rename, move, restore, historical links, and sync |
| `lifecycleRevision` | state seen when editing starts: title, directory, body, purpose, attachments |
| `operationId` | identity of one write, persisted before sending and reused on retry |
| `AttachmentId` and original digest | attachment mount ID; originals deduplicated by SHA-256 |
| `trashId` | identifies one deletion; restore checks it is still current |

Create, save, move, delete, and restore go through the card repository. Directories, search, reader, and preview consume committed results.

```mermaid
flowchart LR
  U["Editor, import, confirmed organization"] --> H["Host checks identity and authorization"]
  T["Approved workspace tool"] --> H
  H --> R["CardRepository"]
  R --> P["Personal library write transaction"]
  P --> C["Card state and original references"]
  P --> A["Operation receipt and trash record"]
  C --> L["Directory, editor, trash"]
  A --> L
  C --> S["Chunked sync merge"]
```

### Commit and retry

1. Before sending, persist operation ID, original request, card or deletion ID, expected revision, and original references with the local draft; bind the original host, personal library, and library write generation.
2. After reconnecting, check with the original host. When current authorization allows, look up the same operation ID; a matching digest returns the original receipt, a different digest reports a conflict.
3. Concurrent identical requests decide the first commit in one write transaction. The first commit checks revision, path, and originals together, saves card and receipt, then refreshes the directory.
4. Migrated commands also record explicit business refusals such as version conflict or occupied path. The refusal and request digest are stored, and retries return the same result.
5. When the body can be saved but the move is blocked, commit the body and a partial-success receipt in one transaction. After the user confirms a location, move separately with a new operation ID.
6. Recheck when changing host, library, or a restored backup. An unconfirmed identity keeps the draft pending and does not write again automatically.

## Directory, lookup, and page state

- Each `/` in a card name is a folder level, with no depth limit. The card page draws a tree, one level at a time, showing the total card count in a folder; opening shows only the top level, and expanded folders are remembered.
- Opening a card places it below the “Read / Cards” row: the path follows “Cards” on the same line. The two tabs switch pages without changing each page's state.
- One input is shared below both pages; partial text, pending images, and active recording survive page switches, opening or closing a card, and playback. Editing a card moves it aside.
- Filter by title or directory. Same-name cards are distinguished by short ids, purpose, and attachments. Mounted files and generated cards keep their own reading entries.
- A new card can recover its local draft after leaving the page. A successful import opens the imported card.
- Deleted cards can be restored from the trash; if the original location is occupied, another location can be chosen. Each device's trash shows what that device can restore.

## Conflicts and sync

- Both ends align by `CardId`, using the last confirmed content as base. Location (title and directory), text (body and purpose), and attachments are compared in groups.
- A group takes the shared value, or the only changed value. When text and attachments come from different sides, the attachment list must contain all original mounts from the text side plus identical original digests.
- Different bodies or destinations keep two candidates for the user to choose, merge by writing, or keep both. Delete/edit conflicts keep the card with new text and show the deletion request.
- Conflict handling keeps the original link through the card ID; the chosen or merged result saves to the original card, while the other copy remains viewable as a conflict copy.
- Sync keeps stable IDs, attachment digests, deletion generations, and prior decisions; an old end that cannot keep new records is asked to upgrade, while local cards remain editable.

## Delivery boundary

Delivering a card uses the frozen body, attachment digests, and receipt stored by the ticket. The source card may later be renamed, moved, or deleted; old delivery is still checked against the original receipt. Public export and article preview use the same public projection and recheck sharing permission and privacy settings before writing files.
