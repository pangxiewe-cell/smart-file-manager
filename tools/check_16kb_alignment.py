#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""G6 gate for InSitu: Android 15 16KB page-size alignment checker (V1 / V2 / V3).

Implements docs/03 section 6.4.2:
  V1  APK zip: every lib/**/*.so must be STORED (uncompressed) and its data offset must
      be 16KB (0x4000) aligned; when zipalign is available it also runs
      `zipalign -c -P 16 -v 4 <apk>` and requires "Verification successful".
  V2  Each .so ELF: every PT_LOAD program header must have p_align == 0x4000.
      Parsed natively in pure Python (no external tool required); optionally cross-checked
      with `llvm-readelf -lW` when an NDK readelf binary is available.
  V3  Static inventory: at least one .so must exist; libsqliteJni.so (case-insensitive
      match on libsqlitejni.so) is required; an OCR inference engine (libncnn.so or
      libonnxruntime.so) is required unless --ocr-optional is passed.

Pure Python 3 standard library only. Cross-platform (Windows / Linux / macOS).
"""

from __future__ import annotations

import argparse
import os
import shutil
import struct
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

PAGE_16KB = 0x4000
PT_LOAD = 1
ELF_MAGIC = b"\x7fELF"


def parse_elf_load_aligns(data: bytes, label: str) -> tuple[list[int], list[str]]:
    """Return (p_align values of all PT_LOAD segments, error list)."""
    errors: list[str] = []
    if len(data) < 52 or data[:4] != ELF_MAGIC:
        errors.append(f"{label}: not a valid ELF file")
        return [], errors

    ei_class = data[4]
    if ei_class == 2:  # ELF64
        if len(data) < 64:
            errors.append(f"{label}: truncated ELF64 header")
            return [], errors
        e_phoff = struct.unpack_from("<Q", data, 0x20)[0]
        e_phentsize = struct.unpack_from("<H", data, 0x36)[0]
        e_phnum = struct.unpack_from("<H", data, 0x38)[0]
        is64 = True
    elif ei_class == 1:  # ELF32
        e_phoff = struct.unpack_from("<I", data, 0x1C)[0]
        e_phentsize = struct.unpack_from("<H", data, 0x2A)[0]
        e_phnum = struct.unpack_from("<H", data, 0x2C)[0]
        is64 = False
    else:
        errors.append(f"{label}: unsupported ELF class {ei_class}")
        return [], errors

    if e_phnum == 0 or e_phoff == 0:
        errors.append(f"{label}: no program headers found")
        return [], errors

    aligns: list[int] = []
    for idx in range(e_phnum):
        off = e_phoff + idx * e_phentsize
        if off + e_phentsize > len(data):
            errors.append(f"{label}: program header #{idx} out of bounds")
            break
        p_type = struct.unpack_from("<I", data, off)[0]
        if p_type != PT_LOAD:
            continue
        if is64:
            p_align = struct.unpack_from("<Q", data, off + 0x30)[0]
        else:
            p_align = struct.unpack_from("<I", data, off + 0x1C)[0]
        aligns.append(p_align)

    if not aligns:
        errors.append(f"{label}: no PT_LOAD segment found")
    return aligns, errors


def find_tool(explicit: str | None, name: str, extra_dirs: list[Path]) -> str | None:
    if explicit:
        return explicit
    for d in extra_dirs:
        if not d.is_dir():
            continue
        for candidate in d.rglob(name):
            if candidate.is_file():
                return str(candidate)
        exe = d / f"{name}.exe"
        if exe.is_file():
            return str(exe)
    found = shutil.which(name)
    return found


def find_zipalign(explicit: str | None) -> str | None:
    if explicit:
        return explicit
    dirs: list[Path] = []
    for env_name in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        value = os.environ.get(env_name)
        if value:
            bt = Path(value) / "build-tools"
            if bt.is_dir():
                # Prefer the newest build-tools version.
                versions = sorted(bt.iterdir(), reverse=True)
                dirs.extend(versions)
    home_bt = Path.home() / "Android" / "Sdk" / "build-tools"
    if home_bt.is_dir():
        dirs.extend(sorted(home_bt.iterdir(), reverse=True))
    for d in dirs:
        if d.is_file() and d.name.lower().startswith("zipalign"):
            return str(d)
        if d.is_dir():
            for candidate in d.glob("zipalign*"):
                if candidate.is_file():
                    return str(candidate)
    return shutil.which("zipalign")


def find_llvm_readelf(explicit: str | None) -> str | None:
    if explicit:
        return explicit
    dirs: list[Path] = []
    for env_name in ("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT"):
        value = os.environ.get(env_name)
        if value:
            dirs.append(Path(value) / "toolchains" / "llvm" / "prebuilt")
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if sdk:
        ndk_dir = Path(sdk) / "ndk"
        if ndk_dir.is_dir():
            for ndk in sorted(ndk_dir.iterdir(), reverse=True):
                dirs.append(ndk / "toolchains" / "llvm" / "prebuilt")
    for d in dirs:
        if d.is_file():
            return str(d)
        if d.is_dir():
            for candidate in d.rglob("llvm-readelf*"):
                if candidate.is_file() and not candidate.name.endswith(".py"):
                    return str(candidate)
    return shutil.which("llvm-readelf")


def run_zipalign(zipalign: str, apk: Path, errors: list[str], notes: list[str]) -> None:
    cmd = [zipalign, "-c", "-P", "16", "-v", "4", str(apk)]
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=180)
    except (OSError, subprocess.TimeoutExpired) as exc:
        errors.append(f"V1 zipalign failed to run ({zipalign}): {exc}")
        return
    output = (proc.stdout or "") + "\n" + (proc.stderr or "")
    if proc.returncode != 0 or "Verification successful" not in output:
        tail = "\n".join(output.strip().splitlines()[-12:])
        errors.append(f"V1 zipalign -c -P 16 -v 4 failed (exit={proc.returncode}):\n{tail}")
    else:
        notes.append("V1 zipalign -c -P 16 -v 4: Verification successful")


def check_llvm_readelf(readelf: str, so_name: str, so_bytes: bytes, errors: list[str], notes: list[str]) -> None:
    with tempfile.TemporaryDirectory(prefix="insitu_16kb_") as tmp:
        so_path = Path(tmp) / Path(so_name).name
        so_path.write_bytes(so_bytes)
        try:
            proc = subprocess.run([readelf, "-lW", str(so_path)], capture_output=True, text=True, timeout=60)
        except (OSError, subprocess.TimeoutExpired) as exc:
            notes.append(f"V2 llvm-readelf cross-check skipped for {so_name}: {exc}")
            return
        if proc.returncode != 0:
            errors.append(f"V2 llvm-readelf failed for {so_name}: {(proc.stderr or '').strip()[:200]}")
            return
        load_aligns: list[str] = []
        for line in (proc.stdout or "").splitlines():
            stripped = line.strip()
            if stripped.startswith("LOAD"):
                cols = stripped.split()
                if cols:
                    load_aligns.append(cols[-1])
        if not load_aligns:
            errors.append(f"V2 llvm-readelf found no LOAD segments in {so_name}")
            return
        for align_text in load_aligns:
            try:
                align_val = int(align_text, 16)
            except ValueError:
                errors.append(f"V2 llvm-readelf returned unparsable Align '{align_text}' for {so_name}")
                continue
            if align_val != PAGE_16KB:
                errors.append(
                    f"V2 llvm-readelf LOAD Align=0x{align_val:x} for {so_name} (expected 0x{PAGE_16KB:x})"
                )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="InSitu G6 gate: 16KB page-size alignment checker (V1/V2/V3)")
    parser.add_argument("--apk", type=Path, required=True, help="path to Release (or Debug) APK")
    parser.add_argument("--zipalign", type=str, default=None, help="explicit zipalign executable path")
    parser.add_argument("--llvm-readelf", type=str, default=None, help="explicit llvm-readelf executable path")
    parser.add_argument("--skip-zipalign", action="store_true", help="skip external zipalign invocation (zip checks still run)")
    parser.add_argument("--skip-readelf", action="store_true", help="skip llvm-readelf cross-check")
    parser.add_argument("--no-require-sqlite", action="store_true", help="do not require libsqliteJni.so (V3)")
    parser.add_argument("--ocr-optional", action="store_true", help="do not require libncnn.so/libonnxruntime.so (V3)")
    parser.add_argument("--require", action="append", default=[], help="additional required .so basename (repeatable)")
    args = parser.parse_args(argv)

    apk = args.apk.resolve()
    if not apk.is_file():
        print(f"G6 ERROR: APK not found: {apk}", file=sys.stderr)
        return 2

    errors: list[str] = []
    notes: list[str] = []

    try:
        zf = zipfile.ZipFile(apk, "r")
    except (zipfile.BadZipFile, OSError) as exc:
        print(f"G6 ERROR: cannot open APK as zip: {exc}", file=sys.stderr)
        return 2

    with zf:
        so_infos = [info for info in zf.infolist() if info.filename.lower().endswith(".so")]
        so_basenames = sorted({Path(info.filename).name for info in so_infos})
        print(f"G6 APK: {apk}")
        print(f"G6 native libraries ({len(so_infos)}): {', '.join(so_basenames) if so_basenames else '<none>'}")

        # ---- V3 static inventory ----
        if not so_infos:
            errors.append("V3 no .so files found inside APK (native libraries are required)")
        if not args.no_require_sqlite and not any(name.lower() == "libsqlitejni.so" for name in so_basenames):
            errors.append("V3 required native library missing: libsqliteJni.so (androidx.sqlite:sqlite-bundled)")
        ocr_names = {"libncnn.so", "libonnxruntime.so"}
        if not args.ocr_optional and not (ocr_names & set(so_basenames)):
            errors.append("V3 OCR inference engine library missing: expected libncnn.so or libonnxruntime.so")
        for required in args.require:
            if required not in so_basenames:
                errors.append(f"V3 required native library missing: {required}")

        # ---- V1 zip entry compression + 16KB data alignment ----
        raw_apk = apk.read_bytes()
        for info in so_infos:
            name = info.filename
            if info.compress_type != zipfile.ZIP_STORED:
                errors.append(f"V1 {name}: .so must be stored uncompressed (compress_type={info.compress_type})")
            else:
                # Read local file header to compute the real data offset (central dir may differ).
                off = info.header_offset
                if off + 30 > len(raw_apk) or raw_apk[off : off + 4] != b"PK\x03\x04":
                    errors.append(f"V1 {name}: invalid local file header")
                else:
                    fname_len, extra_len = struct.unpack_from("<HH", raw_apk, off + 26)
                    data_offset = off + 30 + fname_len + extra_len
                    if data_offset % PAGE_16KB != 0:
                        errors.append(
                            f"V1 {name}: zip data offset 0x{data_offset:x} is not 16KB aligned "
                            f"(remainder 0x{data_offset % PAGE_16KB:x})"
                        )
                    else:
                        notes.append(f"V1 {name}: STORED, data offset 0x{data_offset:x} 16KB aligned")

        # ---- V2 ELF PT_LOAD alignment ----
        readelf = None if args.skip_readelf else find_llvm_readelf(args.llvm_readelf)
        if args.skip_readelf:
            notes.append("V2 llvm-readelf cross-check skipped by flag")
        elif not readelf:
            notes.append("V2 llvm-readelf not found; pure-Python ELF parser is authoritative")
        else:
            notes.append(f"V2 llvm-readelf cross-check enabled: {readelf}")

        for info in so_infos:
            name = info.filename
            try:
                data = zf.read(info)
            except (zipfile.BadZipFile, OSError, RuntimeError) as exc:
                errors.append(f"V2 {name}: cannot read from APK: {exc}")
                continue
            aligns, elf_errors = parse_elf_load_aligns(data, name)
            errors.extend(f"V2 {e}" for e in elf_errors)
            if aligns:
                bad = [a for a in aligns if a != PAGE_16KB]
                if bad:
                    pretty = ", ".join(f"0x{a:x}" for a in bad)
                    errors.append(
                        f"V2 {name}: PT_LOAD p_align={pretty} (expected 0x{PAGE_16KB:x} = 16384 bytes)"
                    )
                else:
                    notes.append(f"V2 {name}: {len(aligns)} PT_LOAD segment(s) p_align=0x{PAGE_16KB:x}")
            if readelf:
                check_llvm_readelf(readelf, name, data, errors, notes)

    # ---- V1 external zipalign ----
    if args.skip_zipalign:
        notes.append("V1 external zipalign skipped by flag (internal zip alignment checks still applied)")
    else:
        zipalign = find_zipalign(args.zipalign)
        if not zipalign:
            errors.append(
                "V1 zipalign executable not found (set --zipalign or ANDROID_HOME build-tools, "
                "or pass --skip-zipalign for offline checks)"
            )
        else:
            notes.append(f"V1 zipalign: {zipalign}")
            run_zipalign(zipalign, apk, errors, notes)

    for note in notes:
        print(f"INFO  {note}")

    if errors:
        print("\nG6 FAILED — 16KB page-size alignment violations:", file=sys.stderr)
        for err in errors:
            print(f"  ERROR {err}", file=sys.stderr)
        print(f"\nG6 result: FAIL ({len(errors)} violation(s))", file=sys.stderr)
        return 1
    print("G6 result: PASS (V1 zip/zipalign + V2 ELF PT_LOAD 0x4000 + V3 native inventory)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
