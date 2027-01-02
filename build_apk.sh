#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Standalone builder for "Harmony: Offline Private AI" (midhatn/harmony-android).
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")" && pwd)"
ENGINE_DIR=""
FETCH_ENGINE=0
ENGINE_TAG=""
CPU_UI_ONLY=0
SKIP_SHA=0
SKIP_TESTS=0
DEBUG_ONLY=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --engine-dir)    ENGINE_DIR="$2"; shift 2 ;;
    --fetch-engine)
      FETCH_ENGINE=1
      if [[ $# -ge 2 && "$2" != --* ]]; then ENGINE_TAG="$2"; shift 2; else shift; fi
      ;;
    --cpu-ui-only)    CPU_UI_ONLY=1; shift ;;
    --skip-sha-check) SKIP_SHA=1; shift ;;
    --skip-tests)     SKIP_TESTS=1; shift ;;
    --debug-only)     DEBUG_ONLY=1; shift ;;
    -h|--help)
      echo "Usage: $0 [--engine-dir <path> | --fetch-engine [tag] | --cpu-ui-only] [--skip-tests] [--debug-only]"
      exit 0
      ;;
    *) echo "Unknown argument: $1" >&2; exit 2 ;;
  esac
done

SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$SDK_DIR" || ! -d "$SDK_DIR" ]]; then
  echo "[build_apk] ERROR: Set ANDROID_HOME or ANDROID_SDK_ROOT to a valid Android SDK." >&2
  exit 1
fi
printf 'sdk.dir=%s\n' "$SDK_DIR" > "$REPO_ROOT/local.properties"

SHA_FLAG=()
if [[ "$SKIP_SHA" == "1" ]]; then SHA_FLAG+=(--skip-sha-check); fi

if [[ "$CPU_UI_ONLY" == "1" ]]; then
  echo "[build_apk] --cpu-ui-only mode: pure JVM/Compose UI build with zero native blobs."
elif [[ -n "$ENGINE_DIR" ]]; then
  bash "$REPO_ROOT/scripts/fetch_engine.sh" --engine-dir "$ENGINE_DIR" ${SHA_FLAG[@]+"${SHA_FLAG[@]}"}
elif [[ "$FETCH_ENGINE" == "1" ]]; then
  if [[ -n "$ENGINE_TAG" ]]; then
    bash "$REPO_ROOT/scripts/fetch_engine.sh" --tag "$ENGINE_TAG" ${SHA_FLAG[@]+"${SHA_FLAG[@]}"}
  else
    bash "$REPO_ROOT/scripts/fetch_engine.sh" ${SHA_FLAG[@]+"${SHA_FLAG[@]}"}
  fi
elif [[ ! -f "$REPO_ROOT/app/src/main/jniLibs/arm64-v8a/libharmony_engine.so" ]]; then
  echo "[build_apk] ERROR: No engine binaries staged. Pass --engine-dir <path>, --fetch-engine, or --cpu-ui-only." >&2
  exit 1
fi

TASKS=()
if [[ "$SKIP_TESTS" == "0" ]]; then TASKS+=(":app:testPlayDebugUnitTest" ":app:testSideloadDebugUnitTest"); fi
if [[ "$CPU_UI_ONLY" == "1" || "$DEBUG_ONLY" == "1" ]]; then
  TASKS+=(":app:assemblePlayDebug")
else
  TASKS+=(":app:lintVitalPlayRelease" ":app:assemblePlayDebug" ":app:assemblePlayDebugAndroidTest" ":app:assembleSideloadDebug" ":app:assemblePlayRelease" ":app:bundlePlayRelease" ":app:assembleSideloadRelease")
fi

chmod +x "$REPO_ROOT/gradlew"
(cd "$REPO_ROOT" && ./gradlew "${TASKS[@]}")

ZIPALIGN="$(ls -1d "$SDK_DIR"/build-tools/*/zipalign 2>/dev/null | sort -V | tail -n 1 || true)"
if [[ -z "$ZIPALIGN" ]]; then
  ZIPALIGN="$(command -v zipalign 2>/dev/null || true)"
fi
if [[ "${SKIP_ALIGN:-0}" == "1" ]]; then
  echo "[build_apk] WARNING: SKIP_ALIGN=1 set — 16 KB zipalign verification explicitly SKIPPED." >&2
