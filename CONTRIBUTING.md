<!-- SPDX-License-Identifier: Apache-2.0 -->
# Contributing to Harmony Android (`midhatn/harmony-android`)

Thank you for helping improve Harmony! Every security audit, bug fix, localization refinement, accessibility improvement, and test strengthens offline private AI on Android. See [`CONTRIBUTORS.md`](CONTRIBUTORS.md) for the community roll and [`AGENTS.md`](AGENTS.md) for the concise engineering ruleset.

## Prerequisites & Local Development Modes

- **JDK 17 or 21** and **Android SDK 36** (`compileSdk = 36`, `minSdk = 31`, `targetSdk = 36`).
- Binary `.so` and `.q4*` artifacts are **never committed to git**. Pick the workflow that matches your change:
  1. **Pure UI / JVM / Kotlin development (no native binaries needed):**
     ```bash
     ./build_apk.sh --cpu-ui-only           # Windows: .\build_apk.ps1 -CpuUiOnly
     ./gradlew :app:testPlayDebugUnitTest :app:testSideloadDebugUnitTest --no-daemon
     ```
  2. **Full local APK with pinned prebuilt engine binaries (`harmony-hexagon-v81`):**
     ```bash
     ./scripts/fetch_engine.sh              # Windows: .\scripts\fetch_engine.ps1
     ./build_apk.sh --fetch-engine          # Windows: .\build_apk.ps1 -FetchEngine
     ```
  3. **Full local APK from a sibling `harmony-hexagon-v81` source checkout:**
     ```bash
     ./build_apk.sh --engine-dir ../harmony-hexagon-v81
     ```

## Required Local Verification Before Opening a PR

Run these exact checks locally and paste the verbatim command output summary into the PR template:

```bash
./gradlew \
  :app:testPlayDebugUnitTest \
  :app:testSideloadDebugUnitTest \
  :app:lintVitalPlayRelease \
  :app:processPlayReleaseMainManifest \
  --no-daemon
```

If your change affects native packaging, resources, ProGuard/R8, or Gradle configuration, also build both debug APKs and verify 16 KB alignment:

```bash
./gradlew :app:assemblePlayDebug :app:assembleSideloadDebug --no-daemon
"$ANDROID_HOME"/build-tools/*/zipalign -c -P 16 4 app/build/outputs/apk/play/debug/app-play-debug.apk
"$ANDROID_HOME"/build-tools/*/zipalign -c -P 16 4 app/build/outputs/apk/sideload/debug/app-sideload-debug.apk
```

All PRs must pass the three branch-protected GitHub Actions gates without weakening coverage:
- `Hygiene, ENGINE_VERSION Schema & Zero-Binary Gate`
- `Dual-Flavor Unit Tests, Play Lint & Merged Manifest Audit`
- `verify`

## Branching, Atomic PRs & Commit Hygiene

