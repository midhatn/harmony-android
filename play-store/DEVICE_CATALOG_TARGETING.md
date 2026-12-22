<!-- SPDX-License-Identifier: Apache-2.0 -->
# Google Play Console Device Catalog Targeting (`RAM >= 12 GB`) — Harmony (`v3.0.0`)

This guide documents the exact **Google Play Console Device Catalog** targeting rules (RAM and SoC filters) and Harmony's in-app pre-download hardware compatibility gate for **`com.harmony.qwen4` (`v3.0.0`, `versionCode = 16`)**. Together, they protect users from wasting `~21 GB` of data or storage on incompatible phones while keeping the app 100% crash-free and compliant on every Google Play reviewer or Pre-Launch Report device.

---

## 1. Why `RAM >= 12 GB` Is Strictly Required for Local 35B Inference

Harmony runs a full **35-billion-parameter Mixture-of-Experts model** (`Qwen4-35B-A3B` / `Harmony V6-B`) plus optional on-device image generation (**Harmony Image Studio**: flagship `Ming-Image-0.2-Design` `FP8_E4M3`, MIT) 100% locally with zero cloud offloading:

- **16 GB / 24 GB Snapdragon flagships (`TIER1_READY`):** Hold active quantized weights in memory (`~8.7–9.6 GB` resident) with dual Hexagon NPU + Adreno GPU acceleration, in-RAM prefix caching, fast session resume, and smooth optional Image Studio handoffs.
- **12 GB Snapdragon flagships (`TIER1_READY`):** Run safely in Compact UFS-streaming mode with automatic memory-guard protection (`4.85–5.2 GB` sequential peak for optional Image Studio under exclusive hardware lease; optional flagship 2-file Voice Bundle `Cohere Transcribe 2.0 Nano` `280.6 MiB` Apache-2.0 + `Audar-TTS-V1-Flash + NeuCodec` `Q8_0` `752.4 MiB` AudarAI Open License v1.0 / Apache-2.0 — or compact `SILMA TTS v1 + Vocos` `~165 MB` fallback — unmaps immediately on Voice close for `0 MB` idle audio RAM overhead on `Qwen4`).
- **`<= 8 GB` devices (including 8 GB base trims of flagship phones/tablets):** Cannot safely hold a 35B MoE model alongside Android 12–16 system services and would be terminated by Android's Low Memory Killer (`lmkd`) after spending time and bandwidth downloading `~21 GB`.

---

## 2. Exact Google Play Console Device Catalog Configuration (RAM & SoC Filters)

Configure Device Catalog rules **before** promoting your first release to Closed Testing or Production:

1. Open **Google Play Console** -> select **Harmony: Offline Private AI** (`com.harmony.qwen4`).
2. In the left navigation bar, go to **Test and release -> Reach and devices -> Device catalog**.
3. Open **Manage devices -> Device exclusions** (or **All devices -> Filter -> RAM / System on Chip**).
4. **Mandatory RAM Exclusion Rule (`< 12 GB`):**
   - Exclude all devices whose Play Console catalog RAM tier is **`< 12 GB`** (`< 12,288 MB`, i.e., `<= 8 GB` and `<= 10 GB` trims).
   - **ABI, OS & Page Size (automatically enforced by `app-play-release.aab`):** `arm64-v8a` only, `minSdk = 31` (Android 12+), `targetSdk = 36` (Android 16), `16 KB` page-aligned native libraries (`zipalign -P 16`).
5. **Recommended SoC Policy for `>= 12 GB` Flagships:**
   - **Tier-1 Zero-Day NPU Flagships (Strictly `>= 12 GB` RAM ONLY):**
     - **`SM8975`** — Snapdragon 8 Elite Extreme Gen 6 / Pro (Hexagon `v81+` forward-compatible — Zero-Day Beta)
     - **`SM8950`** — Snapdragon 8 Elite Gen 6 (Hexagon `v81+` forward-compatible — Zero-Day Beta)
     - **`SM8850`** — Snapdragon 8 Elite Gen 5 (Hexagon `v81` — Live-Silicon Verified)
     - **`SM8845`** — Snapdragon 8 Gen 5 (Hexagon `v81` — Zero-Day Beta)
     - **`SM8835`** — Snapdragon 8s Gen 5 (Hexagon `v81` — Zero-Day Beta)
     - **`SM8750` / `Q-8750`** — Snapdragon 8 Elite (Hexagon `v79` — Zero-Day Beta)
     - **`SM89xx` / `SM9xxx`** — Future Snapdragon flagships (Hexagon `v81+` forward-compatible — Zero-Day Beta; verified safely via FastRPC probe and live Vulkan self-test at init)
     - Every device above receives **`TIER1_READY`** strictly when physical RAM is `>= 12 GB` (`>= 10,000 MiB`): zero friction, immediate 1-tap `Download & Start (~21 GB)`. Any `8 GB` base trim of these SoCs still classifies as **`INSUFFICIENT_RAM`**.
   - **Other `>= 12 GB` Devices (older Snapdragon `SM8735`/`SM8650`/`SM8550`, Exynos, Tensor, Dimensity):**
     - **Option A (Broader Reach — Recommended after initial Closed Testing):** Keep `>= 12 GB` devices enabled in Play Console so power users can enjoy Interactive Demo, smaller custom models (BYOM), Custom HTTPS endpoints, or CPU mode with transparent warning.
     - **Option B (Focused Closed Testing):** In Device Catalog -> **Filter by System on Chip**, keep only Qualcomm `SM8975` / `SM8950` / `SM8850` / `SM8845` / `SM8835` / `SM8750` (`>= 12 GB`) during initial rollout, then widen later.
     - **Note on Play Console Catalog vs. In-App Gate:** Play Console Device Catalog exclusions control **store visibility & install eligibility**, whereas Harmony's in-app `HardwareCompatibility` classifier acts as automatic runtime defense-in-depth for sideloads, Play Pre-Launch Report phones, manual Google reviewers, and multi-trim SKUs that share a marketing model name across `8 GB` and `12/16 GB` variants.

