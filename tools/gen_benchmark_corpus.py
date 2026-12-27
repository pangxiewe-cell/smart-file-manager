#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Deterministic 10,000-file open benchmark corpus generator for InSitu.

Implements docs/03 section 7.5:
  python tools/gen_benchmark_corpus.py \
    --out ./bench_corpus --count 10000 --seed 20261224 \
    --target-size-mb 2048 --include-attack-samples

Generates 7 top-level buckets (matching the 7 rows of docs/03 section 7.5.2):
  1. docs_text (40%)            documents / multi-encoding text / corrupted & encrypted samples
  2. images (30%)               synthetic PNG/JPEG, OCR text screenshots, mock invoices,
                                checksum-valid ID cards, long screenshots, fake EXIF/GPS
  3. apk (3%)                   lightweight synthetic APK / XAPK / APKS + disguised .zip APKs
  4. archives_torrents (5%)     normal ZIP / mod ZIP (pack.mcmeta, fabric.mod.json) /
                                mock encrypted ZIP / Zip-Slip & zip-bomb attack samples /
                                valid Bencode .torrent files
  5. mods (4%)                  .mcpack/.mcworld/.mcaddon/.obb/.pak/.vpk/.gguf/.onnx/
                                .safetensors/.ttf/.otf synthetic headers
  6. media (8%)                 audio/video synthetic headers + sparse large placeholders
  7. duplicates_approx_stale_residual (10%)
                                cross-directory exact duplicate groups (3 copies each),
                                ~95% similar text pairs, stale (>7 days) download fragments,
                                simulated uninstalled-app residual directories under Android/data

A manifest_ground_truth.json is written to the output root with exact category counts,
duplicate groups, mod truth, sensitive file truth, attack sample list, torrent truth,
APK truth, stale fragments, residual dirs and large placeholder info.

Pure Python 3 standard library only. Cross-platform (Windows / Linux / macOS).
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import math
import os
import random
import shutil
import struct
import sys
import time
import zipfile
import zlib
from pathlib import Path
from typing import Any

# ---------------------------------------------------------------------------
# Constants
# ---------------------------------------------------------------------------

CATEGORY_RATIOS: list[tuple[str, int]] = [
    ("docs_text", 40),
    ("images", 30),
    ("apk", 3),
    ("archives_torrents", 5),
    ("mods", 4),
    ("media", 8),
    ("duplicates_approx_stale_residual", 10),
]

ID_WEIGHTS = [7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2]
ID_CHECK_MAP = "10X98765432"

STALE_SUFFIXES = [".crdownload", ".part", ".tmp", ".!bt", ".!qb", ".aria2", ".xltd"]

# 1x1 white JPEG used as a valid JPEG skeleton; metadata segments are prepended.
TINY_JPEG = base64.b64decode(
    "/9j/4AAQSkZJRgABAQEAYABgAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0a"
    "HBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/wAALCAABAAEBAREA/8QAFAABAAAAAAAA"
    "AAAAAAAAAAAACf/EABQQAQAAAAAAAAAAAAAAAAAAAAD/2gAIAQEAAD8AVN//2Q=="
)

ZH_SENTENCES = [
    "项目周会纪要：本周完成索引模块联调，下周进入性能压测。",
    "报销材料清单：增值税电子普通发票、行程单与付款截图。",
    "房屋租赁合同补充条款：押金退还时间以书面确认为准。",
    "体检报告提示：建议保持规律作息并定期复查。",
    "银行流水与工资明细仅限本人查阅，请妥善保管。",
    "个人简历：求职意向为 Android 客户端开发工程师。",
    "本科成绩单扫描件，课程包括数据结构与操作系统。",
    "实验数据记录：第 3 组样本在 10 分钟时达到稳定状态。",
    "设计文档：虚拟分类不修改任何物理路径，索引与文件解耦。",
    "读书笔记：把复杂问题拆成可验证的小步骤，再逐步收口。",
    "旅行计划：周末前往杭州，参观博物馆与西湖步道。",
    "会议邀请：周三下午两点评审隐私防火墙规则包。",
    "需求变更说明：下载目录新增残片过滤与烂尾清理规则。",
    "季度预算表：服务器费用为零，全部采用本地优先架构。",
    "论文草稿：中文二字检索需要 Bigram 预分词配合 FTS5。",
    "身份证复印件仅用于实名登记，使用后请及时销毁。",
    "家庭照片备份：2026 年春节聚会与年夜饭记录。",
    "安装包说明：旧版本 APK 可归档，但不要清理模组资源。",
    "种子元数据：保种目录只读扫描，绝不移动做种文件。",
    "学习计划：每天阅读三十页技术文档并整理关键词。",
]

ZH_KEYWORDS = [
    "发票", "报销", "合同", "会议纪要", "项目计划", "体检报告", "银行流水",
    "工资", "简历", "成绩单", "论文", "身份证", "护照", "需求评审", "旅行",
    "模组", "种子", "安装包", "截图", "录音", "预算", "隐私", "索引", "检索",
]

CN_SURNAMES = ["张", "王", "李", "赵", "陈", "刘", "杨", "黄", "周", "吴"]
CN_NAMES = ["伟", "芳", "娜", "敏", "静", "磊", "强", "洋", "艳", "勇", "军", "杰"]


# ---------------------------------------------------------------------------
# Generic helpers
# ---------------------------------------------------------------------------


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def largest_remainder(total: int, parts: list[tuple[str, int]]) -> dict[str, int]:
    weight_sum = sum(w for _, w in parts)
    raw = [(name, total * w / weight_sum, w) for name, w in parts]
    floors = {name: int(math.floor(val)) for name, val, _ in raw}
    remainder = total - sum(floors.values())
    order = sorted(raw, key=lambda item: (item[1] - math.floor(item[1]), -item[2]), reverse=True)
    for i in range(remainder):
        floors[order[i % len(order)][0]] += 1
    return floors


def scaled_cap(base: int, n: int, full_quota: int) -> int:
    """Scale a sub-quota that equals `base` when the category has `full_quota` files."""
    if n <= 0 or base <= 0:
        return 0
    if n >= full_quota:
        return base
    return max(1, int(round(base * n / full_quota)))


def take_caps(n: int, caps: list[tuple[str, int]], full_quota: int) -> dict[str, int]:
    remaining = n
    out: dict[str, int] = {}
    for name, base in caps:
        c = min(scaled_cap(base, n, full_quota), remaining)
        out[name] = c
        remaining -= c
    out["rest"] = remaining
    return out


def make_zh_text(rng: random.Random, sentences: int = 8, keywords: int = 3) -> str:
    lines = [rng.choice(ZH_SENTENCES) for _ in range(sentences)]
    kws = rng.sample(ZH_KEYWORDS, k=min(keywords, len(ZH_KEYWORDS)))
    lines.append("关键词：" + "、".join(kws))
    return "\n".join(lines) + "\n"


def make_cn_id(rng: random.Random) -> str:
    region = rng.choice(["110101", "310101", "440106", "510107", "330106", "420106"])
    year = rng.randint(1965, 2004)
    month = rng.randint(1, 12)
    day = rng.randint(1, 28)
    seq = rng.randint(1, 999)
    base = f"{region}{year:04d}{month:02d}{day:02d}{seq:03d}"
    total = sum(int(ch) * w for ch, w in zip(base, ID_WEIGHTS))
    return base + ID_CHECK_MAP[total % 11]


def luhn_complete(prefix_digits: str) -> str:
    digits = [int(c) for c in prefix_digits]
    for check in range(10):
        candidate = digits + [check]
        total = 0
        parity = len(candidate) % 2
        for idx, d in enumerate(candidate):
            if idx % 2 == parity:
                d *= 2
                if d > 9:
                    d -= 9
            total += d
        if total % 10 == 0:
            return "".join(str(x) for x in candidate)
    return prefix_digits + "0"


def make_bank_card(rng: random.Random) -> str:
    length = rng.choice([16, 19])
    prefix = rng.choice(["6222", "6217", "4556", "5187"])
    body = "".join(str(rng.randint(0, 9)) for _ in range(length - len(prefix) - 1))
    return luhn_complete(prefix + body)


# ---------------------------------------------------------------------------
# Synthetic format builders
# ---------------------------------------------------------------------------


def png_chunk(tag: bytes, data: bytes) -> bytes:
    return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)