elif [[ -z "$ZIPALIGN" || ! -x "$ZIPALIGN" ]]; then
  echo "[build_apk] ERROR: zipalign not found under $SDK_DIR/build-tools or PATH — 16 KB gate cannot run. Install Android build-tools or pass SKIP_ALIGN=1 to skip deliberately." >&2
  exit 1
else
  echo "[build_apk] Verifying 16 KB page alignment ($ZIPALIGN -c -P 16 4):"
  APK_COUNT=0
  while IFS= read -r apk; do
    [[ -z "$apk" ]] && continue
    APK_COUNT=$((APK_COUNT + 1))
    echo "  -> Checking $apk"
    "$ZIPALIGN" -c -P 16 4 "$apk" >/dev/null
  done < <(find "$REPO_ROOT/app/build/outputs/apk" -name '*.apk' | sort)
  if [[ "$APK_COUNT" -eq 0 ]]; then
    echo "[build_apk] ERROR: No built APKs found under $REPO_ROOT/app/build/outputs/apk for 16 KB verification." >&2
    exit 1
  fi
  echo "[build_apk] 16 KB zipalign verification PASSED for all $APK_COUNT APK(s)!"
fi

if [[ "${SKIP_SHA:-0}" != "1" && -f "$REPO_ROOT/scripts/verify_packaged_apk_elf.py" ]]; then
  READELF_BIN="$(ls -1d "$SDK_DIR"/ndk/*/toolchains/llvm/prebuilt/*/bin/llvm-readelf 2>/dev/null | sort -V | tail -n 1 || true)"
  ELF_ARGS=(--manifest "$REPO_ROOT/ENGINE_VERSION.json" --enforce-v5-purge)
  if [[ "$CPU_UI_ONLY" == "1" || "$DEBUG_ONLY" == "1" ]]; then
    ELF_ARGS+=(--allow-missing-required)
  fi
  if [[ -n "$READELF_BIN" && -x "$READELF_BIN" ]]; then
    ELF_ARGS+=(--readelf "$READELF_BIN")
  fi
  mapfile -t PKG_LIST < <(find "$REPO_ROOT/app/build/outputs/apk" "$REPO_ROOT/app/build/outputs/bundle" \( -name '*.apk' -o -name '*.aab' \) ! -name '*-androidTest.apk' 2>/dev/null | sort)
  if [[ "${#PKG_LIST[@]}" -gt 0 ]]; then
    echo "[build_apk] Running full-APK/AAB 16 KB ELF, DT_NEEDED & SHA-256 gate across ${#PKG_LIST[@]} artifact(s)..."
    for pkg in "${PKG_LIST[@]}"; do
      PKG_ELF_ARGS=("${ELF_ARGS[@]}")
      REL_PKG="${pkg#"$REPO_ROOT/app/build/outputs/"}"
      VARIANT_NAME=""
      if [[ "$REL_PKG" == apk/*/*/* ]]; then
        FLAVOR="${REL_PKG#apk/}"; FLAVOR="${FLAVOR%%/*}"
        BTYPE="${REL_PKG#apk/"$FLAVOR"/}"; BTYPE="${BTYPE%%/*}"
        VARIANT_NAME="${FLAVOR}${BTYPE^}"
      elif [[ "$REL_PKG" == bundle/*/* ]]; then
        VARIANT_NAME="${REL_PKG#bundle/}"; VARIANT_NAME="${VARIANT_NAME%%/*}"
      fi
      if [[ -n "$VARIANT_NAME" && -d "$REPO_ROOT/app/build/intermediates/stripped_native_libs/$VARIANT_NAME" ]]; then
        PKG_ELF_ARGS+=(--cmake-lib-dir "$REPO_ROOT/app/build/intermediates/stripped_native_libs/$VARIANT_NAME")
      else
        echo "[build_apk] ERROR: Missing per-variant stripped_native_libs dir for $pkg (resolved variant='$VARIANT_NAME')" >&2
        exit 1
      fi
      python3 -B "$REPO_ROOT/scripts/verify_packaged_apk_elf.py" "${PKG_ELF_ARGS[@]}" "$pkg"
    done
  fi
fi

echo "[build_apk] Built artifacts:"
find "$REPO_ROOT/app/build/outputs/apk" "$REPO_ROOT/app/build/outputs/bundle" \( -name '*.apk' -o -name '*.aab' \) 2>/dev/null | sort | while IFS= read -r f; do
  sz="$(stat -c%s "$f" 2>/dev/null || wc -c < "$f")"
  h="$(sha256sum "$f" | awk '{print $1}')"
  echo "$f ($sz B) SHA256=$h"
done
