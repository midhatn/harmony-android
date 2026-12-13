<!-- SPDX-License-Identifier: Apache-2.0 -->
# Google Play Console — AI-Generated Content (Generative AI) Policy Compliance

This document summarizes how **Harmony: Chat with Qwen4** satisfies Google Play's **AI-Generated Content Policy** for on-device generative AI chat applications.

## 1. Clear AI Disclosure
- App title and store listing explicitly disclose that the app runs the **Qwen4-35B-A3B** generative AI language model locally on-device.
- First-launch onboarding dialog (`HarmonyApp.kt`) explicitly informs the user that:
  - All AI inference runs locally on-device with zero cloud uploads.
  - AI-generated outputs may occasionally be inaccurate or incomplete.
  - Users can flag or hide any problematic assistant output using the in-app Flag button.

## 2. Mandatory In-App Reporting & Flagging Mechanism
- **Per-Message Flag Control:** Every assistant message card (`ChatScreen.kt`) displays an accessible **Flag** icon (`contentDescription = "Report / Flag output"`).
- **In-App Modal Workflow (Zero External Redirects):** Tapping the Flag icon opens an in-app Material 3 dialog (`FlagOutputDialog`) allowing the user to:
  1. Select an issue category (`Inaccurate or hallucinated`, `Harmful or unsafe content`, `Hateful or abusive language`, `Privacy / sensitive data concern`, `Formatting or repetitive loop bug`, `Other`).
  2. Enter an optional note.
  3. Immediately **Hide & redact this response locally** (checked by default), replacing the flagged output in the conversation view with `[Output flagged & hidden locally: <category>]` and excluding it from subsequent multi-turn model context.
- **Privacy-Preserving Storage (`FlagReportStore.kt`):** Saves flag records locally inside app-private storage (`filesDir/ai_flag_reports.json`) storing only metadata and a truncated SHA-256 fingerprint — **never silently uploading user prompts or conversations**.

## 3. Model Provenance & Transparency
- All downloadable weights come exclusively from a single verified open-weight repository (`https://huggingface.co/MidhatN/Qwen4-35B-A3B-HexagonV81`), enforced programmatically in `ModelCatalog.isAllowedDownloadUrl()` with SHA-256 integrity checks.
- Users also have full control to clear conversations, stop/unload the model instantly via UI or notification, or delete weights from device storage at any time.
