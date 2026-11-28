---
name: product-research
description: Competitor, Android, and smart-glasses research: search official manuals, developer docs, and original repositories; fetch source-backed product images or UI screenshots; record dates, models, and image sources; output like-for-like comparison tables; and distinguish vendor claims, measurements, and unverified items. Use when the user asks for competitor research, Android device or smart-glasses comparison, spec/API due diligence, source-backed product screenshots, or a public glasses API drill.
---

# Product research (competitors / Android / smart glasses)

[中文](SKILL.md) · English

## When to use

- Compare specs, interfaces, prices, and release dates across multiple brands or models.
- Research the hardware capabilities, SDKs, protocols, and developer docs of Android devices and smart glasses.
- Need reviewable product images, UI screenshots, and original repository evidence.
- Need to separate "what the vendor says" from "what can actually be verified".

## 0. Boundaries

- Only do execution, pre-screening, and organization. Present candidates, originals, links, and measured output; do not make recommendations, purchasing, or elimination decisions for people.
- Do not publish: do not submit to app stores, post, create PRs, or upload assets to third parties. Only write to authorized directories and return the results.
- Only take public pages. Do not bypass login walls, paywalls, or robots-disallowed content; if you cannot get it, write "unverified".
- Vendor images and screenshots are copyrighted by the original manufacturer, used only for internal cross-checking, with the source marked, and not republished.

## 1. Define the basis first, then search

Write the following into the task notes before searching. If the basis is not consistent, the later table will not be comparable.

| Item | What to specify |
| --- | --- |
| Object | Brand + model + generation + firmware/system version + regional version; same name, different generation must be separated |
| Time | Research date; prices, specs, and docs are all based on the page as of that date |
| Dimensions | Choose a set of columns that can be aligned item by item, e.g. display, camera, microphone, speaker, SoC/memory, Android version, connectivity, SDK/protocol, weight, battery life, price |
| Units and conditions | mm, g, mAh; measurement conditions for brightness in nit; test conditions for battery life |
| Missing values | Uniformly write "not specified" or "unverified"; do not guess, do not fill in from similar products |

## 2. Find first-hand sources (by priority)

1. Official product pages, spec sheets, support/manual (including PDF).
2. Official developer docs, API reference, changelog, migration notes.
3. Original repositories: source code, README, release/tag, issue, commit. Pin the commit SHA when citing.
4. Check regulatory/standards bodies when needed: FCC ID, Bluetooth SIG, USB-IF.
5. Second-hand media is only a lead, not the sole basis for a conclusion.

For every page fetched, record: URL, HTTP status, access date, commit/tag. Save the body to `drill/raw/`, with the filename using the page slug. Do not use search snippets as the original text.

```bash
mkdir -p drill/raw drill/img
curl -sSL -w '%{http_code} %{size_download}\n' <url> -o drill/raw/<slug>.md
git ls-remote <repo> refs/heads/main
```

## 3. Pull images and annotate

- Source priority: original repository `images/` or release attachments > official product gallery / press kit > official CDN. Do not use review images with third-party watermarks; when you really need them, list them separately as "third-party screenshot".
- Filename: `<brand>-<model>-<view>.<ext>`, using only letters, digits, dots, hyphens, underscores.
- For each image record: source URL (prefer a commit-pinned link), access date, model, pixel dimensions, sha256, copyright ownership.
- Keep the original resolution; do not stretch or beautify. Save thumbnails separately and mark them as thumbnails.
- For images the other party should see for themselves, copy to `~/.reduction-result/`: png, jpg, webp, or gif, at most 4 images, each no more than 3 MB, filename using only letters, digits, dots, hyphens, underscores.

```bash
sha256sum drill/img/*.png
file drill/img/*.png
```

## 4. Output a same-basis comparison table

One row per model, one column per dimension; units and conditions are written in the header or cells. Do not leave a blank cell for missing data; write "not specified/unverified".

