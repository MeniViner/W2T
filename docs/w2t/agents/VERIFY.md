# Verification and audit rubric

Apply the relevant rows from [product acceptance](../W2T-PRODUCT-SPEC.md). Run only the checks authorized for the current mode. A read-only source audit stops at source evidence. A documentation task checks documents only.

## Evidence rules

- Record revision, dirty paths relevant to the result, build identity, device or emulator, language, theme, font scale and network conditions where applicable. Use synthetic data. Keep credentials, chat content, phone numbers, session files, archive IDs and recovery material out of reports.
- Mark each assertion PASS, FAIL, BLOCKED or UNVERIFIED. PASS requires the exact observed outcome. FAIL includes steps and actual behavior. BLOCKED names the missing prerequisite. UNVERIFIED includes the exact next action. A visual check cannot prove a durable write. A local test cannot prove Telegram or Google Photos behavior.
- Keep evidence concise. Capture only newly relevant views with synthetic data. For layout, compare the reference and candidate at the same scale. For movement, observe forward and reverse actions. Record what moved and what stayed anchored. Do not dump logs or archives.

## Repeatable cases

Use a synthetic family chat with two senders, two consecutive identical messages, one multiline mixed-direction message, a system event, a photo with known earlier capture time, a photo without EXIF, a short voice note, a 70 MB seekable video and one omitted attachment. Add a second unrelated chat with the same title. Keep a known list of occurrence IDs or fixture positions, dates and expected links.

| ID | Perform | Pass condition |
| --- | --- | --- |
| A01 | Share ZIP cold and warm. Repeat with a picker, transcript alone and loose attachments in English and Hebrew. Disconnect first | One local row is readable before upload. No unsolicited reader or setup. Original sender, date, title, multiline body and media links survive restart |
| A02 | Re-import the same fixture, a shorter export, older prefix, newer suffix, a rename and unrelated same-title chat. Cancel then try each identity action | Stable folder and correct occurrence counts. Both identical messages survive. Cancel mutates nothing. No duplicate remote object |
| A03 | Test unsafe ZIP path, low space, malformed transcript, ambiguous names, omitted and unlinked files. Interrupt before commit | No unsafe writes. Previous revision survives. Each exception has the correct distinct outcome |
| A04 | With authorized test account, connect, interrupt creation and send, restart, reconnect and simulate a server wait in controlled tests | One verified channel. No duplicate sends. Work resumes with correct account and delay. Only verified work shows complete |
| A05 | Disable Downloads. Compare source, prepared, independently retrieved and shared files. Test each supported format, conflicting dates and DST boundaries | Intact source. Correct provenance, precision and offset. Final plaintext size and SHA-256 match across retrieval and sharing. Record unsupported outcomes separately |
| A06 | Use a clean second test installation, standard login, correct and wrong PINs in protected mode, a damaged test revision and another account | Recover chats, folders and links without old cache. Reject invalid recovery without data exposure or remote overwrite |
| A07 | Scroll past cold video, play, seek near end, close and retry offline. Test fallback and protected media | Record bytes before play and first frame, seek ranges and cancellation. Supported stream starts before completion. One full archive object |
| A08 | Share all gallery photos and videos to a delayed test receiver and then Google Photos when authorized. Interrupt one batch | Complete verified files reach receiver. Safe retry and cleanup. No permanent save by default. Check actual Photos timeline separately |
| A09 | Pin, simulate storage pressure, evict, delete one of two references, restore, expire Trash with a test clock and reconnect | No unverified copy lost. Active references survive. Counts reconcile. Logical deletion and physical reclaim are distinct |
| A10 | Run the visual sequence below | Component reuse and visible behavior both established. List deviations individually |
| A11 | Upgrade an isolated installation seeded with old chats, pending work and legacy files | Preserve identity, account, data, keys and links. Unknown dates stay unverified. No reset required |

## A10 visual sequence

1. Open Chats, Files and Settings. Count exactly three destinations. Check initial, loading, empty, populated, offline and error states. Verify the last row remains accessible above navigation.
2. Enter every settings category, change a real option, return and relaunch. Inspect horizontal transition, Back, palette persistence, row height, touch area and insets. No empty category or routine popup.
3. Open a long chat, scroll up, open the third photo, zoom, swipe to the fourth and return. Confirm the correct occurrence, scroll anchor and clear status bar. Scrub an inline voice note from the beginning. Verify RTL direction and readable timestamps in both bubble colors.
4. Search a sender, step between matches, jump by date, filter, sort, reset and close. Confirm query and position behavior. Long-press two items and verify selection count and actions.
5. Open the matching folder and combined gallery. Compare counts, jump to the original message, return and change layout. Repeat in English and Hebrew, dark and light, enlarged fonts and narrow width. Check TalkBack focus, control labels and gesture Back.

## Command references for an assigned build

Confirm tasks against the current checkout first. These baseline commands are for future workers. Offline dependency failure is a tooling result. Check test reports for nonzero executed counts.

```sh
./gradlew --offline --max-workers=3 --console=plain :shared:desktopTest :ui:desktopTest :android:testDebugUnitTest :desktop:test -PsplitAbis=false
./gradlew --offline --max-workers=3 --console=plain :android:assembleCloudQa :android:assembleCloudQaAndroidTest -PcloudTests=true -PsplitAbis=false
```

Only on an authorized isolated QA target with the corresponding app and test APK already installed, confirm the serial and installed package before instrumentation.

```sh
adb -s "${SERIAL:?select the authorized QA target}" shell pm path com.menis10tec.w2t.qa.cloud
adb -s "${SERIAL:?select the authorized QA target}" shell am instrument -w com.menis10tec.w2t.qa.cloud.test/androidx.test.runner.AndroidJUnitRunner
```

Never clear or replace an owner's installation for a clean-state test. Live external transfers and deletion require authorized test data and scope. Follow [repository delivery instructions](../../../AGENTS.md) for an explicitly requested release. Only then verify signed identity, version progression, upgrade behavior, APK and checksum readback. Report the exact published revision and direct download link separately from device acceptance.
