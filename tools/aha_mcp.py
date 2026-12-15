#!/usr/bin/env python3
"""AHA MCP — Standard MCP (Model Context Protocol) JSON-RPC 2.0 stdio server for AHA.

Zero external dependencies (Python 3 standard library only). Supports both newline-delimited
JSON-RPC and ``Content-Length`` framed stdio transports, and dynamically exposes:
  1. ``aha_*`` module control & contract management meta-tools;
  2. Every settled per-app protocol tool discovered in module/ADB contract directories.
"""

from __future__ import annotations

import json
import os
import sys
from pathlib import Path
from typing import Any, BinaryIO, Dict, List, Optional, Tuple

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import aha_cli  # noqa: E402

SERVER_NAME = "aha-mcp"
SERVER_VERSION = "0.2.0"
DEFAULT_PROTOCOL_VERSION = "2024-11-05"

META_TOOLS: List[Dict[str, Any]] = [
    {
        "name": "aha_status",
        "description": "Query AHA Runtime module status, Zygisk runtime, scoped processes, and live AHA Bridge readiness.",
        "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
    },
    {
        "name": "aha_scope_manage",
        "description": "List, add, or remove scoped target packages in scope.conf and optionally restart affected apps.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "action": {"type": "string", "enum": ["list", "add", "remove"]},
                "package": {"type": "string", "description": "Android package name (required for add/remove)"},
                "restart": {"type": "boolean", "description": "Force-stop package after updating scope", "default": False},
            },
            "required": ["action"],
        },
    },
    {
        "name": "aha_captures_inspect",
        "description": "List per-app NDJSON capture statistics or read recent captured records for a target package.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "package": {"type": "string", "description": "If omitted, lists capture summary for all scoped apps"},
                "limit": {"type": "integer", "description": "Number of recent records to tail (1..50)", "default": 20},
            },
        },
    },
    {
        "name": "aha_distill_app",
        "description": "Run deterministic NDJSON contract distillation (AHA Distiller) on a target package's captured traffic (with optional sub_app_id mini-app filter and automatic Protobuf decoding).",
        "inputSchema": {
            "type": "object",
            "properties": {
                "package": {"type": "string", "description": "Target Android package name"},
                "sub_app_id": {"type": "string", "description": "Optional sub_app_id filter for mini-app isolation"},
                "install": {"type": "boolean", "description": "Install draft JSON into /data/adb/aha/tools", "default": False},
                "sync_settled": {"type": "boolean", "description": "Sync settled_endpoints.txt after install", "default": False},
            },
            "required": ["package"],
        },
    },
    {
        "name": "aha_import_capture",
        "description": "Import external HAR, mitm-jsonl, or NDJSON HTTP traffic into AHA's capture directory, optionally merging safe auth headers/cookies/query params into auth_snapshot.json and running AHA Distiller.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "input_path": {"type": "string", "description": "Path to external .har, .jsonl, or .json traffic capture"},
                "package": {"type": "string", "description": "Target Android package name"},
                "sub_app_id": {"type": "string", "description": "Optional sub_app_id for mini-app isolation"},
                "sub_app_name": {"type": "string", "description": "Optional human-readable sub-app name"},
                "format": {"type": "string", "enum": ["auto", "har", "mitm-jsonl", "ndjson"], "default": "auto"},
                "update_auth_snapshot": {"type": "boolean", "default": False, "description": "Merge auth headers/cookies/query params into auth_snapshot.json"},
                "distill_out": {"type": "string", "description": "Optional output file path for immediate distillation draft"},
            },
            "required": ["input_path", "package"],
        },
    },
    {
        "name": "aha_contract_upsert",
        "description": "Save a refined per-app contract JSON or patch a single tool's response_format/response_projection/description, and automatically sync settled_endpoints.txt + reload live host bridge.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "contract": {"type": "object", "description": "Full contract JSON object to write"},
                "filename": {"type": "string", "description": "Optional filename such as com.coolapk.market.json"},
                "target": {"type": "string", "enum": ["adb", "module", "download"], "default": "adb"},
                "tool_name": {"type": "string", "description": "Patch a single existing tool instead of writing a full file"},
                "response_format": {"type": "object", "description": "Updated response_format object when patching tool_name"},
                "response_projection": {
                    "type": "array",
                    "items": {"type": "string"},
                    "description": "Updated response_projection path list when patching tool_name",
                },
                "pagination": {"type": "object", "description": "Updated pagination spec when patching tool_name"},
                "transport": {"type": "object", "description": "Updated transport spec (keep_alive, max_concurrency, request_delay_ms, retry_on_429)"},
                "description": {"type": "string", "description": "Updated description when patching tool_name"},
                "sync_settled": {"type": "boolean", "default": True},
            },
        },
    },
    {
        "name": "aha_sync_settled",
        "description": "Sync settled endpoints from all contracts into each app's settled_endpoints.txt and notify live host bridges to reload immediately.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "package": {"type": "string", "description": "Optional single package name to sync"},
            },
        },
    },
    {
        "name": "aha_capture_mode",
        "description": "Get or toggle an app's capture mode (full | auth_only | errors_only) and immediately hot-reload its running HostBridgeServer without restarting the app. Use auth_only for settled daily-use apps to achieve near-zero background/foreground CPU and disk overhead while keeping auth_snapshot.json fresh.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "package": {"type": "string", "description": "Target Android package name"},
                "mode": {"type": "string", "enum": ["get", "full", "auth_only", "errors_only"], "default": "get"},
            },
            "required": ["package"],
        },
    },
    {
        "name": "aha_capture_policy",
        "description": "Inspect or update per-app capture policy (dedup_mode, upgrade_on_new_params, allow_protobuf, include/exclude/allow_binary rules) and manage the monotonic cross-restart captured endpoint dedup index (list, reset single/all, lock).",
        "inputSchema": {
            "type": "object",
            "properties": {
                "package": {"type": "string", "description": "Target Android package name"},
                "action": {
                    "type": "string",
                    "enum": ["show", "set", "include", "exclude", "allow_binary", "remove_rule", "clear_rules", "index_list", "index_reset", "index_lock"],
                    "default": "show",
                },
                "mode": {"type": "string", "enum": ["full", "auth_only", "errors_only"], "description": "Optional capture mode for action='set'"},
                "dedup_mode": {"type": "string", "enum": ["once_complete", "off"], "description": "Optional dedup_mode for action='set'"},
                "upgrade_on_new_params": {"type": "boolean", "description": "Optional upgrade_on_new_params for action='set'"},
                "allow_protobuf": {"type": "boolean", "description": "Optional allow_protobuf toggle for action='set'"},
                "pattern": {"type": "string", "description": "Host/endpoint rule pattern for include/exclude/allow_binary/remove_rule"},
                "endpoint_key": {"type": "string", "description": "Endpoint key ('METHOD host/path') for index_reset/index_lock"},
            },
            "required": ["package"],
        },
    },
    {
        "name": "aha_auth_status",
        "description": "Inspect passive auth_snapshot.json freshness, captured hosts, app version metadata, and alignment with the installed APK.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "package": {"type": "string", "description": "Optional single package name; omit to inspect all scoped/contracted apps"},
            },
        },
    },
    {
        "name": "aha_headless_control",
        "description": "Wake a target app's main process headlessly (zero UI, ContentProvider/broadcast + tempwhitelist) or force-stop it cleanly.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "action": {"type": "string", "enum": ["wake", "stop"]},
                "package": {"type": "string", "description": "Target Android package name"},
                "wait_sec": {"type": "integer", "description": "Max seconds to wait for HostBridgeServer on wake (1..15)", "default": 5},
            },
            "required": ["action", "package"],
        },
    },
    {
        "name": "aha_probe_pagination",
        "description": "Empirically benchmark pagination strategies (page_parallel vs cursor_sequential vs paced) against a live tool endpoint, detect duplicate pages or 429 limits, and optionally apply the verified pagination & transport config to the contract JSON.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "tool_name": {"type": "string", "description": "Settled tool name to probe"},
                "params": {"type": "object", "default": {}, "description": "Baseline request parameters for page 1"},
                "sample_pages": {"type": "integer", "minimum": 2, "maximum": 5, "default": 3},
                "max_concurrency": {"type": "integer", "minimum": 1, "maximum": 12, "default": 6},
                "mode": {"type": "string", "enum": ["auto", "snapshot", "bridge"], "default": "auto"},
                "apply": {"type": "boolean", "default": False, "description": "Persist verified pagination & transport into contract JSON"},
                "disable": {"type": "boolean", "default": False, "description": "Explicitly mark tool as non-paginated (strategy='none')"},
            },
            "required": ["tool_name"],
        },
    },
    {
        "name": "aha_response_samples",
        "description": "List, inspect (with JSON schema tree and formatting diagnostics), offline dry-run test new response_format/response_projection rules (optionally applying them to the contract), or clear locally retained tool call response samples without re-issuing live network requests.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "action": {
                    "type": "string",
                    "enum": ["list", "inspect", "test_format", "clear"],
                    "description": "Operation to perform on the local response sample pool",
                },
                "tool_name": {"type": "string", "description": "Tool name (for list filter, inspect, test_format, or clear)"},
                "sample_id": {"type": "string", "description": "Optional specific sample_id for inspect or test_format"},
                "package": {"type": "string", "description": "Optional Android package filter for list or clear"},
                "limit": {"type": "integer", "minimum": 1, "maximum": 200, "default": 20, "description": "Max entries for action='list'"},
                "section": {
                    "type": "string",
                    "enum": ["summary", "schema", "raw", "formatted", "diff"],
                    "default": "summary",
                    "description": "View section for action='inspect'",
                },
                "max_chars": {"type": "integer", "default": 16000, "description": "Max characters for raw/preview output in action='inspect'"},
                "response_format": {"type": "object", "description": "Candidate response_format object for action='test_format'"},
                "response_projection": {
                    "type": "array",
                    "items": {"type": "string"},
                    "description": "Candidate response_projection path list for action='test_format'",
                },
                "format": {
                    "type": "string",
                    "enum": ["auto", "projected", "markdown"],
                    "default": "auto",
                    "description": "Optional output mode override for action='test_format'",
                },
                "apply": {"type": "boolean", "default": False, "description": "Persist tested rules into contract JSON in action='test_format'"},
                "description": {"type": "string", "description": "Optional updated tool description when apply=True"},
                "sync_settled": {"type": "boolean", "default": True, "description": "Sync settled_endpoints.txt when apply=True"},
                "all": {"type": "boolean", "default": False, "description": "Clear all retained samples when action='clear'"},
            },
            "required": ["action"],
        },
    },
    {
        "name": "aha_call_tool",
        "description": "Invoke any settled AHA app tool by name (snapshot-first with automatic headless AHA Bridge fallback) and declarative response formatting.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "tool_name": {"type": "string"},
                "params": {"type": "object", "default": {}},
                "mode": {"type": "string", "enum": ["auto", "snapshot", "replay", "bridge", "headless"], "default": "auto"},
                "process": {"type": "string", "description": "Optional target Android process or wildcard pattern (e.g. :appbrand* or pkg:appbrand1)"},
                "keep_alive": {"type": "boolean", "description": "Keep headless process alive after call if woken", "default": False},
                "pages": {"type": "integer", "minimum": 1, "maximum": 20, "default": 1, "description": "Number of pages to fetch (1..20)"},
                "concurrency": {"type": "integer", "minimum": 0, "maximum": 12, "default": 0, "description": "Parallel workers for page_parallel (0=auto, max 12)"},
                "pagination_strategy": {"type": "string", "enum": ["auto", "page_parallel", "cursor_sequential"], "default": "auto"},
                "format": {"type": "string", "enum": ["auto", "projected", "markdown", "raw"], "default": "auto"},
                "max_items": {"type": "integer"},
                "save_sample": {"type": "boolean", "description": "Override whether to retain raw response sample locally"},
            },
            "required": ["tool_name"],
        },
    },
]


