<!-- SPDX-License-Identifier: Apache-2.0 -->
# Google Play Foreground Service (`specialUse`) & User-Initiated Transfer Declaration — `v4.2`

Use these exact declarations and the demo video script in **Google Play Console -> App content -> Foreground service permissions** for **`com.harmony.qwen4` (`v4.2`, 100% APK-only upgrade over `v4.1.0` with zero model weight re-downloads and `+0` new permissions)**.

---

## 1. Declared Background & Foreground Components (Exact Manifest Match)

1. **Foreground Service (`specialUse`) — Local AI Inference, Image Lease & Dedicated API Hub:**
   - **Service Component:** `com.harmony.qwen4.engine.HarmonyEngineService` (`android:process=":engine"`, `android:exported="false"`)
   - **Type:** `android:foregroundServiceType="specialUse"`
   - **Manifest Subtype (`android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE` verbatim):**
     > `User-initiated on-device LLM inference and local image generation engine (Hexagon NPU and ARM64 CPU) serving a local loopback OpenAI-compatible API for Harmony chat and local developer tools`
   - **Note on `:image` Subprocess (`HarmonyImageService`) & Foreground-Only Live Voice:** `:image` runs as a bound ephemeral service (`android:exported="false"`, `android:process=":image"`) exclusively coordinated by `:engine` under a single-accelerator lease; it declares **zero** extra FGS types or permissions. Likewise, `v4.2` Full-Duplex Live Voice (`RECORD_AUDIO` + `MODIFY_AUDIO_SETTINGS`, `PLAY_PERMS=12`, `FORBIDDEN_PERMS_COUNT=0`, powered by Option 2 Voice + AV Video Pack: Apache-2.0 `Cohere Transcribe 2.0 (2B)` + `Supertone/supertonic-3` + `Smart Turn v3.2` + `14.39 MiB` AV Video Pack) runs **strictly in the foreground** inside `LiveVoiceDialog` and releases `AudioRecord` + unmaps audio `.q4aud` weights (`0 MB` idle audio RAM) immediately on `ON_STOP`/screen lock/Hang Up — Harmony declares **ZERO `FOREGROUND_SERVICE_MICROPHONE`**.
2. **Multi-GB Model Downloads (`RUN_USER_INITIATED_JOBS` / Android 14–16 UIDT — NOT `dataSync` FGS):**
   - **Service Component:** `com.harmony.qwen4.models.ModelTransferJobService` (`BIND_JOB_SERVICE`, `RUN_USER_INITIATED_JOBS`)
   - **Why UIDT instead of `dataSync` FGS:** Resumable downloads of the unchanged **3-Option `MidhatN/Harmony-v4` Catalog** (**`20.58 GiB`** Core AI + optional **`1.31 GiB`** Voice & AV Video Pack + optional **`4.35 GiB`** universal `FLUX.2-klein-4B` Image Generation; zero weight re-downloads for existing `v4.1.0` users) use Android's official **User-Initiated Data Transfer (`UIDT`)** job API (with pause/resume, SHA-256 verification, and Wi-Fi awareness) rather than `foregroundServiceType="dataSync"`, avoiding Android 15/16's 6-hour `dataSync` FGS OS timeout and keeping Harmony's declared FGS footprint minimal (only `specialUse`).

---

## 2. Why `specialUse` Is Required (Copy-Paste into Play Console Justification)
> Harmony runs a local 35-billion-parameter on-device AI model (`Qwen4-35B-A3B` universal `2.02 bpw` FITQ 2.0) plus on-device image generation (`FLUX.2-klein-4B`) on Qualcomm Hexagon NPU / Adreno GPU / ARM64 CPU, and provides an optional user-initiated **Dedicated API Hub & `@me` Local MCP Server** serving a local OpenAI-compatible HTTP endpoint (`127.0.0.1:8080/v1` loopback by default, or opt-in 128-bit Bearer-authenticated local Wi-Fi LAN) for Harmony's chat UI and the user's own local developer tools.
>
> Resumable multi-GB model downloads (`20.58 GiB` Core AI + optional `1.31 GiB` Voice & AV Video + optional `4.35 GiB` Image Generation) already use Android's official User-Initiated Data Transfer job API (`ModelTransferJobService` / `RUN_USER_INITIATED_JOBS`) rather than a `dataSync` foreground service. However, no standard Android foreground service type covers long-running on-device LLM/image inference combined with a local developer API server (`dataSync` has a 6-hour limit and targets cloud sync; `shortService` is capped at 3 minutes, whereas keeping multi-GB neural weights resident in memory across active chat, coding-agent, or image-generation sessions spans interactive user sessions).
>
> The service is **strictly user-initiated** (started only when the user opens API Hub and taps Start, sends a local prompt, triggers local image generation, or taps the opt-in Quick Settings tile), shows an **ongoing high-visibility notification with a 1-tap "Stop & Unload" button**, automatically unloads weights after 15 minutes of inactivity unless the user explicitly enables background keep-ready, releases its scoped `PARTIAL_WAKE_LOCK` immediately when stopped or idle, and never starts silently on boot.

---

## 3. 45–60 Second Play Console Demo Video Script (Exact `v4.2` UI)
Record a single continuous screen recording (no cuts, MP4/WebM or unlisted YouTube link accepted by Play Console) on a physical Android phone:

1. **0:00–0:08 — Open Harmony & Dedicated API Hub:** Launch **Harmony: Offline Private AI**, tap the **API Hub** icon (or open Drawer **≡ -> API Hub**). Show that the local server is **Stopped** by default and set to **USB Loopback (`127.0.0.1:8080/v1`)**.
2. **0:08–0:22 — Start User-Initiated Local Engine / API Hub:** Tap **Start Local Engine** (or pull down Android Quick Settings and tap the **Harmony API** tile). Accept the contextual notification permission prompt if first time, then pull down the Android notification shade.
3. **0:22–0:36 — Show Persistent Notification & Active Local Service:** Point out the ongoing **"Harmony Inference Engine"** notification displaying live status and the explicit **Stop** action. Return to **API Hub** (showing local status, client presets, `@me` MCP status, and opt-in 128-bit token LAN toggle) or switch to **Chat** to stream a quick local reply while the persistent notification remains visible.
4. **0:36–0:52 — 1-Tap Stop & Unload:** Pull down the notification shade and tap **Stop** (or tap **Stop Engine** inside API Hub / Settings). Show the persistent notification disappearing immediately and the engine returning to **Stopped** cleanly.
