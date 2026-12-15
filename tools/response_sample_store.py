#!/usr/bin/env python3
"""Bounded response sample pool, structural diagnostics, and offline format dry-run engine.

Zero external dependencies (Python 3 standard library only). Stores a bounded rolling history
of recent tool call raw responses per tool, strips sensitive parameter keys before persistence,
and provides fast offline JSON schema extraction, formatting diagnostics, and before/after
rule previews without re-issuing live network requests.
"""

from __future__ import annotations

import copy
import json
import os
import re
import secrets
import tempfile
import threading
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Set, Tuple

import protobuf_wire
import response_formatter

DEFAULT_MAX_SAMPLES_PER_TOOL = 10
DEFAULT_MAX_RAW_BODY_BYTES = 512 * 1024  # 512 KiB
DEFAULT_MAX_TOTAL_BYTES = 32 * 1024 * 1024  # 32 MiB
DEFAULT_MAX_PARAM_STR_CHARS = 512
DEFAULT_SHOW_MAX_CHARS = 16000
DEFAULT_SCHEMA_MAX_DEPTH = 6
DEFAULT_SCHEMA_MAX_ARRAY_SAMPLE = 5
DEFAULT_SCHEMA_MAX_PATHS = 150
DEFAULT_UNMAPPED_CANDIDATE_LIMIT = 25

_STORE_LOCK = threading.Lock()
_SAFE_NAME_RE = re.compile(r"[^a-zA-Z0-9._-]+")
_CAMEL_SPLIT_RE = re.compile(r"([a-z0-9])([A-Z])")
_KEY_SEP_RE = re.compile(r"[^a-zA-Z0-9]+")

_SENSITIVE_KEY_EXACT = frozenset({
    "accesskey",
    "apikey",
    "appsecret",
    "auth",
    "authorization",
    "authtoken",
    "bearer",
    "bilijct",
    "cookie",
    "cookies",
    "credential",
    "credentials",
    "csrf",
    "csrftoken",
    "idtoken",
    "jwt",
    "passwd",
    "password",
    "pin",
    "privatekey",
    "pwd",
    "refreshtoken",
    "secret",
    "secretkey",
    "sessdata",
    "sessid",
    "session",
    "sessionid",
    "setcookie",
    "sig",
    "sign",
    "signature",
    "token",
    "xapptoken",
    "xauthtoken",
    "xsrf",
    "xsrftoken",
})

_SENSITIVE_KEY_TOKENS = frozenset({
    "accesskey",
    "apikey",
    "auth",
    "authorization",
    "bearer",
    "bilijct",
    "cookie",
    "cookies",
    "credential",
    "credentials",
    "csrf",
    "jwt",
    "passwd",
    "password",
    "pwd",
    "secret",
    "sessdata",
    "sessid",
    "session",
    "sessionid",
    "sign",
    "signature",
    "token",
    "xsrf",
})

_SENSITIVE_KEY_BIGRAMS = frozenset({
    ("access", "key"),
    ("api", "key"),
    ("app", "secret"),
    ("private", "key"),
    ("secret", "key"),
    ("session", "id"),
    ("set", "cookie"),
    ("sms", "code"),
    ("verify", "code"),
})

_COMMON_LIST_PATHS = (
    "",
    "data",
    "data.list",
    "data.items",
    "data.feeds",
    "data.records",
    "data.results",
    "data.result",
    "result",
    "result.list",
    "result.items",
    "results",
    "items",
    "list",
    "records",
    "feeds",
)

_HIGH_VALUE_FIELD_HINTS = frozenset({
    "id",
    "bvid",
    "aid",
    "cid",
    "uid",
    "mid",
    "oid",
    "tid",
    "uuid",
    "title",
    "name",
    "keyword",
    "term",
    "value",
    "text",
    "desc",
    "description",
    "content",
    "message",
    "summary",
    "subtitle",
    "url",
    "uri",
    "link",
    "jump_url",
    "play_url",
    "short_link",
    "cover",
    "pic",
    "image",
    "avatar",
    "author",
    "username",
    "nickname",
    "owner",
    "time",
    "ctime",
    "pubdate",
    "created_at",
    "updated_at",
    "price",
    "score",
    "count",
    "view",
    "views",
    "like",
    "likes",
    "likenum",
    "reply",
    "replies",
    "comment",
    "status",
    "type",
    "tag",
    "tags",
    "category",
    "duration",
})


def should_save_sample(explicit_flag: Optional[bool] = None) -> bool:
    """Returns whether call sample recording is enabled for the current invocation."""
    if explicit_flag is not None:
        return bool(explicit_flag)
    env_val = os.environ.get("AHA_SAVE_SAMPLES", "1").strip().lower()
    return env_val not in ("0", "false", "no", "off")


def _get_max_samples_per_tool(override: Optional[int] = None) -> int:
    if override is not None:
        return max(1, int(override))
    raw = os.environ.get("AHA_MAX_SAMPLES_PER_TOOL", "").strip()
    if raw.isdigit() and int(raw) > 0:
        return int(raw)
    return DEFAULT_MAX_SAMPLES_PER_TOOL


def _get_max_raw_body_bytes(override: Optional[int] = None) -> int:
    if override is not None:
        return max(1024, int(override))
    raw = os.environ.get("AHA_MAX_SAMPLE_RAW_BYTES", "").strip()
    if raw.isdigit() and int(raw) >= 1024:
        return int(raw)
    return DEFAULT_MAX_RAW_BODY_BYTES


def _get_max_total_bytes(override: Optional[int] = None) -> int:
    if override is not None:
        return max(4096, int(override))
    raw = os.environ.get("AHA_MAX_SAMPLES_TOTAL_BYTES", "").strip()
    if raw.isdigit() and int(raw) >= 4096:
        return int(raw)
    return DEFAULT_MAX_TOTAL_BYTES


def resolve_primary_samples_dir(cfg: Optional[Dict[str, str]] = None) -> Path:
    """Determines the configured samples directory (without creating it)."""
    if cfg and cfg.get("samples_dir"):
        return Path(cfg["samples_dir"])
    env_dir = os.environ.get("AHA_SAMPLES_DIR", "").strip()
    if env_dir:
        return Path(env_dir)
    if cfg:
        adb_tools = cfg.get("adb_tools_dir") or cfg.get("sdcard_tools_dir") or ""
        if adb_tools:
            return Path(adb_tools).parent / "call_samples"
        active_dir = cfg.get("active_dir") or ""
        if active_dir.startswith("/proc/1/root/"):
            return Path("/proc/1/root/data/adb/aha/call_samples")
    if os.path.isdir("/data/adb"):
        return Path("/data/adb/aha/call_samples")
    if os.path.isdir("/proc/1/root/data/adb"):
        return Path("/proc/1/root/data/adb/aha/call_samples")
    return Path("/data/adb/aha/call_samples")


def _fallback_samples_dir() -> Path:
    return Path(tempfile.gettempdir()) / "aha_call_samples"


def _ensure_writable_dir(path: Path) -> bool:
    try:
        path.mkdir(parents=True, exist_ok=True)
        probe = path / f".write_probe.{os.getpid()}.{threading.get_ident()}"
        probe.write_text("", encoding="utf-8")
        try:
            probe.unlink()
        except OSError:
            pass
        return True
    except OSError:
        return False


