# W2T — Product specification

**Revision 1.1 · Android · Target behavior**

This document records the product decisions for W2T. Use it as the reference for the next audit, implementation and acceptance testing. Where earlier build prompts disagree, follow this specification. A requirement here does not establish that a released build meets it.

## 1. The promise

A person exports a WhatsApp conversation once, opens it in W2T and can revisit the messages, photographs and voices years later. They can free space on their phone, restore the archive on another phone and take the media elsewhere with useful dates embedded in the files.

**The decisive example.** A family photo arrived on 12 March 2018 at 14:32. In 2026 the user archives the conversation. In 2035 they restore W2T on a new device, find the message, play a nearby voice note and share the entire family gallery to Google Photos. If the photo has no reliable capture time, its embedded date should put it in March 2018. If it was verifiably taken in February, the photo belongs in February and the chat message stays in March. The import, Telegram upload and later download times must never silently replace either date.

| Foundation | What W2T inherits |
| --- | --- |
| ChatStamp | WhatsApp export parsing, attachment matching, timestamp selection, embedded metadata writing and verification, organized local saves |
| TeleDrive | Actual native Android shell, design components, navigation, account connection, private channel storage, transfers, previews and streaming |
| WhatsApp | Familiar read-only conversation layout, chronology, media interaction and search |

Scope is strictly WhatsApp conversations and their associated files. General phone backups, arbitrary folder uploads, standalone notes, message sending, merging with Telegram contacts and one Telegram chat per conversation are outside this product. General file backup may be considered separately in the future.

## 2. One import, then automatic work

1. In WhatsApp the user chooses **Export chat**, with or without media, and shares to W2T. W2T also accepts an existing export through its file picker. Support ZIPs, standalone transcripts and a transcript shared alongside attachments.
2. Safely stage the granted input, stream large archives, reject unsafe paths, check available space and preserve the user's source. Handle cancellation and interrupted imports without exposing a half-written conversation.
3. Detect the transcript, clean the WhatsApp prefix and directional marks from the title, identify participants, parse localized dates and multiline messages, and associate attachments. Default to the device time zone unless the user set a different source zone under Saving. Record the zone used for each import.
4. Resolve conversation identity under section 3. In the ordinary case there is no preview, naming form, time-zone question, storage wizard or technical decision.
5. Commit the conversation locally. **Make it readable in Chats immediately after successful local processing.** Stay on the list after import. The user chooses when to enter the conversation. This supersedes the earlier rule that hid conversations until backup finished.
6. Automatically prepare and back up the transcript, archive index and media in the background. If disconnected, retain the durable local copy and queue work. Offer a direct route to Account. A text-only export still requires transcript backup.
7. Show concise, truthful progress and a subtle completion signal. Preserve usable content after partial failure. Retry recoverable failures and expose an actionable exception only when intervention is needed.

### What synchronization means

The user initiates each new WhatsApp export. W2T automates everything it can after receiving it, including merging, scheduled retries, resuming after a restart and reconciling its own Telegram archive. A schedule can process data W2T already has. It cannot by itself fetch new personal WhatsApp messages.

Android isolates private app storage. The supported source is the export explicitly shared by the user. No private database access, interception or automatic extraction is assumed. Revisit direct synchronization only if a supported, authorized source becomes available.

WhatsApp may include only recent attachments. Record observed coverage and identifiable omissions. Never claim that a successful backup of the supplied export proves the entire original WhatsApp history was exported. Restoration means rebuilding the archive in W2T. It does not promise re-import into WhatsApp.

## 3. One conversation, one folder

Give each conversation a stable internal ID independent of its display name. Use it across Chats, Files, the cloud index and restoration. Every imported message and attachment retains its relationship to that ID.

| Incoming data | Required outcome |
| --- | --- |
| Identical export | No duplicate chat, messages or cloud media. Repair missing local content when possible. |
| Confident match with newer messages | Append the new material and fill gaps in the existing conversation. |
| Older or overlapping history | Merge verified missing history in chronological order. Preserve valid repeated messages and source order on ties. |
| Changed name with strong continuity | Keep the existing identity and folder. Retain known names to help future matching. |
| Same name with uncertain identity or ambiguous overlap | Ask the user before changing existing history. |
| Same bytes in several messages or chats | Reuse compatible stored content while preserving every occurrence, sender, date and folder reference. |

