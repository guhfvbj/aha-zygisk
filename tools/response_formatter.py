#!/usr/bin/env python3
"""Declarative response formatting and projection engine for AHA contracts.

Zero external dependencies (Python 3 standard library only). Supports:
  1. Legacy/compact ``response_projection`` path lists (e.g. ``["data[].id", "data[].title"]``),
     automatically grouping parallel array projections into structured object lists.
  2. Richer agent-editable ``response_format`` specifications with ``mode``, ``items_path``,
     ``filter``, ``fields``, ``strip_html_fields``, ``max_items``, ``max_field_chars``, and
     ``markdown_template``.
  3. Caller overrides (``format_mode`` = ``auto`` | ``projected`` | ``markdown`` | ``raw``,
     ``max_items``) so agents can inspect raw JSON while refining contracts.
"""

from __future__ import annotations

import copy
import html
import json
import re
from typing import Any, Dict, List, Optional, Sequence, Tuple

DEFAULT_MAX_ITEMS = 20
DEFAULT_MAX_FIELD_CHARS = 400
_HTML_TAG_RE = re.compile(r"<[^>]+>")
_WS_RE = re.compile(r"[ \t\r\n]+")


class _SafeFormatDict(dict):
    """dict subclass returning empty string for missing template keys."""

    def __missing__(self, key: str) -> str:
        return ""


def strip_html(value: Any) -> Any:
    if not isinstance(value, str):
        return value
    cleaned = _HTML_TAG_RE.sub(" ", value)
    cleaned = html.unescape(cleaned)
    cleaned = _WS_RE.sub(" ", cleaned).strip()
    return cleaned


def truncate_text(value: Any, max_chars: int) -> Any:
    if max_chars <= 0 or not isinstance(value, str):
        return value
    if len(value) <= max_chars:
        return value
    return value[:max_chars] + "..."


def _truncate_recursive(value: Any, max_chars: int, max_items: int, depth: int = 0) -> Any:
    if depth > 8:
        return value
    if isinstance(value, str):
        return truncate_text(value, max_chars)
    if isinstance(value, list):
        sliced = value[:max_items] if max_items > 0 else value
        return [_truncate_recursive(x, max_chars, max_items, depth + 1) for x in sliced]
    if isinstance(value, dict):
        return {k: _truncate_recursive(v, max_chars, max_items, depth + 1) for k, v in value.items()}
    return value


def _maybe_parse_json_string(value: Any) -> Any:
    if not isinstance(value, str):
        return value
    trimmed = value.strip()
    if not (trimmed.startswith("{") or trimmed.startswith("[")):
        return value
    try:
        return json.loads(trimmed)
    except Exception:
        return value


def _expand_json_path_in_place(cur: Any, parts: Sequence[str], idx: int) -> None:
    if cur is None or idx >= len(parts):
        return
    part = parts[idx]
    is_array = part.endswith("[]")
    key = part[:-2] if is_array else part
    is_last = idx == len(parts) - 1

    if key:
        if isinstance(cur, dict):
            if key not in cur:
                return
            if is_last and not is_array:
                cur[key] = _maybe_parse_json_string(cur[key])
                return
            nxt = cur[key]
        elif isinstance(cur, list) and key.isdigit():
            pos = int(key)
            if not (0 <= pos < len(cur)):
                return
            if is_last and not is_array:
                cur[pos] = _maybe_parse_json_string(cur[pos])
                return
            nxt = cur[pos]
        else:
            return
    else:
        nxt = cur

    if is_array:
        if not isinstance(nxt, list):
            return
        if is_last:
            for i, elem in enumerate(nxt):
                nxt[i] = _maybe_parse_json_string(elem)
            return
        for elem in nxt:
            _expand_json_path_in_place(elem, parts, idx + 1)
        return

    _expand_json_path_in_place(nxt, parts, idx + 1)


