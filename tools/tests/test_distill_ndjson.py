import json
from pathlib import Path
import sys
import tempfile
import unittest

TOOLS_DIR = Path(__file__).resolve().parents[1]
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import distill_ndjson  # noqa: E402


class DistillNdjsonTest(unittest.TestCase):
    def test_distills_parameters_schema_tree_and_error_variants(self) -> None:
        records = [
            {
                "timestamp_ms": 1000,
                "package_name": "com.example.shop",
                "stack": "okhttp",
                "method": "GET",
                "url": "https://api.shop.example.com/v1/feed?tab=hot&page=1&region=cn",
                "host": "api.shop.example.com",
                "path": "/v1/feed",
                "normalized_path": "/v1/feed",
                "endpoint_key": "GET api.shop.example.com/v1/feed",
                "query_params": {"tab": ["hot"], "page": ["1"], "region": ["cn"]},
                "status_code": 200,
                "response_body": json.dumps({
                    "code": 0,
                    "data": {
                        "items": [{"id": 101, "title": "alpha", "price": 19.5}],
                        "next_cursor": "c2",
                    },
                }),
                "page_activity": "com.example.shop.HomeActivity",
                "duplicate_suppressed_count": 4,
            },
            {
                "timestamp_ms": 2000,
                "package_name": "com.example.shop",
                "stack": "okhttp",
                "method": "GET",
                "url": "https://api.shop.example.com/v1/feed?tab=new&page=2&region=cn&tag=sale",
                "host": "api.shop.example.com",
                "path": "/v1/feed",
                "normalized_path": "/v1/feed",
                "endpoint_key": "GET api.shop.example.com/v1/feed",
                "query_params": {"tab": ["new"], "page": ["2"], "region": ["cn"], "tag": ["sale"]},
                "status_code": 200,
                "response_body": json.dumps({
                    "code": 0,
                    "data": {
                        "items": [{"id": 102, "title": "beta", "price": 25.0, "badge": "hot"}],
                        "next_cursor": None,
                    },
                }),
                "page_activity": "com.example.shop.HomeActivity",
                "duplicate_suppressed_count": 2,
            },
            {
                "timestamp_ms": 3000,
                "package_name": "com.example.shop",
                "stack": "okhttp",
                "method": "GET",
                "url": "https://api.shop.example.com/v1/feed?tab=hot&page=3&region=cn",
                "host": "api.shop.example.com",
                "path": "/v1/feed",
                "normalized_path": "/v1/feed",
                "endpoint_key": "GET api.shop.example.com/v1/feed",
                "query_params": {"tab": ["hot"], "page": ["3"], "region": ["cn"]},
                "status_code": 429,
                "response_body": json.dumps({"error": "rate_limited", "retry_after": 10}),
                "page_activity": "com.example.shop.HomeActivity",
                "duplicate_suppressed_count": 0,
            },
        ]

        draft = distill_ndjson.distill_records(records)
        self.assertEqual("aha.contract.draft.v1", draft["schema_version"])
        self.assertEqual(3, draft["total_records_processed"])
        self.assertEqual(1, draft["app_count"])

        app = draft["apps"][0]
        self.assertEqual("com.example.shop", app["package_name"])
        self.assertEqual(1, app["endpoint_count"])

        ep = app["endpoints"][0]
        self.assertEqual(3, ep["sample_count"])
        self.assertEqual(9, ep["estimated_total_requests"])
        self.assertEqual(2, ep["success_sample_count"])
        self.assertEqual(["com.example.shop.HomeActivity"], ep["observed_pages"])

        params_by_name = {p["name"]: p for p in ep["parameters"]}
        self.assertEqual("required", params_by_name["tab"]["role"])
        self.assertEqual(["hot", "new"], params_by_name["tab"]["enum_candidates"])
        self.assertTrue(params_by_name["page"]["pagination_candidate"])
        self.assertEqual(["integer"], params_by_name["page"]["types"])
        self.assertEqual("cn", params_by_name["region"]["constant_value"])
        self.assertEqual("optional", params_by_name["tag"]["role"])

        # Response schema tree reflects nested fields & nullability
        data_props = ep["response_schema"]["properties"]["data"]["properties"]
        self.assertTrue(data_props["next_cursor"]["nullable"])
        item_props = data_props["items"]["items"]["properties"]
        self.assertEqual("integer", item_props["id"]["type"])
        self.assertEqual(0.5, item_props["badge"]["presence_ratio"])

        # Error variant preserved separately
        self.assertEqual(1, len(ep["error_variants"]))
        self.assertEqual(429, ep["error_variants"][0]["status_code"])
        self.assertEqual("integer", ep["error_variants"][0]["response_schema"]["properties"]["retry_after"]["type"])

        # Draft MCP tool excludes constant params and retains variable/required inputs
        tool = app["draft_tools"][0]
        self.assertEqual("shop_get_v1_feed", tool["name"])
        self.assertNotIn("region", tool["input_schema"]["properties"])
        self.assertIn("tab", tool["input_schema"]["required"])
        self.assertIn("page", tool["input_schema"]["required"])
        self.assertNotIn("tag", tool["input_schema"]["required"])
        # Paginated endpoint emits conservative unverified pagination hint
        self.assertIn("pagination", tool)
        self.assertEqual("auto", tool["pagination"]["strategy"])
        self.assertFalse(tool["pagination"]["verified"])
        self.assertEqual("page", tool["pagination"]["page_param"])
        self.assertEqual("data.items", tool["pagination"]["items_path"])

    def test_cli_reads_directory_skips_malformed_lines_and_writes_json_file(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            shard = root / "capture-0001.jsonl"
            shard.write_text(
                "\n".join([
                    json.dumps({
                        "package_name": "com.demo.app",
                        "stack": "mtop",
                        "method": "MTOP",
                        "host": "mtop.inner",
                        "normalized_path": "/mtop.demo.detail/1.0",
                        "endpoint_key": "MTOP mtop.inner/mtop.demo.detail/1.0",
                        "request_body": json.dumps({"itemId": "42", "scene": "detail"}),
                        "status_code": 200,
                        "response_body": json.dumps({"ret": ["SUCCESS"], "data": {"ok": True}}),
                    }),
                    "{malformed json line",
                    "",
                ]),
                encoding="utf-8",
            )
            out_file = root / "out" / "contracts.json"
            exit_code = distill_ndjson.main([str(root), "-o", str(out_file)])
            self.assertEqual(0, exit_code)
            self.assertTrue(out_file.is_file())

            loaded = json.loads(out_file.read_text(encoding="utf-8"))
            self.assertEqual(1, loaded["total_records_processed"])
            self.assertEqual(1, loaded["malformed_lines_skipped"])
            self.assertEqual("com.demo.app", loaded["apps"][0]["package_name"])
            body_params = {
                p["name"]: p for p in loaded["apps"][0]["endpoints"][0]["parameters"]
            }
            self.assertEqual("body", body_params["itemId"]["in"])
            # Non-paginated detail endpoint stays clean without pagination block
            self.assertNotIn("pagination", loaded["apps"][0]["draft_tools"][0])

    def test_distills_sub_apps_isolated_and_filters_by_sub_app_flag(self) -> None:
        records = [
            {
                "timestamp_ms": 1000,
                "package_name": "com.tencent.mm",
                "process_name": "com.tencent.mm:appbrand1",
                "sub_app_id": "wx1111111111111111",
                "sub_app_name": "ShopMini",
                "stack": "appbrand-jsapi",
                "method": "GET",
                "url": "https://api.mini.test/v1/items?cat=a",
                "host": "api.mini.test",
                "path": "/v1/items",
                "normalized_path": "/v1/items",
                "endpoint_key": "GET api.mini.test/v1/items",
                "status_code": 200,
                "response_body": json.dumps({"shop_items": [{"id": 1}]}),
            },
            {
                "timestamp_ms": 2000,
                "package_name": "com.tencent.mm",
                "process_name": "com.tencent.mm:appbrand2",
                "sub_app_id": "wx2222222222222222",
                "sub_app_name": "NewsMini",
                "stack": "appbrand-jsapi",
                "method": "GET",
                "url": "https://api.mini.test/v1/items?cat=b",
                "host": "api.mini.test",
                "path": "/v1/items",
                "normalized_path": "/v1/items",
                "endpoint_key": "GET api.mini.test/v1/items",
                "status_code": 200,
                "response_body": json.dumps({"news_items": [{"title": "hello"}]}),
            },
        ]
        draft_all = distill_ndjson.distill_records(records)
        self.assertEqual(2, draft_all["app_count"])
        by_sub = {a["sub_app_id"]: a for a in draft_all["apps"]}
        self.assertEqual("ShopMini", by_sub["wx1111111111111111"]["sub_app_name"])
        self.assertEqual("NewsMini", by_sub["wx2222222222222222"]["sub_app_name"])
        self.assertIn("shop_items", by_sub["wx1111111111111111"]["endpoints"][0]["response_schema"]["properties"])
        self.assertIn("news_items", by_sub["wx2222222222222222"]["endpoints"][0]["response_schema"]["properties"])
        self.assertEqual("com.tencent.mm:appbrand1", by_sub["wx1111111111111111"]["draft_tools"][0]["target_process"])

        draft_filtered = distill_ndjson.distill_records(records, sub_app_filter="wx1111111111111111")
        self.assertEqual(1, draft_filtered["app_count"])
        self.assertEqual("wx1111111111111111", draft_filtered["apps"][0]["sub_app_id"])


if __name__ == "__main__":
    unittest.main()
