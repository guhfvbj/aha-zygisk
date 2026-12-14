#!/usr/bin/env python3
"""Unified CLI for ProtoHub Zygisk — module management, distillation, contract refinement,
settled-endpoint synchronization, and live host-bridge / replay tool execution.

Zero external dependencies (Python 3 standard library only). Every subcommand supports
``--json`` for clean machine consumption by external agents.
"""

from __future__ import annotations

import argparse
import base64
import gzip
import json
import os
import re
import socket
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
import zlib
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import distill_ndjson  # noqa: E402
import response_formatter  # noqa: E402

DEFAULT_MOD_ID = "protohub_zygisk"
DEFAULT_ACTIVE_DIR = os.environ.get("PROTOHUB_ACTIVE_DIR", f"/data/adb/modules/{DEFAULT_MOD_ID}")
DEFAULT_WEBUI_SH = os.environ.get("PROTOHUB_WEBUI_SH", f"{DEFAULT_ACTIVE_DIR}/webui.sh")
DEFAULT_SDCARD_ROOT = os.environ.get("PROTOHUB_SDCARD_ROOT", "/sdcard")
DEFAULT_DATA_ROOT = os.environ.get("PROTOHUB_DATA_ROOT", "/data/data")
DEFAULT_PROC1_DATA_ROOT = os.environ.get("PROTOHUB_PROC1_DATA_ROOT", "/proc/1/root/data/user/0")
DEFAULT_TOOLS_DIR = os.environ.get("PROTOHUB_TOOLS_DIR", f"{DEFAULT_ACTIVE_DIR}/tools")
DEFAULT_SDCARD_TOOLS_DIR = os.environ.get(
    "PROTOHUB_SDCARD_TOOLS_DIR", f"{DEFAULT_SDCARD_ROOT}/Download/ProtoHubTools"
)

_PKG_RE = re.compile(r"^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$")
_PATH_PARAM_RE = re.compile(r"\{([a-zA-Z0-9_]+)\}")
_ENDPOINT_LINE_RE = re.compile(r"^[A-Z*]+\s+\S+$")


def get_config() -> Dict[str, str]:
    active_dir = os.environ.get("PROTOHUB_ACTIVE_DIR")
    if not active_dir:
        proc1_mod = f"/proc/1/root/data/adb/modules/{DEFAULT_MOD_ID}"
        if os.path.isdir(DEFAULT_ACTIVE_DIR):
            active_dir = DEFAULT_ACTIVE_DIR
        elif os.path.isdir(proc1_mod):
            active_dir = proc1_mod
        else:
            active_dir = DEFAULT_ACTIVE_DIR
    sdcard_root = os.environ.get("PROTOHUB_SDCARD_ROOT", DEFAULT_SDCARD_ROOT)
    modules_root = os.environ.get("PROTOHUB_MODULES_ROOT")
    if not modules_root:
        modules_root = str(Path(active_dir).parent)
    return {
        "active_dir": active_dir,
        "modules_root": modules_root,
        "webui_sh": os.environ.get("PROTOHUB_WEBUI_SH", f"{active_dir}/webui.sh"),
        "sdcard_root": sdcard_root,
        "data_root": os.environ.get("PROTOHUB_DATA_ROOT", DEFAULT_DATA_ROOT),
        "proc1_data_root": os.environ.get("PROTOHUB_PROC1_DATA_ROOT", DEFAULT_PROC1_DATA_ROOT),
        "tools_dir": os.environ.get("PROTOHUB_TOOLS_DIR", f"{active_dir}/tools"),
        "sdcard_tools_dir": os.environ.get(
            "PROTOHUB_SDCARD_TOOLS_DIR", f"{sdcard_root}/Download/ProtoHubTools"
        ),
    }


def is_valid_package(pkg: str) -> bool:
    return bool(pkg and len(pkg) <= 255 and _PKG_RE.match(pkg))


# ---------------- Root Backend (webui.sh) Invocation ----------------


def run_webui(args: Sequence[str], cfg: Optional[Dict[str, str]] = None) -> Dict[str, Any]:
    conf = cfg or get_config()
    webui_sh = conf["webui_sh"]
    if not os.path.isfile(webui_sh):
        raise RuntimeError(f"webui.sh not found at {webui_sh}")

    env = os.environ.copy()
    env["PROTOHUB_RAW_JSON"] = "1"
    env.setdefault("PROTOHUB_ACTIVE_DIR", conf["active_dir"])
    env.setdefault("PROTOHUB_MODULES_ROOT", conf.get("modules_root", str(Path(conf["active_dir"]).parent)))
    env.setdefault("PROTOHUB_SDCARD_ROOT", conf["sdcard_root"])
    env.setdefault("PROTOHUB_TOOLS_DIR", conf["tools_dir"])
    env.setdefault("PROTOHUB_SDCARD_TOOLS_DIR", conf["sdcard_tools_dir"])
    cmd = ["sh", webui_sh] + list(args)
    proc = subprocess.run(cmd, capture_output=True, text=True, env=env, timeout=30)
    raw = (proc.stdout or "").strip()
    if not raw:
        raise RuntimeError(f"webui.sh {' '.join(args)} returned empty output (rc={proc.returncode}, stderr={proc.stderr.strip()})")
    try:
        parsed = json.loads(raw)
    except json.JSONDecodeError:
        # Fallback if a custom wrapper emitted Base64
        decoded = base64.b64decode(raw).decode("utf-8")
        parsed = json.loads(decoded)
    if not isinstance(parsed, dict):
        raise RuntimeError("Unexpected non-object JSON response from webui.sh")
    return parsed


