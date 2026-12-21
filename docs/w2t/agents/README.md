# W2T worker guide

**Start here on every pass, including follow-ups after context loss.** Work in the existing W2T Android checkout. A successful handoff lets the next person locate the changed behavior, reproduce it and see what remains uncertain.

## Before touching a file

1. Read the current assignment. Write down the mode, the single outcome, allowed files, prohibited changes and stopping point. Instructions for later stages do not activate those stages.
2. Read [repository instructions](../../../AGENTS.md), [product decisions](../W2T-PRODUCT-SPEC.md) and [design contract](DESIGN.md) in full. Use the table below for additional reading. If a handoff omits a required document, obtain it before changing the product. Include the product specification alongside this folder when transferring the guide.
3. Confirm the checkout with `pwd`, `git rev-parse --show-toplevel`, `git rev-parse HEAD` and `git status --short`. Preserve existing work, including untracked documents. ChatStamp is a behavioral reference in a separate project. Leave it untouched.
4. Locate the live entry point and trace one user action through to its data source and back to the rendered state. A similarly named composable, unused module or desktop preview can mislead you. Record the file and symbol that actually run.
5. Choose the applicable A01–A11 scenarios from [verification](VERIFY.md). Describe the input, action and visible pass condition before editing. For UI, identify the exact TeleDrive component, reference screen and data binding. For storage, identify the last valid durable copy and describe how it survives failure.
6. Work only inside the assignment. When an issue falls outside it, record the symptom, evidence and next dependency. Never fill a missing dependency with fake state, fabricated metrics, sample production data or a new product decision.

| Assignment | Additional required reading |
| --- | --- |
| Navigation, theme, settings or any visible change | [Screen recipes](SCREENS.md) and [verification](VERIFY.md) |
| Import, matching, local library or dates | [Import and dates](IMPORT.md), [archive](ARCHIVE.md) and [verification](VERIFY.md) |
| Account, Telegram, backup, restore or player | [Archive](ARCHIVE.md), [media lifecycle](MEDIA.md) and [verification](VERIFY.md) |
| Files, sharing, downloads, cache or deletion | [Screen recipes](SCREENS.md), [media lifecycle](MEDIA.md), [archive](ARCHIVE.md) and [verification](VERIFY.md) |
| Whole-product audit or release review | All documents here and every acceptance row in the product specification |
| Writing the next assignment | [Prompt templates](PROMPTS.md) and the relevant rows above |

## How to resolve conflicting material

Apply the latest explicit owner decision for its stated scope. Use the product specification for target behavior and this pack for execution details. Report a genuine unresolved conflict before acting on the disputed part. The base revision below describes where to start looking. It proves no feature is complete.

- Historical material includes W2T-BUILD-PROMPT.md, REFOCUS.md, broad TeleDrive capability lists and prior screenshots. Disregard old demands for Home, Gallery, Notes, arbitrary storage backup, a five-tab shell, manual backup activation or cloud-gated local reading.
- The installed product is a WhatsApp archive. The only root destinations are Chats, Files and Settings. Every file belongs to an imported conversation or its retained history. Keep unrelated existing work intact without exposing it.
- The first ordinary interaction is a WhatsApp export or picker import. After local commit the user sees the conversation in Chats. Telegram backup continues automatically. Never auto-open the reader.
- The owner controls the sequence. A worker assigned to investigate reports findings only. A worker assigned to implement changes the specified slice and verifies it. A reviewer independently checks the actual result. Use [the handoff format](PROMPTS.md) at the end.

## Locate the code

Paths below are relative to W2T. The guide uses these abbreviations in prose. Resolve them again if files move. Use the public task SHA as the baseline. The TeleDrive comparison revision is `22cfeda22d682e723b070d8c3f1dc4170d4f659f`. Preserve upstream attribution and license notices.

```sh
U=ui/src/jvmCommonMain/kotlin/com/drdisagree/teledrive/presentation
W=android/src/main/java/w2t
L=$W/local
S=shared/src/jvmCommonMain/kotlin/w2t
A=android/src/main/java/com/drdisagree/teledrive/core
J=shared/src/jvmCommonMain/kotlin/com/drdisagree/teledrive/core
T=22cfeda22d682e723b070d8c3f1dc4170d4f659f
git cat-file -t "$T"
git show "$T:$U/settings/SettingsScreen.kt"
git diff "$T" HEAD -- "$U/settings/SettingsScreen.kt"
git diff -- "$U/settings/SettingsScreen.kt"
```

Run the relevant read-only comparisons in one shell. The last command inspects unstaged edits. Also inspect staged changes with `git diff --cached` and read current files. If the reference revision is absent, use the local retained components and flag the comparison as unverified. Do not reset, merge upstream, replace the project or import a second UI toolkit.

Trace the Android launch through L/WorkspaceActivity.kt and L/IncomingShares.kt. Follow SharedDrive, SignedOutDrive, TeleDriveFrame, TeleDriveTheme, PageHost, U/scaffold/MainScaffold.kt and U/navigation/AppNavHost.kt. Inspect the providers for LocalChats, LocalMediaLibrary and LocalChatSettings. Verify authentication separately from wrapper names. Follow Back and a warm incoming share as well as cold launch.