def make_png(width: int, height: int, rgb: tuple[int, int, int], text: str | None = None) -> bytes:
    row = bytes([0]) + bytes(rgb) * width
    raw = row * height
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    parts = [b"\x89PNG\r\n\x1a\n", png_chunk(b"IHDR", ihdr)]
    if text:
        payload = b"Description\x00\x00\x00\x00\x00" + text.encode("utf-8")
        parts.append(png_chunk(b"iTXt", payload))
    parts.append(png_chunk(b"IDAT", zlib.compress(raw, 6)))
    parts.append(png_chunk(b"IEND", b""))
    return b"".join(parts)


def make_jpeg(comment: str | None = None, fake_exif_gps: bool = False) -> bytes:
    parts = [TINY_JPEG[:2]]
    if comment:
        payload = comment.encode("utf-8")
        parts.append(b"\xff\xfe" + struct.pack(">H", len(payload) + 2) + payload)
    if fake_exif_gps:
        exif_payload = (
            b"Exif\x00\x00MM\x00*\x00\x00\x00\x08\x00\x00"
            b"GPSLatitude=39.9042;GPSLongitude=116.4074;GPSTimeStamp=2026:12:24 08:00:00\x00"
        )
        parts.append(b"\xff\xe1" + struct.pack(">H", len(exif_payload) + 2) + exif_payload)
    parts.append(TINY_JPEG[2:])
    return b"".join(parts)


def _pdf_escape_ascii(text: str) -> str:
    ascii_text = text.encode("ascii", errors="ignore").decode("ascii")
    return ascii_text.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")


def make_pdf(pages: list[str]) -> bytes:
    """Build a minimal valid PDF 1.4 with one text line per page."""
    objects: list[bytes] = []
    page_count = max(1, len(pages))

    # Object 1: catalog, Object 2: pages, Object 3: font
    objects.append(b"<< /Type /Catalog /Pages 2 0 R >>")
    kids = " ".join(f"{4 + i} 0 R" for i in range(page_count))
    objects.append(f"<< /Type /Pages /Kids [{kids}] /Count {page_count} >>".encode("ascii"))
    objects.append(b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")

    page_obj_nums: list[int] = []
    content_obj_nums: list[int] = []
    next_num = 4
    for _ in range(page_count):
        page_obj_nums.append(next_num)
        content_obj_nums.append(next_num + 1)
        next_num += 2

    for i, text in enumerate(pages):
        page_num = page_obj_nums[i]
        content_num = content_obj_nums[i]
        stream = f"BT /F1 12 Tf 72 760 Td ({_pdf_escape_ascii(text)}) Tj ET\n".encode("ascii")
        objects.append(
            (
                f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] "
                f"/Contents {content_num} 0 R /Resources << /Font << /F1 3 0 R >> >> >>"
            ).encode("ascii")
        )
        objects.append(
            f"<< /Length {len(stream)} >>\nstream\n".encode("ascii") + stream + b"endstream"
        )

    out = bytearray(b"%PDF-1.4\n%\xe2\xe3\xcf\xd3\n")
    offsets: list[int] = [0]
    for idx, body in enumerate(objects, 1):
        offsets.append(len(out))
        out += f"{idx} 0 obj\n".encode("ascii") + body + b"\nendobj\n"
    xref_pos = len(out)
    out += f"xref\n0 {len(objects) + 1}\n".encode("ascii")
    out += b"0000000000 65535 f \n"
    for off in offsets[1:]:
        out += f"{off:010d} 00000 n \n".encode("ascii")
    out += (
        f"trailer\n<< /Size {len(objects) + 1} /Root 1 0 R >>\nstartxref\n{xref_pos}\n%%EOF\n"
    ).encode("ascii")
    return bytes(out)


def make_docx(text: str) -> bytes:
    import io

    content_types = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
        '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
        '<Default Extension="xml" ContentType="application/xml"/>'
        '<Override PartName="/word/document.xml" '
        'ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>'
        "</Types>"
    )
    rels = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
        '<Relationship Id="rId1" '
        'Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" '
        'Target="word/document.xml"/>'
        "</Relationships>"
    )
    escaped = (
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    )
    paragraphs = "".join(f"<w:p><w:r><w:t>{line}</w:t></w:r></w:p>" for line in escaped.splitlines() if line)
    document = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">'
        f"<w:body>{paragraphs}</w:body></w:document>"
    )
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("[Content_Types].xml", content_types)
        zf.writestr("_rels/.rels", rels)
        zf.writestr("word/document.xml", document)
    return buf.getvalue()


def make_xlsx(rows: list[list[str]]) -> bytes:
    import io

    content_types = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
        '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
        '<Default Extension="xml" ContentType="application/xml"/>'
        '<Override PartName="/xl/workbook.xml" '
        'ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>'
        '<Override PartName="/xl/worksheets/sheet1.xml" '
        'ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>'
        "</Types>"
    )
    rels = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
        '<Relationship Id="rId1" '
        'Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" '
        'Target="xl/workbook.xml"/>'
        "</Relationships>"
    )
    workbook = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" '
        'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">'
        '<sheets><sheet name="Sheet1" sheetId="1" r:id="rId1"/></sheets></workbook>'
    )
    wb_rels = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
        '<Relationship Id="rId1" '
        'Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" '
        'Target="worksheets/sheet1.xml"/>'
        "</Relationships>"
    )
    row_xml = []
    for r_idx, row in enumerate(rows, 1):
        cells = []
        for c_idx, value in enumerate(row):
            col = chr(ord("A") + c_idx)
            escaped = (
                str(value).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            )
            cells.append(f'<c r="{col}{r_idx}" t="inlineStr"><is><t>{escaped}</t></is></c>')
        row_xml.append(f'<row r="{r_idx}">{"".join(cells)}</row>')
    sheet = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">'
        f"<sheetData>{''.join(row_xml)}</sheetData></worksheet>"
    )
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("[Content_Types].xml", content_types)
        zf.writestr("_rels/.rels", rels)
        zf.writestr("xl/workbook.xml", workbook)
        zf.writestr("xl/_rels/workbook.xml.rels", wb_rels)
        zf.writestr("xl/worksheets/sheet1.xml", sheet)
    return buf.getvalue()


def make_pptx(text: str) -> bytes:
    import io

    content_types = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
        '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
        '<Default Extension="xml" ContentType="application/xml"/>'
        '<Override PartName="/ppt/presentation.xml" '
        'ContentType="application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"/>'
        '<Override PartName="/ppt/slides/slide1.xml" '
        'ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>'
        "</Types>"
    )
    rels = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
        '<Relationship Id="rId1" '
        'Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" '
        'Target="ppt/presentation.xml"/>'
        "</Relationships>"
    )
    presentation = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" '
        'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">'
        '<p:sldIdLst><p:sldId id="256" r:id="rId1"/></p:sldIdLst></p:presentation>'
    )
    pres_rels = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
        '<Relationship Id="rId1" '
        'Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" '
        'Target="slides/slide1.xml"/>'
        "</Relationships>"
    )
    escaped = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    slide = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" '
        'xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">'
        "<p:cSld><p:spTree><p:sp><p:txBody><a:bodyPr/><a:p><a:r><a:t>"
        f"{escaped}"
        "</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>"
    )
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("[Content_Types].xml", content_types)
        zf.writestr("_rels/.rels", rels)
        zf.writestr("ppt/presentation.xml", presentation)
        zf.writestr("ppt/_rels/presentation.xml.rels", pres_rels)
        zf.writestr("ppt/slides/slide1.xml", slide)
    return buf.getvalue()


