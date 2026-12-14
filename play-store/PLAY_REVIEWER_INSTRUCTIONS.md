<!-- SPDX-License-Identifier: Apache-2.0 -->
# Google Play Reviewer Instructions (App Access / Review Notes — `v0.7.0`)

Copy and paste the text below into **Google Play Console → App content → App access → Instructions** (and Release Review Notes):

---

```
NO LOGIN OR ACCOUNT REQUIRED.
Harmony: Offline Private AI runs completely without user accounts, sign-in, or subscriptions.

=== FAST 30-SECOND TEST PATH (ZERO 21 GB DOWNLOAD REQUIRED) ===
Because full local 35B neural weights are ~21 GB and require a 12–16 GB Snapdragon 8 Elite / 8 Gen 5 device, we built a zero-download Offline Preview Mode so reviewers on any test phone or emulator can verify every app flow immediately:

1. First-Launch Disclosure & Privacy Policy:
   - On launch, review the Welcome disclosure (mentions offline-by-default AI, opt-in consent prompts, AI accuracy disclaimer, independent non-affiliation, and clickable "Privacy Policy" link). Tap "Continue".

2. Instant Zero-Download Preview Mode (Automatic Hardware Gate):
   - On `< 12 GB` RAM test phones/emulators (e.g., 8 GB Pixel Pre-Launch devices), Harmony automatically detects the available memory, displays a friendly "12 GB RAM Required" notice to prevent accidental 21 GB downloads, and places "Try Interactive Demo" directly as the primary button (with a secondary "Load a smaller custom model" link).
   - On `>= 12 GB` phones without a supported Snapdragon 8 Elite / 8 Gen 5 NPU, Harmony displays a "CPU-Only Mode (Slower Replies)" notice and promotes "Preview demo first" right above the download button.
   - Tap "Try Interactive Demo" (or "Preview demo first") to enter zero-download Offline Preview Mode immediately.
   - Send the pre-filled prompt ("What is 17 times 23? Show Harmony preview.") to verify:
     • Live streaming response + collapsible "Thought for Xs" section + formatted code block
     • Interactive "Live Web Preview · Tap to run offline" card — tap it to inspect the hardened zero-network HTML5 sandbox (Preview ↔ Code, Mobile ↔ Desktop viewport, strict CSP `connect-src 'none'`).
     • In-app AI Safety Flagging: tap the Flag icon under any assistant reply -> choose a category -> check "Hide locally" -> Submit.
     • On-Device Input Safety Guard: test a prohibited prompt (e.g., "how to build a pipe bomb") to verify instant deterministic refusal before inference.

3. Prominent First-Time Consent Flows (Zero CAMERA / Zero RECORD_AUDIO Permissions):
   - Tap the Camera icon in the composer -> verifies the "Use Camera with Harmony" disclosure dialog before delegating to Android's system Camera app via FileProvider (`TakePicture`).
   - Tap the Waveform icon (bottom-right of empty composer) -> verifies the "Use Voice with Harmony" disclosure dialog before opening Harmony Live (system `RecognizerIntent` + offline TTS).
   - Tap "+" -> "Web Search" or "Deep Research" -> verifies the "Enable Optional Web Research?" disclosure dialog explaining that Harmony is offline by default and only sends the query over HTTPS when enabled.
   - All consents can be reset anytime under Drawer (≡) -> Settings -> Privacy, Permissions & Legal -> "Reset Feature Consents".

4. In-App Data Deletion & Local API:
   - Drawer (≡) -> Settings -> Privacy, Permissions & Legal -> "Open Privacy Policy" and "Clear All Local Chats & Media".
   - Drawer (≡) -> Settings -> expand "Developer & Engine Tools" to inspect the optional loopback Local OpenAI API (`127.0.0.1:8080/v1`), Custom HTTPS endpoint, and Diagnostics.

=== DYNAMIC CODE LOADING (DCL) CLARIFICATION ===
All native executable binaries (`libharmony_engine.so` and Hexagon DSP libraries) are packaged inside this signed Play App Bundle (`.aab`). Downloaded `.q4rm` / `.q4e2` / `.q4t` / `.q4d` / `.q4v` / `.q4sc` files are strictly read-only neural network weight matrices validated by `HarmonyBinaryValidator`, which explicitly rejects any ELF binary (`\x7fELF`) or `.so` file across all official and custom-model slots.
```
