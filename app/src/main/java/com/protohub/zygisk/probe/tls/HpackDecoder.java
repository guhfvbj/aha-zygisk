package com.protohub.zygisk.probe.tls;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Compact, dependency-free RFC 7541 HPACK decoder with full 61-entry static table, bounded
 * per-direction dynamic table, and RFC 7541 Appendix B Huffman decoder.
 *
 * <p>Strictly bounds dynamic table memory and decoded string length so malformed or oversized
 * frames never trigger excessive allocations or uncaught exceptions.
 */
public final class HpackDecoder {

    public static final int DEFAULT_MAX_DYNAMIC_TABLE_BYTES = 4096;
    private static final int HARD_MAX_DYNAMIC_TABLE_BYTES = 16384;
    private static final int MAX_DECODED_STRING_BYTES = 16384;

    public static final class HeaderField {
        public final String name;
        public final String value;

        public HeaderField(String name, String value) {
            this.name = name != null ? name : "";
            this.value = value != null ? value : "";
        }

        int entrySize() {
            return name.length() + value.length() + 32;
        }
    }

    // RFC 7541 Appendix A: 1-based Static Table (index 0 unused)
    private static final HeaderField[] STATIC_TABLE = new HeaderField[]{
            null,
            new HeaderField(":authority", ""),
            new HeaderField(":method", "GET"),
            new HeaderField(":method", "POST"),
            new HeaderField(":path", "/"),
            new HeaderField(":path", "/index.html"),
            new HeaderField(":scheme", "http"),
            new HeaderField(":scheme", "https"),
            new HeaderField(":status", "200"),
            new HeaderField(":status", "204"),
            new HeaderField(":status", "206"),
            new HeaderField(":status", "304"),
            new HeaderField(":status", "400"),
            new HeaderField(":status", "404"),
            new HeaderField(":status", "500"),
            new HeaderField("accept-charset", ""),
            new HeaderField("accept-encoding", "gzip, deflate"),
            new HeaderField("accept-language", ""),
            new HeaderField("accept-ranges", ""),
            new HeaderField("accept", ""),
            new HeaderField("access-control-allow-origin", ""),
            new HeaderField("age", ""),
            new HeaderField("allow", ""),
            new HeaderField("authorization", ""),
            new HeaderField("cache-control", ""),
            new HeaderField("content-disposition", ""),
            new HeaderField("content-encoding", ""),
            new HeaderField("content-language", ""),
            new HeaderField("content-length", ""),
            new HeaderField("content-location", ""),
            new HeaderField("content-range", ""),
            new HeaderField("content-type", ""),
            new HeaderField("cookie", ""),
            new HeaderField("date", ""),
            new HeaderField("etag", ""),
            new HeaderField("expect", ""),
            new HeaderField("expires", ""),
            new HeaderField("from", ""),
            new HeaderField("host", ""),
            new HeaderField("if-match", ""),
            new HeaderField("if-modified-since", ""),
            new HeaderField("if-none-match", ""),
            new HeaderField("if-range", ""),
            new HeaderField("if-unmodified-since", ""),
            new HeaderField("last-modified", ""),
            new HeaderField("link", ""),
            new HeaderField("location", ""),
            new HeaderField("max-forwards", ""),
            new HeaderField("proxy-authenticate", ""),
            new HeaderField("proxy-authorization", ""),
            new HeaderField("range", ""),
            new HeaderField("referer", ""),
            new HeaderField("refresh", ""),
            new HeaderField("retry-after", ""),
            new HeaderField("server", ""),
            new HeaderField("set-cookie", ""),
            new HeaderField("strict-transport-security", ""),
            new HeaderField("transfer-encoding", ""),
            new HeaderField("user-agent", ""),
            new HeaderField("vary", ""),
            new HeaderField("via", ""),
            new HeaderField("www-authenticate", "")
    };

