package com.aha.zygisk.probe.jsbridge;

import com.aha.zygisk.runtime.AppRuntimeContext;
import com.aha.zygisk.runtime.ObjectGraphScanner;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java SPI for observing application-layer JS-Bridge / MiniApp container network traffic
 * before requests enter native TLS stacks (such as Cronet or BoringSSL).
 *
 * <p>Implementations discover container-specific request dispatchers, JsApi maps, or network
 * task managers through structural reflection and attach JDK dynamic {@link java.lang.reflect.Proxy}
 * or delegating container observers strictly fail-open without any ART method hooking.
 */
public interface JsBridgeAdapter {

    /**
     * Stable identifier for this container adapter (e.g. {@code "wechat-appbrand"}).
     */
    String adapterId();

    /**
     * Stack name emitted on captured records (e.g. {@code "appbrand-jsapi"}).
     */
    String stackName();

    /**
     * Fast O(1) environment check returning {@code true} only when the host process appears to
     * run this container runtime, guaranteeing zero scanning overhead for unrelated apps.
     */
    boolean isEnvironmentPresent(AppRuntimeContext context);

    /**
     * Optional extra static/singleton roots specific to this container runtime.
     */
    default List<ObjectGraphScanner.NamedRoot> collectExtraRoots(AppRuntimeContext context) {
        return Collections.emptyList();
    }

    /**
     * Returns {@code true} if {@code candidate} is an attachable container component, JsApi map
     * owner, or request manager recognized by this adapter.
     */
    boolean matchesTarget(Object candidate);

    /**
     * Attaches a pure-Java read-only observer to {@code target}. Must be idempotent and
     * strictly fail-open.
     *
     * @return {@code true} if newly attached, {@code false} if already attached or incompatible.
     */
    boolean attachTarget(Object target, AppRuntimeContext context, EventReporter reporter);

    /**
     * Optional live diagnostics fragment appended to {@code GenericJsBridgeProbe}'s summary
     * (e.g. {@code "jsRuntimeAttached=1/jsCaptured=4"}). Empty string when not applicable.
     */
    default String getDiagnosticsSuffix() {
        return "";
    }

    /**
     * Callback sink through which adapters publish observed sub-apps and HTTP exchanges.
     */
    interface EventReporter {
        void onSubAppObserved(String subAppId, String subAppName);

        void onExchange(ExchangeEvent event);
    }

    /**
     * Immutable plaintext HTTP exchange captured at a container JS-Bridge boundary.
     */
    final class ExchangeEvent {
        public final long timestampMs;
        public final String stack;
        public final String subAppId;
        public final String subAppName;
        public final String method;
        public final String url;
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

        private ExchangeEvent(Builder b) {
            this.timestampMs = b.timestampMs > 0L ? b.timestampMs : System.currentTimeMillis();
            this.stack = b.stack != null ? b.stack : "";
            this.subAppId = b.subAppId != null ? b.subAppId : "";
            this.subAppName = b.subAppName != null ? b.subAppName : "";
            this.method = b.method != null && !b.method.isEmpty() ? b.method : "GET";
            this.url = b.url != null ? b.url : "";
            this.requestHeaders = b.requestHeaders.isEmpty()
                    ? Collections.emptyMap()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(b.requestHeaders));
            this.requestContentType = b.requestContentType != null ? b.requestContentType : "";
            this.requestBody = b.requestBody != null ? b.requestBody : "";
            this.requestBodyTruncated = b.requestBodyTruncated;
            this.statusCode = b.statusCode;
            this.responseHeaders = b.responseHeaders.isEmpty()
                    ? Collections.emptyMap()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(b.responseHeaders));
            this.responseContentType = b.responseContentType != null ? b.responseContentType : "";
            this.responseBody = b.responseBody != null ? b.responseBody : "";
            this.responseBodyTruncated = b.responseBodyTruncated;
            this.durationMs = Math.max(0L, b.durationMs);
            this.error = b.error != null ? b.error : "";
        }

        public static Builder builder() {
            return new Builder();
        }

        public static final class Builder {
            private long timestampMs = 0L;
            private String stack = "";
            private String subAppId = "";
            private String subAppName = "";
            private String method = "GET";
            private String url = "";
            private final Map<String, String> requestHeaders = new LinkedHashMap<>();
            private String requestContentType = "";
            private String requestBody = "";
            private boolean requestBodyTruncated = false;
            private int statusCode = 0;
            private final Map<String, String> responseHeaders = new LinkedHashMap<>();
            private String responseContentType = "";
            private String responseBody = "";
            private boolean responseBodyTruncated = false;
            private long durationMs = 0L;
            private String error = "";

            public Builder timestampMs(long v) { this.timestampMs = v; return this; }
            public Builder stack(String v) { this.stack = v; return this; }
            public Builder subAppId(String v) { this.subAppId = v; return this; }
            public Builder subAppName(String v) { this.subAppName = v; return this; }
            public Builder method(String v) { this.method = v; return this; }
            public Builder url(String v) { this.url = v; return this; }
            public Builder requestHeaders(Map<String, String> v) {
                if (v != null) this.requestHeaders.putAll(v);
                return this;
            }
            public Builder requestHeader(String k, String v) {
                if (k != null && !k.isEmpty() && v != null) this.requestHeaders.put(k, v);
                return this;
            }
            public Builder requestContentType(String v) { this.requestContentType = v; return this; }
            public Builder requestBody(String v) { this.requestBody = v; return this; }
            public Builder requestBodyTruncated(boolean v) { this.requestBodyTruncated = v; return this; }
            public Builder statusCode(int v) { this.statusCode = v; return this; }
            public Builder responseHeaders(Map<String, String> v) {
                if (v != null) this.responseHeaders.putAll(v);
                return this;
            }
            public Builder responseHeader(String k, String v) {
                if (k != null && !k.isEmpty() && v != null) this.responseHeaders.put(k, v);
                return this;
            }
            public Builder responseContentType(String v) { this.responseContentType = v; return this; }
            public Builder responseBody(String v) { this.responseBody = v; return this; }
            public Builder responseBodyTruncated(boolean v) { this.responseBodyTruncated = v; return this; }
            public Builder durationMs(long v) { this.durationMs = v; return this; }
            public Builder error(String v) { this.error = v; return this; }

            public ExchangeEvent build() {
                return new ExchangeEvent(this);
            }
        }
    }
}