| Model (version/region) | Key specs | Interface/protocol | Price (date/currency) | Image (file + source) | Evidence level | Source (URL + access date) |
| --- | --- | --- | --- | --- | --- | --- |
|  |  |  |  |  | Vendor claim / Measured / Unverified |  |

Rules:

- Use only one unit per column. When the vendor gives "peak" and the measurement is "typical", separate into two columns or mark explicitly.
- Do not mix generations; when you must, state the differences clearly in the header.
- When the vendor does not give test conditions, write "conditions not specified"; do not add default conditions.
- For prices, state the date, currency, and whether tax is included; for currency conversion, state the exchange rate and date.

## 5. Evidence grading and writing style

| Level | Definition | Example |
| --- | --- | --- |
| Vendor claim | The official page/manual/doc says it itself, not independently reproduced | "Supports 4K recording" |
| Measured | Ran commands, installed packages, or requested interfaces yourself, and can paste the output | `npm view` version, package export list, HTTP status, image hash |
| Unverified | Did not find the original text, or cannot verify in the current offline environment | Actual latency, wearing experience, whether a model has a camera |

Hard rules:

- Do not write vendor claims as measurements. Without reproduction, mark "vendor claim, not measured".
- Without hardware, the only testable surface is the public interface surface: package version, exported modules, type definitions, documentation endpoints, image hashes, repository commit. Hardware behavior is always left as "unverified".
- When returning, use two blocks: **Basis** contains only originals, sources, links, file paths, actual diffs, command output; **Analysis** contains only inferences and judgments. Every sentence in the analysis must have a landing point in the basis.
- Finally list the "to be manually verified" points, without a recommendation conclusion.

## 6. Minimal drill: public glasses interface

Use MentraOS for the demo, because it has public docs, an Apache-2.0 original repository, and an npm package at the same time, making it suitable for verifying the interface surface without glasses hardware.

```bash
mkdir -p drill/raw drill/img
curl -sSL https://docs.mentraglass.com/llms.txt -o drill/raw/llms.txt
curl -sSL https://docs.mentraglass.com/app-devs/core-concepts/camera/photos.md -o drill/raw/photos.md
curl -sSL https://raw.githubusercontent.com/Mentra-Community/MentraOS/<commit>/images/glasses/even-realities-g2.png -o drill/img/even-realities-g2.png
npm view @mentra/miniapp version license repository.url time.modified
npm pack @mentra/miniapp@<version>
sha256sum drill/img/*.png
```

Then check the package's exports and type definitions, recording "capabilities the docs claim" and "interfaces that actually exist in the package" separately:

```bash
tar -xzf mentra-miniapp-<version>.tgz
ls package/dist/modules/
sed -n '1,80p' package/dist/index.d.ts
```

The complete originals, image sources, hashes, command output, and comparison table for this drill are in `drill/EVIDENCE.en.md`. The drill only proves the existence and version of the public interface surface; it does not prove the actual hardware performance of any glasses model.

## 7. Delivery format

1. One sentence: what was done, where the files are.
2. **Basis**: original excerpts (including `file:line`), URL, image path and hash, command output, commit/tag.
3. **Analysis**: inferences and judgments, each corresponding to the basis.
4. **To be manually verified**: points that need to see the physical object, ask the vendor, or do real-device testing.

Do not publish, do not draw conclusions for people.

## 8. Pre-return checklist

- [ ] Every model has version/region/date.
- [ ] Every image has a source URL, access date, pixels, sha256.
- [ ] Every number has a unit and evidence level.
- [ ] Vendor claims, measurements, and unverified are not mixed.
- [ ] Missing values are written as "not specified/unverified", with no guessed fill-in.
- [ ] Links are available on the access date, and originals are saved to disk.
- [ ] No login walls/paywalls were bypassed, and no unauthorized assets were used.
- [ ] No recommendation, purchasing, or elimination conclusion.