def resolve_samples_dir(cfg: Optional[Dict[str, str]] = None, for_write: bool = False) -> Optional[Path]:
    """Resolves the effective samples directory with smooth fallback to a writable temp dir."""
    primary = resolve_primary_samples_dir(cfg)
    if for_write:
        if _ensure_writable_dir(primary):
            return primary
        fallback = _fallback_samples_dir()
        if _ensure_writable_dir(fallback):
            return fallback
        return None

    if primary.is_dir():
        return primary
    # Only fall back for reads when the primary path itself is not creatable/writable
    # (for example /data/adb on a non-root host), avoiding cross-test leakage.
    try:
        parent = primary.parent
        while parent != parent.parent and not parent.exists():
            parent = parent.parent
        if parent.exists() and os.access(parent, os.W_OK):
            return primary
    except OSError:
        pass
    fallback = _fallback_samples_dir()
    if fallback.is_dir():
        return fallback
    return primary


def _safe_tool_filename(tool_name: str) -> str:
    cleaned = _SAFE_NAME_RE.sub("_", str(tool_name or "").strip()).strip("._")
    if not cleaned:
        cleaned = "unknown_tool"
    return f"{cleaned}.jsonl"


def _is_sensitive_param_key(key: str) -> bool:
    raw = str(key or "").strip()
    if not raw:
        return False
    compact = re.sub(r"[^a-zA-Z0-9]", "", raw).lower()
    if compact in _SENSITIVE_KEY_EXACT:
        return True
    expanded = _CAMEL_SPLIT_RE.sub(r"\1_\2", raw)
    tokens = [t.lower() for t in _KEY_SEP_RE.split(expanded) if t]
    for tok in tokens:
        if tok in _SENSITIVE_KEY_TOKENS:
            return True
    for i in range(len(tokens) - 1):
        if (tokens[i], tokens[i + 1]) in _SENSITIVE_KEY_BIGRAMS:
            return True
    return False


def sanitize_params(params: Any, max_str_chars: int = DEFAULT_MAX_PARAM_STR_CHARS, _depth: int = 0) -> Any:
    """Recursively strips sensitive credential/auth keys from caller parameters."""
    if _depth > 6:
        return None
    if isinstance(params, dict):
        out: Dict[str, Any] = {}
        for k, v in params.items():
            key_s = str(k)
            if _is_sensitive_param_key(key_s):
                continue
            out[key_s] = sanitize_params(v, max_str_chars=max_str_chars, _depth=_depth + 1)
        return out
    if isinstance(params, list):
        return [sanitize_params(x, max_str_chars=max_str_chars, _depth=_depth + 1) for x in params[:50]]
    if isinstance(params, str):
        if max_str_chars > 0 and len(params) > max_str_chars:
            return params[:max_str_chars] + "..."
        return params
    if isinstance(params, (int, float, bool)) or params is None:
        return params
    return str(params)[:max_str_chars]


def _truncate_utf8(text: str, max_bytes: int) -> Tuple[str, int, bool]:
    encoded = text.encode("utf-8", errors="replace")
    total_bytes = len(encoded)
    if max_bytes > 0 and total_bytes > max_bytes:
        truncated_text = encoded[:max_bytes].decode("utf-8", errors="ignore")
        return truncated_text, total_bytes, True
    return text, total_bytes, False


def _generate_sample_id(now_ms: int) -> str:
    return f"{now_ms}-{secrets.token_hex(2)}"


def _extract_rows_for_null_stats(data: Any) -> Tuple[int, int, int]:
    """Returns (item_count, null_field_count, total_field_slots) for formatted data."""
    if isinstance(data, list):
        nulls = 0
        slots = 0
        for row in data:
            if isinstance(row, dict):
                for val in row.values():
                    slots += 1
                    if val is None:
                        nulls += 1
            else:
                slots += 1
                if row is None:
                    nulls += 1
        return len(data), nulls, slots

    if isinstance(data, dict):
        # Check if response_projection wrapped a list of dicts (e.g. {"data": [...]})
        list_of_dicts = _find_first_list_of_dicts(data, max_depth=3)
        if list_of_dicts is not None:
            nulls = 0
            slots = 0
            for row in list_of_dicts:
                if isinstance(row, dict):
                    for val in row.values():
                        slots += 1
                        if val is None:
                            nulls += 1
            return len(list_of_dicts), nulls, slots
        nulls = sum(1 for v in data.values() if v is None)
        slots = len(data)
        return (1 if data else 0), nulls, slots

    return (0 if data in (None, "") else 1), (1 if data is None else 0), (1 if data is None else 0)


def _find_first_list_of_dicts(obj: Any, max_depth: int = 3, _depth: int = 0) -> Optional[List[Any]]:
    if _depth > max_depth or not isinstance(obj, dict):
        return None
    for v in obj.values():
        if isinstance(v, list) and (len(v) == 0 or any(isinstance(x, dict) for x in v[:5])):
            if any(isinstance(x, dict) for x in v[:5]):
                return v
    for v in obj.values():
        if isinstance(v, dict):
            found = _find_first_list_of_dicts(v, max_depth=max_depth, _depth=_depth + 1)
            if found is not None:
                return found
    return None


def compute_formatted_stats(formatted: Optional[Dict[str, Any]], raw_bytes: int) -> Dict[str, Any]:
    """Computes compact formatting telemetry for sample summaries and comparisons."""
    fmt = formatted if isinstance(formatted, dict) else {}
    mode = str(fmt.get("mode") or "raw")
    if mode == "markdown" and isinstance(fmt.get("text"), str):
        formatted_bytes = len(fmt["text"].encode("utf-8", errors="replace"))
    else:
        data = fmt.get("data")
        if isinstance(data, str):
            formatted_bytes = len(data.encode("utf-8", errors="replace"))
        else:
            try:
                formatted_bytes = len(json.dumps(data, ensure_ascii=False).encode("utf-8", errors="replace"))
            except Exception:
                formatted_bytes = len(str(data).encode("utf-8", errors="replace"))

    inferred_count, null_count, total_slots = _extract_rows_for_null_stats(fmt.get("data"))
    if "item_count" in fmt and fmt["item_count"] is not None:
        item_count = int(fmt["item_count"])
    else:
        item_count = inferred_count

    null_ratio = round(null_count / total_slots, 4) if total_slots > 0 else 0.0
    comp_ratio = round(formatted_bytes / raw_bytes, 4) if raw_bytes > 0 else 0.0
    return {
        "mode": mode,
        "item_count": item_count,
        "null_field_count": null_count,
        "total_field_slots": total_slots,
        "null_field_ratio": null_ratio,
        "truncated": bool(fmt.get("truncated", False)),
        "formatted_bytes": formatted_bytes,
        "compression_ratio": comp_ratio,
    }


def _build_contract_snapshot(contract: Optional[Dict[str, Any]]) -> Dict[str, Any]:
    if not isinstance(contract, dict):
        return {}
    snap: Dict[str, Any] = {}
    if isinstance(contract.get("response_format"), dict):
        snap["response_format"] = copy.deepcopy(contract["response_format"])
    if isinstance(contract.get("response_projection"), list):
        snap["response_projection"] = copy.deepcopy(contract["response_projection"])
    return snap


def _read_jsonl_records(path: Path) -> List[Dict[str, Any]]:
    records: List[Dict[str, Any]] = []
    if not path.is_file() or path.is_symlink():
        return records
    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return records
    for line in text.splitlines():
        s = line.strip()
        if not s:
            continue
        try:
            obj = json.loads(s)
            if isinstance(obj, dict) and obj.get("sample_id"):
                records.append(obj)
        except Exception:
            continue
    return records


def _enforce_global_size_cap(samples_dir: Path, keep_file: Path, max_total_bytes: int) -> None:
    try:
        entries: List[Tuple[int, int, Path]] = []
        total = 0
        for p in samples_dir.glob("*.jsonl"):
            if not p.is_file() or p.is_symlink():
                continue
            try:
                st = p.stat()
            except OSError:
                continue
            total += st.st_size
            entries.append((st.st_mtime_ns, st.st_size, p))
        if total <= max_total_bytes:
            return
        entries.sort(key=lambda x: x[0])
        for _mtime, sz, p in entries:
            if total <= max_total_bytes:
                break
            if p == keep_file:
                continue
            try:
                p.unlink()
                total -= sz
            except OSError:
                continue
    except Exception:
        return


