#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""G3 gate for InSitu: repository-wide hardcoded secret scanner.

Pure Python 3 standard library only. Scans source, config, docs, tests and example
JSON for real-looking API keys / tokens / private keys while skipping explicit
placeholders (YOUR_API_KEY, <API_KEY>, ${API_KEY}, sk-xxxx..., etc.).

Exit codes: 0 = clean, 1 = potential secret found, 2 = usage error.
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

SKIP_DIR_NAMES = {
    ".git",
    ".gradle",
    ".gradle-user-home",
    ".local-sdk",
    ".bootstrap",
    ".cxx",
    ".idea",
    ".vscode",
    ".venv",
    "venv",
    "__pycache__",
    "node_modules",
    "build",
    "dist",
    "out",
    "bench_corpus",
    "benchmark_output",
    ".workbuddy-ai",
}

SKIP_FILE_NAMES = {
    "check_secrets.py",  # contains the detection regexes themselves
}

BINARY_EXTENSIONS = {
    ".png", ".jpg", ".jpeg", ".gif", ".webp", ".bmp", ".ico", ".pdf", ".zip", ".apk",
    ".apks", ".xapk", ".jar", ".aar", ".so", ".dex", ".class", ".ttf", ".otf", ".mp3",
    ".mp4", ".mkv", ".ogg", ".flac", ".wav", ".m4a", ".gguf", ".onnx", ".safetensors",
    ".exe", ".dll", ".bin", ".keystore", ".jks", ".p12", ".png", ".webm", ".3gp",
}

# (name, compiled regex). Patterns are deliberately specific to avoid entropy noise.
SECRET_PATTERNS: list[tuple[str, re.Pattern[str]]] = [
    ("OpenAI/DeepSeek-style API key", re.compile(r"\bsk-(?:proj-|ant-|live-|test-)?[A-Za-z0-9_-]{20,}\b")),
    ("Anthropic API key", re.compile(r"\bsk-ant-[A-Za-z0-9_-]{20,}\b")),
    ("GitHub token", re.compile(r"\bgh[pousr]_[A-Za-z0-9]{36,}\b")),
    ("GitHub fine-grained token", re.compile(r"\bgithub_pat_[A-Za-z0-9_]{30,}\b")),
    ("AWS access key id", re.compile(r"\bAKIA[0-9A-Z]{16}\b")),
    ("AWS secret access key assignment", re.compile(r"(?i)aws_secret_access_key\s*[:=]\s*[\"']?[A-Za-z0-9/+=]{32,}")),
    ("Google API key", re.compile(r"\bAIza[0-9A-Za-z_-]{35}\b")),
    ("Slack token", re.compile(r"\bxox[baprs]-[0-9A-Za-z-]{10,}\b")),
    ("Stripe live key", re.compile(r"\bsk_live_[0-9A-Za-z]{16,}\b")),
    ("Private key block", re.compile(r"-----BEGIN (?:RSA |EC |DSA |OPENSSH |PGP )?PRIVATE KEY-----")),
    ("JWT token", re.compile(r"\beyJ[A-Za-z0-9_-]{10,}\.eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\b")),
    ("Bearer authorization header", re.compile(r"(?i)\bAuthorization\s*[:=]\s*[\"']?Bearer\s+[A-Za-z0-9._-]{20,}")),
    ("Hardcoded api_key assignment", re.compile(r"(?i)\bapi[_-]?key\s*[:=]\s*[\"'][A-Za-z0-9._-]{20,}[\"']")),
    ("Hardcoded secret assignment", re.compile(r"(?i)\b(?:client_secret|secret_key|access_token|refresh_token)\s*[:=]\s*[\"'][A-Za-z0-9._-]{20,}[\"']")),
]

