# W2T 0.1.1 • Play closed-test candidate

Branch `codex/w2t-play-rc2` starts at RC1 `8b4026bc7a8b6b62b62387d51368f9846b20d216`.
Android ID `com.menis10tec.w2t`, code 23, min 30, target 37. New installations
start in Hebrew. English remains available through Appearance and Android app languages.
The versioned delivery report records the tested source revision, signatures, device
runs, live scope and distribution state. A local build alone grants no tester access.

| Case | Change and verification boundary |
| --- | --- |
| A01 | Android shares, the picker and review use private staging. Journal the intended account during the local commit. An unassigned import requires a decision if ownership is ambiguous. |
| A02 | Merges retain the stable conversation ID. Reader, Files selections, search hits and queued saves reject superseded revisions. Search caches compressed message text only in process. |
| A03 | Reparse before the record swap. Pin and save recheck scope, local source and available space. A failed import must leave the last readable record intact. |
| A04 | A generation-scoped inventory replaces repeated full scans. A known private channel is checked before discovery. The writer journal distinguishes refused preparation from uncertain sends. Retry deadlines survive process death. The job provides a network-constrained safety net. |
| A05 | Dated occurrences retain original and archival digests. Uploading alone cannot confirm a backup. A cached transport path can leave verification limited. A live interruption reproduced this case, so unrelated files now continue while completion remains withheld. |
| A06 | Restore text and dated folders first. Reconcile exact message locators and sizes, flag missing remote objects, and withhold unsafe reclamation. Streamed transcript records support large histories alongside v1 reads. Protected legacy recovery remains. |
| A07 | Chat, folder and gallery resolve a common player with cancellable range reads. Small ordinary covers are separate from playback and verification. Synthetic Media3 timings apply only to the tested transport. |
| A08 | Share the selected occurrence in batches with temporary URI grants. Downloads uses stable per-chat folders and verified output receipts. External timeline placement needs separate destination testing. |
| A09 | Use remote sizes for cold pins. Resume incomplete pins, check physical ownership before local eviction, and preserve references during 30-day Trash recovery. Physical cloud collection remains synthetic. |
| A10 | TeleDrive navigation, settings rows, gallery tabs and day headers remain native. Search opens in the toolbar. The reader has a dated media route, seeking, inline playback and per-chat status. |
| A11 | Retain the RC1 signing lineage and test upgrades separately from a clean install. A locally signed split does not establish Play delivery. |

Archive PIN migration is exercised against synthetic storage only. The production wire
cannot atomically retire old ordinary documents, previews and legacy readers. Standard
access remains tied to Telegram. Keep the original files whenever verification is
pending or limited. No private keys, user content or login information belong here.

## Historical W2T-004 implementation status

Code checked at `8ca9aad1c18241a63864a8774194ee4c4c2dbc4d` on `codex/w2t-004-core-product`. Public base `c148d7a86412fd9c4a630469c5681311249f9253`. Reviewed reader input `32af21544d034f8b1a6e7d130d73dc75ab0c8680`.

## Android acceptance

