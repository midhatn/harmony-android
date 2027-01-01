<!-- SPDX-License-Identifier: Apache-2.0 -->
# AGENTS.md — Harmony Android Engineering & AI Agent Rules (`v4.2.2`)

Canonical Single Source of Truth for human contributors and AI coding agents working on **`midhatn/harmony-android`** (`v4.2.2`, `versionCode = 23`, Apache-2.0). See [`CONTRIBUTING.md`](CONTRIBUTING.md) for the full contributor guide.

## Commands First (Run Before Opening Any PR)

```bash
# Required dual-flavor unit tests, Play lintVital & merged Play Release manifest
./gradlew :app:testPlayDebugUnitTest :app:testSideloadDebugUnitTest \
  :app:lintVitalPlayRelease :app:processPlayReleaseMainManifest --no-daemon

# Optional dual-flavor debug APK build (CI also checks zipalign -c -P 16 4)
./gradlew :app:assemblePlayDebug :app:assembleSideloadDebug --no-daemon

# Stage pinned native binaries from harmony-hexagon-v81 (NEVER commit binaries)
./scripts/fetch_engine.sh          # Windows PowerShell: .\scripts\fetch_engine.ps1
./build_apk.sh --cpu-ui-only       # Windows PowerShell: .\build_apk.ps1 -CpuUiOnly
```

## Architecture & Connected 4-Repo Ecosystem (`v4.2.2`)

1. **`midhatn/harmony-android`** *(this repo)*: Pure Kotlin / Jetpack Compose Material 3 (`app/src/{main,play,sideload,test,testSideload,androidTest}`). Packages under `com.harmony.qwen4`: `agent`, `appfunctions`, `arabic`, `data`, `engine`, `image`, `mcp`, `models`, `ocr`, `office`, `quran`, `reflex`, `service`, `studio`, `ui`, `video`.
2. **`midhatn/harmony-hexagon-v81`** (`v4.2.2`, `80d322e`, Apache-2.0): Produces all `12` hardened native `.so` binaries (`6` ARM64 JNI: `libharmony_engine.so`, `libharmony_image_engine.so`, `libharmony_ocr_engine.so`, `libharmony_reflex_engine.so`, `libharmony_audio_engine.so`, `libharmony_av_video_engine.so`; `6` Hexagon `v81`/`v79`/`v85` DSP skeletons: `libq4_dsp_skel*.so` + `libq4_img_skel*.so`), bundled `waraqa_v1_q8.q4ocr`, and `6/6` native debug symbols — `14` SHA-256 pinned entries in `ENGINE_VERSION.json` (mirrored verbatim to `app/src/main/assets/ENGINE_VERSION.json`).
3. **`MidhatN/Harmony-v4`** (Hugging Face): Official 3-Option model hub (`core/`, `voice/` + AV video, `image/`).
4. **`midhatn/harmony_mcp`** (`MIT`): Zero-CGo Go desktop companion (TLS TOFU `cert_sha256` + 128-bit Bearer) pairing with Android's local `@me` 11-tool MCP server.

## Hard Product, Play & Safety Invariants

