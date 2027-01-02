#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""
Harmony v5.0 Full-APK / AAB 16 KB ELF, DT_NEEDED, Uncompressed Storage & SHA-256 Gate.

Audits EVERY packaged native `.so` inside an `.apk` or `.aab` (including:
  - Staged Harmony JNI engines (`libharmony_*.so`) pinned in `ENGINE_VERSION.json`
  - Hexagon DSP skeletons (`assets/hexagon/{v79,v81,v85}/*.so`) pinned in `ENGINE_VERSION.json`
  - CMake-built native libraries (e.g. `libtilawa.so`)
  - Maven AAR native libraries (e.g. `LiteRT 2.5.0` `libLiteRt.so`, `liblitert_jni.so`,
    `libandroidx.graphics.path.so`) pinned in `ENGINE_VERSION.json -> aar_native_libs`)

Fail-closed invariants enforced across ALL packaged `.so` entries:
  1. ARM64 JNI `.so` (`lib/arm64-v8a/*.so` or `base/lib/arm64-v8a/*.so`):
     - Valid ELF64 little-endian `EM_AARCH64` (`183`), `ET_DYN` (`3`)
     - Every `PT_LOAD` segment has `p_align == 0x4000` (16 KB Android 15/16 page size)
     - Zero `DT_RPATH` / `DT_RUNPATH`
     - Strict NDK `DT_NEEDED` allowlist (zero `libc++_shared.so`, `libcdsprpc.so`,
       `libQnn*.so`, `libOpenCL.so`, `libonnxruntime*.so`, `libllama*.so`, etc.)
     - Stored uncompressed (`ZIP_STORED`) inside APKs for direct `mmap()`
     - Exact size + SHA-256 match against `ENGINE_VERSION.json` (`artifacts` or
       `aar_native_libs`) or explicit `--cmake-lib-dir` / `cmake_native_libs` allowlist;
       any unknown/unexpected `.so` fails closed!
  2. Hexagon DSP skeleton `.so` (`assets/hexagon/{v79,v81,v85}/*.so`):
     - Valid ELF32 little-endian `EM_HEXAGON` (`164`), `ET_DYN` (`3`)
     - Exact arch `e_flags` (`v79=0x79`, `v81=0x81`, `v85=0x85`) and `0` `DT_NEEDED`
     - Stored uncompressed (`ZIP_STORED`) inside APKs
     - Exact size + SHA-256 match against `ENGINE_VERSION.json`
  3. License / Purge Firewall inside packaged archives:
     - Zero `BIGSCIENCE_OPEN_RAIL_M.txt` or `AUDARAI_OPEN_LICENSE_1_0.txt`
     - Zero `libharmony_reflex_engine.so` or bundled `assets/waraqa/waraqa_v1_q8.q4ocr`
       (when `--enforce-v5-purge` is enabled)
  4. Optional cross-check with `llvm-readelf -l` / `readelf -l` when available.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import pathlib
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import zipfile
from dataclasses import dataclass, field
from typing import Dict, List, Optional, Sequence, Set, Tuple

ELF_MAGIC = b"\x7fELF"
ELFCLASS32 = 1
ELFCLASS64 = 2
ELFDATA2LSB = 1
ET_DYN = 3
EM_AARCH64 = 183
EM_HEXAGON = 164
PT_LOAD = 1
PT_DYNAMIC = 2
DT_NULL = 0
DT_NEEDED = 1
DT_STRTAB = 5
DT_STRSZ = 10
DT_SONAME = 14
DT_RPATH = 15
DT_RUNPATH = 29
PAGE_ALIGN_16K = 0x4000
HEX64_RE = re.compile(r"^[0-9a-f]{64}$")

HEXAGON_ARCH_EFLAGS: Dict[str, int] = {
    "v79": 0x79,
    "v81": 0x81,
    "v85": 0x85,
}

# Strict core NDK allowlist for Harmony pure-C11 JNI engines & libtilawa.so
CORE_NDK_ALLOWED_NEEDED: Set[str] = {
    "libc.so",
    "libm.so",
    "libdl.so",
    "liblog.so",
    "libandroid.so",
}

# Official Google AI Edge LiteRT 2.5.0 links standard Android NDK EGL/GLESv3 (zero libc++_shared/QAIRT)
PER_LIB_EXTRA_NDK_NEEDED: Dict[str, Set[str]] = {
    "libLiteRt.so": {"libGLESv3.so", "libEGL.so"},
}

# Explicitly forbidden runtime/vendor libraries (defense in depth alongside strict allowlist)
FORBIDDEN_NEEDED_SUBSTRINGS: Tuple[str, ...] = (
    "libc++_shared",
    "libcdsprpc",
    "libadsprpc",
    "libqnn",
    "libopencl",
    "libonnxruntime",
    "libsherpa",
    "libllama",
    "libggml",
    "libwhisper",
    "libsd",
    "libpaddle",
)

BANNED_ASSET_SUFFIXES: Tuple[str, ...] = (
    "BIGSCIENCE_OPEN_RAIL_M.txt",
    "AUDARAI_OPEN_LICENSE_1_0.txt",
)

DEFAULT_CMAKE_ALLOWED_LIBS: Set[str] = {
    "libtilawa.so",
}


@dataclass
class ElfAuditInfo:
    elf_class: int
    e_type: int
    e_machine: int
    e_flags: int
    pt_load_aligns: List[int]
    needed: List[str]
    soname: Optional[str]
    rpath: List[str]
    runpath: List[str]


@dataclass
class PackagedSoRecord:
    entry_path: str
    filename: str
    kind: str  # "jni_arm64" | "dsp_hexagon"
    size_bytes: int
    sha256: str
    compress_type: int
    pt_load_aligns: List[str]
    needed: List[str]
    source_category: str  # "engine_manifest" | "aar_manifest" | "cmake_build" | "unpinned"