def expand_json_fields(obj: Any, field_paths: Sequence[str]) -> Any:
    """Expands nested JSON-encoded string fields (e.g. ``["Json"]`` or ``["Json.data[].ext"]``)
    in-order on a defensive copy without mutating caller data. Fail-open on non-JSON strings."""
    if not field_paths or not isinstance(obj, (dict, list)):
        return obj
    cloned = copy.deepcopy(obj)
    for raw_path in field_paths:
        path = str(raw_path or "").strip()
        if not path:
            continue
        parts = [p for p in path.split(".") if p]
        if parts:
            _expand_json_path_in_place(cloned, parts, 0)
    return cloned


def _flatten_nested_lists(items: List[Any]) -> List[Any]:
    out: List[Any] = []
    for elem in items:
        if elem is None:
            continue
        if isinstance(elem, list):
            out.extend(_flatten_nested_lists(elem))
        else:
            out.append(elem)
    return out


def resolve_items_path(obj: Any, path: str) -> Any:
    """Resolves ``items_path`` and flattens nested array fan-outs (e.g. ``Json.data[].items[]``)."""
    resolved = resolve_dot_path(obj, path)
    if "[]" in (path or "") and isinstance(resolved, list):
        if any(isinstance(x, list) or x is None for x in resolved):
            return _flatten_nested_lists(resolved)
    return resolved


def resolve_dot_path(obj: Any, path: str) -> Any:
    """Resolves a dotted path (supporting ``[]`` array fan-out) against JSON-like data."""
    if not path:
        return obj
    parts = path.split(".")
    return _resolve_parts(obj, parts, 0)


def _resolve_parts(cur: Any, parts: Sequence[str], idx: int) -> Any:
    if cur is None or idx >= len(parts):
        return cur
    part = parts[idx]
    is_array = part.endswith("[]")
    key = part[:-2] if is_array else part

    if key:
        if isinstance(cur, dict):
            cur = cur.get(key)
        elif isinstance(cur, list) and key.isdigit():
            pos = int(key)
            cur = cur[pos] if 0 <= pos < len(cur) else None
        else:
            return None
    if cur is None:
        return None

    if is_array:
        if not isinstance(cur, list):
            return None
        if idx + 1 >= len(parts):
            return cur
        return [_resolve_parts(elem, parts, idx + 1) for elem in cur]

    return _resolve_parts(cur, parts, idx + 1)


def matches_filter(item: Any, filt: Dict[str, Any]) -> bool:
    if not filt:
        return True
    if not isinstance(item, dict):
        return False
    for field_path, expected in filt.items():
        actual = resolve_dot_path(item, field_path)
        if isinstance(expected, list):
            if actual not in expected:
                return False
        else:
            if actual != expected:
                return False
    return True


_matches_filter = matches_filter


def _extract_field_value(item: Any, spec: Any) -> Any:
    if isinstance(spec, list):
        for candidate in spec:
            val = resolve_dot_path(item, str(candidate))
            if val is not None and val != "":
                return val
        return None
    return resolve_dot_path(item, str(spec))


def _apply_fields_spec(
    item: Any,
    fields: Dict[str, Any],
    strip_html_fields: Sequence[str],
    max_field_chars: int,
    max_items: int,
) -> Dict[str, Any]:
    strip_set = set(strip_html_fields or [])
    row: Dict[str, Any] = {}
    for out_key, src_spec in fields.items():
        val = _extract_field_value(item, src_spec)
        if out_key in strip_set:
            if isinstance(val, list):
                val = [strip_html(v) for v in val]
            else:
                val = strip_html(val)
        val = _truncate_recursive(val, max_field_chars, max_items)
        row[out_key] = val
    return row


