#!/usr/bin/env python3
"""Offline unit tests for tools/response_sample_store.py and sample diagnostics/dry-run engine."""

import json
import os
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

TOOLS_DIR = Path(__file__).resolve().parents[1]
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import protohub_cli  # noqa: E402
import response_formatter  # noqa: E402
import response_sample_store  # noqa: E402


class ResponseSampleStoreTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.active_dir = self.root / "active"
        self.tools_dir = self.active_dir / "tools"
        self.adb_tools_dir = self.root / "adb" / "protohub" / "tools"
        self.samples_dir = self.root / "adb" / "protohub" / "call_samples"
        self.sdcard_root = self.root / "sdcard"
        self.tools_dir.mkdir(parents=True)
        self.adb_tools_dir.mkdir(parents=True)

        self.cfg = {
            "active_dir": str(self.active_dir),
            "webui_sh": str(Path(__file__).resolve().parents[2] / "zygisk-module" / "webui.sh"),
            "sdcard_root": str(self.sdcard_root),
            "data_root": str(self.root / "data"),
            "proc1_data_root": str(self.root / "proc1"),
            "tools_dir": str(self.tools_dir),
            "adb_tools_dir": str(self.adb_tools_dir),
            "sdcard_tools_dir": str(self.adb_tools_dir),
            "samples_dir": str(self.samples_dir),
        }

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def test_sanitization_strips_sensitive_params_and_preserves_benign_keys(self) -> None:
        raw_params = {
            "keyword": "rust async",
            "page": 1,
            "author": "alice",
            "author_id": 42,
            "design_id": "d-7",
            "access_key": "secret-ak",
            "accessKey": "secret-ak-camel",
            "token": "tok-123",
            "x_app_token": "x-tok-456",
            "password": "my-password",
            "userPassword": "my-password-2",
            "Cookie": "SESSDATA=abc",
            "Authorization": "Bearer xyz",
            "sign": "deadbeef",
            "req_signature": "sig-999",
            "SESSDATA": "cookie-val",
            "bili_jct": "csrf-val",
            "nested": {
                "sort": "hot",
                "api_key": "must-drop",
                "session_id": "must-drop-2",
            },
        }
        cleaned = response_sample_store.sanitize_params(raw_params)
        self.assertEqual("rust async", cleaned["keyword"])
        self.assertEqual(1, cleaned["page"])
        self.assertEqual("alice", cleaned["author"])
        self.assertEqual(42, cleaned["author_id"])
        self.assertEqual("d-7", cleaned["design_id"])
        self.assertEqual({"sort": "hot"}, cleaned["nested"])
        for sensitive in (
            "access_key",
            "accessKey",
            "token",
            "x_app_token",
            "password",
            "userPassword",
            "Cookie",
            "Authorization",
            "sign",
            "req_signature",
            "SESSDATA",
            "bili_jct",
        ):
            self.assertNotIn(sensitive, cleaned)

        sid = response_sample_store.record_call_sample(
            tool_name="bili_search",
            package_name="tv.danmaku.bili",
            endpoint_key="GET app.bilibili.com/x/v2/search",
            method="GET",
            status_code=200,
            execution_mode="auth_snapshot",
            params=raw_params,
            raw_body=json.dumps({"data": {"items": []}}),
            formatted={"mode": "projected", "data": [], "item_count": 0, "truncated": False},
            cfg=self.cfg,
        )
        self.assertIsNotNone(sid)
        stored_text = (self.samples_dir / "bili_search.jsonl").read_text(encoding="utf-8")
        for secret_val in ("secret-ak", "tok-123", "my-password", "Bearer xyz", "deadbeef", "must-drop"):
            self.assertNotIn(secret_val, stored_text)
        loaded = response_sample_store.load_sample("bili_search", cfg=self.cfg)
        self.assertIsNotNone(loaded)
        self.assertEqual("rust async", loaded["params"]["keyword"])

    def test_ring_buffer_eviction_raw_body_truncation_and_global_size_cap(self) -> None:
        # 1. Per-tool rolling cap of 5
        ids = []
        for i in range(8):
            sid = response_sample_store.record_call_sample(
                tool_name="feed_tool",
                package_name="com.example.app",
                endpoint_key="GET api.example.test/feed",
                method="GET",
                status_code=200,
                execution_mode="auth_snapshot",
                params={"page": i + 1},
                raw_body=json.dumps({"data": [{"id": i + 1}]}),
                formatted={"mode": "projected", "data": [{"id": i + 1}], "item_count": 1, "truncated": False},
                cfg=self.cfg,
                max_samples_per_tool=5,
            )
            self.assertIsNotNone(sid)
            ids.append(sid)
            time.sleep(0.002)

        listed = response_sample_store.list_samples(tool_name="feed_tool", limit=20, cfg=self.cfg)
        self.assertTrue(listed["ok"])
        self.assertEqual(5, listed["count"])
        self.assertEqual(5, listed["total_available"])
        returned_ids = [s["sample_id"] for s in listed["samples"]]
        self.assertEqual(list(reversed(ids[-5:])), returned_ids)
        for s in listed["samples"]:
            self.assertNotIn("raw_body", s)

        # 2. Single raw_body truncation cleanly on UTF-8 boundary
        big_body = json.dumps({"msg": "中文测试" * 600}, ensure_ascii=False)
        orig_bytes = len(big_body.encode("utf-8"))
        self.assertGreater(orig_bytes, 2048)
        sid_big = response_sample_store.record_call_sample(
            tool_name="big_tool",
            package_name="com.example.app",
            endpoint_key="GET api.example.test/big",
            method="GET",
            status_code=200,
            execution_mode="auth_snapshot",
            params={},
            raw_body=big_body,
            formatted={"mode": "raw", "data": big_body, "truncated": False},
            cfg=self.cfg,
            max_raw_body_bytes=2048,
        )
        rec_big = response_sample_store.load_sample("big_tool", sample_id=sid_big, cfg=self.cfg)
        self.assertIsNotNone(rec_big)
        self.assertTrue(rec_big["raw_body_truncated"])
        self.assertEqual(orig_bytes, rec_big["raw_bytes"])
        self.assertLessEqual(len(rec_big["raw_body"].encode("utf-8")), 2048)

        # 3. Global total directory cap evicts oldest tool files
        old_file = self.samples_dir / "old_tool.jsonl"
        response_sample_store.record_call_sample(
            tool_name="old_tool",
            package_name="com.example.app",
            endpoint_key="GET api.example.test/old",
            method="GET",
            status_code=200,
            execution_mode="auth_snapshot",
            params={},
            raw_body="x" * 3000,
            formatted={"mode": "raw", "data": "", "truncated": False},
            cfg=self.cfg,
        )
        self.assertTrue(old_file.is_file())
        # Backdate old_tool.jsonl and feed_tool.jsonl so old_tool is strictly oldest
        os.utime(old_file, (1_000_000, 1_000_000))
        response_sample_store.record_call_sample(
            tool_name="newest_tool",
            package_name="com.example.app",
            endpoint_key="GET api.example.test/new",
            method="GET",
            status_code=200,
            execution_mode="auth_snapshot",
            params={},
            raw_body="y" * 3000,
            formatted={"mode": "raw", "data": "", "truncated": False},
            cfg=self.cfg,
            max_total_bytes=6000,
        )
        self.assertFalse(old_file.exists())
        self.assertTrue((self.samples_dir / "newest_tool.jsonl").is_file())

    def test_unwritable_samples_dir_fallback_and_fail_open(self) -> None:
        # Block primary path with a regular file so mkdir fails with FileExistsError/OSError
        blocker = self.root / "not_a_dir"
        blocker.write_text("blocker", encoding="utf-8")
        bad_cfg = dict(self.cfg, samples_dir=str(blocker / "sub"))

        fallback_dir = self.root / "fallback_samples"
        with mock.patch.object(response_sample_store, "_fallback_samples_dir", return_value=fallback_dir):
            sid = response_sample_store.record_call_sample(
                tool_name="fallback_tool",
                package_name="com.example.app",
                endpoint_key="GET api.example.test/fb",
                method="GET",
                status_code=200,
                execution_mode="auth_snapshot",
                params={"q": "hi"},
                raw_body='{"ok": true}',
                formatted={"mode": "raw", "data": {"ok": True}, "truncated": False},
                cfg=bad_cfg,
            )
            self.assertIsNotNone(sid)
            self.assertTrue((fallback_dir / "fallback_tool.jsonl").is_file())

        # If both primary and fallback fail, record_call_sample must fail-open and return None
        with mock.patch.object(response_sample_store, "_ensure_writable_dir", return_value=False):
            sid_none = response_sample_store.record_call_sample(
                tool_name="failopen_tool",
                package_name="com.example.app",
                endpoint_key="GET api.example.test/fail",
                method="GET",
                status_code=200,
                execution_mode="auth_snapshot",
                params={},
                raw_body='{"ok": true}',
                formatted={"mode": "raw", "data": {"ok": True}, "truncated": False},
                cfg=bad_cfg,
            )
            self.assertIsNone(sid_none)

    def test_inspect_diagnostics_detects_all_null_fields_truncated_urls_and_unmapped_candidates(self) -> None:
        long_url = "https://cdn.example.test/video/stream.m4s?" + ("sig=0123456789abcdef&" * 30)
        self.assertGreater(len(long_url), 500)
        raw_payload = {
            "code": 0,
            "data": {
                "list": [
                    {
                        "bvid": "BV1xx411c7mD",
                        "value": "python tutorial",
                        "name": "Python 教程",
                        "play_url": long_url,
                        "owner": {"mid": 1001, "name": "TechUP"},
                        "stat": {"view": 98765, "like": 4321},
                    },
                    {
                        "bvid": "BV1yy411c8nE",
                        "value": "rust async",
                        "name": "Rust 异步",
                        "play_url": long_url + "v=2",
                        "owner": {"mid": 1002, "name": "SystemsUP"},
                        "stat": {"view": 12345, "like": 567},
                    },
                ]
            },
        }
        broken_contract = {
            "name": "bili_get_search_suggestions",
            "package_name": "tv.danmaku.bili",
            "response_format": {
                "mode": "markdown",
                "items_path": "data.list",
                "fields": {
                    "keyword": "term_wrong_key",  # Broken path -> all None!
                    "play_url": "play_url",       # Exceeds default 400 chars!
                    "title": "name",
                },
                "max_field_chars": 400,
                "markdown_template": "- {keyword} | {title} | {play_url}",
            },
        }
        raw_text = json.dumps(raw_payload, ensure_ascii=False)
        formatted = response_formatter.format_response(raw_text, tool_contract=broken_contract, format_mode="auto")

        sid = response_sample_store.record_call_sample(
            tool_name="bili_get_search_suggestions",
            package_name="tv.danmaku.bili",
            endpoint_key="GET s.search.bilibili.com/main/suggest",
            method="GET",
            status_code=200,
            execution_mode="auth_snapshot",
            params={"term": "py"},
            raw_body=raw_text,
            formatted=formatted,
            tool_contract=broken_contract,
            cfg=self.cfg,
        )
        self.assertIsNotNone(sid)
        sample = response_sample_store.load_sample("bili_get_search_suggestions", cfg=self.cfg)
        self.assertIsNotNone(sample)

        # 1. summary view
        summary = response_sample_store.inspect_response_sample(
            sample, tool_contract=broken_contract, section="summary"
        )
        self.assertTrue(summary["ok"])
        self.assertEqual("summary", summary["section"])
        diag = summary["diagnostics"]
        self.assertGreater(diag["compression_ratio"], 0.0)

        null_fields = {f["field"]: f for f in diag["missing_or_null_fields"]}
        self.assertIn("keyword", null_fields)
        self.assertEqual("term_wrong_key", null_fields["keyword"]["source"])
        self.assertEqual(2, null_fields["keyword"]["null_count"])

        trunc_fields = {f["field"]: f for f in diag["truncated_fields"]}
        self.assertIn("play_url", trunc_fields)
        self.assertGreater(trunc_fields["play_url"]["max_observed_chars"], 500)
        self.assertEqual(400, trunc_fields["play_url"]["max_field_chars"])

        unmapped_paths = {u["field_path"] for u in diag["unmapped_candidate_fields"]}
        self.assertIn("bvid", unmapped_paths)
        self.assertIn("value", unmapped_paths)
        self.assertIn("owner.name", unmapped_paths)

        # 2. schema view (compact lines without raw_body)
        schema_res = response_sample_store.inspect_response_sample(
            sample, tool_contract=broken_contract, section="schema"
        )
        self.assertTrue(schema_res["ok"])
        self.assertNotIn("raw_body", schema_res)
        schema_lines_text = "\n".join(schema_res["schema"]["lines"])
        self.assertIn("data.list[].bvid", schema_lines_text)
        self.assertIn("data.list[].owner.name", schema_lines_text)

        # 3. raw view respects max_chars
        raw_res = response_sample_store.inspect_response_sample(
            sample, tool_contract=broken_contract, section="raw", max_chars=120
        )
        self.assertTrue(raw_res["ok"])
        self.assertTrue(raw_res["display_truncated"])
        self.assertEqual(120, raw_res["displayed_chars"])
        self.assertEqual(120, len(raw_res["raw_body"]))

        # 4. formatted view
        fmt_res = response_sample_store.inspect_response_sample(
            sample, tool_contract=broken_contract, section="formatted"
        )
        self.assertTrue(fmt_res["ok"])
        self.assertEqual("markdown", fmt_res["format"]["mode"])
        self.assertEqual(2, fmt_res["stats"]["item_count"])
        self.assertEqual(2, fmt_res["stats"]["null_field_count"])

    def test_offline_test_format_before_after_and_apply_to_contract(self) -> None:
        long_url = "https://cdn.example.test/v.mp4?" + ("p=1234567890&" * 45)
        contract_doc = {
            "package_name": "tv.danmaku.bili",
            "app_name": "Bilibili",
            "tools": [
                {
                    "name": "bili_get_search_suggestions",
                    "description": "Old desc",
                    "method": "GET",
                    "endpoint_key": "GET s.search.bilibili.com/main/suggest",
                    "response_format": {
                        "mode": "markdown",
                        "items_path": "data.list",
                        "fields": {
                            "keyword": "wrong_key",
                            "play_url": "play_url",
                        },
                        "max_field_chars": 400,
                        "markdown_template": "- {keyword}: {play_url}",
                    },
                }
            ],
        }
        contract_path = self.adb_tools_dir / "tv.danmaku.bili.json"
        contract_path.write_text(json.dumps(contract_doc, ensure_ascii=False, indent=2), encoding="utf-8")

        raw_body = json.dumps({
            "data": {
                "list": [
                    {"value": "python", "name": "Python 指南", "play_url": long_url, "bvid": "BV1A"},
                    {"value": "rust", "name": "Rust 实战", "play_url": long_url, "bvid": "BV1B"},
                ]
            }
        }, ensure_ascii=False)
        response_sample_store.record_call_sample(
            tool_name="bili_get_search_suggestions",
            package_name="tv.danmaku.bili",
            endpoint_key="GET s.search.bilibili.com/main/suggest",
            method="GET",
            status_code=200,
            execution_mode="auth_snapshot",
            params={"term": "py"},
            raw_body=raw_body,
            formatted=response_formatter.format_response(raw_body, tool_contract=contract_doc["tools"][0]),
            tool_contract=contract_doc["tools"][0],
            cfg=self.cfg,
        )

        fixed_format = {
            "mode": "markdown",
            "items_path": "data.list",
            "fields": {
                "keyword": "value",
                "title": "name",
                "bvid": "bvid",
                "play_url": "play_url",
            },
            "max_field_chars": 1200,
            "markdown_template": "- [{bvid}] {keyword} ({title}) -> {play_url}",
        }
        new_projection = ["data.list[].value", "data.list[].bvid", "data.list[].play_url"]

        # Dry-run without apply
        dry = protohub_cli.test_response_sample_format(
            "bili_get_search_suggestions",
            response_format=fixed_format,
            response_projection=new_projection,
            apply=False,
            cfg=self.cfg,
        )
        self.assertTrue(dry["ok"])
        self.assertFalse(dry["applied"])
        self.assertEqual(1, len(dry["before"]["missing_or_null_fields"]))
        self.assertEqual(1, len(dry["before"]["truncated_fields"]))
        self.assertEqual(0, len(dry["after"]["missing_or_null_fields"]))
        self.assertEqual(0, len(dry["after"]["truncated_fields"]))
        self.assertEqual(-1, dry["delta"]["missing_or_null_fields_delta"])
        self.assertEqual(-1, dry["delta"]["truncated_fields_delta"])
        self.assertIn("[BV1A] python", dry["after"]["preview"]["text"])
        # Contract file untouched before apply
        untouched = json.loads(contract_path.read_text(encoding="utf-8"))
        self.assertEqual("wrong_key", untouched["tools"][0]["response_format"]["fields"]["keyword"])

        # Apply to contract
        applied = protohub_cli.test_response_sample_format(
            "bili_get_search_suggestions",
            response_format=fixed_format,
            response_projection=new_projection,
            apply=True,
            description="获取搜索联想词（已修复 keyword 与 URL 截断）",
            do_sync_settled=False,
            cfg=self.cfg,
        )
        self.assertTrue(applied["ok"])
        self.assertTrue(applied["applied"])
        updated_doc = json.loads(contract_path.read_text(encoding="utf-8"))
        updated_tool = updated_doc["tools"][0]
        self.assertEqual("value", updated_tool["response_format"]["fields"]["keyword"])
        self.assertEqual(1200, updated_tool["response_format"]["max_field_chars"])
        self.assertEqual(new_projection, updated_tool["response_projection"])
        self.assertEqual("获取搜索联想词（已修复 keyword 与 URL 截断）", updated_tool["description"])

        # Verify diff section detects contract change vs recorded snapshot
        diff = protohub_cli.show_response_sample(
            "bili_get_search_suggestions",
            section="diff",
            cfg=self.cfg,
        )
        self.assertTrue(diff["ok"])
        self.assertTrue(diff["contract_changed"])
        self.assertEqual(1, len(diff["recorded_snapshot"]["missing_or_null_fields"]))
        self.assertEqual(0, len(diff["current_contract"]["missing_or_null_fields"]))

    def test_clear_samples_by_tool_app_and_all(self) -> None:
        for tool, pkg in (("t_a", "com.app.one"), ("t_b", "com.app.one"), ("t_c", "com.app.two")):
            response_sample_store.record_call_sample(
                tool_name=tool,
                package_name=pkg,
                endpoint_key=f"GET api.test/{tool}",
                method="GET",
                status_code=200,
                execution_mode="auth_snapshot",
                params={},
                raw_body='{"ok": true}',
                formatted={"mode": "raw", "data": {"ok": True}, "truncated": False},
                cfg=self.cfg,
            )

        # Safety guard: no filter -> error
        err = response_sample_store.clear_samples(cfg=self.cfg)
        self.assertFalse(err["ok"])

        # Clear single tool
        c1 = response_sample_store.clear_samples(tool_name="t_a", cfg=self.cfg)
        self.assertTrue(c1["ok"])
        self.assertEqual(1, c1["deleted_samples"])
        self.assertEqual(2, response_sample_store.list_samples(cfg=self.cfg)["count"])

        # Clear by package
        c2 = response_sample_store.clear_samples(package_name="com.app.one", cfg=self.cfg)
        self.assertTrue(c2["ok"])
        self.assertEqual(1, c2["deleted_samples"])
        rem = response_sample_store.list_samples(cfg=self.cfg)
        self.assertEqual(1, rem["count"])
        self.assertEqual("t_c", rem["samples"][0]["tool"])

        # Clear all
        c3 = response_sample_store.clear_samples(clear_all=True, cfg=self.cfg)
        self.assertTrue(c3["ok"])
        self.assertEqual(1, c3["deleted_samples"])
        self.assertEqual(0, response_sample_store.list_samples(cfg=self.cfg)["count"])


if __name__ == "__main__":
    unittest.main()
