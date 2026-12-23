<!-- SPDX-License-Identifier: Apache-2.0 -->
# Harmony: Offline Private AI (`harmony-android`)

**100% offline-by-default, zero-telemetry Android 12–16 Jetpack Compose Material 3 app (`v3.0.1`, `versionCode = 17`)** for running **Qwen4-35B-A3B (`Harmony V6-B`)**, **Full-Duplex Bilingual Voice**, **Bare-Metal Hexagon Image Studio**, **Day-One Arabic PDF OCR (`Waraqa`)**, and a **Local OpenAI + MCP API Hub** directly on Snapdragon flagship Hexagon NPUs (with ARM64 CPU fallback and zero-download Interactive Demo).

## Connected 4-Repo Harmony Ecosystem

| Repository | Version | License | Role |
| :--- | :---: | :--- | :--- |
| **[`midhatn/harmony-hexagon-v81`](https://github.com/midhatn/harmony-hexagon-v81)** | `v3.0.1` | Apache-2.0 | Bare-metal C11 + ARM64 asm + Hexagon `v81`/`v79`/`v85` engine producing all `10` hardened native `.so` binaries (`5` ARM64 JNI + `5` DSP skeletons) and bundled `waraqa_v1_q8.q4ocr` |
| **[`midhatn/harmony-android`](https://github.com/midhatn/harmony-android)** *(this repo)* | `v3.0.1` | Apache-2.0 | Jetpack Compose Material 3 Android 12–16 Play `.aab` (`com.harmony.qwen4`) & Sideload `.apk` (`com.harmony.qwen4.direct`, zero GMS/MLKit) + local `@me` 11-tool MCP server |
| **[`MidhatN/Qwen4-35B-A3B-HexagonV81`](https://huggingface.co/MidhatN/Qwen4-35B-A3B-HexagonV81)** | `v3.0.0` | Apache-2.0 / MIT / AudarAI Open v1.0 | Official Hugging Face model hub (`manifest.json` + `SHA256SUMS`) for `Harmony V6-B`, Engram, DFlash2/DFly2, Vision, Reflex 0.8B, `Ming-Image-0.2-Design`, `Waraqa Turath H=96`, and Voice Bundle weights |
| **[`midhatn/harmony_mcp`](https://github.com/midhatn/harmony_mcp)** | `v1.2.0` | MIT | Zero-CGo pure-Go PC/Mac/Linux MCP companion (RFC 9649 VP8L WebP screenshots, TLS TOFU `cert_sha256`, MCP `2026-07-28` primitives, 5/5 byte-for-byte SLSA attested) pairing with Harmony Android over local LAN/Tailscale |

```mermaid
flowchart LR
    APP["harmony-android v3.0.1<br/>Compose M3 Play .aab + Sideload .apk<br/>@me 11-Tool Local MCP Server"]
    ENG["harmony-hexagon-v81 v3.0.1<br/>5 ARM64 JNI .so + 5 Hexagon DSP Skels<br/>+ Bundled Waraqa v1 Arabic OCR"]
    HUB["MidhatN/Qwen4-35B-A3B-HexagonV81<br/>Hugging Face Model Hub<br/>SHA-256 Verified Read-Only Weights"]
    MCP["harmony_mcp v1.2.0<br/>Zero-CGo Go Desktop Companion<br/>LAN / Tailscale TLS TOFU Pairing"]

    ENG -->|"ENGINE_VERSION.json<br/>11 SHA-256 Verified Assets"| APP
    HUB -->|"8-Stream Parallel Range HTTPS<br/>UIDT SHA-256 Verified"| APP
    APP <-->|"http://127.0.0.1:8080/v1<br/>Local API Hub (Opt-In LAN QR)"| TOOLS["OpenCode / pi / Hermes / Termux"]
    APP <-->|"Cross-Device Workflows<br/>128-bit Bearer + cert_sha256"| MCP
```

## Hardware Support Matrix (`>= 12 GB` Physical RAM for 35B NPU)

> **Hard Memory Policy:** Full local 35B NPU execution requires **strictly `>= 12 GB` physical RAM** (`16 GB / 24 GB` recommended for `100%`-RAM trunk, 2-slot in-RAM `Q4PC` LRU, and optional Calibrated Top-16 MoE; `12 GB` runs Compact Packaging UFS streaming). Devices with `< 12 GB` physical RAM (including `8 GB` base trims with OEM virtual "RAM Expansion") are cleanly gated out from 35B downloads — **Interactive Demo**, **Day-One Waraqa Arabic OCR**, **BYOM**, and **Custom HTTPS Endpoints** remain available on all Android 12–16 devices.

| Tier | Target SoC Family | Exact Silicon SKUs | Hexagon DSP Arch & Bundled Skeleton | Verification Status | RAM Guidance |
| :--- | :--- | :--- | :---: | :--- | :--- |
| **Tier 1A** | **Snapdragon 8 Elite Gen 5** | `SM8850-AC`, `SM8850-5-AC` *(7C)*, `SM8850-1-AD`, `SM8850-1-AB` *(Kaanapali / `sun_v2`)* | **`v81`** (`8×HVX`, `8 MiB` VTCM, `40-bit` VA) · `libq4_dsp_skel.so` + `libq4_img_skel.so` | **Live-Silicon Verified** | **`16 / 24 GB` Recommended**; `12 GB` Supported |
| **Tier 1B** | **Snapdragon 8 / 8s Gen 5** | `SM8845` *(`socModel=97`, Adreno 829)*, `SM8835` | **`v81`** (`8×HVX`, `8 MiB` VTCM, `40-bit` VA) · `libq4_dsp_skel.so` + `libq4_img_skel.so` | **Zero-Day Beta (`v81`)** *(awaiting dedicated silicon validation)* | **`16 GB` Recommended**; `12 GB` Supported |
| **Tier 1C** | **Snapdragon 8 Elite / Dragonwing Q-8750** | `SM8750-AB`, `SM8750-AC`, `SM8750-3-AB` *(7C)*, `Dragonwing Q-8750` / `Q8` / `CQ8750S` *(Pakala / `sun`)* | **`v79`** (`6×HVX`, `8 MiB` VTCM, `32-bit` VA) · `libq4_dsp_skel_v79.so` + `libq4_img_skel_v79.so` | **Zero-Day Beta (`v79`)** *(ELF/asm-certified skeleton; awaiting dedicated silicon validation)* | **`16 / 24 GB` Recommended**; `12 GB` Supported |
| **Tier 1D** | **Snapdragon 8 Elite Gen 6 / Extreme** | `SM8950`, `SM8975` *(plus forward-compatible `SM89xx`/`SM9xxx`)* | **`v85`** (`12 MiB` VTCM) · `libq4_dsp_skel_v85.so` + automatic `v81` fallback | **Zero-Day Beta (`v85`)** *(ELF/asm-certified skeleton; awaiting dedicated silicon validation)* | **`16 / 24 GB` Recommended**; `12 GB` Supported |
| **Universal Fallback** | Other ARM64 Android 12–16 devices | Older Snapdragon (`v75`/`v73` Tier-2 roadmap), Exynos, Tensor, Dimensity | **ARM64 CPU** | **Supported + Demo / Built-In Waraqa OCR** | `>= 12 GB` RAM for 35B CPU mode; Demo / OCR / BYOM / HTTPS on all phones |

See **[`docs/TIER1_ALL_DEVICES.md`](docs/TIER1_ALL_DEVICES.md)** for the full 129-model Tier-1 device roster, active-fan highlights, regional Exynos/Dimensity lookalike exclusions, and `< 12 GB` base-trim warnings.

## Streamlined Day-1 Core Bundle Breakdown (Exact Verified Sizes)

Harmony `v3.0.1` streamlines Day-1 onboarding to the **Core Offline AI Suite (`10` SHA-256-verified artifacts / `11` files including companion JSON — `23.36 GiB` / `25.08 GB`)** via Android 14–16 User-Initiated Data Transfer (`ModelTransferJobService` / `UIDT`, 8-stream parallel Range resume with 32 MiB checkpoints), while **Harmony Image Studio (`16.05 GiB`)** downloads lazily on demand on first use:

| Suite / Component | Files | Exact Size | Notes |
| :--- | :---: | :---: | :--- |
| **Core Qwen4 V6-B Brain** (`V6-B` trunk, `Q4` Engram, `W2` LM-Head + JSON, `DFlash2`, `27L` Vision, Tokenizer) | `6` (`7` w/ JSON) | **`22.01 GiB`** (`23.63 GB`) | Core LLM + Vision + speculative decoding (`23,628,789,869 B`) |
| **Offline Full-Duplex Voice Bundle** (`Cohere Transcribe 2.0 Nano` `280.6 MiB` Apache-2.0 + `Audar-TTS-V1-Flash + NeuCodec Q8_0` `752.4 MiB` AudarAI Open v1.0 / Apache-2.0) | `2` | **`1.01 GiB`** (`1.08 GB`) | Unmapped on close (`0 MB` idle audio RAM); optional `16 GB` RAM `Cohere Transcribe 2.0 (2B Pro)` upgrade opt-in under **Settings → Voice Pro Packs** |
| **Tier-0 Reflex & Arabic OCR Pro** (`Qwen3.5-0.8B` Reflex `318.80 MiB` + `Waraqa Turath H=96` `33.40 MiB`) | `2` | **`0.34 GiB`** (`0.37 GB`) | Fast local routing + classical/heritage Arabic OCR (`369,310,112 B`) |
| **Day-1 Core Q4 Suite Total (Default)** | **`10`** (`11` w/ JSON) | **`23.36 GiB`** (**`25.08 GB`**) | Exact **`25,081,190,285 B`** (`ModelCatalog.resolveOnboardingBundle`, `includeImagePack = false`) |
| **On-Demand Harmony Image Studio** (`Ming-Image-0.2-Design` `FP8_E4M3` MIT DiT + Text Encoder + WanVAE + Tokenizer) | `4` | **`16.05 GiB`** (`17.23 GB`) | Downloaded lazily on first Image Studio use (`17,234,043,413 B`; combined **`39.41 GiB`** / `42.32 GB` with Core) |
| **Day-One Zero-Download Built-Ins** *(bundled inside `.aab`/`.apk`)* | `1` | **`12.87 MiB`** (`13.50 MB`) | **`Waraqa v1`** Arabic OCR (`waraqa_v1_q8.q4ocr`) + Interactive Demo + BYOM + Custom HTTPS |

Additional optional **Pro Packs** are available on demand in **Models & Storage** / **Settings → Voice Pro Packs** (all SHA-256 verified against Hugging Face): `Ming-Image-0.2-Design-Layer` (multi-layer RGBA), `Stage-1 ViT` / `Vision Text Encoder`, `Cohere Transcribe 2.0 (2B Pro)` (`16 GB` RAM opt-in accuracy upgrade), `DFly2` (`Shisuiki v2` zero-KV long-context drafter), `DFlash2 V6-B FITQ-t4`, and `Swift V6-B` overlay. *(Legacy `20 GB` `I8` Engram files remain supported if already present on disk.)*

## Verified Intelligence Quality (Original Upstream vs Shipped Harmony `v3.0.0`)

Every shipped pack is benchmarked side-by-side against its untouched upstream FP16/BF16/FP32 Hugging Face checkpoint — full charts, 420-doc KLD telemetry, and raw JSON receipts live on **[`MidhatN/Qwen4-35B-A3B-HexagonV81`](https://huggingface.co/MidhatN/Qwen4-35B-A3B-HexagonV81)** ([`intelligence_benchmark_v300.json`](https://huggingface.co/MidhatN/Qwen4-35B-A3B-HexagonV81/blob/main/eval_results/intelligence_benchmark_v300.json)):

| Modality / Benchmark | Original Upstream | Shipped Harmony `v3.0.0` | Retention / Delta |
| :--- | :--- | :--- | :--- |
| **Core 35B LLM (`lm_eval`, 9 EN+AR tasks, `12,063` Qs)** | `68.72%` macro (`~111 GB`) | **`68.59%` macro** (`22.74 GB`, `4.9×` smaller) | **`99.81%` retention** (`EN 98.60%`, `AR 100.73%`) |
| ↳ *MMLU EN (`2,850` Qs) / Arabic-MMLU (`2,850` Qs)* | `81.96%` / `61.93%` | **`81.44%`** / **`59.47%`** | `99.36%` / `96.03%` (`EN CS 98.78%`, `EN Math 96.36%`) |
| ↳ *INCLUDE-44 AR / AlGhafa MSA / AlGhafa Dialects* | `66.85%` / `76.42%` / `62.00%` | **`67.03%`** / **`79.44%`** / **`64.20%`** | `100.27%` / `103.95%` / `103.55%` |
| **Voice ASR (`google/fleurs` Full `en_us` 647 + `ar_eg` 428)** | Nano `4.66%` EN / `5.05%` AR · 2B `3.64%` / `3.95%` | **Nano `4.64%` EN / `6.69%` AR** · **2B `3.58%` / `5.62%`** | `3.6×` / `3.2×` smaller (`11.2×` / `3.15×` RT) |
| **Voice TTS (`Audar Q8`, 30 EN/Gulf/MSA, Cohere-2B oracle)** | Gulf `0.82%` WER (`0.16%` CER) · EN `2.26%` | **Gulf `1.64%` WER (`0.48%` CER)** · EN `4.51%` *(10/10 exact)* | `45.26 dB` SQNR (`RTF 0.85–0.93`) |
| **Arabic OCR (`Waraqa Turath H=96`, 50 real pages)** | FP32 `0.063%` base CER (`133.2 MB`) | **C11 Q8 `0.069%` base CER (`35.0 MB`)** | **`+0.006 pp` CER**, `3.80×` smaller |
| **Vision `27L` ViT & Image Studio `Ming-0.2-Design`** | BF16 reference (`1.000`, ArcFace `0.9126`) | **ViT `0.99983` cos** · **Ming `0.9691` SSIM (`29.93 dB`), ArcFace `0.9127`** | Native HarfBuzz `F=2` RTL Arabic (`0.0%` CER) |

## Key Capabilities (`v3.0.1`)

- **Bare-Metal 5-Engine Native Stack (`harmony-hexagon-v81` `v3.0.1`):** Ships `10` verified `.so` libraries (`libharmony_engine.so`, `libharmony_image_engine.so`, `libharmony_ocr_engine.so`, `libharmony_reflex_engine.so`, `libharmony_audio_engine.so`, plus `libq4_dsp_skel.so` `v81`/`v79`/`v85` and `libq4_img_skel.so` `v81`/`v79`) and `waraqa_v1_q8.q4ocr` pinned in [`ENGINE_VERSION.json`](ENGINE_VERSION.json). Hardened with `-fstack-protector-strong`, `-D_FORTIFY_SOURCE=2`, baseline `armv8-a` ISA dispatch guards, ASan/UBSan/TSan/CBMC verification, `Harmony V6-B`, `EG-B5` `DFly2` (`Q4DY`) drafter support, `EG-B8` multi-agent `q8_0` GDN `S`-state compaction (`3.76×` smaller inactive slots), `EG-B9` `W=128` rolling FP16 KV tail over `K8V4_G64`, and `EG-B10` dual-anchor GDN.
- **Full-Duplex On-Device Bilingual Voice (Foreground-Only `RECORD_AUDIO` + Hardware AEC):** Speak naturally and interrupt mid-sentence with matched `16 kHz / 16 kHz` shared-session hardware `AcousticEchoCanceler` + `NoiseSuppressor` (`MODE_IN_COMMUNICATION` via normal `MODIFY_AUDIO_SETTINGS`), offline VAD, `Cohere Transcribe 2.0 Nano` (or optional `16 GB` `2B` Pro), and `Audar-TTS-V1-Flash + NeuCodec` (Arabic MSA & dialects + English, 6 built-in synthetic non-real voices). Displays a prominent first-time on-device disclosure before requesting foreground-only `RECORD_AUDIO`, releases `AudioRecord` and unmaps `.q4aud` weights immediately (`0 MB` idle audio RAM) on `ON_STOP`/screen lock/Hang Up, declares **ZERO `FOREGROUND_SERVICE_MICROPHONE`**, and falls back cleanly to zero-permission `RecognizerIntent` if declined.
- **Day-One Arabic OCR & Searchable Arabic PDF Export (`Waraqa v1` + `waraqa#26` + `Turath H=96`):** Built-in bare-metal ARM64 `libharmony_ocr_engine.so` + bundled `waraqa_v1_q8.q4ocr` extracts exact Arabic spelling, tashkeel, and numerals from photos and scanned PDFs (up to 30 pages) with zero extra download, generates searchable invisible-text Arabic PDFs (`waraqa#26`), and pairs with `Waraqa Turath H=96` for classical/heritage Arabic layouts.
- **Bare-Metal Hexagon Image Studio & HarfBuzz `F=2` Arabic Typography:** Orchestrates `Ming-Image-0.2-Design` (`MIT`, `FP8_E4M3`) and optional `Ming-Image-0.2-Design-Layer` RGBA multi-layer packs inside an isolated `:image` subprocess under a single exclusive `HardwareLeaseScheduler` lease, backed by Qwen4 `27L ViT` anatomy/identity/Arabic-script auditing, native HarfBuzz RTL `Fasila Sans` compositing (`F=2`), and CRC32-verified IPTC `trainedAlgorithmicMedia` XMP provenance.
- **Local OpenAI API Hub, `@me` 11-Tool MCP Server, `AppFunctions` & `ROLE_ASSISTANT`:**
  - Dedicated API Hub disabled by default; binds to USB loopback (`127.0.0.1:8080/v1`) or opt-in 128-bit Bearer-authenticated LAN (`0.0.0.0:8080/v1`) with offline QR pairing (zero location permissions).
  - Built-in `@me` local MCP server exposes all **11** local tools (`4` core AI: `harmony_chat`, `harmony_ocr_arabic`, `harmony_generate_image`, `harmony_status`; plus `7` Play-safe explicit-confirmation local phone tools with zero extra permissions: `phone_device_status`, `phone_clipboard_action`, `phone_set_timer_alarm`, `phone_create_note_calendar`, `phone_open_app_or_url`, `phone_share_content`, `phone_ocr_searchable_pdf`) and pairs over LAN/Tailscale with **[`midhatn/harmony_mcp` `v1.2.0`](https://github.com/midhatn/harmony_mcp)** (TLS TOFU `cert_sha256`) for resumable Phone ↔ PC/Mac cross-device workflows.
  - Native Android 16 **`AppFunctions`** and **`ROLE_ASSISTANT`** integration alongside Offline Creative Studio (Slide-to-PPTX, Picture-to-Code), Sandboxed Offline Live Web Preview (`connect-src 'none'`), On-Device LSC `FusedSearch`, bilingual SQLite FTS5 Memory & Rules, Temporary/Incognito Chat, and opt-in SSRF-hardened Web Search / Deep Research.
- **Google Play Compliant by Construction (`PLAY_PERMS = 11`, `FORBIDDEN_PERMS_COUNT = 0`):**
  - Dual flavors: `play` (`com.harmony.qwen4` `.aab` — strictly **11** manifest permissions including foreground-only opt-in `RECORD_AUDIO` + normal `MODIFY_AUDIO_SETTINGS`; uses zero-`CAMERA` Google Play Services Code Scanner `play-services-code-scanner:16.1.0` for optional MCP QR pairing, with zero developer telemetry; **ZERO** `FOREGROUND_SERVICE_MICROPHONE`, `CAMERA`, `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, `MANAGE_EXTERNAL_STORAGE`, `REQUEST_INSTALL_PACKAGES`, `BIND_ACCESSIBILITY_SERVICE`, `SYSTEM_ALERT_WINDOW`, `FOREGROUND_SERVICE_MEDIA_PROJECTION`, `QUERY_ALL_PACKAGES`, or `com.termux.permission.RUN_COMMAND`) and `sideload` (`com.harmony.qwen4.direct` `.apk` — **zero Google Play Services / zero ML Kit / zero Firebase / zero DataTransport modules** + live-wired CUA drivers).
  - Mandatory 16 KB ELF & ZIP alignment (`zipalign -c -P 16 4`), fail-closed `HarmonyBinaryValidator` DCL lock (rejects `\x7fELF`/`.so`/`.dex`/`.jar` in all weight/BYOM slots), on-device `ContentSafetyFilter`, per-output `FlagOutputDialog`, and `617` Play + `623` Sideload JVM unit tests.

## Bring Your Own Model (BYOM — Locked Engine)

Harmony lets you load your own repacked Qwen4 / Image / Audio containers on the **locked, bundled Harmony engine** (native `.so` and Hexagon DSP binaries can never be swapped):

1. Repack your GGUF weights losslessly using [`harmony-hexagon-v81`](https://github.com/midhatn/harmony-hexagon-v81):
   ```bash
   pack_qwen4 --src Qwen4-35B-A3B-GSQ-RCO-IQ2_S-00001-of-00002.gguf --out qwen4_iq2s.q4rm
   pack_engram --src Qwen4-35B-A3B-engram-IQ4_NL.gguf --out engram_iq4nl.q4e --mode iq4nl
   ```
2. Open **Models & Storage -> Custom Model (BYOM)**, pick your `.q4rm` / `.q4e` / `.q4e2` / `.q4img` / `.q4aud` files via Android SAF or HTTPS URL, verify the magic-byte validation badges, and tap **Save & Activate**.

## Build & Test Instructions (JDK 17 or 21 + Android SDK 36)

Binary `.so` and `.q4ocr` blobs are **never committed to git** (`TRACKED_BINARIES = 0`). [`ENGINE_VERSION.json`](ENGINE_VERSION.json) (mirrored in [`app/src/main/assets/ENGINE_VERSION.json`](app/src/main/assets/ENGINE_VERSION.json)) pins exact SHA-256 digests for all `11` staged artifacts from [`harmony-hexagon-v81` `v3.0.1`](https://github.com/midhatn/harmony-hexagon-v81/releases/tag/v3.0.1).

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

## Shared Local OpenAI API (OpenCode, pi, Hermes & Termux)

Start **API Hub** inside Harmony (or tap the **Harmony API** Quick Settings tile), then point any local OpenAI client to `http://127.0.0.1:8080/v1`:

```python
from openai import OpenAI

client = OpenAI(base_url="http://127.0.0.1:8080/v1", api_key="harmony-local")
resp = client.chat.completions.create(
    model="qwen4-35b-a3b",
    messages=[{"role": "user", "content": "Hello from local API Hub!"}],
    extra_body={"reasoning_effort": "medium", "thinking_budget": 1536},
    stream=True,
)
for chunk in resp:
    delta = chunk.choices[0].delta
    if getattr(delta, "content", None):
        print(delta.content, end="", flush=True)
```

## Play Store Compliance & Release Kit (All 9 Docs)

All Google Play Console declarations, policies, and submission artifacts live in [`play-store/`](play-store/):
- [`PLAY_CONSOLE_SUBMISSION_PACKET.md`](play-store/PLAY_CONSOLE_SUBMISSION_PACKET.md) — Master field-to-file index & keystore build commands
- [`STORE_LISTING.md`](play-store/STORE_LISTING.md) — English (`en-US`) & Arabic (`ar`) store copy within strict Play limits
- [`PRIVACY_POLICY.md`](play-store/PRIVACY_POLICY.md) — Canonical public Privacy Policy
- [`DATA_SAFETY_ANSWERS.md`](play-store/DATA_SAFETY_ANSWERS.md) — Exact Play Data Safety questionnaire, permissions & SDK audit
- [`DEVICE_CATALOG_TARGETING.md`](play-store/DEVICE_CATALOG_TARGETING.md) — `RAM >= 12 GB` catalog rules & pre-download compatibility gate
- [`FGS_SPECIAL_USE_DECLARATION.md`](play-store/FGS_SPECIAL_USE_DECLARATION.md) — `specialUse` FGS justification, `UIDT` note & 45–60s demo video script
- [`GENERATIVE_AI_COMPLIANCE.md`](play-store/GENERATIVE_AI_COMPLIANCE.md) — On-device safety filter, Flag & Hide, DCL lock & WebView sandbox
- [`PLAY_REVIEWER_INSTRUCTIONS.md`](play-store/PLAY_REVIEWER_INSTRUCTIONS.md) — Zero-download 30-second reviewer walkthrough
- [`LAUNCH_CHECKLIST.md`](play-store/LAUNCH_CHECKLIST.md) — Closed Testing (`12 testers × 14 days`) to Production checklist

## License

Licensed under the [Apache License, Version 2.0](LICENSE). See [NOTICE](NOTICE) for connected repositories, open-weight model attributions (including MIT and [AudarAI Open License v1.0](app/src/main/assets/licenses/AUDARAI_OPEN_LICENSE_1_0.txt)), and third-party libraries.
