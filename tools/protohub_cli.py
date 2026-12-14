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
import shutil
import socket
import subprocess
import sys
import time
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

DEFAULT_AUTH_ERROR_STATUSES = (401, 403)
DEFAULT_AUTH_ERROR_BODY_KEYWORDS = (
    "unauthorized",
    "token expired",
    "invalid token",
    "token is invalid",
    "token invalid",
    "请先登录",
    "登录已过期",
    "登录失效",
    "请求未验证",
    "签名错误",
    "签名失效",
    "鉴权失败",
    "未授权",
)
_COOKIE_ATTRS = frozenset({
    "expires", "max-age", "domain", "path", "secure", "httponly", "samesite", "priority", "partitioned"
})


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
    sdcard_root = os.environ.get("PROTOHUB_SDCARD_ROOT")
    if not sdcard_root:
        if os.path.isdir(DEFAULT_SDCARD_ROOT):
            sdcard_root = DEFAULT_SDCARD_ROOT
        elif os.path.isdir("/proc/1/root/sdcard"):
            sdcard_root = "/proc/1/root/sdcard"
        else:
            sdcard_root = DEFAULT_SDCARD_ROOT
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


def _should_use_android_nsenter(conf: Dict[str, str]) -> bool:
    """Returns True when running inside a Linux chroot targeting the Android host module."""
    if os.environ.get("PROTOHUB_DISABLE_NSENTER") == "1":
        return False
    webui_sh = conf.get("webui_sh", "")
    is_android_module_script = (
        webui_sh.startswith("/data/adb/modules/")
        or webui_sh.startswith("/proc/1/root/data/adb/modules/")
    )
    if not is_android_module_script:
        return False
    if shutil.which("am") is not None:
        return False
    if shutil.which("nsenter") is None:
        return False
    return os.path.exists("/proc/1/root/system/bin/sh")


def _build_android_nsenter_env() -> Dict[str, str]:
    """Builds clean Android runtime environment (ANDROID_DATA, BOOTCLASSPATH, PATH) from zygote64/system_server."""
    env: Dict[str, str] = {}
    proc_root = Path("/proc")
    if proc_root.is_dir():
        for entry in proc_root.iterdir():
            if not entry.name.isdigit():
                continue
            try:
                cmd = (entry / "cmdline").read_bytes()
                if b"zygote64" not in cmd and b"system_server" not in cmd:
                    continue
                raw_env = (entry / "environ").read_bytes()
                if b"BOOTCLASSPATH=" not in raw_env:
                    continue
                for item in raw_env.split(b"\x00"):
                    if b"=" not in item:
                        continue
                    k_b, v_b = item.split(b"=", 1)
                    k = k_b.decode("utf-8", errors="replace")
                    if k.startswith(("ANDROID_", "BOOTCLASSPATH", "DEX2OATBOOTCLASSPATH", "SYSTEMSERVERCLASSPATH")):
                        env[k] = v_b.decode("utf-8", errors="replace")
                if "BOOTCLASSPATH" in env:
                    break
            except OSError:
                continue
    env.setdefault("ANDROID_ROOT", "/system")
    env.setdefault("ANDROID_DATA", "/data")
    env.setdefault("ANDROID_STORAGE", "/storage")
    env.setdefault("ANDROID_ART_ROOT", "/apex/com.android.art")
    env.setdefault("ANDROID_I18N_ROOT", "/apex/com.android.i18n")
    env.setdefault("ANDROID_TZDATA_ROOT", "/apex/com.android.tzdata")
    env["PATH"] = (
        "/product/bin:/apex/com.android.runtime/bin:/apex/com.android.art/bin:"
        "/system_ext/bin:/system/bin:/system/xbin:/vendor/bin:/data/adb/ksu/bin"
    )
    env["PROTOHUB_RAW_JSON"] = "1"
    return env


# ---------------- Root Backend (webui.sh) Invocation ----------------


def run_webui(args: Sequence[str], cfg: Optional[Dict[str, str]] = None) -> Dict[str, Any]:
    conf = cfg or get_config()
    webui_sh = conf["webui_sh"]

    if _should_use_android_nsenter(conf):
        android_script = (
            webui_sh[len("/proc/1/root"):]
            if webui_sh.startswith("/proc/1/root/")
            else webui_sh
        )
        nsenter_bin = shutil.which("nsenter") or "/usr/bin/nsenter"
        cmd = [
            nsenter_bin,
            "-t",
            "1",
            "-m",
            "--",
            "/system/bin/sh",
            android_script,
            *list(args),
        ]
        proc = subprocess.run(
            cmd,
            env=_build_android_nsenter_env(),
            capture_output=True,
            text=True,
            timeout=45,
        )
    else:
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
        proc = subprocess.run(cmd, capture_output=True, text=True, env=env, timeout=45)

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

        for pkg, app_name, app_auth_spec, raw_tools in _iter_doc_apps(doc, path):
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
                    "app_auth_spec": app_auth_spec,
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


