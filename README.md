<!-- SPDX-License-Identifier: Apache-2.0 -->
# Harmony: Chat with Qwen4 (`harmony-android`)

**100% offline, zero-telemetry Android 16 Jetpack Compose Material 3 app** for running **Qwen4-35B-A3B** directly on Snapdragon flagship Hexagon NPUs (with automatic ARM64 CPU fallback) and serving a shared localhost OpenAI-compatible API (`http://127.0.0.1:8080/v1`) for Hermes APK, Termux, and Python SDK clients.

## Connected Three-Pillar Architecture

```mermaid
flowchart LR
    APP["harmony-android<br/>Jetpack Compose M3 UI<br/>Play .aab + Sideload .apk"]
    ENG["harmony-hexagon-v81<br/>Bare-Metal C11 + Hexagon v81/v79<br/>libharmony_engine.so + DSP skels"]
    HUB["MidhatN/Qwen4-35B-A3B-HexagonV81<br/>Hugging Face Model Hub<br/>FitQ Trunk + Engram + Vision + DFlash2"]

    ENG -->|"ENGINE_VERSION.json<br/>SHA-256 Verified .so Blobs"| APP
    HUB -->|"8-Stream Parallel Range HTTPS<br/>SHA-256 Verified into F2FS"| APP
    APP <-->|"http://127.0.0.1:8080/v1<br/>Isolated :engine Process"| TOOLS["Hermes APK / Termux / Python SDK"]
```