@dataclass
class VerificationReport:
    package_path: str
    package_type: str  # "apk" | "aab"
    passed: bool
    so_records: List[PackagedSoRecord] = field(default_factory=list)
    failures: List[str] = field(default_factory=list)
    warnings: List[str] = field(default_factory=list)


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def parse_elf(data: bytes) -> ElfAuditInfo:
    if len(data) < 52 or data[:4] != ELF_MAGIC:
        raise ValueError("Not a valid ELF binary (bad magic or truncated header)")
    elf_class = data[4]
    elf_data = data[5]
    if elf_data != ELFDATA2LSB:
        raise ValueError(f"Unsupported ELF endianness EI_DATA={elf_data} (expected little-endian 1)")

    if elf_class == ELFCLASS64:
        if len(data) < 64:
            raise ValueError("Truncated ELF64 header")
        (
            e_type,
            e_machine,
            _e_version,
            _e_entry,
            e_phoff,
            _e_shoff,
            e_flags,
            _e_ehsize,
            e_phentsize,
            e_phnum,
            _e_shentsize,
            _e_shnum,
            _e_shstrndx,
        ) = struct.unpack_from("<HHIQQQIHHHHHH", data, 16)
        pt_loads: List[Tuple[int, int, int, int]] = []
        pt_dyn: Optional[Tuple[int, int]] = None
        for i in range(e_phnum):
            off = e_phoff + i * e_phentsize
            if off + 56 > len(data):
                raise ValueError(f"Truncated ELF64 program header #{i}")
            p_type, _p_flags, p_offset, p_vaddr, _p_paddr, p_filesz, _p_memsz, p_align = struct.unpack_from(
                "<IIQQQQQQ", data, off
            )
            if p_type == PT_LOAD:
                pt_loads.append((p_offset, p_vaddr, p_filesz, p_align))
            elif p_type == PT_DYNAMIC:
                pt_dyn = (p_offset, p_filesz)

        def va2off(va: int) -> Optional[int]:
            for seg_off, seg_va, seg_fsz, _ in pt_loads:
                if seg_va <= va < seg_va + seg_fsz:
                    return seg_off + (va - seg_va)
            return None

        needed: List[str] = []
        soname: Optional[str] = None
        rpath: List[str] = []
        runpath: List[str] = []
        if pt_dyn is not None:
            doff, dsz = pt_dyn
            entries: List[Tuple[int, int]] = []
            strtab_va: Optional[int] = None
            strsz = 0
            for pos in range(doff, min(doff + dsz, len(data) - 15), 16):
                tag, val = struct.unpack_from("<qQ", data, pos)
                if tag == DT_NULL:
                    break
                entries.append((tag, val))
                if tag == DT_STRTAB:
                    strtab_va = val
                elif tag == DT_STRSZ:
                    strsz = val
            if strtab_va is not None:
                soff = va2off(strtab_va)
                if soff is None:
                    raise ValueError("Unable to map ELF64 DT_STRTAB vaddr to file offset")
                end_off = soff + strsz if strsz > 0 else len(data)
                sbytes = data[soff : min(end_off, len(data))]

                def get_cstr(idx: int) -> str:
                    if idx < 0 or idx >= len(sbytes):
                        return ""
                    end = sbytes.find(b"\x00", idx)
                    return sbytes[idx:end].decode("utf-8", "replace") if end != -1 else sbytes[idx:].decode("utf-8", "replace")

                for tag, val in entries:
                    if tag == DT_NEEDED:
                        needed.append(get_cstr(val))
                    elif tag == DT_SONAME:
                        soname = get_cstr(val)
                    elif tag == DT_RPATH:
                        rpath.append(get_cstr(val))
                    elif tag == DT_RUNPATH:
                        runpath.append(get_cstr(val))

        return ElfAuditInfo(
            elf_class=elf_class,
            e_type=e_type,
            e_machine=e_machine,
            e_flags=e_flags,
            pt_load_aligns=[seg[3] for seg in pt_loads],
            needed=needed,
            soname=soname,
            rpath=rpath,
            runpath=runpath,
        )

    if elf_class == ELFCLASS32:
        (
            e_type,
            e_machine,
            _e_version,
            _e_entry,
            e_phoff,
            _e_shoff,
            e_flags,
            _e_ehsize,
            e_phentsize,
            e_phnum,
            _e_shentsize,
            _e_shnum,
            _e_shstrndx,
        ) = struct.unpack_from("<HHIIIIIHHHHHH", data, 16)
        pt_loads32: List[Tuple[int, int, int, int]] = []
        pt_dyn32: Optional[Tuple[int, int]] = None
        for i in range(e_phnum):
            off = e_phoff + i * e_phentsize
            if off + 32 > len(data):
                raise ValueError(f"Truncated ELF32 program header #{i}")
            p_type, p_offset, p_vaddr, _p_paddr, p_filesz, _p_memsz, _p_flags, p_align = struct.unpack_from(
                "<IIIIIIII", data, off
            )
            if p_type == PT_LOAD:
                pt_loads32.append((p_offset, p_vaddr, p_filesz, p_align))
            elif p_type == PT_DYNAMIC:
                pt_dyn32 = (p_offset, p_filesz)

        def va2off32(va: int) -> Optional[int]:
            for seg_off, seg_va, seg_fsz, _ in pt_loads32:
                if seg_va <= va < seg_va + seg_fsz:
                    return seg_off + (va - seg_va)
            return None

        needed32: List[str] = []
        soname32: Optional[str] = None
        rpath32: List[str] = []
        runpath32: List[str] = []
        if pt_dyn32 is not None:
            doff, dsz = pt_dyn32
            entries32: List[Tuple[int, int]] = []
            strtab_va32: Optional[int] = None
            strsz32 = 0
            for pos in range(doff, min(doff + dsz, len(data) - 7), 8):
                tag, val = struct.unpack_from("<iI", data, pos)
                if tag == DT_NULL:
                    break
                entries32.append((tag, val))
                if tag == DT_STRTAB:
                    strtab_va32 = val
                elif tag == DT_STRSZ:
                    strsz32 = val
            if strtab_va32 is not None:
                soff = va2off32(strtab_va32)
                if soff is None:
                    raise ValueError("Unable to map ELF32 DT_STRTAB vaddr to file offset")
                end_off = soff + strsz32 if strsz32 > 0 else len(data)
                sbytes = data[soff : min(end_off, len(data))]

                def get_cstr32(idx: int) -> str:
                    if idx < 0 or idx >= len(sbytes):
                        return ""
                    end = sbytes.find(b"\x00", idx)
                    return sbytes[idx:end].decode("utf-8", "replace") if end != -1 else sbytes[idx:].decode("utf-8", "replace")

                for tag, val in entries32:
                    if tag == DT_NEEDED:
                        needed32.append(get_cstr32(val))
                    elif tag == DT_SONAME:
                        soname32 = get_cstr32(val)
                    elif tag == DT_RPATH:
                        rpath32.append(get_cstr32(val))
                    elif tag == DT_RUNPATH:
                        runpath32.append(get_cstr32(val))

        return ElfAuditInfo(
            elf_class=elf_class,
            e_type=e_type,
            e_machine=e_machine,
            e_flags=e_flags,
            pt_load_aligns=[seg[3] for seg in pt_loads32],
            needed=needed32,
            soname=soname32,
            rpath=rpath32,
            runpath=runpath32,
        )

    raise ValueError(f"Unsupported ELF class EI_CLASS={elf_class}")


def _load_manifest_pins(
    manifest_path: pathlib.Path,
) -> Tuple[Dict[str, dict], Dict[str, dict], Dict[str, dict], Dict[str, dict]]:
    ev = json.loads(manifest_path.read_text(encoding="utf-8"))
    engine_jni_pins: Dict[str, dict] = {}
    dsp_skel_pins: Dict[str, dict] = {}
    for key, art in (ev.get("artifacts") or {}).items():
        if not isinstance(art, dict):
            continue
        stage = str(art.get("stage_relpath") or "").replace("\\", "/")
        if stage.startswith("app/src/main/jniLibs/arm64-v8a/") and stage.endswith(".so"):
            fname = pathlib.PurePosixPath(stage).name
            engine_jni_pins[fname] = {"key": key, **art}
        elif stage.startswith("app/src/main/assets/hexagon/") and stage.endswith(".so"):
            rel_asset = stage[len("app/src/main/") :]  # assets/hexagon/v81/libq4_dsp_skel.so
            dsp_skel_pins[rel_asset] = {"key": key, **art}

    aar_pins: Dict[str, dict] = {}
    for key, art in (ev.get("aar_native_libs") or {}).items():
        if not isinstance(art, dict):
            continue
        fname = str(art.get("filename") or key).strip()
        if fname.endswith(".so"):
            aar_pins[fname] = {"key": key, **art}

    cmake_pins: Dict[str, dict] = {
        fname: {"key": fname, "filename": fname, "required": False}
        for fname in DEFAULT_CMAKE_ALLOWED_LIBS
    }
    for key, art in (ev.get("cmake_native_libs") or {}).items():
        if isinstance(art, dict):
            fname = str(art.get("filename") or key).strip()
            if fname.endswith(".so"):
                cmake_pins[fname] = {"key": key, **art}
        elif isinstance(art, str) and art.endswith(".so"):
            cmake_pins[art] = {"key": key, "filename": art, "required": False}

    return engine_jni_pins, dsp_skel_pins, aar_pins, cmake_pins