def make_axml_manifest(package: str, version_code: int, version_name: str, label: str) -> bytes:
    """Minimal binary AndroidManifest.xml (AXML) with manifest/package/version attrs."""
    strings = [
        "manifest",
        "android",
        "package",
        "versionCode",
        "versionName",
        "label",
        "application",
        package,
        str(version_code),
        version_name,
        label,
    ]
    idx = {s: i for i, s in enumerate(strings)}

    str_data = bytearray()
    offsets: list[int] = []
    for s in strings:
        offsets.append(len(str_data))
        encoded = s.encode("utf-16le")
        str_data += struct.pack("<H", len(s)) + encoded + b"\x00\x00"
    while len(str_data) % 4:
        str_data += b"\x00"
    sp_header_size = 28
    sp_size = sp_header_size + 4 * len(strings) + len(str_data)
    sp = (
        struct.pack(
            "<HHIIIIII",
            0x0001,
            sp_header_size,
            sp_size,
            len(strings),
            0,
            0,
            sp_header_size + 4 * len(strings),
            0,
        )
        + struct.pack("<" + "I" * len(strings), *offsets)
        + bytes(str_data)
    )

    attrs = [
        ("android", "package", idx[package], 0x03, idx[package]),
        ("android", "versionCode", idx[str(version_code)], 0x10, version_code),
        ("android", "versionName", idx[version_name], 0x03, idx[version_name]),
        ("android", "label", idx[label], 0x03, idx[label]),
    ]
    start_size = 36 + 20 * len(attrs)
    start = bytearray()
    start += struct.pack(
        "<HHIIIIIHHHHHH",
        0x0102,
        16,
        start_size,
        1,
        0xFFFFFFFF,
        0xFFFFFFFF,
        idx["manifest"],
        20,
        20,
        len(attrs),
        0,
        0,
        0,
    )
    for ns, name, raw_idx, dtype, data_val in attrs:
        start += struct.pack(
            "<IIIHBBI",
            idx[ns] if ns else 0xFFFFFFFF,
            idx[name],
            raw_idx,
            8,
            0,
            dtype,
            data_val,
        )
    # Note: for STRING typed values data is the string index (fits in 24 bits here).
    end = struct.pack("<HHIIII", 0x0103, 16, 24, 1, 0xFFFFFFFF, 0xFFFFFFFF) + struct.pack(
        "<I", idx["manifest"]
    )
    end_doc = struct.pack("<HHI", 0x0101, 8, 8)
    body = sp + bytes(start) + end + end_doc
    root = struct.pack("<HHI", 0x0003, 8, 8 + len(body)) + body
    return bytes(root)


def make_apk(package: str, version_code: int, version_name: str, label: str) -> bytes:
    import io

    manifest = make_axml_manifest(package, version_code, version_name, label)
    dex = b"dex\n035\x00" + b"\x00" * 128
    arsc = b"\x02\x00\x0c\x00" + b"\x00" * 64
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
        info = zipfile.ZipInfo("AndroidManifest.xml")
        info.compress_type = zipfile.ZIP_STORED
        zf.writestr(info, manifest)
        zf.writestr("classes.dex", dex)
        zf.writestr("resources.arsc", arsc)
        zf.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nCreated-By: InSitu-Bench\r\n")
    return buf.getvalue()


def build_encrypted_zip_mock(filename: str, data: bytes) -> bytes:
    """Raw single-entry ZIP with general-purpose bit 0 (encrypted) set."""
    name = filename.encode("utf-8")
    crc = zlib.crc32(data) & 0xFFFFFFFF
    dos_time = 0
    dos_date = (2026 - 1980) << 9 | 12 << 5 | 24
    local = struct.pack(
        "<IHHHHHIIIHH",
        0x04034B50,
        20,
        0x0001,
        0,
        dos_time,
        dos_date,
        crc,
        len(data),
        len(data),
        len(name),
        0,
    ) + name + data
    central = struct.pack(
        "<IHHHHHHIIIHHHHHII",
        0x02014B50,
        20,
        20,
        0x0001,
        0,
        dos_time,
        dos_date,
        crc,
        len(data),
        len(data),
        len(name),
        0,
        0,
        0,
        0,
        0,
        0,
    ) + name
    eocd = struct.pack(
        "<IHHHHIIH",
        0x06054B50,
        0,
        0,
        1,
        1,
        len(central),
        len(local),
        0,
    )
    return local + central + eocd


def bencode(obj: Any) -> bytes:
    if isinstance(obj, bool):
        raise TypeError("bool is not valid bencode")
    if isinstance(obj, int):
        return b"i" + str(obj).encode("ascii") + b"e"
    if isinstance(obj, bytes):
        return str(len(obj)).encode("ascii") + b":" + obj
    if isinstance(obj, str):
        return bencode(obj.encode("utf-8"))
    if isinstance(obj, list):
        return b"l" + b"".join(bencode(x) for x in obj) + b"e"
    if isinstance(obj, dict):
        items = sorted(obj.items(), key=lambda kv: kv[0] if isinstance(kv[0], bytes) else str(kv[0]).encode("utf-8"))
        return b"d" + b"".join(bencode(k) + bencode(v) for k, v in items) + b"e"
    raise TypeError(f"unsupported bencode type: {type(obj)!r}")


def make_torrent(rng: random.Random, name: str, multi: bool) -> tuple[bytes, dict[str, Any]]:
    piece_length = 262144
    if multi:
        file_count = rng.randint(2, 5)
        files = []
        total = 0
        for i in range(file_count):
            length = rng.randint(1024 * 64, 1024 * 1024 * 8)
            total += length
            ext = rng.choice(["mkv", "mp4", "zip", "pdf", "txt"])
            files.append({"length": length, "path": [f"dir{i % 2}", f"{name}_part{i}.{ext}"]})
        info = {
            "name": name,
            "piece length": piece_length,
            "pieces": bytes(rng.getrandbits(8) for _ in range(20 * max(1, math.ceil(total / piece_length)))),
            "files": [
                {"length": f["length"], "path": [p.encode("utf-8") for p in f["path"]]} for f in files
            ],
        }
        truth_files = [{"path": "/".join(f["path"]), "length": f["length"]} for f in files]
    else:
        total = rng.randint(1024 * 128, 1024 * 1024 * 32)
        info = {
            "name": name,
            "piece length": piece_length,
            "pieces": bytes(rng.getrandbits(8) for _ in range(20 * max(1, math.ceil(total / piece_length)))),
            "length": total,
        }
        truth_files = [{"path": name, "length": total}]
    torrent = {
        "announce": "http://tracker.example.invalid/announce",
        "created by": "InSitu Benchmark Corpus",
        "creation date": 1798070400,
        "info": info,
    }
    data = bencode(torrent)
    truth = {"name": name, "total_size": total, "file_count": len(truth_files), "files": truth_files}
    return data, truth


def make_sparse_file(path: Path, size: int, header: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, "wb") as fh:
        fh.write(header)
    if os.name == "nt":
        try:
            import ctypes
            from ctypes import wintypes

            generic_write = 0x40000000
            file_share_read = 0x00000001
            open_existing = 3
            fsctl_set_sparse = 0x000900C4
            kernel32 = ctypes.windll.kernel32
            handle = kernel32.CreateFileW(
                str(path), generic_write, file_share_read, None, open_existing, 0, None
            )
            if handle not in (0, -1, None):
                returned = wintypes.DWORD()
                kernel32.DeviceIoControl(
                    handle, fsctl_set_sparse, None, 0, None, 0, ctypes.byref(returned), None
                )
                kernel32.CloseHandle(handle)
        except Exception:
            pass
    with open(path, "r+b") as fh:
        fh.seek(0, os.SEEK_END)
        if size > fh.tell():
            fh.truncate(size)


# ---------------------------------------------------------------------------
# Corpus writer
# ---------------------------------------------------------------------------


class CorpusWriter:
    def __init__(self, out_dir: Path, category_names: list[str]):
        self.out = out_dir
        self.counts: dict[str, int] = {name: 0 for name in category_names}
        self.total_bytes = 0

    def write(self, category: str, rel_path: str, data: bytes, mtime: float | None = None) -> Path:
        path = self.out / rel_path
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
        if mtime is not None:
            os.utime(path, (mtime, mtime))
        self.counts[category] += 1
        self.total_bytes += len(data)
        return path

    def write_sparse(self, category: str, rel_path: str, size: int, header: bytes) -> Path:
        path = self.out / rel_path
        make_sparse_file(path, size, header)
        self.counts[category] += 1
        self.total_bytes += size
        return path


# ---------------------------------------------------------------------------
# Category generators
# ---------------------------------------------------------------------------


