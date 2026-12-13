<!-- SPDX-License-Identifier: Apache-2.0 -->
# Google Play Console Declaration — `FOREGROUND_SERVICE_SPECIAL_USE`

## Declared Service

- **Service Class:** `com.harmony.qwen4.engine.HarmonyEngineService` (`android:process=":engine"`)
- **Foreground Service Type:** `specialUse`
- **Manifest Property (`android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE`):**  
  `User-initiated on-device LLM inference engine (Hexagon NPU and ARM64 CPU) serving a local loopback OpenAI-compatible API for Harmony chat and local developer tools`

## 1. Core User-Facing Functionality

Harmony loads multi-gigabyte open-weight local LLM models (~10 GiB) into device memory and exposes an on-device OpenAI-compatible loopback API (`http://127.0.0.1:8080/v1`) so users can:
1. Keep an active local AI model loaded while switching between Harmony and other apps (for example, copying notes, coding in Termux, or querying from a local OpenAI client such as Hermes APK) without losing the loaded model and suffering repeated 8–15 second cold reloads.
2. Complete long-running local reasoning or multimodal prompts uninterrupted while the screen dims or the user switches apps.

## 2. Why No Other Foreground Service Type Fits

- **`dataSync` is unsuitable:** Android 15/16 enforces a hard 6-hour per 24-hour timeout on `dataSync`, after which the OS terminates the service with a fatal `RemoteServiceException`. Moreover, on-device NPU/CPU LLM inference and a local loopback server perform zero remote data synchronization. (Large Hugging Face model downloads separately use Android's **User-Initiated Data Transfer Jobs** via `RUN_USER_INITIATED_JOBS` and `WorkManager`, NOT `dataSync` FGS.)
- **`connectedDevice`, `location`, `mediaPlayback`, `mediaProcessing`, `camera`, `microphone`, `health`, `systemExempted`:** None match user-initiated local neural-network inference and localhost API serving.

## 3. User Visibility, Control & Battery Safeguards

- **Strictly User-Initiated:** `HarmonyEngineService` registers no boot receiver and never auto-starts silently in the background. It starts only when the user explicitly taps **Start** in the UI or taps the **Harmony API** Quick Settings tile. (Jetpack WorkManager's standard `RECEIVE_BOOT_COMPLETED` receiver is used solely to resume interrupted user-initiated model downloads, never to start `:engine`.)
- **Persistent Transparent Notification:** Always displays live backend (`NPU`/`CPU`), active endpoint (`127.0.0.1:8080/v1`), available RAM (`MemAvail`), and a 1-tap **Stop & Unload** notification action button that immediately unloads the model, frees all RAM, and stops the foreground service.
- **Zero Idle WakeLock Drain:** `PARTIAL_WAKE_LOCK` is acquired **only while an inference request is actively executing** (`nativeIsBusy() == true`) and released immediately upon completion.

## 4. Required Play Console Demo Video Script (45–60 Seconds, Real Device)

Record an unlisted screen capture on a physical Android 15/16 phone showing all four steps clearly:

1. **0:00–0:15 — Explicit User Start:** Open **Harmony: Chat with Qwen4**, tap **Start** (or pull down Quick Settings and tap the **Harmony API** tile). Show the status indicator turning green (`127.0.0.1:8080/v1`).
2. **0:15–0:30 — Ongoing Notification Visibility:** Pull down the notification shade and show the persistent notification (`Harmony • 127.0.0.1:8080/v1 • MemAvail ... • Stop & Unload`).
3. **0:30–0:48 — Background Cross-App Continuity:** Switch to another app (e.g., Termux or Hermes APK) and send a prompt to `http://127.0.0.1:8080/v1/chat/completions`, showing streamed tokens returning while Harmony's UI is in the background.
4. **0:48–0:60 — 1-Tap User Stop & Cleanup:** Pull down the notification shade and tap **Stop & Unload**, showing the ongoing notification disappearing immediately and returning to Harmony showing `Stopped`.