def record_call_sample(
    tool_name: str,
    package_name: str,
    endpoint_key: str,
    method: str,
    status_code: int,
    execution_mode: str,
    params: Optional[Dict[str, Any]],
    raw_body: Any,
    formatted: Optional[Dict[str, Any]],
    tool_contract: Optional[Dict[str, Any]] = None,
    pages_fetched: int = 1,
    pagination_summary: Optional[Dict[str, Any]] = None,
    cfg: Optional[Dict[str, str]] = None,
    max_samples_per_tool: Optional[int] = None,
    max_raw_body_bytes: Optional[int] = None,
    max_total_bytes: Optional[int] = None,
) -> Optional[str]:
    """Fail-open append of a bounded, sanitized call response sample.

    Returns the generated ``sample_id`` on success, or ``None`` on any I/O error.
    """
    try:
        samples_dir = resolve_samples_dir(cfg, for_write=True)
        if samples_dir is None:
            return None

        if isinstance(raw_body, (dict, list)):
            raw_text = json.dumps(raw_body, ensure_ascii=False)
        elif raw_body is None:
            raw_text = ""
        else:
            raw_text = str(raw_body)

        cap_raw = _get_max_raw_body_bytes(max_raw_body_bytes)
        cap_per_tool = _get_max_samples_per_tool(max_samples_per_tool)
        cap_total = _get_max_total_bytes(max_total_bytes)

        stored_body, raw_bytes, raw_truncated = _truncate_utf8(raw_text, cap_raw)
        now_ms = int(time.time() * 1000)
        sample_id = _generate_sample_id(now_ms)
        stats = compute_formatted_stats(formatted, raw_bytes)

        record: Dict[str, Any] = {
            "sample_id": sample_id,
            "recorded_at_ms": now_ms,
            "tool": str(tool_name),
            "package": str(package_name),
            "endpoint_key": str(endpoint_key or ""),
            "method": str(method or ""),
            "status_code": int(status_code or 0),
            "execution_mode": str(execution_mode or ""),
            "pages_fetched": max(1, int(pages_fetched or 1)),
            "params": sanitize_params(params or {}),
            "raw_body": stored_body,
            "raw_bytes": raw_bytes,
            "raw_body_truncated": raw_truncated,
            "formatted_mode": stats["mode"],
            "formatted_preview": {
                "item_count": stats["item_count"],
                "null_field_count": stats["null_field_count"],
                "total_field_slots": stats["total_field_slots"],
                "null_field_ratio": stats["null_field_ratio"],
                "truncated": stats["truncated"],
                "formatted_bytes": stats["formatted_bytes"],
                "compression_ratio": stats["compression_ratio"],
            },
            "contract_snapshot": _build_contract_snapshot(tool_contract),
        }
        if isinstance(pagination_summary, dict) and pagination_summary:
            record["pagination_summary"] = pagination_summary

        dst = samples_dir / _safe_tool_filename(tool_name)
        line = json.dumps(record, ensure_ascii=False, separators=(",", ":"))

        with _STORE_LOCK:
            existing = _read_jsonl_records(dst)
            existing.append(record)
            if len(existing) > cap_per_tool:
                existing = existing[-cap_per_tool:]
            lines = [json.dumps(r, ensure_ascii=False, separators=(",", ":")) for r in existing[:-1]]
            lines.append(line)
            tmp = samples_dir / f".{dst.name}.tmp.{os.getpid()}.{threading.get_ident()}"
            tmp.write_text("\n".join(lines) + "\n", encoding="utf-8")
            os.replace(tmp, dst)
            _enforce_global_size_cap(samples_dir, dst, cap_total)

        return sample_id
    except Exception:
        return None


def _summarize_sample(rec: Dict[str, Any]) -> Dict[str, Any]:
    prev = rec.get("formatted_preview") if isinstance(rec.get("formatted_preview"), dict) else {}
    raw_bytes = int(rec.get("raw_bytes") or 0)
    formatted_bytes = int(prev.get("formatted_bytes") or 0)
    comp = prev.get("compression_ratio")
    if comp is None:
        comp = round(formatted_bytes / raw_bytes, 4) if raw_bytes > 0 else 0.0
    out: Dict[str, Any] = {
        "sample_id": str(rec.get("sample_id") or ""),
        "tool": str(rec.get("tool") or ""),
        "package": str(rec.get("package") or ""),
        "endpoint_key": str(rec.get("endpoint_key") or ""),
        "method": str(rec.get("method") or ""),
        "recorded_at_ms": int(rec.get("recorded_at_ms") or 0),
        "status_code": int(rec.get("status_code") or 0),
        "execution_mode": str(rec.get("execution_mode") or ""),
        "pages_fetched": int(rec.get("pages_fetched") or 1),
        "raw_bytes": raw_bytes,
        "raw_body_truncated": bool(rec.get("raw_body_truncated", False)),
        "formatted_mode": str(rec.get("formatted_mode") or "raw"),
        "formatted_bytes": formatted_bytes,
        "compression_ratio": comp,
        "item_count": int(prev.get("item_count") or 0),
        "null_field_count": int(prev.get("null_field_count") or 0),
        "null_field_ratio": float(prev.get("null_field_ratio") or 0.0),
        "truncated": bool(prev.get("truncated", False)),
        "params": rec.get("params") if isinstance(rec.get("params"), dict) else {},
    }
    if isinstance(rec.get("pagination_summary"), dict):
        out["pagination_summary"] = rec["pagination_summary"]
    return out


