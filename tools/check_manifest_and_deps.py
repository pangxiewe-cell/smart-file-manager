#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""G2 gate for InSitu: Manifest permission whitelist + zero-telemetry dependency audit.

Pure Python 3 standard library only. Cross-platform (Windows / Linux / macOS).

Checks performed:
  1. android/app/src/main/AndroidManifest.xml must not declare any forbidden permission
     (docs/03 section 1.4 / 6.1.1) and must only use permissions from the whitelist.
  2. Manifest must keep allowBackup="false", must not contain requestLegacyExternalStorage,
     and must not register a self-built BOOT_COMPLETED receiver.
  3. android/gradle/libs.versions.toml and every build.gradle.kts are scanned for
     blacklisted telemetry / ads / crash-reporting / closed-source GMS SDKs.
  4. Only the :core-ai module may reference okhttp3 / okhttp; io.ktor and
     org.apache.httpcomponents are forbidden everywhere.

Exit codes: 0 = pass, 1 = gate violation(s), 2 = usage / missing input.
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path
from typing import Iterable

# Full forbidden token list from docs/03 section 1.4 (covers the 9 red-line categories
# called out in TASK-05C: SMS, contacts, location, microphone, camera, exact alarm,
# install packages, overlay, plus Android 13 media permissions).
# Note: PACKAGE_USAGE_STATS is permitted only for StorageStatsManager; see
# check_usage_stats_manager_absent() which bans any UsageStatsManager reference.
FORBIDDEN_PERMISSIONS = {
    "android.permission.READ_SMS",
    "android.permission.READ_CONTACTS",
    "android.permission.ACCESS_FINE_LOCATION",
    "android.permission.ACCESS_COARSE_LOCATION",
    "android.permission.RECORD_AUDIO",
    "android.permission.CAMERA",
    "android.permission.SCHEDULE_EXACT_ALARM",
    "android.permission.USE_EXACT_ALARM",
    "android.permission.REQUEST_INSTALL_PACKAGES",
    "android.permission.SYSTEM_ALERT_WINDOW",
    "android.permission.READ_MEDIA_IMAGES",
    "android.permission.READ_MEDIA_VIDEO",
    "android.permission.READ_MEDIA_AUDIO",
}

# 9 permissions declared by the app itself + 1 merged from WorkManager.
# PACKAGE_USAGE_STATS is allowed solely for StorageStatsManager (UsageStatsManager is forbidden).
DEFAULT_ALLOWED_PERMISSIONS = {
    "android.permission.INTERNET",
    "android.permission.ACCESS_NETWORK_STATE",
    "android.permission.WAKE_LOCK",
    "android.permission.MANAGE_EXTERNAL_STORAGE",
    "android.permission.QUERY_ALL_PACKAGES",
    "android.permission.POST_NOTIFICATIONS",
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
    "android.permission.PACKAGE_USAGE_STATS",
    "android.permission.RECEIVE_BOOT_COMPLETED",
}

# RECEIVE_BOOT_COMPLETED is contributed by androidx.work at manifest merge time;
# the source manifest is not expected to declare it.
MERGE_ONLY_PERMISSIONS = {"android.permission.RECEIVE_BOOT_COMPLETED"}

# (token, human readable label). Matching is case-insensitive on dependency files.
FORBIDDEN_SDK_TOKENS = [
    ("firebase-analytics", "Firebase Analytics"),
    ("firebase-crashlytics", "Firebase Crashlytics"),
    ("firebase-messaging", "Firebase Messaging"),
    ("play-services-ads", "Google Play Services Ads"),
    ("play-services-analytics", "Google Play Services Analytics"),
    ("play-services-measurement", "Google Play Services Measurement"),
    ("io.sentry", "Sentry crash reporting"),
    ("sentry-android", "Sentry Android SDK"),
    ("com.tencent.bugly", "Tencent Bugly"),
    ("bugly", "Bugly crash reporting"),
    ("com.umeng", "Umeng analytics"),
    ("umeng", "Umeng analytics"),
    ("cn.jpush", "JPush push SDK"),
    ("jpush", "JPush push SDK"),
    ("bytedance.applog", "ByteDance AppLog"),
    ("org.apache.poi", "Apache POI (forbidden by PRD 6.2)"),
    ("poi-ooxml", "Apache POI (forbidden by PRD 6.2)"),
]