class AhaMcpServer:
    def __init__(self, cfg: Optional[Dict[str, str]] = None) -> None:
        self.cfg = cfg

    def _effective_cfg(self) -> Dict[str, str]:
        return self.cfg if self.cfg is not None else aha_cli.get_config()

    def build_tools_list(self) -> List[Dict[str, Any]]:
        tools: List[Dict[str, Any]] = list(META_TOOLS)
        dynamic = aha_cli.load_all_tools(cfg=self._effective_cfg())
        for entry in dynamic:
            contract = entry["contract"]
            raw_schema = contract.get("input_schema") if isinstance(contract.get("input_schema"), dict) else {}
            props = dict(raw_schema.get("properties", {})) if isinstance(raw_schema.get("properties"), dict) else {}
            # Allow callers to override formatting per call without mutating the contract
            props.setdefault(
                "_format",
                {
                    "type": "string",
                    "enum": ["auto", "projected", "markdown", "raw"],
                    "description": "Optional response formatting override",
                },
            )
            props.setdefault(
                "_max_items",
                {
                    "type": "integer",
                    "description": "Optional max item count override for list responses",
                },
            )
            props.setdefault(
                "_mode",
                {
                    "type": "string",
                    "enum": ["auto", "snapshot", "bridge", "headless"],
                    "description": "Optional execution mode override (default: auto snapshot-first)",
                },
            )
            props.setdefault(
                "_keep_alive",
                {
                    "type": "boolean",
                    "description": "Keep a freshly woken headless process running after this call",
                },
            )
            props.setdefault(
                "_pages",
                {
                    "type": "integer",
                    "minimum": 1,
                    "maximum": 20,
                    "description": "Fetch up to N pages automatically (default 1, max 20)",
                },
            )
            props.setdefault(
                "_concurrency",
                {
                    "type": "integer",
                    "minimum": 1,
                    "maximum": 12,
                    "description": "Parallel workers for page-number pagination (1..12)",
                },
            )
            props.setdefault(
                "_pagination_strategy",
                {
                    "type": "string",
                    "enum": ["auto", "page_parallel", "cursor_sequential"],
                    "description": "Optional pagination strategy override",
                },
            )
            props.setdefault(
                "_process",
                {
                    "type": "string",
                    "description": "Optional target process name or pattern override for multi-process bridge routing",
                },
            )
            schema: Dict[str, Any] = {"type": "object", "properties": props}
            if isinstance(raw_schema.get("required"), list):
                schema["required"] = list(raw_schema["required"])

            desc = str(contract.get("description") or "").strip()
            ep = str(contract.get("endpoint_key") or "").strip()
            pkg = entry["package_name"]
            sub_id = str(entry.get("sub_app_id") or "").strip()
            scope_tag = f"{pkg}/{sub_id}" if sub_id else pkg
            full_desc = desc if desc else f"Invoke {ep or entry['name']} ({scope_tag})"
            if scope_tag and scope_tag not in full_desc:
                full_desc = f"[{scope_tag}] {full_desc}"

            tools.append({
                "name": entry["name"],
                "description": full_desc,
                "inputSchema": schema,
            })
        return tools

    def call_tool(self, name: str, arguments: Dict[str, Any]) -> Tuple[bool, Any]:
        cfg = self._effective_cfg()
        args = arguments if isinstance(arguments, dict) else {}

        if name == "aha_status":
            st = aha_cli.run_webui(["status"], cfg)
            bridges = []
            seen = set()
            for proc in st.get("processes", []):
                pkg = proc.get("package", "")
                if pkg and pkg not in seen:
                    seen.add(pkg)
                    bridges.append(aha_cli.ping_bridge(pkg, cfg))
            st["bridges"] = bridges
            return bool(st.get("ok")), st

        if name == "aha_scope_manage":
            action = str(args.get("action") or "list")
            pkg = str(args.get("package") or "")
            if action == "list":
                res = aha_cli.run_webui(["scope-get"], cfg)
                return bool(res.get("ok")), res
            if action not in ("add", "remove") or not pkg:
                return False, {"ok": False, "error": "package is required for add/remove"}
            res = aha_cli.run_webui([f"scope-{action}", pkg], cfg)
            if res.get("ok") and args.get("restart"):
                res["restart"] = aha_cli.run_webui(["restart", pkg], cfg)
            return bool(res.get("ok")), res

        if name == "aha_captures_inspect":
            pkg = str(args.get("package") or "")
            if not pkg:
                res = aha_cli.run_webui(["captures"], cfg)
                return bool(res.get("ok")), res
            limit = int(args.get("limit") or 20)
            res = aha_cli.run_webui(["capture-tail", pkg, str(limit)], cfg)
            return bool(res.get("ok")), res

        if name == "aha_distill_app":
            pkg = str(args.get("package") or "")
            res = aha_cli.distill_package(
                pkg,
                install=bool(args.get("install", False)),
                do_sync_settled=bool(args.get("sync_settled", False)),
                sub_app=args.get("sub_app_id"),
                cfg=cfg,
            )
            return bool(res.get("ok")), res

        if name == "aha_import_capture":
            res = aha_cli.import_capture_file(
                str(args.get("input_path") or ""),
                str(args.get("package") or ""),
                sub_app_id=str(args.get("sub_app_id") or ""),
                sub_app_name=str(args.get("sub_app_name") or ""),
                fmt=str(args.get("format") or "auto"),
                update_auth_snapshot=bool(args.get("update_auth_snapshot", False)),
                distill_out=args.get("distill_out"),
                cfg=cfg,
            )
            return bool(res.get("ok")), res

        if name == "aha_contract_upsert":
            do_sync = bool(args.get("sync_settled", True))
            if args.get("tool_name"):
                res = aha_cli.refine_tool_format(
                    str(args["tool_name"]),
                    response_format=args.get("response_format"),
                    response_projection=args.get("response_projection"),
                    description=args.get("description"),
                    pagination=args.get("pagination"),
                    transport=args.get("transport"),
                    do_sync_settled=do_sync,
                    cfg=cfg,
                )
                return bool(res.get("ok")), res
            if isinstance(args.get("contract"), dict):
                res = aha_cli.put_contract(
                    args["contract"],
                    filename=args.get("filename"),
                    target=str(args.get("target") or "adb"),
                    do_sync_settled=do_sync,
                    cfg=cfg,
                )
                return bool(res.get("ok")), res
            return False, {"ok": False, "error": "Provide either contract object or tool_name"}

        if name == "aha_sync_settled":
            res = aha_cli.sync_settled_endpoints(target_pkg=args.get("package"), cfg=cfg)
            return bool(res.get("ok")), res

        if name == "aha_capture_mode":
            res = aha_cli.set_or_get_capture_mode(
                str(args.get("package") or ""),
                mode=str(args.get("mode") or "get"),
                cfg=cfg,
            )
            return bool(res.get("ok")), res

        if name == "aha_capture_policy":
            pkg = str(args.get("package") or "")
            act = str(args.get("action") or "show").strip().lower()
            if act == "index_list":
                res = aha_cli.manage_capture_index(pkg, action="list", cfg=cfg)
            elif act == "index_reset":
                res = aha_cli.manage_capture_index(
                    pkg, action="reset", endpoint_key=args.get("endpoint_key"), cfg=cfg
                )
            elif act == "index_lock":
                res = aha_cli.manage_capture_index(
                    pkg, action="lock", endpoint_key=args.get("endpoint_key"), cfg=cfg
                )
            else:
                res = aha_cli.manage_capture_policy(
                    pkg,
                    action=act,
                    mode=args.get("mode"),
                    dedup_mode=args.get("dedup_mode"),
                    upgrade_on_new_params=args.get("upgrade_on_new_params"),
                    allow_protobuf=args.get("allow_protobuf"),
                    pattern=args.get("pattern"),
                    cfg=cfg,
                )
            return bool(res.get("ok")), res

        if name == "aha_auth_status":
            res = aha_cli.get_auth_status(target_pkg=args.get("package"), cfg=cfg)
            return bool(res.get("ok")), res

        if name == "aha_headless_control":
            action = str(args.get("action") or "").strip().lower()
            pkg = str(args.get("package") or "").strip()
            if action == "wake":
                wait_sec = int(args.get("wait_sec") or 5)
                res = aha_cli.wake_headless(pkg, wait_sec=wait_sec, cfg=cfg)
                return bool(res.get("ok")), res
            if action == "stop":
                res = aha_cli.stop_headless(pkg, cfg=cfg)
                return bool(res.get("ok")), res
            return False, {"ok": False, "error": f"Unsupported headless action: {action}"}

        if name == "aha_probe_pagination":
            res = aha_cli.probe_tool_pagination(
                str(args.get("tool_name") or ""),
                params=args.get("params") if isinstance(args.get("params"), dict) else {},
                sample_pages=int(args.get("sample_pages") or 3),
                max_concurrency=int(args.get("max_concurrency") or 6),
                mode=str(args.get("mode") or "auto"),
                apply=bool(args.get("apply", False)),
                disable=bool(args.get("disable", False)),
                cfg=cfg,
            )
            return bool(res.get("ok")), res

        if name == "aha_response_samples":
            action = str(args.get("action") or "").strip().lower()
            if action == "list":
                res = aha_cli.list_response_samples(
                    tool_name=args.get("tool_name"),
                    package_name=args.get("package"),
                    limit=int(args.get("limit") or 20),
                    cfg=cfg,
                )
                return bool(res.get("ok")), res
            if action == "inspect":
                target = str(args.get("tool_name") or args.get("sample_id") or "").strip()
                if not target:
                    return False, {"ok": False, "error": "Provide tool_name or sample_id for action='inspect'"}
                res = aha_cli.show_response_sample(
                    target,
                    sample_id=args.get("sample_id") if args.get("tool_name") else None,
                    section=str(args.get("section") or "summary"),
                    max_chars=int(args.get("max_chars") or 16000),
                    cfg=cfg,
                )
                return bool(res.get("ok")), res
            if action == "test_format":
                target = str(args.get("tool_name") or args.get("sample_id") or "").strip()
                if not target:
                    return False, {"ok": False, "error": "Provide tool_name or sample_id for action='test_format'"}
                res = aha_cli.test_response_sample_format(
                    target,
                    sample_id=args.get("sample_id") if args.get("tool_name") else None,
                    response_format=args.get("response_format"),
                    response_projection=args.get("response_projection"),
                    format_mode=str(args.get("format") or "auto"),
                    apply=bool(args.get("apply", False)),
                    description=args.get("description"),
                    do_sync_settled=bool(args.get("sync_settled", True)),
                    cfg=cfg,
                )
                return bool(res.get("ok")), res
            if action == "clear":
                res = aha_cli.clear_response_samples(
                    tool_name=args.get("tool_name"),
                    package_name=args.get("package"),
                    clear_all=bool(args.get("all", False)),
                    cfg=cfg,
                )
                return bool(res.get("ok")), res
            return False, {"ok": False, "error": f"Unsupported response_samples action: {action}"}

        if name == "aha_call_tool":
            res = aha_cli.call_tool(
                str(args.get("tool_name") or ""),
                params=args.get("params") if isinstance(args.get("params"), dict) else {},
                mode=str(args.get("mode") or "auto"),
                format_mode=str(args.get("format") or "auto"),
                max_items=args.get("max_items"),
                keep_alive=bool(args.get("keep_alive", False)),
                pages=int(args.get("pages") or 1),
                concurrency=int(args.get("concurrency") or 0),
                pagination_strategy=str(args.get("pagination_strategy") or "auto"),
                process=args.get("process"),
                cfg=cfg,
                _save_sample=args.get("save_sample"),
            )
            return bool(res.get("ok")), res

        # Dynamic app protocol tool
        call_params = dict(args)
        fmt_override = str(call_params.pop("_format", "auto") or "auto")
        max_items_override = call_params.pop("_max_items", None)
        mode_override = str(call_params.pop("_mode", "auto") or "auto")
        process_override = call_params.pop("_process", None)
        keep_alive_override = bool(call_params.pop("_keep_alive", False))
        pages_override = int(call_params.pop("_pages", 1) or 1)
        conc_override = int(call_params.pop("_concurrency", 0) or 0)
        pag_strat_override = str(call_params.pop("_pagination_strategy", "auto") or "auto")
        res = aha_cli.call_tool(
            name,
            params=call_params,
            mode=mode_override,
            format_mode=fmt_override,
            max_items=int(max_items_override) if max_items_override is not None else None,
            keep_alive=keep_alive_override,
            pages=pages_override,
            concurrency=conc_override,
            pagination_strategy=pag_strat_override,
            process=str(process_override) if process_override else None,
            cfg=cfg,
        )
        return bool(res.get("ok")), res

    def handle_message(self, msg: Dict[str, Any]) -> Optional[Dict[str, Any]]:
        method = msg.get("method")
        req_id = msg.get("id")
        params = msg.get("params") if isinstance(msg.get("params"), dict) else {}

        # Notifications have no id and require no response
        if req_id is None and method and method.startswith("notifications/"):
            return None

        if method == "initialize":
            proto_ver = str(params.get("protocolVersion") or DEFAULT_PROTOCOL_VERSION)
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {
                    "protocolVersion": proto_ver,
                    "capabilities": {"tools": {"listChanged": True}},
                    "serverInfo": {"name": SERVER_NAME, "version": SERVER_VERSION},
                },
            }

        if method == "ping":
            return {"jsonrpc": "2.0", "id": req_id, "result": {}}

        if method == "tools/list":
            return {"jsonrpc": "2.0", "id": req_id, "result": {"tools": self.build_tools_list()}}

        if method == "tools/call":
            tool_name = str(params.get("name") or "")
            tool_args = params.get("arguments") if isinstance(params.get("arguments"), dict) else {}
            try:
                ok, payload = self.call_tool(tool_name, tool_args)
                if (
                    tool_name != "aha_response_samples"
                    and isinstance(payload, dict)
                    and payload.get("format", {}).get("mode") == "markdown"
                ):
                    text = payload["format"].get("text", "")
                    pag = payload.get("pagination")
                    if isinstance(pag, dict) and pag.get("pages_fetched", 0) > 1:
                        text = (
                            f"{text}\n\n---\n"
                            f"[pages_fetched={pag.get('pages_fetched')}/{pag.get('pages_requested')}, "
                            f"unique_items={pag.get('unique_items')}, "
                            f"strategy={pag.get('strategy')}, "
                            f"elapsed_ms={pag.get('elapsed_ms')}]"
                        )
                else:
                    text = json.dumps(payload, ensure_ascii=False, indent=2)
                return {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {
                        "content": [{"type": "text", "text": text}],
                        "isError": not ok,
                    },
                }
            except Exception as exc:
                return {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {
                        "content": [{"type": "text", "text": json.dumps({"ok": False, "error": str(exc)}, ensure_ascii=False)}],
                        "isError": True,
                    },
                }

        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "error": {"code": -32601, "message": f"Method not found: {method}"},
        }


