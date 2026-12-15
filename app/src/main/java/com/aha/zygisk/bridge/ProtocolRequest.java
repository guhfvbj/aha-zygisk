package com.aha.zygisk.bridge;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Declarative protocol invocation request dispatched into the host lightweight execution bridge.
 *
 * <p>Supports standard HTTP (OkHttp) requests via {@code url}/{@code method} as well as
 * RPC-style stacks (such as MTOP) via {@code apiName}/{@code apiVersion}/{@code body}.
 */
public final class ProtocolRequest {

    public final HostClientRegistry.ClientType preferredClient;
    public final String clientTag;
    public final String method;
    public final String url;
    public final String apiName;
    public final String apiVersion;
    public final Map<String, String> headers;
    public final Map<String, String> queryParams;
    public final String contentType;
    public final String body;
    public final boolean needEcode;
    public final boolean needSession;
    public final boolean allowUnsafeRpc;
    public final int timeoutMs;

    private ProtocolRequest(Builder b) {
        this.preferredClient = b.preferredClient;
        this.clientTag = b.clientTag != null ? b.clientTag : "";
        this.method = b.method != null ? b.method : "GET";
        this.url = b.url != null ? b.url : "";
        this.apiName = b.apiName != null ? b.apiName : "";
        this.apiVersion = b.apiVersion != null ? b.apiVersion : "1.0";
        this.headers = b.headers.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(b.headers));
        this.queryParams = b.queryParams.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(b.queryParams));
        this.contentType = b.contentType != null ? b.contentType : "application/json; charset=utf-8";
        this.body = b.body != null ? b.body : "";
        this.needEcode = b.needEcode;
        this.needSession = b.needSession;
        this.allowUnsafeRpc = b.allowUnsafeRpc;
        this.timeoutMs = b.timeoutMs > 0 ? b.timeoutMs : 15000;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private HostClientRegistry.ClientType preferredClient = HostClientRegistry.ClientType.OKHTTP;
        private String clientTag = "";
        private String method = "GET";
        private String url = "";
        private String apiName = "";
        private String apiVersion = "1.0";
        private final Map<String, String> headers = new LinkedHashMap<>();
        private final Map<String, String> queryParams = new LinkedHashMap<>();
        private String contentType = "application/json; charset=utf-8";
        private String body = "";
        private boolean needEcode = false;
        private boolean needSession = false;
        private boolean allowUnsafeRpc = false;
        private int timeoutMs = 15000;

        public Builder preferredClient(HostClientRegistry.ClientType v) {
            if (v != null) this.preferredClient = v;
            return this;
        }
        public Builder clientTag(String v) { this.clientTag = v; return this; }
        public Builder method(String v) { this.method = v; return this; }
        public Builder url(String v) { this.url = v; return this; }
        public Builder apiName(String v) { this.apiName = v; return this; }
        public Builder apiVersion(String v) { this.apiVersion = v; return this; }
        public Builder header(String k, String v) {
            if (k != null && !k.isEmpty() && v != null) this.headers.put(k, v);
            return this;
        }
        public Builder headers(Map<String, String> map) {
            if (map != null) this.headers.putAll(map);
            return this;
        }
        public Builder queryParam(String k, String v) {
            if (k != null && !k.isEmpty() && v != null) this.queryParams.put(k, v);
            return this;
        }
        public Builder queryParams(Map<String, String> map) {
            if (map != null) this.queryParams.putAll(map);
            return this;
        }
        public Builder contentType(String v) { this.contentType = v; return this; }
        public Builder body(String v) { this.body = v; return this; }
        public Builder needEcode(boolean v) { this.needEcode = v; return this; }
        public Builder needSession(boolean v) { this.needSession = v; return this; }
        public Builder allowUnsafeRpc(boolean v) { this.allowUnsafeRpc = v; return this; }
        public Builder timeoutMs(int v) { this.timeoutMs = v; return this; }

        public ProtocolRequest build() {
            return new ProtocolRequest(this);
        }
    }
}
