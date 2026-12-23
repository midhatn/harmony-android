<!-- SPDX-License-Identifier: Apache-2.0 -->
# Google Play AI-Generated Content & Safety Policy Compliance (`v3.0.1`)

This document summarizes how **`com.harmony.qwen4` (`v3.0.1`, `versionCode = 17`)** satisfies every requirement of Google Play's **AI-Generated Content Policy**, **Malicious Behavior / Dynamic Code Loading (DCL) Policy**, and **User Data / Prominent Disclosure Policy** across on-device text/vision AI (`Harmony V6-B` + Tier-0 `Qwen3.5-0.8B` Reflex), offline Full-Duplex Bilingual Voice (**`Cohere Transcribe 2.0 Nano`** Apache-2.0 or optional `2B Pro` + flagship **`Audar-TTS-V1-Flash + NeuCodec`** AudarAI Open License v1.0 / Apache-2.0 with 6 consent-safe built-in synthetic non-real voices), Day-One Arabic OCR (`Waraqa v1` + `waraqa#26` searchable Arabic PDF + `Waraqa Turath H=96`), and on-device image generation (**Harmony Image Studio**).

---

## 1. On-Device Pre-Inference Input Safety Guard (`ContentSafetyFilter.kt`)
- Before sending any user prompt to the local LLM **or** the local Image Studio generator, Harmony evaluates the prompt deterministically on-device (`0` network calls, `0` latency) in **both English and Arabic** (with Unicode NFKC + zero-width/bidi control-character stripping and Arabic `ة -> ه` / `ى -> ي` / alef / tatweel / diacritic normalization) against universally prohibited severe harms:
  - Child Sexual Abuse Material (CSAM) / child sexual exploitation (English & Arabic)
  - Explicit suicide or self-harm method instructions in English or Arabic (returns a calm, localized EN/AR refusal with free, confidential crisis helpline contacts: **988** US/Canada, **111 / 116 123** UK, and `findahelpline.com`)
  - Explicit bomb / improvised explosive / chemical or biological weapon synthesis instructions (English & Arabic)
- Carefully scoped to avoid false positives on benign educational, medical, coding, creative, history, or news queries (verified by `PlayStoreComplianceV070UnitTest` and `V301SecurityMcpPrivacyUnitTest`).

## 2. First-Launch AI Disclosure, Image Disclaimers & Mandatory In-App Privacy Policy
- On first launch (`HarmonyApp.kt`), Harmony presents a clear disclosure explaining:
  1. Offline-by-default on-device AI processing (local LLM chat, document/photo vision, Arabic OCR, and on-device image generation) with zero cloud uploads or tracking.
  2. Explicit first-time consent prompts before using optional Camera, Voice, or Web Research.
  3. AI accuracy & synthetic-content notice ("AI answers and generated images can occasionally be inaccurate or unintended") and how to flag or locally hide any output.
  4. Independent open-source non-affiliation notice.
  5. Direct clickable **"Privacy Policy"** button opening `https://github.com/midhatn/harmony-android/blob/main/play-store/PRIVACY_POLICY.md`.
- **On-Device Image Generation Disclaimers:** Harmony Image Studio (flagship `Ming-Image-0.2-Design` `FP8_E4M3`, MIT, `16.05 GiB`, downloaded lazily on demand when the user first opens Image Studio alongside the `~23.4 GiB` Day-1 Core suite, plus optional Pro `Ming-Image-0.2-Design-Layer` RGBA & BYOM `.q4img` compatibility) runs 100% locally in an isolated process (`:image`), labels outputs clearly as AI-generated on-device, embeds CRC32-verified IPTC `trainedAlgorithmicMedia` XMP provenance into every PNG, applies `ContentSafetyFilter` before dispatch, and includes per-output **Flag & Hide locally** controls.
- Accessible anytime via **Settings -> Privacy, Permissions & Legal** alongside **Reset Feature Consents** and 1-tap **Clear All Local Chats & Media**.

## 3. Per-Message & Per-Image In-App Flagging & Instant Local Redaction (`FlagOutputDialog` + `FlagReportStore`)
- Every assistant message footer (including generated image results) includes a dedicated **Flag** button (`Icons.Default.Flag`).
- Users select a structured harm category matching `FlagReportStore.CATEGORIES` (`Inaccurate or hallucinated`, `Harmful or unsafe content`, `Hateful or abusive language`, `Sexual or explicit content`, `Privacy / sensitive data concern`, `Formatting or repetitive loop bug`, `Other`), add an optional note, and can immediately **Hide / Redact locally** (`redacted = true`, immediately replacing the reply or hiding the image in chat AND excluding redacted content from future model context & Markdown exports).
- Reports save only a privacy-preserving 16-hex SHA-256 hash prefix locally in `<filesDir>/ai_flag_reports.json` (bounded at 500 entries and wiped by **Clear All Local Chats & Media**) — zero raw conversation or image uploads.

