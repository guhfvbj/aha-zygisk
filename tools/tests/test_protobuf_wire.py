import base64
import gzip
import json
from pathlib import Path
import struct
import sys
import tempfile
import unittest

TOOLS_DIR = Path(__file__).resolve().parents[1]
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import distill_ndjson  # noqa: E402
import protobuf_wire  # noqa: E402
import response_sample_store  # noqa: E402


def _encode_varint(val: int) -> bytes:
    out = bytearray()
    while True:
        chunk = val & 0x7F
        val >>= 7
        if val:
            out.append(chunk | 0x80)
        else:
            out.append(chunk)
            break
    return bytes(out)


def _pb_varint(field_num: int, val: int) -> bytes:
    return _encode_varint((field_num << 3) | 0) + _encode_varint(val)


def _pb_fixed64(field_num: int, val: int) -> bytes:
    return _encode_varint((field_num << 3) | 1) + struct.pack("<Q", val)


def _pb_fixed32(field_num: int, val: int) -> bytes:
    return _encode_varint((field_num << 3) | 5) + struct.pack("<I", val)


def _pb_bytes(field_num: int, data: bytes) -> bytes:
    return _encode_varint((field_num << 3) | 2) + _encode_varint(len(data)) + data


def _grpc_frame(payload: bytes, compressed: bool = False) -> bytes:
    body = gzip.compress(payload) if compressed else payload
    return bytes([1 if compressed else 0]) + struct.pack(">I", len(body)) + body


