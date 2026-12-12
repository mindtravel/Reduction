# Form control visual contract

[中文](form-controls.md) · English

When choosing a task attempt, model or skin, or typing in the bottom composer, controls use solid fills, clear solid borders and visible keyboard focus. On 2026-11-30, the user approved this design and asked that it remain the basis for future maintenance. This page records the rules, retained exceptions and approved screenshots of the real application.

## Scope

The contract covers native `select`, `textarea` and text-like `input` elements styled by the shared form stylesheet. Examples include `.run-history-select`, model and device selectors in Settings, and the bottom `#textInput`. Controls in application-owned CARD iframes that follow the active skin use the same rules. Independently exported PDF and PNG files are not automatically given the application skin.

Control interiors must not contain decorative vertical rules, paired vertical rules, diagonal stripes, grids, woven textures or other patterns. The decorative rule inside Letter Paper inputs has been removed. Paper binding rules, quotation borders and skin background artwork belong to their content or layout; they are outside the control interior and are not removed by this contract. The existing spacing between prose and paper rules remains protected by its dedicated check.

## Fixed visual rules

| Part or state | Contract |
| --- | --- |
| Normal fill | Use the active skin's solid `controls.surface`; `controls.texture` is fixed to `none`. Text inputs have no background image. Single-choice selectors retain only their functional thin arrow. |
| Normal border | `controls.borderWidth = 1` and `controls.borderStyle = "solid"` produce one clear solid edge. |
| Base radius | `controls.radius = 6`; retain the composer exceptions described below. |
| Focus border | Use the skin's `controls.focus` color. Keyboard `:focus-visible` uses `2px solid` with `outline-offset: -2px`, overlapping the edge as one ring rather than a detached outer ring or double frame. Simplification must not hide focus. |
| Select arrow | Use a thin downward chevron, not a filled triangle or decorative pattern. Do not add the single-choice arrow to multiple-choice or listbox selectors. |
| Hover and disabled | Keep each skin's solid hover and disabled fills, text and borders. Disabled controls remain distinguishable and their text remains readable. |
| Palette and readability | Preserve each skin's palette and existing contrast validation. Text, borders, arrows, disabled states and focus must remain legible in light, dark and handwritten skins. |
| System high contrast | Respect `forced-colors`, the system palette and the native selector. A custom chevron must not override platform accessibility behavior. |

Each skin declares its values in `skin.json.controls`; the [skin builder](../../../../dev/build/build-skins.mjs) generates the shared field variables. The [shared form CSS](../../../../plugin/standard/ui/resources/css/text-field.css) owns interiors, arrows and focus behavior. New skins follow this page. A historical declaration being parseable is not permission to restore decorative textures.

## Existing composer exceptions

The base radius does not mean that every component becomes `6px`. The bottom input retains its existing component shape: `minimal` uses an `8px` `.text-input` radius; `classic`, `handwritten_letter` and the other skins in this acceptance use the existing `16px` composer rule. See the minimal stylesheet](../../../plugin/skin/minimal/skin.css) and [shared application stylesheet](../../../../plugin/standard/ui/resources/css/app.css).

The approved change simplifies input interiors and the relationship between borders and focus. It does not redesign composer corners, buttons, paper backgrounds or prose layout. Check the actual styles of base selectors and specific composer components separately. Neither “every textarea is 6px” nor “every textarea is 16px” is a valid replacement for these exceptions.

## Approved visual references

The images below combine browser screenshots of the actual application captured on 2026-11-30; they are not generated illustrations. Their original bytes are archived in this page's `assets/` directory and maintained with the documentation, without depending on an external evidence directory on one computer.

### Before and after for the three release skins

Normal and keyboard-focus states were captured separately. The composer images show a close-up of the left side, making the removal of internal vertical rules and detached focus rings visible. The right end of the full input is outside this close-up; it is not a reason to change component width or corner shape.

![Before and after for the white, black and Letter Paper skins: task selectors and bottom inputs in normal and keyboard-focus states.](assets/form-controls-2026-11-30-release-before-after.png)