# ---------------- Capture Dir & Bridge Discovery ----------------


def resolve_capture_dirs(pkg: str, cfg: Optional[Dict[str, str]] = None) -> List[Path]:
    conf = cfg or get_config()
    candidates = [
        Path(conf["sdcard_root"]) / "Android" / "data" / pkg / "files" / "protohub_captures",
        Path(conf["data_root"]) / pkg / "files" / "protohub_captures",
        Path(conf["proc1_data_root"]) / pkg / "files" / "protohub_captures",
    ]
    seen = set()
    out: List[Path] = []
    for p in candidates:
        s = str(p)
        if s not in seen:
            seen.add(s)
            out.append(p)
    return out


def find_bridge_endpoint(pkg: str, cfg: Optional[Dict[str, str]] = None) -> Optional[Dict[str, Any]]:
    for d in resolve_capture_dirs(pkg, cfg):
        ep_file = d / ".bridge_endpoint"
        if ep_file.is_file():
            try:
                data = json.loads(ep_file.read_text(encoding="utf-8"))
                if isinstance(data, dict) and data.get("port") and data.get("token"):
                    data = dict(data)
                    data["endpoint_file"] = str(ep_file)
                    return data
            except Exception:
                continue
    return None


def send_bridge_rpc(
    endpoint: Dict[str, Any],
    action: str,
    payload: Optional[Dict[str, Any]] = None,
    timeout_s: float = 15.0,
    connect_timeout_s: Optional[float] = None,
) -> Dict[str, Any]:
    port = int(endpoint["port"])
    token = str(endpoint["token"])
    req_obj: Dict[str, Any] = {"token": token, "action": action}
    if payload:
        req_obj.update(payload)
    line = (json.dumps(req_obj, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")

    conn_timeout = connect_timeout_s if connect_timeout_s is not None else min(1.5, timeout_s)
    with socket.create_connection(("127.0.0.1", port), timeout=conn_timeout) as sock:
        sock.settimeout(timeout_s)
        sock.sendall(line)
        chunks: List[bytes] = []
        while True:
            buf = sock.recv(8192)
            if not buf:
                break
            chunks.append(buf)
            if b"\n" in buf:
                break
    raw = b"".join(chunks).decode("utf-8", errors="replace").strip()
    if not raw:
        raise RuntimeError("Empty response from HostBridgeServer")
    return json.loads(raw.splitlines()[0])


def ping_bridge(pkg: str, cfg: Optional[Dict[str, str]] = None, timeout_s: float = 2.0) -> Dict[str, Any]:
    ep = find_bridge_endpoint(pkg, cfg)
    if not ep:
        return {"package": pkg, "alive": False, "reason": "no_endpoint_file"}
    try:
        resp = send_bridge_rpc(ep, "ping", timeout_s=timeout_s)
        if resp.get("ok"):
            return {
                "package": pkg,
                "alive": True,
                "port": int(ep["port"]),
                "pid": resp.get("pid", ep.get("pid", 0)),
                "clients": resp.get("clients", {}),
                "settled_rules": resp.get("settled_rules", 0),
                "settled_skipped": resp.get("settled_skipped", 0),
                "endpoint_file": ep.get("endpoint_file", ""),
            }
        return {"package": pkg, "alive": False, "reason": resp.get("error", "ping_failed")}
    except Exception as exc:
        return {
            "package": pkg,
            "alive": False,
            "port": int(ep.get("port", 0)),
            "reason": f"{type(exc).__name__}: {exc}",
        }


# ---------------- Tool Contract Registry ----------------


def list_contract_files(cfg: Optional[Dict[str, str]] = None) -> List[Tuple[str, Path]]:
    conf = cfg or get_config()
    found: List[Tuple[str, Path]] = []
    for source, raw_dir in (("module", conf["tools_dir"]), ("download", conf["sdcard_tools_dir"])):
        d = Path(raw_dir)
        if not d.is_dir():
            continue
        for p in sorted(d.glob("*.json")):
            if p.is_file() and not p.is_symlink():
                found.append((source, p))
    return found


def load_all_tools(
    app_filter: Optional[str] = None,
    cfg: Optional[Dict[str, str]] = None,
) -> List[Dict[str, Any]]:
    """Loads flattened tool descriptors from both module and download contract directories."""
    tools: List[Dict[str, Any]] = []
    seen_names: Dict[str, int] = {}

    for source, path in list_contract_files(cfg):
        try:
            doc = json.loads(path.read_text(encoding="utf-8"))
        except Exception:
            continue
        if not isinstance(doc, dict):
            continue

        for pkg, app_name, raw_tools in _iter_doc_apps(doc, path):
            if app_filter and pkg != app_filter:
                continue
            for t in raw_tools:
                if not isinstance(t, dict):
                    continue
                name = str(t.get("name") or t.get("tool_name") or "").strip()
                if not name:
                    continue
                entry = {
                    "name": name,
                    "package_name": pkg,
                    "app_name": app_name,
                    "source": source,
                    "source_path": str(path),
                    "contract": t,
                }
                if name in seen_names:
                    # Later (download) file overrides earlier (module) duplicate cleanly
                    tools[seen_names[name]] = entry
                else:
                    seen_names[name] = len(tools)
                    tools.append(entry)
    return tools


def _iter_doc_apps(doc: Dict[str, Any], path: Path) -> List[Tuple[str, str, List[Dict[str, Any]]]]:
    out: List[Tuple[str, str, List[Dict[str, Any]]]] = []
    if isinstance(doc.get("apps"), list):
        for app in doc["apps"]:
            if not isinstance(app, dict):
                continue
            pkg = str(app.get("package_name") or app.get("package") or path.stem)
            app_name = str(app.get("app_name") or "")
            raw_tools = app.get("tools") if isinstance(app.get("tools"), list) else app.get("draft_tools", [])
            if isinstance(raw_tools, list):
                out.append((pkg, app_name, raw_tools))
        return out

    pkg = str(doc.get("package_name") or doc.get("package") or path.stem)
    app_name = str(doc.get("app_name") or doc.get("appLabel") or "")
    raw_tools = doc.get("tools") if isinstance(doc.get("tools"), list) else doc.get("draft_tools", [])
    if isinstance(raw_tools, list):
        out.append((pkg, app_name, raw_tools))
    return out


def extract_settled_endpoints_by_pkg(
    target_pkg: Optional[str] = None,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, List[str]]:
    by_pkg: Dict[str, List[str]] = {}
    for _src, path in list_contract_files(cfg):
        try:
            doc = json.loads(path.read_text(encoding="utf-8"))
        except Exception:
            continue
        if not isinstance(doc, dict):
            continue

        def collect_from_container(pkg: str, container: Dict[str, Any]) -> None:
            if not is_valid_package(pkg):
                return
            if target_pkg and pkg != target_pkg:
                return
            rules = by_pkg.setdefault(pkg, [])
            for key in ("tools", "draft_tools", "endpoints"):
                items = container.get(key)
                if not isinstance(items, list):
                    continue
                for item in items:
                    if isinstance(item, dict):
                        ek = str(item.get("endpoint_key") or item.get("endpoint") or "").strip()
                        if ek and _ENDPOINT_LINE_RE.match(ek) and ek not in rules:
                            rules.append(ek)
            for key in ("noise_endpoints_excluded", "ignore_endpoints", "settled_endpoints"):
                items = container.get(key)
                if not isinstance(items, list):
                    continue
                for item in items:
                    if isinstance(item, str):
                        ek = item.strip()
                        if ek and _ENDPOINT_LINE_RE.match(ek) and ek not in rules:
                            rules.append(ek)
                    elif isinstance(item, dict):
                        ek = str(item.get("endpoint_key") or "").strip()
                        if ek and _ENDPOINT_LINE_RE.match(ek) and ek not in rules:
                            rules.append(ek)

        if isinstance(doc.get("apps"), list):
            for app in doc["apps"]:
                if isinstance(app, dict):
                    pkg = str(app.get("package_name") or app.get("package") or path.stem)
                    collect_from_container(pkg, app)
        else:
            pkg = str(doc.get("package_name") or doc.get("package") or path.stem)
            collect_from_container(pkg, doc)
    return by_pkg


def sync_settled_endpoints(
    target_pkg: Optional[str] = None,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    conf = cfg or get_config()
    by_pkg = extract_settled_endpoints_by_pkg(target_pkg=target_pkg, cfg=conf)
    synced: List[Dict[str, Any]] = []

    for pkg, rules in sorted(by_pkg.items()):
        cap_dirs = resolve_capture_dirs(pkg, conf)
        # Prefer existing capture directory; otherwise create external dir
        chosen_dir = None
        for d in cap_dirs:
            if d.is_dir():
                chosen_dir = d
                break
        if chosen_dir is None:
            chosen_dir = cap_dirs[0]
            chosen_dir.mkdir(parents=True, exist_ok=True)

        manifest = chosen_dir / "settled_endpoints.txt"
        content = "# Auto-synced by ProtoHub from settled contracts\n# mode=drop\n" + "\n".join(rules) + "\n"
        tmp = chosen_dir / f".settled_endpoints.txt.tmp.{os.getpid()}"
        tmp.write_text(content, encoding="utf-8")
        os.replace(tmp, manifest)

        reloaded_bridge = False
        ep = find_bridge_endpoint(pkg, conf)
        if ep:
            try:
                r = send_bridge_rpc(ep, "reload_settled", timeout_s=2.0)
                reloaded_bridge = bool(r.get("ok"))
            except Exception:
                reloaded_bridge = False

        synced.append({
            "package": pkg,
            "rules": len(rules),
            "path": str(manifest),
            "bridge_reloaded": reloaded_bridge,
        })

    return {"ok": True, "synced": synced}


# ---------------- Tool Execution (Host Bridge + Replay Fallback) ----------------


def _validate_and_build_call(
    tool_entry: Dict[str, Any],
    params: Dict[str, Any],
) -> Dict[str, Any]:
    contract = tool_entry["contract"]
    input_schema = contract.get("input_schema") if isinstance(contract.get("input_schema"), dict) else {}
    props = input_schema.get("properties") if isinstance(input_schema.get("properties"), dict) else {}
    required = input_schema.get("required") if isinstance(input_schema.get("required"), list) else []

    missing = [k for k in required if k not in params or params[k] is None or params[k] == ""]
    if missing:
        raise ValueError(f"Missing required parameter(s): {', '.join(missing)}")

    # Apply defaults for omitted optional parameters
    effective: Dict[str, Any] = {}
    for pname, pspec in props.items():
        if pname in params and params[pname] is not None:
            effective[pname] = params[pname]
        elif isinstance(pspec, dict) and "default" in pspec and pspec["default"] is not None:
            effective[pname] = pspec["default"]
    for k, v in params.items():
        if k not in effective and v is not None:
            effective[k] = v

    method = str(contract.get("method") or "GET").upper()
    stack = str(contract.get("stack") or "okhttp").lower()
    endpoint_key = str(contract.get("endpoint_key") or contract.get("endpoint") or "").strip()

    # Parse host & path from explicit url or endpoint_key ("GET api.example.com/v1/items/{id}")
    raw_url = str(contract.get("url") or "").strip()
    if not raw_url and endpoint_key:
        parts = endpoint_key.split(" ", 1)
        if len(parts) == 2:
            if not contract.get("method"):
                method = parts[0].upper()
            target = parts[1].strip()
            if target.startswith("http://") or target.startswith("https://") or target.startswith("mtop://"):
                raw_url = target
            else:
                raw_url = ("mtop://" if stack == "mtop" else "https://") + target

    query_params: Dict[str, str] = {}
    headers: Dict[str, str] = {}
    body_fields: Dict[str, Any] = {}

    if isinstance(contract.get("default_headers"), dict):
        for hk, hv in contract["default_headers"].items():
            headers[str(hk)] = str(hv)
    if isinstance(contract.get("default_query"), dict):
        for qk, qv in contract["default_query"].items():
            query_params[str(qk)] = str(qv)

    # Substitute {param} placeholders in path first
    used_in_path = set()

    def _replace_path_param(match: re.Match) -> str:
        key = match.group(1)
        if key in effective:
            used_in_path.add(key)
            return urllib.parse.quote(str(effective[key]), safe="")
        return match.group(0)

    final_url = _PATH_PARAM_RE.sub(_replace_path_param, raw_url)

    for pname, val in effective.items():
        if pname in used_in_path:
            continue
        pspec = props.get(pname) if isinstance(props.get(pname), dict) else {}
        loc = str(pspec.get("in") or "").lower()
        if not loc:
            loc = "body" if method in ("POST", "PUT", "PATCH", "MTOP") else "query"
        if loc == "path":
            final_url = final_url.replace("{" + pname + "}", urllib.parse.quote(str(val), safe=""))
        elif loc == "header":
            headers[pname] = str(val)
        elif loc == "body":
            body_fields[pname] = val
        else:
            query_params[pname] = str(val)

    content_type = str(contract.get("content_type") or "application/json; charset=utf-8")
    body_str = ""
    if body_fields:
        if "x-www-form-urlencoded" in content_type.lower():
            body_str = urllib.parse.urlencode({k: str(v) for k, v in body_fields.items()})
        else:
            body_str = json.dumps(body_fields, ensure_ascii=False)

    preferred_client = "MTOP" if stack == "mtop" else "OKHTTP"
    api_name = ""
    api_version = "1.0"
    if stack == "mtop":
        parsed = urllib.parse.urlparse(final_url)
        segs = [s for s in parsed.path.split("/") if s]
        if segs:
            api_name = segs[0]
        if len(segs) >= 2:
            api_version = segs[1]

    return {
        "preferred_client": preferred_client,
        "client_tag": str(contract.get("client_tag") or ""),
        "method": method,
        "url": final_url,
        "headers": headers,
        "query_params": query_params,
        "content_type": content_type,
        "body": body_str,
        "api_name": api_name,
        "api_version": api_version,
        "endpoint_key": endpoint_key,
    }


def _find_latest_captured_headers(
    pkg: str,
    endpoint_key: str,
    target_host: str,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, str]:
    """Finds the most recent captured request headers for replay fallback."""
    shards: List[Path] = []
    for d in resolve_capture_dirs(pkg, cfg):
        if d.is_dir():
            shards.extend(p for p in d.glob("capture-*.jsonl") if p.is_file())
    shards.sort(key=lambda p: (p.stat().st_mtime, p.name), reverse=True)

    host_fallback: Optional[Dict[str, str]] = None
    skip_headers = {"content-length", "host", "connection", "accept-encoding"}

    for shard in shards[:6]:
        try:
            lines = shard.read_text(encoding="utf-8", errors="replace").splitlines()
        except Exception:
            continue
        for line in reversed(lines):
            if not line.strip():
                continue
            try:
                rec = json.loads(line)
            except Exception:
                continue
            hdrs = rec.get("request_headers")
            if not isinstance(hdrs, dict) or not hdrs:
                continue
            cleaned = {str(k): str(v) for k, v in hdrs.items() if str(k).lower() not in skip_headers}
            if endpoint_key and rec.get("endpoint_key") == endpoint_key:
                return cleaned
            if host_fallback is None and target_host and str(rec.get("host", "")).lower() == target_host.lower():
                host_fallback = cleaned
    return host_fallback or {}


def _execute_via_replay(
    pkg: str,
    proto_req: Dict[str, Any],
    timeout_s: float,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    url = proto_req["url"]
    if proto_req.get("query_params"):
        sep = "&" if "?" in url else "?"
        url = url + sep + urllib.parse.urlencode(proto_req["query_params"])
    parsed_url = urllib.parse.urlparse(url)
    captured_headers = _find_latest_captured_headers(
        pkg, proto_req.get("endpoint_key", ""), parsed_url.hostname or "", cfg
    )
    merged_headers = dict(captured_headers)
    merged_headers.update(proto_req.get("headers") or {})
    merged_headers.setdefault("Accept-Encoding", "gzip, deflate")

    data_bytes = proto_req["body"].encode("utf-8") if proto_req.get("body") else None
    if data_bytes is not None and not any(k.lower() == "content-type" for k in merged_headers):
        merged_headers["Content-Type"] = proto_req.get("content_type", "application/json; charset=utf-8")

    req = urllib.request.Request(url, data=data_bytes, headers=merged_headers, method=proto_req["method"])
    try:
        with urllib.request.urlopen(req, timeout=timeout_s) as resp:
            raw_bytes = resp.read()
            resp_headers = {k: v for k, v in resp.headers.items()}
            body_text = _decode_http_bytes(raw_bytes, resp_headers.get("Content-Encoding", ""))
            return {
                "success": 200 <= resp.status < 300,
                "status_code": resp.status,
                "headers": resp_headers,
                "body": body_text,
                "error": "",
                "executed_by": "replay-fallback",
            }
    except urllib.error.HTTPError as he:
        raw_bytes = he.read() if he.fp else b""
        resp_headers = dict(he.headers.items()) if he.headers else {}
        body_text = _decode_http_bytes(raw_bytes, resp_headers.get("Content-Encoding", ""))
        return {
            "success": False,
            "status_code": he.code,
            "headers": resp_headers,
            "body": body_text,
            "error": str(he),
            "executed_by": "replay-fallback",
        }


def _decode_http_bytes(raw: bytes, content_encoding: str) -> str:
    enc = (content_encoding or "").lower()
    data = raw
    if "gzip" in enc:
        try:
            data = gzip.decompress(raw)
        except Exception:
            pass
    elif "deflate" in enc:
        try:
            data = zlib.decompress(raw)
        except Exception:
            try:
                data = zlib.decompress(raw, -zlib.MAX_WBITS)
            except Exception:
                pass
    return data.decode("utf-8", errors="replace")


def call_tool(
    tool_name: str,
    params: Optional[Dict[str, Any]] = None,
    mode: str = "auto",
    format_mode: str = "auto",
    max_items: Optional[int] = None,
    timeout_s: float = 15.0,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    conf = cfg or get_config()
    all_tools = load_all_tools(cfg=conf)
    match = next((t for t in all_tools if t["name"] == tool_name), None)
    if match is None:
        return {"ok": False, "error": f"Tool not found: {tool_name}"}

    pkg = match["package_name"]
    try:
        proto_req = _validate_and_build_call(match, params or {})
    except ValueError as ve:
        return {"ok": False, "error": str(ve), "tool": tool_name, "package": pkg}

    execution_mode = ""
    raw_resp: Optional[Dict[str, Any]] = None
    bridge_error = ""

    if mode in ("auto", "bridge"):
        ep = find_bridge_endpoint(pkg, conf)
        if ep:
            try:
                rpc_req = dict(proto_req)
                rpc_req.pop("endpoint_key", None)
                rpc_req["timeout_ms"] = int(timeout_s * 1000)
                rpc = send_bridge_rpc(ep, "execute", {"request": rpc_req}, timeout_s=timeout_s)
                if rpc.get("ok") and isinstance(rpc.get("response"), dict):
                    raw_resp = rpc["response"]
                    execution_mode = "host_bridge"
                else:
                    bridge_error = str(rpc.get("error") or "bridge_execute_failed")
            except Exception as exc:
                bridge_error = f"{type(exc).__name__}: {exc}"
        else:
            bridge_error = "bridge_endpoint_not_found"

    if raw_resp is None:
        if mode == "bridge":
            return {
                "ok": False,
                "error": f"Host bridge unavailable for {pkg}: {bridge_error}",
                "tool": tool_name,
                "package": pkg,
            }
        raw_resp = _execute_via_replay(pkg, proto_req, timeout_s=timeout_s, cfg=conf)
        execution_mode = "replay_fallback"

    formatted = response_formatter.format_response(
        raw_resp.get("body", ""),
        tool_contract=match["contract"],
        format_mode=format_mode,
        max_items_override=max_items,
    )

    out: Dict[str, Any] = {
        "ok": bool(raw_resp.get("success")),
        "tool": tool_name,
        "package": pkg,
        "execution_mode": execution_mode,
        "status_code": raw_resp.get("status_code", 0),
        "executed_by": raw_resp.get("executed_by", ""),
        "format": formatted,
    }
    if raw_resp.get("error"):
        out["error"] = raw_resp["error"]
    if bridge_error and execution_mode == "replay_fallback":
        out["bridge_fallback_reason"] = bridge_error
    return out


# ---------------- Contract Upsert & Format Refinement ----------------


def put_contract(
    doc: Dict[str, Any],
    filename: Optional[str] = None,
    target: str = "download",
    do_sync_settled: bool = True,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    conf = cfg or get_config()
    if not isinstance(doc, dict):
        raise ValueError("Contract payload must be a JSON object")

    dst_dir = Path(conf["tools_dir"] if target == "module" else conf["sdcard_tools_dir"])
    dst_dir.mkdir(parents=True, exist_ok=True)

    fname = filename
    if not fname:
        pkg = str(doc.get("package_name") or doc.get("package") or "")
        if not pkg and isinstance(doc.get("apps"), list) and doc["apps"]:
            pkg = str(doc["apps"][0].get("package_name") or doc["apps"][0].get("package") or "")
        if not pkg:
            raise ValueError("Cannot infer contract filename; provide package_name or --filename")
        fname = pkg if pkg.endswith(".json") else f"{pkg}.json"

    if "/" in fname or "\\" in fname or ".." in fname or fname.startswith(".") or not fname.endswith(".json"):
        raise ValueError(f"Invalid contract filename: {fname}")

    dst = dst_dir / fname
    tmp = dst_dir / f".{fname}.tmp.{os.getpid()}"
    tmp.write_text(json.dumps(doc, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(tmp, dst)

    result: Dict[str, Any] = {"ok": True, "path": str(dst), "source": target, "name": fname}
    if do_sync_settled:
        result["settled_sync"] = sync_settled_endpoints(cfg=conf)
    return result


def refine_tool_format(
    tool_name: str,
    response_format: Optional[Dict[str, Any]] = None,
    description: Optional[str] = None,
    do_sync_settled: bool = True,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    conf = cfg or get_config()
    all_tools = load_all_tools(cfg=conf)
    match = next((t for t in all_tools if t["name"] == tool_name), None)
    if match is None:
        return {"ok": False, "error": f"Tool not found: {tool_name}"}

    path = Path(match["source_path"])
    doc = json.loads(path.read_text(encoding="utf-8"))
    updated = False

    def patch_list(items: Any) -> None:
        nonlocal updated
        if not isinstance(items, list):
            return
        for item in items:
            if not isinstance(item, dict):
                continue
            if str(item.get("name") or item.get("tool_name") or "") == tool_name:
                if response_format is not None:
                    item["response_format"] = response_format
                if description is not None:
                    item["description"] = description
                updated = True

    if isinstance(doc.get("apps"), list):
        for app in doc["apps"]:
            if isinstance(app, dict):
                patch_list(app.get("tools"))
                patch_list(app.get("draft_tools"))
    else:
        patch_list(doc.get("tools"))
        patch_list(doc.get("draft_tools"))

    if not updated:
        return {"ok": False, "error": f"Unable to locate {tool_name} inside {path}"}

    tmp = path.parent / f".{path.name}.tmp.{os.getpid()}"
    tmp.write_text(json.dumps(doc, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(tmp, path)

    res: Dict[str, Any] = {"ok": True, "tool": tool_name, "path": str(path)}
    if do_sync_settled:
        res["settled_sync"] = sync_settled_endpoints(target_pkg=match["package_name"], cfg=conf)
    return res


def distill_package(
    pkg: str,
    out_path: Optional[str] = None,
    install: bool = False,
    do_sync_settled: bool = False,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    conf = cfg or get_config()
    if not is_valid_package(pkg):
        raise ValueError(f"Invalid package name: {pkg}")

    existing_dirs = [str(d) for d in resolve_capture_dirs(pkg, conf) if d.is_dir()]
    if not existing_dirs:
        return {"ok": False, "error": f"No capture directory found for {pkg}"}

    records, malformed = distill_ndjson.load_records(existing_dirs)
    draft = distill_ndjson.distill_records(records, malformed)

    if out_path:
        p = Path(out_path)
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(json.dumps(draft, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    result: Dict[str, Any] = {
        "ok": True,
        "package": pkg,
        "records_processed": draft.get("total_records_processed", 0),
        "malformed_skipped": draft.get("malformed_lines_skipped", 0),
        "draft": draft,
    }
    if install:
        result["installed"] = put_contract(
            draft, filename=f"{pkg}.json", target="download", do_sync_settled=do_sync_settled, cfg=conf
        )
    elif do_sync_settled:
        result["settled_sync"] = sync_settled_endpoints(target_pkg=pkg, cfg=conf)
    return result


# ---------------- CLI Entrypoint ----------------


def _print_result(obj: Any, as_json: bool) -> None:
    if as_json:
        print(json.dumps(obj, ensure_ascii=False, indent=2))
        return
    if isinstance(obj, dict) and obj.get("format", {}).get("mode") == "markdown":
        print(obj["format"].get("text", ""))
        return
    print(json.dumps(obj, ensure_ascii=False, indent=2))


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(prog="protohub", description="ProtoHub Zygisk Unified CLI")
    p.add_argument("--json", action="store_true", help="Emit structured JSON output")
    sub = p.add_subparsers(dest="cmd", required=True)

    sub.add_parser("status", help="Show module status and live host bridges")

    sc = sub.add_parser("scope", help="Manage target process scope.conf")
    sc_sub = sc.add_subparsers(dest="scope_cmd", required=True)
    sc_sub.add_parser("list")
    sc_add = sc_sub.add_parser("add")
    sc_add.add_argument("packages", nargs="+")
    sc_rm = sc_sub.add_parser("remove")
    sc_rm.add_argument("packages", nargs="+")
    sc_set = sc_sub.add_parser("set")
    sc_set.add_argument("packages", nargs="*")

    rs = sub.add_parser("restart", help="Force-stop a target package")
    rs.add_argument("package")

    cap = sub.add_parser("captures", help="Inspect or manage captured NDJSON shards")
    cap_sub = cap.add_subparsers(dest="cap_cmd", required=True)
    cap_sub.add_parser("list")
    cap_tail = cap_sub.add_parser("tail")
    cap_tail.add_argument("package")
    cap_tail.add_argument("--limit", type=int, default=20)
    cap_exp = cap_sub.add_parser("export")
    cap_exp.add_argument("package")
    cap_clr = cap_sub.add_parser("clear")
    cap_clr.add_argument("package")

    dist = sub.add_parser("distill", help="Distill a package's captured traffic into a contract draft")
    dist.add_argument("package")
    dist.add_argument("--out", help="Optional output file path")
    dist.add_argument("--install", action="store_true", help="Install draft into ProtoHubTools")
    dist.add_argument("--sync-settled", action="store_true", help="Sync settled_endpoints.txt")

    tl = sub.add_parser("tools", help="Inspect or manage settled tool contracts")
    tl_sub = tl.add_subparsers(dest="tools_cmd", required=True)
    tl_list = tl_sub.add_parser("list")
    tl_list.add_argument("--app", help="Filter by package name")
    tl_show = tl_sub.add_parser("show")
    tl_show.add_argument("tool_name")
    tl_put = tl_sub.add_parser("put")
    tl_put.add_argument("json_file")
    tl_put.add_argument("--target", choices=["download", "module"], default="download")
    tl_put.add_argument("--filename", help="Optional override filename")
    tl_put.add_argument("--sync-settled", action="store_true", default=True)
    tl_put.add_argument("--no-sync-settled", dest="sync_settled", action="store_false")
    tl_del = tl_sub.add_parser("delete")
    tl_del.add_argument("source", choices=["module", "download"])
    tl_del.add_argument("name")
    tl_ref = tl_sub.add_parser("refine-format")
    tl_ref.add_argument("tool_name")
    tl_ref.add_argument("--format-json", required=True, help="JSON string for response_format")
    tl_ref.add_argument("--description", help="Optional updated description")
    tl_ref.add_argument("--no-sync-settled", dest="sync_settled", action="store_false", default=True)

    ss = sub.add_parser("sync-settled", help="Sync settled_endpoints.txt from contracts")
    ss.add_argument("package", nargs="?")

    call_p = sub.add_parser("call", help="Invoke a settled tool via HostBridgeServer or replay fallback")
    call_p.add_argument("tool_name")
    call_p.add_argument("--params", default="{}", help="JSON object of tool input parameters")
    call_p.add_argument("--mode", choices=["auto", "bridge", "replay"], default="auto")
    call_p.add_argument("--format", dest="fmt", choices=["auto", "projected", "markdown", "raw"], default="auto")
    call_p.add_argument("--max-items", type=int, default=None)
    call_p.add_argument("--timeout", type=float, default=15.0)

    lg = sub.add_parser("logs", help="Fetch ProtoHubZygisk logcat and diagnostics")
    lg.add_argument("--lines", type=int, default=120)

    return p


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    cfg = get_config()

    try:
        if args.cmd == "status":
            st = run_webui(["status"], cfg)
            bridges = []
            seen_pkgs = set()
            for proc in st.get("processes", []):
                pkg = proc.get("package", "")
                if pkg and pkg not in seen_pkgs:
                    seen_pkgs.add(pkg)
                    bridges.append(ping_bridge(pkg, cfg))
            st["bridges"] = bridges
            _print_result(st, args.json)
            return 0 if st.get("ok") else 1

        if args.cmd == "scope":
            if args.scope_cmd == "list":
                res = run_webui(["scope-get"], cfg)
            elif args.scope_cmd == "add":
                results = [run_webui(["scope-add", pkg], cfg) for pkg in args.packages]
                res = {"ok": all(r.get("ok") for r in results), "results": results}
            elif args.scope_cmd == "remove":
                results = [run_webui(["scope-remove", pkg], cfg) for pkg in args.packages]
                res = {"ok": all(r.get("ok") for r in results), "results": results}
            else:
                text = "\n".join(args.packages) + ("\n" if args.packages else "")
                b64 = base64.b64encode(text.encode("utf-8")).decode("ascii")
                res = run_webui(["scope-set", b64], cfg)
            _print_result(res, args.json)
            return 0 if res.get("ok") else 1

        if args.cmd == "restart":
            res = run_webui(["restart", args.package], cfg)
            _print_result(res, args.json)
            return 0 if res.get("ok") else 1

        if args.cmd == "captures":
            if args.cap_cmd == "list":
                res = run_webui(["captures"], cfg)
            elif args.cap_cmd == "tail":
                res = run_webui(["capture-tail", args.package, str(args.limit)], cfg)
            elif args.cap_cmd == "export":
                res = run_webui(["capture-export", args.package], cfg)
            else:
                res = run_webui(["capture-clear", args.package], cfg)
            _print_result(res, args.json)
            return 0 if res.get("ok") else 1

        if args.cmd == "distill":
            res = distill_package(
                args.package,
                out_path=args.out,
                install=args.install,
                do_sync_settled=args.sync_settled,
                cfg=cfg,
            )
            _print_result(res, args.json)
            return 0 if res.get("ok") else 1

        if args.cmd == "tools":
            if args.tools_cmd == "list":
                items = load_all_tools(app_filter=args.app, cfg=cfg)
                summary = [
                    {
                        "name": t["name"],
                        "package_name": t["package_name"],
                        "app_name": t["app_name"],
                        "method": t["contract"].get("method", ""),
                        "endpoint_key": t["contract"].get("endpoint_key", ""),
                        "description": t["contract"].get("description", ""),
                        "source": t["source"],
                    }
                    for t in items
                ]
                _print_result({"ok": True, "count": len(summary), "tools": summary}, args.json)
                return 0
            if args.tools_cmd == "show":
                items = load_all_tools(cfg=cfg)
                found = next((t for t in items if t["name"] == args.tool_name), None)
                if not found:
                    _print_result({"ok": False, "error": f"Tool not found: {args.tool_name}"}, args.json)
                    return 1
                _print_result({"ok": True, "tool": found}, args.json)
                return 0
            if args.tools_cmd == "put":
                doc = json.loads(Path(args.json_file).read_text(encoding="utf-8"))
                res = put_contract(
                    doc,
                    filename=args.filename,
                    target=args.target,
                    do_sync_settled=args.sync_settled,
                    cfg=cfg,
                )
                _print_result(res, args.json)
                return 0
            if args.tools_cmd == "delete":
                res = run_webui(["tool-delete", args.source, args.name], cfg)
                _print_result(res, args.json)
                return 0 if res.get("ok") else 1
            if args.tools_cmd == "refine-format":
                fmt_obj = json.loads(args.format_json)
                res = refine_tool_format(
                    args.tool_name,
                    response_format=fmt_obj,
                    description=args.description,
                    do_sync_settled=args.sync_settled,
                    cfg=cfg,
                )
                _print_result(res, args.json)
                return 0 if res.get("ok") else 1

        if args.cmd == "sync-settled":
            res = sync_settled_endpoints(target_pkg=args.package, cfg=cfg)
            _print_result(res, args.json)
            return 0 if res.get("ok") else 1

        if args.cmd == "call":
            params = json.loads(args.params) if args.params else {}
            if not isinstance(params, dict):
                raise ValueError("--params must be a JSON object")
            res = call_tool(
                args.tool_name,
                params=params,
                mode=args.mode,
                format_mode=args.fmt,
                max_items=args.max_items,
                timeout_s=args.timeout,
                cfg=cfg,
            )
            _print_result(res, args.json)
            return 0 if res.get("ok") else 1

        if args.cmd == "logs":
            res = run_webui(["logs", str(args.lines)], cfg)
            _print_result(res, args.json)
            return 0 if res.get("ok") else 1

    except Exception as exc:
        _print_result({"ok": False, "error": f"{type(exc).__name__}: {exc}"}, True)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
