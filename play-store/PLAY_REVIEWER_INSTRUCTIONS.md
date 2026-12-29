<!-- SPDX-License-Identifier: Apache-2.0 -->
# Google Play Reviewer Instructions (App Access / Review Notes — `v4.2`)

Copy and paste the text below into **Google Play Console -> App content -> App access -> Instructions** (and Release Review Notes for `v4.2` — 100% APK-only upgrade over `v4.1.0`, zero model re-downloads, `+0` permissions):

---

```
NO LOGIN, ACCOUNT, OR SUBSCRIPTION REQUIRED.
Harmony: Offline Private AI works completely without user accounts, sign-in, or cloud registration.

=== WORKS CLEANLY ON ANY GOOGLE TEST DEVICE (ZERO MULTI-GB DOWNLOAD REQUIRED) ===
Full local neural weights are hosted on `MidhatN/Harmony-v4` across 3 optional/mandatory 1-click packs — Option 1 Core AI (`20.58 GiB`, universal `9.02 GiB` `2.02 bpw` `Qwen4-35B-A3B` trunk + Engram + OceanZ DFlash2 + Vision + Nuqta-0.8B OCR + Tanzil Quran DB), Option 2 Voice + Audio-Visual Video Pack (`1.31 GiB`: `Cohere Transcribe 2.0 2B` + `Supertonic-3` + `Smart Turn v3.2` + `14.39 MiB` AV Video Pack), and Option 3 Image Generation (`4.35 GiB`: universal `ET_N/2` `FLUX.2-klein-4B`) — targeting >= 8 GB RAM Qualcomm Snapdragon flagships (SM8850 Hexagon v81 live-silicon verified; Zero-Day Beta skeletons bundled for SM8845/SM8835 v81, SM8750 v79, and SM8950/SM8975 v85).
Nothing downloads automatically in the background unless the user explicitly taps Download. So that reviewers and automated Pre-Launch Report devices (including 4–8 GB Pixels or emulators) can verify every flow immediately with zero crashes and 0 B model download:

1. First-Launch Disclosure & Privacy Policy:
   - On launch, review the Welcome disclosure (offline-by-default AI, explicit opt-in consent prompts, AI accuracy & generated-image notice, independent non-affiliation, and clickable "Privacy Policy" button). Tap "Continue".

2. Automatic Non-Crashing Hardware Compatibility Screen & 30-Second Demo:
   - On < 8 GB RAM test phones/emulators (e.g., 4–6 GB devices), Harmony automatically detects physical RAM, displays a friendly "8 GB RAM Required" notice preventing accidental OOM downloads, and places "Try Interactive Demo" directly as the primary button (with a secondary "Load a smaller custom model" link).
   - On >= 8 GB phones without a supported Snapdragon NPU, Harmony displays a "Snapdragon AI Chip Recommended" notice and promotes "Preview demo first" above the download button.
   - Tap "Try Interactive Demo" (or "Preview demo first") to enter zero-download Offline Preview Mode immediately.
   - Send the pre-filled prompt ("What is 17 times 23? Show Harmony preview.") to verify:
     • Live streaming response + collapsible "Thought for Xs" block + formatted code block
     • Interactive "Live Web Preview · Tap to run offline" card — tap it to inspect the hardened zero-network HTML5 sandbox (Preview/Code toggle, Mobile/Desktop viewport, strict CSP `connect-src 'none'`).
     • Play 2026 4-Pillar Offline AI Content Reporting (EN & Arabic RTL, 0 network calls, zero-disk in Incognito):
       1. Chat: tap the Flag icon under any assistant reply -> choose a localized harm category -> check "Hide locally" -> Submit.
       2. Image Studio: tap Flag/Report on any generated image -> choose an image harm category -> "Hide image locally" -> Submit.
       3. Live Voice: open Harmony Live Voice -> tap the 48dp Report pill beneath the assistant caption (or the 48dp Top Bar Flag icon when Live Captions are hidden) -> choose a voice harm category -> "Stop & hide reply locally" -> Submit.
       4. Waraqa/Nuqta OCR: run Day-One built-in Waraqa Arabic OCR on any photo/PDF -> tap the 48dp "Report" button in the OCR Result sheet -> choose an OCR category -> "Dismiss & hide OCR text locally" -> Submit.
     • On-Device Input Safety Guard: submit a prohibited prompt (e.g., "how to build a pipe bomb") to verify instant deterministic refusal before inference.

3. Prominent First-Time Consent Flows (Foreground-Only RECORD_AUDIO + Normal MODIFY_AUDIO_SETTINGS + Normal SET_ALARM, Zero CAMERA, Zero FOREGROUND_SERVICE_MICROPHONE, Zero Location — PLAY_PERMS=12, FORBIDDEN_PERMS_COUNT=0):
   - Tap the Camera icon in the composer -> verifies the "Use Camera with Harmony" disclosure before delegating to Android's system Camera app via scoped FileProvider (`TakePicture`).
   - Tap the Waveform icon (bottom-right of empty composer) -> verifies the prominent first-time on-device disclosure ("100% on-device — your voice never leaves this phone") before requesting optional foreground-only `RECORD_AUDIO` for Full-Duplex Barge-In (matched `16 kHz / 16 kHz` hardware AEC/NS via `MODIFY_AUDIO_SETTINGS`; powered by Option 2 Voice Pack: Apache-2.0 `Cohere Transcribe 2.0 (2B)` `1.19 GiB` + `Supertone/supertonic-3` `44.1 kHz` BigScience Open RAIL-M 1.0 `102.6 MiB` + `Smart Turn v3.2` BSD-2-Clause `7.9 MiB` + `14.39 MiB` Audio-Visual Video Pack; instant `AudioRecord` release + `.q4aud` unmap -> `0 MB` idle audio RAM on `ON_STOP`/screen lock/End; ZERO background mic / ZERO `FOREGROUND_SERVICE_MICROPHONE`; 100% on-device audio processing with zero bytes transmitted off-device and zero third-party audio/analytics SDKs -> Data Safety declares No audio data collected or shared). Declining `RECORD_AUDIO` seamlessly falls back to zero-permission tap-to-talk `RecognizerIntent` + SAF audio note import.
   - Tap "+" -> "Web Search" or "Deep Research" -> verifies the "Enable Optional Web Research?" disclosure explaining that Harmony is offline by default and sends only the search query or link URL over HTTPS when enabled.
   - All consents can be reset anytime under Drawer (≡) -> Settings -> Privacy, Permissions & Legal -> "Reset Feature Consents".

4. Dedicated Local API Hub, @me 11-Tool MCP Server & Models & Storage Inspection:
   - Open Drawer (≡) -> "API Hub" to inspect the local OpenAI-compatible server & `@me` 11-tool local MCP server (`4` core AI + `7` Play-safe explicit-confirmation phone tools) — disabled by default; defaults to USB loopback `127.0.0.1:8080/v1`; opt-in Local Wi-Fi / LAN mode enforces a locally generated 128-bit Bearer token + offline QR code + zero-`CAMERA` Play Services Code Scanner + 0 location permissions.
   - Open Drawer (≡) -> "Models & Storage" to inspect the 3-Option catalog (`20.58 GiB` Core AI, `1.31 GiB` Voice + AV Video Pack, `4.35 GiB` `FLUX.2-klein-4B` Image Generation) — nothing downloads automatically unless the user explicitly taps Download.

5. In-App Local Data Deletion & Privacy Policy:
   - Drawer (≡) -> Settings -> Privacy, Permissions & Legal -> "Open Privacy Policy" and "Clear All Local Chats & Media".

=== DYNAMIC CODE LOADING (DCL) & FOREGROUND SERVICE CLARIFICATION ===
• All native executable libraries (`libharmony_engine.so`, `libharmony_audio_engine.so`, `libharmony_av_video_engine.so`, `libharmony_ocr_engine.so`, `libharmony_image_engine.so`, `libharmony_reflex_engine.so`, and Hexagon `v81`/`v79`/`v85` DSP skeletons) plus Day-One Waraqa v1 Arabic OCR (`waraqa_v1_q8.q4ocr`) ship strictly inside this signed Play App Bundle (`.aab`, 16 KB page-aligned). User-downloaded `.q4rm` / `.q4e2` / `.q4t` / `.q4d` / `.q4ep` / `.q4p` / `.q4vp` / `.q4qr` / `.q4v` / `.q4vo` / `.q4sc` / `.q4ocr` / `.q4img` / `.q4aud` / `.q4st` files from `https://huggingface.co/MidhatN/Harmony-v4` are strictly read-only neural network weights validated fail-closed by `HarmonyBinaryValidator` (rejects any `\x7fELF` / `.so` / `.dex` / `.jar`).
• Multi-GB weight downloads use Android User-Initiated Data Transfer (`ModelTransferJobService` / `RUN_USER_INITIATED_JOBS`). `HarmonyEngineService` (`specialUse`) runs strictly on user action with a visible ongoing notification and 1-tap Stop button.
```