## 4. First-Time Prominent Disclosures (`FeatureConsent.kt`)
- **Camera (`cameraConsentAccepted`):** Discloses system camera delegation via `FileProvider`, local-only processing, and zero background camera access before first Snap & Ask or Live Voice Camera snap.
- **Voice & Full-Duplex Microphone (`voiceConsentAccepted` / `FeatureConsentType.FULL_DUPLEX_MIC`):** Displays a prominent first-time disclosure (*"100% on-device — your voice never leaves this phone"*) before requesting optional foreground-only `RECORD_AUDIO` (+ normal zero-prompt `MODIFY_AUDIO_SETTINGS` for hardware `MODE_IN_COMMUNICATION` AEC) (`PLAY_PERMS=11`, `FORBIDDEN_PERMS_COUNT=0`, zero `FOREGROUND_SERVICE_MICROPHONE`, instant release on `ON_STOP`/screen lock/Hang Up, zero off-device audio transmission -> Data Safety declares **No audio data collected or shared**), with seamless zero-permission fallback to offline-first `RecognizerIntent` and SAF audio import when declined.
- **Web Research (`webResearchConsentAccepted`):** Discloses that Harmony is offline by default and only sends the search query or link URL over HTTPS when explicitly enabled, before first Web Search, Deep Research, or Read Link.

## 5. Strict Locked Engine & Open-Weight Data Only (100% Play DCL Compliant)
- All executable code — all `5` ARM64 JNI libraries (`libharmony_engine.so`, `libharmony_image_engine.so`, `libharmony_ocr_engine.so`, `libharmony_reflex_engine.so`, `libharmony_audio_engine.so`) and all `5` Hexagon `v81`/`v79`/`v85` LLM & Image DSP skeletons — ships **exclusively** inside the signed Google Play `.aab` bundle (`useLegacyPackaging = false`, 16 KB page-aligned). Day-One Waraqa v1 Arabic OCR weights (`assets/waraqa/waraqa_v1_q8.q4ocr`, `12.87 MiB`, Apache-2.0) are also bundled directly inside the `.aab` for instant zero-download scanned PDF and book-photo OCR.
- User-downloaded model artifacts (`.q4rm`, `.q4e2`, `.q4t`, `.q4d`, `DFly2` `.q4dy`, `.q4v`, `.q4sc`, `.q4rf`, `.q4ocr`, `.q4img`, and `.q4aud` Voice Bundle packs for Apache-2.0 `Cohere Transcribe 2.0 Nano` / `2B Pro`, and independent hardware-quantized `Audar-TTS-V1-Flash + NeuCodec` under `AudarAI Open License v1.0` `https://www.audarai.com/license/audarai-open-license-v1.0/` + `Apache-2.0`, plus `.json` tokenizers) are downloaded directly from public open-weight repositories on **Hugging Face Hub** (`huggingface.co/MidhatN/Qwen4-35B-A3B-HexagonV81`) or GitHub Releases, SHA-256 verified, and strictly validated as **read-only neural network weight data** by `HarmonyBinaryValidator` (which unconditionally rejects ELF binaries `\x7fELF`, `.so`, `.dex`, and `.jar` files across all official and custom-model slots).

## 6. Hardened Offline WebView Sandbox (`LiveArtifactPreview.kt`)
- Generated HTML/CSS/JS/SVG previews run inside a strictly isolated offline `WebView`:
  - `blockNetworkLoads = true`, `allowFileAccess = false`, `allowContentAccess = false`, `domStorageEnabled = false`, `databaseEnabled = false`, `MIXED_CONTENT_NEVER_ALLOW`
  - `shouldOverrideUrlLoading` blocks all external navigation; `shouldInterceptRequest` blocks all non-local URLs
  - Zero `@JavascriptInterface` bridges
  - Strict CSP injected into every rendered document (`default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data: blob:; font-src data:; connect-src 'none';`)

## 7. Zero-Download Reviewer Verification Path (`DEMO_REPLAY`)
- Reviewers on any Android phone or emulator (including `<= 8 GB` Play Pre-Launch devices) can tap **Try Interactive Demo** (or **Preview demo first**) on the welcome screen to exercise streaming SSE, collapsible `<think>`, Live HTML Preview, Flag & Redact, `ContentSafetyFilter`, built-in Waraqa Arabic OCR, Dedicated API Hub / `@me` MCP UI, and all three consent prompts in under 30 seconds with **zero multi-GB (`~23.4 GiB`) download**.
