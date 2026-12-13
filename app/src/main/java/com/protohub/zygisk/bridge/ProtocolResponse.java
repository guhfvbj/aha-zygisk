package com.protohub.zygisk.bridge;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Structured result returned by {@link HostProtocolExecutor}.
 */
public final class ProtocolResponse {

    public final boolean success;
    public final int statusCode;
    public final String retCode;
    public final String retMessage;
    public final Map<String, String> headers;
    public final String body;
    public final long durationMs;
    public final String error;
    public final String executedBy;

    private ProtocolResponse(Builder b) {
        this.success = b.success;
        this.statusCode = b.statusCode;
        this.retCode = b.retCode != null ? b.retCode : "";
        this.retMessage = b.retMessage != null ? b.retMessage : "";
        this.headers = b.headers.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(b.headers));
        this.body = b.body != null ? b.body : "";
        this.durationMs = b.durationMs;
        this.error = b.error != null ? b.error : "";
        this.executedBy = b.executedBy != null ? b.executedBy : "";
    }

    public static Builder builder() {
        return new Builder();
    }

    public static ProtocolResponse failure(String executedBy, String error, long durationMs) {
        return builder()
                .success(false)
                .executedBy(executedBy)
                .error(error)
                .durationMs(durationMs)
                .build();
    }

    public static final class Builder {
        private boolean success = false;
        private int statusCode = 0;
        private String retCode = "";
        private String retMessage = "";
        private final Map<String, String> headers = new LinkedHashMap<>();
        private String body = "";
        private long durationMs = 0L;
        private String error = "";
        private String executedBy = "";

        public Builder success(boolean v) { this.success = v; return this; }
        public Builder statusCode(int v) { this.statusCode = v; return this; }
        public Builder retCode(String v) { this.retCode = v; return this; }
        public Builder retMessage(String v) { this.retMessage = v; return this; }
        public Builder headers(Map<String, String> map) {
            if (map != null) this.headers.putAll(map);
            return this;
        }
        public Builder header(String k, String v) {
            if (k != null && !k.isEmpty() && v != null) this.headers.put(k, v);
            return this;
        }
        public Builder body(String v) { this.body = v; return this; }
        public Builder durationMs(long v) { this.durationMs = v; return this; }
        public Builder error(String v) { this.error = v; return this; }
        public Builder executedBy(String v) { this.executedBy = v; return this; }

        public ProtocolResponse build() {
            return new ProtocolResponse(this);
        }
    }
}
