<!-- SPDX-License-Identifier: Apache-2.0 -->
# Privacy Policy — Harmony: Chat with Qwen4

**Effective Date:** December 13, 2026  
**Developer / Maintainer:** Harmony Open-Source Project (`https://github.com/midhatn/harmony-android` & `https://github.com/midhatn/harmony-hexagon-v81`)

## 1. Zero Personal Data Collection

**Harmony: Chat with Qwen4** is designed from the ground up for **100% on-device AI inference**:

- **No accounts, logins, or sign-ups.**
- **No analytics, telemetry SDKs, crash-reporting trackers, or advertising identifiers.**
- **No cloud inference servers.** All text prompts, reasoning traces, images, video frames, and generated responses are processed exclusively on your device's local processor (Qualcomm Hexagon NPU or ARM64 CPU).
- **No automatic transmission of chat history or flagged outputs.** When you tap **Report / Flag Output** on an AI response, the flag metadata (category, optional note, and a truncated SHA-256 hash — not your raw prompt) is saved locally inside app-private storage on your device. Nothing is uploaded automatically.

## 2. Network Activity

The app only initiates outbound HTTPS network connections when **explicitly triggered by you**:

1. **Model Catalog & Weight Downloads:** Downloading `manifest.json` and model weight artifacts exclusively from the official public Hugging Face repository:  
   `https://huggingface.co/MidhatN/Qwen4-35B-A3B-HexagonV81`  
   These HTTPS requests are standard static file downloads and subject to Hugging Face's server access logs / privacy policy.
2. **Local Loopback API (`127.0.0.1:8080/v1`):** Communication between the Harmony UI, its isolated `:engine` process, and optional local apps on your device (such as Termux or Hermes) stays strictly on the device loopback interface (`127.0.0.1`) and never leaves your device unless you explicitly enable optional LAN binding (`0.0.0.0`), which requires a locally generated Bearer API key.

## 3. Storage & Permissions

- **Play Store Version (`com.harmony.qwen4`):** Requests **zero broad file storage permissions** (no `MANAGE_EXTERNAL_STORAGE`, no `READ_EXTERNAL_STORAGE`). Downloaded or imported models are stored privately inside Android's app-internal `no_backup/models/` directory and are automatically removed when you uninstall the app or clear app storage.
- **Image / Video Attachments & File Import:** Uses Android's system Photo Picker and Storage Access Framework (`ACTION_OPEN_DOCUMENT`), granting access solely to the specific files you explicitly choose.
- **Notifications & Foreground Service:** Used solely to display persistent status and a 1-tap **Stop & Unload** control while the local AI engine is running or while a user-initiated model download is in progress.

## 4. Data Deletion & User Control

Because all data remains solely on your device, you have complete control at all times:
- Clear chat history instantly via the **Clear** button in the Chat header.
- Delete any downloaded model file from the **Models** tab.
- Delete all app data, local flag records, and weights via Android **Settings -> Apps -> Harmony -> Storage -> Clear Storage** or by uninstalling the app.

## 5. Contact & Source Code

The complete source code for this Android application and its native inference engine is publicly auditable under the Apache-2.0 license at:  
- Android App: `https://github.com/midhatn/harmony-android`  
- Bare-Metal Hexagon Engine: `https://github.com/midhatn/harmony-hexagon-v81`  
- Model Weights Hub: `https://huggingface.co/MidhatN/Qwen4-35B-A3B-HexagonV81`
