package com.aha.zygisk.probe;

import com.aha.zygisk.bridge.HostClientRegistry;
import com.aha.zygisk.capture.CapturePipeline;
import com.aha.zygisk.capture.CaptureRecord;
import com.aha.zygisk.probe.rpc.RpcQueueAdapter;
import com.aha.zygisk.probe.rpc.WeChatNetSceneAdapter;
import com.aha.zygisk.runtime.AppRuntimeContext;
import com.aha.zygisk.runtime.ObjectGraphScanner;
import com.aha.zygisk.runtime.RuntimeLogger;
import com.aha.zygisk.runtime.WeakIdentitySet;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Generic pure-Java probe framework for observing application-layer RPC queues via pluggable
 * {@link RpcQueueAdapter} implementations and registering discovered queues as
 * {@link HostClientRegistry.ClientType#RPC_QUEUE}.
 *
 * <p>Performs an O(1) environment presence check per adapter before object graph traversal,
 * ensuring zero scanning overhead on standard HTTP/OkHttp apps.
 */
public final class GenericRpcSceneProbe implements NetworkProbe {

    private static final int MAX_RPC_JSON_CHARS = 256 * 1024;
    private static final int RPC_MAX_DEPTH = 8;
    private static final int RPC_MAX_NODES = 4096;
    private static final int RPC_MAX_MATCHES = 32;
    private static final long RPC_MAX_TIME_MS = 250L;

    private final CopyOnWriteArrayList<RpcQueueAdapter> adapters = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<ObjectGraphScanner.RootProvider> rootProviders =
            new CopyOnWriteArrayList<>();
    private final WeakIdentitySet<Object> attachedQueues = new WeakIdentitySet<>();
    private volatile String lastScanSummary = "idle";

    public GenericRpcSceneProbe() {
        this(Collections.singletonList(new WeChatNetSceneAdapter()));
    }

    public GenericRpcSceneProbe(List<RpcQueueAdapter> initialAdapters) {
        if (initialAdapters != null) {
            for (RpcQueueAdapter adapter : initialAdapters) {
                if (adapter != null) {
                    adapters.addIfAbsent(adapter);
                }
            }
        }
    }

    public void registerAdapter(RpcQueueAdapter adapter) {
        if (adapter != null) {
            adapters.addIfAbsent(adapter);
        }
    }

    public List<RpcQueueAdapter> getAdapters() {
        return Collections.unmodifiableList(new ArrayList<>(adapters));
    }

    public void addRootProvider(ObjectGraphScanner.RootProvider provider) {
        if (provider != null) {
            rootProviders.addIfAbsent(provider);
        }
    }

    public String getLastScanSummary() {
        return lastScanSummary;
    }

    @Override
    public String name() {
        return "rpc-scene";
    }

    @Override
    public AttachResult scanAndAttach(
            AppRuntimeContext context,
            CapturePipeline pipeline,
            HostClientRegistry registry
    ) {
        if (context == null || pipeline == null) {
            return new AttachResult(0, 0, "missing-context");
        }

        List<RpcQueueAdapter> activeAdapters = new ArrayList<>();
        for (RpcQueueAdapter adapter : adapters) {
            try {
                if (adapter.isEnvironmentPresent(context)) {
                    activeAdapters.add(adapter);
                }
            } catch (Throwable ignored) {
            }
        }
        if (activeAdapters.isEmpty()) {
            lastScanSummary = "skipped(env-absent)";
            return new AttachResult(0, 0, lastScanSummary);
        }

        List<ObjectGraphScanner.NamedRoot> roots = new ArrayList<>();
        Set<Object> seenRoots = Collections.newSetFromMap(new IdentityHashMap<>());
        if (context.getApplication() != null && seenRoots.add(context.getApplication())) {
            roots.add(new ObjectGraphScanner.NamedRoot("app", context.getApplication()));
        }
        for (RpcQueueAdapter adapter : activeAdapters) {
            try {
                List<ObjectGraphScanner.NamedRoot> extra = adapter.collectExtraRoots(context);
                if (extra != null) {
                    for (ObjectGraphScanner.NamedRoot nr : extra) {
                        if (nr != null && nr.instance != null && seenRoots.add(nr.instance)) {
                            roots.add(nr);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        for (ObjectGraphScanner.RootProvider provider : rootProviders) {
            try {
                List<ObjectGraphScanner.NamedRoot> extra = provider.collectRoots(context);
                if (extra != null) {
                    for (ObjectGraphScanner.NamedRoot nr : extra) {
                        if (nr != null && nr.instance != null && seenRoots.add(nr.instance)) {
                            roots.add(nr);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        if (roots.isEmpty()) {
            lastScanSummary = "no-roots";
            return new AttachResult(0, 0, lastScanSummary);
        }

        ObjectGraphScanner.ScanBudget budget = new ObjectGraphScanner.ScanBudget(
                RPC_MAX_DEPTH,
                RPC_MAX_NODES,
                RPC_MAX_MATCHES,
                RPC_MAX_TIME_MS
        ).withAllNonFrameworkStatics(ObjectGraphScanner.ScanBudget.DEFAULT_MAX_STATIC_CLASSES);
        ObjectGraphScanner.ScanResult scan = ObjectGraphScanner.scanRoots(
                roots,
                candidate -> matchesAnyAdapter(activeAdapters, candidate),
                budget
        );

        int matched = 0;
        int newlyAttached = 0;
        Set<Object> seenMatches = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ObjectGraphScanner.Match match : scan.matches) {
            if (match == null || match.value == null || !seenMatches.add(match.value)) {
                continue;
            }
            matched++;
            if (attachQueueWithAdapters(match.value, activeAdapters, context, pipeline, registry)) {
                newlyAttached++;
            }
        }

        lastScanSummary = "adapters=" + activeAdapters.size()
                + "/roots=" + roots.size()
                + "/visited=" + scan.visitedNodes
                + "/matched=" + matched
                + "/attached=" + newlyAttached;
        return new AttachResult(matched, newlyAttached, lastScanSummary);
    }

    /**
     * Directly attaches any matching registered RPC adapter to a known queue instance.
     */
    public boolean attachQueue(
            Object queue,
            AppRuntimeContext context,
            CapturePipeline pipeline,
            HostClientRegistry registry
    ) {
        if (queue == null || pipeline == null) {
            return false;
        }
        return attachQueueWithAdapters(queue, adapters, context, pipeline, registry);
    }

    private boolean attachQueueWithAdapters(
            Object queue,
            List<RpcQueueAdapter> candidates,
            AppRuntimeContext context,
            CapturePipeline pipeline,
            HostClientRegistry registry
    ) {
        if (queue == null) {
            return false;
        }
        for (RpcQueueAdapter adapter : candidates) {
            try {
                if (!adapter.matchesQueue(queue)) {
                    continue;
                }
                if (registry != null) {
                    registry.register(HostClientRegistry.ClientType.RPC_QUEUE, adapter.adapterId(), queue);
                }
                if (attachedQueues.contains(queue)) {
                    return false;
                }
                RpcQueueAdapter.RpcEventReporter reporter = createReporter(adapter, context, pipeline);
                if (adapter.attachObserver(queue, context, reporter)) {
                    attachedQueues.add(queue);
                    RuntimeLogger.i("GenericRpcSceneProbe attached adapter=" + adapter.adapterId()
                            + " queue=" + queue.getClass().getName());
                    return true;
                }
            } catch (Throwable t) {
                RuntimeLogger.w("GenericRpcSceneProbe attach failed (" + adapter.adapterId() + "): "
                        + t.getClass().getSimpleName());
            }
        }
        return false;
    }

    private RpcQueueAdapter.RpcEventReporter createReporter(
            RpcQueueAdapter adapter,
            AppRuntimeContext context,
            CapturePipeline pipeline
    ) {
        final String procName = context != null ? context.getProcessName() : "";
        final String pkgName = context != null ? context.getPackageName() : "";
        final String adapterId = adapter.adapterId() != null && !adapter.adapterId().isEmpty()
                ? adapter.adapterId()
                : "rpc";
        final String defaultStack = adapter.stackName() != null && !adapter.stackName().isEmpty()
                ? adapter.stackName()
                : "rpc";

        return event -> {
            if (event == null) {
                return;
            }
            try {
                String path = !event.uri.isEmpty()
                        ? (event.uri.startsWith("/") ? event.uri : "/" + event.uri)
                        : ("/scene/" + event.sceneType);
                String url = "rpc://" + adapterId + path;
                if (pipeline.shouldSkipRequest("RPC", url, "application/json", event.requestJson.length())) {
                    return;
                }

                Map<String, String> reqHeaders = new LinkedHashMap<>();
                reqHeaders.put("X-Rpc-Type", String.valueOf(event.sceneType));
                if (!event.sceneClass.isEmpty()) {
                    reqHeaders.put("X-Rpc-Scene-Class", event.sceneClass);
                }
                if (!event.reqProtoClass.isEmpty()) {
                    reqHeaders.put("X-Rpc-Req-Class", event.reqProtoClass);
                }
                if (!event.respProtoClass.isEmpty()) {
                    reqHeaders.put("X-Rpc-Resp-Class", event.respProtoClass);
                }
                reqHeaders.put("X-Rpc-Unsafe", String.valueOf(adapter.isUnsafeOperation(event.uri, event.sceneType)));

                Map<String, String> respHeaders = new LinkedHashMap<>();
                respHeaders.put("X-Rpc-ErrType", String.valueOf(event.errType));
                respHeaders.put("X-Rpc-ErrCode", String.valueOf(event.errCode));
                if (!event.errMsg.isEmpty()) {
                    respHeaders.put("X-Rpc-ErrMsg", event.errMsg);
                }

                boolean ok = event.errType == 0 && event.errCode == 0;
                int statusCode = ok ? 200 : 500;
                String error = ok ? "" : ("errType=" + event.errType + ", errCode=" + event.errCode
                        + (!event.errMsg.isEmpty() ? ", errMsg=" + event.errMsg : ""));

                boolean reqTrunc = event.requestJson.length() > MAX_RPC_JSON_CHARS;
                String reqJson = reqTrunc ? event.requestJson.substring(0, MAX_RPC_JSON_CHARS) : event.requestJson;
                boolean respTrunc = event.responseJson.length() > MAX_RPC_JSON_CHARS;
                String respJson = respTrunc ? event.responseJson.substring(0, MAX_RPC_JSON_CHARS) : event.responseJson;

                String stack = !event.stack.isEmpty() ? event.stack : defaultStack;
                CaptureRecord record = CaptureRecord.builder()
                        .timestampMs(event.timestampMs)
                        .processName(procName)
                        .packageName(pkgName)
                        .stack(stack)
                        .method("RPC")
                        .url(url)
                        .requestHeaders(reqHeaders)
                        .requestContentType("application/json")
                        .requestBody(reqJson)
                        .requestBodyTruncated(reqTrunc)
                        .statusCode(statusCode)
                        .responseHeaders(respHeaders)
                        .responseContentType("application/json")
                        .responseBody(respJson)
                        .responseBodyTruncated(respTrunc)
                        .durationMs(event.durationMs)
                        .error(error)
                        .build();
                pipeline.submit(record);
            } catch (Throwable ignored) {
                // Fail-open: never affect host RPC queue callbacks.
            }
        };
    }

    private static boolean matchesAnyAdapter(List<RpcQueueAdapter> list, Object candidate) {
        if (candidate == null) {
            return false;
        }
        for (RpcQueueAdapter adapter : list) {
            try {
                if (adapter.matchesQueue(candidate)) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }
}
