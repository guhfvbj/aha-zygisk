#!/usr/bin/env python3
"""Pure-stdlib schema-less Protobuf wire-format & gRPC frame decoder for AHA.

Decodes raw Protobuf binary payloads and gRPC/gRPC-Web 5-byte framed payloads (including
gzip-compressed gRPC frames) without requiring `.proto` schema files. Outputs clean JSON
structures using `"f1"`, `"f2"`, ... field keys (turning repeated fields into arrays) and
attaches a top-level `"_wire_meta"` summary so AHA Distiller and response sample inspection
can generate readable schema trees automatically.

Zero external dependencies (Python 3 standard library only).
"""

from __future__ import annotations

import base64
import gzip
import struct
from typing import Any, Dict, List, Optional, Tuple


DEFAULT_MAX_DEPTH = 6
DEFAULT_MAX_FIELDS = 256
MAX_HEX_BYTES = 64
MAX_RAW_DECODE_BYTES = 256 * 1024

_PROTOBUF_CT_HINTS = (
    "application/grpc",
    "application/x-protobuf",
    "application/protobuf",
    "application/vnd.google.protobuf",
)


def _read_varint(buf: bytes, pos: int, end: int) -> Tuple[int, int]:
    """Reads an unsigned base-128 varint (up to 64-bit / 10 bytes). Raises ValueError on error."""
    result = 0
    shift = 0
    for _ in range(10):
        if pos >= end:
            raise ValueError("truncated varint")
        b = buf[pos]
        pos += 1
        result |= (b & 0x7F) << shift
        if (b & 0x80) == 0:
            return result, pos
        shift += 7
    raise ValueError("varint exceeds 64 bits")


def _is_printable_utf8(data: bytes) -> Tuple[bool, str]:
    """Returns (True, text) if data is valid printable UTF-8 text without control characters."""
    if not data:
        return True, ""
    try:
        text = data.decode("utf-8", errors="strict")
    except UnicodeDecodeError:
        return False, ""
    for ch in text:
        code = ord(ch)
        if code in (0x09, 0x0A, 0x0D):
            continue
        if code < 0x20 or code == 0x7F or (0x80 <= code <= 0x9F):
            return False, ""
        if not ch.isprintable():
            return False, ""
    return True, text


def _encode_raw_bytes(chunk: bytes) -> str:
    if len(chunk) <= MAX_HEX_BYTES:
        return "hex:" + chunk.hex()
    return "base64:" + base64.b64encode(chunk).decode("ascii")


def _decode_message_strict(
    buf: bytes,
    depth: int = 0,
    max_depth: int = DEFAULT_MAX_DEPTH,
    max_fields: int = DEFAULT_MAX_FIELDS,
) -> Dict[str, Any]:
    """Strictly decodes a single Protobuf wire-format message consuming all bytes in `buf`.

    Raises ValueError if any tag, wire type, length, or trailing byte is invalid.
    """
    end = len(buf)
    if end == 0:
        return {}

    pos = 0
    field_count = 0
    out: Dict[str, Any] = {}

    while pos < end:
        tag, pos = _read_varint(buf, pos, end)
        if tag == 0:
            raise ValueError("zero tag")
        wire_type = tag & 0x07
        field_num = tag >> 3
        if field_num <= 0 or field_num > 536870911:
            raise ValueError(f"invalid field number: {field_num}")
        if wire_type not in (0, 1, 2, 5):
            raise ValueError(f"unsupported wire type: {wire_type}")

        field_count += 1
        if field_count > max_fields:
            raise ValueError("field count cap exceeded")

        if wire_type == 0:
            val, pos = _read_varint(buf, pos, end)
            decoded_val: Any = val
        elif wire_type == 1:
            if pos + 8 > end:
                raise ValueError("truncated fixed64")
            decoded_val = struct.unpack_from("<Q", buf, pos)[0]
            pos += 8
        elif wire_type == 5:
            if pos + 4 > end:
                raise ValueError("truncated fixed32")
            decoded_val = struct.unpack_from("<I", buf, pos)[0]
            pos += 4
        else:  # wire_type == 2 (length-delimited)
            length, pos = _read_varint(buf, pos, end)
            if length < 0 or pos + length > end:
                raise ValueError("truncated length-delimited field")
            chunk = buf[pos : pos + length]
            pos += length
            decoded_val = _decode_length_delimited(chunk, depth, max_depth, max_fields)

        key = f"f{field_num}"
        if key in out:
            existing = out[key]
            if isinstance(existing, list):
                existing.append(decoded_val)
            else:
                out[key] = [existing, decoded_val]
        else:
            out[key] = decoded_val

    if field_count == 0:
        raise ValueError("empty message")
    return out


def _decode_length_delimited(
    chunk: bytes,
    depth: int,
    max_depth: int,
    max_fields: int,
) -> Any:
    if not chunk:
        return ""
    printable, text = _is_printable_utf8(chunk)
    if printable:
        return text
    if depth < max_depth and len(chunk) >= 2:
        try:
            nested = _decode_message_strict(
                chunk,
                depth=depth + 1,
                max_depth=max_depth,
                max_fields=max_fields,
            )
            if nested:
                return nested
        except ValueError:
            pass
    return _encode_raw_bytes(chunk)