def _cross_check_readelf_16k(readelf_bin: str, data: bytes, entry_path: str) -> List[str]:
    errs: List[str] = []
    with tempfile.NamedTemporaryFile(suffix=".so", delete=False) as tf:
        tf.write(data)
        tmp_path = pathlib.Path(tf.name)
    try:
        out = subprocess.check_output(
            [readelf_bin, "-lW", str(tmp_path)],
            stderr=subprocess.STDOUT,
            text=True,
        )
        load_lines = [ln.strip() for ln in out.splitlines() if ln.strip().startswith("LOAD")]
        if not load_lines:
            errs.append(f"{entry_path}: readelf -lW reported 0 PT_LOAD segments")
        for ln in load_lines:
            toks = ln.split()
            align_tok = toks[-1] if toks else ""
            try:
                align_val = int(align_tok, 0)
            except ValueError:
                errs.append(f"{entry_path}: could not parse readelf PT_LOAD Align token {align_tok!r}")
                continue
            if align_val != PAGE_ALIGN_16K:
                errs.append(
                    f"{entry_path}: readelf -lW PT_LOAD Align={hex(align_val)} != 0x4000 ({ln})"
                )
    except subprocess.CalledProcessError as exc:
        errs.append(f"{entry_path}: readelf -lW failed: {exc.output.strip()}")
    finally:
        tmp_path.unlink(missing_ok=True)
    return errs