    // RFC 7541 Appendix B Huffman codes (symbols 0..255)
    private static final int[] HUFFMAN_CODES = {
            0x1ff8, 0x7fffd8, 0xfffffe2, 0xfffffe3, 0xfffffe4, 0xfffffe5, 0xfffffe6, 0xfffffe7,
            0xfffffe8, 0xffffea, 0x3ffffffc, 0xfffffe9, 0xfffffea, 0x3ffffffd, 0xfffffeb, 0xfffffec,
            0xfffffed, 0xfffffee, 0xfffffef, 0xffffff0, 0xffffff1, 0xffffff2, 0x3ffffffe, 0xffffff3,
            0xffffff4, 0xffffff5, 0xffffff6, 0xffffff7, 0xffffff8, 0xffffff9, 0xffffffa, 0xffffffb,
            0x14, 0x3f8, 0x3f9, 0xffa, 0x1ff9, 0x15, 0xf8, 0x7fa,
            0x3fa, 0x3fb, 0xf9, 0x7fb, 0xfa, 0x16, 0x17, 0x18,
            0x0, 0x1, 0x2, 0x19, 0x1a, 0x1b, 0x1c, 0x1d,
            0x1e, 0x1f, 0x5c, 0xfb, 0x7ffc, 0x20, 0xffb, 0x3fc,
            0x1ffa, 0x21, 0x5d, 0x5e, 0x5f, 0x60, 0x61, 0x62,
            0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69, 0x6a,
            0x6b, 0x6c, 0x6d, 0x6e, 0x6f, 0x70, 0x71, 0x72,
            0xfc, 0x73, 0xfd, 0x1ffb, 0x7fff0, 0x1ffc, 0x3ffc, 0x22,
            0x7ffd, 0x3, 0x23, 0x4, 0x24, 0x5, 0x25, 0x26,
            0x27, 0x6, 0x74, 0x75, 0x28, 0x29, 0x2a, 0x7,
            0x2b, 0x76, 0x2c, 0x8, 0x9, 0x2d, 0x77, 0x78,
            0x79, 0x7a, 0x7b, 0x7ffe, 0x7fc, 0x3ffd, 0x1ffd, 0xffffffc,
            0xfffe6, 0x3fffd2, 0xfffe7, 0xfffe8, 0x3fffd3, 0x3fffd4, 0x3fffd5, 0x7fffd9,
            0x3fffd6, 0x7fffda, 0x7fffdb, 0x7fffdc, 0x7fffdd, 0x7fffde, 0xffffeb, 0x7fffdf,
            0xffffec, 0xffffed, 0x3fffd7, 0x7fffe0, 0xffffee, 0x7fffe1, 0x7fffe2, 0x7fffe3,
            0x7fffe4, 0x1fffdc, 0x3fffd8, 0x7fffe5, 0x3fffd9, 0x7fffe6, 0x7fffe7, 0xffffef,
            0x3fffda, 0x1fffdd, 0xfffe9, 0x3fffdb, 0x3fffdc, 0x7fffe8, 0x7fffe9, 0x1fffde,
            0x7fffea, 0x3fffdd, 0x3fffde, 0xfffff0, 0x1fffdf, 0x3fffdf, 0x7fffeb, 0x7fffec,
            0x1fffe0, 0x1fffe1, 0x3fffe0, 0x1fffe2, 0x7fffed, 0x3fffe1, 0x7fffee, 0x7fffef,
            0xfffea, 0x3fffe2, 0x3fffe3, 0x3fffe4, 0x7ffff0, 0x3fffe5, 0x3fffe6, 0x7ffff1,
            0x3ffffe0, 0x3ffffe1, 0xfffeb, 0x7fff1, 0x3fffe7, 0x7ffff2, 0x3fffe8, 0x1ffffec,
            0x3ffffe2, 0x3ffffe3, 0x3ffffe4, 0x7ffffde, 0x7ffffdf, 0x3ffffe5, 0xfffff1, 0x1ffffed,
            0x7fff2, 0x1fffe3, 0x3ffffe6, 0x7ffffe0, 0x7ffffe1, 0x3ffffe7, 0x7ffffe2, 0xfffff2,
            0x1fffe4, 0x1fffe5, 0x3ffffe8, 0x3ffffe9, 0xffffffd, 0x7ffffe3, 0x7ffffe4, 0x7ffffe5,
            0xfffec, 0xfffff3, 0xfffed, 0x1fffe6, 0x3fffe9, 0x1fffe7, 0x1fffe8, 0x7ffff3,
            0x3fffea, 0x3fffeb, 0x1ffffee, 0x1ffffef, 0xfffff4, 0xfffff5, 0x3ffffea, 0x7ffff4,
            0x3ffffeb, 0x7ffffe6, 0x3ffffec, 0x3ffffed, 0x7ffffe7, 0x7ffffe8, 0x7ffffe9, 0x7ffffea,
            0x7ffffeb, 0xffffffe, 0x7ffffec, 0x7ffffed, 0x7ffffee, 0x7ffffef, 0x7fffff0, 0x3ffffee
    };

