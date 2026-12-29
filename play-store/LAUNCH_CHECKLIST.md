<!-- SPDX-License-Identifier: Apache-2.0 -->
# Google Play Store Launch Checklist & First-Time Personal Account Walkthrough (`v4.2`)

Complete step-by-step guide for publishing **`com.harmony.qwen4` (`v4.2`, 100% APK-only upgrade over `v4.1.0` with zero model re-downloads)** from a newly verified **personal Google Play Developer account** through **Closed Testing (`12 testers x 14 consecutive days`, live on Google Play Closed Testing via `https://groups.google.com/g/harmony-closed-testers`)** to **Production**.

---

## 1. First-Time Personal Account Play Console Walkthrough (Step-by-Step)

### Step A — Create the App in Play Console
1. Sign in to [Google Play Console](https://play.google.com/console) -> click **Create app**.
2. Fill initial app details:
   - **App name:** `Harmony: Offline Private AI` (27 / 30 chars — trademark-safe)
   - **Default language:** `English (United States)` *(add `Arabic (ar)` translation immediately under Store presence -> Main store listing -> Manage translations)*
   - **App or game:** **App** *(never select Game)*
   - **Free or paid:** **Free**
3. Confirm the **Developer Program Policies** and **US export laws** declarations -> click **Create app**.

### Step B — Enable Play App Signing & Generate/Back Up Your Upload Keystore (STRICTLY Outside Git!)
1. In Play Console -> **Test and release -> Setup -> App signing**, verify **Play App Signing** is enabled (mandatory for all new apps — Google manages the final app signing key while you sign uploads with your private **upload key**).
2. Generate your private upload keystore **outside** any Git repository (e.g., in an encrypted local password vault + offline USB backup — **NEVER commit `.jks` files or passwords to Git**):
   ```bash
   keytool -genkeypair -v \
     -keystore harmony-upload-key.jks \
     -alias harmony \
     -keyalg RSA -keysize 4096 -validity 10000
   ```
3. **Immediately back up `harmony-upload-key.jks`, its keystore password, alias (`harmony`), and key password** in at least two secure offline locations (e.g., encrypted password manager + encrypted external drive). Losing the upload key requires a Play Console key-reset request.
4. Build the signed Play App Bundle (`.aab`) and Sideload APK using environment variables or `-P` Gradle properties (never hardcoded in Gradle; `HARMONY_KEYSTORE_PATH` is also accepted as a fallback alias):
   ```powershell
   $env:HARMONY_KEYSTORE_FILE = "<path-to-private-vault>/harmony-upload-key.jks"
   $env:HARMONY_KEYSTORE_PASSWORD = "<keystore-password>"
   $env:HARMONY_KEY_ALIAS = "harmony"
   $env:HARMONY_KEY_PASSWORD = "<key-password>"
   .\gradlew.bat :app:bundlePlayRelease :app:assembleSideloadRelease --no-daemon --max-workers=1
   ```
   Output bundle: `app/build/outputs/bundle/playRelease/app-play-release.aab` (automatically embeds `FULL` `-g1` native debug symbols in `BUNDLE-METADATA/com.android.tools.build.debugsymbols/` alongside standalone `native-debug-symbols.zip`, and `16 KB` page-aligned `arm64-v8a` libraries).

### Step C — Complete All Mandatory Policy Declarations (`Monitor and improve -> Policy and programmes -> App content`)
Complete every section **before** sending your Closed Testing release for review:
- [ ] **Privacy Policy URL:** `https://github.com/midhatn/harmony-android/blob/main/play-store/PRIVACY_POLICY.md` *(open in an incognito browser first to confirm HTTP 200 public access; or use your public GitHub Pages URL hosting the identical file)*.
- [ ] **App Access:** Select **"All functionality is available without special access"** and paste `play-store/PLAY_REVIEWER_INSTRUCTIONS.md` into the review notes.
- [ ] **Ads:** Select **No, my app does not contain ads**.
- [ ] **Content Rating (IARC):** Complete questionnaire truthfully (on-device AI text, vision, and image generator; user-prompted responses; on-device `ContentSafetyFilter` + per-output Flag & Hide locally). Expect **Teen / PEGI 12 / IARC 12+**.
- [ ] **Target Audience & Content:** Select **13–15, 16–17, and 18 and over** (**NEVER select under 13** — avoids Families Policy scope).
- [ ] **News / COVID-19 / Financial / Health / Government Apps:** Select **No** / Not applicable.
- [ ] **Data Safety:** Fill strictly using `play-store/DATA_SAFETY_ANSWERS.md` (**No** developer data collection/sharing; TLS in transit; in-app deletion available; zero-`CAMERA` Play Services Code Scanner disclosed).
- [ ] **Advertising ID:** Select **No** (zero ad or tracking SDKs).
- [ ] **Foreground Service Permissions (`specialUse`):** Paste the exact justification from `play-store/FGS_SPECIAL_USE_DECLARATION.md` and attach the 45–60s continuous screen recording showing **API Hub -> Start Local Engine -> Ongoing Notification -> 1-tap Stop**.
- [ ] **AI-Generated Content Declaration (Play 2026):** Confirm on-device `ContentSafetyFilter`, first-launch disclosure, **4-pillar offline AI reporting & instant local hide (`FlagOutputDialog` across Chat, Image Studio, Live Voice incl. hidden-captions fallback, and Waraqa/Nuqta OCR in EN & Arabic RTL with zero-disk Incognito)**, local-only open-weight downloads, and Privacy Policy link (see `play-store/GENERATIVE_AI_COMPLIANCE.md`).
- [ ] **Device Catalog Targeting (`RAM >= 8 GB`):** Under **Test and release -> Reach and devices -> Device catalog**, exclude `<= 6 GB` RAM devices (`<= 6,144 MB` kernel-reported RAM — so real `8 GB`, `12 GB`, and `16 GB+` phones remain eligible) per `play-store/DEVICE_CATALOG_TARGETING.md`.

### Step D — Complete Main Store Listing (EN + AR) & Visual Assets
- [ ] **English (`en-US`) & Arabic (`ar`) Copy:** Paste Title, Short Description, Full Description, and What's New (`v4.2`) verbatim from `play-store/STORE_LISTING.md`.
- [ ] **App Icon:** `512 x 512 px` 32-bit PNG (max 1 MB).
- [ ] **Feature Graphic:** `1024 x 500 px` PNG or JPEG (max 15 MB).
- [ ] **Phone Screenshots (minimum 2 required by Play; recommended 6–8, 16:9 or 9:16, min 320 px, max 3840 px):**
  1. Clean Chat home screen ("Snap & Ask" + starter grid + Harmony V8 badge)
  2. Streaming reply with collapsible "Thought for Xs" & crisp Markdown
  3. Harmony Image Studio generating/editing an image 100% locally on-device (`FLUX.2-klein-4B` universal `4.35 GiB` `ET_N/2`)
  4. Dedicated API Hub & `@me` 11-tool local MCP server showing USB Loopback / opt-in 128-bit token LAN + offline QR code + agent presets
  5. Sandboxed Offline Live Web Preview running an interactive HTML app (`connect-src 'none'`)
  6. Snap & Ask photo preview / Day-One Waraqa Arabic OCR & Nuqta-0.8B Uthmani Mushaf OCR + 1-tap quick prompts
  7. Harmony Live full-screen offline voice orb with live captions (`Cohere Transcribe 2.0 2B` + `Supertonic-3` `44.1 kHz` + `Smart Turn v3.2` + `14.39 MiB` AV Video Pack, `0 MB` RAM when closed)
  8. Settings showing the 5-Item Consumer Settings, bilingual EN/AR RTL support, and Privacy, Permissions & Legal controls

### Step E — Upload `app-play-release.aab` to **Closed Testing** (NOT Internal Testing!)
> **CRITICAL FOR PERSONAL ACCOUNTS:** Google Play's mandatory tester countdown ONLY counts **Closed Testing** (NOT Internal Testing!). Do not confuse the two tracks.
1. Go to **Test and release -> Testing -> Closed testing** -> click **Manage track** on the default **Alpha / Closed testing** track (or create a closed track).
2. Under **Countries / regions**, select the countries where your testers live (or all supported countries).
3. Under **Releases -> Create new release**, upload `app-play-release.aab` (`v4.2`), paste the `v4.2` What's New notes (EN + AR), click **Next -> Save -> Send changes for review**.
4. Wait for Google Play review of the Closed Testing release (typically 1–3 days for a first-time personal account).

### Step F — Complete the Exact **12 Testers x 14 Consecutive Days** Rule
1. Under **Closed testing -> Testers**, choose **Google Groups** (strongly recommended over static email lists so you can add backup testers smoothly without re-editing lists) and invite **15–20 real testers** — **buffer above 12** so if 2–3 people uninstall or opt out early, the active count never dips below 12 and never resets the 14-day clock!
2. Once the Closed Testing release is approved, copy the **Join on Android** or **Join on the web** opt-in link from Play Console and share it with your testers.
3. Have every tester:
   - Click the opt-in link while signed into their Google account and click **"Become a tester"**,
   - Download & install Harmony from Google Play,
   - Actually open the app, try **Interactive Demo** (or local 35B / Image Studio / Voice / API Hub on `>= 8 GB` Snapdragon flagships), and share real feedback.
4. Keep at least **12 opted-in testers** continuously opted in for **14 consecutive calendar days** (the 14-day clock starts **only after** the 12th tester opts in and the closed release is live). Monitor **Android Vitals** and **Pre-Launch Report** during the 14 days and ship a minor update if testers report any polish issue — shipping updates does **not** reset the 14-day timer!

### Step G — Apply for **Production Access**
1. After Play Console shows **14 days elapsed with >= 12 opted-in testers**, click **Apply for production** on the Dashboard.
2. Answer Play Console's three short Production Access questions honestly and concretely:
   - **About your closed test:** Explain how you recruited 15–20 real Android testers (including both `>= 8 GB` Snapdragon flagship owners and `< 8 GB` demo-mode testers) via your Google Group (`https://groups.google.com/g/harmony-closed-testers`) and tested across 14+ days.
   - **About your app:** Summarize Harmony's privacy-first on-device LLM (`Harmony V8` `2.02 bpw`), local `FLUX.2-klein-4B` Image Studio, Full-Duplex Voice + Audio-Visual Video Pack, Waraqa & Nuqta Arabic OCR, Dedicated API Hub + `@me` MCP server, and clear target audience (privacy-conscious Android flagship users & local AI developers).
   - **About your production readiness:** Cite specific tester feedback acted on, `0` crashes/ANRs in Android Vitals & Pre-Launch Report, verified `16 KB` page alignment, and clean hardware compatibility gating on `<= 6 GB` devices.
3. Once Production Access is approved (typically 2–7 days), promote your verified Closed Testing bundle to **Production** (recommend a staged rollout: `20% -> 50% -> 100%`).

---

## 2. Final Pre-Upload Technical Verification Gate
- [ ] `:app:testPlayDebugUnitTest` & `:app:testSideloadDebugUnitTest` PASS (`0` failures, `0` errors, `0` warnings).
- [ ] `:app:lintVitalPlayRelease` PASS (`0` fatal lint issues).
- [ ] `16 KB` page alignment verified across all native `.so` payloads inside `app-play-release.aab` (`zipalign -c -P 16 4` on extracted APKs / bundletool verification).
- [ ] Merged `playRelease` manifest verified: **`PLAY_PERMS = 12`, `FORBIDDEN_PERMS_COUNT = 0`** (foreground-only runtime opt-in `RECORD_AUDIO` with prominent disclosure + normal zero-prompt `MODIFY_AUDIO_SETTINGS` for hardware AEC + normal zero-prompt `com.android.alarm.permission.SET_ALARM` for user-confirmed Clock intents; ZERO `FOREGROUND_SERVICE_MICROPHONE`, ZERO `CAMERA`, ZERO `ACCESS_FINE_LOCATION`, ZERO `ACCESS_COARSE_LOCATION`, ZERO `MANAGE_EXTERNAL_STORAGE`, ZERO `REQUEST_INSTALL_PACKAGES`, ZERO `RUN_COMMAND`; NO `android:extractNativeLibs="true"`).
- [ ] `HYGIENE_LEAKS = 0`, `TRACKED_BINARIES = 0`, `CRLF = 0`, `100%` Apache-2.0 SPDX headers, `100%` DCO `Signed-off-by`.
