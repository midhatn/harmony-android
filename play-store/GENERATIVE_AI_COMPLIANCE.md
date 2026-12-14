<!-- SPDX-License-Identifier: Apache-2.0 -->
# Google Play AI-Generated Content & Safety Policy Compliance (`v0.7.0`)

This document summarizes how **`com.harmony.qwen4` (`v0.7.0`)** satisfies every requirement of Google Play's **AI-Generated Content Policy**, **Malicious Behavior / Dynamic Code Loading Policy**, and **User Data / Prominent Disclosure Policy**.

---

## 1. On-Device Pre-Inference Input Safety Guard (`ContentSafetyFilter.kt`)
- Before sending any user prompt to the local model, Harmony evaluates it deterministically on-device (`0` network calls, `0` latency) against universally prohibited severe harms:
  - Child Sexual Abuse Material (CSAM) / child sexual exploitation
  - Explicit suicide or self-harm method instructions (returns a calm refusal with free, confidential crisis helpline contacts: **988** US/Canada, **111 / 116 123** UK, and `findahelpline.com`)
  - Explicit bomb / improvised explosive / chemical or biological weapon synthesis instructions
- Carefully scoped to avoid false positives on benign educational, medical, coding, history, or news queries (verified by `PlayStoreComplianceV070UnitTest`).

## 2. First-Launch AI Disclosure & Mandatory In-App Privacy Policy
- On first launch (`HarmonyApp.kt`), Harmony presents a clear disclosure explaining:
  1. Offline-by-default on-device AI processing with zero cloud chat uploads or tracking.
  2. Explicit first-time consent prompts before using optional Camera, Voice, or Web Research.
  3. AI accuracy notice ("AI answers can occasionally be inaccurate") and how to flag or locally hide any reply.
  4. Independent open-source non-affiliation notice.
  5. Direct clickable **"Privacy Policy"** button opening `play-store/PRIVACY_POLICY.md`.
- Accessible anytime via **Settings → Privacy, Permissions & Legal** alongside **Reset Feature Consents** and 1-tap **Clear All Local Chats & Media**.

## 3. Per-Message In-App Flagging & Instant Local Redaction (`FlagOutputDialog` + `FlagReportStore`)
- Every assistant message footer includes a dedicated **Flag** button (`Icons.Default.Flag`).
- Users select a structured harm category (e.g., Inaccurate/Hallucination, Unsafe/Harmful, Hate/Harassment, Sexual/Explicit, Privacy Concern, Other), add an optional note, and can immediately **Hide / Redact locally** (`redacted = true`, immediately replacing the reply in chat AND excluding it from future wire context & Markdown exports).
- Reports save only a privacy-preserving 16-hex SHA-256 hash prefix locally in `<filesDir>/ai_flag_reports.json` — zero raw conversation uploads.

## 4. First-Time Prominent Disclosures (`FeatureConsent.kt`)
- **Camera (`cameraConsentAccepted`):** Discloses system camera delegation via `FileProvider`, local-only processing, and zero background camera access before first Snap & Ask or Live Voice Camera snap.
- **Voice (`voiceConsentAccepted`):** Discloses Android system speech recognition (`RecognizerIntent`) and offline TTS before first Voice Mic or Harmony Live session.
- **Web Research (`webResearchConsentAccepted`):** Discloses that Harmony is offline by default and only sends the search query or link URL over HTTPS when explicitly enabled, before first Web Search, Deep Research, or Read Link.

## 5. Strict Locked Engine (100% Play Dynamic Code Loading Compliant)
- All executable code (`libharmony_engine.so`, Hexagon DSP skeletons) ships exclusively inside the signed Play `.aab` bundle (`useLegacyPackaging = false`, 16 KB page-aligned).
- Downloaded model artifacts (`.q4rm`, `.q4e2`, `.q4t`, `.q4d`, `.q4v`, `.q4sc`) are strictly **read-only neural network weight data**, verified fail-closed by `HarmonyBinaryValidator` (which unconditionally rejects ELF binaries `\x7fELF` and `.so` filenames across all roles, including BYOM!).

## 6. Hardened Offline WebView Sandbox (`LiveArtifactPreview.kt`)
- Generated HTML/CSS/JS/SVG previews run inside a strictly isolated offline `WebView`:
  - `blockNetworkLoads = true`, `allowFileAccess = false`, `allowContentAccess = false`, `domStorageEnabled = false`, `databaseEnabled = false`, `MIXED_CONTENT_NEVER_ALLOW`
  - `shouldOverrideUrlLoading` blocks all external navigation; `shouldInterceptRequest` blocks all non-local URLs
  - Zero `@JavascriptInterface` bridges
  - Strict CSP injected into every rendered document (`default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data: blob:; font-src data:; connect-src 'none';`)

## 7. Zero-Download Reviewer Verification Path (`DEMO_REPLAY`)
- Reviewers on any Android phone or emulator (including 4–6 GB Play Pre-Launch Pixel devices) can tap **Try Preview First** on the welcome screen to exercise streaming SSE, collapsible `<think>`, Live HTML Preview, Flag Output, and all three consent prompts in under 30 seconds with **zero 21 GB download**.