def verify_package(
    package_path: pathlib.Path,
    manifest_path: pathlib.Path,
    *,
    require_all_required_engine: bool = True,
    enforce_v5_purge: bool = False,
    cmake_lib_dirs: Sequence[pathlib.Path] = (),
    readelf_bin: Optional[str] = None,
) -> VerificationReport:
    pkg_type = "aab" if package_path.suffix.lower() == ".aab" else "apk"
    report = VerificationReport(
        package_path=str(package_path),
        package_type=pkg_type,
        passed=False,
    )

    if not package_path.is_file():
        report.failures.append(f"Package not found: {package_path}")
        return report
    if not manifest_path.is_file():
        report.failures.append(f"ENGINE_VERSION.json not found: {manifest_path}")
        return report

    ev_meta = json.loads(manifest_path.read_text(encoding="utf-8"))
    release_tag = str(ev_meta.get("engine_release_tag") or "").strip()
    effective_v5_purge = enforce_v5_purge or (bool(release_tag) and not release_tag.startswith("v4."))
    engine_jni_pins, dsp_skel_pins, aar_pins, cmake_pins = _load_manifest_pins(manifest_path)

    # Index locally built CMake .so outputs deterministically & fail closed on ambiguous multi-variant dirs
    cmake_built_by_name: Dict[str, pathlib.Path] = {}
    cmake_sha_by_name: Dict[str, str] = {}
    cmake_ambiguous_names: Set[str] = set()
    cmake_dirs_supplied = len(cmake_lib_dirs) > 0
    for cdir in cmake_lib_dirs:
        if not cdir.is_dir():
            report.failures.append(f"CMake reference directory not found: {cdir}")
            continue
        for fp in sorted(cdir.rglob("*.so"), key=lambda p: p.as_posix()):
            if "arm64-v8a" in fp.parts:
                fp_sha = sha256_bytes(fp.read_bytes())
                if fp.name in cmake_built_by_name and cmake_sha_by_name[fp.name] != fp_sha:
                    cmake_ambiguous_names.add(fp.name)
                    report.failures.append(
                        f"Ambiguous CMake build outputs for {fp.name} under {cdir} "
                        f"({cmake_built_by_name[fp.name]} sha={cmake_sha_by_name[fp.name][:12]} vs "
                        f"{fp} sha={fp_sha[:12]}); pass exact per-variant stripped_native_libs/<variant> dir"
                    )
                else:
                    cmake_built_by_name[fp.name] = fp
                    cmake_sha_by_name[fp.name] = fp_sha

    seen_engine_jni: Set[str] = set()
    seen_dsp_skels: Set[str] = set()
    seen_aar_libs: Set[str] = set()
    seen_cmake_libs: Set[str] = set()

    with zipfile.ZipFile(package_path, "r") as zf:
        for info in sorted(zf.infolist(), key=lambda x: x.filename):
            if info.is_dir():
                continue
            name = info.filename.replace("\\", "/")
            norm_rel = name[len("base/") :] if (pkg_type == "aab" and name.startswith("base/")) else name
            norm_rel_lower = norm_rel.lower()

            # License Firewall check on packaged assets (case-insensitive)
            for banned_suffix in BANNED_ASSET_SUFFIXES:
                if norm_rel_lower.endswith(banned_suffix.lower()):
                    report.failures.append(
                        f"LICENSE FIREWALL VIOLATION: banned asset packaged in {package_path.name}: {name}"
                    )

            if effective_v5_purge and norm_rel_lower.endswith("/libharmony_reflex_engine.so"):
                report.failures.append(
                    f"V5 PURGE VIOLATION: orphaned libharmony_reflex_engine.so packaged in {package_path.name}: {name}"
                )
            if effective_v5_purge and norm_rel_lower == "assets/waraqa/waraqa_v1_q8.q4ocr":
                report.failures.append(
                    f"V5 PURGE VIOLATION: unbundled 12.87 MiB waraqa_v1_q8.q4ocr still packaged in {package_path.name}: {name}"
                )

            if not norm_rel.endswith(".so"):
                continue

            data = zf.read(info)
            digest = sha256_bytes(data)
            fname = pathlib.PurePosixPath(norm_rel).name

            if norm_rel.startswith("lib/"):
                parts = pathlib.PurePosixPath(norm_rel).parts
                if len(parts) != 3 or parts[1] != "arm64-v8a":
                    report.failures.append(
                        f"{name}: unexpected native ABI path (expected lib/arm64-v8a/<name>.so)"
                    )
                    continue

                if pkg_type == "apk" and info.compress_type != zipfile.ZIP_STORED:
                    report.failures.append(
                        f"{name}: packaged compressed (compress_type={info.compress_type}); "
                        "Android 15/16 16 KB page alignment requires uncompressed ZIP_STORED"
                    )

                try:
                    elf = parse_elf(data)
                except ValueError as exc:
                    report.failures.append(f"{name}: ELF parse failed: {exc}")
                    continue

                if elf.elf_class != ELFCLASS64 or elf.e_machine != EM_AARCH64 or elf.e_type != ET_DYN:
                    report.failures.append(
                        f"{name}: invalid ARM64 shared object (class={elf.elf_class}, machine={elf.e_machine}, type={elf.e_type})"
                    )
                if not elf.pt_load_aligns:
                    report.failures.append(f"{name}: zero PT_LOAD segments")
                else:
                    bad_aligns = [hex(a) for a in elf.pt_load_aligns if a != PAGE_ALIGN_16K]
                    if bad_aligns:
                        report.failures.append(
                            f"{name}: non-16KB PT_LOAD alignment(s) {bad_aligns} (required exact 0x4000)"
                        )
                if elf.rpath or elf.runpath:
                    report.failures.append(
                        f"{name}: forbidden DT_RPATH/DT_RUNPATH entries (rpath={elf.rpath}, runpath={elf.runpath})"
                    )

                allowed_needed = set(CORE_NDK_ALLOWED_NEEDED) | PER_LIB_EXTRA_NDK_NEEDED.get(fname, set())
                for dep in elf.needed:
                    dep_lower = dep.lower()
                    if any(sub in dep_lower for sub in FORBIDDEN_NEEDED_SUBSTRINGS) or dep not in allowed_needed:
                        report.failures.append(
                            f"{name}: forbidden DT_NEEDED '{dep}' (allowed for {fname}: {sorted(allowed_needed)})"
                        )

                if readelf_bin:
                    report.failures.extend(_cross_check_readelf_16k(readelf_bin, data, name))

                # SHA-256 & provenance pinning check
                source_cat = "unpinned"
                if fname in engine_jni_pins:
                    source_cat = "engine_manifest"
                    seen_engine_jni.add(fname)
                    pin = engine_jni_pins[fname]
                    want_sha = str(pin.get("sha256") or "").strip().lower()
                    want_sz = int(pin.get("size_bytes") or -1)
                    if not HEX64_RE.match(want_sha):
                        report.failures.append(f"{name}: malformed ENGINE_VERSION.json sha256 for {pin['key']}")
                    elif digest != want_sha:
                        report.failures.append(
                            f"{name}: SHA-256 mismatch vs ENGINE_VERSION.json ({pin['key']}): expected {want_sha}, got {digest}"
                        )
                    if want_sz > 0 and len(data) != want_sz:
                        report.failures.append(
                            f"{name}: size mismatch vs ENGINE_VERSION.json ({pin['key']}): expected {want_sz} B, got {len(data)} B"
                        )
                elif fname in aar_pins:
                    source_cat = "aar_manifest"
                    seen_aar_libs.add(fname)
                    pin = aar_pins[fname]
                    want_sha = str(pin.get("sha256") or "").strip().lower()
                    want_sz = int(pin.get("size_bytes") or -1)
                    if not HEX64_RE.match(want_sha):
                        report.failures.append(f"{name}: malformed aar_native_libs sha256 for {pin['key']}")
                    elif digest != want_sha:
                        report.failures.append(
                            f"{name}: SHA-256 mismatch vs ENGINE_VERSION.json aar_native_libs ({pin['key']}): expected {want_sha}, got {digest}"
                        )
                    if want_sz > 0 and len(data) != want_sz:
                        report.failures.append(
                            f"{name}: size mismatch vs ENGINE_VERSION.json aar_native_libs ({pin['key']}): expected {want_sz} B, got {len(data)} B"
                        )
                elif fname in cmake_pins:
                    source_cat = "cmake_build"
                    seen_cmake_libs.add(fname)
                    if fname in cmake_ambiguous_names:
                        pass  # already recorded fail-closed ambiguity error above
                    elif fname in cmake_built_by_name:
                        ref_sha = cmake_sha_by_name[fname]
                        if digest != ref_sha:
                            report.failures.append(
                                f"{name}: CMake output SHA-256 mismatch vs {cmake_built_by_name[fname]}: expected {ref_sha}, got {digest}"
                            )
                    elif cmake_dirs_supplied:
                        report.failures.append(
                            f"{name}: missing CMake reference build for {fname} under --cmake-lib-dir "
                            f"{[str(d) for d in cmake_lib_dirs]}"
                        )
                else:
                    report.failures.append(
                        f"{name}: UNPINNED native .so not declared in ENGINE_VERSION.json (artifacts / aar_native_libs / cmake_native_libs) — sha256={digest}, size={len(data)} B"
                    )

                report.so_records.append(
                    PackagedSoRecord(
                        entry_path=name,
                        filename=fname,
                        kind="jni_arm64",
                        size_bytes=len(data),
                        sha256=digest,
                        compress_type=info.compress_type,
                        pt_load_aligns=[hex(a) for a in elf.pt_load_aligns],
                        needed=elf.needed,
                        source_category=source_cat,
                    )
                )

            elif norm_rel.startswith("assets/hexagon/"):
                parts = pathlib.PurePosixPath(norm_rel).parts
                arch = parts[2] if len(parts) >= 4 else ""
                if pkg_type == "apk" and info.compress_type != zipfile.ZIP_STORED:
                    report.failures.append(
                        f"{name}: Hexagon DSP skeleton stored compressed (compress_type={info.compress_type}); expected ZIP_STORED"
                    )
                try:
                    elf = parse_elf(data)
                except ValueError as exc:
                    report.failures.append(f"{name}: Hexagon ELF32 parse failed: {exc}")
                    continue
                if elf.elf_class != ELFCLASS32 or elf.e_machine != EM_HEXAGON or elf.e_type != ET_DYN:
                    report.failures.append(
                        f"{name}: invalid Hexagon DSP ELF32 (class={elf.elf_class}, machine={elf.e_machine}, type={elf.e_type})"
                    )
                expected_eflags = HEXAGON_ARCH_EFLAGS.get(arch)
                if expected_eflags is None:
                    report.failures.append(f"{name}: unexpected Hexagon arch directory '{arch}'")
                elif (elf.e_flags & 0xFF) != expected_eflags:
                    report.failures.append(
                        f"{name}: Hexagon e_flags mismatch: expected {hex(expected_eflags)} for {arch}, got {hex(elf.e_flags)}"
                    )
                if elf.needed:
                    report.failures.append(f"{name}: Hexagon DSP skeleton has non-empty DT_NEEDED: {elf.needed}")

                source_cat = "unpinned"
                if norm_rel in dsp_skel_pins:
                    source_cat = "engine_manifest"
                    seen_dsp_skels.add(norm_rel)
                    pin = dsp_skel_pins[norm_rel]
                    want_sha = str(pin.get("sha256") or "").strip().lower()
                    want_sz = int(pin.get("size_bytes") or -1)
                    if not HEX64_RE.match(want_sha):
                        report.failures.append(f"{name}: malformed ENGINE_VERSION.json sha256 for {pin['key']}")
                    elif digest != want_sha:
                        report.failures.append(
                            f"{name}: SHA-256 mismatch vs ENGINE_VERSION.json ({pin['key']}): expected {want_sha}, got {digest}"
                        )
                    if want_sz > 0 and len(data) != want_sz:
                        report.failures.append(
                            f"{name}: size mismatch vs ENGINE_VERSION.json ({pin['key']}): expected {want_sz} B, got {len(data)} B"
                        )
                else:
                    report.failures.append(
                        f"{name}: UNPINNED Hexagon DSP skeleton not in ENGINE_VERSION.json (sha256={digest}, size={len(data)} B)"
                    )

                report.so_records.append(
                    PackagedSoRecord(
                        entry_path=name,
                        filename=fname,
                        kind="dsp_hexagon",
                        size_bytes=len(data),
                        sha256=digest,
                        compress_type=info.compress_type,
                        pt_load_aligns=[hex(a) for a in elf.pt_load_aligns],
                        needed=elf.needed,
                        source_category=source_cat,
                    )
                )
            else:
                report.failures.append(
                    f"{name}: unexpected .so outside lib/arm64-v8a/ and assets/hexagon/ (sha256={digest})"
                )

    if require_all_required_engine:
        for fname, pin in sorted(engine_jni_pins.items()):
            if bool(pin.get("required")) and fname not in seen_engine_jni:
                report.failures.append(
                    f"Missing required engine JNI binary in {package_path.name}: lib/arm64-v8a/{fname} ({pin['key']})"
                )
        for rel_asset, pin in sorted(dsp_skel_pins.items()):
            if bool(pin.get("required")) and rel_asset not in seen_dsp_skels:
                report.failures.append(
                    f"Missing required Hexagon DSP skeleton in {package_path.name}: {rel_asset} ({pin['key']})"
                )

    # Required Maven AAR & in-tree CMake native libraries are built/merged into EVERY APK/AAB
    # (including source-only debug builds without staged engine binaries), so always fail closed!
    for fname, pin in sorted(aar_pins.items()):
        if bool(pin.get("required")) and fname not in seen_aar_libs:
            report.failures.append(
                f"Missing required AAR native library in {package_path.name}: lib/arm64-v8a/{fname} ({pin['key']})"
            )
    for fname, pin in sorted(cmake_pins.items()):
        if bool(pin.get("required")) and fname not in seen_cmake_libs:
            report.failures.append(
                f"Missing required CMake native library in {package_path.name}: lib/arm64-v8a/{fname} ({pin['key']})"
            )

    report.passed = len(report.failures) == 0
    return report


