# Reduction discoverability checklist

[中文](DISCOVERABILITY.md) · English

Only executable actions are listed; no code. All items assume the public repository https://github.com/mindtravel/Reduction.

## 1. Repository About description

Recommended entry (English, 56 characters including spaces):

> Voice-first AI assistant that organizes work into cards.

Reason: one sentence covers all three core search terms—voice-first, AI assistant, cards—without overstating unimplemented capabilities. GitHub About has a length limit, and this line leaves some margin.

Action: on the GitHub repository homepage, click the About gear in the upper-right → paste the line above into Description → save.

## 2. GitHub topics

Ordered roughly by GitHub topic coverage from largest to smallest; GitHub does not disclose precise traffic, so this order is an estimate, not a metric. All are lowercase, hyphenated, and none exceed 50 characters.

| Order | topic | Why choose it |
| --- | --- | --- |
| 1 | open-source | One of the broadest general topics; gets into the open-source project browsing pool first; the project is MIT, which is factual |
| 2 | ai | The broadest AI search entry; almost everyone looking for projects by AI scans this topic |
| 3 | llm | Directly targets large-model application developers; it is the product's core technology term |
| 4 | android | Platform-level entry that catches people filtering by Android apps; the project is primarily Android |
| 5 | ai-assistant | Perfectly matches the product category; closest to search intent |
| 6 | voice-assistant | Corresponds to voice-first, hands-free usage; a differentiation entry |
| 7 | kotlin | Implementation language; reaches the Android/Kotlin developer community |
| 8 | multi-agent | Corresponds to the super agent–staff architecture; narrower term but more precise intent |
| 9 | deepseek | Catches people searching by model or API provider; the project explicitly depends on DeepSeek |
| 10 | speech-recognition | Corresponds to voice input and local voice detection capabilities |
| 11 | text-to-speech | Corresponds to read-aloud capability; a separate search term |
| 12 | wake-word | Corresponds to the “Hi Reduction” wake word; long-tail but high intent |
| 13 | personal-assistant | Corresponds to the pocket assistant use case; covers the non-technical user perspective |
| 14 | local-first | Corresponds to the design of keeping data on the device, distinguishing it from cloud assistants |
| 15 | privacy-first | Catches privacy-conscious users; adjacent to local-first but not duplicate |

Action: on the GitHub repository homepage, click the About gear → paste Topics one by one → save. Filling all 15 at once makes it easier to be indexed by topic pages than adding only 3.

## 3. Key synonyms and keywords that should appear in the English README

Principle: write them naturally into sentences; do not stuff them. Each term should appear at least once, preferably in the title, first paragraph, what it can do, installation steps, and data notes.

### Product and category

- smart pocket assistant
- AI assistant
- voice assistant
- personal assistant
- hands-free
- voice-first
- screen-off
- wake word (also keep “Hi Reduction”)
- open source

### Technology and architecture

- LLM
- large language model
- DeepSeek
- speech-to-text
- ASR
- text-to-speech
- TTS
- speech recognition
- multi-agent
- super agent
- staff
- tool calling
- SSH
- Android
- Kotlin
- arm64

### Cards and data

- card
- card protocol
- CARD
- CARD component
- note-taking
- knowledge base
- attachment
- export
- local-first
- on-device
- privacy
- data ownership
- no cloud sync

### Platform and installation

- APK
- Gradle
- JDK 17
- Android SDK
- Windows
- WSL
- Linux
- JVM
- desktop pet
- MIT license
- third-party components

Action: against the four groups above, search README.en.md once for each item; for any term not found, judge whether it is true, and if true add it to the most relevant section; if not true, do not add it.

## 4. Awesome lists and community entry points that may include this project

Ordered by ease of execution; do the earlier ones first.

1. **JStumpp/awesome-android** — https://github.com/JStumpp/awesome-android
   Action: after forking, submit a one-line PR under its “Other” or app section, in the format project name, repository link, one-line English description; read CONTRIBUTING first to confirm whether app entries are accepted.

2. **offa/android-foss** — https://github.com/offa/android-foss
   Action: submit a PR under the appropriate category (such as Productivity or Assistant), adding one project entry; this list accepts only free and open-source software, so confirm before submitting that there are no proprietary closed-source dependencies.

3. **KotlinBy/awesome-kotlin** — https://github.com/KotlinBy/awesome-kotlin
   Action: submit a PR under its Applications or Projects section, one line with the project name and link; state that it is an Android app written in Kotlin.

4. **steven2358/awesome-generative-ai** — https://github.com/steven2358/awesome-generative-ai
   Action: submit a PR under an Applications-type section with a one-line English description; read the repository's inclusion criteria first and confirm app entries are accepted.

5. **F-Droid submission entry** — https://f-droid.org/docs/Submitting_to-F-Droid_Quick_Start_Guide/
   Action: follow the guide to submit a packaging request, and prepare reproducible-build and open-source-license documentation; first confirm whether the app meets F-Droid's requirements for dependencies and anti-features.

## 5. Execution order

- [ ] Fill in the About description first
- [ ] Then add all 15 topics
- [ ] Proofread README.en.md with the keyword list in Section 3
- [ ] Submit the awesome-list PRs in Section 4 in order
- [ ] Handle F-Droid inclusion last (longest cycle)
