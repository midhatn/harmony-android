#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""
Deterministic generator & License-Firewall gate for `MidhatN/Harmony-v5` Hugging Face manifests:
  1. `harmony_v5_core_pack.json`  (`schema = "harmony_core_pack_manifest_v2"`)
  2. `manifest.json`              (`schema = "harmony_v5_manifest_v2"`)
  3. `manifests/SHA256SUMS.json`  (`schema = "harmony_v5_sha256sums_v2"`)

Guardrails enforced fail-closed:
  - Target repo MUST be `MidhatN/Harmony-v5` (NEVER overwrites immutable `MidhatN/Harmony-v4`!).
  - Strict License Firewall: ONLY `Apache-2.0`, `MIT`, `BSD-2-Clause`, `BSD-3-Clause`,
    `CC-BY-3.0`, `SIL-OFL-1.1`, `SIL-OFL-1.1-and-MIT`. Hard-fails on OpenRAIL-M, GPL/AGPL,
    NC, WIDER-FACE YuNet, VoxBlink2, AudarAI, or banned filenames (`supertonic3*`, `yunet*`,
    `nuqta_08b*`, `qwen35_0.8b_reflex*`, `BIGSCIENCE_OPEN_RAIL_M.txt`).
  - Validates exact 64-hex SHA-256, `bytes > 0`, path-traversal safety, required 6 Core roles,
    `min_engine_version` semver, and non-empty `format_features`.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import pathlib
import re
import sys
import tempfile
import urllib.parse
from typing import Any, Dict, List, Optional, Sequence, Set

TARGET_HF_REPO = "MidhatN/Harmony-v5"
TARGET_HF_BASE_URL = f"https://huggingface.co/{TARGET_HF_REPO}/resolve/main/"
IMMUTABLE_V4_REPO = "MidhatN/Harmony-v4"

CORE_PACK_MANIFEST_SCHEMA_V2 = "harmony_core_pack_manifest_v2"
HUB_MANIFEST_SCHEMA_V2 = "harmony_v5_manifest_v2"
SHA256SUMS_SCHEMA_V2 = "harmony_v5_sha256sums_v2"

ALLOWED_LICENSES: Set[str] = {
    "Apache-2.0",
    "MIT",
    "BSD-2-Clause",
    "BSD-3-Clause",
    "CC-BY-3.0",
    "SIL-OFL-1.1",
    "SIL-OFL-1.1-and-MIT",
}

BANNED_FILENAME_SUBSTRINGS: tuple[str, ...] = (
    "supertonic3",
    "bigscience_open_rail",
    "yunet",
    "audarai",
    "audar_tts",
    "silma_tts",
    "qwen3_asr",
    "nuqta_08b",
    "qwen35_0.8b_reflex",
    "ming_image",
    "ming_bailing",
    "redimnet2-plus",
    "vb2+",
    "realesrgan",
    "basicsr",
    "tiny-voca",
    "tiny_voca",
)

REQUIRED_CORE_ROLES: Set[str] = {
    "llm_trunk",
    "engram_table",
    "vision_vit",
    "arabic_ocr",
    "speculative_drafter",
    "tokenizer",
}

DEFAULT_FORMAT_FEATURES: List[str] = [
    "fitq_2.0.7",
    "exact_block_float",
    "q4ep_v1",
    "q4pr_v1",
    "dflash2_gu64",
    "q4ws_v1",
    "hqur_v1",
    "q4ocr_v1",
    "q4sc_w2_fwht128",
    "q4vp_frspec",
    "q4ac_v1",
    "q4v_27l",
    "q4e2_page4k_q4",
]

