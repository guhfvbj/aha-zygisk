package com.aha.zygisk.capture;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

/**
 * Lightweight URL/endpoint normalization, query parsing, and structural JSON fingerprinting.
 *
 * <p>Avoids regex backtracking and external JSON parsers so fingerprinting stays bounded and
 * deterministic on both Android ART and offline JVM tests.
 */
public final class EndpointNormalizer {

    private static final long FNV_OFFSET_BASIS = 0xcbf29ce484222325L;
    private static final long FNV_PRIME = 0x100000001b3L;
    private static final int MAX_JSON_FINGERPRINT_DEPTH = 6;
    private static final int MAX_JSON_FINGERPRINT_TOKENS = 256;

    public static final class ParsedUrl {
        public final String host;
        public final String path;
        public final String rawQuery;
        public final Map<String, List<String>> queryParams;

        public ParsedUrl(String host, String path, String rawQuery, Map<String, List<String>> queryParams) {
            this.host = host;
            this.path = path;
            this.rawQuery = rawQuery;
            this.queryParams = queryParams;
        }
    }

    private EndpointNormalizer() {}

    public static ParsedUrl parseUrl(String url) {
        if (url == null || url.isEmpty()) {
            return new ParsedUrl("", "/", "", Collections.emptyMap());
        }
        String trimmed = url.trim();
        int hash = trimmed.indexOf('#');
        if (hash >= 0) {
            trimmed = trimmed.substring(0, hash);
        }
        String rawQuery = "";
        int q = trimmed.indexOf('?');
        String base = trimmed;
        if (q >= 0) {
            rawQuery = trimmed.substring(q + 1);
            base = trimmed.substring(0, q);
        }

        String host = "";
        String path = "/";
        int schemeIdx = base.indexOf("://");
        if (schemeIdx >= 0) {
            int hostStart = schemeIdx + 3;
            int slash = base.indexOf('/', hostStart);
            String authority = slash >= 0 ? base.substring(hostStart, slash) : base.substring(hostStart);
            int at = authority.lastIndexOf('@');
            if (at >= 0) {
                authority = authority.substring(at + 1);
            }
            int colon = authority.indexOf(':');
            host = (colon >= 0 ? authority.substring(0, colon) : authority).toLowerCase(Locale.US);
            path = slash >= 0 ? base.substring(slash) : "/";
        } else if (base.startsWith("/")) {
            path = base;
        } else {
            path = "/" + base;
        }

        return new ParsedUrl(host, path, rawQuery, parseQueryString(rawQuery));
    }

    public static Map<String, List<String>> parseQueryString(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        int start = 0;
        int len = rawQuery.length();
        while (start <= len) {
            int amp = rawQuery.indexOf('&', start);
            int end = amp >= 0 ? amp : len;
            if (end > start) {
                String pair = rawQuery.substring(start, end);
                int eq = pair.indexOf('=');
                String rawKey = eq >= 0 ? pair.substring(0, eq) : pair;
                String rawVal = eq >= 0 ? pair.substring(eq + 1) : "";
                String key = decodeUrlComponent(rawKey);
                String val = decodeUrlComponent(rawVal);
                if (!key.isEmpty()) {
                    List<String> list = out.get(key);
                    if (list == null) {
                        list = new ArrayList<>(2);
                        out.put(key, list);
                    }
                    list.add(val);
                }
            }
            if (amp < 0) break;
            start = amp + 1;
        }
        return out;
    }

    private static String decodeUrlComponent(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        try {
            return URLDecoder.decode(raw, StandardCharsets.UTF_8.name());
        } catch (Throwable ignored) {
            return raw;
        }
    }