Use normalized names, available participant information, overlapping sequences of messages, times and attachment fingerprints. A name alone is insufficient. A shorter export never implies deletion. Preserve ambiguous attachments as unlinked items until attribution is reliable.

**The one essential import question.** When identity is uncertain, show **Existing conversation** and **Incoming export** side by side or stacked. Compare names, participants, date ranges, message and media counts, recognizable overlap and estimated additions. Offer **Merge into this conversation**, **Create new conversation** and **Cancel**. Support choosing among several candidates. Explain the effect in plain language. If the user confirms identity but individual messages remain ambiguous, preserve the evidence and avoid silently discarding or duplicating history.

## 4. Preserve time inside the media

This is the ChatStamp contract. It applies **before cloud upload**, independently of optional device saving.

1. Preserve the source fingerprint and the original WhatsApp message timestamp, including its source zone and available precision.
2. Read existing embedded capture metadata. Prefer a reliable original capture time. Otherwise use the confidently matched message time. Never infer an unknown capture time from today's date, an archive extraction time or Telegram's message date.
3. Make this decision automatically. No normal setting or import prompt asks the user to choose a timestamp algorithm. Any future diagnostic override belongs in developer tools.
4. Prepare a working copy. Preserve image quality, video and audio streams, orientation and unrelated metadata. Avoid transcoding. Use ChatStamp's format-specific writers for supported EXIF images and video containers. Validate JPEG, PNG, WebP, MP4, MOV, M4V and 3GP individually.
5. Reopen the prepared file and verify the embedded date and offset where supported. Record the selected time, source, precision and result. For unsupported, missing or failed cases, preserve the best intact file and record the limitation. Never present an index-only date as an embedded correction.
6. Hash the final bytes and upload **one full archival version** as a Telegram document. Retain the user's source untouched. Do not upload both an untouched original and a corrected copy by default.
7. Verify the recovered plaintext against the final SHA-256 and size. Verify that the embedded date survives retrieval. Keep transfer integrity, embedded date, Android indexed date and observed gallery placement as separate results.

A shared file can appear in multiple messages at different times. Preserve all message times separately. Deduplicate by compatible final bytes and protection requirements. Distinct corrected dates may require distinct archival files even when source bytes match. Never overwrite another conversation's timestamp to save space.

## 5. The three main destinations

Bottom navigation has exactly **Chats**, **Files** and **Settings**. Chats opens first. Screens use concise labels, meaningful empty states and the user's language. Technical logs, setup narration and developer explanations stay out of ordinary screens.

### 5.1 Chats

- Show an avatar when available, otherwise initials, title, last message or human-readable media type, original last-message date and a small backup indicator.
- Provide import, search, filtering, sorting and conversation management. Default to recent conversations first. Keep active imports visible without blocking other chats.
- Distinguish local only, waiting for connection, queued, preparing, uploading, verifying, backed up, partial and failed states. Show counts per conversation and make outstanding items discoverable.
- A completed backup requires a recoverable transcript and index plus verified copies of the available media. Identify known source omissions separately. A successful login or accepted send is insufficient.
- Show current backup status in the conversation menu. Retry belongs to an actual failure. A verified conversation has no recurring invitation to back it up again.

### 5.2 Conversation reader

- Read-only, with no composer. Open at the latest message. Support smooth, paged scrolling through long histories, return to the latest message and preserve position after opening media.
- Respect Android status bars and display cutouts. Use a compact header with back, avatar, title, search, filter and overflow controls.
- Show incoming and outgoing bubbles, group senders, date separators, original times, system events and multiline text. Preserve mixed Hebrew and English. Use matching Material foreground and container colors in every theme and selection state.
- Infer the user's identity when reliable. Offer **Choose my name** in the menu and remember the selection for that conversation. Never substitute a person's name for the action label.
- Tap a photo to expand it from the bubble into a full-screen viewer. Support zoom, pan, swiping through media, sharing from overflow and returning to the same message. Use inline playback for voice notes with play, pause, seek, elapsed time, duration and waveform where available. In Hebrew playback starts on the right. Hide raw voice-note filenames.
- Show video posters, duration and a play control. Show document type, name and size. Render stickers and GIFs naturally. Recognize links. Show an honest unavailable state for missing attachments.
- Long-press to select, extend selection, copy text, share actual files or save selected media. Provide a conversation gallery and a route back to the original message from a file.
- Search inside the header by text or sender, show match count, move between matches in context and jump by date in the conversation's time zone. Keep search separate from filtering and sorting.
- Use a TeleDrive-style bottom sheet with filter chips for participants, media types and date ranges, quick date presets, result count and reset. Offer original order, newest, oldest, sender and media type. Preserve the query when changing filters.

