# W2T design contract

**Read before each assignment and again with the rendered result open.** For each touched surface, identify the original screen, the actual Kotlin component, the W2T data it will display and the smallest necessary difference. Reuse the existing implementation whenever its behavior fits. A screenshot alone cannot establish component reuse.

## 1. Visual references

The table describes historical captures. Compare against the retained TeleDrive components at phone width. Use synthetic data for any new captures.

| Reference | What makes it work | Copy into W2T | Exclude |
| --- | --- | --- | --- |
| TeleDrive Settings | A shared leading edge, repeated icon sizes and row spacing let the eye scan categories. Rounded outer corners and narrow seams show which rows belong together. | SectionRow, grouped surfaces, short labels, contextual value only where useful, mirrored chevron, entire row tappable | Extra TeleDrive categories, repeated subtitles explaining the app, purpose-built card per option |
| TeleDrive Files | A quiet toolbar anchors a regular grid. Folder glyphs and thumbnails distinguish navigation from content. Secondary lines carry counts or sizes. | Same measured grid, cell shape, type hierarchy, concise actions, selection behavior and safe bottom padding | New-folder and arbitrary-upload actions, floating plus for generic files, fake gradient thumbnails |
| TeleDrive Gallery | A compact segmented control and date headers organize dense media. Repeated tiles keep visual attention on the photos. | Reuse the gallery inside the conversation folder. Drive it from the same references as the reader. | Additional root destination, static sample albums and duplicate media storage |
| Historical W2T home | Large backup and storage panels take the first viewport away from conversations. The manual backup button competes with the purpose of the app. | Move meaningful totals to Files and account health to Account. Use a small status on each chat. | Home dashboard, offline dot plus repeated warning plus call to action, generic favorites and archive sections |
| Historical Hebrew reader | Nearly full-width slabs make short replies look like settings rows. Raw attachment tokens, action strip and bottom navigation compete with the conversation. | Keep the source order and sender information. Use content-sized bubbles, inline media and contextual actions. | Forced full-width bubbles, filenames as voice labels, always-visible export strip and root navigation over the thread |

## 2. Component selection procedure

Use the [source aliases](README.md). Open both the W2T implementation and the pinned TeleDrive version. Trace callers before copying a function. Some retained components become invisible when a W2T provider is present.

1. Find the existing component in U and inspect its parameters, state owner, resource strings, semantics and insets.
2. Bind a W2T model to the existing component. If the component requires an unrelated drive type, factor a small parameterized presentation slot while preserving its default rendering and callers. Keep storage and navigation decisions outside that slot.
3. If no equivalent exists, combine existing Compose or Material components already in the project. A message bubble, playback row or identity comparison can justify a chat-specific composition. Document the gap and reuse the theme, dimensions and interaction primitives. Avoid cloning a toolkit, adding another theme, using a WebView or building a custom gesture engine.
4. Preserve existing library versions unless explicitly scoped. Avoid a new dependency for a visual approximation. Use existing Android media, image, navigation and accessibility machinery. Compare the actual output before changing any spacing.

