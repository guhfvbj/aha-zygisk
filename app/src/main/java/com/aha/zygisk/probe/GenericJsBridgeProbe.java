package com.aha.zygisk.probe;

import com.aha.zygisk.bridge.HostClientRegistry;
import com.aha.zygisk.capture.CapturePipeline;
import com.aha.zygisk.capture.CaptureRecord;
import com.aha.zygisk.probe.jsbridge.JsBridgeAdapter;
import com.aha.zygisk.probe.jsbridge.WeChatAppBrandAdapter;
import com.aha.zygisk.runtime.AppRuntimeContext;
import com.aha.zygisk.runtime.ObjectGraphScanner;
import com.aha.zygisk.runtime.RuntimeLogger;
import com.aha.zygisk.runtime.WeakIdentitySet;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Generic pure-Java probe framework for observing MiniApp / hybrid container JS-Bridge network
 * requests via pluggable {@link JsBridgeAdapter} strategies.
 *
 * <p>Performs an O(1) environment check per registered adapter before scanning the object graph,
 * ensuring zero extra overhead on standard native apps that do not embed a matching container.
 */
public final class GenericJsBridgeProbe implements NetworkProbe {

    private static final int MAX_REQUEST_BODY_CHARS = 64 * 1024;
    private static final int MAX_RESPONSE_BODY_CHARS = 128 * 1024;
    private static final int JSBRIDGE_MAX_DEPTH = 10;
    private static final int JSBRIDGE_MAX_NODES = 6000;
    private static final int JSBRIDGE_MAX_MATCHES = 64;
    private static final long JSBRIDGE_MAX_TIME_MS = 350L;

    private final CopyOnWriteArrayList<JsBridgeAdapter> adapters = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<ObjectGraphScanner.RootProvider> rootProviders =
            new CopyOnWriteArrayList<>();
    private final WeakIdentitySet<Object> attachedTargets = new WeakIdentitySet<>();
    private volatile Consumer<String> subAppObserver;
    private volatile String lastScanBaseSummary = "idle";
    private volatile String lastScanSummary = "idle";

    public GenericJsBridgeProbe() {
        this(Collections.singletonList(new WeChatAppBrandAdapter()));
    }

    public GenericJsBridgeProbe(List<JsBridgeAdapter> initialAdapters) {
        if (initialAdapters != null) {
            for (JsBridgeAdapter adapter : initialAdapters) {
                if (adapter != null) {
                    adapters.addIfAbsent(adapter);
                }
            }
        }
    }

    public void registerAdapter(JsBridgeAdapter adapter) {
        if (adapter != null) {
            adapters.addIfAbsent(adapter);
        }
    }

    public List<JsBridgeAdapter> getAdapters() {
        return Collections.unmodifiableList(new ArrayList<>(adapters));
    }

    public void addRootProvider(ObjectGraphScanner.RootProvider provider) {
        if (provider != null) {
            rootProviders.addIfAbsent(provider);
        }
    }

    public void setSubAppObserver(Consumer<String> observer) {
        this.subAppObserver = observer;
    }

    public String getLastScanSummary() {
        String base = this.lastScanBaseSummary;
        if (base != null && base.startsWith("adapters=")) {
            return appendAdapterDiagnostics(base);
        }
        return lastScanSummary;
    }