### 5.3 Files

Use TeleDrive's file manager as the basis. The top level shows **one folder per conversation**. These are logical folders backed by the same stored objects used in the reader.

- Show total verified cloud bytes, device use, reclaimable bytes, counts and distribution by media type. Count shared physical objects once. Distinguish unknown or stale cloud totals from zero.
- Each chat folder shows photos, videos, voice notes, other audio, documents, stickers, GIFs and other files. Provide a combined chronological photos-and-videos gallery without duplicating files.
- Show folder counts and sizes, thumbnails, list and grid layouts, a cross-chat all-files view, search by name or chat, sorting by date, size, name and type, and filters by chat, type, location and protection.
- Support multi-selection, select all matching items, open, download, share, save to device, free verified local space and jump to the source message. Make the scope of bulk actions clear.

### 5.4 Settings

Use TeleDrive's grouped rows, icons, spacing, navigation stack and horizontal transitions for settings drill-down. Keep routine choices out of modal pop-ups. The media viewer uses a shared-element transition and chat controls stay in context.

| Category | Contents |
| --- | --- |
| Account | Personal Telegram login, API ID and hash where required, code and two-step verification, connected account, reconnection, backup health and sign-out. Use a consistent connection action. |
| Saving | Optional device copies, destination and folder organization, automatic source time zone with a manual default, network preferences, cache use and offline availability. Cloud backup is always enabled for imports. |
| Appearance | Material You device colors by default where supported, color and style previews, system/light/dark modes, pure black and supported TeleDrive appearance options. Hebrew and English only, integrated with Android app-language settings. |
| Security and privacy | Biometric lock, lock timeout, optional screenshot blocking, optional archive protection with a numeric PIN of at least six digits, recovery access. |
| About | Version, updates, GitHub, licenses, attribution and privacy information. |

Use the actual native Kotlin, Jetpack Compose and Material 3 Expressive foundation. Reuse TeleDrive's components and libraries first. Adapt existing components where chat semantics require it. Avoid a parallel design system or a React-based imitation. Test RTL, LTR, large text, screen readers and contrast on real rendered screens.

## 6. Telegram storage, integrity and recovery

Use the user's Telegram account through TDLib and a single dedicated private channel for the archive. W2T requires no application server, hosted database or separate cloud account. Never post to a personal contact or merge WhatsApp history into Telegram conversations.

- After authentication, automatically resume the known channel or discover and verify the correct private channel. Create one on first setup only after confirming absence. Verify account, ownership, privacy, marker and access before writing. Stop on ambiguous results, missing known channels or uncertain writes. Reconcile before retrying creation or upload.
- Persist an account-scoped transfer queue. Handle network changes, app restarts, storage pressure, cancellation, interruptions and Telegram rate limits. Honor server-directed waits. Prevent duplicate sends across retries. Never move pending data to a different account without explicit authorization.
- Keep the transcript locally and **always encrypt its cloud copy**, even with ordinary media. Encrypt sensitive recovery information, including participant names and message-to-file relationships. Media encryption is optional and off by default. Ordinary documents can be opened by someone with channel access. Protect previews consistently with the media setting. Changing protection must not silently expose an encrypted object.
- Store a versioned, recoverable index. Include conversation identity, participants, source coverage, message order and occurrence IDs, references, folder membership, filenames, MIME types, sizes, source and final hashes, timestamps and provenance, time zones, verification results, Telegram references, preview references, protection state, dimensions, duration and deletion state as applicable.
- Commit recoverable revisions so an interruption cannot replace a good archive with an incomplete one. Restore on a fresh device through account authentication, archive validation and automatic recovery of internal key material in standard mode. Rebuild conversations, folders, search and references before fetching full media on demand. Never overwrite an unknown archive on recovery failure.
- **Standard mode** uses only the existing Telegram sign-in on a fresh device. No W2T password, manual key, passkey or recovery file. Internal protection must survive loss of the original device. Anyone with equivalent Telegram access may be able to recover the archive. Do not promise independent end-to-end secrecy in this mode.
- **Optional protected mode** is off by default. A user who opts in sets a numeric PIN of at least six digits. Require it to unlock protected data on a fresh installation. Never store the PIN in plaintext or log it. Preserve existing protected archives and their legacy unlock path. Verify migration, wrong PIN, retry limits and interrupted changes before enabling this feature. Device screen lock and Telegram two-step verification are separate controls.

