<!-- SPDX-License-Identifier: Apache-2.0 -->
# Google Play Store Launch Checklist — Harmony: Offline Private AI (`v0.7.0`)

Step-by-step release checklist for publishing **`com.harmony.qwen4`** (`versionCode = 7`, `versionName = "0.7.0"`) cleanly on Google Play with zero policy surprises.

---

## 1. Upload Keystore & Play App Signing (Keep STRICTLY Outside Git!)
1. In Google Play Console, enable **Play App Signing** (mandatory for all new apps).
2. Generate your private upload keystore **outside** any Git repository (e.g., in an encrypted local vault or backup drive — **NEVER commit `.jks` or passwords to Git**):
   ```bash
   keytool -genkeypair -v \
     -keystore harmony-upload-key.jks \
     -alias harmony \
     -keyalg RSA -keysize 4096 -validity 10000
   ```
3. Build the signed Play App Bundle (`.aab`) using environment variables (never hardcoded):
   ```powershell
   $env:HARMONY_KEYSTORE_PATH = "<path-to-private-vault>/harmony-upload-key.jks"
   $env:HARMONY_KEYSTORE_PASSWORD = "<keystore-password>"
   $env:HARMONY_KEY_ALIAS = "harmony"
   $env:HARMONY_KEY_PASSWORD = "<key-password>"
   .\gradlew.bat :app:bundlePlayRelease --no-daemon
   ```
4. Verify native debug symbols (`debugSymbolLevel = "SYMBOL_TABLE"`) are automatically packaged inside `app/build/outputs/bundle/playRelease/app-play-release.aab` (`BUNDLE-METADATA/com.android.tools.build.debugsymbols/`), and verify 16 KB ELF/ZIP alignment passes cleanly.

---

## 2. Mandatory Play Console Policy Declarations
Complete every item under **App content** before submitting:

- [ ] **Privacy Policy URL:** Set to `https://github.com/midhatn/harmony-android/blob/main/play-store/PRIVACY_POLICY.md` (must return HTTP 200 publicly).
- [ ] **App Access:** Select **"All functionality is available without special access"** and paste `play-store/PLAY_REVIEWER_INSTRUCTIONS.md` into review notes.
- [ ] **Ads:** Select **No, my app does not contain ads**.
- [ ] **Content Rating (IARC):** Complete questionnaire accurately (AI text/image assistant, user-prompted open-ended responses, on-device safety filter + per-message Flag & Redact). Expect **Teen / PEGI 12 / IARC 12+**.
- [ ] **Target Audience & Content:** Select **13–15, 16–17, and 18 and over** (**NEVER select under 13** — avoids Families Policy scope).
- [ ] **Data Safety:** Fill using `play-store/DATA_SAFETY_ANSWERS.md`.
- [ ] **Foreground Service Permissions (`specialUse`):** Paste justification from `play-store/FGS_SPECIAL_USE_DECLARATION.md` and upload the 45–60s screen recording showing Drawer → Settings → Developer & Engine Tools → Start Local API → Ongoing Notification → 1-tap Stop.
- [ ] **Advertising ID:** Select **No** (zero ad/tracking SDKs).
- [ ] **AI-Generated Content Declaration:** Confirm on-device safety guard (`ContentSafetyFilter`), first-launch disclosure, in-app Flag & local redaction (`FlagOutputDialog`), and Privacy Policy link (see `play-store/GENERATIVE_AI_COMPLIANCE.md`).
- [ ] **Device Catalog Targeting (`RAM >= 12 GB`):** Under **Reach and devices -> Device catalog**, exclude `< 12 GB` RAM devices (`< 12,288 MB`) following `play-store/DEVICE_CATALOG_TARGETING.md`. Verify in-app pre-download hardware gate (`HardwareCompatibility`) gracefully routes `< 12 GB` test/Pre-Launch devices to **Try Interactive Demo** (zero dead ends) and shows the **CPU-Only Mode** confirmation dialog on `>= 12 GB` non-Tier-1 SoCs.

---

## 3. Store Listing Assets
- [ ] **App Title:** `Harmony: Offline Private AI` (27 chars — trademark-safe, zero third-party brand in title).
- [ ] **Short Description (79 chars)** & **Full Description:** Copy from `play-store/STORE_LISTING.md` (includes independent non-affiliation notice at the top).
- [ ] **App Icon:** `512 × 512 px` PNG (32-bit, no alpha transparency issues).
- [ ] **Feature Graphic:** `1024 × 500 px` PNG/JPEG.
- [ ] **Phone Screenshots (minimum 4, recommended 6–8):**
  1. Clean empty Chat screen ("Snap & Ask" + 2×2 starter grid)
  2. Snap & Ask photo preview with 1-tap quick chips ("What is this?", "Read & translate", "Explain")
  3. Streaming reply with collapsible "Thought for Xs" & crisp Markdown
  4. Harmony Live full-screen offline voice orb with live captions
  5. Sandboxed Live Web Preview running an interactive HTML widget offline
  6. Opt-in Web Search / Deep Research with collapsible steps & clickable Source cards
  7. Settings showing Personalize Harmony + Privacy, Permissions & Legal controls

---

## 4. Personal Developer Account — Mandatory Closed Testing Rule
For personal Play Console accounts created after November 2023:
- [ ] Upload `app-play-release.aab` (`v0.7.0`, `versionCode = 7`) to the **Closed Testing** track first.
- [ ] Recruit **at least 12 opted-in testers** who remain opted in continuously for **at least 14 consecutive days**.
- [ ] Collect feedback, verify zero crashes/ANRs in Android Vitals & Play Pre-Launch Report (confirming Pre-Launch Pixel devices pass cleanly via zero-download Preview Mode and RAM preflight guard!).
- [ ] Apply for **Production Access** once the 14-day / 12-tester requirement completes.

---

## 5. Final Pre-Upload Technical Verification
- [ ] All unit tests PASS (`:app:testPlayDebugUnitTest` & `:app:testSideloadDebugUnitTest` — `0` failures, `0` warnings).
- [ ] `zipalign -c -P 16 4` PASS on APKs; 16 KB page-alignment verified on all native `.so` payloads.
- [ ] Merged `playRelease` manifest verified: **ZERO `CAMERA`**, **ZERO `RECORD_AUDIO`**, **ZERO `MANAGE_EXTERNAL_STORAGE`**, **ZERO `REQUEST_INSTALL_PACKAGES`**, **ZERO `RUN_COMMAND`**, **NO `android:extractNativeLibs`**.
- [ ] `HYGIENE_LEAKS=0`, `TRACKED_BINARIES=0`, `CRLF=0`, `100%` SPDX headers, `100%` DCO `Signed-off-by`.
