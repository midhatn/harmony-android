<!-- SPDX-License-Identifier: Apache-2.0 -->
# Harmony: Chat with Qwen4 (`harmony-android`)

**100% offline, zero-telemetry Android 16 Jetpack Compose Material 3 app** for running **Qwen4-35B-A3B** directly on Snapdragon flagship Hexagon NPUs (with automatic ARM64 CPU fallback) and serving a shared localhost OpenAI-compatible API (`http://127.0.0.1:8080/v1`) for Hermes APK, Termux, and Python SDK clients.

## Connected Three-Pillar Architecture

```mermaid
flowchart LR
    APP["harmony-android<br/>Jetpack Compose M3 UI<br/>Play .aab + Sideload .apk"]
    ENG["harmony-hexagon-v81<br/>Bare-Metal C11 + Hexagon v81/v79<br/>libharmony_engine.so + DSP skels"]
    HUB["MidhatN/Qwen4-35B-A3B-HexagonV81<br/>Hugging Face Model Hub<br/>FitQ Trunk + Engram + Vision + DFlash2"]

    ENG -->|"ENGINE_VERSION.json<br/>SHA-256 Verified .so Blobs"| APP
    HUB -->|"8-Stream Parallel Range HTTPS<br/>SHA-256 Verified into F2FS"| APP
    APP <-->|"http://127.0.0.1:8080/v1<br/>Isolated :engine Process"| TOOLS["Hermes APK / Termux / Python SDK"]
```

