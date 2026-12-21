# Screen recipes

Use [design](DESIGN.md) for rendering and [the guide](README.md) for path aliases. These are target interactions. Follow the current route and verify each handler reaches real data. Avoid adding any route solely to explain an operation.

## 1. Root and incoming shares

1. Launch to Chats on a normal cold start. Show Chats, Files and Settings in that order through the existing adaptive shell. Keep each destination's navigation and scroll state. A full-screen reader or viewer gets its own usable space.
2. Route a cold or warm WhatsApp share into the same intake as the Chats picker. Claim an incoming intent once. Rotation, return from login and process recreation must never append the same data twice.
3. For normal exports show one compact progress item while processing. Other conversations remain available. No preview, naming prompt, zone prompt, backup toggle or upload-mode chooser.
4. For uncertain identity pause only the affected import. Use the comparison in [import](IMPORT.md). For an unreadable source show the specific obstacle and a single useful action, such as choosing the file again.
5. After local success, return to Chats with the new or updated row visible. The user opens it. Keep queued upload visible through the row status. A brief success indication follows actual verification.

## 2. Chats

Start in L/Chats.kt, L/ChatSession.kt and L/Library.kt. Check the call sites of Library.waiting and ChatSession.refresh. At the baseline a waitForCloud flag can separate records. A committed offline record must also appear in the readable list.

- Header has title, search and filter or sort access. One obvious import action opens the export picker. The empty state pairs a short title with the same action. Display a loading state before a confirmed empty result.
- Bind stable conversation ID to each row. Leading avatar or initials, weighted title and one last-message preview, trailing original last-message date and compact status. Use a localized media label if there is no text. Never sort by upload completion. Preserve position as progress changes.
- Search names and message content. Distinguish an empty archive from no matches. Clear restores the list. Support sorting by recency and name and filtering by backup condition. Include a direct route to outstanding media and a scoped retry for real failures.
- Tapping a row opens its history. Status details show verified versus available counts, exceptions and missing source entries separately. Connection problems lead to the same Account page as Settings. Verified rows expose status only.
- Conversation actions include viewing its files, keeping offline and managing removal with scope from [media](MEDIA.md). Separate device space recovery from deletion.

## 3. Reader and selection

Trace L/Reader.kt, L/MessagePages.kt, L/Filters.kt, S/chat/ChatFilter.kt and L/AttachmentPreview.kt. Anchor scrolling and viewer transitions to a stable occurrence ID. Index positions change during search, page loading and older imports.

1. Open at the latest message in original order. Present a compact back action, avatar, title, search, filter and overflow. Move secondary actions to overflow on narrow screens. Keep system icons clear. Omit composer, persistent export controls and repeated backup calls to action.
2. Page older history without losing the visible anchor. Provide return to latest when away from the end. Group by conversation-local date. Place system events between messages. Size each bubble to content with a readable maximum width and room at the opposite edge. Keep sender, body, optional caption and original time distinct. A long final line moves time to a safe line. Test one emoji, a long URL and multiline mixed text.
3. Infer self only from reliable evidence. Otherwise show neutral attribution until “Choose my name” is used. List actual senders, persist per conversation and recompute sides without changing original attribution. Keep the action label after selection.
4. Long-press selects the item. Tap another to extend selection. Replace the header with count and applicable actions. Copy selected text in chronological order. Share file bytes or save media using the selected occurrences. Remove unavailable actions for a text-only selection. Back exits selection before leaving the thread.
5. Opening the conversation gallery keeps a return anchor. Jumping from a file opens the exact source occurrence even if that requires loading another page. Offer a choice of occurrences for shared content. Return restores the prior folder and selection when still valid.

### Search, date and filters

- Search replaces the header in place, focuses the field, and retains the list. Search text and sender, highlight the active hit, show position and total, and move to previous or next without dropping surrounding context. At zero matches disable navigation. Closing restores the previous reading position unless a result was explicitly chosen.
- The date action opens the existing Material date control. Interpret the chosen calendar day in the conversation zone. Scroll to its first visible message. Show a short no-results state if filtered out. Never substitute UTC midnight for a local date.
- The filter action opens GlassModalBottomSheet. Group chips by participant and attachment type. Add date presets and a range. OR within one group, AND across groups. Show the resulting count and Reset. Keep pending edits separate until Apply. Back cancels edits. Reset leaves the text query intact.
- Provide Original order, Newest, Oldest, Sender and Media type. Keep tie order stable. Sorting changes presentation only. Dismiss the sheet back to the same reader. Test search, filter, sort and Back in combination.