### All accepted skins

The active catalog then contained 3 release skins and 12 internal skins. The overview shows each selector and bottom input in normal and keyboard-focus states. Check the current catalog when adding skins; 15 is not a permanent allowlist, and retired skins must not be reactivated.

![Overview of the 15 active skins accepted on 2026-11-30: solid interiors, solid borders and keyboard focus aligned with the edge.](assets/form-controls-2026-11-30-all-skins.png)

Archived image manifest:

| File | Bytes | SHA-256 |
| --- | ---: | --- |
| `form-controls-2026-11-30-release-before-after.png` | 129589 | `871c6fc7ccdcb9e80247dd3671df366ad8feab5bc1ef7349d2d83f209edfcd19` |
| `form-controls-2026-11-30-all-skins.png` | 331771 | `4283481cf54985a9d8c1b4ea25d5e8db8fa07de76fef98f4748e79fe02b49590` |

## Browser acceptance and maintenance

Check every active skin in the current catalog, including release and internal entries. Cover desktop and a 390 CSS-pixel narrow viewport, and inspect task selectors, Settings selectors and the real bottom `#textInput` separately. Verify that:

1. Normal-state capture moves focus to a stable button, waits two frames and records `activeElement` and `:focus-visible`. An image showing a focused input caret must not be labeled normal.
2. Keyboard focus is visible as one ring aligned with the edge; native selection, arrow keys and typing still work. Check disabled controls, boundaries and wrapping at narrow widths.
3. Interiors are solid and inputs have no decorative vertical rules. Skin backgrounds and prose margin rules remain governed by their own contracts.
4. A native option popup is accepted only after it is really opened and appears in the screenshot. A `size` listbox or a fabricated option list is not native-open evidence. If the popup is not captured, state that scope and provide an interactive native-control preview.
5. Before and after use the same page, data, viewport and state. Keep input hashes, actual screenshots and results; refresh the corresponding evidence after source changes.

The 2026-11-30 confirmation covered 36 page scenarios: 30 after-change pages for 15 skins at desktop and narrow widths, plus 6 before-change pages for the 3 release skins. All passed, normal captures were unfocused, and stylesheet inputs did not drift. Native-open screenshots for the three release skins were visually checked in desktop Chromium; this does not establish equivalent acceptance of Windows or Android system popups.

Run the current maintenance entry points from the repository root:

```sh
control_assets="$(mktemp -d)"
node dev/build/assemble-web-assets.mjs "$control_assets"
REDUCTION_WEB_ASSETS="$control_assets" node --test dev/checks/dev/build/skin-catalog.test.mjs
REDUCTION_WEB_ASSETS="$control_assets" CHROME_PATH=/usr/bin/google-chrome \
  node dev/checks/plugin/standard/ui/control-contract.mjs build/reports/control-contract
npm run test:ui --prefix dev/checks -- --quick
```

This Linux/WSL example uses `REDUCTION_WEB_ASSETS` to read a temporary asset tree without replacing another build, and `CHROME_PATH` to select the browser. In Windows PowerShell, use the corresponding `$env:REDUCTION_WEB_ASSETS` and `$env:CHROME_PATH` variables; Edge is the default browser. `test:ui -- --quick` is the existing aggregate entry point and includes both the build-time structural check and the browser control check.

The [browser control check](../../../../dev/checks/plugin/standard/ui/control-contract.mjs) verifies control states; the [paper spacing check](../../../../dev/checks/plugin/standard/ui/letter-spacing.mjs) protects the retained paper rules. The [UI test README](../../../../dev/checks/plugin/standard/ui/README.en.md) describes aggregate entry points and evidence directories.

For a visual regression, use this contract and the approved images to locate a declaration or shared-CSS mismatch. Replacing screenshots alone must not turn a nonconforming style into a pass. A new explicit design decision updates the contract, visual references and corresponding checks together; dated older images retain their historical meaning.
