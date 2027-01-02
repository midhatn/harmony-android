<!-- SPDX-License-Identifier: Apache-2.0 -->
# Harmony: Offline Private AI (`harmony-android`)

**100% offline-by-default, zero-telemetry Android 12–16 Jetpack Compose Material 3 app (`v4.2.2`, `versionCode = 23` — 100% APK-only stability, speed & security upgrade over `v4.1.0`/`v4.2.0`/`v4.2.1` with `+0 B` model re-downloads, published on Google Play Closed Testing & GitHub Releases)** for running **Harmony V8 (`Qwen4-35B-A3B` universal `2.02 bpw` FITQ 2.0)**, **Full-Duplex Bilingual Voice + Audio-Visual Video Understanding (`Cohere Transcribe 2.0 2B` + `Supertonic-3` + `Smart Turn v3.2` + `14.4 MiB` Pure-C11 AV Video Pack)**, **On-Device Image Studio (`FLUX.2-klein-4B` universal `4.35 GiB` `ET_N/2`)**, **Arabic & Uthmani Mushaf OCR (`Nuqta-0.8B` + bundled `Waraqa v1`)**, **Offline Quran Verification (`Tanzil HQUR`)**, and a **Local OpenAI + Ollama + `@me` MCP API Hub** directly on Snapdragon flagship Hexagon NPUs (`>= 8 GB` RAM, with ARM64 CPU fallback and zero-download Interactive Demo).

## Connected 4-Repo Harmony Ecosystem

