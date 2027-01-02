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
import hashlib, json, os, re, shutil, sys, tempfile, urllib.request, zipfile
from pathlib import Path

repo_root = Path(sys.argv[1])
manifest = json.loads(Path(sys.argv[2]).read_text(encoding="utf-8"))
engine_dir = sys.argv[3].strip()
tag = sys.argv[4].strip() or manifest["engine_release_tag"]
skip_sha = sys.argv[5] == "1"
MAX_DOWNLOAD_BYTES = 128 * 1024 * 1024  # 128 MiB hard cap per native engine/OCR artifact
MAX_SYMBOL_MEMBER_BYTES = 64 * 1024 * 1024
MAX_SYMBOL_TOTAL_BYTES = 256 * 1024 * 1024
SHA256_RE = re.compile(r"^[0-9a-fA-F]{64}$")
SAFE_BASENAME_RE = re.compile(r"^[A-Za-z0-9._-]+$")
SAFE_TAG_RE = re.compile(r"^[A-Za-z0-9._+-]+$")
SYMBOL_MEMBER_RE = re.compile(r"^(arm64-v8a|armeabi-v7a|x86_64|x86)/[A-Za-z0-9._-]+\.so\.(dbg|sym)$")
DEFAULT_SYMBOLS_FILENAME = "harmony-native-debug-symbols-arm64-v8a.zip"
SYMBOLS_STAGE_DIR = "app/src/main/nativeDebugSymbols"
SYMBOLS_ARCHIVE_STAGE = "app/build/harmony-engine-symbols/harmony-native-debug-symbols-arm64-v8a.zip"

repo_root_resolved = repo_root.resolve()

def confine_path(root: Path, rel: str, label: str) -> Path:
    if not rel or os.path.isabs(rel) or "\\" in rel:
        raise SystemExit(f"Refusing unsafe relative path for {label}: {rel!r}")
    parts = Path(rel).parts
    if any(p in ("", ".", "..") for p in parts):
        raise SystemExit(f"Refusing path traversal in {label}: {rel!r}")
    target = (root / rel).resolve()
    try:
        target.relative_to(root.resolve())
    except ValueError:
        raise SystemExit(f"Refusing path escaping root for {label}: {rel!r}")
    return target

def validate_basename(name: str, label: str) -> str:
    if not name or not SAFE_BASENAME_RE.match(name) or name in (".", ".."):
        raise SystemExit(f"Refusing unsafe {label}: {name!r}")
    return name

class _HttpsOnlyRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if not str(newurl).lower().startswith("https://"):
            raise ValueError(f"Refusing non-HTTPS redirect target: {newurl!r}")
        return super().redirect_request(req, fp, code, msg, headers, newurl)

_HTTPS_OPENER = urllib.request.build_opener(_HttpsOnlyRedirectHandler())

def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with p.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()

def verify_digest(src: Path, expected_sha: str) -> str:
    actual = sha256_file(src)
    if not skip_sha:
        if not expected_sha or not SHA256_RE.match(expected_sha.strip()):
            raise SystemExit(
                f"Missing or malformed SHA-256 digest for {src.name}: {expected_sha!r} "
                "(fail-closed; pass --skip-sha-check to override locally)"
            )
        if actual != expected_sha.strip().lower():
            raise SystemExit(f"SHA-256 mismatch for {src.name}: expected {expected_sha}, got {actual}")
    return actual

def verify_and_stage(src: Path, dst_rel: str, expected_sha: str, required: bool) -> None:
    if not src.is_file():
        if required:
            raise SystemExit(f"Missing required engine binary: {src}")
        print(f"[fetch_engine] Optional binary missing, skipping: {src}")
        return
    actual = verify_digest(src, expected_sha)
    dst = confine_path(repo_root_resolved, dst_rel, "stage_relpath")
    dst.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(src, dst)
    print(f"[fetch_engine] Verified & staged -> {dst_rel} ({dst.stat().st_size} B, SHA256={actual})")

def clear_staged_symbols() -> None:
    stage_dir = repo_root_resolved / SYMBOLS_STAGE_DIR
    if stage_dir.exists():
        shutil.rmtree(stage_dir)
    archive_dst = repo_root_resolved / SYMBOLS_ARCHIVE_STAGE
    if archive_dst.is_file():
        archive_dst.unlink()

