#!/usr/bin/env python3
"""Offline end-to-end tests for tools/aha_cli.py and tools/aha_mcp.py."""

import contextlib
import gzip
import http.server
import io
import json
import os
import socketserver
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import urllib.parse
from pathlib import Path
from unittest import mock

TOOLS_DIR = Path(__file__).resolve().parents[1]
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import aha_cli  # noqa: E402
import aha_mcp  # noqa: E402


class _MockBridgeServer(socketserver.ThreadingTCPServer):
    allow_reuse_address = True

    def __init__(self, token: str):
        self.token = token
        self.reloaded_count = 0
        self.reload_policy_count = 0
        self.reset_index_count = 0
        self.last_reset_endpoint = ""
        self.locked_endpoints = []
        self.last_execute_req = None
        super().__init__(("127.0.0.1", 0), _MockBridgeHandler)


class _MockBridgeHandler(socketserver.StreamRequestHandler):
    def handle(self) -> None:
        raw = self.rfile.readline().decode("utf-8").strip()
        req = json.loads(raw)
        if req.get("token") != self.server.token:
            resp = {"ok": False, "error": "unauthorized"}
        elif req.get("action") == "ping":
            resp = {
                "ok": True,
                "package": "com.example.shop",
                "pid": 1234,
                "clients": {"okhttp": 2, "mtop": 0, "ttnet": 0},
                "settled_rules": 1,
                "settled_skipped": 5,
            }
        elif req.get("action") == "reload_settled":
            self.server.reloaded_count += 1
            resp = {"ok": True, "settled_rules": 2}
        elif req.get("action") == "reload_policy":
            self.server.reload_policy_count += 1
            resp = {"ok": True, "dedup_mode": "once_complete"}
        elif req.get("action") == "reset_captured_index":
            self.server.reset_index_count += 1
            self.server.last_reset_endpoint = str(req.get("endpoint_key") or "")
            resp = {"ok": True, "reset": True, "cleared": 3, "captured_index_count": 0}
        elif req.get("action") == "lock_captured_endpoint":
            ek = str(req.get("endpoint_key") or "")
            self.server.locked_endpoints.append(ek)
            resp = {"ok": True, "locked": True, "endpoint_key": ek}
        elif req.get("action") == "execute":
            self.server.last_execute_req = req.get("request")
            resp = {
                "ok": True,
                "response": {
                    "success": True,
                    "status_code": 200,
                    "headers": {"Content-Type": "application/json"},
                    "body": json.dumps({
                        "data": [
                            {"entityType": "feed", "id": 10, "username": "neo", "message": "<b>Bridge OK</b>", "likenum": 9},
                            {"entityType": "ad", "id": 11, "username": "ad", "message": "skip", "likenum": 0},
                        ]
                    }),
                    "duration_ms": 12,
                    "error": "",
                    "executed_by": "okhttp-executor",
                },
            }
        else:
            resp = {"ok": False, "error": "unknown"}
        self.wfile.write((json.dumps(resp) + "\n").encode("utf-8"))
        self.wfile.flush()


class _MockReplayHttpHandler(http.server.BaseHTTPRequestHandler):
    captured_headers = {}
    mode = "ok"
    call_count = 0

    def do_GET(self) -> None:  # noqa: N802
        _MockReplayHttpHandler.call_count += 1
        _MockReplayHttpHandler.captured_headers = dict(self.headers.items())
        if self.path.startswith("/v1/refresh"):
            payload = json.dumps({"ok": True}).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Set-Cookie", "SESSID=refreshed-sess; Path=/; HttpOnly")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
            return

        if _MockReplayHttpHandler.mode == "401":
            payload = json.dumps({"error": "unauthorized"}).encode("utf-8")
            self.send_response(401)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
            return

        if _MockReplayHttpHandler.mode == "coolapk_200_expired":
            payload = json.dumps({"status": -1, "message": "X-App-Token expired"}).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
            return

        if _MockReplayHttpHandler.mode == "require_refreshed_cookie":
            cookie_hdr = self.headers.get("Cookie", "")
            if "SESSID=refreshed-sess" not in cookie_hdr:
                payload = json.dumps({"status": -1, "message": "请先登录"}).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
                return

        payload = gzip.compress(json.dumps({"data": [{"id": 99, "title": "Replay Works"}]}).encode("utf-8"))
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Encoding", "gzip")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, format: str, *args) -> None:  # noqa: A002
        return


class AhaCliAndMcpTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.active_dir = self.root / "active"
        self.tools_dir = self.active_dir / "tools"
        self.sdcard_root = self.root / "sdcard"
        self.adb_tools_dir = self.root / "adb" / "aha" / "tools"
        self.sdcard_tools_dir = self.adb_tools_dir
        self.data_root = self.root / "data"
        self.proc1_root = self.root / "proc1"
        self.tools_dir.mkdir(parents=True)
        self.adb_tools_dir.mkdir(parents=True)

        self.cfg = {
            "active_dir": str(self.active_dir),
            "webui_sh": str(Path(__file__).resolve().parents[2] / "zygisk-module" / "webui.sh"),
            "sdcard_root": str(self.sdcard_root),
            "data_root": str(self.data_root),
            "proc1_data_root": str(self.proc1_root),
            "tools_dir": str(self.tools_dir),
            "adb_tools_dir": str(self.adb_tools_dir),
            "sdcard_tools_dir": str(self.adb_tools_dir),
        }

        self.contract = {
            "package_name": "com.example.shop",
            "app_name": "示例商城",
            "tools": [
                {
                    "name": "shop_get_feed",
                    "description": "获取示例商城信息流",
                    "method": "GET",
                    "stack": "okhttp",
                    "endpoint_key": "GET api.shop.test/v1/feed",
                    "input_schema": {
                        "type": "object",
                        "properties": {
                            "page": {"type": "integer", "in": "query", "default": 1},
                        },
                        "required": ["page"],
                    },
                    "response_projection": ["data[].id", "data[].username", "data[].message"],
                }
            ],
        }
        (self.sdcard_tools_dir / "com.example.shop.json").write_text(
            json.dumps(self.contract, ensure_ascii=False, indent=2), encoding="utf-8"
        )

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def test_cli_sync_settled_refine_format_and_live_bridge_call(self) -> None:
        bridge = _MockBridgeServer(token="a" * 32)
        t = threading.Thread(target=bridge.serve_forever, daemon=True)
        t.start()
        try:
            cap_dir = self.sdcard_root / "Android" / "data" / "com.example.shop" / "files" / "aha_captures"
            cap_dir.mkdir(parents=True, exist_ok=True)
            (cap_dir / ".bridge_endpoint").write_text(
                json.dumps({"port": bridge.server_address[1], "token": bridge.token, "pid": 1234}),
                encoding="utf-8",
            )

            # 1. sync-settled writes settled_endpoints.txt and notifies bridge reload_settled
            synced = aha_cli.sync_settled_endpoints(cfg=self.cfg)
            self.assertTrue(synced["ok"])
            self.assertEqual(1, len(synced["synced"]))
            self.assertTrue(synced["synced"][0]["bridge_reloaded"])
            self.assertEqual(1, bridge.reloaded_count)
            settled_text = (cap_dir / "settled_endpoints.txt").read_text(encoding="utf-8")
            self.assertIn("GET api.shop.test/v1/feed", settled_text)

            # 2. refine-format updates contract response_format and reloads bridge
            refined = aha_cli.refine_tool_format(
                "shop_get_feed",
                response_format={
                    "mode": "markdown",
                    "items_path": "data",
                    "filter": {"entityType": "feed"},
                    "fields": {"id": "id", "author": "username", "text": "message", "likes": "likenum"},
                    "strip_html_fields": ["text"],
                    "markdown_template": "- #{id} @{author}: {text} (赞 {likes})",
                },
                cfg=self.cfg,
            )
            self.assertTrue(refined["ok"])
            self.assertEqual(2, bridge.reloaded_count)

            # 3. call_tool executes via live HostBridgeServer and applies refined markdown formatter
            res = aha_cli.call_tool("shop_get_feed", params={"page": 2}, cfg=self.cfg)
            self.assertTrue(res["ok"])
            self.assertEqual("host_bridge", res["execution_mode"])
            self.assertEqual("2", bridge.last_execute_req["query_params"]["page"])
            self.assertEqual("markdown", res["format"]["mode"])
            self.assertEqual("- #10 @neo: Bridge OK (赞 9)", res["format"]["text"])
        finally:
            bridge.shutdown()
            bridge.server_close()

    def test_cli_replay_fallback_uses_latest_captured_headers_and_gunzips(self) -> None:
        httpd = http.server.HTTPServer(("127.0.0.1", 0), _MockReplayHttpHandler)
        port = httpd.server_address[1]
        t = threading.Thread(target=httpd.serve_forever, daemon=True)
        t.start()
        try:
            replay_contract = {
                "package_name": "com.example.replay",
                "tools": [
                    {
                        "name": "replay_get_items",
                        "method": "GET",
                        "url": f"http://127.0.0.1:{port}/v1/items",
                        "endpoint_key": f"GET 127.0.0.1:{port}/v1/items",
                        "input_schema": {"type": "object", "properties": {}},
                        "response_projection": ["data[].id", "data[].title"],
                    }
                ],
            }
            aha_cli.put_contract(replay_contract, cfg=self.cfg)

            cap_dir = self.sdcard_root / "Android" / "data" / "com.example.replay" / "files" / "aha_captures"
            cap_dir.mkdir(parents=True, exist_ok=True)
            (cap_dir / "capture-1700000000000-0001.jsonl").write_text(
                json.dumps({
                    "endpoint_key": f"GET 127.0.0.1:{port}/v1/items",
                    "host": "127.0.0.1",
                    "request_headers": {"X-Captured-Auth": "token-777"},
                }) + "\n",
                encoding="utf-8",
            )

            res = aha_cli.call_tool("replay_get_items", params={}, mode="auto", cfg=self.cfg)
            self.assertTrue(res["ok"])
            self.assertEqual("replay_fallback", res["execution_mode"])
            self.assertEqual("token-777", _MockReplayHttpHandler.captured_headers.get("X-Captured-Auth"))
            self.assertEqual([{"id": 99, "title": "Replay Works"}], res["format"]["data"]["data"])
        finally:
            httpd.shutdown()
            httpd.server_close()

    def test_mcp_stdio_initialize_tools_list_and_dynamic_tool_call(self) -> None:
        bridge = _MockBridgeServer(token="b" * 32)
        t = threading.Thread(target=bridge.serve_forever, daemon=True)
        t.start()
        try:
            cap_dir = self.sdcard_root / "Android" / "data" / "com.example.shop" / "files" / "aha_captures"
            cap_dir.mkdir(parents=True, exist_ok=True)
            (cap_dir / ".bridge_endpoint").write_text(
                json.dumps({"port": bridge.server_address[1], "token": bridge.token, "pid": 1234}),
                encoding="utf-8",
            )

            requests = [
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}},
                {"jsonrpc": "2.0", "method": "notifications/initialized"},
                {"jsonrpc": "2.0", "id": 2, "method": "tools/list"},
                {
                    "jsonrpc": "2.0",
                    "id": 3,
                    "method": "tools/call",
                    "params": {"name": "shop_get_feed", "arguments": {"page": 1, "_format": "projected"}},
                },
                {
                    "jsonrpc": "2.0",
                    "id": 4,
                    "method": "tools/call",
                    "params": {"name": "aha_sync_settled", "arguments": {}},
                },
            ]
            in_buf = io.BytesIO(("\n".join(json.dumps(r) for r in requests) + "\n").encode("utf-8"))
            out_buf = io.BytesIO()
            rc = aha_mcp.serve_stdio(in_stream=in_buf, out_stream=out_buf, cfg=self.cfg)
            self.assertEqual(0, rc)

            responses = [json.loads(line) for line in out_buf.getvalue().decode("utf-8").splitlines() if line.strip()]
            self.assertEqual(4, len(responses))
            self.assertEqual("aha-mcp", responses[0]["result"]["serverInfo"]["name"])

            tool_names = {item["name"] for item in responses[1]["result"]["tools"]}
            self.assertIn("aha_status", tool_names)
            self.assertIn("aha_contract_upsert", tool_names)
            self.assertIn("aha_sync_settled", tool_names)
            self.assertIn("shop_get_feed", tool_names)

            call_res = responses[2]["result"]
            self.assertFalse(call_res["isError"])
            payload = json.loads(call_res["content"][0]["text"])
            self.assertEqual("host_bridge", payload["execution_mode"])
            self.assertEqual(10, payload["format"]["data"]["data"][0]["id"])

            sync_res = responses[3]["result"]
            self.assertFalse(sync_res["isError"])
            sync_payload = json.loads(sync_res["content"][0]["text"])
            self.assertTrue(sync_payload["ok"])
        finally:
            bridge.shutdown()
            bridge.server_close()

    def test_snapshot_first_zero_process_and_auto_headless_escalation(self) -> None:
        _MockReplayHttpHandler.mode = "ok"
        _MockReplayHttpHandler.call_count = 0
        httpd = http.server.HTTPServer(("127.0.0.1", 0), _MockReplayHttpHandler)
        http_port = httpd.server_address[1]
        t_http = threading.Thread(target=httpd.serve_forever, daemon=True)
        t_http.start()

        bridge = _MockBridgeServer(token="c" * 32)
        t_bridge = threading.Thread(target=bridge.serve_forever, daemon=True)
        t_bridge.start()

        try:
            pkg = "com.example.cool"
            cap_dir = self.sdcard_root / "Android" / "data" / pkg / "files" / "aha_captures"
            cap_dir.mkdir(parents=True, exist_ok=True)
            (cap_dir / "auth_snapshot.json").write_text(
                json.dumps({
                    "schema_version": "aha.auth_snapshot.v1",
                    "package_name": pkg,
                    "app_version_name": "16.7.5",
                    "app_version_code": 2612081,
                    "apk_mtime_ms": 1797200000000,
                    "updated_at_ms": 1797242485000,
                    "hosts": {
                        "127.0.0.1": {
                            "updated_at_ms": 1797242485000,
                            "headers": {
                                "X-App-Token": "snap-tok-1",
                                "Cookie": "SESSID=old-sess",
                            },
                            "cookies": {"SESSID": "old-sess"},
                        }
                    },
                }),
                encoding="utf-8",
            )

            contract = {
                "package_name": pkg,
                "auth_spec": {
                    "tier": "auto",
                    "auth_error_statuses": [401, 403],
                    "auth_error_body_keywords": ["token", "expired", "请先登录"],
                    "stop_after_headless": True,
                },
                "tools": [
                    {
                        "name": "cool_get_items",
                        "method": "GET",
                        "url": f"http://127.0.0.1:{http_port}/v1/items",
                        "endpoint_key": f"GET 127.0.0.1:{http_port}/v1/items",
                        "input_schema": {"type": "object", "properties": {}},
                        "response_projection": ["data[].id", "data[].title"],
                    },
                    {
                        "name": "cool_refresh_sess",
                        "method": "GET",
                        "url": f"http://127.0.0.1:{http_port}/v1/refresh",
                        "endpoint_key": f"GET 127.0.0.1:{http_port}/v1/refresh",
                        "input_schema": {"type": "object", "properties": {}},
                    },
                    {
                        "name": "cool_items_with_refresh",
                        "method": "GET",
                        "url": f"http://127.0.0.1:{http_port}/v1/items",
                        "endpoint_key": f"GET 127.0.0.1:{http_port}/v1/items",
                        "auth_spec": {"refresh_tool": "cool_refresh_sess"},
                        "input_schema": {"type": "object", "properties": {}},
                        "response_projection": ["data[].id", "data[].title"],
                    },
                    {
                        "name": "cool_tier_c_signed",
                        "method": "POST",
                        "url": f"http://127.0.0.1:{http_port}/v1/signed",
                        "endpoint_key": f"POST 127.0.0.1:{http_port}/v1/signed",
                        "auth_spec": {"tier": "bridge_required"},
                        "input_schema": {"type": "object", "properties": {}},
                    },
                ],
            }
            aha_cli.put_contract(contract, do_sync_settled=False, cfg=self.cfg)

            # 1. Snapshot-first 200 OK returns immediately with ZERO bridge/headless call
            with mock.patch.object(aha_cli, "wake_headless") as mock_wake:
                res = aha_cli.call_tool("cool_get_items", params={}, mode="auto", cfg=self.cfg)
                self.assertTrue(res["ok"])
                self.assertEqual("auth_snapshot", res["execution_mode"])
                self.assertFalse(res["headless_woken"])
                self.assertFalse(res["headless_stopped"])
                self.assertEqual("16.7.5 (2612081)", res["auth_snapshot_version"])
                self.assertEqual("snap-tok-1", _MockReplayHttpHandler.captured_headers.get("X-App-Token"))
                mock_wake.assert_not_called()

            # 2. Out-of-process refresh_tool updates snapshot cookies and retries without waking headless
            _MockReplayHttpHandler.mode = "require_refreshed_cookie"
            with mock.patch.object(aha_cli, "wake_headless") as mock_wake:
                res_ref = aha_cli.call_tool("cool_items_with_refresh", params={}, mode="auto", cfg=self.cfg)
                self.assertTrue(res_ref["ok"])
                self.assertEqual("auth_snapshot", res_ref["execution_mode"])
                self.assertFalse(res_ref["headless_woken"])
                mock_wake.assert_not_called()

            # 3. Auto-escalation on HTTP 401 AND Coolapk-style 200 expired JSON wakes headless -> executes -> stops
            for err_mode in ("401", "coolapk_200_expired"):
                _MockReplayHttpHandler.mode = err_mode
                ep_path = cap_dir / ".bridge_endpoint"
                if ep_path.exists():
                    ep_path.unlink()

                def fake_wake(p: str, wait_sec: int = 5, cfg=None):
                    ep_path.write_text(
                        json.dumps({"port": bridge.server_address[1], "token": bridge.token, "pid": 4321}),
                        encoding="utf-8",
                    )
                    return {
                        "ok": True, "package": p, "woken": True, "method": "provider",
                        "authority": f"{p}.androidx-startup", "pid": 4321,
                        "port": bridge.server_address[1], "bridge_ready": True, "path": str(ep_path),
                    }

                stopped_pkgs = []

                def fake_stop(p: str, cfg=None):
                    stopped_pkgs.append(p)
                    if ep_path.exists():
                        ep_path.unlink()
                    return {"ok": True, "package": p, "stopped": True}

                with mock.patch.object(aha_cli, "wake_headless", side_effect=fake_wake) as mw, \
                        mock.patch.object(aha_cli, "stop_headless", side_effect=fake_stop) as ms:
                    res_esc = aha_cli.call_tool("cool_get_items", params={}, mode="auto", cfg=self.cfg)
                    self.assertTrue(res_esc["ok"], f"Failed escalation for mode={err_mode}: {res_esc}")
                    self.assertEqual("headless_wake_bridge", res_esc["execution_mode"])
                    self.assertTrue(res_esc["headless_woken"])
                    self.assertTrue(res_esc["headless_stopped"])
                    self.assertEqual(1, mw.call_count)
                    self.assertEqual([pkg], stopped_pkgs)

            # 4. tier="bridge_required" skips snapshot HTTP completely and obeys keep_alive=True
            _MockReplayHttpHandler.call_count = 0
            ep_path = cap_dir / ".bridge_endpoint"

            def fake_wake_tier_c(p: str, wait_sec: int = 5, cfg=None):
                ep_path.write_text(
                    json.dumps({"port": bridge.server_address[1], "token": bridge.token, "pid": 4322}),
                    encoding="utf-8",
                )
                return {
                    "ok": True, "package": p, "woken": True, "method": "provider",
                    "authority": f"{p}.androidx-startup", "pid": 4322,
                    "port": bridge.server_address[1], "bridge_ready": True, "path": str(ep_path),
                }

            with mock.patch.object(aha_cli, "wake_headless", side_effect=fake_wake_tier_c) as mw, \
                    mock.patch.object(aha_cli, "stop_headless") as ms:
                res_tc = aha_cli.call_tool(
                    "cool_tier_c_signed", params={}, mode="auto", keep_alive=True, cfg=self.cfg
                )
                self.assertTrue(res_tc["ok"])
                self.assertEqual("headless_wake_bridge", res_tc["execution_mode"])
                self.assertEqual(0, _MockReplayHttpHandler.call_count)
                self.assertTrue(res_tc["headless_woken"])
                self.assertFalse(res_tc["headless_stopped"])
                self.assertEqual(1, mw.call_count)
                ms.assert_not_called()

            # 5. auth-status CLI helper + MCP aha_auth_status / aha_headless_control
            st = aha_cli.get_auth_status(target_pkg=pkg, cfg=self.cfg)
            self.assertTrue(st["ok"])
            self.assertEqual(1, st["count"])
            self.assertTrue(st["apps"][0]["has_snapshot"])
            self.assertEqual("16.7.5", st["apps"][0]["app_version_name"])
            self.assertEqual(1, len(st["apps"][0]["hosts"]))

            srv = aha_mcp.AhaMcpServer(cfg=self.cfg)
            tool_names = {t["name"] for t in srv.build_tools_list()}
            self.assertIn("aha_auth_status", tool_names)
            self.assertIn("aha_headless_control", tool_names)

            ok_as, payload_as = srv.call_tool("aha_auth_status", {"package": pkg})
            self.assertTrue(ok_as)
            self.assertTrue(payload_as["apps"][0]["has_snapshot"])

            with mock.patch.object(
                aha_cli, "wake_headless",
                return_value={"ok": True, "package": pkg, "woken": True, "bridge_ready": True},
            ) as mw, mock.patch.object(
                aha_cli, "stop_headless",
                return_value={"ok": True, "package": pkg, "stopped": True},
            ) as ms:
                ok_w, res_w = srv.call_tool("aha_headless_control", {"action": "wake", "package": pkg, "wait_sec": 4})
                self.assertTrue(ok_w)
                self.assertTrue(res_w["woken"])
                mw.assert_called_once_with(pkg, wait_sec=4, cfg=self.cfg)

                ok_s, res_s = srv.call_tool("aha_headless_control", {"action": "stop", "package": pkg})
                self.assertTrue(ok_s)
                self.assertTrue(res_s["stopped"])
                ms.assert_called_once_with(pkg, cfg=self.cfg)
        finally:
            _MockReplayHttpHandler.mode = "ok"
            httpd.shutdown()
            httpd.server_close()
            bridge.shutdown()
            bridge.server_close()

    def test_http_connection_pool_keep_alive_reuse_and_stale_recovery(self) -> None:
        client_ports = []
        drop_next = {"flag": False}

        class _KeepAliveHandler(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_GET(self) -> None:  # noqa: N802
                client_ports.append(self.client_address[1])
                if self.path == "/close-after":
                    body = b'{"ok":true,"closed":true}'
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(body)))
                    self.send_header("Connection", "close")
                    self.end_headers()
                    self.wfile.write(body)
                    self.close_connection = True
                    return
                if drop_next["flag"]:
                    drop_next["flag"] = False
                    # Abruptly drop the idle kept-alive socket before sending any response
                    self.close_connection = True
                    return
                body = gzip.compress(json.dumps({"ok": True, "path": self.path}).encode("utf-8"))
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Encoding", "gzip")
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Connection", "keep-alive")
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, format: str, *args) -> None:  # noqa: A002
                return

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _KeepAliveHandler)
        port = server.server_address[1]
        t = threading.Thread(target=server.serve_forever, daemon=True)
        t.start()
        pool = aha_cli._HttpConnectionPool(max_per_host=4, idle_ttl_s=30.0)
        try:
            url = f"http://127.0.0.1:{port}/ping"
            st1, _, raw1, reused1 = pool.request("GET", url)
            st2, _, raw2, reused2 = pool.request("GET", url)
            st3, _, raw3, reused3 = pool.request("GET", url)
            self.assertEqual((200, 200, 200), (st1, st2, st3))
            self.assertFalse(reused1)
            self.assertTrue(reused2)
            self.assertTrue(reused3)
            self.assertEqual(len(set(client_ports[:3])), 1, f"Expected single reused TCP socket, saw {client_ports}")
            self.assertEqual("/ping", json.loads(gzip.decompress(raw3).decode("utf-8"))["path"])

            # Simulate server silently dropping the idle keep-alive socket -> pool transparently retries once
            drop_next["flag"] = True
            st4, _, raw4, _ = pool.request("GET", f"http://127.0.0.1:{port}/after-drop")
            self.assertEqual(200, st4)
            self.assertEqual("/after-drop", json.loads(gzip.decompress(raw4).decode("utf-8"))["path"])
            self.assertGreaterEqual(pool.stats()["stale_retries"], 1)
        finally:
            pool.close_all()
            server.shutdown()
            server.server_close()

    def test_multipage_parallel_cursor_auto_escalation_and_mcp(self) -> None:
        state_lock = threading.Lock()
        requested_pages: list[int] = []
        cursor_queries: list[dict[str, str]] = []
        auth_state = {"require_fresh": False}

        class _MultiPageHandler(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_GET(self) -> None:  # noqa: N802
                parsed = urllib.parse.urlsplit(self.path)
                qs = {k: v[0] for k, v in urllib.parse.parse_qs(parsed.query).items()}

                if auth_state["require_fresh"] and self.headers.get("X-App-Token") != "fresh-tok":
                    payload = json.dumps({"error": "unauthorized"}).encode("utf-8")
                    self.send_response(401)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(payload)))
                    self.send_header("Connection", "keep-alive")
                    self.end_headers()
                    self.wfile.write(payload)
                    return

                if parsed.path == "/v1/parallel":
                    time.sleep(0.08)
                    page = int(qs.get("page", "1"))
                    with state_lock:
                        requested_pages.append(page)
                    if page == 1:
                        data = [
                            {"entityType": "ad", "id": 999, "title": "ad"},
                            {"entityType": "feed", "id": 101, "title": "p1-a"},
                            {"entityType": "feed", "id": 102, "title": "p1-b"},
                        ]
                    elif page == 2:
                        data = [
                            {"entityType": "feed", "id": 102, "title": "dup-of-p1"},
                            {"entityType": "feed", "id": 201, "title": "p2-a"},
                            {"entityType": "feed", "id": 202, "title": "p2-b"},
                        ]
                    elif page == 3:
                        data = [
                            {"entityType": "feed", "id": 301, "title": "p3-a"},
                            {"entityType": "feed", "id": 302, "title": "p3-b"},
                        ]
                    elif page == 4:
                        data = [
                            {"entityType": "feed", "id": 401, "title": "p4-a"},
                            {"entityType": "feed", "id": 402, "title": "p4-b"},
                        ]
                    else:
                        data = []
                    body = gzip.compress(json.dumps({"data": data}).encode("utf-8"))
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Encoding", "gzip")
                    self.send_header("Content-Length", str(len(body)))
                    self.send_header("Connection", "keep-alive")
                    self.end_headers()
                    self.wfile.write(body)
                    return

                if parsed.path == "/v1/cursor":
                    with state_lock:
                        cursor_queries.append(qs)
                    page = int(qs.get("page", "1"))
                    if page == 1:
                        data = [{"entityType": "feed", "id": 10, "title": "c1-a"}, {"entityType": "feed", "id": 11, "title": "c1-b"}]
                    elif page == 2:
                        data = [{"entityType": "feed", "id": 12, "title": "c2-a"}, {"entityType": "feed", "id": 13, "title": "c2-b"}]
                    elif page == 3:
                        data = [{"entityType": "feed", "id": 14, "title": "c3-a"}, {"entityType": "feed", "id": 15, "title": "c3-b"}]
                    else:
                        # Duplicate page triggers early stop
                        data = [{"entityType": "feed", "id": 14, "title": "c3-a"}, {"entityType": "feed", "id": 15, "title": "c3-b"}]
                    body = json.dumps({"data": data}).encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(body)))
                    self.send_header("Connection", "keep-alive")
                    self.end_headers()
                    self.wfile.write(body)
                    return

                self.send_response(404)
                self.send_header("Content-Length", "0")
                self.end_headers()

            def log_message(self, format: str, *args) -> None:  # noqa: A002
                return

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _MultiPageHandler)
        http_port = server.server_address[1]
        t_http = threading.Thread(target=server.serve_forever, daemon=True)
        t_http.start()

        bridge = _MockBridgeServer(token="d" * 32)
        t_bridge = threading.Thread(target=bridge.serve_forever, daemon=True)
        t_bridge.start()

        try:
            pkg = "com.example.multi"
            cap_dir = self.sdcard_root / "Android" / "data" / pkg / "files" / "aha_captures"
            cap_dir.mkdir(parents=True, exist_ok=True)
            snap_path = cap_dir / "auth_snapshot.json"
            now_ms = int(time.time() * 1000)
            snap_path.write_text(
                json.dumps({
                    "schema_version": "aha.auth_snapshot.v1",
                    "package_name": pkg,
                    "app_version_name": "16.7.5",
                    "app_version_code": 2612081,
                    "updated_at_ms": now_ms,
                    "hosts": {
                        "127.0.0.1": {
                            "updated_at_ms": now_ms,
                            "headers": {"X-App-Token": "old-tok"},
                            "cookies": {},
                        }
                    },
                }),
                encoding="utf-8",
            )

            contract = {
                "package_name": pkg,
                "tools": [
                    {
                        "name": "multi_parallel_feed",
                        "method": "GET",
                        "url": f"http://127.0.0.1:{http_port}/v1/parallel",
                        "endpoint_key": f"GET 127.0.0.1:{http_port}/v1/parallel",
                        "input_schema": {
                            "type": "object",
                            "properties": {"page": {"type": "integer", "in": "query", "default": 1}},
                        },
                        "pagination": {
                            "strategy": "page_parallel",
                            "page_param": "page",
                            "start_page": 1,
                            "items_path": "data",
                            "item_filter": {"entityType": ["feed"]},
                            "dedup_key": "id",
                            "max_concurrency": 6,
                        },
                        "response_format": {
                            "mode": "markdown",
                            "items_path": "data",
                            "filter": {"entityType": ["feed"]},
                            "fields": {"id": "id", "title": "title"},
                            "max_items": 2,
                            "markdown_template": "- #{id}: {title}",
                        },
                    },
                    {
                        "name": "multi_cursor_feed",
                        "method": "GET",
                        "url": f"http://127.0.0.1:{http_port}/v1/cursor",
                        "endpoint_key": f"GET 127.0.0.1:{http_port}/v1/cursor",
                        "input_schema": {
                            "type": "object",
                            "properties": {
                                "page": {"type": "integer", "in": "query", "default": 1},
                                "firstItem": {"type": "string", "in": "query"},
                                "lastItem": {"type": "string", "in": "query"},
                            },
                        },
                        "pagination": {
                            "strategy": "cursor_sequential",
                            "page_param": "page",
                            "start_page": 1,
                            "items_path": "data",
                            "dedup_key": "id",
                            "first_cursor_param": "firstItem",
                            "next_cursor_param": "lastItem",
                            "first_cursor_from": "first_item.id",
                            "next_cursor_from": "last_item.id",
                        },
                        "response_projection": ["data[].id", "data[].title"],
                    },
                ],
            }
            aha_cli.put_contract(contract, do_sync_settled=False, cfg=self.cfg)

            # 1. Parallel 4 pages: executes concurrently (<< 320ms), preserves page order, dedups #102,
            #    and does NOT truncate 8 merged items down to contract's per-page max_items=2!
            t_start = time.monotonic()
            res_par = aha_cli.call_tool(
                "multi_parallel_feed", params={}, pages=4, concurrency=4, mode="auto", cfg=self.cfg
            )
            elapsed_s = time.monotonic() - t_start
            self.assertTrue(res_par["ok"])
            self.assertEqual("auth_snapshot", res_par["execution_mode"])
            self.assertLess(elapsed_s, 0.28, f"Expected parallel wave << 320ms, got {elapsed_s:.3f}s")
            pag = res_par["pagination"]
            self.assertEqual("page_parallel", pag["strategy"])
            self.assertEqual(4, pag["pages_fetched"])
            self.assertEqual(4, pag["concurrency"])
            self.assertEqual(9, pag["total_items_raw"])
            self.assertEqual(8, pag["unique_items"])
            self.assertEqual("reached_requested_pages", pag["stopped_reason"])
            ids = [row["id"] for row in res_par["format"]["data"]]
            self.assertEqual([101, 102, 201, 202, 301, 302, 401, 402], ids)

            # 2. Empty page stops subsequent waves (pages 6 and 7 are never fetched!)
            requested_pages.clear()
            res_stop = aha_cli.call_tool(
                "multi_parallel_feed", params={}, pages=7, concurrency=2, mode="auto", cfg=self.cfg
            )
            self.assertTrue(res_stop["ok"])
            self.assertEqual("empty_page", res_stop["pagination"]["stopped_reason"])
            self.assertNotIn(7, requested_pages)

            # 3. Cursor-sequential chains firstItem & lastItem accurately and stops early on duplicate page 4
            res_cur = aha_cli.call_tool(
                "multi_cursor_feed", params={}, pages=5, mode="auto", cfg=self.cfg
            )
            self.assertTrue(res_cur["ok"])
            self.assertEqual("cursor_sequential", res_cur["pagination"]["strategy"])
            self.assertEqual(1, res_cur["pagination"]["concurrency"])
            self.assertEqual(4, res_cur["pagination"]["pages_fetched"])
            self.assertEqual(6, res_cur["pagination"]["unique_items"])
            self.assertEqual("duplicate_page", res_cur["pagination"]["stopped_reason"])
            self.assertEqual(4, len(cursor_queries))
            self.assertNotIn("lastItem", cursor_queries[0])
            self.assertEqual("10", cursor_queries[1].get("firstItem"))
            self.assertEqual("11", cursor_queries[1].get("lastItem"))
            self.assertEqual("10", cursor_queries[2].get("firstItem"))
            self.assertEqual("13", cursor_queries[2].get("lastItem"))
            self.assertEqual([10, 11, 12, 13, 14, 15], [r["id"] for r in res_cur["format"]["data"]["data"]])

            # 4. Auto-escalation on 401 during multi-page call wakes headless ONCE, refreshes snapshot,
            #    replays remaining pages cleanly, and stops headless ONCE!
            auth_state["require_fresh"] = True
            ep_path = cap_dir / ".bridge_endpoint"

            def fake_wake_and_refresh(p: str, wait_sec: int = 5, cfg=None):
                # Bridge wake also refreshes auth_snapshot.json with fresh-tok on page 1 execute
                ep_path.write_text(
                    json.dumps({"port": bridge.server_address[1], "token": bridge.token, "pid": 5555}),
                    encoding="utf-8",
                )
                snap_path.write_text(
                    json.dumps({
                        "schema_version": "aha.auth_snapshot.v1",
                        "package_name": p,
                        "app_version_name": "16.7.5",
                        "app_version_code": 2612081,
                        "updated_at_ms": int(time.time() * 1000),
                        "hosts": {
                            "127.0.0.1": {
                                "updated_at_ms": int(time.time() * 1000),
                                "headers": {"X-App-Token": "fresh-tok"},
                                "cookies": {},
                            }
                        },
                    }),
                    encoding="utf-8",
                )
                return {
                    "ok": True, "package": p, "woken": True, "method": "provider",
                    "authority": f"{p}.androidx-startup", "pid": 5555,
                    "port": bridge.server_address[1], "bridge_ready": True, "path": str(ep_path),
                }

            def fake_stop_once(p: str, cfg=None):
                if ep_path.exists():
                    ep_path.unlink()
                return {"ok": True, "package": p, "stopped": True}

            with mock.patch.object(aha_cli, "wake_headless", side_effect=fake_wake_and_refresh) as mw, \
                    mock.patch.object(aha_cli, "stop_headless", side_effect=fake_stop_once) as ms:
                res_esc = aha_cli.call_tool(
                    "multi_parallel_feed", params={}, pages=3, concurrency=3, mode="auto", cfg=self.cfg
                )
                self.assertTrue(res_esc["ok"])
                self.assertTrue(res_esc["headless_woken"])
                self.assertTrue(res_esc["headless_stopped"])
                self.assertEqual(1, mw.call_count)
                self.assertEqual(1, ms.call_count)
                self.assertGreaterEqual(res_esc["pagination"]["unique_items"], 4)

            # 5. MCP tools/list exposes _pages & _concurrency, and tools/call with _pages=3 works
            auth_state["require_fresh"] = False
            srv = aha_mcp.AhaMcpServer(cfg=self.cfg)
            tools_map = {t["name"]: t for t in srv.build_tools_list()}
            dyn_props = tools_map["multi_parallel_feed"]["inputSchema"]["properties"]
            self.assertIn("_pages", dyn_props)
            self.assertIn("_concurrency", dyn_props)

            mcp_resp = srv.handle_message({
                "jsonrpc": "2.0",
                "id": 99,
                "method": "tools/call",
                "params": {
                    "name": "multi_parallel_feed",
                    "arguments": {"_pages": 3, "_concurrency": 3},
                },
            })
            self.assertFalse(mcp_resp["result"]["isError"])
            md_text = mcp_resp["result"]["content"][0]["text"]
            self.assertIn("- #101: p1-a", md_text)
            self.assertIn("- #302: p3-b", md_text)
            self.assertIn("pages_fetched=3/3", md_text)

            # 6. refine_tool_format supports patching pagination spec directly
            patched = aha_cli.refine_tool_format(
                "multi_parallel_feed",
                pagination={"strategy": "page_parallel", "page_param": "page", "max_concurrency": 4},
                do_sync_settled=False,
                cfg=self.cfg,
            )
            self.assertTrue(patched["ok"])
            reloaded = next(t for t in aha_cli.load_all_tools(cfg=self.cfg) if t["name"] == "multi_parallel_feed")
            self.assertEqual(4, reloaded["contract"]["pagination"]["max_concurrency"])
        finally:
            server.shutdown()
            server.server_close()
            bridge.shutdown()
            bridge.server_close()

    def test_probe_pagination_parallel_cursor_429_downshift_none_and_mcp(self) -> None:
        burst_lock = threading.Lock()
        in_flight = {"count": 0}

        class _ProbeHandler(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_GET(self) -> None:  # noqa: N802
                parsed = urllib.parse.urlsplit(self.path)
                qs = {k: v[0] for k, v in urllib.parse.parse_qs(parsed.query).items()}

                if parsed.path == "/v1/probe-par":
                    page = int(qs.get("page", "1"))
                    items = [{"id": page * 100 + 1, "name": f"p{page}-a"}, {"id": page * 100 + 2, "name": f"p{page}-b"}]
                    body = json.dumps({"data": items}).encode("utf-8")
                    self._send_json(200, body)
                    return

                if parsed.path == "/v1/probe-dup-unless-cursor":
                    last_item = qs.get("lastItem", "")
                    if not last_item:
                        items = [{"id": 10, "name": "a"}, {"id": 11, "name": "b"}]
                    elif last_item == "11":
                        items = [{"id": 12, "name": "c"}, {"id": 13, "name": "d"}]
                    elif last_item == "13":
                        items = [{"id": 14, "name": "e"}, {"id": 15, "name": "f"}]
                    else:
                        items = []
                    body = json.dumps({"data": items}).encode("utf-8")
                    self._send_json(200, body)
                    return

                if parsed.path == "/v1/probe-429-burst":
                    with burst_lock:
                        in_flight["count"] += 1
                        cur_in = in_flight["count"]
                    try:
                        time.sleep(0.05)
                        if cur_in > 1:
                            self._send_json(429, json.dumps({"error": "too_many_requests"}).encode("utf-8"))
                            return
                        page = int(qs.get("page", "1"))
                        items = [{"id": 500 + page * 10 + 1}, {"id": 500 + page * 10 + 2}]
                        self._send_json(200, json.dumps({"data": items}).encode("utf-8"))
                    finally:
                        with burst_lock:
                            in_flight["count"] -= 1
                    return

                if parsed.path == "/v1/probe-detail":
                    body = json.dumps({"data": {"id": 1, "name": "single-detail"}}).encode("utf-8")
                    self._send_json(200, body)
                    return

                self._send_json(404, b"{}")

            def _send_json(self, code: int, body: bytes) -> None:
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Connection", "keep-alive")
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, format: str, *args) -> None:  # noqa: A002
                return

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _ProbeHandler)
        port = server.server_address[1]
        t = threading.Thread(target=server.serve_forever, daemon=True)
        t.start()

        try:
            pkg = "com.example.probe"
            cap_dir = self.sdcard_root / "Android" / "data" / pkg / "files" / "aha_captures"
            cap_dir.mkdir(parents=True, exist_ok=True)
            now_ms = int(time.time() * 1000)
            (cap_dir / "auth_snapshot.json").write_text(
                json.dumps({
                    "schema_version": "aha.auth_snapshot.v1",
                    "package_name": pkg,
                    "app_version_name": "1.0",
                    "app_version_code": 100,
                    "updated_at_ms": now_ms,
                    "hosts": {
                        "127.0.0.1": {"updated_at_ms": now_ms, "headers": {"X-Probe": "1"}, "cookies": {}}
                    },
                }),
                encoding="utf-8",
            )

            contract = {
                "package_name": pkg,
                "tools": [
                    {
                        "name": "probe_par_list",
                        "method": "GET",
                        "url": f"http://127.0.0.1:{port}/v1/probe-par",
                        "endpoint_key": f"GET 127.0.0.1:{port}/v1/probe-par",
                        "input_schema": {"type": "object", "properties": {"page": {"type": "integer", "in": "query", "default": 1}}},
                    },
                    {
                        "name": "probe_cursor_feed",
                        "method": "GET",
                        "url": f"http://127.0.0.1:{port}/v1/probe-dup-unless-cursor",
                        "endpoint_key": f"GET 127.0.0.1:{port}/v1/probe-dup-unless-cursor",
                        "input_schema": {
                            "type": "object",
                            "properties": {
                                "page": {"type": "integer", "in": "query", "default": 1},
                                "firstItem": {"type": "string", "in": "query"},
                                "lastItem": {"type": "string", "in": "query"},
                            },
                        },
                    },
                    {
                        "name": "probe_burst_429",
                        "method": "GET",
                        "url": f"http://127.0.0.1:{port}/v1/probe-429-burst",
                        "endpoint_key": f"GET 127.0.0.1:{port}/v1/probe-429-burst",
                        "input_schema": {"type": "object", "properties": {"page": {"type": "integer", "in": "query", "default": 1}}},
                    },
                    {
                        "name": "probe_single_detail",
                        "method": "GET",
                        "url": f"http://127.0.0.1:{port}/v1/probe-detail",
                        "endpoint_key": f"GET 127.0.0.1:{port}/v1/probe-detail",
                        "input_schema": {"type": "object", "properties": {}},
                    },
                ],
            }
            aha_cli.put_contract(contract, do_sync_settled=False, cfg=self.cfg)

            # 1. Parallel-safe endpoint -> recommends page_parallel and --apply persists verified=True
            r_par = aha_cli.probe_tool_pagination(
                "probe_par_list", sample_pages=3, max_concurrency=4, apply=True, cfg=self.cfg
            )
            self.assertTrue(r_par["ok"])
            self.assertTrue(r_par["applied"])
            self.assertEqual("page_parallel", r_par["recommended_pagination"]["strategy"])
            self.assertTrue(r_par["recommended_pagination"]["verified"])
            reloaded = next(t for t in aha_cli.load_all_tools(cfg=self.cfg) if t["name"] == "probe_par_list")
            self.assertTrue(reloaded["contract"]["pagination"]["verified"])
            self.assertEqual("page_parallel", reloaded["contract"]["pagination"]["strategy"])

            # 2. Cursor-required endpoint -> detects duplicate_pages on page_parallel and selects cursor_sequential
            r_cur = aha_cli.probe_tool_pagination("probe_cursor_feed", sample_pages=3, cfg=self.cfg)
            self.assertTrue(r_cur["ok"])
            self.assertEqual("cursor_sequential", r_cur["recommended_pagination"]["strategy"])
            self.assertEqual("lastItem", r_cur["recommended_pagination"]["next_cursor_param"])
            self.assertEqual("last_item.id", r_cur["recommended_pagination"]["next_cursor_from"])
            par_cand = next(c for c in r_cur["candidates"] if c["strategy"] == "page_parallel")
            self.assertGreater(par_cand["duplicate_pages"], 0)

            # 3. 429 burst-limited endpoint -> prober recommends max_concurrency=1 + request_delay_ms=150
            r_429 = aha_cli.probe_tool_pagination("probe_burst_429", sample_pages=3, max_concurrency=3, cfg=self.cfg)
            self.assertTrue(r_429["ok"])
            self.assertEqual(1, r_429["recommended_pagination"]["max_concurrency"])
            self.assertGreater(r_429["recommended_transport"]["request_delay_ms"], 0)

            # Adaptive retry_on_429 downshifts during multi-page call and recovers all pages!
            call_429 = aha_cli.call_tool(
                "probe_burst_429", params={}, pages=3, concurrency=3, mode="snapshot", cfg=self.cfg
            )
            self.assertTrue(call_429["ok"])
            self.assertGreater(call_429["pagination"]["rate_limited_retries"], 0)
            self.assertEqual(6, call_429["pagination"]["unique_items"])

            # 4. Non-list detail endpoint -> recommends strategy="none", and pages=3 fetches 1 page cleanly
            r_det = aha_cli.probe_tool_pagination("probe_single_detail", apply=True, cfg=self.cfg)
            self.assertTrue(r_det["ok"])
            self.assertEqual("none", r_det["recommended_pagination"]["strategy"])
            self.assertEqual("no_list_items_detected", r_det["reason"])

            call_none = aha_cli.call_tool("probe_single_detail", params={}, pages=3, mode="snapshot", cfg=self.cfg)
            self.assertTrue(call_none["ok"])
            self.assertEqual("none", call_none["pagination"]["strategy"])
            self.assertEqual(1, call_none["pagination"]["pages_fetched"])
            self.assertEqual("pagination_disabled_for_tool", call_none["pagination"]["stopped_reason"])

            # 5. MCP aha_probe_pagination end-to-end
            srv = aha_mcp.AhaMcpServer(cfg=self.cfg)
            tool_names = {item["name"] for item in srv.build_tools_list()}
            self.assertIn("aha_probe_pagination", tool_names)
            ok_m, payload_m = srv.call_tool(
                "aha_probe_pagination",
                {"tool_name": "probe_cursor_feed", "sample_pages": 3, "apply": True},
            )
            self.assertTrue(ok_m)
            self.assertTrue(payload_m["applied"])
            self.assertEqual("cursor_sequential", payload_m["recommended_pagination"]["strategy"])
        finally:
            server.shutdown()
            server.server_close()

    def test_cli_ergonomics_trailing_json_apps_search_at_file_and_noise_strip(self) -> None:
        # Add noise endpoints with trailing annotations to verify strict METHOD host/path extraction
        doc = dict(self.contract)
        doc["noise_endpoints_excluded"] = [
            "GET 119.29.29.87/d (HTTPDNS)",
            "POST guid.tpns.tencent.com/guid/v4/register_device (push)",
        ]
        (self.adb_tools_dir / "com.example.shop.json").write_text(
            json.dumps(doc, ensure_ascii=False, indent=2), encoding="utf-8"
        )

        # Verify _normalize_global_json_flag allows --json after subcommands
        norm = aha_cli._normalize_global_json_flag(["tools", "apps", "--json"])
        self.assertEqual(["--json", "tools", "apps"], norm)

        # Verify @file.json loading
        pf = self.root / "params.json"
        pf.write_text('{"page": 2}', encoding="utf-8")
        self.assertEqual({"page": 2}, aha_cli._parse_json_arg(f"@{pf}", "--params"))

        # Verify strict endpoint extraction strips trailing annotations
        by_pkg = aha_cli.extract_settled_endpoints_by_pkg("com.example.shop", cfg=self.cfg)
        rules = by_pkg["com.example.shop"]
        self.assertIn("GET 119.29.29.87/d", rules)
        self.assertIn("POST guid.tpns.tencent.com/guid/v4/register_device", rules)
        self.assertFalse(any("(" in r for r in rules))

        # Verify CLI subprocess with trailing --json for `tools apps` and `tools list --search`
        env = os.environ.copy()
        env["AHA_ACTIVE_DIR"] = str(self.active_dir)
        env["AHA_TOOLS_DIR"] = str(self.tools_dir)
        env["AHA_ADB_TOOLS_DIR"] = str(self.adb_tools_dir)
        env["AHA_SDCARD_ROOT"] = str(self.sdcard_root)
        env["AHA_DISABLE_NSENTER"] = "1"
        cli_py = str(TOOLS_DIR / "aha_cli.py")

        p_apps = subprocess.run(
            [sys.executable, cli_py, "tools", "apps", "--json"],
            env=env, capture_output=True, text=True, check=True,
        )
        apps_res = json.loads(p_apps.stdout)
        self.assertTrue(apps_res["ok"])
        self.assertEqual(1, apps_res["count"])
        self.assertEqual("com.example.shop", apps_res["apps"][0]["package_name"])

        p_search = subprocess.run(
            [sys.executable, cli_py, "tools", "list", "--search", "feed", "--json"],
            env=env, capture_output=True, text=True, check=True,
        )
        search_res = json.loads(p_search.stdout)
        self.assertEqual(1, search_res["count"])
        self.assertEqual("shop_get_feed", search_res["tools"][0]["name"])

    def test_capture_mode_cli_reloads_live_bridge_preserves_on_sync_and_mcp(self) -> None:
        pkg = "com.example.shop"
        cap_dir = self.sdcard_root / "Android" / "data" / pkg / "files" / "aha_captures"
        cap_dir.mkdir(parents=True, exist_ok=True)

        bridge = _MockBridgeServer(token="cap-mode-tok")
        bt = threading.Thread(target=bridge.serve_forever, daemon=True)
        bt.start()
        try:
            ep_path = cap_dir / ".bridge_endpoint"
            ep_path.write_text(
                json.dumps({"port": bridge.server_address[1], "token": bridge.token, "pid": 4321}),
                encoding="utf-8",
            )

            # 1. Default mode before settled_endpoints.txt exists is "full"
            r_init = aha_cli.set_or_get_capture_mode(pkg, "get", cfg=self.cfg)
            self.assertTrue(r_init["ok"])
            self.assertEqual("full", r_init["mode"])
            self.assertEqual("drop", r_init["raw_mode"])

            # 2. Switch to auth_only -> writes # mode=auth_only & notifies live bridge via reload_settled
            r_set = aha_cli.set_or_get_capture_mode(pkg, "auth_only", cfg=self.cfg)
            self.assertTrue(r_set["ok"])
            self.assertEqual("auth_only", r_set["mode"])
            self.assertEqual("auth_only", r_set["raw_mode"])
            self.assertTrue(r_set["bridge_reloaded"])
            self.assertEqual(1, bridge.reloaded_count)
            settled_file = cap_dir / "settled_endpoints.txt"
            self.assertTrue(settled_file.is_file())
            self.assertIn("# mode=auth_only", settled_file.read_text(encoding="utf-8"))

            # 3. sync_settled_endpoints preserves # mode=auth_only instead of resetting to drop
            r_sync = aha_cli.sync_settled_endpoints(target_pkg=pkg, cfg=self.cfg)
            self.assertTrue(r_sync["ok"])
            self.assertEqual(2, bridge.reloaded_count)
            synced_text = settled_file.read_text(encoding="utf-8")
            self.assertIn("# mode=auth_only", synced_text)
            self.assertIn("GET api.shop.test/v1/feed", synced_text)

            # 4. MCP aha_capture_mode meta-tool is registered and toggles back to full
            srv = aha_mcp.AhaMcpServer(cfg=self.cfg)
            tool_names = {item["name"] for item in srv.build_tools_list()}
            self.assertIn("aha_capture_mode", tool_names)

            ok_get, payload_get = srv.call_tool("aha_capture_mode", {"package": pkg})
            self.assertTrue(ok_get)
            self.assertEqual("auth_only", payload_get["mode"])

            ok_full, payload_full = srv.call_tool(
                "aha_capture_mode", {"package": pkg, "mode": "full"}
            )
            self.assertTrue(ok_full)
            self.assertEqual("full", payload_full["mode"])
            self.assertTrue(payload_full["bridge_reloaded"])
            self.assertEqual(3, bridge.reloaded_count)
            full_text = settled_file.read_text(encoding="utf-8")
            self.assertIn("# mode=drop", full_text)
            self.assertIn("GET api.shop.test/v1/feed", full_text)

            # 5. clear_captures deletes shards + captured_endpoints.idx and resets live bridge index
            shard_f = cap_dir / "capture-1797250000000-0001.jsonl"
            idx_f = cap_dir / "captured_endpoints.idx"
            shard_f.write_text('{"method":"GET","status_code":200}\n', encoding="utf-8")
            idx_f.write_text("# aha.captured_index.v1\nGET api.shop.test/v1/feed\t1\t1\t1000\n", encoding="utf-8")
            with mock.patch.dict(os.environ, {"AHA_DISABLE_NSENTER": "1"}):
                clr_res = aha_cli.clear_captures(pkg, cfg=self.cfg)
            self.assertTrue(clr_res["ok"])
            self.assertEqual(1, clr_res["deleted_files"])
            self.assertTrue(clr_res["index_cleared"])
            self.assertTrue(clr_res["bridge_index_reset"])
            self.assertEqual(3, clr_res["bridge_index_cleared"])
            self.assertEqual(1, bridge.reset_index_count)
            self.assertFalse(shard_f.exists())
            self.assertFalse(idx_f.exists())

            # 6. CLI capture-policy & capture-index notify live bridge + MCP aha_capture_policy
            with mock.patch.dict(os.environ, {"AHA_DISABLE_NSENTER": "1"}):
                pol_set = aha_cli.manage_capture_policy(
                    pkg, action="set", mode="full", dedup_mode="once_complete", upgrade_on_new_params=False, cfg=self.cfg
                )
                self.assertTrue(pol_set["ok"])
                self.assertTrue(pol_set["bridge_reloaded"])
                self.assertFalse(pol_set["upgrade_on_new_params"])
                self.assertEqual(1, bridge.reload_policy_count)

                pol_inc = aha_cli.manage_capture_policy(
                    pkg, action="include", pattern="api.shop.test/v1/*", cfg=self.cfg
                )
                self.assertTrue(pol_inc["ok"])
                self.assertEqual(["api.shop.test/v1/*"], pol_inc["include"])
                self.assertEqual(2, bridge.reload_policy_count)

                idx_lck = aha_cli.manage_capture_index(
                    pkg, action="lock", endpoint_key="GET api.shop.test/v1/feed", cfg=self.cfg
                )
                self.assertTrue(idx_lck["ok"])
                self.assertTrue(idx_lck["bridge_updated"])
                self.assertEqual(["GET api.shop.test/v1/feed"], bridge.locked_endpoints)

                idx_rst = aha_cli.manage_capture_index(
                    pkg, action="reset", endpoint_key="GET api.shop.test/v1/feed", cfg=self.cfg
                )
                self.assertTrue(idx_rst["ok"])
                self.assertTrue(idx_rst["bridge_updated"])
                self.assertEqual("GET api.shop.test/v1/feed", bridge.last_reset_endpoint)

                # MCP aha_capture_policy tool
                self.assertIn("aha_capture_policy", tool_names)
                ok_mcp_inc, res_mcp_inc = srv.call_tool(
                    "aha_capture_policy",
                    {"package": pkg, "action": "exclude", "pattern": "log.shop.test/*"},
                )
                self.assertTrue(ok_mcp_inc)
                self.assertEqual(["log.shop.test/*"], res_mcp_inc["exclude"])

                ok_mcp_list, res_mcp_list = srv.call_tool(
                    "aha_capture_policy",
                    {"package": pkg, "action": "index_list"},
                )
                self.assertTrue(ok_mcp_list)
                self.assertEqual(0, res_mcp_list["complete"])
        finally:
            bridge.shutdown()
            bridge.server_close()

    def test_auth_query_params_selection_injection_capture_fallback_error_codes_and_status(self) -> None:
        # 1. Unit test _select_snapshot_query_params exact + parent-domain newest fallback
        snap_sample = {
            "hosts": {
                "app.bilibili.com": {
                    "updated_at_ms": 2000,
                    "headers": {"User-Agent": "BiliDroid/9.22.0"},
                    "cookies": {},
                    "query_params": {"access_key": "ak_newest", "appkey": "1d8b6e7d45233436"},
                },
                "passport.bilibili.com": {
                    "updated_at_ms": 1000,
                    "headers": {},
                    "cookies": {},
                    "query_params": {"access_key": "ak_older"},
                },
                "api.other.test": {
                    "updated_at_ms": 9999,
                    "headers": {},
                    "cookies": {},
                    "query_params": {"access_key": "ak_other"},
                },
            }
        }
        q_exact, h_exact = aha_cli._select_snapshot_query_params(snap_sample, "app.bilibili.com")
        self.assertEqual("app.bilibili.com", h_exact)
        self.assertEqual("ak_newest", q_exact["access_key"])

        q_parent, h_parent = aha_cli._select_snapshot_query_params(snap_sample, "api.bilibili.com")
        self.assertEqual("app.bilibili.com", h_parent)
        self.assertEqual("ak_newest", q_parent["access_key"])

        q_none, h_none = aha_cli._select_snapshot_query_params(snap_sample, "api.unrelated.example")
        self.assertEqual({}, q_none)
        self.assertEqual("", h_none)

        # 2. Local HTTP server validating query param injection, explicit override preservation,
        #    capture fallback, and business auth_error_codes (-101) escalation.
        seen_queries: list[dict[str, str]] = []
        server_state = {"expected_ak": "ak_snap_v1"}

        class _QueryAuthHandler(http.server.BaseHTTPRequestHandler):
            def do_GET(self) -> None:  # noqa: N802
                parsed = urllib.parse.urlsplit(self.path)
                qs = {k: v[0] for k, v in urllib.parse.parse_qs(parsed.query).items()}
                seen_queries.append(qs)
                if parsed.path == "/x/v2/playurl":
                    if qs.get("access_key") != server_state["expected_ak"]:
                        body = json.dumps({"code": -101, "message": "账号未登录"}).encode("utf-8")
                    else:
                        body = json.dumps({"code": 0, "data": {"bvid": qs.get("bvid", ""), "ak_ok": True}}).encode("utf-8")
                elif parsed.path == "/x/v2/public":
                    body = json.dumps({"code": 0, "data": {"has_ak": "access_key" in qs}}).encode("utf-8")
                else:
                    body = b"{}"
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, format: str, *args) -> None:  # noqa: A002
                return

        httpd = http.server.HTTPServer(("127.0.0.1", 0), _QueryAuthHandler)
        port = httpd.server_address[1]
        t_http = threading.Thread(target=httpd.serve_forever, daemon=True)
        t_http.start()

        bridge = _MockBridgeServer(token="q" * 32)
        t_bridge = threading.Thread(target=bridge.serve_forever, daemon=True)
        t_bridge.start()

        try:
            pkg = "tv.danmaku.bili"
            cap_dir = self.sdcard_root / "Android" / "data" / pkg / "files" / "aha_captures"
            cap_dir.mkdir(parents=True, exist_ok=True)
            now_ms = int(time.time() * 1000)
            snap_path = cap_dir / "auth_snapshot.json"
            snap_path.write_text(
                json.dumps({
                    "schema_version": "aha.auth_snapshot.v1",
                    "package_name": pkg,
                    "app_version_name": "9.22.0",
                    "app_version_code": 9220000,
                    "updated_at_ms": now_ms,
                    "hosts": {
                        "127.0.0.1": {
                            "updated_at_ms": now_ms,
                            "headers": {"User-Agent": "BiliDroid/9.22.0"},
                            "cookies": {},
                            "query_params": {"access_key": "ak_snap_v1", "appkey": "1d8b6e7d45233436"},
                        }
                    },
                }),
                encoding="utf-8",
            )

            contract = {
                "package_name": pkg,
                "auth_spec": {
                    "tier": "auto",
                    "auth_error_codes": [-101, -352, -663],
                    "stop_after_headless": True,
                },
                "tools": [
                    {
                        "name": "bili_get_playurl",
                        "method": "GET",
                        "url": f"http://127.0.0.1:{port}/x/v2/playurl",
                        "endpoint_key": f"GET 127.0.0.1:{port}/x/v2/playurl",
                        "auth_spec": {
                            "auth_query_params": ["access_key"],
                        },
                        "input_schema": {
                            "type": "object",
                            "properties": {
                                "bvid": {"type": "string", "in": "query"},
                                "access_key": {"type": "string", "in": "query"},
                            },
                            "required": ["bvid"],
                        },
                    },
                    {
                        "name": "bili_public_feed",
                        "method": "GET",
                        "url": f"http://127.0.0.1:{port}/x/v2/public",
                        "endpoint_key": f"GET 127.0.0.1:{port}/x/v2/public",
                        "input_schema": {"type": "object", "properties": {}},
                    },
                ],
            }
            aha_cli.put_contract(contract, do_sync_settled=False, cfg=self.cfg)

            # 2a. auth-status reports query_param_count and query_param_keys without leaking values
            with mock.patch.object(aha_cli, "get_installed_app_version", return_value=("9.22.0", 9220000)):
                ast = aha_cli.get_auth_status(pkg, cfg=self.cfg)
            self.assertTrue(ast["ok"])
            host_st = ast["apps"][0]["hosts"][0]
            self.assertEqual(2, host_st["query_param_count"])
            self.assertEqual(["access_key", "appkey"], host_st["query_param_keys"])
            self.assertNotIn("ak_snap_v1", json.dumps(ast))

            # 2b. Tool with auth_query_params automatically injects access_key from auth_snapshot.json
            seen_queries.clear()
            res_ok = aha_cli.call_tool("bili_get_playurl", params={"bvid": "BV1xx"}, mode="snapshot", cfg=self.cfg)
            self.assertTrue(res_ok["ok"])
            self.assertEqual("auth_snapshot", res_ok["execution_mode"])
            self.assertEqual("ak_snap_v1", seen_queries[-1].get("access_key"))
            self.assertNotIn("appkey", seen_queries[-1])  # only declared auth_query_params injected

            # 2c. Caller-provided access_key is NEVER overwritten
            server_state["expected_ak"] = "ak_caller_explicit"
            res_explicit = aha_cli.call_tool(
                "bili_get_playurl",
                params={"bvid": "BV1xx", "access_key": "ak_caller_explicit"},
                mode="snapshot",
                cfg=self.cfg,
            )
            self.assertTrue(res_explicit["ok"])
            self.assertEqual("ak_caller_explicit", seen_queries[-1].get("access_key"))

            # 2d. Tool without auth_query_params does NOT get access_key injected
            res_pub = aha_cli.call_tool("bili_public_feed", params={}, mode="snapshot", cfg=self.cfg)
            self.assertTrue(res_pub["ok"])
            self.assertFalse(res_pub["format"]["data"]["data"]["has_ak"])

            # 2e. HTTP 200 with code=-101 triggers auth_error_codes detection and auto escalation
            server_state["expected_ak"] = "ak_fresh_after_wake"
            ep_path = cap_dir / ".bridge_endpoint"

            def fake_wake(p: str, wait_sec: int = 5, cfg=None):
                ep_path.write_text(
                    json.dumps({"port": bridge.server_address[1], "token": bridge.token, "pid": 7777}),
                    encoding="utf-8",
                )
                return {
                    "ok": True, "package": p, "woken": True, "method": "provider",
                    "authority": f"{p}.androidx-startup", "pid": 7777,
                    "port": bridge.server_address[1], "bridge_ready": True, "path": str(ep_path),
                }

            def fake_stop(p: str, cfg=None):
                if ep_path.exists():
                    ep_path.unlink()
                return {"ok": True, "package": p, "stopped": True}

            with mock.patch.object(aha_cli, "wake_headless", side_effect=fake_wake) as mw, \
                    mock.patch.object(aha_cli, "stop_headless", side_effect=fake_stop) as ms:
                res_esc = aha_cli.call_tool(
                    "bili_get_playurl", params={"bvid": "BV1yy"}, mode="auto", cfg=self.cfg
                )
                self.assertTrue(res_esc["ok"])
                self.assertEqual("headless_wake_bridge", res_esc["execution_mode"])
                self.assertTrue(res_esc["headless_woken"])
                self.assertTrue(res_esc["headless_stopped"])
                self.assertEqual(1, mw.call_count)
                self.assertEqual(1, ms.call_count)

            # 2f. Legacy auth_snapshot.json without query_params falls back to capture-*.jsonl
            snap_path.write_text(
                json.dumps({
                    "schema_version": "aha.auth_snapshot.v1",
                    "package_name": pkg,
                    "app_version_name": "9.22.0",
                    "app_version_code": 9220000,
                    "updated_at_ms": now_ms,
                    "hosts": {
                        "127.0.0.1": {
                            "updated_at_ms": now_ms,
                            "headers": {"User-Agent": "BiliDroid/9.22.0"},
                            "cookies": {},
                        }
                    },
                }),
                encoding="utf-8",
            )
            (cap_dir / "capture-1797260000000-0001.jsonl").write_text(
                json.dumps({
                    "host": "127.0.0.1",
                    "url": f"http://127.0.0.1:{port}/x/v2/feed?access_key=ak_from_capture&sign=ignore_me",
                    "query_params": {"access_key": ["ak_from_capture"], "sign": ["ignore_me"]},
                }) + "\n",
                encoding="utf-8",
            )
            server_state["expected_ak"] = "ak_from_capture"
            res_cap_fb = aha_cli.call_tool(
                "bili_get_playurl", params={"bvid": "BV1zz"}, mode="snapshot", cfg=self.cfg
            )
            self.assertTrue(res_cap_fb["ok"])
            self.assertEqual("ak_from_capture", seen_queries[-1].get("access_key"))
            self.assertNotIn("sign", seen_queries[-1])
        finally:
            httpd.shutdown()
            httpd.server_close()
            bridge.shutdown()
            bridge.server_close()

    def test_fetch_media_referer_check_streaming_write_and_max_size_abort(self) -> None:
        media_payload = (b"AHA_MP4_CHUNK_" * 8192)[:160_000]  # 160 KiB (> 2 chunks of 64 KiB)
        received_headers: list[dict[str, str]] = []

        class _MediaHandler(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_GET(self) -> None:  # noqa: N802
                hdrs = {k.lower(): v for k, v in self.headers.items()}
                received_headers.append(hdrs)
                if self.path == "/video/require-referer.mp4":
                    if hdrs.get("referer") != "https://www.bilibili.com/":
                        body = b"Forbidden: missing referer"
                        self.send_response(403)
                        self.send_header("Content-Type", "text/plain")
                        self.send_header("Content-Length", str(len(body)))
                        self.end_headers()
                        self.wfile.write(body)
                        return
                    self.send_response(200)
                    self.send_header("Content-Type", "video/mp4")
                    self.send_header("Content-Length", str(len(media_payload)))
                    self.end_headers()
                    self.wfile.write(media_payload)
                    return

                if self.path == "/video/chunked-oversize.mp4":
                    self.send_response(200)
                    self.send_header("Content-Type", "video/mp4")
                    self.send_header("Transfer-Encoding", "chunked")
                    self.end_headers()
                    chunk = b"X" * 32768
                    for _ in range(8):  # 256 KiB streamed without Content-Length
                        try:
                            self.wfile.write(f"{len(chunk):x}\r\n".encode("ascii"))
                            self.wfile.write(chunk)
                            self.wfile.write(b"\r\n")
                            self.wfile.flush()
                        except OSError:
                            return
                    try:
                        self.wfile.write(b"0\r\n\r\n")
                    except OSError:
                        return
                    return

                if self.path == "/video/redirect.mp4":
                    self.send_response(302)
                    self.send_header("Location", "/video/require-referer.mp4")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return

                self.send_response(404)
                self.send_header("Content-Length", "0")
                self.end_headers()

            def log_message(self, format: str, *args) -> None:  # noqa: A002
                return

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _MediaHandler)
        port = server.server_address[1]
        t = threading.Thread(target=server.serve_forever, daemon=True)
        t.start()

        try:
            pkg = "tv.danmaku.bili"
            cap_dir = self.sdcard_root / "Android" / "data" / pkg / "files" / "aha_captures"
            cap_dir.mkdir(parents=True, exist_ok=True)
            now_ms = int(time.time() * 1000)
            (cap_dir / "auth_snapshot.json").write_text(
                json.dumps({
                    "schema_version": "aha.auth_snapshot.v1",
                    "package_name": pkg,
                    "app_version_name": "9.22.0",
                    "app_version_code": 9220000,
                    "updated_at_ms": now_ms,
                    "hosts": {
                        "api.bilibili.com": {
                            "updated_at_ms": now_ms,
                            "headers": {
                                "User-Agent": "Mozilla/5.0 BiliDroid/9.22.0",
                                "Cookie": "SESSDATA=secret-cookie",
                                "Authorization": "Bearer secret-jwt",
                            },
                            "cookies": {"SESSDATA": "secret-cookie"},
                        }
                    },
                }),
                encoding="utf-8",
            )

            out_dir = self.root / "media_out"

            # 1. Without Referer -> server returns 403, no file created
            out_403 = out_dir / "fail_403.mp4"
            res_403 = aha_cli.fetch_media(
                f"http://127.0.0.1:{port}/video/require-referer.mp4",
                out_path=str(out_403),
                cfg=self.cfg,
            )
            self.assertFalse(res_403["ok"])
            self.assertEqual(403, res_403["status_code"])
            self.assertFalse(out_403.exists())

            # 2. With --app tv.danmaku.bili -> reuses snapshot User-Agent (without leaking Cookie
            #    to unrelated host 127.0.0.1), auto-applies default Bilibili Referer, follows redirect,
            #    streams >64 KiB payload cleanly, and writes exact bytes atomically.
            received_headers.clear()
            out_ok = out_dir / "bili_clip.mp4"
            res_ok = aha_cli.fetch_media(
                f"http://127.0.0.1:{port}/video/redirect.mp4",
                out_path=str(out_ok),
                app=pkg,
                cfg=self.cfg,
            )
            self.assertTrue(res_ok["ok"])
            self.assertEqual(200, res_ok["status_code"])
            self.assertEqual(len(media_payload), res_ok["bytes"])
            self.assertEqual("video/mp4", res_ok["content_type"])
            self.assertEqual("127.0.0.1", res_ok["url_host"])
            self.assertEqual(str(out_ok), res_ok["out_path"])
            self.assertIsInstance(res_ok["elapsed_ms"], int)
            self.assertEqual(media_payload, out_ok.read_bytes())
            self.assertEqual([], list(out_dir.glob("*.tmp.*")))
            self.assertEqual("Mozilla/5.0 BiliDroid/9.22.0", received_headers[-1].get("user-agent"))
            self.assertEqual("https://www.bilibili.com/", received_headers[-1].get("referer"))
            self.assertNotIn("cookie", received_headers[-1])
            self.assertNotIn("authorization", received_headers[-1])

            # 3. Size limit abort (Content-Length pre-check)
            out_cl_abort = out_dir / "abort_cl.mp4"
            res_cl_abort = aha_cli.fetch_media(
                f"http://127.0.0.1:{port}/video/require-referer.mp4",
                out_path=str(out_cl_abort),
                referer="https://www.bilibili.com/",
                max_bytes=50_000,
                cfg=self.cfg,
            )
            self.assertFalse(res_cl_abort["ok"])
            self.assertIn("exceeds", res_cl_abort["error"])
            self.assertFalse(out_cl_abort.exists())
            self.assertEqual([], list(out_dir.glob("*.tmp.*")))

            # 4. Size limit abort during chunked streaming (no Content-Length)
            out_chunk_abort = out_dir / "abort_chunked.mp4"
            res_chunk_abort = aha_cli.fetch_media(
                f"http://127.0.0.1:{port}/video/chunked-oversize.mp4",
                out_path=str(out_chunk_abort),
                max_bytes=100_000,
                cfg=self.cfg,
            )
            self.assertFalse(res_chunk_abort["ok"])
            self.assertIn("aborted", res_chunk_abort["error"])
            self.assertFalse(out_chunk_abort.exists())
            self.assertEqual([], list(out_dir.glob("*.tmp.*")))

            # 5. CLI subprocess `aha fetch-media ... --json`
            out_cli = out_dir / "cli_clip.mp4"
            env = os.environ.copy()
            env["AHA_ACTIVE_DIR"] = str(self.active_dir)
            env["AHA_TOOLS_DIR"] = str(self.tools_dir)
            env["AHA_ADB_TOOLS_DIR"] = str(self.adb_tools_dir)
            env["AHA_SDCARD_ROOT"] = str(self.sdcard_root)
            env["AHA_DISABLE_NSENTER"] = "1"
            cli_py = str(TOOLS_DIR / "aha_cli.py")
            proc = subprocess.run(
                [
                    sys.executable, cli_py, "fetch-media",
                    f"http://127.0.0.1:{port}/video/require-referer.mp4",
                    "--out", str(out_cli),
                    "--referer", "https://www.bilibili.com/",
                    "--max-mb", "5",
                    "--timeout", "10",
                    "--json",
                ],
                env=env,
                capture_output=True,
                text=True,
                check=True,
            )
            cli_res = json.loads(proc.stdout)
            self.assertTrue(cli_res["ok"])
            self.assertEqual(len(media_payload), cli_res["bytes"])
            self.assertEqual(media_payload, out_cli.read_bytes())
        finally:
            server.shutdown()
            server.server_close()

    def test_response_samples_lifecycle_multipage_probe_isolation_cli_and_mcp(self) -> None:
        long_url = "https://video.example.test/play?" + ("k=abcdefghij&" * 45)
        self.assertGreater(len(long_url), 500)

        class _SampleMockHandler(http.server.BaseHTTPRequestHandler):
            def do_GET(self) -> None:  # noqa: N802
                parsed = urllib.parse.urlparse(self.path)
                qs = urllib.parse.parse_qs(parsed.query)
                page = int(qs.get("page", ["1"])[0])
                items = [
                    {
                        "id": page * 100 + i,
                        "value": f"item-{page}-{i}",
                        "play_url": f"{long_url}id={page * 100 + i}",
                        "owner": {"name": f"up-{page}-{i}"},
                    }
                    for i in range(1, 4)
                ]
                body = json.dumps({"code": 0, "data": {"list": items}}, ensure_ascii=False).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, format: str, *args) -> None:  # noqa: A002
                return

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _SampleMockHandler)
        port = server.server_address[1]
        t = threading.Thread(target=server.serve_forever, daemon=True)
        t.start()
        try:
            pkg = "com.example.sampleapp"
            samples_dir = self.root / "adb" / "aha" / "call_samples"
            cfg = dict(self.cfg, samples_dir=str(samples_dir))
            cap_dir = self.sdcard_root / "Android" / "data" / pkg / "files" / "aha_captures"
            cap_dir.mkdir(parents=True, exist_ok=True)
            (cap_dir / "auth_snapshot.json").write_text(
                json.dumps({
                    "package": pkg,
                    "hosts": {"127.0.0.1": {"headers": {"User-Agent": "SampleApp/1.0"}}},
                }),
                encoding="utf-8",
            )
            contract_doc = {
                "package_name": pkg,
                "app_name": "SampleApp",
                "tools": [
                    {
                        "name": "sample_list_videos",
                        "description": "List videos",
                        "method": "GET",
                        "url": f"http://127.0.0.1:{port}/v1/videos",
                        "endpoint_key": f"GET 127.0.0.1:{port}/v1/videos",
                        "input_schema": {
                            "type": "object",
                            "properties": {
                                "page": {"type": "integer", "in": "query", "default": 1},
                                "keyword": {"type": "string", "in": "query"},
                                "access_key": {"type": "string", "in": "query"},
                                "token": {"type": "string", "in": "query"},
                            },
                        },
                        "response_format": {
                            "mode": "markdown",
                            "items_path": "data.list",
                            "fields": {
                                "keyword": "wrong_keyword_field",
                                "play_url": "play_url",
                            },
                            "max_field_chars": 400,
                            "markdown_template": "- {keyword}: {play_url}",
                        },
                        "pagination": {
                            "strategy": "page_parallel",
                            "page_param": "page",
                            "start_page": 1,
                            "items_path": "data.list",
                            "dedup_key": "id",
                            "max_concurrency": 2,
                        },
                    }
                ],
            }
            aha_cli.put_contract(contract_doc, do_sync_settled=False, cfg=cfg)

            # 1. Single-page call auto-saves sample, strips sensitive params, attaches sample_id
            res1 = aha_cli.call_tool(
                "sample_list_videos",
                params={"page": 1, "keyword": "demo", "access_key": "secret-ak", "token": "secret-tok"},
                mode="snapshot",
                cfg=cfg,
            )
            self.assertTrue(res1["ok"])
            self.assertIn("sample_id", res1)
            self.assertNotIn("sample_id", res1["format"])
            sid1 = res1["sample_id"]

            listed = aha_cli.list_response_samples(tool_name="sample_list_videos", cfg=cfg)
            self.assertEqual(1, listed["count"])
            self.assertEqual(sid1, listed["samples"][0]["sample_id"])
            self.assertEqual({"page": 1, "keyword": "demo"}, listed["samples"][0]["params"])
            self.assertEqual(1, listed["samples"][0]["pages_fetched"])

            # 2. AHA_SAVE_SAMPLES=0 skips sample storage
            with mock.patch.dict(os.environ, {"AHA_SAVE_SAMPLES": "0"}):
                res_nosave = aha_cli.call_tool(
                    "sample_list_videos",
                    params={"page": 1, "keyword": "nosave"},
                    mode="snapshot",
                    cfg=cfg,
                )
            self.assertTrue(res_nosave["ok"])
            self.assertNotIn("sample_id", res_nosave)
            self.assertEqual(1, aha_cli.list_response_samples(tool_name="sample_list_videos", cfg=cfg)["count"])

            # 3. probe-pagination must NOT pollute sample store
            probe_res = aha_cli.probe_tool_pagination(
                "sample_list_videos",
                params={"page": 1},
                sample_pages=2,
                max_concurrency=2,
                mode="snapshot",
                cfg=cfg,
            )
            self.assertTrue(probe_res["ok"])
            self.assertEqual(1, aha_cli.list_response_samples(tool_name="sample_list_videos", cfg=cfg)["count"])

            # 4. Multi-page call saves merged payload with pages_fetched=2
            res_mp = aha_cli.call_tool(
                "sample_list_videos",
                params={"page": 1, "keyword": "multi"},
                mode="snapshot",
                pages=2,
                concurrency=2,
                cfg=cfg,
            )
            self.assertTrue(res_mp["ok"])
            self.assertIn("sample_id", res_mp)
            sid_mp = res_mp["sample_id"]
            listed_after_mp = aha_cli.list_response_samples(tool_name="sample_list_videos", cfg=cfg)
            self.assertEqual(2, listed_after_mp["count"])
            latest_meta = listed_after_mp["samples"][0]
            self.assertEqual(sid_mp, latest_meta["sample_id"])
            self.assertEqual(2, latest_meta["pages_fetched"])
            self.assertEqual(6, latest_meta["item_count"])

            # 5. CLI subprocess: --no-save-sample, samples list/show/test-format(--apply), tools refine-format --projection-json
            env = os.environ.copy()
            env["AHA_ACTIVE_DIR"] = str(self.active_dir)
            env["AHA_TOOLS_DIR"] = str(self.tools_dir)
            env["AHA_ADB_TOOLS_DIR"] = str(self.adb_tools_dir)
            env["AHA_SDCARD_ROOT"] = str(self.sdcard_root)
            env["AHA_SAMPLES_DIR"] = str(samples_dir)
            env["AHA_DISABLE_NSENTER"] = "1"
            cli_py = str(TOOLS_DIR / "aha_cli.py")

            proc_nosave = subprocess.run(
                [sys.executable, cli_py, "call", "sample_list_videos", "--params", '{"page":1}', "--mode", "snapshot", "--no-save-sample", "--json"],
                env=env, capture_output=True, text=True, check=True,
            )
            cli_nosave = json.loads(proc_nosave.stdout)
            self.assertTrue(cli_nosave["ok"])
            self.assertNotIn("sample_id", cli_nosave)

            proc_show = subprocess.run(
                [sys.executable, cli_py, "samples", "show", "sample_list_videos", "--section", "summary", "--json"],
                env=env, capture_output=True, text=True, check=True,
            )
            show_out = json.loads(proc_show.stdout)
            self.assertTrue(show_out["ok"])
            self.assertEqual("keyword", show_out["diagnostics"]["missing_or_null_fields"][0]["field"])
            self.assertEqual("play_url", show_out["diagnostics"]["truncated_fields"][0]["field"])

            fmt_file = self.root / "new_fmt.json"
            fmt_file.write_text(
                json.dumps({
                    "mode": "markdown",
                    "items_path": "data.list",
                    "fields": {"keyword": "value", "author": "owner.name", "play_url": "play_url"},
                    "max_field_chars": 1200,
                    "markdown_template": "- {keyword} by {author}: {play_url}",
                }),
                encoding="utf-8",
            )
            proc_tf = subprocess.run(
                [
                    sys.executable, cli_py, "samples", "test-format", "sample_list_videos",
                    "--format-json", f"@{fmt_file}",
                    "--projection-json", '["data.list[].id","data.list[].value","data.list[].play_url"]',
                    "--apply", "--no-sync-settled",
                    "--description", "Fixed video list",
                    "--json",
                ],
                env=env, capture_output=True, text=True, check=True,
            )
            tf_out = json.loads(proc_tf.stdout)
            self.assertTrue(tf_out["ok"])
            self.assertTrue(tf_out["applied"])
            self.assertEqual(0, len(tf_out["after"]["missing_or_null_fields"]))
            self.assertEqual(0, len(tf_out["after"]["truncated_fields"]))
            self.assertIn("item-1-1 by up-1-1", tf_out["after"]["preview"]["text"])

            # Verify refine-format --projection-json standalone
            proc_ref = subprocess.run(
                [
                    sys.executable, cli_py, "tools", "refine-format", "sample_list_videos",
                    "--projection-json", '["data.list[].id","data.list[].value"]',
                    "--no-sync-settled", "--json",
                ],
                env=env, capture_output=True, text=True, check=True,
            )
            self.assertTrue(json.loads(proc_ref.stdout)["ok"])
            persisted = json.loads((self.adb_tools_dir / f"{pkg}.json").read_text(encoding="utf-8"))
            self.assertEqual(["data.list[].id", "data.list[].value"], persisted["tools"][0]["response_projection"])

            # 6. MCP aha_response_samples end-to-end dispatch (list, inspect, test_format, clear)
            srv = aha_mcp.AhaMcpServer(cfg=cfg)
            tool_names = [item["name"] for item in srv.build_tools_list()]
            self.assertIn("aha_response_samples", tool_names)

            ok_l, pl_l = srv.call_tool("aha_response_samples", {"action": "list", "tool_name": "sample_list_videos"})
            self.assertTrue(ok_l)
            self.assertEqual(2, pl_l["count"])

            ok_i, pl_i = srv.call_tool(
                "aha_response_samples",
                {"action": "inspect", "tool_name": "sample_list_videos", "section": "schema"},
            )
            self.assertTrue(ok_i)
            self.assertIn("data.list[].owner.name", "\n".join(pl_i["schema"]["lines"]))

            # Verify MCP handle_message returns structured JSON even for section="formatted" (markdown mode)
            rpc_fmt = srv.handle_message({
                "jsonrpc": "2.0",
                "id": 99,
                "method": "tools/call",
                "params": {
                    "name": "aha_response_samples",
                    "arguments": {"action": "inspect", "tool_name": "sample_list_videos", "section": "formatted"},
                },
            })
            parsed_rpc_fmt = json.loads(rpc_fmt["result"]["content"][0]["text"])
            self.assertEqual("formatted", parsed_rpc_fmt["section"])
            self.assertEqual("markdown", parsed_rpc_fmt["format"]["mode"])

            ok_tf, pl_tf = srv.call_tool(
                "aha_response_samples",
                {
                    "action": "test_format",
                    "tool_name": "sample_list_videos",
                    "response_format": {
                        "mode": "projected",
                        "items_path": "data.list",
                        "fields": {"id": "id", "keyword": "value"},
                    },
                    "apply": True,
                    "sync_settled": False,
                },
            )
            self.assertTrue(ok_tf)
            self.assertTrue(pl_tf["applied"])
            self.assertEqual("projected", pl_tf["after"]["mode"])

            ok_up, pl_up = srv.call_tool(
                "aha_contract_upsert",
                {
                    "tool_name": "sample_list_videos",
                    "response_projection": ["data.list[].id"],
                    "sync_settled": False,
                },
            )
            self.assertTrue(ok_up)
            persisted2 = json.loads((self.adb_tools_dir / f"{pkg}.json").read_text(encoding="utf-8"))
            self.assertEqual(["data.list[].id"], persisted2["tools"][0]["response_projection"])

            ok_c, pl_c = srv.call_tool("aha_response_samples", {"action": "clear", "tool_name": "sample_list_videos"})
            self.assertTrue(ok_c)
            self.assertEqual(2, pl_c["deleted_samples"])
            self.assertEqual(0, aha_cli.list_response_samples(cfg=cfg)["count"])
        finally:
            server.shutdown()
            server.server_close()

    def test_multiprocess_bridge_routing_sub_app_snapshot_isolation_and_binary_policy(self) -> None:
        pkg = "com.tencent.mm"
        cfg = dict(self.cfg)
        cap_dir = self.sdcard_root / "Android" / "data" / pkg / "files" / "aha_captures"
        ep_dir = cap_dir / ".bridge_endpoints"
        ep_dir.mkdir(parents=True, exist_ok=True)

        # Start two mock bridge TCP servers simulating main process and :appbrand1 child process
        seen_calls = []

        def _make_bridge_server(proc_name: str, sub_ids: list, token: str):
            class _Handler(socketserver.StreamRequestHandler):
                def handle(self) -> None:
                    raw = self.rfile.readline().decode("utf-8").strip()
                    req = json.loads(raw)
                    if req.get("token") != token:
                        resp = {"ok": False, "error": "unauthorized"}
                    elif req.get("action") == "ping":
                        resp = {
                            "ok": True,
                            "package": pkg,
                            "process": proc_name,
                            "sub_app_ids": sub_ids,
                            "pid": 1234,
                            "clients": {"okhttp": 1, "rpc_queue": 1},
                            "probe_summaries": {"jsbridge": "adapters=1/matched=1/attached=1", "rpc": "adapters=1/matched=1/attached=1"},
                            "scan_passes": 2,
                            "allow_protobuf": True,
                            "policy_allow_binary_count": 1,
                        }
                    elif req.get("action") == "rescan":
                        resp = {
                            "ok": True,
                            "package": pkg,
                            "process": proc_name,
                            "rescan_supported": True,
                            "newly_attached": 1,
                            "scan_passes": 3,
                            "sub_app_ids": sub_ids,
                            "clients": {"okhttp": 1, "rpc_queue": 1},
                            "probe_summaries": {"jsbridge": "adapters=1/matched=1/attached=1"},
                        }
                    elif req.get("action") == "execute":
                        seen_calls.append((proc_name, req.get("request", {})))
                        resp = {
                            "ok": True,
                            "response": {
                                "success": True,
                                "status_code": 200,
                                "body": json.dumps({"handled_by": proc_name}),
                                "executed_by": f"bridge-{proc_name}",
                            },
                        }
                    else:
                        resp = {"ok": True}
                    self.wfile.write((json.dumps(resp) + "\n").encode("utf-8"))

            srv = socketserver.ThreadingTCPServer(("127.0.0.1", 0), _Handler)
            th = threading.Thread(target=srv.serve_forever, daemon=True)
            th.start()
            return srv

        main_srv = _make_bridge_server(pkg, [], "tok_main_mp")
        child_srv = _make_bridge_server(f"{pkg}:appbrand1", ["wx1111111111111111"], "tok_child_mp")
        try:
            (ep_dir / f"{pkg}.json").write_text(
                json.dumps({
                    "port": main_srv.server_address[1],
                    "token": "tok_main_mp",
                    "pid": 2001,
                    "package": pkg,
                    "process": pkg,
                    "sub_app_ids": [],
                }),
                encoding="utf-8",
            )
            (ep_dir / f"{pkg}__appbrand1.json").write_text(
                json.dumps({
                    "port": child_srv.server_address[1],
                    "token": "tok_child_mp",
                    "pid": 2002,
                    "package": pkg,
                    "process": f"{pkg}:appbrand1",
                    "sub_app_ids": ["wx1111111111111111"],
                }),
                encoding="utf-8",
            )

            # 1. ping_bridge reports both processes, probe_summaries, scan_passes, and rescan_bridge works
            ping_res = aha_cli.ping_bridge(pkg, cfg=cfg)
            self.assertTrue(ping_res["alive"])
            self.assertEqual(2, len(ping_res["processes"]))
            self.assertTrue(ping_res["allow_protobuf"])
            self.assertEqual(2, ping_res["scan_passes"])
            self.assertIn("jsbridge", ping_res["probe_summaries"])
            self.assertIn("rpc", ping_res["probe_summaries"])
            for k in ("appmsg_token", "pass_ticket", "exportkey", "wxtoken", "uin", "key"):
                self.assertIn(k, aha_cli.DEFAULT_AUTH_QUERY_PARAM_NAMES)

            rescan_res = aha_cli.rescan_bridge(pkg, cfg=cfg)
            self.assertTrue(rescan_res["ok"])
            self.assertEqual(2, len(rescan_res["processes"]))
            self.assertEqual(3, rescan_res["processes"][0]["scan_passes"])

            # 2. Sub-app contract filename com.tencent.mm__wx1111111111111111.json routes automatically to :appbrand1!
            sub_contract = {
                "package_name": pkg,
                "sub_app_id": "wx1111111111111111",
                "sub_app_name": "ShopMini",
                "target_process": f"{pkg}:appbrand*",
                "tools": [
                    {
                        "name": "wx_shop_feed",
                        "description": "Get miniapp feed",
                        "method": "GET",
                        "endpoint_key": "GET api.mini.test/v1/feed",
                        "input_schema": {"type": "object", "properties": {}},
                    },
                    {
                        "name": "wx_rpc_profile",
                        "method": "RPC",
                        "stack": "wechat-netscene",
                        "target_process": pkg,
                        "endpoint_key": "RPC wechat-netscene/cgi-bin/micromsg-bin/getprofile",
                        "input_schema": {"type": "object", "properties": {}},
                    },
                ],
            }
            (self.adb_tools_dir / f"{pkg}__wx1111111111111111.json").write_text(
                json.dumps(sub_contract), encoding="utf-8"
            )

            # Call wx_shop_feed in bridge mode -> routed to :appbrand1 via sub_app_id/target_process
            res_ab = aha_cli.call_tool("wx_shop_feed", mode="bridge", format_mode="raw", cfg=cfg, _save_sample=False)
            self.assertTrue(res_ab["ok"])
            self.assertEqual(f"{pkg}:appbrand1", res_ab["format"]["data"]["handled_by"])

            # Call wx_rpc_profile -> preferred_client is RPC_QUEUE and routed to main process
            res_rpc = aha_cli.call_tool("wx_rpc_profile", mode="bridge", format_mode="raw", cfg=cfg, _save_sample=False)
            self.assertTrue(res_rpc["ok"])
            self.assertEqual(pkg, res_rpc["format"]["data"]["handled_by"])
            rpc_sent = seen_calls[-1][1]
            self.assertEqual("RPC_QUEUE", rpc_sent["preferred_client"])
            self.assertEqual("/cgi-bin/micromsg-bin/getprofile", rpc_sent["api_name"])

            # Explicit process override routes wx_shop_feed to main process
            res_override = aha_cli.call_tool(
                "wx_shop_feed", mode="bridge", process=pkg, format_mode="raw", cfg=cfg, _save_sample=False
            )
            self.assertTrue(res_override["ok"])
            self.assertEqual(pkg, res_override["format"]["data"]["handled_by"])

            # 3. Sub-app isolated auth snapshot lookup + fallback to host snapshot
            (cap_dir / "auth_snapshot.json").write_text(
                json.dumps({
                    "schema_version": "aha.auth_snapshot.v1",
                    "package_name": pkg,
                    "hosts": {
                        "api.mini.test": {
                            "updated_at_ms": 1000,
                            "headers": {"Authorization": "Bearer host-fallback"},
                            "query_params": {"key": "host_k"},
                            "sub_apps": {
                                "wx1111111111111111": {
                                    "updated_at_ms": 2000,
                                    "headers": {"Authorization": "Bearer mini-1-only"},
                                    "query_params": {"key": "mini1_k"},
                                }
                            },
                        }
                    },
                }),
                encoding="utf-8",
            )
            _, snap = aha_cli.load_auth_snapshot(pkg, cfg)
            h_sub, m_sub = aha_cli._select_snapshot_headers(snap, "api.mini.test", sub_app_id="wx1111111111111111")
            self.assertEqual("Bearer mini-1-only", h_sub["Authorization"])
            self.assertEqual("wx1111111111111111@api.mini.test", m_sub)

            h_fb, m_fb = aha_cli._select_snapshot_headers(snap, "api.mini.test", sub_app_id="wx9999999999999999")
            self.assertEqual("Bearer host-fallback", h_fb["Authorization"])
            self.assertEqual("api.mini.test", m_fb)

            # 4. MCP dynamic tool list tags sub_app_id in description
            mcp_srv = aha_mcp.AhaMcpServer(cfg=cfg)
            tool_map = {t["name"]: t for t in mcp_srv.build_tools_list()}
            self.assertIn(f"[{pkg}/wx1111111111111111]", tool_map["wx_shop_feed"]["description"])
            self.assertIn("_process", tool_map["wx_shop_feed"]["inputSchema"]["properties"])

            # 5. capture-policy CLI & MCP allow_protobuf + allow_binary
            pol_res = aha_cli.manage_capture_policy(pkg, action="set", allow_protobuf=True, cfg=cfg)
            self.assertTrue(pol_res["ok"])
            self.assertTrue(pol_res["allow_protobuf"])
            self.assertTrue(pol_res["bridge_reloaded"])

            ok_bin, bin_res = mcp_srv.call_tool(
                "aha_capture_policy",
                {"package": pkg, "action": "allow_binary", "pattern": "POST api.mini.test/pb/*"},
            )
            self.assertTrue(ok_bin)
            self.assertIn("POST api.mini.test/pb/*", bin_res["allow_binary_pattern"])
        finally:
            main_srv.shutdown()
            main_srv.server_close()
            child_srv.shutdown()
            child_srv.server_close()

    def test_wechat_netscene_rpc_forces_bridge_passes_headers_and_never_stops_wechat(self) -> None:
        pkg = "com.tencent.mm"
        cap_dir = self.sdcard_root / "Android" / "data" / pkg / "files" / "aha_captures"
        ep_dir = cap_dir / ".bridge_endpoints"
        ep_dir.mkdir(parents=True, exist_ok=True)
        seen_requests: list[dict] = []

        class _RpcBridgeHandler(socketserver.StreamRequestHandler):
            def handle(self) -> None:
                raw = self.rfile.readline()
                req = json.loads(raw.decode("utf-8"))
                action = req.get("action")
                if action == "rpc_catalog":
                    resp = {
                        "ok": True,
                        "count": 1,
                        "read_only_count": 1,
                        "blueprints": [{"uri": "/cgi-bin/micromsg-bin/mmwebsearch", "scene_type": 719, "unsafe": False}],
                    }
                elif action == "execute":
                    seen_requests.append(req.get("request") or {})
                    nested = json.dumps({"data": [{"items": [{"title": "AI芯片进展", "source": "极客公园"}]}]}, ensure_ascii=False)
                    resp = {
                        "ok": True,
                        "response": {
                            "success": True,
                            "status_code": 200,
                            "body": json.dumps({"BaseResponse": {"Ret": 0}, "Offset": 10, "Json": nested}, ensure_ascii=False),
                            "headers": {"X-Rpc-Type": "719", "X-Rpc-Mode": "runcgi"},
                            "executed_by": "wechat-netscene",
                        },
                    }
                else:
                    resp = {"ok": True, "rpc_blueprints": 1, "clients": {"rpc_queue": 1}}
                self.wfile.write((json.dumps(resp) + "\n").encode("utf-8"))

        srv = socketserver.ThreadingTCPServer(("127.0.0.1", 0), _RpcBridgeHandler)
        srv_thread = threading.Thread(target=srv.serve_forever, daemon=True)
        srv_thread.start()
        try:
            port = srv.server_address[1]
            (ep_dir / f"{pkg}.json").write_text(
                json.dumps({"port": port, "token": "wx-tok", "pid": 0, "package": pkg, "process": pkg}),
                encoding="utf-8",
            )
            contract = {
                "schema_version": "aha.contract.v1",
                "package_name": pkg,
                "app_name": "微信",
                "tools": [
                    {
                        "name": "wechat_web_search",
                        "description": "微信搜一搜",
                        "method": "RPC",
                        "stack": "wechat-netscene",
                        "endpoint_key": "RPC wechat-netscene/cgi-bin/micromsg-bin/mmwebsearch",
                        "headers": {"X-Rpc-Type": "719"},
                        "input_schema": {
                            "type": "object",
                            "properties": {
                                "Keyword": {"type": "string", "in": "body"},
                                "Offset": {"type": "integer", "in": "body", "default": 0},
                            },
                            "required": ["Keyword"],
                        },
                        "response_format": {
                            "mode": "projected",
                            "json_parse_fields": ["Json"],
                            "items_path": "Json.data[].items[]",
                            "fields": {"title": "title", "source": "source"},
                            "markdown_template": "- **{title}**（{source}）",
                        },
                    }
                ],
            }
            (self.tools_dir / f"{pkg}.json").write_text(json.dumps(contract, ensure_ascii=False), encoding="utf-8")
            cfg = dict(self.cfg)

            # Verify stop_after_headless is always forced False for com.tencent.mm
            tools_idx = {t["name"]: t for t in aha_cli.load_all_tools(cfg=cfg)}
            entry = tools_idx.get("wechat_web_search")
            self.assertIsNotNone(entry)
            self.assertFalse(aha_cli._resolve_auth_spec(entry)["stop_after_headless"])

            # Verify rpc_catalog works via CLI helper
            cat = aha_cli.get_rpc_catalog(pkg, cfg=cfg, read_only_only=True)
            self.assertTrue(cat["ok"])
            self.assertEqual(1, cat["read_only_count"])

            # Verify even mode="snapshot" forces RPC_QUEUE through live bridge & parses Json field
            res = aha_cli.call_tool(
                "wechat_web_search",
                params={"Keyword": "AI芯片"},
                mode="snapshot",
                format_mode="markdown",
                cfg=cfg,
            )
            self.assertTrue(res["ok"], res)
            self.assertEqual(1, len(seen_requests))
            self.assertEqual("RPC_QUEUE", seen_requests[0]["preferred_client"])
            self.assertEqual("719", seen_requests[0]["headers"].get("X-Rpc-Type"))
            self.assertIn("AI芯片进展", res["format"]["text"])
        finally:
            srv.shutdown()
            srv.server_close()

    def test_wechat_netscene_forces_rpc_queue_forwards_default_headers_and_rpc_cli_subcommands(self) -> None:
        pkg = "com.tencent.mm"
        bridge_requests: list[dict] = []

        search_json_str = json.dumps({
            "data": [
                {
                    "items": [
                        {"title": "文章A", "docUrl": "https://mp.weixin.qq.com/s/xxx"},
                    ]
                }
            ]
        }, ensure_ascii=False)

        class _WeChatRpcBridgeHandler(socketserver.StreamRequestHandler):
            def handle(self) -> None:
                raw = self.rfile.readline().decode("utf-8").strip()
                req = json.loads(raw)
                bridge_requests.append(req)
                action = req.get("action")
                if req.get("token") != "tok_wx_rpc":
                    resp = {"ok": False, "error": "unauthorized"}
                elif action == "ping":
                    resp = {
                        "ok": True,
                        "package": pkg,
                        "process": pkg,
                        "pid": 3001,
                        "clients": {"okhttp": 0, "rpc_queue": 1},
                        "rpc_blueprints": 2,
                    }
                elif action == "execute":
                    resp = {
                        "ok": True,
                        "response": {
                            "success": True,
                            "status_code": 200,
                            "headers": {"X-Rpc-Type": "719", "X-Rpc-Mode": "runcgi"},
                            "body": json.dumps({
                                "BaseResponse": {"Ret": 0},
                                "Json": search_json_str,
                            }, ensure_ascii=False),
                            "duration_ms": 9,
                            "error": "",
                            "executed_by": "rpc-executor",
                        },
                    }
                elif action == "rpc_catalog":
                    read_only_only = bool(req.get("read_only_only", False))
                    all_bps = [
                        {
                            "adapter": "wechat-netscene",
                            "uri": "/cgi-bin/micromsg-bin/mmwebsearch",
                            "scene_type": 719,
                            "req_proto_class": "com.tencent.mm.protocal.protobuf.SearchReq",
                            "resp_proto_class": "com.tencent.mm.protocal.protobuf.SearchResp",
                            "has_template": True,
                            "unsafe": False,
                        },
                        {
                            "adapter": "wechat-netscene",
                            "uri": "/cgi-bin/micromsg-bin/newsendmsg",
                            "scene_type": 522,
                            "req_proto_class": "com.tencent.mm.protocal.protobuf.SendMsgReq",
                            "resp_proto_class": "com.tencent.mm.protocal.protobuf.SendMsgResp",
                            "has_template": False,
                            "unsafe": True,
                        },
                    ]
                    items = [bp for bp in all_bps if not (read_only_only and bp["unsafe"])]
                    resp = {
                        "ok": True,
                        "package": pkg,
                        "process": pkg,
                        "pid": 3001,
                        "count": len(items),
                        "read_only_count": 1,
                        "blueprints": items,
                    }
                elif action == "rpc_schema":
                    uri = str(req.get("uri") or "")
                    scene_type = int(req.get("scene_type") or 0)
                    if "newsendmsg" in uri or scene_type == 522:
                        resp = {"ok": False, "error": f"blocked-unsafe-rpc:{uri or f'type={scene_type}'}"}
                    else:
                        resp = {
                            "ok": True,
                            "package": pkg,
                            "process": pkg,
                            "pid": 3001,
                            "schema": {
                                "adapter": "wechat-netscene",
                                "uri": uri or "/cgi-bin/micromsg-bin/mmwebsearch",
                                "scene_type": scene_type or 719,
                                "has_template": True,
                                "unsafe": False,
                                "fields": [
                                    {"name": "Keyword", "obfuscated_field": "d", "type": "String"},
                                    {"name": "Offset", "obfuscated_field": "e", "type": "int"},
                                ],
                            },
                        }
                else:
                    resp = {"ok": False, "error": f"unsupported-action:{action}"}
                self.wfile.write((json.dumps(resp, ensure_ascii=False) + "\n").encode("utf-8"))
                self.wfile.flush()

        srv = socketserver.ThreadingTCPServer(("127.0.0.1", 0), _WeChatRpcBridgeHandler)
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()
        try:
            cap_dir = self.sdcard_root / "Android" / "data" / pkg / "files" / "aha_captures"
            ep_dir = cap_dir / ".bridge_endpoints"
            ep_dir.mkdir(parents=True, exist_ok=True)
            (ep_dir / f"{pkg}.json").write_text(
                json.dumps({
                    "port": srv.server_address[1],
                    "token": "tok_wx_rpc",
                    "pid": 3001,
                    "package": pkg,
                    "process": pkg,
                    "sub_app_ids": [],
                }),
                encoding="utf-8",
            )
            # Even when an auth_snapshot.json exists, stack="wechat-netscene" must NEVER try HTTP snapshot direct replay
            (cap_dir / "auth_snapshot.json").write_text(
                json.dumps({
                    "schema_version": "aha.auth_snapshot.v1",
                    "package_name": pkg,
                    "hosts": {
                        "wechat-netscene": {
                            "updated_at_ms": 1797242485000,
                            "headers": {"Cookie": "dummy=1"},
                            "cookies": {"dummy": "1"},
                        }
                    },
                }),
                encoding="utf-8",
            )

            wx_contract = {
                "package_name": pkg,
                "app_name": "微信",
                "tools": [
                    {
                        "name": "wx_websearch_default_hdrs",
                        "description": "微信搜一搜",
                        "method": "RPC",
                        "stack": "wechat-netscene",
                        "endpoint_key": "RPC wechat-netscene/cgi-bin/micromsg-bin/mmwebsearch",
                        "default_headers": {
                            "X-Rpc-Type": "719",
                            "X-Rpc-Req-Class": "com.tencent.mm.protocal.protobuf.SearchReq",
                            "X-Rpc-Resp-Class": "com.tencent.mm.protocal.protobuf.SearchResp",
                        },
                        "input_schema": {
                            "type": "object",
                            "properties": {
                                "Keyword": {"type": "string"},
                                "Offset": {"type": "integer", "default": 0},
                            },
                            "required": ["Keyword"],
                        },
                        "response_format": {
                            "mode": "markdown",
                            "json_parse_fields": ["Json"],
                            "items_path": "Json.data[].items[]",
                            "fields": {
                                "title": "title",
                                "url": "docUrl",
                            },
                            "markdown_template": "- [{title}]({url})",
                        },
                    }
                ],
            }
            (self.adb_tools_dir / f"{pkg}.json").write_text(
                json.dumps(wx_contract, ensure_ascii=False, indent=2),
                encoding="utf-8",
            )

            # 1. Both mode="auto" and mode="snapshot" MUST route through RPC_QUEUE bridge and skip HTTP snapshot
            for call_mode in ("auto", "snapshot"):
                with mock.patch.object(aha_cli, "_execute_http_out_of_process") as mock_http:
                    res = aha_cli.call_tool(
                        "wx_websearch_default_hdrs",
                        params={"Keyword": "AI芯片", "Offset": 20},
                        mode=call_mode,
                        cfg=self.cfg,
                        _save_sample=False,
                    )
                    mock_http.assert_not_called()
                self.assertTrue(res["ok"], f"mode={call_mode} failed: {res}")
                self.assertEqual("host_bridge", res["execution_mode"])
                self.assertEqual("markdown", res["format"]["mode"])
                self.assertEqual("- [文章A](https://mp.weixin.qq.com/s/xxx)", res["format"]["text"])

                exec_req = [r for r in bridge_requests if r.get("action") == "execute"][-1]["request"]
                self.assertEqual("RPC_QUEUE", exec_req["preferred_client"])
                self.assertEqual("wechat-netscene", exec_req["client_tag"])
                self.assertEqual("/cgi-bin/micromsg-bin/mmwebsearch", exec_req["api_name"])
                self.assertEqual("719", exec_req["headers"]["X-Rpc-Type"])
                self.assertEqual(
                    "com.tencent.mm.protocal.protobuf.SearchReq",
                    exec_req["headers"]["X-Rpc-Req-Class"],
                )
                self.assertEqual(
                    "com.tencent.mm.protocal.protobuf.SearchResp",
                    exec_req["headers"]["X-Rpc-Resp-Class"],
                )
                body_obj = json.loads(exec_req["body"])
                self.assertEqual({"Keyword": "AI芯片", "Offset": 20}, body_obj)

            # 2. Verify CLI subcommands `aha rpc-catalog` and `aha rpc-schema` routing and JSON output
            def _run_cli(argv: list[str]) -> tuple[int, dict]:
                buf = io.StringIO()
                with mock.patch.object(aha_cli, "get_config", return_value=self.cfg), \
                        contextlib.redirect_stdout(buf):
                    rc = aha_cli.main(argv)
                return rc, json.loads(buf.getvalue())

            rc_all, out_all = _run_cli(["rpc-catalog", pkg, "--json"])
            self.assertEqual(0, rc_all)
            self.assertTrue(out_all["ok"])
            self.assertEqual(2, out_all["count"])
            self.assertEqual(1, out_all["read_only_count"])
            self.assertFalse(bridge_requests[-1]["read_only_only"])

            rc_ro, out_ro = _run_cli(["rpc-catalog", pkg, "--read-only", "--process", pkg, "--json"])
            self.assertEqual(0, rc_ro)
            self.assertTrue(out_ro["ok"])
            self.assertEqual(1, out_ro["count"])
            self.assertEqual("/cgi-bin/micromsg-bin/mmwebsearch", out_ro["blueprints"][0]["uri"])
            self.assertTrue(bridge_requests[-1]["read_only_only"])

            rc_sc, out_sc = _run_cli([
                "rpc-schema",
                pkg,
                "--uri",
                "/cgi-bin/micromsg-bin/mmwebsearch",
                "--scene-type",
                "719",
                "--process",
                pkg,
                "--json",
            ])
            self.assertEqual(0, rc_sc)
            self.assertTrue(out_sc["ok"])
            self.assertEqual("rpc_schema", bridge_requests[-1]["action"])
            self.assertEqual("/cgi-bin/micromsg-bin/mmwebsearch", bridge_requests[-1]["uri"])
            self.assertEqual(719, bridge_requests[-1]["scene_type"])
            field_names = {f["name"]: f["obfuscated_field"] for f in out_sc["schema"]["fields"]}
            self.assertEqual({"Keyword": "d", "Offset": "e"}, field_names)

            rc_blk, out_blk = _run_cli(["rpc-schema", pkg, "--uri", "/cgi-bin/micromsg-bin/newsendmsg", "--json"])
            self.assertEqual(1, rc_blk)
            self.assertFalse(out_blk["ok"])
            self.assertTrue(out_blk["error"].startswith("blocked-unsafe-rpc:"))
        finally:
            srv.shutdown()
            srv.server_close()


if __name__ == "__main__":
    unittest.main()