    @Override
    public String name() {
        return "jsbridge";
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

        List<JsBridgeAdapter> activeAdapters = new ArrayList<>();
        for (JsBridgeAdapter adapter : adapters) {
            try {
                if (adapter.isEnvironmentPresent(context)) {
                    activeAdapters.add(adapter);
                }
            } catch (Throwable ignored) {
            }
        }
        if (activeAdapters.isEmpty()) {
            lastScanBaseSummary = "skipped(env-absent)";
            lastScanSummary = lastScanBaseSummary;
            return new AttachResult(0, 0, lastScanSummary);
        }

        List<ObjectGraphScanner.NamedRoot> roots = new ArrayList<>();
        Set<Object> seenRoots = Collections.newSetFromMap(new IdentityHashMap<>());
        // Adapter-supplied high-priority roots go FIRST so BFS visits MiniApp runtimes/components
        // before spending the node budget on Application/Activity generic object graphs!
        for (JsBridgeAdapter adapter : activeAdapters) {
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
        if (context.getApplication() != null && seenRoots.add(context.getApplication())) {
            roots.add(new ObjectGraphScanner.NamedRoot("app", context.getApplication()));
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
            lastScanBaseSummary = "no-roots";
            lastScanSummary = lastScanBaseSummary;
            return new AttachResult(0, 0, lastScanSummary);
        }

        ObjectGraphScanner.ScanBudget budget = new ObjectGraphScanner.ScanBudget(
                JSBRIDGE_MAX_DEPTH,
                JSBRIDGE_MAX_NODES,
                JSBRIDGE_MAX_MATCHES,
                JSBRIDGE_MAX_TIME_MS
        ).withAllNonFrameworkStatics(ObjectGraphScanner.ScanBudget.DEFAULT_MAX_STATIC_CLASSES);
        ObjectGraphScanner.ScanResult scan = ObjectGraphScanner.scanRoots(
                roots,
                candidate -> matchesAnyAdapter(activeAdapters, candidate),
                budget
        );

        StringBuilder matchedTypes = new StringBuilder();
        int matchedCount = 0;
        int newlyAttached = 0;
        Set<Object> seenMatches = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ObjectGraphScanner.Match match : scan.matches) {
            if (match == null || match.value == null || !seenMatches.add(match.value)) {
                continue;
            }
            matchedCount++;
            if (matchedTypes.length() < 160) {
                if (matchedTypes.length() > 0) matchedTypes.append(',');
                matchedTypes.append(match.value.getClass().getSimpleName());
            }
            if (attachTargetWithAdapters(match.value, activeAdapters, context, pipeline)) {
                newlyAttached++;
            }
        }

        lastScanBaseSummary = "adapters=" + activeAdapters.size()
                + "/roots=" + roots.size()
                + "/visited=" + scan.visitedNodes
                + "/matched=" + matchedCount
                + "/attached=" + newlyAttached
                + "/totalAttached=" + attachedTargets.size()
                + (matchedTypes.length() > 0 ? "/types=[" + matchedTypes + "]" : "");
        lastScanSummary = appendAdapterDiagnostics(lastScanBaseSummary);
        return new AttachResult(matchedCount, newlyAttached, lastScanSummary);
    }

    /**
     * Directly attaches any matching registered adapter to a known container object.
     */
    public boolean attachTarget(
            Object target,
            AppRuntimeContext context,
            CapturePipeline pipeline
    ) {
        if (target == null || pipeline == null) {
            return false;
        }
        return attachTargetWithAdapters(target, adapters, context, pipeline);
    }

    private boolean attachTargetWithAdapters(
            Object target,
            List<JsBridgeAdapter> candidates,
            AppRuntimeContext context,
            CapturePipeline pipeline
    ) {
        if (target == null) {
            return false;
        }
        for (JsBridgeAdapter adapter : candidates) {
            try {
                if (!adapter.matchesTarget(target)) {
                    continue;
                }
                JsBridgeAdapter.EventReporter reporter = createReporter(adapter, context, pipeline);
                if (adapter.attachTarget(target, context, reporter)) {
                    attachedTargets.add(target);
                    RuntimeLogger.i("GenericJsBridgeProbe attached adapter=" + adapter.adapterId()
                            + " target=" + target.getClass().getName());
                    return true;
                }
            } catch (Throwable t) {
                RuntimeLogger.w("GenericJsBridgeProbe attach failed (" + adapter.adapterId() + "): "
                        + t.getClass().getSimpleName());
            }
        }
        return false;
    }