class ProtobufWireTest(unittest.TestCase):
    def test_decodes_varint_fixed_utf8_nested_repeated_and_raw_bytes(self) -> None:
        nested = _pb_varint(1, 7) + _pb_bytes(2, "中文标题".encode("utf-8"))
        msg = (
            _pb_varint(1, 150)
            + _pb_bytes(2, b"hello")
            + _pb_bytes(3, nested)
            + _pb_varint(4, 10)
            + _pb_varint(4, 20)
            + _pb_fixed32(5, 0x11223344)
            + _pb_fixed64(6, 0x0102030405060708)
            + _pb_bytes(7, bytes([0x00, 0xFF, 0x02, 0xFE]))
        )
        b64 = "base64:" + base64.b64encode(msg).decode("ascii")
        ok, decoded = protobuf_wire.try_decode_body(b64, content_type="application/x-protobuf")
        self.assertTrue(ok)
        self.assertIsNotNone(decoded)
        self.assertEqual(150, decoded["f1"])
        self.assertEqual("hello", decoded["f2"])
        self.assertEqual({"f1": 7, "f2": "中文标题"}, decoded["f3"])
        self.assertEqual([10, 20], decoded["f4"])
        self.assertEqual(0x11223344, decoded["f5"])
        self.assertEqual(0x0102030405060708, decoded["f6"])
        self.assertEqual("hex:00ff02fe", decoded["f7"])
        self.assertEqual("protobuf", decoded["_wire_meta"]["encoding"])
        self.assertEqual("raw", decoded["_wire_meta"]["framing"])
        self.assertFalse(decoded["_wire_meta"]["compressed"])

    def test_strips_grpc_uncompressed_and_gzip_compressed_frames(self) -> None:
        msg1 = _pb_varint(1, 42) + _pb_bytes(2, b"first")
        msg2 = _pb_varint(1, 99) + _pb_bytes(2, b"second")

        # Single gzip-compressed gRPC frame
        frame_gz = _grpc_frame(msg1, compressed=True)
        ok_gz, dec_gz = protobuf_wire.try_decode_body(
            "base64:" + base64.b64encode(frame_gz).decode("ascii"),
            content_type="application/grpc",
        )
        self.assertTrue(ok_gz)
        self.assertEqual(42, dec_gz["f1"])
        self.assertEqual("first", dec_gz["f2"])
        self.assertEqual("grpc", dec_gz["_wire_meta"]["framing"])
        self.assertTrue(dec_gz["_wire_meta"]["compressed"])

        # Multi-frame uncompressed gRPC response + gRPC-Web trailers frame
        trailers = b"grpc-status: 0\r\n"
        trailers_frame = bytes([0x80]) + struct.pack(">I", len(trailers)) + trailers
        multi = _grpc_frame(msg1, compressed=False) + _grpc_frame(msg2, compressed=False) + trailers_frame
        ok_m, dec_m = protobuf_wire.try_decode_body(multi, content_type="application/grpc-web")
        self.assertTrue(ok_m)
        self.assertEqual(2, len(dec_m["frames"]))
        self.assertEqual(42, dec_m["frames"][0]["f1"])
        self.assertEqual("second", dec_m["frames"][1]["f2"])
        self.assertIn("grpc-status: 0", dec_m["_wire_meta"]["grpc_trailers"])

    def test_rejects_malformed_or_non_protobuf_payloads_safely(self) -> None:
        self.assertEqual((False, None), protobuf_wire.try_decode_body(""))
        self.assertEqual((False, None), protobuf_wire.try_decode_body("not-base64"))
        # Wire type 3 (deprecated start group) must fail strict decode
        bad_wire = bytes([(1 << 3) | 3, 0x01])
        self.assertEqual((False, None), protobuf_wire.decode_wire_payload(bad_wire))
        # Truncated length-delimited payload must fail cleanly
        trunc = bytes([(2 << 3) | 2, 10, 0x41, 0x42])
        self.assertEqual((False, None), protobuf_wire.decode_wire_payload(trunc))

    def test_integrates_with_distill_and_response_sample_store(self) -> None:
        req_pb = _pb_varint(1, 1001) + _pb_bytes(2, b"search_kw")
        resp_pb = _pb_varint(1, 0) + _pb_bytes(2, _pb_varint(1, 88) + _pb_bytes(2, b"video_title"))
        req_b64 = "base64:" + base64.b64encode(req_pb).decode("ascii")
        resp_b64 = "base64:" + base64.b64encode(_grpc_frame(resp_pb)).decode("ascii")

        draft = distill_ndjson.distill_records([
            {
                "package_name": "tv.danmaku.bili",
                "stack": "okhttp",
                "method": "POST",
                "url": "https://grpc.biliapi.net/bilibili.app.view.v1.View/View",
                "host": "grpc.biliapi.net",
                "path": "/bilibili.app.view.v1.View/View",
                "normalized_path": "/bilibili.app.view.v1.View/View",
                "endpoint_key": "POST grpc.biliapi.net/bilibili.app.view.v1.View/View",
                "request_content_type": "application/grpc",
                "request_body": req_b64,
                "status_code": 200,
                "response_content_type": "application/grpc",
                "response_body": resp_b64,
            }
        ])
        ep = draft["apps"][0]["endpoints"][0]
        self.assertEqual("protobuf", ep["payload_encoding"])
        param_names = {p["name"] for p in ep["parameters"]}
        self.assertIn("f1", param_names)
        self.assertIn("f2", param_names)
        self.assertNotIn("_wire_meta", param_names)
        resp_props = ep["response_schema"]["properties"]
        self.assertEqual("integer", resp_props["f1"]["type"])
        self.assertEqual("string", resp_props["f2"]["properties"]["f2"]["type"])

        # response_sample_store automatically decodes base64 protobuf samples for schema inspection
        with tempfile.TemporaryDirectory() as tmp:
            cfg = {"samples_dir": str(Path(tmp) / "samples")}
            sid = response_sample_store.record_call_sample(
                tool_name="bili_grpc_view",
                package_name="tv.danmaku.bili",
                endpoint_key="POST grpc.biliapi.net/bilibili.app.view.v1.View/View",
                method="POST",
                status_code=200,
                execution_mode="host_bridge",
                params={},
                raw_body=resp_b64,
                formatted={"mode": "raw", "data": resp_b64},
                cfg=cfg,
            )
            self.assertIsNotNone(sid)
            sample = response_sample_store.load_sample("bili_grpc_view", sample_id=sid, cfg=cfg)
            inspected = response_sample_store.inspect_response_sample(sample, section="schema")
            self.assertTrue(inspected["ok"])
            schema_lines = "\n".join(inspected["schema"]["lines"])
            self.assertIn("f2.f2", schema_lines)


if __name__ == "__main__":
    unittest.main()
