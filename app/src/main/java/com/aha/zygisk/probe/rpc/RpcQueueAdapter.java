package com.aha.zygisk.probe.rpc;

import com.aha.zygisk.bridge.ProtocolRequest;
import com.aha.zygisk.bridge.ProtocolResponse;
import com.aha.zygisk.runtime.AppRuntimeContext;
import com.aha.zygisk.runtime.ObjectGraphScanner;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Collections;
import java.util.List;

/**
 * Pure-Java SPI for observing and safely executing read-only application-layer RPC queues
 * (request-object enqueue -> native private protocol -> listener callback architectures such as
 * WeChat {@code NetSceneQueue}, QQ MSF, or custom enterprise RPC engines).
 */
public interface RpcQueueAdapter {

    /**
     * Stable identifier for this RPC adapter (e.g. {@code "wechat-netscene"}).
     */
    String adapterId();

    /**
     * Stack identifier written into {@code CaptureRecord.stack} (e.g. {@code "wechat-netscene"}).
     */
    String stackName();

    /**
     * Fast O(1) environment check returning {@code true} only when this RPC stack is present in
     * the host process, avoiding unnecessary object graph scans on unrelated apps.
     */
    boolean isEnvironmentPresent(AppRuntimeContext context);

    /**
     * Optional static/singleton discovery roots specific to this RPC engine.
     */
    default List<ObjectGraphScanner.NamedRoot> collectExtraRoots(AppRuntimeContext context) {
        return Collections.emptyList();
    }

    /**
     * Returns {@code true} if {@code candidate} is an attachable RPC queue instance.
     */
    boolean matchesQueue(Object candidate);

    /**
     * Attaches a strictly read-only, pure-Java observer to {@code queue}. Must be idempotent
     * and fail-open.
     */
    boolean attachObserver(Object queue, AppRuntimeContext context, RpcEventReporter reporter);

    /**
     * Safety guardrail classifier returning {@code true} for state-mutating, sync-critical, or
     * account-sensitive RPC operations that must be blocked from bridge execution unless
     * {@link ProtocolRequest#allowUnsafeRpc} is explicitly enabled.
     */
    boolean isUnsafeOperation(String uri, int sceneType);

    /**
     * Executes a read-only RPC request through {@code queue}, honoring the safety guardrail.
     */
    ProtocolResponse executeReadOnlyRpc(
            Object queue,
            ProtocolRequest request,
            AppRuntimeContext context
    );

    /**
     * Returns the number of cached CGI blueprints observed by this adapter.
     */
    default int getBlueprintCount() {
        return 0;
    }

    /**
     * Returns a read-only JSON array describing observed CGI blueprints for diagnostics.
     */
    default JSONArray exportRpcCatalog() {
        return new JSONArray();
    }

    /**
     * Returns a read-only JSON schema object describing inferred semantic request fields for a
     * non-unsafe observed CGI, or {@code null} if unknown.
     */
    default JSONObject describeRpcSchema(String uri, int sceneType) {
        return null;
    }

    /**
     * Callback sink for completed RPC exchanges.
     */
    @FunctionalInterface
    interface RpcEventReporter {
        void onRpcCompleted(RpcExchangeEvent event);
    }

    /**
     * Immutable completed RPC exchange metadata and reflectively serialized payloads.
     */
    final class RpcExchangeEvent {
        public final long timestampMs;
        public final String stack;
        public final int sceneType;
        public final String uri;
        public final String sceneClass;
        public final String reqProtoClass;
        public final String respProtoClass;
        public final int errType;
        public final int errCode;
        public final String errMsg;
        public final String requestJson;
        public final String responseJson;
        public final long durationMs;

        private RpcExchangeEvent(Builder b) {
            this.timestampMs = b.timestampMs > 0L ? b.timestampMs : System.currentTimeMillis();
            this.stack = b.stack != null ? b.stack : "";
            this.sceneType = b.sceneType;
            this.uri = b.uri != null ? b.uri : "";
            this.sceneClass = b.sceneClass != null ? b.sceneClass : "";
            this.reqProtoClass = b.reqProtoClass != null ? b.reqProtoClass : "";
            this.respProtoClass = b.respProtoClass != null ? b.respProtoClass : "";
            this.errType = b.errType;
            this.errCode = b.errCode;
            this.errMsg = b.errMsg != null ? b.errMsg : "";
            this.requestJson = b.requestJson != null ? b.requestJson : "";
            this.responseJson = b.responseJson != null ? b.responseJson : "";
            this.durationMs = Math.max(0L, b.durationMs);
        }

        public static Builder builder() {
            return new Builder();
        }

        public static final class Builder {
            private long timestampMs = 0L;
            private String stack = "";
            private int sceneType = 0;
            private String uri = "";
            private String sceneClass = "";
            private String reqProtoClass = "";
            private String respProtoClass = "";
            private int errType = 0;
            private int errCode = 0;
            private String errMsg = "";
            private String requestJson = "";
            private String responseJson = "";
            private long durationMs = 0L;

            public Builder timestampMs(long v) { this.timestampMs = v; return this; }
            public Builder stack(String v) { this.stack = v; return this; }
            public Builder sceneType(int v) { this.sceneType = v; return this; }
            public Builder uri(String v) { this.uri = v; return this; }
            public Builder sceneClass(String v) { this.sceneClass = v; return this; }
            public Builder reqProtoClass(String v) { this.reqProtoClass = v; return this; }
            public Builder respProtoClass(String v) { this.respProtoClass = v; return this; }
            public Builder errType(int v) { this.errType = v; return this; }
            public Builder errCode(int v) { this.errCode = v; return this; }
            public Builder errMsg(String v) { this.errMsg = v; return this; }
            public Builder requestJson(String v) { this.requestJson = v; return this; }
            public Builder responseJson(String v) { this.responseJson = v; return this; }
            public Builder durationMs(long v) { this.durationMs = v; return this; }

            public RpcExchangeEvent build() {
                return new RpcExchangeEvent(this);
            }
        }
    }
}
