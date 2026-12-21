# Import, identity and timestamp contract

Use product sections 2–4 and acceptance A01, A02, A03, A05 and A11. Start at L/IncomingShares.kt, W/ingest/ChatImport.kt, StreamImport.kt and ArchiveLimits.kt in W/ingest, S/chat/Transcript.kt, L/Library.kt and L/ChatSession.kt. Trace the actual path for each source. The following describes required behavior, independent of the current persistence format.

## Intake to local commit

1. Accept a WhatsApp export ZIP, a transcript alone or transcript plus attachments through share and picker. Treat URI access as temporary. Acquire readable input while granted. Use bounded native streams and private staging. Check space during extraction as well as before it. Reject traversal, unsafe paths, oversized expansion and unsafe collisions. Preserve unrelated user files.
2. Assign a durable import identifier. Distinguish a resumed job from a new export. Keep progress outside committed chat history. On cancellation or process death, recover or remove only this job's incomplete staging. Never destroy the last committed revision.
3. Detect the transcript using structure and localized patterns. Avoid selecting an arbitrary text attachment. Support Hebrew and English, bracketed and dash formats, direction marks, 12/24-hour times, multiline bodies, system messages, omitted media and group names. Keep original text and raw date alongside parsed values. Decide date order from coherent evidence across the export. Mark unresolved dates as uncertain.
4. Strip known export wrappers, extensions and stray directional marks from display titles. Preserve meaningful punctuation and names. Use available metadata for a readable fallback when the source is _chat.txt. Never use a generic filename as identity.
5. Match explicit attachment references to safe relative paths first, then unique normalized candidates. Preserve raw names and original message links. Avoid guessing from file order, nearest time or repeated basename. Distinguish omitted at source, present but unlinked, unreadable and failed upload. Keep unlinked supplied files discoverable in the same folder.
6. Resolve identity below. Commit the revision, links and durable backup intent together or use a recoverable journal. Restart between each step must converge to one readable revision and one outstanding job. Leave a previous revision readable while updating.
7. Refresh Chats and Files from that revision. Return to Chats. Queue transcript, index and available media automatically, including text-only imports. Local reading works during sign-in, outage and transfer. Scheduled work handles received data only.

## Conversation identity and repeat imports

Keep separate identifiers for conversation, import, message occurrence, attachment occurrence and stored bytes. Preserve aliases, participants, source coverage, sequence and original precision. A normalized title locates candidates. It never establishes identity alone.

| Evidence | Action | Required check |
| --- | --- | --- |
| Same previously accepted export with known mapping | Return existing result and repair eligible missing data | No new chat, duplicate occurrence, upload or resurrection of deliberate deletion |
| Unique coherent sequence of matching senders, timestamps, bodies and attachment evidence with compatible participants | Merge missing spans, retain old identity and aliases | Older prefix, new suffix and holes appear once. A shorter export deletes nothing |
| Renamed chat with strong continuity | Keep stable folder and earlier aliases | A later export under the old name still finds the same candidate |
| Same title, weak overlap, conflicting evidence or multiple candidates | Pause before any merge or upload | Compare and ask. Preserve all existing records on cancel |
| Distinct conversation with no plausible match | Create one conversation and folder | A repeated display name can coexist after explicit separation |

For uncertainty, show Existing conversation and Incoming export as aligned sections. Include names, participants, date range, message and media totals, recognizable overlap and estimated additions. Let the user inspect each candidate. Offer “Merge into this conversation”, “Create new conversation” and “Cancel”. No default merge. Save an explicit separation decision for matching later repeats. A chat-level decision cannot settle indistinguishable individual occurrences. Keep unresolved evidence outside committed duplicate history for later reconciliation.

Use sequence alignment with neighboring anchors and occurrence multiplicity. For an existing sequence A, OK, OK, B and an incoming sequence OK, OK, B, C with the same timestamps and senders, expect A, OK, OK, B, C when alignment is unique. A global set of message hashes loses the second OK. Sorting on timestamp alone can reorder a minute-resolution export. Preserve source order for ties.

## Date restoration before the first upload

Trace W/save/MediaTimestamps.kt, W/save/Mp4Timestamps.kt, W/save/MediaSaver.kt and the call to syncMedia in W/cloud/CloudSession.kt. Compare the sibling ChatStamp native writers read-only. Check which file reaches Telegram with optional Downloads disabled. A local save writer alone cannot fix a cloud archive.

1. Record the untouched source hash, message time, precision, source zone and any explicit offset. Default to the device zone at intake unless Saving supplies an override. Later travel or changing settings must never reinterpret past imports.
2. Read embedded capture fields with format-aware readers. Validate calendar values, precision, offset and contradictory fields. Reject placeholder dates and unsupported guesses. Keep reliable capture time even if earlier than the message. Otherwise use the confidently linked message time. Preserve uncertainty for ambiguous DST times, missing offsets or weak matches. Never use extraction, upload, download or current time as a substitute.
3. Work on a private copy. Preserve pixels, streams, orientation, duration, unrelated metadata and original file. Write supported fields without transcoding. Cover JPEG, PNG, WebP, MP4, MOV, M4V and 3GP individually. Do not assume one container's success covers another.
4. Reopen the closed output. Read back date and offset where supported. Check decodability and unchanged media properties. If a writer fails or damages content, retain the intact source and mark the limitation. Keep selected time, provenance, precision, writer outcome and actual embedded readback separate.
5. Compute SHA-256 and size on final plaintext bytes. Bind each occurrence to the prepared artifact before enqueueing. Deduplicate only compatible final bytes and protection policy. Different corrected dates can require distinct objects from identical source bytes.
6. Upload one full document per distinct prepared artifact. Verify a separate retrieval against size, plaintext hash and date. Reuse those same corrected bytes for sharing and saving. Keep Android indexed date and actual Gallery or Photos placement as independent observations.

**Worked case.** A photo with no capture date arrives on 12 March 2018 at 14:32 in Asia/Jerusalem. Its corrected supported copy should show that local message time. A second photo verifiably captured in February retains February. Both messages remain in March. Repeat with Downloads off, clear only a disposable test cache and retrieve remotely. A 2026 upload date in the Telegram UI says nothing about either file's embedded date.