# Network stacks allowed only in :core-ai (okhttp3) or nowhere (ktor / httpcomponents).
NETWORK_TOKENS = [
    (re.compile(r"okhttp", re.IGNORECASE), "okhttp3", {"core-ai"}),
    (re.compile(r"\bio\.ktor\b|ktor-client|ktor-client-", re.IGNORECASE), "io.ktor", set()),
    (re.compile(r"org\.apache\.httpcomponents", re.IGNORECASE), "org.apache.httpcomponents", set()),
]

DYNAMIC_VERSION_RE = re.compile(
    r"""^\s*(?:version\s*=\s*)?["'][^"']*(?:\+|latest\.release|latest\.integration|SNAPSHOT)["']""",
    re.IGNORECASE,
)

# Root build.gradle.kts legitimately contains the denylist tokens inside its own
# verifyArchitectureRedlines task, so for the root script we only inspect actual
# dependency declaration lines.
DEPENDENCY_LINE_RE = re.compile(
    r"\b(?:implementation|api|classpath|compileOnly|runtimeOnly|testImplementation|"
    r"testRuntimeOnly|androidTestImplementation|kapt|ksp|annotationProcessor|"
    r"debugImplementation|releaseImplementation)\s*\("
)


def iter_scannable_lines(text: str, module: str) -> list[str]:
    lines = text.splitlines()
    if module == "<root>":
        return [line for line in lines if DEPENDENCY_LINE_RE.search(line)]
    return lines


def read_text(path: Path) -> str:
    return path.read_text(encoding="utf-8-sig")


def parse_declared_permissions(manifest_text: str) -> list[str]:
    """Return every android:name declared on a uses-permission(-sdk-23) element."""
    found: list[str] = []
    # Strip XML comments so commented-out examples never count as declarations.
    cleaned = re.sub(r"<!--.*?-->", "", manifest_text, flags=re.DOTALL)
    tag_re = re.compile(r"<uses-permission(?:-sdk-23)?\b[^>]*>", re.IGNORECASE | re.DOTALL)
    name_re = re.compile(r"""android:name\s*=\s*["']([^"']+)["']""")
    for tag in tag_re.findall(cleaned):
        m = name_re.search(tag)
        if m:
            found.append(m.group(1).strip())
    return found


