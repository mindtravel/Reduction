# Reading documentation in Chinese and English

Choose 中文 or English in the navigation bar to stay on the same document. Reviewed translations share section locations. When English is unavailable, the English page says so and links to the Chinese original instead of presenting Chinese text as a translation.

Chinese sources and their `.en.md` translations live together. The build gives them one document identity. Protocol fields, code examples, and state-edge identifiers retain their names. Review records contain the Chinese source digest; a changed source automatically marks its translation as needing synchronization. The presence of an English file alone does not mean its content has been reviewed.

## Language-switching states

```mermaid
stateDiagram-v2
    state "Reading a document" as Reading
    state "Corresponding language and section opened" as Translated
    state "Translation needs synchronization" as Stale
    state "Missing translation notice and source link" as Missing
    [*] --> Reading
    Reading --> Translated: L01 Open a synchronized translation
    Reading --> Stale: L02 Open an unreviewed or outdated translation
    Reading --> Missing: L03 No body in the requested language
    Translated --> Reading: L04 Return with the section preserved
    Missing --> Reading: L05 Open the Chinese source
    Stale --> Reading: L06 Return to the source for comparison
```

Browser checks observe the document path, language, section anchor, and status notice. Internal links retain the appropriate language. An untranslated page is still that document's English entry point; new Chinese pages get one automatically without hand-maintained routes.

## Updating and verification

Edit repository Markdown, not generated files in `dev/docs-site/build/`. After review, record the Chinese source digest in `dev/docs-site/translations.json`. The build reports synchronized, unreviewed, outdated, and untranslated pages.

Run `npm --prefix dev/docs-site test` to check both locale builds, internal links, section switching, untranslated notices, and diagrams on desktop and narrow screens.
