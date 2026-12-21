# Media lifecycle

Read [archive](ARCHIVE.md) and [screen recipes](SCREENS.md). Acceptance A05–A09 applies. Every operation below starts with an occurrence reference and resolves the actual stored object, its protection, available copies and active readers.

## One document, several uses

Trace L/AttachmentPreview.kt, L/LocalImages.kt, L/MediaCatalog.kt, W/cloud/StreamPlayer.kt and S/cloud/BoundDrive.kt. Compare the pinned TeleDrive U/preview/PreviewContentResolver.kt, A/media/AndroidThumbnailStore.kt, A/media/TelegramDataSource.kt, J/media/{MediaSourceFactory,TelegramMediaByteSource,BufferedMediaByteSource}.kt and J/transfer/PreviewUploader.kt.

1. Generate a lightweight preview during preparation. Record its dimensions, origin and protection. Prefer an appropriate attached thumbnail for ordinary documents. Use a protected preview reference where required. Never expose a plaintext thumbnail of protected content.
2. On scroll request metadata and nearby previews only. Bound prefetch and cancel requests for items outside the window. Reuse in-flight work. Scrolling past a 70 MB clip must never initiate its full download.
3. On open prefer an intact local file, then resolve the actual archive document. Check that BoundDrive.stream accepts the namespace produced by syncMedia. At the baseline the generic file path and chat media path need separate inspection. An existing player demo proves nothing about this route.
4. For supported cold media, connect the Media3 data source to TDLib byte ranges. Translate requested position and length, handle short reads, buffer nearby data and reflect real buffering. Seeking must prioritize the new range. Closing one player releases its own requests while preserving other consumers.
5. Authenticate encrypted chunks before rendering. If random access is unavailable, download the complete protected file privately and verify before playback. For unsupported streaming, show download progress and retry. Never upload a second full video for playback or ask the user to choose an encoding.
6. For a cold 70 MB test record bytes before first frame, time to first frame, ranges after seeking near the end, bytes after close and number of full remote objects. A completed playback can consume the whole file. Only the independent integrity check qualifies it for eviction.

## Cache and offline behavior

Maintain separate records for durable local content, verified remote objects, disposable cache, active share staging and user-owned saves. Inventory TDLib storage, previews and partial ranges without double counting the same path or object.

- Exclude the sole local copy, pending preparation, unverified transfers, failed uploads, protected local keeps, pins, active reads and outstanding shares from eviction. Confirm remote availability and usable keys before removal. Recheck eligibility immediately before deleting.
- Rank remaining candidates by low recent use, low frequency, large reclaimable size and ease of retrieval. The product proposes a 1 GB soft budget. Validate against free space and actual device behavior. Avoid eager cellular downloads.
- Pinning a chat preflights available space, fetches missing objects, verifies full files and reports incompleteness. Preserve pins outside OS-disposable cache. Unpinning removes protection from eviction only when otherwise safe.
- If Android clears cache, reopen local text immediately. Rebuild previews or refetch missing objects on demand. Never delete a message because a disposable path disappeared.

## Share versus save

Start at L/AttachmentPreview.kt and sendCopies, L/MediaLibrary.kt, W/save/MediaSaver.kt and W/save/SaveDestinations.kt. Check URI lifetimes with a receiver that delays opening the files.

1. Freeze the chosen occurrence IDs and count, including off-screen results. For an entire chat gallery select only its photos and videos. Resolve compatible identical objects once per transfer and retain links to every selected occurrence.
2. Determine verified local availability, missing bytes, working space for decryption and receiver limits. Prepare manageable batches when necessary. Track completed and remaining items. Allow cancellation, retry and continuation without silently dropping a failed file.
3. Fully download and verify plaintext, filenames, MIME types and embedded dates before handing each batch to Android. Reject partial streams, stale previews and Telegram links as file substitutes. Keep temporary plaintext in private staging.
4. Use Android's share sheet with readable content URIs, minimal temporary read grants and a multi-item action for multiple files. Let the user select Google Photos when available. No permanent Downloads copy by default. Offer “Also save to device” as an optional action.
5. Keep grants valid for delayed reads. Returning to W2T alone does not establish that the receiver finished. Have an explicit cleanup policy covering delayed reading, abandoned shares and restart. Verify revocation and removal after safe expiry.
6. Distinguish prepared, handed off, opened by receiver and independently observed in Google Photos. W2T cannot claim the target finished uploading based on a chooser result.
7. For explicit Save, write under one discoverable destination grouped by conversation then type. Allow a combined photos-and-videos folder. Show the resulting folder and provide an open action. Preserve names without overwriting collisions. Avoid duplicate saves on repeat. Verify embedded fields, MediaStore values and visible gallery position independently.

## Deletion matrix

| Action | Required effect | Never do |
| --- | --- | --- |
| Free device space | Evict eligible app-managed copies only. Show actual recovered bytes | Remove cloud references, pins or user saves |
| Remove conversation only | Hide from active Chats, retain media in a discoverable view and preserve recovery links | Orphan files or silently remove cloud media |
| Delete conversation and media | Show affected counts and shared references, then move eligible records to Trash | Break a different conversation's attachment |
| Delete cloud media | List impacted messages and local copies, protect chosen local keeps and persist deletion intent | Let automatic backup resurrect the object |
| Restore | Reattach original IDs, dates, folders and links. Reconcile with subsequent imports | Create a duplicate conversation |
| Permanent purge | After 30 days or explicit permanent deletion, check live references and leases again, then verify actual removal | Claim remote space at the time of logical deletion |

Persist deletion times and expiry across devices. Record offline intent before queueing reconciliation. A stale remote revision or older import must never silently reverse a deletion. If the same final file belongs to A and B, delete A, reopen B and restore A. Both occurrences must still point to one intact object.
