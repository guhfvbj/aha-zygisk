#!/usr/bin/env python3
"""Offline end-to-end tests for tools/protohub_cli.py and tools/protohub_mcp.py."""

import gzip
import http.server
import io
import json
import socketserver
import sys
import tempfile
import threading
import unittest
from pathlib import Path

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

    def do_GET(self) -> None:  # noqa: N802
        _MockReplayHttpHandler.captured_headers = dict(self.headers.items())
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


if __name__ == "__main__":
    unittest.main()