- **Android App Repo:** [`https://github.com/midhatn/harmony-android`](https://github.com/midhatn/harmony-android) (this repo)
- **Bare-Metal Engine Repo:** [`https://github.com/midhatn/harmony-hexagon-v81`](https://github.com/midhatn/harmony-hexagon-v81)
- **Official Model Weights Hub:** [`https://huggingface.co/MidhatN/Qwen4-35B-A3B-HexagonV81`](https://huggingface.co/MidhatN/Qwen4-35B-A3B-HexagonV81)

## Hardware Support Matrix

| Device Tier | Target SoC | Hexagon DSP Arch | Status | RAM Guidance |
| :--- | :--- | :---: | :--- | :--- |
| **Verified Flagship** | Snapdragon 8 Elite Gen 5 (`SM8850` / Kaanapali) | **`v81`** | **Live-Silicon Verified** | 16 GB+ full FitQ; 12 GB capped `<= 6.5 GiB` `dma40` |
| **Beta / Community** | Snapdragon 8 Elite (`SM8750` / Pakala / `sun`) | **`v79`** | **Beta (Simulator-Verified)** | 12–16 GB RAM |
| **Universal Fallback** | Other ARM64 Android 12–16 devices | **ARM64 CPU** | **Supported + Preview Demo** | Physical `MemTotal` guard (`>= 9.5 GiB` for 35B; Preview Demo / Custom HTTPS on all phones) |

## Key Features

- **Wave-11B `v0.6.0-arm29a` World-Record Engine (`114.5 tok/s` `P=2000`, `71×` Warm TTFT):** Out-of-the-box `K=128` + Adreno 840 Vulkan 1.4 (`55%`) co-execution, `BS-S2` 8T HMX QSA FlashAttention, automatic 2-slot in-RAM `Q4PC` prefix cache with sticky L0 `system`-prompt anchor (`26–71×` faster warm TTFT) + 1-tap cache cleanup, optional `+0 B` RAM **`Swift-Qwen4`** reasoning overlay (`swift_attn_overlay_v4.q4sc`), `16 GB` Top-16 MoE guard, and OpenAI `"logprobs": true` / `"top_logprobs": 0..5` SSE support for local `DeepConf` / RSI workflows (`tools/harmony_rsi.py`).
- **Zero-Overhead Isolated `:engine` Architecture:** Runs native inference in `:engine` (`specialUse` FGS) with adaptive `1 s` busy / `30 s` idle monitoring, busy-only `PARTIAL_WAKE_LOCK`, and 15-minute idle auto-unload (or persistent mode for Hermes / Termux).
- **Flagship True-AMOLED Chat UX (`0.0%` Decode Overhead):** `#000000` AMOLED dark theme, `40 ms` SSE frame coalescing, zero 120 Hz spinners (draw-phase `500 ms` blink cursor), incremental Markdown renderer with language-tagged 1-tap `Copy Code` blocks, live `Thinking…` drawer auto-collapsing to `Thought for Xs` on the first answer token, `Fast (0) / Think (1536) / Deep (4096)` budgets, and O(1) repetition loop breaker.
- **Persistent On-Device History & Android Integrations:** Zero-bloat `SQLiteOpenHelper` chat history with search, date buckets, `.md` export, `Context Window Meter` (`85%` soft warning + `Summarize & Continue`), `"Ask Harmony"` (`ACTION_PROCESS_TEXT`), Share `text/image/video`, Static App Shortcuts (`New Chat`, `Photo Q&A`, `Toggle Local API`), 1-tap `Pin Quick Settings Tile`, and zero-permission on-device Voice Input (`RecognizerIntent`).
- **21 GB Resilient Downloads:** Android 14–16 `UserInitiatedDataTransferJob` (`UIDT`) primary + API 31–33 `WorkManager` fallback, 8-stream parallel `Range` resume with 32 MiB `.part.meta` checkpoints, pre-download `< 1 s` FastRPC NPU probe, `StorageManager` `+2 GiB` floor, and physical `MemTotal` virtual-RAM guard.
- **Google Play Compliant by Construction:** Dual flavors (`play`: `com.harmony.qwen4` `.aab` with ZERO banned/storage/mic/camera permissions; `sideload`: `com.harmony.qwen4.direct` `.apk`), mandatory 16 KB ELF & ZIP alignment (`zipalign -c -P 16 4`), in-app Generative AI **Flag Output**, and 0-download **Preview Demo** mode.

## 1-Command Build Instructions (JDK 21 + Android SDK 36)

Binary `.so` files are **never committed to git**. Instead, [`ENGINE_VERSION.json`](ENGINE_VERSION.json) pins exact SHA-256 hashes for `v0.6.0-arm29a` (`libharmony_engine.so`, `arm29a_wave11b_v81.so`, and `arm29a_wave11b_v79.so`).

### Mode 1: Fetch Prebuilt Engine Release (No Hexagon SDK / Docker Needed!)

```bash
# Linux / macOS
./build_apk.sh --fetch-engine

# Windows PowerShell
.\build_apk.ps1 -FetchEngine
```

### Mode 2: Build Against a Local `harmony-hexagon-v81` Checkout

```bash
# Linux / macOS
./build_apk.sh --engine-dir ../harmony-hexagon-v81

# Windows PowerShell
.\build_apk.ps1 -EngineDir ..\harmony-hexagon-v81
```

### Mode 3: Pure UI / JVM Development & Unit Tests (No Native Blobs)

```bash
# Linux / macOS
./build_apk.sh --cpu-ui-only

# Windows PowerShell
.\build_apk.ps1 -CpuUiOnly
```

## Shared Local OpenAI API (Hermes APK & Termux)

Start the engine in Harmony (or tap the **Harmony API** Quick Settings tile), then point any local OpenAI client to `http://127.0.0.1:8080/v1`:

```python
from openai import OpenAI

client = OpenAI(base_url="http://127.0.0.1:8080/v1", api_key="harmony-local")
resp = client.chat.completions.create(
    model="qwen4-35b-a3b",
    messages=[{"role": "user", "content": "Hello from Termux!"}],
    extra_body={"reasoning_effort": "medium", "thinking_budget": 1536},
    stream=True,
)
for chunk in resp:
    delta = chunk.choices[0].delta
    if getattr(delta, "content", None):
        print(delta.content, end="", flush=True)
```

## Play Store Compliance Kit

All Google Play Console declarations and policies live in [`play-store/`](play-store/):
- [`STORE_LISTING.md`](play-store/STORE_LISTING.md)
- [`PRIVACY_POLICY.md`](play-store/PRIVACY_POLICY.md)
- [`DATA_SAFETY_ANSWERS.md`](play-store/DATA_SAFETY_ANSWERS.md)
- [`FGS_SPECIAL_USE_DECLARATION.md`](play-store/FGS_SPECIAL_USE_DECLARATION.md)
- [`GENERATIVE_AI_COMPLIANCE.md`](play-store/GENERATIVE_AI_COMPLIANCE.md)

## License

Licensed under the [Apache License, Version 2.0](LICENSE). See [NOTICE](NOTICE) for connected repositories and third-party attributions.