def list_samples(
    tool_name: Optional[str] = None,
    package_name: Optional[str] = None,
    limit: int = 20,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    """Lists saved sample summaries sorted newest-first without dumping raw_body."""
    samples_dir = resolve_samples_dir(cfg, for_write=False)
    all_records: List[Dict[str, Any]] = []
    if samples_dir and samples_dir.is_dir():
        if tool_name:
            target_file = samples_dir / _safe_tool_filename(tool_name)
            files = [target_file] if target_file.is_file() else list(sorted(samples_dir.glob("*.jsonl")))
        else:
            files = list(sorted(samples_dir.glob("*.jsonl")))
        for p in files:
            for rec in _read_jsonl_records(p):
                if tool_name and str(rec.get("tool") or "") != tool_name:
                    continue
                if package_name and str(rec.get("package") or "") != package_name:
                    continue
                all_records.append(rec)

    all_records.sort(key=lambda r: (int(r.get("recorded_at_ms") or 0), str(r.get("sample_id") or "")), reverse=True)
    total_available = len(all_records)
    eff_limit = max(1, int(limit or 20))
    summaries = [_summarize_sample(r) for r in all_records[:eff_limit]]
    return {
        "ok": True,
        "count": len(summaries),
        "total_available": total_available,
        "samples_dir": str(samples_dir) if samples_dir else "",
        "samples": summaries,
    }


def load_sample(
    tool_or_sample_id: str,
    sample_id: Optional[str] = None,
    cfg: Optional[Dict[str, str]] = None,
) -> Optional[Dict[str, Any]]:
    """Loads a full saved sample record by tool name (latest or specific sample_id) or directly by sample_id."""
    samples_dir = resolve_samples_dir(cfg, for_write=False)
    if not samples_dir or not samples_dir.is_dir():
        return None

    key = str(tool_or_sample_id or "").strip()
    if not key:
        return None

    # 1. Try as tool name directly
    tool_file = samples_dir / _safe_tool_filename(key)
    if tool_file.is_file():
        recs = [r for r in _read_jsonl_records(tool_file) if str(r.get("tool") or "") == key]
        if sample_id:
            for r in reversed(recs):
                if str(r.get("sample_id") or "") == sample_id:
                    return r
        elif recs:
            recs.sort(key=lambda r: int(r.get("recorded_at_ms") or 0))
            return recs[-1]

    # 2. Scan all files for matching tool name or matching sample_id
    target_sid = sample_id or key
    tool_matches: List[Dict[str, Any]] = []
    for p in sorted(samples_dir.glob("*.jsonl")):
        for r in _read_jsonl_records(p):
            if sample_id:
                if str(r.get("sample_id") or "") == sample_id and (
                    not key or str(r.get("tool") or "") == key
                ):
                    return r
            else:
                if str(r.get("sample_id") or "") == target_sid:
                    return r
                if str(r.get("tool") or "") == key:
                    tool_matches.append(r)

    if tool_matches:
        tool_matches.sort(key=lambda r: int(r.get("recorded_at_ms") or 0))
        return tool_matches[-1]
    return None


def clear_samples(
    tool_name: Optional[str] = None,
    package_name: Optional[str] = None,
    clear_all: bool = False,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    """Deletes stored samples for a tool, an app package, or all tools."""
    if not tool_name and not package_name and not clear_all:
        return {"ok": False, "error": "Specify tool_name (--tool), package (--app), or clear_all (--all)"}

    samples_dir = resolve_samples_dir(cfg, for_write=False)
    deleted_files = 0
    deleted_samples = 0

    if not samples_dir or not samples_dir.is_dir():
        return {
            "ok": True,
            "deleted_files": 0,
            "deleted_samples": 0,
            "samples_dir": str(samples_dir) if samples_dir else "",
        }

    with _STORE_LOCK:
        for p in sorted(samples_dir.glob("*.jsonl")):
            if not p.is_file() or p.is_symlink():
                continue
            recs = _read_jsonl_records(p)
            if clear_all:
                try:
                    p.unlink()
                    deleted_files += 1
                    deleted_samples += len(recs)
                except OSError:
                    continue
                continue

            kept: List[Dict[str, Any]] = []
            removed_here = 0
            for r in recs:
                match_tool = bool(tool_name and str(r.get("tool") or "") == tool_name)
                match_pkg = bool(package_name and str(r.get("package") or "") == package_name)
                if (tool_name and package_name and match_tool and match_pkg) or (
                    tool_name and not package_name and match_tool
                ) or (package_name and not tool_name and match_pkg):
                    removed_here += 1
                else:
                    kept.append(r)

            if removed_here == 0:
                continue
            deleted_samples += removed_here
            if not kept:
                try:
                    p.unlink()
                    deleted_files += 1
                except OSError:
                    continue
            else:
                lines = [json.dumps(r, ensure_ascii=False, separators=(",", ":")) for r in kept]
                tmp = samples_dir / f".{p.name}.tmp.{os.getpid()}.{threading.get_ident()}"
                tmp.write_text("\n".join(lines) + "\n", encoding="utf-8")
                os.replace(tmp, p)

    return {
        "ok": True,
        "deleted_files": deleted_files,
        "deleted_samples": deleted_samples,
        "samples_dir": str(samples_dir),
    }


# ---------------- Structural JSON Scanner & Diagnostics ----------------


def _parse_json_body(raw_body: Any) -> Tuple[Any, bool]:
    if isinstance(raw_body, (dict, list)):
        return raw_body, True
    if not isinstance(raw_body, str):
        return raw_body, False
    trimmed = raw_body.strip()
    if trimmed.startswith("{") or trimmed.startswith("["):
        try:
            return json.loads(trimmed), True
        except Exception:
            return raw_body, False
    if trimmed.startswith("base64:"):
        ok_pb, decoded = protobuf_wire.try_decode_body(trimmed)
        if ok_pb and decoded is not None:
            return decoded, True
    return raw_body, False


def _json_type_name(val: Any) -> str:
    if val is None:
        return "null"
    if isinstance(val, bool):
        return "bool"
    if isinstance(val, int):
        return "int"
    if isinstance(val, float):
        return "float"
    if isinstance(val, str):
        return "str"
    if isinstance(val, list):
        return "array"
    if isinstance(val, dict):
        return "object"
    return type(val).__name__


def _format_example(val: Any, max_len: int = 72) -> Any:
    if isinstance(val, str):
        cleaned = val.replace("\r", " ").replace("\n", " ").strip()
        if len(cleaned) > max_len:
            return cleaned[:max_len] + "..."
        return cleaned
    if isinstance(val, (int, float, bool)):
        return val
    return None


def scan_json_schema(
    parsed: Any,
    max_depth: int = DEFAULT_SCHEMA_MAX_DEPTH,
    max_array_sample: int = DEFAULT_SCHEMA_MAX_ARRAY_SAMPLE,
    max_paths: int = DEFAULT_SCHEMA_MAX_PATHS,
) -> Dict[str, Any]:
    """Recursively scans a JSON value into a compact field-path skeleton with examples and non-null rates."""
    stats: Dict[str, Dict[str, Any]] = {}
    order: List[str] = []
    truncated = False

    def ensure_entry(path: str, denom: int) -> Optional[Dict[str, Any]]:
        nonlocal truncated
        ent = stats.get(path)
        if ent is None:
            if len(order) >= max_paths:
                truncated = True
                return None
            ent = {
                "path": path,
                "types": set(),
                "non_null_count": 0,
                "present_count": 0,
                "sample_count": max(1, denom),
                "example": None,
                "has_example": False,
                "max_str_len": 0,
                "array_len": None,
            }
            stats[path] = ent
            order.append(path)
        else:
            ent["sample_count"] = max(ent["sample_count"], max(1, denom))
        return ent

    def walk(node: Any, prefix: str, depth: int, denom: int) -> None:
        if depth > max_depth:
            return
        if isinstance(node, dict):
            for k, v in node.items():
                p = f"{prefix}.{k}" if prefix else str(k)
                tname = _json_type_name(v)
                if isinstance(v, list):
                    arr_path = f"{p}[]"
                    ent = ensure_entry(arr_path, denom)
                    if ent is not None:
                        ent["types"].add("array")
                        ent["present_count"] += 1
                        ent["non_null_count"] += 1
                        if ent["array_len"] is None:
                            ent["array_len"] = len(v)
                        else:
                            ent["array_len"] = max(ent["array_len"], len(v))
                    sample = v[:max_array_sample]
                    if sample:
                        dict_items = [x for x in sample if isinstance(x, dict)]
                        if dict_items:
                            sub_denom = len(dict_items)
                            for elem in dict_items:
                                walk(elem, arr_path, depth + 1, sub_denom)
                        else:
                            sub_denom = len(sample)
                            for elem in sample:
                                elem_ent = ensure_entry(arr_path, sub_denom)
                                if elem_ent is not None:
                                    elem_ent["types"].add(_json_type_name(elem))
                                    if elem is not None:
                                        if not elem_ent["has_example"]:
                                            ex = _format_example(elem)
                                            if ex is not None:
                                                elem_ent["example"] = ex
                                                elem_ent["has_example"] = True
                                        if isinstance(elem, str):
                                            elem_ent["max_str_len"] = max(elem_ent["max_str_len"], len(elem))
                elif isinstance(v, dict):
                    if depth >= max_depth or not v:
                        ent = ensure_entry(p, denom)
                        if ent is not None:
                            ent["types"].add("object")
                            ent["present_count"] += 1
                            ent["non_null_count"] += 1
                    else:
                        walk(v, p, depth + 1, denom)
                else:
                    ent = ensure_entry(p, denom)
                    if ent is None:
                        continue
                    ent["types"].add(tname)
                    ent["present_count"] += 1
                    if v is not None:
                        ent["non_null_count"] += 1
                        if not ent["has_example"]:
                            ex = _format_example(v)
                            if ex is not None:
                                ent["example"] = ex
                                ent["has_example"] = True
                        if isinstance(v, str):
                            ent["max_str_len"] = max(ent["max_str_len"], len(v))
        elif isinstance(node, list):
            arr_path = f"{prefix}[]" if prefix else "[]"
            ent = ensure_entry(arr_path, denom)
            if ent is not None:
                ent["types"].add("array")
                ent["present_count"] += 1
                ent["non_null_count"] += 1
                ent["array_len"] = len(node)
            sample = node[:max_array_sample]
            dict_items = [x for x in sample if isinstance(x, dict)]
            if dict_items:
                for elem in dict_items:
                    walk(elem, arr_path, depth + 1, len(dict_items))

    walk(parsed, "", 0, 1)

    paths_out: List[Dict[str, Any]] = []
    lines_out: List[str] = []
    for p in order:
        ent = stats[p]
        sample_cnt = max(1, ent["sample_count"])
        non_null_rate = round(min(1.0, ent["non_null_count"] / sample_cnt), 4)
        types_sorted = sorted(ent["types"])
        rec: Dict[str, Any] = {
            "path": p,
            "types": types_sorted,
            "non_null_rate": non_null_rate,
        }
        if ent["array_len"] is not None:
            rec["array_len"] = ent["array_len"]
        if ent["has_example"]:
            rec["example"] = ent["example"]
        if ent["max_str_len"] > 0:
            rec["max_str_len"] = ent["max_str_len"]
        paths_out.append(rec)

        parts: List[str] = ["|".join(types_sorted)]
        if ent["array_len"] is not None:
            parts.append(f"len={ent['array_len']}")
        if non_null_rate < 1.0:
            parts.append(f"non_null={int(round(non_null_rate * 100))}%")
        if ent["max_str_len"] > 120:
            parts.append(f"max_len={ent['max_str_len']}")
        if ent["has_example"]:
            ex_repr = json.dumps(ent["example"], ensure_ascii=False)
            parts.append(f"ex={ex_repr}")
        lines_out.append(f"{p} ({', '.join(parts)})")

    return {
        "path_count": len(paths_out),
        "truncated": truncated,
        "lines": lines_out,
        "paths": paths_out,
    }


def _find_max_str_len_in_value(val: Any, _depth: int = 0) -> Tuple[int, str]:
    if _depth > 8 or val is None:
        return 0, ""
    if isinstance(val, str):
        return len(val), val
    if isinstance(val, list):
        best_len = 0
        best_s = ""
        for elem in val:
            l, s = _find_max_str_len_in_value(elem, _depth + 1)
            if l > best_len:
                best_len, best_s = l, s
        return best_len, best_s
    if isinstance(val, dict):
        best_len = 0
        best_s = ""
        for v in val.values():
            l, s = _find_max_str_len_in_value(v, _depth + 1)
            if l > best_len:
                best_len, best_s = l, s
        return best_len, best_s
    return 0, ""


def _discover_primary_collection(
    parsed: Any,
    resp_format: Dict[str, Any],
    resp_projection: Sequence[str],
) -> Tuple[str, Optional[List[Dict[str, Any]]], Optional[Dict[str, Any]]]:
    """Returns (base_path, list_of_dicts_or_None, single_dict_or_None)."""
    items_path = str(resp_format.get("items_path") or "").strip()
    if items_path:
        target = response_formatter.resolve_dot_path(parsed, items_path)
        if isinstance(target, list):
            dicts = [x for x in target if isinstance(x, dict)]
            if dicts:
                return items_path, dicts, None
        elif isinstance(target, dict):
            return items_path, None, target

    for raw in resp_projection:
        p = str(raw or "").strip()
        idx = p.find("[]")
        if idx >= 0:
            prefix = p[:idx]
            arr = response_formatter.resolve_dot_path(parsed, prefix) if prefix else parsed
            if isinstance(arr, list):
                dicts = [x for x in arr if isinstance(x, dict)]
                if dicts:
                    return prefix, dicts, None

    for cand in _COMMON_LIST_PATHS:
        target = response_formatter.resolve_dot_path(parsed, cand) if cand else parsed
        if isinstance(target, list):
            dicts = [x for x in target if isinstance(x, dict)]
            if dicts:
                return cand, dicts, None

    # Fallback: largest list of dicts within depth 3
    best_path = ""
    best_list: Optional[List[Dict[str, Any]]] = None

    def search_lists(node: Any, prefix: str, depth: int) -> None:
        nonlocal best_path, best_list
        if depth > 3:
            return
        if isinstance(node, list):
            dicts = [x for x in node if isinstance(x, dict)]
            if dicts and (best_list is None or len(dicts) > len(best_list)):
                best_path = prefix
                best_list = dicts
            return
        if isinstance(node, dict):
            for k, v in node.items():
                p = f"{prefix}.{k}" if prefix else str(k)
                search_lists(v, p, depth + 1)

    search_lists(parsed, "", 0)
    if best_list is not None:
        return best_path, best_list, None
    if isinstance(parsed, dict):
        return "", None, parsed
    return "", None, None


def _collect_mapped_source_paths(
    resp_format: Dict[str, Any],
    resp_projection: Sequence[str],
    base_path: str,
) -> Set[str]:
    mapped: Set[str] = set()
    fields = resp_format.get("fields") if isinstance(resp_format.get("fields"), dict) else {}
    for spec in fields.values():
        if isinstance(spec, list):
            for item in spec:
                s = str(item or "").strip()
                if s:
                    mapped.add(s)
        else:
            s = str(spec or "").strip()
            if s:
                mapped.add(s)

    for raw in resp_projection:
        p = str(raw or "").strip()
        if not p:
            continue
        mapped.add(p)
        idx = p.find("[]")
        if idx >= 0:
            prefix = p[:idx]
            rest = p[idx + 2 :].lstrip(".")
            if rest and (prefix == base_path or not base_path):
                mapped.add(rest)
        elif base_path and p.startswith(base_path + "."):
            mapped.add(p[len(base_path) + 1 :])
    return mapped


def _discover_unmapped_candidates(
    parsed: Any,
    resp_format: Dict[str, Any],
    resp_projection: Sequence[str],
    limit: int = DEFAULT_UNMAPPED_CANDIDATE_LIMIT,
) -> List[Dict[str, Any]]:
    base_path, dict_items, single_dict = _discover_primary_collection(parsed, resp_format, resp_projection)
    if dict_items is not None:
        filt = resp_format.get("filter") if isinstance(resp_format.get("filter"), dict) else {}
        if filt:
            filtered = [x for x in dict_items if response_formatter.matches_filter(x, filt)]
            sample_items = (filtered or dict_items)[:DEFAULT_SCHEMA_MAX_ARRAY_SAMPLE]
        else:
            sample_items = dict_items[:DEFAULT_SCHEMA_MAX_ARRAY_SAMPLE]
        is_list = True
    elif single_dict is not None:
        sample_items = [single_dict]
        is_list = False
    else:
        return []

    mapped = _collect_mapped_source_paths(resp_format, resp_projection, base_path)
    leaf_stats: Dict[str, Dict[str, Any]] = {}

    def scan_item(node: Any, rel: str, depth: int) -> None:
        if depth > 3 or not isinstance(node, dict):
            return
        for k, v in node.items():
            sub = f"{rel}.{k}" if rel else str(k)
            if isinstance(v, dict):
                if depth < 3 and v:
                    scan_item(v, sub, depth + 1)
                continue
            if isinstance(v, list):
                if v and all(not isinstance(x, (dict, list)) for x in v[:5]):
                    ent = leaf_stats.setdefault(
                        sub,
                        {"rel": sub, "types": set(), "non_null": 0, "example": None, "has_ex": False, "max_len": 0},
                    )
                    ent["types"].add("array")
                    ent["non_null"] += 1
                    if not ent["has_ex"]:
                        ent["example"] = [_format_example(x, 40) for x in v[:3]]
                        ent["has_ex"] = True
                continue
            if v is None or v == "":
                continue
            ent = leaf_stats.setdefault(
                sub,
                {"rel": sub, "types": set(), "non_null": 0, "example": None, "has_ex": False, "max_len": 0},
            )
            ent["types"].add(_json_type_name(v))
            ent["non_null"] += 1
            if not ent["has_ex"]:
                ex = _format_example(v)
                if ex is not None:
                    ent["example"] = ex
                    ent["has_ex"] = True
            if isinstance(v, str):
                ent["max_len"] = max(ent["max_len"], len(v))

    for item in sample_items:
        scan_item(item, "", 0)

    denom = max(1, len(sample_items))
    candidates: List[Tuple[int, float, str, Dict[str, Any]]] = []
    for rel, ent in leaf_stats.items():
        # Skip if exact path or ancestor/descendant already mapped
        if rel in mapped:
            continue
        if any(m == rel or rel.startswith(m + ".") for m in mapped):
            continue
        full_path = (
            f"{base_path}[].{rel}" if is_list and base_path else (f"[].{rel}" if is_list else (f"{base_path}.{rel}" if base_path else rel))
        )
        if full_path in mapped:
            continue
        rate = round(min(1.0, ent["non_null"] / denom), 4)
        leaf_name = rel.split(".")[-1].lower()
        priority = 0 if leaf_name in _HIGH_VALUE_FIELD_HINTS else 1
        rec: Dict[str, Any] = {
            "field_path": rel,
            "full_path": full_path,
            "types": sorted(ent["types"]),
            "non_null_rate": rate,
        }
        if ent["has_ex"]:
            rec["example"] = ent["example"]
        if ent["max_len"] > 0:
            rec["max_str_len"] = ent["max_len"]
        candidates.append((priority, -rate, rel, rec))

    candidates.sort(key=lambda x: (x[0], x[1], x[2]))
    return [c[3] for c in candidates[:limit]]


def diagnose_response_formatting(
    raw_body: Any,
    tool_contract: Optional[Dict[str, Any]],
    raw_bytes: Optional[int] = None,
    format_mode: str = "auto",
    raw_body_truncated: bool = False,
) -> Dict[str, Any]:
    """Evaluates a tool contract's formatting rules against a raw body and reports issues."""
    contract = tool_contract if isinstance(tool_contract, dict) else {}
    resp_format = contract.get("response_format") if isinstance(contract.get("response_format"), dict) else {}
    resp_projection = (
        contract.get("response_projection")
        if isinstance(contract.get("response_projection"), list)
        else []
    )

    if raw_bytes is None:
        if isinstance(raw_body, (dict, list)):
            raw_bytes = len(json.dumps(raw_body, ensure_ascii=False).encode("utf-8", errors="replace"))
        else:
            raw_bytes = len(str(raw_body or "").encode("utf-8", errors="replace"))

    formatted = response_formatter.format_response(
        raw_body,
        tool_contract=contract,
        format_mode=format_mode,
    )
    stats = compute_formatted_stats(formatted, raw_bytes)
    parsed, is_json = _parse_json_body(raw_body)

    missing_or_null: List[Dict[str, Any]] = []
    truncated_fields: List[Dict[str, Any]] = []
    unmapped_candidates: List[Dict[str, Any]] = []
    issues: List[str] = []

    if raw_body_truncated:
        issues.append("Raw sample body was truncated at storage cap; schema/diagnostics may be partial.")

    if not is_json:
        issues.append("Raw response body is not valid JSON.")
        return {
            "is_json": False,
            "formatted": formatted,
            "stats": stats,
            "compression_ratio": stats["compression_ratio"],
            "missing_or_null_fields": missing_or_null,
            "truncated_fields": truncated_fields,
            "unmapped_candidate_fields": unmapped_candidates,
            "issues": issues,
        }

    max_items = int(resp_format.get("max_items") or response_formatter.DEFAULT_MAX_ITEMS)
    max_field_chars = int(resp_format.get("max_field_chars") or response_formatter.DEFAULT_MAX_FIELD_CHARS)

    if resp_format.get("fields") and isinstance(resp_format["fields"], dict):
        items_path = str(resp_format.get("items_path") or "").strip()
        target = response_formatter.resolve_dot_path(parsed, items_path) if items_path else parsed
        filt = resp_format.get("filter") if isinstance(resp_format.get("filter"), dict) else {}
        strip_set = set(
            resp_format.get("strip_html_fields")
            if isinstance(resp_format.get("strip_html_fields"), list)
            else []
        )
        fields_map = resp_format["fields"]

        if target is None:
            issues.append(f"items_path '{items_path}' resolved to null/missing in raw response.")
            for out_key, src_spec in fields_map.items():
                missing_or_null.append({
                    "field": out_key,
                    "source": src_spec,
                    "null_count": 1,
                    "total_count": 1,
                    "reason": "items_path_missing",
                })
        elif isinstance(target, list):
            filtered = [x for x in target if response_formatter.matches_filter(x, filt)]
            if len(target) > 0 and len(filtered) == 0:
                issues.append(
                    f"Filter matched 0 of {len(target)} raw items under '{items_path or '<root>'}'."
                )
            inspected = filtered[:max_items] if max_items > 0 else filtered
            if inspected:
                for out_key, src_spec in fields_map.items():
                    null_cnt = 0
                    trunc_cnt = 0
                    max_obs_chars = 0
                    sample_prefix = ""
                    for item in inspected:
                        val = response_formatter._extract_field_value(item, src_spec)
                        if out_key in strip_set:
                            if isinstance(val, list):
                                val = [response_formatter.strip_html(v) for v in val]
                            else:
                                val = response_formatter.strip_html(val)
                        if val is None:
                            null_cnt += 1
                        else:
                            obs_len, obs_str = _find_max_str_len_in_value(val)
                            if max_field_chars > 0 and obs_len > max_field_chars:
                                trunc_cnt += 1
                                if obs_len > max_obs_chars:
                                    max_obs_chars = obs_len
                                    sample_prefix = obs_str[:80]
                    if null_cnt == len(inspected):
                        missing_or_null.append({
                            "field": out_key,
                            "source": src_spec,
                            "null_count": null_cnt,
                            "total_count": len(inspected),
                        })
                    if trunc_cnt > 0:
                        truncated_fields.append({
                            "field": out_key,
                            "source": src_spec,
                            "max_observed_chars": max_obs_chars,
                            "max_field_chars": max_field_chars,
                            "truncated_count": trunc_cnt,
                            "sample_prefix": sample_prefix,
                        })
        elif isinstance(target, dict):
            for out_key, src_spec in fields_map.items():
                val = response_formatter._extract_field_value(target, src_spec)
                if out_key in strip_set:
                    if isinstance(val, list):
                        val = [response_formatter.strip_html(v) for v in val]
                    else:
                        val = response_formatter.strip_html(val)
                if val is None:
                    missing_or_null.append({
                        "field": out_key,
                        "source": src_spec,
                        "null_count": 1,
                        "total_count": 1,
                    })
                else:
                    obs_len, obs_str = _find_max_str_len_in_value(val)
                    if max_field_chars > 0 and obs_len > max_field_chars:
                        truncated_fields.append({
                            "field": out_key,
                            "source": src_spec,
                            "max_observed_chars": obs_len,
                            "max_field_chars": max_field_chars,
                            "truncated_count": 1,
                            "sample_prefix": obs_str[:80],
                        })

    elif resp_projection:
        for raw_p in resp_projection:
            p = str(raw_p or "").strip()
            if not p:
                continue
            arr_idx = p.find("[]")
            if arr_idx >= 0:
                prefix = p[:arr_idx]
                rest = p[arr_idx + 2 :].lstrip(".")
                arr = response_formatter.resolve_dot_path(parsed, prefix) if prefix else parsed
                if not isinstance(arr, list) or len(arr) == 0:
                    missing_or_null.append({
                        "field": p,
                        "source": p,
                        "null_count": 1,
                        "total_count": 1,
                        "reason": "array_missing_or_empty",
                    })
                    continue
                sliced = arr[:max_items] if max_items > 0 else arr
                null_cnt = 0
                trunc_cnt = 0
                max_obs_chars = 0
                sample_prefix = ""
                for elem in sliced:
                    val = response_formatter.resolve_dot_path(elem, rest) if rest else elem
                    if val is None:
                        null_cnt += 1
                    else:
                        obs_len, obs_str = _find_max_str_len_in_value(val)
                        if max_field_chars > 0 and obs_len > max_field_chars:
                            trunc_cnt += 1
                            if obs_len > max_obs_chars:
                                max_obs_chars = obs_len
                                sample_prefix = obs_str[:80]
                if null_cnt == len(sliced):
                    missing_or_null.append({
                        "field": p,
                        "source": p,
                        "null_count": null_cnt,
                        "total_count": len(sliced),
                    })
                if trunc_cnt > 0:
                    truncated_fields.append({
                        "field": p,
                        "source": p,
                        "max_observed_chars": max_obs_chars,
                        "max_field_chars": max_field_chars,
                        "truncated_count": trunc_cnt,
                        "sample_prefix": sample_prefix,
                    })
            else:
                val = response_formatter.resolve_dot_path(parsed, p)
                if val is None:
                    missing_or_null.append({
                        "field": p,
                        "source": p,
                        "null_count": 1,
                        "total_count": 1,
                    })
                else:
                    obs_len, obs_str = _find_max_str_len_in_value(val)
                    if max_field_chars > 0 and obs_len > max_field_chars:
                        truncated_fields.append({
                            "field": p,
                            "source": p,
                            "max_observed_chars": obs_len,
                            "max_field_chars": max_field_chars,
                            "truncated_count": 1,
                            "sample_prefix": obs_str[:80],
                        })

    unmapped_candidates = _discover_unmapped_candidates(parsed, resp_format, resp_projection)

    if missing_or_null:
        names = ", ".join(m["field"] for m in missing_or_null[:8])
        issues.append(f"{len(missing_or_null)} mapped field(s) are all null/missing: {names}")
    if truncated_fields:
        desc = ", ".join(f"{t['field']} (max {t['max_observed_chars']}>{t['max_field_chars']})" for t in truncated_fields[:5])
        issues.append(f"{len(truncated_fields)} field(s) truncated by max_field_chars: {desc}")
    if stats["item_count"] == 0 and raw_bytes > 500:
        issues.append(f"Formatted output yielded 0 items from {raw_bytes} raw bytes.")
    if stats["truncated"]:
        issues.append(f"List output was sliced at max_items={max_items}.")

    return {
        "is_json": True,
        "formatted": formatted,
        "stats": stats,
        "compression_ratio": stats["compression_ratio"],
        "missing_or_null_fields": missing_or_null,
        "truncated_fields": truncated_fields,
        "unmapped_candidate_fields": unmapped_candidates,
        "issues": issues,
    }


def _build_formatted_preview(formatted: Dict[str, Any], max_chars: int = 2400, max_preview_items: int = 5) -> Dict[str, Any]:
    mode = str(formatted.get("mode") or "raw")
    out: Dict[str, Any] = {"mode": mode}
    if mode == "markdown" and isinstance(formatted.get("text"), str):
        text = formatted["text"]
        if max_chars > 0 and len(text) > max_chars:
            out["text"] = text[:max_chars] + "\n... [preview truncated]"
            out["preview_truncated"] = True
        else:
            out["text"] = text
            out["preview_truncated"] = False
    data = formatted.get("data")
    if isinstance(data, list):
        out["items"] = data[:max_preview_items]
        out["items_shown"] = len(out["items"])
        out["items_total"] = len(data)
    elif isinstance(data, dict):
        rendered = json.dumps(data, ensure_ascii=False)
        if max_chars > 0 and len(rendered) > max_chars:
            out["data_preview"] = rendered[:max_chars] + "... [preview truncated]"
            out["preview_truncated"] = True
        else:
            out["data"] = data
    elif data is not None and mode != "markdown":
        s = str(data)
        out["data"] = s[:max_chars] + "..." if max_chars > 0 and len(s) > max_chars else s
    return out


def inspect_response_sample(
    sample: Dict[str, Any],
    tool_contract: Optional[Dict[str, Any]] = None,
    section: str = "summary",
    max_chars: int = DEFAULT_SHOW_MAX_CHARS,
) -> Dict[str, Any]:
    """Produces structured inspection output for ``samples show`` / MCP ``inspect``."""
    sec = (section or "summary").strip().lower()
    raw_body = str(sample.get("raw_body") or "")
    raw_bytes = int(sample.get("raw_bytes") or len(raw_body.encode("utf-8", errors="replace")))
    raw_truncated = bool(sample.get("raw_body_truncated", False))

    contract_source = "current_contract" if isinstance(tool_contract, dict) and tool_contract else "sample_snapshot"
    effective_contract = (
        tool_contract
        if isinstance(tool_contract, dict) and tool_contract
        else (sample.get("contract_snapshot") if isinstance(sample.get("contract_snapshot"), dict) else {})
    )
    if effective_contract and "name" not in effective_contract:
        effective_contract = dict(effective_contract)
        effective_contract["name"] = str(sample.get("tool") or "")

    metadata: Dict[str, Any] = {
        "sample_id": str(sample.get("sample_id") or ""),
        "tool": str(sample.get("tool") or ""),
        "package": str(sample.get("package") or ""),
        "endpoint_key": str(sample.get("endpoint_key") or ""),
        "method": str(sample.get("method") or ""),
        "recorded_at_ms": int(sample.get("recorded_at_ms") or 0),
        "status_code": int(sample.get("status_code") or 0),
        "execution_mode": str(sample.get("execution_mode") or ""),
        "pages_fetched": int(sample.get("pages_fetched") or 1),
        "raw_bytes": raw_bytes,
        "raw_body_truncated": raw_truncated,
        "params": sample.get("params") if isinstance(sample.get("params"), dict) else {},
    }
    if isinstance(sample.get("pagination_summary"), dict):
        metadata["pagination_summary"] = sample["pagination_summary"]

    if sec == "raw":
        lim = max(0, int(max_chars if max_chars is not None else DEFAULT_SHOW_MAX_CHARS))
        display_truncated = lim > 0 and len(raw_body) > lim
        shown = raw_body[:lim] if display_truncated else raw_body
        return {
            "ok": True,
            "section": "raw",
            "metadata": metadata,
            "raw_body": shown,
            "displayed_chars": len(shown),
            "total_chars": len(raw_body),
            "display_truncated": display_truncated,
        }

    diag = diagnose_response_formatting(
        raw_body,
        tool_contract=effective_contract,
        raw_bytes=raw_bytes,
        format_mode="auto",
        raw_body_truncated=raw_truncated,
    )

    if sec == "formatted":
        fmt = dict(diag["formatted"])
        display_truncated = False
        lim = max(0, int(max_chars if max_chars is not None else DEFAULT_SHOW_MAX_CHARS))
        if isinstance(fmt.get("text"), str) and lim > 0 and len(fmt["text"]) > lim:
            fmt["text"] = fmt["text"][:lim] + "\n... [truncated]"
            display_truncated = True
        return {
            "ok": True,
            "section": "formatted",
            "metadata": metadata,
            "contract_source": contract_source,
            "stats": diag["stats"],
            "format": fmt,
            "display_truncated": display_truncated,
        }

    if sec == "diff":
        snap_contract = sample.get("contract_snapshot") if isinstance(sample.get("contract_snapshot"), dict) else {}
        if snap_contract and "name" not in snap_contract:
            snap_contract = dict(snap_contract)
            snap_contract["name"] = str(sample.get("tool") or "")
        snap_diag = diagnose_response_formatting(
            raw_body,
            tool_contract=snap_contract,
            raw_bytes=raw_bytes,
            format_mode="auto",
            raw_body_truncated=raw_truncated,
        )
        cur_rf = effective_contract.get("response_format") if isinstance(effective_contract, dict) else None
        cur_rp = effective_contract.get("response_projection") if isinstance(effective_contract, dict) else None
        snap_rf = snap_contract.get("response_format") if isinstance(snap_contract, dict) else None
        snap_rp = snap_contract.get("response_projection") if isinstance(snap_contract, dict) else None
        return {
            "ok": True,
            "section": "diff",
            "metadata": metadata,
            "contract_changed": (cur_rf != snap_rf) or (cur_rp != snap_rp),
            "recorded_snapshot": {
                "stats": snap_diag["stats"],
                "missing_or_null_fields": snap_diag["missing_or_null_fields"],
                "truncated_fields": snap_diag["truncated_fields"],
                "preview": _build_formatted_preview(snap_diag["formatted"], max_chars=min(max_chars, 4000)),
            },
            "current_contract": {
                "stats": diag["stats"],
                "missing_or_null_fields": diag["missing_or_null_fields"],
                "truncated_fields": diag["truncated_fields"],
                "preview": _build_formatted_preview(diag["formatted"], max_chars=min(max_chars, 4000)),
            },
            "delta": {
                "formatted_bytes_delta": diag["stats"]["formatted_bytes"] - snap_diag["stats"]["formatted_bytes"],
                "item_count_delta": diag["stats"]["item_count"] - snap_diag["stats"]["item_count"],
                "null_field_count_delta": diag["stats"]["null_field_count"] - snap_diag["stats"]["null_field_count"],
                "missing_or_null_fields_delta": len(diag["missing_or_null_fields"]) - len(snap_diag["missing_or_null_fields"]),
                "truncated_fields_delta": len(diag["truncated_fields"]) - len(snap_diag["truncated_fields"]),
            },
        }

    parsed, is_json = _parse_json_body(raw_body)
    schema = scan_json_schema(parsed) if is_json else {"path_count": 0, "truncated": False, "lines": [], "paths": []}

    diagnostics_block = {
        "contract_source": contract_source,
        "compression_ratio": diag["compression_ratio"],
        "missing_or_null_fields": diag["missing_or_null_fields"],
        "truncated_fields": diag["truncated_fields"],
        "unmapped_candidate_fields": diag["unmapped_candidate_fields"],
        "issues": diag["issues"],
    }

    if sec == "schema":
        return {
            "ok": True,
            "section": "schema",
            "metadata": metadata,
            "schema": schema,
            "diagnostics": diagnostics_block,
        }

    # Default: "summary"
    return {
        "ok": True,
        "section": "summary",
        "metadata": metadata,
        "schema": schema,
        "current_format": {
            "stats": diag["stats"],
            "preview": _build_formatted_preview(diag["formatted"], max_chars=min(max_chars, 4000)),
        },
        "diagnostics": diagnostics_block,
    }


def test_format_on_sample(
    sample: Dict[str, Any],
    tool_contract: Dict[str, Any],
    response_format: Optional[Dict[str, Any]] = None,
    response_projection: Optional[List[str]] = None,
    format_mode: str = "auto",
) -> Dict[str, Any]:
    """Dry-runs candidate response_format and/or response_projection on a stored sample and compares Before vs After."""
    if response_format is None and response_projection is None:
        return {"ok": False, "error": "Provide at least one of response_format or response_projection"}
    if response_format is not None and not isinstance(response_format, dict):
        return {"ok": False, "error": "response_format must be a JSON object"}
    if response_projection is not None and not isinstance(response_projection, list):
        return {"ok": False, "error": "response_projection must be a JSON array of path strings"}

    raw_body = str(sample.get("raw_body") or "")
    raw_bytes = int(sample.get("raw_bytes") or len(raw_body.encode("utf-8", errors="replace")))
    raw_truncated = bool(sample.get("raw_body_truncated", False))

    before_contract = copy.deepcopy(tool_contract)
    after_contract = copy.deepcopy(tool_contract)
    if response_format is not None:
        after_contract["response_format"] = copy.deepcopy(response_format)
    if response_projection is not None:
        after_contract["response_projection"] = [str(x) for x in response_projection]

    eff_mode = (format_mode or "auto").strip().lower()
    before_diag = diagnose_response_formatting(
        raw_body,
        tool_contract=before_contract,
        raw_bytes=raw_bytes,
        format_mode=eff_mode,
        raw_body_truncated=raw_truncated,
    )
    after_diag = diagnose_response_formatting(
        raw_body,
        tool_contract=after_contract,
        raw_bytes=raw_bytes,
        format_mode=eff_mode,
        raw_body_truncated=raw_truncated,
    )

    def _pack_side(diag: Dict[str, Any]) -> Dict[str, Any]:
        st = diag["stats"]
        return {
            "mode": st["mode"],
            "item_count": st["item_count"],
            "formatted_bytes": st["formatted_bytes"],
            "compression_ratio": st["compression_ratio"],
            "null_field_count": st["null_field_count"],
            "null_field_ratio": st["null_field_ratio"],
            "truncated": st["truncated"],
            "missing_or_null_fields": diag["missing_or_null_fields"],
            "truncated_fields": diag["truncated_fields"],
            "issues": diag["issues"],
            "preview": _build_formatted_preview(diag["formatted"]),
        }

    before_side = _pack_side(before_diag)
    after_side = _pack_side(after_diag)
    if (
        response_format is None
        and response_projection is not None
        and isinstance(after_contract.get("response_format"), dict)
        and isinstance(after_contract["response_format"].get("fields"), dict)
        and after_contract["response_format"]["fields"]
    ):
        after_side["issues"].append(
            "Existing response_format.fields takes precedence over response_projection; pass response_format={} to switch to projection-only."
        )

    return {
        "ok": True,
        "tool": str(sample.get("tool") or tool_contract.get("name") or ""),
        "package": str(sample.get("package") or ""),
        "sample_id": str(sample.get("sample_id") or ""),
        "raw_bytes": raw_bytes,
        "raw_body_truncated": raw_truncated,
        "before": before_side,
        "after": after_side,
        "delta": {
            "formatted_bytes_delta": after_side["formatted_bytes"] - before_side["formatted_bytes"],
            "item_count_delta": after_side["item_count"] - before_side["item_count"],
            "null_field_count_delta": after_side["null_field_count"] - before_side["null_field_count"],
            "missing_or_null_fields_delta": len(after_side["missing_or_null_fields"]) - len(before_side["missing_or_null_fields"]),
            "truncated_fields_delta": len(after_side["truncated_fields"]) - len(before_side["truncated_fields"]),
        },
        "applied": False,
    }