| Surface | Start by reading under U | Binding rule |
| --- | --- | --- |
| Theme and scaffold | theme/Theme.kt, scaffold/MainScaffold.kt, components/glass/GlassScaffold.kt | Keep one TeleDriveTheme and one owner for each inset. Retain its background, typography, elevation and surface treatments. |
| Navigation | navigation/TopLevelDestination.kt, navigation/AppNavHost.kt, navigation/BottomBarInset.kt, navigation/NavigationTransitions.kt, SlidePage.kt | Bind three routes. Keep adaptive navigation and the existing selected indicator. Apply settings drill-down only to settings. |
| Header and transient feedback | components/glass/GlassToolbarTitle.kt, GlassToolbarItem.kt, GlassDropdownMenu.kt, GlassSnackbarHost.kt | Reuse title and action slots. Use overflow for secondary actions and a short completion signal. |
| Lists and empty states | components/GroupedList.kt, components/GroupedListItem.kt, components/EmptyState.kt | Use the existing item shape calculation and state feedback. A blank list during loading cannot claim zero results. |
| Search and sort | search/SearchScreen.kt, search/components/SearchFilterChip.kt, components/SortMenu.kt, components/glass/GlassModalBottomSheet.kt | Reuse DriveSearchField styling and chip selection. Keep searching inline. Use the sheet for richer reader filters. |
| Settings | settings/SettingsScreen.kt, SettingsSectionScreen.kt, SettingsGroup.kt, SettingsClickRow.kt, SettingsSwitchRow.kt, SettingsRowPadding.kt, components/SectionRow.kt under settings | Keep row click, switch state, disabled state, shape and ripple under the existing component. One tap changes one value once. |
| Appearance | settings/sections/AppearanceSection.kt, settings/ThemeColorPicker.kt, settings/components/ThemeColorTile.kt | Bind the actual device palette, selected style and fallback to the same state used by the app theme. |

## 3. Layout and motion rules

- Start with the scaffold's supplied content padding. Inspect the resulting bounds. Apply the status-bar and cutout inset once. Ensure the title and controls sit below system icons without an extra empty header. Keep the final item reachable above the floating bar, navigation gestures and keyboard.
- Compare a category against SectionRow. At the baseline it uses 16 dp horizontal and 14 dp vertical padding, a 40 dp circular container, a 22 dp glyph, a 16 dp gap, weighted bodyLarge text and an auto-mirrored trailing chevron. Standard detail row padding is 16 dp horizontal and 12 dp vertical. Use these numbers to detect drift. Reuse the component itself. Let rows grow for accessibility and keep interactive targets at least 48 dp.
- Use theme pairs such as primaryContainer with onPrimaryContainer and surface with onSurface. Resolve the timestamp color against its own bubble. Test selection, disabled controls, light, dark, pure black and real dynamic colors. No hard-coded black time on purple or white text forced over arbitrary previews. Use the viewer's contrast treatment for overlays.
- Device colors are the default on supported fresh installs. Inspect supportsDynamicColor, ThemeColor.AUTO, saved preferences and the theme actually applied after restart. Changing wallpaper must change the active device palette. An existing explicit user choice survives upgrade. Show a small real preview per style. A text-only row of color adjectives fails.
- Material shapes, tokens, icon set and motion come from the fork. No decorative gradients, logo panels, generic statistic cards, nested cards, emoji icons, custom shadows, duplicate toolbars or glass drawn by hand. Keep content legible if an effect is unavailable.
- A category pushes a settings page horizontally. Back reverses the same movement. Verify direction in RTL and LTR. A photo expands from its own bounds and collapses to the matching item. A voice note plays in place. A query replaces the header. A filter sheet rises over the current results. Preserve normal TeleDrive peer navigation. Never route every interaction through SlidePage.
- Use string resources in Hebrew and English. Respect layout direction and isolate filenames, dates, numbers and URLs in mixed text. Mirror directional icons. Verify time zero is at the right end of the Hebrew audio timeline. Avoid applying two independent inversions to a layout-aware slider.
- Use concise nouns for destinations and verbs for actions. Examples include “Choose my name”, “Free device space”, “Connect Telegram” and “Retry”. Replace “Connecting your account does not create a drive” with the relevant action or omit it. Never print implementation details, raw exceptions, transfer logs or architecture explanations on ordinary screens.

## 4. Review gate

Compare the reference and candidate at the same viewport, scale and direction. Check toolbar baseline, first item, leading alignment, vertical rhythm, selected state, last reachable item and system bars. Repeat with Hebrew at large text and a changed device palette. Test TalkBack names, focus order, single-tap behavior, Back, rotation and keyboard dismissal. Inspect movement live. A still image cannot verify a transition.

Reject an attractive result if it swaps out the library, breaks a real action, exposes generic drive features or hides a failure. Report the screen, reference file, exact visible difference, likely source and retest action. Use [screen recipes](SCREENS.md) to judge behavior.
