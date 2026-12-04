# Skins and form controls

Skins declare colors, fonts, spacing, and control variables; a builder generates the shared resource directory used by every end. Skins change appearance only, not interaction semantics; the same control keeps readable states, focus, and hit areas on phone, desktop, and web.

## Scope

This contract covers dropdowns, inputs, text areas, buttons, and switches. Read this page before changing control styling or adding a skin. A skin may adjust colors; controls do not gain decorative vertical lines or textures.

## Fixed visual rules

- Controls use a solid border and a solid background, with no gradients, inner shadows, or decorative separators.
- Focus is a single ring attached to the control edge, using the skin primary color; no multi-layer glow or offset animation.
- Text, placeholder, border, and focus states keep enough contrast; disabled states still show their content.
- Radius, weight, and padding come from skin variables; pages do not add one-off styles.
- Dropdown layers match the input width and border language; hover and selection use solid color differences.
- No decorative icons inside controls; place icons outside or in a toolbar.

## Composer exception

The chat composer has an approved layout: attachments above, text in the middle, send at the side. It may reuse the colors and focus rules, but keeps its own height, scrolling, and attachment preview. “Unifying” it must not turn it into a plain text field.

## Adding a skin

A skin declares id, display name, resources, and control variables in `skin.json`. The builder reads the declaration and generates one shared directory; every end packs that output instead of maintaining another control stylesheet.

1. Copy an existing skin declaration and resources, then change colors and fonts.
2. Run the skin generation check and confirm every control variable is present.
3. Check default, hover, focus, disabled, and error states in a real browser and on device.
4. Keep the approved solid border and edge-attached focus ring; do not remove drift failures by replacing screenshots or relaxing assertions.

## Visual baselines

Before/after comparisons and screenshots for accepted skins are archived with skin resources. When updating a baseline, explain the design change and scope, then synchronize the contract, generation checks, and real-browser regression together.

## Maintenance boundaries

- Skins carry no business logic, do not read card content, and do not change tools or permissions.
- Page scripts do not hardcode colors; add a skin variable when a value must change.
- Override third-party default appearance explicitly; browser defaults are not accepted styling.
- When a skin moves, splits, or is deleted, update resources, generation entry, packaging list, tests, and documentation links together.
