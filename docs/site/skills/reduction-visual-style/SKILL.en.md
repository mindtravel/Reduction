---
name: reduction-visual-style
description: "Distills the visual system of Reduction's phone app, desktop, and project homepage: the default black-and-white minimal skin and the original theme skin, color hierarchy, type sizes, radii, spacing, primary actions, focus, responsiveness, and accessibility. Use when designing or reviewing a Reduction page, card, README banner, project homepage, or any UI that should match the existing Reduction interface rather than inventing a new theme."
---

# Reduction visual style

[中文](SKILL.md) · English

## When to use

- Adding new pages, project homepages, release pages, card templates, or explanatory images for Reduction.
- Need to judge whether a button, input box, popup, or status color is consistent with the existing interface.
- Need to distill the existing interface into reusable rules, rather than picking colors by feel.
- Need to cover desktop, phone, keyboard operation, and reduced-motion preference at the same time.

Not for: applying the Reduction look to third-party projects; changing the existing product's visual direction; adding brand colors, fonts, or icon systems without evidence.

## Boundaries and license

- Rules come only from the repository's existing styles and published pages. Design decisions that cannot be found are written as "undefined"; do not guess.
- Follows the project's [MIT License](../../../../LICENSE). UI screenshots and style source code belong to the same repository; for third-party component licenses see [docs/overview/THIRD_PARTY.en.md](../../../overview/THIRD_PARTY.en.md).
- This skill only organizes and pre-screens; it does not decide brand direction, information architecture, or release scope for people.

## Scope: classic theme and default minimal

The app has two skins, switchable via "Interface skin" in settings, with the choice stored in local `localStorage`:

- **Black-and-white minimal (minimal) is the default**. White background and black text: `--bg`/`--panel` are `#FFFFFF`, `--panel-2` is `#F4F4F4`, `--text` is `#111111`, `--muted` is `#666666`, `--border` is `rgba(0,0,0,.18)`; status colors become grayscale, and shadows are removed. Control radii are overridden by `skins.css` to `8px`, the large microphone `12px`, the bottom panel `12px 12px 0 0`.
- **The classic theme** is what sections 1–7 below describe: black background, white text, warm status colors, and an `11–24px` radius hierarchy. When making new pages for the default interface, first use the minimal override values; only when explicitly restoring the classic theme should you use the dark tokens and tiered radii in the table below.

