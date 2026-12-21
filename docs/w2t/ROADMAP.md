# W2T delivery roadmap

[Product and acceptance cases](W2T-PRODUCT-SPEC.md) · [Design](agents/DESIGN.md) · [Verification](agents/VERIFY.md)

## First usable milestone

Export one family chat with a photo and a voice note, and one text-only chat. Open both locally while offline. Reconnect, finish automatic backup, then sign in on a clean second installation. Find both chats without importing anything. Open the original photo from its message and share the full dated file. Re-import an overlapping export and keep one conversation. This is the first end-to-end release candidate.

## Work in dependency order

| Stage | Result | Exit check |
| --- | --- | --- |
| 1. Local import and dates | Keep the stable identity, overlap merge, source time zone and per-occurrence date policy already in the public baseline. | A01–A03 and A05. Repeat an export offline, add missing media later, retain intentional repeats and ask only on uncertain identity. |
| 2. Verified publication | Ensure the current account and revision have verified media, transcript and a discoverable index before reporting success. | A04. Test text-only, interrupted transfer, accepted send followed by timeout, failure after media, restart, stale completion and a second account. Never discard the previous verified revision. |
| 3. Automatic recovery | Restore metadata after Telegram sign-in with no local catalog, then fetch the selected occurrence on demand. | A06 and A11. Use two independent clients. The second receives only account access and remote documents. Verify correct folders, timestamps, search, media links and absence of duplicate writes. |
| 4. Reader and Files | Use the native reader, TeleDrive Files and Settings. One logical folder per chat, one combined gallery, contextual selection, voice playback and search. | A07 and A10. Test both directions, long lists, return from media, cold playback and seeking. No second full video upload. |
| 5. Sharing and retention | Share full verified files, preserve embedded dates, offer optional device saves, offline keeps and reversible deletion. | A05, A08 and A09. Check Google Photos placement, transient storage cleanup, shared references, offline deletion and 30-day recovery. |
| 6. Optional PIN and upgrade | Keep Telegram-only sign-in as the default. Add opt-in archive protection under Security using a numeric PIN of at least six digits. | A06 and A11 in both modes. Wrong PIN, lost device, legacy unlock and interrupted migration must leave data intact. No user-managed keys or passkeys. |

Reader work can proceed alongside stages 2 and 3. Do not expose cache eviction as safe until recovery of that object is demonstrated. Do not couple standard recovery to the optional PIN.

## Next implementation handoff

**Archive ownership.** Finish stage 2 on the archive branch. Check every caller of Library.publishVerified, including Android instrumentation sources. Keep the account check active. Verify the current record again after media preparation. Do not treat a successful unit test of a helper as proof of the production path.

**Recovery ownership.** Start from a reviewed stage 2 commit. Trace CloudSession.attach, ConversationIndex, TranscriptArchive.restore and Library. Reconcile before uploads can supersede remote data. Bind work to the authenticated account and channel. Load the catalog once per reconciliation, avoiding a full enumeration per chat. Distinguish an empty catalog from an incomplete read. Skip tombstones. Validate identity, schema, hashes and safe relative paths in private staging. Try an earlier valid revision of the same conversation if the latest is corrupt. Preserve local changes and unresolved conflicts. Commit atomically, refresh Chats, Files and search, and suppress upload echoes. A second attach must be idempotent. Stop on account switch and clean staging.

**Reader ownership.** Start from the latest reviewed reader commit. Cache the latest visible position when rows or messages change. During scrolling inspect only the visible viewport. Test a long chat in every sort order and after filters. Keep selection across filters, preserve each attachment occurrence and return to the same scroll anchor. Use the existing shared viewer and actual media source. Keep archive, cloud, signing and release code outside this change.

## Evidence before a release

Record which commit ran each case. Separate source inspection, JVM tests, Android test compilation, rendered checks and real service checks. The first candidate needs the end-to-end journey above on authorized test installations. A real upload, cold download, embedded metadata readback and destination timeline are separate observations. Never erase a user's installation to simulate a clean device.
