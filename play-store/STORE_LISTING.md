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

**Harmony: Chat with Qwen4** runs open-weight **Qwen4-35B-A3B** 100% offline on your Android device — zero cloud servers, zero accounts, zero telemetry.

Built in bare-metal C11 and Jetpack Compose Material 3 for Snapdragon flagship Hexagon NPUs (with automatic ARM64 CPU fallback), Harmony delivers fast private chat, multimodal image & 4-frame video analysis, and a shared localhost OpenAI-compatible API (`http://127.0.0.1:8080/v1`) for Hermes APK, Termux, and Python SDK clients.

### Key Highlights
- **100% Private & Offline:** Prompts, photos, videos, and chats never leave your device.
- **Isolated `:engine` Process:** Runs native inference separately so chat stays fluid and local apps share one resident model in RAM.
- **Shared OpenAI API (`127.0.0.1:8080/v1`):** Quick Settings tile, Sticky L0 prefix cache, optional `logprobs`, and mandatory Bearer key on LAN.
- **Swift Reasoning (`+0 B` RAM) & Verifiable RSI:** Collapsible thinking (`Fast / Think / Deep`), optional `.q4sc` overlay, tool calls, images, and 4-frame video.
- **Resumable Downloads & SAF Import:** 8-stream HTTPS Range downloads from `MidhatN/Qwen4-35B-A3B-HexagonV81` with SHA-256 checks, or file picker import (zero storage permissions).
- **In-App Safety:** Local Report / Flag Output on any reply, plus 0-download Preview Demo mode.

### Hardware & Tier 1 Zero-Day Support (129+ Devices · `>= 12 GB` RAM ONLY)
- **Strict Memory Policy:** 35B NPU execution requires **`>= 12 GB` physical RAM** (**`16/24 GB` recommended**; `12 GB` Compact Packaging). `< 12 GB` devices and `8 GB` trims are safely gated; Preview Demo & Custom HTTPS work everywhere.
- **129 Verified Tier 1 Devices (155+ SKUs, 23 OEMs):** 65 Smartphones, 22 Gaming Phones, 17 Foldables & Flips, 19 Tablets, 3 Gaming Handhelds, and 3 Dev Kits/SOMs (full list in `docs/TIER1_ALL_DEVICES.md`).
- **Tier 1A — Verified (`SM8850`, Snapdragon 8 Elite Gen 5, `v81` · 51 Models):** RedMagic 11 Pro (`NX809J` ref) / 11 Pro+ / 11S Pro / Astra 2, Legion Y700 Gen 5, Galaxy S26 Ultra / Z Fold 8 / S26 & Z Flip 8 *(US/CA/CN/JP only)*, Xiaomi 17 series, Redmi K90 Pro Max / K100 Pro / POCO F8 & F9 Ultra, OnePlus 15 / 15T / Ace 7 / Pad 4, iQOO 15 / 15 Ultra / Neo 12 / Pad Pro 8.8, Realme GT 8 Pro, Honor Magic8 / Magic9 / Magic V6 / Win / WIN Pad / MagicPad 3 Pro, OPPO Find X9 Ultra / Find N6 / Pad 5 Pro, vivo X300 Ultra / Pad 6 Pro, Nubia Z80 Ultra, Xperia 1 VIII.
- **Tier 1B — Beta (`SM8845`, Snapdragon 8 Gen 5, `v81` · 15 Models):** OnePlus 15R / Ace 6T, iQOO 15R / Z11 & Z12 Turbo, Realme Neo 8, Motorola Signature / Edge Max / Razr Fold, vivo S50 Pro mini / X300 FE / X300 E, Honor 700 Pro / MagicPad 4 / MagicPad 3 12.3", Legion Y70 (2026), Xiaomi Pad 9 Pro, OPPO Pad Mini.
- **Tier 1C — Beta (`SM8750` & `Dragonwing Q8`, Snapdragon 8 Elite, `v79` · 63 Models):** RedMagic 10 Pro / 10S Pro / 11 Air / Astra, ROG Phone 9 / 9 Pro & Zenfone 12 Ultra, Nubia Z70 Ultra / Fold, OnePlus 13 / 13T / Ace 5 Pro / Ace 6 / Pad 3, Legion Y700 Gen 4 / Y900 13" / Yoga Tab Plus Gen 2, Xiaomi 15 series / MIX Flip 2 / Pad 8 Pro, Redmi K80 Pro / K90 / POCO F7 Ultra / F8 Pro, Galaxy S25 series / Z Fold 7 / Z TriFold, Honor Magic7 series / Magic V5 / GT Pro / Win RT, OPPO Find X8 Ultra / Find N5 / Pad 4 Pro, vivo X200 Ultra, iQOO 13 / Neo 11, Realme GT 7 Pro / GT 8, Razr 60 / 70 Ultra, Xperia 1 VII, and **Gaming Handhelds** (AYN Odin 3 Pro/Max/Ultra, Odin 3 Portal, AYANEO KONKR Pocket FIT Elite).
- **Exclusions & Roadmap:** Exynos S26/S26+/Z Flip 8 RoW & all Z Flip 7, Dimensity non-Ultra Find X9/X8, vivo X300/X200 & Tab S10/S11, G3 Gen 3/G3x Gen 2 handhelds, and 8 GB trims are excluded. Tier 2 (`v75`: SM8650/SM8735; `v73`: SM8550/SM8635/SM7675, `>= 12 GB`) is Planned / Future Roadmap (ARM64 CPU fallback today). Requires ~10–32 GB Wi-Fi download.

## Release Notes (v0.4.0)

- **Exhaustive Tier 1 Zero-Day Expansion (129 Verified Devices):** Added **`SM8845`** (Snapdragon 8 Gen 5, Hexagon `v81`, Zero-Day Beta) routing alongside verified **`SM8850`** (`v81`) and **`SM8750` / `Dragonwing Q8`** (`v79`) across 65 smartphones, 22 gaming phones, 17 foldables/flips, 19 tablets, 3 gaming handhelds, and 3 dev kits (`>= 12 GB` RAM only).
- **Harmony V5-A + V4 Coexistence (`arm30a`-ready):** Manifest-driven V5-A trunk, unified Base+Swift DFlash2 drafter, and `+0 B` RAM Swift overlay pairing with 100% V4 backward compatibility and graceful V4 -> V5-A upgrade banner.
- **Swift Reasoning & Verifiable RSI Presets:** 1-tap optional Swift-Qwen4 `.q4sc` overlay download & toggle, compact Verifiable RSI presets (`Standard` / `RSI Check` / `RSI Deep + Logprobs`), and structured `arm30a` capability diagnostics.
- Targets Android 16 (API 36) with full 16 KB page-size alignment, dedicated `:engine` process, shared `127.0.0.1:8080/v1` OpenAI API, Quick Settings tile, and in-app AI output flagging.
