# W2T account restore

This branch adds an optional Google connection in Settings → Account. The Android release uses Firebase Authentication and the default Cloud Firestore database in the W2T project. Google sign-in makes a standard library readable on a clean installation. Telegram still authenticates independently for attachment access. An account hint is available after the first successful association with the standard drive. No pre-existing account can be inferred from a WhatsApp export.

## Configure a new checkout

Use a Firebase CLI login with access to the W2T project. The registered Android client must match the application ID and the certificate used to install the build. Fetch the ignored SDK configuration locally.

```sh
npx -y firebase-tools@latest apps:sdkconfig ANDROID 1:865610084194:android:618d60d554ba74b791c63b \
  --project w2t-menis10tec --out android/src/release/google-services.json
./gradlew --max-workers=2 -PsplitAbis=false :android:compileReleaseKotlin :android:processReleaseResources
```

The generated web client ID comes from this configuration. Keep the file out of source control. Debug, review and cloud QA use the disabled provider. A successful QA run in those variants cannot establish that real Google sign-in works.

## Data boundaries

- Each authenticated Google UID has its own Firestore path. The application uploads portable transcripts, conversation metadata and immutable index generations. Attachment names, dates, digests and verification references support later retrieval. File contents, thumbnails and playable media stay out of Firestore. No Firebase Storage dependency is required.
- The original standard Telegram library can be read during migration after authenticating the Telegram account and its drive. Reusable migration decisions require a matching scope. Existing Telegram backups are preserved. Unlinked legacy installations retain their existing Telegram path. Ambiguous local imports are kept local. Password-protected archives are excluded.
- Display the linked name and username. If the username is absent, the fallback uses a masked phone suffix. The account hint is informational. No Telegram session, API credentials, password or PIN is copied to Firestore.
- Portable preferences include appearance, language, saving, time zone, named sender per conversation, sorting and playback. Device-specific locks, credentials, file permissions and cache contents stay local. Local app-private copies of transcripts and settings support the existing offline reader. Firestore uses an in-memory SDK cache.
- The index and content are independently read back. A text receipt cannot authorize eviction of a device-only attachment. Trash changes are logical. Previous cloud generations are retained. Google recovery does not add end-to-end encryption. Evaluate cloud retention, privacy disclosures and rules before broad distribution.

## Focused checks

```sh
npm --prefix firebase-tests install --no-audit --no-fund --ignore-scripts --package-lock=false
npx -y firebase-tools@latest emulators:exec --project demo-w2t-firebase --only firestore "node firebase-tests/rules.cjs"
./gradlew --max-workers=2 -PsplitAbis=false :android:testDebugUnitTest \
  --tests 'w2t.firebase.*' --tests 'w2t.local.RestartJourneyTest'
```

For device acceptance, use a dedicated test account and synthetic messages on two isolated installations. Confirm the Google chooser, sign out, return to the same account, check Hebrew and English display, and restore on the second device with Telegram disconnected. Verify the account hint and original text, settings, timestamps and attachment placeholders. A different Google account must have no access to this library. Connect the correct Telegram account and fetch one attachment. Check that no duplicate file was sent and that the original device still protects any unverified media. Keep account details and exports out of logs and test evidence.