# ---------------------------------------------------------------------------
# Synthetic ELF builders + Self-Tests
# ---------------------------------------------------------------------------

def _build_synthetic_elf64_arm64(
    *,
    pt_load_align: int = PAGE_ALIGN_16K,
    needed: Sequence[str] = ("libc.so", "libm.so"),
    soname: str = "libtest.so",
    runpath: str = "",
) -> bytes:
    dynstr = bytearray(b"\x00")
    offsets: Dict[str, int] = {}

    def add_str(s: str) -> int:
        if s not in offsets:
            offsets[s] = len(dynstr)
            dynstr.extend(s.encode("utf-8") + b"\x00")
        return offsets[s]

    dyn_entries: List[Tuple[int, int]] = []
    for dep in needed:
        dyn_entries.append((DT_NEEDED, add_str(dep)))
    if soname:
        dyn_entries.append((DT_SONAME, add_str(soname)))
    if runpath:
        dyn_entries.append((DT_RUNPATH, add_str(runpath)))

    ehdr_size = 64
    phdr_size = 56
    phnum = 2
    phoff = ehdr_size
    dynstr_off = phoff + phdr_size * phnum
    dyn_off = (dynstr_off + len(dynstr) + 15) & ~15

    dyn_entries.append((DT_STRTAB, dynstr_off))
    dyn_entries.append((DT_STRSZ, len(dynstr)))
    dyn_entries.append((DT_NULL, 0))
    dyn_bytes = b"".join(struct.pack("<qQ", t, v) for t, v in dyn_entries)

    total_sz = dyn_off + len(dyn_bytes)
    buf = bytearray(total_sz)

    # ELF64 header
    buf[0:4] = ELF_MAGIC
    buf[4] = ELFCLASS64
    buf[5] = ELFDATA2LSB
    buf[6] = 1  # EV_CURRENT
    struct.pack_into(
        "<HHIQQQIHHHHHH",
        buf,
        16,
        ET_DYN,
        EM_AARCH64,
        1,
        0,
        phoff,
        0,
        0,
        ehdr_size,
        phdr_size,
        phnum,
        64,
        0,
        0,
    )
    # PT_LOAD covering entire synthetic file
    struct.pack_into("<IIQQQQQQ", buf, phoff, PT_LOAD, 5, 0, 0, 0, total_sz, total_sz, pt_load_align)
    # PT_DYNAMIC
    struct.pack_into("<IIQQQQQQ", buf, phoff + phdr_size, PT_DYNAMIC, 6, dyn_off, dyn_off, dyn_off, len(dyn_bytes), len(dyn_bytes), 8)
    buf[dynstr_off : dynstr_off + len(dynstr)] = dynstr
    buf[dyn_off : dyn_off + len(dyn_bytes)] = dyn_bytes
    return bytes(buf)


def _build_synthetic_elf32_hexagon(
    *,
    e_flags: int = 0x81,
    needed: Sequence[str] = (),
) -> bytes:
    dynstr = bytearray(b"\x00")
    dyn_entries: List[Tuple[int, int]] = []
    for dep in needed:
        off = len(dynstr)
        dynstr.extend(dep.encode("utf-8") + b"\x00")
        dyn_entries.append((DT_NEEDED, off))
    ehdr_size = 52
    phdr_size = 32
    phnum = 2
    phoff = ehdr_size
    dynstr_off = phoff + phdr_size * phnum
    dyn_off = (dynstr_off + len(dynstr) + 7) & ~7
    dyn_entries.append((DT_STRTAB, dynstr_off))
    dyn_entries.append((DT_STRSZ, len(dynstr)))
    dyn_entries.append((DT_NULL, 0))
    dyn_bytes = b"".join(struct.pack("<iI", t, v) for t, v in dyn_entries)
    total_sz = dyn_off + len(dyn_bytes)
    buf = bytearray(total_sz)
    buf[0:4] = ELF_MAGIC
    buf[4] = ELFCLASS32
    buf[5] = ELFDATA2LSB
    buf[6] = 1
    struct.pack_into(
        "<HHIIIIIHHHHHH",
        buf,
        16,
        ET_DYN,
        EM_HEXAGON,
        1,
        0,
        phoff,
        0,
        e_flags,
        ehdr_size,
        phdr_size,
        phnum,
        40,
        0,
        0,
    )
    struct.pack_into("<IIIIIIII", buf, phoff, PT_LOAD, 0, 0, 0, total_sz, total_sz, 5, 0x1000)
    struct.pack_into("<IIIIIIII", buf, phoff + phdr_size, PT_DYNAMIC, dyn_off, dyn_off, dyn_off, len(dyn_bytes), len(dyn_bytes), 6, 4)
    buf[dynstr_off : dynstr_off + len(dynstr)] = dynstr
    buf[dyn_off : dyn_off + len(dyn_bytes)] = dyn_bytes
    return bytes(buf)


