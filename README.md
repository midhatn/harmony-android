<!-- SPDX-License-Identifier: Apache-2.0 -->
# Harmony: Offline Private AI (`harmony-android`)

**100% offline-by-default, zero-telemetry Android 12–16 Jetpack Compose Material 3 app (`v4.0.0`, `versionCode = 18`)** for running **Harmony V8 (`Qwen4-35B-A3B`)**, **Full-Duplex Bilingual Voice (`Cohere Transcribe 2.0 2B` + `Supertonic-3` + `Smart Turn v3.2`)**, **On-Device Image Studio (`FLUX.2-klein-4B` Mixed SVD)**, **Arabic & Uthmani Mushaf OCR (`Nuqta-0.8B` + bundled `Waraqa v1`)**, **Offline Quran Verification (`Tanzil HQUR`)**, and a **Local OpenAI + `@me` MCP API Hub** directly on Snapdragon flagship Hexagon NPUs (with ARM64 CPU fallback and zero-download Interactive Demo).

## Connected 4-Repo Harmony Ecosystem

| Repository | Version | License | Role |
| :--- | :---: | :--- | :--- |
| **[`midhatn/harmony-hexagon-v81`](https://github.com/midhatn/harmony-hexagon-v81)** | `v4.0.0` (`16bea7a`) | Apache-2.0 | Bare-metal C11 + ARM64 asm + Hexagon `v81`/`v79`/`v85` engine producing all `11` hardened native `.so` binaries (`5` ARM64 JNI + `6` DSP skeletons), Play debug symbols, and bundled `waraqa_v1_q8.q4ocr` |
| **[`midhatn/harmony-android`](https://github.com/midhatn/harmony-android)** *(this repo)* | `v4.0.0` | Apache-2.0 | Jetpack Compose Material 3 Android 12–16 Play `.aab` (`com.harmony.qwen4`) & Sideload `.apk` (`com.harmony.qwen4.direct`, zero GMS/MLKit) + local `@me` 11-tool MCP server |
| **[`MidhatN/Harmony-v4`](https://huggingface.co/MidhatN/Harmony-v4)** | `v4.0.0` | Apache-2.0 / MIT / BSD-2-Clause / CC BY 3.0 / BigScience Open RAIL-M 1.0 | Official Hugging Face model hub (`manifest.json` + `manifests/SHA256SUMS.json`) hosting the 3-Option packs: `core/`, `voice/`, and `image/` |
| **[`midhatn/harmony_mcp`](https://github.com/midhatn/harmony_mcp)** | `v1.2.x` | MIT | Standalone zero-CGo pure-Go PC/Mac/Linux MCP companion (TLS TOFU `cert_sha256`) pairing with Harmony Android over local LAN/Tailscale |

```mermaid
flowchart LR
    APP["harmony-android v4.0.0<br/>Compose M3 Play .aab + Sideload .apk<br/>@me 11-Tool Local MCP Server"]
    ENG["harmony-hexagon-v81 v4.0.0 (16bea7a)<br/>5 ARM64 JNI .so + 6 Hexagon DSP Skels<br/>+ Bundled Waraqa v1 Arabic OCR"]
    HUB["MidhatN/Harmony-v4<br/>Hugging Face 3-Option Hub<br/>Core · Voice · Image (SHA-256 Verified)"]
    MCP["harmony_mcp<br/>Zero-CGo Go Desktop Companion<br/>LAN / Tailscale TLS TOFU Pairing"]

    ENG -->|"ENGINE_VERSION.json<br/>13 SHA-256 Verified Assets"| APP
    HUB -->|"8-Stream Parallel Range HTTPS<br/>UIDT SHA-256 Verified"| APP
    APP <-->|"http://127.0.0.1:8080/v1<br/>Local API Hub (Opt-In LAN QR)"| TOOLS["OpenCode / pi / Hermes / Termux"]
    APP <-->|"Cross-Device Workflows<br/>128-bit Bearer + cert_sha256"| MCP
```

## Hardware Support Matrix (`>= 12 GB` RAM for 35B Core · `>= 8 GB` RAM for Image Gen)

> **Hard Memory Policy:** Full local 35B NPU Core execution requires **strictly `>= 12 GB` physical RAM** (`16 GB / 24 GB` recommended; `12 GB` runs Compact Packaging UFS streaming). **Option 3 (`Image Generation Pack`, `FLUX.2-klein-4B`)** runs on **`>= 8 GB` physical RAM** via Path-A-strict UFS streaming (`HARMONY_IMG_DIT_CACHE_MB=-1`). **Interactive Demo**, **Day-One Waraqa Arabic OCR**, **BYOM**, and **Custom HTTPS Endpoints** remain available on all Android 12–16 devices.

| Tier | Target SoC Family | Exact Silicon SKUs | Hexagon DSP Arch & Bundled Skeleton | Verification Status | RAM Guidance |
| :--- | :--- | :--- | :---: | :--- | :--- |
| **Tier 1A** | **Snapdragon 8 Elite Gen 5** | `SM8850-AC`, `SM8850-5-AC` *(7C)*, `SM8850-1-AD`, `SM8850-1-AB` *(Kaanapali / `sun_v2`)* | **`v81`** (`8×HVX`, `8 MiB` VTCM, `40-bit` VA) · `libq4_dsp_skel.so` + `libq4_img_skel.so` | **Live-Silicon Verified** | **`16 / 24 GB` Recommended**; `12 GB` Supported |
| **Tier 1B** | **Snapdragon 8 / 8s Gen 5** | `SM8845` *(`socModel=97`, Adreno 829)*, `SM8835` | **`v81`** (`8×HVX`, `8 MiB` VTCM, `40-bit` VA) · `libq4_dsp_skel.so` + `libq4_img_skel.so` | **Zero-Day Beta (`v81`)** | **`16 GB` Recommended**; `12 GB` Supported |
| **Tier 1C** | **Snapdragon 8 Elite / Dragonwing Q-8750** | `SM8750-AB`, `SM8750-AC`, `SM8750-3-AB` *(7C)*, `Dragonwing Q-8750` / `Q8` / `CQ8750S` *(Pakala / `sun`)* | **`v79`** (`6×HVX`, `8 MiB` VTCM, `32-bit` VA) · `libq4_dsp_skel_v79.so` + `libq4_img_skel_v79.so` | **Zero-Day Beta (`v79`)** | **`16 / 24 GB` Recommended**; `12 GB` Supported |
| **Tier 1D** | **Snapdragon 8 Elite Gen 6 / Extreme** | `SM8950`, `SM8975` *(plus forward-compatible `SM89xx`/`SM9xxx`)* | **`v85`** (`12 MiB` VTCM) · `libq4_dsp_skel_v85.so` + `libq4_img_skel_v85.so` + automatic `v81` fallback | **Zero-Day Beta (`v85`)** | **`16 / 24 GB` Recommended**; `12 GB` Supported |
| **Universal Fallback** | Other ARM64 Android 12–16 devices | Older Snapdragon, Exynos, Tensor, Dimensity | **ARM64 CPU** | **Supported + Demo / Built-In Waraqa OCR** | `>= 12 GB` RAM for 35B CPU mode; `>= 8 GB` Image Gen; Demo / OCR / BYOM / HTTPS on all phones |

See **[`docs/TIER1_ALL_DEVICES.md`](docs/TIER1_ALL_DEVICES.md)** for the full Tier-1 device roster and `< 12 GB` base-trim warnings.

## Ultra-Clean 3-Option Model Catalog (`MidhatN/Harmony-v4`)

Harmony `v4.0.0` exposes **only 3 simple 1-click download options** in Onboarding and **Models & Storage** (all downloaded via Android 14–16 UIDT 8-stream parallel Range HTTPS from **`https://huggingface.co/MidhatN/Harmony-v4`**, SHA-256 verified, and fail-closed magic-byte validated):

| Option | Pack | Files | Size | Contents & Upstream Licenses |
| :---: | :--- | :---: | :---: | :--- |
| **1** | **Harmony V8 Core** *(Mandatory, 1-click)* | `9` | **`22.65 GiB`** (`24,323,048,572 B`) | `Qwen4-35B-A3B-Harmony-V7-FITQ2.q4rm` (`11.21 GiB`), Engram (`engram_page4k_q4.q4e2`, `9.84 GiB`), bilingual `DFlash2` (`dflash2_harmony_v7_bilingual.q4d`, `262.9 MiB`), `27L` Vision (`qwen4_vision_q8.q4v`, `458.1 MiB`), `Nuqta-Arabic-OCR-0.8B` (`.q4vo`, `908.6 MiB`, Apache-2.0), `Tanzil Uthmani` Quran verification (`hqur_v1.q4qr`, `314 KiB`, CC BY 3.0), `ple_warmseed_226k.bin` (`886 KiB`), `tokenizer.q4t` (`5.8 MiB`), Uthmani `frspec_vocab_perm_65536.q4vp` (`1.89 MiB`) |
| **2** | **Voice Pack** *(Optional, 1-click)* | `3` | **`1.30 GiB`** (`1,395,665,728 B`) | `Cohere Transcribe 2.0 (2B)` ASR (`1.19 GiB`, Apache-2.0) + `Supertone/supertonic-3` 44.1 kHz TTS (`102.6 MiB`, BigScience Open RAIL-M 1.0 + Attachment A) + `pipecat-ai/smart-turn-v3` semantic end-of-turn detector (`7.9 MiB`, BSD-2-Clause) |
| **3** | **Image Generation Pack** *(Optional, `>= 8 GB` RAM, 1-click)* | `4` + `3` `.json` | **`6.20 GiB`** (`6,662,429,648 B`) | `FLUX.2-klein-4B` Mixed SVD DiT (`2.69 GiB`, Apache-2.0) + `Qwen3-4B` Text Encoder (`3.34 GiB`, Apache-2.0) + `FLUX.2 VAE` BF16 (`160.9 MiB`, Apache-2.0) + `3` `.q4img.json` manifests + `flux2_qwen3_tokenizer.json` (`10.9 MiB`) |
| — | **Day-One Zero-Download Built-Ins** *(inside `.aab`/`.apk`)* | `1` | **`12.87 MiB`** (`13,498,272 B`) | **`Waraqa v1`** Arabic OCR (`waraqa_v1_q8.q4ocr`, Apache-2.0) + Classical Arabic Prosody DFA (`ieasybooks/poetry-kitab`, MIT) + Interactive Demo + BYOM + Custom HTTPS |

Power-user controls (BYOM custom containers, API Hub / `@me` MCP, thermal/memory diagnostics) stay neatly tucked under **Settings -> Developer & Engine Tools**.

## Key Capabilities (`v4.0.0`)

- **Bare-Metal 5-Engine Native Stack (`harmony-hexagon-v81` `v4.0.0` / `16bea7a`):** Ships `11` verified `.so` libraries (`5` ARM64 JNI + `6` Hexagon DSP skeletons across `v81`/`v79`/`v85` for LLM & Image), Play native debug symbols (`harmony-native-debug-symbols-arm64-v8a.zip`), and bundled `waraqa_v1_q8.q4ocr` pinned in [`ENGINE_VERSION.json`](ENGINE_VERSION.json).
- **Full-Duplex On-Device Bilingual Voice (`RECORD_AUDIO` Foreground-Only + Hardware AEC):** Speak naturally and interrupt mid-sentence with `Cohere Transcribe 2.0 (2B)` ASR, `Supertonic-3` 44.1 kHz TTS, and `Smart Turn v3.2` semantic turn detection (zero premature mid-thought cutoffs). Releases `AudioRecord` and unmaps audio weights immediately (`0 MB` idle audio RAM) on `ON_STOP`/screen lock/Hang Up, declares **ZERO `FOREGROUND_SERVICE_MICROPHONE`**, and falls back cleanly to zero-permission `RecognizerIntent` if declined.
- **Arabic & Uthmani Mushaf OCR + Verbatim Offline Quran Guardrail:** Combines zero-download bundled `Waraqa v1` (with searchable Arabic PDF export), Option 1's `Nuqta-Arabic-OCR-0.8B` (`Q4VO`, 15-line vertical strip tiling preserving full Uthmani diacritics & Waqf marks), and `Tanzil` `HQUR` (`HARMONY_QURAN_DB`) for 100%-offline verbatim Hafs 'an 'Asim Quran verification.
- **On-Device Image Studio (`FLUX.2-klein-4B`, `>= 8 GB` RAM):** Runs `FLUX.2-klein-4B` (4-step Mixed SVD, Apache-2.0) in an isolated `:image` subprocess with Path-A-strict UFS streaming (`HARMONY_IMG_DIT_CACHE_MB=-1`) on `8 GB` phones, HarfBuzz `F=2` RTL `Fasila Sans` Arabic compositing, and CRC32-verified IPTC `trainedAlgorithmicMedia` XMP provenance.
- **Google Play Compliant by Construction (`PLAY_PERMS = 11`, `FORBIDDEN_PERMS_COUNT = 0`):** Dual flavors (`play` `.aab` `com.harmony.qwen4` & `sideload` `.apk` `com.harmony.qwen4.direct` with zero GMS/MLKit), 16 KB page alignment (`zipalign -c -P 16 4`), R8 Full Mode + ART Baseline Profile (`baseline-prof.txt`), fail-closed `HarmonyBinaryValidator` DCL lock, on-device `ContentSafetyFilter`, and per-output `FlagOutputDialog`.

## Build & Test Instructions (JDK 17 or 21 + Android SDK 36)

Binary `.so` and `.q4*` blobs are **never committed to git** (`TRACKED_BINARIES = 0`). [`ENGINE_VERSION.json`](ENGINE_VERSION.json) (mirrored verbatim in [`app/src/main/assets/ENGINE_VERSION.json`](app/src/main/assets/ENGINE_VERSION.json)) pins exact SHA-256 digests for all artifacts from [`harmony-hexagon-v81` `v4.0.0`](https://github.com/midhatn/harmony-hexagon-v81/releases/tag/v4.0.0).

### Mode 1: Fetch Prebuilt Engine Release (No Hexagon SDK Needed)

```bash
# Linux / macOS
./scripts/fetch_engine.sh
./build_apk.sh --fetch-engine

# Windows PowerShell
.\scripts\fetch_engine.ps1
.\build_apk.ps1 -FetchEngine
```

### Mode 2: Stage From a Local `harmony-hexagon-v81` Checkout

```bash
# Linux / macOS
./build_apk.sh --engine-dir ../harmony-hexagon-v81

# Windows PowerShell
.\build_apk.ps1 -EngineDir ..\harmony-hexagon-v81
```

### Mode 3: Pure UI / JVM Development & Unit Tests (No Native Blobs)

```bash
# Linux / macOS
./build_apk.sh --cpu-ui-only
./gradlew :app:testPlayDebugUnitTest :app:testSideloadDebugUnitTest --no-daemon

# Windows PowerShell
.\build_apk.ps1 -CpuUiOnly
.\gradlew.bat :app:testPlayDebugUnitTest :app:testSideloadDebugUnitTest --no-daemon
```

## Community Acknowledgments

Harmony thanks [**Hashem Alamoudi (`@abualhesh`)**](https://github.com/abualhesh), Harmony's founding community security, concurrency, DSP, JNI, and quantization auditor, whose deep audits across **28 community issues** (**16** in `harmony-hexagon-v81`, including the P0 Tier-2 FITQ fix `#205`, plus **12** in `harmony-android`) dramatically strengthened the safety, correctness, and real-device reliability of the entire Harmony ecosystem. See [**`CONTRIBUTORS.md`**](CONTRIBUTORS.md) for the full contributor roll and issue ledger.

## License

Licensed under the [Apache License, Version 2.0](LICENSE). See [NOTICE](NOTICE) for connected repositories, open-weight model attributions (including Apache-2.0, MIT, BSD-2-Clause, CC BY 3.0, [BigScience Open RAIL-M 1.0](app/src/main/assets/licenses/BIGSCIENCE_OPEN_RAIL_M.txt), and legacy BYOM [AudarAI Open License v1.0](app/src/main/assets/licenses/AUDARAI_OPEN_LICENSE_1_0.txt)), and third-party libraries.