DEFAULT_REPLACES_LEGACY_FILES: List[str] = [
    "Qwen4-35B-A3B-Harmony-V41-2.02bpw-srow180.q4rm",
    "Qwen4-35B-A3B-Harmony-V7-FITQ2.q4rm",
    "expert_perm_bpw20_srow180.q4ep",
    "expert_freq_bpw20_srow180.q4p",
    "oceanz_dflash2_v41_gu64.q4d",
    "dflash2_harmony_v7_bilingual.q4d",
    "lm_head_2bit_fwht128_v41_bpw225_canonical.q4sc",
    "lm_head_2bit_fwht128_v41_bpw225_canonical.q4sc.json",
    "q4ac_v7_gsp.bin",
    "frspec_vocab_perm_65536.q4vp",
    "nuqta_08b_harmony_v8_uthmani_v6_q8.q4vo",
    "qwen35_0.8b_reflex_v1.q4rf",
    "supertonic3_q8.q4aud",
    "supertonic3_q4.q4aud",
    "yunet_q8.q4aud",
]

SEMVER_RE = re.compile(r"^\d+\.\d+\.\d+$")
HEX64_RE = re.compile(r"^[0-9a-f]{64}$")


def sha256_file(path: pathlib.Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def validate_entry_hygiene(entry: Dict[str, Any]) -> None:
    rel = str(entry.get("relative_path") or entry.get("filename") or "").strip().lstrip("/")
    rel_unquoted = urllib.parse.unquote(rel)
    rel_unquoted2 = urllib.parse.unquote(rel_unquoted)
    for candidate in (rel, rel_unquoted, rel_unquoted2):
        if (
            not candidate
            or ".." in candidate
            or "\\" in candidate
            or "://" in candidate
            or "?" in candidate
            or "#" in candidate
            or candidate.startswith("/")
            or any(ch.isspace() or ord(ch) < 0x20 or ord(ch) == 0x7F for ch in candidate)
        ):
            raise ValueError(f"Unsafe relative_path: {rel!r}")
    lower_rel = rel.lower()
    for bad in BANNED_FILENAME_SUBSTRINGS:
        if bad in lower_rel:
            raise ValueError(f"LICENSE / PURGE FIREWALL VIOLATION: banned artifact '{rel}' (matched '{bad}')")
    lic = str(entry.get("license") or "").strip()
    if lic not in ALLOWED_LICENSES:
        raise ValueError(
            f"LICENSE FIREWALL VIOLATION for '{rel}': license {lic!r} not in allowlist {sorted(ALLOWED_LICENSES)}"
        )
    size = int(entry.get("size_bytes") or entry.get("bytes") or 0)
    if size <= 0:
        raise ValueError(f"Invalid size_bytes={size} for '{rel}'")
    sha = str(entry.get("sha256") or "").strip().lower()
    if not HEX64_RE.match(sha):
        raise ValueError(f"Invalid 64-hex sha256={sha!r} for '{rel}'")


def build_manifests(
    spec: Dict[str, Any],
    *,
    stage_dir: Optional[pathlib.Path] = None,
) -> tuple[Dict[str, Any], Dict[str, Any], Dict[str, Any]]:
    hf_repo = str(spec.get("hf_repo") or TARGET_HF_REPO).strip()
    if hf_repo == IMMUTABLE_V4_REPO:
        raise ValueError(f"REFUSING to write to immutable legacy repo '{IMMUTABLE_V4_REPO}'!")
    if hf_repo != TARGET_HF_REPO:
        raise ValueError(f"Unexpected hf_repo {hf_repo!r} (expected '{TARGET_HF_REPO}')")

    release = str(spec.get("release") or "v5.0.0").strip()
    min_engine_version = str(spec.get("min_engine_version") or "5.0.0").strip()
    if not SEMVER_RE.match(min_engine_version):
        raise ValueError(f"Invalid min_engine_version semver: {min_engine_version!r}")

    format_features = [str(f).strip() for f in (spec.get("format_features") or DEFAULT_FORMAT_FEATURES) if str(f).strip()]
    if not format_features:
        raise ValueError("format_features must be non-empty")

    replaces_legacy = [
        str(f).strip() for f in (spec.get("replaces_legacy_files") or DEFAULT_REPLACES_LEGACY_FILES) if str(f).strip()
    ]

    raw_files: List[Dict[str, Any]] = list(spec.get("files") or [])
    if not raw_files:
        raise ValueError("Spec contains zero files")

    hub_files: List[Dict[str, Any]] = []
    sha_map: Dict[str, Dict[str, Any]] = {}
    core_artifacts: List[Dict[str, Any]] = []
    seen_rel: Set[str] = set()
    trunk_sha = ""
    trunk_bytes = 0

    for item in raw_files:
        rel = str(item.get("relative_path") or item.get("filename") or "").strip().lstrip("/")
        if rel in seen_rel:
            raise ValueError(f"Duplicate relative_path in spec: {rel}")
        seen_rel.add(rel)

        merged = dict(item)
        if stage_dir is not None:
            fp = stage_dir / rel
            if not fp.is_file():
                raise ValueError(f"Missing staged file on disk: {fp}")
            merged["size_bytes"] = fp.stat().st_size
            merged["sha256"] = sha256_file(fp)

        validate_entry_hygiene(merged)
        fname = pathlib.PurePosixPath(rel).name
        size_bytes = int(merged.get("size_bytes") or merged.get("bytes"))
        sha = str(merged["sha256"]).strip().lower()
        pack = str(merged.get("pack") or ("core" if rel.startswith("core/") else "voice" if rel.startswith("voice/") else "image")).strip()
        role = str(merged.get("role") or "").strip()
        lic = str(merged["license"]).strip()

        comp_name = str(merged.get("companion_filename") or "").strip()
        comp_sz = int(merged.get("companion_size_bytes") or 0)
        comp_sha = str(merged.get("companion_sha256") or "").strip().lower()
        comp_rel = ""
        if fname.lower().endswith(".q4sc") and not comp_name:
            raise ValueError(
                f"FAIL-CLOSED: .q4sc overlay '{rel}' MUST declare companion_filename '<name>.q4sc.json' "
                "(native q4-npu aborts rc=-2 without sibling .q4sc.json)"
            )
        if comp_name:
            if "/" in comp_name or "\\" in comp_name or ".." in comp_name or "://" in comp_name:
                raise ValueError(f"Unsafe companion_filename for {rel}: {comp_name!r}")
            comp_rel = f"{pathlib.PurePosixPath(rel).parent.as_posix()}/{comp_name}" if "/" in rel else comp_name
            if stage_dir is not None:
                comp_fp = stage_dir / comp_rel
                if not comp_fp.is_file():
                    raise ValueError(f"Missing companion file on disk: {comp_fp}")
                comp_sz = comp_fp.stat().st_size
                comp_sha = sha256_file(comp_fp)
            if comp_sz <= 0 or not HEX64_RE.match(comp_sha):
                raise ValueError(
                    f"Invalid companion metadata for {rel}: {comp_name} ({comp_sz} B, {comp_sha})"
                )

        hub_entry: Dict[str, Any] = {
            "id": str(merged.get("id") or fname.rsplit(".", 1)[0]),
            "name": str(merged.get("name") or fname),
            "filename": rel,
            "role": role,
            "pack": pack,
            "release": str(merged.get("release") or release),
            "size_bytes": size_bytes,
            "sha256": sha,
            "description": str(merged.get("description") or fname),
            "license": lic,
            "required": bool(merged.get("required", pack == "core")),
            "recommended": bool(merged.get("recommended", pack == "core")),
        }
        if comp_name:
            hub_entry["companion_filename"] = comp_name
            hub_entry["companion_size_bytes"] = comp_sz
            hub_entry["companion_sha256"] = comp_sha
        hub_files.append(hub_entry)

        sha_map[rel] = {
            "pack": pack,
            "role": role,
            "size_bytes": size_bytes,
            "sha256": sha,
            "license": lic,
        }
        if comp_name and comp_rel:
            sha_map[comp_rel] = {
                "pack": pack,
                "role": role,
                "size_bytes": comp_sz,
                "sha256": comp_sha,
                "license": lic,
            }

        if pack == "core" and merged.get("include_in_core_pack", True):
            core_role = str(merged.get("core_manifest_role") or role)
            if core_role == "llm_trunk":
                trunk_sha = sha
                trunk_bytes = size_bytes
            core_art: Dict[str, Any] = {
                "id": hub_entry["id"],
                "role": core_role,
                "required": bool(merged.get("required", True)),
                "filename": fname,
                "bytes": size_bytes,
                "sha256": sha,
                "relative_path": rel,
                "license": lic,
                "description": hub_entry["description"],
            }
            if comp_name:
                core_art["companion_filename"] = comp_name
                core_art["companion_size_bytes"] = comp_sz
                core_art["companion_sha256"] = comp_sha
            core_artifacts.append(core_art)

    present_roles = {str(a["role"]).lower() for a in core_artifacts}
    missing_roles = sorted(REQUIRED_CORE_ROLES - present_roles)
    total_core_bytes = sum(int(a["bytes"]) + int(a.get("companion_size_bytes", 0)) for a in core_artifacts)

    core_pack_manifest: Dict[str, Any] = {
        "schema": CORE_PACK_MANIFEST_SCHEMA_V2,
        "pack_id": str(spec.get("pack_id") or "core_ai_v5_harmony"),
        "pack_tier": "mandatory_core",
        "display_name": str(spec.get("display_name") or "Harmony v5.0 Core"),
        "version": release,
        "fitq_version": str(spec.get("fitq_version") or "2.0.7-feed-heal"),
        "hf_repo": hf_repo,
        "hf_revision": "main",
        "min_engine_version": min_engine_version,
        "format_features": format_features,
        "replaces_legacy_files": replaces_legacy,
        "max_trunk_q4rm_bytes": trunk_bytes,
        "total_bytes": total_core_bytes,
        "fitq2_weights_sha256": trunk_sha,
        "missing_required_roles": missing_roles,
        "ready_for_1click_download": len(missing_roles) == 0 and len(core_artifacts) > 0,
        "artifacts": core_artifacts,
    }

    hub_manifest: Dict[str, Any] = {
        "schema": HUB_MANIFEST_SCHEMA_V2,
        "repository": hf_repo,
        "release": release,
        "min_engine_version": min_engine_version,
        "format_features": format_features,
        "base_url": TARGET_HF_BASE_URL,
        "files": hub_files,
    }

    sha256sums_manifest: Dict[str, Any] = {
        "schema": SHA256SUMS_SCHEMA_V2,
        "repository": hf_repo,
        "release": release,
        "min_engine_version": min_engine_version,
        "files": sha_map,
    }

    return core_pack_manifest, hub_manifest, sha256sums_manifest


def run_self_test() -> None:
    sha = "a" * 64
    base_spec = {
        "hf_repo": TARGET_HF_REPO,
        "release": "v5.0.0",
        "min_engine_version": "5.0.0",
        "format_features": DEFAULT_FORMAT_FEATURES,
        "files": [
            {"id": "trunk_v5", "relative_path": "core/Qwen4-35B-A3B-Harmony-V50-2.02bpw.q4rm", "role": "trunk", "core_manifest_role": "llm_trunk", "pack": "core", "size_bytes": 9_687_793_664, "sha256": sha, "license": "Apache-2.0"},
            {"id": "engram_q4", "relative_path": "core/engram_page4k_q4.q4e2", "role": "engram", "core_manifest_role": "engram_table", "pack": "core", "size_bytes": 10_570_530_816, "sha256": sha, "license": "Apache-2.0"},
            {"id": "vision_27l", "relative_path": "core/qwen4_vision_q8.q4v", "role": "vision", "core_manifest_role": "vision_vit", "pack": "core", "size_bytes": 480_382_976, "sha256": sha, "license": "Apache-2.0"},
            {"id": "waraqa_turath", "relative_path": "core/waraqa_turath_h96_q8.q4ocr", "role": "ocr_pack", "core_manifest_role": "arabic_ocr", "pack": "core", "size_bytes": 35_021_728, "sha256": sha, "license": "Apache-2.0"},
            {"id": "dflash2_v5", "relative_path": "core/dflash2_harmony_v50_ar_w4q8.q4d", "role": "dflash2", "core_manifest_role": "speculative_drafter", "pack": "core", "size_bytes": 275_714_048, "sha256": sha, "license": "Apache-2.0"},
            {"id": "tokenizer", "relative_path": "core/tokenizer.q4t", "role": "tokenizer", "core_manifest_role": "tokenizer", "pack": "core", "size_bytes": 6_074_368, "sha256": sha, "license": "Apache-2.0"},
            {"id": "hqur_v1", "relative_path": "core/hqur_v1.q4qr", "role": "quran_db", "core_manifest_role": "quran_db", "pack": "core", "size_bytes": 321_532, "sha256": sha, "license": "CC-BY-3.0"},
            {"id": "lm_head_w2_v50", "relative_path": "core/lm_head_2bit_fwht128_v50.q4sc", "role": "overlay", "core_manifest_role": "lm_head_overlay", "pack": "core", "size_bytes": 127_636_480, "sha256": sha, "companion_filename": "lm_head_2bit_fwht128_v50.q4sc.json", "companion_size_bytes": 1_152, "companion_sha256": "b" * 64, "license": "Apache-2.0"},
            {"id": "ace_gsp_v50", "relative_path": "core/q4ac_v50_gsp.bin", "role": "profile", "core_manifest_role": "ace_gsp", "pack": "core", "size_bytes": 20_736, "sha256": sha, "license": "Apache-2.0"},
            {"id": "cohere_nano", "relative_path": "voice/cohere_transcribe_2_nano_q4q8.q4aud", "role": "audio_pack", "pack": "voice", "size_bytes": 294_189_952, "sha256": sha, "license": "Apache-2.0"},
            {"id": "smart_turn_v32", "relative_path": "voice/smart_turn_v32_i8.q4st", "role": "audio_pack", "pack": "voice", "size_bytes": 8_289_280, "sha256": sha, "license": "BSD-2-Clause"},
            {"id": "facedet_openimages", "relative_path": "voice/facedet_openimages_q8.q4aud", "role": "audio_pack", "pack": "voice", "size_bytes": 120_000, "sha256": sha, "license": "Apache-2.0"},
        ],
    }

    core_m, hub_m, sum_m = build_manifests(base_spec)
    assert core_m["schema"] == CORE_PACK_MANIFEST_SCHEMA_V2
    assert core_m["hf_repo"] == TARGET_HF_REPO
    assert core_m["min_engine_version"] == "5.0.0"
    assert core_m["ready_for_1click_download"] is True
    assert core_m["missing_required_roles"] == []
    assert len(core_m["artifacts"]) == 9
    assert hub_m["schema"] == HUB_MANIFEST_SCHEMA_V2
    assert len(hub_m["files"]) == 12
    # 12 primary files + 1 sibling .q4sc.json companion explicitly pinned in SHA256SUMS.json
    assert len(sum_m["files"]) == 13
    assert "core/lm_head_2bit_fwht128_v50.q4sc.json" in sum_m["files"]
    assert sum_m["files"]["core/lm_head_2bit_fwht128_v50.q4sc.json"]["sha256"] == "b" * 64
    assert "core/q4ac_v50_gsp.bin" in sum_m["files"]

    # Fail closed if a .q4sc overlay omits its sibling .q4sc.json companion
    no_comp_spec = dict(
        base_spec,
        files=[
            {k: v for k, v in f.items() if not k.startswith("companion_")}
            if f["id"] == "lm_head_w2_v50"
            else f
            for f in base_spec["files"]
        ],
    )
    try:
        build_manifests(no_comp_spec)
        raise AssertionError("Expected .q4sc without companion_filename to fail closed")
    except ValueError as exc:
        assert "companion_filename" in str(exc)

    # Refuse immutable MidhatN/Harmony-v4
    bad_repo = dict(base_spec, hf_repo=IMMUTABLE_V4_REPO)
    try:
        build_manifests(bad_repo)
        raise AssertionError("Expected immutable Harmony-v4 write to fail")
    except ValueError as exc:
        assert "immutable legacy repo" in str(exc)

    # Refuse OpenRAIL-M / Supertonic-3
    bad_rail = json.loads(json.dumps(base_spec))
    bad_rail["files"].append(
        {"id": "st3", "relative_path": "voice/supertonic3_q8.q4aud", "role": "audio_pack", "pack": "voice", "size_bytes": 100, "sha256": sha, "license": "BigScience-Open-RAIL-M"}
    )
    try:
        build_manifests(bad_rail)
        raise AssertionError("Expected OpenRAIL-M Supertonic-3 to fail")
    except ValueError as exc:
        assert "FIREWALL VIOLATION" in str(exc)

    # Refuse WIDER-FACE YuNet even if labeled MIT
    bad_yunet = json.loads(json.dumps(base_spec))
    bad_yunet["files"].append(
        {"id": "yunet", "relative_path": "voice/yunet_q8.q4aud", "role": "audio_pack", "pack": "voice", "size_bytes": 100, "sha256": sha, "license": "MIT"}
    )
    try:
        build_manifests(bad_yunet)
        raise AssertionError("Expected WIDER-FACE YuNet to fail")
    except ValueError as exc:
        assert "FIREWALL VIOLATION" in str(exc)

    # Refuse non-commercial license
    bad_nc = json.loads(json.dumps(base_spec))
    bad_nc["files"][0]["license"] = "CC-BY-NC-SA-4.0"
    try:
        build_manifests(bad_nc)
        raise AssertionError("Expected CC-BY-NC-SA-4.0 to fail")
    except ValueError as exc:
        assert "LICENSE FIREWALL VIOLATION" in str(exc)

    # Refuse newly added v5.0 License Firewall substrings even if mislabeled Apache-2.0
    for banned_path in (
        "voice/audarai_arabic_tts_q8.q4aud",
        "image/realesrgan_x4plus_q8.q4img",
        "image/basicsr_upscaler.q4img",
        "voice/tiny-voca_en_q8.q4aud",
        "voice/tiny_voca_en_q8.q4aud",
    ):
        bad_sub = json.loads(json.dumps(base_spec))
        bad_sub["files"].append(
            {"id": "bad", "relative_path": banned_path, "role": "audio_pack", "pack": "voice", "size_bytes": 100, "sha256": sha, "license": "Apache-2.0"}
        )
        try:
            build_manifests(bad_sub)
            raise AssertionError(f"Expected banned path {banned_path} to fail")
        except ValueError as exc:
            assert "FIREWALL VIOLATION" in str(exc)

    print("SELF_TEST_PASS: 10/10 Harmony-v5 Manifest v2 & License Firewall checks PASSED")


def main(argv: Optional[Sequence[str]] = None) -> int:
    ap = argparse.ArgumentParser(description="Generate MidhatN/Harmony-v5 Manifest v2 JSON files")
    ap.add_argument("--self-test", action="store_true")
    ap.add_argument("--spec", type=pathlib.Path)
    ap.add_argument("--stage-dir", type=pathlib.Path, default=None)
    ap.add_argument("--out-dir", type=pathlib.Path, default=None)
    args = ap.parse_args(argv)

    if args.self_test:
        run_self_test()
        return 0

    if not args.spec or not args.out_dir:
        ap.error("Provide --spec and --out-dir (or --self-test)")

    spec = json.loads(args.spec.read_text(encoding="utf-8"))
    core_m, hub_m, sum_m = build_manifests(spec, stage_dir=args.stage_dir)

    args.out_dir.mkdir(parents=True, exist_ok=True)
    (args.out_dir / "manifests").mkdir(parents=True, exist_ok=True)
    (args.out_dir / "harmony_v5_core_pack.json").write_text(json.dumps(core_m, indent=2) + "\n", encoding="utf-8")
    (args.out_dir / "manifest.json").write_text(json.dumps(hub_m, indent=2) + "\n", encoding="utf-8")
    (args.out_dir / "manifests" / "SHA256SUMS.json").write_text(json.dumps(sum_m, indent=2) + "\n", encoding="utf-8")
    print(
        f"GENERATED Harmony-v5 manifests in {args.out_dir}: "
        f"core_artifacts={len(core_m['artifacts'])}, hub_files={len(hub_m['files'])}, ready={core_m['ready_for_1click_download']}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