def run_self_test() -> None:
    def expect(cond: bool, msg: str) -> None:
        if not cond:
            raise AssertionError(msg)

    with tempfile.TemporaryDirectory(prefix="harmony-elf-gate-") as td:
        root = pathlib.Path(td)
        eng_so = _build_synthetic_elf64_arm64(soname="libharmony_engine.so")
        tilawa_so = _build_synthetic_elf64_arm64(soname="libtilawa.so", needed=("libc.so", "libm.so"))
        litert_so = _build_synthetic_elf64_arm64(
            soname="libLiteRt.so",
            needed=("libdl.so", "libGLESv3.so", "libEGL.so", "libm.so", "liblog.so", "libc.so"),
        )
        dsp_v81 = _build_synthetic_elf32_hexagon(e_flags=0x81)

        manifest = {
            "engine_release_tag": "v5.0.0",
            "artifacts": {
                "jni_arm64": {
                    "filename": "libharmony_engine.so",
                    "stage_relpath": "app/src/main/jniLibs/arm64-v8a/libharmony_engine.so",
                    "size_bytes": len(eng_so),
                    "sha256": sha256_bytes(eng_so),
                    "required": True,
                },
                "dsp_v81": {
                    "filename": "libq4_dsp_skel.so",
                    "stage_relpath": "app/src/main/assets/hexagon/v81/libq4_dsp_skel.so",
                    "size_bytes": len(dsp_v81),
                    "sha256": sha256_bytes(dsp_v81),
                    "required": True,
                },
            },
            "aar_native_libs": {
                "litert_runtime": {
                    "filename": "libLiteRt.so",
                    "size_bytes": len(litert_so),
                    "sha256": sha256_bytes(litert_so),
                    "required": True,
                }
            },
            "cmake_native_libs": {
                "tilawa_jni": {"filename": "libtilawa.so"}
            },
        }
        ev_path = root / "ENGINE_VERSION.json"
        ev_path.write_text(json.dumps(manifest), encoding="utf-8")

        def make_pkg(fname: str, entries: Dict[str, Tuple[bytes, int]]) -> pathlib.Path:
            p = root / fname
            with zipfile.ZipFile(p, "w") as zf:
                for ep, (payload, ctype) in entries.items():
                    zi = zipfile.ZipInfo(ep)
                    zi.compress_type = ctype
                    zf.writestr(zi, payload)
            return p

        # 1. Valid APK passes (engine + LiteRT AAR + CMake libtilawa + Hexagon v81 skel)
        good_apk = make_pkg(
            "good.apk",
            {
                "lib/arm64-v8a/libharmony_engine.so": (eng_so, zipfile.ZIP_STORED),
                "lib/arm64-v8a/libLiteRt.so": (litert_so, zipfile.ZIP_STORED),
                "lib/arm64-v8a/libtilawa.so": (tilawa_so, zipfile.ZIP_STORED),
                "assets/hexagon/v81/libq4_dsp_skel.so": (dsp_v81, zipfile.ZIP_STORED),
            },
        )
        r = verify_package(good_apk, ev_path, enforce_v5_purge=True)
        expect(r.passed and len(r.so_records) == 4, f"1. good APK failed: {r.failures}")

        # 2. Valid AAB passes (base/ prefix)
        good_aab = make_pkg(
            "good.aab",
            {
                "base/lib/arm64-v8a/libharmony_engine.so": (eng_so, zipfile.ZIP_DEFLATED),
                "base/lib/arm64-v8a/libLiteRt.so": (litert_so, zipfile.ZIP_DEFLATED),
                "base/lib/arm64-v8a/libtilawa.so": (tilawa_so, zipfile.ZIP_DEFLATED),
                "base/assets/hexagon/v81/libq4_dsp_skel.so": (dsp_v81, zipfile.ZIP_DEFLATED),
            },
        )
        r = verify_package(good_aab, ev_path, enforce_v5_purge=True)
        expect(r.passed and len(r.so_records) == 4, f"2. good AAB failed: {r.failures}")

        # 3. 4 KB aligned libtilawa.so fails closed
        bad_4k = _build_synthetic_elf64_arm64(soname="libtilawa.so", pt_load_align=0x1000)
        apk_4k = make_pkg(
            "bad4k.apk",
            {
                "lib/arm64-v8a/libharmony_engine.so": (eng_so, zipfile.ZIP_STORED),
                "lib/arm64-v8a/libLiteRt.so": (litert_so, zipfile.ZIP_STORED),
                "lib/arm64-v8a/libtilawa.so": (bad_4k, zipfile.ZIP_STORED),
                "assets/hexagon/v81/libq4_dsp_skel.so": (dsp_v81, zipfile.ZIP_STORED),
            },
        )
        r = verify_package(apk_4k, ev_path)
        expect((not r.passed) and any("non-16KB PT_LOAD" in f for f in r.failures), f"3. 4KB align not caught: {r.failures}")

        # 4. Forbidden DT_NEEDED (libc++_shared.so / libcdsprpc.so) fails closed
        bad_dep = _build_synthetic_elf64_arm64(soname="libtilawa.so", needed=("libc.so", "libc++_shared.so", "libcdsprpc.so"))
        apk_dep = make_pkg(
            "baddep.apk",
            {
                "lib/arm64-v8a/libharmony_engine.so": (eng_so, zipfile.ZIP_STORED),
                "lib/arm64-v8a/libLiteRt.so": (litert_so, zipfile.ZIP_STORED),
                "lib/arm64-v8a/libtilawa.so": (bad_dep, zipfile.ZIP_STORED),
                "assets/hexagon/v81/libq4_dsp_skel.so": (dsp_v81, zipfile.ZIP_STORED),
            },
        )
        r = verify_package(apk_dep, ev_path)
        expect((not r.passed) and any("libc++_shared.so" in f for f in r.failures) and any("libcdsprpc.so" in f for f in r.failures), f"4. forbidden DT_NEEDED not caught: {r.failures}")

        # 5. Tampered LiteRT AAR SHA-256 fails closed
        tampered_litert = _build_synthetic_elf64_arm64(soname="libLiteRt.so", needed=("libc.so", "libm.so"))
        apk_sha = make_pkg(
            "badsha.apk",
            {
                "lib/arm64-v8a/libharmony_engine.so": (eng_so, zipfile.ZIP_STORED),
                "lib/arm64-v8a/libLiteRt.so": (tampered_litert, zipfile.ZIP_STORED),
                "assets/hexagon/v81/libq4_dsp_skel.so": (dsp_v81, zipfile.ZIP_STORED),
            },
        )
        r = verify_package(apk_sha, ev_path)
        expect((not r.passed) and any("SHA-256 mismatch" in f for f in r.failures), f"5. tampered AAR SHA not caught: {r.failures}")

        # 6. Unpinned rogue runtime (libonnxruntime.so) fails closed
        rogue_ort = _build_synthetic_elf64_arm64(soname="libonnxruntime.so")
        apk_rogue = make_pkg(
            "rogue.apk",
            {
                "lib/arm64-v8a/libharmony_engine.so": (eng_so, zipfile.ZIP_STORED),
                "lib/arm64-v8a/libLiteRt.so": (litert_so, zipfile.ZIP_STORED),
                "lib/arm64-v8a/libonnxruntime.so": (rogue_ort, zipfile.ZIP_STORED),
                "assets/hexagon/v81/libq4_dsp_skel.so": (dsp_v81, zipfile.ZIP_STORED),
            },
        )
        r = verify_package(apk_rogue, ev_path)
        expect((not r.passed) and any("UNPINNED native .so" in f for f in r.failures), f"6. unpinned .so not caught: {r.failures}")

        # 7. Compressed .so inside APK fails closed
        apk_comp = make_pkg(
            "comp.apk",
            {
                "lib/arm64-v8a/libharmony_engine.so": (eng_so, zipfile.ZIP_DEFLATED),
                "lib/arm64-v8a/libLiteRt.so": (litert_so, zipfile.ZIP_STORED),
                "assets/hexagon/v81/libq4_dsp_skel.so": (dsp_v81, zipfile.ZIP_STORED),
            },
        )
        r = verify_package(apk_comp, ev_path)
        expect((not r.passed) and any("packaged compressed" in f for f in r.failures), f"7. compressed .so not caught: {r.failures}")

        # 8. Banned OpenRAIL-M license asset & orphaned reflex .so fail closed
        apk_lic = make_pkg(
            "lic.apk",
            {
                "lib/arm64-v8a/libharmony_engine.so": (eng_so, zipfile.ZIP_STORED),
                "lib/arm64-v8a/libLiteRt.so": (litert_so, zipfile.ZIP_STORED),
                "assets/hexagon/v81/libq4_dsp_skel.so": (dsp_v81, zipfile.ZIP_STORED),
                "assets/licenses/BIGSCIENCE_OPEN_RAIL_M.txt": (b"rail", zipfile.ZIP_DEFLATED),
            },
        )
        r = verify_package(apk_lic, ev_path, enforce_v5_purge=True)
        expect((not r.passed) and any("LICENSE FIREWALL VIOLATION" in f for f in r.failures), f"8. OpenRAIL-M asset not caught: {r.failures}")

        # 9. Hexagon DSP skel with DT_NEEDED fails closed
        bad_dsp = _build_synthetic_elf32_hexagon(e_flags=0x81, needed=("libc.so",))
        manifest_bad_dsp = json.loads(ev_path.read_text(encoding="utf-8"))
        manifest_bad_dsp["artifacts"]["dsp_v81"]["sha256"] = sha256_bytes(bad_dsp)
        manifest_bad_dsp["artifacts"]["dsp_v81"]["size_bytes"] = len(bad_dsp)
        ev_bad_dsp = root / "EV_bad_dsp.json"
        ev_bad_dsp.write_text(json.dumps(manifest_bad_dsp), encoding="utf-8")
        apk_dsp = make_pkg(
            "baddsp.apk",
            {
                "lib/arm64-v8a/libharmony_engine.so": (eng_so, zipfile.ZIP_STORED),
                "lib/arm64-v8a/libLiteRt.so": (litert_so, zipfile.ZIP_STORED),
                "assets/hexagon/v81/libq4_dsp_skel.so": (bad_dsp, zipfile.ZIP_STORED),
            },
        )
        r = verify_package(apk_dsp, ev_bad_dsp)
        expect((not r.passed) and any("non-empty DT_NEEDED" in f for f in r.failures), f"9. DSP DT_NEEDED not caught: {r.failures}")

        # 10. DT_RUNPATH fails closed
        bad_rp = _build_synthetic_elf64_arm64(soname="libtilawa.so", runpath="/data/local/tmp")
        apk_rp = make_pkg(
            "badrp.apk",
            {
                "lib/arm64-v8a/libharmony_engine.so": (eng_so, zipfile.ZIP_STORED),
                "lib/arm64-v8a/libLiteRt.so": (litert_so, zipfile.ZIP_STORED),
                "lib/arm64-v8a/libtilawa.so": (bad_rp, zipfile.ZIP_STORED),
                "assets/hexagon/v81/libq4_dsp_skel.so": (dsp_v81, zipfile.ZIP_STORED),
            },
        )
        r = verify_package(apk_rp, ev_path)
        expect((not r.passed) and any("DT_RPATH/DT_RUNPATH" in f for f in r.failures), f"10. DT_RUNPATH not caught: {r.failures}")

        # 11. CMake libtilawa.so byte-exact cross-check mismatch fails closed
        cmake_dir = root / "cmake_out" / "arm64-v8a"
        cmake_dir.mkdir(parents=True)
        (cmake_dir / "libtilawa.so").write_bytes(_build_synthetic_elf64_arm64(soname="libtilawa.so", needed=("libc.so",)))
        r = verify_package(good_apk, ev_path, cmake_lib_dirs=[root / "cmake_out"])
        expect((not r.passed) and any("CMake output SHA-256 mismatch" in f for f in r.failures), f"11. CMake SHA mismatch not caught: {r.failures}")

        # 12. Missing required AAR native lib fails closed
        apk_no_aar = make_pkg(
            "noaar.apk",
            {
                "lib/arm64-v8a/libharmony_engine.so": (eng_so, zipfile.ZIP_STORED),
                "assets/hexagon/v81/libq4_dsp_skel.so": (dsp_v81, zipfile.ZIP_STORED),
            },
        )
        r = verify_package(apk_no_aar, ev_path)
        expect((not r.passed) and any("Missing required AAR native library" in f for f in r.failures), f"12. Missing AAR not caught: {r.failures}")

        # 13. V5 purge fails closed on bundled waraqa_v1_q8.q4ocr
        apk_waraqa = make_pkg(
            "waraqa.apk",
            {
                "lib/arm64-v8a/libharmony_engine.so": (eng_so, zipfile.ZIP_STORED),
                "lib/arm64-v8a/libLiteRt.so": (litert_so, zipfile.ZIP_STORED),
                "assets/hexagon/v81/libq4_dsp_skel.so": (dsp_v81, zipfile.ZIP_STORED),
                "assets/waraqa/waraqa_v1_q8.q4ocr": (b"Q4OC", zipfile.ZIP_STORED),
            },
        )
        r = verify_package(apk_waraqa, ev_path, enforce_v5_purge=True)
        expect((not r.passed) and any("waraqa_v1_q8.q4ocr" in f for f in r.failures), f"13. Bundled waraqa not caught: {r.failures}")

        # 14. Banned AudarAI custom license asset fails closed unconditionally
        apk_audar = make_pkg(
            "audar.apk",
            {
                "lib/arm64-v8a/libharmony_engine.so": (eng_so, zipfile.ZIP_STORED),
                "lib/arm64-v8a/libLiteRt.so": (litert_so, zipfile.ZIP_STORED),
                "assets/hexagon/v81/libq4_dsp_skel.so": (dsp_v81, zipfile.ZIP_STORED),
                "assets/licenses/AUDARAI_OPEN_LICENSE_1_0.txt": (b"audar", zipfile.ZIP_DEFLATED),
            },
        )
        r = verify_package(apk_audar, ev_path)
        expect((not r.passed) and any("LICENSE FIREWALL VIOLATION" in f and "AUDARAI_OPEN_LICENSE_1_0.txt" in f for f in r.failures), f"14. AudarAI license not caught: {r.failures}")

        # 15. Missing required CMake libtilawa.so fails closed even under --allow-missing-required
        manifest_req_cmake = json.loads(ev_path.read_text(encoding="utf-8"))
        manifest_req_cmake["cmake_native_libs"]["tilawa_jni"]["required"] = True
        ev_req_cmake = root / "EV_req_cmake.json"
        ev_req_cmake.write_text(json.dumps(manifest_req_cmake), encoding="utf-8")
        apk_debug_no_tilawa = make_pkg(
            "debug_no_tilawa.apk",
            {
                "lib/arm64-v8a/libLiteRt.so": (litert_so, zipfile.ZIP_STORED),
            },
        )
        r = verify_package(apk_debug_no_tilawa, ev_req_cmake, require_all_required_engine=False)
        expect((not r.passed) and any("Missing required CMake native library" in f and "libtilawa.so" in f for f in r.failures), f"15. Missing required CMake lib not caught: {r.failures}")

        # 16. Source-only debug APK (--allow-missing-required) passes with required AAR + CMake libs, fails if required AAR missing
        apk_debug_ok = make_pkg(
            "debug_ok.apk",
            {
                "lib/arm64-v8a/libLiteRt.so": (litert_so, zipfile.ZIP_STORED),
                "lib/arm64-v8a/libtilawa.so": (tilawa_so, zipfile.ZIP_STORED),
            },
        )
        r = verify_package(apk_debug_ok, ev_req_cmake, require_all_required_engine=False, enforce_v5_purge=True)
        expect(r.passed and len(r.so_records) == 2, f"16a. Source-only debug APK failed: {r.failures}")
        apk_debug_no_aar = make_pkg(
            "debug_no_aar.apk",
            {
                "lib/arm64-v8a/libtilawa.so": (tilawa_so, zipfile.ZIP_STORED),
            },
        )
        r = verify_package(apk_debug_no_aar, ev_req_cmake, require_all_required_engine=False)
        expect((not r.passed) and any("Missing required AAR native library" in f and "libLiteRt.so" in f for f in r.failures), f"16b. Missing required AAR in debug APK not caught: {r.failures}")

        # 17. Case-variant banned license asset fails closed
        apk_case_lic = make_pkg(
            "case_lic.apk",
            {
                "lib/arm64-v8a/libharmony_engine.so": (eng_so, zipfile.ZIP_STORED),
                "lib/arm64-v8a/libLiteRt.so": (litert_so, zipfile.ZIP_STORED),
                "assets/hexagon/v81/libq4_dsp_skel.so": (dsp_v81, zipfile.ZIP_STORED),
                "assets/licenses/bigscience_open_rail_m.txt": (b"rail", zipfile.ZIP_DEFLATED),
            },
        )
        r = verify_package(apk_case_lic, ev_path)
        expect((not r.passed) and any("LICENSE FIREWALL VIOLATION" in f for f in r.failures), f"17. Case-variant banned asset not caught: {r.failures}")

        # 18. Empty --cmake-lib-dir fails closed instead of silently skipping libtilawa.so SHA-256
        empty_cmake_dir = root / "empty_cmake"
        empty_cmake_dir.mkdir(parents=True)
        r = verify_package(good_apk, ev_path, cmake_lib_dirs=[empty_cmake_dir])
        expect((not r.passed) and any("missing CMake reference build for libtilawa.so" in f for f in r.failures), f"18. Empty cmake-lib-dir silently skipped: {r.failures}")

        # 19. Multi-variant ambiguous --cmake-lib-dir fails closed
        amb_dir = root / "amb_cmake"
        (amb_dir / "playRelease" / "arm64-v8a").mkdir(parents=True)
        (amb_dir / "sideloadRelease" / "arm64-v8a").mkdir(parents=True)
        (amb_dir / "playRelease" / "arm64-v8a" / "libtilawa.so").write_bytes(tilawa_so)
        (amb_dir / "sideloadRelease" / "arm64-v8a" / "libtilawa.so").write_bytes(_build_synthetic_elf64_arm64(soname="libtilawa.so", needed=("libc.so",)))
        r = verify_package(good_apk, ev_path, cmake_lib_dirs=[amb_dir])
        expect((not r.passed) and any("Ambiguous CMake build outputs for libtilawa.so" in f for f in r.failures), f"19. Ambiguous multi-variant cmake-lib-dir not caught: {r.failures}")

    print("SELF_TEST_PASS: 19/19 packaged APK/AAB ELF, 16KB, DT_NEEDED, SHA-256 & License Firewall checks PASSED")