def verify_and_stage_symbols_zip(src: Path, expected_sha: str, required: bool) -> None:
    if not src.is_file():
        clear_staged_symbols()
        if required:
            raise SystemExit(f"Missing required native debug symbols archive: {src}")
        print(f"[fetch_engine] Optional native debug symbols archive missing, skipping: {src}")
        return
    actual = verify_digest(src, expected_sha)
    stage_dir = repo_root_resolved / SYMBOLS_STAGE_DIR
    stage_dir.parent.mkdir(parents=True, exist_ok=True)
    tmp_stage = Path(tempfile.mkdtemp(prefix=".nativeDebugSymbols-stage-", dir=str(stage_dir.parent)))
    extracted = 0
    total_bytes = 0
    try:
        with zipfile.ZipFile(src, "r") as zf:
            for info in zf.infolist():
                if info.is_dir():
                    continue
                name = info.filename.replace("\\", "/")
                if not SYMBOL_MEMBER_RE.match(name):
                    raise SystemExit(f"Refusing unexpected entry in native debug symbols zip: {info.filename!r}")
                # Reject symlinks (Unix S_IFLNK = 0o120000)
                if ((info.external_attr >> 16) & 0o170000) == 0o120000:
                    raise SystemExit(f"Refusing symlink entry in native debug symbols zip: {info.filename!r}")
                if info.file_size <= 0 or info.file_size > MAX_SYMBOL_MEMBER_BYTES:
                    raise SystemExit(f"Invalid member size in native debug symbols zip ({name}: {info.file_size} B)")
                out_path = confine_path(tmp_stage, name, "symbol_member")
                out_path.parent.mkdir(parents=True, exist_ok=True)
                entry_bytes = 0
                magic_prefix = bytearray()
                with zf.open(info, "r") as member_in, out_path.open("wb") as member_out:
                    while True:
                        chunk = member_in.read(1 << 20)
                        if not chunk:
                            break
                        if len(magic_prefix) < 4:
                            magic_prefix.extend(chunk[: 4 - len(magic_prefix)])
                        entry_bytes += len(chunk)
                        if entry_bytes > MAX_SYMBOL_MEMBER_BYTES:
                            raise SystemExit(
                                f"Native debug symbol member {name} exceeded {MAX_SYMBOL_MEMBER_BYTES} B actual-byte cap"
                            )
                        total_bytes += len(chunk)
                        if total_bytes > MAX_SYMBOL_TOTAL_BYTES:
                            raise SystemExit(f"Native debug symbols zip exceeded {MAX_SYMBOL_TOTAL_BYTES} B safety cap")
                        member_out.write(chunk)
                if entry_bytes <= 0 or bytes(magic_prefix[:4]) != b"\x7fELF":
                    raise SystemExit(f"Non-ELF payload in native debug symbols zip: {name}")
                extracted += 1
        if extracted == 0:
            raise SystemExit(f"Native debug symbols archive contained zero valid .so.dbg/.so.sym entries: {src}")
        if stage_dir.exists():
            shutil.rmtree(stage_dir)
        tmp_stage.rename(stage_dir)
    except BaseException:
        if tmp_stage.exists():
            shutil.rmtree(tmp_stage, ignore_errors=True)
        raise
    archive_dst = repo_root_resolved / SYMBOLS_ARCHIVE_STAGE
    archive_dst.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(src, archive_dst)
    print(
        f"[fetch_engine] Verified & staged {extracted} native debug symbol file(s) -> {SYMBOLS_STAGE_DIR} "
        f"({src.stat().st_size} B zip, SHA256={actual})"
    )

raw_artifacts = manifest.get("artifacts", {})
symbols_art = raw_artifacts.get("native_debug_symbols") or manifest.get("native_debug_symbols")
if not tag or not SAFE_TAG_RE.match(tag):
    raise SystemExit(f"Refusing invalid release tag: {tag!r}")
enforce_v5_purge = (os.environ.get("HARMONY_ENFORCE_V5_PURGE", "").strip() == "1") or (
    not tag.startswith("v4.")
)
PURGED_V5_DEFAULT_PATHS = {
    "reflex_jni_arm64": "app/src/main/jniLibs/arm64-v8a/libharmony_reflex_engine.so",
    "waraqa_ocr_model": "app/src/main/assets/waraqa/waraqa_v1_q8.q4ocr",
}
PURGED_V5_KEYS = set(PURGED_V5_DEFAULT_PATHS.keys())
if enforce_v5_purge:
    for purged_key, default_rel in PURGED_V5_DEFAULT_PATHS.items():
        purged_art = raw_artifacts.get(purged_key)
        stale_rel = (
            str(purged_art["stage_relpath"])
            if isinstance(purged_art, dict) and purged_art.get("stage_relpath")
            else default_rel
        )
        stale_dst = confine_path(repo_root_resolved, stale_rel, purged_key)
        if stale_dst.is_file():
            stale_dst.unlink()
            print(f"[fetch_engine] Purged stale legacy v4 artifact: {stale_rel}")
arts = [
    v
    for k, v in raw_artifacts.items()
    if k != "native_debug_symbols" and not (enforce_v5_purge and k in PURGED_V5_KEYS)
]
# Day-One bare-metal Waraqa Arabic OCR JNI engine must come strictly from ENGINE_VERSION.json
# (waraqa_v1_q8.q4ocr weights are unbundled in v5.0 Core Pack; never hardcode stale SHA-256 digests).
for req_key, req_filename in (
    ("ocr_jni_arm64", "libharmony_ocr_engine.so"),
):
    req_art = raw_artifacts.get(req_key)
    if not isinstance(req_art, dict) or req_art.get("filename") != req_filename:
        raise SystemExit(
            f"Missing required Day-One Waraqa OCR artifact in ENGINE_VERSION.json: "
            f"artifacts.{req_key} ({req_filename})"
        )
    if not bool(req_art.get("required", False)):
        raise SystemExit(
            f"ENGINE_VERSION.json must mark artifacts.{req_key} ({req_filename}) as required=true"
        )

