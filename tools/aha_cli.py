#!/usr/bin/env python3
"""Unified CLI for AHA (Agents Harness Apps) — module management, distillation, contract refinement,
settled-endpoint synchronization, and live host-bridge / replay tool execution.

Zero external dependencies (Python 3 standard library only). Every subcommand supports
``--json`` for clean machine consumption by external agents.
"""

from __future__ import annotations

import argparse
import atexit
import base64
import collections
import concurrent.futures
import contextlib
import gzip
import http.client
import json
import os
import re
import shutil
import socket
import ssl
import subprocess
import sys
import threading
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

import capture_importer  # noqa: E402
import distill_ndjson  # noqa: E402
import response_formatter  # noqa: E402
import response_sample_store  # noqa: E402

DEFAULT_MOD_ID = "aha_zygisk"
DEFAULT_ACTIVE_DIR = os.environ.get("AHA_ACTIVE_DIR", f"/data/adb/modules/{DEFAULT_MOD_ID}")
DEFAULT_WEBUI_SH = os.environ.get("AHA_WEBUI_SH", f"{DEFAULT_ACTIVE_DIR}/webui.sh")
DEFAULT_SDCARD_ROOT = os.environ.get("AHA_SDCARD_ROOT", "/sdcard")
DEFAULT_DATA_ROOT = os.environ.get("AHA_DATA_ROOT", "/data/data")
DEFAULT_PROC1_DATA_ROOT = os.environ.get("AHA_PROC1_DATA_ROOT", "/proc/1/root/data/user/0")
DEFAULT_ADB_TOOLS_DIR = os.environ.get("AHA_ADB_TOOLS_DIR", "/data/adb/aha/tools")
DEFAULT_SAMPLES_DIR = os.environ.get("AHA_SAMPLES_DIR", "/data/adb/aha/call_samples")
DEFAULT_TOOLS_DIR = os.environ.get("AHA_TOOLS_DIR", f"{DEFAULT_ACTIVE_DIR}/tools")
DEFAULT_SDCARD_TOOLS_DIR = os.environ.get("AHA_SDCARD_TOOLS_DIR", DEFAULT_ADB_TOOLS_DIR)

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
DEFAULT_AUTH_QUERY_PARAM_NAMES = frozenset({
    "access_key",
    "access_token",
    "appkey",
    "appmsg_token",
    "auth_token",
    "exportkey",
    "key",
    "mid",
    "oauth_token",
    "pass_ticket",
    "session_id",
    "session_key",
    "sid",
    "skey",
    "token",
    "uid",
    "uin",
    "wxtoken",
})


def get_config() -> Dict[str, str]:
    active_dir = os.environ.get("AHA_ACTIVE_DIR")
    if not active_dir:
        proc1_mod = f"/proc/1/root/data/adb/modules/{DEFAULT_MOD_ID}"
        if os.path.isdir(DEFAULT_ACTIVE_DIR):
            active_dir = DEFAULT_ACTIVE_DIR
        elif os.path.isdir(proc1_mod):
            active_dir = proc1_mod
        else:
            active_dir = DEFAULT_ACTIVE_DIR
    sdcard_root = os.environ.get("AHA_SDCARD_ROOT")
    if not sdcard_root:
        if os.path.isdir(DEFAULT_SDCARD_ROOT):
            sdcard_root = DEFAULT_SDCARD_ROOT
        elif os.path.isdir("/proc/1/root/sdcard"):
            sdcard_root = "/proc/1/root/sdcard"
        else:
            sdcard_root = DEFAULT_SDCARD_ROOT
    modules_root = os.environ.get("AHA_MODULES_ROOT")
    if not modules_root:
        modules_root = str(Path(active_dir).parent)
    adb_tools_dir = os.environ.get("AHA_ADB_TOOLS_DIR") or os.environ.get("AHA_SDCARD_TOOLS_DIR")
    if not adb_tools_dir:
        if active_dir.startswith("/proc/1/root/"):
            adb_tools_dir = "/proc/1/root/data/adb/aha/tools"
        elif os.path.isdir("/data/adb"):
            adb_tools_dir = "/data/adb/aha/tools"
        elif os.path.isdir("/proc/1/root/data/adb"):
            adb_tools_dir = "/proc/1/root/data/adb/aha/tools"
        else:
            adb_tools_dir = "/data/adb/aha/tools"
    samples_dir = os.environ.get("AHA_SAMPLES_DIR")
    if not samples_dir:
        if active_dir.startswith("/proc/1/root/"):
            samples_dir = "/proc/1/root/data/adb/aha/call_samples"
        elif os.path.isdir("/data/adb"):
            samples_dir = "/data/adb/aha/call_samples"
        elif os.path.isdir("/proc/1/root/data/adb"):
            samples_dir = "/proc/1/root/data/adb/aha/call_samples"
        else:
            samples_dir = "/data/adb/aha/call_samples"
    return {
        "active_dir": active_dir,
        "modules_root": modules_root,
        "webui_sh": os.environ.get("AHA_WEBUI_SH", f"{active_dir}/webui.sh"),
        "sdcard_root": sdcard_root,
        "data_root": os.environ.get("AHA_DATA_ROOT", DEFAULT_DATA_ROOT),
        "proc1_data_root": os.environ.get("AHA_PROC1_DATA_ROOT", DEFAULT_PROC1_DATA_ROOT),
        "tools_dir": os.environ.get("AHA_TOOLS_DIR", f"{active_dir}/tools"),
        "adb_tools_dir": adb_tools_dir,
        "sdcard_tools_dir": adb_tools_dir,
        "samples_dir": samples_dir,
    }


def is_valid_package(pkg: str) -> bool:
    return bool(pkg and len(pkg) <= 255 and _PKG_RE.match(pkg))


def _should_use_android_nsenter(conf: Dict[str, str]) -> bool:
    """Returns True when running inside a Linux chroot targeting the Android host module."""
    if os.environ.get("AHA_DISABLE_NSENTER") == "1":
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
    env["AHA_RAW_JSON"] = "1"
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
        env["AHA_RAW_JSON"] = "1"
        env.setdefault("AHA_ACTIVE_DIR", conf["active_dir"])
        env.setdefault("AHA_MODULES_ROOT", conf.get("modules_root", str(Path(conf["active_dir"]).parent)))
        env.setdefault("AHA_SDCARD_ROOT", conf["sdcard_root"])
        env.setdefault("AHA_TOOLS_DIR", conf["tools_dir"])
        adb_dir = conf.get("adb_tools_dir") or conf.get("sdcard_tools_dir") or ""
        env.setdefault("AHA_ADB_TOOLS_DIR", adb_dir)
        env.setdefault("AHA_SDCARD_TOOLS_DIR", adb_dir)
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
        Path(conf["sdcard_root"]) / "Android" / "data" / pkg / "files" / "aha_captures",
        Path(conf["data_root"]) / pkg / "files" / "aha_captures",
        Path(conf["proc1_data_root"]) / pkg / "files" / "aha_captures",
    ]
    seen = set()
    out: List[Path] = []
    for p in candidates:
        s = str(p)
        if s not in seen:
            seen.add(s)
            out.append(p)
    return out


def match_process_pattern(pattern: str, process_name: str) -> bool:
    """Matches a target_process filter against a live Android process name.

    Supports exact names (``com.tencent.mm:appbrand1``), trailing wildcards
    (``com.tencent.mm:appbrand*`` / ``com.tencent.mm:*``), and suffix shorthands
    (``:appbrand`` / ``:appbrand*``).
    """
    pat = (pattern or "").strip()
    proc = (process_name or "").strip()
    if not pat or not proc:
        return False
    if pat.startswith(":"):
        if ":" not in proc:
            return False
        suffix = ":" + proc.split(":", 1)[1]
        if pat.endswith("*"):
            return suffix.startswith(pat[:-1])
        return suffix == pat or suffix.startswith(pat)
    if pat.endswith("*"):
        return proc.startswith(pat[:-1])
    return proc == pat


def _normalize_bridge_endpoint_data(raw: Dict[str, Any], ep_file: Path, default_pkg: str) -> Optional[Dict[str, Any]]:
    if not isinstance(raw, dict) or not raw.get("port") or not raw.get("token"):
        return None
    data = dict(raw)
    data["endpoint_file"] = str(ep_file)
    proc = str(data.get("process") or "").strip()
    if not proc:
        stem = ep_file.stem
        if ep_file.parent.name == ".bridge_endpoints" and "__" in stem:
            proc = stem.replace("__", ":")
        else:
            proc = str(data.get("package") or default_pkg or "").strip()
    data["process"] = proc
    raw_subs = data.get("sub_app_ids")
    if isinstance(raw_subs, list):
        data["sub_app_ids"] = [str(x).strip() for x in raw_subs if str(x).strip()]
    else:
        data["sub_app_ids"] = []
    return data


def find_all_bridge_endpoints(pkg: str, cfg: Optional[Dict[str, str]] = None) -> List[Dict[str, Any]]:
    """Discovers all per-process bridge endpoints in `.bridge_endpoints/*.json` plus legacy `.bridge_endpoint`."""
    found: List[Dict[str, Any]] = []
    seen_keys = set()
    for d in resolve_capture_dirs(pkg, cfg):
        ep_dir = d / ".bridge_endpoints"
        if ep_dir.is_dir():
            for ep_file in sorted(ep_dir.glob("*.json")):
                if not ep_file.is_file() or ep_file.is_symlink():
                    continue
                try:
                    raw = json.loads(ep_file.read_text(encoding="utf-8"))
                    norm = _normalize_bridge_endpoint_data(raw, ep_file, pkg)
                    if norm is None:
                        continue
                    dedup_key = (norm["process"], int(norm["port"]))
                    if dedup_key not in seen_keys:
                        seen_keys.add(dedup_key)
                        found.append(norm)
                except Exception:
                    continue
        legacy_file = d / ".bridge_endpoint"
        if legacy_file.is_file() and not legacy_file.is_symlink():
            try:
                raw = json.loads(legacy_file.read_text(encoding="utf-8"))
                norm = _normalize_bridge_endpoint_data(raw, legacy_file, pkg)
                if norm is not None:
                    dedup_key = (norm["process"], int(norm["port"]))
                    if dedup_key not in seen_keys:
                        seen_keys.add(dedup_key)
                        found.append(norm)
            except Exception:
                continue
    return found


def find_bridge_endpoint(
    pkg: str,
    cfg: Optional[Dict[str, str]] = None,
    target_process: Optional[str] = None,
    sub_app_id: Optional[str] = None,
) -> Optional[Dict[str, Any]]:
    endpoints = find_all_bridge_endpoints(pkg, cfg)
    if not endpoints:
        return None

    want_proc = (target_process or "").strip()
    want_sub = (sub_app_id or "").strip()

    if want_proc:
        proc_matches = [ep for ep in endpoints if match_process_pattern(want_proc, ep.get("process", ""))]
        if not proc_matches:
            return None
        if want_sub:
            sub_in_proc = [ep for ep in proc_matches if want_sub in (ep.get("sub_app_ids") or [])]
            if sub_in_proc:
                return sub_in_proc[0]
        return proc_matches[0]

    if want_sub:
        sub_matches = [ep for ep in endpoints if want_sub in (ep.get("sub_app_ids") or [])]
        if sub_matches:
            return sub_matches[0]
        # Prefer child/miniapp process endpoint if sub_app_id wasn't advertised yet
        for ep in endpoints:
            if ":" in ep.get("process", ""):
                return ep

    # Default: prefer main process endpoint (backwards compatible)
    for ep in endpoints:
        proc = ep.get("process", "")
        if proc == pkg or ":" not in proc:
            return ep
    return endpoints[0]


_NEVER_AUTO_STOP_PACKAGES = frozenset({
    "com.tencent.mm",
})
_DEFAULT_CGROUP_ROOTS = ("/sys/fs/cgroup", "/proc/1/root/sys/fs/cgroup")


def _is_rpc_protocol_request(proto_req: Dict[str, Any]) -> bool:
    if not isinstance(proto_req, dict):
        return False
    if str(proto_req.get("preferred_client") or "").strip().upper() == "RPC_QUEUE":
        return True
    return str(proto_req.get("url") or "").strip().lower().startswith("rpc://")


def _pid_matches_package(pid: int, pkg: str, proc_root: Path) -> bool:
    if not pkg:
        return True
    try:
        raw = (proc_root / str(pid) / "cmdline").read_bytes()
    except OSError:
        return False
    if not raw:
        return False
    argv0 = raw.split(b"\x00", 1)[0].decode("utf-8", errors="replace").strip()
    return argv0 == pkg or argv0.startswith(pkg + ":")


def _find_frozen_cgroup_files(
    pid: int,
    pkg: str = "",
    proc_root: Optional[Path] = None,
    cgroup_roots: Optional[Sequence[str]] = None,
) -> List[Path]:
    if pid <= 0 or os.environ.get("AHA_DISABLE_CGROUP_UNFREEZE") == "1":
        return []
    p_root = proc_root or Path(os.environ.get("AHA_PROC_ROOT", "/proc"))
    if not _pid_matches_package(pid, pkg, p_root):
        return []
    cg_file = p_root / str(pid) / "cgroup"
    try:
        cg_text = cg_file.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return []

    rel_path = ""
    for line in cg_text.splitlines():
        if line.startswith("0::"):
            rel_path = line[3:].strip()
            break
    if not rel_path or rel_path == "/":
        return []
    rel_clean = rel_path.lstrip("/")
    if not rel_clean or ".." in Path(rel_clean).parts:
        return []

    roots = list(cgroup_roots) if cgroup_roots is not None else list(_DEFAULT_CGROUP_ROOTS)
    env_cg_root = os.environ.get("AHA_CGROUP_ROOT", "").strip()
    if env_cg_root and env_cg_root not in roots:
        roots.insert(0, env_cg_root)

    frozen_files: List[Path] = []
    seen = set()
    for raw_root in roots:
        cg_root = Path(raw_root)
        if not cg_root.is_dir():
            continue
        cur = cg_root / rel_clean
        if not cur.is_dir():
            continue
        # Walk up from leaf cgroup strictly below cg_root (never touch root cgroup)
        depth = 0
        while cur != cg_root and depth < 6:
            freeze_path = cur / "cgroup.freeze"
            key = str(freeze_path)
            if key not in seen and freeze_path.is_file():
                try:
                    val = freeze_path.read_text(encoding="utf-8", errors="replace").strip()
                    if val == "1":
                        seen.add(key)
                        frozen_files.append(freeze_path)
                except OSError:
                    pass
            if cur.parent == cur:
                break
            cur = cur.parent
            depth += 1
        if frozen_files:
            break
    return frozen_files


@contextlib.contextmanager
def _temporary_unfreeze_pid(
    pid: int,
    pkg: str = "",
    proc_root: Optional[Path] = None,
    cgroup_roots: Optional[Sequence[str]] = None,
):
    """Temporarily thaws a cgroup-v2 frozen Android process (cgroup.freeze=1 -> 0) for the
    duration of a single bridge RPC call and strictly restores cgroup.freeze=1 afterwards.
    Completely fail-open on non-root environments or missing cgroupfs."""
    frozen_files = _find_frozen_cgroup_files(pid, pkg=pkg, proc_root=proc_root, cgroup_roots=cgroup_roots)
    unfrozen: List[Path] = []
    if frozen_files:
        # Unfreeze parent cgroups first so child cgroup actually unfreezes
        for fpath in reversed(frozen_files):
            try:
                fpath.write_text("0\n", encoding="utf-8")
                unfrozen.append(fpath)
            except OSError:
                continue
        if unfrozen:
            # Brief poll for cgroup.events frozen=0 (max 120ms) so host threads resume before recv()
            leaf_events = frozen_files[0].parent / "cgroup.events"
            if leaf_events.is_file():
                deadline = time.monotonic() + 0.12
                while time.monotonic() < deadline:
                    try:
                        ev = leaf_events.read_text(encoding="utf-8", errors="replace")
                        if "frozen 0" in ev:
                            break
                    except OSError:
                        break
                    time.sleep(0.01)
            else:
                time.sleep(0.02)
    try:
        yield bool(unfrozen)
    finally:
        for fpath in reversed(unfrozen):
            try:
                fpath.write_text("1\n", encoding="utf-8")
            except OSError:
                pass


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

    ep_pid = int(endpoint.get("pid") or 0)
    ep_pkg = str(endpoint.get("package") or "").strip()
    if not ep_pkg:
        proc_str = str(endpoint.get("process") or "").strip()
        ep_pkg = proc_str.split(":", 1)[0] if proc_str else ""

    conn_timeout = connect_timeout_s if connect_timeout_s is not None else min(1.5, timeout_s)
    with _temporary_unfreeze_pid(ep_pid, pkg=ep_pkg):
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


def _ping_single_bridge_endpoint(
    pkg: str,
    ep: Dict[str, Any],
    timeout_s: float = 2.0,
) -> Dict[str, Any]:
    proc_name = str(ep.get("process") or pkg)
    sub_ids = list(ep.get("sub_app_ids") or [])
    try:
        resp = send_bridge_rpc(ep, "ping", timeout_s=timeout_s)
        if resp.get("ok"):
            live_subs = resp.get("sub_app_ids")
            if isinstance(live_subs, list):
                sub_ids = [str(x).strip() for x in live_subs if str(x).strip()]
            return {
                "package": pkg,
                "process": str(resp.get("process") or proc_name),
                "sub_app_ids": sub_ids,
                "alive": True,
                "port": int(ep["port"]),
                "pid": resp.get("pid", ep.get("pid", 0)),
                "clients": resp.get("clients", {}),
                "settled_rules": resp.get("settled_rules", 0),
                "settled_skipped": resp.get("settled_skipped", 0),
                "captured_index_count": int(resp.get("captured_index_count", 0) or 0),
                "captured_index_complete": int(resp.get("captured_index_complete", resp.get("captured_index_count", 0)) or 0),
                "captured_index_partial": int(resp.get("captured_index_partial", 0) or 0),
                "captured_index_skipped": int(resp.get("captured_index_skipped", 0) or 0),
                "capture_mode": resp.get("capture_mode", "full"),
                "dedup_mode": resp.get("dedup_mode", "once_complete"),
                "upgrade_on_new_params": bool(resp.get("upgrade_on_new_params", True)),
                "allow_protobuf": bool(resp.get("allow_protobuf", False)),
                "policy_include_count": int(resp.get("policy_include_count", 0) or 0),
                "policy_exclude_count": int(resp.get("policy_exclude_count", 0) or 0),
                "policy_allow_binary_count": int(resp.get("policy_allow_binary_count", 0) or 0),
                "policy_skipped": int(resp.get("policy_skipped", 0) or 0),
                "jsse_passthrough": bool(resp.get("jsse_passthrough", False)),
                "jsse_early_body_skips": int(resp.get("jsse_early_body_skips", 0) or 0),
                "probe_summaries": resp.get("probe_summaries", {}) if isinstance(resp.get("probe_summaries"), dict) else {},
                "scan_passes": int(resp.get("scan_passes", 0) or 0),
                "rpc_blueprints": int(resp.get("rpc_blueprints", 0) or 0),
                "endpoint_file": ep.get("endpoint_file", ""),
            }
        return {
            "package": pkg,
            "process": proc_name,
            "sub_app_ids": sub_ids,
            "alive": False,
            "port": int(ep.get("port", 0)),
            "reason": resp.get("error", "ping_failed"),
        }
    except Exception as exc:
        return {
            "package": pkg,
            "process": proc_name,
            "sub_app_ids": sub_ids,
            "alive": False,
            "port": int(ep.get("port", 0)),
            "reason": f"{type(exc).__name__}: {exc}",
        }


def ping_bridge(
    pkg: str,
    cfg: Optional[Dict[str, str]] = None,
    timeout_s: float = 2.0,
    target_process: Optional[str] = None,
    sub_app_id: Optional[str] = None,
) -> Dict[str, Any]:
    if target_process or sub_app_id:
        ep = find_bridge_endpoint(pkg, cfg, target_process=target_process, sub_app_id=sub_app_id)
        if not ep:
            return {
                "package": pkg,
                "process": target_process or pkg,
                "alive": False,
                "reason": "no_endpoint_file",
            }
        return _ping_single_bridge_endpoint(pkg, ep, timeout_s=timeout_s)

    all_eps = find_all_bridge_endpoints(pkg, cfg)
    if not all_eps:
        return {"package": pkg, "alive": False, "reason": "no_endpoint_file", "processes": []}

    pings = [_ping_single_bridge_endpoint(pkg, ep, timeout_s=timeout_s) for ep in all_eps]
    primary = next((p for p in pings if p.get("alive") and (p.get("process") == pkg or ":" not in str(p.get("process", "")))), None)
    if primary is None:
        primary = next((p for p in pings if p.get("alive")), pings[0])
    out = dict(primary)
    out["processes"] = pings
    return out


