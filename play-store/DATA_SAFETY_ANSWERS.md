<!-- SPDX-License-Identifier: Apache-2.0 -->
# Google Play Console — Data Safety Questionnaire Answers (`v3.0.0`)

Use these exact, 100% truthful answers when filling out **App content -> Data safety** in Google Play Console for **`com.harmony.qwen4` (`v3.0.0`, `versionCode = 16`)**.

**Live Privacy Policy URL to paste in Play Console -> App content -> Privacy policy:**  
`https://github.com/midhatn/harmony-android/blob/main/play-store/PRIVACY_POLICY.md` *(verify it returns HTTP 200 publicly before submitting; if GitHub Pages is enabled, you may alternatively use your public GitHub Pages URL for this exact policy).*

---

## 1. Overview & Collection Summary
- **Does your app collect or share any of the required user data types?**
  - **No.** Harmony operates zero developer-owned servers, requires no account or sign-in, collects zero telemetry/analytics/ads/crash-SDK identifiers, and executes LLM chat (`Qwen4-35B-A3B` / `Harmony V6-B`), Tier-0 Reflex (`Qwen3.5-0.8B`), built-in Day-One offline Arabic PDF & book OCR (**Waraqa v1** + searchable Arabic PDF export `waraqa#26` via bare-metal ARM64 assembly `libharmony_ocr_engine.so` + bundled `assets/waraqa/waraqa_v1_q8.q4ocr` + `Waraqa Turath H=96`), document/image vision, on-device photorealistic image generation (`Ming-Image-0.2-Design`, FP8, MIT), and local `AppFunctions` / `ROLE_ASSISTANT` / `@me` 11-tool MCP actions strictly on-device.
  - *Note on Full-Duplex Live Voice & Ephemeral On-Device Audio (`RECORD_AUDIO` + `MODIFY_AUDIO_SETTINGS`):* Harmony requests optional **foreground-only `RECORD_AUDIO`** plus normal zero-prompt **`MODIFY_AUDIO_SETTINGS`** (required for `AudioManager.MODE_IN_COMMUNICATION` hardware echo cancellation) (`PLAY_PERMS=11`, `FORBIDDEN_PERMS_COUNT=0`, **zero `FOREGROUND_SERVICE_MICROPHONE`**) strictly after showing a prominent on-device privacy disclosure (*"100% on-device — your voice never leaves this phone"*). Microphone capture operates exclusively while `LiveVoiceDialog` is visible in the foreground, uses matched `16 kHz / 16 kHz` shared-session hardware `AcousticEchoCanceler` + `NoiseSuppressor`, processes audio 100% on-device ephemerally in RAM via offline VAD + Harmony's 12 GB-RAM-safe 2-file Voice Bundle (**`Cohere Transcribe 2.0 Nano`** Apache-2.0 `280.6 MiB` or optional `2B Pro` + flagship **`Audar-TTS-V1-Flash + NeuCodec`** near-lossless `Q8_0` AudarAI Open License v1.0 / Apache-2.0 `752.4 MiB`, 6 built-in synthetic non-real voices — or ultra-compact **`SILMA TTS v1 + Vocos 24 kHz`** Apache-2.0 / MIT `178.1 MiB` / `186,738,368 B` fallback), and releases `AudioRecord`, restores audio routing, and unmaps audio weights (`0 MB` idle audio RAM) immediately on `ON_STOP` / screen lock / Hang Up. If the user declines `RECORD_AUDIO`, Harmony seamlessly falls back to zero-permission offline-first `RecognizerIntent` and SAF `audio/*` import. **Zero audio bytes are transmitted off-device and zero third-party audio or analytics SDKs are bundled — Google Play Data Safety truthfully declares: No audio data collected or shared.**
  - *Note on Optional Dedicated API Hub & `@me` Local MCP Server:* Disabled by default. Binds strictly to device loopback (`127.0.0.1:8080/v1`) unless the user explicitly enables **Local Wi-Fi / LAN mode** (`0.0.0.0:8080/v1`), which enforces a locally generated 128-bit Bearer token (`hrm_<32 hex chars>`). All API Hub and `@me` MCP traffic remains strictly on-device or on the user's own local Wi-Fi/Tailscale network — zero data is sent to any external server or collected by the developer.
  - *Note on optional user-initiated Web Search / Deep Research / Web-Grounded Serial Agents / Read Link / Custom HTTPS Endpoint:* Per Google Play's Data Safety guidance on **on-device processing and user-initiated direct communication to third-party services chosen/triggered by the user**, Harmony is offline by default and gates optional Web Search / Deep Research / Read Link (and optional Web-Grounded Serial Agents) behind an explicit prominent consent dialog. Only the ephemeral search query or pasted public HTTPS URL is transmitted over TLS (`HTTPS`, zero cookies, zero chat history, zero device/account identifiers) to user-selected search providers (zero-key **DuckDuckGo / Wikipedia** + optional free zero-key **Jina Reader `r.jina.ai`** Markdown fallback strictly for public JS-heavy URLs when Smart Page Reader is enabled, an optional user-configured self-hosted **SearXNG** instance, or optional BYOK **Tavily `api.tavily.com`** using a user-supplied key encrypted locally via Android Keystore `AES-256-GCM` and excluded from backups) strictly to fulfill the user's explicit request, and is never collected or retained by the developer.
