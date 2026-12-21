# W2T engineering instructions

Work only in the public MeniViner/W2T repository. Preserve the existing native Android product, Apache license and TeleDrive attribution. Start from the exact assigned public branch and commit. Never import another repository's history or publish real chats, account data, credentials, signing files, internal logs or private screenshots.

Read the [roadmap](docs/w2t/ROADMAP.md), [product specification](docs/w2t/W2T-PRODUCT-SPEC.md), [worker guide](docs/w2t/agents/README.md) and [design contract](docs/w2t/agents/DESIGN.md). Read the relevant task guides listed there. A roadmap entry describes a target. Work only on the assigned scope. The latest explicit owner decision takes precedence.

Trace the active Android route. Reuse TeleDrive components. Keep the app in English and Hebrew with RTL. No fabricated calls, live presence, decorative controls, developer explanations or generic drive destinations. Preserve every previously readable local chat and verified remote revision.

Work on a dedicated branch. Use synthetic fixtures. Run focused tests and compile affected test sources. Report separate counts for executed tests and any checks that only compiled. If tools are missing, deliver a complete unified diff against the assigned SHA with unverified checks clearly marked. Never weaken tests just to pass. Include the base, final SHA, changed files and remaining limitations.

Only push to the assigned branch. No force pushes. No merge, workflow change, device installation, real Telegram activity, release, signing or version change without explicit authorization.
