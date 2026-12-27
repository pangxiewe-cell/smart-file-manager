#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""G5 gate for InSitu: built-in open-source rule pack validator.

Validates every rules/v1/*.json against docs/03 chapter 4 hard rules:
  - single file size <= 1MB, strict UTF-8 without BOM
  - strict JSON (no comments, no trailing commas, no duplicate keys, no NaN/Infinity)
  - top-level kind / schema_version == "1.0" / metadata + kind-specific sections
  - recursive forbidden secret field names (api_key / secret / password / token ...)
  - no absolute device paths (/storage/emulated/, /sdcard/, drive letters, /data/ ...)
  - unique id / rule_id inside each pack
  - no RE2-incompatible regex syntax (lookahead, lookbehind, backreference,
    possessive quantifier, atomic group, conditionals, recursion, \\Z)
  - semantic locks: builtin privacy rules cannot become PUBLIC;
    Android/data residual rules must use channel_allowed == "L3_SHIZUKU"

Pure Python 3 standard library only.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path
from typing import Any, Iterator

MAX_BYTES = 1_048_576
MAX_REGEX_LEN = 2000

FORBIDDEN_SECRET_KEYS = {
    "apikey",
    "secret",
    "clientsecret",
    "password",
    "passwd",
    "authorization",
    "accesstoken",
    "refreshtoken",
    "privatekey",
    "bearer",
}

KIND_REQUIRED_TOP_KEYS: dict[str, set[str]] = {
    "download_sources": {
        "kind",
        "schema_version",
        "metadata",
        "sources",
        "partial_download_suffixes",
        "stalled_fragment_rule",
        "stability_policy",
    },
    "app_signature_rules": {"kind", "schema_version", "metadata", "rule_kind", "rules"},
    "privacy_rules": {
        "kind",
        "schema_version",
        "metadata",
        "firewall_policy",
        "layer_dir_rules",
        "layer_name_type_rules",
        "layer_content_rules",
        "manual_sensitive_tags",
        "desensitize_rules",
    },
    "residual_rules": {
        "kind",
        "schema_version",
        "metadata",
        "minimum_stage",
        "detection_policy",
        "user_asset_extensions",
        "mappings",
    },
}

METADATA_REQUIRED = {"name", "author", "description", "license", "exported_at"}

ABS_PATH_PATTERNS: list[tuple[re.Pattern[str], str]] = [
    (re.compile(r"/storage/emulated/", re.IGNORECASE), "/storage/emulated/"),
    (re.compile(r"/sdcard/", re.IGNORECASE), "/sdcard/"),
    (re.compile(r"^[A-Za-z]:[\\/]"), "Windows drive path"),
    (re.compile(r"^/(?:data|system|mnt|home|Users|var|etc|proc|root)/"), "POSIX absolute path"),
    (re.compile(r"(?<!Android)/data/"), "/data/ absolute path"),
    (re.compile(r"^file://", re.IGNORECASE), "file:// URI"),
]

RE2_INCOMPATIBLE: list[tuple[re.Pattern[str], str]] = [
    (re.compile(r"\(\?="), "lookahead (?=...)"),
    (re.compile(r"\(\?!"), "negative lookahead (?!...)"),
    (re.compile(r"\(\?<="), "lookbehind (?<=...)"),
    (re.compile(r"\(\?<!"), "negative lookbehind (?<!...)"),
    (re.compile(r"\(\?>"), "atomic group (?>...)"),
    (re.compile(r"\(\?\("), "conditional group (?(...)...)"),
    (re.compile(r"\(\?(?:R|0|\d)\)"), "recursive group"),
    (re.compile(r"\(\?P="), "named backreference (?P=...)"),
    (re.compile(r"\\k<"), "named backreference \\k<...>"),
    (re.compile(r"(?<!\\)(?:\\\\)*\\[1-9]"), "numeric backreference \\1..\\9"),
    (re.compile(r"(?:[*+?]|\{\d+(?:,\d*)?\})\+"), "possessive quantifier"),
    (re.compile(r"\\Z"), "unsupported anchor \\Z (RE2 uses \\z)"),
]


class DuplicateKeyError(ValueError):
    pass


def _no_duplicate_keys(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    obj: dict[str, Any] = {}
    for key, value in pairs:
        if key in obj:
            raise DuplicateKeyError(f"duplicate key: {key!r}")
        obj[key] = value
    return obj


def _reject_constant(token: str) -> Any:
    raise ValueError(f"non-standard JSON constant: {token}")


def normalize_key(key: str) -> str:
    return key.lower().replace("_", "").replace("-", "")


def walk_json(node: Any, path: str = "$", owner: Any = None) -> Iterator[tuple[str, Any, Any, Any]]:
    """Yield (json_path, parent, key_or_index, owning_object) for every node."""
    yield path, None, node, owner
    if isinstance(node, dict):
        for key, value in node.items():
            child_path = f"{path}.{key}"
            yield child_path, node, key, node
            yield from walk_json(value, child_path, node)
    elif isinstance(node, list):
        for idx, value in enumerate(node):
            child_path = f"{path}[{idx}]"
            yield child_path, node, idx, owner
            yield from walk_json(value, child_path, owner)


def is_regex_field(parent: Any, key: Any, owner: Any) -> bool:
    if isinstance(key, str):
        lk = key.lower()
        if lk in {"regex", "regexes"} or lk.endswith("_regex"):
            return True
        if lk == "patterns" and isinstance(parent, dict):
            ptype = str(parent.get("pattern_type", "")).upper()
            if ptype in {"REGEX", "BUILTIN_ALGORITHM"}:
                return True
        return False
    if isinstance(key, int) and isinstance(parent, list) and isinstance(owner, dict):
        ptype = str(owner.get("pattern_type", "")).upper()
        if ptype in {"REGEX", "BUILTIN_ALGORITHM"} and owner.get("patterns") is parent:
            return True
    return False


def check_regex(pattern: str, where: str, errors: list[str]) -> None:
    if not isinstance(pattern, str):
        errors.append(f"{where}: regex must be a string")
        return
    if not pattern:
        errors.append(f"{where}: empty regex is forbidden")
        return
    if len(pattern) > MAX_REGEX_LEN:
        errors.append(f"{where}: regex length {len(pattern)} exceeds {MAX_REGEX_LEN}")
    for regex, label in RE2_INCOMPATIBLE:
        if regex.search(pattern):
            errors.append(f"{where}: RE2-incompatible syntax ({label}) in {pattern!r}")
    # Unbalanced escaping sanity check: a trailing lone backslash is invalid.
    if re.search(r"(?<!\\)(?:\\\\)*\\$", pattern):
        errors.append(f"{where}: trailing escape backslash in regex")


def validate_file(path: Path, root: Path, max_bytes: int) -> list[str]:
    errors: list[str] = []
    rel = path.relative_to(root).as_posix()

    raw = path.read_bytes()
    if len(raw) > max_bytes:
        errors.append(f"{rel}: file size {len(raw)} bytes exceeds {max_bytes} bytes")
    if raw.startswith(b"\xef\xbb\xbf"):
        errors.append(f"{rel}: UTF-8 BOM is forbidden (must be UTF-8 without BOM)")
        raw = raw[3:]

    try:
        text = raw.decode("utf-8", errors="strict")
    except UnicodeDecodeError as exc:
        errors.append(f"{rel}: not valid UTF-8: {exc}")
        return errors

    try:
        data = json.loads(
            text,
            object_pairs_hook=_no_duplicate_keys,
            parse_constant=_reject_constant,
        )
    except (json.JSONDecodeError, DuplicateKeyError, ValueError) as exc:
        errors.append(f"{rel}: strict JSON parse failed: {exc}")
        return errors

    if not isinstance(data, dict):
        errors.append(f"{rel}: top-level JSON value must be an object")
        return errors

    kind = data.get("kind")
    if kind not in KIND_REQUIRED_TOP_KEYS:
        errors.append(f"{rel}: unknown or missing kind: {kind!r}")
        return errors
    if data.get("schema_version") != "1.0":
        errors.append(f"{rel}: schema_version must be '1.0', got {data.get('schema_version')!r}")

    metadata = data.get("metadata")
    if not isinstance(metadata, dict):
        errors.append(f"{rel}: metadata object is required")
    else:
        missing_meta = sorted(METADATA_REQUIRED - set(metadata.keys()))
        if missing_meta:
            errors.append(f"{rel}: metadata missing keys: {', '.join(missing_meta)}")
        for key in ("name", "author", "description", "license", "exported_at"):
            if key in metadata and (not isinstance(metadata[key], str) or not metadata[key].strip()):
                errors.append(f"{rel}: metadata.{key} must be a non-empty string")

    missing_top = sorted(KIND_REQUIRED_TOP_KEYS[kind] - set(data.keys()))
    if missing_top:
        errors.append(f"{rel}: kind={kind} missing required top-level keys: {', '.join(missing_top)}")

    ids: dict[str, str] = {}
    for json_path, parent, key_or_index, owner in walk_json(data):
        # --- secret field names ---
        if isinstance(parent, dict) and isinstance(key_or_index, str):
            norm = normalize_key(key_or_index)
            if norm in FORBIDDEN_SECRET_KEYS:
                errors.append(f"{rel}: forbidden secret field name at {json_path} (key={key_or_index!r})")

        # --- collect ids / rule_ids ---
        if isinstance(parent, dict) and key_or_index in {"id", "rule_id"}:
            value = parent.get(key_or_index)
            if isinstance(value, str):
                if not value.strip():
                    errors.append(f"{rel}: empty {key_or_index} at {json_path}")
                else:
                    if value in ids:
                        errors.append(f"{rel}: duplicate id '{value}' at {json_path} (first seen at {ids[value]})")
                    else:
                        ids[value] = json_path

        # --- string value scans ---
        if isinstance(parent, dict) and isinstance(key_or_index, str):
            value = parent.get(key_or_index)
            if isinstance(value, str):
                for abs_re, label in ABS_PATH_PATTERNS:
                    if abs_re.search(value):
                        errors.append(f"{rel}: absolute path ({label}) forbidden at {json_path}: {value!r}")
                if is_regex_field(parent, key_or_index, owner):
                    check_regex(value, f"{rel}:{json_path}", errors)
        elif isinstance(parent, list) and isinstance(key_or_index, int):
            value = parent[key_or_index]
            if isinstance(value, str):
                for abs_re, label in ABS_PATH_PATTERNS:
                    if abs_re.search(value):
                        errors.append(f"{rel}: absolute path ({label}) forbidden at {json_path}: {value!r}")
                if is_regex_field(parent, key_or_index, owner):
                    check_regex(value, f"{rel}:{json_path}", errors)

    # --- kind-specific semantic locks ---
    if kind == "privacy_rules":
        for layer_key in ("layer_dir_rules", "layer_name_type_rules", "layer_content_rules"):
            rules = data.get(layer_key, [])
            if not isinstance(rules, list):
                errors.append(f"{rel}: {layer_key} must be an array")
                continue
            for idx, rule in enumerate(rules):
                if not isinstance(rule, dict):
                    errors.append(f"{rel}: {layer_key}[{idx}] must be an object")
                    continue
                if rule.get("builtin") is True:
                    if rule.get("allow_public_change") is not False:
                        errors.append(
                            f"{rel}: {layer_key}[{idx}] builtin rule must set allow_public_change=false"
                        )
                    if rule.get("outbound_scope") == "PUBLIC":
                        errors.append(
                            f"{rel}: {layer_key}[{idx}] builtin rule cannot use outbound_scope=PUBLIC"
                        )
                    if rule.get("locked_public") is not True:
                        errors.append(f"{rel}: {layer_key}[{idx}] builtin rule must set locked_public=true")
        firewall = data.get("firewall_policy")
        if isinstance(firewall, dict):
            if firewall.get("fail_closed") is not True:
                errors.append(f"{rel}: firewall_policy.fail_closed must be true")
            if firewall.get("regex_engine") != "RE2J_LINEAR":
                errors.append(f"{rel}: firewall_policy.regex_engine must be 'RE2J_LINEAR'")

    elif kind == "residual_rules":
        mappings = data.get("mappings", [])
        if isinstance(mappings, list):
            for idx, mapping in enumerate(mappings):
                if not isinstance(mapping, dict):
                    errors.append(f"{rel}: mappings[{idx}] must be an object")
                    continue
                for jdx, dp in enumerate(mapping.get("dir_patterns", []) or []):
                    if not isinstance(dp, dict):
                        errors.append(f"{rel}: mappings[{idx}].dir_patterns[{jdx}] must be an object")
                        continue
                    pattern_text = str(dp.get("pattern", ""))
                    is_android_data = dp.get("root") == "ANDROID_DATA" or pattern_text.lower().startswith(
                        "android/data"
                    )
                    if is_android_data and dp.get("channel_allowed") != "L3_SHIZUKU":
                        errors.append(
                            f"{rel}: mappings[{idx}].dir_patterns[{jdx}] Android/data rule must use "
                            f"channel_allowed='L3_SHIZUKU'"
                        )
                    if dp.get("root") == "ANDROID_DATA" and dp.get("channel_allowed") == "L1":
                        errors.append(
                            f"{rel}: mappings[{idx}].dir_patterns[{jdx}] Android/data cannot be reached via L1"
                        )
        policy = data.get("detection_policy")
        if isinstance(policy, dict):
            if policy.get("require_package_not_installed") is not True:
                errors.append(f"{rel}: detection_policy.require_package_not_installed must be true")
            if policy.get("never_touch_mod_resources") is not True:
                errors.append(f"{rel}: detection_policy.never_touch_mod_resources must be true")
            if policy.get("android_data_channel_allowed") != "L3_SHIZUKU":
                errors.append(f"{rel}: detection_policy.android_data_channel_allowed must be 'L3_SHIZUKU'")

    elif kind == "download_sources":
        suffixes = data.get("partial_download_suffixes")
        if isinstance(suffixes, list):
            if len(set(suffixes)) != len(suffixes):
                errors.append(f"{rel}: partial_download_suffixes contains duplicates")
            for idx, suffix in enumerate(suffixes):
                if not isinstance(suffix, str) or not re.fullmatch(r"\.[a-z0-9!]{2,16}", suffix):
                    errors.append(f"{rel}: partial_download_suffixes[{idx}] invalid suffix: {suffix!r}")

    elif kind == "app_signature_rules":
        rules = data.get("rules")
        if not isinstance(rules, list) or not rules:
            errors.append(f"{rel}: rules must be a non-empty array")

    if not errors:
        id_count = len(ids)
        print(f"OK    {rel} (kind={kind}, {len(raw)} bytes, {id_count} id/rule_id)")
    return errors


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="InSitu G5 gate: rules/v1 JSON validator")
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parent.parent, help="repository root")
    parser.add_argument("--dir", type=Path, default=None, help="override rules directory (default: <root>/rules/v1)")
    parser.add_argument("--max-bytes", type=int, default=MAX_BYTES, help="max bytes per rule file")
    args = parser.parse_args(argv)

    root = args.root.resolve()
    rules_dir = (args.dir or (root / "rules" / "v1")).resolve()
    if not rules_dir.is_dir():
        print(f"G5 ERROR: rules directory not found: {rules_dir}", file=sys.stderr)
        return 2

    files = sorted(p for p in rules_dir.iterdir() if p.is_file() and p.suffix.lower() == ".json")
    if not files:
        print(f"G5 ERROR: no *.json rule files found in {rules_dir}", file=sys.stderr)
        return 2

    all_errors: list[str] = []
    for path in files:
        all_errors.extend(validate_file(path, root, args.max_bytes))

    print(f"G5 scanned {len(files)} rule pack(s) in {rules_dir}")
    if all_errors:
        print("\nG5 FAILED — rule pack validation errors:", file=sys.stderr)
        for err in all_errors:
            print(f"  ERROR {err}", file=sys.stderr)
        print(f"\nG5 result: FAIL ({len(all_errors)} error(s))", file=sys.stderr)
        return 1
    print("G5 result: PASS (size / strict JSON / zero secrets / relative paths / unique IDs / RE2-safe)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