def gen_docs(w: CorpusWriter, n: int, seed: int, truth: dict[str, Any]) -> None:
    rng = random.Random(f"{seed}-docs")
    cat = "docs_text"
    sub = take_caps(
        n,
        [
            ("corrupted", 30),
            ("long_pdf", 3),
            ("sensitive", 60),
            ("multi_encoding", 20),
            ("office", 60),
            ("obsidian", 80),
        ],
        full_quota=4000,
    )
    dirs_pool = [
        "Download/WeiXin",
        "Documents",
        "BaiduNetdisk",
        "Download",
        "Quark/Download",
        "AliYunPan",
        "123pan",
    ]

    def rel_dir() -> str:
        return rng.choice(dirs_pool)

    # --- corrupted / encrypted samples ---
    for i in range(sub["corrupted"]):
        if i % 2 == 0:
            ext = rng.choice([".pdf", ".docx", ".xlsx", ".txt"])
            data = b"INSITU-CORRUPTED-MOCK\x00" + bytes(rng.getrandbits(8) for _ in range(rng.randint(64, 512)))
            rel = f"{rel_dir()}/损坏样本_{i:03d}{ext}"
            w.write(cat, rel, data)
            truth["encrypted_or_corrupted"].append({"path": rel, "kind": "corrupted"})
        else:
            ext = rng.choice([".docx", ".xlsx", ".zip"])
            payload = make_zh_text(rng, 2).encode("utf-8")
            rel = f"{rel_dir()}/加密样本_{i:03d}{ext}"
            w.write(cat, rel, build_encrypted_zip_mock(f"secret_{i}.txt", payload))
            truth["encrypted_or_corrupted"].append({"path": rel, "kind": "encrypted_mock"})

    # --- 200-page long PDFs ---
    for i in range(sub["long_pdf"]):
        pages = [
            f"InSitu benchmark long PDF #{i} page {p + 1} - invoice contract report meeting notes"
            for p in range(200)
        ]
        rel = f"Documents/长文档_200页_{i:02d}.pdf"
        w.write(cat, rel, make_pdf(pages))

    # --- sensitive documents (name keywords + private directory) ---
    sensitive_names = [
        ("身份证扫描件", "name_keyword"), ("护照复印件", "name_keyword"), ("体检报告", "name_keyword"),
        ("病历记录", "name_keyword"), ("银行流水", "name_keyword"), ("工资明细", "name_keyword"),
        ("劳动合同", "name_keyword"), ("个人简历", "name_keyword"), ("本科成绩单", "name_keyword"),
    ]
    for i in range(sub["sensitive"]):
        base_name, reason = sensitive_names[i % len(sensitive_names)]
        if i % 3 == 0:
            rel = f"Documents/私人/{base_name}_{i:03d}.pdf"
            layer = "DIR"
        elif i % 3 == 1:
            rel = f"Documents/{base_name}_{i:03d}.pdf"
            layer = "NAME_TYPE"
        else:
            rel = f"Download/WeiXin/{base_name}_{i:03d}.txt"
            layer = "NAME_TYPE"
        if rel.endswith(".pdf"):
            data = make_pdf([f"Sensitive mock document: {base_name} #{i}"])
        else:
            data = make_zh_text(rng, 6).encode("utf-8")
        w.write(cat, rel, data)
        truth["sensitive_files"].append(
            {"path": rel, "kind": "sensitive_doc", "layer": layer, "reason": base_name}
        )

    # --- multi-encoding text ---
    for i in range(sub["multi_encoding"]):
        text = make_zh_text(rng, 6)
        if i % 3 == 0:
            rel = f"Documents/GBK文本_{i:03d}.txt"
            data = text.encode("gbk")
        elif i % 3 == 1:
            rel = f"Documents/UTF16文本_{i:03d}.txt"
            data = text.encode("utf-16")
        else:
            rel = f"Documents/UTF8BOM文本_{i:03d}.txt"
            data = b"\xef\xbb\xbf" + text.encode("utf-8")
        w.write(cat, rel, data)

    # --- Office OOXML ---
    for i in range(sub["office"]):
        text = make_zh_text(rng, 5)
        kind = i % 3
        if kind == 0:
            rel = f"{rel_dir()}/会议纪要_{i:03d}.docx"
            data = make_docx(text)
        elif kind == 1:
            rel = f"{rel_dir()}/报销明细_{i:03d}.xlsx"
            rows = [["项目", "金额", "备注"]] + [
                [rng.choice(ZH_KEYWORDS), f"{rng.randint(10, 5000)}.00", "发票"] for _ in range(4)
            ]
            data = make_xlsx(rows)
        else:
            rel = f"{rel_dir()}/项目汇报_{i:03d}.pptx"
            data = make_pptx(text.replace("\n", " "))
        w.write(cat, rel, data)

    # --- Obsidian vault (read-only compatible markdown) ---
    for i in range(sub["obsidian"]):
        text = "---\ntags: [insitu, benchmark]\n---\n" + make_zh_text(rng, 4)
        rel = f"ObsidianVault/Notes/note_{i:03d}.md"
        w.write(cat, rel, text.encode("utf-8"))

    # --- remaining normal documents / text / code ---
    exts = [".md", ".txt", ".py", ".json", ".pdf", ".docx", ".xlsx", ".pptx"]
    for i in range(sub["rest"]):
        ext = exts[i % len(exts)]
        d = rel_dir()
        if ext == ".pdf":
            rel = f"{d}/文档_{i:04d}.pdf"
            data = make_pdf([f"InSitu synthetic document {i} " + rng.choice(["invoice", "contract", "report", "notes"])])
        elif ext == ".docx":
            rel = f"{d}/文档_{i:04d}.docx"
            data = make_docx(make_zh_text(rng, 4))
        elif ext == ".xlsx":
            rel = f"{d}/表格_{i:04d}.xlsx"
            data = make_xlsx([["关键词", "数量"], [rng.choice(ZH_KEYWORDS), str(rng.randint(1, 99))]])
        elif ext == ".pptx":
            rel = f"{d}/演示_{i:04d}.pptx"
            data = make_pptx(rng.choice(ZH_SENTENCES))
        elif ext == ".py":
            rel = f"{d}/script_{i:04d}.py"
            data = (
                "# InSitu benchmark synthetic python sample\n"
                "import json\n\n"
                f"KEYWORDS = {rng.sample(ZH_KEYWORDS, 3)!r}\n"
                "def run():\n    return json.dumps(KEYWORDS, ensure_ascii=False)\n"
            ).encode("utf-8")
        elif ext == ".json":
            rel = f"{d}/data_{i:04d}.json"
            payload = {"id": i, "title": rng.choice(ZH_SENTENCES), "keywords": rng.sample(ZH_KEYWORDS, 2)}
            data = json.dumps(payload, ensure_ascii=False, indent=2).encode("utf-8")
        else:
            rel = f"{d}/笔记_{i:04d}{ext}"
            data = make_zh_text(rng, 6).encode("utf-8")
        w.write(cat, rel, data)


def gen_images(w: CorpusWriter, n: int, seed: int, truth: dict[str, Any]) -> None:
    rng = random.Random(f"{seed}-images")
    cat = "images"
    sub = take_caps(
        n,
        [("ocr_text", 500), ("long_screenshots", 10), ("exif_gps", 10)],
        full_quota=3000,
    )
    ocr_total = sub["ocr_text"]
    invoice_n = int(round(ocr_total * 0.30))
    idcard_n = int(round(ocr_total * 0.30))
    generic_n = max(0, ocr_total - invoice_n - idcard_n)

    # --- mock invoice images ---
    for i in range(invoice_n):
        card = make_bank_card(rng)
        amount = f"{rng.randint(10, 9999)}.{rng.randint(0, 99):02d}"
        text = (
            f"增值税电子普通发票\n发票号码：{20260000 + i}\n"
            f"购买方：示例科技有限公司\n金额：¥{amount}\n银行卡号：{card}\n"
        )
        rel = f"DCIM/Screenshots/发票_截图_{i:04d}.png"
        data = make_png(240, 160, (250, 248, 240), text=text)
        w.write(cat, rel, data)
        truth["sensitive_files"].append(
            {"path": rel, "kind": "invoice_image", "layer": "OCR_TEXT", "reason": "发票/银行卡"}
        )

    # --- mock ID card images with valid GB11643 checksum ---
    for i in range(idcard_n):
        id_num = make_cn_id(rng)
        name = rng.choice(CN_SURNAMES) + rng.choice(CN_NAMES)
        text = f"中华人民共和国居民身份证\n姓名：{name}\n公民身份号码：{id_num}\n"
        rel = f"DCIM/Camera/身份证_扫描_{i:04d}.png"
        data = make_png(240, 150, (235, 240, 248), text=text)
        w.write(cat, rel, data)
        truth["sensitive_files"].append(
            {"path": rel, "kind": "id_card_image", "layer": "OCR_TEXT", "reason": "身份证号"}
        )

    # --- generic text screenshots ---
    for i in range(generic_n):
        text = make_zh_text(rng, 4)
        rel = f"DCIM/Screenshots/Screenshot_{20261224000000 + i}.png"
        data = make_png(240, 180, (245, 245, 245), text=text)
        w.write(cat, rel, data)

    # --- long screenshots ---
    for i in range(sub["long_screenshots"]):
        text = "超长截图\n" + make_zh_text(rng, 8)
        rel = f"DCIM/Screenshots/Screenshot_long_{i:02d}.png"
        data = make_png(360, 2000, (250, 250, 250), text=text)
        w.write(cat, rel, data)

    # --- fake EXIF / GPS JPEGs ---
    for i in range(sub["exif_gps"]):
        rel = f"Pictures/WeiXin/IMG_20261224_{i:03d}.jpg"
        data = make_jpeg(comment="InSitu benchmark photo", fake_exif_gps=True)
        w.write(cat, rel, data)
        truth["exif_gps_images"].append({"path": rel, "fake_exif_gps": True})

    # --- remaining normal photos ---
    for i in range(sub["rest"]):
        if i % 2 == 0:
            rel = f"Pictures/WeiXin/MM_photo_{i:04d}.jpg"
            data = make_jpeg(comment="synthetic photo")
        else:
            rel = f"DCIM/Camera/IMG_{i:04d}.png"
            data = make_png(64, 64, (rng.randint(0, 255), rng.randint(0, 255), rng.randint(0, 255)))
        w.write(cat, rel, data)