def check_manifest(root: Path, manifest_arg: Path | None, errors: list[str], notes: list[str]) -> None:
    manifest = manifest_arg or (root / "android" / "app" / "src" / "main" / "AndroidManifest.xml")
    if not manifest.is_file():
        errors.append(f"[manifest] missing manifest: {manifest}")
        return

    text = read_text(manifest)
    cleaned = re.sub(r"<!--.*?-->", "", text, flags=re.DOTALL)
    declared = parse_declared_permissions(text)
    declared_set = set(declared)

    if not declared_set:
        errors.append(f"[manifest] no <uses-permission> declared in {manifest}")

    # 1. Forbidden permissions (explicit + prefix families such as READ_MEDIA_*).
    for perm in sorted(declared_set):
        if perm in FORBIDDEN_PERMISSIONS:
            errors.append(f"[manifest] forbidden permission declared: {perm}")
        elif perm.startswith("android.permission.READ_MEDIA_"):
            errors.append(f"[manifest] forbidden media permission declared: {perm}")
        elif perm.endswith(".REQUEST_INSTALL_PACKAGES") or perm.endswith(".READ_SMS"):
            errors.append(f"[manifest] forbidden permission declared: {perm}")

    # 2. Whitelist snapshot. Prefer the repository snapshot when present.
    whitelist_path = root / "android" / "app" / "src" / "test" / "resources" / "allowed-permissions.txt"
    is_merged = "merged_manifests" in str(manifest).replace("\\", "/") or "merged" in manifest.name.lower()
    if whitelist_path.is_file():
        allowed = {
            line.strip()
            for line in read_text(whitelist_path).splitlines()
            if line.strip() and not line.strip().startswith("#")
        }
        notes.append(f"[manifest] whitelist snapshot loaded: {whitelist_path} ({len(allowed)} entries)")
    else:
        allowed = set(DEFAULT_ALLOWED_PERMISSIONS)
        notes.append("[manifest] allowed-permissions.txt not found, using built-in 10-entry snapshot")

    unexpected = sorted(declared_set - allowed)
    for perm in unexpected:
        errors.append(f"[manifest] permission outside whitelist snapshot: {perm}")

    missing = sorted(allowed - declared_set)
    if is_merged:
        for perm in missing:
            errors.append(f"[manifest] merged manifest is missing whitelisted permission: {perm}")
    else:
        for perm in missing:
            if perm in MERGE_ONLY_PERMISSIONS:
                notes.append(f"[manifest] merge-only permission not declared in source (expected): {perm}")
            else:
                errors.append(f"[manifest] source manifest is missing whitelisted permission: {perm}")

    # 3. Backup / legacy storage / custom boot receiver red lines.
    if re.search(r"""android:allowBackup\s*=\s*["']true["']""", cleaned, re.IGNORECASE):
        errors.append("[manifest] android:allowBackup must be false")
    if "requestLegacyExternalStorage" in cleaned:
        errors.append("[manifest] requestLegacyExternalStorage must not appear")
    for tag in re.findall(r"<receiver\b[^>]*>", cleaned, re.IGNORECASE | re.DOTALL):
        if "BootReceiver" in tag and "androidx.work" not in tag and "WorkManager" not in tag:
            errors.append(f"[manifest] self-built boot receiver is forbidden: {tag.strip()[:120]}")
    if re.search(r"""android:name\s*=\s*["'][^"']*BOOT_COMPLETED""", cleaned):
        errors.append("[manifest] custom BOOT_COMPLETED receiver is forbidden")

    notes.append(f"[manifest] declared permissions ({len(declared_set)}): {', '.join(sorted(declared_set))}")


def module_name_for(android_dir: Path, gradle_file: Path) -> str:
    """Return module directory name relative to android/ (e.g. 'core-ai', 'app')."""
    try:
        rel = gradle_file.relative_to(android_dir)
    except ValueError:
        return gradle_file.parent.name
    if len(rel.parts) <= 1:
        return "<root>"
    return rel.parts[0]


def iter_dependency_files(android_dir: Path) -> Iterable[Path]:
    for path in sorted(android_dir.rglob("build.gradle.kts")):
        try:
            rel_parts = path.relative_to(android_dir).parts
        except ValueError:
            rel_parts = path.parts
        if any(part.startswith(".") or part.lower() == "build" for part in rel_parts[:-1]):
            continue
        yield path