def main(argv: Optional[Sequence[str]] = None) -> int:
    ap = argparse.ArgumentParser(description="Harmony v5.0 Full-APK/AAB 16 KB ELF, DT_NEEDED & SHA-256 Gate")
    ap.add_argument("--self-test", action="store_true", help="Run built-in synthetic self-tests and exit")
    ap.add_argument("--manifest", type=pathlib.Path, default=pathlib.Path("ENGINE_VERSION.json"))
    ap.add_argument("--cmake-lib-dir", type=pathlib.Path, action="append", default=[])
    ap.add_argument("--allow-missing-required", action="store_true", help="Do not fail on missing required engine libs (debug/source-only APKs)")
    ap.add_argument("--enforce-v5-purge", action="store_true", help="Fail if orphaned v4 binaries like libharmony_reflex_engine.so remain")
    ap.add_argument("--readelf", default="", help="Optional path to llvm-readelf/readelf for independent 16KB PT_LOAD cross-check")
    ap.add_argument("--json-out", type=pathlib.Path, default=None, help="Optional path to write JSON audit receipt")
    ap.add_argument("packages", nargs="*", type=pathlib.Path, help="APK / AAB files to verify")
    args = ap.parse_args(argv)

    if args.self_test:
        run_self_test()
        return 0

    if not args.packages:
        ap.error("Provide one or more APK/AAB paths (or --self-test)")

    readelf_bin = args.readelf.strip() or shutil.which("llvm-readelf") or shutil.which("readelf") or ""
    reports: List[VerificationReport] = []
    any_fail = False
    for pkg in args.packages:
        rep = verify_package(
            pkg,
            args.manifest,
            require_all_required_engine=not args.allow_missing_required,
            enforce_v5_purge=args.enforce_v5_purge,
            cmake_lib_dirs=args.cmake_lib_dir,
            readelf_bin=readelf_bin or None,
        )
        reports.append(rep)
        status = "PASS" if rep.passed else "FAIL"
        print(f"[verify_packaged_apk_elf] {status}: {pkg} ({len(rep.so_records)} native .so audited)")
        for rec in rep.so_records:
            print(
                f"  - {rec.entry_path} [{rec.source_category}] {rec.size_bytes} B "
                f"align={rec.pt_load_aligns} needed={rec.needed} sha256={rec.sha256[:16]}..."
            )
        if not rep.passed:
            any_fail = True
            for err in rep.failures:
                print(f"  ERROR: {err}", file=sys.stderr)

    if args.json_out is not None:
        args.json_out.parent.mkdir(parents=True, exist_ok=True)
        payload = [
            {
                "package_path": r.package_path,
                "package_type": r.package_type,
                "passed": r.passed,
                "failures": r.failures,
                "so_records": [rec.__dict__ for rec in r.so_records],
            }
            for r in reports
        ]
        args.json_out.write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")

    return 1 if any_fail else 0


if __name__ == "__main__":
    raise SystemExit(main())
