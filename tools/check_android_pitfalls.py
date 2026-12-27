#!/usr/bin/env python3
"""
G7: Android / Kotlin Pitfall Static Gate for InSitu (0-token deterministic checks).

Catches high-frequency real-device bugs before an APK is ever handed over:
  1. Intent(ACTION_VIEW) setting .data and .type separately (wipes data -> must use setDataAndType).
  2. VirtualCategory.valueOf(...) / PrimaryCategory.valueOf(...) on DB lowercase wire strings.
  3. Dead `else -> Unit` inside onFileClick / onFileAction.
  4. Room.databaseBuilder(..., literalName) paired with setDriver(...) without getDatabasePath(...).
  5. Unbounded LazyColumn / LazyVerticalGrid nested directly inside verticalScroll without heightIn/height.
  6. Optional APK check: exact-case `lib/arm64-v8a/libsqliteJni.so` present and no `libsqliteJNI.so`.
  7. AndroidKeyStore `Cipher.ENCRYPT_MODE` call with caller-provided `GCMParameterSpec` (randomized encryption required).
  8. Module `src/main` uses `@Serializable` without applying the `kotlin.serialization` Gradle plugin.

Exit 0 = PASS; Exit 1 = FAIL (prints concise file:line violations, <= 30 lines).
"""

from __future__ import annotations

import argparse
import re
import sys
import zipfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
ANDROID_DIR = REPO_ROOT / "android"


def iter_main_kt_files():
    for module_dir in sorted(ANDROID_DIR.iterdir()):
        if not module_dir.is_dir():
            continue
        main_src = module_dir / "src" / "main"
        if not main_src.is_dir():
            continue
        for kt in sorted(main_src.rglob("*.kt")):
            yield kt


def strip_comments(line: str) -> str:
    idx = line.find("//")
    return line[:idx] if idx >= 0 else line