- **Is all of the user data collected by your app encrypted in transit?**
  - **Yes** *(if prompted after selecting "No" collection, confirm TLS posture)*: All external network requests — one-time model weight downloads from Hugging Face / GitHub Releases, opt-in web research, and optional Custom HTTPS endpoints — enforce `HTTPS` TLS. Cleartext `http://` is restricted strictly to local device loopback (`127.0.0.1` / `localhost`) for the on-device `:engine` process via `network_security_config.xml`.
- **Do you provide a way for users to request that their data is deleted?**
  - **Yes — In-app deletion available (no accounts exist):** Users can delete individual chats (with Undo), manage/edit/export/clear individual or all saved local **Memory & Rules** (stored strictly inside backup-excluded `harmony_chat_history.db` and never transmitted to web search providers), start RAM-only **Temporary Chats** that store zero data, delete downloaded LLM/Image/Voice/OCR packs and prefix caches in **Models & Storage**, or permanently wipe all local chat history, saved memories, FTS indexes, cached photos, and generated images in one tap via **Settings -> Privacy, Permissions & Legal -> Clear All Local Chats & Media**.

---

## 2. Exact Android Manifest Permissions Audit (`play` Flavor — `v3.0.0`, `PLAY_PERMS=11`, `FORBIDDEN_PERMS_COUNT=0`)

