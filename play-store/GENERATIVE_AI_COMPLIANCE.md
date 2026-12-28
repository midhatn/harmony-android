<!-- SPDX-License-Identifier: Apache-2.0 -->
# Google Play AI-Generated Content & Safety Policy Compliance (`v4.1.0`)

This document summarizes how **`com.harmony.qwen4` (`v4.1.0`, `versionCode = 20`)** satisfies every requirement of Google Play's **AI-Generated Content Policy**, **Malicious Behavior / Dynamic Code Loading (DCL) Policy**, and **User Data / Prominent Disclosure Policy** across all three 1-click model packs hosted on **`huggingface.co/MidhatN/Harmony-v4`**:
1. **Option 1 — Harmony V8 Core (Mandatory, `>= 8 GB` RAM, 1-click, `20.58 GiB` / `22,100,463,420 B`):** Universal `2.02 bpw` `s_row-180` `Qwen4-35B-A3B` trunk (`9.02 GiB`) + Engram + OceanZ GU64 `DFlash2` + canonical `W2` LM-head + `.q4ep`/`.q4p`/ACE-GSP sidecars + `27L` Vision + `Nuqta-Arabic-OCR-0.8B` (`Q4VO`, Apache-2.0) + `Tanzil Uthmani` Quran verification (`HQUR`, CC BY 3.0) + warmseed (`Q4WS`) + tokenizer (`Q4T`) + Uthmani FR-Spec vocab permutation (`Q4VP`).
2. **Option 2 — Voice Pack (Optional, 1-click, `1.31 GiB` / `1,410,759,168 B`):** `Cohere Transcribe 2.0 (2B)` `uniform_q4_decq8` ASR (Apache-2.0) + `Supertone/supertonic-3` 44.1 kHz TTS (BigScience Open RAIL-M 1.0 with bundled verbatim Attachment A) + `pipecat-ai/smart-turn-v3` semantic turn detector (`Q4ST`, BSD-2-Clause) + `14.39 MiB` Pure-C11 Audio-Visual Video Pack (`ced_tiny`, `campp`, `yunet`, `lrasd`, Apache-2.0/MIT).
3. **Option 3 — Image Generation Pack (Optional, `>= 8 GB` RAM, 1-click, `4.35 GiB` / `4,668,816,318 B`):** Universal `8 GB / 16 GB` `ET_N/2` `FLUX.2-klein-4B` DiT (4-step, Apache-2.0) + `Qwen3-4B` `Q8_G64`-embed Text Encoder (Apache-2.0) + `FLUX.2 VAE` BF16 OpenCL-BN32 + tokenizer.

---

## 1. On-Device Pre-Inference Input Safety Guard (`ContentSafetyFilter.kt`)
- Before sending any user prompt to the local LLM **or** the local Image Studio generator, Harmony evaluates the prompt deterministically on-device (`0` network calls, `0` latency) in **both English and Arabic** (with Unicode NFKC + zero-width/bidi control-character stripping and Arabic `ة -> ه` / `ى -> ي` / alef / tatweel / diacritic normalization) against universally prohibited severe harms:
  - Child Sexual Abuse Material (CSAM) / child sexual exploitation (English & Arabic)
  - Explicit suicide or self-harm method instructions in English or Arabic (returns a calm, localized EN/AR refusal with free, confidential crisis helpline contacts: **988** US/Canada, **111 / 116 123** UK, and `findahelpline.com`)
  - Explicit bomb / improvised explosive / chemical or biological weapon synthesis instructions (English & Arabic)
- Carefully scoped to avoid false positives on benign educational, medical, coding, creative, history, or news queries (verified by `PlayStoreComplianceV070UnitTest` and `V301SecurityMcpPrivacyUnitTest`).

## 2. First-Launch AI Disclosure, Image Disclaimers & Mandatory In-App Privacy Policy
- On first launch (`HarmonyApp.kt`), Harmony presents a clear disclosure explaining:
  1. Offline-by-default on-device AI processing (local LLM chat, document/photo vision, Arabic & Mushaf OCR, Full-Duplex Voice, and on-device image generation) with zero cloud uploads or tracking.
  2. Explicit first-time consent prompts before using optional Camera, Voice, or Web Research.
  3. AI accuracy & synthetic-content notice ("AI answers and generated images can occasionally be inaccurate or unintended") and how to flag or locally hide any output.
  4. Independent open-source non-affiliation notice (including verbatim BigScience Open RAIL-M 1.0 Attachment A license viewer in-app).
  5. Direct clickable **"Privacy Policy"** button opening `https://github.com/midhatn/harmony-android/blob/main/play-store/PRIVACY_POLICY.md`.
- **On-Device Image Generation Disclaimers:** Harmony Image Studio (flagship universal `ET_N/2` `FLUX.2-klein-4B`, Apache-2.0, `4.35 GiB` / `4,668,816,318 B`, downloaded strictly on demand on `>= 8 GB` RAM phones via Path-A-strict UFS streaming) runs 100% locally in an isolated process (`:image`), labels outputs clearly as AI-generated on-device, embeds CRC32-verified IPTC `trainedAlgorithmicMedia` XMP provenance into every PNG, applies `ContentSafetyFilter` before dispatch, and includes per-output **Flag & Hide locally** controls.
- Accessible anytime via **Settings -> Privacy, Permissions & Legal** alongside **Reset Feature Consents** and 1-tap **Clear All Local Chats & Media**.