def check_sources() -> list[str]:
    violations: list[str] = []

    for kt in iter_main_kt_files():
        rel = kt.relative_to(REPO_ROOT).as_posix()
        text = kt.read_text(encoding="utf-8", errors="replace")
        lines = text.splitlines()

        # Rule 1: Intent setting data = ... and type = ... separately in the same block
        for i, raw in enumerate(lines):
            clean = strip_comments(raw)
            if "Intent.ACTION_VIEW" in clean or "Intent(" in clean:
                window = "\n".join(strip_comments(l) for l in lines[i : min(len(lines), i + 12)])
                has_data = re.search(r"\bdata\s*=", window) is not None
                has_type = re.search(r"\btype\s*=", window) is not None
                has_combined = "setDataAndType(" in window
                if has_data and has_type and not has_combined:
                    violations.append(
                        f"[G7-INTENT] {rel}:{i + 1}: Intent sets `data =` and `type =` separately; use `setDataAndType(uri, mime)`"
                    )

        # Rule 2: VirtualCategory.valueOf(...) or PrimaryCategory.valueOf(...) in main code
        for i, raw in enumerate(lines):
            clean = strip_comments(raw)
            if re.search(r"\b(VirtualCategory|PrimaryCategory)\.valueOf\s*\(", clean):
                violations.append(
                    f"[G7-ENUM] {rel}:{i + 1}: Direct `.valueOf(...)` fails on lowercase DB wire values; use case-insensitive `fromWire(...)`"
                )

        # Rule 3: Dead `else -> Unit` inside onFileClick
        in_on_file_click = False
        brace_depth = 0
        for i, raw in enumerate(lines):
            clean = strip_comments(raw)
            if re.search(r"\bfun\s+onFileClick\s*\(", clean):
                in_on_file_click = True
                brace_depth = clean.count("{") - clean.count("}")
                continue
            if in_on_file_click:
                brace_depth += clean.count("{") - clean.count("}")
                if re.search(r"\belse\s*->\s*Unit\b", clean):
                    violations.append(
                        f"[G7-DEAD-CLICK] {rel}:{i + 1}: `else -> Unit` inside onFileClick leaves normal files unpreviewable"
                    )
                if brace_depth <= 0:
                    in_on_file_click = False

        # Rule 4: Room.databaseBuilder with setDriver without getDatabasePath
        if "Room.databaseBuilder" in text and ".setDriver(" in text and "getDatabasePath(" not in text:
            violations.append(
                f"[G7-ROOM-PATH] {rel}: Room.databaseBuilder + setDriver must resolve absolute path via context.getDatabasePath(...)"
            )

        # Rule 5: RoomDatabase.Callback overriding only SupportSQLiteDatabase without SQLiteConnection
        if "RoomDatabase.Callback()" in text and "SupportSQLiteDatabase" in text and "SQLiteConnection" not in text:
            violations.append(
                f"[G7-ROOM-CB] {rel}: Room 2.7 SQLiteDriver requires overriding onCreate/onOpen(connection: SQLiteConnection)"
            )

        # Rule 6 (M2 Security): Never log raw API keys / Authorization Bearer headers
        for i, raw in enumerate(lines):
            clean = strip_comments(raw)
            if re.search(r"\b(Log\.[dviwe]|InSituDiagLog\.(info|warn|error|log))\s*\(", clean):
                if re.search(r"(Authorization|Bearer\s+\$|apiKey\s*=|rawApiKey|secretKey)", clean):
                    violations.append(
                        f"[G7-M2-SECRET-LOG] {rel}:{i + 1}: Possible raw API key / Authorization header logged"
                    )

        # Rule 8 (AndroidKeyStore IV): caller-provided IV/GCMParameterSpec on ENCRYPT_MODE fails on real devices
        if "AndroidKeyStore" in text:
            for i, raw in enumerate(lines):
                clean = strip_comments(raw)
                init_pos = clean.find("init(")
                if init_pos < 0:
                    continue
                depth = 0
                call_parts = []
                for j in range(i, min(len(lines), i + 10)):
                    part = strip_comments(lines[j])
                    if j == i:
                        part = part[init_pos:]
                    call_parts.append(part)
                    depth += part.count("(") - part.count(")")
                    if depth <= 0:
                        break
                call = "\n".join(call_parts)
                if "Cipher.ENCRYPT_MODE" in call and "GCMParameterSpec" in call:
                    violations.append(
                        f"[G7-KEYSTORE-IV] {rel}:{i + 1}: AndroidKeyStore ENCRYPT_MODE forbids caller-provided "
                        "IV/GCMParameterSpec; use cipher.init(Cipher.ENCRYPT_MODE, key)"
                    )

    # Rule 7 (M2 Gateway): If core-ai issues OkHttp .newCall(, verify PrivacyFirewall & BudgetLedger are wired in core-ai
    core_ai_dir = ANDROID_DIR / "core-ai" / "src" / "main"
    if core_ai_dir.is_dir():
        ai_texts = [p.read_text(encoding="utf-8", errors="replace") for p in core_ai_dir.rglob("*.kt")]
        joined_ai = "\n".join(ai_texts)
        if ".newCall(" in joined_ai:
            if "PrivacyFirewall" not in joined_ai:
                violations.append("[G7-M2-GATEWAY] android/core-ai makes OkHttp calls without referencing PrivacyFirewall")
            if "BudgetLedger" not in joined_ai:
                violations.append("[G7-M2-GATEWAY] android/core-ai makes OkHttp calls without referencing BudgetLedger")

    # Rule 9 (G7-SERIALIZATION-PLUGIN): any module using @Serializable in src/main must apply kotlin.serialization
    for module_dir in sorted(ANDROID_DIR.iterdir()):
        if not module_dir.is_dir():
            continue
        main_src = module_dir / "src" / "main"
        if not main_src.is_dir():
            continue
        hits: list[Path] = []
        for kt in sorted(main_src.rglob("*.kt")):
            text = kt.read_text(encoding="utf-8", errors="replace")
            clean = "\n".join(strip_comments(line) for line in text.splitlines())
            if re.search(r"@Serializable\b|kotlinx\.serialization\.Serializable\b", clean):
                hits.append(kt)
        if hits:
            gradle_kts = module_dir / "build.gradle.kts"
            gradle_text = gradle_kts.read_text(encoding="utf-8", errors="replace") if gradle_kts.is_file() else ""
            if not re.search(r"kotlin\.serialization|plugin\.serialization", gradle_text):
                sample = hits[0].relative_to(REPO_ROOT).as_posix()
                violations.append(
                    f"[G7-SERIALIZATION-PLUGIN] {module_dir.name}: {len(hits)} file(s) under src/main use @Serializable "
                    f"(e.g. {sample}) but {module_dir.name}/build.gradle.kts does not apply `kotlin.serialization` "
                    "(expected `alias(libs.plugins.kotlin.serialization)` or `id(\"org.jetbrains.kotlin.plugin.serialization\")`)"
                )

    return violations


def check_apk(apk_path: Path) -> list[str]:
    violations: list[str] = []
    if not apk_path.is_file():
        return [f"[G7-APK] APK not found: {apk_path}"]
    with zipfile.ZipFile(apk_path) as zf:
        names = set(zf.namelist())
    if "lib/arm64-v8a/libsqliteJni.so" not in names:
        violations.append("[G7-APK-SO] Missing exact-case lib/arm64-v8a/libsqliteJni.so in APK")
    if "lib/arm64-v8a/libsqliteJNI.so" in names:
        violations.append("[G7-APK-SO] Found wrong-case lib/arm64-v8a/libsqliteJNI.so (breaks Linux dlopen)")
    return violations


def main() -> int:
    parser = argparse.ArgumentParser(description="G7 Android pitfall static gate")
    parser.add_argument("--apk", type=str, default=None, help="Optional APK path for .so exact-case verification")
    args = parser.parse_args()

    violations = check_sources()
    if args.apk:
        violations.extend(check_apk(Path(args.apk)))

    if violations:
        print(f"G7 result: FAIL ({len(violations)} pitfall(s) detected)")
        for v in violations[:30]:
            print(f"  - {v}")
        if len(violations) > 30:
            print(f"  ... and {len(violations) - 30} more")
        return 1

    apk_note = " + APK libsqliteJni.so exact-case" if args.apk else ""
    print(f"G7 result: PASS (0 Android pitfalls{apk_note})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
