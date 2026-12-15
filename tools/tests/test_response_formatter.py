#!/usr/bin/env python3
"""Unit tests for tools/response_formatter.py."""

import json
import sys
import unittest
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parents[1]
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import response_formatter  # noqa: E402


class ResponseFormatterTest(unittest.TestCase):
    def test_response_projection_groups_parallel_array_paths_into_objects(self) -> None:
        raw = {
            "data": [
                {"id": 101, "username": "alice", "message": "hello", "ad_blob": "noise"},
                {"id": 102, "username": "bob", "message": "world", "ad_blob": "noise2"},
            ],
            "meta": {"total": 2, "trace": "xyz"},
        }
        contract = {
            "name": "coolapk_get_home_feed",
            "response_projection": ["data[].id", "data[].username", "data[].message", "meta.total"],
        }
        res = response_formatter.format_response(raw, contract, format_mode="auto")
        self.assertEqual("projected", res["mode"])
        self.assertEqual(2, res["data"]["meta"]["total"])
        self.assertEqual(
            [
                {"id": 101, "username": "alice", "message": "hello"},
                {"id": 102, "username": "bob", "message": "world"},
            ],
            res["data"]["data"],
        )

    def test_response_format_filters_strips_html_truncates_and_renders_markdown(self) -> None:
        raw = {
            "data": [
                {"entityType": "adCard", "id": 1, "username": "sponsor", "message": "buy now", "likenum": 0},
                {
                    "entityType": "feed",
                    "id": 200,
                    "username": "geek",
                    "message": '<a class="tag">#Android#</a> Great <b>battery</b> &amp; speed ' + ("x" * 100),
                    "likenum": 42,
                },
                {
                    "entityType": "feed_reply",
                    "id": 201,
                    "username": "dev",
                    "message": "Second item",
                    "likenum": 7,
                },
                {
                    "entityType": "feed",
                    "id": 202,
                    "username": "third",
                    "message": "Should be sliced by max_items=2",
                    "likenum": 1,
                },
            ]
        }
        contract = {
            "name": "coolapk_get_home_feed",
            "response_format": {
                "mode": "projected",
                "items_path": "data",
                "filter": {"entityType": ["feed", "feed_reply"]},
                "fields": {
                    "id": "id",
                    "author": "username",
                    "text": ["message", "title"],
                    "likes": "likenum",
                },
                "strip_html_fields": ["text"],
                "max_items": 2,
                "max_field_chars": 40,
                "markdown_template": "- #{id} @{author}: {text} (赞 {likes})",
            },
        }

        proj = response_formatter.format_response(raw, contract, format_mode="auto")
        self.assertEqual("projected", proj["mode"])
        self.assertTrue(proj["truncated"])
        self.assertEqual(2, proj["item_count"])
        self.assertEqual(200, proj["data"][0]["id"])
        self.assertNotIn("<a", proj["data"][0]["text"])
        self.assertIn("#Android# Great battery & speed", proj["data"][0]["text"])
        self.assertTrue(proj["data"][0]["text"].endswith("..."))
        self.assertEqual(201, proj["data"][1]["id"])

        md = response_formatter.format_response(raw, contract, format_mode="markdown", max_items_override=1)
        self.assertEqual("markdown", md["mode"])
        self.assertEqual(1, md["item_count"])
        self.assertIn("- #200 @geek:", md["text"])
        self.assertIn("(赞 42)", md["text"])

        raw_out = response_formatter.format_response(raw, contract, format_mode="raw")
        self.assertEqual("raw", raw_out["mode"])
        self.assertEqual(4, len(raw_out["data"]["data"]))

        # max_items_override=0 disables list truncation for merged multi-page outputs
        unlimited = response_formatter.format_response(raw, contract, format_mode="auto", max_items_override=0)
        self.assertFalse(unlimited["truncated"])
        self.assertEqual(3, unlimited["item_count"])
        self.assertEqual([200, 201, 202], [item["id"] for item in unlimited["data"]])

    def test_json_parse_fields_expands_nested_json_string_and_flattens_items(self) -> None:
        nested_json = (
            '{"data":['
            '{"items":[{"title":"微信搜一搜 <em>AI</em>","source":"极客公园","docUrl":"https://mp.weixin.qq.com/s/1"}]},'
            '{"items":[{"title":"第二篇深度解读","source":"智能涌现","docUrl":"https://mp.weixin.qq.com/s/2"}]}'
            ']}'
        )
        raw = {"BaseResponse": {"Ret": 0}, "Offset": 20, "Json": nested_json}
        contract = {
            "name": "wechat_web_search",
            "response_format": {
                "mode": "projected",
                "json_parse_fields": ["Json"],
                "items_path": "Json.data[].items[]",
                "fields": {
                    "title": "title",
                    "source": "source",
                    "url": "docUrl",
                },
                "strip_html_fields": ["title"],
                "max_items": 10,
                "markdown_template": "- **{title}**（{source}） {url}",
            },
        }
        proj = response_formatter.format_response(raw, contract, format_mode="auto")
        self.assertEqual("projected", proj["mode"])
        self.assertEqual(2, proj["item_count"])
        self.assertEqual("微信搜一搜 AI", proj["data"][0]["title"])
        self.assertEqual("智能涌现", proj["data"][1]["source"])
        md = response_formatter.format_response(raw, contract, format_mode="markdown")
        self.assertIn("- **微信搜一搜 AI**（极客公园） https://mp.weixin.qq.com/s/1", md["text"])
        self.assertIn("- **第二篇深度解读**（智能涌现） https://mp.weixin.qq.com/s/2", md["text"])

    def test_expand_json_fields_fail_open_and_wechat_nested_json_projection_markdown(self) -> None:
        raw = {
            "BaseResponse": {"Ret": 0},
            "Json": json.dumps(
                {
                    "data": [
                        {
                            "items": [
                                {
                                    "title": "文章A",
                                    "docUrl": "https://mp.weixin.qq.com/s/xxx",
                                    "ext": '{"tag":"AI芯片"}',
                                },
                                {
                                    "title": "<em>文章B</em>",
                                    "docUrl": "https://mp.weixin.qq.com/s/yyy",
                                    "ext": "plain-ext-not-json",
                                },
                            ]
                        }
                    ]
                },
                ensure_ascii=False,
            ),
            "PlainField": "not-json-plain-text",
            "BrokenJson": "{invalid-json",
        }

        # 1. expand_json_fields parses nested JSON strings without mutating caller input and fails open on non-JSON
        expanded = response_formatter.expand_json_fields(
            raw,
            ["Json", "Json.data[].items[].ext", "PlainField", "BrokenJson", "Missing.Field"],
        )
        self.assertIsInstance(raw["Json"], str, "expand_json_fields must not mutate caller data")
        self.assertIsInstance(expanded["Json"], dict)
        self.assertEqual("AI芯片", expanded["Json"]["data"][0]["items"][0]["ext"]["tag"])
        self.assertEqual("plain-ext-not-json", expanded["Json"]["data"][0]["items"][1]["ext"])
        self.assertEqual("not-json-plain-text", expanded["PlainField"])
        self.assertEqual("{invalid-json", expanded["BrokenJson"])

        # 2. format_response with json_parse_fields=["Json"] projects items_path and renders Markdown
        contract = {
            "name": "wechat_search_md",
            "response_format": {
                "mode": "markdown",
                "json_parse_fields": ["Json"],
                "items_path": "Json.data[].items[]",
                "fields": {
                    "title": "title",
                    "url": "docUrl",
                },
                "strip_html_fields": ["title"],
                "markdown_template": "- [{title}]({url})",
            },
        }
        md = response_formatter.format_response(raw, contract, format_mode="auto")
        self.assertEqual("markdown", md["mode"])
        self.assertEqual(2, md["item_count"])
        self.assertEqual("文章A", md["data"][0]["title"])
        self.assertEqual("https://mp.weixin.qq.com/s/xxx", md["data"][0]["url"])
        self.assertEqual("文章B", md["data"][1]["title"])
        self.assertIn("- [文章A](https://mp.weixin.qq.com/s/xxx)", md["text"])
        self.assertIn("- [文章B](https://mp.weixin.qq.com/s/yyy)", md["text"])

        # 3. Fail-open when Json field in payload is a non-JSON or malformed JSON string
        non_json_raw = {"BaseResponse": {"Ret": 0}, "Json": "not-json-string"}
        fail_open = response_formatter.format_response(
            non_json_raw,
            {"name": "wechat_search_fail_open", "json_parse_fields": ["Json"]},
            format_mode="auto",
        )
        self.assertEqual("projected", fail_open["mode"])
        self.assertEqual("not-json-string", fail_open["data"]["Json"])

        broken_raw = {"BaseResponse": {"Ret": 0}, "Json": "{broken-json"}
        fail_open_broken = response_formatter.format_response(
            broken_raw,
            {"name": "wechat_search_fail_open", "json_parse_fields": ["Json"]},
            format_mode="auto",
        )
        self.assertEqual("projected", fail_open_broken["mode"])
        self.assertEqual("{broken-json", fail_open_broken["data"]["Json"])


if __name__ == "__main__":
    unittest.main()