    private static final byte[] HUFFMAN_LENGTHS = {
            13, 23, 28, 28, 28, 28, 28, 28, 28, 24, 30, 28, 28, 30, 28, 28,
            28, 28, 28, 28, 28, 28, 30, 28, 28, 28, 28, 28, 28, 28, 28, 28,
            6, 10, 10, 12, 13, 6, 8, 11, 10, 10, 8, 11, 8, 6, 6, 6,
            5, 5, 5, 6, 6, 6, 6, 6, 6, 6, 7, 8, 15, 6, 12, 10,
            13, 6, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7,
            7, 7, 7, 7, 7, 7, 7, 7, 8, 7, 8, 13, 19, 13, 14, 6,
            15, 5, 6, 5, 6, 5, 6, 6, 6, 5, 7, 7, 6, 6, 6, 5,
            6, 7, 6, 5, 5, 6, 7, 7, 7, 7, 7, 15, 11, 14, 13, 28,
            20, 22, 20, 20, 22, 22, 22, 23, 22, 23, 23, 23, 23, 23, 24, 23,
            24, 24, 22, 23, 24, 23, 23, 23, 23, 21, 22, 23, 22, 23, 23, 24,
            22, 21, 20, 22, 22, 23, 23, 21, 23, 22, 22, 24, 21, 22, 23, 23,
            21, 21, 22, 21, 23, 22, 23, 23, 20, 22, 22, 22, 23, 22, 22, 23,
            26, 26, 20, 19, 22, 23, 22, 25, 26, 26, 26, 27, 27, 26, 24, 25,
            19, 21, 26, 27, 27, 26, 27, 24, 21, 21, 26, 26, 28, 27, 27, 27,
            20, 24, 20, 21, 22, 21, 21, 23, 22, 22, 25, 25, 24, 24, 26, 23,
            26, 27, 26, 26, 27, 27, 27, 27, 27, 28, 27, 27, 27, 27, 27, 26
    };

    private static final class HuffmanNode {
        HuffmanNode zero;
        HuffmanNode one;
        int symbol = -1;
    }

    private static final HuffmanNode HUFFMAN_ROOT = buildHuffmanTree();

    private static HuffmanNode buildHuffmanTree() {
        HuffmanNode root = new HuffmanNode();
        for (int sym = 0; sym < 256; sym++) {
            int code = HUFFMAN_CODES[sym];
            int len = HUFFMAN_LENGTHS[sym];
            HuffmanNode cur = root;
            for (int bit = len - 1; bit >= 0; bit--) {
                if (((code >>> bit) & 1) == 0) {
                    if (cur.zero == null) cur.zero = new HuffmanNode();
                    cur = cur.zero;
                } else {
                    if (cur.one == null) cur.one = new HuffmanNode();
                    cur = cur.one;
                }
            }
            cur.symbol = sym;
        }
        return root;
    }

    private final ArrayDeque<HeaderField> dynamicTable = new ArrayDeque<>();
    private int maxDynamicTableBytes;
    private int currentDynamicTableBytes = 0;

    public HpackDecoder() {
        this(DEFAULT_MAX_DYNAMIC_TABLE_BYTES);
    }

    public HpackDecoder(int maxDynamicTableBytes) {
        this.maxDynamicTableBytes = clampTableSize(maxDynamicTableBytes);
    }

    public void setMaxDynamicTableBytes(int maxBytes) {
        this.maxDynamicTableBytes = clampTableSize(maxBytes);
        evictToFit();
    }

    private static int clampTableSize(int size) {
        if (size < 0) return 0;
        return Math.min(size, HARD_MAX_DYNAMIC_TABLE_BYTES);
    }

    public List<HeaderField> decode(byte[] block, int off, int len) {
        List<HeaderField> out = new ArrayList<>();
        if (block == null || len <= 0 || off < 0 || off + len > block.length) {
            return out;
        }
        int end = off + len;
        int[] cursor = {off};
        while (cursor[0] < end) {
            int b = block[cursor[0]] & 0xFF;
            if ((b & 0x80) != 0) {
                // 6.1 Indexed Header Field (1xxxxxxx)
                int index = readInteger(block, cursor, end, 7);
                if (index <= 0) break;
                HeaderField f = getEntry(index);
                if (f != null) {
                    out.add(f);
                }
            } else if ((b & 0x40) != 0) {
                // 6.2.1 Literal Header Field with Incremental Indexing (01xxxxxx)
                HeaderField f = readLiteralField(block, cursor, end, 6);
                if (f == null) break;
                out.add(f);
                insertDynamic(f);
            } else if ((b & 0x20) != 0) {
                // 6.3 Dynamic Table Size Update (001xxxxx)
                int newSize = readInteger(block, cursor, end, 5);
                if (newSize < 0) break;
                setMaxDynamicTableBytes(newSize);
            } else {
                // 6.2.2 Without Indexing (0000xxxx) or 6.2.3 Never Indexed (0001xxxx)
                HeaderField f = readLiteralField(block, cursor, end, 4);
                if (f == null) break;
                out.add(f);
            }
        }
        return out;
    }