---

## 3. In-App Pre-Download Hardware Compatibility Gate (Defense-in-Depth)

### Kernel-Safe `totalMem` Threshold
Real `12 GB` Android devices reserve `~0.6–1.5 GiB` for modem, TrustZone, camera ISP, and display pools, reporting **`~10.5–11.8 GiB`** in `ActivityManager.MemoryInfo.totalMem`. Real `8 GB` phones report **`~7.0–7.7 GiB`**.

Harmony classifies deterministically using `MIN_REQUIRED_RAM_BYTES = 10_485_760_000L` (`10,000 MiB`), and ignores swap / OEM RAM Plus so an `8 GB + 8 GB swap` device never bypasses the physical RAM guard:

| Classified Tier | Device Criteria | Screen #1 Behavior |
| :--- | :--- | :--- |
| **`TIER1_READY`** | `totalMem >= 10,000 MiB` (`12 GB+`) **AND** Tier-1 NPU (`SM8975` / `SM8950` / `SM8850` / `SM8845` / `SM8835` / `SM8750` / future `SM89xx`/`SM9xxx`) | Zero friction — direct 1-tap **`Download & Start (~21 GB)`** (plus optional Harmony Image Studio checkbox). |
| **`CPU_ONLY_SLOW`** | `totalMem >= 10,000 MiB` (`12 GB+`) **AND** non-Tier-1 SoC (e.g., older `SM8735`/`SM8650`/`SM8550`, Exynos, Tensor, Dimensity) | Displays friendly **CPU-Only Mode (Slower Replies)** card, promotes **`Preview demo first`**, and requires an explicit 1-tap confirmation dialog before downloading `~21 GB`. |
| **`INSUFFICIENT_RAM`** | `0 < totalMem < 10,000 MiB` (`<= 8 GB`, including 8 GB base trims of flagship SoCs) | Displays clean, non-crashing **12 GB RAM Required** card with detected RAM (`~8 GB`), blocks accidental `~21 GB` 35B download, makes **`Try Interactive Demo`** the primary CTA, and provides a secondary **`Load a smaller custom model`** link to Models & Storage (BYOM). |
| **Defensive `totalMem <= 0`** | Unavailable/zero kernel RAM telemetry | Never falsely locks out a Tier-1 phone; falls back cleanly to SoC classification (`TIER1_READY` or `CPU_ONLY_SLOW`). |

---

## 4. Satisfying Google Play Functionality & Reviewer Guidelines

Google Play's **Minimum Functionality** policy requires that apps never appear broken, crash, or trap a reviewer on a dead-end "device not supported" screen — even when an automated Pre-Launch Report device or human reviewer tests `app-play-release.aab` on an `8 GB` Pixel or non-Snapdragon phone:

1. **Zero Dead Ends on `< 12 GB` or Non-Snapdragon Test Devices:** Instead of exiting or locking the UI, `INSUFFICIENT_RAM` replaces the `~21 GB` download button with a prominent **`Try Interactive Demo`** primary button (`min 52dp` height).
2. **Full Feature Verification in 30 Seconds:** Tapping **`Try Interactive Demo`** immediately enters offline Preview Mode where reviewers can verify streaming responses, collapsible thinking blocks, the hardened zero-network Live Web Preview HTML sandbox (`connect-src 'none'`), on-device safety filtering (`ContentSafetyFilter`), per-message Flag & Redact, prominent Camera/Voice/Web Research consent dialogs, API Hub UI, Settings, Privacy Policy, and in-app local data deletion.
3. **Optional Custom Model & Remote HTTPS Path:** The secondary **`Load a smaller custom model`** link (plus Custom HTTPS OpenAI endpoint in Settings) ensures users on any device still have genuine utility without ever triggering an OOM crash.
4. **Zero Extra Permissions:** Reading `ActivityManager.MemoryInfo.totalMem` and `Build.SOC_MODEL` requires **zero** Android manifest permissions (`play` flavor enforces `PLAY_PERMS=11`, `FORBIDDEN_PERMS_COUNT=0`: optional foreground-only `RECORD_AUDIO` + normal `MODIFY_AUDIO_SETTINGS` for Full-Duplex Live Voice, and zero `FOREGROUND_SERVICE_MICROPHONE`, `CAMERA`, location, or `MANAGE_EXTERNAL_STORAGE`).
