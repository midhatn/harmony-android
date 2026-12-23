#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Stages and SHA-256-verifies native Harmony engine + Hexagon DSP `.so` binaries
# defined in ENGINE_VERSION.json from either a local harmony-hexagon-v81 checkout
# or GitHub Releases.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MANIFEST="$REPO_ROOT/ENGINE_VERSION.json"
ENGINE_DIR=""
TAG=""
SKIP_SHA=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --engine-dir) ENGINE_DIR="$2"; shift 2 ;;
    --tag)        TAG="$2"; shift 2 ;;
    --skip-sha-check) SKIP_SHA=1; shift ;;
    -h|--help)
      echo "Usage: $0 [--engine-dir <path/to/harmony-hexagon-v81>] [--tag <release-tag>] [--skip-sha-check]"
      exit 0
      ;;
    *) echo "Unknown argument: $1" >&2; exit 2 ;;
  esac
done

python3 - "$REPO_ROOT" "$MANIFEST" "$ENGINE_DIR" "$TAG" "$SKIP_SHA" <<'PY'
import hashlib, json, re, shutil, sys, tempfile, urllib.request
from pathlib import Path

repo_root = Path(sys.argv[1])
manifest = json.loads(Path(sys.argv[2]).read_text(encoding="utf-8"))
engine_dir = sys.argv[3].strip()
tag = sys.argv[4].strip() or manifest["engine_release_tag"]
skip_sha = sys.argv[5] == "1"
MAX_DOWNLOAD_BYTES = 128 * 1024 * 1024  # 128 MiB hard cap per native engine/OCR artifact
SHA256_RE = re.compile(r"^[0-9a-fA-F]{64}$")

def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with p.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()

def verify_and_stage(src: Path, dst_rel: str, expected_sha: str, required: bool) -> None:
    if not src.is_file():
        if required:
            raise SystemExit(f"Missing required engine binary: {src}")
        print(f"[fetch_engine] Optional binary missing, skipping: {src}")
        return
    actual = sha256_file(src)
    if not skip_sha:
        if not expected_sha or not SHA256_RE.match(expected_sha.strip()):
            raise SystemExit(
                f"Missing or malformed SHA-256 digest for {src.name}: {expected_sha!r} "
                "(fail-closed; pass --skip-sha-check to override locally)"
            )
        if actual != expected_sha.strip().lower():
            raise SystemExit(f"SHA-256 mismatch for {src.name}: expected {expected_sha}, got {actual}")
    dst = repo_root / dst_rel
    dst.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(src, dst)
    print(f"[fetch_engine] Verified & staged -> {dst_rel} ({dst.stat().st_size} B, SHA256={actual})")

arts = list(manifest["artifacts"].values())
seen_stages = {a["stage_relpath"] for a in arts}
# Day-One bare-metal Waraqa Arabic OCR engine + packed weights (fallback entries when manifest omits them)
for waraqa_art in (
    {
        "filename": "libharmony_ocr_engine.so",
        "local_relpath": "src_ocr/build/libharmony_ocr_engine.so",
        "stage_relpath": "app/src/main/jniLibs/arm64-v8a/libharmony_ocr_engine.so",
        "sha256": "fc5fca55a9d12c1512145f4c14832ce4642afc03eec555701be8149d18ef3dd1",
        "required": True,
    },
    {
        "filename": "waraqa_v1_q8.q4ocr",
        "local_relpath": "hw_quant/ocr/out/waraqa_v1_q8.q4ocr",
        "stage_relpath": "app/src/main/assets/waraqa/waraqa_v1_q8.q4ocr",
        "sha256": "764b34cffdcbf8c542738409bee86b0568e49387a353e13feeae38615b514c7a",
        "required": True,
    },
):
    if waraqa_art["stage_relpath"] not in seen_stages:
        arts.append(waraqa_art)

if engine_dir:
    base = Path(engine_dir).resolve()
    print(f"[fetch_engine] Staging from local engine repo: {base}")
    for art in arts:
        cand = base / art["local_relpath"]
        if not cand.is_file() and art.get("fallback_local_relpath"):
            cand = base / art["fallback_local_relpath"]
        verify_and_stage(cand, art["stage_relpath"], art.get("sha256", ""), bool(art["required"]))
else:
    engine_repo = str(manifest["engine_repo"]).rstrip("/")
    if not engine_repo.startswith("https://"):
        raise SystemExit(f"Refusing non-HTTPS engine_repo URL: {engine_repo!r}")
    base_url = f"{engine_repo}/releases/download/{tag}"
    print(f"[fetch_engine] Downloading engine release '{tag}' from {base_url}")
    with tempfile.TemporaryDirectory(prefix="harmony-engine-") as td:
        for art in arts:
            url = f"{base_url}/{art['filename']}"
            if not url.startswith("https://"):
                raise SystemExit(f"Refusing non-HTTPS artifact URL: {url!r}")
            dl = Path(td) / art["filename"]
            try:
                req = urllib.request.Request(url, headers={"User-Agent": "Harmony-Android-Build/1.0"})
                with urllib.request.urlopen(req, timeout=60) as resp, dl.open("wb") as out:
                    total = 0
                    while True:
                        chunk = resp.read(1 << 20)
                        if not chunk:
                            break
                        total += len(chunk)
                        if total > MAX_DOWNLOAD_BYTES:
                            raise ValueError(f"Download exceeded {MAX_DOWNLOAD_BYTES} B safety cap")
                        out.write(chunk)
            except Exception as exc:
                if art["required"]:
                    raise SystemExit(f"Failed downloading required artifact {url}: {exc}")
                print(f"[fetch_engine] Optional artifact unavailable at {url}, skipping.")
                continue
            verify_and_stage(dl, art["stage_relpath"], art.get("sha256", ""), bool(art["required"]))

assets_ev = repo_root / "app/src/main/assets/ENGINE_VERSION.json"
assets_ev.parent.mkdir(parents=True, exist_ok=True)
shutil.copy2(Path(sys.argv[2]), assets_ev)
print("[fetch_engine] Synced ENGINE_VERSION.json -> app/src/main/assets/ENGINE_VERSION.json")
PY
