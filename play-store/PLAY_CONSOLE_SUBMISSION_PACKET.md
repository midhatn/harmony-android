<!-- SPDX-License-Identifier: Apache-2.0 -->
# Google Play Console Submission Packet — Harmony: Offline Private AI (`v4.2`)

Single master index for uploading **`com.harmony.qwen4`** (`v4.2`, 100% APK-only upgrade over `v4.1.0` with zero model weight re-downloads, `minSdk = 31`, `targetSdk = 36`, `arm64-v8a` only, `16 KB` page-aligned) to **Google Play Console** from a personal developer account (**Closed Testing -> 12 testers x 14 days -> Production**).

---

## 1. Play Console Field-to-File Copy-Paste Index

| Play Console Section | Exact Field / Setting | Source File & Summary |
| :--- | :--- | :--- |
| **App details** | App name / Package / Category / Pricing | `Harmony: Offline Private AI` · `com.harmony.qwen4` · App (not Game) · Productivity / Tools · Free |
| **Main store listing (`en-US`)** | Title (`<= 30`), Short (`<= 80`), Full (`<= 4,000`), Release Notes (`<= 500`) | [`STORE_LISTING.md`](STORE_LISTING.md) — English section (`20.58 GiB` Core + `1.31 GiB` Voice & AV Video + `4.35 GiB` `FLUX.2` Image Generation, `harmony_mcp`, `@me` 11 tools) |
| **Main store listing (`ar`)** | Title (`<= 30`), Short (`<= 80`), Full (`<= 4,000`), Release Notes (`<= 500`) | [`STORE_LISTING.md`](STORE_LISTING.md) — Arabic (`ar`) section |
| **App content -> Privacy policy** | Live public HTTPS URL (HTTP 200) | `https://github.com/midhatn/harmony-android/blob/main/play-store/PRIVACY_POLICY.md` (source: [`PRIVACY_POLICY.md`](PRIVACY_POLICY.md)) |
| **App content -> Data safety** | Collection, TLS in transit, In-app deletion, Permissions & SDK audit | [`DATA_SAFETY_ANSWERS.md`](DATA_SAFETY_ANSWERS.md) — **No** developer data collection/sharing, TLS in transit, 1-tap local wipe, zero-`CAMERA` Play Services Code Scanner disclosed |
| **App content -> App access** | Login status + Reviewer test guide | **No login required** + paste [`PLAY_REVIEWER_INSTRUCTIONS.md`](PLAY_REVIEWER_INSTRUCTIONS.md) (`0 B` download in Demo mode) |
| **App content -> Ads & Advertising ID** | Contains ads / Uses AD_ID | **No** ads · **No** Advertising ID (`0` ad/analytics SDKs) |
| **App content -> Target audience & IARC** | Age groups & Content rating | **13–15, 16–17, 18+** (never under 13) · Expected **IARC 12+ / Teen / PEGI 12** |
| **App content -> AI-generated content** | On-device safety filter, 4-pillar offline Flag & Hide (Chat/Image/Voice/OCR), Image disclaimers, DCL | [`GENERATIVE_AI_COMPLIANCE.md`](GENERATIVE_AI_COMPLIANCE.md) — `ContentSafetyFilter`, 4-pillar EN/AR `FlagOutputDialog` (zero-disk Incognito), all `6` JNI + `6` DSP locked `.so`s, read-only open weights only |
| **App content -> Foreground service (`specialUse`)** | Justification + 45–60s demo video script | [`FGS_SPECIAL_USE_DECLARATION.md`](FGS_SPECIAL_USE_DECLARATION.md) — `HarmonyEngineService` (`specialUse`) + `ModelTransferJobService` (`UIDT` for `20.58 GiB` Core + `1.31 GiB` Voice+AV + `4.35 GiB` `FLUX.2`, not `dataSync` FGS) |
| **Reach and devices -> Device catalog** | Exclude `<= 6 GB` tier (`<= 6,144 MB` kernel RAM) + Tier-1 SoC guidance | [`DEVICE_CATALOG_TARGETING.md`](DEVICE_CATALOG_TARGETING.md) — Exclude `<= 6,144 MB` kernel RAM so real `8 GB+` / `12 GB` / `16 GB` phones remain eligible (`9,152` supported models); `SM8850 (v81)` Verified + Zero-Day Beta `SM8845`/`SM8835 (v81)`, `SM8750 (v79)`, `SM8950`/`SM8975 (v85)` |
| **Closed Testing -> Production** | First-time personal account walkthrough (`12 testers x 14 days`) | [`LAUNCH_CHECKLIST.md`](LAUNCH_CHECKLIST.md) — Upload to **Closed Testing** (NOT Internal Testing!), invite **15–20 testers via Google Group** |

---

## 2. Exact Store Graphic Asset Requirements