def download_file(url: str, dst: Path) -> None:
    if not url.lower().startswith("https://"):
        raise SystemExit(f"Refusing non-HTTPS artifact URL: {url!r}")
    req = urllib.request.Request(url, headers={"User-Agent": "Harmony-Android-Build/1.0"})
    with _HTTPS_OPENER.open(req, timeout=60) as resp, dst.open("wb") as out:
        final_url = str(resp.geturl() or "")
        if not final_url.lower().startswith("https://"):
            raise ValueError(f"Refusing non-HTTPS final response URL: {final_url!r}")
        total = 0
        while True:
            chunk = resp.read(1 << 20)
            if not chunk:
                break
            total += len(chunk)
            if total > MAX_DOWNLOAD_BYTES:
                raise ValueError(f"Download exceeded {MAX_DOWNLOAD_BYTES} B safety cap")
            out.write(chunk)

if engine_dir:
    base = Path(engine_dir).resolve()
    print(f"[fetch_engine] Staging from local engine repo: {base}")
    for art in arts:
        cand = confine_path(base, str(art["local_relpath"]), "local_relpath")
        if not cand.is_file() and art.get("fallback_local_relpath"):
            cand = confine_path(base, str(art["fallback_local_relpath"]), "fallback_local_relpath")
        verify_and_stage(cand, art["stage_relpath"], art.get("sha256", ""), bool(art["required"]))
    if isinstance(symbols_art, dict):
        sym_name = validate_basename(str(symbols_art.get("filename") or DEFAULT_SYMBOLS_FILENAME), "symbols filename")
        sym_rel = str(symbols_art.get("local_relpath") or f"dist/{sym_name}")
        verify_and_stage_symbols_zip(
            confine_path(base, sym_rel, "symbols local_relpath"),
            symbols_art.get("sha256", ""),
            bool(symbols_art.get("required", False)),
        )
    elif skip_sha:
        local_sym = base / "dist" / DEFAULT_SYMBOLS_FILENAME
        if local_sym.is_file():
            verify_and_stage_symbols_zip(local_sym, "", False)
        else:
            clear_staged_symbols()
            print(f"[fetch_engine] Optional local debug symbols archive not found at {local_sym}, skipping.")
    else:
        clear_staged_symbols()
else:
    engine_repo = str(manifest["engine_repo"]).rstrip("/")
    if not engine_repo.lower().startswith("https://"):
        raise SystemExit(f"Refusing non-HTTPS engine_repo URL: {engine_repo!r}")
    base_url = f"{engine_repo}/releases/download/{tag}"
    print(f"[fetch_engine] Downloading engine release '{tag}' from {base_url}")
    with tempfile.TemporaryDirectory(prefix="harmony-engine-") as td:
        for art in arts:
            art_name = validate_basename(str(art["filename"]), "artifact filename")
            url = f"{base_url}/{art_name}"
            dl = Path(td) / art_name
            try:
                download_file(url, dl)
            except Exception as exc:
                if art["required"]:
                    raise SystemExit(f"Failed downloading required artifact {url}: {exc}")
                print(f"[fetch_engine] Optional artifact unavailable at {url}, skipping.")
                continue
            verify_and_stage(dl, art["stage_relpath"], art.get("sha256", ""), bool(art["required"]))
        if isinstance(symbols_art, dict):
            sym_name = validate_basename(str(symbols_art.get("filename") or DEFAULT_SYMBOLS_FILENAME), "symbols filename")
            sym_url = f"{base_url}/{sym_name}"
            sym_dl = Path(td) / sym_name
            sym_req = bool(symbols_art.get("required", False))
            try:
                download_file(sym_url, sym_dl)
            except Exception as exc:
                clear_staged_symbols()
                if sym_req:
                    raise SystemExit(f"Failed downloading required debug symbols {sym_url}: {exc}")
                print(f"[fetch_engine] Optional native debug symbols unavailable at {sym_url}, skipping.")
            else:
                verify_and_stage_symbols_zip(sym_dl, symbols_art.get("sha256", ""), sym_req)
        else:
            clear_staged_symbols()
            print(
                f"[fetch_engine] Optional native debug symbols archive not pinned in ENGINE_VERSION.json "
                f"for '{tag}', skipping."
            )

assets_ev = repo_root / "app/src/main/assets/ENGINE_VERSION.json"
assets_ev.parent.mkdir(parents=True, exist_ok=True)
shutil.copy2(Path(sys.argv[2]), assets_ev)
print("[fetch_engine] Synced ENGINE_VERSION.json -> app/src/main/assets/ENGINE_VERSION.json")
PY
