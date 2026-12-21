# Telegram archive and recovery

Use product sections 6–7 and acceptance A04–A07 and A11. Trace W/account/AccountHost.kt, W/account/AccountSession.kt, W/cloud/CloudSession.kt, W/drive/TdCloudWire.kt, S/drive/CloudWire.kt and S/cloud/{BoundDrive,CloudDocuments,CloudIndex,DriveQueue}.kt. Compare the pinned TeleDrive A/telegram/TdLibTelegramClient.kt and J/transfer/TransferExecutor.kt. Verify the live call chain before adapting a method.

## Connection and destination

1. Obtain TDLib authorization state for the current session. Display only the required step for API credentials, phone, code or two-step verification. Persist the session securely. Derive the Account action from this single state on every screen. Do not confuse a restored login with a writable archive.
2. Bind each job to the intended Telegram account. Keep unbound local data separate until the intended account is established. Pause on sign-out or account change. Never let a new session inherit another account's queued work, previews, keys or search results.
3. Check the known channel ID for this account first. Verify ownership, privacy, expected marker, archive identity and required access. Reconcile incomplete discovery and paginated results. A title of W2T alone cannot authorize a write.
4. On initial setup only, after confirmed absence, serialize creation of a single private archive channel. Record creation intent durably before the request. Persist the returned identity and verify it before sending user content. After timeout, restart or conflicting results, reconcile first. An inaccessible known channel requires recovery. Blind creation risks a second archive.
5. Keep all conversation folders logical. Never send to contacts, Saved Messages as a fallback or a per-chat channel. Use the user's own TDLib session and Telegram storage. No W2T backend. Honor waits and limits. Make no claim that account restrictions are impossible.

## Transfer state and visible truth

| State | Evidence | Next action |
| --- | --- | --- |
| Local only | Committed source and transcript exist | Establish durable work intent |
| Waiting for connection | Missing authorized session, network or verified destination | Resume on the correct event. Link to Account only when user action is needed |
| Queued | Account-scoped persistent work exists | Resume through one owner per logical job |
| Preparing | Validating media, correcting dates, hashing or protecting content | Persist final object identity, size and protection |
| Uploading | A request is active | Record remote identifiers and bytes. Reconcile uncertain acknowledgements |
| Verifying | Telegram accepted a document | Retrieve independently, authenticate, decrypt if needed, verify size and plaintext hash, check metadata |
| Partial or failed | Missing required object, integrity mismatch or failed index commit | Preserve good objects and local source. Retry affected work only |
| Backed up | Recoverable encrypted transcript and index revision plus every supplied required object verified | Expose status and counts. Keep known WhatsApp omissions and date limitations separate |

Keep pending work across restart. On retry use the logical operation ID, account, archive, content identity and protection to resolve a prior send before repeating it. Respect server-directed waits, persist the earliest retry and avoid rapid polling. A missing permission, full storage or wrong key requires a specific remedy. Never leave an unexplained permanent spinner.

## Commit and recovery order

1. Snapshot the previous known-good revision. Prepare the transcript, occurrence links and final media from [import](IMPORT.md). Protect cloud transcript and sensitive index contents even when media protection is off. Keep names and relationships out of plaintext captions, diagnostics and markers. Ordinary media remains readable to channel users. Media encryption defaults off. Protect related previews consistently.
2. Persist version, archive and conversation IDs, aliases, participants, source coverage, raw and parsed chronology, occurrence order, file links, names, MIME, dimensions, duration, sizes, source and final hashes, provenance, verification results, protection version, remote document and preview locators, tombstones and retention deadlines. Keep durable remote references that can be resolved in another session.
3. Upload and verify required objects, then publish an authenticated recoverable revision referencing them. Keep incomplete work separate. Detect a newer competing revision before committing. Reconcile changes without silently overwriting newer history or deletion records. Retain the last valid revision until the replacement can be recovered.
4. Verify from independent bytes. A TDLib cached source path, a send acknowledgement and a locally stored expected hash cannot prove a successful round trip. For encrypted content authenticate before use and compare the decrypted output with the final plaintext digest. Record corrupted or unsupported content honestly.
5. On a fresh installation authenticate the same account, verify channel identity, recover keys, validate the revision and reconstruct Chats, Files, search, original timestamps and preview references. Fetch full media on demand. On missing keys, tampering or unsupported schema preserve the remote archive untouched. Offer recovery without automatically creating an empty replacement.
6. On upgrade inventory legacy records and protection versions. Preserve IDs, keys, channel binding, working copies and login. Treat older media without embedded-date evidence as unverified for dates. Require a reversible, verified migration before any replacement. No destructive reset.

**Recovery policy.** Follow product section 6. Telegram login alone must restore a standard archive. Optional PIN protection accepts at least six digits. Preserve existing legacy credentials. No new user-facing key management. Before changing formats, document key custody, wrong PIN and device loss behavior, upgrade and rollback. Test on a second client without device secrets.
