#!/usr/bin/env python3
"""Unit tests for tools/response_formatter.py."""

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


if __name__ == "__main__":
    unittest.main()
