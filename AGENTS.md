<!-- SPDX-License-Identifier: Apache-2.0 -->
# AGENTS.md — Harmony Android Engineering & Play Compliance Rules (`v3.0.0`)

## Connected Four-Repo Ecosystem
1. **Android UI & Distribution (`midhatn/harmony-android`)** — this repository (`v3.0.0`, `versionCode = 16`, Apache-2.0). Pure Kotlin / Jetpack Compose / Gradle source only.
2. **Bare-Metal Native & Hexagon Engine (`midhatn/harmony-hexagon-v81`)** — produces all `10` native `.so` binaries (`libharmony_engine.so`, `libharmony_image_engine.so`, `libharmony_ocr_engine.so`, `libharmony_reflex_engine.so`, `libharmony_audio_engine.so`, `libq4_dsp_skel.so` `v81`, `libq4_dsp_skel_v79.so` `v79`, `libq4_dsp_skel_v85.so` `v85`, `libq4_img_skel.so` `v81`, `libq4_img_skel_v79.so` `v79`) plus Day-One bundled `waraqa_v1_q8.q4ocr` (`Apache-2.0`).
3. **Official Model Hub (`MidhatN/Qwen4-35B-A3B-HexagonV81`)** — single official Hugging Face catalog (`manifest.json` + `SHA256SUMS`) enforced across `ModelCatalog.kt`, `ImageModelCatalog.kt`, and `AudioModelCatalog.kt`.
4. **Desktop / Server MCP Companion (`midhatn/harmony_mcp`)** — `v1.1.0` (`MIT`), zero-CGo Go companion pairing over LAN/Tailscale (`128-bit` Bearer + TLS TOFU `cert_sha256`) with Harmony Android's local `@me` 11-tool MCP server.

## Hard Invariants (Never Violate)
1. **Zero Binary Blobs in Git:** Never commit `.so`, `.q4ocr`, `.apk`, `.aab`, `.jks`, `.keystore`, or `build/` directories. Pin all `11` engine/OCR artifacts exclusively in `ENGINE_VERSION.json` (mirrored identically to `app/src/main/assets/ENGINE_VERSION.json`) with exact SHA-256 digests and stage via `scripts/fetch_engine.{sh,ps1}`.
2. **Google Play `play` Flavor Permission Bar (`com.harmony.qwen4` — `PLAY_PERMS = 12`, `FORBIDDEN_PERMS_COUNT = 0`):**
   - **ALLOWED foreground-only audio & normal zero-prompt permissions:** runtime opt-in `RECORD_AUDIO` (strictly inside visible `LiveVoiceDialog` after prominent on-device disclosure, released immediately on `ON_STOP`/screen lock/Hang Up, with zero-permission `RecognizerIntent` fallback if declined), normal zero-prompt `MODIFY_AUDIO_SETTINGS` (for `MODE_IN_COMMUNICATION` hardware AEC/NS), and normal zero-prompt `com.android.alarm.permission.SET_ALARM` (for user-confirmed `AlarmClock` timer/alarm intents with `EXTRA_SKIP_UI = false`).
   - **STRICTLY FORBIDDEN** in merged `playRelease` manifest: `FOREGROUND_SERVICE_MICROPHONE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION`, `FOREGROUND_SERVICE_DATA_SYNC`, `CAMERA`, `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, `MANAGE_EXTERNAL_STORAGE`, `REQUEST_INSTALL_PACKAGES`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `BIND_ACCESSIBILITY_SERVICE`, `BIND_NOTIFICATION_LISTENER_SERVICE`, `SYSTEM_ALERT_WINDOW`, `POST_PROMOTED_NOTIFICATIONS`, `QUERY_ALL_PACKAGES`, `com.termux.permission.RUN_COMMAND`, and `android:appCategory="game"`.
   - Camera capture MUST use `TakePicture` + scoped `FileProvider` / system Photo Picker (zero `CAMERA` or storage permissions); QR scanning uses zero-`CAMERA` IPC `play-services-code-scanner`.
   - Quick Settings tile MUST launch transparent `TileStartProxyActivity` via `startActivityAndCollapse(PendingIntent)` (never call `startForegroundService()` directly from `TileService.onClick()`).
   - Large multi-GB downloads (`~39.4 GiB` All-In-One Q4 suite / `~49.3 GiB` I8 suite) MUST use `UserInitiatedDataTransferJob` (`setNotification(..., JOB_END_NOTIFICATION_POLICY_DETACH)`) as primary on API 34+ with `WorkManager` `setForeground()` fallback on API 31–33.
3. **16 KB Page-Size Compliance (Android 15/16 Mandatory):**
   - `packaging.jniLibs.useLegacyPackaging = false`, `androidResources.noCompress += listOf("so")`.
   - Every packaged APK/AAB MUST pass `zipalign -c -P 16 4`, with all `5` ARM64 JNI `.so` libraries stored uncompressed at `16384`-byte aligned offsets, all `5` Hexagon DSP skeletons under `assets/hexagon/{v81,v79,v85}/` stored uncompressed, and ZERO EM_QDSP6 DSP skeletons inside `lib/`.
4. **0.0% Decode Performance Drag & Clean Hardware-Lease Isolation:**
   - Never run 120 Hz infinite `CircularProgressIndicator` animations during token streaming; keep SSE UI updates coalesced at `>= 40 ms` and haptics strictly transition-only.
   - Keep `:engine` idle notification monitoring at `>= 30 s` diff-gated (1 s only when `busy == true`) and `PARTIAL_WAKE_LOCK` strictly busy-only.
   - Coordinate `:engine` and ephemeral `:image` strictly through `HardwareLeaseScheduler` with `0 B` Incognito flash spill and `0 MB` idle audio RAM on Voice close.
5. **Hygiene, Licensing & Attribution:**
   - Every authored source, build, CI, and doc file MUST start with `SPDX-License-Identifier: Apache-2.0` and use LF (`\n`, `CRLF = 0`).
   - Root `LICENSE` MUST remain verbatim canonical Apache-2.0 (`11,358 B`, `sha256=cfc7749b...`); keep `app/src/main/assets/licenses/AUDARAI_OPEN_LICENSE_1_0.txt` byte-identical across repos.
   - Zero personal paths, hostnames, private RFC 1918 IPs, or literal secret tokens anywhere in source, tests, or commit messages (build synthetic redaction test tokens via runtime concatenation).
   - Sign off all commits with DCO (`git commit -s`).
