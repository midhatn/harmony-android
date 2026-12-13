<!-- SPDX-License-Identifier: Apache-2.0 -->
# Google Play Store Listing — Harmony: Chat with Qwen4

- **App Title (30 chars max):** `Harmony: Chat with Qwen4` (24 chars)
- **Launcher Short Name:** `Harmony`
- **Package ID (`play` flavor):** `com.harmony.qwen4`
- **Category:** Productivity / Tools
- **Content Rating:** Everyone / Teen (AI-Generated Content disclosure enabled)
- **Android App Repository:** `https://github.com/midhatn/harmony-android`
- **Native Hexagon NPU Engine Repository:** `https://github.com/midhatn/harmony-hexagon-v81`
- **Official Model Weights Repository:** `https://huggingface.co/MidhatN/Qwen4-35B-A3B-HexagonV81`

## Short Description (80 chars max)

`Run Qwen4-35B-A3B 100% offline on Snapdragon Hexagon NPU with a local OpenAI API.` (81 -> tighten below!)

**Final Short Description (78 chars):**
`Offline Qwen4-35B-A3B on Snapdragon Hexagon NPU & ARM64 with local OpenAI API.`

## Full Description

**Harmony: Chat with Qwen4** runs open-weight **Qwen4-35B-A3B** completely offline on your Android device — with zero cloud servers, zero accounts, and zero telemetry.

Built from the ground up in bare-metal C11 and Jetpack Compose Material 3 for Snapdragon flagship devices (Qualcomm Hexagon NPU + ARM64 CPU fallback), Harmony gives you fast private chat, multimodal image and 4-frame video understanding, and a shared localhost OpenAI-compatible API (`http://127.0.0.1:8080/v1`) for your other local apps and developer tools.

### Key Highlights
- **100% Private & Offline Inference:** Prompts, images, videos, and responses never leave your phone.
- **Zero-Overhead Isolated `:engine` Architecture:** The native inference server runs in a dedicated `:engine` process so the UI stays fluid and background local tools stay connected without double-loading model weights.
- **Shared Localhost OpenAI API (`127.0.0.1:8080/v1`):** Connect third-party local apps (such as Hermes APK), Termux scripts, or Python OpenAI SDK tools to one resident model instance, with 1-tap Quick Settings tile control and mandatory Bearer key protection if you opt into LAN sharing.
- **Hardware-Accelerated Multimodal & Reasoning:** Supports collapsible thinking (`off / low / medium / high`), structured tool calls, image attachments, and 4-frame video analysis.
- **Resumable Official Model Downloads & SAF Import:** Download verified Harmony Qwen4 packs directly from `MidhatN/Qwen4-35B-A3B-HexagonV81` into fast app-private F2FS storage with HTTP Range resume and SHA-256 checks, or import local files via Android's system file picker (zero broad storage permissions required).
- **In-App Safety Controls:** Every assistant response includes an in-app **Report / Flag Output** button to hide or record problematic generations privately on-device.

### Hardware Notes & SoC Compatibility
- **Verified Flagship:** Snapdragon 8 Elite Gen 5 (**`SM8850`**, Qualcomm Hexagon **`v81`** NPU, 12–16 GB RAM, Android 12–16) — live-silicon verified.
- **Beta / Community-Tested:** Snapdragon 8 Elite (**`SM8750`**, Qualcomm Hexagon **`v79`** NPU, 12–16 GB RAM, Android 12–16) — simulator-verified and community-tested; labeled clearly in-app as Beta.
- **Universal ARM64 Fallback:** Automatically falls back cleanly to ARM64 CPU on non-Qualcomm or unsupported SoCs (never loads a mismatched DSP binary or crashes cDSP) and enforces a pre-load `MemAvailable` RAM check so lower-memory devices never crash.
- Requires downloading external model weights (~10–32 GB depending on selected profile) over Wi-Fi after installation.

## Release Notes (v1.0.0)

- Initial release of **Harmony: Chat with Qwen4** targeting Android 16 (API 36) with full 16 KB page-size alignment.
- Dedicated `:engine` process with Qualcomm Hexagon FastRPC (`libcdsprpc.so` optional runtime loading) and ARM64 CPU fallback.
- Compose Material 3 Chat, Models (resumable Hugging Face + SAF import), and API & Tools tabs with Hermes APK and Termux integration snippets.
- Android Quick Settings tile, thermal-aware scaling, dynamic busy-only WakeLock, and in-app AI output flagging.
