<!-- SPDX-License-Identifier: Apache-2.0 -->
# Google Play Foreground Service (`specialUse`) Declaration — `v0.7.0`

Use this declaration and demo video script in **Google Play Console → App content → Foreground service permissions** for **`com.harmony.qwen4`**.

---

## 1. Declared Foreground Service
- **Service Component:** `com.harmony.qwen4.engine.HarmonyEngineService` (`android:process=":engine"`, `android:exported="false"`)
- **Type:** `foregroundServiceType="specialUse"`
- **Manifest Subtype (`PROPERTY_SPECIAL_USE_FGS_SUBTYPE`):**
  > `User-initiated on-device LLM inference engine (Hexagon NPU and ARM64 CPU) serving a local loopback OpenAI-compatible API for Harmony chat and local developer tools`

---

## 2. Why `specialUse` Is Required (Paste into Play Console Justification)
> Harmony runs a local 35-billion-parameter on-device AI model on Qualcomm Hexagon NPU / ARM64 CPU and exposes an optional user-initiated local loopback OpenAI-compatible HTTP server (`127.0.0.1:8080/v1`) for Harmony's chat UI and other local developer tools on the same phone.
>
> No standard Android foreground service category covers long-running on-device LLM inference + a local loopback developer API server (`dataSync` has a 6-hour OS limit and targets network sync; `shortService` is capped at 3 minutes, whereas loading multi-GB neural weights and serving interactive local sessions spans active user sessions).
>
> The service is **strictly user-initiated** (started only when the user starts the engine, sends a local prompt, or taps the opt-in Quick Settings tile), shows an **ongoing high-visibility notification with a 1-tap "Stop & Unload" button**, automatically releases weights after 15 minutes of inactivity unless the user explicitly enables "Keep Ready in Background", and never starts silently on boot.

---

## 3. 45–60 Second Play Console Demo Video Script (Exact `v0.7.0` UI)
Record a single continuous screen recording (no cuts) on a physical Android phone:

1. **0:00–0:08 — Open Harmony & Drawer:** Launch **Harmony: Offline Private AI**, tap **≡** (top-left menu icon) to open the slide-over drawer, and tap **Settings**.
2. **0:08–0:18 — Expand Developer & Engine Tools:** Scroll to **Developer & Engine Tools ▾** and tap to expand it. Scroll to the **Local OpenAI API (`127.0.0.1:8080/v1`)** card.
3. **0:18–0:32 — Start User-Initiated Local Engine / QS Tile:** Tap **Start Local API** (or pull down Android Quick Settings and tap the **Harmony API** tile). Show the notification permission prompt if first time, then pull down the notification shade.
4. **0:32–0:44 — Show Ongoing Notification & Active Inference:** Point out the persistent **"Harmony Inference Engine"** notification displaying live status and the explicit **Stop** action. Switch back to Chat and stream a quick reply while showing the notification stays visible.
5. **0:44–0:55 — 1-Tap Stop & Unload:** Pull down the notification shade and tap **Stop** (or tap **Stop Engine** inside Settings). Show the persistent notification disappearing immediately and memory unloading cleanly.
