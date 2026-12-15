package com.aha.zygisk.capture;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable representation of a captured network request/response exchange.
 *
 * <p>Initial demo builds preserve raw headers, query parameters, request body, and response body
 * without redaction so downstream offline distillation can analyze full protocol semantics.
 */
public final class CaptureRecord {

    public final long timestampMs;
    public final String processName;
    public final String packageName;
    public final String subAppId;
    public final String subAppName;
    public final String stack;
    public final String method;
    public final String url;
    public final String host;
    public final String path;
    public final String normalizedPath;
    public final String endpointKey;
    public final Map<String, List<String>> queryParams;
    public final Map<String, String> requestHeaders;
    public final String requestContentType;
    public final String requestBody;
    public final boolean requestBodyTruncated;
    public final int statusCode;
    public final Map<String, String> responseHeaders;
    public final String responseContentType;
    public final String responseBody;
    public final boolean responseBodyTruncated;
    public final long durationMs;
    public final String error;
    public final String pageActivity;
    public final long pageOffsetMs;
    public final String schemaFingerprint;
    public final String sampleReason;
    public final int duplicateSuppressedCount;

    private CaptureRecord(Builder b) {
        this.timestampMs = b.timestampMs;
        this.processName = safe(b.processName);
        this.packageName = safe(b.packageName);
        this.subAppId = safe(b.subAppId);
        this.subAppName = safe(b.subAppName);
        this.stack = safe(b.stack);
        this.method = safe(b.method);
        this.url = safe(b.url);
        this.host = safe(b.host);
        this.path = safe(b.path);
        this.normalizedPath = safe(b.normalizedPath);
        this.endpointKey = safe(b.endpointKey);
        this.queryParams = freezeMultiMap(b.queryParams);
        this.requestHeaders = freezeMap(b.requestHeaders);
        this.requestContentType = safe(b.requestContentType);
        this.requestBody = safe(b.requestBody);
        this.requestBodyTruncated = b.requestBodyTruncated;
        this.statusCode = b.statusCode;
        this.responseHeaders = freezeMap(b.responseHeaders);
        this.responseContentType = safe(b.responseContentType);
        this.responseBody = safe(b.responseBody);
        this.responseBodyTruncated = b.responseBodyTruncated;
        this.durationMs = b.durationMs;
        this.error = safe(b.error);
        this.pageActivity = safe(b.pageActivity);
        this.pageOffsetMs = b.pageOffsetMs;
        this.schemaFingerprint = safe(b.schemaFingerprint);
        this.sampleReason = safe(b.sampleReason);
        this.duplicateSuppressedCount = b.duplicateSuppressedCount;
    }

    public static Builder builder() {
        return new Builder();
    }

    public Builder toBuilder() {
        Builder b = new Builder();
        b.timestampMs = this.timestampMs;
        b.processName = this.processName;
        b.packageName = this.packageName;
        b.subAppId = this.subAppId;
        b.subAppName = this.subAppName;
        b.stack = this.stack;
        b.method = this.method;
        b.url = this.url;
        b.host = this.host;
        b.path = this.path;
        b.normalizedPath = this.normalizedPath;
        b.endpointKey = this.endpointKey;
        b.queryParams = copyMultiMap(this.queryParams);
        b.requestHeaders = new LinkedHashMap<>(this.requestHeaders);
        b.requestContentType = this.requestContentType;
        b.requestBody = this.requestBody;
        b.requestBodyTruncated = this.requestBodyTruncated;
        b.statusCode = this.statusCode;
        b.responseHeaders = new LinkedHashMap<>(this.responseHeaders);
        b.responseContentType = this.responseContentType;
        b.responseBody = this.responseBody;
        b.responseBodyTruncated = this.responseBodyTruncated;
        b.durationMs = this.durationMs;
        b.error = this.error;
        b.pageActivity = this.pageActivity;
        b.pageOffsetMs = this.pageOffsetMs;
        b.schemaFingerprint = this.schemaFingerprint;
        b.sampleReason = this.sampleReason;
        b.duplicateSuppressedCount = this.duplicateSuppressedCount;
        return b;
    }