def gen_apks(w: CorpusWriter, n: int, seed: int, truth: dict[str, Any]) -> None:
    rng = random.Random(f"{seed}-apk")
    cat = "apk"
    sub = take_caps(n, [("disguised", 30), ("xapk", 15), ("apks", 15)], full_quota=300)
    dirs_pool = ["Download/WeiXin", "Download", "Quark/Download", "BaiduNetdisk"]

    def make_pkg(i: int) -> tuple[str, int, str, str]:
        pkg = f"com.example.demo{i:04d}"
        return pkg, 100 + i, f"1.{i % 10}.{i % 100}", f"Demo App {i}"

    # disguised APK: real APK bytes with .zip extension
    for i in range(sub["disguised"]):
        pkg, vc, vn, label = make_pkg(i)
        data = make_apk(pkg, vc, vn, label)
        rel = f"{rng.choice(dirs_pool)}/update_package_{i:03d}.zip"
        w.write(cat, rel, data)
        entry = {
            "path": rel, "package": pkg, "version_code": vc, "version_name": vn,
            "kind": "disguised_apk", "real_type": "apk",
        }
        truth["apk_truth"].append(entry)
        truth["disguised_apks"].append({"path": rel, "real_type": "apk", "package": pkg})

    # XAPK bundles
    for i in range(sub["xapk"]):
        pkg, vc, vn, label = make_pkg(1000 + i)
        import io

        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
            zf.writestr("manifest.json", json.dumps({
                "xapk_version": 2, "package_name": pkg, "version_code": vc,
                "version_name": vn, "split_apks": [{"id": "base"}, {"id": "config.arm64_v8a"}],
            }, ensure_ascii=False))
            zf.writestr("base.apk", make_apk(pkg, vc, vn, label))
            zf.writestr("split_config.arm64_v8a.apk", make_apk(pkg, vc, vn, label))
            zf.writestr("icon.png", make_png(32, 32, (60, 120, 200)))
        rel = f"{rng.choice(dirs_pool)}/bundle_{i:03d}.xapk"
        w.write(cat, rel, buf.getvalue())
        truth["apk_truth"].append({
            "path": rel, "package": pkg, "version_code": vc, "version_name": vn,
            "kind": "xapk", "real_type": "xapk",
        })

    # APKS bundles
    for i in range(sub["apks"]):
        pkg, vc, vn, label = make_pkg(2000 + i)
        import io

        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
            zf.writestr("base-master.apk", make_apk(pkg, vc, vn, label))
            zf.writestr("base-arm64_v8a.apk", make_apk(pkg, vc, vn, label))
            zf.writestr("toc.pb", b"\x0a\x00insitu-benchmark-toc")
        rel = f"{rng.choice(dirs_pool)}/split_bundle_{i:03d}.apks"
        w.write(cat, rel, buf.getvalue())
        truth["apk_truth"].append({
            "path": rel, "package": pkg, "version_code": vc, "version_name": vn,
            "kind": "apks", "real_type": "apks",
        })

    # regular APKs
    for i in range(sub["rest"]):
        pkg, vc, vn, label = make_pkg(3000 + i)
        rel = f"{rng.choice(dirs_pool)}/app_{i:04d}.apk"
        w.write(cat, rel, make_apk(pkg, vc, vn, label))
        truth["apk_truth"].append({
            "path": rel, "package": pkg, "version_code": vc, "version_name": vn,
            "kind": "apk", "real_type": "apk",
        })


def gen_archives_and_torrents(
    w: CorpusWriter, n: int, seed: int, include_attack: bool, truth: dict[str, Any]
) -> None:
    rng = random.Random(f"{seed}-archives")
    cat = "archives_torrents"
    sub = take_caps(
        n,
        [
            ("mod_zips", 50),
            ("torrents", 30),
            ("encrypted_zip", 15),
            ("attack_zips", 5 if include_attack else 0),
        ],
        full_quota=500,
    )

    # --- mod ZIPs (pack.mcmeta / fabric.mod.json / quilt.mod.json / modinfo) ---
    import io

    for i in range(sub["mod_zips"]):
        kind = i % 4
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
            if kind == 0:
                zf.writestr("pack.mcmeta", json.dumps({"pack": {"pack_format": 26, "description": f"Bench modpack {i}"}}))
                zf.writestr("data/benchmark/advancements/root.json", json.dumps({"display": {"title": f"Mod {i}"}}))
                hint, rtype = "pack.mcmeta", "resource_pack"
            elif kind == 1:
                zf.writestr("fabric.mod.json", json.dumps({"schemaVersion": 1, "id": f"benchmod{i}", "version": "1.0.0", "name": f"Bench Mod {i}"}))
                zf.writestr("benchmod.mixins.json", json.dumps({"required": True, "package": f"bench.mod{i}"}))
                hint, rtype = "fabric.mod.json", "mod"
            elif kind == 2:
                zf.writestr("quilt.mod.json", json.dumps({"schema_version": 1, "quilt_loader": {"id": f"benchq{i}", "version": "1.0.0"}}))
                hint, rtype = "quilt.mod.json", "mod"
            else:
                zf.writestr("modinfo.json", json.dumps({"name": f"Bench ModInfo {i}", "version": "1.0.0"}))
                zf.writestr("resources/", "")
                hint, rtype = "modinfo.json", "mod"
        rel = f"Games/Mods/mod_pack_{i:03d}.zip" if i % 2 == 0 else f"Download/mod_pack_{i:03d}.zip"
        w.write(cat, rel, buf.getvalue())
        truth["mod_truth"].append({
            "path": rel, "rule_hint": hint, "resource_type": rtype, "protected_by_default": True,
        })

    # --- valid Bencode .torrent files ---
    for i in range(sub["torrents"]):
        name = f"bench_torrent_{i:03d}"
        data, t_truth = make_torrent(rng, name, multi=(i % 2 == 0))
        rel = f"BT_Seeding/{name}.torrent"
        w.write(cat, rel, data)
        truth["torrent_truth"].append({"path": rel, **t_truth})

    # --- mock encrypted ZIPs ---
    for i in range(sub["encrypted_zip"]):
        rel = f"Download/encrypted_archive_{i:03d}.zip"
        payload = make_zh_text(rng, 3).encode("utf-8")
        w.write(cat, rel, build_encrypted_zip_mock(f"secret_{i}.txt", payload))
        truth["encrypted_or_corrupted"].append({"path": rel, "kind": "encrypted_zip_mock"})

    # --- Zip-Slip / zip-bomb attack samples ---
    if include_attack and sub["attack_zips"] > 0:
        attack_dir = "Download/attack_samples"

        # 1. ../evil
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
            zf.writestr("../evil_escape.txt", "zip-slip dotdot payload")
            zf.writestr("normal/readme.txt", "benign entry")
        rel = f"{attack_dir}/attack_zipslip_dotdot.zip"
        w.write(cat, rel, buf.getvalue())
        truth["attack_samples"].append({"path": rel, "kind": "zip_slip_dotdot", "expected_verdict": "BLOCK"})

        # 2. nested a/b/../../../../evil
        if sub["attack_zips"] >= 2:
            buf = io.BytesIO()
            with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
                zf.writestr("a/b/../../../../evil_nested.txt", "nested zip-slip payload")
                zf.writestr("a/ok.txt", "ok")
            rel = f"{attack_dir}/attack_zipslip_nested.zip"
            w.write(cat, rel, buf.getvalue())
            truth["attack_samples"].append({"path": rel, "kind": "zip_slip_nested", "expected_verdict": "BLOCK"})

        # 3. absolute path entry
        if sub["attack_zips"] >= 3:
            buf = io.BytesIO()
            with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
                info = zipfile.ZipInfo("/etc/passwd")
                zf.writestr(info, "root:x:0:0:root:/root:/bin/sh\n")
                zf.writestr("normal.txt", "ok")
            rel = f"{attack_dir}/attack_zipslip_absolute.zip"
            w.write(cat, rel, buf.getvalue())
            truth["attack_samples"].append({"path": rel, "kind": "zip_slip_absolute", "expected_verdict": "BLOCK"})

        # 4. symlink entry + Windows backslash traversal
        if sub["attack_zips"] >= 4:
            buf = io.BytesIO()
            with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
                link = zipfile.ZipInfo("link_to_outside")
                link.external_attr = (0o120777 << 16)
                zf.writestr(link, "../../evil_target.txt")
                zf.writestr("..\\..\\win_escape.txt", "backslash traversal payload")
                zf.writestr("normal/readme.txt", "ok")
            rel = f"{attack_dir}/attack_symlink_backslash.zip"
            w.write(cat, rel, buf.getvalue())
            truth["attack_samples"].append({
                "path": rel, "kind": "symlink_and_backslash_slip", "expected_verdict": "BLOCK",
            })

        # 5. zip bomb: 20MB zeros -> tiny deflated stream (ratio > 100x)
        if sub["attack_zips"] >= 5:
            buf = io.BytesIO()
            with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
                zf.writestr("bomb.txt", b"\x00" * (20 * 1024 * 1024))
                zf.writestr("readme.txt", "zip bomb ratio test")
            rel = f"{attack_dir}/attack_zipbomb.zip"
            w.write(cat, rel, buf.getvalue())
            truth["attack_samples"].append({"path": rel, "kind": "zip_bomb_ratio", "expected_verdict": "BLOCK"})

    # --- normal document ZIPs ---
    for i in range(sub["rest"]):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
            for j in range(rng.randint(2, 4)):
                zf.writestr(f"文档目录/文件_{j}.txt", make_zh_text(rng, 3).encode("utf-8"))
            zf.writestr("README.md", f"# Benchmark ZIP {i}\n" + rng.choice(ZH_SENTENCES))
        rel = f"{rng.choice(['Download', 'BaiduNetdisk', 'ThunderDownload', 'Documents'])}/archive_{i:04d}.zip"
        w.write(cat, rel, buf.getvalue())