| Repository | Version | License | Role |
| :--- | :---: | :--- | :--- |
| **[`midhatn/harmony-hexagon-v81`](https://github.com/midhatn/harmony-hexagon-v81)** | [`v4.2.2`](https://github.com/midhatn/harmony-hexagon-v81/releases/tag/v4.2.2) (`80d322e`) | Apache-2.0 | Bare-metal C11 + ARM64 asm + Hexagon `v81`/`v79`/`v85` engine producing all `12` hardened native `.so` binaries (`6` ARM64 JNI incl. `libharmony_av_video_engine.so` + `6` DSP skeletons), Play debug symbols (`6/6`), and bundled `waraqa_v1_q8.q4ocr` |
| **[`midhatn/harmony-android`](https://github.com/midhatn/harmony-android)** *(this repo)* | [`v4.2.2`](https://github.com/midhatn/harmony-android/releases/tag/v4.2.2) (`versionCode = 23`) | Apache-2.0 | Jetpack Compose Material 3 Android 12–16 Play `.aab` (`com.harmony.qwen4`, live on Google Play Closed Testing) & Sideload `.apk` (`com.harmony.qwen4.direct`, zero GMS/MLKit) + local `@me` 11-tool MCP server |
| **[`MidhatN/Harmony-v4`](https://huggingface.co/MidhatN/Harmony-v4)** | `v4.1.0` *(unchanged, `+0 B` for `v4.2.2`)* | Apache-2.0 / MIT / BSD-2-Clause / CC BY 3.0 / SIL OFL 1.1 / BigScience Open RAIL-M 1.0 | Official Hugging Face model hub (`manifest.json` + `manifests/SHA256SUMS.json`) hosting the 3-Option packs: `core/`, `voice/` (+ AV video), and `image/` |
| **[`midhatn/harmony_mcp`](https://github.com/midhatn/harmony_mcp)** | `v1.2.0+` | MIT | Standalone zero-CGo pure-Go PC/Mac/Linux MCP companion (TLS TOFU `cert_sha256`, autostart daemon, SSE replay) pairing with Harmony Android over local LAN/Tailscale |

```mermaid
flowchart LR
    APP["harmony-android v4.2.2<br/>Compose M3 Play .aab + Sideload .apk<br/>@me 11-Tool Local MCP Server"]
    ENG["harmony-hexagon-v81 v4.2.2 (80d322e)<br/>6 ARM64 JNI .so + 6 Hexagon DSP Skels<br/>+ Bundled Waraqa v1 Arabic OCR"]
    HUB["MidhatN/Harmony-v4<br/>Hugging Face 3-Option Hub (v4.1.0 +0 B)<br/>Core · Voice+AV · Image (SHA-256 Verified)"]
    MCP["harmony_mcp<br/>Zero-CGo Go Desktop Companion<br/>LAN / Tailscale TLS TOFU Pairing"]

    ENG -->|"ENGINE_VERSION.json<br/>14 SHA-256 Verified Assets"| APP
    HUB -->|"8-Stream Parallel Range HTTPS<br/>UIDT SHA-256 Verified"| APP
    APP <-->|"http://127.0.0.1:8080/v1<br/>Local API Hub (Opt-In LAN QR)"| TOOLS["OpenCode / pi / Hermes / Termux"]
    APP <-->|"Cross-Device Workflows<br/>128-bit Bearer + cert_sha256"| MCP
```

## Hardware Support Matrix (`>= 8 GB` RAM for All 3 Packs · `16 / 24 GB` Recommended)

> **Hard Memory Policy (`v4.1.0`):** Full local 35B NPU Core (`2.02 bpw` `s_row-180`, `9.02 GiB`) and **Option 3 (`Image Generation Pack`, `4.35 GiB` universal `ET_N/2` `FLUX.2-klein-4B`)** both run on **`>= 8 GB` physical RAM (`>= 6,144 MiB` kernel `totalMem`)** (`16 GB / 24 GB` recommended; `8 GB` and `12 GB` run automatic UFS streaming with `PD-LRU` + `HARMONY_IMG_DIT_CACHE_MB=-1`). Devices with `<= 6 GB` RAM remain excluded from multi-GB downloads while **Interactive Demo**, **Day-One Waraqa Arabic OCR**, **BYOM**, and **Custom HTTPS Endpoints** stay available on all Android 12–16 devices.

| Tier | Target SoC Family | Exact Silicon SKUs | Hexagon DSP Arch & Bundled Skeleton | Verification Status | RAM Guidance |
| :--- | :--- | :--- | :---: | :--- | :--- |
| **Tier 1A** | **Snapdragon 8 Elite Gen 5** | `SM8850-AC`, `SM8850-5-AC` *(7C)*, `SM8850-1-AD`, `SM8850-1-AB` *(Kaanapali / `sun_v2`)* | **`v81`** (`8×HVX`, `8 MiB` VTCM, `40-bit` VA) · `libq4_dsp_skel.so` + `libq4_img_skel.so` | **Live-Silicon Verified** | **`16 / 24 GB` Recommended**; `8 / 12 GB` Supported |
| **Tier 1B** | **Snapdragon 8 / 8s Gen 5** | `SM8845` *(`socModel=97`, Adreno 829)*, `SM8835` | **`v81`** (`8×HVX`, `8 MiB` VTCM, `40-bit` VA) · `libq4_dsp_skel.so` + `libq4_img_skel.so` | **Zero-Day Beta (`v81`)** | **`16 GB` Recommended**; `8 / 12 GB` Supported |
| **Tier 1C** | **Snapdragon 8 Elite / Dragonwing Q-8750** | `SM8750-AB`, `SM8750-AC`, `SM8750-3-AB` *(7C)*, `Dragonwing Q-8750` / `Q8` / `CQ8750S` *(Pakala / `sun`)* | **`v79`** (`6×HVX`, `8 MiB` VTCM, `32-bit` VA) · `libq4_dsp_skel_v79.so` + `libq4_img_skel_v79.so` | **Zero-Day Beta (`v79`)** | **`16 / 24 GB` Recommended**; `8 / 12 GB` Supported |
| **Tier 1D** | **Snapdragon 8 Elite Gen 6 / Extreme** | `SM8950`, `SM8975` *(plus forward-compatible `SM89xx`/`SM9xxx`)* | **`v85`** (`12 MiB` VTCM) · `libq4_dsp_skel_v85.so` + `libq4_img_skel_v85.so` + automatic `v81` fallback | **Zero-Day Beta (`v85`)** | **`16 / 24 GB` Recommended**; `8 / 12 GB` Supported |
| **Universal Fallback** | Other ARM64 Android 12–16 devices | Older Snapdragon, Exynos, Tensor, Dimensity | **ARM64 CPU** | **Supported + Demo / Built-In Waraqa OCR** | `>= 8 GB` RAM for 35B CPU / Image Gen; Demo / OCR / BYOM / HTTPS on all phones |

See **[`docs/TIER1_ALL_DEVICES.md`](docs/TIER1_ALL_DEVICES.md)** for the full Tier-1 device roster and Play Store RAM targeting rules.

## Ultra-Clean 3-Option Model Catalog (`MidhatN/Harmony-v4`)

Harmony `v4.2.2` is a **100% APK-only stability, speed & security upgrade** (`+0 B` model re-downloads for existing `v4.1.0`/`v4.2.0`/`v4.2.1` users) that exposes **only 3 simple 1-click download options** in Onboarding and **Models & Storage** (all downloaded via Android 14–16 UIDT 8-stream parallel Range HTTPS from **`https://huggingface.co/MidhatN/Harmony-v4`**, SHA-256 verified, and fail-closed magic-byte validated):

| Option | Pack | Files | Size | Contents & Upstream Licenses |
| :---: | :--- | :---: | :---: | :--- |
| **1** | **Harmony V8 Core** *(Mandatory, `>= 8 GB` RAM, 1-click)* | `13` + `1` `.json` | **`20.58 GiB`** (`22,100,463,420 B`) | `Qwen4-35B-A3B-Harmony-V41-2.02bpw-srow180.q4rm` (`9.02 GiB`, universal 8/12/16 GB FITQ 2.0), Engram (`engram_page4k_q4.q4e2`, `9.84 GiB`), OceanZ GU64 `DFlash2` (`oceanz_dflash2_v41_gu64.q4d`, `262.9 MiB`), canonical 2-bit `W2` LM-head (`lm_head_2bit_fwht128_v41_bpw225_canonical.q4sc` + `.json`, `121.7 MiB`), `.q4ep`/`.q4p`/ACE-GSP sidecars, `27L` Vision (`qwen4_vision_q8.q4v`, `458.1 MiB`), `Nuqta-Arabic-OCR-0.8B` (`.q4vo`, `908.6 MiB`, Apache-2.0), `Tanzil Uthmani` Quran verification (`hqur_v1.q4qr`, `314 KiB`, CC BY 3.0), `ple_warmseed_226k.bin` (`886 KiB`), `tokenizer.q4t` (`5.8 MiB`), Uthmani `frspec_vocab_perm_65536.q4vp` (`1.89 MiB`) |
| **2** | **Voice Pack** *(Optional, includes Audio-Visual Video Pack, 1-click)* | `7` | **`1.31 GiB`** (`1,410,759,168 B`) | `Cohere Transcribe 2.0 (2B)` `uniform_q4_decq8` ASR (`1.19 GiB`, `0.0886 RTF` / `11.3× RT` Arabic, Apache-2.0) + `Supertone/supertonic-3` 44.1 kHz TTS (`102.6 MiB`, BigScience Open RAIL-M 1.0 + Attachment A) + `pipecat-ai/smart-turn-v3` semantic end-of-turn detector (`7.9 MiB`, BSD-2-Clause) + `14.39 MiB` Pure-C11 Audio-Visual Video Pack (`ced_tiny`, `campp`, `yunet`, `lrasd`, Apache-2.0/MIT) |
| **3** | **Image Generation Pack** *(Optional, `>= 8 GB` RAM, 1-click)* | `4` | **`4.35 GiB`** (`4,668,816,318 B`) | Universal `8 GB / 16 GB` `ET_N/2` `FLUX.2-klein-4B` DiT (`2.38 GiB`, Apache-2.0) + `Qwen3-4B` `27L` `Q8_G64`-embed Text Encoder (`1.80 GiB`, Apache-2.0) + `FLUX.2 VAE` BF16 OpenCL-BN32 (`160.9 MiB`, Apache-2.0) + `flux2_qwen3_tokenizer.json` (`10.9 MiB`) |
| — | **Day-One Zero-Download Built-Ins** *(inside `.aab`/`.apk`)* | `1` | **`12.87 MiB`** (`13,498,272 B`) | **`Waraqa v1`** Arabic OCR (`waraqa_v1_q8.q4ocr`, Apache-2.0) + Classical Arabic Prosody DFA (`ieasybooks/poetry-kitab`, MIT) + `sohaibt/arabic-itn` (MIT) + Interactive Demo + BYOM + Custom HTTPS |

Power-user controls (BYOM custom containers, API Hub / `@me` MCP, thermal/memory diagnostics) stay neatly tucked under **Settings -> Developer Options** (preserving the 5-Item Consumer Settings).

## Key Capabilities (`v4.2.2`)

- **Bare-Metal 6-Engine Native Stack (`harmony-hexagon-v81` `v4.2.2` / `80d322e`):** Ships `12` verified `.so` libraries (`6` ARM64 JNI including `libharmony_av_video_engine.so` + `6` Hexagon DSP skeletons across `v81`/`v79`/`v85` for LLM & Image), Play native debug symbols (`harmony-native-debug-symbols-arm64-v8a.zip`, `6/6` GNU Build-ID parity), and bundled `waraqa_v1_q8.q4ocr` pinned in [`ENGINE_VERSION.json`](ENGINE_VERSION.json).
- **Universal `2.02 bpw` Core, HorizonKV AEAD, ADPF/SERENO & Audio-Visual Video:** Runs the single `9.02 GiB` `2.02 bpw` `s_row-180` core across all `8 / 12 / 16 GB` Snapdragon flagships (`100%` verbatim Sacred Quran fidelity) with HorizonKV `v0.5.1–v0.9.0` zero-copy KV streaming + `0 ms` ephemeral KV-AEAD crypto-shred, Android 15/16 ADPF + SERENO thermal pacing, MCP `2026-07-28` + Ollama local API compatibility, and `libharmony_av_video_engine.so` (multi-speaker diarization, soundscape tagging, face & active speaker attribution).
- **Full-Duplex On-Device Bilingual Voice (`RECORD_AUDIO` Foreground-Only + Hardware AEC):** Speak naturally and interrupt mid-sentence with `Cohere Transcribe 2.0 (2B)` ASR (`11.3× RT` Arabic + pure-Kotlin `sohaibt/arabic-itn` with Sacred Quran bypass), `Supertonic-3` 44.1 kHz TTS, and `Smart Turn v3.2` semantic turn detection. Releases `AudioRecord` and unmaps audio weights immediately (`0 MB` idle audio RAM) on `ON_STOP`/screen lock/Hang Up, declares **ZERO `FOREGROUND_SERVICE_MICROPHONE`**, and falls back cleanly to zero-permission `RecognizerIntent` if declined.
- **Arabic & Uthmani Mushaf OCR + Verbatim Offline Quran Guardrail:** Combines zero-download bundled `Waraqa v1` (with searchable Arabic PDF export), Option 1's `Nuqta-Arabic-OCR-0.8B` (`Q4VO`, 15-line vertical strip tiling preserving full Uthmani diacritics & Waqf marks), and `Tanzil` `HQUR` (`HARMONY_QURAN_DB`) for 100%-offline verbatim Hafs 'an 'Asim Quran verification.
- **On-Device Image Studio (`FLUX.2-klein-4B`, `4.35 GiB`, `>= 8 GB` RAM):** Runs universal `ET_N/2` `FLUX.2-klein-4B` (4-step, Apache-2.0) in an isolated `:image` subprocess with Path-A-strict UFS streaming (`HARMONY_IMG_DIT_CACHE_MB=-1`) on `8 GB` phones, HarfBuzz `F=2` RTL Arabic compositing, and CRC32-verified IPTC `trainedAlgorithmicMedia` XMP provenance.
- **Google Play Compliant by Construction (`PLAY_PERMS = 12`, `FORBIDDEN_PERMS_COUNT = 0`):** Dual flavors (`play` `.aab` `com.harmony.qwen4` published on Google Play Closed Testing & `sideload` `.apk` `com.harmony.qwen4.direct` with zero GMS/MLKit), 16 KB page alignment (`zipalign -c -P 16 4`), R8 Full Mode + ART Baseline Profile (`baseline-prof.txt`), fail-closed `HarmonyBinaryValidator` DCL lock, on-device `ContentSafetyFilter`, and per-output `FlagOutputDialog`.

## Build & Test Instructions (JDK 17 or 21 + Android SDK 36)

Binary `.so` and `.q4*` blobs are **never committed to git** (`TRACKED_BINARIES = 0`). [`ENGINE_VERSION.json`](ENGINE_VERSION.json) (mirrored verbatim in [`app/src/main/assets/ENGINE_VERSION.json`](app/src/main/assets/ENGINE_VERSION.json)) pins exact SHA-256 digests for all artifacts from [`harmony-hexagon-v81` `v4.2.2`](https://github.com/midhatn/harmony-hexagon-v81/releases/tag/v4.2.2).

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

## Open-Source & Research Acknowledgments

Harmony's on-device systems architecture incorporates permissive open-source components and draws clean-room inspiration from peer-reviewed edge AI research:

- **In-App Live Visible Browser Agent:** [`@page-agent/page-controller`](https://github.com/alibaba/page-agent) (`alibaba/page-agent`, `v1.12.4`, `MIT`), [`browser-use`](https://github.com/browser-use/browser-use) (`MIT`, upstream DOM dehydration & action-schema foundation), and [`ai-motion`](https://github.com/gaomeng1900/ai-motion) (`gaomeng1900/ai-motion`, `v0.4.8`, `MIT`) — bundled in Harmony's offline self-contained WebView controller (`app/src/main/assets/page_agent_controller.min.js`) for Play-safe visible in-app browsing with animated `SimulatorMask` overlays (`LiveBrowserCuaSheet.kt` / `LiveBrowserCuaController.kt`).
- **NDGuard:** Shubham Gupta, Gagan Adithya Reddy, Aarav Muni, Pranav Gangwal, Aryama V Murthy, Priyesh Shukla. *NDGuard: Detecting and Fixing LLM Inference Nondeterminism on Edge NPUs.* [`arXiv:2612.40881`](https://arxiv.org/abs/2612.40881) (2026). [`https://github.com/Shub-amG-upta/ndguard`](https://github.com/Shub-amG-upta/ndguard) (`MIT`) — cited for Harmony's clean-room single-owner Hexagon NPU lease guard (`NdGuardNpuLease.kt`) and thermal/contention isolation.

## Community Acknowledgments

Harmony thanks [**Hashem Alamoudi (`@abualhesh`)**](https://github.com/abualhesh), Harmony's founding community security, concurrency, DSP, JNI, and quantization auditor, whose deep audits across **61 community issues** (**32** in `harmony-hexagon-v81`, including the P0 Tier-2 FITQ fix `#205`, v4.2 Gate-Zero audits `#294–#305`, and Round-2 DSP/AEAD/spec/audio audits `#325–#328`, plus **29** in `harmony-android`, including v4.2 Gate-Zero audits `#198–#211` and Round-2 UIDT/Studio/KV-AEAD/ADPF audits `#223, #225, #226`) dramatically strengthened the safety, correctness, and real-device reliability of the entire Harmony ecosystem. See [**`CONTRIBUTORS.md`**](CONTRIBUTORS.md) for the full contributor roll and issue ledger.

## License

Licensed under the [Apache License, Version 2.0](LICENSE). See [NOTICE](NOTICE) for connected repositories, open-weight model attributions (strictly permissive Apache-2.0, MIT, BSD-2-Clause, BSD-3-Clause, CC BY 3.0, and SIL OFL 1.1), and third-party libraries.