    /**
     * Serializes this record into a single-line RFC 8259 JSON object suitable for NDJSON (.jsonl).
     */
    public String toJsonLine() {
        StringBuilder sb = new StringBuilder(512 + requestBody.length() + responseBody.length());
        sb.append('{');
        appendNumberField(sb, "timestamp_ms", timestampMs, true);
        appendStringField(sb, "process_name", processName, false);
        appendStringField(sb, "package_name", packageName, false);
        if (!subAppId.isEmpty()) {
            appendStringField(sb, "sub_app_id", subAppId, false);
        }
        if (!subAppName.isEmpty()) {
            appendStringField(sb, "sub_app_name", subAppName, false);
        }
        appendStringField(sb, "stack", stack, false);
        appendStringField(sb, "method", method, false);
        appendStringField(sb, "url", url, false);
        appendStringField(sb, "host", host, false);
        appendStringField(sb, "path", path, false);
        appendStringField(sb, "normalized_path", normalizedPath, false);
        appendStringField(sb, "endpoint_key", endpointKey, false);

        sb.append(",\"query_params\":");
        appendMultiMap(sb, queryParams);

        sb.append(",\"request_headers\":");
        appendStringMap(sb, requestHeaders);

        appendStringField(sb, "request_content_type", requestContentType, false);
        appendStringField(sb, "request_body", requestBody, false);
        appendBooleanField(sb, "request_body_truncated", requestBodyTruncated, false);
        appendNumberField(sb, "status_code", statusCode, false);

        sb.append(",\"response_headers\":");
        appendStringMap(sb, responseHeaders);

        appendStringField(sb, "response_content_type", responseContentType, false);
        appendStringField(sb, "response_body", responseBody, false);
        appendBooleanField(sb, "response_body_truncated", responseBodyTruncated, false);
        appendNumberField(sb, "duration_ms", durationMs, false);
        appendStringField(sb, "error", error, false);
        appendStringField(sb, "page_activity", pageActivity, false);
        appendNumberField(sb, "page_offset_ms", pageOffsetMs, false);
        appendStringField(sb, "schema_fingerprint", schemaFingerprint, false);
        appendStringField(sb, "sample_reason", sampleReason, false);
        appendNumberField(sb, "duplicate_suppressed_count", duplicateSuppressedCount, false);
        sb.append('}');
        return sb.toString();
    }

    private static String safe(String value) {
        return value != null ? value : "";
    }

    private static Map<String, String> freezeMap(Map<String, String> src) {
        if (src == null || src.isEmpty()) {
            return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(src));
    }

    private static Map<String, List<String>> freezeMultiMap(Map<String, List<String>> src) {
        if (src == null || src.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, List<String>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : src.entrySet()) {
            if (e.getKey() == null) continue;
            List<String> vals = e.getValue() != null
                    ? Collections.unmodifiableList(new ArrayList<>(e.getValue()))
                    : Collections.emptyList();
            copy.put(e.getKey(), vals);
        }
        return Collections.unmodifiableMap(copy);
    }

    private static Map<String, List<String>> copyMultiMap(Map<String, List<String>> src) {
        Map<String, List<String>> copy = new LinkedHashMap<>();
        if (src != null) {
            for (Map.Entry<String, List<String>> e : src.entrySet()) {
                copy.put(e.getKey(), new ArrayList<>(e.getValue()));
            }
        }
        return copy;
    }

    private static void appendStringField(StringBuilder sb, String key, String value, boolean first) {
        if (!first) sb.append(',');
        appendJsonString(sb, key);
        sb.append(':');
        appendJsonString(sb, value);
    }

    private static void appendNumberField(StringBuilder sb, String key, long value, boolean first) {
        if (!first) sb.append(',');
        appendJsonString(sb, key);
        sb.append(':').append(value);
    }

    private static void appendBooleanField(StringBuilder sb, String key, boolean value, boolean first) {
        if (!first) sb.append(',');
        appendJsonString(sb, key);
        sb.append(':').append(value ? "true" : "false");
    }

