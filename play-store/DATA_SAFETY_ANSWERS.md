<!-- SPDX-License-Identifier: Apache-2.0 -->
# Google Play Console — Data Safety Questionnaire Answers (`v0.7.0`)

Use these exact, 100% truthful answers when filling out **App content → Data safety** in Google Play Console for **`com.harmony.qwen4` (`v0.7.0`)**.

---

## 1. Overview & Collection Summary
- **Does your app collect or share any of the required user data types?**
  - **No** (Harmony operates zero developer-owned servers, requires no account/login, collects zero telemetry/analytics/crash-SDK identifiers, and processes chats, photos, and local AI inference strictly on-device).
  - *Note on optional user-initiated Web Search / Deep Research / Web-Grounded Serial Agents / Read Link / Custom HTTPS Endpoint:* Per Google Play's Data Safety guidance on **on-device processing and user-initiated direct communication to third-party services chosen/triggered by the user**, Harmony is offline by default and gates optional Web Search / Deep Research / Read Link (and optional Web-Grounded Serial Agents) behind an explicit prominent consent dialog. Only the ephemeral search query or pasted public HTTPS URL is transmitted over TLS (`HTTPS`, zero cookies, zero chat history, zero device/account identifiers) to user-selected search providers (zero-key **DuckDuckGo / Wikipedia** + optional free zero-key **Jina Reader `r.jina.ai`** Markdown fallback strictly for public JS-heavy URLs when Smart Page Reader is enabled, an optional user-configured self-hosted **SearXNG** instance, or optional BYOK **Tavily `api.tavily.com`** using a user-supplied key encrypted locally via Android Keystore `AES-256-GCM` and excluded from backups) strictly to fulfill the user's explicit request, and is never collected or retained by the developer.
- **Is all of the user data collected by your app encrypted in transit?**
  - **Yes** (all external network requests — model downloads, opt-in web research, and Custom HTTPS endpoints — enforce `HTTPS` TLS; cleartext `http://` is permitted solely on device loopback `127.0.0.1` / `localhost` for the local `:engine` process via `network_security_config.xml`).
- **Do you provide a way for users to request that their data is deleted?**
  - **Yes — In-app deletion available:** Users can delete individual chats (with Undo), manage/edit/export/clear individual or all saved local **Memory & Rules** (stored strictly inside backup-excluded `harmony_chat_history.db` and never transmitted to web search providers), start RAM-only **Temporary Chats** that store zero data, clear session/prefix caches, or permanently wipe all local chat history, saved memories, FTS indexes, and cached photos in one tap via **Settings → Privacy, Permissions & Legal → Clear All Local Chats & Media**.

---

## 2. Exact Android Manifest Permissions Audit (`play` Flavor — `v0.7.0`)

| Permission | Status in `play` `.aab` | Purpose |
| :--- | :--- | :--- |
| `INTERNET` | Declared | One-time HTTPS model weight downloads, optional opt-in Web Research, optional Custom HTTPS endpoint, loopback `127.0.0.1` API |
| `ACCESS_NETWORK_STATE` | Declared | Enforces Wi-Fi-only model downloads when enabled by user |
| `FOREGROUND_SERVICE` | Declared | Keeps user-initiated local AI engine alive with visible persistent notification |
| `FOREGROUND_SERVICE_SPECIAL_USE` | Declared | Local on-device NPU/CPU LLM inference & loopback API (`PROPERTY_SPECIAL_USE_FGS_SUBTYPE` declared) |
| `RUN_USER_INITIATED_JOBS` | Declared | Android 14–16 User-Initiated Data Transfer (`UIDT`) for resumable multi-GB weight downloads |
| `POST_NOTIFICATIONS` | Declared (contextual opt-in) | Shows download progress & local engine Stop control (requested only when user taps Download/Start) |
| `WAKE_LOCK` | Declared | Prevents mid-chunk interruption during user-initiated downloads & generation |
| `CAMERA` | **ABSENT (`tools:node="remove"`)** | Full-res photos use system `TakePicture()` + scoped `FileProvider` + first-time prominent consent |
| `RECORD_AUDIO` | **ABSENT (`tools:node="remove"`)** | Voice & Harmony Live use system `RecognizerIntent` + offline `TextToSpeech` + first-time prominent consent |
| `MANAGE_EXTERNAL_STORAGE` | **ABSENT (`tools:node="remove"`)** | Uses app-private storage + Android SAF `OpenDocument` |
| `REQUEST_INSTALL_PACKAGES` | **ABSENT (`tools:node="remove"`)** | Never installs APKs |
| `com.termux.permission.RUN_COMMAND` | **ABSENT (`tools:node="remove"`)** | Never invokes Termux commands |

---

## 3. Third-Party SDKs
- **Analytics / Crash / Ads / Attribution SDKs:** **None** (`0` Firebase, `0` Crashlytics, `0` AdMob, `0` Meta/Adjust/AppsFlyer).
- **Networking:** OkHttp (`4.12.0`, strictly for HTTPS downloads, local loopback SSE, and opt-in SSRF-hardened web research).
- **UI & AndroidX:** Official Jetpack Compose, Material 3, WorkManager, Core KTX, Activity Compose, Lifecycle.
