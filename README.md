<!-- SPDX-License-Identifier: Apache-2.0 -->
<p align="center">
  <img src="docs/assets/harmony_banner.png" alt="Harmony: Private On-Device AI" width="760" />
</p>

# Harmony: Offline Private AI (`harmony-android`)

[![Release v5.0.0](https://img.shields.io/github/v/release/midhatn/harmony-android?label=release&color=2ea44f)](https://github.com/midhatn/harmony-android/releases/tag/v5.0.0)
[![License: Apache-2.0](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![CI Verify](https://github.com/midhatn/harmony-android/actions/workflows/ci-verify.yml/badge.svg?branch=main)](https://github.com/midhatn/harmony-android/actions/workflows/ci-verify.yml)
[![Harmony Android CI](https://github.com/midhatn/harmony-android/actions/workflows/android-ci.yml/badge.svg?branch=main)](https://github.com/midhatn/harmony-android/actions/workflows/android-ci.yml)
[![Model Hub: MidhatN/Harmony-v5](https://img.shields.io/badge/HuggingFace-MidhatN%2FHarmony--v5-ffd21e)](https://huggingface.co/MidhatN/Harmony-v5)

**100% offline-by-default, zero-telemetry Android 12–16 Jetpack Compose Material 3 app (`v5.0.0`, `versionCode = 24`)** for running **Harmony v5.0 Core (`Qwen4-35B-A3B` universal `2.02 bpw` FITQ 2.0.7 + Dual-Regime Heal + Bilingual Arabic On-Policy `DFlash-2`)**, **Full-Duplex Bilingual Voice + Audio-Visual Video + Offline Quran Hifz (`Cohere Transcribe 2.0 Nano` + Android Native Offline `TextToSpeech` + `Smart Turn v3.2` + `14.42 MiB` Pure-C11 AV Video Pack + `Tilawa v3.2.0`)**, **On-Device Image Studio (`FLUX.2-klein-4B` universal `4.31 GiB` `ET_N/2` + `FLUX.2-small-decoder` + `TAEF2` Live Preview + `QuickSRNetLarge` 4× Upscaler)**, **Pure-C11 Arabic OCR (`Waraqa Turath H=96` + `Qwen4 27L Vision`)**, **Offline Quran Verification (`Tanzil HQUR`)**, **Voice-Guided In-App Live Visible Browser Agent**, and a **Local OpenAI + Ollama API Hub & Remote MCP Client** directly on Snapdragon flagship Hexagon NPUs (`>= 8 GB` RAM, with ARM64 CPU fallback and zero-download Interactive Demo).

## Connected 4-Repo Harmony Ecosystem

| Repository | Version | License | Role |
| :--- | :---: | :--- | :--- |
| **[`midhatn/harmony-hexagon-v81`](https://github.com/midhatn/harmony-hexagon-v81)** | [`v5.0.0`](https://github.com/midhatn/harmony-hexagon-v81/releases/tag/v5.0.0) (`36deff0`) | Apache-2.0 | Bare-metal C11 + ARM64 asm + Hexagon `v81`/`v79`/`v85` engine producing all `11` hardened native `.so` binaries (`5` ARM64 JNI + `6` DSP skeletons), `5` CLI verification references, and Play native debug symbols (`5/5`) |
| **[`midhatn/harmony-android`](https://github.com/midhatn/harmony-android)** *(this repo)* | [`v5.0.0`](https://github.com/midhatn/harmony-android/releases/tag/v5.0.0) (`versionCode = 24`) | Apache-2.0 | Jetpack Compose Material 3 Android 12–16 Play `.aab` (`com.harmony.qwen4`) & Sideload `.apk` (`com.harmony.qwen4.direct`, zero GMS/MLKit) + local OpenAI/Ollama loopback API + remote MCP client + visible in-app WebView Browser Agent |
| **[`MidhatN/Harmony-v5`](https://huggingface.co/MidhatN/Harmony-v5)** | `v5.0.0` *(immutable read-only compat with [`MidhatN/Harmony-v4`](https://huggingface.co/MidhatN/Harmony-v4))* | Apache-2.0 / MIT / BSD-2-Clause / BSD-3-Clause / CC BY 3.0 | Official Hugging Face model hub (`manifest.json`, `harmony_v5_core_pack.json`, `manifests/SHA256SUMS.json`) hosting the 3-Option packs: `core/`, `voice/` (+ AV video & Tilawa), and `image/` (100% permissive open-source weights) |
| **[`midhatn/harmony_mcp`](https://github.com/midhatn/harmony_mcp)** | [`v1.2.2`](https://github.com/midhatn/harmony_mcp/releases/tag/v1.2.2) (`ba88c4e`) | MIT | Standalone zero-CGo pure-Go PC/Mac/Linux MCP companion (TLS TOFU `cert_sha256`, autostart daemon, SSE replay) pairing with Harmony Android over local LAN/Tailscale |

```mermaid
flowchart LR
    APP["harmony-android v5.0.0<br/>Compose M3 Play .aab + Sideload .apk<br/>OpenAI/Ollama Loopback + MCP Client"]
    ENG["harmony-hexagon-v81 v5.0.0 (36deff0)<br/>5 ARM64 JNI .so + 6 Hexagon DSP Skels<br/>+ Play Native Debug Symbols"]
    HUB["MidhatN/Harmony-v5<br/>Hugging Face 3-Option Hub (v5.0.0)<br/>Core · Voice+AV+Hifz · Image (SHA-256 Verified)"]
    MCP["harmony_mcp v1.2.2<br/>Zero-CGo Go Desktop Companion<br/>LAN / Tailscale TLS TOFU Pairing"]

    ENG -->|"ENGINE_VERSION.json<br/>12 SHA-256 Verified Assets"| APP
    HUB -->|"8-Stream Parallel Range HTTPS<br/>UIDT SHA-256 Verified"| APP
    APP <-->|"http://127.0.0.1:8080/v1<br/>Local API Hub (Opt-In LAN QR)"| TOOLS["OpenCode / pi / Hermes / Termux"]
    APP <-->|"Cross-Device Workflows<br/>128-bit Bearer + cert_sha256"| MCP
```

## Hardware Support Matrix (`>= 8 GB` RAM for All 3 Packs · `16 / 24 GB` Recommended)

> **Hard Memory Policy (`v5.0.0`):** Full local 35B NPU Core (`2.02 bpw`, `9.02 GiB`) and **Option 3 (`Image Generation Pack`, `4.31 GiB` universal `ET_N/2` `FLUX.2-klein-4B`)** both run on **`>= 8 GB` physical RAM (`>= 6,144 MiB` kernel `totalMem`)** (`16 GB / 24 GB` recommended; `8 GB` and `12 GB` run automatic UFS streaming with `PD-LRU` + `HARMONY_IMG_DIT_CACHE_MB=-1`). Devices with `<= 6 GB` RAM remain excluded from multi-GB downloads while **Interactive Demo**, **BYOM**, and **Custom HTTPS Endpoints** stay available on all Android 12–16 devices.

| Tier | Target SoC Family | Exact Silicon SKUs | Hexagon DSP Arch & Bundled Skeleton | Verification Status | RAM Guidance |
| :--- | :--- | :--- | :---: | :--- | :--- |
| **Tier 1A** | **Snapdragon 8 Elite Gen 5** | `SM8850-AC`, `SM8850-5-AC` *(7C)*, `SM8850-1-AD`, `SM8850-1-AB` *(Kaanapali / `sun_v2`)* | **`v81`** (`8×HVX`, `8 MiB` VTCM, `40-bit` VA) · `libq4_dsp_skel.so` + `libq4_img_skel.so` | **Live-Silicon Verified** | **`16 / 24 GB` Recommended**; `8 / 12 GB` Supported |
| **Tier 1B** | **Snapdragon 8 / 8s Gen 5** | `SM8845` *(`socModel=97`, Adreno 829)*, `SM8835` | **`v81`** (`8×HVX`, `8 MiB` VTCM, `40-bit` VA) · `libq4_dsp_skel.so` + `libq4_img_skel.so` | **Zero-Day Beta (`v81`)** | **`16 GB` Recommended**; `8 / 12 GB` Supported |
| **Tier 1C** | **Snapdragon 8 Elite / Dragonwing Q-8750** | `SM8750-AB`, `SM8750-AC`, `SM8750-3-AB` *(7C)*, `Dragonwing Q-8750` / `Q8` / `CQ8750S` *(Pakala / `sun`)* | **`v79`** (`6×HVX`, `8 MiB` VTCM, `32-bit` VA) · `libq4_dsp_skel_v79.so` + `libq4_img_skel_v79.so` | **Zero-Day Beta (`v79`)** | **`16 / 24 GB` Recommended**; `8 / 12 GB` Supported |
| **Tier 1D** | **Snapdragon 8 Elite Gen 6 / Extreme** | `SM8950`, `SM8975` *(plus forward-compatible `SM89xx`/`SM9xxx`)* | **`v85`** (`12 MiB` VTCM) · `libq4_dsp_skel_v85.so` + `libq4_img_skel_v85.so` + automatic `v81` fallback | **Zero-Day Beta (`v85`)** | **`16 / 24 GB` Recommended**; `8 / 12 GB` Supported |
| **Universal Fallback** | Other ARM64 Android 12–16 devices | Older Snapdragon, Exynos, Tensor, Dimensity | **ARM64 CPU** | **Supported + Demo / BYOM / HTTPS** | `>= 8 GB` RAM for 35B CPU / Image Gen; Demo / BYOM / HTTPS on all phones |

See **[`docs/TIER1_ALL_DEVICES.md`](docs/TIER1_ALL_DEVICES.md)** for the full Tier-1 device roster and Play Store RAM targeting rules.

## Ultra-Clean 3-Option Model Catalog (`MidhatN/Harmony-v5`)

Harmony `v5.0.0` exposes **only 3 simple 1-click download options** in Onboarding and **Models & Storage** (all downloaded via Android 14–16 UIDT 8-stream parallel Range HTTPS from **`https://huggingface.co/MidhatN/Harmony-v5`** with read-only zero-lockout upgrade compatibility for immutable **`https://huggingface.co/MidhatN/Harmony-v4`**, SHA-256 verified, and fail-closed magic-byte validated):

| Option | Pack | Files | Size | Contents & Upstream Licenses |
| :---: | :--- | :---: | :---: | :--- |
| **1** | **Harmony v5.0 Core** *(Mandatory, `>= 8 GB` RAM, 1-click)* | `13` + `1` `.json` | **`19.73 GiB`** (`21,186,596,060 B`) | `Qwen4-35B-A3B-Harmony-V50-2.02bpw.q4rm` (`9.02 GiB`, universal 8/12/16 GB FITQ 2.0.7 + Dual-Regime Heal), Engram (`engram_page4k_q4.q4e2`, `9.84 GiB`), Bilingual Arabic On-Policy `DFlash-2` (`dflash2_harmony_v50_ar_w4q8.q4d`, `262.9 MiB`), 2-bit `W2` LM-head (`lm_head_2bit_fwht128_v50.q4sc` + `.json`, `121.7 MiB`), `.q4ep`/`.q4p`/`q4ac_v50_gsp.bin` sidecars, `27L` Vision (`qwen4_vision_q8.q4v`, `458.1 MiB`), `Waraqa Turath H=96` pure-C11 Arabic OCR (`waraqa_turath_h96_q8.q4ocr`, `33.4 MiB`, Apache-2.0), `Tanzil Uthmani` Quran verification (`hqur_v1.q4qr`, `314 KiB`, CC BY 3.0), `ple_warmseed_226k.bin` (`886 KiB`), `tokenizer.q4t` (`5.8 MiB`), Uthmani `frspec_vocab_perm_65536_v50.q4vp` (`1.89 MiB`) |
| **2** | **Voice, AV-Video & Quran Hifz Pack** *(Optional, 1-click)* | `9` | **`344.27 MiB`** (`360,994,326 B`) | `Cohere Transcribe 2.0 Nano` bilingual EN/AR ASR (`280.6 MiB`, Apache-2.0) + Android Native Offline `TextToSpeech` (`0 B`, 100% Sacred Quran bypass) + `pipecat-ai/smart-turn-v3` semantic end-of-turn detector (`7.9 MiB`, BSD-2-Clause) + `14.42 MiB` Pure-C11 Audio-Visual Video Pack (`ced_tiny`, `campp`, `facedet_metrika_small`, `lrasd`, Apache-2.0/MIT) + `41.39 MiB` `Tilawa v3.2.0` live offline Quran Hifz (`tilawa_v6_stream_int8.tflite`, `tilawa_v6_verifier_multi_int8.tflite`, `tilawa_ref_v6_45.json`, MIT + Tanzil CC BY 3.0) |
| **3** | **Image Generation Pack** *(Optional, `>= 8 GB` RAM, 1-click)* | `6` | **`4.31 GiB`** (`4,629,285,822 B`) | Universal `8 GB / 16 GB` `ET_N/2` `FLUX.2-klein-4B` DiT (`2.38 GiB`, Apache-2.0) + `Qwen3-4B` `27L` `Q8_G64`-embed Text Encoder (`1.80 GiB`, Apache-2.0) + `FLUX.2-small-decoder` BF16 VAE (`119.6 MiB`, Apache-2.0) + `flux2_qwen3_tokenizer.json` (`10.9 MiB`) + `TAEF2` Live Step Preview (`2.71 MiB`, MIT) + `QuickSRNetLarge` 4× Upscaler (`0.90 MiB`, BSD-3-Clause) |
| — | **Zero-Download Built-Ins** *(inside `.aab`/`.apk`)* | — | **`0 B`** model weights | Pure-Kotlin Classical Arabic Prosody DFA (`ieasybooks/poetry-kitab`, MIT) + `sohaibt/arabic-itn` (MIT) + Pure-Kotlin OOXML `.docx`/`.pptx`/`.xlsx` creator + Visible In-App Browser Agent (`alibaba/page-agent`, MIT) + Interactive Demo + BYOM + Custom HTTPS |

Power-user controls (BYOM custom containers, API Hub / remote MCP client, thermal/memory diagnostics) stay neatly tucked under **Settings -> Developer Options** (preserving the 5-Item Consumer Settings).

## Verified On-Device Benchmarks (`v5.0.0` on Snapdragon 8 Elite Gen 5 / `SM8850`, `0%` Idle)

All measurements below were recorded on live `SM8850` (`Hexagon v81`) silicon with final `v5.0.0` engine binaries (`36deff0`), frozen `V50-2.02bpw` Core trunk, and `dflash2_harmony_v50_ar_w4q8.q4d`.

### Core Decode, Lossless Prefill & 10-Minute Continuous Thermal Soak (`v5.0.0` vs `v4.2`)

| Workload | `v4.2` Baseline | **`v5.0.0` Final (`36deff0` + Arabic `DFlash-2`)** | Notes |
| :--- | :---: | :---: | :--- |
| **16 GB Code (`dma_buf=7500 MiB`)** | `33.5 t/s` | **`38.4 t/s`** (`zm 43.8`, `AL 6.10`, `80%` acc) | **`+14.6%`** (`39.8 t/s` @ `4.4 GHz`) |
| **8 GB Code (`dma_buf=2800 MiB`)** | `14.5 t/s` | **`23.0 t/s`** (`zm 40.5`, `AL 5.33`) | **`+58.6%`** (`26.6 t/s` @ `4.4 GHz`) |
| **16 GB English (`dma_buf=7500 MiB`)** | — | **`23.1 t/s`** (`zm 27.4`, `AL 3.88`, `44%` acc) | `0` downshifts |
| **8 GB English (`dma_buf=2800 MiB`)** | `10.8 t/s` | **`16.2 t/s`** (`zm 27.1`, `AL 3.66`) | **`+50.0%`**, `0` downshifts |
| **16 GB Arabic (`dma_buf=7500 MiB`, AR ACE off)** | `15.0 t/s` | **`15.3 t/s`** (`zm 17.6`, `AL 1.16`, `25%` acc) | Clean MSA prose |
| **16 GB Sacred Quran (`--strict b=0`)** | `14.6 t/s` | **`15.4 t/s`** (`zm 18.6`, `AL 1.60`) | **`135/135` chars `100%` bit-exact** (`16G == 8G == --spec off`) |
| **Lossless Prefill (`--spec off`, `b=0`)** | `540.51 t/s` (`P=4096`) | **`560.55 t/s`** (`16G P=2000`) · **`542.21 t/s`** (`16G P=4096`) · **`276.78 t/s`** (`8G P=2000`) | Zero prefill regression |
| **10-Min Continuous Thermal Soak** | — | **`603 s`**, `31/31` HTTP 200, `9,377` tokens, **`THERMAL_STATUS = NONE` (`117/117`)** | `CODE 99.5%` / `AR 92.2%` retention; peak skin `43.56°C`; `19,096` FastRPC cmds, `0` errors |

### Core Trunk Intelligence & Verbatim Arabic / Quran Evaluation (`V50-2.02bpw`, `Q4` Engram ON)

| Benchmark | `v4.2.2` | **`v5.0.0`** | Delta vs `v4.2.2` |
| :--- | ---: | ---: | ---: |
| **Canonical 5-AR Mean** (`96.83%` BF16) | `66.68%` | **`67.88%`** | **`+1.20 pp`** |
| `include_base_44_arabic` (`99.7%` BF16) | `62.68%` | **`66.67%`** | **`+3.99 pp`** |
| Native `arabicmmlu` (`1,943`) | `68.66%` | **`70.41%`** | **`+1.75 pp`** |
| **All-9 Bilingual Macro** (4 EN + 5 AR, `96.84%` BF16) | `66.14%` | **`66.55%`** | **`+0.41 pp`** |
| `wikitext` (`word_ppl`, lower is better) | `11.986` | **`11.827`** | **`-0.159`** |
| **Official `MizanBench-v2` (`360/360`)** | — | **`59.44%`** | — |
| **Sacred Quran `quran5`** (Silicon A8 `b=0`) | `5/5` | **`5/5` (`100.0%`)** | `100%` word + tashkeel exact (`top1 = 99.053%`) |

### Multimodal & On-Device APK Suite (Snapdragon `SM8850`, `0%` Idle)

| Component | Measured Latency / Throughput | Notes |
| :--- | :--- | :--- |
| **`Tilawa v3.2.0` Quran Hifz** (LiteRT 2.5.0 XNNPACK CPU, `0%` NPU) | Cold boot **`397.8 ms`** · Hifz `Surah 36:1–5` (`28.60 s`) **`4,685 ms` (`6.1× RT`)** · Free Recitation **`897.3 ms` (`31.9× RT`)** | `5/5` ayahs, `0` false mistakes |
| **`Cohere Transcribe 2.0 Nano`** (6T ARM64) | JNI EN **`162.2 ms` (`54.3× RT`)** · Code-Switch **`54.8 ms` (`51.0× RT`)** · CLI AR **`283.9 ms` (`35.3× RT`)** | `100%` verbatim + 10 ms CTC timestamps |
| **`Smart Turn v3.2`** (4T ARM64) | **`66.5–82.6 ms`** | Semantic end-of-turn (`eot_prob=0.9088` CLI / `0.9888` JNI) |
| **`Waraqa Turath H=96` OCR** (6T ARM64) | JNI **`110.01 ms`** · CLI **`130.7–141.5 ms/page`** | **`-25.6%`** vs `v4.2.1` (`175.68 ms`), full tashkeel |
| **AV-Video (`FaceDetector-small` + CED + CAM++ + LR-ASD)** | `FaceDetector-small` `score = 0.9354` | 10 s 4-model real speaker timeline verified |
| **`FLUX.2-klein-4B` + `FLUX.2-small-decoder`** (Hexagon v81 + OpenCL) | `256×256` **`13.55 s`** (`vae 300.4 ms`) · `512×512` **`26.38 s`** (`vae 1.30 s`) | Universal `8 GB / 16 GB`, high-res visual QA PASS |
| **`madebyollin/taef2` Live Step Preview** | **`485.26 ms/step`** (`2.86×` faster/step; 4-step `512px` `1.46 s` vs `5.55 s` = **`3.80×`**) | Per-step denoising previews |
| **`QuickSRNetLarge 4×` Upscaler** (`256 -> 1024`) | JNI **`1,622.3 ms`** · CLI `1,646.48 ms` | Clean `1024×1024` output, zero halo/ringing |

## Key Capabilities (`v5.0.0`)

- **Bare-Metal 5-Engine Native Stack + Tilawa Hifz (`harmony-hexagon-v81` `v5.0.0` / `36deff0`):** Ships `11` verified Hexagon/ARM64 `.so` libraries (`5` ARM64 JNI including `libharmony_av_video_engine.so` + `6` Hexagon DSP skeletons across `v81`/`v79`/`v85` for LLM & Image), Play native debug symbols (`harmony-native-debug-symbols-arm64-v8a.zip`, `5/5` GNU Build-ID parity), plus 16 KB aligned `libtilawa.so` (`QuickJS`) and Google AI Edge LiteRT `2.5.0` strictly scoped to Tilawa Quran Hifz, all pinned in [`ENGINE_VERSION.json`](ENGINE_VERSION.json).
- **Universal `2.02 bpw` Core, Single-Owner NPU Lease, ADPF Thermal Pacing & Audio-Visual Video:** Runs the single `9.02 GiB` `2.02 bpw` core across all `8 / 12 / 16 GB` Snapdragon flagships (`100%` verbatim Sacred Quran fidelity) with ephemeral encrypted `.q4state` KV-AEAD crypto-shred, clean-room single-owner Hexagon NPU lease isolation (`NdGuardNpuLease.kt`), Android 15/16 ADPF thermal pacing, MCP `2026-07-28` client + Ollama/OpenAI loopback API interoperability, and `libharmony_av_video_engine.so` (multi-speaker diarization, soundscape tagging, face & active speaker attribution).
- **Full-Duplex On-Device Bilingual Voice & Offline Quran Hifz (`RECORD_AUDIO` Foreground-Only + Hardware AEC):** Speak naturally and interrupt mid-sentence with `Cohere Transcribe 2.0 Nano` ASR (+ pure-Kotlin `sohaibt/arabic-itn` with Sacred Quran bypass), Android native offline `TextToSpeech` (`100%` Sacred Quran bypass), `Smart Turn v3.2` semantic turn detection, and `Tilawa v3.2.0` live offline Quran recitation & Hifz verification. Releases `AudioRecord` and unmaps audio weights immediately (`0 MB` idle audio RAM) on `ON_STOP`/screen lock/Hang Up, declares **ZERO `FOREGROUND_SERVICE_MICROPHONE`**, and falls back cleanly to zero-permission `RecognizerIntent` if declined.
- **Voice-Guided Play-Safe In-App Live Browser Agent (`WebView`, Zero Accessibility / Zero Overlay Permissions):** Watch and steer multi-step web tasks visually inside Harmony's in-app WebView powered by offline-bundled `@page-agent/page-controller` (`MIT`) with animated `SimulatorMask` cursor and edge-glow overlays, optional hands-free English/Arabic voice steering (`Pause / Resume / Stop / Take Over`), and automatic human handoff on login, CAPTCHA, or payment screens — plus optional user-configured **SearXNG** private web search.
- **Creative Studio, On-Phone Office Creation & Multi-Agent Workflows:** Preview generated HTML/CSS/JS/SVG inside a zero-network `LiveCanvas` sandbox (`connect-src 'none'`), create and read `.docx`/`.pptx`/`.xlsx` documents natively via pure-Kotlin OOXML (`SlideToPptx`, `PictureToCode`), and orchestrate local parallel or serial multi-agent workflows (`ParallelAgent` / `SerialAgentRunner`) completely offline.
- **Pure-C11 Arabic OCR + Verbatim Offline Quran Guardrail:** Pairs Option 1's `33.4 MiB` `Waraqa Turath H=96` (`Q4OCR`, with deskew, `page_clean`, and optional non-Quran `OrdinaryArabicScriptConverter` Imla'i normalization) with `Qwen4 27L Vision` and `Tanzil` `HQUR` (`HARMONY_QURAN_DB`) for 100%-offline verbatim Hafs 'an 'Asim Quran verification.
- **On-Device Image Studio (`FLUX.2-klein-4B`, `4.31 GiB`, `>= 8 GB` RAM):** Runs universal `ET_N/2` `FLUX.2-klein-4B` (4-step, Apache-2.0) + `FLUX.2-small-decoder` VAE + live per-step `TAEF2` preview + `QuickSRNetLarge` 4× upscaler in an isolated `:image` subprocess with Path-A-strict UFS streaming (`HARMONY_IMG_DIT_CACHE_MB=-1`) on `8 GB` phones, HarfBuzz `F=2` RTL Arabic compositing, and CRC32-verified IPTC `trainedAlgorithmicMedia` XMP provenance.
- **Google Play Compliant by Construction (`PLAY_PERMS = 12`, `FORBIDDEN_PERMS_COUNT = 0`):** Dual flavors (`play` `.aab` `com.harmony.qwen4` & `sideload` `.apk` `com.harmony.qwen4.direct` with zero GMS/MLKit), 16 KB page alignment (`zipalign -c -P 16 4`), R8 Full Mode + ART Baseline Profile (`baseline-prof.txt`), fail-closed `HarmonyBinaryValidator` DCL lock, on-device `ContentSafetyFilter`, and per-output `FlagOutputDialog`.

## Build & Test Instructions (JDK 17 or 21 + Android SDK 36)

Binary `.so` and `.q4*` blobs are **never committed to git** (`TRACKED_BINARIES = 0`). [`ENGINE_VERSION.json`](ENGINE_VERSION.json) (mirrored verbatim in [`app/src/main/assets/ENGINE_VERSION.json`](app/src/main/assets/ENGINE_VERSION.json)) pins exact SHA-256 digests for all artifacts from [`harmony-hexagon-v81` `v5.0.0`](https://github.com/midhatn/harmony-hexagon-v81/releases/tag/v5.0.0).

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

Harmony Android incorporates permissive open-source components and draws clean-room inspiration from peer-reviewed edge AI research (all attributions below reflect components used directly in this Android repository):

- **NDGuard:** Shubham Gupta, Gagan Adithya Reddy, Aarav Muni, Pranav Gangwal, Aryama V Murthy, Priyesh Shukla. *NDGuard: Detecting and Fixing LLM Inference Nondeterminism on Edge NPUs.* [`arXiv:2612.40881`](https://arxiv.org/abs/2612.40881) (2026). [`https://github.com/Shub-amG-upta/ndguard`](https://github.com/Shub-amG-upta/ndguard) (`MIT`) — cited for Harmony's clean-room single-owner Hexagon NPU lease guard (`NdGuardNpuLease.kt`) and thermal/contention isolation.
- **In-App Live Visible Browser Agent:** [`@page-agent/page-controller`](https://github.com/alibaba/page-agent) (`alibaba/page-agent`, `v1.12.4`, `MIT`), [`browser-use`](https://github.com/browser-use/browser-use) (`MIT`, upstream DOM dehydration & action-schema foundation), and [`ai-motion`](https://github.com/gaomeng1900/ai-motion) (`gaomeng1900/ai-motion`, `v0.4.8`, `MIT`) — bundled in Harmony's offline self-contained WebView controller (`app/src/main/assets/page_agent_controller.min.js`) for Play-safe visible in-app browsing with animated `SimulatorMask` overlays (`LiveBrowserCuaSheet.kt` / `LiveBrowserCuaController.kt`).
- **Live Offline Quran Recitation & Hifz:** [`yazinsai/tilawa`](https://github.com/yazinsai/tilawa) (`v3.2.0`, `MIT`, embedded JS runtime `app/src/main/assets/tilawa/tilawa-embedded.js`) and [`Abdelkareem/tilawa-v6-litert`](https://huggingface.co/Abdelkareem/tilawa-v6-litert) (`MIT`), executed locally via [`bellard/quickjs`](https://github.com/bellard/quickjs) (`MIT`, compiled into 16 KB aligned `libtilawa.so`) and **Google AI Edge LiteRT `2.5.0`** (`com.google.ai.edge.litert:litert:2.5.0`, `Apache-2.0`).
- **Canonical Quran Text Verification:** [**Tanzil Project**](https://tanzil.net) (`CC BY 3.0`) canonical Hafs 'an 'Asim Uthmani Quran text preserved 100% verbatim.
- **Arabic Prosody, Post-ASR Normalization & Script Policy:** [`ieasybooks/poetry-kitab`](https://github.com/ieasybooks/poetry-kitab) (`MIT`, 342-state Hopcroft multi-meter `علم العروض` DFA ported to Kotlin), [`sohaibt/arabic-itn`](https://github.com/sohaibt/arabic-itn) (`MIT`, pure-Kotlin Arabic ASR inverse text normalizer with Sacred Quran bypass), and clean-room `OrdinaryArabicScriptConverter` inspired by [`SalahAlHaismawi/nuqta-ocr`](https://github.com/SalahAlHaismawi/nuqta-ocr) (`Apache-2.0`, strictly disabled on Sacred Quran Mushaf flows).
- **Arabic Typography:** [**Fasila Sans**](https://github.com/MohAlkurdi/fasila) (`SIL OFL 1.1`, variable Arabic + Latin font with native Saudi Riyal `U+20C1`) and [**Tashkeel Kitab**](https://github.com/ieasybooks/tashkeel-kitab) (`MIT` OpenType diacritization rules + `SIL OFL 1.1` font outlines, on-demand auto-diacritization with Sacred Quran exclusion).
- **Pure-Kotlin OOXML Office Document Engine:** Clean-room pure-Kotlin OOXML ZIP/XML implementation (`com.harmony.qwen4.office`, `Apache-2.0`), design inspired by [`iOfficeAI/OfficeCLI`](https://github.com/iOfficeAI/OfficeCLI) (`Apache-2.0`).
- **Android Libraries & Client Interoperability:** AndroidX Core / Lifecycle / Activity / WorkManager / Jetpack Compose M3 / Graphics Path (`Apache-2.0`), Kotlin Standard Library & Coroutines (`Apache-2.0`), Square OkHttp `4` (`Apache-2.0`), Google Play Services Code Scanner (`play-services-code-scanner:16.1.0`, Play flavor only, zero `CAMERA` permission), clean-room **Model Context Protocol (`2026-07-28`)** client & **Ollama / OpenAI-compatible** loopback API interoperability, and optional user-configured **SearXNG** HTTP JSON client interoperability (zero SearXNG code embedded).
- **Cross-Repository Attributions:** Bare-metal C/Hexagon DSP engine research references are maintained in [`midhatn/harmony-hexagon-v81/NOTICE`](https://github.com/midhatn/harmony-hexagon-v81/blob/main/NOTICE), and open-weight model & quantization provenance is maintained in [`MidhatN/Harmony-v5/NOTICE`](https://huggingface.co/MidhatN/Harmony-v5/blob/main/NOTICE).

## Community Acknowledgments

Harmony thanks [**Hashem Alamoudi (`@abualhesh`)**](https://github.com/abualhesh), Harmony's founding community security, concurrency, DSP, JNI, and quantization auditor, whose deep audits across **61 community issues** (**32** in `harmony-hexagon-v81`, including the P0 Tier-2 FITQ fix `#205`, v4.2 Gate-Zero audits `#294–#305`, and Round-2 DSP/AEAD/spec/audio audits `#325–#328`, plus **29** in `harmony-android`, including v4.2 Gate-Zero audits `#198–#211` and Round-2 UIDT/Studio/KV-AEAD/ADPF audits `#223, #225, #226`) dramatically strengthened the safety, correctness, and real-device reliability of the entire Harmony ecosystem. See [**`CONTRIBUTORS.md`**](CONTRIBUTORS.md) for the full contributor roll and issue ledger.

## License

Licensed under the [Apache License, Version 2.0](LICENSE). See [NOTICE](NOTICE) for connected repositories, open-weight model attributions (strictly permissive Apache-2.0, MIT, BSD-2-Clause, BSD-3-Clause, CC BY 3.0, and SIL OFL 1.1), and third-party libraries.
