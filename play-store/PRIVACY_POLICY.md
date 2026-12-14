<!-- SPDX-License-Identifier: Apache-2.0 -->
# Privacy Policy — Harmony: Offline Private AI

**Effective Date:** December 14, 2026  
**Package ID:** `com.harmony.qwen4`  
**Source Repository:** https://github.com/midhatn/harmony-android

Harmony: Offline Private AI ("Harmony", "we", "our") is an independent, open-source Android application designed for private on-device AI inference. **We do not operate cloud chat servers, require user accounts, collect analytics, serve ads, or sell personal data.**

---

## 1. Data Stored Locally on Your Device (Offline by Default)
All of the following remain strictly inside Harmony's private Android app storage (`filesDir` / `noBackupFilesDir` / `SharedPreferences`) with `android:allowBackup="false"`:
- **Conversations & Full-Text Search Index:** Stored locally in an on-device SQLite database (`harmony_chat_history.db`). Never uploaded to any server operated by Harmony.
- **On-Device Memory & Rules:** Saved rules, preferences, facts, and corrections are stored strictly locally inside `harmony_chat_history.db` (excluded from Google Cloud Auto Backup and device transfers via `backup_rules.xml` and `data_extraction_rules.xml`). Harmony automatically blocks auto-saving passwords, API keys, card/ID numbers, health, politics, and religion. Memories are **never** sent to optional web search providers, and **Temporary / Incognito Chats** neither read nor write any chats or memories.
- **Photos & Cached Thumbnails:** Content-addressed JPEGs stored privately in `<filesDir>/media/` so attached images survive app restarts. Temporary full-resolution camera captures written via `FileProvider` into `<cacheDir>/camera_captures/` are deleted immediately after encoding (`0 B` residual capture leak).
- **Personalization, Preferences & Optional BYOK Keys:** Your selected Response Style, optional Custom Instructions, voice speed, and feature consent flags are stored only on your device. If you optionally provide a personal Bring-Your-Own-Key (BYOK) Tavily API key (`tvly-...`), it is encrypted locally using Android Keystore (`AES/GCM/NoPadding`, 256-bit) inside `harmony_secrets.xml` and explicitly excluded from cloud backups and device transfers via `backup_rules.xml` and `data_extraction_rules.xml`.
- **Flagged Output Reports:** When you flag an AI reply in-app, Harmony stores only a local SHA-256 hash prefix, category, and optional note inside `<filesDir>/ai_flag_reports.json` — never transmitted off-device.

## 2. Optional Network Activity (Explicitly User-Initiated Only)
Harmony stays **100% offline during normal local chat**. Network connections occur **only** when you explicitly initiate one of the following actions:

1. **One-Time Open-Weight Model Downloads:** When you tap **Download** in Onboarding or Models & Storage, Harmony downloads read-only quantized model weight files (`.q4rm`, `.q4e2`, `.q4t`, `.q4d`, `.q4v`, `.q4sc`) directly over HTTPS from Hugging Face (`huggingface.co/MidhatN/Qwen4-35B-A3B-HexagonV81`) or GitHub Releases (`github.com/midhatn/harmony-hexagon-v81` / `harmony-android`). No executable code (`.so`, `.dex`, `.jar`) is ever downloaded.
2. **Strictly Opt-In Web Search, Deep Research, Web-Grounded Serial Agents & Read Link:** Disabled by default and gated behind a prominent first-time consent prompt. When enabled by you:
   - Only your search query (or the specific public `https://` link you choose to read) is sent over HTTPS to your selected search provider — **DuckDuckGo HTML Lite** & **Wikipedia OpenSearch** (100% free, zero-key default), an optional free self-hosted **BYO SearXNG** instance configured by you, or optional BYOK **Tavily (`https://api.tavily.com/search` & `/extract`)** — plus fetched public webpages.
   - **Optional Free Smart Page Reader (`r.jina.ai`):** When both Web Research and Smart Page Reader are enabled and a public JavaScript-heavy webpage fails direct HTML extraction or returns an empty JS shell, Harmony may request clean Markdown for that public `https://` URL via Jina Reader (`https://r.jina.ai/<public-url>`, zero API key, rate-limited `<= 128 KiB`). Private, loopback, local, and non-HTTPS URLs are strictly blocked and never sent.
   - **Your chat history, system prompt, photos, and local AI model are never sent.** Serial Agents (`/team`) remain 100% offline unless Web Research consent is explicitly enabled.
   - Strict SSRF protections enforce HTTPS-only public destinations, validate DNS resolution (`isBlockedInetAddress`) and every redirect hop against private/loopback/link-local targets, strip `Authorization` headers on redirects, store zero cookies, and cap direct page downloads at `256 KiB`.
3. **Optional Custom HTTPS OpenAI Endpoint:** If you manually configure your own HTTPS OpenAI-compatible server in **Settings → Developer & Engine Tools**, prompts sent while Custom HTTPS mode is active go directly to the URL you configured under that provider's privacy policy.
4. **Optional Local OpenAI API Server:** Disabled until you start the local engine. Binds strictly to loopback `127.0.0.1` by default. LAN binding (`0.0.0.0`) is opt-in and enforces a locally generated 192-bit Bearer API key.

## 3. Camera, Voice & Minimum-Permissions Architecture
Harmony requests **ZERO `CAMERA`** and **ZERO `RECORD_AUDIO`** Android permissions:
- **Camera ("Snap & Ask" & Live Camera):** Displays a prominent first-time disclosure before delegating to your phone's built-in Camera app via `ActivityResultContracts.TakePicture()` and a scoped `FileProvider`. Photos stay on-device and temporary capture files are deleted immediately after encoding.
- **Voice & Harmony Live:** Displays a prominent first-time disclosure before delegating voice-to-text to Android's system speech recognizer (`RecognizerIntent.ACTION_RECOGNIZE_SPEECH`) and reading replies via on-device Android `TextToSpeech` (with polite audio ducking). Depending on your device's Android speech provider settings, voice transcription may be processed on-device or by your system speech provider under Android's settings. All AI replies run locally.

## 4. Sandboxed Offline Live Web Preview
Generated HTML, CSS, JavaScript, and SVG previews execute inside a hardened offline Android `WebView` with `blockNetworkLoads = true`, `allowFileAccess = false`, `domStorageEnabled = false`, zero `@JavascriptInterface`, blocked external navigation, and a strict Content Security Policy (`default-src 'none'; connect-src 'none';`).

## 5. Your Data Deletion & Control Rights
You have full control over all local data directly inside **Settings → Privacy, Permissions & Legal**:
- **Reset Feature Consents:** Reset Camera, Voice, and Web Research disclosures anytime.
- **Clear All Local Chats & Media:** Permanently delete all saved chats, saved Memory & Rules, FTS indexes, and cached photos in one tap (or manage, edit, export JSON, and clear individual memories anytime under **Settings → Memory & Rules**).
- **Uninstall:** Uninstalling Harmony removes all app-scoped storage and downloaded model files automatically.

## 6. Children's Privacy
Harmony is intended for users aged **13 and older** and is not directed to children under 13. We do not knowingly collect personal information from anyone, including children.

## 7. Independent Open-Source Notice & Contact
Harmony is an independent open-source app licensed under Apache-2.0 and is not affiliated with or endorsed by Alibaba Cloud, Qwen, Qualcomm, or Hugging Face.  
For privacy questions or security reports, please open an issue at: https://github.com/midhatn/harmony-android/issues
