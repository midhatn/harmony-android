<!-- SPDX-License-Identifier: Apache-2.0 -->
# Google Play Reviewer Instructions (App Access / Review Notes — `v3.0.0`)

Copy and paste the text below into **Google Play Console -> App content -> App access -> Instructions** (and Release Review Notes for `v3.0.0`, `versionCode = 16`):

---

```
NO LOGIN, ACCOUNT, OR SUBSCRIPTION REQUIRED.
Harmony: Offline Private AI works completely without user accounts, sign-in, or cloud registration.

=== WORKS CLEANLY ON ANY GOOGLE TEST DEVICE (ZERO MULTI-GB DOWNLOAD REQUIRED) ===
Full local All-In-One Day-1 neural weights (~39.4 GiB / 42.3 GB across 14 SHA-256-verified files: Core Qwen4 V6-B Brain 22.0 GiB + Ming-Image-0.2-Design Image Studio 16.1 GiB + Offline Voice Bundle 1.0 GiB + Tier-0 Reflex 0.8B & Waraqa Turath H=96 OCR Pro 0.4 GiB) target >= 12 GB RAM Qualcomm Snapdragon flagships (SM8850 Hexagon v81 live-silicon verified; Zero-Day Beta skeletons bundled for SM8845/SM8835 v81, SM8750 v79, and SM8950/SM8975 v85).
Nothing downloads automatically in the background unless the user explicitly taps Download. So that reviewers and automated Pre-Launch Report devices (including 4–8 GB Pixels or emulators) can verify every flow immediately with zero crashes and 0 B model download:

1. First-Launch Disclosure & Privacy Policy:
   - On launch, review the Welcome disclosure (offline-by-default AI, explicit opt-in consent prompts, AI accuracy & generated-image notice, independent non-affiliation, and clickable "Privacy Policy" button). Tap "Continue".

2. Automatic Non-Crashing Hardware Compatibility Screen & 30-Second Demo:
   - On < 12 GB RAM test phones/emulators (e.g., 8 GB Pixel devices), Harmony automatically detects physical RAM, displays a friendly "12 GB RAM Required" notice preventing accidental ~39.4 GiB OOM downloads, and places "Try Interactive Demo" directly as the primary button (with a secondary "Load a smaller custom model" link).
   - On >= 12 GB phones without a supported Snapdragon NPU, Harmony displays a "CPU-Only Mode (Slower Replies)" notice and promotes "Preview demo first" above the download button.
   - Tap "Try Interactive Demo" (or "Preview demo first") to enter zero-download Offline Preview Mode immediately.
   - Send the pre-filled prompt ("What is 17 times 23? Show Harmony preview.") to verify:
     • Live streaming response + collapsible "Thought for Xs" block + formatted code block
     • Interactive "Live Web Preview · Tap to run offline" card — tap it to inspect the hardened zero-network HTML5 sandbox (Preview/Code toggle, Mobile/Desktop viewport, strict CSP `connect-src 'none'`).
     • In-app AI Safety Flagging: tap the Flag icon under any assistant reply -> choose a harm category -> check "Hide locally" -> Submit.
     • On-Device Input Safety Guard: submit a prohibited prompt (e.g., "how to build a pipe bomb") to verify instant deterministic refusal before inference.

3. Prominent First-Time Consent Flows (Foreground-Only RECORD_AUDIO + Normal MODIFY_AUDIO_SETTINGS, Zero CAMERA, Zero FOREGROUND_SERVICE_MICROPHONE, Zero Location — PLAY_PERMS=11, FORBIDDEN_PERMS_COUNT=0):
   - Tap the Camera icon in the composer -> verifies the "Use Camera with Harmony" disclosure before delegating to Android's system Camera app via scoped FileProvider (`TakePicture`).
   - Tap the Waveform icon (bottom-right of empty composer) -> verifies the prominent first-time on-device disclosure ("100% on-device — your voice never leaves this phone") before requesting optional foreground-only `RECORD_AUDIO` for Full-Duplex Barge-In (matched `16 kHz / 16 kHz` hardware AEC/NS via `MODIFY_AUDIO_SETTINGS`; powered by the 2-file Voice Bundle: Apache-2.0 `Cohere Transcribe 2.0 Nano` `280.6 MiB` or optional `2B Pro` + `Audar-TTS-V1-Flash + NeuCodec` `Q8_0` `752.4 MiB` AudarAI Open License v1.0 / Apache-2.0 with 6 built-in synthetic non-real voices, or compact Apache-2.0/MIT `SILMA TTS v1 + Vocos` `178.1 MiB` fallback; instant `AudioRecord` release + `.q4aud` unmap -> `0 MB` idle audio RAM on `ON_STOP`/screen lock/End; ZERO background mic / ZERO `FOREGROUND_SERVICE_MICROPHONE`; 100% on-device audio processing with zero bytes transmitted off-device and zero third-party audio/analytics SDKs -> Data Safety declares No audio data collected or shared). Declining `RECORD_AUDIO` seamlessly falls back to zero-permission tap-to-talk `RecognizerIntent` + SAF audio note import.
   - Tap "+" -> "Web Search" or "Deep Research" -> verifies the "Enable Optional Web Research?" disclosure explaining that Harmony is offline by default and sends only the search query or link URL over HTTPS when enabled.
   - All consents can be reset anytime under Drawer (≡) -> Settings -> Privacy, Permissions & Legal -> "Reset Feature Consents".

4. Dedicated Local API Hub, @me 11-Tool MCP Server & Models & Storage Inspection:
   - Open Drawer (≡) -> "API Hub" to inspect the local OpenAI-compatible server & `@me` 11-tool local MCP server (`4` core AI + `7` Play-safe explicit-confirmation phone tools) — disabled by default; defaults to USB loopback `127.0.0.1:8080/v1`; opt-in Local Wi-Fi / LAN mode enforces a locally generated 128-bit Bearer token + offline QR code + zero-`CAMERA` Play Services Code Scanner + 0 location permissions.
   - Open Drawer (≡) -> "Models & Storage" to inspect the user-initiated All-In-One Day-1 suite (`~39.4 GiB` / `42.3 GB` Q4 across 14 files, including Core Brain `22.0 GiB`, MIT `Ming-Image-0.2-Design` `FP8_E4M3` `16.1 GiB`, Voice Bundle `1.0 GiB`, and Reflex/OCR Pro `0.4 GiB`) plus on-demand Pro/Fallback packs — nothing downloads automatically unless the user explicitly taps Download.

5. In-App Local Data Deletion & Privacy Policy:
   - Drawer (≡) -> Settings -> Privacy, Permissions & Legal -> "Open Privacy Policy" and "Clear All Local Chats & Media".

=== DYNAMIC CODE LOADING (DCL) & FOREGROUND SERVICE CLARIFICATION ===
• All native executable libraries (`libharmony_engine.so`, `libharmony_audio_engine.so`, `libharmony_ocr_engine.so`, `libharmony_image_engine.so`, `libharmony_reflex_engine.so`, and Hexagon `v81`/`v79`/`v85` DSP skeletons) plus Day-One Waraqa v1 Arabic OCR (`waraqa_v1_q8.q4ocr`) ship strictly inside this signed Play App Bundle (`.aab`, 16 KB page-aligned). User-downloaded `.q4rm` / `.q4e2` / `.q4t` / `.q4d` / `.q4dy` / `.q4v` / `.q4sc` / `.q4rf` / `.q4ocr` / `.q4img` / `.q4aud` files from public Apache-2.0/MIT/AudarAI-Open-v1.0 Hugging Face Hub repositories are strictly read-only neural network weights validated fail-closed by `HarmonyBinaryValidator` (rejects any `\x7fELF` / `.so` / `.dex` / `.jar`).
• Multi-GB weight downloads use Android User-Initiated Data Transfer (`ModelTransferJobService` / `RUN_USER_INITIATED_JOBS`). `HarmonyEngineService` (`specialUse`) runs strictly on user action with a visible ongoing notification and 1-tap Stop button.
```