| Permission | Status in `play` `.aab` | Purpose |
| :--- | :--- | :--- |
| `INTERNET` | Declared | One-time HTTPS open-weight downloads (`~39.4 GiB` All-In-One Day-1 suite or individual packs), optional opt-in Web Research, optional Custom HTTPS endpoint, local API Hub & `@me` MCP (`127.0.0.1` default / opt-in LAN) |
| `ACCESS_NETWORK_STATE` | Declared | Enforces Wi-Fi-first warnings & Wi-Fi-only model downloads when enabled by user |
| `FOREGROUND_SERVICE` | Declared | Keeps user-initiated local AI engine / image lease / API Hub alive with visible persistent notification |
| `FOREGROUND_SERVICE_SPECIAL_USE` | Declared | User-initiated on-device LLM inference, local image generation coordination, and local OpenAI-compatible API Hub (`PROPERTY_SPECIAL_USE_FGS_SUBTYPE` declared verbatim) |
| `RUN_USER_INITIATED_JOBS` | Declared | Android 14–16 User-Initiated Data Transfer (`UIDT`) via `ModelTransferJobService` for resumable multi-GB downloads (`~39.4 GiB` / `42.3 GB` All-In-One Day-1 Q4 suite: `22.0 GiB` Core Brain + `16.1 GiB` Image Studio + `1.0 GiB` Voice + `0.4 GiB` Reflex/OCR Pro; or `~49.3 GiB` I8 option) |
| `POST_NOTIFICATIONS` | Declared (contextual opt-in) | Shows download progress & active local engine Stop control (requested only when user taps Download/Start) |
| `WAKE_LOCK` | Declared | Prevents mid-chunk interruption during user-initiated downloads, active generation, or user-toggled API Hub keep-awake (released immediately on stop/idle) |
| `RECORD_AUDIO` | Declared (runtime opt-in, foreground-only) | Enables 100% on-device Full-Duplex Barge-In inside `LiveVoiceDialog` (matched `16 kHz / 16 kHz` hardware AEC/NS and prominent disclosure before prompting); released immediately on `ON_STOP`/screen lock/Hang Up; falls back to zero-perm `RecognizerIntent` if declined; **No audio data collected or shared** |
| `MODIFY_AUDIO_SETTINGS` | Declared (normal, zero-prompt) | Enables `AudioManager.MODE_IN_COMMUNICATION` + API 31+ `setCommunicationDevice()` so hardware speakerphone/Bluetooth AEC activates cleanly and restores on `ON_STOP` |
| `RECEIVE_BOOT_COMPLETED` / `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` | Merged via AndroidX WorkManager / Core | Standard AndroidX WorkManager reschedule & non-exported broadcast protection |
| `FOREGROUND_SERVICE_MICROPHONE` | **ABSENT (`0` occurrences)** | Strictly forbidden — microphone capture is foreground-only, never in a background or foreground service |
| `CAMERA` | **ABSENT (`0` occurrences)** | Full-res photos use system `TakePicture()` + scoped `FileProvider` + first-time prominent consent; QR scanning uses zero-`CAMERA` Play Services Code Scanner |
| `ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION` | **ABSENT (`0` occurrences)** | Local LAN IPv4 display in API Hub uses Java `NetworkInterface` with zero location permissions |
| `MANAGE_EXTERNAL_STORAGE` | **ABSENT (`0` occurrences)** | Uses app-private storage (`filesDir` / `noBackupFilesDir`) + Android SAF `OpenDocument` |
| `REQUEST_INSTALL_PACKAGES` | **ABSENT (`0` occurrences)** | Never installs APKs |
| `com.termux.permission.RUN_COMMAND` | **ABSENT (`0` occurrences)** | Never invokes Termux commands |

---

## 3. Third-Party SDKs
- **Analytics / Crash / Ads / Attribution SDKs:** **None** (`0` Firebase, `0` Crashlytics, `0` AdMob, `0` Meta/Adjust/AppsFlyer).
- **Networking:** OkHttp (`4.12.0`, strictly for HTTPS weight downloads, local loopback SSE, and opt-in SSRF-hardened web research).
- **QR Code Rendering & Zero-CAMERA Scanning (API Hub / MCP Pairing):**
  - Rendering: Pure on-device Kotlin `QrCodeEncoder` (`0` network calls, `0` third-party tracking libraries).
  - Scanning: **Google Play Services Code Scanner** (`com.google.android.gms:play-services-code-scanner:16.1.0`) — IPC-only system QR scanner invoked only when the user taps **Scan QR** to pair a local desktop MCP server; requires **zero `CAMERA` permission**, transmits zero camera frames to Harmony, and collects zero developer telemetry.
- **OCR Engine:** Pure in-house bare-metal ARM64 assembly (`libharmony_ocr_engine.so`) + bundled Apache-2.0 Waraqa v1 weights (`0` third-party OCR cloud APIs, `0` telemetry, `0` external runtime bloat).
- **UI & AndroidX:** Official Jetpack Compose, Material 3, WorkManager, Core KTX, Activity Compose, Lifecycle, and AppFunctions.