def _iter_doc_apps(doc: Dict[str, Any], path: Path) -> List[Tuple[str, str, Dict[str, Any], List[Dict[str, Any]]]]:
    out: List[Tuple[str, str, Dict[str, Any], List[Dict[str, Any]]]] = []
    root_auth_spec = doc.get("auth_spec") if isinstance(doc.get("auth_spec"), dict) else {}
    if isinstance(doc.get("apps"), list):
        for app in doc["apps"]:
            if not isinstance(app, dict):
                continue
            pkg = str(app.get("package_name") or app.get("package") or path.stem)
            app_name = str(app.get("app_name") or "")
            app_spec = dict(root_auth_spec)
            if isinstance(app.get("auth_spec"), dict):
                app_spec.update(app["auth_spec"])
            raw_tools = app.get("tools") if isinstance(app.get("tools"), list) else app.get("draft_tools", [])
            if isinstance(raw_tools, list):
                out.append((pkg, app_name, app_spec, raw_tools))
        return out

    pkg = str(doc.get("package_name") or doc.get("package") or path.stem)
    app_name = str(doc.get("app_name") or doc.get("appLabel") or "")
    raw_tools = doc.get("tools") if isinstance(doc.get("tools"), list) else doc.get("draft_tools", [])
    if isinstance(raw_tools, list):
        out.append((pkg, app_name, root_auth_spec, raw_tools))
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

    # On Android host (native or via Linux chroot nsenter), prefer webui.sh sync-settled so
    # UID:GID and SELinux MCS labels on /data/media/0/Android/data/<pkg> are aligned properly.
    if _should_use_android_nsenter(conf) or (
        conf.get("sdcard_root") == "/sdcard" and os.path.isdir("/data/media/0/Android/data")
    ):
        try:
            wargs = ["sync-settled"] + ([target_pkg] if target_pkg else [])
            wres = run_webui(wargs, conf)
            if wres.get("ok") and isinstance(wres.get("synced"), list):
                for item in wres["synced"]:
                    pkg = item.get("package", "")
                    reloaded_bridge = False
                    if pkg:
                        ep = find_bridge_endpoint(pkg, conf)
                        if ep:
                            try:
                                r = send_bridge_rpc(ep, "reload_settled", timeout_s=2.0)
                                reloaded_bridge = bool(r.get("ok"))
                            except Exception:
                                reloaded_bridge = False
                    item["bridge_reloaded"] = reloaded_bridge
                return wres
        except Exception:
            pass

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
        try:
            os.chmod(tmp, 0o644)
        except OSError:
            pass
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


# ---------------- Passive Auth Snapshot & Headless Process Control ----------------


def find_auth_snapshot_path(pkg: str, cfg: Optional[Dict[str, str]] = None) -> Optional[Path]:
    for d in resolve_capture_dirs(pkg, cfg):
        p = d / "auth_snapshot.json"
        if p.is_file():
            return p
    return None


def load_auth_snapshot(pkg: str, cfg: Optional[Dict[str, str]] = None) -> Tuple[Optional[Path], Optional[Dict[str, Any]]]:
    p = find_auth_snapshot_path(pkg, cfg)
    if p is None:
        return None, None
    try:
        data = json.loads(p.read_text(encoding="utf-8"))
        if isinstance(data, dict):
            return p, data
    except Exception:
        pass
    return p, None


def _parent_domain(host: str) -> str:
    parts = [p for p in (host or "").strip().lower().split(".") if p]
    if len(parts) >= 2:
        return ".".join(parts[-2:])
    return host.strip().lower()


def _select_snapshot_headers(
    snapshot: Optional[Dict[str, Any]],
    target_host: str,
) -> Tuple[Dict[str, str], str]:
    if not isinstance(snapshot, dict):
        return {}, ""
    hosts = snapshot.get("hosts")
    if not isinstance(hosts, dict) or not hosts:
        return {}, ""

    want = (target_host or "").strip().lower()
    skip_headers = {"content-length", "host", "connection", "accept-encoding"}

    def clean(h_entry: Any) -> Dict[str, str]:
        if not isinstance(h_entry, dict):
            return {}
        raw = h_entry.get("headers")
        if not isinstance(raw, dict):
            return {}
        return {
            str(k): str(v)
            for k, v in raw.items()
            if str(k).lower() not in skip_headers and v is not None and str(v) != ""
        }

    if want and want in hosts:
        hdrs = clean(hosts[want])
        if hdrs:
            return hdrs, want

    # Fallback: same parent domain (prefer newest updated_at_ms)
    if want:
        parent = _parent_domain(want)
        best_hdrs: Dict[str, str] = {}
        best_host = ""
        best_ts = -1
        for hname, hentry in hosts.items():
            if not isinstance(hentry, dict):
                continue
            hl = str(hname).strip().lower()
            if hl == want or (parent and _parent_domain(hl) == parent):
                hdrs = clean(hentry)
                ts = int(hentry.get("updated_at_ms") or 0)
                if hdrs and ts >= best_ts:
                    best_hdrs = hdrs
                    best_host = hl
                    best_ts = ts
        if best_hdrs:
            return best_hdrs, best_host

    return {}, ""