def project_by_paths(
    data: Any,
    projection_paths: Sequence[str],
    max_items: int = DEFAULT_MAX_ITEMS,
    max_field_chars: int = DEFAULT_MAX_FIELD_CHARS,
) -> Any:
    """Projects a parsed JSON payload using ``response_projection`` path expressions.

    Parallel array paths sharing the same ``prefix[]`` root (for example ``data[].id``,
    ``data[].username``, ``data[].message``) are grouped into a single list of projected
    objects under that prefix rather than disjoint column arrays.
    """
    array_groups: Dict[str, List[str]] = {}
    scalar_paths: List[str] = []

    for raw in projection_paths:
        p = str(raw or "").strip()
        if not p:
            continue
        arr_idx = p.rfind("[]")
        if arr_idx >= 0:
            prefix = p[:arr_idx]
            rest = p[arr_idx + 2 :]
            if rest.startswith("."):
                rest = rest[1:]
            array_groups.setdefault(prefix, []).append(rest)
        else:
            scalar_paths.append(p)

    out: Dict[str, Any] = {}

    for sp in scalar_paths:
        val = resolve_dot_path(data, sp)
        if val is not None:
            _set_nested(out, sp, _truncate_recursive(val, max_field_chars, max_items))

    for prefix, subpaths in array_groups.items():
        arr = resolve_items_path(data, prefix) if prefix else data
        if not isinstance(arr, list):
            continue
        sliced = arr[:max_items] if max_items > 0 else arr
        projected_items: List[Any] = []
        for elem in sliced:
            if not any(subpaths):
                projected_items.append(_truncate_recursive(elem, max_field_chars, max_items))
                continue
            row: Dict[str, Any] = {}
            for sub in subpaths:
                if not sub:
                    continue
                val = resolve_dot_path(elem, sub)
                if val is not None:
                    _set_nested(row, sub, _truncate_recursive(val, max_field_chars, max_items))
            if row:
                projected_items.append(row)
        if prefix:
            _set_nested(out, prefix, projected_items)
        elif not scalar_paths and len(array_groups) == 1:
            return projected_items
        else:
            out["items"] = projected_items

    return out


def set_nested(target: Dict[str, Any], dotted_path: str, value: Any) -> None:
    parts = [p for p in dotted_path.split(".") if p]
    if not parts:
        return
    cur = target
    for p in parts[:-1]:
        clean = p[:-2] if p.endswith("[]") else p
        nxt = cur.get(clean)
        if not isinstance(nxt, dict):
            nxt = {}
            cur[clean] = nxt
        cur = nxt
    last = parts[-1]
    clean_last = last[:-2] if last.endswith("[]") else last
    cur[clean_last] = value


_set_nested = set_nested


def _render_markdown(
    items: Any,
    template: Optional[str],
    tool_name: str,
) -> str:
    lines: List[str] = []
    if isinstance(items, list):
        for idx, item in enumerate(items, 1):
            if template and isinstance(item, dict):
                try:
                    lines.append(template.format_map(_SafeFormatDict(item)))
                    continue
                except Exception:
                    pass
            if isinstance(item, dict):
                summary = ", ".join(
                    f"{k}={v}" for k, v in item.items() if v is not None and v != ""
                )
                lines.append(f"- {summary}")
            else:
                lines.append(f"- {item}")
        if not lines:
            return f"({tool_name or 'result'}: 0 items)"
        return "\n".join(lines)

    if isinstance(items, dict):
        if template:
            try:
                return template.format_map(_SafeFormatDict(items))
            except Exception:
                pass
        for k, v in items.items():
            if isinstance(v, list):
                lines.append(f"### {k} ({len(v)})")
                lines.append(_render_markdown(v, template, k))
            elif isinstance(v, dict):
                lines.append(f"- **{k}**: {json.dumps(v, ensure_ascii=False)}")
            elif v is not None and v != "":
                lines.append(f"- **{k}**: {v}")
        return "\n".join(lines) if lines else f"({tool_name or 'result'}: empty)"

    return str(items)


