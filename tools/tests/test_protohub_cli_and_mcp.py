#!/usr/bin/env python3
"""Offline end-to-end tests for tools/protohub_cli.py and tools/protohub_mcp.py."""

import gzip
import http.server
import io
import json
import os
import socketserver
import sys
import tempfile
import threading
import unittest
from pathlib import Path
from unittest import mock

TOOLS_DIR = Path(__file__).resolve().parents[1]
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import protohub_cli  # noqa: E402
import protohub_mcp  # noqa: E402


class _MockBridgeServer(socketserver.ThreadingTCPServer):
    allow_reuse_address = True

    def __init__(self, token: str):
        self.token = token
        self.reloaded_count = 0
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


class ProtoHubCliAndMcpTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.active_dir = self.root / "active"
        self.tools_dir = self.active_dir / "tools"
        self.sdcard_root = self.root / "sdcard"
        self.sdcard_tools_dir = self.sdcard_root / "Download" / "ProtoHubTools"
        self.data_root = self.root / "data"
        self.proc1_root = self.root / "proc1"
        self.tools_dir.mkdir(parents=True)
        self.sdcard_tools_dir.mkdir(parents=True)

        self.cfg = {
            "active_dir": str(self.active_dir),
            "webui_sh": str(Path(__file__).resolve().parents[2] / "zygisk-module" / "webui.sh"),
            "sdcard_root": str(self.sdcard_root),
            "data_root": str(self.data_root),
            "proc1_data_root": str(self.proc1_root),
            "tools_dir": str(self.tools_dir),
            "sdcard_tools_dir": str(self.sdcard_tools_dir),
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
            cap_dir = self.sdcard_root / "Android" / "data" / "com.example.shop" / "files" / "protohub_captures"
            cap_dir.mkdir(parents=True, exist_ok=True)
            (cap_dir / ".bridge_endpoint").write_text(
                json.dumps({"port": bridge.server_address[1], "token": bridge.token, "pid": 1234}),
                encoding="utf-8",
            )

            # 1. sync-settled writes settled_endpoints.txt and notifies bridge reload_settled
            synced = protohub_cli.sync_settled_endpoints(cfg=self.cfg)
            self.assertTrue(synced["ok"])
            self.assertEqual(1, len(synced["synced"]))
            self.assertTrue(synced["synced"][0]["bridge_reloaded"])
            self.assertEqual(1, bridge.reloaded_count)
            settled_text = (cap_dir / "settled_endpoints.txt").read_text(encoding="utf-8")
            self.assertIn("GET api.shop.test/v1/feed", settled_text)

            # 2. refine-format updates contract response_format and reloads bridge
            refined = protohub_cli.refine_tool_format(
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
            res = protohub_cli.call_tool("shop_get_feed", params={"page": 2}, cfg=self.cfg)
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
            protohub_cli.put_contract(replay_contract, cfg=self.cfg)

            cap_dir = self.sdcard_root / "Android" / "data" / "com.example.replay" / "files" / "protohub_captures"
            cap_dir.mkdir(parents=True, exist_ok=True)
            (cap_dir / "capture-1700000000000-0001.jsonl").write_text(
                json.dumps({
                    "endpoint_key": f"GET 127.0.0.1:{port}/v1/items",
                    "host": "127.0.0.1",
                    "request_headers": {"X-Captured-Auth": "token-777"},
                }) + "\n",
                encoding="utf-8",
            )

            res = protohub_cli.call_tool("replay_get_items", params={}, mode="auto", cfg=self.cfg)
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
            cap_dir = self.sdcard_root / "Android" / "data" / "com.example.shop" / "files" / "protohub_captures"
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
                    "params": {"name": "protohub_sync_settled", "arguments": {}},
                },
            ]
            in_buf = io.BytesIO(("\n".join(json.dumps(r) for r in requests) + "\n").encode("utf-8"))
            out_buf = io.BytesIO()
            rc = protohub_mcp.serve_stdio(in_stream=in_buf, out_stream=out_buf, cfg=self.cfg)
            self.assertEqual(0, rc)

            responses = [json.loads(line) for line in out_buf.getvalue().decode("utf-8").splitlines() if line.strip()]
            self.assertEqual(4, len(responses))
            self.assertEqual("protohub-zygisk", responses[0]["result"]["serverInfo"]["name"])

            tool_names = {item["name"] for item in responses[1]["result"]["tools"]}
            self.assertIn("protohub_status", tool_names)
            self.assertIn("protohub_contract_upsert", tool_names)
            self.assertIn("protohub_sync_settled", tool_names)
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
            cap_dir = self.sdcard_root / "Android" / "data" / pkg / "files" / "protohub_captures"
            cap_dir.mkdir(parents=True, exist_ok=True)
            (cap_dir / "auth_snapshot.json").write_text(
                json.dumps({
                    "schema_version": "protohub.auth_snapshot.v1",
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
            protohub_cli.put_contract(contract, do_sync_settled=False, cfg=self.cfg)

            # 1. Snapshot-first 200 OK returns immediately with ZERO bridge/headless call
            with mock.patch.object(protohub_cli, "wake_headless") as mock_wake:
                res = protohub_cli.call_tool("cool_get_items", params={}, mode="auto", cfg=self.cfg)
                self.assertTrue(res["ok"])
                self.assertEqual("auth_snapshot", res["execution_mode"])
                self.assertFalse(res["headless_woken"])
                self.assertFalse(res["headless_stopped"])
                self.assertEqual("16.7.5 (2612081)", res["auth_snapshot_version"])
                self.assertEqual("snap-tok-1", _MockReplayHttpHandler.captured_headers.get("X-App-Token"))
                mock_wake.assert_not_called()

            # 2. Out-of-process refresh_tool updates snapshot cookies and retries without waking headless
            _MockReplayHttpHandler.mode = "require_refreshed_cookie"
            with mock.patch.object(protohub_cli, "wake_headless") as mock_wake:
                res_ref = protohub_cli.call_tool("cool_items_with_refresh", params={}, mode="auto", cfg=self.cfg)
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

                with mock.patch.object(protohub_cli, "wake_headless", side_effect=fake_wake) as mw, \
                        mock.patch.object(protohub_cli, "stop_headless", side_effect=fake_stop) as ms:
                    res_esc = protohub_cli.call_tool("cool_get_items", params={}, mode="auto", cfg=self.cfg)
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

            with mock.patch.object(protohub_cli, "wake_headless", side_effect=fake_wake_tier_c) as mw, \
                    mock.patch.object(protohub_cli, "stop_headless") as ms:
                res_tc = protohub_cli.call_tool(
                    "cool_tier_c_signed", params={}, mode="auto", keep_alive=True, cfg=self.cfg
                )
                self.assertTrue(res_tc["ok"])
                self.assertEqual("headless_wake_bridge", res_tc["execution_mode"])
                self.assertEqual(0, _MockReplayHttpHandler.call_count)
                self.assertTrue(res_tc["headless_woken"])
                self.assertFalse(res_tc["headless_stopped"])
                self.assertEqual(1, mw.call_count)
                ms.assert_not_called()

            # 5. auth-status CLI helper + MCP protohub_auth_status / protohub_headless_control
            st = protohub_cli.get_auth_status(target_pkg=pkg, cfg=self.cfg)
            self.assertTrue(st["ok"])
            self.assertEqual(1, st["count"])
            self.assertTrue(st["apps"][0]["has_snapshot"])
            self.assertEqual("16.7.5", st["apps"][0]["app_version_name"])
            self.assertEqual(1, len(st["apps"][0]["hosts"]))

            srv = protohub_mcp.ProtoHubMcpServer(cfg=self.cfg)
            tool_names = {t["name"] for t in srv.build_tools_list()}
            self.assertIn("protohub_auth_status", tool_names)
            self.assertIn("protohub_headless_control", tool_names)

            ok_as, payload_as = srv.call_tool("protohub_auth_status", {"package": pkg})
            self.assertTrue(ok_as)
            self.assertTrue(payload_as["apps"][0]["has_snapshot"])

            with mock.patch.object(
                protohub_cli, "wake_headless",
                return_value={"ok": True, "package": pkg, "woken": True, "bridge_ready": True},
            ) as mw, mock.patch.object(
                protohub_cli, "stop_headless",
                return_value={"ok": True, "package": pkg, "stopped": True},
            ) as ms:
                ok_w, res_w = srv.call_tool("protohub_headless_control", {"action": "wake", "package": pkg, "wait_sec": 4})
                self.assertTrue(ok_w)
                self.assertTrue(res_w["woken"])
                mw.assert_called_once_with(pkg, wait_sec=4, cfg=self.cfg)

                ok_s, res_s = srv.call_tool("protohub_headless_control", {"action": "stop", "package": pkg})
                self.assertTrue(ok_s)
                self.assertTrue(res_s["stopped"])
                ms.assert_called_once_with(pkg, cfg=self.cfg)
        finally:
            _MockReplayHttpHandler.mode = "ok"
            httpd.shutdown()
            httpd.server_close()
            bridge.shutdown()
            bridge.server_close()


if __name__ == "__main__":
    unittest.main()
