#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""G4 gate for InSitu: UX Writing forbidden-phrase scanner.

Scans Android user-facing copy (res/values*/strings.xml and Kotlin/Compose sources
under android/, excluding build outputs and test sources) against the 12 forbidden
categories from docs/04 section 5.2. Any hit exits non-zero.

Pure Python 3 standard library only.
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

# 12 categories aligned 1:1 with the "严禁使用" column of docs/04 section 5.2.
# "一键去重（先预览）" from section 5.3 is explicitly allowed, so "一键" alone is NOT banned.
BANNED_CATEGORIES: list[tuple[str, tuple[str, ...]]] = [
    (
        "C01 清理垃圾/立即清理焦虑",
        ("垃圾", "立即清理", "一键清理", "马上清理"),
    ),
    (
        "C02 性能焦虑/一键加速",
        ("一键加速", "手机变卡", "变卡了", "卡顿严重", "手机卡顿"),
    ),
    (
        "C03 高危/安全风险恐吓",
        ("高危", "安全风险", "风险警告", "严重风险"),
    ),
    (
        "C04 一键深度清理/释放承诺",
        ("一键深度清理", "深度清理", "一键释放", "一键瘦身"),
    ),
    (
        "C05 自动挪动/自动整理误导",
        ("自动帮你挪", "自动帮你整理", "自动挪好", "自动整理完成", "已挪到", "已自动帮你"),
    ),
    (
        "C06 微信全部/越权读取承诺",
        ("微信全部", "全部聊天文件", "已扫描到微信", "微信所有文件"),
    ),
    (
        "C07 AI 代执行/已删除误导",
        ("AI 已帮你删", "AI已帮你删", "已帮你删掉", "AI 自动删除", "AI自动删除", "AI 已删除", "AI已删除"),
    ),
    (
        "C08 删除成功/永久删除",
        ("删除成功", "永久删除"),
    ),
    (
        "C09 清理模组诱导",
        ("清理模组", "模组清理", "删除模组"),
    ),
    (
        "C10 全自动管家/云端备份误导",
        ("全自动 AI", "全自动AI", "AI 管家", "AI管家", "云端智能备份", "云端备份", "云备份"),
    ),
    (
        "C11 自动接管 BT/做种",
        ("自动接管", "接管 BT", "接管BT", "接管做种", "自动做种"),
    ),
    (
        "C12 免费无限 AI",
        ("免费无限", "无限 AI", "无限AI", "免费 AI", "免费AI", "无限额度"),
    ),
]

# Precompile with whitespace tolerance for phrases containing spaces.
_COMPILED: list[tuple[str, list[re.Pattern[str]]]] = []
for _name, _phrases in BANNED_CATEGORIES:
    _patterns = []
    for _phrase in _phrases:
        _parts = [re.escape(p) for p in _phrase.split()]
        _patterns.append(re.compile(r"\s*".join(_parts), re.IGNORECASE))
    _COMPILED.append((_name, _patterns))


def iter_targets(android_dir: Path) -> list[Path]:
    targets: list[Path] = []
    skip_dirs = {"build", ".gradle", ".idea", "test", "androidtest", "generated"}
    for path in sorted(android_dir.rglob("*")):
        if not path.is_file():
            continue
        rel_parts = [p.lower() for p in path.relative_to(android_dir).parts]
        if any(p in skip_dirs or p.startswith(".") for p in rel_parts[:-1]):
            continue
        name = path.name.lower()
        if name == "strings.xml":
            targets.append(path)
        elif path.suffix == ".kt":
            # Skip test sources (src/test, src/androidTest) — they may assert banned strings.
            if "src" in rel_parts:
                idx = rel_parts.index("src")
                if idx + 1 < len(rel_parts) and rel_parts[idx + 1] in {"test", "androidtest"}:
                    continue
            targets.append(path)
    return targets


def strip_xml_comments(text: str) -> str:
    return re.sub(r"<!--.*?-->", "", text, flags=re.DOTALL)


def scan_text(path: Path, text: str, root: Path, hits: list[tuple[str, int, str, str]]) -> None:
    rel = path.relative_to(root).as_posix()
    is_kt = path.suffix == ".kt"
    in_block_comment = False
    for lineno, line in enumerate(text.splitlines(), 1):
        stripped = line.strip()
        if is_kt:
            if in_block_comment:
                if "*/" in stripped:
                    in_block_comment = False
                continue
            if stripped.startswith("/*"):
                if "*/" not in stripped[2:]:
                    in_block_comment = True
                continue
            if stripped.startswith("//") or stripped.startswith("*"):
                continue
        for category, patterns in _COMPILED:
            for pattern in patterns:
                m = pattern.search(line)
                if m:
                    hits.append((rel, lineno, category, m.group(0)))
                    break


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="InSitu G4 gate: UX copy forbidden-phrase scanner")
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parent.parent, help="repository root")
    parser.add_argument("--path", type=Path, default=None, help="override directory to scan (default: <root>/android)")
    args = parser.parse_args(argv)

    root = args.root.resolve()
    target_dir = (args.path or (root / "android")).resolve()
    if not target_dir.is_dir():
        print(f"G4 ERROR: scan directory not found: {target_dir}", file=sys.stderr)
        return 2

    targets = iter_targets(target_dir)
    if not targets:
        print(f"G4 WARNING: no strings.xml or .kt files found under {target_dir}")
        return 0

    hits: list[tuple[str, int, str, str]] = []
    for path in targets:
        try:
            text = path.read_text(encoding="utf-8-sig")
        except UnicodeDecodeError as exc:
            print(f"G4 ERROR: cannot decode {path} as UTF-8: {exc}", file=sys.stderr)
            return 2
        if path.name.lower() == "strings.xml":
            text = strip_xml_comments(text)
        scan_text(path, text, root, hits)

    print(f"G4 scanned {len(targets)} file(s) against {len(BANNED_CATEGORIES)} forbidden copy categories")
    if hits:
        print("\nG4 FAILED — forbidden UX copy detected:", file=sys.stderr)
        for rel, lineno, category, matched in hits:
            print(f"  {rel}:{lineno}: [{category}] matched '{matched}'", file=sys.stderr)
        print(f"\nG4 result: FAIL ({len(hits)} hit(s))", file=sys.stderr)
        return 1
    print("G4 result: PASS (0 forbidden UX copy hits)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