    private static void appendStringMap(StringBuilder sb, Map<String, String> map) {
        sb.append('{');
        boolean first = true;
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (e.getKey() == null) continue;
            if (!first) sb.append(',');
            first = false;
            appendJsonString(sb, e.getKey());
            sb.append(':');
            appendJsonString(sb, e.getValue() != null ? e.getValue() : "");
        }
        sb.append('}');
    }

    private static void appendMultiMap(StringBuilder sb, Map<String, List<String>> map) {
        sb.append('{');
        boolean firstKey = true;
        for (Map.Entry<String, List<String>> e : map.entrySet()) {
            if (e.getKey() == null) continue;
            if (!firstKey) sb.append(',');
            firstKey = false;
            appendJsonString(sb, e.getKey());
            sb.append(":[");
            List<String> vals = e.getValue();
            if (vals != null) {
                for (int i = 0; i < vals.size(); i++) {
                    if (i > 0) sb.append(',');
                    appendJsonString(sb, vals.get(i) != null ? vals.get(i) : "");
                }
            }
            sb.append(']');
        }
        sb.append('}');
    }

    static void appendJsonString(StringBuilder sb, String s) {
        sb.append('"');
        if (s != null) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"': sb.append("\\\""); break;
                    case '\\': sb.append("\\\\"); break;
                    case '\b': sb.append("\\b"); break;
                    case '\f': sb.append("\\f"); break;
                    case '\n': sb.append("\\n"); break;
                    case '\r': sb.append("\\r"); break;
                    case '\t': sb.append("\\t"); break;
                    default:
                        if (c < 0x20 || c == '\u2028' || c == '\u2029') {
                            sb.append(String.format("\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                        break;
                }
            }
        }
        sb.append('"');
    }

    public static final class Builder {
        private long timestampMs = System.currentTimeMillis();
        private String processName = "";
        private String packageName = "";
        private String subAppId = "";
        private String subAppName = "";
        private String stack = "";
        private String method = "";
        private String url = "";
        private String host = "";
        private String path = "";
        private String normalizedPath = "";
        private String endpointKey = "";
        private Map<String, List<String>> queryParams = new LinkedHashMap<>();
        private Map<String, String> requestHeaders = new LinkedHashMap<>();
        private String requestContentType = "";
        private String requestBody = "";
        private boolean requestBodyTruncated = false;
        private int statusCode = 0;
        private Map<String, String> responseHeaders = new LinkedHashMap<>();
        private String responseContentType = "";
        private String responseBody = "";
        private boolean responseBodyTruncated = false;
        private long durationMs = 0L;
        private String error = "";
        private String pageActivity = "";
        private long pageOffsetMs = -1L;
        private String schemaFingerprint = "";
        private String sampleReason = "";
        private int duplicateSuppressedCount = 0;

        public Builder timestampMs(long v) { this.timestampMs = v; return this; }
        public Builder processName(String v) { this.processName = v; return this; }
        public Builder packageName(String v) { this.packageName = v; return this; }
        public Builder subAppId(String v) { this.subAppId = v; return this; }
        public Builder subAppName(String v) { this.subAppName = v; return this; }
        public Builder stack(String v) { this.stack = v; return this; }
        public Builder method(String v) { this.method = v; return this; }
        public Builder url(String v) { this.url = v; return this; }
        public Builder host(String v) { this.host = v; return this; }
        public Builder path(String v) { this.path = v; return this; }
        public Builder normalizedPath(String v) { this.normalizedPath = v; return this; }
        public Builder endpointKey(String v) { this.endpointKey = v; return this; }
        public Builder queryParams(Map<String, List<String>> v) {
            this.queryParams = v != null ? copyMultiMap(v) : new LinkedHashMap<>();
            return this;
        }
        public Builder requestHeaders(Map<String, String> v) {
            this.requestHeaders = v != null ? new LinkedHashMap<>(v) : new LinkedHashMap<>();
            return this;
        }
        public Builder requestContentType(String v) { this.requestContentType = v; return this; }
        public Builder requestBody(String v) { this.requestBody = v; return this; }
        public Builder requestBodyTruncated(boolean v) { this.requestBodyTruncated = v; return this; }
        public Builder statusCode(int v) { this.statusCode = v; return this; }
        public Builder responseHeaders(Map<String, String> v) {
            this.responseHeaders = v != null ? new LinkedHashMap<>(v) : new LinkedHashMap<>();
            return this;
        }
        public Builder responseContentType(String v) { this.responseContentType = v; return this; }
        public Builder responseBody(String v) { this.responseBody = v; return this; }
        public Builder responseBodyTruncated(boolean v) { this.responseBodyTruncated = v; return this; }
        public Builder durationMs(long v) { this.durationMs = v; return this; }
        public Builder error(String v) { this.error = v; return this; }
        public Builder pageActivity(String v) { this.pageActivity = v; return this; }
        public Builder pageOffsetMs(long v) { this.pageOffsetMs = v; return this; }
        public Builder schemaFingerprint(String v) { this.schemaFingerprint = v; return this; }
        public Builder sampleReason(String v) { this.sampleReason = v; return this; }
        public Builder duplicateSuppressedCount(int v) { this.duplicateSuppressedCount = v; return this; }

        public CaptureRecord build() {
            return new CaptureRecord(this);
        }
    }
}