| Case | Implementation and evidence | Next validation |
| --- | --- | --- |
| A01 Share and read locally | Existing staged import and immediate visibility retained. Chats now shows backup state for text-only conversations as well. Android unit tests passed. See `local/ChatSession.kt`, `local/Chats.kt` and `ingest/ChatImport.kt`. | Share a ZIP, transcript and loose attachments to a cold and warm app in English and Hebrew. Restart offline. |
| A02 Re-import identity | Existing stable IDs, identity review and ordered merge retained. Identical repairs and merges use the record lock. Local Trash hides matching exports until restored. Import instrumentation compiled. See `local/Library.kt`. | Execute import instrumentation and re-import a renamed, older and extended export on a device. |
| A03 Invalid or interrupted input | Existing staged extraction, source grants and safe-path handling retained. Restore validates its own paths and archive IDs before installation. Unit tests passed for rejected archive content and identity mismatches. See `ingest/StreamImport.kt` and `archive/TranscriptArchive.kt`. | Interrupt a real share, test low storage and inspect retained partial imports. |
| A04 Verified Telegram backup | Standard binding reconciles before draining. Backup intent is durable and account-scoped. Media readback precedes transcript and index readback. Completion checks the committed record revision and current account. Unit tests passed for text-only publication, rejected index writes, corrupt readback, accepted timeout and stale completion. See `cloud/CloudSession.kt`, `archive/ArchivePublication.kt` and shared `w2t/cloud/BoundDrive.kt`. | Exercise live discovery, creation, reconnect, a server wait and interrupted verification on an authorized test account. Queue intent survives process death; retries resume when the app and Telegram session restart. There is no independent background worker. |
| A05 Dates and original bytes | Existing ChatStamp-compatible preparation and EXIF/video writers retained. Sharing can return the recorded archival bytes directly after digest verification. Separate occurrence dates remain attached to the source messages. The two-installation Android test compiled. See `save/MediaPreparation.kt` and `cloud/ArchivalTransfer.kt`. | Execute the repeat-occurrence test and inspect date, offset, orientation and streams for every supported format on Android. |
| A06 Clean recovery | Automatic reconciliation discovers immutable index generations, restores safe records in private staging, skips tombstones and fetches media on demand. A corrupt transcript can fall back to an earlier indexed generation. A newer generation only fast-forwards an already verified local record with a known parent and no pending changes. The two-root test compiled and archive fallback ran on JVM. See `archive/ArchiveReconciliation.kt` and `local/Library.kt`. | Execute the two-root test, then restore on an independently authorized clean installation with the same account. Verify protected archive unlock and account switching. |
| A07 Media playback | Reader opens cold videos through the TDLib range transport and Media3. Plain document reads are bounded and encrypted documents use the existing authenticated frame reader. The failure path offers verified download. Inline voice controls show elapsed time and duration. Source and Android compilation verified. See `cloud/StreamPlayer.kt`, `drive/TdCloudWire.kt` and `local/AttachmentPreview.kt`. | Measure bytes transferred before first frame, seek and cancellation. Verify codecs, voice controls and right-to-left gestures on Android. |
| A08 Share and save | Reader and Files use the archival resolver and Android's native share sheet. Files supports selecting a whole gallery. The share transport limits one operation to 250 files and checks available storage. Existing optional Downloads saving retained. See `local/Reader.kt`, `local/MediaLibrary.kt` and `local/AttachmentPreview.kt`. | Test a delayed receiver, a large gallery and Google Photos timeline placement. |
| A09 Retention | Reader moves chats to reversible local Trash. Files rechecks the Telegram object before removing its device copy. Remote conversation tombstones are honored on restore. Cloud Trash synchronization, retention expiry and shared-object collection remain open. See `local/Library.kt` and `local/MediaLibrary.kt`. | Verify re-import after local Trash, shared references, storage pressure and recovery from another installation. |
| A10 Reader, Files and Settings | Integrated native reader, in-context search, date jump, cached latest position, contextual selection, photo gestures and Files folders with list/grid and message navigation. Existing TeleDrive settings hierarchy retained and the routine manual create action removed. Unit tests cover reader sorting and selection logic. See `local/Reader.kt`, `local/MediaLibrary.kt` and `cloud/DrivePanel.kt`. | Run the visual sequence in both languages and themes, examine long-chat and scrolling performance, and verify TalkBack and settings navigation. No rendered inspection was performed. |
| A11 Upgrade | Legacy captions, content-addressed transcripts, existing account protection and local record migration remain supported. The index reader only downloads legacy candidates within the index size bound and reuses parsed generations in a session. Upgrade tests were not executed on Android. See `archive/ConversationIndex.kt` and shared `w2t/cloud/BoundDrive.kt`. | Upgrade an isolated installation with pending work, legacy archive generations and protected media. |

The first wave of device QA should exercise A04 and A06 together with one media chat and one text-only chat. The legacy index format can require reading small, untyped objects during its first scan. Concurrent publishers without a shared parent are held for reconciliation. Incompatible or wholly unreadable catalog generations require explicit recovery.

## Verification

Offline Gradle wrapper with Temurin JDK 25, Android SDK at `/opt/homebrew/share/android-commandlinetools`, two workers and `-PsplitAbis=false`. Counts come from JUnit XML.

| Task | Executed | Failures | Errors | Skipped |
| --- | ---: | ---: | ---: | ---: |
| `:shared:desktopTest` | 374 | 0 | 0 | 0 |
| `:ui:desktopTest` | 22 | 0 | 0 | 0 |
| `:desktop:test` | 16 | 0 | 0 | 0 |
| `:android:testDebugUnitTest` | 211 | 0 | 0 | 0 |
| Total | 623 | 0 | 0 | 0 |

`:android:compileDebugKotlin` and `:android:compileDebugAndroidTestKotlin` passed. No Android device tests were executed. Live Telegram behavior and Google Photos placement are unverified.