- Branch off latest `origin/main` using a clear prefix (`fix/`, `feat/`, `docs/`, `ci/`, `test/`).
- Keep each PR focused on **one** issue or logical change; avoid unrelated formatting churn or drive-by refactors.
- **Line endings:** Strictly LF (`\n`, `CRLF = 0`).
- **SPDX header:** Every authored `.kt`, `.java`, `.xml`, `.kts`, `.pro`, `.ps1`, `.sh`, `.md`, `.yml`, `.yaml`, and `.py` file must include `SPDX-License-Identifier: Apache-2.0` within its first 500 characters.
- **DCO Sign-Off (Mandatory):** Sign every commit with `git commit -s` (`Signed-off-by: Your Name <your@email>`), certifying the [Developer Certificate of Origin](https://developercertificate.org/).

## AI-Assisted & Coding Agent Pull Requests Policy

AI coding assistants and agents are welcome as **productivity multipliers for engaged human contributors**, subject to strict accountability and quality rules aligned with [`AGENTS.md`](AGENTS.md):

1. **Human-in-the-Loop Accountability & Comprehension:** You own 100% of every line you submit. Before opening a PR, you must personally read, test, and understand the entire diff and be able to explain every design decision, edge case, and trade-off during review without consulting an AI.
2. **No Autonomous or Unsupervised Submissions:** Do not allow bots or autonomous agents to run `git push`, `gh pr create`, `gh issue create`, or post unsolicited PR/issue comments or reviews without explicit human review and confirmation. Unsupervised "drive-by" agent PRs will be closed.
3. **Human-Only Legal DCO (`Signed-off-by:`) & Transparent Disclosure:**
   - Only a human contributor may add `Signed-off-by:` (`git commit -s`). Never sign off on behalf of an AI or let an AI invent/alter legal attribution.
   - When AI tools meaningfully assist with code, tests, or docs, disclose the tool/model via an `Assisted-by: <Tool / Model>` commit trailer and complete the **AI Assistance & Human Accountability** section in `.github/pull_request_template.md`.
   - Never use `Co-authored-by:` for AI models or tools.
4. **Scope & Verbatim Evidence Discipline:** Keep AI-assisted PRs tightly scoped to a single issue, avoid speculative abstractions or unrelated refactors, and never paste fabricated or extrapolated test/benchmark numbers. Report only exact commands executed and verbatim observed results.

## License, Binary & Privacy Firewall

- **Permissive License Discipline:** This repository is licensed under canonical **Apache-2.0** (`LICENSE`). Never copy, translate, or vendor code or weights governed by **GPL, AGPL, LGPL, BUSL-1.1, MITNC-1.1, OOML, CC-BY-NC**, or proprietary terms. Preserve `LICENSE`, `NOTICE`, and `app/src/main/assets/licenses/*` verbatim.
- **Zero Tracked Binaries:** Never commit `.so`, `.q4*`, `.apk`, `.aab`, `.jks`, `.keystore`, or `build/` directories (`TRACKED_BINARIES = 0`).
- **Zero PII / Environment Leaks:** Never include personal workstation paths, hostnames, private RFC 1918 LAN IP addresses, device serials, or secret tokens in source, tests, docs, commits, or PR descriptions. (Unit tests verifying redaction/SSRF filters must construct synthetic fixtures safely.)
- **Pinned GitHub Actions:** Any workflow action reference in `.github/workflows/*.yml` must be pinned to a full 40-hex commit SHA.

## Domain Guardrails

- **Google Play `play` Flavor (`com.harmony.qwen4`):** Maintain `PLAY_PERMS = 12` and `FORBIDDEN_PERMS_COUNT = 0`, `extractNativeLibs = false`, `allowBackup = false`, `localeConfig = @xml/locales_config`, and `appCategory != "game"`. Keep `RECORD_AUDIO` strictly foreground-only inside visible `LiveVoiceDialog` (zero `FOREGROUND_SERVICE_MICROPHONE`). Keep `play-services-code-scanner` scoped strictly to `playImplementation` so `sideload` (`com.harmony.qwen4.direct`) contains **zero** GMS/MLKit/Firebase modules.
- **16 KB Page Alignment (`PT_LOAD`):** Keep `packaging.jniLibs.useLegacyPackaging = false` and `androidResources.noCompress += listOf("so", "q4ocr")`. All `6` ARM64 JNI `.so`s live in `jniLibs/arm64-v8a/`; all `6` Hexagon `v81`/`v79`/`v85` DSP skeletons live under `assets/hexagon/{v81,v79,v85}/` (never in `lib/`).
- **Sacred Quran Uthmani Verbatim Isolation:** Never route `QuranMushafPipeline`, `Tanzil HQUR`, or `SACRED_QURAN_UTHMANI_VERBATIM` content through ordinary Arabic ITN, spelling normalization, or `OrdinaryArabicScriptConverter`.
- **Consumer UX & Performance:** Preserve the 3-Option Model Catalog (`Harmony V8 Core`, `Voice Pack`, `Image Generation Pack`), the 5-Item top-level Consumer Settings (power-user features belong in Developer Options), `0.0%` token-decode UI drag, and `HardwareLeaseScheduler` resource isolation (`0 B` Incognito flash spill, `0 MB` idle audio RAM).

## Coordinating Cross-Repo Engine ABI Changes (`harmony-hexagon-v81`)

When a change alters native JNI signatures, engine behavior, or staged native artifacts:

1. **Land the native change first** in [`midhatn/harmony-hexagon-v81`](https://github.com/midhatn/harmony-hexagon-v81) and wait for its CI/release artifacts (including all `6` ARM64 JNI `.so`s, `6` Hexagon DSP skeletons, bundled `waraqa_v1_q8.q4ocr`, and `6/6` native debug symbols).
2. **Update `ENGINE_VERSION.json` and its mirror `app/src/main/assets/ENGINE_VERSION.json` identically** with the pinned `engine_release_tag`, 40-hex `engine_commit`, exact `size_bytes`, and 64-hex `sha256` digests for every updated entry.
3. **Link both PRs/tags explicitly** in your `harmony-android` PR description (e.g., `Depends on / matches midhatn/harmony-hexagon-v81#<num>` or release tag) and verify `./scripts/fetch_engine.sh` + dual-flavor Gradle tests pass cleanly.
