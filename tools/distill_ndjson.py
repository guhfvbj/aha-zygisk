#!/usr/bin/env python3
"""AHA Distiller — Offline NDJSON (.jsonl) traffic distiller for AHA Runtime captures.

Reads raw NDJSON capture files emitted by RotatingNdjsonWriter, aggregates requests by
(package_name, endpoint_key), infers parameter roles (required / optional / constant /
enum_candidates / pagination), builds merged response JSON schema trees, summarizes
non-2xx error variants, and outputs draft declarative protocol contracts suitable for
AI refinement and MCP tool gateway registration.

Uses only the Python 3 standard library.
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
import json
from pathlib import Path
import re
import sys
from typing import Any, Dict, Iterable, List, Optional, Tuple
from urllib.parse import parse_qs, urlsplit

import protobuf_wire


PAGINATION_HINTS = {
    "page", "pageno", "page_no", "pagenum", "page_num", "pagesize", "page_size",
    "cursor", "next_cursor", "nextcursor", "offset", "limit", "since_id", "max_id",
    "last_id", "scroll_id", "token", "next_token",
    "firstitem", "lastitem", "first_item", "last_item",
}

_DISTILL_PAGE_PARAMS = {"page", "pageno", "page_no", "pagenum", "page_num"}
_DISTILL_OFFSET_PARAMS = {"offset", "start"}
_DISTILL_LIMIT_PARAMS = {"limit", "pagesize", "page_size", "count", "size"}
_DISTILL_FIRST_CURSOR_PARAMS = {"firstitem", "first_item", "first_id", "since_id"}
_DISTILL_NEXT_CURSOR_PARAMS = {
    "cursor", "next_cursor", "nextcursor", "next_token", "lastitem", "last_item",
    "last_id", "max_id", "scroll_id",
}

MAX_ENUM_CARDINALITY = 8
MAX_SAMPLE_URLS = 3
MAX_SCHEMA_DEPTH = 8


def _json_type_name(value: Any) -> str:
    if value is None:
        return "null"
    if isinstance(value, bool):
        return "boolean"
    if isinstance(value, int):
        return "integer"
    if isinstance(value, float):
        return "number"
    if isinstance(value, str):
        return "string"
    if isinstance(value, list):
        return "array"
    if isinstance(value, dict):
        return "object"
    return "unknown"


def _scalar_value_type(raw: str) -> str:
    if raw == "":
        return "string"
    low = raw.lower()
    if low in ("true", "false"):
        return "boolean"
    if re.fullmatch(r"-?\d+", raw):
        return "integer"
    if re.fullmatch(r"-?\d+\.\d+", raw):
        return "number"
    return "string"


def _slugify_tool_name(
    package_name: str,
    method: str,
    normalized_path: str,
    sub_app_id: str = "",
) -> str:
    pkg_part = package_name.split(".")[-1] if package_name else "app"
    sub_part = f"_{sub_app_id}" if sub_app_id else ""
    path_clean = re.sub(r"\{[^}]+\}", "by_id", normalized_path or "root")
    tokens = re.findall(r"[a-zA-Z0-9]+", f"{pkg_part}{sub_part}_{method.lower()}_{path_clean}")
    slug = "_".join(t.lower() for t in tokens if t)
    return slug[:64] or "aha_tool"


class SchemaNode:
    """Mutable accumulator for merging JSON instances into a schema tree."""

    def __init__(self) -> None:
        self.types: set[str] = set()
        self.seen_count: int = 0
        self.properties: Dict[str, "SchemaNode"] = {}
        self.item_schema: Optional["SchemaNode"] = None

    def observe(self, value: Any, depth: int = 0) -> None:
        self.seen_count += 1
        t = _json_type_name(value)
        self.types.add(t)
        if depth >= MAX_SCHEMA_DEPTH:
            return
        if isinstance(value, dict):
            for k, v in value.items():
                key = str(k)
                child = self.properties.get(key)
                if child is None:
                    child = SchemaNode()
                    self.properties[key] = child
                child.observe(v, depth + 1)
        elif isinstance(value, list):
            if self.item_schema is None and value:
                self.item_schema = SchemaNode()
            if self.item_schema is not None:
                for item in value[:16]:
                    self.item_schema.observe(item, depth + 1)

    def to_dict(self, parent_count: Optional[int] = None) -> Dict[str, Any]:
        non_null_types = sorted(t for t in self.types if t != "null")
        nullable = "null" in self.types
        if len(non_null_types) == 1:
            type_field: Any = non_null_types[0]
        elif non_null_types:
            type_field = non_null_types
        else:
            type_field = "null"

        out: Dict[str, Any] = {
            "type": type_field,
            "nullable": nullable,
            "seen_count": self.seen_count,
        }
        if parent_count and parent_count > 0:
            out["presence_ratio"] = round(min(1.0, self.seen_count / parent_count), 4)

        if self.properties:
            out["properties"] = {
                k: self.properties[k].to_dict(self.seen_count)
                for k in sorted(self.properties.keys())
            }
        if self.item_schema is not None:
            out["items"] = self.item_schema.to_dict(self.item_schema.seen_count)
        return out


class ParamAccumulator:
    """Tracks presence, inferred types, and distinct values for one request parameter."""

    def __init__(self, location: str) -> None:
        self.location = location
        self.present_count = 0
        self.types: set[str] = set()
        self.value_counts: Counter[str] = Counter()

    def observe(self, raw_value: Any) -> None:
        self.present_count += 1
        if isinstance(raw_value, str):
            self.types.add(_scalar_value_type(raw_value))
            val_repr = raw_value
        else:
            self.types.add(_json_type_name(raw_value))
            val_repr = json.dumps(raw_value, ensure_ascii=False, sort_keys=True)
        if len(self.value_counts) <= MAX_ENUM_CARDINALITY + 4 or val_repr in self.value_counts:
            self.value_counts[val_repr] += 1

    def summarize(self, name: str, total_samples: int) -> Dict[str, Any]:
        distinct = list(self.value_counts.keys())
        required = total_samples > 0 and self.present_count == total_samples
        role = "required" if required else "optional"

        lower_name = name.lower()
        is_pagination = lower_name in PAGINATION_HINTS or lower_name.endswith("_cursor") or lower_name.endswith("_page")

        summary: Dict[str, Any] = {
            "name": name,
            "in": self.location,
            "role": role,
            "required": required,
            "present_count": self.present_count,
            "presence_ratio": round(self.present_count / total_samples, 4) if total_samples > 0 else 0.0,
            "types": sorted(self.types),
        }
        if is_pagination:
            summary["pagination_candidate"] = True

        if total_samples >= 2 and len(distinct) == 1 and self.present_count == total_samples:
            summary["constant_value"] = distinct[0]
        elif 2 <= len(distinct) <= MAX_ENUM_CARDINALITY and total_samples >= len(distinct):
            summary["enum_candidates"] = sorted(distinct)
        else:
            summary["sample_values"] = sorted(distinct)[:3]
        return summary


def _try_parse_json(raw: Any) -> Tuple[bool, Any]:
    if not isinstance(raw, str):
        return False, None
    text = raw.strip()
    if not text or text[0] not in ("{", "["):
        return False, None
    try:
        return True, json.loads(text)
    except (ValueError, TypeError):
        return False, None


def _try_parse_payload(raw: Any, content_type: str = "") -> Tuple[bool, Any, str]:
    """Parses JSON first, then falls back to schema-less Protobuf/gRPC wire decoding."""
    ok_json, parsed = _try_parse_json(raw)
    if ok_json:
        return True, parsed, "json"
    ok_pb, pb_obj = protobuf_wire.try_decode_body(raw, content_type=content_type)
    if ok_pb and pb_obj is not None:
        return True, pb_obj, "protobuf"
    return False, None, ""


def _extract_query_params(record: Dict[str, Any]) -> Dict[str, List[str]]:
    qp = record.get("query_params")
    if isinstance(qp, dict) and qp:
        out: Dict[str, List[str]] = {}
        for k, v in qp.items():
            if isinstance(v, list):
                out[str(k)] = [str(item) for item in v]
            elif v is not None:
                out[str(k)] = [str(v)]
        return out
    url = record.get("url")
    if isinstance(url, str) and "?" in url:
        parsed = parse_qs(urlsplit(url).query, keep_blank_values=True)
        return {k: [str(x) for x in vals] for k, vals in parsed.items()}
    return {}


def _infer_schema_items_path(schema_dict: Dict[str, Any]) -> str:
    if not isinstance(schema_dict, dict):
        return ""
    if schema_dict.get("type") == "array":
        return ""
    props = schema_dict.get("properties")
    if not isinstance(props, dict):
        return ""
    for key in ("data", "items", "list", "results", "records", "feeds"):
        node = props.get(key)
        if not isinstance(node, dict):
            continue
        if node.get("type") == "array":
            return key
        sub_props = node.get("properties")
        if isinstance(sub_props, dict):
            for sk in ("items", "list", "feeds", "records", "results", "data"):
                snode = sub_props.get(sk)
                if isinstance(snode, dict) and snode.get("type") == "array":
                    return f"{key}.{sk}"
    return ""


def _infer_draft_pagination_hint(
    parameters: List[Dict[str, Any]],
    response_schema_dict: Dict[str, Any],
) -> Optional[Dict[str, Any]]:
    page_param = ""
    offset_param = ""
    limit_param = ""
    first_cursor_param = ""
    next_cursor_param = ""

    for p in parameters:
        if "constant_value" in p:
            continue
        pname = str(p.get("name") or "")
        low = pname.lower()
        is_pag = bool(p.get("pagination_candidate"))
        if low in _DISTILL_FIRST_CURSOR_PARAMS:
            first_cursor_param = pname
        elif low in _DISTILL_NEXT_CURSOR_PARAMS or (is_pag and ("cursor" in low or "token" in low or "last" in low)):
            next_cursor_param = pname
        elif low in _DISTILL_OFFSET_PARAMS:
            offset_param = pname
        elif low in _DISTILL_PAGE_PARAMS or (is_pag and "page" in low and "size" not in low):
            page_param = pname
        elif low in _DISTILL_LIMIT_PARAMS:
            limit_param = pname

    if not (page_param or offset_param or next_cursor_param):
        return None

    hint: Dict[str, Any] = {
        "strategy": "auto",
        "verified": False,
    }
    if page_param:
        hint["page_param"] = page_param
    if offset_param:
        hint["offset_param"] = offset_param
    if limit_param:
        hint["limit_param"] = limit_param
    if first_cursor_param:
        hint["first_cursor_param"] = first_cursor_param
    if next_cursor_param:
        hint["next_cursor_param"] = next_cursor_param
    items_path = _infer_schema_items_path(response_schema_dict)
    if items_path:
        hint["items_path"] = items_path
    return hint


def distill_records(
    records: Iterable[Dict[str, Any]],
    sub_app_filter: Optional[str] = None,
) -> Dict[str, Any]:
    """Distills an iterable of raw capture dicts into a structured contract draft.

    Groups endpoints by ``(package_name, sub_app_id, endpoint_key)`` so sibling mini-apps /
    sub-apps inside a host container stay cleanly isolated while host-level records without
    ``sub_app_id`` remain 100% backwards compatible.
    """
    grouped: Dict[Tuple[str, str, str], List[Dict[str, Any]]] = defaultdict(list)
    total_records = 0
    wanted_sub_app = (sub_app_filter or "").strip()

    for rec in records:
        if not isinstance(rec, dict):
            continue
        rec_sub_app = str(rec.get("sub_app_id") or "").strip()
        if wanted_sub_app and rec_sub_app != wanted_sub_app:
            continue
        total_records += 1
        pkg = str(rec.get("package_name") or rec.get("process_name") or "unknown")
        endpoint_key = str(rec.get("endpoint_key") or "").strip()
        if not endpoint_key:
            method = str(rec.get("method") or "UNKNOWN").upper()
            host = str(rec.get("host") or "")
            norm_path = str(rec.get("normalized_path") or rec.get("path") or "/")
            endpoint_key = f"{method} {host}{norm_path}"
        grouped[(pkg, rec_sub_app, endpoint_key)].append(rec)

    apps_output: Dict[Tuple[str, str], Dict[str, Any]] = {}

    for (pkg, sub_app_id, endpoint_key), items in sorted(grouped.items()):
        sub_app_name = next(
            (str(r.get("sub_app_name") or "").strip() for r in items if str(r.get("sub_app_name") or "").strip()),
            "",
        )
        app_key = (pkg, sub_app_id)
        if app_key not in apps_output:
            entry: Dict[str, Any] = {
                "package_name": pkg,
                "endpoint_count": 0,
                "endpoints": [],
                "draft_tools": [],
            }
            if sub_app_id:
                entry["sub_app_id"] = sub_app_id
            if sub_app_name:
                entry["sub_app_name"] = sub_app_name
            apps_output[app_key] = entry
        app_entry = apps_output[app_key]
        if sub_app_name and not app_entry.get("sub_app_name"):
            app_entry["sub_app_name"] = sub_app_name

        sample_count = len(items)
        estimated_total_requests = sample_count + sum(
            int(r.get("duplicate_suppressed_count") or 0) for r in items
        )

        methods = sorted({str(r.get("method") or "").upper() for r in items if r.get("method")})
        stacks = sorted({str(r.get("stack") or "") for r in items if r.get("stack")})
        hosts = sorted({str(r.get("host") or "") for r in items if r.get("host")})
        norm_path = str(items[0].get("normalized_path") or items[0].get("path") or "/")
        pages = sorted({str(r.get("page_activity") or "") for r in items if r.get("page_activity")})
        processes = sorted({str(r.get("process_name") or "") for r in items if r.get("process_name")})

        sample_urls: List[str] = []
        for r in items:
            u = str(r.get("url") or "")
            if u and u not in sample_urls:
                sample_urls.append(u)
            if len(sample_urls) >= MAX_SAMPLE_URLS:
                break

        query_acc: Dict[str, ParamAccumulator] = {}
        body_acc: Dict[str, ParamAccumulator] = {}
        success_schema = SchemaNode()
        success_count = 0
        error_buckets: Dict[Tuple[int, str], Dict[str, Any]] = {}
        payload_encodings: set[str] = set()

        for r in items:
            # Query parameters
            qmap = _extract_query_params(r)
            for k, vals in qmap.items():
                acc = query_acc.setdefault(k, ParamAccumulator("query"))
                acc.observe(vals[0] if len(vals) == 1 else vals)

            # JSON or Protobuf request body top-level parameters
            ok_req, parsed_req, req_enc = _try_parse_payload(
                r.get("request_body"), str(r.get("request_content_type") or "")
            )
            if req_enc:
                payload_encodings.add(req_enc)
            if ok_req and isinstance(parsed_req, dict):
                for k, v in parsed_req.items():
                    if str(k) == "_wire_meta":
                        continue
                    acc = body_acc.setdefault(str(k), ParamAccumulator("body"))
                    acc.observe(v)

            status = int(r.get("status_code") or 0)
            err_msg = str(r.get("error") or "")
            ok_resp, parsed_resp, resp_enc = _try_parse_payload(
                r.get("response_body"), str(r.get("response_content_type") or "")
            )
            if resp_enc:
                payload_encodings.add(resp_enc)

            if 200 <= status < 300 and not err_msg:
                success_count += 1
                if ok_resp:
                    success_schema.observe(parsed_resp)
            else:
                err_key = (status, err_msg)
                eb = error_buckets.get(err_key)
                if eb is None:
                    eb = {
                        "status_code": status,
                        "error": err_msg,
                        "count": 0,
                        "schema_node": SchemaNode(),
                        "has_json": False,
                    }
                    error_buckets[err_key] = eb
                eb["count"] += 1
                if ok_resp:
                    eb["has_json"] = True
                    eb["schema_node"].observe(parsed_resp)

        parameters: List[Dict[str, Any]] = []
        for k in sorted(query_acc.keys()):
            parameters.append(query_acc[k].summarize(k, sample_count))
        for k in sorted(body_acc.keys()):
            parameters.append(body_acc[k].summarize(k, sample_count))

        error_variants: List[Dict[str, Any]] = []
        for (status, err_msg), eb in sorted(error_buckets.items()):
            variant: Dict[str, Any] = {
                "status_code": status,
                "count": eb["count"],
            }
            if err_msg:
                variant["error"] = err_msg
            if eb["has_json"]:
                variant["response_schema"] = eb["schema_node"].to_dict()
            error_variants.append(variant)

        response_schema_dict = success_schema.to_dict() if success_schema.seen_count > 0 else {}

        endpoint_summary: Dict[str, Any] = {
            "endpoint_key": endpoint_key,
            "methods": methods,
            "stacks": stacks,
            "hosts": hosts,
            "normalized_path": norm_path,
            "sample_count": sample_count,
            "estimated_total_requests": estimated_total_requests,
            "success_sample_count": success_count,
            "observed_pages": pages,
            "sample_urls": sample_urls,
            "parameters": parameters,
            "response_schema": response_schema_dict,
            "error_variants": error_variants,
        }
        if sub_app_id:
            endpoint_summary["sub_app_id"] = sub_app_id
        if sub_app_name:
            endpoint_summary["sub_app_name"] = sub_app_name
        if "protobuf" in payload_encodings:
            endpoint_summary["payload_encoding"] = "protobuf"
        app_entry["endpoints"].append(endpoint_summary)

        # Build MCP-friendly draft tool definition
        input_properties: Dict[str, Any] = {}
        input_required: List[str] = []
        for p in parameters:
            if "constant_value" in p:
                continue
            prop_type = p["types"][0] if len(p["types"]) == 1 else "string"
            prop_def: Dict[str, Any] = {
                "type": prop_type,
                "in": p["in"],
            }
            if "enum_candidates" in p:
                prop_def["enum"] = p["enum_candidates"]
            if p.get("pagination_candidate"):
                prop_def["pagination"] = True
            input_properties[p["name"]] = prop_def
            if p["required"]:
                input_required.append(p["name"])

        primary_method = methods[0] if methods else "GET"
        draft_tool: Dict[str, Any] = {
            "name": _slugify_tool_name(pkg, primary_method, norm_path, sub_app_id=sub_app_id),
            "endpoint_key": endpoint_key,
            "method": primary_method,
            "stack": stacks[0] if stacks else "unknown",
            "input_schema": {
                "type": "object",
                "properties": input_properties,
                "required": input_required,
            },
            "output_schema": response_schema_dict,
            "observed_pages": pages,
        }
        if sub_app_id:
            draft_tool["sub_app_id"] = sub_app_id
        if sub_app_name:
            draft_tool["sub_app_name"] = sub_app_name
        if "protobuf" in payload_encodings:
            draft_tool["payload_encoding"] = "protobuf"
        if len(processes) == 1 and ":" in processes[0]:
            draft_tool["target_process"] = processes[0]
        pag_hint = _infer_draft_pagination_hint(parameters, response_schema_dict)
        if pag_hint is not None:
            draft_tool["pagination"] = pag_hint
        app_entry["draft_tools"].append(draft_tool)
        app_entry["endpoint_count"] = len(app_entry["endpoints"])

    return {
        "schema_version": "aha.contract.draft.v1",
        "total_records_processed": total_records,
        "app_count": len(apps_output),
        "apps": list(apps_output.values()),
    }


def load_ndjson_paths(paths: Iterable[Path]) -> Tuple[List[Dict[str, Any]], int]:
    """Loads records from .jsonl files or directories containing .jsonl files."""
    files: List[Path] = []
    for p in paths:
        if p.is_dir():
            files.extend(sorted(p.rglob("*.jsonl")))
        elif p.is_file():
            files.append(p)

    records: List[Dict[str, Any]] = []
    malformed_lines = 0
    for fpath in files:
        with fpath.open("r", encoding="utf-8") as fh:
            for line in fh:
                stripped = line.strip()
                if not stripped:
                    continue
                try:
                    obj = json.loads(stripped)
                    if isinstance(obj, dict):
                        records.append(obj)
                    else:
                        malformed_lines += 1
                except ValueError:
                    malformed_lines += 1
    return records, malformed_lines


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="AHA Distiller — Distill AHA NDJSON (.jsonl) raw traffic captures into declarative protocol contract drafts."
    )
    parser.add_argument(
        "inputs",
        nargs="+",
        type=Path,
        help="One or more .jsonl files or directories containing .jsonl capture shards.",
    )
    parser.add_argument(
        "-o", "--output",
        type=Path,
        default=None,
        help="Optional output JSON file path (prints to stdout when omitted).",
    )
    parser.add_argument(
        "--sub-app",
        default=None,
        help="Optional sub_app_id filter (for mini-app / sub-app container captures).",
    )
    parser.add_argument(
        "--compact",
        action="store_true",
        help="Emit compact single-line JSON instead of indented JSON.",
    )
    args = parser.parse_args(argv)

    records, malformed = load_ndjson_paths(args.inputs)
    result = distill_records(records, sub_app_filter=args.sub_app)
    result["malformed_lines_skipped"] = malformed

    text = json.dumps(
        result,
        ensure_ascii=False,
        indent=None if args.compact else 2,
    )
    if args.output is not None:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(text + "\n", encoding="utf-8")
    else:
        print(text)
    return 0


if __name__ == "__main__":
    sys.exit(main())
