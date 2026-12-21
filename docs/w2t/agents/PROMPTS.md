# Assignment templates for the owner-directed loop

The prompt author writes one bounded assignment at a time. The worker returns evidence and stops. Only the next explicit assignment starts another pass. Replace every bracketed field before sending. These examples are templates and do not initiate any work.

## Required opening for every prompt

> Work in the existing W2T checkout. Read AGENTS.md, docs/w2t/agents/README.md, docs/w2t/W2T-PRODUCT-SPEC.md and docs/w2t/agents/DESIGN.md in full. Read [additional documents by exact path] before proceeding. Follow the real Android route. Reopen DESIGN.md before reporting. Preserve all previous work. Use synthetic data. Do not modify ChatStamp. The single outcome for this pass is [observable result]. The mode is [mode]. Allowed files and operations are [exact list]. Excluded work is [list]. Stop at [specific boundary].

## Read-only audit prompt

> Trace [exact user gesture] from [starting screen and initial state] through [expected files and symbols] to [observable destination or durable effect]. Compare the active code with [pinned TeleDrive component] and [product section and acceptance ID]. Inspect alternate signed-out, RTL and failure paths where relevant. Return a table with expected behavior, actual source path and line, observed runtime behavior if authorized, impact, missing proof and smallest next assignment. Flag dead code and fake state separately. Do not edit, install, build, publish or contact external services. A source-only finding leaves runtime behavior UNVERIFIED.

## Implementation prompt

> Reproduce [specific failure] with [fixture and steps]. Record the current result. Write a regression check for [expected result]. Follow [entry point] through [state owner] to [rendered component or writer]. Reuse [specific TeleDrive component and parameters] and preserve [existing behavior]. Implement these steps in order [numbered operations]. Cover [empty, loading, success, offline, cancellation and failure behavior as applicable]. Do not touch [explicit unrelated paths and flows]. Run [exact checks]. Test [gesture sequence] against [reference and acceptance rows]. Report the handoff below and stop at [boundary]. Follow AGENTS.md for source commit and authorized push. Release only on explicit request.

## Independent review prompt

> Review [revision or bounded diff] against [acceptance rows]. Inspect the actual changed path and its caller. Reproduce [steps] using [authorized environment]. Compare [reference] with [rendered state] and verify [data invariant]. Report failures in descending order of user impact. Include file, symbol, reproduction, expected result, observed result and a precise retest. Do not silently fix issues, widen scope or accept a screenshot as proof of persistence.

## Example of sufficient precision

For a settings appearance review, identify U/settings/sections/AppearanceSection.kt, ThemeColorPicker and ThemeColorTile. Trace supportsDynamicColor, the saved ThemeColor and the applied palette through TeleDriveTheme. Compare a supported fresh install, an explicit manual color after restart and an unsupported device. Verify selection semantics in Hebrew and English. Require a visible palette change and persistence. Exclude chat layout, Telegram transport and any release from that review.

## Required handoff

1. **Scope** — mode, revision, outcome and exact files read or changed.
2. **Trace** — user action → live component → state owner → data source → visible result. Include paths and symbols.
3. **Reference** — reused component, reason for any adaptation and remaining visible differences.
4. **Verification** — acceptance ID, command or gesture, expected, observed, verdict and environment. Distinguish host, emulator, device and external evidence.
5. **Preservation** — prior work left intact, migration or recovery impact and unresolved risks.
6. **Stop** — one smallest next assignment and the missing evidence it would resolve. Do not execute it.
