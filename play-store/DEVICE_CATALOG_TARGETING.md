<!-- SPDX-License-Identifier: Apache-2.0 -->
# Google Play Console Device Catalog Targeting (`RAM >= 12 GB`) — Harmony

This guide documents the exact **Google Play Console Device Catalog** targeting rules and in-app pre-download hardware compatibility gate that protect Android users from wasting `~21 GB` of mobile data or storage on incompatible phones while remaining 100% compliant with Google Play's functionality and reviewer guidelines.

---

## 1. Why `RAM >= 12 GB` Is Required for Local 35B Inference

Harmony runs a full **35-billion-parameter Mixture-of-Experts model** (`Qwen4-35B-A3B`) 100% locally with zero cloud offloading:

- **16 GB / 24 GB Snapdragon flagships (`TIER1_READY`):** Hold 100% of active quantized weights in memory (`~8.7–9.6 GB` resident) with full Hexagon NPU acceleration, in-RAM prefix caching, and instant session resume.
- **12 GB Snapdragon flagships (`TIER1_READY`):** Run safely in Compact UFS-streaming mode with automatic memory-guard protection.
- **`<= 8 GB` phones (e.g., Galaxy S23+ 8 GB, Pixel 8 8 GB, or 8 GB base trims of flagship tablets):** Cannot safely hold a 35B MoE model alongside Android 12–16 system services and will be terminated by Android's Low Memory Killer (`lmkd`) after the user spends time and data downloading `~21 GB`.

---

## 2. Exact Google Play Console Device Catalog Configuration

Configure the Device Catalog rule **before** promoting any release to Closed Testing or Production:

1. Open **Google Play Console** -> select **Harmony: Offline Private AI** (`com.harmony.qwen4`).
2. In the left navigation bar, go to **Test and release -> Reach and devices -> Device catalog**.
3. Open the **Device exclusions** / **Manage devices** rules panel (or **All devices -> Filter -> RAM**).
4. Add an exclusion rule for **Low-RAM devices**:
   - **Condition:** `RAM < 12 GB` (exclude every device SKU whose Play Console catalog RAM tier is `< 12,288 MB`, i.e., `<= 8 GB` and `<= 10 GB` trims).
   - **Architecture & OS (already enforced by the `.aab`):** `arm64-v8a` only, `minSdk = 31` (Android 12+), `targetSdk = 36` (Android 16), `16 KB` page-aligned native libraries.
5. **Recommended Release Rollout Policy for `>= 12 GB` Devices:**
   - **Tier 1 Zero-Day NPU Flagships (`129` verified `>= 12 GB` models across `23` OEMs):**
     - `SM8850` (Snapdragon 8 Elite Gen 5 · Hexagon `v81` — `51` devices, Live Verified)
     - `SM8845` (Snapdragon 8 Gen 5 · Hexagon `v81` — `15` devices, Zero-Day Beta)
     - `SM8750` / `Q-8750` (Snapdragon 8 Elite · Hexagon `v79` — `63` devices, Zero-Day Beta)
     - These devices receive **`TIER1_READY`** status in-app: zero friction, immediate 1-tap `Download & Start (~21 GB)`.
   - **Other `>= 12 GB` Devices (e.g., Galaxy S23 Ultra 12 GB `SM8550`, Pixel 9/10 Pro 16 GB, Exynos/Dimensity 12–16 GB):**
     - You may keep these enabled in Play Console (to maximize reach for BYOM, Custom HTTPS, and CPU-mode power users) **or** exclude non-Qualcomm SoCs during initial Closed Testing.
     - Whenever enabled, Harmony's in-app **`CPU_ONLY_SLOW`** gate transparently warns the user on Screen #1 *before* any download starts, promotes **`Preview demo first`**, and requires an explicit 1-tap confirmation dialog before downloading `~21 GB`.

---

## 3. In-App Pre-Download Hardware Compatibility Gate (Defense-in-Depth)

