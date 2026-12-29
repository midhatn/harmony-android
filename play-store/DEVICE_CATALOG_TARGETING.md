<!-- SPDX-License-Identifier: Apache-2.0 -->
# Google Play Console Device Catalog Targeting (`RAM >= 8 GB`) — Harmony (`v4.2`)

This guide documents the exact **Google Play Console Device Catalog** targeting rules (RAM and SoC filters) and Harmony's in-app pre-download hardware compatibility gate for **`com.harmony.qwen4` (`v4.2`, 100% APK-only upgrade over `v4.1.0` with zero model weight re-downloads)**. Together, they protect users from wasting **`~20.58 GiB` (`22.1 GB`)** (plus optional `1.31 GiB` Voice+AV and `4.35 GiB` `FLUX.2` Image Generation) of data or storage on incompatible `<= 6 GB` phones while keeping the app 100% crash-free and compliant on every Google Play reviewer or Pre-Launch Report device.

---

## 1. Why `RAM >= 8 GB` (`>= 6,144 MiB`) Is Required for Local 35B Inference (`v4.1.0`)

Harmony `v4.1.0` runs the universal **2.02 bpw FITQ 2.0 `Qwen4-35B-A3B`** core (`9.02 GiB`, `~20.58 GiB` / `22.1 GB` Option 1 Core pack including Engram, OceanZ `DFlash2`, `W2` LM-head, Vision, `Nuqta-0.8B` OCR, and `Tanzil HQUR`) alongside optional **Option 2 Voice + Audio-Visual Video Pack** (`1.31 GiB`) and **Option 3 Universal `FLUX.2-klein-4B` Image Generation Pack** (`4.35 GiB`) 100% locally with zero cloud offloading:

- **16 GB / 24 GB Snapdragon flagships (`TIER1_READY`):** Hold active quantized weights in memory (`T1 + T2` DMA-BUF) with dual Hexagon NPU + Adreno GPU acceleration, in-RAM prefix caching, fast session resume, and smooth Image Studio handoffs.
- **12 GB Snapdragon flagships (`TIER1_READY`):** Run smoothly in Compact UFS-streaming mode (`>= 10,000 MiB` kernel RAM; note: for legacy `12 GB`-only filters, **Do NOT exclude `< 12,288 MB`** since real `12 GB` phones report `~10.5–11.8 GiB`).
- **8 GB Snapdragon flagships (`TIER1_READY` in `v4.1.0`):** Run the universal `2.02 bpw` core with `2,800 MiB` `T1`-only `PD-LRU` streaming and `4.35 GiB` `FLUX.2` with `HARMONY_IMG_DIT_CACHE_MB=-1` (`~202 MiB` HWM), unmapping Voice weights (`0 MB` idle audio RAM) immediately on Voice close.
- **`<= 6 GB` devices (`< 6,144 MiB` kernel RAM):** Cannot safely hold a 35B MoE model alongside Android 12–16 system services and would be terminated by Android's Low Memory Killer (`lmkd`); Harmony gates these cleanly with `INSUFFICIENT_RAM` (`8 GB RAM Required`).

---

## 2. Exact Google Play Console Device Catalog Configuration (RAM & SoC Filters)

Configure Device Catalog rules **before** promoting your release to Closed Testing or Production:

1. Open **Google Play Console** -> select **Harmony: Offline Private AI** (`com.harmony.qwen4`).
2. In the left navigation bar, go to **Monitor and improve -> Reach and devices -> Device catalog**.
3. Open **Manage exclusion rules** (or **All devices -> Filter -> RAM / System on Chip**).
4. **Mandatory RAM Exclusion Rule (`<= 6 GB` marketing tier / `<= 6,144 MB` kernel-reported RAM):**
   - Set **`RAM (Total memory) is less than or equal to 6144 MB`** (`<= 6,144 MiB`, matching Harmony's `v4.1.0` `>= 6,144 MiB` threshold so real `8 GB`, `12 GB`, and `16 GB` Android flagships remain eligible).
   - **ABI, OS & Page Size (automatically enforced by `app-play-release.aab`):** `arm64-v8a` only, `minSdk = 31` (Android 12+), `targetSdk = 36` (Android 16), `16 KB` page-aligned native libraries (`zipalign -c -P 16 4`).
5. **Recommended SoC Policy for `>= 8 GB` Flagships:**
   - **Tier-1 Zero-Day NPU Flagships (`>= 8 GB` RAM):**
     - **`SM8850`** — Snapdragon 8 Elite Gen 5 (**Hexagon `v81` — Live-Silicon Verified**; `libq4_dsp_skel.so` + `libq4_img_skel.so`)
     - **`SM8845`** — Snapdragon 8 Gen 5 (**Hexagon `v81` — Zero-Day Beta**)
     - **`SM8835`** — Snapdragon 8s Gen 5 (**Hexagon `v81` — Zero-Day Beta**)
     - **`SM8750` / `Q-8750`** — Snapdragon 8 Elite (**Hexagon `v79` — Zero-Day Beta**; `libq4_dsp_skel_v79.so` + `libq4_img_skel_v79.so`)
     - **`SM8950` / `SM8975`** — Snapdragon 8 Elite Gen 6 / Extreme (**Hexagon `v85` — Zero-Day Beta**; `libq4_dsp_skel_v85.so` `12 MiB` VTCM + automatic `v81` fallback)
     - **`SM89xx` / `SM9xxx`** — Future Snapdragon flagships (**Hexagon `v85` / `v81` forward-compatible Zero-Day Beta**)
     - Every device above receives **`TIER1_READY`** when physical RAM is `>= 8 GB` (`>= 6,144 MiB`): zero friction, immediate 1-tap Core download (`~20.58 GiB` / `22.1 GB`, plus optional `1.31 GiB` Voice+AV and `4.35 GiB` `FLUX.2` Image Generation). Any `<= 6 GB` device still classifies as **`INSUFFICIENT_RAM`**.
   - **Other `>= 8 GB` Devices (older Snapdragon `SM8735`/`SM8650`/`SM8550`, Exynos, Tensor, Dimensity):**
     - **Option A (Broader Reach — Active on Play Console):** Keep `>= 8 GB` (`> 6,144 MB`) devices enabled so users can enjoy Interactive Demo, Day-One built-in Waraqa Arabic OCR, smaller custom models (BYOM), Custom HTTPS endpoints, or CPU mode with transparent warning.
     - **Option B (Focused Closed Testing):** In Device Catalog -> **Filter by System on Chip**, optionally focus on Qualcomm `SM8975` / `SM8950` / `SM8850` / `SM8845` / `SM8835` / `SM8750` (`>= 8 GB`).
     - **Note on Play Console Catalog vs. In-App Gate:** Play Console Device Catalog exclusions control **store visibility & install eligibility**, whereas Harmony's in-app `HardwareCompatibility` classifier acts as automatic runtime defense-in-depth for sideloads, Play Pre-Launch Report phones, manual Google reviewers, and multi-trim SKUs.

---

## 3. In-App Pre-Download Hardware Compatibility Gate (Defense-in-Depth)

### Kernel-Safe `totalMem` Threshold
Real `12 GB` Android devices report `~10.5–11.8 GiB` (`>= 10,000 MiB`), and real `8 GB` phones report **`~6.8–7.7 GiB` (`>= 6,144 MiB`)** in `ActivityManager.MemoryInfo.totalMem` after modem, TrustZone, camera ISP, and display carve-outs.

Harmony classifies deterministically using `6,144 MiB` (`>= 8 GB` physical RAM) and ignores swap / OEM RAM Plus so a `6 GB + swap` device never bypasses the physical RAM guard:

| Classified Tier | Device Criteria | Screen #1 Behavior |
| :--- | :--- | :--- |
| **`TIER1_READY`** | `totalMem >= 6,144 MiB` (`8 GB+`) **AND** Tier-1 NPU (`SM8850` `v81` Verified, or Zero-Day Beta `SM8845`/`SM8835` `v81`, `SM8750` `v79`, `SM8950`/`SM8975` `v85`, future `SM89xx`/`SM9xxx`) | Zero friction — direct 1-tap **`Download Core AI (~20.6 GiB)`**. |
| **`CPU_ONLY_SLOW`** | `totalMem >= 6,144 MiB` (`8 GB+`) **AND** non-Tier-1 SoC (e.g., older `SM8735`/`SM8650`/`SM8550`, Exynos, Tensor, Dimensity) | Displays friendly **Snapdragon AI Chip Recommended** card, promotes **`Preview demo first`**, and allows opt-in CPU mode or Custom HTTPS endpoint. |
| **`INSUFFICIENT_RAM`** | `0 < totalMem < 6,144 MiB` (`< 8 GB`, e.g., 4 GB / 6 GB devices) | Displays clean, non-crashing **8 GB RAM Required** card with detected RAM (`~6 GB`), blocks accidental 35B download, makes **`Try Interactive Demo`** the primary CTA, and provides a secondary **`Load a smaller custom model`** link to Models & Storage (BYOM). |
| **Defensive `totalMem <= 0`** | Unavailable/zero kernel RAM telemetry | Never falsely locks out a Tier-1 phone; falls back cleanly to SoC classification (`TIER1_READY` or `CPU_ONLY_SLOW`). |

---

## 4. Satisfying Google Play Functionality & Reviewer Guidelines

Google Play's **Minimum Functionality** policy requires that apps never appear broken, crash, or trap a reviewer on a dead-end "device not supported" screen — even when an automated Pre-Launch Report device or human reviewer tests `app-play-release.aab` on an `8 GB` Pixel or non-Snapdragon phone:

1. **Zero Dead Ends on `< 8 GB` or Non-Snapdragon Test Devices:** Instead of exiting or locking the UI, `INSUFFICIENT_RAM` replaces the `~20.6 GiB` download button with a prominent **`Try Interactive Demo`** primary button (`min 52dp` height).
2. **Full Feature Verification in 30 Seconds:** Tapping **`Try Interactive Demo`** immediately enters offline Preview Mode where reviewers can verify streaming responses, collapsible thinking blocks, the hardened zero-network Live Web Preview HTML sandbox (`connect-src 'none'`), built-in Waraqa Arabic OCR, on-device safety filtering (`ContentSafetyFilter`), Play 2026 4-pillar offline AI reporting (Chat, Image, Voice & OCR), prominent Camera/Voice/Web Research consent dialogs, API Hub / `@me` MCP UI, Settings, Privacy Policy, and in-app local data deletion.
3. **Optional Custom Model & Remote HTTPS Path:** The secondary **`Load a smaller custom model`** link (plus Custom HTTPS OpenAI endpoint in Settings) ensures users on any device still have genuine utility without ever triggering an OOM crash.
4. **Zero Extra Permissions:** Reading `ActivityManager.MemoryInfo.totalMem` and `Build.SOC_MODEL` requires **zero** Android manifest permissions (`play` flavor enforces `PLAY_PERMS=12`, `FORBIDDEN_PERMS_COUNT=0`: optional foreground-only `RECORD_AUDIO`, normal `MODIFY_AUDIO_SETTINGS` for Full-Duplex Live Voice, normal `com.android.alarm.permission.SET_ALARM` for user-confirmed Clock intents, and zero `FOREGROUND_SERVICE_MICROPHONE`, `CAMERA`, location, or `MANAGE_EXTERNAL_STORAGE`).