def check_dependencies(root: Path, errors: list[str], notes: list[str]) -> None:
    android_dir = root / "android"
    if not android_dir.is_dir():
        errors.append(f"[deps] missing android directory: {android_dir}")
        return

    toml_files = [
        p
        for p in sorted(android_dir.rglob("libs.versions.toml"))
        if not any(
            part.startswith(".") or part.lower() == "build"
            for part in p.relative_to(android_dir).parts[:-1]
        )
    ]
    if not toml_files:
        errors.append("[deps] android/gradle/libs.versions.toml not found")
    for toml in toml_files:
        text = read_text(toml)
        lowered = text.lower()
        rel = toml.relative_to(root).as_posix()
        for token, label in FORBIDDEN_SDK_TOKENS:
            if token in lowered:
                errors.append(f"[deps] forbidden SDK '{label}' referenced in {rel} (token: {token})")
        for pattern, label, _allowed_modules in NETWORK_TOKENS:
            if label == "okhttp3":
                # okhttp is allowed to be declared in the version catalog (used by :core-ai).
                continue
            if pattern.search(text):
                errors.append(f"[deps] forbidden network stack '{label}' referenced in {rel}")
        for lineno, line in enumerate(text.splitlines(), 1):
            stripped = line.strip()
            if not stripped or stripped.startswith("#"):
                continue
            if DYNAMIC_VERSION_RE.search(stripped):
                errors.append(f"[deps] dynamic version is forbidden (reproducible builds): {rel}:{lineno}: {stripped}")
        notes.append(f"[deps] scanned version catalog: {rel}")

    gradle_files = list(iter_dependency_files(android_dir))
    if not gradle_files:
        errors.append("[deps] no build.gradle.kts found under android/")
        return

    for gradle in gradle_files:
        rel = gradle.relative_to(root).as_posix()
        text = read_text(gradle)
        module = module_name_for(android_dir, gradle)
        scan_lines = iter_scannable_lines(text, module)
        scan_text = "\n".join(scan_lines)
        lowered = scan_text.lower()

        for token, label in FORBIDDEN_SDK_TOKENS:
            if token in lowered:
                errors.append(f"[deps] forbidden SDK '{label}' referenced in {rel} (token: {token})")

        for pattern, label, allowed_modules in NETWORK_TOKENS:
            if pattern.search(scan_text):
                if module in allowed_modules:
                    notes.append(f"[deps] allowed network stack '{label}' in :{module} ({rel})")
                else:
                    errors.append(
                        f"[deps] forbidden network stack '{label}' in module '{module}' ({rel}); "
                        f"only :core-ai may depend on okhttp3"
                    )

        # No module may use dynamic versions / snapshot dependencies.
        for lineno, line in enumerate(text.splitlines(), 1):
            stripped = line.strip()
            if not stripped or stripped.startswith("//"):
                continue
            if DYNAMIC_VERSION_RE.search(stripped):
                errors.append(f"[deps] dynamic version is forbidden: {rel}:{lineno}: {stripped}")

    notes.append(f"[deps] scanned {len(gradle_files)} build.gradle.kts file(s)")


def check_usage_stats_manager_absent(root: Path, errors: list[str], notes: list[str]) -> None:
    """PACKAGE_USAGE_STATS is confined to StorageStatsManager; UsageStatsManager is never allowed."""
    android_dir = root / "android"
    if not android_dir.is_dir():
        return
    scanned = 0
    for path in sorted(android_dir.rglob("*.kt")):
        try:
            rel_parts = path.relative_to(android_dir).parts
        except ValueError:
            rel_parts = path.parts
        if any(part.startswith(".") or part.lower() == "build" for part in rel_parts[:-1]):
            continue
        scanned += 1
        if "UsageStatsManager" in read_text(path):
            rel = path.relative_to(root).as_posix()
            errors.append(
                f"[deps] forbidden UsageStatsManager reference in {rel}; "
                "PACKAGE_USAGE_STATS must only be used via StorageStatsManager"
            )
    notes.append(f"[deps] scanned {scanned} .kt file(s): UsageStatsManager reference check")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="InSitu G2 gate: manifest whitelist and zero-telemetry dependency audit")
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parent.parent, help="repository root")
    parser.add_argument("--manifest", type=Path, default=None, help="override path to AndroidManifest.xml")
    args = parser.parse_args(argv)

    root = args.root.resolve()
    errors: list[str] = []
    notes: list[str] = []

    check_manifest(root, args.manifest, errors, notes)
    check_dependencies(root, errors, notes)
    check_usage_stats_manager_absent(root, errors, notes)

    for note in notes:
        print(f"INFO  {note}")
    if errors:
        print("\nG2 FAILED — red-line violations found:", file=sys.stderr)
        for err in errors:
            print(f"  ERROR {err}", file=sys.stderr)
        print(f"\nG2 result: FAIL ({len(errors)} violation(s))", file=sys.stderr)
        return 1
    print("G2 result: PASS (manifest whitelist + zero telemetry / okhttp boundary)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