Play Console Device Catalog rules prevent `< 12 GB` consumers from installing from Play Store, while the in-app **`HardwareCompatibility`** classifier protects sideloads, Play Pre-Launch Report test devices, manual Play reviewers on 8 GB Pixels, and regional multi-trim SKUs where a single model name ships in both `8 GB` and `16 GB` variants.

### Kernel-Safe `totalMem` Threshold
Real `12 GB` Android devices reserve `~0.6–1.5 GiB` for modem, TrustZone, camera ISP, and display pools, reporting **`~10.5–11.8 GiB`** in `ActivityManager.MemoryInfo.totalMem`. Real `8 GB` phones report **`~7.0–7.7 GiB`**.

Harmony classifies strictly using `MIN_REQUIRED_RAM_BYTES = 10_485_760_000L` (`10,000 MiB`):

| Classified Tier | Device Criteria | Screen #1 Behavior |
| :--- | :--- | :--- |
| **`TIER1_READY`** | `totalMem >= 10,000 MiB` (`12 GB+`) **AND** Tier-1 NPU (`SM8850` / `SM8845` / `SM8750`) | Zero friction — identical 1-tap **`Download & Start (~21 GB)`** experience. |
| **`CPU_ONLY_SLOW`** | `totalMem >= 10,000 MiB` (`12 GB+`) **AND** non-Tier-1 SoC (e.g., Galaxy S23 Ultra 12 GB `SM8550`) | Displays friendly **CPU-Only Mode (Slower Replies)** card, promotes **`Preview demo first`**, and requires 1-tap confirmation dialog before downloading `~21 GB`. |
| **`INSUFFICIENT_RAM`** | `0 < totalMem < 10,000 MiB` (`<= 8 GB`, e.g., Galaxy S23+ 8 GB `~7.4 GiB`) | Displays friendly **12 GB RAM Required** card with detected RAM (`~8 GB`), blocks accidental `~21 GB` 35B download, makes **`Try Interactive Demo`** the primary CTA, and provides a secondary **`Load a smaller custom model`** link to Models & Storage (BYOM). |
| **Defensive `totalMem <= 0`** | Unavailable/zero kernel RAM telemetry | Never falsely locks out a Tier-1 phone; falls back cleanly to SoC classification (`TIER1_READY` or `CPU_ONLY_SLOW`). |

---

## 4. Satisfying Google Play Functionality & Reviewer Guidelines

Google Play's **Minimum Functionality** policy requires that apps never appear broken, crash, or trap a reviewer on a dead-end "device not supported" screen—even if an automated Pre-Launch Report device or human reviewer tests the `.aab` on an `8 GB` Google Pixel:

1. **Zero Dead Ends on `< 12 GB` Test Devices:** Instead of closing the app or disabling all buttons, `INSUFFICIENT_RAM` replaces the `~21 GB` download CTA with a prominent **`Try Interactive Demo`** primary button (`min 52dp` height).
2. **Full Feature Verification in 30 Seconds:** Tapping **`Try Interactive Demo`** immediately enters offline Preview Mode where reviewers can verify streaming responses, collapsible thinking blocks, the hardened zero-network Live Web Preview HTML sandbox (`connect-src 'none'`), on-device safety filtering (`ContentSafetyFilter`), per-message Flag & Redact, prominent Camera/Voice/Web Research consent dialogs, Settings, Privacy Policy, and in-app local data deletion.
3. **Optional Custom Model / Remote Endpoint Path:** The secondary **`Load a smaller custom model`** link (plus Custom HTTPS OpenAI endpoint in Settings) ensures users on any device still have genuine utility without ever triggering an OOM crash.
4. **Zero Extra Permissions:** Reading `ActivityManager.MemoryInfo.totalMem` and `Build.SOC_MODEL` requires **zero** Android manifest permissions (`play` flavor retains zero `CAMERA`, `RECORD_AUDIO`, or `MANAGE_EXTERNAL_STORAGE`).
