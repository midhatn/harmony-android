<!-- SPDX-License-Identifier: Apache-2.0 -->
# AGENTS.md — Harmony Android Engineering & Play Compliance Rules

## Connected Three-Repo Model
1. **Android UI & Distribution (`midhatn/harmony-android`)** — this repository. Pure Kotlin / Jetpack Compose / Gradle source only.
2. **Bare-Metal Native & Hexagon Engine (`midhatn/harmony-hexagon-v81`)** — produces `libharmony_engine.so`, `arm24a_fitq4code_v81.so`, and `arm24a_fitq4code_v79.so`.
3. **Official Model Hub (`MidhatN/Qwen4-35B-A3B-HexagonV81`)** — single primary model weights source enforced in `ModelCatalog.kt`.

## Hard Invariants (Never Violate)
1. **Zero Binary Blobs in Git:** Never commit `.so`, `.apk`, `.aab`, `.jks`, `.keystore`, or `build/` directories. Pin engine releases exclusively in `ENGINE_VERSION.json` with exact SHA-256 digests and stage via `scripts/fetch_engine.{sh,ps1}`.
2. **Google Play `play` Flavor Permission Bar (`com.harmony.qwen4`):**
   - **STRICTLY FORBIDDEN** in merged `playRelease` manifest: `MANAGE_EXTERNAL_STORAGE`, `REQUEST_INSTALL_PACKAGES`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `FOREGROUND_SERVICE_DATA_SYNC`, `com.termux.permission.RUN_COMMAND`, `RECORD_AUDIO`, `CAMERA`, and `android:appCategory="game"`.
   - Voice input MUST use `RecognizerIntent.ACTION_RECOGNIZE_SPEECH` (zero mic permission); camera capture MUST use `TakePicturePreview` / system Photo Picker (zero camera/storage permissions).
   - Quick Settings tile MUST launch transparent `TileStartProxyActivity` via `startActivityAndCollapse(PendingIntent)` (never call `startForegroundService()` directly from `TileService.onClick()`).
   - Large multi-GB downloads MUST use `UserInitiatedDataTransferJob` (`setNotification(..., JOB_END_NOTIFICATION_POLICY_DETACH)`) as primary on API 34+ with `WorkManager` `setForeground()` fallback on API 31–33.
3. **16 KB Page-Size Compliance (Android 15/16 Mandatory):**
   - `packaging.jniLibs.useLegacyPackaging = false`, `androidResources.noCompress += listOf("so")`.
   - Every packaged APK MUST pass `zipalign -c -P 16 4`, with `lib/arm64-v8a/libharmony_engine.so` stored uncompressed at a `16384`-byte aligned offset, `assets/hexagon/{v81,v79}/libq4_dsp_skel.so` stored uncompressed, and ZERO DSP skeletons inside `lib/`.
4. **0.0% Decode Performance Drag:**
   - Never run 120 Hz infinite `CircularProgressIndicator` animations during token streaming; keep SSE UI updates coalesced at `>= 40 ms` and haptics strictly transition-only.
   - Keep `:engine` idle notification monitoring at `>= 30 s` diff-gated (1 s only when `busy == true`) and `PARTIAL_WAKE_LOCK` strictly busy-only.
5. **Hygiene, Licensing & Attribution:**
   - Every authored source, build, CI, and doc file MUST start with `SPDX-License-Identifier: Apache-2.0`.
   - Zero personal paths, hostnames, private RFC 1918 IPs, or tokens anywhere in source, tests, or commit messages.
   - Sign off all commits with DCO (`git commit -s`).