Encryption protects content under its stated threat model. Telegram availability, account access and recovery material remain dependencies. Avoid guarantees of permanent availability or immunity from account restrictions.

## 7. Fast browsing without duplicate uploads

Upload one full document per distinct archival file. Generate a lightweight preview during import and cache it locally. Attach a suitable thumbnail to the Telegram document when possible. Where necessary, store a protected preview separately. Keep enough information to rebuild previews on a new device.

| Interaction | Expected behavior |
| --- | --- |
| Scroll a chat or gallery | Load nearby previews and metadata. Avoid fetching full media for the entire history. |
| Open a photo | Show its preview immediately, fetch full resolution on demand and retain zoom and navigation context. |
| Play video or audio | Prefer a valid local copy. Otherwise use Media3 and TDLib range reads with buffering and seeking. |
| Seek or stop | Request the needed position, reuse available bytes and cancel unnecessary work without disrupting other readers. |
| Streaming unavailable | Fall back to a full download with visible progress. Offer an external viewer for unsupported formats. |
| Encrypted media | Authenticate each encrypted segment before playback where the format supports it. Otherwise use verified full-file decryption in private storage. |
| Offline | Keep local text, available previews and pinned files usable. Indicate which items require a connection. |

A 70 MB video needs no second full upload for streaming. Playback can start before completion on supported media. Watching the whole file may still transfer all 70 MB. Streaming success does not establish full-file integrity.

### Cache policy

Keep the durable library, disposable cache and user-owned saved copies separate. **Never put the only unverified copy into evictable cache.**

- Keep original imports and working files safe until their replacement is verified and recoverable. Move eligible local media into managed cache after verification. Keep transcripts, the index and queue durable.
- Track size, last use, frequency, active readers, pending shares, offline pins and verified remote availability. Account for preview files, partial streams, Telegram-managed storage and temporary staging without counting the same bytes twice.
- Prefer evicting stale, large, easily recovered objects. Protect active, pinned, pending, failed and unverified items. Recover gracefully if Android clears cache independently.
- Allow per-chat offline pinning, cache inspection and safe cleanup. Pinning preflights capacity and reports incomplete downloads. Never purge user-saved copies through cache cleanup.
- Proposed initial tuning is a 1 GB soft cache budget, bounded by available space, with conservative cellular prefetch. Validate on small devices and large histories before fixing limits. No technical prompts during import.

## 8. Sharing and optional device saves

**Share and Save are separate actions.** From a message, selection, category or whole conversation gallery, the user can share media through Android, including to Google Photos when available.

1. Resolve the exact selection and reuse verified local files. Estimate required space. For large selections, prepare manageable batches with visible progress and resumable cancellation.
2. Fully download, decrypt when necessary and verify each file before handing it to the receiver. A thumbnail, video stream or Telegram link cannot stand in for a file.
3. Stage missing files privately and grant temporary read-only access to the chosen target. Preserve the corrected bytes, embedded dates, filenames and usable MIME types. Support multi-file sharing.
4. Keep files available while the receiver needs them, then revoke grants and clear temporary copies. Do not create permanent Downloads or gallery copies by default. Offer **Also save to device** as an optional action without forcing a question every time.
5. Report preparation failures and allow retry. Android opening the share sheet, the receiver accepting files and Google Photos completing its own cloud upload are separate outcomes. Do not claim success that W2T cannot observe.

For **Save to device**, use ChatStamp-style organization by conversation and media category, with an option to group photos and videos. Preserve dates using supported Android storage mechanisms, avoid duplicate saves, and verify embedded and indexed timestamps independently. Direct Google account integration is outside the current scope.

## 9. Deletion and safe space recovery

- **Free device space** removes only verified, recoverable app-managed copies. The conversation and cloud references remain.
- **Remove conversation only** removes the conversation from the active library and retains its media in a discoverable retained-media view. Keep recovery links during the trash interval.
- **Delete conversation and media** moves the conversation and eligible media to Trash. Preserve other conversations' references. Explain the affected scope and shared objects before confirmation.
- **Delete cloud media** identifies affected messages and local copies first. Protect any local copy the user elected to keep from later cache eviction. Never silently re-upload deliberately removed items.
- **Trash lasts 30 days.** Use recoverable logical deletion and record expiry across devices. Restore original relationships on undo. Permanently purge only after expiry or explicit permanent deletion, after checking remaining references. Reconcile offline deletions on reconnect. Never claim that moving an item to Trash has already reclaimed remote storage.