def strip_grpc_frames(raw: bytes) -> Tuple[List[bytes], Dict[str, Any]]:
    """Detects and strips gRPC / gRPC-Web 5-byte length-prefixed frames.

    Each frame header is 1-byte compressed flag (`0x00` uncompressed, `0x01` gzip-compressed,
    or `0x80`/`0x81` gRPC-Web trailers) followed by a 4-byte big-endian unsigned payload length.
    Returns `(frames, meta)` where `meta["framing"]` is `"grpc"` or `"raw"`.
    """
    n = len(raw)
    if n < 5 or raw[0] not in (0, 1):
        return [raw], {"framing": "raw", "compressed": False, "frame_count": 1}

    pos = 0
    frames: List[bytes] = []
    any_compressed = False
    trailers_text = ""

    while pos + 5 <= n:
        flag = raw[pos]
        msg_len = struct.unpack_from(">I", raw, pos + 1)[0]
        pos += 5
        if pos + msg_len > n:
            return [raw], {"framing": "raw", "compressed": False, "frame_count": 1}
        payload = raw[pos : pos + msg_len]
        pos += msg_len

        if flag in (0, 1):
            if flag == 1:
                any_compressed = True
                try:
                    payload = gzip.decompress(payload)
                except Exception:
                    return [raw], {"framing": "raw", "compressed": False, "frame_count": 1}
            frames.append(payload)
        elif flag in (0x80, 0x81):
            if flag == 0x81:
                try:
                    payload = gzip.decompress(payload)
                except Exception:
                    pass
            trailers_text = payload.decode("utf-8", errors="replace").strip()
            break
        else:
            return [raw], {"framing": "raw", "compressed": False, "frame_count": 1}

    if pos != n or not frames:
        return [raw], {"framing": "raw", "compressed": False, "frame_count": 1}

    meta: Dict[str, Any] = {
        "framing": "grpc",
        "compressed": any_compressed,
        "frame_count": len(frames),
    }
    if trailers_text:
        meta["grpc_trailers"] = trailers_text
    return frames, meta


def decode_wire_payload(
    raw: bytes,
    content_type: str = "",
    max_depth: int = DEFAULT_MAX_DEPTH,
) -> Tuple[bool, Optional[Dict[str, Any]]]:
    """Decodes raw Protobuf or gRPC bytes into a clean JSON-serializable dict with `_wire_meta`."""
    if not isinstance(raw, (bytes, bytearray)) or len(raw) == 0:
        return False, None
    data = bytes(raw)
    if len(data) > MAX_RAW_DECODE_BYTES:
        return False, None

    frames, frame_meta = strip_grpc_frames(data)
    decoded_frames: List[Dict[str, Any]] = []
    for frame in frames:
        if len(frame) == 0:
            decoded_frames.append({})
            continue
        try:
            msg = _decode_message_strict(frame, depth=0, max_depth=max_depth)
        except ValueError:
            # If gRPC heuristic misidentified a raw protobuf payload whose first byte happened to be 0/1,
            # retry directly as a raw protobuf message.
            if frame_meta["framing"] == "grpc":
                try:
                    msg = _decode_message_strict(data, depth=0, max_depth=max_depth)
                    frame_meta = {"framing": "raw", "compressed": False, "frame_count": 1}
                    decoded_frames = [msg]
                    break
                except ValueError:
                    return False, None
            return False, None
        decoded_frames.append(msg)

    if not decoded_frames:
        return False, None

    wire_meta: Dict[str, Any] = {
        "encoding": "protobuf",
        "framing": frame_meta["framing"],
        "compressed": bool(frame_meta["compressed"]),
        "frame_count": len(decoded_frames),
        "raw_bytes": len(data),
    }
    if frame_meta.get("grpc_trailers"):
        wire_meta["grpc_trailers"] = frame_meta["grpc_trailers"]
    if content_type:
        wire_meta["content_type"] = content_type

    if len(decoded_frames) == 1:
        result = dict(decoded_frames[0])
        wire_meta["field_count"] = len(result)
        result["_wire_meta"] = wire_meta
        return True, result

    return True, {
        "frames": decoded_frames,
        "_wire_meta": wire_meta,
    }


def is_protobuf_content_type(content_type: str) -> bool:
    ct = (content_type or "").strip().lower()
    return any(ct.startswith(h) for h in _PROTOBUF_CT_HINTS)


def try_decode_body(
    body: Any,
    content_type: str = "",
    max_depth: int = DEFAULT_MAX_DEPTH,
) -> Tuple[bool, Optional[Dict[str, Any]]]:
    """Attempts to decode a `base64:<...>` string or raw `bytes` as Protobuf / gRPC wire data.

    Never raises; returns `(False, None)` for non-binary or unparseable inputs.
    """
    raw: Optional[bytes] = None
    if isinstance(body, (bytes, bytearray)):
        raw = bytes(body)
    elif isinstance(body, str):
        s = body.strip()
        if not s:
            return False, None
        if s.startswith("base64:"):
            b64_part = s[7:].strip()
            if not b64_part:
                return False, None
            try:
                raw = base64.b64decode(b64_part, validate=False)
            except Exception:
                return False, None
        elif is_protobuf_content_type(content_type) and s[0] not in ("{", "["):
            # Fallback for base64-encoded gRPC-Web text without prefix
            try:
                cand = base64.b64decode(s, validate=True)
                if cand:
                    raw = cand
            except Exception:
                raw = None
    if not raw:
        return False, None
    return decode_wire_payload(raw, content_type=content_type, max_depth=max_depth)