def rescan_bridge(
    pkg: str,
    cfg: Optional[Dict[str, str]] = None,
    timeout_s: float = 4.0,
    target_process: Optional[str] = None,
    sub_app_id: Optional[str] = None,
) -> Dict[str, Any]:
    """Triggers an on-demand probe rescan across live HostBridgeServer process endpoints."""
    if target_process or sub_app_id:
        ep = find_bridge_endpoint(pkg, cfg, target_process=target_process, sub_app_id=sub_app_id)
        if not ep:
            return {"ok": False, "package": pkg, "process": target_process or pkg, "error": "no_endpoint_file"}
        try:
            resp = send_bridge_rpc(ep, "rescan", timeout_s=timeout_s)
            return resp
        except Exception as exc:
            return {"ok": False, "package": pkg, "process": str(ep.get("process") or pkg), "error": f"{type(exc).__name__}: {exc}"}

    all_eps = find_all_bridge_endpoints(pkg, cfg)
    if not all_eps:
        return {"ok": False, "package": pkg, "error": "no_endpoint_file", "processes": []}

    results: List[Dict[str, Any]] = []
    for ep in all_eps:
        proc_name = str(ep.get("process") or pkg)
        try:
            r = send_bridge_rpc(ep, "rescan", timeout_s=timeout_s)
            if isinstance(r, dict):
                r.setdefault("process", proc_name)
                results.append(r)
        except Exception as exc:
            results.append({"ok": False, "process": proc_name, "error": f"{type(exc).__name__}: {exc}"})

    any_ok = any(bool(r.get("ok")) for r in results)
    return {"ok": any_ok, "package": pkg, "processes": results}


def get_rpc_catalog(
    pkg: str,
    cfg: Optional[Dict[str, str]] = None,
    read_only_only: bool = False,
    timeout_s: float = 4.0,
    target_process: Optional[str] = None,
) -> Dict[str, Any]:
    """Queries cached read-only RPC CgiBlueprints from the live HostBridgeServer."""
    ep = find_bridge_endpoint(pkg, cfg, target_process=target_process)
    if not ep:
        return {"ok": False, "package": pkg, "error": "no_endpoint_file"}
    try:
        return send_bridge_rpc(ep, "rpc_catalog", {"read_only_only": bool(read_only_only)}, timeout_s=timeout_s)
    except Exception as exc:
        return {"ok": False, "package": pkg, "error": f"{type(exc).__name__}: {exc}"}


def get_rpc_schema(
    pkg: str,
    uri: str = "",
    scene_type: int = 0,
    cfg: Optional[Dict[str, str]] = None,
    timeout_s: float = 4.0,
    target_process: Optional[str] = None,
) -> Dict[str, Any]:
    """Queries inferred semantic request field schema for a non-unsafe observed RPC CGI."""
    ep = find_bridge_endpoint(pkg, cfg, target_process=target_process)
    if not ep:
        return {"ok": False, "package": pkg, "error": "no_endpoint_file"}
    payload: Dict[str, Any] = {}
    if uri:
        payload["uri"] = uri
    if scene_type > 0:
        payload["scene_type"] = int(scene_type)
    try:
        return send_bridge_rpc(ep, "rpc_schema", payload, timeout_s=timeout_s)
    except Exception as exc:
        return {"ok": False, "package": pkg, "error": f"{type(exc).__name__}: {exc}"}


def _broadcast_bridge_rpc(
    pkg: str,
    action: str,
    payload: Optional[Dict[str, Any]] = None,
    cfg: Optional[Dict[str, str]] = None,
    timeout_s: float = 2.0,
) -> List[Dict[str, Any]]:
    responses: List[Dict[str, Any]] = []
    for ep in find_all_bridge_endpoints(pkg, cfg):
        try:
            r = send_bridge_rpc(ep, action, payload=payload, timeout_s=timeout_s)
            if isinstance(r, dict) and r.get("ok"):
                responses.append(r)
        except Exception:
            continue
    return responses


def clear_captures(pkg: str, cfg: Optional[Dict[str, str]] = None) -> Dict[str, Any]:
    """Clears capture-*.jsonl shards + captured_endpoints.idx on disk and resets all live process bridge indexes."""
    res = run_webui(["capture-clear", pkg], cfg)
    bridge_reset = False
    bridge_cleared = 0
    if res.get("ok"):
        for bresp in _broadcast_bridge_rpc(pkg, "reset_captured_index", cfg=cfg, timeout_s=2.0):
            if bresp.get("reset"):
                bridge_reset = True
                bridge_cleared += int(bresp.get("cleared", 0) or 0)
    res["bridge_index_reset"] = bridge_reset
    if bridge_reset:
        res["bridge_index_cleared"] = bridge_cleared
    return res


# ---------------- Tool Contract Registry ----------------


def list_contract_files(cfg: Optional[Dict[str, str]] = None) -> List[Tuple[str, Path]]:
    conf = cfg or get_config()
    found: List[Tuple[str, Path]] = []
    adb_dir = conf.get("adb_tools_dir") or conf.get("sdcard_tools_dir") or ""
    for source, raw_dir in (("module", conf["tools_dir"]), ("adb", adb_dir)):
        if not raw_dir:
            continue
        d = Path(raw_dir)
        if not d.is_dir():
            continue
        for p in sorted(d.glob("*.json")):
            if p.is_file() and not p.is_symlink():
                found.append((source, p))
    return found


def _infer_pkg_and_sub_app_from_stem(stem: str) -> Tuple[str, str]:
    if "__" in stem:
        left, right = stem.split("__", 1)
        if is_valid_package(left) and right.strip():
            return left, right.strip()
    return stem, ""