    private JsBridgeAdapter.EventReporter createReporter(
            JsBridgeAdapter adapter,
            AppRuntimeContext context,
            CapturePipeline pipeline
    ) {
        final String procName = context != null ? context.getProcessName() : "";
        final String pkgName = context != null ? context.getPackageName() : "";
        final String defaultStack = adapter.stackName() != null && !adapter.stackName().isEmpty()
                ? adapter.stackName()
                : "jsbridge";

        return new JsBridgeAdapter.EventReporter() {
            @Override
            public void onSubAppObserved(String subAppId, String subAppName) {
                notifySubApp(subAppId);
            }

            @Override
            public void onExchange(JsBridgeAdapter.ExchangeEvent event) {
                if (event == null || event.url.isEmpty()) {
                    return;
                }
                try {
                    notifySubApp(event.subAppId);
                    pipeline.observeAuthHeaders(
                            event.url,
                            event.requestHeaders,
                            event.responseHeaders,
                            event.subAppId
                    );

                    String reqCt = event.requestContentType.isEmpty()
                            ? findHeaderIgnoreCase(event.requestHeaders, "content-type")
                            : event.requestContentType;
                    String respCt = event.responseContentType.isEmpty()
                            ? findHeaderIgnoreCase(event.responseHeaders, "content-type")
                            : event.responseContentType;
                    long reqLen = event.requestBody.length();
                    if (pipeline.shouldSkipRequest(event.method, event.url, reqCt, reqLen)) {
                        return;
                    }
                    long respLen = event.responseBody.length();
                    if (pipeline.shouldSkipResponse(event.method, event.url, respCt, respLen)) {
                        return;
                    }

                    boolean reqOver = event.requestBody.length() > MAX_REQUEST_BODY_CHARS;
                    boolean reqTrunc = event.requestBodyTruncated || reqOver;
                    String reqBody = reqOver
                            ? event.requestBody.substring(0, MAX_REQUEST_BODY_CHARS)
                            : event.requestBody;
                    boolean respOver = event.responseBody.length() > MAX_RESPONSE_BODY_CHARS;
                    boolean respTrunc = event.responseBodyTruncated || respOver;
                    String respBody = respOver
                            ? event.responseBody.substring(0, MAX_RESPONSE_BODY_CHARS)
                            : event.responseBody;

                    String stack = !event.stack.isEmpty() ? event.stack : defaultStack;
                    CaptureRecord record = CaptureRecord.builder()
                            .timestampMs(event.timestampMs)
                            .processName(procName)
                            .packageName(pkgName)
                            .subAppId(event.subAppId)
                            .subAppName(event.subAppName)
                            .stack(stack)
                            .method(event.method)
                            .url(event.url)
                            .requestHeaders(event.requestHeaders)
                            .requestContentType(reqCt)
                            .requestBody(reqBody)
                            .requestBodyTruncated(reqTrunc)
                            .statusCode(event.statusCode)
                            .responseHeaders(event.responseHeaders)
                            .responseContentType(respCt)
                            .responseBody(respBody)
                            .responseBodyTruncated(respTrunc)
                            .durationMs(event.durationMs)
                            .error(event.error)
                            .build();
                    pipeline.submit(record);
                } catch (Throwable ignored) {
                    // Fail-open: never disrupt container JS-Bridge execution.
                }
            }
        };
    }

    private void notifySubApp(String subAppId) {
        if (subAppId == null || subAppId.isEmpty()) {
            return;
        }
        Consumer<String> obs = this.subAppObserver;
        if (obs != null) {
            try {
                obs.accept(subAppId);
            } catch (Throwable ignored) {
            }
        }
    }

    private String appendAdapterDiagnostics(String baseSummary) {
        StringBuilder sb = new StringBuilder(baseSummary);
        for (JsBridgeAdapter adapter : adapters) {
            try {
                String suffix = adapter.getDiagnosticsSuffix();
                if (suffix != null && !suffix.isEmpty()) {
                    sb.append('/').append(suffix);
                }
            } catch (Throwable ignored) {
            }
        }
        return sb.toString();
    }

    private static boolean matchesAnyAdapter(List<JsBridgeAdapter> list, Object candidate) {
        if (candidate == null) {
            return false;
        }
        for (JsBridgeAdapter adapter : list) {
            try {
                if (adapter.matchesTarget(candidate)) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static String findHeaderIgnoreCase(Map<String, String> headers, String key) {
        if (headers == null || headers.isEmpty()) {
            return "";
        }
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key) && e.getValue() != null) {
                return e.getValue();
            }
        }
        return "";
    }
}