### Attachment interactions

| Kind | At rest | On action | Failure |
| --- | --- | --- | --- |
| Photo | Preview with aspect ratio and caption | Expand from tapped bounds, zoom, pan, swipe, overflow Share and Save, collapse to current occurrence | Retain preview with retry when full resolution is unavailable |
| Video | Poster, duration, play | Open player, start buffered playback, seek and return to poster | Show full download progress if required. Offer external open for unsupported formats |
| Voice note | Play, waveform if available, time and duration | Play or pause inline, scrub in layout direction, stop competing playback | Inline retry or unavailable state. Hide raw PTT names |
| Music or document | Useful name, type and size | Play supported audio or open a verified file via a compatible handler | Explain missing handler briefly and keep Save available when possible |
| Sticker, GIF or link | Native proportions or recognizable link | Use existing renderer or link handler | Preserve the original text or unavailable indication |
| Source omission | Small localized missing-media indication | Preserve message and context | No upload retry for bytes absent from the source |

## 4. Files

Inspect L/MediaLibrary.kt and L/MediaCatalog.kt alongside U/files/FilesScreen.kt, U/components/FolderGridItem.kt, FileGridItem.kt and FileListItem.kt in the same components folder. For the gallery inspect U/gallery/GalleryScreen.kt and U/gallery/components/GalleryTabSelector.kt.

1. Show verified cloud size, device use, reclaimable space, counts and type breakdown in a compact summary. Keep folders visible early. Use unknown or last-known status when data is stale. Physical totals use unique objects.
2. Show one logical folder for each conversation, including text-only conversations with zero media. Provide aggregate All files, retained media and Trash as scoped views. Do not turn these into additional bottom tabs.
3. Inside a folder display counts and sizes by Photos, Videos, Voice notes, Audio, Documents, Stickers, GIFs and Other. Provide a combined photo and video gallery grouped by original media date. Keep undated items identifiable. The combined view adds no bytes.
4. Offer list and grid, name or chat search, type, chat, location and protection filters, and date, size, name and type sorting. Restore the prior folder, scroll and filters on return.
5. Long-press, extend selection, select all matching across pages and show the scope and count before bulk actions. Offer Open, Download for offline use, Share, Save to device, Free device space, deletion and Jump to message only when meaningful. A filtered gallery selection excludes hidden items. Refresh counts after completion or partial failure.

## 5. Settings

Inspect U/settings/SettingsScreen.kt, SettingsSectionScreen.kt, SignedOutSection.kt, L/ChatPreferences.kt, L/LocalSettingsPolicy.kt and W/account/AccountHost.kt. Trace both signed-in and signed-out branches. Bind categories through the same grouped rows. Use horizontal page navigation for detail choices. Keep switches inline. Avoid a stack of dialogs.

| Category | Required rows and effects |
| --- | --- |
| Account | One state-based action. Signed out shows Connect Telegram. In progress returns to the actual required credential step. Connected shows account, backup health and sign-out. A lost session offers reconnect. Channel discovery runs automatically. |
| Saving | Save media to Downloads is optional and initially off. Show destination and organization when applicable. Keep source time zone here, default automatic, with a manual default for later imports. Include network preferences, cache usage and offline management. Never expose an enable-backup switch. |
| Appearance | System, light, dark and supported pure-black options. Device colors default where supported. Show live palette samples for color styles. Expose Hebrew and English through Android app-language settings. Test a locale change and restart without resetting the selected theme. |
| Security and privacy | Lock, timeout, screenshot protection, optional PIN protection initially off and recovery access. Explain consequences before changing protection or losing access. Never offer to disable cloud transcript encryption. |
| About | Installed version, update route, project link, privacy, licenses and attribution. Verify links on device. |

Remove empty categories from the visible list. Do not ship a Notifications page with no working preferences. A necessary system permission or authentication surface can use its native flow. Back returns exactly one level and retains prior scroll position.