Source: `platform/android/src/main/assets/js/core/appearance.js:10–47` (default `minimal`, only the two values `classic` / `minimal`); `platform/android/src/main/assets/index.html:10–22` (reads the local choice before the first frame); `platform/android/src/main/assets/css/skins.css:1–20` (the two skins' description and the minimal tokens).

## 1. Design tokens (classic theme)

| Token | Value | Use | Source |
| --- | --- | --- | --- |
| `--bg` | `#000000` | Page background, code blocks, primary-action inverse | `platform/android/src/main/assets/css/app.css:3` |
| `--panel` | `#0E0E0E` | Panels, bubbles, card backgrounds | `platform/android/src/main/assets/css/app.css:4` |
| `--panel-2` | `#1A1A1A` | Secondary buttons, hover, menus | `platform/android/src/main/assets/css/app.css:5` |
| `--text` | `#F2F2F2` | Primary text, primary-action background | `platform/android/src/main/assets/css/app.css:6` |
| `--muted` | `#8A8A8A` | Descriptions, labels, inactive states | `platform/android/src/main/assets/css/app.css:7` |
| `--accent` | `#FFFFFF` | Focus, emphasis, inverse text | `platform/android/src/main/assets/css/app.css:8` |
| `--accent-soft` | `rgba(255,255,255,0.14)` | Light fills, selected background | `platform/android/src/main/assets/css/app.css:9` |
| `--border` | `rgba(255,255,255,0.08)` | Dividers, card borders | `platform/android/src/main/assets/css/app.css:11` |

Supplemental colors are used only for status, not as large-area brand colors:

| Status | Value | Source |
| --- | --- | --- |
| Running / alert | `#B07A4A` | `platform/android/src/main/assets/css/app.css:119`, `:342` |
| Success / online | `#4CAF50` | `platform/android/src/main/assets/css/app.css:122`, `:343` |
| Failure / danger | `#C05050` | `platform/android/src/main/assets/css/app.css:123`, `:446` |
| Ready / cold state | `#8FA6C6`, `#9FB6D4` | `platform/android/src/main/assets/css/app.css:120`, `:177` |

Principle: black background supports deep gray panels; white is only for primary text and primary actions; gray carries hierarchy. Do not introduce a second high-saturation primary color; status colors should cover a small area, and should simultaneously provide text or shape. The above colors and status colors are for the classic theme; the default black-and-white minimal switches to white background, black text, and grayscale statuses (see the previous section); do not treat the warm colors and dark background here as the default.

## 2. Fonts and typography

- The font stack follows system fonts: `-apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "Noto Sans CJK SC", sans-serif`. Source: `platform/android/src/main/assets/css/app.css:21`.
- Monospace is only for code, time, and numbers: `ui-monospace, SFMono-Regular, Menlo, Consolas, monospace`. Source: `platform/android/src/main/assets/css/app.css:136`, `:223`.
- Phone body is about `15px`, line-height `1.65`; bubbles `15px`; tabs `15px`; settings headings `18px`, weight `700`; auxiliary text `11–13px`. Source: `platform/android/src/main/assets/css/app.css:1039–1045`, `:492`, `:981`, `:704`, `:131`.
- Only short-window desktop panels are more compact than phones: under `@media (max-height: 600px)` tabs become `14px` and top-bar padding is smaller; regular desktop tabs still use `15px`. Source: `platform/windows/resources/desktop.css:60–68`, `platform/android/src/main/assets/css/app.css:981`.
- Do not use all-caps Chinese for large headings; English eyebrow text may use `letter-spacing: 0.08–0.12em`, but only as a label.

## 3. Radii and spacing (classic theme)

The table below is the classic theme's tiered radii; the default black-and-white minimal overrides them in `skins.css`, see the end of this section. Existing radii are a set of values with hierarchy; do not use one value for all elements:

| Scenario | Radius | Source |
| --- | --- | --- |
| Logo box | `11px` | `platform/android/src/main/assets/css/app.css:286` |
| Icon buttons, Toast, status blocks | `12px` | `platform/android/src/main/assets/css/app.css:308`, `:812` |
| Capsule tags | `999px` | `platform/android/src/main/assets/css/app.css:95`, `:146` |
| Input boxes, primary/secondary buttons, fields | `13px` | `platform/android/src/main/assets/css/app.css:721`, `:748` |
| New-card dashed block, recording bar | `14px` | `platform/android/src/main/assets/css/app.css:1020`, `:634` |
| Text input, send/mic buttons | `16px` | `platform/android/src/main/assets/css/app.css:575`, `:592` |
| Message bubbles | `18px` | `platform/android/src/main/assets/css/app.css:488` |
| Empty-state icon (`.empty-icon`), bottom panel | `24px` | `platform/android/src/main/assets/css/app.css:395`, `:691` |

Spacing is mainly `8 / 12 / 16 / 20 / 24`; locally `6 / 7 / 9 / 10 / 15 / 18` are used for fine-tuning, and `48` is mostly used for control height rather than spacing. Phone page margins are commonly `20px`, card list row padding `15px 0`; desktop panel page margins are smaller. Source: `platform/android/src/main/assets/css/app.css:1001`, `:1006`, `:1043`, `:1180`. Do not pile up layouts with random values without reason.

Default "black-and-white minimal" radius overrides: `.logo`, `.icon-btn`, `.bubble`, `.text-input`, `.send-btn`, `.mic-btn`, `.sheet`, `.field input/select`, `.primary-btn`, `.secondary-btn`, `.toast`, `.message-menu`, `.card-new`, etc. are `8px`; `.mic-btn.big` is `12px`; `.sheet` is `12px 12px 0 0`. Spacing does not change with the skin. Source: `platform/android/src/main/assets/css/skins.css:164–191`.

## 4. Primary and secondary actions

- Primary action: white background, black text. Source: `platform/android/src/main/assets/css/app.css:598`, `:754`. Button height `46px`, radius `13px`, weight `600–700`.
- Secondary action: transparent or `--panel` background, thin border, text is `--text`. Source: `platform/android/src/main/assets/css/app.css:756–760`.
- Text action: borderless, `--muted` or white, recommended minimum tap area `28–40px`. Source: `platform/android/src/main/assets/css/app.css:653`, `:1038`.
- Disabled state uses opacity, not a semantic color change: `opacity: 0.35`. Source: `platform/android/src/main/assets/css/app.css:599`.
- Dangerous actions do not rely on a large red fill; the existing interface expresses them with text color or thin borders. Source: `platform/android/src/main/assets/css/app.css:653`, `:660`.
- At most one solid white primary action per screen. Other actions degrade to outline, text, or icon.
- The default black-and-white minimal inverts the primary action to black background and white text (`--text` as background, `--bg` as text), still at most one solid primary action per screen.

## 5. Focus and keyboard

The existing interface already has local focus styles:

- Text input border brightens on focus: `border-color: rgba(255,255,255,0.55)`. Source: `platform/android/src/main/assets/css/app.css:585`.
- Folder menu button: `outline:1px solid currentColor; outline-offset:-2px`. Source: `platform/android/src/main/assets/css/app.css:1296`.
- Export selector: `focus-within` shows an outline. Source: `platform/android/src/main/assets/css/app.css:1300`.

New pages should standardize on:

```css
:focus-visible {
  outline: 2px solid #FFFFFF;
  outline-offset: 3px;
  border-radius: 4px;
}
```

Rules:

1. Only use `:focus-visible` for keyboard focus, avoiding strong outlines also appearing on mouse clicks.
2. The focus ring must not be clipped by `overflow: hidden`; leave at least `3px` of space for the parent.
3. Do not remove the default outline without providing a replacement.
4. Icon buttons must have a readable name: `aria-label` or visible text.
5. Interaction order follows the DOM; do not use positive `tabindex`.
6. Put skip links at the very front of the page, visible when focused.

The default black-and-white minimal has a white background; the suggested 2px white focus ring should be changed to its own dark color (e.g. `#111111`); the white ring is only for the classic theme's dark background.

## 6. Hierarchy and layout

- Page structure: background `--bg` → panel `--panel` → hover/selected `--panel-2`. Border `--border` is only for separation, not heavy strokes.
- Whitespace over decoration. The existing interface heavily uses `20px` page margins, `15–18px` row padding, and `8–12px` component spacing.
- Shadows only for floating layers: menu `0 16px 40px rgba(0,0,0,.45)`, Toast `0 12px 32px rgba(0,0,0,.4)`. Source: `platform/android/src/main/assets/css/app.css:944`, `:818`.
- Do not use large-area gradients or glow on the page body. The project homepage may add very low-opacity radial light to the background, while the body remains on a black background.
- Desktop split view: conversation and cards side by side, cards can fill on their own; phone keeps two tabs. Source: `platform/android/src/main/assets/css/app.css:985–986`, `platform/windows/resources/desktop.css:46–51`.
- The default black-and-white minimal reverses the hierarchy: white background `#FFFFFF`, hover `#F4F4F4`, border `rgba(0,0,0,.18)`; whitespace and font weight still take priority over decoration.

## 7. Status and feedback

- Status dot `7–8px`, circular; status text appears at the same time. Source: `platform/android/src/main/assets/css/app.css:118`, `:334`.
- Blinking may be used while running, but must respect reduced motion:
  ```css
  @media (prefers-reduced-motion: reduce) {
    /* 停止闪烁与大幅动画 */
  }
  ```
  Existing startup animation is hidden directly under reduced motion. Source: `platform/android/src/main/assets/css/app.css:1121–1123`.
  The project homepage's GIF does not need to be hidden; replace it with a same-size static first frame (`docs/site/assets/opening-first.png`), still conveying the visual content.
- Error prompts state clearly "which step failed, what can be done"; do not only change color.
- Links, buttons, and statuses all need text; do not use color as the only information.
- The default black-and-white minimal changes status colors to grayscale (see overrides such as `.run-dot`, `.pc-pill`, `.tool-dot` in `skins.css`), still providing text or shape at the same time.

## 8. Responsive

- Phone first: single-column content, action buttons can be full width, touch targets at least `40px`.
- Tablet/desktop: two- or three-column grid; recommended maximum width for main content `1120px`.
- Long English, hashes, and URLs must use `overflow-wrap: anywhere` or be horizontally scrollable, and must not burst the container.
- Phone screenshot-type images use `width: 100%`, not fixed pixel width; when cropping is needed, preserve the top information.
- Breakpoints are decided by content, not copied from fixed device names. Existing product styles switch at `520px` and `700px`; the project homepage may use `980px`, `760px`, `460px`.

## 9. Page recipe

A page that fits Reduction usually follows this order:

1. Top bar: logo box + product name + a little navigation + GitHub.
2. Hero: a judgment-sentence title, two lines of description, one white primary action, one outlined secondary action.
3. Evidence area: download, version, hash, status; missing assets are written directly as missing.
4. Workflow: numbered steps + input originals + results + basis links.
5. Public record: published links; content that does not exist is marked "not found".
6. Visual specification: tokens, examples, skill links.
7. Footer: license, source code, third-party components, back to top.

## 10. Self-check checklist

- [ ] Classic theme: background is pure black or near-black; default minimal: background is pure white or near-white, and panels are not brighter than the primary text.
- [ ] The whole page has only one solid white primary action.
- [ ] Gray text has sufficient contrast; `#8A8A8A` (classic theme) or `#666666` (default minimal) is used only for auxiliary information.
- [ ] Radii come from the set 11/12/13/14/16/18/24 (classic theme); the default black-and-white minimal uses 8px, with the large microphone and bottom panel at 12px.
- [ ] Spacing comes from 8/12/16/18/20/24/32/48.
- [ ] Keyboard Tab can reach all interactive elements, and the focus ring is visible.
- [ ] Icon buttons have `aria-label`; images have `alt`.
- [ ] No horizontal scrolling at 390px phone width.
- [ ] Under `prefers-reduced-motion: reduce` there are no large animations; GIFs are replaced with a same-size static first frame.
- [ ] Both external assets and missing assets have their source and status clearly written.
- [ ] No unverified second brand color or decorative font introduced.

## 11. Source index

| Theme | File and line numbers |
| --- | --- |
| Color tokens | `platform/android/src/main/assets/css/app.css:3–12` |
| System fonts | `platform/android/src/main/assets/css/app.css:17–23` |
| Logo box | `platform/android/src/main/assets/css/app.css:278–291` |
| Icon buttons | `platform/android/src/main/assets/css/app.css:304–315` |
| Bubbles | `platform/android/src/main/assets/css/app.css:485–505` |
| Input and send | `platform/android/src/main/assets/css/app.css:570–600` |
| Recording bar | `platform/android/src/main/assets/css/app.css:630–651` |
| Bottom panel | `platform/android/src/main/assets/css/app.css:683–700` |
| Primary/secondary buttons | `platform/android/src/main/assets/css/app.css:746–760` |
| Toast | `platform/android/src/main/assets/css/app.css:804–821` |
| Tabs | `platform/android/src/main/assets/css/app.css:968–983` |
| Card rows and new card | `platform/android/src/main/assets/css/app.css:997–1026` |
| Focus styles | `platform/android/src/main/assets/css/app.css:585`, `:1296`, `:1300` |
| Reduced motion | `platform/android/src/main/assets/css/app.css:1121–1123` |
| Desktop layout | `platform/windows/resources/desktop.css:1–58` |
| Short-window desktop (tabs 14px) | `platform/windows/resources/desktop.css:60–68`, condition `max-height: 600px` |
| Project homepage | `docs/site/index.html`, `docs/site/styles.css` |
| Skin switching and default minimal | `platform/android/src/main/assets/js/core/appearance.js:10–47`, `platform/android/src/main/assets/index.html:10–22`, `platform/android/src/main/assets/css/skins.css:1–20`, `:164–191` |
| Empty-state icon | `platform/android/src/main/assets/css/app.css:392–402`, `platform/android/src/main/assets/index.html:96–100` |
| Product description | `README.md:16–27`, `:44–63` |
| Install and data | `docs/dev/DEVELOPMENT.md:93–99`, `README.md:98–105` |

## 12. Return format

1. One sentence: what was done, where the files are.
2. **Basis**: originals, `file:line`, links, actual diff, command output.
3. **Analysis**: inferences and judgments, each corresponding to the basis.
4. **Undefined / to be verified**: design decisions without source-code basis.

Do not publish, do not push, do not draw conclusions for people.