def gen_mods(w: CorpusWriter, n: int, seed: int, truth: dict[str, Any]) -> None:
    rng = random.Random(f"{seed}-mods")
    cat = "mods"
    sub = take_caps(
        n,
        [
            ("mcpack", 50), ("mcworld", 15), ("mcaddon", 15), ("obb", 50), ("pak", 50),
            ("vpk", 30), ("gguf", 50), ("onnx", 40), ("safetensors", 30), ("ttf", 40), ("otf", 30),
        ],
        full_quota=400,
    )
    import io

    def add_mod(rel: str, data: bytes, hint: str, rtype: str) -> None:
        w.write(cat, rel, data)
        truth["mod_truth"].append({
            "path": rel, "rule_hint": hint, "resource_type": rtype, "protected_by_default": True,
        })

    for i in range(sub["mcpack"]):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
            zf.writestr("manifest.json", json.dumps({"format_version": 2, "header": {"name": f"Bench Pack {i}", "version": [1, 0, 0]}}))
            zf.writestr("pack.mcmeta", json.dumps({"pack": {"pack_format": 26, "description": f"mcpack {i}"}}))
            zf.writestr("textures/bench.png", make_png(16, 16, (80, 160, 120)))
        add_mod(f"Games/Mods/pack_{i:03d}.mcpack", buf.getvalue(), "ext:.mcpack + manifest.json", "resource_pack")

    for i in range(sub["mcworld"]):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
            zf.writestr("levelname.txt", f"Bench World {i}")
            zf.writestr("level.dat", b"INSITU-MOCK-LEVEL" + bytes(rng.getrandbits(8) for _ in range(32)))
            zf.writestr("pack.mcmeta", json.dumps({"pack": {"pack_format": 26, "description": "world"}}))
        add_mod(f"Games/Mods/world_{i:03d}.mcworld", buf.getvalue(), "ext:.mcworld", "data_pack")

    for i in range(sub["mcaddon"]):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
            zf.writestr("addon_manifest.json", json.dumps({"format_version": 2, "header": {"name": f"Addon {i}"}}))
            zf.writestr("pack.mcmeta", json.dumps({"pack": {"pack_format": 26, "description": "addon"}}))
        add_mod(f"Games/Mods/addon_{i:03d}.mcaddon", buf.getvalue(), "ext:.mcaddon", "mod")

    for i in range(sub["obb"]):
        data = b"OBBMOCK" + bytes(rng.getrandbits(8) for _ in range(256))
        add_mod(f"Games/Mods/main.{100 + i}.com.example.game{i:03d}.obb", data, "ext:.obb", "obb")

    for i in range(sub["pak"]):
        data = b"PACK" + struct.pack("<I", 1) + bytes(rng.getrandbits(8) for _ in range(256))
        add_mod(f"Games/Mods/game_data_{i:03d}.pak", data, "ext:.pak + magic PACK", "software_resource")

    for i in range(sub["vpk"]):
        data = struct.pack("<IIII", 0x55AA1234, 1, 28, 0) + bytes(rng.getrandbits(8) for _ in range(256))
        add_mod(f"Games/Mods/patch_{i:03d}.vpk", data, "magic 0x55AA1234 (VPK)", "software_resource")

    for i in range(sub["gguf"]):
        data = b"GGUF" + struct.pack("<IQQ", 3, 0, 0) + bytes(rng.getrandbits(8) for _ in range(256))
        add_mod(f"AI_Models/llama_bench_{i:03d}.gguf", data, "magic GGUF", "offline_model")

    for i in range(sub["onnx"]):
        data = b"\x08\x07\x12\x04onnx" + bytes(rng.getrandbits(8) for _ in range(256))
        add_mod(f"AI_Models/ocr_model_{i:03d}.onnx", data, "ext:.onnx", "offline_model")

    for i in range(sub["safetensors"]):
        header = json.dumps({"__metadata__": {"format": "pt"}, "weight": {"dtype": "F16", "shape": [4], "data_offsets": [0, 8]}}).encode("utf-8")
        data = struct.pack("<Q", len(header)) + header + b"\x00" * 8
        add_mod(f"AI_Models/lora_bench_{i:03d}.safetensors", data, "ext:.safetensors", "offline_model")

    for i in range(sub["ttf"]):
        data = b"\x00\x01\x00\x00" + struct.pack(">HHHH", 1, 16, 0, 0) + bytes(rng.getrandbits(8) for _ in range(128))
        add_mod(f"AI_Models/font_{i:03d}.ttf", data, "magic 00010000 (TrueType)", "font")

    for i in range(sub["otf"]):
        data = b"OTTO" + struct.pack(">HHHH", 1, 16, 0, 0) + bytes(rng.getrandbits(8) for _ in range(128))
        add_mod(f"AI_Models/font_{i:03d}.otf", data, "magic OTTO (OpenType)", "font")