PLACEHOLDER_MARKERS = [
    "your_api_key",
    "your-api-key",
    "your_",
    "placeholder",
    "example",
    "redacted",
    "dummy",
    "fake",
    "sample",
    "demo",
    "replace_me",
    "changeme",
    "xxxx",
    "****",
    "${",
    "{{",
    "<api",
    "api_key_here",
    "insert_",
    "not_a_real",
]

INLINE_ALLOW_MARKERS = ("gitleaks:allow", "pragma: allowlist secret", "secret-scan: ignore")


def looks_like_placeholder(match_text: str, line: str) -> bool:
    lowered_line = line.lower()
    lowered_match = match_text.lower()
    for marker in INLINE_ALLOW_MARKERS:
        if marker in lowered_line:
            return True
    for marker in PLACEHOLDER_MARKERS:
        if marker in lowered_line or marker in lowered_match:
            return True
    # Repeated single character padding such as sk-aaaaaaaaaaaaaaaaaaaaaaaa
    body = re.sub(r"^[A-Za-z]+[-_]", "", match_text)
    if body and len(set(body.lower())) <= 2:
        return True
    return False


def iter_files(root: Path) -> list[Path]:
    result: list[Path] = []
    for path in sorted(root.rglob("*")):
        if not path.is_file():
            continue
        try:
            rel = path.relative_to(root)
        except ValueError:
            continue
        parts = set(rel.parts)
        if parts & SKIP_DIR_NAMES:
            continue
        if path.name in SKIP_FILE_NAMES:
            continue
        if path.suffix.lower() in BINARY_EXTENSIONS:
            continue
        if path.name in {"package-lock.json", "yarn.lock"}:
            continue
        try:
            if path.stat().st_size > 5 * 1024 * 1024:
                continue
        except OSError:
            continue
        result.append(path)
    return result


def scan_file(path: Path, root: Path) -> list[tuple[str, int, str, str]]:
    hits: list[tuple[str, int, str, str]] = []
    try:
        raw = path.read_bytes()
    except OSError:
        return hits
    if b"\x00" in raw[:4096]:
        return hits
    try:
        text = raw.decode("utf-8-sig")
    except UnicodeDecodeError:
        try:
            text = raw.decode("utf-8", errors="ignore")
        except Exception:
            return hits

    rel = path.relative_to(root).as_posix()
    for lineno, line in enumerate(text.splitlines(), 1):
        if len(line) > 20000:
            continue
        for name, pattern in SECRET_PATTERNS:
            for m in pattern.finditer(line):
                matched = m.group(0)
                if looks_like_placeholder(matched, line):
                    continue
                # Avoid reporting the same span twice under overlapping patterns.
                hits.append((rel, lineno, name, matched[:12] + "…"))
    return hits


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="InSitu G3 gate: hardcoded secret scanner")
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parent.parent, help="repository root")
    args = parser.parse_args(argv)

    root = args.root.resolve()
    if not root.is_dir():
        print(f"G3 ERROR: root directory not found: {root}", file=sys.stderr)
        return 2

    files = iter_files(root)
    all_hits: list[tuple[str, int, str, str]] = []
    for path in files:
        all_hits.extend(scan_file(path, root))

    # De-duplicate by file+line+pattern while preserving order.
    seen: set[tuple[str, int, str]] = set()
    unique_hits = []
    for hit in all_hits:
        key = (hit[0], hit[1], hit[2])
        if key not in seen:
            seen.add(key)
            unique_hits.append(hit)

    print(f"G3 scanned {len(files)} file(s) with {len(SECRET_PATTERNS)} secret pattern(s)")
    if unique_hits:
        print("\nG3 FAILED — potential hardcoded secrets detected (values truncated):", file=sys.stderr)
        for rel, lineno, name, preview in unique_hits:
            print(f"  {rel}:{lineno}: [{name}] {preview}", file=sys.stderr)
        print(f"\nG3 result: FAIL ({len(unique_hits)} finding(s))", file=sys.stderr)
        return 1
    print("G3 result: PASS (0 hardcoded secrets)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