def format_response(
    raw_body: Any,
    tool_contract: Optional[Dict[str, Any]] = None,
    format_mode: str = "auto",
    max_items_override: Optional[int] = None,
) -> Dict[str, Any]:
    """Formats a raw HTTP/RPC response body according to ``tool_contract`` and caller overrides.

    Returns a dictionary with:
      - ``mode``: effective mode applied (``projected`` | ``markdown`` | ``raw``)
      - ``data``: structured JSON object/list (for ``projected`` or ``raw``)
      - ``text``: optional rendered Markdown string (for ``markdown``)
      - ``item_count``: number of items when list-based (optional)
      - ``truncated``: whether list slicing occurred
    """
    contract = tool_contract or {}
    tool_name = str(contract.get("name") or contract.get("tool_name") or "")
    resp_format = contract.get("response_format") if isinstance(contract.get("response_format"), dict) else {}
    resp_projection = (
        contract.get("response_projection")
        if isinstance(contract.get("response_projection"), list)
        else []
    )

    # Parse raw JSON string if needed
    parsed: Any = raw_body
    is_json = False
    if isinstance(raw_body, (dict, list)):
        is_json = True
    elif isinstance(raw_body, str):
        trimmed = raw_body.strip()
        if trimmed.startswith("{") or trimmed.startswith("["):
            try:
                parsed = json.loads(trimmed)
                is_json = True
            except Exception:
                parsed = raw_body

    raw_json_parse_fields = resp_format.get("json_parse_fields")
    if not isinstance(raw_json_parse_fields, list):
        raw_json_parse_fields = contract.get("json_parse_fields")
    json_parse_fields = (
        [str(x).strip() for x in raw_json_parse_fields if str(x).strip()]
        if isinstance(raw_json_parse_fields, list)
        else []
    )

    req_mode = (format_mode or "auto").strip().lower()
    if req_mode == "auto":
        if resp_format.get("mode"):
            effective_mode = str(resp_format["mode"]).strip().lower()
        elif resp_format.get("fields") or resp_projection or json_parse_fields:
            effective_mode = "projected"
        else:
            effective_mode = "raw"
    else:
        effective_mode = req_mode

    if effective_mode == "raw" or not is_json:
        return {
            "mode": "raw",
            "data": parsed,
            "truncated": False,
        }

    if json_parse_fields:
        parsed = expand_json_fields(parsed, json_parse_fields)

    if max_items_override is not None:
        max_items = max(0, int(max_items_override))
    else:
        max_items = int(resp_format.get("max_items") or DEFAULT_MAX_ITEMS)
    max_field_chars = int(resp_format.get("max_field_chars") or DEFAULT_MAX_FIELD_CHARS)
    truncated = False
    projected: Any

    if resp_format.get("fields") and isinstance(resp_format["fields"], dict):
        items_path = str(resp_format.get("items_path") or "").strip()
        target = resolve_items_path(parsed, items_path) if items_path else parsed
        filt = resp_format.get("filter") if isinstance(resp_format.get("filter"), dict) else {}
        strip_fields = (
            resp_format.get("strip_html_fields")
            if isinstance(resp_format.get("strip_html_fields"), list)
            else []
        )
        fields_map = resp_format["fields"]

        if isinstance(target, list):
            filtered = [x for x in target if _matches_filter(x, filt)]
            if max_items > 0 and len(filtered) > max_items:
                truncated = True
                filtered = filtered[:max_items]
            projected = [
                _apply_fields_spec(item, fields_map, strip_fields, max_field_chars, max_items)
                for item in filtered
            ]
        elif isinstance(target, dict):
            projected = _apply_fields_spec(target, fields_map, strip_fields, max_field_chars, max_items)
        else:
            projected = target
    elif resp_projection:
        projected = project_by_paths(
            parsed,
            resp_projection,
            max_items=max_items,
            max_field_chars=max_field_chars,
        )
    else:
        projected = _truncate_recursive(parsed, max_field_chars, max_items)

    if effective_mode == "markdown":
        template = resp_format.get("markdown_template")
        md_text = _render_markdown(
            projected,
            str(template) if isinstance(template, str) else None,
            tool_name,
        )
        result: Dict[str, Any] = {
            "mode": "markdown",
            "text": md_text,
            "data": projected,
            "truncated": truncated,
        }
        if isinstance(projected, list):
            result["item_count"] = len(projected)
        return result

    result = {
        "mode": "projected",
        "data": projected,
        "truncated": truncated,
    }
    if isinstance(projected, list):
        result["item_count"] = len(projected)
    return result
