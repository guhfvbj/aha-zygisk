#!/usr/bin/env python3
"""AHA External Capture Importer — Zero-Hook Fallback Ingestion Engine.

Converts external HTTP capture formats (HAR 1.2 `.har`, mitmproxy / `recipe_mitm_summary`
JSON/JSONL flows, or AHA NDJSON) into standard AHA NDJSON shards (`capture-imported-<ts>.jsonl`)
inside the target package's capture directory. Optionally merges authentication headers, cookies,
and whitelisted auth query parameters into `auth_snapshot.json` (respecting `sub_app_id`
isolation) and runs AHA Distiller to emit an immediate contract draft.

Zero external dependencies (Python 3 standard library only).
"""

from __future__ import annotations

import base64
from datetime import datetime
import json
import os
from pathlib import Path
import re
import time
from typing import Any, Dict, Iterable, List, Optional, Tuple
from urllib.parse import parse_qs, urlsplit

import distill_ndjson


_UUID_RE = re.compile(r"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
_HEX_ID_RE = re.compile(r"^[0-9a-fA-F]{16,}$")
_NUM_ID_RE = re.compile(r"^\d{3,}$")
_ALNUM_TOKEN_RE = re.compile(r"^(?=.*[a-zA-Z])(?=.*\d)[a-zA-Z0-9_-]{20,}$")

_SAFE_AUTH_HEADER_EXACT = frozenset({
    "cookie",
    "authorization",
    "user-agent",
    "referer",
    "origin",
    "accept",
    "accept-language",
    "token",
    "access-token",
    "app-token",
    "auth-token",
    "session-id",
    "exportkey",
})

_AUTH_QUERY_PARAM_NAMES = frozenset({
    "access_key",
    "access_token",
    "appmsg_token",
    "auth",
    "auth_token",
    "bili_jct",
    "csrf",
    "exportkey",
    "key",
    "pass_ticket",
    "sessdata",
    "session_id",
    "sid",
    "skey",
    "token",
    "uin",
    "wxsid",
    "wxtoken",
    "wxuin",
})

_COOKIE_ATTRS = frozenset({
    "expires", "max-age", "domain", "path", "secure", "httponly", "samesite", "priority", "partitioned"
})

_BINARY_CT_PREFIXES = (
    "application/grpc",
    "application/x-protobuf",
    "application/protobuf",
    "application/octet-stream",
    "image/",
    "video/",
    "audio/",
)

MAX_IMPORT_BODY_CHARS = 128 * 1024


def normalize_path(path: str) -> str:
    if not path:
        return "/"
    parts = path.split("/")
    out: List[str] = []
    for seg in parts:
        if not seg:
            continue
        if (
            _UUID_RE.match(seg)
            or _HEX_ID_RE.match(seg)
            or _NUM_ID_RE.match(seg)
            or _ALNUM_TOKEN_RE.match(seg)
        ):
            out.append("{id}")
        else:
            out.append(seg)
    return "/" + "/".join(out)


def _parse_iso_timestamp_ms(raw: Any) -> int:
    if isinstance(raw, (int, float)):
        val = float(raw)
        if val <= 0:
            return int(time.time() * 1000)
        return int(val * 1000) if val < 10_000_000_000 else int(val)
    if isinstance(raw, str) and raw.strip():
        s = raw.strip()
        if s.endswith("Z"):
            s = s[:-1] + "+00:00"
        try:
            dt = datetime.fromisoformat(s)
            return int(dt.timestamp() * 1000)
        except Exception:
            pass
    return int(time.time() * 1000)


def _coerce_headers(raw: Any) -> Dict[str, str]:
    out: Dict[str, str] = {}
    if isinstance(raw, dict):
        for k, v in raw.items():
            if k is None or v is None:
                continue
            ks = str(k).strip()
            if not ks:
                continue
            if isinstance(v, list):
                vs = "\n".join(str(x) for x in v) if ks.lower() == "set-cookie" else ", ".join(str(x) for x in v)
            else:
                vs = str(v)
            _put_header(out, ks, vs)
    elif isinstance(raw, list):
        for item in raw:
            if isinstance(item, dict) and item.get("name"):
                ks = str(item["name"]).strip()
                vs = str(item.get("value") or "")
                _put_header(out, ks, vs)
            elif isinstance(item, (list, tuple)) and len(item) >= 2:
                _put_header(out, str(item[0]).strip(), str(item[1]))
    return out


def _put_header(headers: Dict[str, str], key: str, value: str) -> None:
    if not key:
        return
    if key.lower() == "set-cookie":
        existing_key = next((ek for ek in headers if ek.lower() == "set-cookie"), key)
        prev = headers.get(existing_key)
        headers[existing_key] = f"{prev}\n{value}" if prev else value
    else:
        headers[key] = value


def _find_header_ci(headers: Dict[str, str], key_lower: str) -> str:
    for k, v in headers.items():
        if k.lower() == key_lower:
            return v
    return ""


def _is_binary_content_type(ct: str) -> bool:
    low = (ct or "").strip().lower()
    return any(low.startswith(p) for p in _BINARY_CT_PREFIXES)


def _decode_har_body(text: str, encoding: str, content_type: str) -> str:
    if not text:
        return ""
    enc = (encoding or "").strip().lower()
    if enc == "base64":
        if _is_binary_content_type(content_type):
            return "base64:" + text.strip()
        try:
            raw = base64.b64decode(text, validate=False)
            decoded = raw.decode("utf-8", errors="strict")
            return decoded
        except Exception:
            return "base64:" + text.strip()
    return text


def _build_capture_record(
    *,
    package_name: str,
    sub_app_id: str,
    sub_app_name: str,
    stack: str,
    timestamp_ms: int,
    method: str,
    url: str,
    request_headers: Dict[str, str],
    request_content_type: str,
    request_body: str,
    status_code: int,
    response_headers: Dict[str, str],
    response_content_type: str,
    response_body: str,
    duration_ms: int = 0,
    error: str = "",
) -> Optional[Dict[str, Any]]:
    clean_url = (url or "").strip()
    if not clean_url:
        return None
    clean_method = (method or "GET").strip().upper() or "GET"
    parsed = urlsplit(clean_url)
    host = (parsed.hostname or "").strip().lower()
    path = parsed.path or "/"
    norm_path = normalize_path(path)
    endpoint_key = f"{clean_method} {host}{norm_path}" if host else f"{clean_method} {norm_path}"

    qparams: Dict[str, str] = {}
    if parsed.query:
        for k, vals in parse_qs(parsed.query, keep_blank_values=True).items():
            if k:
                qparams[str(k)] = str(vals[0]) if vals else ""

    req_ct = request_content_type or _find_header_ci(request_headers, "content-type")
    resp_ct = response_content_type or _find_header_ci(response_headers, "content-type")

    req_trunc = len(request_body) > MAX_IMPORT_BODY_CHARS
    req_body_out = request_body[:MAX_IMPORT_BODY_CHARS] if req_trunc else request_body
    resp_trunc = len(response_body) > MAX_IMPORT_BODY_CHARS
    resp_body_out = response_body[:MAX_IMPORT_BODY_CHARS] if resp_trunc else response_body

    rec: Dict[str, Any] = {
        "timestamp_ms": int(timestamp_ms),
        "process_name": package_name,
        "package_name": package_name,
        "stack": stack,
        "method": clean_method,
        "url": clean_url,
        "host": host,
        "path": path,
        "normalized_path": norm_path,
        "endpoint_key": endpoint_key,
        "query_params": qparams,
        "request_headers": request_headers,
        "request_content_type": req_ct,
        "request_body": req_body_out,
        "request_body_truncated": req_trunc,
        "status_code": int(status_code or 0),
        "response_headers": response_headers,
        "response_content_type": resp_ct,
        "response_body": resp_body_out,
        "response_body_truncated": resp_trunc,
        "duration_ms": max(0, int(duration_ms or 0)),
        "sample_reason": "IMPORTED",
        "duplicate_suppressed_count": 0,
    }
    if sub_app_id:
        rec["sub_app_id"] = sub_app_id
    if sub_app_name:
        rec["sub_app_name"] = sub_app_name
    if error:
        rec["error"] = error
    return rec


def _parse_har_doc(
    doc: Dict[str, Any],
    package_name: str,
    sub_app_id: str,
    sub_app_name: str,
) -> List[Dict[str, Any]]:
    log_obj = doc.get("log") if isinstance(doc.get("log"), dict) else {}
    entries = log_obj.get("entries") if isinstance(log_obj.get("entries"), list) else []
    records: List[Dict[str, Any]] = []
    for entry in entries:
        if not isinstance(entry, dict):
            continue
        req = entry.get("request") if isinstance(entry.get("request"), dict) else {}
        resp = entry.get("response") if isinstance(entry.get("response"), dict) else {}
        method = str(req.get("method") or "GET")
        url = str(req.get("url") or "")
        req_headers = _coerce_headers(req.get("headers"))
        post_data = req.get("postData") if isinstance(req.get("postData"), dict) else {}
        req_ct = str(post_data.get("mimeType") or "")
        req_body = str(post_data.get("text") or "")
        if not req_body and isinstance(post_data.get("params"), list):
            pairs = [
                f"{p.get('name', '')}={p.get('value', '')}"
                for p in post_data["params"]
                if isinstance(p, dict) and p.get("name")
            ]
            req_body = "&".join(pairs)

        resp_headers = _coerce_headers(resp.get("headers"))
        content = resp.get("content") if isinstance(resp.get("content"), dict) else {}
        resp_ct = str(content.get("mimeType") or "")
        resp_body = _decode_har_body(
            str(content.get("text") or ""),
            str(content.get("encoding") or ""),
            resp_ct or _find_header_ci(resp_headers, "content-type"),
        )
        status = int(resp.get("status") or 0)
        ts_ms = _parse_iso_timestamp_ms(entry.get("startedDateTime"))
        duration = int(float(entry.get("time") or 0))
        rec = _build_capture_record(
            package_name=package_name,
            sub_app_id=sub_app_id,
            sub_app_name=sub_app_name,
            stack="imported-har",
            timestamp_ms=ts_ms,
            method=method,
            url=url,
            request_headers=req_headers,
            request_content_type=req_ct,
            request_body=req_body,
            status_code=status,
            response_headers=resp_headers,
            response_content_type=resp_ct,
            response_body=resp_body,
            duration_ms=duration,
        )
        if rec is not None:
            records.append(rec)
    return records


def _coerce_body_value(raw: Any) -> str:
    if raw is None:
        return ""
    if isinstance(raw, (dict, list)):
        return json.dumps(raw, ensure_ascii=False)
    return str(raw)


def _parse_mitm_items(
    items: Iterable[Dict[str, Any]],
    package_name: str,
    sub_app_id: str,
    sub_app_name: str,
) -> List[Dict[str, Any]]:
    records: List[Dict[str, Any]] = []
    for item in items:
        if not isinstance(item, dict):
            continue
        req = item.get("request") if isinstance(item.get("request"), dict) else None
        resp = item.get("response") if isinstance(item.get("response"), dict) else None
        if req is not None:
            method = str(req.get("method") or item.get("method") or "GET")
            url = str(req.get("url") or item.get("url") or "")
            req_headers = _coerce_headers(req.get("headers"))
            req_body = _coerce_body_value(
                req.get("body") if "body" in req else req.get("content", req.get("text"))
            )
            req_ct = str(req.get("content_type") or "")
        else:
            method = str(item.get("method") or "GET")
            url = str(item.get("url") or "")
            req_headers = _coerce_headers(item.get("request_headers") or item.get("req_headers") or item.get("headers"))
            req_body = _coerce_body_value(
                item.get("request_body") if "request_body" in item else item.get("req_body", item.get("body"))
            )
            req_ct = str(item.get("request_content_type") or "")

        if resp is not None:
            status = int(resp.get("status_code") or resp.get("status") or 0)
            resp_headers = _coerce_headers(resp.get("headers"))
            resp_body = _coerce_body_value(
                resp.get("body") if "body" in resp else resp.get("content", resp.get("text"))
            )
            resp_ct = str(resp.get("content_type") or "")
        else:
            status = int(item.get("status_code") or item.get("status") or 0)
            resp_headers = _coerce_headers(item.get("response_headers") or item.get("resp_headers"))
            resp_body = _coerce_body_value(
                item.get("response_body") if "response_body" in item else item.get("resp_body")
            )
            resp_ct = str(item.get("response_content_type") or "")

        ts_ms = _parse_iso_timestamp_ms(
            item.get("timestamp_ms") or item.get("timestamp") or item.get("started_at")
        )
        duration = int(float(item.get("duration_ms") or item.get("elapsed_ms") or 0))
        eff_sub_id = sub_app_id or str(item.get("sub_app_id") or "")
        eff_sub_name = sub_app_name or str(item.get("sub_app_name") or "")

        rec = _build_capture_record(
            package_name=package_name,
            sub_app_id=eff_sub_id,
            sub_app_name=eff_sub_name,
            stack=str(item.get("stack") or "imported-mitm"),
            timestamp_ms=ts_ms,
            method=method,
            url=url,
            request_headers=req_headers,
            request_content_type=req_ct,
            request_body=req_body,
            status_code=status,
            response_headers=resp_headers,
            response_content_type=resp_ct,
            response_body=resp_body,
            duration_ms=duration,
            error=str(item.get("error") or ""),
        )
        if rec is not None:
            records.append(rec)
    return records


def _parse_ndjson_items(
    items: Iterable[Dict[str, Any]],
    package_name: str,
    sub_app_id: str,
    sub_app_name: str,
) -> List[Dict[str, Any]]:
    records: List[Dict[str, Any]] = []
    for item in items:
        if not isinstance(item, dict):
            continue
        rec = _build_capture_record(
            package_name=package_name,
            sub_app_id=sub_app_id or str(item.get("sub_app_id") or ""),
            sub_app_name=sub_app_name or str(item.get("sub_app_name") or ""),
            stack=str(item.get("stack") or "imported-ndjson"),
            timestamp_ms=_parse_iso_timestamp_ms(item.get("timestamp_ms")),
            method=str(item.get("method") or "GET"),
            url=str(item.get("url") or ""),
            request_headers=_coerce_headers(item.get("request_headers")),
            request_content_type=str(item.get("request_content_type") or ""),
            request_body=_coerce_body_value(item.get("request_body")),
            status_code=int(item.get("status_code") or 0),
            response_headers=_coerce_headers(item.get("response_headers")),
            response_content_type=str(item.get("response_content_type") or ""),
            response_body=_coerce_body_value(item.get("response_body")),
            duration_ms=int(item.get("duration_ms") or 0),
            error=str(item.get("error") or ""),
        )
        if rec is not None:
            records.append(rec)
    return records


def _load_input_records(
    input_path: Path,
    package_name: str,
    sub_app_id: str,
    sub_app_name: str,
    fmt: str,
) -> Tuple[str, List[Dict[str, Any]]]:
    text = input_path.read_text(encoding="utf-8", errors="replace").strip()
    if not text:
        return (fmt if fmt != "auto" else "ndjson"), []

    norm_fmt = (fmt or "auto").strip().lower()
    parsed_whole: Any = None
    is_whole_json = False
    try:
        parsed_whole = json.loads(text)
        is_whole_json = True
    except Exception:
        parsed_whole = None

    if is_whole_json:
        if isinstance(parsed_whole, dict) and isinstance(parsed_whole.get("log"), dict) and isinstance(parsed_whole["log"].get("entries"), list):
            if norm_fmt in ("auto", "har"):
                return "har", _parse_har_doc(parsed_whole, package_name, sub_app_id, sub_app_name)
        if isinstance(parsed_whole, list):
            items = [x for x in parsed_whole if isinstance(x, dict)]
        elif isinstance(parsed_whole, dict):
            if isinstance(parsed_whole.get("flows"), list):
                items = [x for x in parsed_whole["flows"] if isinstance(x, dict)]
            elif isinstance(parsed_whole.get("entries"), list):
                items = [x for x in parsed_whole["entries"] if isinstance(x, dict)]
            elif isinstance(parsed_whole.get("records"), list):
                items = [x for x in parsed_whole["records"] if isinstance(x, dict)]
            else:
                items = [parsed_whole]
        else:
            items = []
    else:
        items = []
        for line in text.splitlines():
            s = line.strip()
            if not s:
                continue
            try:
                obj = json.loads(s)
                if isinstance(obj, dict):
                    items.append(obj)
            except Exception:
                continue

    if norm_fmt == "har":
        if isinstance(parsed_whole, dict):
            return "har", _parse_har_doc(parsed_whole, package_name, sub_app_id, sub_app_name)
        raise ValueError("Input file is not valid HAR JSON")

    if norm_fmt == "auto":
        if input_path.suffix.lower() == ".har" and isinstance(parsed_whole, dict):
            return "har", _parse_har_doc(parsed_whole, package_name, sub_app_id, sub_app_name)
        first = items[0] if items else {}
        if isinstance(first, dict) and ("request" in first or "req_headers" in first or "resp_headers" in first):
            norm_fmt = "mitm-jsonl"
        else:
            norm_fmt = "ndjson"

    if norm_fmt == "mitm-jsonl":
        return "mitm-jsonl", _parse_mitm_items(items, package_name, sub_app_id, sub_app_name)
    if norm_fmt == "ndjson":
        return "ndjson", _parse_ndjson_items(items, package_name, sub_app_id, sub_app_name)
    raise ValueError(f"Unsupported capture format: {fmt}")


def _is_safe_auth_header(name: str) -> bool:
    low = (name or "").strip().lower()
    if not low:
        return False
    if low in _SAFE_AUTH_HEADER_EXACT:
        return True
    if low.startswith("x-") and low not in ("x-forwarded-for", "x-forwarded-proto", "x-real-ip"):
        return True
    return False


def _parse_cookie_header(raw_cookie: str) -> Dict[str, str]:
    out: Dict[str, str] = {}
    for part in str(raw_cookie or "").split(";"):
        seg = part.strip()
        if "=" not in seg:
            continue
        k, v = seg.split("=", 1)
        k = k.strip()
        if k:
            out[k] = v.strip()
    return out


def _parse_set_cookie(raw_set_cookie: str) -> Dict[str, str]:
    out: Dict[str, str] = {}
    for line in str(raw_set_cookie or "").splitlines():
        seg = line.strip()
        if not seg:
            continue
        parts = re.split(r",\s*(?=[A-Za-z0-9_.-]+=)", seg)
        for p in parts:
            pair = p.split(";", 1)[0].strip()
            if "=" not in pair:
                continue
            k, v = pair.split("=", 1)
            k = k.strip()
            if k and k.lower() not in _COOKIE_ATTRS:
                out[k] = v.strip()
    return out


def _merge_records_into_auth_snapshot(
    capture_dir: Path,
    package_name: str,
    records: List[Dict[str, Any]],
    default_sub_app_id: str = "",
) -> List[str]:
    snap_path = capture_dir / "auth_snapshot.json"
    snap: Dict[str, Any] = {
        "schema_version": "aha.auth_snapshot.v1",
        "package_name": package_name,
        "app_version_name": "",
        "app_version_code": 0,
        "apk_mtime_ms": 0,
        "updated_at_ms": 0,
        "hosts": {},
    }
    if snap_path.is_file():
        try:
            loaded = json.loads(snap_path.read_text(encoding="utf-8"))
            if isinstance(loaded, dict):
                snap.update(loaded)
        except Exception:
            pass
    hosts = snap.setdefault("hosts", {})
    if not isinstance(hosts, dict):
        hosts = {}
        snap["hosts"] = hosts

    now_ms = int(time.time() * 1000)
    updated_hosts: List[str] = []

    for rec in records:
        host = str(rec.get("host") or "").strip().lower()
        if not host:
            continue
        req_headers = rec.get("request_headers") if isinstance(rec.get("request_headers"), dict) else {}
        resp_headers = rec.get("response_headers") if isinstance(rec.get("response_headers"), dict) else {}
        qparams = rec.get("query_params") if isinstance(rec.get("query_params"), dict) else {}

        filtered_hdrs = {
            str(k): str(v)
            for k, v in req_headers.items()
            if _is_safe_auth_header(str(k)) and v is not None and str(v) != ""
        }
        filtered_qps = {
            str(k): str(v)
            for k, v in qparams.items()
            if str(k).strip().lower() in _AUTH_QUERY_PARAM_NAMES and v is not None and str(v) != ""
        }
        set_cookie_raw = _find_header_ci(resp_headers, "set-cookie")
        if not filtered_hdrs and not filtered_qps and not set_cookie_raw:
            continue

        host_entry = hosts.setdefault(
            host,
            {"updated_at_ms": 0, "headers": {}, "cookies": {}, "query_params": {}},
        )
        sub_id = str(rec.get("sub_app_id") or default_sub_app_id or "").strip()
        if sub_id:
            sub_apps = host_entry.setdefault("sub_apps", {})
            target_bucket = sub_apps.setdefault(
                sub_id,
                {"updated_at_ms": 0, "headers": {}, "cookies": {}, "query_params": {}},
            )
        else:
            target_bucket = host_entry

        b_hdrs = target_bucket.setdefault("headers", {})
        b_cookies = target_bucket.setdefault("cookies", {})
        b_qps = target_bucket.setdefault("query_params", {})

        for k, v in filtered_hdrs.items():
            if k.lower() == "cookie":
                for ck, cv in _parse_cookie_header(v).items():
                    b_cookies[ck] = cv
            else:
                for ek in list(b_hdrs.keys()):
                    if ek.lower() == k.lower() and ek != k:
                        b_hdrs.pop(ek, None)
                b_hdrs[k] = v

        if set_cookie_raw:
            for ck, cv in _parse_set_cookie(set_cookie_raw).items():
                b_cookies[ck] = cv

        if b_cookies:
            for ek in list(b_hdrs.keys()):
                if ek.lower() == "cookie":
                    b_hdrs.pop(ek, None)
            b_hdrs["Cookie"] = "; ".join(f"{ck}={cv}" for ck, cv in b_cookies.items())

        for qk, qv in filtered_qps.items():
            b_qps[qk] = qv

        ts = int(rec.get("timestamp_ms") or now_ms)
        target_bucket["updated_at_ms"] = max(int(target_bucket.get("updated_at_ms") or 0), ts)
        host_entry["updated_at_ms"] = max(int(host_entry.get("updated_at_ms") or 0), ts)
        snap["updated_at_ms"] = max(int(snap.get("updated_at_ms") or 0), ts)
        if host not in updated_hosts:
            updated_hosts.append(host)

    if updated_hosts:
        tmp = capture_dir / f".auth_snapshot.json.tmp.{os.getpid()}"
        tmp.write_text(json.dumps(snap, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        os.replace(tmp, snap_path)

    return sorted(updated_hosts)


def import_capture(
    input_path: str | Path,
    package_name: str,
    *,
    sub_app_id: str = "",
    sub_app_name: str = "",
    fmt: str = "auto",
    update_auth_snapshot: bool = False,
    distill_out: Optional[str | Path] = None,
    capture_dir: Optional[Path] = None,
) -> Dict[str, Any]:
    """Imports external traffic capture into standard AHA NDJSON shard + optional auth snapshot & distill."""
    src = Path(input_path)
    if not src.is_file():
        return {"ok": False, "error": f"Input capture file not found: {src}"}
    if not package_name or not package_name.strip():
        return {"ok": False, "error": "package_name is required"}

    pkg = package_name.strip()
    sub_id = (sub_app_id or "").strip()
    sub_name = (sub_app_name or "").strip()

    try:
        detected_fmt, records = _load_input_records(src, pkg, sub_id, sub_name, fmt)
    except Exception as exc:
        return {"ok": False, "error": f"Failed to parse capture ({fmt}): {exc}"}

    if capture_dir is None:
        raise ValueError("capture_dir must be provided")
    capture_dir.mkdir(parents=True, exist_ok=True)

    ts = int(time.time() * 1000)
    shard_name = f"capture-imported-{ts}.jsonl"
    shard_path = capture_dir / shard_name
    tmp_shard = capture_dir / f".{shard_name}.tmp.{os.getpid()}"
    lines = [json.dumps(rec, ensure_ascii=False, separators=(",", ":")) for rec in records]
    tmp_shard.write_text(("\n".join(lines) + "\n") if lines else "", encoding="utf-8")
    os.replace(tmp_shard, shard_path)

    auth_hosts: List[str] = []
    if update_auth_snapshot and records:
        auth_hosts = _merge_records_into_auth_snapshot(
            capture_dir, pkg, records, default_sub_app_id=sub_id
        )

    distill_path_str = ""
    draft_summary: Optional[Dict[str, Any]] = None
    if distill_out is not None and str(distill_out).strip():
        draft = distill_ndjson.distill_records(records, sub_app_filter=sub_id or None)
        out_p = Path(distill_out)
        out_p.parent.mkdir(parents=True, exist_ok=True)
        out_p.write_text(json.dumps(draft, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        distill_path_str = str(out_p)
        draft_summary = {
            "app_count": draft.get("app_count", 0),
            "total_records_processed": draft.get("total_records_processed", 0),
        }

    res: Dict[str, Any] = {
        "ok": True,
        "package": pkg,
        "sub_app_id": sub_id,
        "sub_app_name": sub_name,
        "format": detected_fmt,
        "records_imported": len(records),
        "output_shard": str(shard_path),
        "auth_snapshot_updated": bool(auth_hosts),
        "auth_hosts_updated": auth_hosts,
    }
    if distill_path_str:
        res["distill_out"] = distill_path_str
        res["distill_summary"] = draft_summary
    return res