## 3. Per-Message & Per-Image In-App Flagging & Instant Local Redaction (`FlagOutputDialog` + `FlagReportStore`)
- Every assistant message footer (including generated image results) includes a dedicated **Flag** button (`Icons.Default.Flag`).
- Users select a structured harm category matching `FlagReportStore.CATEGORIES` (`Inaccurate or hallucinated`, `Harmful or unsafe content`, `Hateful or abusive language`, `Sexual or explicit content`, `Privacy / sensitive data concern`, `Formatting or repetitive loop bug`, `Other`), add an optional note, and can immediately **Hide / Redact locally** (`redacted = true`, immediately replacing the reply or hiding the image in chat AND excluding redacted content from future model context & Markdown exports).
- Reports save only a privacy-preserving 16-hex SHA-256 hash prefix locally in `<filesDir>/ai_flag_reports.json` (bounded at 500 entries and wiped by **Clear All Local Chats & Media**) — zero raw conversation or image uploads.

## 4. First-Time Prominent Disclosures (`FeatureConsent.kt`)
- **Camera (`cameraConsentAccepted`):** Discloses system camera delegation via `FileProvider`, local-only processing, and zero background camera access before first Snap & Ask or Live Voice Camera snap.
- **Voice & Full-Duplex Microphone (`voiceConsentAccepted` / `FeatureConsentType.FULL_DUPLEX_MIC`):** Displays a prominent first-time disclosure (*"100% on-device — your voice never leaves this phone"*) before requesting optional foreground-only `RECORD_AUDIO` (+ normal zero-prompt `MODIFY_AUDIO_SETTINGS` for hardware `MODE_IN_COMMUNICATION` AEC) (`PLAY_PERMS=12`, `FORBIDDEN_PERMS_COUNT=0`, zero `FOREGROUND_SERVICE_MICROPHONE`, instant release on `ON_STOP`/screen lock/Hang Up, zero off-device audio transmission -> Data Safety declares **No audio data collected or shared**), with seamless zero-permission fallback to offline-first `RecognizerIntent` and SAF audio import when declined.
- **Web Research (`webResearchConsentAccepted`):** Discloses that Harmony is offline by default and only sends the search query or link URL over HTTPS when explicitly enabled, before first Web Search, Deep Research, or Read Link.

## 5. Strict Locked Engine & Open-Weight Data Only (100% Play DCL Compliant)
- All executable code — all `6` ARM64 JNI libraries (`libharmony_engine.so`, `libharmony_image_engine.so`, `libharmony_ocr_engine.so`, `libharmony_reflex_engine.so`, `libharmony_audio_engine.so`, `libharmony_av_video_engine.so`) and all `6` Hexagon `v81`/`v79`/`v85` LLM & Image DSP skeletons (pinned to `harmony-hexagon-v81` `v4.1.0`, commit `ce2d073deafc`) — ships **exclusively** inside the signed Google Play `.aab` bundle (`useLegacyPackaging = false`, 16 KB page-aligned). Day-One Waraqa v1 Arabic OCR weights (`assets/waraqa/waraqa_v1_q8.q4ocr`, `12.87 MiB`, Apache-2.0) are also bundled directly inside the `.aab` for instant zero-download scanned PDF and book-photo OCR.
- User-downloaded model artifacts (`.q4rm`, `.q4e2`, `.q4t`, `.q4d`, `.q4v`, `.q4vo`, `.q4qr`, `ple_warmseed_*.bin` / `Q4WS`, `.q4vp`, `.q4img` + `.q4img.json`, `.q4aud`, `.q4st`, and `.json` tokenizers, plus legacy BYOM `.q4dy`/`.q4sc`/`.q4rf`/`.q4ocr`) are downloaded directly from **`https://huggingface.co/MidhatN/Harmony-v4`**, SHA-256 verified, and strictly validated as **read-only neural network weight / verification data** by `HarmonyBinaryValidator` (which unconditionally rejects ELF binaries `\x7fELF`, `.so`, `.dex`, and `.jar` files across all official and custom-model slots).

## 6. Hardened Offline WebView Sandbox (`LiveArtifactPreview.kt`)
- Generated HTML/CSS/JS/SVG previews run inside a strictly isolated offline `WebView`:
  - `blockNetworkLoads = true`, `allowFileAccess = false`, `allowContentAccess = false`, `domStorageEnabled = false`, `databaseEnabled = false`, `MIXED_CONTENT_NEVER_ALLOW`
  - `shouldOverrideUrlLoading` blocks all external navigation; `shouldInterceptRequest` blocks all non-local URLs
  - Zero `@JavascriptInterface` bridges
  - Strict CSP injected into every rendered document (`default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data: blob:; font-src data:; connect-src 'none';`)

## 7. Zero-Download Reviewer Verification Path (`DEMO_REPLAY`)
- Reviewers on any Android phone or emulator (including `<= 8 GB` Play Pre-Launch devices) can tap **Try Interactive Demo** (or **Preview demo first**) on the welcome screen to exercise streaming SSE, collapsible `<think>`, Live HTML Preview, Flag & Redact, `ContentSafetyFilter`, built-in Waraqa Arabic OCR, Dedicated API Hub / `@me` MCP UI, and all three consent prompts in under 30 seconds with **zero multi-GB model download**.