- **Play Flavor (`com.harmony.qwen4`):** Strictly `PLAY_PERMS = 12`, `FORBIDDEN_PERMS_COUNT = 0`, `appCategory != "game"`, `localeConfig=@xml/locales_config`, `extractNativeLibs=false`, `allowBackup=false`. Runtime `RECORD_AUDIO` is foreground-only inside visible `LiveVoiceDialog` (released immediately on `ON_STOP`/screen lock/Hang Up, zero `FOREGROUND_SERVICE_MICROPHONE`, zero-permission `RecognizerIntent` fallback). Camera uses `TakePicture`/Photo Picker; QR uses zero-`CAMERA` `play-services-code-scanner` (`playImplementation` only — zero GMS/MLKit in `sideload`). Quick Settings tile uses `TileStartProxyActivity` (`startActivityAndCollapse`). Multi-GB downloads use UIDT on API 34+ with WorkManager fallback on API 31–33.
- **Forbidden Play Permissions:** Never add `FOREGROUND_SERVICE_MICROPHONE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION`, `FOREGROUND_SERVICE_DATA_SYNC`, `CAMERA`, `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, `MANAGE_EXTERNAL_STORAGE`, `REQUEST_INSTALL_PACKAGES`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `BIND_ACCESSIBILITY_SERVICE`, `BIND_NOTIFICATION_LISTENER_SERVICE`, `SYSTEM_ALERT_WINDOW`, `POST_PROMOTED_NOTIFICATIONS`, `QUERY_ALL_PACKAGES`, `READ_PHONE_STATE`, or `com.termux.permission.RUN_COMMAND`.
- **16 KB `PT_LOAD` Alignment (Android 15/16 Mandatory):** Keep `useLegacyPackaging = false`, `noCompress += listOf("so", "q4ocr")`, `zipalign -c -P 16 4` green, all `6` ARM64 JNI `.so`s uncompressed at 16 KB offsets, and all `6` Hexagon DSP skeletons under `assets/hexagon/{v81,v79,v85}/` (zero EM_QDSP6 skeletons in `lib/`).
- **Sacred Quran Uthmani Verbatim Isolation:** `QuranMushafPipeline`, `Tanzil HQUR`, and `SACRED_QURAN_UTHMANI_VERBATIM` flows MUST stay 100% isolated from ordinary Arabic ITN/script normalization (`OrdinaryArabicScriptConverter`, `ArabicAsrItn`, typography harmonizers) — zero mutation of Rasm, Divine Name, diacritics, or Waqf marks.
- **3-Option Models + 5-Item Consumer Settings:** Keep onboarding and Models strictly 3-Option (`Harmony V8 Core`, `Voice Pack`, `Image Generation Pack`) and top-level consumer Settings to 5 items (power-user controls belong under Developer Options).
- **0.0% Decode Drag & Hardware-Lease Isolation:** No 120 Hz infinite spinners during token decode; coalesce SSE UI updates (`>= 40 ms`); keep `:engine` idle notification polling `>= 30 s` diff-gated and `PARTIAL_WAKE_LOCK` busy-only; coordinate `:engine`/`:image`/voice via `HardwareLeaseScheduler` with `0 B` Incognito flash spill and `0 MB` idle audio RAM.

## Three-Tier Boundaries

### Always
- Run `:app:testPlayDebugUnitTest`, `:app:testSideloadDebugUnitTest`, `:app:lintVitalPlayRelease`, and `:app:processPlayReleaseMainManifest` before asking for review.
- Preserve all 3 branch-protected CI check names verbatim: `verify`, `Hygiene, ENGINE_VERSION Schema & Zero-Binary Gate`, and `Dual-Flavor Unit Tests, Play Lint & Merged Manifest Audit`.
- Start every authored source, build, CI, script, and doc file with `SPDX-License-Identifier: Apache-2.0` and use LF-only line endings (`CRLF = 0`).
- Keep root `LICENSE` verbatim Apache-2.0 and keep `app/src/main/assets/licenses/*` intact.
- Add or update dual-flavor JVM unit tests for every bug fix or behavioral change.

### Ask First
- Adding or upgrading Gradle dependencies or GitHub Action versions (all actions MUST be pinned to full 40-hex commit SHAs).
- Changing `ENGINE_VERSION.json` or JNI signatures (requires coordinated `midhatn/harmony-hexagon-v81` release/PR).
- Modifying Play/Sideload manifest declarations, permissions, service types, or `play-store/` compliance docs.
- Changing the 3-Option model catalog, 5-Item consumer Settings layout, or public MCP/OpenAI/Ollama API schemas.

### Never
- Commit `.so`, `.q4*`, `.apk`, `.aab`, `.jks`, `.keystore`, or `build/` artifacts (`TRACKED_BINARIES = 0`).
- Copy, port, or vendor GPL, AGPL, LGPL, BUSL-1.1, MITNC-1.1, OOML, CC-BY-NC, or proprietary code/weights.
- Commit personal workstation paths, hostnames, private RFC 1918 LAN IPs, device serials, or literal secret tokens (build synthetic redaction test fixtures via runtime concatenation).
- Bypass `HarmonyBinaryValidator`, SSRF/CSRF guards, KV-AEAD crypto-shred, or Sacred Quran verbatim isolation.
- Run `git push`, `gh pr create`, `gh issue create`, or post PR/issue comments/reviews without explicit human confirmation.

## AI Coding Agent Rules

1. **Human-in-the-Loop Accountability & Comprehension:** Every contributor using an AI coding agent owns 100% of every line in the PR and MUST be able to explain every change, invariant, and trade-off without consulting an AI.
2. **No Autonomous / Unsupervised Submissions:** Agents MUST NEVER autonomously push branches, open PRs/issues, or submit unsolicited reviews without explicit human approval after human review of the diff.
3. **Human-Only Legal DCO (`Signed-off-by:`):** Only a human may certify Developer Certificate of Origin sign-off (`git commit -s`). Disclose AI tooling with an `Assisted-by: <Tool / Model>` commit trailer and the PR template checkbox — never attribute AI tools in `Co-authored-by:`.
4. **Scope & Verbatim Evidence Discipline:** Keep each PR scoped to one focused issue/change with zero drive-by refactors. Never guess, extrapolate, or fabricate test, lint, or benchmark outputs — report only exact commands run and verbatim observed results.
5. **Strict License & Privacy Firewall:** Enforce Apache-2.0 SPDX headers, LF-only (`CRLF = 0`), zero copyleft/non-commercial/proprietary material, zero tracked binaries, and zero PII/paths/IPs/serials/tokens across code, tests, docs, and commit/PR text.