def _format_snapshot_version(snapshot: Optional[Dict[str, Any]]) -> str:
    if not isinstance(snapshot, dict):
        return ""
    vname = str(snapshot.get("app_version_name") or "").strip()
    vcode = snapshot.get("app_version_code")
    if vname and vcode:
        return f"{vname} ({vcode})"
    if vname:
        return vname
    if vcode:
        return str(vcode)
    return ""


def _parse_set_cookie_pairs(raw_val: str) -> Dict[str, str]:
    out: Dict[str, str] = {}
    if not raw_val:
        return out
    for line in str(raw_val).splitlines():
        seg = line.strip()
        if not seg:
            continue
        # Split on comma only when followed by cookieName= (not Expires=Thu, 14 Dec ...)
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


def _merge_response_cookies_into_snapshot(
    pkg: str,
    target_host: str,
    resp_headers: Dict[str, str],
    cfg: Optional[Dict[str, str]] = None,
) -> bool:
    if not resp_headers or not target_host:
        return False
    set_cookie_vals = [
        str(v) for k, v in resp_headers.items() if str(k).lower() == "set-cookie" and v
    ]
    if not set_cookie_vals:
        return False
    new_cookies = _parse_set_cookie_pairs("\n".join(set_cookie_vals))
    if not new_cookies:
        return False

    snap_path, snap = load_auth_snapshot(pkg, cfg)
    if snap_path is None or not isinstance(snap, dict):
        return False
    hosts = snap.setdefault("hosts", {})
    if not isinstance(hosts, dict):
        return False

    hl = target_host.strip().lower()
    entry = hosts.setdefault(hl, {"updated_at_ms": 0, "headers": {}, "cookies": {}})
    cookies = entry.setdefault("cookies", {})
    headers = entry.setdefault("headers", {})
    if not isinstance(cookies, dict) or not isinstance(headers, dict):
        return False

    changed = False
    for ck, cv in new_cookies.items():
        if cookies.get(ck) != cv:
            cookies[ck] = cv
            changed = True
    if not changed:
        return False

    cookie_str = "; ".join(f"{k}={v}" for k, v in cookies.items())
    # Case-insensitive replacement of Cookie header
    for existing_k in list(headers.keys()):
        if str(existing_k).lower() == "cookie":
            headers.pop(existing_k, None)
    headers["Cookie"] = cookie_str
    now_ms = int(time.time() * 1000)
    entry["updated_at_ms"] = now_ms
    snap["updated_at_ms"] = now_ms

    try:
        tmp = snap_path.parent / f".auth_snapshot.json.tmp.{os.getpid()}"
        tmp.write_text(json.dumps(snap, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        os.replace(tmp, snap_path)
        return True
    except Exception:
        return False


def get_installed_app_version(pkg: str, cfg: Optional[Dict[str, str]] = None) -> Tuple[str, int]:
    """Best-effort query of installed Android package versionName and versionCode."""
    if not is_valid_package(pkg):
        return "", 0
    conf = cfg or get_config()
    cmd: Optional[List[str]] = None
    if _should_use_android_nsenter(conf):
        cmd = ["nsenter", "-t", "1", "-m", "--", "/system/bin/dumpsys", "package", pkg]
    elif shutil.which("dumpsys"):
        cmd = ["dumpsys", "package", pkg]
    if not cmd:
        return "", 0
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=8)
        text = proc.stdout or ""
    except Exception:
        return "", 0
    m_code = re.search(r"versionCode=(\d+)", text)
    m_name = re.search(r"versionName=([^\s]+)", text)
    ver_code = int(m_code.group(1)) if m_code else 0
    ver_name = m_name.group(1).strip() if m_name else ""
    return ver_name, ver_code


def get_auth_status(
    target_pkg: Optional[str] = None,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    conf = cfg or get_config()
    pkgs: List[str] = []
    if target_pkg:
        if not is_valid_package(target_pkg):
            return {"ok": False, "error": f"Invalid package name: {target_pkg}"}
        pkgs = [target_pkg]
    else:
        seen = set()
        for t in load_all_tools(cfg=conf):
            p = t.get("package_name", "")
            if is_valid_package(p) and p not in seen:
                seen.add(p)
                pkgs.append(p)
        # Also include packages from scope.conf if readable
        scope_path = Path(conf["active_dir"]) / "scope.conf"
        if scope_path.is_file():
            try:
                for raw_line in scope_path.read_text(encoding="utf-8", errors="replace").splitlines():
                    line = raw_line.split("#", 1)[0].strip()
                    if not line:
                        continue
                    p = line.split(":", 1)[0].strip()
                    if is_valid_package(p) and p not in seen:
                        seen.add(p)
                        pkgs.append(p)
            except Exception:
                pass
        pkgs.sort()

    now_ms = int(time.time() * 1000)
    apps_out: List[Dict[str, Any]] = []
    for pkg in pkgs:
        snap_path, snap = load_auth_snapshot(pkg, conf)
        inst_name, inst_code = get_installed_app_version(pkg, conf)
        if snap is None:
            apps_out.append({
                "package": pkg,
                "has_snapshot": False,
                "path": str(snap_path) if snap_path else "",
                "app_version_name": "",
                "app_version_code": 0,
                "apk_mtime_ms": 0,
                "updated_at_ms": 0,
                "age_seconds": None,
                "hosts": [],
                "installed_version_name": inst_name,
                "installed_version_code": inst_code,
                "version_matches_installed": None,
            })
            continue

        snap_vname = str(snap.get("app_version_name") or "")
        snap_vcode = int(snap.get("app_version_code") or 0)
        updated_ms = int(snap.get("updated_at_ms") or 0)
        age_s = max(0, (now_ms - updated_ms) // 1000) if updated_ms > 0 else None

        ver_matches: Optional[bool] = None
        if inst_code > 0 and snap_vcode > 0:
            ver_matches = (inst_code == snap_vcode)
        elif inst_name and snap_vname:
            ver_matches = (inst_name == snap_vname)

        hosts_summary: List[Dict[str, Any]] = []
        raw_hosts = snap.get("hosts")
        if isinstance(raw_hosts, dict):
            for hname, hentry in sorted(raw_hosts.items()):
                if not isinstance(hentry, dict):
                    continue
                h_ts = int(hentry.get("updated_at_ms") or 0)
                h_age = max(0, (now_ms - h_ts) // 1000) if h_ts > 0 else None
                hdrs = hentry.get("headers") if isinstance(hentry.get("headers"), dict) else {}
                cks = hentry.get("cookies") if isinstance(hentry.get("cookies"), dict) else {}
                hosts_summary.append({
                    "host": hname,
                    "updated_at_ms": h_ts,
                    "age_seconds": h_age,
                    "header_count": len(hdrs),
                    "cookie_count": len(cks),
                    "stale_from_prev_version": bool(hentry.get("stale_from_prev_version", False)),
                })

        apps_out.append({
            "package": pkg,
            "has_snapshot": True,
            "path": str(snap_path) if snap_path else "",
            "app_version_name": snap_vname,
            "app_version_code": snap_vcode,
            "apk_mtime_ms": int(snap.get("apk_mtime_ms") or 0),
            "updated_at_ms": updated_ms,
            "age_seconds": age_s,
            "hosts": hosts_summary,
            "installed_version_name": inst_name,
            "installed_version_code": inst_code,
            "version_matches_installed": ver_matches,
        })

    return {"ok": True, "count": len(apps_out), "apps": apps_out}


def wake_headless(
    pkg: str,
    wait_sec: int = 5,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    if not is_valid_package(pkg):
        return {"ok": False, "error": f"Invalid package name: {pkg}"}
    w = max(1, min(15, int(wait_sec)))
    return run_webui(["wake-headless", pkg, str(w)], cfg)


def stop_headless(
    pkg: str,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    if not is_valid_package(pkg):
        return {"ok": False, "error": f"Invalid package name: {pkg}"}
    return run_webui(["stop-headless", pkg], cfg)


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


def _resolve_auth_spec(tool_entry: Dict[str, Any]) -> Dict[str, Any]:
    merged: Dict[str, Any] = {}
    if isinstance(tool_entry.get("app_auth_spec"), dict):
        merged.update(tool_entry["app_auth_spec"])
    contract = tool_entry.get("contract")
    if isinstance(contract, dict) and isinstance(contract.get("auth_spec"), dict):
        merged.update(contract["auth_spec"])

    tier = str(merged.get("tier") or "auto").strip().lower()
    if tier not in ("auto", "snapshot_only", "bridge_required"):
        tier = "auto"

    raw_statuses = merged.get("auth_error_statuses")
    if isinstance(raw_statuses, list) and raw_statuses:
        statuses = [int(s) for s in raw_statuses if isinstance(s, (int, str)) and str(s).isdigit()]
    else:
        statuses = list(DEFAULT_AUTH_ERROR_STATUSES)

    raw_keywords = merged.get("auth_error_body_keywords")
    if isinstance(raw_keywords, list):
        keywords = [str(k).strip().lower() for k in raw_keywords if str(k).strip()]
    else:
        keywords = list(DEFAULT_AUTH_ERROR_BODY_KEYWORDS)

    stop_after = merged.get("stop_after_headless")
    stop_after_headless = True if stop_after is None else bool(stop_after)

    return {
        "tier": tier,
        "refresh_tool": str(merged.get("refresh_tool") or "").strip(),
        "auth_error_statuses": statuses,
        "auth_error_body_keywords": keywords,
        "stop_after_headless": stop_after_headless,
    }


def _is_auth_error_response(raw_resp: Optional[Dict[str, Any]], auth_spec: Dict[str, Any]) -> bool:
    if not isinstance(raw_resp, dict):
        return True
    status_code = int(raw_resp.get("status_code") or 0)
    if status_code in auth_spec.get("auth_error_statuses", DEFAULT_AUTH_ERROR_STATUSES):
        return True

    keywords = auth_spec.get("auth_error_body_keywords") or []
    body = str(raw_resp.get("body") or "")
    if not keywords or not body:
        return False

    body_lower = body.lower()
    if status_code < 200 or status_code >= 300:
        return any(kw in body_lower for kw in keywords)

    # For HTTP 2xx responses (e.g. Coolapk {"status":-1,"message":"...token..."}),
    # check JSON error envelopes so normal content mentioning "token" does not false-positive.
    try:
        parsed = json.loads(body)
    except Exception:
        return len(body) < 512 and any(kw in body_lower for kw in keywords)

    if not isinstance(parsed, dict):
        return False

    data_field = parsed.get("data")
    has_non_empty_data = isinstance(data_field, (list, dict)) and len(data_field) > 0
    neg_status = isinstance(parsed.get("status"), int) and parsed["status"] < 0
    bad_code = isinstance(parsed.get("code"), int) and parsed["code"] in (401, 403, -1, -2)
    false_success = parsed.get("success") is False
    nonzero_errno = isinstance(parsed.get("errno"), int) and parsed["errno"] != 0

    err_texts: List[str] = []
    for k in ("message", "msg", "error", "errorMessage", "err_msg", "detail"):
        val = parsed.get(k)
        if isinstance(val, str) and val.strip():
            err_texts.append(val.strip().lower())

    is_error_envelope = neg_status or bad_code or false_success or nonzero_errno or (
        not has_non_empty_data and bool(err_texts)
    )
    if not is_error_envelope:
        return False

    haystack = " ".join(err_texts) if err_texts else body_lower
    return any(kw in haystack for kw in keywords)


def _execute_http_out_of_process(
    pkg: str,
    proto_req: Dict[str, Any],
    base_headers: Dict[str, str],
    executed_by: str,
    timeout_s: float,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    url = proto_req["url"]
    if proto_req.get("query_params"):
        sep = "&" if "?" in url else "?"
        url = url + sep + urllib.parse.urlencode(proto_req["query_params"])
    parsed_url = urllib.parse.urlparse(url)
    target_host = parsed_url.hostname or ""

    merged_headers = dict(base_headers)
    merged_headers.update(proto_req.get("headers") or {})
    merged_headers.setdefault("Accept-Encoding", "gzip, deflate")

    data_bytes = proto_req["body"].encode("utf-8") if proto_req.get("body") else None
    if data_bytes is not None and not any(k.lower() == "content-type" for k in merged_headers):
        merged_headers["Content-Type"] = proto_req.get("content_type", "application/json; charset=utf-8")

    req = urllib.request.Request(url, data=data_bytes, headers=merged_headers, method=proto_req["method"])
    try:
        with urllib.request.urlopen(req, timeout=timeout_s) as resp:
            raw_bytes = resp.read()
            resp_headers = _extract_urllib_headers(resp.headers)
            body_text = _decode_http_bytes(raw_bytes, resp_headers.get("Content-Encoding", ""))
            _merge_response_cookies_into_snapshot(pkg, target_host, resp_headers, cfg)
            return {
                "success": 200 <= resp.status < 300,
                "status_code": resp.status,
                "headers": resp_headers,
                "body": body_text,
                "error": "",
                "executed_by": executed_by,
            }
    except urllib.error.HTTPError as he:
        try:
            raw_bytes = he.read() if he.fp else b""
            resp_headers = _extract_urllib_headers(he.headers) if he.headers else {}
        finally:
            he.close()
        body_text = _decode_http_bytes(raw_bytes, resp_headers.get("Content-Encoding", ""))
        return {
            "success": False,
            "status_code": he.code,
            "headers": resp_headers,
            "body": body_text,
            "error": str(he),
            "executed_by": executed_by,
        }


def _extract_urllib_headers(hdrs_obj: Any) -> Dict[str, str]:
    out: Dict[str, str] = {}
    if hdrs_obj is None:
        return out
    for k, v in hdrs_obj.items():
        if str(k).lower() == "set-cookie":
            existing_key = next((ek for ek in out if ek.lower() == "set-cookie"), k)
            prev = out.get(existing_key)
            out[existing_key] = f"{prev}\n{v}" if prev else str(v)
        else:
            out[str(k)] = str(v)
    return out


def _execute_via_replay(
    pkg: str,
    proto_req: Dict[str, Any],
    timeout_s: float,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    url = proto_req["url"]
    parsed_url = urllib.parse.urlparse(url)
    target_host = parsed_url.hostname or ""
    _snap_path, snap = load_auth_snapshot(pkg, cfg)
    snap_headers, _matched_host = _select_snapshot_headers(snap, target_host)
    if snap_headers:
        return _execute_http_out_of_process(pkg, proto_req, snap_headers, "auth-snapshot", timeout_s, cfg)

    captured_headers = _find_latest_captured_headers(
        pkg, proto_req.get("endpoint_key", ""), target_host, cfg
    )
    return _execute_http_out_of_process(pkg, proto_req, captured_headers, "replay-fallback", timeout_s, cfg)


def _execute_via_live_bridge(
    pkg: str,
    proto_req: Dict[str, Any],
    timeout_s: float,
    cfg: Optional[Dict[str, str]] = None,
    ping_first: bool = True,
) -> Tuple[Optional[Dict[str, Any]], str]:
    ep = find_bridge_endpoint(pkg, cfg)
    if not ep:
        return None, "bridge_endpoint_not_found"
    if ping_first:
        try:
            pr = send_bridge_rpc(ep, "ping", timeout_s=1.2, connect_timeout_s=1.0)
            if not pr.get("ok"):
                return None, str(pr.get("error") or "bridge_ping_failed")
        except Exception as exc:
            return None, f"{type(exc).__name__}: {exc}"
    try:
        rpc_req = dict(proto_req)
        rpc_req.pop("endpoint_key", None)
        rpc_req["timeout_ms"] = int(timeout_s * 1000)
        rpc = send_bridge_rpc(ep, "execute", {"request": rpc_req}, timeout_s=timeout_s)
        if rpc.get("ok") and isinstance(rpc.get("response"), dict):
            return rpc["response"], ""
        return None, str(rpc.get("error") or "bridge_execute_failed")
    except Exception as exc:
        return None, f"{type(exc).__name__}: {exc}"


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
    keep_alive: bool = False,
    headless_wait_sec: int = 6,
    cfg: Optional[Dict[str, str]] = None,
    _is_refresh_attempt: bool = False,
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

    auth_spec = _resolve_auth_spec(match)
    parsed_url = urllib.parse.urlparse(proto_req["url"])
    target_host = parsed_url.hostname or ""

    execution_mode = ""
    raw_resp: Optional[Dict[str, Any]] = None
    bridge_error = ""
    escalation_reason = ""
    headless_woken = False
    headless_stopped = False

    def _run_bridge_or_headless() -> Tuple[Optional[Dict[str, Any]], str, str]:
        nonlocal headless_woken, headless_stopped
        # 1. Try already-live HostBridgeServer first (1.2s ping timeout)
        b_resp, b_err = _execute_via_live_bridge(pkg, proto_req, timeout_s=timeout_s, cfg=conf, ping_first=True)
        if b_resp is not None:
            return b_resp, "host_bridge", ""

        # 2. Zero-UI headless wake via ContentProvider / broadcast + tempwhitelist
        try:
            wres = wake_headless(pkg, wait_sec=headless_wait_sec, cfg=conf)
        except Exception as exc:
            return None, "", f"wake_headless_failed: {type(exc).__name__}: {exc} (prior: {b_err})"

        if not wres.get("ok"):
            return None, "", f"wake_headless_error: {wres.get('error', 'unknown')} (prior: {b_err})"

        woken_now = bool(wres.get("woken")) and wres.get("method") != "already_running"
        if woken_now:
            headless_woken = True

        try:
            if not wres.get("bridge_ready"):
                return None, "", f"bridge_not_ready_after_wake (method={wres.get('method', '')})"
            h_resp, h_err = _execute_via_live_bridge(pkg, proto_req, timeout_s=timeout_s, cfg=conf, ping_first=False)
            if h_resp is not None:
                return h_resp, ("headless_wake_bridge" if woken_now else "host_bridge"), ""
            return None, "", f"bridge_after_wake_failed: {h_err}"
        finally:
            if headless_woken and auth_spec["stop_after_headless"] and not keep_alive:
                try:
                    sres = stop_headless(pkg, cfg=conf)
                    headless_stopped = bool(sres.get("ok"))
                except Exception:
                    headless_stopped = False

    norm_mode = (mode or "auto").strip().lower()
    if norm_mode in ("snapshot", "replay"):
        _sp, snap = load_auth_snapshot(pkg, conf)
        snap_headers, _ = _select_snapshot_headers(snap, target_host)
        if snap_headers:
            raw_resp = _execute_http_out_of_process(pkg, proto_req, snap_headers, "auth-snapshot", timeout_s, conf)
            execution_mode = "auth_snapshot"
        else:
            legacy_headers = _find_latest_captured_headers(pkg, proto_req.get("endpoint_key", ""), target_host, conf)
            raw_resp = _execute_http_out_of_process(pkg, proto_req, legacy_headers, "replay-fallback", timeout_s, conf)
            execution_mode = "replay_fallback"

    elif norm_mode == "bridge":
        raw_resp, bridge_error = _execute_via_live_bridge(
            pkg, proto_req, timeout_s=timeout_s, cfg=conf, ping_first=False
        )
        if raw_resp is None:
            return {
                "ok": False,
                "error": f"Host bridge unavailable for {pkg}: {bridge_error}",
                "tool": tool_name,
                "package": pkg,
                "execution_mode": "host_bridge",
                "headless_woken": False,
                "headless_stopped": False,
                "auth_snapshot_version": _format_snapshot_version(load_auth_snapshot(pkg, conf)[1]),
            }
        execution_mode = "host_bridge"

    elif norm_mode == "headless":
        raw_resp, execution_mode, bridge_error = _run_bridge_or_headless()
        if raw_resp is None:
            return {
                "ok": False,
                "error": f"Headless bridge execution failed for {pkg}: {bridge_error}",
                "tool": tool_name,
                "package": pkg,
                "execution_mode": "headless_wake_bridge",
                "headless_woken": headless_woken,
                "headless_stopped": headless_stopped,
                "auth_snapshot_version": _format_snapshot_version(load_auth_snapshot(pkg, conf)[1]),
            }

    else:
        # mode == "auto": Snapshot-First -> Optional Refresh Tool -> Live Bridge / Zero-UI Headless Wake
        tier = auth_spec["tier"]
        if tier == "bridge_required":
            escalation_reason = "tier_bridge_required"
            raw_resp, execution_mode, bridge_error = _run_bridge_or_headless()
            if raw_resp is None:
                return {
                    "ok": False,
                    "error": f"Bridge-required tool failed for {pkg}: {bridge_error}",
                    "tool": tool_name,
                    "package": pkg,
                    "execution_mode": "headless_wake_bridge",
                    "headless_woken": headless_woken,
                    "headless_stopped": headless_stopped,
                    "auth_snapshot_version": _format_snapshot_version(load_auth_snapshot(pkg, conf)[1]),
                }
        else:
            _sp, snap = load_auth_snapshot(pkg, conf)
            snap_headers, _ = _select_snapshot_headers(snap, target_host)
            need_escalation = False
            step1_resp: Optional[Dict[str, Any]] = None
            step1_mode = ""

            if snap_headers:
                # Step 1a: Zero-process passive auth_snapshot.json replay
                try:
                    step1_resp = _execute_http_out_of_process(
                        pkg, proto_req, snap_headers, "auth-snapshot", timeout_s, conf
                    )
                    step1_mode = "auth_snapshot"
                    if _is_auth_error_response(step1_resp, auth_spec):
                        need_escalation = True
                        escalation_reason = f"auth_error(status={step1_resp.get('status_code', 0)})"
                except Exception as exc:
                    need_escalation = True
                    escalation_reason = f"snapshot_http_error:{type(exc).__name__}"
            else:
                # No auth_snapshot.json yet: prefer already-live bridge (which also seeds auth_snapshot.json)
                b_resp, b_err = _execute_via_live_bridge(
                    pkg, proto_req, timeout_s=timeout_s, cfg=conf, ping_first=True
                )
                if b_resp is not None:
                    raw_resp = b_resp
                    execution_mode = "host_bridge"
                else:
                    bridge_error = b_err
                    legacy_headers = _find_latest_captured_headers(
                        pkg, proto_req.get("endpoint_key", ""), target_host, conf
                    )
                    if legacy_headers:
                        try:
                            step1_resp = _execute_http_out_of_process(
                                pkg, proto_req, legacy_headers, "replay-fallback", timeout_s, conf
                            )
                            step1_mode = "replay_fallback"
                            if _is_auth_error_response(step1_resp, auth_spec):
                                need_escalation = True
                                escalation_reason = f"auth_error(status={step1_resp.get('status_code', 0)})"
                        except Exception as exc:
                            need_escalation = True
                            escalation_reason = f"replay_http_error:{type(exc).__name__}"
                    else:
                        need_escalation = True
                        escalation_reason = "no_auth_snapshot"

            # Step 2: Optional out-of-process refresh_tool retry (still zero app launch)
            if raw_resp is None and need_escalation and auth_spec["refresh_tool"] and not _is_refresh_attempt:
                ref_name = auth_spec["refresh_tool"]
                if ref_name != tool_name:
                    ref_res = call_tool(
                        ref_name,
                        params={},
                        mode="snapshot",
                        format_mode="raw",
                        timeout_s=timeout_s,
                        cfg=conf,
                        _is_refresh_attempt=True,
                    )
                    if ref_res.get("ok"):
                        _sp2, snap2 = load_auth_snapshot(pkg, conf)
                        snap2_headers, _ = _select_snapshot_headers(snap2, target_host)
                        if snap2_headers:
                            try:
                                retry_resp = _execute_http_out_of_process(
                                    pkg, proto_req, snap2_headers, "auth-snapshot", timeout_s, conf
                                )
                                if not _is_auth_error_response(retry_resp, auth_spec):
                                    step1_resp = retry_resp
                                    step1_mode = "auth_snapshot"
                                    need_escalation = False
                            except Exception:
                                pass

            # Step 3: Escalate to live bridge / zero-UI headless process wakeup
            if raw_resp is None:
                if need_escalation and tier != "snapshot_only":
                    h_resp, h_mode, h_err = _run_bridge_or_headless()
                    if h_resp is not None:
                        raw_resp = h_resp
                        execution_mode = h_mode
                    elif step1_resp is not None:
                        raw_resp = step1_resp
                        execution_mode = step1_mode
                        bridge_error = h_err
                    else:
                        return {
                            "ok": False,
                            "error": f"Auto execution failed for {pkg}: {h_err or escalation_reason}",
                            "tool": tool_name,
                            "package": pkg,
                            "execution_mode": "headless_wake_bridge",
                            "headless_woken": headless_woken,
                            "headless_stopped": headless_stopped,
                            "auth_snapshot_version": _format_snapshot_version(load_auth_snapshot(pkg, conf)[1]),
                        }
                elif step1_resp is not None:
                    raw_resp = step1_resp
                    execution_mode = step1_mode
                else:
                    raw_resp = _execute_via_replay(pkg, proto_req, timeout_s=timeout_s, cfg=conf)
                    execution_mode = "replay_fallback"

    formatted = response_formatter.format_response(
        raw_resp.get("body", ""),
        tool_contract=match["contract"],
        format_mode=format_mode,
        max_items_override=max_items,
    )

    _, latest_snap = load_auth_snapshot(pkg, conf)
    out: Dict[str, Any] = {
        "ok": bool(raw_resp.get("success")) and not _is_auth_error_response(raw_resp, auth_spec),
        "tool": tool_name,
        "package": pkg,
        "execution_mode": execution_mode,
        "headless_woken": headless_woken,
        "headless_stopped": headless_stopped,
        "auth_snapshot_version": _format_snapshot_version(latest_snap),
        "status_code": raw_resp.get("status_code", 0),
        "executed_by": raw_resp.get("executed_by", ""),
        "format": formatted,
    }
    if raw_resp.get("error"):
        out["error"] = raw_resp["error"]
    if escalation_reason and execution_mode in ("host_bridge", "headless_wake_bridge"):
        out["escalation_reason"] = escalation_reason
    if bridge_error and execution_mode in ("auth_snapshot", "replay_fallback"):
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

    au = sub.add_parser("auth-status", help="Inspect passive auth_snapshot.json freshness and version alignment")
    au.add_argument("package", nargs="?")

    wh = sub.add_parser("wake-headless", help="Wake a target app's main process headlessly (zero UI)")
    wh.add_argument("package")
    wh.add_argument("--wait", type=int, default=5, help="Max seconds to wait for HostBridgeServer (1..15)")

    sh_p = sub.add_parser("stop-headless", help="Force-stop a headless app process and clean bridge metadata")
    sh_p.add_argument("package")

    call_p = sub.add_parser("call", help="Invoke a settled tool (snapshot-first with automatic headless bridge fallback)")
    call_p.add_argument("tool_name")
    call_p.add_argument("--params", default="{}", help="JSON object of tool input parameters")
    call_p.add_argument("--mode", choices=["auto", "snapshot", "replay", "bridge", "headless"], default="auto")
    call_p.add_argument("--keep-alive", action="store_true", help="Do not stop a freshly woken headless process after the call")
    call_p.add_argument("--wait", type=int, default=6, help="Max seconds to wait if headless wake is triggered")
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

        if args.cmd == "auth-status":
            res = get_auth_status(target_pkg=args.package, cfg=cfg)
            _print_result(res, args.json)
            return 0 if res.get("ok") else 1

        if args.cmd == "wake-headless":
            res = wake_headless(args.package, wait_sec=args.wait, cfg=cfg)
            _print_result(res, args.json)
            return 0 if res.get("ok") else 1

        if args.cmd == "stop-headless":
            res = stop_headless(args.package, cfg=cfg)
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
                keep_alive=args.keep_alive,
                headless_wait_sec=args.wait,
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