def load_all_tools(
    app_filter: Optional[str] = None,
    cfg: Optional[Dict[str, str]] = None,
    sub_app_filter: Optional[str] = None,
) -> List[Dict[str, Any]]:
    """Loads flattened tool descriptors from both module and download contract directories."""
    tools: List[Dict[str, Any]] = []
    seen_names: Dict[str, int] = {}
    want_sub = (sub_app_filter or "").strip()

    for source, path in list_contract_files(cfg):
        try:
            doc = json.loads(path.read_text(encoding="utf-8"))
        except Exception:
            continue
        if not isinstance(doc, dict):
            continue

        for app_meta in _iter_doc_apps(doc, path):
            pkg = app_meta["package_name"]
            if app_filter and pkg != app_filter:
                continue
            app_sub_id = app_meta["sub_app_id"]
            app_sub_name = app_meta["sub_app_name"]
            app_target_proc = app_meta["target_process"]
            for t in app_meta["tools"]:
                if not isinstance(t, dict):
                    continue
                name = str(t.get("name") or t.get("tool_name") or "").strip()
                if not name:
                    continue
                eff_sub_id = str(t.get("sub_app_id") or app_sub_id or "").strip()
                eff_sub_name = str(t.get("sub_app_name") or app_sub_name or "").strip()
                eff_target_proc = str(t.get("target_process") or app_target_proc or "").strip()
                if want_sub and eff_sub_id != want_sub:
                    continue
                entry = {
                    "name": name,
                    "package_name": pkg,
                    "app_name": app_meta["app_name"],
                    "sub_app_id": eff_sub_id,
                    "sub_app_name": eff_sub_name,
                    "target_process": eff_target_proc,
                    "app_auth_spec": app_meta["auth_spec"],
                    "app_transport": app_meta["transport"],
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


def _iter_doc_apps(doc: Dict[str, Any], path: Path) -> List[Dict[str, Any]]:
    out: List[Dict[str, Any]] = []
    inferred_pkg, inferred_sub = _infer_pkg_and_sub_app_from_stem(path.stem)
    root_auth_spec = doc.get("auth_spec") if isinstance(doc.get("auth_spec"), dict) else {}
    root_transport = doc.get("transport") if isinstance(doc.get("transport"), dict) else {}
    root_sub_id = str(doc.get("sub_app_id") or inferred_sub or "").strip()
    root_sub_name = str(doc.get("sub_app_name") or "").strip()
    root_target_proc = str(doc.get("target_process") or "").strip()

    if isinstance(doc.get("apps"), list):
        for app in doc["apps"]:
            if not isinstance(app, dict):
                continue
            pkg = str(app.get("package_name") or app.get("package") or inferred_pkg)
            app_name = str(app.get("app_name") or "")
            app_spec = dict(root_auth_spec)
            if isinstance(app.get("auth_spec"), dict):
                app_spec.update(app["auth_spec"])
            app_trans = dict(root_transport)
            if isinstance(app.get("transport"), dict):
                app_trans.update(app["transport"])
            raw_tools = app.get("tools") if isinstance(app.get("tools"), list) else app.get("draft_tools", [])
            if isinstance(raw_tools, list):
                out.append({
                    "package_name": pkg,
                    "app_name": app_name,
                    "sub_app_id": str(app.get("sub_app_id") or root_sub_id or "").strip(),
                    "sub_app_name": str(app.get("sub_app_name") or root_sub_name or "").strip(),
                    "target_process": str(app.get("target_process") or root_target_proc or "").strip(),
                    "auth_spec": app_spec,
                    "transport": app_trans,
                    "tools": raw_tools,
                })
        return out

    pkg = str(doc.get("package_name") or doc.get("package") or inferred_pkg)
    app_name = str(doc.get("app_name") or doc.get("appLabel") or "")
    raw_tools = doc.get("tools") if isinstance(doc.get("tools"), list) else doc.get("draft_tools", [])
    if isinstance(raw_tools, list):
        out.append({
            "package_name": pkg,
            "app_name": app_name,
            "sub_app_id": root_sub_id,
            "sub_app_name": root_sub_name,
            "target_process": root_target_proc,
            "auth_spec": root_auth_spec,
            "transport": root_transport,
            "tools": raw_tools,
        })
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
                        parts = item.strip().split()
                        ek = f"{parts[0]} {parts[1]}" if len(parts) >= 2 else ""
                        if ek and _ENDPOINT_LINE_RE.match(ek) and ek not in rules:
                            rules.append(ek)
                    elif isinstance(item, dict):
                        parts = str(item.get("endpoint_key") or "").strip().split()
                        ek = f"{parts[0]} {parts[1]}" if len(parts) >= 2 else ""
                        if ek and _ENDPOINT_LINE_RE.match(ek) and ek not in rules:
                            rules.append(ek)

        inferred_pkg, _ = _infer_pkg_and_sub_app_from_stem(path.stem)
        if isinstance(doc.get("apps"), list):
            for app in doc["apps"]:
                if isinstance(app, dict):
                    pkg = str(app.get("package_name") or app.get("package") or inferred_pkg)
                    collect_from_container(pkg, app)
        else:
            pkg = str(doc.get("package_name") or doc.get("package") or inferred_pkg)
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
                    reloaded_bridge = bool(_broadcast_bridge_rpc(pkg, "reload_settled", cfg=conf, timeout_s=2.0)) if pkg else False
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
        existing_mode = _read_existing_settled_mode(manifest)
        content = f"# Auto-synced by AHA from settled contracts\n# mode={existing_mode}\n" + "\n".join(rules) + "\n"
        tmp = chosen_dir / f".settled_endpoints.txt.tmp.{os.getpid()}"
        tmp.write_text(content, encoding="utf-8")
        try:
            os.chmod(tmp, 0o644)
        except OSError:
            pass
        os.replace(tmp, manifest)

        reloaded_bridge = bool(_broadcast_bridge_rpc(pkg, "reload_settled", cfg=conf, timeout_s=2.0))

        synced.append({
            "package": pkg,
            "rules": len(rules),
            "mode": "auth_only" if existing_mode == "auth_only" else ("errors_only" if existing_mode == "errors_only" else "full"),
            "path": str(manifest),
            "bridge_reloaded": reloaded_bridge,
        })

    return {"ok": True, "synced": synced}


def _read_existing_settled_mode(manifest: Path) -> str:
    if not manifest.is_file() or manifest.is_symlink():
        return "drop"
    mode = "drop"
    try:
        for line in manifest.read_text(encoding="utf-8", errors="replace").splitlines():
            s = line.strip().lower()
            if not s.startswith("#"):
                continue
            if "mode=auth_only" in s or "mode=auth-only" in s or "mode=silent" in s:
                mode = "auth_only"
            elif "mode=errors_only" in s or "mode=errors-only" in s:
                mode = "errors_only"
            elif "mode=drop" in s or "mode=full" in s:
                mode = "drop"
    except Exception:
        pass
    return mode


def set_or_get_capture_mode(
    pkg: str,
    mode: str = "get",
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    conf = cfg or get_config()
    if not is_valid_package(pkg):
        return {"ok": False, "error": f"Invalid package name: {pkg}"}
    norm = (mode or "get").strip().lower()
    if norm not in ("get", "full", "auth_only", "errors_only"):
        return {"ok": False, "error": f"Invalid capture mode: {mode}"}

    res = run_webui(["capture-mode", pkg, norm], conf)
    if norm != "get" and res.get("ok"):
        reloaded = False
        jsse_passthrough = None
        for r in _broadcast_bridge_rpc(pkg, "reload_settled", cfg=conf, timeout_s=2.0):
            reloaded = True
            if "jsse_passthrough" in r:
                jsse_passthrough = bool(r["jsse_passthrough"])
        res["bridge_reloaded"] = reloaded
        if jsse_passthrough is not None:
            res["jsse_passthrough"] = jsse_passthrough
    return res


def _notify_bridge_policy_reload(pkg: str, conf: Dict[str, str]) -> Tuple[bool, Optional[Dict[str, Any]]]:
    endpoints = find_all_bridge_endpoints(pkg, conf)
    if not endpoints:
        return False, None
    any_ok = False
    last_resp: Optional[Dict[str, Any]] = None
    for ep in endpoints:
        try:
            r = send_bridge_rpc(ep, "reload_policy", timeout_s=2.0)
            if r.get("ok"):
                any_ok = True
                last_resp = r
                continue
            r2 = send_bridge_rpc(ep, "reload_settled", timeout_s=2.0)
            if r2.get("ok"):
                any_ok = True
                last_resp = r2
        except Exception:
            continue
    return any_ok, last_resp


def _parse_bool_toggle(value: Any, label: str) -> str:
    if isinstance(value, bool):
        return "true" if value else "false"
    norm = str(value).strip().lower()
    if norm in ("true", "on", "1", "yes"):
        return "true"
    if norm in ("false", "off", "0", "no"):
        return "false"
    raise ValueError(f"Invalid {label}: {value}")


def manage_capture_policy(
    pkg: str,
    action: str = "show",
    mode: Optional[str] = None,
    dedup_mode: Optional[str] = None,
    upgrade_on_new_params: Optional[Any] = None,
    allow_protobuf: Optional[Any] = None,
    pattern: Optional[str] = None,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    conf = cfg or get_config()
    if not is_valid_package(pkg):
        return {"ok": False, "error": f"Invalid package name: {pkg}"}

    act = (action or "show").strip().lower().replace("_", "-")
    if act == "show":
        return run_webui(["capture-policy", pkg, "show"], conf)

    mutated = False
    if act == "set":
        if mode is not None:
            norm_m = str(mode).strip().lower()
            if norm_m not in ("full", "auth_only", "errors_only"):
                return {"ok": False, "error": f"Invalid capture mode: {mode}"}
            m_res = run_webui(["capture-mode", pkg, norm_m], conf)
            if not m_res.get("ok"):
                return m_res
            mutated = True

        dm_arg = "-"
        if dedup_mode is not None:
            norm_dm = str(dedup_mode).strip().lower()
            if norm_dm not in ("once_complete", "off"):
                return {"ok": False, "error": f"Invalid dedup_mode: {dedup_mode}"}
            dm_arg = norm_dm

        up_arg = "-"
        if upgrade_on_new_params is not None:
            try:
                up_arg = _parse_bool_toggle(upgrade_on_new_params, "upgrade_on_new_params")
            except ValueError as ve:
                return {"ok": False, "error": str(ve)}

        pb_arg = "-"
        if allow_protobuf is not None:
            try:
                pb_arg = _parse_bool_toggle(allow_protobuf, "allow_protobuf")
            except ValueError as ve:
                return {"ok": False, "error": str(ve)}

        if dm_arg != "-" or up_arg != "-" or pb_arg != "-":
            cmd = ["capture-policy", pkg, "set", dm_arg, up_arg]
            if pb_arg != "-":
                cmd.append(pb_arg)
            res = run_webui(cmd, conf)
            mutated = True
        else:
            res = run_webui(["capture-policy", pkg, "show"], conf)
    elif act in ("include", "exclude", "allow-binary", "remove-rule"):
        pat = (pattern or "").strip()
        if not pat:
            return {"ok": False, "error": f"pattern is required for {act}"}
        res = run_webui(["capture-policy", pkg, act, pat], conf)
        mutated = True
    elif act == "clear-rules":
        res = run_webui(["capture-policy", pkg, "clear-rules"], conf)
        mutated = True
    else:
        return {"ok": False, "error": f"Unsupported capture-policy action: {action}"}

    if mutated and res.get("ok"):
        reloaded, _ = _notify_bridge_policy_reload(pkg, conf)
        res["bridge_reloaded"] = reloaded
    return res


def manage_capture_index(
    pkg: str,
    action: str = "list",
    endpoint_key: Optional[str] = None,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    conf = cfg or get_config()
    if not is_valid_package(pkg):
        return {"ok": False, "error": f"Invalid package name: {pkg}"}

    act = (action or "list").strip().lower()
    ek = (endpoint_key or "").strip()
    if act == "list":
        return run_webui(["capture-index", pkg, "list"], conf)

    if act == "reset":
        cmd = ["capture-index", pkg, "reset"] + ([ek] if ek else [])
        res = run_webui(cmd, conf)
        if res.get("ok"):
            payload = {"endpoint_key": ek} if ek else None
            res["bridge_updated"] = bool(_broadcast_bridge_rpc(pkg, "reset_captured_index", payload=payload, cfg=conf, timeout_s=2.0))
        return res

    if act == "lock":
        if not ek:
            return {"ok": False, "error": "endpoint_key is required for lock"}
        res = run_webui(["capture-index", pkg, "lock", ek], conf)
        if res.get("ok"):
            res["bridge_updated"] = bool(
                _broadcast_bridge_rpc(pkg, "lock_captured_endpoint", payload={"endpoint_key": ek}, cfg=conf, timeout_s=2.0)
            )
        return res

    return {"ok": False, "error": f"Unsupported capture-index action: {action}"}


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
    sub_app_id: str = "",
) -> Tuple[Dict[str, str], str]:
    if not isinstance(snapshot, dict):
        return {}, ""
    hosts = snapshot.get("hosts")
    if not isinstance(hosts, dict) or not hosts:
        return {}, ""

    want = (target_host or "").strip().lower()
    want_sub = (sub_app_id or "").strip()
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

    def clean_sub(h_entry: Any) -> Tuple[Dict[str, str], int]:
        if not want_sub or not isinstance(h_entry, dict):
            return {}, 0
        sub_apps = h_entry.get("sub_apps")
        if not isinstance(sub_apps, dict):
            return {}, 0
        sub_entry = sub_apps.get(want_sub)
        if not isinstance(sub_entry, dict):
            return {}, 0
        return clean(sub_entry), int(sub_entry.get("updated_at_ms") or h_entry.get("updated_at_ms") or 0)

    # 1. Sub-app isolated snapshot first (exact host, then parent domain)
    if want_sub and want:
        if want in hosts:
            sub_hdrs, _ = clean_sub(hosts[want])
            if sub_hdrs:
                return sub_hdrs, f"{want_sub}@{want}"
        parent = _parent_domain(want)
        best_sub_hdrs: Dict[str, str] = {}
        best_sub_host = ""
        best_sub_ts = -1
        for hname, hentry in hosts.items():
            hl = str(hname).strip().lower()
            if hl == want or (parent and _parent_domain(hl) == parent):
                sub_hdrs, ts = clean_sub(hentry)
                if sub_hdrs and ts >= best_sub_ts:
                    best_sub_hdrs = sub_hdrs
                    best_sub_host = f"{want_sub}@{hl}"
                    best_sub_ts = ts
        if best_sub_hdrs:
            return best_sub_hdrs, best_sub_host

    # 2. Host-level snapshot fallback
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


def _select_snapshot_query_params(
    snapshot: Optional[Dict[str, Any]],
    target_host: str,
    sub_app_id: str = "",
) -> Tuple[Dict[str, str], str]:
    if not isinstance(snapshot, dict):
        return {}, ""
    hosts = snapshot.get("hosts")
    if not isinstance(hosts, dict) or not hosts:
        return {}, ""

    want = (target_host or "").strip().lower()
    want_sub = (sub_app_id or "").strip()

    def clean(h_entry: Any) -> Dict[str, str]:
        if not isinstance(h_entry, dict):
            return {}
        raw = h_entry.get("query_params")
        if not isinstance(raw, dict):
            return {}
        return {
            str(k).strip(): str(v)
            for k, v in raw.items()
            if str(k).strip() and v is not None and str(v) != ""
        }

    def clean_sub(h_entry: Any) -> Tuple[Dict[str, str], int]:
        if not want_sub or not isinstance(h_entry, dict):
            return {}, 0
        sub_apps = h_entry.get("sub_apps")
        if not isinstance(sub_apps, dict):
            return {}, 0
        sub_entry = sub_apps.get(want_sub)
        if not isinstance(sub_entry, dict):
            return {}, 0
        return clean(sub_entry), int(sub_entry.get("updated_at_ms") or h_entry.get("updated_at_ms") or 0)

    if want_sub and want:
        if want in hosts:
            sub_qps, _ = clean_sub(hosts[want])
            if sub_qps:
                return sub_qps, f"{want_sub}@{want}"
        parent = _parent_domain(want)
        best_sub_qps: Dict[str, str] = {}
        best_sub_host = ""
        best_sub_ts = -1
        for hname, hentry in hosts.items():
            hl = str(hname).strip().lower()
            if hl == want or (parent and _parent_domain(hl) == parent):
                sub_qps, ts = clean_sub(hentry)
                if sub_qps and ts >= best_sub_ts:
                    best_sub_qps = sub_qps
                    best_sub_host = f"{want_sub}@{hl}"
                    best_sub_ts = ts
        if best_sub_qps:
            return best_sub_qps, best_sub_host

    if want and want in hosts:
        qps = clean(hosts[want])
        if qps:
            return qps, want

    # Fallback: same parent domain (prefer newest updated_at_ms)
    if want:
        parent = _parent_domain(want)
        best_qps: Dict[str, str] = {}
        best_host = ""
        best_ts = -1
        for hname, hentry in hosts.items():
            if not isinstance(hentry, dict):
                continue
            hl = str(hname).strip().lower()
            if hl == want or (parent and _parent_domain(hl) == parent):
                qps = clean(hentry)
                ts = int(hentry.get("updated_at_ms") or 0)
                if qps and ts >= best_ts:
                    best_qps = qps
                    best_host = hl
                    best_ts = ts
        if best_qps:
            return best_qps, best_host

    return {}, ""


def _find_latest_captured_query_params(
    pkg: str,
    target_host: str,
    wanted_params: Sequence[str],
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, str]:
    """Extracts declared auth query params from recent capture-*.jsonl shards (same host or parent domain)."""
    wanted_list = [str(p).strip() for p in wanted_params if str(p).strip()]
    if not wanted_list:
        return {}
    want_lower_to_canon = {p.lower(): p for p in wanted_list}
    want = (target_host or "").strip().lower()
    parent = _parent_domain(want) if want else ""

    shards: List[Path] = []
    for d in resolve_capture_dirs(pkg, cfg):
        if d.is_dir():
            shards.extend(p for p in d.glob("capture-*.jsonl") if p.is_file())
    shards.sort(key=lambda p: (p.stat().st_mtime, p.name), reverse=True)

    exact_found: Dict[str, str] = {}
    parent_found: Dict[str, str] = {}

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
            if not isinstance(rec, dict):
                continue
            rec_host = str(rec.get("host") or "").strip().lower()
            url_str = str(rec.get("url") or "")
            if not rec_host and url_str:
                rec_host = (urllib.parse.urlsplit(url_str).hostname or "").strip().lower()
            is_exact = bool(want and rec_host == want)
            is_parent = bool(parent and rec_host and _parent_domain(rec_host) == parent)
            if want and not is_exact and not is_parent:
                continue

            raw_qp = rec.get("query_params")
            cand_pairs: List[Tuple[str, str]] = []
            if isinstance(raw_qp, dict) and raw_qp:
                for k, v in raw_qp.items():
                    if isinstance(v, list):
                        val = next((str(x).strip() for x in v if x is not None and str(x).strip()), "")
                    elif v is not None:
                        val = str(v).strip()
                    else:
                        val = ""
                    if val:
                        cand_pairs.append((str(k).strip(), val))
            elif "?" in url_str:
                for k, vals in urllib.parse.parse_qs(urllib.parse.urlsplit(url_str).query, keep_blank_values=False).items():
                    val = next((str(x).strip() for x in vals if str(x).strip()), "")
                    if val:
                        cand_pairs.append((str(k).strip(), val))

            for k, val in cand_pairs:
                canon = want_lower_to_canon.get(k.lower())
                if not canon:
                    continue
                if is_exact and canon not in exact_found:
                    exact_found[canon] = val
                if (is_exact or is_parent or not want) and canon not in parent_found:
                    parent_found[canon] = val

            if len(exact_found) == len(want_lower_to_canon):
                break
        if len(exact_found) == len(want_lower_to_canon):
            break

    merged = dict(parent_found)
    merged.update(exact_found)
    return merged


def _resolve_auth_query_params(
    pkg: str,
    target_host: str,
    auth_spec: Dict[str, Any],
    snap: Optional[Dict[str, Any]] = None,
    cfg: Optional[Dict[str, str]] = None,
    sub_app_id: str = "",
) -> Tuple[Dict[str, str], bool]:
    """Resolves declared auth_spec.auth_query_params from auth_snapshot.json with capture-*.jsonl fallback."""
    wanted = auth_spec.get("auth_query_params") or []
    if not wanted:
        return {}, False

    snap_qps, _ = _select_snapshot_query_params(snap, target_host, sub_app_id=sub_app_id)
    snap_by_lower = {k.lower(): v for k, v in snap_qps.items()}

    resolved: Dict[str, str] = {}
    missing: List[str] = []
    from_snapshot = False
    for name in wanted:
        val = snap_by_lower.get(name.lower())
        if val:
            resolved[name] = val
            from_snapshot = True
        else:
            missing.append(name)

    if missing:
        captured_qps = _find_latest_captured_query_params(pkg, target_host, missing, cfg=cfg)
        for name in missing:
            if name in captured_qps and captured_qps[name]:
                resolved[name] = captured_qps[name]

    return resolved, from_snapshot


def _apply_auth_query_params(
    proto_req: Dict[str, Any],
    auth_qps: Dict[str, str],
) -> Dict[str, Any]:
    """Injects auth query params into proto_req['query_params'] without overriding explicit caller params."""
    if not auth_qps:
        return proto_req
    out = dict(proto_req)
    qps = dict(proto_req.get("query_params") or {})
    existing_lower = {str(k).lower() for k, v in qps.items() if v is not None and str(v) != ""}
    url_query = urllib.parse.urlsplit(str(proto_req.get("url") or "")).query
    if url_query:
        for k, vals in urllib.parse.parse_qs(url_query, keep_blank_values=False).items():
            if vals:
                existing_lower.add(k.lower())
    for k, v in auth_qps.items():
        if v is not None and str(v) != "" and k.lower() not in existing_lower:
            qps[k] = str(v)
            existing_lower.add(k.lower())
    out["query_params"] = qps
    return out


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
    sub_app_id: str = "",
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
    host_entry = hosts.setdefault(hl, {"updated_at_ms": 0, "headers": {}, "cookies": {}})
    want_sub = (sub_app_id or "").strip()
    if want_sub:
        sub_apps = host_entry.setdefault("sub_apps", {})
        entry = sub_apps.setdefault(want_sub, {"updated_at_ms": 0, "headers": {}, "cookies": {}})
    else:
        entry = host_entry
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
    host_entry["updated_at_ms"] = now_ms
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
                qps = hentry.get("query_params") if isinstance(hentry.get("query_params"), dict) else {}
                raw_subs = hentry.get("sub_apps") if isinstance(hentry.get("sub_apps"), dict) else {}
                host_item: Dict[str, Any] = {
                    "host": hname,
                    "updated_at_ms": h_ts,
                    "age_seconds": h_age,
                    "header_count": len(hdrs),
                    "cookie_count": len(cks),
                    "query_param_count": len(qps),
                    "query_param_keys": sorted(str(k) for k in qps.keys()),
                    "stale_from_prev_version": bool(hentry.get("stale_from_prev_version", False)),
                }
                if raw_subs:
                    host_item["sub_apps"] = sorted(str(k) for k in raw_subs.keys())
                hosts_summary.append(host_item)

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


_PROVIDER_AUTHORITY_CACHE: Dict[str, str] = {}


def _poke_headless_provider(pkg: str, authority: str = "") -> bool:
    """Sends a lightweight sync Binder ContentProvider.call ping so OEM background-freezer (e.g. ColorOS HANS)
    immediately unfreezes an already-running headless process before a bridge RPC."""
    auth = (authority or _PROVIDER_AUTHORITY_CACHE.get(pkg) or "").strip()
    if not auth:
        return False
    nsenter_bin = shutil.which("nsenter") or ("/usr/bin/nsenter" if os.path.exists("/usr/bin/nsenter") else "")
    if not nsenter_bin:
        return False
    try:
        env = _build_android_nsenter_env()
        subprocess.run(
            [nsenter_bin, "-t", "1", "-m", "--", "/system/bin/content", "call", "--uri", f"content://{auth}/", "--method", "ping"],
            env=env,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=2.5,
        )
        return True
    except Exception:
        return False


def _wait_for_live_bridge_clients(
    pkg: str,
    max_wait_s: float = 4.0,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    """After headless wake, wait briefly for async OkHttp/TTNet/Mtop probes to register >=1 live client."""
    deadline = time.monotonic() + max(0.0, float(max_wait_s))
    last_ping: Dict[str, Any] = {}
    while True:
        last_ping = ping_bridge(pkg, timeout_s=1.5, cfg=cfg)
        clients = last_ping.get("clients") if isinstance(last_ping.get("clients"), dict) else {}
        total = sum(int(v or 0) for v in clients.values())
        if last_ping.get("alive") and total > 0:
            return last_ping
        if time.monotonic() >= deadline:
            return last_ping
        time.sleep(0.35)


def wake_headless(
    pkg: str,
    wait_sec: int = 5,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    if not is_valid_package(pkg):
        return {"ok": False, "error": f"Invalid package name: {pkg}"}
    w = max(1, min(15, int(wait_sec)))
    res = run_webui(["wake-headless", pkg, str(w)], cfg)
    if isinstance(res, dict):
        auth = str(res.get("authority") or "").strip()
        if auth:
            _PROVIDER_AUTHORITY_CACHE[pkg] = auth
        if res.get("ok") and res.get("bridge_ready"):
            p = _wait_for_live_bridge_clients(pkg, max_wait_s=min(5.0, float(w)), cfg=cfg)
            if isinstance(p.get("clients"), dict):
                res["clients"] = p["clients"]
    return res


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
            if target.startswith("http://") or target.startswith("https://") or target.startswith("mtop://") or target.startswith("rpc://"):
                raw_url = target
            elif stack == "mtop":
                raw_url = "mtop://" + target
            elif stack in ("rpc", "wechat-netscene"):
                raw_url = "rpc://" + target
            else:
                raw_url = "https://" + target

    query_params: Dict[str, str] = {}
    headers: Dict[str, str] = {}
    body_fields: Dict[str, Any] = {}

    if isinstance(contract.get("default_headers"), dict):
        for hk, hv in contract["default_headers"].items():
            headers[str(hk)] = str(hv)
    if isinstance(contract.get("headers"), dict):
        for hk, hv in contract["headers"].items():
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

    explicit_client = str(contract.get("preferred_client") or "").strip().upper()
    is_rpc_stack = (
        stack in ("rpc", "wechat-netscene")
        or final_url.lower().startswith("rpc://")
        or explicit_client == "RPC_QUEUE"
    )

    for pname, val in effective.items():
        if pname in used_in_path:
            continue
        pspec = props.get(pname) if isinstance(props.get(pname), dict) else {}
        loc = str(pspec.get("in") or "").lower()
        if not loc:
            loc = "body" if (method in ("POST", "PUT", "PATCH", "MTOP", "RPC") or is_rpc_stack) else "query"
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

    if explicit_client in ("OKHTTP", "MTOP", "RPC_QUEUE", "RETROFIT", "TTNET", "CUSTOM"):
        preferred_client = explicit_client
    elif stack == "mtop":
        preferred_client = "MTOP"
    elif is_rpc_stack:
        preferred_client = "RPC_QUEUE"
    else:
        preferred_client = "OKHTTP"
    api_name = str(contract.get("api_name") or "").strip()
    api_version = str(contract.get("api_version") or "1.0")
    if stack == "mtop":
        parsed = urllib.parse.urlparse(final_url)
        segs = [s for s in parsed.path.split("/") if s]
        if segs and not api_name:
            api_name = segs[0]
        if len(segs) >= 2:
            api_version = segs[1]
    elif is_rpc_stack and not api_name:
        parsed = urllib.parse.urlparse(final_url)
        if parsed.path:
            api_name = parsed.path

    allow_unsafe_rpc = bool(effective.get("allow_unsafe_rpc", contract.get("allow_unsafe_rpc", False)))
    client_tag = str(contract.get("client_tag") or ("wechat-netscene" if stack == "wechat-netscene" else ""))

    req_out: Dict[str, Any] = {
        "preferred_client": preferred_client,
        "client_tag": client_tag,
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
    if allow_unsafe_rpc:
        req_out["allow_unsafe_rpc"] = True
    return req_out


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

    raw_codes = merged.get("auth_error_codes")
    auth_error_codes: List[int] = []
    if isinstance(raw_codes, list):
        for c in raw_codes:
            if isinstance(c, bool):
                continue
            try:
                auth_error_codes.append(int(c))
            except (TypeError, ValueError):
                continue

    raw_auth_qps = merged.get("auth_query_params")
    if isinstance(raw_auth_qps, list):
        auth_query_params = [str(p).strip() for p in raw_auth_qps if str(p).strip()]
    else:
        auth_query_params = []

    pkg = str(tool_entry.get("package_name") or "").strip()
    stop_after = merged.get("stop_after_headless")
    if pkg in _NEVER_AUTO_STOP_PACKAGES:
        stop_after_headless = False
    else:
        stop_after_headless = True if stop_after is None else bool(stop_after)

    return {
        "tier": tier,
        "refresh_tool": str(merged.get("refresh_tool") or "").strip(),
        "auth_error_statuses": statuses,
        "auth_error_body_keywords": keywords,
        "auth_error_codes": auth_error_codes,
        "auth_query_params": auth_query_params,
        "stop_after_headless": stop_after_headless,
    }


def _is_auth_error_response(raw_resp: Optional[Dict[str, Any]], auth_spec: Dict[str, Any]) -> bool:
    if not isinstance(raw_resp, dict):
        return True
    status_code = int(raw_resp.get("status_code") or 0)
    if status_code in auth_spec.get("auth_error_statuses", DEFAULT_AUTH_ERROR_STATUSES):
        return True

    error_codes = auth_spec.get("auth_error_codes") or []
    keywords = auth_spec.get("auth_error_body_keywords") or []
    body = str(raw_resp.get("body") or "")
    if not body or (not keywords and not error_codes):
        return False

    body_lower = body.lower()
    if status_code < 200 or status_code >= 300:
        if error_codes:
            try:
                parsed_err = json.loads(body)
                if isinstance(parsed_err, dict):
                    code_val = parsed_err.get("code")
                    if isinstance(code_val, int) and not isinstance(code_val, bool) and code_val in error_codes:
                        return True
            except Exception:
                pass
        return bool(keywords) and any(kw in body_lower for kw in keywords)

    # For HTTP 2xx responses (e.g. Coolapk {"status":-1,"message":"...token..."} or
    # business code envelopes like {"code":-101,...}), check JSON envelopes so normal content
    # mentioning "token" does not false-positive.
    try:
        parsed = json.loads(body)
    except Exception:
        return bool(keywords) and len(body) < 512 and any(kw in body_lower for kw in keywords)

    if not isinstance(parsed, dict):
        return False

    if error_codes:
        code_val = parsed.get("code")
        if isinstance(code_val, int) and not isinstance(code_val, bool) and code_val in error_codes:
            return True

    if not keywords:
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


# ---------------- Thread-Safe HTTP/HTTPS Keep-Alive Connection Pool ----------------


class _HttpConnectionPool:
    """Stdlib-only thread-safe HTTP/1.1 Keep-Alive connection pool with stale-socket retry."""

    _STALE_ERRORS = (
        http.client.RemoteDisconnected,
        http.client.BadStatusLine,
        http.client.CannotSendRequest,
        http.client.ResponseNotReady,
        BrokenPipeError,
        ConnectionResetError,
        ConnectionAbortedError,
        OSError,
    )

    def __init__(self, max_per_host: int = 8, idle_ttl_s: float = 30.0) -> None:
        self.max_per_host = max(1, int(max_per_host))
        self.idle_ttl_s = max(1.0, float(idle_ttl_s))
        self._lock = threading.Lock()
        self._pools: Dict[Tuple[str, str, int], collections.deque] = {}
        self._ssl_ctx: Optional[ssl.SSLContext] = None
        self._stats = {
            "requests": 0,
            "reused_connections": 0,
            "fresh_connections": 0,
            "stale_retries": 0,
        }

    def _get_ssl_context(self) -> ssl.SSLContext:
        with self._lock:
            if self._ssl_ctx is None:
                self._ssl_ctx = ssl.create_default_context()
            return self._ssl_ctx

    def _make_connection(
        self,
        scheme: str,
        host: str,
        port: int,
        timeout_s: float,
    ) -> http.client.HTTPConnection:
        if scheme == "https":
            return http.client.HTTPSConnection(
                host, port, timeout=timeout_s, context=self._get_ssl_context()
            )
        return http.client.HTTPConnection(host, port, timeout=timeout_s)

    def _acquire(
        self,
        key: Tuple[str, str, int],
        timeout_s: float,
    ) -> Tuple[http.client.HTTPConnection, bool]:
        now = time.monotonic()
        stale: List[http.client.HTTPConnection] = []
        chosen: Optional[http.client.HTTPConnection] = None

        with self._lock:
            bucket = self._pools.get(key)
            if bucket:
                while bucket:
                    conn, ts = bucket.pop()  # LIFO: prefer warmest connection
                    if (now - ts) > self.idle_ttl_s or conn.sock is None:
                        stale.append(conn)
                    else:
                        chosen = conn
                        break
            if chosen is not None:
                self._stats["reused_connections"] += 1
            else:
                self._stats["fresh_connections"] += 1

        for old in stale:
            try:
                old.close()
            except Exception:
                pass

        if chosen is not None:
            chosen.timeout = timeout_s
            if chosen.sock is not None:
                try:
                    chosen.sock.settimeout(timeout_s)
                except Exception:
                    pass
            return chosen, True

        scheme, host, port = key
        return self._make_connection(scheme, host, port, timeout_s), False

    def _release(self, key: Tuple[str, str, int], conn: http.client.HTTPConnection) -> None:
        if conn.sock is None:
            try:
                conn.close()
            except Exception:
                pass
            return
        evicted: Optional[http.client.HTTPConnection] = None
        now = time.monotonic()
        with self._lock:
            bucket = self._pools.setdefault(key, collections.deque())
            while len(bucket) >= self.max_per_host:
                old_conn, _ = bucket.popleft()
                evicted = old_conn
                break
            bucket.append((conn, now))
        if evicted is not None:
            try:
                evicted.close()
            except Exception:
                pass

    def request(
        self,
        method: str,
        url: str,
        headers: Optional[Dict[str, str]] = None,
        body: Optional[bytes] = None,
        timeout_s: float = 15.0,
        max_redirects: int = 3,
        keep_alive: bool = True,
    ) -> Tuple[int, Dict[str, str], bytes, bool]:
        cur_method = (method or "GET").upper()
        cur_url = url
        cur_body = body
        reused_any = False

        for _hop in range(max_redirects + 1):
            parsed = urllib.parse.urlsplit(cur_url)
            scheme = (parsed.scheme or "https").lower()
            host = parsed.hostname or ""
            if not host:
                raise ValueError(f"Invalid URL (missing host): {cur_url}")
            port = parsed.port or (443 if scheme == "https" else 80)
            target_path = parsed.path or "/"
            if parsed.query:
                target_path = f"{target_path}?{parsed.query}"

            req_headers: Dict[str, str] = {}
            for k, v in (headers or {}).items():
                kl = str(k).lower()
                if kl == "host":
                    continue
                if kl == "connection":
                    continue
                req_headers[str(k)] = str(v)
            req_headers["Connection"] = "keep-alive" if keep_alive else "close"
            if not any(k.lower() == "accept-encoding" for k in req_headers):
                req_headers["Accept-Encoding"] = "gzip, deflate"
            if cur_body is not None and not any(k.lower() == "content-length" for k in req_headers):
                req_headers["Content-Length"] = str(len(cur_body))

            key = (scheme, host.lower(), int(port))
            with self._lock:
                self._stats["requests"] += 1

            status = 0
            resp_headers: Dict[str, str] = {}
            raw_bytes = b""

            for attempt in range(2):
                if keep_alive:
                    conn, reused = self._acquire(key, timeout_s)
                else:
                    conn, reused = self._make_connection(scheme, host.lower(), int(port), timeout_s), False
                    with self._lock:
                        self._stats["fresh_connections"] += 1
                if reused:
                    reused_any = True
                try:
                    conn.request(cur_method, target_path, body=cur_body, headers=req_headers)
                    resp = conn.getresponse()
                    status = int(resp.status)
                    raw_bytes = resp.read()
                    resp_headers = _extract_urllib_headers(resp.headers)
                    conn_hdr = str(resp.getheader("Connection") or "").lower()
                    reusable = keep_alive and (not resp.will_close) and ("close" not in conn_hdr)
                    if reusable:
                        self._release(key, conn)
                    else:
                        conn.close()
                    break
                except self._STALE_ERRORS:
                    try:
                        conn.close()
                    except Exception:
                        pass
                    if reused and attempt == 0:
                        with self._lock:
                            self._stats["stale_retries"] += 1
                        continue
                    raise

            if status in (301, 302, 303, 307, 308) and _hop < max_redirects:
                loc = next((v for k, v in resp_headers.items() if k.lower() == "location"), "")
                if loc:
                    cur_url = urllib.parse.urljoin(cur_url, loc)
                    if status == 303 or (status in (301, 302) and cur_method == "POST"):
                        cur_method = "GET"
                        cur_body = None
                    continue

            return status, resp_headers, raw_bytes, reused_any

        return status, resp_headers, raw_bytes, reused_any

    def stats(self) -> Dict[str, int]:
        with self._lock:
            idle = sum(len(b) for b in self._pools.values())
            out = dict(self._stats)
            out["idle_connections"] = idle
            return out

    def close_all(self) -> None:
        conns: List[http.client.HTTPConnection] = []
        with self._lock:
            for bucket in self._pools.values():
                while bucket:
                    c, _ = bucket.popleft()
                    conns.append(c)
            self._pools.clear()
        for c in conns:
            try:
                c.close()
            except Exception:
                pass


_DEFAULT_HTTP_POOL = _HttpConnectionPool(max_per_host=8, idle_ttl_s=30.0)
atexit.register(_DEFAULT_HTTP_POOL.close_all)


def _resolve_transport_spec(
    tool_entry: Dict[str, Any],
    override: Optional[Dict[str, Any]] = None,
) -> Dict[str, Any]:
    merged: Dict[str, Any] = {}
    if isinstance(tool_entry.get("app_transport"), dict):
        merged.update(tool_entry["app_transport"])
    contract = tool_entry.get("contract")
    if isinstance(contract, dict) and isinstance(contract.get("transport"), dict):
        merged.update(contract["transport"])
    if isinstance(override, dict):
        merged.update(override)

    keep_alive = True if merged.get("keep_alive") is None else bool(merged.get("keep_alive"))
    max_concurrency = max(1, min(12, int(merged.get("max_concurrency") or 6)))
    request_delay_ms = max(0, min(5000, int(merged.get("request_delay_ms") or 0)))
    raw_timeout = merged.get("timeout_s")
    timeout_s = max(1.0, min(120.0, float(raw_timeout))) if raw_timeout is not None else 15.0
    retry_on_429 = True if merged.get("retry_on_429") is None else bool(merged.get("retry_on_429"))
    return {
        "keep_alive": keep_alive,
        "max_concurrency": max_concurrency,
        "request_delay_ms": request_delay_ms,
        "timeout_s": timeout_s,
        "retry_on_429": retry_on_429,
    }


def _execute_http_out_of_process(
    pkg: str,
    proto_req: Dict[str, Any],
    base_headers: Dict[str, str],
    executed_by: str,
    timeout_s: float,
    cfg: Optional[Dict[str, str]] = None,
    pool: Optional[_HttpConnectionPool] = None,
    keep_alive: bool = True,
    sub_app_id: str = "",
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

    http_pool = pool or _DEFAULT_HTTP_POOL
    status, resp_headers, raw_bytes, _reused = http_pool.request(
        proto_req["method"],
        url,
        headers=merged_headers,
        body=data_bytes,
        timeout_s=timeout_s,
        keep_alive=keep_alive,
    )
    body_text = _decode_http_bytes(raw_bytes, resp_headers.get("Content-Encoding", ""))
    if 200 <= status < 300:
        _merge_response_cookies_into_snapshot(pkg, target_host, resp_headers, cfg, sub_app_id=sub_app_id)
    return {
        "success": 200 <= status < 300,
        "status_code": status,
        "headers": resp_headers,
        "body": body_text,
        "error": "" if 200 <= status < 300 else f"HTTP Error {status}",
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
    auth_spec: Optional[Dict[str, Any]] = None,
    sub_app_id: str = "",
) -> Dict[str, Any]:
    url = proto_req["url"]
    parsed_url = urllib.parse.urlparse(url)
    target_host = parsed_url.hostname or ""
    _snap_path, snap = load_auth_snapshot(pkg, cfg)
    snap_headers, _matched_host = _select_snapshot_headers(snap, target_host, sub_app_id=sub_app_id)
    auth_qps, qps_from_snap = _resolve_auth_query_params(
        pkg, target_host, auth_spec or {}, snap=snap, cfg=cfg, sub_app_id=sub_app_id
    )
    eff_req = _apply_auth_query_params(proto_req, auth_qps)
    if snap_headers or qps_from_snap:
        return _execute_http_out_of_process(
            pkg, eff_req, snap_headers, "auth-snapshot", timeout_s, cfg, sub_app_id=sub_app_id
        )

    captured_headers = _find_latest_captured_headers(
        pkg, eff_req.get("endpoint_key", ""), target_host, cfg
    )
    return _execute_http_out_of_process(
        pkg, eff_req, captured_headers, "replay-fallback", timeout_s, cfg, sub_app_id=sub_app_id
    )


def _execute_via_live_bridge(
    pkg: str,
    proto_req: Dict[str, Any],
    timeout_s: float,
    cfg: Optional[Dict[str, str]] = None,
    ping_first: bool = True,
    target_process: Optional[str] = None,
    sub_app_id: Optional[str] = None,
) -> Tuple[Optional[Dict[str, Any]], str]:
    ep = find_bridge_endpoint(pkg, cfg, target_process=target_process, sub_app_id=sub_app_id)
    if not ep:
        return None, "bridge_endpoint_not_found"
    if ping_first:
        try:
            pr = send_bridge_rpc(ep, "ping", timeout_s=1.2, connect_timeout_s=1.0)
            if not pr.get("ok"):
                return None, str(pr.get("error") or "bridge_ping_failed")
        except Exception as exc:
            if _poke_headless_provider(pkg):
                try:
                    pr = send_bridge_rpc(ep, "ping", timeout_s=1.5, connect_timeout_s=1.2)
                    if not pr.get("ok"):
                        return None, str(pr.get("error") or "bridge_ping_failed")
                except Exception as exc2:
                    return None, f"{type(exc2).__name__}: {exc2}"
            else:
                return None, f"{type(exc).__name__}: {exc}"
    rpc_req = dict(proto_req)
    rpc_req.pop("endpoint_key", None)
    rpc_req["timeout_ms"] = int(timeout_s * 1000)
    for attempt in range(2):
        try:
            rpc = send_bridge_rpc(ep, "execute", {"request": rpc_req}, timeout_s=timeout_s)
            if rpc.get("ok") and isinstance(rpc.get("response"), dict):
                return rpc["response"], ""
            return None, str(rpc.get("error") or "bridge_execute_failed")
        except Exception as exc:
            if attempt == 0 and isinstance(exc, (TimeoutError, socket.timeout, ConnectionRefusedError, ConnectionResetError)):
                if _poke_headless_provider(pkg):
                    continue
            return None, f"{type(exc).__name__}: {exc}"
    return None, "bridge_execute_failed"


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


# ---------------- Declarative Multi-Page Pagination Engine ----------------

_CURSOR_PARAM_HINTS = (
    "cursor", "next_cursor", "nextcursor", "next_token", "lastitem", "last_item",
    "last_id", "since_id", "max_id", "scroll_id",
)
_PAGE_PARAM_HINTS = ("page", "pageno", "page_no", "pagenum", "page_num")
_OFFSET_PARAM_HINTS = ("offset", "start")
_LIMIT_PARAM_HINTS = ("limit", "pagesize", "page_size", "count", "size")


def _infer_items_path(contract: Dict[str, Any]) -> str:
    rf = contract.get("response_format") if isinstance(contract.get("response_format"), dict) else {}
    if rf.get("items_path"):
        return str(rf["items_path"]).strip()
    proj = contract.get("response_projection")
    if isinstance(proj, list):
        for expr in proj:
            s = str(expr or "").strip()
            idx = s.find("[]")
            if idx > 0:
                return s[:idx]
            if idx == 0:
                return ""
    return "data"


def _resolve_pagination_spec(
    tool_entry: Dict[str, Any],
    strategy_override: Optional[str] = None,
    pagination_override: Optional[Dict[str, Any]] = None,
    transport_spec: Optional[Dict[str, Any]] = None,
) -> Dict[str, Any]:
    contract = tool_entry.get("contract") if isinstance(tool_entry.get("contract"), dict) else {}
    raw: Dict[str, Any] = {}
    if isinstance(contract.get("pagination"), dict):
        raw.update(contract["pagination"])
    if isinstance(pagination_override, dict):
        raw.update(pagination_override)
    rf = contract.get("response_format") if isinstance(contract.get("response_format"), dict) else {}
    schema = contract.get("input_schema") if isinstance(contract.get("input_schema"), dict) else {}
    props = schema.get("properties") if isinstance(schema.get("properties"), dict) else {}

    strategy = str(raw.get("strategy") or "").strip().lower()
    if strategy == "auto":
        strategy = ""
    page_param = str(raw.get("page_param") or "").strip()
    offset_param = str(raw.get("offset_param") or "").strip()
    limit_param = str(raw.get("limit_param") or "").strip()
    first_cursor_param = str(raw.get("first_cursor_param") or "").strip()
    next_cursor_param = str(raw.get("next_cursor_param") or "").strip()
    first_cursor_from = str(raw.get("first_cursor_from") or "").strip()
    next_cursor_from = str(raw.get("next_cursor_from") or "").strip()

    # Auto-infer pagination parameters from input_schema when omitted
    if strategy != "none" and not (page_param or offset_param or next_cursor_param):
        flagged_cursor = ""
        flagged_offset = ""
        flagged_page = ""
        for pname, pspec in props.items():
            low = pname.lower()
            is_pag = isinstance(pspec, dict) and bool(pspec.get("pagination"))
            if low in _CURSOR_PARAM_HINTS or (is_pag and ("cursor" in low or "token" in low or "last" in low)):
                if not flagged_cursor or is_pag:
                    flagged_cursor = pname
            elif low in _OFFSET_PARAM_HINTS:
                if not flagged_offset or is_pag:
                    flagged_offset = pname
            elif low in _PAGE_PARAM_HINTS or is_pag:
                if not flagged_page or is_pag:
                    flagged_page = pname
            if not limit_param and low in _LIMIT_PARAM_HINTS:
                limit_param = pname

        if flagged_cursor:
            next_cursor_param = flagged_cursor
            if not strategy:
                strategy = "cursor_sequential"
            if not next_cursor_from:
                if flagged_cursor.lower() in ("lastitem", "last_item", "last_id", "max_id"):
                    next_cursor_from = "last_item.id"
                else:
                    next_cursor_from = f"data.{flagged_cursor}"
            if flagged_page:
                page_param = flagged_page
        elif flagged_offset:
            offset_param = flagged_offset
            if not strategy:
                strategy = "page_parallel"
        else:
            page_param = flagged_page or "page"
            if not strategy:
                strategy = "page_parallel"

    if not strategy:
        strategy = "cursor_sequential" if next_cursor_param else "page_parallel"
    if strategy_override and strategy_override.strip().lower() in ("page_parallel", "cursor_sequential", "none"):
        strategy = strategy_override.strip().lower()

    start_page = int(raw.get("start_page") if raw.get("start_page") is not None else 1)
    if raw.get("start_page") is None and page_param and isinstance(props.get(page_param), dict):
        d = props[page_param].get("default")
        if isinstance(d, int):
            start_page = d

    start_offset = int(raw.get("start_offset") if raw.get("start_offset") is not None else 0)
    page_size = int(raw.get("page_size") or 0)
    if page_size <= 0 and limit_param and isinstance(props.get(limit_param), dict):
        d = props[limit_param].get("default")
        if isinstance(d, int) and d > 0:
            page_size = d
    if page_size <= 0:
        page_size = 20

    items_path = (
        str(raw["items_path"]).strip()
        if "items_path" in raw and raw["items_path"] is not None
        else _infer_items_path(contract)
    )
    item_filter = (
        raw.get("item_filter")
        if isinstance(raw.get("item_filter"), dict)
        else (rf.get("filter") if isinstance(rf.get("filter"), dict) else {})
    )
    dedup_key = str(raw.get("dedup_key") if raw.get("dedup_key") is not None else "id").strip()
    default_conc = int((transport_spec or {}).get("max_concurrency") or 6)
    max_conc = max(1, min(12, int(raw.get("max_concurrency") or default_conc)))

    raw_json_parse_fields = rf.get("json_parse_fields") if isinstance(rf.get("json_parse_fields"), list) else contract.get("json_parse_fields")
    json_parse_fields = (
        [str(x).strip() for x in raw_json_parse_fields if str(x).strip()]
        if isinstance(raw_json_parse_fields, list)
        else []
    )

    return {
        "strategy": strategy,
        "page_param": page_param,
        "start_page": start_page,
        "offset_param": offset_param,
        "start_offset": start_offset,
        "limit_param": limit_param,
        "page_size": page_size,
        "items_path": items_path,
        "json_parse_fields": json_parse_fields,
        "item_filter": item_filter,
        "dedup_key": dedup_key,
        "max_concurrency": max_conc,
        "first_cursor_param": first_cursor_param,
        "next_cursor_param": next_cursor_param,
        "first_cursor_from": first_cursor_from,
        "next_cursor_from": next_cursor_from,
    }


def _extract_page_items(body_text: str, pag_spec: Dict[str, Any]) -> Tuple[List[Any], Any]:
    if not body_text:
        return [], None
    try:
        parsed = json.loads(body_text)
    except Exception:
        return [], None
    json_parse_fields = pag_spec.get("json_parse_fields") or []
    if json_parse_fields:
        parsed = response_formatter.expand_json_fields(parsed, json_parse_fields)
    items_path = pag_spec.get("items_path", "")
    raw_items = response_formatter.resolve_items_path(parsed, items_path) if items_path else parsed
    if not isinstance(raw_items, list):
        return [], parsed
    filt = pag_spec.get("item_filter") or {}
    if filt:
        return [it for it in raw_items if response_formatter.matches_filter(it, filt)], parsed
    return list(raw_items), parsed


def _item_dedup_token(item: Any, dedup_key: str) -> Tuple[str, str]:
    if dedup_key and isinstance(item, dict):
        val = response_formatter.resolve_dot_path(item, dedup_key)
        if val is not None and str(val) != "":
            return ("k", str(val))
    try:
        return ("j", json.dumps(item, sort_keys=True, ensure_ascii=False))
    except Exception:
        return ("s", repr(item))


def _extract_cursor_value(parsed: Any, filtered_items: List[Any], expr: str) -> Optional[str]:
    if not expr:
        return None
    val: Any = None
    if expr.startswith("last_item."):
        if filtered_items:
            val = response_formatter.resolve_dot_path(filtered_items[-1], expr[len("last_item."):])
    elif expr.startswith("first_item."):
        if filtered_items:
            val = response_formatter.resolve_dot_path(filtered_items[0], expr[len("first_item."):])
    else:
        val = response_formatter.resolve_dot_path(parsed, expr)
    if val is None:
        return None
    s = str(val).strip()
    return s if s else None


def _build_merged_synthetic_payload(
    first_parsed: Any,
    items_path: str,
    merged_items: List[Any],
) -> Any:
    if not items_path:
        return merged_items
    base: Dict[str, Any] = dict(first_parsed) if isinstance(first_parsed, dict) else {}
    parts = [p for p in items_path.split(".") if p]
    if any(p.endswith("[]") for p in parts[:-1]):
        cur: Any = base
        for p in parts[:-1]:
            is_arr = p.endswith("[]")
            key = p[:-2] if is_arr else p
            if is_arr:
                holder: Dict[str, Any] = {}
                cur[key] = [holder]
                cur = holder
            else:
                nxt = cur.get(key)
                if not isinstance(nxt, dict):
                    nxt = {}
                    cur[key] = nxt
                cur = nxt
        last_key = parts[-1][:-2] if parts[-1].endswith("[]") else parts[-1]
        cur[last_key] = merged_items
        return base
    response_formatter.set_nested(base, items_path, merged_items)
    return base


def _call_tool_multipage(
    match: Dict[str, Any],
    base_params: Dict[str, Any],
    pages: int,
    concurrency: int,
    pagination_strategy: str,
    mode: str,
    format_mode: str,
    max_items: Optional[int],
    timeout_s: float,
    keep_alive: bool,
    headless_wait_sec: int,
    conf: Dict[str, str],
    pagination_override: Optional[Dict[str, Any]] = None,
    transport_override: Optional[Dict[str, Any]] = None,
    process: Optional[str] = None,
    _save_sample: Optional[bool] = None,
) -> Dict[str, Any]:
    t0 = time.monotonic()
    tool_name = match["name"]
    pkg = match["package_name"]
    sub_app_id = str(match.get("sub_app_id") or "").strip()
    target_process = (process or match.get("target_process") or "").strip() or None
    auth_spec = _resolve_auth_spec(match)
    transport_spec = _resolve_transport_spec(match, override=transport_override)
    pag_spec = _resolve_pagination_spec(
        match,
        strategy_override=None if pagination_strategy == "auto" else pagination_strategy,
        pagination_override=pagination_override,
        transport_spec=transport_spec,
    )
    eff_timeout_s = timeout_s if timeout_s != 15.0 else transport_spec["timeout_s"]
    http_keep_alive = transport_spec["keep_alive"]
    request_delay_s = transport_spec["request_delay_ms"] / 1000.0
    retry_on_429 = transport_spec["retry_on_429"]

    if pag_spec["strategy"] == "none":
        single = call_tool(
            tool_name,
            params=base_params,
            mode=mode,
            format_mode=format_mode,
            max_items=max_items,
            timeout_s=eff_timeout_s,
            keep_alive=keep_alive,
            headless_wait_sec=headless_wait_sec,
            pages=1,
            cfg=conf,
            _save_sample=_save_sample,
        )
        single["pagination"] = {
            "strategy": "none",
            "pages_requested": pages,
            "pages_fetched": 1,
            "concurrency": 1,
            "stopped_reason": "pagination_disabled_for_tool",
            "elapsed_ms": int((time.monotonic() - t0) * 1000),
            "rate_limited_retries": 0,
        }
        return single

    # Validate base params with first page index injected so required page params validate cleanly
    def build_page_params(idx: int, first_cursor: Optional[str] = None, next_cursor: Optional[str] = None) -> Dict[str, Any]:
        p = dict(base_params)
        if pag_spec["offset_param"]:
            start_off = int(base_params.get(pag_spec["offset_param"], pag_spec["start_offset"]))
            p_size = int(base_params.get(pag_spec["limit_param"], pag_spec["page_size"])) if pag_spec["limit_param"] else pag_spec["page_size"]
            p[pag_spec["offset_param"]] = start_off + idx * p_size
            if pag_spec["limit_param"] and pag_spec["limit_param"] not in p:
                p[pag_spec["limit_param"]] = p_size
        elif pag_spec["page_param"]:
            start_p = int(base_params.get(pag_spec["page_param"], pag_spec["start_page"]))
            p[pag_spec["page_param"]] = start_p + idx
        if idx > 0:
            if pag_spec["first_cursor_param"] and first_cursor is not None:
                p[pag_spec["first_cursor_param"]] = first_cursor
            if pag_spec["next_cursor_param"] and next_cursor is not None:
                p[pag_spec["next_cursor_param"]] = next_cursor
        return p

    try:
        sample_proto = _validate_and_build_call(match, build_page_params(0))
    except ValueError as ve:
        return {"ok": False, "error": str(ve), "tool": tool_name, "package": pkg}

    target_host = urllib.parse.urlparse(sample_proto["url"]).hostname or ""
    norm_mode = (mode or "auto").strip().lower()
    tier = auth_spec["tier"]
    strategy = pag_spec["strategy"]

    eff_concurrency = 1 if strategy == "cursor_sequential" else max(
        1, min(pages, concurrency if concurrency > 0 else pag_spec["max_concurrency"], 12)
    )

    headless_woken = False
    headless_stopped = False
    bridge_active = False
    escalated_once = False
    escalation_reason = ""
    execution_mode = ""

    def ensure_bridge_ready() -> Tuple[bool, str]:
        nonlocal headless_woken, bridge_active
        ep = find_bridge_endpoint(pkg, conf, target_process=target_process, sub_app_id=sub_app_id)
        if ep:
            try:
                pr = send_bridge_rpc(ep, "ping", timeout_s=1.2, connect_timeout_s=1.0)
                if pr.get("ok"):
                    bridge_active = True
                    return True, ""
            except Exception:
                pass
        if norm_mode == "bridge":
            return False, "bridge_unavailable"
        wres = wake_headless(pkg, wait_sec=headless_wait_sec, cfg=conf)
        if not wres.get("ok") or not wres.get("bridge_ready"):
            return False, str(wres.get("error") or "bridge_not_ready_after_wake")
        if bool(wres.get("woken")) and wres.get("method") != "already_running":
            headless_woken = True
        bridge_active = True
        return True, ""

    def resolve_out_of_process_headers() -> Tuple[Dict[str, str], Dict[str, str], str, bool]:
        _, snap = load_auth_snapshot(pkg, conf)
        snap_hdrs, _ = _select_snapshot_headers(snap, target_host, sub_app_id=sub_app_id)
        auth_qps, qps_from_snap = _resolve_auth_query_params(
            pkg, target_host, auth_spec, snap=snap, cfg=conf, sub_app_id=sub_app_id
        )
        if snap_hdrs or qps_from_snap:
            updated_ms = int((snap or {}).get("updated_at_ms") or 0)
            age_s = max(0, (int(time.time() * 1000) - updated_ms) // 1000) if updated_ms > 0 else 999999
            return snap_hdrs, auth_qps, "auth_snapshot", (age_s < 1800)
        legacy = _find_latest_captured_headers(pkg, sample_proto.get("endpoint_key", ""), target_host, conf)
        return legacy, auth_qps, "replay_fallback", False

    def fetch_single_page(
        page_params: Dict[str, Any],
        use_bridge: bool,
        headers_override: Optional[Dict[str, str]] = None,
        source_mode: str = "auth_snapshot",
        auth_qps_override: Optional[Dict[str, str]] = None,
    ) -> Tuple[Dict[str, Any], str, int]:
        pt0 = time.monotonic()
        preq = _validate_and_build_call(match, page_params)
        if use_bridge:
            resp, err = _execute_via_live_bridge(
                pkg,
                preq,
                timeout_s=timeout_s,
                cfg=conf,
                ping_first=False,
                target_process=target_process,
                sub_app_id=sub_app_id,
            )
            ms = int((time.monotonic() - pt0) * 1000)
            if resp is None:
                return {"success": False, "status_code": 0, "body": "", "error": err, "executed_by": "host-bridge"}, (
                    "headless_wake_bridge" if headless_woken else "host_bridge"
                ), ms
            return resp, ("headless_wake_bridge" if headless_woken else "host_bridge"), ms

        eff_preq = _apply_auth_query_params(preq, auth_qps_override or {})
        exec_by = "auth-snapshot" if source_mode == "auth_snapshot" else "replay-fallback"
        try:
            resp = _execute_http_out_of_process(
                pkg,
                eff_preq,
                headers_override or {},
                exec_by,
                eff_timeout_s,
                conf,
                keep_alive=http_keep_alive,
                sub_app_id=sub_app_id,
            )
        except Exception as exc:
            resp = {
                "success": False,
                "status_code": 0,
                "headers": {},
                "body": "",
                "error": f"{type(exc).__name__}: {exc}",
                "executed_by": exec_by,
            }
        ms = int((time.monotonic() - pt0) * 1000)
        return resp, source_mode, ms

    def escalate_auth_once(
        first_page_params: Dict[str, Any],
        reason: str,
    ) -> Tuple[Optional[Dict[str, Any]], str, int, Dict[str, str], Dict[str, str], str]:
        nonlocal escalated_once, escalation_reason
        escalated_once = True
        escalation_reason = reason

        # Try out-of-process refresh_tool first when configured
        if auth_spec["refresh_tool"] and auth_spec["refresh_tool"] != tool_name:
            ref_res = call_tool(
                auth_spec["refresh_tool"],
                params={},
                mode="snapshot",
                format_mode="raw",
                timeout_s=timeout_s,
                cfg=conf,
                _is_refresh_attempt=True,
            )
            if ref_res.get("ok"):
                new_hdrs, new_qps, new_src, _ = resolve_out_of_process_headers()
                if new_hdrs or new_qps:
                    r, em, ms = fetch_single_page(
                        first_page_params,
                        use_bridge=False,
                        headers_override=new_hdrs,
                        source_mode=new_src,
                        auth_qps_override=new_qps,
                    )
                    if not _is_auth_error_response(r, auth_spec):
                        return r, em, ms, new_hdrs, new_qps, new_src

        if tier == "snapshot_only" or norm_mode in ("snapshot", "replay"):
            return None, "", 0, {}, {}, ""

        ok_b, b_err = ensure_bridge_ready()
        if not ok_b:
            return None, "", 0, {}, {}, b_err

        r, em, ms = fetch_single_page(first_page_params, use_bridge=True)
        # Re-read auth_snapshot.json refreshed by the bridge call for subsequent fast Keep-Alive pages
        refreshed_hdrs, refreshed_qps, refreshed_src, _ = resolve_out_of_process_headers()
        return r, em, ms, refreshed_hdrs, refreshed_qps, refreshed_src

    merged_items: List[Any] = []
    seen_tokens = set()
    total_items_raw = 0
    per_page_telemetry: List[Dict[str, Any]] = []
    first_parsed: Any = None
    last_resp: Optional[Dict[str, Any]] = None
    stopped_reason = "reached_requested_pages"
    rate_limited_retries = 0

    def record_page_result(
        page_label: int,
        resp: Dict[str, Any],
        page_ms: int,
    ) -> Tuple[List[Any], Any, int, bool]:
        nonlocal total_items_raw, first_parsed, last_resp
        last_resp = resp
        status = int(resp.get("status_code") or 0)
        items, parsed = _extract_page_items(str(resp.get("body") or ""), pag_spec)
        if first_parsed is None and parsed is not None:
            first_parsed = parsed
        total_items_raw += len(items)
        new_count = 0
        for item in items:
            tok = _item_dedup_token(item, pag_spec["dedup_key"])
            if tok not in seen_tokens:
                seen_tokens.add(tok)
                merged_items.append(item)
                new_count += 1
        per_page_telemetry.append({
            "page": page_label,
            "status": status,
            "items": len(items),
            "new_items": new_count,
            "ms": page_ms,
        })
        ok_http = bool(resp.get("success")) and not _is_auth_error_response(resp, auth_spec)
        return items, parsed, new_count, ok_http

    try:
        is_rpc_req = _is_rpc_protocol_request(sample_proto)
        use_bridge_only = (
            is_rpc_req
            or norm_mode in ("bridge", "headless")
            or (norm_mode == "auto" and tier == "bridge_required")
        )
        if use_bridge_only:
            ok_b, b_err = ensure_bridge_ready()
            if not ok_b:
                return {
                    "ok": False,
                    "error": f"Bridge/headless unavailable for {pkg}: {b_err}",
                    "tool": tool_name,
                    "package": pkg,
                    "execution_mode": "headless_wake_bridge" if norm_mode != "bridge" else "host_bridge",
                    "headless_woken": headless_woken,
                    "headless_stopped": False,
                    "auth_snapshot_version": _format_snapshot_version(load_auth_snapshot(pkg, conf)[1]),
                }
            execution_mode = "headless_wake_bridge" if headless_woken else "host_bridge"

        if strategy == "cursor_sequential":
            cur_hdrs, cur_qps, cur_src, _ = ({}, {}, "", False) if use_bridge_only else resolve_out_of_process_headers()
            first_cursor_val: Optional[str] = None
            next_cursor_val: Optional[str] = None
            seen_cursors = set()

            for idx in range(pages):
                if idx > 0 and request_delay_s > 0:
                    time.sleep(request_delay_s)
                p_params = build_page_params(idx, first_cursor_val, next_cursor_val)
                page_label = pag_spec["start_page"] + idx

                if use_bridge_only:
                    resp, em, p_ms = fetch_single_page(p_params, use_bridge=True)
                elif cur_hdrs or cur_qps:
                    resp, em, p_ms = fetch_single_page(
                        p_params,
                        use_bridge=False,
                        headers_override=cur_hdrs,
                        source_mode=cur_src,
                        auth_qps_override=cur_qps,
                    )
                elif norm_mode in ("snapshot", "replay"):
                    resp, em, p_ms = fetch_single_page(
                        p_params,
                        use_bridge=False,
                        headers_override={},
                        source_mode="replay_fallback",
                        auth_qps_override=cur_qps,
                    )
                else:
                    # No snapshot headers yet -> escalate once on first page
                    esc_resp, esc_em, esc_ms, new_hdrs, new_qps, new_src = escalate_auth_once(p_params, "no_auth_snapshot")
                    if esc_resp is not None:
                        resp, em, p_ms = esc_resp, esc_em, esc_ms
                        if new_hdrs or new_qps:
                            cur_hdrs, cur_qps, cur_src = new_hdrs, new_qps, new_src
                        else:
                            use_bridge_only = True
                    else:
                        resp, em, p_ms = fetch_single_page(
                            p_params,
                            use_bridge=False,
                            headers_override={},
                            source_mode="replay_fallback",
                            auth_qps_override=cur_qps,
                        )

                if retry_on_429 and int(resp.get("status_code") or 0) == 429:
                    rate_limited_retries += 1
                    time.sleep(max(0.25, request_delay_s))
                    resp, em, p_ms = fetch_single_page(
                        p_params,
                        use_bridge=use_bridge_only,
                        headers_override=cur_hdrs,
                        source_mode=cur_src or "replay_fallback",
                        auth_qps_override=cur_qps,
                    )

                if not use_bridge_only and _is_auth_error_response(resp, auth_spec) and not escalated_once and norm_mode == "auto":
                    esc_resp, esc_em, esc_ms, new_hdrs, new_qps, new_src = escalate_auth_once(
                        p_params, f"auth_error(status={resp.get('status_code', 0)})"
                    )
                    if esc_resp is not None:
                        resp, em, p_ms = esc_resp, esc_em, esc_ms
                        if new_hdrs or new_qps:
                            cur_hdrs, cur_qps, cur_src = new_hdrs, new_qps, new_src
                        else:
                            use_bridge_only = True

                execution_mode = em or execution_mode
                items, parsed, new_count, ok_http = record_page_result(page_label, resp, p_ms)
                if not ok_http:
                    stopped_reason = f"http_error_{resp.get('status_code', 0)}"
                    break
                if len(items) == 0:
                    stopped_reason = "empty_page"
                    break
                if new_count == 0:
                    stopped_reason = "duplicate_page"
                    break

                if idx + 1 < pages:
                    if pag_spec["first_cursor_from"] and first_cursor_val is None:
                        first_cursor_val = _extract_cursor_value(parsed, items, pag_spec["first_cursor_from"])
                    if pag_spec["next_cursor_from"]:
                        cand_next = _extract_cursor_value(parsed, items, pag_spec["next_cursor_from"])
                        if not cand_next:
                            stopped_reason = "no_next_cursor"
                            break
                        if cand_next in seen_cursors:
                            stopped_reason = "cursor_repeated"
                            break
                        seen_cursors.add(cand_next)
                        next_cursor_val = cand_next

        else:
            # strategy == "page_parallel"
            cur_hdrs, cur_qps, cur_src, is_warm = ({}, {}, "", False) if use_bridge_only else resolve_out_of_process_headers()
            remaining_indices = list(range(pages))

            # If snapshot is missing/cold under auto mode, warm page 0 first so we don't fire
            # N doomed requests in parallel before escalating auth.
            if not use_bridge_only and norm_mode == "auto" and not is_warm and remaining_indices:
                idx0 = remaining_indices.pop(0)
                p0 = build_page_params(idx0)
                page_label0 = pag_spec["start_page"] + idx0
                if cur_hdrs or cur_qps:
                    r0, em0, ms0 = fetch_single_page(
                        p0,
                        use_bridge=False,
                        headers_override=cur_hdrs,
                        source_mode=cur_src,
                        auth_qps_override=cur_qps,
                    )
                    if _is_auth_error_response(r0, auth_spec) and not escalated_once:
                        er, eem, ems, nh, nq, ns = escalate_auth_once(p0, f"auth_error(status={r0.get('status_code', 0)})")
                        if er is not None:
                            r0, em0, ms0 = er, eem, ems
                            if nh or nq:
                                cur_hdrs, cur_qps, cur_src = nh, nq, ns
                            else:
                                use_bridge_only = True
                else:
                    er, eem, ems, nh, nq, ns = escalate_auth_once(p0, "no_auth_snapshot")
                    if er is not None:
                        r0, em0, ms0 = er, eem, ems
                        if nh or nq:
                            cur_hdrs, cur_qps, cur_src = nh, nq, ns
                        else:
                            use_bridge_only = True
                    else:
                        r0, em0, ms0 = fetch_single_page(
                            p0,
                            use_bridge=False,
                            headers_override={},
                            source_mode="replay_fallback",
                            auth_qps_override=cur_qps,
                        )

                execution_mode = em0 or execution_mode
                items0, _p0, new0, ok0 = record_page_result(page_label0, r0, ms0)
                if not ok0:
                    stopped_reason = f"http_error_{r0.get('status_code', 0)}"
                    remaining_indices = []
                elif len(items0) == 0:
                    stopped_reason = "empty_page"
                    remaining_indices = []
                elif new0 == 0:
                    stopped_reason = "duplicate_page"
                    remaining_indices = []

            # Fetch remaining pages in parallel waves with adaptive 429 downshift
            pos = 0
            active_conc = eff_concurrency
            wave_num = 0
            while pos < len(remaining_indices):
                if wave_num > 0 and request_delay_s > 0:
                    time.sleep(request_delay_s)
                wave_num += 1
                wave = remaining_indices[pos : pos + active_conc]
                pos += len(wave)

                def _run_one(idx: int) -> Tuple[int, Dict[str, Any], str, int]:
                    pp = build_page_params(idx)
                    r, em, ms = fetch_single_page(
                        pp,
                        use_bridge=use_bridge_only,
                        headers_override=cur_hdrs,
                        source_mode=cur_src or "replay_fallback",
                        auth_qps_override=cur_qps,
                    )
                    return idx, r, em, ms

                wave_results: Dict[int, Tuple[Dict[str, Any], str, int]] = {}
                if len(wave) == 1:
                    i0, r, em, ms = _run_one(wave[0])
                    wave_results[i0] = (r, em, ms)
                else:
                    with concurrent.futures.ThreadPoolExecutor(max_workers=len(wave)) as pool_exec:
                        futs = [pool_exec.submit(_run_one, idx) for idx in wave]
                        for fut in futs:
                            i_res, r, em, ms = fut.result()
                            wave_results[i_res] = (r, em, ms)

                # Adaptive HTTP 429 backoff and concurrency downshift
                if retry_on_429:
                    rl_indices = [
                        idx for idx in wave if int(wave_results[idx][0].get("status_code") or 0) == 429
                    ]
                    if rl_indices:
                        active_conc = max(1, active_conc // 2)
                        rate_limited_retries += len(rl_indices)
                        time.sleep(max(0.25, request_delay_s))
                        if active_conc == 1 or len(rl_indices) == 1:
                            for ri in rl_indices:
                                if request_delay_s > 0:
                                    time.sleep(request_delay_s)
                                _, rr, rem, rms = _run_one(ri)
                                wave_results[ri] = (rr, rem, rms)
                        else:
                            with concurrent.futures.ThreadPoolExecutor(max_workers=min(active_conc, len(rl_indices))) as rl_exec:
                                rlfuts = [rl_exec.submit(_run_one, ri) for ri in rl_indices]
                                for rlf in rlfuts:
                                    ri_r, rr, rem, rms = rlf.result()
                                    wave_results[ri_r] = (rr, rem, rms)

                # If ANY page in this wave hit an auth error (e.g. warm snapshot just expired),
                # escalate ONCE and retry failed pages concurrently!
                if not use_bridge_only and norm_mode == "auto" and not escalated_once:
                    failed_indices = [
                        idx for idx in wave if _is_auth_error_response(wave_results[idx][0], auth_spec)
                    ]
                    if failed_indices:
                        first_fail = failed_indices[0]
                        first_status = wave_results[first_fail][0].get("status_code", 0)
                        er, eem, ems, nh, nq, ns = escalate_auth_once(
                            build_page_params(first_fail),
                            f"auth_error(status={first_status})",
                        )
                        if er is not None:
                            wave_results[first_fail] = (er, eem, ems)
                            if nh or nq:
                                cur_hdrs, cur_qps, cur_src = nh, nq, ns
                            else:
                                use_bridge_only = True
                            retry_rest = failed_indices[1:]
                            if retry_rest:
                                with concurrent.futures.ThreadPoolExecutor(max_workers=len(retry_rest)) as retry_exec:
                                    rfuts = [
                                        retry_exec.submit(
                                            lambda ix: (
                                                ix,
                                                *fetch_single_page(
                                                    build_page_params(ix),
                                                    use_bridge=use_bridge_only,
                                                    headers_override=cur_hdrs,
                                                    source_mode=cur_src or "auth_snapshot",
                                                    auth_qps_override=cur_qps,
                                                ),
                                            ),
                                            ix,
                                        )
                                        for ix in retry_rest
                                    ]
                                    for rf in rfuts:
                                        ix_r, rr, rem, rms = rf.result()
                                        if not use_bridge_only and _is_auth_error_response(rr, auth_spec) and bridge_active:
                                            rr, rem, rms = fetch_single_page(build_page_params(ix_r), use_bridge=True)
                                        wave_results[ix_r] = (rr, rem, rms)

                # Merge wave in strict page order and check early-stop conditions
                stop_after_wave = False
                for idx in wave:
                    resp, em, p_ms = wave_results[idx]
                    if em:
                        execution_mode = em
                    page_label = pag_spec["start_page"] + idx
                    items, _parsed, new_count, ok_http = record_page_result(page_label, resp, p_ms)
                    if not ok_http:
                        stopped_reason = f"http_error_{resp.get('status_code', 0)}"
                        stop_after_wave = True
                    elif len(items) == 0:
                        stopped_reason = "empty_page"
                        stop_after_wave = True
                    elif new_count == 0:
                        stopped_reason = "duplicate_page"
                        stop_after_wave = True
                if stop_after_wave:
                    break
    finally:
        if headless_woken and auth_spec["stop_after_headless"] and not keep_alive and pkg not in _NEVER_AUTO_STOP_PACKAGES:
            try:
                sres = stop_headless(pkg, cfg=conf)
                headless_stopped = bool(sres.get("ok"))
            except Exception:
                headless_stopped = False

    elapsed_ms = int((time.monotonic() - t0) * 1000)
    rf = match["contract"].get("response_format") if isinstance(match["contract"].get("response_format"), dict) else {}
    if max_items is not None:
        effective_max_items: Optional[int] = max_items
    else:
        per_page_cap = int(rf.get("max_items") or response_formatter.DEFAULT_MAX_ITEMS)
        effective_max_items = max(pages * per_page_cap, 200)

    merged_payload = _build_merged_synthetic_payload(first_parsed, pag_spec["items_path"], merged_items)
    formatted = response_formatter.format_response(
        merged_payload,
        tool_contract=match["contract"],
        format_mode=format_mode,
        max_items_override=effective_max_items,
    )

    any_ok = any(200 <= p["status"] < 300 for p in per_page_telemetry)
    _, latest_snap = load_auth_snapshot(pkg, conf)
    out: Dict[str, Any] = {
        "ok": any_ok and (len(merged_items) > 0 or stopped_reason == "empty_page"),
        "tool": tool_name,
        "package": pkg,
        "execution_mode": execution_mode or ("headless_wake_bridge" if headless_woken else "auth_snapshot"),
        "headless_woken": headless_woken,
        "headless_stopped": headless_stopped,
        "auth_snapshot_version": _format_snapshot_version(latest_snap),
        "status_code": per_page_telemetry[0]["status"] if per_page_telemetry else 0,
        "executed_by": (last_resp or {}).get("executed_by", ""),
        "pagination": {
            "strategy": strategy,
            "pages_requested": pages,
            "pages_fetched": len(per_page_telemetry),
            "concurrency": eff_concurrency,
            "total_items_raw": total_items_raw,
            "unique_items": len(merged_items),
            "stopped_reason": stopped_reason,
            "elapsed_ms": elapsed_ms,
            "rate_limited_retries": rate_limited_retries,
            "per_page": per_page_telemetry,
        },
        "format": formatted,
    }
    if escalation_reason:
        out["escalation_reason"] = escalation_reason
    if not out["ok"] and last_resp and last_resp.get("error"):
        out["error"] = last_resp["error"]

    if response_sample_store.should_save_sample(_save_sample) and per_page_telemetry:
        try:
            sample_id = response_sample_store.record_call_sample(
                tool_name=tool_name,
                package_name=pkg,
                endpoint_key=str(match["contract"].get("endpoint_key") or ""),
                method=str(match["contract"].get("method") or ""),
                status_code=out["status_code"],
                execution_mode=out["execution_mode"],
                params=base_params,
                raw_body=merged_payload,
                formatted=formatted,
                tool_contract=match["contract"],
                pages_fetched=len(per_page_telemetry),
                pagination_summary={
                    "strategy": strategy,
                    "pages_requested": pages,
                    "pages_fetched": len(per_page_telemetry),
                    "total_items_raw": total_items_raw,
                    "unique_items": len(merged_items),
                    "stopped_reason": stopped_reason,
                },
                cfg=conf,
            )
            if sample_id:
                out["sample_id"] = sample_id
        except Exception:
            pass
    return out


def call_tool(
    tool_name: str,
    params: Optional[Dict[str, Any]] = None,
    mode: str = "auto",
    format_mode: str = "auto",
    max_items: Optional[int] = None,
    timeout_s: float = 15.0,
    keep_alive: bool = False,
    headless_wait_sec: int = 6,
    pages: int = 1,
    concurrency: int = 0,
    pagination_strategy: str = "auto",
    process: Optional[str] = None,
    cfg: Optional[Dict[str, str]] = None,
    _is_refresh_attempt: bool = False,
    _save_sample: Optional[bool] = None,
) -> Dict[str, Any]:
    conf = cfg or get_config()
    all_tools = load_all_tools(cfg=conf)
    match = next((t for t in all_tools if t["name"] == tool_name), None)
    if match is None:
        return {"ok": False, "error": f"Tool not found: {tool_name}"}

    clamped_pages = max(1, min(20, int(pages or 1)))
    if clamped_pages > 1:
        return _call_tool_multipage(
            match=match,
            base_params=params or {},
            pages=clamped_pages,
            concurrency=max(0, min(12, int(concurrency or 0))),
            pagination_strategy=pagination_strategy or "auto",
            mode=mode,
            format_mode=format_mode,
            max_items=max_items,
            timeout_s=timeout_s,
            keep_alive=keep_alive,
            headless_wait_sec=headless_wait_sec,
            conf=conf,
            process=process,
            _save_sample=_save_sample,
        )

    pkg = match["package_name"]
    sub_app_id = str(match.get("sub_app_id") or "").strip()
    target_process = (process or match.get("target_process") or "").strip() or None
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
        b_resp, b_err = _execute_via_live_bridge(
            pkg,
            proto_req,
            timeout_s=timeout_s,
            cfg=conf,
            ping_first=True,
            target_process=target_process,
            sub_app_id=sub_app_id,
        )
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
            h_resp, h_err = _execute_via_live_bridge(
                pkg,
                proto_req,
                timeout_s=timeout_s,
                cfg=conf,
                ping_first=False,
                target_process=target_process,
                sub_app_id=sub_app_id,
            )
            if h_resp is not None:
                return h_resp, ("headless_wake_bridge" if woken_now else "host_bridge"), ""
            return None, "", f"bridge_after_wake_failed: {h_err}"
        finally:
            if headless_woken and auth_spec["stop_after_headless"] and not keep_alive and pkg not in _NEVER_AUTO_STOP_PACKAGES:
                try:
                    sres = stop_headless(pkg, cfg=conf)
                    headless_stopped = bool(sres.get("ok"))
                except Exception:
                    headless_stopped = False

    norm_mode = (mode or "auto").strip().lower()
    is_rpc_req = _is_rpc_protocol_request(proto_req)
    if is_rpc_req and norm_mode in ("snapshot", "replay"):
        norm_mode = "bridge"

    if norm_mode in ("snapshot", "replay"):
        _sp, snap = load_auth_snapshot(pkg, conf)
        snap_headers, _ = _select_snapshot_headers(snap, target_host, sub_app_id=sub_app_id)
        auth_qps, qps_from_snap = _resolve_auth_query_params(
            pkg, target_host, auth_spec, snap=snap, cfg=conf, sub_app_id=sub_app_id
        )
        eff_req = _apply_auth_query_params(proto_req, auth_qps)
        if snap_headers or qps_from_snap:
            raw_resp = _execute_http_out_of_process(
                pkg, eff_req, snap_headers, "auth-snapshot", timeout_s, conf, sub_app_id=sub_app_id
            )
            execution_mode = "auth_snapshot"
        else:
            legacy_headers = _find_latest_captured_headers(pkg, eff_req.get("endpoint_key", ""), target_host, conf)
            raw_resp = _execute_http_out_of_process(
                pkg, eff_req, legacy_headers, "replay-fallback", timeout_s, conf, sub_app_id=sub_app_id
            )
            execution_mode = "replay_fallback"

    elif norm_mode == "bridge":
        raw_resp, bridge_error = _execute_via_live_bridge(
            pkg,
            proto_req,
            timeout_s=timeout_s,
            cfg=conf,
            ping_first=False,
            target_process=target_process,
            sub_app_id=sub_app_id,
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
        if tier == "bridge_required" or is_rpc_req:
            escalation_reason = "rpc_requires_live_bridge" if is_rpc_req else "tier_bridge_required"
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
            snap_headers, _ = _select_snapshot_headers(snap, target_host, sub_app_id=sub_app_id)
            auth_qps, qps_from_snap = _resolve_auth_query_params(
                pkg, target_host, auth_spec, snap=snap, cfg=conf, sub_app_id=sub_app_id
            )
            eff_req = _apply_auth_query_params(proto_req, auth_qps)
            need_escalation = False
            step1_resp: Optional[Dict[str, Any]] = None
            step1_mode = ""

            if snap_headers or qps_from_snap:
                # Step 1a: Zero-process passive auth_snapshot.json replay
                try:
                    step1_resp = _execute_http_out_of_process(
                        pkg, eff_req, snap_headers, "auth-snapshot", timeout_s, conf, sub_app_id=sub_app_id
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
                    pkg,
                    proto_req,
                    timeout_s=timeout_s,
                    cfg=conf,
                    ping_first=True,
                    target_process=target_process,
                    sub_app_id=sub_app_id,
                )
                if b_resp is not None:
                    raw_resp = b_resp
                    execution_mode = "host_bridge"
                else:
                    bridge_error = b_err
                    legacy_headers = _find_latest_captured_headers(
                        pkg, eff_req.get("endpoint_key", ""), target_host, conf
                    )
                    if legacy_headers or auth_qps:
                        try:
                            step1_resp = _execute_http_out_of_process(
                                pkg, eff_req, legacy_headers, "replay-fallback", timeout_s, conf, sub_app_id=sub_app_id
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
                        _save_sample=False,
                    )
                    if ref_res.get("ok"):
                        _sp2, snap2 = load_auth_snapshot(pkg, conf)
                        snap2_headers, _ = _select_snapshot_headers(snap2, target_host, sub_app_id=sub_app_id)
                        auth_qps2, qps2_from_snap = _resolve_auth_query_params(
                            pkg, target_host, auth_spec, snap=snap2, cfg=conf, sub_app_id=sub_app_id
                        )
                        eff_req2 = _apply_auth_query_params(proto_req, auth_qps2)
                        if snap2_headers or qps2_from_snap:
                            try:
                                retry_resp = _execute_http_out_of_process(
                                    pkg, eff_req2, snap2_headers, "auth-snapshot", timeout_s, conf, sub_app_id=sub_app_id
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
                    raw_resp = _execute_via_replay(
                        pkg, proto_req, timeout_s=timeout_s, cfg=conf, auth_spec=auth_spec, sub_app_id=sub_app_id
                    )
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

    if response_sample_store.should_save_sample(_save_sample) and (
        raw_resp.get("status_code", 0) or raw_resp.get("body")
    ):
        try:
            sample_id = response_sample_store.record_call_sample(
                tool_name=tool_name,
                package_name=pkg,
                endpoint_key=str(match["contract"].get("endpoint_key") or ""),
                method=str(match["contract"].get("method") or ""),
                status_code=int(raw_resp.get("status_code") or 0),
                execution_mode=execution_mode,
                params=params or {},
                raw_body=raw_resp.get("body", ""),
                formatted=formatted,
                tool_contract=match["contract"],
                pages_fetched=1,
                cfg=conf,
            )
            if sample_id:
                out["sample_id"] = sample_id
        except Exception:
            pass
    return out


# ---------------- Empirical Pagination & Throughput Prober ----------------

_PROBE_LIST_CANDIDATES = (
    "",
    "data",
    "data.items",
    "data.list",
    "data.feeds",
    "data.records",
    "data.results",
    "items",
    "list",
    "results",
    "records",
    "feeds",
)
_PROBE_DEDUP_CANDIDATES = (
    "id", "note_id", "feed_id", "item_id", "mid", "uid", "uuid", "key", "entityId",
)
_PROBE_RESP_CURSOR_FIELDS = (
    "next_cursor", "nextCursor", "cursor", "next_token", "nextToken",
    "last_id", "max_id", "scroll_id", "offset",
)
_FIRST_CURSOR_PARAM_HINTS = ("firstitem", "first_item", "first_id", "since_id")


def _discover_list_path_and_dedup_key(
    parsed: Any,
    contract: Dict[str, Any],
) -> Tuple[Optional[str], List[Any], str]:
    rf = contract.get("response_format") if isinstance(contract.get("response_format"), dict) else {}
    pag = contract.get("pagination") if isinstance(contract.get("pagination"), dict) else {}
    filt = (
        pag.get("item_filter")
        if isinstance(pag.get("item_filter"), dict)
        else (rf.get("filter") if isinstance(rf.get("filter"), dict) else {})
    )

    preferred: List[str] = []
    for p in (pag.get("items_path"), rf.get("items_path"), _infer_items_path(contract)):
        if p is not None:
            s = str(p).strip()
            if s not in preferred:
                preferred.append(s)
    for p in _PROBE_LIST_CANDIDATES:
        if p not in preferred:
            preferred.append(p)

    found_path: Optional[str] = None
    found_items: List[Any] = []
    for cand in preferred:
        val = response_formatter.resolve_dot_path(parsed, cand) if cand else parsed
        if isinstance(val, list) and len(val) > 0:
            filtered = [x for x in val if response_formatter.matches_filter(x, filt)] if filt else list(val)
            if filtered:
                found_path = cand
                found_items = filtered
                break
            if found_path is None:
                found_path = cand
                found_items = list(val)

    # Shallow fallback scan if standard paths missed
    if found_path is None and isinstance(parsed, dict):
        best_len = 0
        for k, v in parsed.items():
            if isinstance(v, list) and len(v) > best_len and isinstance(v[0], dict):
                found_path = str(k)
                found_items = list(v)
                best_len = len(v)
            elif isinstance(v, dict):
                for k2, v2 in v.items():
                    if isinstance(v2, list) and len(v2) > best_len and isinstance(v2[0], dict):
                        found_path = f"{k}.{k2}"
                        found_items = list(v2)
                        best_len = len(v2)

    dedup_key = str(pag.get("dedup_key") or "").strip()
    if not dedup_key:
        first_dict = next((x for x in found_items if isinstance(x, dict)), None)
        if first_dict:
            for dk in _PROBE_DEDUP_CANDIDATES:
                if dk in first_dict and first_dict[dk] not in (None, ""):
                    dedup_key = dk
                    break
        if not dedup_key:
            dedup_key = "id"

    return found_path, found_items, dedup_key


def _discover_response_cursor_path(parsed: Any) -> str:
    if not isinstance(parsed, dict):
        return ""
    containers: List[Tuple[str, Dict[str, Any]]] = [("", parsed)]
    for sub in ("data", "meta", "page_info", "pageInfo", "pagination"):
        val = parsed.get(sub)
        if isinstance(val, dict):
            containers.append((f"{sub}.", val))
    for prefix, obj in containers:
        for cf in _PROBE_RESP_CURSOR_FIELDS:
            v = obj.get(cf)
            if v is not None and str(v).strip() != "" and not isinstance(v, (dict, list)):
                return f"{prefix}{cf}"
    return ""


def probe_tool_pagination(
    tool_name: str,
    params: Optional[Dict[str, Any]] = None,
    sample_pages: int = 3,
    max_concurrency: int = 6,
    mode: str = "auto",
    apply: bool = False,
    disable: bool = False,
    timeout_s: float = 15.0,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    """Empirically benchmarks candidate pagination strategies against a live tool endpoint
    and recommends (optionally applying) the optimal verified pagination & transport spec."""
    conf = cfg or get_config()
    all_tools = load_all_tools(cfg=conf)
    match = next((t for t in all_tools if t["name"] == tool_name), None)
    if match is None:
        return {"ok": False, "error": f"Tool not found: {tool_name}"}

    pkg = match["package_name"]
    contract = match["contract"]
    now_ms = int(time.time() * 1000)

    if disable:
        rec_pag: Dict[str, Any] = {
            "strategy": "none",
            "verified": True,
            "probed_at_ms": now_ms,
        }
        applied_res: Optional[Dict[str, Any]] = None
        if apply:
            applied_res = refine_tool_format(
                tool_name, pagination=rec_pag, do_sync_settled=False, cfg=conf
            )
        return {
            "ok": True,
            "tool": tool_name,
            "package": pkg,
            "candidates": [],
            "recommended_pagination": rec_pag,
            "reason": "explicitly_disabled",
            "applied": bool(applied_res and applied_res.get("ok")),
            "applied_path": (applied_res or {}).get("path", ""),
        }

    clamped_pages = max(2, min(5, int(sample_pages or 3)))
    clamped_max_conc = max(1, min(12, int(max_concurrency or 6)))
    base_params = dict(params or {})

    # 1. Baseline page 1 fetch (also performs auth warmup once if needed)
    bt0 = time.monotonic()
    base_res = call_tool(
        tool_name,
        params=base_params,
        mode=mode,
        format_mode="raw",
        timeout_s=timeout_s,
        cfg=conf,
        _save_sample=False,
    )
    base_ms = int((time.monotonic() - bt0) * 1000)
    if not base_res.get("ok"):
        return {
            "ok": False,
            "tool": tool_name,
            "package": pkg,
            "error": base_res.get("error") or f"Baseline page 1 failed (status={base_res.get('status_code', 0)})",
            "baseline_page1": {
                "status_code": base_res.get("status_code", 0),
                "ms": base_ms,
            },
        }

    base_data = base_res.get("format", {}).get("data")
    items_path, page1_items, dedup_key = _discover_list_path_and_dedup_key(base_data, contract)
    baseline_info = {
        "status_code": base_res.get("status_code", 200),
        "items": len(page1_items),
        "items_path": items_path if items_path is not None else "",
        "dedup_key": dedup_key,
        "ms": base_ms,
    }

    if items_path is None or len(page1_items) == 0:
        rec_pag = {"strategy": "none", "verified": True, "probed_at_ms": now_ms}
        applied_res = (
            refine_tool_format(tool_name, pagination=rec_pag, do_sync_settled=False, cfg=conf)
            if apply
            else None
        )
        return {
            "ok": True,
            "tool": tool_name,
            "package": pkg,
            "baseline_page1": baseline_info,
            "candidates": [],
            "recommended_pagination": rec_pag,
            "recommended_transport": {"keep_alive": True, "max_concurrency": 1, "request_delay_ms": 0, "retry_on_429": True},
            "reason": "no_list_items_detected",
            "applied": bool(applied_res and applied_res.get("ok")),
            "applied_path": (applied_res or {}).get("path", ""),
        }

    # 2. Discover schema & response parameters for candidate strategies
    schema = contract.get("input_schema") if isinstance(contract.get("input_schema"), dict) else {}
    props = schema.get("properties") if isinstance(schema.get("properties"), dict) else {}
    rf = contract.get("response_format") if isinstance(contract.get("response_format"), dict) else {}
    existing_pag = contract.get("pagination") if isinstance(contract.get("pagination"), dict) else {}

    page_param = str(existing_pag.get("page_param") or "").strip()
    offset_param = str(existing_pag.get("offset_param") or "").strip()
    limit_param = str(existing_pag.get("limit_param") or "").strip()
    first_cursor_param = str(existing_pag.get("first_cursor_param") or "").strip()
    next_cursor_param = str(existing_pag.get("next_cursor_param") or "").strip()

    for pname, pspec in props.items():
        low = pname.lower()
        if not page_param and low in _PAGE_PARAM_HINTS:
            page_param = pname
        if not offset_param and low in _OFFSET_PARAM_HINTS:
            offset_param = pname
        if not limit_param and low in _LIMIT_PARAM_HINTS:
            limit_param = pname
        if not first_cursor_param and low in _FIRST_CURSOR_PARAM_HINTS:
            first_cursor_param = pname
        if not next_cursor_param and low in _CURSOR_PARAM_HINTS and low not in _FIRST_CURSOR_PARAM_HINTS:
            next_cursor_param = pname

    resp_cursor_path = _discover_response_cursor_path(base_data)
    item_filter = (
        existing_pag.get("item_filter")
        if isinstance(existing_pag.get("item_filter"), dict)
        else (rf.get("filter") if isinstance(rf.get("filter"), dict) else {})
    )

    def _run_candidate(
        label: str,
        pag_cfg: Dict[str, Any],
        conc: int,
        trans_override: Dict[str, Any],
    ) -> Dict[str, Any]:
        res = _call_tool_multipage(
            match=match,
            base_params=base_params,
            pages=clamped_pages,
            concurrency=conc,
            pagination_strategy=pag_cfg["strategy"],
            mode=mode,
            format_mode="raw",
            max_items=0,
            timeout_s=timeout_s,
            keep_alive=False,
            headless_wait_sec=6,
            conf=conf,
            pagination_override=pag_cfg,
            transport_override=trans_override,
            _save_sample=False,
        )
        pinfo = res.get("pagination") or {}
        per_page = pinfo.get("per_page") or []
        pages_ok = sum(1 for p in per_page if 200 <= int(p.get("status") or 0) < 300)
        rl_429 = sum(1 for p in per_page if int(p.get("status") or 0) == 429)
        dup_pages = sum(
            1 for p in per_page
            if int(p.get("items") or 0) > 0 and int(p.get("new_items") or 0) == 0
        )
        uniq = int(pinfo.get("unique_items") or 0)
        elapsed = max(1, int(pinfo.get("elapsed_ms") or 1))
        ips = round((uniq * 1000.0) / elapsed, 2)

        if rl_429 > 0:
            verdict = "rate_limited"
        elif pages_ok == 0:
            verdict = "error"
        elif dup_pages > 0:
            verdict = "duplicate_pages"
        elif uniq <= len(page1_items):
            verdict = "no_additional_items"
        else:
            verdict = "valid"

        return {
            "label": label,
            "strategy": pag_cfg["strategy"],
            "concurrency": conc,
            "pages_fetched": int(pinfo.get("pages_fetched") or 0),
            "pages_ok": pages_ok,
            "rate_limited": rl_429,
            "total_items_raw": int(pinfo.get("total_items_raw") or 0),
            "unique_items": uniq,
            "duplicate_pages": dup_pages,
            "stopped_reason": str(pinfo.get("stopped_reason") or ""),
            "elapsed_ms": elapsed,
            "items_per_sec": ips,
            "verdict": verdict,
            "_pag_cfg": pag_cfg,
            "_trans_cfg": trans_override,
        }

    candidates: List[Dict[str, Any]] = []
    any_parallel_dup = False
    any_parallel_429 = False

    # Candidate A: page_parallel (when page_param or offset_param is available)
    if page_param or offset_param:
        base_par_cfg: Dict[str, Any] = {
            "strategy": "page_parallel",
            "items_path": items_path,
            "dedup_key": dedup_key,
        }
        if item_filter:
            base_par_cfg["item_filter"] = item_filter
        if offset_param:
            base_par_cfg["offset_param"] = offset_param
            if limit_param:
                base_par_cfg["limit_param"] = limit_param
            base_par_cfg["page_size"] = len(page1_items)
        else:
            base_par_cfg["page_param"] = page_param
            base_par_cfg["start_page"] = int(base_params.get(page_param, existing_pag.get("start_page") or 1))

        c_hi = min(clamped_pages, clamped_max_conc)
        conc_levels = [c_hi]
        if clamped_pages >= 5 and c_hi > 3:
            conc_levels = [3, c_hi]

        for c in conc_levels:
            cfg_c = dict(base_par_cfg)
            cfg_c["max_concurrency"] = c
            cand = _run_candidate(
                f"page_parallel(c={c})",
                cfg_c,
                conc=c,
                trans_override={"keep_alive": True, "max_concurrency": c, "request_delay_ms": 0, "retry_on_429": False},
            )
            candidates.append(cand)
            if cand["duplicate_pages"] > 0:
                any_parallel_dup = True
            if cand["rate_limited"] > 0:
                any_parallel_429 = True
                break

    # Candidate B: cursor_sequential (when cursor param/response field exists OR parallel had duplicates)
    should_try_cursor = bool(next_cursor_param or resp_cursor_path or any_parallel_dup)
    if should_try_cursor and (next_cursor_param or resp_cursor_path):
        cur_param = next_cursor_param or resp_cursor_path.split(".")[-1]
        cur_from = str(existing_pag.get("next_cursor_from") or "").strip()
        if not cur_from:
            if cur_param.lower() in ("lastitem", "last_item", "last_id", "max_id") or not resp_cursor_path:
                cur_from = f"last_item.{dedup_key}"
            else:
                cur_from = resp_cursor_path

        cur_cfg: Dict[str, Any] = {
            "strategy": "cursor_sequential",
            "items_path": items_path,
            "dedup_key": dedup_key,
            "next_cursor_param": cur_param,
            "next_cursor_from": cur_from,
            "max_concurrency": 1,
        }
        if item_filter:
            cur_cfg["item_filter"] = item_filter
        if page_param:
            cur_cfg["page_param"] = page_param
            cur_cfg["start_page"] = int(base_params.get(page_param, existing_pag.get("start_page") or 1))
        if first_cursor_param:
            cur_cfg["first_cursor_param"] = first_cursor_param
            cur_cfg["first_cursor_from"] = str(existing_pag.get("first_cursor_from") or f"first_item.{dedup_key}")

        cand_cur = _run_candidate(
            "cursor_sequential(c=1)",
            cur_cfg,
            conc=1,
            trans_override={"keep_alive": True, "max_concurrency": 1, "request_delay_ms": 0, "retry_on_429": True},
        )
        candidates.append(cand_cur)

    # Candidate C: polite sequential pacing if parallel hit HTTP 429
    if any_parallel_429 and (page_param or offset_param):
        seq_cfg: Dict[str, Any] = {
            "strategy": "page_parallel",
            "items_path": items_path,
            "dedup_key": dedup_key,
            "max_concurrency": 1,
        }
        if item_filter:
            seq_cfg["item_filter"] = item_filter
        if offset_param:
            seq_cfg["offset_param"] = offset_param
            if limit_param:
                seq_cfg["limit_param"] = limit_param
            seq_cfg["page_size"] = len(page1_items)
        else:
            seq_cfg["page_param"] = page_param
            seq_cfg["start_page"] = int(base_params.get(page_param, existing_pag.get("start_page") or 1))

        cand_seq = _run_candidate(
            "page_sequential_paced(c=1,delay=150ms)",
            seq_cfg,
            conc=1,
            trans_override={"keep_alive": True, "max_concurrency": 1, "request_delay_ms": 150, "retry_on_429": True},
        )
        candidates.append(cand_seq)

    # 3. Deterministic correctness-first selection
    valid = [c for c in candidates if c["verdict"] == "valid"]
    recommended_transport: Dict[str, Any] = {
        "keep_alive": True,
        "max_concurrency": 1,
        "request_delay_ms": 0,
        "retry_on_429": True,
    }
    if valid:
        best_unique = max(c["unique_items"] for c in valid)
        top_tier = [c for c in valid if c["unique_items"] >= best_unique * 0.95]
        winner = min(top_tier, key=lambda c: (c["elapsed_ms"], -c["items_per_sec"]))
        rec_pag = dict(winner["_pag_cfg"])
        rec_pag["verified"] = True
        rec_pag["probed_at_ms"] = now_ms
        w_trans = winner["_trans_cfg"]
        recommended_transport = {
            "keep_alive": True,
            "max_concurrency": int(winner["concurrency"]),
            "request_delay_ms": int(w_trans.get("request_delay_ms") or 0),
            "retry_on_429": True,
        }
        reason = (
            f"selected {winner['label']}: {winner['unique_items']} unique items "
            f"in {winner['elapsed_ms']}ms ({winner['items_per_sec']} items/s, 0 dup pages, 0 429s)"
        )
    else:
        rec_pag = {"strategy": "none", "verified": True, "probed_at_ms": now_ms}
        reason = "no_candidate_yielded_additional_unique_items_without_errors"

    applied_res = None
    if apply:
        applied_res = refine_tool_format(
            tool_name,
            pagination=rec_pag,
            transport=recommended_transport,
            do_sync_settled=False,
            cfg=conf,
        )

    public_candidates = [
        {k: v for k, v in c.items() if not k.startswith("_")}
        for c in candidates
    ]
    return {
        "ok": True,
        "tool": tool_name,
        "package": pkg,
        "baseline_page1": baseline_info,
        "candidates": public_candidates,
        "recommended_pagination": rec_pag,
        "recommended_transport": recommended_transport,
        "reason": reason,
        "applied": bool(applied_res and applied_res.get("ok")),
        "applied_path": (applied_res or {}).get("path", ""),
    }


# ---------------- Contract Upsert & Format Refinement ----------------


def put_contract(
    doc: Dict[str, Any],
    filename: Optional[str] = None,
    target: str = "adb",
    do_sync_settled: bool = True,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    conf = cfg or get_config()
    if not isinstance(doc, dict):
        raise ValueError("Contract payload must be a JSON object")

    norm_target = "module" if target == "module" else "adb"
    adb_dir = conf.get("adb_tools_dir") or conf.get("sdcard_tools_dir") or DEFAULT_ADB_TOOLS_DIR
    dst_dir = Path(conf["tools_dir"] if norm_target == "module" else adb_dir)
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

    result: Dict[str, Any] = {"ok": True, "path": str(dst), "source": norm_target, "name": fname}
    if do_sync_settled:
        result["settled_sync"] = sync_settled_endpoints(cfg=conf)
    return result


def refine_tool_format(
    tool_name: str,
    response_format: Optional[Dict[str, Any]] = None,
    response_projection: Optional[List[str]] = None,
    description: Optional[str] = None,
    pagination: Optional[Dict[str, Any]] = None,
    transport: Optional[Dict[str, Any]] = None,
    do_sync_settled: bool = True,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    conf = cfg or get_config()
    if response_format is not None and not isinstance(response_format, dict):
        return {"ok": False, "error": "response_format must be a JSON object"}
    if response_projection is not None and not isinstance(response_projection, list):
        return {"ok": False, "error": "response_projection must be a JSON array of path strings"}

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
                if response_projection is not None:
                    item["response_projection"] = [str(x) for x in response_projection]
                if description is not None:
                    item["description"] = description
                if pagination is not None:
                    item["pagination"] = pagination
                if transport is not None:
                    item["transport"] = transport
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


# ---------------- Response Sample Inspection & Offline Format Dry-Run ----------------


def list_response_samples(
    tool_name: Optional[str] = None,
    package_name: Optional[str] = None,
    limit: int = 20,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    conf = cfg or get_config()
    return response_sample_store.list_samples(
        tool_name=tool_name,
        package_name=package_name,
        limit=limit,
        cfg=conf,
    )


def show_response_sample(
    tool_or_sample_id: str,
    sample_id: Optional[str] = None,
    section: str = "summary",
    max_chars: int = response_sample_store.DEFAULT_SHOW_MAX_CHARS,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    conf = cfg or get_config()
    sample = response_sample_store.load_sample(
        tool_or_sample_id,
        sample_id=sample_id,
        cfg=conf,
    )
    if sample is None:
        detail = f"{tool_or_sample_id} (sample_id={sample_id})" if sample_id else str(tool_or_sample_id)
        return {"ok": False, "error": f"Sample not found: {detail}"}

    actual_tool = str(sample.get("tool") or "")
    all_tools = load_all_tools(cfg=conf)
    match = next((t for t in all_tools if t["name"] == actual_tool), None)
    tool_contract = match["contract"] if match is not None else None
    return response_sample_store.inspect_response_sample(
        sample,
        tool_contract=tool_contract,
        section=section,
        max_chars=max_chars,
    )


def test_response_sample_format(
    tool_name: str,
    sample_id: Optional[str] = None,
    response_format: Optional[Dict[str, Any]] = None,
    response_projection: Optional[List[str]] = None,
    format_mode: str = "auto",
    apply: bool = False,
    description: Optional[str] = None,
    do_sync_settled: bool = True,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    conf = cfg or get_config()
    if response_format is None and response_projection is None:
        return {"ok": False, "error": "Provide at least one of response_format (--format-json) or response_projection (--projection-json)"}

    sample = response_sample_store.load_sample(
        tool_name,
        sample_id=sample_id,
        cfg=conf,
    )
    if sample is None:
        detail = f"{tool_name} (sample_id={sample_id})" if sample_id else str(tool_name)
        return {"ok": False, "error": f"Sample not found: {detail}"}

    actual_tool = str(sample.get("tool") or tool_name)
    all_tools = load_all_tools(cfg=conf)
    match = next((t for t in all_tools if t["name"] == actual_tool), None)
    if match is None:
        if apply:
            return {"ok": False, "error": f"Tool not found in contracts: {actual_tool}"}
        base_contract: Dict[str, Any] = {"name": actual_tool}
        snap = sample.get("contract_snapshot")
        if isinstance(snap, dict):
            base_contract.update(snap)
    else:
        base_contract = match["contract"]

    res = response_sample_store.test_format_on_sample(
        sample,
        tool_contract=base_contract,
        response_format=response_format,
        response_projection=response_projection,
        format_mode=format_mode,
    )
    if not res.get("ok"):
        return res

    if apply:
        apply_res = refine_tool_format(
            actual_tool,
            response_format=response_format,
            response_projection=response_projection,
            description=description,
            do_sync_settled=do_sync_settled,
            cfg=conf,
        )
        res["applied"] = bool(apply_res.get("ok"))
        res["applied_path"] = str(apply_res.get("path") or "")
        res["apply_result"] = apply_res
        if not apply_res.get("ok"):
            res["ok"] = False
            res["error"] = str(apply_res.get("error") or "Failed to apply contract update")
    return res


def clear_response_samples(
    tool_name: Optional[str] = None,
    package_name: Optional[str] = None,
    clear_all: bool = False,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    conf = cfg or get_config()
    return response_sample_store.clear_samples(
        tool_name=tool_name,
        package_name=package_name,
        clear_all=clear_all,
        cfg=conf,
    )


def distill_package(
    pkg: str,
    out_path: Optional[str] = None,
    install: bool = False,
    do_sync_settled: bool = False,
    sub_app: Optional[str] = None,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    conf = cfg or get_config()
    if not is_valid_package(pkg):
        raise ValueError(f"Invalid package name: {pkg}")

    existing_dirs = [d for d in resolve_capture_dirs(pkg, conf) if d.is_dir()]
    if not existing_dirs:
        return {"ok": False, "error": f"No capture directory found for {pkg}"}

    records, malformed = distill_ndjson.load_ndjson_paths(existing_dirs)
    eff_sub = (sub_app or "").strip()
    draft = distill_ndjson.distill_records(records, sub_app_filter=eff_sub or None)
    draft["malformed_lines_skipped"] = malformed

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
    if eff_sub:
        result["sub_app_id"] = eff_sub
    if install:
        fname = f"{pkg}__{eff_sub}.json" if eff_sub else f"{pkg}.json"
        result["installed"] = put_contract(
            draft, filename=fname, target="adb", do_sync_settled=do_sync_settled, cfg=conf
        )
    elif do_sync_settled:
        result["settled_sync"] = sync_settled_endpoints(target_pkg=pkg, cfg=conf)
    return result


def import_capture_file(
    input_path: str,
    pkg: str,
    sub_app_id: str = "",
    sub_app_name: str = "",
    fmt: str = "auto",
    update_auth_snapshot: bool = False,
    distill_out: Optional[str] = None,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    """Imports an external HAR/mitm-jsonl/NDJSON capture into AHA's capture directory."""
    conf = cfg or get_config()
    if not is_valid_package(pkg):
        return {"ok": False, "error": f"Invalid package name: {pkg}"}

    cap_dirs = resolve_capture_dirs(pkg, conf)
    chosen_dir = next((d for d in cap_dirs if d.is_dir()), cap_dirs[0])
    return capture_importer.import_capture(
        input_path,
        pkg,
        sub_app_id=sub_app_id,
        sub_app_name=sub_app_name,
        fmt=fmt,
        update_auth_snapshot=update_auth_snapshot,
        distill_out=distill_out,
        capture_dir=chosen_dir,
    )


# ---------------- Streaming Media Fetcher ----------------

_MEDIA_CHUNK_BYTES = 65536
_MEDIA_STRIPPED_HEADERS = frozenset({
    "host",
    "content-length",
    "content-type",
    "connection",
    "accept-encoding",
    "transfer-encoding",
    "te",
    "upgrade",
    "range",
    "if-none-match",
    "if-modified-since",
    "keep-alive",
    "proxy-connection",
    "expect",
    ":method",
    ":path",
    ":scheme",
    ":authority",
})
_MEDIA_SAFE_CROSS_HOST_HEADERS = frozenset({
    "user-agent",
    "accept-language",
    "referer",
    "origin",
    "accept",
})
_DEFAULT_MEDIA_REFERERS = {
    "tv.danmaku.bili": "https://www.bilibili.com/",
}


def _put_header_ci(headers: Dict[str, str], key: str, value: str) -> None:
    kl = key.lower()
    for existing in list(headers.keys()):
        if existing.lower() == kl:
            headers.pop(existing, None)
    headers[key] = value


def _load_app_media_headers(
    pkg: str,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, str]:
    out: Dict[str, str] = {}
    if not pkg:
        return out
    for _src, path in list_contract_files(cfg):
        try:
            doc = json.loads(path.read_text(encoding="utf-8"))
        except Exception:
            continue
        if not isinstance(doc, dict):
            continue
        root_mh = doc.get("media_headers") if isinstance(doc.get("media_headers"), dict) else {}
        if isinstance(doc.get("apps"), list):
            for app_obj in doc["apps"]:
                if not isinstance(app_obj, dict):
                    continue
                apkg = str(app_obj.get("package_name") or app_obj.get("package") or path.stem)
                if apkg != pkg:
                    continue
                for k, v in root_mh.items():
                    if v is not None and str(v).strip():
                        _put_header_ci(out, str(k).strip(), str(v).strip())
                app_mh = app_obj.get("media_headers") if isinstance(app_obj.get("media_headers"), dict) else {}
                for k, v in app_mh.items():
                    if v is not None and str(v).strip():
                        _put_header_ci(out, str(k).strip(), str(v).strip())
        else:
            apkg = str(doc.get("package_name") or doc.get("package") or path.stem)
            if apkg == pkg:
                for k, v in root_mh.items():
                    if v is not None and str(v).strip():
                        _put_header_ci(out, str(k).strip(), str(v).strip())
    return out


def _select_media_headers(
    target_host: str,
    app: Optional[str] = None,
    referer: Optional[str] = None,
    cfg: Optional[Dict[str, str]] = None,
) -> Dict[str, str]:
    headers: Dict[str, str] = {}
    if app:
        _sp, snap = load_auth_snapshot(app, cfg)
        snap_hdrs, _matched = _select_snapshot_headers(snap, target_host)
        if snap_hdrs:
            for k, v in snap_hdrs.items():
                if k.lower() not in _MEDIA_STRIPPED_HEADERS and v:
                    _put_header_ci(headers, k, v)
        elif isinstance(snap, dict) and isinstance(snap.get("hosts"), dict):
            # Media CDN host often uses a separate domain (e.g. *.bilivideo.com); reuse only
            # safe non-credential headers (such as User-Agent) from the newest host snapshot.
            best_entry: Optional[Dict[str, Any]] = None
            best_ts = -1
            for hentry in snap["hosts"].values():
                if not isinstance(hentry, dict):
                    continue
                raw_h = hentry.get("headers")
                if not isinstance(raw_h, dict) or not raw_h:
                    continue
                ts = int(hentry.get("updated_at_ms") or 0)
                if ts >= best_ts:
                    best_entry = raw_h
                    best_ts = ts
            if best_entry:
                for k, v in best_entry.items():
                    kl = str(k).strip().lower()
                    if kl in _MEDIA_SAFE_CROSS_HOST_HEADERS and v is not None and str(v).strip():
                        _put_header_ci(headers, str(k).strip(), str(v).strip())

        for k, v in _load_app_media_headers(app, cfg).items():
            if k.lower() not in _MEDIA_STRIPPED_HEADERS and v:
                _put_header_ci(headers, k, v)

        if not any(k.lower() == "referer" for k in headers) and app in _DEFAULT_MEDIA_REFERERS:
            _put_header_ci(headers, "Referer", _DEFAULT_MEDIA_REFERERS[app])

    if referer is not None and str(referer).strip():
        _put_header_ci(headers, "Referer", str(referer).strip())

    _put_header_ci(headers, "Accept-Encoding", "identity")
    _put_header_ci(headers, "Connection", "close")
    return headers


def fetch_media(
    url: str,
    out_path: str,
    app: Optional[str] = None,
    referer: Optional[str] = None,
    max_mb: int = 200,
    timeout_s: float = 60.0,
    cfg: Optional[Dict[str, str]] = None,
    max_bytes: Optional[int] = None,
    max_redirects: int = 5,
) -> Dict[str, Any]:
    """Stream-downloads a media URL in 64 KiB chunks to a temp file and atomically renames to out_path."""
    t0 = time.monotonic()
    conf = cfg or get_config()
    raw_url = str(url or "").strip()
    parsed0 = urllib.parse.urlsplit(raw_url)
    initial_host = parsed0.hostname or ""

    def _fail(msg: str, status_code: int = 0, content_type: str = "", host: str = "") -> Dict[str, Any]:
        return {
            "ok": False,
            "error": msg,
            "out_path": str(out_path or ""),
            "bytes": 0,
            "content_type": content_type,
            "status_code": status_code,
            "elapsed_ms": int((time.monotonic() - t0) * 1000),
            "url_host": host or initial_host,
        }

    if parsed0.scheme.lower() not in ("http", "https") or not initial_host:
        return _fail(f"Invalid media URL: {raw_url}")
    if not str(out_path or "").strip():
        return _fail("Output path (--out) is required")
    if app and not is_valid_package(app):
        return _fail(f"Invalid package name: {app}")

    eff_max_bytes = int(max_bytes) if max_bytes is not None else int(max_mb) * 1024 * 1024
    if eff_max_bytes <= 0:
        return _fail("max_mb must be positive")
    eff_timeout = max(1.0, float(timeout_s or 60.0))

    dst = Path(out_path)
    dst.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = dst.parent / f".{dst.name}.tmp.{os.getpid()}.{time.time_ns()}"

    req_headers = _select_media_headers(initial_host, app=app, referer=referer, cfg=conf)
    cur_url = raw_url
    cur_host = initial_host
    ssl_ctx: Optional[ssl.SSLContext] = None
    conn: Optional[http.client.HTTPConnection] = None

    try:
        for _hop in range(max_redirects + 1):
            parsed = urllib.parse.urlsplit(cur_url)
            scheme = (parsed.scheme or "").lower()
            host = parsed.hostname or ""
            if scheme not in ("http", "https") or not host:
                return _fail(f"Invalid redirect URL: {cur_url}", host=cur_host)
            cur_host = host
            port = parsed.port or (443 if scheme == "https" else 80)
            target_path = parsed.path or "/"
            if parsed.query:
                target_path = f"{target_path}?{parsed.query}"

            if scheme == "https":
                if ssl_ctx is None:
                    ssl_ctx = ssl.create_default_context()
                conn = http.client.HTTPSConnection(host, port, timeout=eff_timeout, context=ssl_ctx)
            else:
                conn = http.client.HTTPConnection(host, port, timeout=eff_timeout)

            conn.request("GET", target_path, headers=req_headers)
            resp = conn.getresponse()
            status = int(resp.status)
            content_type = str(resp.getheader("Content-Type") or "").strip()

            if status in (301, 302, 303, 307, 308) and _hop < max_redirects:
                loc = str(resp.getheader("Location") or "").strip()
                conn.close()
                conn = None
                if loc:
                    next_url = urllib.parse.urljoin(cur_url, loc)
                    next_host = urllib.parse.urlsplit(next_url).hostname or ""
                    if next_host and _parent_domain(next_host) != _parent_domain(cur_host):
                        req_headers = {
                            k: v
                            for k, v in req_headers.items()
                            if k.lower() in (_MEDIA_SAFE_CROSS_HOST_HEADERS | {"accept-encoding", "connection"})
                        }
                    cur_url = next_url
                    continue
                return _fail(f"HTTP {status} redirect without Location header", status_code=status, content_type=content_type, host=cur_host)

            if not (200 <= status < 300):
                conn.close()
                conn = None
                return _fail(f"HTTP Error {status}", status_code=status, content_type=content_type, host=cur_host)

            cl_raw = str(resp.getheader("Content-Length") or "").strip()
            if cl_raw.isdigit() and int(cl_raw) > eff_max_bytes:
                conn.close()
                conn = None
                return _fail(
                    f"Media size ({int(cl_raw)} bytes) exceeds max limit ({eff_max_bytes} bytes)",
                    status_code=status,
                    content_type=content_type,
                    host=cur_host,
                )

            written = 0
            with open(tmp_path, "wb") as fout:
                while True:
                    chunk = resp.read(_MEDIA_CHUNK_BYTES)
                    if not chunk:
                        break
                    written += len(chunk)
                    if written > eff_max_bytes:
                        fout.close()
                        conn.close()
                        conn = None
                        return _fail(
                            f"Download aborted: exceeded max limit ({eff_max_bytes} bytes)",
                            status_code=status,
                            content_type=content_type,
                            host=cur_host,
                        )
                    fout.write(chunk)
                fout.flush()

            conn.close()
            conn = None
            os.replace(tmp_path, dst)
            return {
                "ok": True,
                "out_path": str(dst),
                "bytes": written,
                "content_type": content_type,
                "status_code": status,
                "elapsed_ms": int((time.monotonic() - t0) * 1000),
                "url_host": cur_host,
            }

        return _fail(f"Exceeded max redirects ({max_redirects})", host=cur_host)
    except Exception as exc:
        return _fail(f"{type(exc).__name__}: {exc}", host=cur_host)
    finally:
        if conn is not None:
            try:
                conn.close()
            except Exception:
                pass
        if tmp_path.exists():
            try:
                tmp_path.unlink()
            except OSError:
                pass


# ---------------- CLI Entrypoint ----------------


def _parse_json_arg(raw_value: Optional[str], arg_name: str) -> Any:
    """Parses inline JSON text or '@file.json' path (or '@-' for stdin)."""
    if raw_value is None:
        return None
    text = raw_value.strip()
    if text == "@-":
        text = sys.stdin.read()
    elif text.startswith("@") and len(text) > 1:
        text = Path(text[1:]).read_text(encoding="utf-8")
    try:
        return json.loads(text)
    except json.JSONDecodeError as exc:
        raise ValueError(f"Invalid JSON for {arg_name}: {exc}") from exc


def _print_result(obj: Any, as_json: bool) -> None:
    if as_json:
        print(json.dumps(obj, ensure_ascii=False, indent=2))
        return
    if isinstance(obj, dict) and obj.get("format", {}).get("mode") == "markdown":
        print(obj["format"].get("text", ""))
        return
    print(json.dumps(obj, ensure_ascii=False, indent=2))


def _normalize_global_json_flag(argv: Optional[Sequence[str]]) -> Optional[List[str]]:
    """Allow '--json' anywhere on the command line (before or after subcommands)."""
    raw = list(sys.argv[1:] if argv is None else argv)
    if "--json" not in raw:
        return raw
    out: List[str] = ["--json"]
    for tok in raw:
        if tok == "--json":
            continue
        out.append(tok)
    return out


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(prog="aha", description="AHA (Agents Harness Apps) Unified CLI")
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
    dist.add_argument("--sub-app", default=None, help="Optional sub_app_id filter (e.g. mini-app ID)")
    dist.add_argument("--out", help="Optional output file path")
    dist.add_argument("--install", action="store_true", help="Install draft into /data/adb/aha/tools")
    dist.add_argument("--sync-settled", action="store_true", help="Sync settled_endpoints.txt")

    imp = sub.add_parser("import-capture", help="Import external HAR / mitm-jsonl / NDJSON traffic into AHA")
    imp.add_argument("input_path", help="Path to external .har, .jsonl, or .json traffic file")
    imp.add_argument("--package", required=True, help="Target Android package name")
    imp.add_argument("--sub-app", default="", help="Optional sub_app_id for mini-app isolation")
    imp.add_argument("--sub-app-name", default="", help="Optional human-readable sub-app name")
    imp.add_argument("--format", dest="fmt", choices=["auto", "har", "mitm-jsonl", "ndjson"], default="auto")
    imp.add_argument("--update-auth-snapshot", action="store_true", help="Merge safe auth headers/cookies/query params into auth_snapshot.json")
    imp.add_argument("--distill-out", default=None, help="Optional output path to run AHA Distiller immediately")

    tl = sub.add_parser("tools", help="Inspect or manage settled tool contracts")
    tl_sub = tl.add_subparsers(dest="tools_cmd", required=True)
    tl_apps = tl_sub.add_parser("apps", help="List settled apps with tool counts and contract paths")
    tl_apps.add_argument("--app", help="Optional package filter")
    tl_apps.add_argument("--sub-app", default=None, help="Optional sub_app_id filter")
    tl_list = tl_sub.add_parser("list")
    tl_list.add_argument("--app", help="Filter by package name")
    tl_list.add_argument("--sub-app", default=None, help="Filter by sub_app_id")
    tl_list.add_argument("--search", "-q", help="Case-insensitive keyword filter on name, description, or endpoint")
    tl_show = tl_sub.add_parser("show")
    tl_show.add_argument("tool_name")
    tl_put = tl_sub.add_parser("put")
    tl_put.add_argument("json_file")
    tl_put.add_argument("--target", choices=["adb", "module", "download"], default="adb")
    tl_put.add_argument("--filename", help="Optional override filename")
    tl_put.add_argument("--sync-settled", action="store_true", default=True)
    tl_put.add_argument("--no-sync-settled", dest="sync_settled", action="store_false")
    tl_del = tl_sub.add_parser("delete")
    tl_del.add_argument("source", choices=["adb", "module", "download"])
    tl_del.add_argument("name")
    tl_ref = tl_sub.add_parser("refine-format")
    tl_ref.add_argument("tool_name")
    tl_ref.add_argument("--format-json", default=None, help="JSON string or @file for response_format")
    tl_ref.add_argument("--projection-json", default=None, help="JSON array string or @file for response_projection")
    tl_ref.add_argument("--pagination-json", default=None, help="JSON string or @file for pagination spec")
    tl_ref.add_argument("--transport-json", default=None, help="JSON string or @file for transport spec")
    tl_ref.add_argument("--description", help="Optional updated description")
    tl_ref.add_argument("--no-sync-settled", dest="sync_settled", action="store_false", default=True)

    sm = sub.add_parser("samples", help="Inspect locally retained tool response samples and dry-run formatting rules")
    sm_sub = sm.add_subparsers(dest="samples_cmd", required=True)
    sm_list = sm_sub.add_parser("list", help="List recent retained call sample summaries")
    sm_list.add_argument("--tool", default=None, help="Filter by tool name")
    sm_list.add_argument("--app", default=None, help="Filter by Android package name")
    sm_list.add_argument("--limit", type=int, default=20, help="Max sample summaries to return (default 20)")
    sm_show = sm_sub.add_parser("show", help="Inspect a retained sample with schema extraction and formatting diagnostics")
    sm_show.add_argument("tool_or_sample_id", help="Tool name (latest sample) or specific sample_id")
    sm_show.add_argument("--sample-id", default=None, help="Specific sample_id when looking up by tool name")
    sm_show.add_argument(
        "--section",
        choices=["summary", "raw", "formatted", "schema", "diff"],
        default="summary",
        help="Inspection view (default: summary)",
    )
    sm_show.add_argument("--max-chars", type=int, default=response_sample_store.DEFAULT_SHOW_MAX_CHARS)
    sm_tf = sm_sub.add_parser("test-format", help="Offline dry-run of candidate response_format / response_projection on a saved sample")
    sm_tf.add_argument("tool_name", help="Tool name (or sample_id) to test against")
    sm_tf.add_argument("--sample-id", default=None, help="Specific sample_id to test against")
    sm_tf.add_argument("--format-json", default=None, help="Candidate response_format JSON object or @file")
    sm_tf.add_argument("--projection-json", default=None, help="Candidate response_projection JSON array or @file")
    sm_tf.add_argument("--format", dest="fmt", choices=["auto", "projected", "markdown"], default="auto")
    sm_tf.add_argument("--apply", action="store_true", help="Persist candidate rules into the tool contract JSON")
    sm_tf.add_argument("--description", default=None, help="Optional updated description when --apply is set")
    sm_tf.add_argument("--no-sync-settled", dest="sync_settled", action="store_false", default=True)
    sm_clr = sm_sub.add_parser("clear", help="Clear retained response samples")
    sm_clr.add_argument("--tool", default=None, help="Clear samples for a specific tool")
    sm_clr.add_argument("--app", default=None, help="Clear samples for a specific Android package")
    sm_clr.add_argument("--all", dest="clear_all", action="store_true", help="Clear all retained samples")

    ss = sub.add_parser("sync-settled", help="Sync settled_endpoints.txt from contracts")
    ss.add_argument("package", nargs="?")

    cm = sub.add_parser("capture-mode", help="Get or set per-app capture mode (full | auth_only | errors_only)")
    cm.add_argument("package")
    cm.add_argument("mode", nargs="?", choices=["get", "full", "auth_only", "errors_only"], default="get")

    cp = sub.add_parser("capture-policy", help="Inspect or configure per-app capture policy & scope rules")
    cp.add_argument("package")
    cp_sub = cp.add_subparsers(dest="policy_cmd", required=True)
    cp_sub.add_parser("show")
    cp_set = cp_sub.add_parser("set")
    cp_set.add_argument("--mode", choices=["full", "auth_only", "errors_only"], default=None)
    cp_set.add_argument("--dedup-mode", choices=["once_complete", "off"], default=None)
    cp_set.add_argument("--upgrade-on-new-params", choices=["on", "off", "true", "false"], default=None)
    cp_set.add_argument("--allow-protobuf", choices=["on", "off", "true", "false"], default=None)
    cp_inc = cp_sub.add_parser("include")
    cp_inc.add_argument("pattern")
    cp_exc = cp_sub.add_parser("exclude")
    cp_exc.add_argument("pattern")
    cp_bin = cp_sub.add_parser("allow-binary")
    cp_bin.add_argument("pattern")
    cp_rm = cp_sub.add_parser("remove-rule")
    cp_rm.add_argument("pattern")
    cp_sub.add_parser("clear-rules")

    ci = sub.add_parser("capture-index", help="Inspect or manage cross-restart captured endpoint dedup index")
    ci.add_argument("package")
    ci_sub = ci.add_subparsers(dest="index_cmd", required=True)
    ci_sub.add_parser("list")
    ci_rst = ci_sub.add_parser("reset")
    ci_rst.add_argument("endpoint_key", nargs="?", default=None)
    ci_lck = ci_sub.add_parser("lock")
    ci_lck.add_argument("endpoint_key")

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
    call_p.add_argument("--pages", type=int, default=1, help="Number of pages to fetch (1..20)")
    call_p.add_argument("--concurrency", type=int, default=0, help="Parallel workers for page_parallel (0=auto, max 12)")
    call_p.add_argument(
        "--pagination-strategy",
        choices=["auto", "page_parallel", "cursor_sequential"],
        default="auto",
        help="Override pagination strategy for multi-page calls",
    )
    call_p.add_argument("--format", dest="fmt", choices=["auto", "projected", "markdown", "raw"], default="auto")
    call_p.add_argument("--process", default=None, help="Target Android process name or pattern (e.g. :appbrand* or pkg:appbrand1)")
    call_p.add_argument("--max-items", type=int, default=None)
    call_p.add_argument("--timeout", type=float, default=15.0)
    call_p.add_argument("--no-save-sample", dest="save_sample", action="store_false", default=None, help="Do not retain response sample for this call")

    pr_p = sub.add_parser("probe-pagination", help="Empirically benchmark pagination strategies and optionally save verified config")
    pr_p.add_argument("tool_name")
    pr_p.add_argument("--params", default="{}", help="JSON object of baseline request parameters")
    pr_p.add_argument("--sample-pages", type=int, default=3, help="Sample pages per candidate strategy (2..5)")
    pr_p.add_argument("--max-concurrency", type=int, default=6, help="Max concurrency to probe (1..12)")
    pr_p.add_argument("--mode", choices=["auto", "snapshot", "replay", "bridge", "headless"], default="auto")
    pr_p.add_argument("--apply", action="store_true", help="Write verified recommended pagination & transport to contract JSON")
    pr_p.add_argument("--disable", action="store_true", help="Mark tool pagination strategy as 'none' (non-paginated)")
    pr_p.add_argument("--timeout", type=float, default=15.0)

    fm_p = sub.add_parser("fetch-media", help="Stream-download a media URL using app snapshot headers and Referer")
    fm_p.add_argument("url", help="Media URL (http/https)")
    fm_p.add_argument("--out", required=True, help="Output file path")
    fm_p.add_argument("--app", default=None, help="Optional package name to reuse User-Agent and safe headers")
    fm_p.add_argument("--referer", default=None, help="Optional Referer header value")
    fm_p.add_argument("--max-mb", type=int, default=200, help="Maximum allowed download size in MiB (default 200)")
    fm_p.add_argument("--timeout", type=float, default=60.0, help="Socket timeout in seconds (default 60)")

    lg = sub.add_parser("logs", help="Fetch AhaRuntime logcat and diagnostics")
    lg.add_argument("--lines", type=int, default=120)

    rcat = sub.add_parser("rpc-catalog", help="List observed RPC CGI blueprints from a live process bridge")
    rcat.add_argument("package")
    rcat.add_argument("--read-only", action="store_true", help="Exclude unsafe write CGIs from output")
    rcat.add_argument("--process", default=None, help="Optional target process name or pattern")

    rsch = sub.add_parser("rpc-schema", help="Inspect inferred semantic request fields for an observed read-only RPC CGI")
    rsch.add_argument("package")
    rsch.add_argument("--uri", default="", help="Observed CGI URI (e.g. /cgi-bin/micromsg-bin/mmwebsearch)")
    rsch.add_argument("--scene-type", type=int, default=0, help="Optional numeric NetScene type ID")
    rsch.add_argument("--process", default=None, help="Optional target process name or pattern")

    return p


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(_normalize_global_json_flag(argv))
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
                res = clear_captures(args.package, cfg)
            _print_result(res, args.json)
            return 0 if res.get("ok") else 1

        if args.cmd == "distill":
            res = distill_package(
                args.package,
                out_path=args.out,
                install=args.install,
                do_sync_settled=args.sync_settled,
                sub_app=args.sub_app,
                cfg=cfg,
            )
            _print_result(res, args.json)
            return 0 if res.get("ok") else 1

        if args.cmd == "import-capture":
            res = import_capture_file(
                args.input_path,
                args.package,
                sub_app_id=args.sub_app,
                sub_app_name=args.sub_app_name,
                fmt=args.fmt,
                update_auth_snapshot=args.update_auth_snapshot,
                distill_out=args.distill_out,
                cfg=cfg,
            )
            _print_result(res, args.json)
            return 0 if res.get("ok") else 1

        if args.cmd == "tools":
            if args.tools_cmd == "apps":
                items = load_all_tools(app_filter=args.app, sub_app_filter=args.sub_app, cfg=cfg)
                grouped: Dict[Tuple[str, str], Dict[str, Any]] = {}
                for t in items:
                    pkg = t["package_name"]
                    sub_id = str(t.get("sub_app_id") or "")
                    gkey = (pkg, sub_id)
                    rec = grouped.get(gkey)
                    if rec is None:
                        rec = {
                            "package_name": pkg,
                            "app_name": t["app_name"],
                            "tool_count": 0,
                            "sources": [],
                            "contract_paths": [],
                            "tools": [],
                        }
                        if sub_id:
                            rec["sub_app_id"] = sub_id
                            if t.get("sub_app_name"):
                                rec["sub_app_name"] = t["sub_app_name"]
                        grouped[gkey] = rec
                    rec["tool_count"] += 1
                    if t["source"] not in rec["sources"]:
                        rec["sources"].append(t["source"])
                    if t["source_path"] not in rec["contract_paths"]:
                        rec["contract_paths"].append(t["source_path"])
                    rec["tools"].append(t["name"])
                apps_list = list(grouped.values())
                _print_result(
                    {
                        "ok": True,
                        "count": len(apps_list),
                        "storage_dirs": [cfg["tools_dir"], cfg["adb_tools_dir"]],
                        "apps": apps_list,
                    },
                    args.json,
                )
                return 0
            if args.tools_cmd == "list":
                items = load_all_tools(app_filter=args.app, sub_app_filter=args.sub_app, cfg=cfg)
                kw = (args.search or "").strip().lower()
                if kw:
                    items = [
                        t
                        for t in items
                        if kw in t["name"].lower()
                        or kw in t["package_name"].lower()
                        or kw in str(t.get("sub_app_id", "")).lower()
                        or kw in str(t.get("sub_app_name", "")).lower()
                        or kw in str(t["contract"].get("description", "")).lower()
                        or kw in str(t["contract"].get("endpoint_key", "")).lower()
                    ]
                summary = []
                for t in items:
                    row: Dict[str, Any] = {
                        "name": t["name"],
                        "package_name": t["package_name"],
                        "app_name": t["app_name"],
                        "method": t["contract"].get("method", ""),
                        "endpoint_key": t["contract"].get("endpoint_key", ""),
                        "description": t["contract"].get("description", ""),
                        "pagination_strategy": (
                            t["contract"].get("pagination", {}).get("strategy", "")
                            if isinstance(t["contract"].get("pagination"), dict)
                            else ""
                        ),
                        "source": t["source"],
                    }
                    if t.get("sub_app_id"):
                        row["sub_app_id"] = t["sub_app_id"]
                    if t.get("sub_app_name"):
                        row["sub_app_name"] = t["sub_app_name"]
                    if t.get("target_process"):
                        row["target_process"] = t["target_process"]
                    summary.append(row)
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
                if (
                    args.format_json is None
                    and args.projection_json is None
                    and args.pagination_json is None
                    and args.transport_json is None
                    and args.description is None
                ):
                    raise ValueError(
                        "Provide at least one of --format-json, --projection-json, --pagination-json, --transport-json, or --description"
                    )
                fmt_obj = _parse_json_arg(args.format_json, "--format-json")
                proj_obj = _parse_json_arg(args.projection_json, "--projection-json")
                pag_obj = _parse_json_arg(args.pagination_json, "--pagination-json")
                trans_obj = _parse_json_arg(args.transport_json, "--transport-json")
                res = refine_tool_format(
                    args.tool_name,
                    response_format=fmt_obj,
                    response_projection=proj_obj,
                    description=args.description,
                    pagination=pag_obj,
                    transport=trans_obj,
                    do_sync_settled=args.sync_settled,
                    cfg=cfg,
                )
                _print_result(res, args.json)
                return 0 if res.get("ok") else 1

        if args.cmd == "samples":
            if args.samples_cmd == "list":
                res = list_response_samples(
                    tool_name=args.tool,
                    package_name=args.app,
                    limit=args.limit,
                    cfg=cfg,
                )
            elif args.samples_cmd == "show":
                res = show_response_sample(
                    args.tool_or_sample_id,
                    sample_id=args.sample_id,
                    section=args.section,
                    max_chars=args.max_chars,
                    cfg=cfg,
                )
            elif args.samples_cmd == "test-format":
                fmt_obj = _parse_json_arg(args.format_json, "--format-json")
                proj_obj = _parse_json_arg(args.projection_json, "--projection-json")
                res = test_response_sample_format(
                    args.tool_name,
                    sample_id=args.sample_id,
                    response_format=fmt_obj,
                    response_projection=proj_obj,
                    format_mode=args.fmt,
                    apply=args.apply,
                    description=args.description,
                    do_sync_settled=args.sync_settled,
                    cfg=cfg,
                )
            else:
                res = clear_response_samples(
                    tool_name=args.tool,
                    package_name=args.app,
                    clear_all=args.clear_all,
                    cfg=cfg,
                )
            _print_result(res, args.json)
            return 0 if res.get("ok") else 1

        if args.cmd == "sync-settled":
            res = sync_settled_endpoints(target_pkg=args.package, cfg=cfg)
            _print_result(res, args.json)
            return 0 if res.get("ok") else 1

        if args.cmd == "capture-mode":
            res = set_or_get_capture_mode(args.package, mode=args.mode, cfg=cfg)
            _print_result(res, args.json)
            return 0 if res.get("ok") else 1

        if args.cmd == "capture-policy":
            if args.policy_cmd == "show":
                res = manage_capture_policy(args.package, action="show", cfg=cfg)
            elif args.policy_cmd == "set":
                res = manage_capture_policy(
                    args.package,
                    action="set",
                    mode=args.mode,
                    dedup_mode=args.dedup_mode,
                    upgrade_on_new_params=args.upgrade_on_new_params,
                    allow_protobuf=args.allow_protobuf,
                    cfg=cfg,
                )
            elif args.policy_cmd in ("include", "exclude", "allow-binary", "remove-rule"):
                res = manage_capture_policy(args.package, action=args.policy_cmd, pattern=args.pattern, cfg=cfg)
            else:
                res = manage_capture_policy(args.package, action="clear-rules", cfg=cfg)
            _print_result(res, args.json)
            return 0 if res.get("ok") else 1

        if args.cmd == "capture-index":
            if args.index_cmd == "list":
                res = manage_capture_index(args.package, action="list", cfg=cfg)
            elif args.index_cmd == "reset":
                res = manage_capture_index(args.package, action="reset", endpoint_key=args.endpoint_key, cfg=cfg)
            else:
                res = manage_capture_index(args.package, action="lock", endpoint_key=args.endpoint_key, cfg=cfg)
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
            params = _parse_json_arg(args.params, "--params") if args.params else {}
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
                pages=args.pages,
                concurrency=args.concurrency,
                pagination_strategy=args.pagination_strategy,
                process=args.process,
                cfg=cfg,
                _save_sample=args.save_sample,
            )
            _print_result(res, args.json)
            return 0 if res.get("ok") else 1

        if args.cmd == "probe-pagination":
            params = _parse_json_arg(args.params, "--params") if args.params else {}
            if not isinstance(params, dict):
                raise ValueError("--params must be a JSON object")
            res = probe_tool_pagination(
                args.tool_name,
                params=params,
                sample_pages=args.sample_pages,
                max_concurrency=args.max_concurrency,
                mode=args.mode,
                apply=args.apply,
                disable=args.disable,
                timeout_s=args.timeout,
                cfg=cfg,
            )
            _print_result(res, args.json)
            return 0 if res.get("ok") else 1

        if args.cmd == "fetch-media":
            res = fetch_media(
                args.url,
                out_path=args.out,
                app=args.app,
                referer=args.referer,
                max_mb=args.max_mb,
                timeout_s=args.timeout,
                cfg=cfg,
            )
            _print_result(res, args.json)
            return 0 if res.get("ok") else 1

        if args.cmd == "logs":
            res = run_webui(["logs", str(args.lines)], cfg)
            _print_result(res, args.json)
            return 0 if res.get("ok") else 1

        if args.cmd == "rpc-catalog":
            res = get_rpc_catalog(
                args.package,
                cfg=cfg,
                read_only_only=args.read_only,
                target_process=args.process,
            )
            _print_result(res, args.json)
            return 0 if res.get("ok") else 1

        if args.cmd == "rpc-schema":
            res = get_rpc_schema(
                args.package,
                uri=args.uri,
                scene_type=args.scene_type,
                cfg=cfg,
                target_process=args.process,
            )
            _print_result(res, args.json)
            return 0 if res.get("ok") else 1

    except Exception as exc:
        _print_result({"ok": False, "error": f"{type(exc).__name__}: {exc}"}, True)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