- **Android App Repo:** [`https://github.com/midhatn/harmony-android`](https://github.com/midhatn/harmony-android) (this repo)
- **Bare-Metal Engine Repo:** [`https://github.com/midhatn/harmony-hexagon-v81`](https://github.com/midhatn/harmony-hexagon-v81)
- **Official Model Weights Hub:** [`https://huggingface.co/MidhatN/Qwen4-35B-A3B-HexagonV81`](https://huggingface.co/MidhatN/Qwen4-35B-A3B-HexagonV81)

## Hardware Support Matrix (`>= 12 GB` RAM ONLY)

> **Hard Memory Policy:** On-device 35B NPU execution requires **strictly `>= 12 GB` physical RAM** (`16 GB / 24 GB` recommended for `100%`-RAM trunk, 2-slot in-RAM `Q4PC` LRU, and optional Top-16 MoE; `12 GB` uses Compact Packaging capped `<= 6.5 GiB` `dma40` + UFS streaming). Devices with `< 12 GB` physical RAM (including `8 GB` phones with OEM virtual "RAM Expansion") are gated out from 35B NPU loading — **Preview Demo** and **Custom HTTPS Endpoint** modes remain available on all Android 12–16 devices.

### Tier 1 — Zero-Day Supported Snapdragon SoCs (`0` DSP Changes)

| Tier | Target SoC Family | Exact Silicon SKUs | Hexagon DSP Arch | Status | RAM Guidance |
| :--- | :--- | :--- | :---: | :--- | :--- |
| **Tier 1A (Verified)** | **Snapdragon 8 Elite Gen 5** | `SM8850-AC`, `SM8850-5-AC` *(7C)*, `SM8850-1-AD`, `SM8850-1-AB` *(V-Series)* *(Kaanapali / `sun_v2`)* | **`v81`** (`8×HVX`, `8 MiB` VTCM, `40-bit` VA) | **Live-Silicon Verified** | **`16 / 24 GB` Recommended**; `12 GB` Supported |
| **Tier 1B (Zero-Day Beta)** | **Snapdragon 8 Gen 5** | `SM8845` *(`socModel=97`, Adreno 829)* | **`v81`** (`8×HVX`, `8 MiB` VTCM, `40-bit` VA) | **Zero-Day Beta (`v81`)** | **`16 GB` Recommended**; `12 GB` Supported |
| **Tier 1C (Zero-Day Beta)** | **Snapdragon 8 Elite / Dragonwing Q-8750** | `SM8750-AB`, `SM8750-AC`, `SM8750-3-AB` *(7C)*, `Dragonwing Q-8750` / `Q8` / `CQ8750S` *(Pakala / `sun`)* | **`v79`** (`6×HVX`, `8 MiB` VTCM, `32-bit` VA) | **Zero-Day Beta (`v79`)** | **`16 / 24 GB` Recommended**; `12 GB` Supported |
| **Universal Fallback** | Other ARM64 Android 12–16 devices | Non-Tier-1 / Non-Qualcomm | **ARM64 CPU** | **Supported + Preview Demo** | Physical `MemTotal >= 9.5 GiB` for 35B; Preview Demo / Custom HTTPS on all phones |

### Exhaustive Tier 1 Zero-Day Device Catalog (`129` Verified Models · `155+` SKUs · `23` OEMs · `>= 12 GB` RAM ONLY)

Full per-SKU specs, cooling notes, base-trim warnings, and verified lookalike exclusions live in **[`docs/TIER1_ALL_DEVICES.md`](docs/TIER1_ALL_DEVICES.md)**:

| SoC Family (Hexagon ISA) | Smartphones | Gaming Phones | Foldables & Flips | Tablets | Gaming Handhelds | Dev Kits / SOMs | **Total** | `16/24 GB Rec` | `12 GB Only` |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| **`SM8850` Family** *(8 Elite Gen 5 · `v81` Verified)* | 26 | 10 | 6 | 8 | 0 | 1 | **51** | 47 | 4 |
| **`SM8845`** *(8 Gen 5 · `v81` Zero-Day Beta)* | 9 | 1 | 1 | 4 | 0 | 0 | **15** | 11 | 4 |
| **`SM8750` Family** *(8 Elite / Q8 · `v79` Zero-Day Beta)* | 30 | 11 | 10 | 7 | 3 | 2 | **63** | 58 | 5 |
| **ALL TIER 1 ZERO-DAY TOTAL** | **65** | **22** | **17** | **19** | **3** | **3** | **129** | **116** | **13** |

<details>
<summary><strong>Expand Complete 129-Device Tier 1 Zero-Day Roster (All 6 Form Factors · <code>16/24 GB Rec</code> vs <code>12 GB Only</code>)</strong></summary>

#### Tier 1A — `SM8850` Family (Snapdragon 8 Elite Gen 5 · Hexagon `v81` · 51 Models)
- **Smartphones (26):**
  - *`16 GB / 24 GB` Recommended (24):* **Galaxy S26 Ultra** *(100% Snapdragon worldwide)*, **Xiaomi 17**, **Xiaomi 17 Pro**, **Xiaomi 17 Pro Max**, **Xiaomi 17 Max**, **Xiaomi 17 Ultra**, **Xiaomi 17 Ultra Leica Edition** *(CN)* / **Leica Leitzphone powered by Xiaomi** *(Global)*, **Redmi K90 Pro Max** *(CN)* / **POCO F8 Ultra** *(Global)*, **Redmi K100 Pro Max** *(CN)* / **POCO F9 Ultra** *(Global)*, **Redmi K100 Pro** *(CN)* / **POCO F9 Pro** *(Global, `SM8850-1-AB`)*, **OnePlus 15**, **OnePlus 15T**, **OPPO Find X9 Ultra** *(Ultra only)*, **vivo X300 Ultra** *(Ultra only)*, **Realme GT 8 Pro**, **Honor Magic8**, **Honor Magic8 Pro**, **Honor Magic8 RSR (Porsche Design)** *(24 GB)*, **Honor Magic9**, **Honor Magic9 Pro**, **Honor Robot Phone**, **Nubia Z80 Ultra**, **Nubia NaviX Ultra**, **Sony Xperia 1 VIII**
  - *`12 GB` Only (2):* **Galaxy S26+** *(US/CA/CN/JP Snapdragon only; EU/KR/IN/RoW Exynos 2600 excluded)*, **Galaxy S26** *(US/CA/CN/JP Snapdragon only)*
- **Gaming Phones (10 — all `16 GB / 24 GB` Rec):** **RedMagic 11 Pro (`NX809J`)** *(Live Verified Reference, 24 GB, active fan)*, **RedMagic 11 Pro+** *(incl. Golden Saga 24 GB, active fan)*, **RedMagic 11S Pro** *(24 GB, active fan)*, **RedMagic 11S Pro+** *(24 GB, active fan)*, **iQOO 15**, **iQOO 15 Ultra** *(24 GB, active fan)*, **iQOO Neo 12** *(active fan)*, **Honor Win** *(active fan)*, **OnePlus Ace 7 Pro** *(active fan)*, **OnePlus Ace 7** *(`SM8850-1-AB`, active fan)*
- **Foldables & Flips (6):**
  - *`16 GB` Rec (5):* **Galaxy Z Fold 8** *(100% Snapdragon)*, **Galaxy Z Fold 8 Ultra**, **Samsung W27** *(CN)*, **Honor Magic V6**, **OPPO Find N6** *(`SM8850-5-AC` / `-AC`)*
  - *`12 GB` Only (1):* **Galaxy Z Flip 8** *(US/CA/CN Snapdragon only; RoW/EU/KR/IN Exynos 2600 excluded)*
- **Tablets & Gaming Tablets (8 — exclude any `8 GB` base trim!):**
  - *`16 GB / 24 GB` Rec (7):* **Legion Y700 Gen 5 / Y700 AI** *(CN)* / **Legion Tab Gen 5** *(Global, 24 GB)*, **RedMagic Astra 2** *(Global)* / **Gaming Tablet 5 Pro** *(CN, 24 GB, active fan)*, **Honor MagicPad 3 Pro (13.3")**, **iQOO Pad Pro 8.8** *(active fan; 12/16 GB only)*, **vivo Pad 6 Pro** / **iQOO Pad 6 Pro** *(12/16 GB only)*, **OnePlus Pad 4** *(Global)* / **OnePlus Pad 3 Pro** *(CN; 12/16 GB only)*, **OPPO Pad 5 Pro** *(CN; 12/16 GB only)*
  - *`12 GB` Only (1):* **Honor WIN Pad** *(active fan; 12 GB trim only)*
- **Gaming Handhelds (0):** None commercially shipped on `SM8850` as of Dec 2026 *(see `SM8750` below)*.
- **Dev Kits & SOMs (1 — `24 GB` Rec):** **Qualcomm SM8850 QRD / MTP / HDK**

#### Tier 1B — `SM8845` (Snapdragon 8 Gen 5 · Hexagon `v81` Zero-Day Beta · 15 Models)
- **Smartphones (9):**
  - *`16 GB` Rec (6):* **OnePlus Ace 6T** *(CN)* / **OnePlus 15R** *(Global/IN)*, **iQOO Z11 Turbo** *(CN)* / **iQOO 15R** *(Global/IN)*, **Realme Neo 8**, **Motorola Signature**, **vivo S50 Pro mini** *(CN)* / **vivo X300 FE** *(Global; 12/16 GB only)*, **Honor 700 Pro**
  - *`12 GB` Only (3):* **iQOO Z12 Turbo** *(12 GB only)*, **Motorola Edge Max** *(12 GB only, semi-rugged IP69)*, **vivo X300 E**
- **Gaming Phones (1 — `16 GB` Rec):** **Lenovo Legion Y70 (2026)**
- **Foldables & Flips (1 — `16 GB` Rec):** **Motorola Razr Fold** *(2026)*
- **Tablets (4 — exclude any `8 GB` base trim!):**
  - *`16 GB` Rec (3):* **Honor MagicPad 4**, **Honor MagicPad 3 (12.3" OLED)** *(12/16 GB only)*, **Xiaomi Pad 9 Pro** *(12/16 GB only)*
  - *`12 GB` Only (1):* **OPPO Pad Mini** *(verified `SM8845`; 12 GB trim only)*
- **Gaming Handhelds (0) & Dev Kits (0):** None commercially shipped as of Dec 2026.

#### Tier 1C — `SM8750` Family (Snapdragon 8 Elite & Dragonwing Q-8750/Q8 · Hexagon `v79` Zero-Day Beta · 63 Models)
- **Smartphones (30):**
  - *`16 GB / 24 GB` Rec (26):* **Galaxy S25 Ultra** *(100% Snapdragon worldwide)*, **Xiaomi 15**, **Xiaomi 15 Pro**, **Xiaomi 15 Ultra**, **Redmi K80 Pro** *(CN)* / **POCO F7 Ultra** *(Global)*, **Redmi K90** *(CN)* / **POCO F8 Pro** *(Global)*, **Redmi K90 Ultra**, **Redmi K100** *(Base)*, **OnePlus 13** *(24 GB CN)*, **OnePlus 13T** *(CN)* / **OnePlus 13s** *(IN/Global)*, **OnePlus Ace 5 Pro**, **OnePlus Ace 6**, **OPPO Find X8 Ultra** *(Ultra only)*, **vivo X200 Ultra** *(Ultra only)*, **Realme GT 7 Pro**, **Realme GT 7 Pro Racing Edition**, **Realme GT 8** *(CN)*, **Honor Magic7**, **Honor Magic7 Pro**, **Honor Magic7 RSR (Porsche Design)** *(24 GB)*, **Honor 500 Pro**, **Honor 600 Pro**, **Nubia Z70 Ultra** *(24 GB)*, **Nubia Z70S Ultra** *(24 GB)*, **ASUS Zenfone 12 Ultra**, **VERTU Agent Q**
  - *`12 GB` Only (4):* **Galaxy S25+**, **Galaxy S25**, **Galaxy S25 Edge** *(all 100% Snapdragon worldwide)*, **Sony Xperia 1 VII**
- **Gaming Phones (11 — all `16 GB / 24 GB` Rec):** **RedMagic 10 Pro** *(24 GB, active fan)*, **RedMagic 10 Pro+** *(24 GB, active fan)*, **RedMagic 10S Pro** *(24 GB, active fan)*, **RedMagic 10S Pro+** *(24 GB, active fan)*, **RedMagic 11 Air** *(active fan)*, **ASUS ROG Phone 9**, **ASUS ROG Phone 9 Pro** *(24 GB)*, **iQOO 13**, **iQOO Neo 11**, **Honor GT Pro**, **Honor Win RT** *(active fan)*
- **Foldables & Flips (10):**
  - *`16 GB` Rec (9):* **Galaxy Z Fold 7** *(100% Snapdragon)*, **Samsung W26** *(CN)*, **Galaxy Z TriFold**, **OPPO Find N5** *(`SM8750-3-AB`)*, **Honor Magic V5**, **Xiaomi MIX Flip 2**, **Motorola Razr 60 Ultra** *(Global)* / **Razr Ultra 2025** *(US)*, **Motorola Razr 70 Ultra**, **VERTU Quantum Flip**
  - *`12 GB` Only (1):* **Nubia Fold**
- **Tablets & Gaming Tablets (7 — all `16 GB / 24 GB` Rec; exclude any `8 GB` base trim!):** **RedMagic Astra** *(Global)* / **Gaming Tablet 3 Pro** *(CN, 24 GB, active fan)*, **Lenovo Legion Y700 (Gen 4 / 2025)**, **Lenovo Legion Y900 13" (2026)** *(12/16 GB only)*, **Lenovo Yoga Tab Plus Gen 2 (Late 2026)** *(12/16 GB only)*, **OnePlus Pad 3** *(Global)* / **OnePlus Pad 2 Pro** *(CN; 12/16 GB only)*, **OPPO Pad 4 Pro** *(CN; 12/16 GB only)*, **Xiaomi Pad 8 Pro** *(12/16 GB only)*
- **Android Gaming Handhelds (3 — `Dragonwing Q8` / `SM8750`, active fans; exclude `8 GB` trims & non-Elite G3 Gen 3 models!):** **AYN Odin 3** *(Pro 12 GB / Max 16 GB / Ultra 24 GB)*, **AYN Odin 3 Portal** *(12/16 GB)*, **KONKR Pocket FIT Elite** *(AYANEO, 12/16/24 GB)*
- **Dev Kits & Embedded SOMs (2 — `16 / 24 GB` Rec):** **Qualcomm SM8750 QRD / MTP / HDK** *(24 GB)*, **TurboX C8750 SOM / Dragonwing Q-8750 (`CQ8750S`) Dev Kit** *(Thundercomm, 16 GB)*

</details>

#### Critical Exclusions & Planned / Future Roadmap
- **Excluded Lookalikes (NO Tier 1 NPU Support):** Regional Exynos 2600/2500 (**Galaxy S26/S26+** EU/KR/IN/RoW, **Galaxy Z Flip 8** RoW, ALL **Galaxy Z Flip 7**); Dimensity (**OPPO Find X9/X8** non-Ultra, **vivo X300/X200** non-Ultra, **Galaxy Tab S10/S11**); Xiaomi Xring (**15S Pro**, **MIX Fold 5**); **Snapdragon G3 Gen 3 / G3x Gen 2** handhelds (**AYANEO Pocket S2/S/EVO/DS**, standard non-Elite **KONKR Pocket FIT**, **OneXSugar Sugar 1**); **Galaxy XR** (`XR2+ Gen 2`); all **`8 GB` base trims**; and unverified next-gen `SM8950`/`SM8975` Gen 6 models. On `12 GB` ColorOS / OxygenOS / HyperOS devices, disable OEM virtual "RAM Expansion".
- **Planned / Future Roadmap (NOT Zero-Day Today):** **Tier 2** Snapdragon ports (`Hexagon v75`: Snapdragon 8 Gen 3 `SM8650`, Snapdragon 8s Gen 4 `SM8735`; `Hexagon v73`: Snapdragon 8 Gen 2 `SM8550`, Snapdragon 8s Gen 3 `SM8635`, Snapdragon 7+ Gen 3 `SM7675`, strictly `>= 12 GB` trims only) are planned via future `-mv75` / `-mv73` DSP skeletons and currently fail closed to ARM64 CPU fallback.

## Key Features (`v1.0.0` — Engine `v1.4.0` · Unified Hardware-Lease Scheduler · Bare-Metal Hexagon Image Studio · Arabic RTL Typography · Offline-First Speech Privacy)

- **Engine `v1.4.0` (`8b6c054` · `10/10` Live `SM8850` `0`-ULP Suspend/Resume · `100%` BFCL Tool Calling · `> 4 KiB` Long-Context Fix):** Bundled against [`harmony-hexagon-v81` `v1.4.0`](https://github.com/midhatn/harmony-hexagon-v81/releases/tag/v1.4.0) with all 6 native ARM64 + Hexagon `v81`/`v79` `.so` libraries (`libharmony_engine.so`, `libharmony_image_engine.so`, `libq4_dsp_skel.so` `v81`/`v79`, `libq4_img_skel.so` `v81`/`v79`). Delivers live-silicon verified `10/10` `0`-ULP `harmony_engine_suspend()` / `harmony_engine_resume()` with monotonic `owner_epoch` release proof, `X-Harmony-Dispatch: not-dispatched` `503` receipts, single-lifecycle-controller idle suppression, `100%` BFCL typed tool calling (`6/6`), `<= 64 MiB` / `32K+`-token HTTP POST long-context preservation, plus `v1.3.0`'s `211.87 tok/s` `V5-A` Parallel NPU||Vulkan & `D0.5` Adaptive UFS 4.1 MoE Prefetch.
- **Unified Sequential-Agent Hardware-Lease Scheduler (`HardwareLeaseScheduler`) & Bare-Metal Hexagon Image Studio:** Orchestrates ALL multi-step flows (Chat Image Studio, Web Search, Deep Research, Serial Agent Team, and WhatsApp-shareable Illustrated HTML Artifacts with `<= 450 KiB` inline data URIs) across a single exclusive hardware lease (`:engine` suspend -> `0 B` Incognito flash spill -> `/proc/meminfo` admission -> ephemeral `:image` with `Binder.linkToDeath` PID-exit verification -> `250 ms × 3` VTCM backoff resume). Powered by native Hexagon `v81`/`v79` `FP8_E4M3` HMX + fused `W4_SVD_R128 (A16)` + `SageAttention` v1 + `78×` 2D-tap WanVAE for Play-Store-legal champions **`Ming-Image-0.2-Design`** (`MIT`, `~15.5 GB`, default optional add-on — unchecked by default on First-Launch Onboarding so users can start with `~21 GB` Qwen4 and add anytime!), **`FireRed-Image-Edit-1.1`** (`Apache-2.0`, `+12.6 GB`, `0.95` ArcFace Pro Photo-Edit), and **`FLUX.2-klein-4B`** (`Apache-2.0`, `~7.1 GB` Compact/Fast) + local BYOM `.q4img`.
- **Qwen4 `27L ViT` 5-Finger Anatomy / Identity / Arabic-Script Critic + Native HarfBuzz `Fasila Sans` RTL Compositor:** Automatically audits generated images locally for Play Store safety (`BlockUnsafe` with fail-closed zero-orphan disk purge), 5-finger hand anatomy, real-photo face identity (`>= 0.80`), and character-by-character Arabic script accuracy — invoking a zero-NPU-load native Android HarfBuzz `StaticLayout` (`TextDirectionHeuristics.RTL`) + bundled `Fasila Sans` compositor whenever Arabic lettering is garbled, while embedding CRC32-verified IPTC `trainedAlgorithmicMedia` XMP provenance into every PNG.
- **Offline-First Android Speech Pack Enforcement + Explicit System-Server Fallback Consent (Zero `RECORD_AUDIO` Permission):** Prioritizes Android 13–16 on-device speech recognition packs (`checkRecognitionSupport` + in-place `triggerModelDownload` + OEM Settings fallback cascade + exact BCP-47 region-qualified Arabic/English tags fixing bare `"ar"`), enforces `EXTRA_PREFER_OFFLINE = true` whenever an offline pack is installed, **hard-locks Temporary / Incognito chats strictly offline** (overriding prior normal-chat consent so voice never leaves the device), and requires an explicit two-step opt-in consent dialog before ever routing audio to Android's system speech provider (revocable anytime in **Settings → Privacy**).
- **Universal On-Device File Reader (Zero Storage Permissions · `0` Extra Deps):** Attach or share (`ACTION_SEND`) **PDF** (OS-native Android 12–16 text extraction + Arabic NFKC normalization + automatic **Scanned-Page Qwen4 27L ViT Vision** fallback), **Markdown**, **HTML/HTM**, **Word (`.docx`)**, **Excel (`.xlsx`)**, **PowerPoint (`.pptx`)**, **OpenDocument (`.odt`)**, **EPUB**, **CSV/TSV**, **JSON**, and source code — with strict in-stream ZIP-bomb & XXE guards, bilingual EN+Arabic FTS5 chunk indexing (`SQLite` v5, `100%` `Q4PC` prefix reuse on follow-ups), and strict **RAM-only** isolation in Temporary/Incognito Chat.
- **Claude Artifacts / Gemini Canvas Inline Cards + 1-Tap WhatsApp & Email Share:** Previewable outputs (**HTML**, **SVG**, **sortable CSV Tables**, **Markdown**, **JSON**, and named code files) collapse inside chat bubbles into sleek tappable **Artifact Cards** with 1-tap full-screen/tablet split-pane **Preview**, direct **1-tap Share** (clean standalone `.html`/`.csv`/`.md`/`.svg` files via `FileProvider` for WhatsApp & Gmail), zero-permission **Save** (`CreateDocument`), and hardened offline WebView isolation (HTTP `403` URL perimeter, JS modal loop guards, crash-recovery reload, Incognito zero-disk wipe).
- **On-Device Self-Improving Memory & Rules + Temporary/Incognito Chat:** Bilingual English + Arabic FTS5 RAG memory store (`SQLite` v4, 100% local, zero cloud sync) with instant rule capture, Undo snackbar, Settings management, and 1-tap **Temporary / Incognito Chat** (strict RAM-only isolation with zero SQLite, media-cache, or keyboard learning traces).
- **Pre-Download Hardware Compatibility Gate & Native Android Keyboard UX:** Instant hardware compatibility check before large model downloads, Compose `TextFieldState` chat composer preserving Gboard / Samsung Keyboard / SwiftKey personalized predictions & bilingual EN/AR `hintLocales`, direct Gboard clipboard image paste (`Modifier.contentReceiver`), and automatic `IME_FLAG_NO_PERSONALIZED_LEARNING` isolation in Incognito Chat & Settings API-key fields.
- **Harmony Live Voice & Personalization (Zero Extra Permissions):** Full-screen calm AMOLED hands-free voice chat (**Listening → Thinking → Speaking → auto-loop**) with **sentence-streaming offline TTS** (`~1–1.5 s` first word), 1-tap barge-in interrupt, toggleable live captions (`CC`), polite Android audio ducking, in-call full-res **Camera Snap**, speech-rate control (`0.85×–1.5×`), Claude-style **Response Styles** (*Natural / Concise / Detailed / Teacher / Coder*), ChatGPT-style **Custom Instructions**, Antigravity **`/` Slash Actions** (`/live`, `/snap`, `/search`, `/research`, `/team`, `/compact`, `/website`, `/translate`, `/new`), and subtle smart follow-up pills.
- **Opt-In On-Device Web Search, Deep Research & 100% Offline Serial Agent Team:** Strictly offline by default; toggle **`🌐 Web Search`** or **`🔬 Deep Research`** (zero API keys via DuckDuckGo + Wikipedia + optional custom SearXNG, strict `https://`-only SSRF guard, live collapsible step checklist, swipeable source cards & preview sheet, plus 1-tap **"Read link"** on pasted URLs) or **`🧠 Serial Agent Team`** (`Planner → Builder → Independent Critic` running strictly serially on 1 NPU with sticky `Q4PC` prefix sharing and `+0 B` extra RAM — works 100% offline!).
- **Sandboxed Offline Live Website & SVG Preview ("Claude Artifacts"):** Auto-detects `html`/`svg` and stitches separate `html` + `css` + `js` blocks into a Play-hardened offline sandboxed `WebView` (`allowFileAccess=false`, `blockNetworkLoads=true`, strict `default-src 'none'; connect-src 'none'` CSP, `Preview ↔ Code`, Mobile/Desktop `1024px` toggle, Share `.html`, and 1-tap **"Ask Qwen4 to fix"** on JS errors).
- **144 Hz Performance, SQLite v3 WAL/FTS5 & Lossless In-Place Compaction:** SQLite WAL mode + FTS5 instant full-text search across 10,000+ messages, O(1) incremental message upserts, windowed pagination (`Load earlier messages`), persistent content-addressed disk media + bounded `RGB_565` `LruCache` (zero UI-thread bitmap decodes!) with **Pinch-to-Zoom Lightbox**, lossless in-place conversation compaction with inline divider pill, partial text selection, Pin/Rename/Undo Delete, Fork Chat, and auto-saved drafts.
- **Clean Material 3 Expressive UX & Effortless Full-Res "Snap & Ask" Camera:** Full-bleed chat canvas, minimal 3-item top bar (`Menu | Qwen4 ⌄ Answer Style | New Chat`), 1-tap full-res `FileProvider` `TakePicture` + EXIF auto-rotation (zero `CAMERA` permission, zero `128–256` token pickers!), and progressive disclosure keeping all Wave-12–15 power tools & BYOM neatly inside **Settings → Developer & Engine Tools**.
- **V5-A + V4 Backward-Compatible Model Stack:** Manifest-driven support for next-gen **`Harmony V5-A`** (`Qwen4-35B-A3B-Harmony-V5A_fitq_10g_ac.q4rm`, `swift_attn_overlay_v5a.q4sc`, unified `dflash2_harmony_v5_ac_swift_w4q8.q4d` unlocking Wave-13C Layer-Major Weight-Stationary `FTQ1-t4` dense HMX) while keeping **`V4`** (`151.89 tok/s` `P=2000` Solo NPU, `71×` warm TTFT) 100% supported with fail-closed generation-matched `.q4sc`/`.q4d` pairing and a graceful V4 -> V5-A upgrade banner.
- **First-Class Swift Reasoning Mode (`+0 B` RAM) & Verifiable RSI Presets:** 1-tap optional **Swift-Qwen4** `.q4sc` overlay download & toggle inside the `Qwen4 Think ⌄` menu and Engine Controls, compact **Verifiable RSI** presets (`Standard` / `RSI Check` / `RSI Deep + Logprobs` with `0%` overhead when off), 2-slot in-RAM `Q4PC` LRU with sticky L0 `system`-prompt anchor (`26–71×` faster warm TTFT), `16 GB` Top-16 MoE guard, and structured `v1.1.0` capability diagnostics (`Two-Pass Prefill K2048`, `GDN HMX PP v2`, `Adaptive/Tree DFlash2`, `Fused OP=19`, `V5-A FITQ-t4 HMX`, `Swift Overlay`, `.q4state` v2).
- **Bring Your Own Model (BYOM · Locked Engine):** Load custom repacked Harmony weights (`.q4rm` trunk, `.q4e`/`.q4e2` Engram, `.q4t` tokenizer, optional `.q4d`/`.q4sc`) via Android SAF file picker, readable local path, or direct HTTPS/HF URL with fail-closed magic-byte validation (`Q4RM` / `Q4EN` / `Q4E2` / `Q4TK` / `Q4DF`), smart raw-`GGUF` repack guidance, and strict engine lock (bundled `.so` / Hexagon DSP binaries can never be swapped).

## Bring Your Own Model (BYOM — e.g., GSQ-RCO `IQ2_S` + `IQ4_NL` Engram)

Harmony lets you load your own repacked Qwen4-35B-A3B quantizations on the **locked, bundled Harmony engine** (native `libharmony_engine.so` and Hexagon `libq4_dsp_skel*.so` remain strictly read-only and non-overridable):

1. **Losslessly repack your desktop GGUF weights into Harmony containers** using the tools from [`harmony-hexagon-v81`](https://github.com/midhatn/harmony-hexagon-v81):
   ```bash
   # Trunk (natively preserves GSQ-RCO IQ2_S / IQ3_XXS / Q2_K_XL without requantization!)
   pack_qwen4 --src Qwen4-35B-A3B-GSQ-RCO-IQ2_S-00001-of-00002.gguf --out qwen4_iq2s.q4rm

   # Engram (4 KiB-aligned O_DIRECT IQ4_NL / Q8_0 / BF16 flat-row .q4e)
   pack_engram --src Qwen4-35B-A3B-engram-IQ4_NL.gguf_file --out engram_iq4nl.q4e --mode iq4nl
   ```
2. Open Harmony's **Models** tab -> **Custom Model (BYOM)** -> **Load Custom Model**, pick your `.q4rm` trunk and `.q4e` Engram via Android's file picker or direct HTTPS/HF URL (reusing Harmony's official `tokenizer.q4t` by default), confirm the live validation badges (`✓ Q4RM Trunk`, `✓ Engram: IQ4_NL (.q4e)`), and tap **Save & Activate**.
3. If you accidentally select a raw `.gguf` file, Harmony detects the `GGUF` header immediately without copying gigabytes of data and gives you the copyable 1-line repack commands. Any `.so` / ELF binary is rejected immediately to preserve engine integrity.
- **Zero-Overhead Isolated `:engine` Architecture:** Runs native inference in `:engine` (`specialUse` FGS) with adaptive `1 s` busy / `30 s` idle monitoring, busy-only `PARTIAL_WAKE_LOCK`, and 15-minute idle auto-unload (or persistent mode for Hermes / Termux).
- **Flagship True-AMOLED Chat UX (`0.0%` Decode Overhead):** `#000000` AMOLED dark theme, `40 ms` SSE frame coalescing, zero 120 Hz spinners (draw-phase `500 ms` blink cursor), incremental Markdown renderer with language-tagged 1-tap `Copy Code` blocks, live `Thinking…` drawer auto-collapsing to `Thought for Xs` on the first answer token, `Fast (0) / Think (1536) / Deep (4096)` budgets, and O(1) repetition loop breaker.
- **Persistent On-Device History & Android Integrations:** Zero-bloat `SQLiteOpenHelper` chat history with search, date buckets, `.md` export, `Context Window Meter` (`85%` soft warning + `Summarize & Continue`), `"Ask Harmony"` (`ACTION_PROCESS_TEXT`), Share `text/image/video`, Static App Shortcuts (`New Chat`, `Photo Q&A`, `Toggle Local API`), 1-tap `Pin Quick Settings Tile`, and zero-permission on-device Voice Input (`RecognizerIntent`).
- **21 GB Resilient Downloads:** Android 14–16 `UserInitiatedDataTransferJob` (`UIDT`) primary + API 31–33 `WorkManager` fallback, 8-stream parallel `Range` resume with 32 MiB `.part.meta` checkpoints, pre-download `< 1 s` FastRPC NPU probe, `StorageManager` `+2 GiB` floor, and physical `MemTotal` virtual-RAM guard.
- **Google Play Compliant by Construction:** Dual flavors (`play`: `com.harmony.qwen4` `.aab` with ZERO banned/storage/mic/camera permissions; `sideload`: `com.harmony.qwen4.direct` `.apk`), mandatory 16 KB ELF & ZIP alignment (`zipalign -c -P 16 4`), in-app Generative AI **Flag Output**, and 0-download **Preview Demo** mode.

## 1-Command Build Instructions (JDK 21 + Android SDK 36)

Binary `.so` files are **never committed to git**. Instead, [`ENGINE_VERSION.json`](ENGINE_VERSION.json) pins exact SHA-256 hashes for `v1.4.0` (`libharmony_engine.so`, `libharmony_image_engine.so`, `libq4_dsp_skel.so` `v81`/`v79`, and `libq4_img_skel.so` `v81`/`v79`).

### Mode 1: Fetch Prebuilt Engine Release (No Hexagon SDK / Docker Needed!)

```bash
# Linux / macOS
./build_apk.sh --fetch-engine

# Windows PowerShell
.\build_apk.ps1 -FetchEngine
```

### Mode 2: Build Against a Local `harmony-hexagon-v81` Checkout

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

# Windows PowerShell
.\build_apk.ps1 -CpuUiOnly
```

## Shared Local OpenAI API (Hermes APK & Termux)

Start the engine in Harmony (or tap the **Harmony API** Quick Settings tile), then point any local OpenAI client to `http://127.0.0.1:8080/v1`:

```python
from openai import OpenAI

client = OpenAI(base_url="http://127.0.0.1:8080/v1", api_key="harmony-local")
resp = client.chat.completions.create(
    model="qwen4-35b-a3b",
    messages=[{"role": "user", "content": "Hello from Termux!"}],
    extra_body={"reasoning_effort": "medium", "thinking_budget": 1536},
    stream=True,
)
for chunk in resp:
    delta = chunk.choices[0].delta
    if getattr(delta, "content", None):
        print(delta.content, end="", flush=True)
```

## Play Store Compliance Kit

All Google Play Console declarations and policies live in [`play-store/`](play-store/):
- [`STORE_LISTING.md`](play-store/STORE_LISTING.md)
- [`PRIVACY_POLICY.md`](play-store/PRIVACY_POLICY.md)
- [`DATA_SAFETY_ANSWERS.md`](play-store/DATA_SAFETY_ANSWERS.md)
- [`FGS_SPECIAL_USE_DECLARATION.md`](play-store/FGS_SPECIAL_USE_DECLARATION.md)
- [`GENERATIVE_AI_COMPLIANCE.md`](play-store/GENERATIVE_AI_COMPLIANCE.md)

## License

Licensed under the [Apache License, Version 2.0](LICENSE). See [NOTICE](NOTICE) for connected repositories and third-party attributions.