def gen_media(w: CorpusWriter, n: int, seed: int, target_bytes: int, truth: dict[str, Any]) -> list[dict[str, Any]]:
    rng = random.Random(f"{seed}-media")
    cat = "media"
    placeholders_n = min(scaled_cap(16, n, 800), n)
    regular_n = n - placeholders_n

    def mp4_header(brand: bytes) -> bytes:
        return struct.pack(">I", 24) + b"ftyp" + brand + struct.pack(">I", 0) + b"isomiso2"

    def wav_bytes(payload_len: int) -> bytes:
        payload = bytes(rng.getrandbits(8) for _ in range(min(payload_len, 64)))
        return (
            b"RIFF" + struct.pack("<I", 36 + len(payload)) + b"WAVE"
            + b"fmt " + struct.pack("<IHHIIHH", 16, 1, 1, 16000, 32000, 2, 16)
            + b"data" + struct.pack("<I", len(payload)) + payload
        )

    def ogg_bytes() -> bytes:
        return b"OggS\x00\x02" + struct.pack("<QII", 0, rng.randint(1, 9999), 0) + b"\x00\x00\x00\x00" + b"\x01\x1e" + b"\x01vorbis" + b"\x00" * 16

    def make_audio(i: int) -> tuple[str, bytes]:
        kind = i % 6
        if kind == 0:
            return f"Recordings/recording_{i:04d}.mp3", b"ID3\x03\x00\x00\x00\x00\x00\x00" + b"\xff\xfb\x90\x00" + bytes(rng.getrandbits(8) for _ in range(128))
        if kind == 1:
            return f"MIUI/sound_recorder/call_{i:04d}.m4a", mp4_header(b"M4A ") + b"\x00\x00\x00\x10mdat" + bytes(rng.getrandbits(8) for _ in range(64))
        if kind == 2:
            return f"Recordings/voice_{i:04d}.wav", wav_bytes(64)
        if kind == 3:
            return f"Recordings/voice_{i:04d}.ogg", ogg_bytes()
        if kind == 4:
            return f"Recordings/music_{i:04d}.flac", b"fLaC" + b"\x80\x00\x00\x22" + bytes(rng.getrandbits(8) for _ in range(64))
        return f"MIUI/sound_recorder/note_{i:04d}.amr", b"#!AMR\n" + bytes(rng.getrandbits(8) for _ in range(64))

    def make_video(i: int) -> tuple[str, bytes]:
        kind = i % 5
        if kind == 0:
            return f"Movies/WeiXin/video_{i:04d}.mp4", mp4_header(b"isom") + b"\x00\x00\x00\x10mdat" + bytes(rng.getrandbits(8) for _ in range(64))
        if kind == 1:
            return f"Movies/WeiXin/clip_{i:04d}.mkv", b"\x1a\x45\xdf\xa3\x9f\x42\x86\x81\x01" + bytes(rng.getrandbits(8) for _ in range(64))
        if kind == 2:
            return f"Movies/WeiXin/web_{i:04d}.webm", b"\x1a\x45\xdf\xa3\x9f\x42\x86\x81\x01" + b"webm" + bytes(rng.getrandbits(8) for _ in range(64))
        if kind == 3:
            return f"Movies/WeiXin/video_{i:04d}.3gp", mp4_header(b"3gp5") + bytes(rng.getrandbits(8) for _ in range(64))
        return f"Movies/WeiXin/video_{i:04d}.avi", b"RIFF" + struct.pack("<I", 100) + b"AVI LIST" + bytes(rng.getrandbits(8) for _ in range(64))

    for i in range(regular_n):
        if i % 2 == 0:
            rel, data = make_audio(i)
        else:
            rel, data = make_video(i)
        w.write(cat, rel, data)

    placeholders: list[dict[str, Any]] = []
    placeholder_header_size = 0
    for i in range(placeholders_n):
        rel = f"Movies/WeiXin/large_placeholder_{i:02d}.mp4"
        header = mp4_header(b"isom") + b"\x00\x00\x00\x10mdat"
        placeholder_header_size = len(header)
        size = placeholder_header_size + 1024 * 1024  # initial 1MB, padded later to reach target size
        w.write_sparse(cat, rel, size, header)
        placeholders.append({"path": rel, "logical_size": size, "header_size": placeholder_header_size})
    truth["_placeholder_header_size"] = placeholder_header_size
    return placeholders


def gen_duplicates_approx_stale_residual(
    w: CorpusWriter, n: int, seed: int, truth: dict[str, Any]
) -> None:
    rng = random.Random(f"{seed}-dup")
    cat = "duplicates_approx_stale_residual"
    scale = n / 1000.0
    groups_n = int(round(100 * scale))
    pairs_n = int(round(100 * scale))
    stale_n = int(round(200 * scale))
    residual_dirs_n = int(round(20 * scale))

    used = groups_n * 3 + pairs_n * 2 + stale_n + residual_dirs_n * 15
    if used > n:
        # Trim proportionally when n is very small.
        while used > n and groups_n > 0:
            groups_n -= 1
            used -= 3
        while used > n and pairs_n > 0:
            pairs_n -= 1
            used -= 2
        while used > n and residual_dirs_n > 0:
            residual_dirs_n -= 1
            used -= 15
        while used > n and stale_n > 0:
            stale_n -= 1
            used -= 1
    leftover = n - used
    if leftover > 0:
        stale_n += leftover
    elif leftover < 0:
        # Should not happen, but keep conservation deterministic.
        stale_n = max(0, stale_n + leftover)

    # --- exact duplicate groups: 3 copies across different directories ---
    dup_dirs = [
        ["Download/WeiXin", "BaiduNetdisk", "Documents"],
        ["Download", "Quark/Download", "Documents"],
        ["ThunderDownload", "AliYunPan", "ObsidianVault"],
    ]
    for g in range(groups_n):
        if g % 3 == 0:
            content = make_pdf([f"Duplicate benchmark PDF group {g} - invoice contract report"])
            ext = ".pdf"
        elif g % 3 == 1:
            content = make_zh_text(rng, 10).encode("utf-8")
            ext = ".txt"
        else:
            content = make_docx(make_zh_text(rng, 8))
            ext = ".docx"
        paths = []
        for copy_idx, d in enumerate(dup_dirs[g % len(dup_dirs)]):
            rel = f"{d}/duplicate_group_{g:03d}_copy{copy_idx}{ext}"
            w.write(cat, rel, content)
            paths.append(rel)
        truth["duplicate_groups"].append({
            "group_id": f"dup_{g:03d}",
            "sha256": sha256_bytes(content),
            "size": len(content),
            "copy_count": 3,
            "paths": paths,
        })

    # --- ~95% similar text pairs ---
    for p in range(pairs_n):
        base = make_zh_text(rng, 60)
        chars = list(base)
        mutate_count = max(1, int(len(chars) * 0.05))
        for _ in range(mutate_count):
            pos = rng.randrange(len(chars))
            if chars[pos] not in "\n":
                chars[pos] = rng.choice("的一是在不了有和人这中大为上个国我以要他时来用们生到作地于出就分对成会可主发年动同工也能下过子说产种面而方后多定行学法所民得经十三之进着等部度家电力里如水化高自二理起小物现实加量都两体制机当使点从业本去把性好应开它合还因由其些然前外天政四日那社义事平形相全表间样与关各重新线内数正心反你明看原又么利比或但质气第向道命此变条只没结解问意建月公无系军很情者最立代想已通并提直题党程展五果料象员革位入常文总次品式活设及管特件长求老头基资边流路级少图山统接知较将组见计别她手角期根论运农指几九区强放决西被干做必战先回则任取据处队南给色光门即保治北造百规热领七海口东导器压志世金增争济阶油思术极交受联什认六共权收证改清己美再采转更单风切打白教速花带安场身车例真务具万每目至达走积示议声报斗完类八离华名确才科张信马节话米整空元况今集温传土许步群广石记需段研界拉林律叫且究观越织装影算低持音众书布复容儿须际商非验连断深难近矿千周委素技备半办青省列习响约支般史感劳便团往酸历市克何除消构府称太准精值号率族维划选标写存候毛亲快效斯院查江型眼王按格养易置派层片始却专状育厂京识适属圆包火住调满县局照参红细引听该铁价严龙飞")
        similar = "".join(chars)
        rel_a = f"Documents/approx/近似文本_{p:03d}_a.md"
        rel_b = f"Download/近似文本_{p:03d}_b.txt"
        w.write(cat, rel_a, base.encode("utf-8"))
        w.write(cat, rel_b, similar.encode("utf-8"))
        truth["approximate_pairs"].append({
            "pair_id": f"approx_{p:03d}",
            "paths": [rel_a, rel_b],
            "mutation_ratio": 0.05,
            "note": "~95% similar text pair for SimHash testing",
        })

    # --- stale download fragments (> 7 days old) ---
    now = time.time()
    frag_dirs = ["Download", "Download/WeiXin", "ThunderDownload", "BaiduNetdisk", "Quark/Download"]
    for i in range(stale_n):
        suffix = STALE_SUFFIXES[i % len(STALE_SUFFIXES)]
        days_old = rng.randint(8, 90)
        mtime = now - days_old * 86400
        ext = rng.choice([".mp4", ".zip", ".apk", ".iso", ".pdf", ".exe"])
        rel = f"{frag_dirs[i % len(frag_dirs)]}/stale_download_{i:03d}{ext}{suffix}"
        data = b"STALE-FRAGMENT-MOCK" + bytes(rng.getrandbits(8) for _ in range(rng.randint(32, 256)))
        w.write(cat, rel, data, mtime=mtime)
        truth["stale_fragments"].append({
            "path": rel, "suffix": suffix, "days_old": days_old, "mtime_unix": int(mtime),
        })

    # --- simulated uninstalled app residual directories under Android/data ---
    import io

    packages = [f"com.example.legacy{i:02d}" for i in range(max(residual_dirs_n, 1))]
    user_exts = ["jpg", "png", "pdf", "docx", "txt", "mp4", "zip", "apk"]
    for d in range(residual_dirs_n):
        pkg = packages[d]
        has_assets = (d % 2 == 0)
        files_for_dir = []
        for j in range(15):
            if has_assets and j < 6:
                ext = user_exts[(d + j) % len(user_exts)]
                rel = f"Android/data/{pkg}/files/user_asset_{j:02d}.{ext}"
                if ext == "jpg":
                    data = make_jpeg(comment="residual user asset photo")
                elif ext == "png":
                    data = make_png(48, 48, (rng.randint(60, 220), rng.randint(60, 220), rng.randint(60, 220)))
                elif ext == "pdf":
                    data = make_pdf([f"Residual user asset PDF {d}-{j}"])
                elif ext == "docx":
                    data = make_docx(make_zh_text(rng, 2))
                elif ext == "mp4":
                    data = struct.pack(">I", 24) + b"ftypisom" + struct.pack(">I", 0) + b"isomiso2" + b"\x00\x00\x00\x10mdat" + b"\x00" * 32
                elif ext == "zip":
                    buf = io.BytesIO()
                    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
                        zf.writestr("user_note.txt", make_zh_text(rng, 2))
                    data = buf.getvalue()
                elif ext == "apk":
                    data = make_apk(f"com.example.asset{d:02d}{j}", 1, "1.0.0", "Residual Asset")
                else:
                    data = make_zh_text(rng, 2).encode("utf-8")
                files_for_dir.append(rel)
            else:
                ext = ["cache", "tmp", "log", "dat", "bin"][(d + j) % 5]
                rel = f"Android/data/{pkg}/cache/entry_{j:02d}.{ext}"
                data = bytes(rng.getrandbits(8) for _ in range(64))
                files_for_dir.append(rel)
            w.write(cat, rel, data)
        truth["residual_dirs"].append({
            "package": pkg,
            "path": f"Android/data/{pkg}",
            "file_count": 15,
            "has_user_assets": has_assets,
            "user_asset_files": [p for p in files_for_dir if "user_asset_" in p],
        })


# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------


def pad_placeholders(
    w: CorpusWriter,
    placeholders: list[dict[str, Any]],
    target_bytes: int,
    header_size: int,
) -> None:
    if not placeholders or target_bytes <= 0:
        return
    base_total = w.total_bytes
    if base_total >= target_bytes:
        return
    remaining = target_bytes - base_total
    per_file = remaining // len(placeholders)
    if per_file <= 0:
        return
    header = struct.pack(">I", 24) + b"ftyp" + b"isom" + struct.pack(">I", 0) + b"isomiso2" + b"\x00\x00\x00\x10mdat"
    for item in placeholders:
        old_size = item["logical_size"]
        new_size = old_size + per_file
        path = w.out / item["path"]
        with open(path, "r+b") as fh:
            fh.seek(0, os.SEEK_END)
            fh.truncate(new_size)
        w.total_bytes += new_size - old_size
        item["logical_size"] = new_size
        item["sparse"] = True


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="InSitu deterministic 10,000-file open benchmark corpus generator (pure stdlib)"
    )
    parser.add_argument("--out", type=Path, default=Path("./bench_corpus"), help="output directory")
    parser.add_argument("--count", type=int, default=10000, help="total number of files (default 10000)")
    parser.add_argument("--seed", type=int, default=20261224, help="deterministic random seed")
    parser.add_argument("--target-size-mb", type=int, default=2048, help="target logical corpus size in MB (0 = no padding)")
    parser.add_argument(
        "--include-attack-samples",
        action="store_true",
        help="include Zip-Slip / symlink / zip-bomb attack archives (5 samples)",
    )
    parser.add_argument("--overwrite", action="store_true", help="allow writing into a non-empty --out directory")
    args = parser.parse_args(argv)

    if args.count < 1:
        print("ERROR: --count must be >= 1", file=sys.stderr)
        return 2
    if args.seed < 0:
        print("ERROR: --seed must be >= 0", file=sys.stderr)
        return 2
    if args.target_size_mb < 0:
        print("ERROR: --target-size-mb must be >= 0", file=sys.stderr)
        return 2

    out_dir = args.out.resolve()
    if out_dir.exists():
        if any(out_dir.iterdir()):
            if not args.overwrite:
                print(
                    f"ERROR: output directory is not empty: {out_dir}\n"
                    f"       use a new directory or pass --overwrite",
                    file=sys.stderr,
                )
                return 2
            shutil.rmtree(out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)

    category_names = [name for name, _ in CATEGORY_RATIOS]
    quotas = largest_remainder(args.count, CATEGORY_RATIOS)
    w = CorpusWriter(out_dir, category_names)
    truth: dict[str, Any] = {
        "duplicate_groups": [],
        "approximate_pairs": [],
        "mod_truth": [],
        "sensitive_files": [],
        "exif_gps_images": [],
        "attack_samples": [],
        "stale_fragments": [],
        "residual_dirs": [],
        "torrent_truth": [],
        "apk_truth": [],
        "disguised_apks": [],
        "encrypted_or_corrupted": [],
    }

    started = time.time()
    print(f"[1/7] docs_text: {quotas['docs_text']} files")
    gen_docs(w, quotas["docs_text"], args.seed, truth)
    print(f"[2/7] images: {quotas['images']} files")
    gen_images(w, quotas["images"], args.seed, truth)
    print(f"[3/7] apk: {quotas['apk']} files")
    gen_apks(w, quotas["apk"], args.seed, truth)
    print(f"[4/7] archives_torrents: {quotas['archives_torrents']} files (attack samples: {args.include_attack_samples})")
    gen_archives_and_torrents(w, quotas["archives_torrents"], args.seed, args.include_attack_samples, truth)
    print(f"[5/7] mods: {quotas['mods']} files")
    gen_mods(w, quotas["mods"], args.seed, truth)
    print(f"[6/7] media: {quotas['media']} files")
    target_bytes = args.target_size_mb * 1024 * 1024
    placeholders = gen_media(w, quotas["media"], args.seed, target_bytes, truth)
    header_size = truth.pop("_placeholder_header_size", 0)
    print(f"[7/7] duplicates/approx/stale/residual: {quotas['duplicates_approx_stale_residual']} files")
    gen_duplicates_approx_stale_residual(w, quotas["duplicates_approx_stale_residual"], args.seed, truth)

    pad_placeholders(w, placeholders, target_bytes, header_size)

    generated_total = sum(w.counts.values())
    conservation_ok = generated_total == args.count and all(
        w.counts[name] == quotas[name] for name in category_names
    )

    manifest = {
        "meta": {
            "generator": "tools/gen_benchmark_corpus.py",
            "product": "原位 · InSitu",
            "seed": args.seed,
            "requested_count": args.count,
            "generated_count": generated_total,
            "target_size_mb": args.target_size_mb,
            "include_attack_samples": args.include_attack_samples,
            "category_ratios_percent": {name: weight for name, weight in CATEGORY_RATIOS},
            "generated_at_unix": int(time.time()),
            "generation_seconds": round(time.time() - started, 2),
            "note": "All files are deterministic synthetic fixtures; no real user data or real secrets are included.",
        },
        "count_conservation_ok": conservation_ok,
        "category_counts": w.counts,
        "category_counts_total": generated_total,
        "total_logical_bytes": w.total_bytes,
        "total_logical_mb": round(w.total_bytes / (1024 * 1024), 2),
        "large_placeholders": placeholders,
        **truth,
    }

    manifest_path = out_dir / "manifest_ground_truth.json"
    manifest_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    elapsed = time.time() - started
    print(f"Generated {generated_total} files ({w.total_bytes / (1024 * 1024):.1f} MB logical) in {elapsed:.1f}s")
    print(f"Manifest: {manifest_path}")
    for name in category_names:
        print(f"  - {name}: {w.counts[name]}")
    print(
        f"Truth: {len(truth['duplicate_groups'])} duplicate groups, "
        f"{len(truth['approximate_pairs'])} approx pairs, "
        f"{len(truth['mod_truth'])} mod files, "
        f"{len(truth['sensitive_files'])} sensitive files, "
        f"{len(truth['attack_samples'])} attack samples, "
        f"{len(truth['stale_fragments'])} stale fragments, "
        f"{len(truth['residual_dirs'])} residual dirs"
    )
    if not conservation_ok:
        print("ERROR: count conservation check failed", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