## 10. Acceptance tests for the forthcoming audit

These are target outcomes. Record each as passed, partial, failed or unverified against a specific build. Distinguish code inspection, automated tests, emulator behavior and live-device results. Use synthetic or explicitly authorized material.

| ID | Scenario | Evidence required |
| --- | --- | --- |
| A01 | Import Hebrew and English exports, with and without media | Correct titles, dates, roles, multiline text and attachment links. No routine questions. A readable local chat appears before transfer completion. |
| A02 | Re-import an identical, extended, older, renamed or ambiguous conversation | Stable identity, no duplicate history or uploads, accurate comparison and safe cancel for uncertain matches. |
| A03 | Import incomplete, malformed or oversized data | No unsafe writes or loss of previous history. Clear distinctions between source omissions, unmatched files and upload failures. |
| A04 | Back up through a real Telegram account | One verified private channel, working automatic connection, document uploads, observable progress and correct recovery after interruption. |
| A05 | Verify an image and video with known timestamps, missing EXIF, conflicting dates and time-zone boundaries | Compare source, prepared copy, independently retrieved Telegram file and shared file. Verify hashes and embedded dates. Report unsupported cases. |
| A06 | Restore on a clean second device with no original cache | Recover encrypted transcripts, folders, links and protected previews. Confirm a wrong PIN fails safely and account switching cannot leak data. |
| A07 | Browse a large history and play a cold-cache 70 MB video | Measure initial network traffic, time to first frame, seeking, cancellation and fallback. Confirm one full archival upload. |
| A08 | Share an entire conversation gallery to Google Photos | Verify full files, batch behavior, clean temporary storage and actual timeline placement for photos and videos. Confirm no permanent device copies without consent. |
| A09 | Evict cache under low space, pin offline, remove a shared file and restore from Trash | No loss of unverified or pinned files, correct counts, safe 30-day recovery and no broken unrelated references. |
| A10 | Compare the rendered UI with TeleDrive and conversation expectations | Test real navigation, animations, search, date jumps, multi-selection, RTL playback, light/dark contrast and large text. |
| A11 | Upgrade an existing W2T installation | Preserve local chats, account binding, keys and older cloud objects. Identify legacy files lacking verified embedded dates. Never silently mark them corrected or destructively replace them. |

**Release practice.** For ordinary development, follow the source-commit handoff in AGENTS.md. Only for an explicitly requested release, preserve signing identity and app data, increment the Android version and code, test the build, publish the signed APK and checksums to the [W2T release catalog](https://github.com/MeniViner/W2T/releases), verify the public download against the local artifact and provide a direct link. Document unverified behavior. A specification-only revision does not trigger an app release.

## 11. Reference materials

- [WhatsApp export workflow and media coverage](https://faq.whatsapp.com/1180414079177245/?cms_platform=android) and [Android app-specific storage](https://developer.android.com/training/data-storage/app-specific)
- [Telegram file quality](https://telegram.org/faq#q-how-do-i-send-photos-in-full-quality) and [TDLib range downloads](https://core.telegram.org/tdlib/docs/classtd_1_1td__api_1_1download_file.html)
- [TeleDrive source snapshot](https://github.com/Mahmud0808/TeleDrive/tree/22cfeda22d682e723b070d8c3f1dc4170d4f659f) including its [preview resolver](https://github.com/Mahmud0808/TeleDrive/blob/22cfeda22d682e723b070d8c3f1dc4170d4f659f/ui/src/jvmCommonMain/kotlin/com/drdisagree/teledrive/presentation/preview/PreviewContentResolver.kt) and [stream reader](https://github.com/Mahmud0808/TeleDrive/blob/22cfeda22d682e723b070d8c3f1dc4170d4f659f/shared/src/jvmCommonMain/kotlin/com/drdisagree/teledrive/core/media/TelegramMediaByteSource.kt)
- ChatStamp native reference in the sibling repository under `modules/chatstamp-native/android/src/main/java/com/chatstamp/nativebridge/`, especially `MediaTimestamps.kt`, `ScopedMediaSaver.kt` and the video timestamp writer.