| Asset | Required Dimensions | Format & Limits | Notes |
| :--- | :--- | :--- | :--- |
| **App Icon** | **`512 x 512 px`** | 32-bit PNG, max `1 MB` | Full-bleed square (Google Play applies rounded mask automatically) |
| **Feature Graphic** | **`1024 x 500 px`** | PNG or JPEG, max `15 MB` | Safe margin away from edges; zero third-party trademarks |
| **Phone Screenshots** | **`>= 2` required** *(recommend `6–8`)* | PNG or JPEG, max `8 MB` each, `16:9` or `9:16`, min `320 px` / max `3840 px` per side | Suggested order: Chat Home, Streaming + Thinking, Harmony Image Studio, Dedicated API Hub + `@me` MCP + QR, Offline Live Web Preview, Snap & Ask / Waraqa Arabic PDF, Harmony Live Voice, EN/AR Privacy Settings |
| **FGS Demo Video** | `45–60 s` continuous screen recording | MP4/WebM or unlisted YouTube link | Follow [`FGS_SPECIAL_USE_DECLARATION.md`](FGS_SPECIAL_USE_DECLARATION.md) Section 3: API Hub -> Start -> Notification -> Stop |

---

## 3. Exact Upload Keystore & Signed Play App Bundle (`.aab`) Build Commands

> **SECURITY RULE:** Always generate and back up `harmony-upload-key.jks` **strictly outside** any Git repository, and keep two offline encrypted backups of both the keystore file and passwords.

### 3.1 One-Time Upload Keystore Creation (Play App Signing Enabled)
```bash
keytool -genkeypair -v \
  -keystore harmony-upload-key.jks \
  -alias harmony \
  -keyalg RSA -keysize 4096 -validity 10000
```

### 3.2 Build Signed Release `.aab` (`com.harmony.qwen4`) & Sideload `.apk`
```powershell
$env:HARMONY_KEYSTORE_FILE = "<path-to-private-vault>/harmony-upload-key.jks"
$env:HARMONY_KEYSTORE_PASSWORD = "<keystore-password>"
$env:HARMONY_KEY_ALIAS = "harmony"
$env:HARMONY_KEY_PASSWORD = "<key-password>"
.\gradlew.bat :app:testPlayDebugUnitTest :app:testSideloadDebugUnitTest :app:lintVitalPlayRelease :app:bundlePlayRelease :app:assembleSideloadRelease --no-daemon --max-workers=1
```

- **Upload artifact path:** `app/build/outputs/bundle/playRelease/app-play-release.aab`
- **Embedded native debug symbols:** Automatically packaged via `debugSymbolLevel = "FULL"` (`BUNDLE-METADATA/com.android.tools.build.debugsymbols/arm64-v8a/*.so.dbg` + standalone `harmony-<tag>-native-debug-symbols.zip`).
- **Zero Play-forbidden permissions (`PLAY_PERMS=12`, `FORBIDDEN_PERMS_COUNT=0`):** Foreground-only runtime opt-in `RECORD_AUDIO` (+ normal zero-prompt `MODIFY_AUDIO_SETTINGS` for hardware AEC + normal zero-prompt `com.android.alarm.permission.SET_ALARM` for user-confirmed Clock intents; offline Option 2 Voice + AV Video Pack `1.31 GiB`: `Cohere Transcribe 2.0 (2B)` Apache-2.0 + `Supertone/supertonic-3` `44.1 kHz` BigScience Open RAIL-M 1.0 + `Smart Turn v3.2` BSD-2-Clause + `14.39 MiB` Pure-C11 Audio-Visual Video Pack); verified `0` occurrences of `FOREGROUND_SERVICE_MICROPHONE`, `CAMERA`, `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, `MANAGE_EXTERNAL_STORAGE`, `REQUEST_INSTALL_PACKAGES`, and `RUN_COMMAND`.

---

## 4. Quick Launch Sequence (Personal Account Summary)

1. **Create App** (`Harmony: Offline Private AI`) & verify **Play App Signing** is enabled.
2. **Complete all App Content forms** using the table in Section 1 (confirm live Privacy Policy URL returns HTTP `200`).
3. **Configure Device Catalog** -> exclude `<= 6 GB` RAM devices (`<= 6,144 MB` kernel-reported RAM so real `8 GB+`, `12 GB`, and `16 GB` flagships stay eligible).
4. **Upload Store Listing copy (EN + AR)** & graphics (`512x512`, `1024x500`, `>= 2` screenshots).
5. **Upload `app-play-release.aab` to `Closed Testing`** *(NOT Internal Testing!)*.
6. **Add a Google Group with `15–20` testers** so active opted-in count stays `>= 12` continuously for **14 full days**.
7. **Review Android Vitals & Pre-Launch Report** (`0` crashes/ANRs), then click **Apply for production** after day 14.