    private HeaderField readLiteralField(byte[] block, int[] cursor, int end, int prefixBits) {
        int nameIndex = readInteger(block, cursor, end, prefixBits);
        if (nameIndex < 0) return null;
        String name;
        if (nameIndex > 0) {
            HeaderField ref = getEntry(nameIndex);
            name = ref != null ? ref.name : "";
        } else {
            name = readString(block, cursor, end);
            if (name == null) return null;
        }
        String value = readString(block, cursor, end);
        if (value == null) return null;
        return new HeaderField(name, value);
    }

    private HeaderField getEntry(int index) {
        if (index <= 0) return null;
        if (index < STATIC_TABLE.length) {
            return STATIC_TABLE[index];
        }
        int dynIdx = index - STATIC_TABLE.length;
        if (dynIdx < 0 || dynIdx >= dynamicTable.size()) {
            return null;
        }
        int i = 0;
        for (HeaderField f : dynamicTable) {
            if (i == dynIdx) return f;
            i++;
        }
        return null;
    }

    private void insertDynamic(HeaderField field) {
        int entrySize = field.entrySize();
        if (entrySize > maxDynamicTableBytes) {
            dynamicTable.clear();
            currentDynamicTableBytes = 0;
            return;
        }
        while (!dynamicTable.isEmpty() && currentDynamicTableBytes + entrySize > maxDynamicTableBytes) {
            HeaderField evicted = dynamicTable.removeLast();
            currentDynamicTableBytes -= evicted.entrySize();
        }
        dynamicTable.addFirst(field);
        currentDynamicTableBytes += entrySize;
    }

    private void evictToFit() {
        while (!dynamicTable.isEmpty() && currentDynamicTableBytes > maxDynamicTableBytes) {
            HeaderField evicted = dynamicTable.removeLast();
            currentDynamicTableBytes -= evicted.entrySize();
        }
    }

    private static int readInteger(byte[] data, int[] cursor, int end, int prefixBits) {
        if (cursor[0] >= end) return -1;
        int mask = (1 << prefixBits) - 1;
        int value = data[cursor[0]++] & mask;
        if (value < mask) {
            return value;
        }
        int shift = 0;
        while (cursor[0] < end && shift <= 28) {
            int b = data[cursor[0]++] & 0xFF;
            value += (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return value;
            }
            shift += 7;
        }
        return -1;
    }

    private static String readString(byte[] data, int[] cursor, int end) {
        if (cursor[0] >= end) return null;
        boolean huffman = (data[cursor[0]] & 0x80) != 0;
        int strLen = readInteger(data, cursor, end, 7);
        if (strLen < 0 || cursor[0] + strLen > end) {
            return null;
        }
        int start = cursor[0];
        cursor[0] += strLen;
        if (strLen == 0) {
            return "";
        }
        if (!huffman) {
            int bounded = Math.min(strLen, MAX_DECODED_STRING_BYTES);
            return new String(data, start, bounded, StandardCharsets.UTF_8);
        }
        return decodeHuffman(data, start, strLen);
    }

    public static String decodeHuffman(byte[] data, int off, int len) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(len * 2, MAX_DECODED_STRING_BYTES));
        HuffmanNode cur = HUFFMAN_ROOT;
        int end = off + len;
        for (int i = off; i < end && out.size() < MAX_DECODED_STRING_BYTES; i++) {
            int b = data[i] & 0xFF;
            for (int bit = 7; bit >= 0; bit--) {
                cur = (((b >>> bit) & 1) == 0) ? cur.zero : cur.one;
                if (cur == null) {
                    return new String(out.toByteArray(), StandardCharsets.UTF_8);
                }
                if (cur.symbol >= 0) {
                    out.write(cur.symbol);
                    if (out.size() >= MAX_DECODED_STRING_BYTES) {
                        break;
                    }
                    cur = HUFFMAN_ROOT;
                }
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /**
     * Huffman-encodes an ASCII/UTF-8 byte sequence using RFC 7541 Appendix B codes (useful for
     * tests and verification).
     */
    public static byte[] encodeHuffman(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length);
        long acc = 0L;
        int nbits = 0;
        for (byte b : raw) {
            int sym = b & 0xFF;
            int code = HUFFMAN_CODES[sym];
            int len = HUFFMAN_LENGTHS[sym];
            acc = (acc << len) | (code & 0xFFFFFFFFL);
            nbits += len;
            while (nbits >= 8) {
                nbits -= 8;
                out.write((int) ((acc >>> nbits) & 0xFFL));
            }
        }
        if (nbits > 0) {
            int padBits = 8 - nbits;
            int last = (int) (((acc << padBits) | ((1L << padBits) - 1L)) & 0xFFL);
            out.write(last);
        }
        return out.toByteArray();
    }
}