    /**
     * Replaces dynamic numeric IDs, UUIDs, and long hex/opaque tokens in a path with stable
     * template placeholders ({@code {id}}, {@code {uuid}}, {@code {token}}).
     */
    public static String normalizePath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return "/";
        }
        String path = rawPath.startsWith("/") ? rawPath : "/" + rawPath;
        StringBuilder out = new StringBuilder(path.length());
        int i = 0;
        int len = path.length();
        while (i < len) {
            if (path.charAt(i) == '/') {
                out.append('/');
                i++;
                continue;
            }
            int segStart = i;
            while (i < len && path.charAt(i) != '/') {
                i++;
            }
            String seg = path.substring(segStart, i);
            out.append(normalizeSegment(seg));
        }
        return out.toString();
    }

    private static String normalizeSegment(String seg) {
        if (seg.isEmpty()) {
            return seg;
        }
        if (isAllDigits(seg)) {
            return "{id}";
        }
        if (isUuid(seg)) {
            return "{uuid}";
        }
        if (isOpaqueToken(seg)) {
            return "{token}";
        }
        return seg;
    }

    private static boolean isAllDigits(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static boolean isUuid(String s) {
        if (s.length() != 36) return false;
        for (int i = 0; i < 36; i++) {
            char c = s.charAt(i);
            if (i == 8 || i == 13 || i == 18 || i == 23) {
                if (c != '-') return false;
            } else if (!isHex(c)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isOpaqueToken(String s) {
        int len = s.length();
        if (len < 16) return false;
        int digits = 0;
        int letters = 0;
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                digits++;
            } else if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                letters++;
            } else if (c == '-' || c == '_') {
                // allowed token separators
            } else {
                return false;
            }
        }
        // Require digits (prevents collapsing long English words like "recommendations_list")
        return digits >= 4 && (digits + letters) >= 12;
    }

    private static boolean isHex(char c) {
        return (c >= '0' && c <= '9')
                || (c >= 'a' && c <= 'f')
                || (c >= 'A' && c <= 'F');
    }

    public static String buildEndpointKey(String method, String host, String normalizedPath) {
        String m = (method != null && !method.isEmpty()) ? method.toUpperCase(Locale.US) : "UNKNOWN";
        String h = host != null ? host.toLowerCase(Locale.US) : "";
        String p = (normalizedPath != null && !normalizedPath.isEmpty()) ? normalizedPath : "/";
        return m + " " + h + p;
    }

    public static String sortedParamKeysSignature(Map<String, List<String>> queryParams) {
        if (queryParams == null || queryParams.isEmpty()) {
            return "";
        }
        TreeSet<String> sorted = new TreeSet<>(queryParams.keySet());
        StringBuilder sb = new StringBuilder();
        for (String k : sorted) {
            if (sb.length() > 0) sb.append(',');
            sb.append(k);
        }
        return sb.toString();
    }

    public static String fnv1a64Hex(String input) {
        long h = FNV_OFFSET_BASIS;
        if (input != null) {
            for (int i = 0; i < input.length(); i++) {
                h ^= (input.charAt(i) & 0xff);
                h *= FNV_PRIME;
            }
        }
        return String.format(Locale.US, "%016x", h);
    }

    /**
     * Computes a compact structural fingerprint for a response payload.
     *
     * <p>For JSON bodies, ignores concrete scalar values and hashes only object key sets and
     * value types (bounded depth and token budget) so structurally identical responses yield
     * the same fingerprint while schema additions/changes produce distinct fingerprints.
     */
    public static String computeStructureFingerprint(String body, String contentType) {
        if (body == null) {
            return "empty";
        }
        String trimmed = body.trim();
        if (trimmed.isEmpty()) {
            return "empty";
        }
        if (trimmed.startsWith("base64:")) {
            int sampleLen = Math.min(trimmed.length(), 256);
            return "binary:" + fnv1a64Hex(trimmed.substring(0, sampleLen));
        }
        char first = trimmed.charAt(0);
        if (first == '{' || first == '[') {
            JsonShapeWalker walker = new JsonShapeWalker(trimmed);
            StringBuilder shape = new StringBuilder(128);
            if (walker.walkValue(shape, 0)) {
                return "json:" + fnv1a64Hex(shape.toString());
            }
        }
        String ct = contentType != null ? contentType.toLowerCase(Locale.US) : "";
        if (ct.contains("xml") || first == '<') {
            return "xml";
        }
        if (ct.contains("text/")) {
            return "text";
        }
        return "raw";
    }

    private static final class JsonShapeWalker {
        private final String s;
        private final int len;
        private int pos = 0;
        private int tokens = 0;

        JsonShapeWalker(String s) {
            this.s = s;
            this.len = s.length();
        }

        boolean walkValue(StringBuilder out, int depth) {
            skipWs();
            if (pos >= len || tokens >= MAX_JSON_FINGERPRINT_TOKENS) {
                return false;
            }
            tokens++;
            char c = s.charAt(pos);
            if (c == '{') {
                return walkObject(out, depth);
            }
            if (c == '[') {
                return walkArray(out, depth);
            }
            if (c == '"') {
                skipString();
                out.append('S');
                return true;
            }
            if (c == 't' || c == 'f') {
                skipLiteral();
                out.append('B');
                return true;
            }
            if (c == 'n') {
                skipLiteral();
                out.append('N');
                return true;
            }
            if (c == '-' || (c >= '0' && c <= '9')) {
                skipNumber();
                out.append('#');
                return true;
            }
            return false;
        }

        private boolean walkObject(StringBuilder out, int depth) {
            pos++; // '{'
            out.append('{');
            if (depth >= MAX_JSON_FINGERPRINT_DEPTH) {
                skipBalanced('{', '}');
                out.append("..}");
                return true;
            }
            Map<String, String> fieldShapes = new LinkedHashMap<>();
            skipWs();
            if (pos < len && s.charAt(pos) == '}') {
                pos++;
                out.append('}');
                return true;
            }
            while (pos < len && tokens < MAX_JSON_FINGERPRINT_TOKENS) {
                skipWs();
                if (pos >= len || s.charAt(pos) != '"') break;
                String key = readString();
                skipWs();
                if (pos >= len || s.charAt(pos) != ':') break;
                pos++; // ':'
                StringBuilder valShape = new StringBuilder(32);
                if (!walkValue(valShape, depth + 1)) break;
                fieldShapes.put(key, valShape.toString());
                skipWs();
                if (pos < len && s.charAt(pos) == ',') {
                    pos++;
                    continue;
                }
                if (pos < len && s.charAt(pos) == '}') {
                    pos++;
                    break;
                }
                break;
            }
            TreeSet<String> sortedKeys = new TreeSet<>(fieldShapes.keySet());
            boolean first = true;
            for (String k : sortedKeys) {
                if (!first) out.append(',');
                first = false;
                out.append(k).append(':').append(fieldShapes.get(k));
            }
            out.append('}');
            return true;
        }

        private boolean walkArray(StringBuilder out, int depth) {
            pos++; // '['
            out.append('[');
            if (depth >= MAX_JSON_FINGERPRINT_DEPTH) {
                skipBalanced('[', ']');
                out.append("..]");
                return true;
            }
            skipWs();
            if (pos < len && s.charAt(pos) == ']') {
                pos++;
                out.append(']');
                return true;
            }
            // Capture distinct element shapes across the first few elements (bounded to 4)
            TreeSet<String> elemShapes = new TreeSet<>();
            int inspected = 0;
            while (pos < len && tokens < MAX_JSON_FINGERPRINT_TOKENS) {
                if (inspected < 4) {
                    StringBuilder itemShape = new StringBuilder(32);
                    if (!walkValue(itemShape, depth + 1)) break;
                    elemShapes.add(itemShape.toString());
                    inspected++;
                } else {
                    skipBalanced('[', ']');
                    break;
                }
                skipWs();
                if (pos < len && s.charAt(pos) == ',') {
                    pos++;
                    continue;
                }
                if (pos < len && s.charAt(pos) == ']') {
                    pos++;
                    break;
                }
                break;
            }
            boolean first = true;
            for (String es : elemShapes) {
                if (!first) out.append('|');
                first = false;
                out.append(es);
            }
            out.append(']');
            return true;
        }

        private void skipBalanced(char open, char close) {
            int level = 1;
            while (pos < len && level > 0) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    pos--;
                    skipString();
                } else if (c == open) {
                    level++;
                } else if (c == close) {
                    level--;
                }
            }
        }

        private String readString() {
            pos++; // opening '"'
            StringBuilder sb = new StringBuilder();
            while (pos < len) {
                char c = s.charAt(pos++);
                if (c == '\\' && pos < len) {
                    sb.append(s.charAt(pos++));
                } else if (c == '"') {
                    break;
                } else if (sb.length() < 64) {
                    sb.append(c);
                }
            }
            return sb.toString();
        }

        private void skipString() {
            pos++; // opening '"'
            while (pos < len) {
                char c = s.charAt(pos++);
                if (c == '\\' && pos < len) {
                    pos++;
                } else if (c == '"') {
                    break;
                }
            }
        }

        private void skipNumber() {
            while (pos < len) {
                char c = s.charAt(pos);
                if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        private void skipLiteral() {
            while (pos < len) {
                char c = s.charAt(pos);
                if (c >= 'a' && c <= 'z') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        private void skipWs() {
            while (pos < len) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }
    }
}