def read_mcp_message(stream: BinaryIO) -> Tuple[Optional[Dict[str, Any]], str]:
    """Reads either a Content-Length framed message or a newline-delimited JSON-RPC message."""
    while True:
        first = stream.readline()
        if not first:
            return None, "jsonl"
        stripped = first.strip()
        if not stripped:
            continue
        if stripped.startswith(b"{"):
            return json.loads(stripped.decode("utf-8")), "jsonl"

        # Content-Length header framing
        headers: Dict[str, str] = {}
        line = first
        while line and line.strip():
            decoded = line.decode("ascii", errors="replace")
            if ":" in decoded:
                k, v = decoded.split(":", 1)
                headers[k.strip().lower()] = v.strip()
            line = stream.readline()
        length = int(headers.get("content-length", "0"))
        if length <= 0:
            return None, "lsp"
        body = stream.read(length)
        return json.loads(body.decode("utf-8")), "lsp"


def write_mcp_message(stream: BinaryIO, payload: Dict[str, Any], framing: str) -> None:
    encoded = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    if framing == "lsp":
        header = f"Content-Length: {len(encoded)}\r\n\r\n".encode("ascii")
        stream.write(header + encoded)
    else:
        stream.write(encoded + b"\n")
    stream.flush()


def serve_stdio(
    in_stream: Optional[BinaryIO] = None,
    out_stream: Optional[BinaryIO] = None,
    cfg: Optional[Dict[str, str]] = None,
) -> int:
    reader = in_stream or sys.stdin.buffer
    writer = out_stream or sys.stdout.buffer
    server = AhaMcpServer(cfg=cfg)
    while True:
        try:
            msg, framing = read_mcp_message(reader)
        except Exception:
            break
        if msg is None:
            break
        resp = server.handle_message(msg)
        if resp is not None:
            write_mcp_message(writer, resp, framing)
    return 0


if __name__ == "__main__":
    raise SystemExit(serve_stdio())
