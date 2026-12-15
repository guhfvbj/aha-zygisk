package com.aha.zygisk.probe.jsbridge;

import com.aha.zygisk.capture.CapturePipeline;
import com.aha.zygisk.runtime.AppRuntimeContext;
import com.aha.zygisk.runtime.ChainProxySupport;
import com.aha.zygisk.runtime.ObjectGraphScanner;
import com.aha.zygisk.runtime.WeakIdentitySet;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java zero-ART-hook {@link JsBridgeAdapter} for WeChat AppBrand ({@code :appbrand*})
 * MiniApp containers.
 *
 * <p>Uses structural discovery over {@code AppBrandComponent}, {@code AppBrandRuntime},
 * {@code AppBrandNetworkRequestManager}, and {@code Map<String, AppBrandJsApi>} containers to
 * wrap network JsApi handlers, request callbacks, or request-task registries using standard JDK
 * {@link java.lang.reflect.Proxy} and transparent {@link Map} wrappers. Captures plaintext
 * request/response payloads before they reach native Cronet/BoringSSL, tagged with the active
 * MiniApp {@code sub_app_id} ({@code wx...}) and {@code sub_app_name}.
 */
public final class WeChatAppBrandAdapter implements JsBridgeAdapter {

    public static final String ADAPTER_ID = "wechat-appbrand";
    public static final String STACK_NAME = "appbrand-jsapi";

    private static final int MAX_PENDING_TASKS = 128;
    private static final Pattern WX_APPID_PATTERN = Pattern.compile("\\b(wx[a-fA-F0-9]{16})\\b");

    private static final String[] ENV_PROBE_CLASSES = {
            "com.tencent.mm.plugin.appbrand.jsapi.AppBrandComponent",
            "com.tencent.mm.plugin.appbrand.AppBrandRuntime",
            "com.tencent.mm.plugin.appbrand.network.AppBrandNetworkRequest",
            "com.tencent.mm.plugin.appbrand.network.AppBrandNetworkRequestManager",
    };

    private static final Set<String> REQUEST_JSAPI_NAMES = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList("createRequestTask", "operateRequestTask", "request")
    ));

    private static final class SubAppIdentity {
        final String appId;
        final String appName;

        SubAppIdentity(String appId, String appName) {
            this.appId = appId != null ? appId : "";
            this.appName = appName != null ? appName : "";
        }
    }

    private static final class PendingRequestTask {
        final String taskId;
        final long startMs;
        final long startNs;
        final String subAppId;
        final String subAppName;
        final String method;
        final String url;
        final Map<String, String> requestHeaders;
        final String requestContentType;
        final String requestBody;
        volatile Map<String, String> earlyResponseHeaders = Collections.emptyMap();

        PendingRequestTask(
                String taskId,
                long startMs,
                long startNs,
                String subAppId,
                String subAppName,
                String method,
                String url,
                Map<String, String> requestHeaders,
                String requestContentType,
                String requestBody
        ) {
            this.taskId = taskId;
            this.startMs = startMs;
            this.startNs = startNs;
            this.subAppId = subAppId;
            this.subAppName = subAppName;
            this.method = method;
            this.url = url;
            this.requestHeaders = requestHeaders;
            this.requestContentType = requestContentType;
            this.requestBody = requestBody;
        }
    }

    private final boolean forceEnvironmentPresent;
    private final WeakIdentitySet<Object> attachedObjects = new WeakIdentitySet<>();
    private final Object pendingLock = new Object();
    private final LinkedHashMap<String, PendingRequestTask> pendingTasks =
            new LinkedHashMap<String, PendingRequestTask>(32, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, PendingRequestTask> eldest) {
                    return size() > MAX_PENDING_TASKS;
                }
            };
    private final AtomicLong syntheticTaskSeq = new AtomicLong(1L);

    public WeChatAppBrandAdapter() {
        this(false);
    }

    /**
     * Test-friendly constructor allowing offline JUnit tests to activate the adapter with
     * simulated AppBrand component/network doubles.
     */
    public WeChatAppBrandAdapter(boolean forceEnvironmentPresent) {
        this.forceEnvironmentPresent = forceEnvironmentPresent;
    }

    @Override
    public String adapterId() {
        return ADAPTER_ID;
    }

    @Override
    public String stackName() {
        return STACK_NAME;
    }

    @Override
    public boolean isEnvironmentPresent(AppRuntimeContext context) {
        if (forceEnvironmentPresent) {
            return true;
        }
        if (context == null) {
            return false;
        }
        String proc = context.getProcessName();
        if (proc != null && proc.toLowerCase(Locale.US).contains(":appbrand")) {
            return true;
        }
        ClassLoader cl = context.getClassLoader();
        if (cl == null) {
            return false;
        }
        for (String clsName : ENV_PROBE_CLASSES) {
            if (AppRuntimeContext.findClassOrNull(clsName, cl) != null) {
                return true;
            }
        }
        return false;
    }

    @Override
    public List<ObjectGraphScanner.NamedRoot> collectExtraRoots(AppRuntimeContext context) {
        if (context == null || context.getClassLoader() == null) {
            return Collections.emptyList();
        }
        List<ObjectGraphScanner.NamedRoot> roots = new ArrayList<>();
        ClassLoader cl = context.getClassLoader();
        String[] holders = {
                "com.tencent.mm.plugin.appbrand.network.AppBrandNetworkRequestManager",
                "com.tencent.mm.plugin.appbrand.AppBrandRuntimeContainer",
        };
        for (String holderName : holders) {
            Class<?> cls = AppRuntimeContext.findClassOrNull(holderName, cl);
            if (cls == null) {
                continue;
            }
            try {
                for (Field f : cls.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers()) || f.isSynthetic() || f.getType().isPrimitive()) {
                        continue;
                    }
                    f.setAccessible(true);
                    Object val = f.get(null);
                    if (val != null) {
                        roots.add(new ObjectGraphScanner.NamedRoot(
                                "appbrand:" + cls.getSimpleName() + "." + f.getName(), val));
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return roots;
    }

    @Override
    public boolean matchesTarget(Object candidate) {
        if (candidate == null) {
            return false;
        }
        Class<?> cls = candidate.getClass();
        String name = cls.getName();
        if (isFrameworkClass(name)) {
            return false;
        }
        if (cls.isSynthetic() || name.contains("$$Lambda")) {
            return false;
        }
        if (name.contains("AppBrandComponent")
                || name.contains("AppBrandNetworkRequest")
                || name.contains("AppBrandRuntime")) {
            return true;
        }
        for (Class<?> iface : ChainProxySupport.collectAllInterfaces(cls)) {
            String iName = iface.getName();
            if (iName.contains("AppBrandComponent") || iName.contains("AppBrandNetworkRequest")) {
                return true;
            }
        }
        // Structural check: object holding a Map<String, JsApi> containing createRequestTask / request
        return findJsApiMapField(candidate) != null;
    }

    @Override
    public boolean attachTarget(
            Object target,
            AppRuntimeContext context,
            EventReporter reporter
    ) {
        if (target == null || reporter == null) {
            return false;
        }
        if (attachedObjects.contains(target)) {
            return false;
        }

        boolean anyAttached = false;
        ClassLoader fallbackCl = context != null ? context.getClassLoader() : target.getClass().getClassLoader();
        SubAppIdentity identity = extractSubAppIdentity(target, 0);
        if (!identity.appId.isEmpty()) {
            reporter.onSubAppObserved(identity.appId, identity.appName);
        }

        // Strategy 1: Wrap Map<String, JsApi> field (createRequestTask / operateRequestTask / request)
        Field jsApiMapField = findJsApiMapField(target);
        if (jsApiMapField != null) {
            if (attachJsApiMapField(target, jsApiMapField, fallbackCl, reporter)) {
                anyAttached = true;
            }
        }

        // Strategy 2: Wrap interface-typed network request dispatcher or event emitter fields on target
        if (attachInterfaceFields(target, identity, fallbackCl, reporter)) {
            anyAttached = true;
        }

        // Strategy 3: Observe task registry Map on AppBrandNetworkRequestManager / AppBrandNetworkRequest
        if (attachRequestManagerMaps(target, identity, fallbackCl, reporter)) {
            anyAttached = true;
        }

        if (anyAttached) {
            attachedObjects.add(target);
        }
        return anyAttached;
    }

    // ---------------- Strategy 1: Observing Map<String, JsApi> ----------------

    @SuppressWarnings("unchecked")
    private boolean attachJsApiMapField(
            Object owner,
            Field mapField,
            ClassLoader fallbackCl,
            EventReporter reporter
    ) {
        try {
            mapField.setAccessible(true);
            Object raw = mapField.get(owner);
            if (!(raw instanceof Map)) {
                return false;
            }
            if (raw instanceof ObservingJsApiMap) {
                return false;
            }
            Map<Object, Object> liveMap = (Map<Object, Object>) raw;
            int wrappedEntries = 0;

            // Wrap existing request JsApi values in place when they expose an interface
            Map<Object, Object> snapshot;
            synchronized (liveMap) {
                snapshot = new LinkedHashMap<>(liveMap);
            }
            for (Map.Entry<Object, Object> entry : snapshot.entrySet()) {
                String apiName = entry.getKey() != null ? String.valueOf(entry.getKey()) : "";
                Object handler = entry.getValue();
                if (isRequestJsApiName(apiName) && handler != null && !ChainProxySupport.isManagedProxy(handler)) {
                    Object wrapped = wrapJsApiHandler(apiName, handler, owner, fallbackCl, reporter);
                    if (wrapped != null && wrapped != handler) {
                        synchronized (liveMap) {
                            liveMap.put(entry.getKey(), wrapped);
                        }
                        wrappedEntries++;
                    }
                }
            }

            // Also swap field to an ObservingJsApiMap if field type accepts it so lazily registered
            // JsApis are wrapped automatically when inserted later.
            if (mapField.getType().isAssignableFrom(ObservingJsApiMap.class)) {
                ObservingJsApiMap observingMap = new ObservingJsApiMap(liveMap, owner, fallbackCl, reporter);
                mapField.set(owner, observingMap);
                return true;
            }
            return wrappedEntries > 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private Object wrapJsApiHandler(
            String apiName,
            Object jsApi,
            Object ownerComponent,
            ClassLoader fallbackCl,
            EventReporter reporter
    ) {
        if (jsApi == null || ChainProxySupport.isManagedProxy(jsApi)) {
            return jsApi;
        }
        Class<?>[] ifaces = ChainProxySupport.collectAllInterfaces(jsApi.getClass());
        if (ifaces.length == 0) {
            return null;
        }
        return ChainProxySupport.wrapWithInterfaces(
                jsApi,
                ifaces,
                (delegate, method, args) -> handleJsApiInvocation(
                        apiName, ownerComponent, delegate, method, args, fallbackCl, reporter),
                fallbackCl
        );
    }

    private Object handleJsApiInvocation(
            String apiName,
            Object ownerComponent,
            Object delegate,
            Method method,
            Object[] args,
            ClassLoader fallbackCl,
            EventReporter reporter
    ) throws Throwable {
        PendingRequestTask capturedTask = null;
        Object[] effectiveArgs = args;

        try {
            if (args != null && args.length > 0 && !isTrivialAccessorMethod(method.getName())) {
                Object componentArg = findComponentArg(args, ownerComponent);
                SubAppIdentity id = extractSubAppIdentity(componentArg, 0);
                if (!id.appId.isEmpty()) {
                    reporter.onSubAppObserved(id.appId, id.appName);
                }

                JSONObject params = extractJsonPayloadFromArgs(args);
                if (params != null && ("createRequestTask".equals(apiName) || "request".equals(apiName)
                        || params.has("url"))) {
                    capturedTask = buildPendingTask(params, id, args);
                    if (capturedTask != null) {
                        putPendingTask(capturedTask);
                        effectiveArgs = maybeWrapCallbackArgs(args, capturedTask, fallbackCl, reporter);
                    }
                } else if (params != null && "operateRequestTask".equals(apiName)) {
                    String opType = params.optString("operationType", "");
                    String taskId = params.optString("requestTaskId", "");
                    if ("abort".equalsIgnoreCase(opType) && !taskId.isEmpty()) {
                        removePendingTask(taskId);
                    }
                }
            }
        } catch (Throwable ignored) {
            effectiveArgs = args;
        }

        Object result = ChainProxySupport.invokeTarget(delegate, method, effectiveArgs);

        // Some synchronous request JsApis return a JSONObject/Map response directly
        try {
            if (capturedTask != null && result != null) {
                JSONObject respJson = tryCoerceJsonObject(result);
                if (respJson != null && (respJson.has("statusCode") || respJson.has("data") || respJson.has("errMsg"))) {
                    completePendingTaskFromJson(capturedTask, respJson, reporter);
                }
            }
        } catch (Throwable ignored) {
        }
        return result;
    }

    // ---------------- Strategy 2: Interface-typed Dispatcher / Event Emitter Fields ----------------

    private boolean attachInterfaceFields(
            Object owner,
            SubAppIdentity ownerIdentity,
            ClassLoader fallbackCl,
            EventReporter reporter
    ) {
        boolean attached = false;
        for (Field f : collectInstanceFields(owner.getClass())) {
            try {
                Class<?> ft = f.getType();
                if (!ft.isInterface() || isFrameworkClass(ft.getName())) {
                    continue;
                }
                f.setAccessible(true);
                Object fieldVal = f.get(owner);
                if (fieldVal == null || ChainProxySupport.isManagedProxy(fieldVal)) {
                    continue;
                }
                if (looksLikeNetworkDispatcherInterface(ft, fieldVal.getClass())) {
                    Object wrapped = ChainProxySupport.wrapWithInterfaces(
                            fieldVal,
                            ChainProxySupport.collectAllInterfaces(fieldVal.getClass()),
                            (delegate, method, args) -> handleDispatcherInvocation(
                                    owner, ownerIdentity, delegate, method, args, fallbackCl, reporter),
                            fallbackCl
                    );
                    if (wrapped != null) {
                        f.set(owner, wrapped);
                        attached = true;
                    }
                } else if (looksLikeJsEventEmitterInterface(ft, fieldVal.getClass())) {
                    Object wrapped = ChainProxySupport.wrapWithInterfaces(
                            fieldVal,
                            ChainProxySupport.collectAllInterfaces(fieldVal.getClass()),
                            (delegate, method, args) -> {
                                observeJsEventArgs(owner, args, reporter);
                                return ChainProxySupport.invokeTarget(delegate, method, args);
                            },
                            fallbackCl
                    );
                    if (wrapped != null) {
                        f.set(owner, wrapped);
                        attached = true;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return attached;
    }

    private Object handleDispatcherInvocation(
            Object owner,
            SubAppIdentity ownerIdentity,
            Object delegate,
            Method method,
            Object[] args,
            ClassLoader fallbackCl,
            EventReporter reporter
    ) throws Throwable {
        PendingRequestTask task = null;
        Object[] effectiveArgs = args;
        try {
            if (args != null && args.length > 0 && !isTrivialAccessorMethod(method.getName())) {
                Object compArg = findComponentArg(args, owner);
                SubAppIdentity id = extractSubAppIdentity(compArg, 0);
                if (id.appId.isEmpty()) {
                    id = ownerIdentity;
                }
                if (!id.appId.isEmpty()) {
                    reporter.onSubAppObserved(id.appId, id.appName);
                }
                JSONObject params = extractJsonPayloadFromArgs(args);
                if (params != null && params.has("url")) {
                    task = buildPendingTask(params, id, args);
                } else {
                    task = buildPendingTaskFromLooseArgs(args, id);
                }
                if (task != null) {
                    putPendingTask(task);
                    effectiveArgs = maybeWrapCallbackArgs(args, task, fallbackCl, reporter);
                }
            }
        } catch (Throwable ignored) {
            effectiveArgs = args;
        }
        return ChainProxySupport.invokeTarget(delegate, method, effectiveArgs);
    }

    // ---------------- Strategy 3: Request Manager Map Observation ----------------

    @SuppressWarnings("unchecked")
    private boolean attachRequestManagerMaps(
            Object target,
            SubAppIdentity fallbackId,
            ClassLoader fallbackCl,
            EventReporter reporter
    ) {
        String clsName = target.getClass().getName();
        if (!clsName.contains("NetworkRequest")) {
            return false;
        }
        boolean attached = false;
        for (Field f : collectInstanceFields(target.getClass())) {
            try {
                if (!Map.class.isAssignableFrom(f.getType())) {
                    continue;
                }
                f.setAccessible(true);
                Object raw = f.get(target);
                if (!(raw instanceof Map) || raw instanceof ObservingJsApiMap) {
                    continue;
                }
                Map<?, ?> map = (Map<?, ?>) raw;
                // Attach to any AppBrandNetworkRequest values already registered per appId
                List<Object> values;
                synchronized (map) {
                    values = new ArrayList<>(map.values());
                }
                for (Object v : values) {
                    if (v != null && v != target && !attachedObjects.contains(v)) {
                        if (attachInterfaceFields(v, extractSubAppIdentity(v, 0), fallbackCl, reporter)) {
                            attachedObjects.add(v);
                            attached = true;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return attached;
    }

    // ---------------- Callback Wrapping & Event Correlation ----------------

    private Object[] maybeWrapCallbackArgs(
            Object[] args,
            PendingRequestTask task,
            ClassLoader fallbackCl,
            EventReporter reporter
    ) {
        if (args == null || args.length == 0 || task == null) {
            return args;
        }
        Object[] cloned = null;
        for (int i = 0; i < args.length; i++) {
            Object arg = args[i];
            if (arg == null || ChainProxySupport.isManagedProxy(arg)) {
                continue;
            }
            if (!looksLikeCallbackObject(arg)) {
                continue;
            }
            Class<?>[] ifaces = ChainProxySupport.collectAllInterfaces(arg.getClass());
            if (ifaces.length == 0) {
                continue;
            }
            Object wrapped = ChainProxySupport.wrapWithInterfaces(
                    arg,
                    ifaces,
                    (delegate, cbMethod, cbArgs) -> {
                        try {
                            observeCallbackCompletion(task, cbMethod, cbArgs, reporter);
                        } catch (Throwable ignored) {
                        }
                        return ChainProxySupport.invokeTarget(delegate, cbMethod, cbArgs);
                    },
                    fallbackCl
            );
            if (wrapped != null) {
                if (cloned == null) {
                    cloned = args.clone();
                }
                cloned[i] = wrapped;
            }
        }
        return cloned != null ? cloned : args;
    }

    private void observeCallbackCompletion(
            PendingRequestTask task,
            Method cbMethod,
            Object[] cbArgs,
            EventReporter reporter
    ) {
        if (task == null || cbMethod == null) {
            return;
        }
        String mName = cbMethod.getName().toLowerCase(Locale.US);
        if (mName.contains("header")) {
            Map<String, String> hdrs = extractHeadersFromArgs(cbArgs);
            if (!hdrs.isEmpty()) {
                task.earlyResponseHeaders = hdrs;
            }
            return;
        }
        if (mName.contains("progress") || mName.contains("chunk")) {
            return;
        }

        // Check if callback delivers a single JSONObject / Map payload
        if (cbArgs != null) {
            for (Object arg : cbArgs) {
                JSONObject json = tryCoerceJsonObject(arg);
                if (json != null && (json.has("statusCode") || json.has("data") || json.has("errMsg") || json.has("state"))) {
                    completePendingTaskFromJson(task, json, reporter);
                    return;
                }
            }
        }

        // Otherwise extract positional (statusCode, headers, body / error) arguments
        int statusCode = 0;
        Map<String, String> respHeaders = new LinkedHashMap<>(task.earlyResponseHeaders);
        String respBody = "";
        String error = "";
        boolean isFailMethod = mName.contains("fail") || mName.contains("error");

        if (cbArgs != null) {
            for (Object arg : cbArgs) {
                if (arg == null) continue;
                if (arg instanceof Integer && statusCode == 0) {
                    int n = (Integer) arg;
                    if (n >= 100 && n <= 599) {
                        statusCode = n;
                    }
                } else if (arg instanceof Map) {
                    respHeaders.putAll(coerceStringMap((Map<?, ?>) arg));
                } else if (arg instanceof byte[]) {
                    respBody = encodeResponseBytes((byte[]) arg, findHeaderIgnoreCase(respHeaders, "content-type"));
                } else if (arg instanceof Throwable) {
                    error = arg.getClass().getSimpleName() + ": " + ((Throwable) arg).getMessage();
                } else if (arg instanceof String) {
                    String s = (String) arg;
                    if (isFailMethod && error.isEmpty()) {
                        error = s;
                    } else if (respBody.isEmpty()) {
                        respBody = s;
                    }
                }
            }
        }
        if (statusCode == 0 && !isFailMethod && error.isEmpty()) {
            statusCode = 200;
        }
        emitTaskCompletion(task, statusCode, respHeaders, respBody, error, reporter);
    }

    private void observeJsEventArgs(Object owner, Object[] args, EventReporter reporter) {
        if (args == null || args.length == 0) {
            return;
        }
        String eventName = "";
        JSONObject payload = null;
        for (Object arg : args) {
            if (arg == null) continue;
            if (arg instanceof String) {
                String s = (String) arg;
                if (s.contains("onRequestTaskStateChange")) {
                    eventName = s;
                } else if (s.startsWith("{") && payload == null) {
                    payload = parseJsonQuietly(s);
                }
            } else if (payload == null) {
                JSONObject obj = tryCoerceJsonObject(arg);
                if (obj != null && (obj.has("requestTaskId") || obj.has("statusCode"))) {
                    payload = obj;
                }
            }
        }
        if (payload == null) {
            return;
        }
        String taskId = payload.optString("requestTaskId", "");
        if (taskId.isEmpty() && eventName.isEmpty()) {
            return;
        }
        String state = payload.optString("state", "");
        if ("headersReceived".equalsIgnoreCase(state)) {
            PendingRequestTask pending = peekPendingTask(taskId);
            if (pending != null) {
                Map<String, String> hdrs = extractHeadersFromJson(payload.opt("header"));
                if (!hdrs.isEmpty()) {
                    pending.earlyResponseHeaders = hdrs;
                }
            }
            return;
        }
        if ("success".equalsIgnoreCase(state) || "fail".equalsIgnoreCase(state)
                || payload.has("statusCode") || payload.has("data")) {
            PendingRequestTask pending = !taskId.isEmpty() ? removePendingTask(taskId) : null;
            if (pending != null) {
                completePendingTaskFromJson(pending, payload, reporter);
            }
        }
    }

    private void completePendingTaskFromJson(
            PendingRequestTask task,
            JSONObject payload,
            EventReporter reporter
    ) {
        if (task == null || payload == null) {
            return;
        }
        String state = payload.optString("state", "");
        if ("headersReceived".equalsIgnoreCase(state)) {
            Map<String, String> hdrs = extractHeadersFromJson(payload.opt("header"));
            if (!hdrs.isEmpty()) {
                task.earlyResponseHeaders = hdrs;
            }
            return;
        }
        removePendingTask(task.taskId);
        int statusCode = payload.optInt("statusCode", 0);
        Map<String, String> respHeaders = new LinkedHashMap<>(task.earlyResponseHeaders);
        respHeaders.putAll(extractHeadersFromJson(payload.opt("header")));
        if (respHeaders.isEmpty()) {
            respHeaders.putAll(extractHeadersFromJson(payload.opt("headers")));
        }

        Object dataObj = payload.opt("data");
        String respBody = "";
        if (dataObj instanceof byte[]) {
            respBody = encodeResponseBytes((byte[]) dataObj, findHeaderIgnoreCase(respHeaders, "content-type"));
        } else if (dataObj != null && dataObj != JSONObject.NULL) {
            respBody = String.valueOf(dataObj);
        }

        String errMsg = payload.optString("errMsg", "");
        boolean failed = "fail".equalsIgnoreCase(state)
                || (!errMsg.isEmpty() && !errMsg.toLowerCase(Locale.US).endsWith(":ok")
                    && !errMsg.equalsIgnoreCase("ok"));
        String error = failed ? errMsg : "";
        if (statusCode == 0 && !failed) {
            statusCode = 200;
        }
        emitTaskCompletion(task, statusCode, respHeaders, respBody, error, reporter);
    }

    private void emitTaskCompletion(
            PendingRequestTask task,
            int statusCode,
            Map<String, String> respHeaders,
            String respBody,
            String error,
            EventReporter reporter
    ) {
        removePendingTask(task.taskId);
        long durationMs = Math.max(0L, (System.nanoTime() - task.startNs) / 1_000_000L);
        String respCt = findHeaderIgnoreCase(respHeaders, "content-type");
        ExchangeEvent event = ExchangeEvent.builder()
                .timestampMs(task.startMs)
                .stack(STACK_NAME)
                .subAppId(task.subAppId)
                .subAppName(task.subAppName)
                .method(task.method)
                .url(task.url)
                .requestHeaders(task.requestHeaders)
                .requestContentType(task.requestContentType)
                .requestBody(task.requestBody)
                .statusCode(statusCode)
                .responseHeaders(respHeaders)
                .responseContentType(respCt)
                .responseBody(respBody)
                .durationMs(durationMs)
                .error(error)
                .build();
        reporter.onExchange(event);
    }

    // ---------------- Helpers: SubApp Identity & Payload Extraction ----------------

    private PendingRequestTask buildPendingTask(
            JSONObject params,
            SubAppIdentity id,
            Object[] rawArgs
    ) {
        String url = params.optString("url", "").trim();
        if (url.isEmpty()) {
            return null;
        }
        String method = params.optString("method", "GET").trim().toUpperCase(Locale.US);
        if (method.isEmpty()) {
            method = "GET";
        }
        Map<String, String> reqHeaders = extractHeadersFromJson(params.opt("header"));
        if (reqHeaders.isEmpty()) {
            reqHeaders = extractHeadersFromJson(params.opt("headers"));
        }
        String reqCt = findHeaderIgnoreCase(reqHeaders, "content-type");
        Object dataObj = params.opt("data");
        String reqBody = "";
        if (dataObj instanceof byte[]) {
            reqBody = CapturePipeline.encodeBinaryBody((byte[]) dataObj, CapturePipeline.MAX_BINARY_CAPTURE_BYTES);
        } else if (dataObj != null && dataObj != JSONObject.NULL) {
            reqBody = String.valueOf(dataObj);
        }

        String taskId = params.optString("requestTaskId", "");
        if (taskId.isEmpty() && rawArgs != null) {
            for (Object a : rawArgs) {
                if (a instanceof String) {
                    String s = ((String) a).trim();
                    if (!s.isEmpty() && !s.startsWith("{") && !s.startsWith("http") && s.length() <= 64) {
                        taskId = s;
                        break;
                    }
                }
            }
        }
        if (taskId.isEmpty()) {
            taskId = "syn-" + syntheticTaskSeq.getAndIncrement();
        }
        return new PendingRequestTask(
                taskId,
                System.currentTimeMillis(),
                System.nanoTime(),
                id.appId,
                id.appName,
                method,
                url,
                reqHeaders,
                reqCt,
                reqBody
        );
    }

    private PendingRequestTask buildPendingTaskFromLooseArgs(Object[] args, SubAppIdentity id) {
        String url = "";
        String method = "GET";
        Map<String, String> headers = new LinkedHashMap<>();
        String body = "";
        String taskId = "";
        for (Object arg : args) {
            if (arg == null) continue;
            if (arg instanceof String) {
                String s = ((String) arg).trim();
                if ((s.startsWith("https://") || s.startsWith("http://")) && url.isEmpty()) {
                    url = s;
                } else if (isHttpMethod(s)) {
                    method = s.toUpperCase(Locale.US);
                } else if (taskId.isEmpty() && !s.startsWith("{") && s.length() <= 48) {
                    taskId = s;
                } else if (body.isEmpty() && (s.startsWith("{") || s.startsWith("[") || s.contains("="))) {
                    body = s;
                }
            } else if (arg instanceof Map) {
                headers.putAll(coerceStringMap((Map<?, ?>) arg));
            } else if (arg instanceof byte[]) {
                body = CapturePipeline.encodeBinaryBody((byte[]) arg, CapturePipeline.MAX_BINARY_CAPTURE_BYTES);
            }
        }
        if (url.isEmpty()) {
            return null;
        }
        if (taskId.isEmpty()) {
            taskId = "syn-" + syntheticTaskSeq.getAndIncrement();
        }
        String reqCt = findHeaderIgnoreCase(headers, "content-type");
        return new PendingRequestTask(
                taskId,
                System.currentTimeMillis(),
                System.nanoTime(),
                id.appId,
                id.appName,
                method,
                url,
                headers,
                reqCt,
                body
        );
    }

    private SubAppIdentity extractSubAppIdentity(Object obj, int depth) {
        if (obj == null || depth > 2) {
            return new SubAppIdentity("", "");
        }
        String appId = "";
        String appName = "";

        // 1. Direct getter methods
        Object rawId = AppRuntimeContext.invokeNoArg(obj, "getAppId");
        if (rawId instanceof String && !((String) rawId).isEmpty()) {
            appId = ((String) rawId).trim();
        }
        Object rawName = AppRuntimeContext.invokeNoArg(obj, "getAppName");
        if (rawName == null) {
            rawName = AppRuntimeContext.invokeNoArg(obj, "getBrandName");
        }
        if (rawName instanceof String && !((String) rawName).isEmpty()) {
            appName = ((String) rawName).trim();
        }

        // 2. Direct field scan (wx[a-f0-9]{16} or appId/appName/brandName)
        List<Object> nestedCandidates = new ArrayList<>();
        for (Field f : collectInstanceFields(obj.getClass())) {
            try {
                f.setAccessible(true);
                Object val = f.get(obj);
                if (val == null) continue;
                String fn = f.getName().toLowerCase(Locale.US);
                if (val instanceof String) {
                    String s = ((String) val).trim();
                    if (s.isEmpty()) continue;
                    if (appId.isEmpty() && (fn.contains("appid") || matchesWxAppId(s))) {
                        String extracted = extractWxAppId(s);
                        appId = !extracted.isEmpty() ? extracted : (fn.contains("appid") ? s : "");
                    } else if (appName.isEmpty()
                            && (fn.contains("appname") || fn.contains("brandname") || fn.contains("nickname"))) {
                        appName = s;
                    }
                } else if (!val.getClass().isPrimitive() && !isFrameworkClass(val.getClass().getName())) {
                    String cn = val.getClass().getName().toLowerCase(Locale.US);
                    if (cn.contains("runtime") || cn.contains("config") || cn.contains("component")) {
                        nestedCandidates.add(val);
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        // 3. Check getRuntime() / getSysConfig() / getInitConfig() / nested runtime objects
        if (appId.isEmpty() || appName.isEmpty()) {
            String[] nestedGetters = {"getRuntime", "getInitConfig", "getSysConfig"};
            for (String g : nestedGetters) {
                Object sub = AppRuntimeContext.invokeNoArg(obj, g);
                if (sub != null && sub != obj) {
                    nestedCandidates.add(sub);
                }
            }
            for (Object sub : nestedCandidates) {
                if (!appId.isEmpty() && !appName.isEmpty()) {
                    break;
                }
                SubAppIdentity nested = extractSubAppIdentity(sub, depth + 1);
                if (appId.isEmpty() && !nested.appId.isEmpty()) {
                    appId = nested.appId;
                }
                if (appName.isEmpty() && !nested.appName.isEmpty()) {
                    appName = nested.appName;
                }
            }
        }
        return new SubAppIdentity(appId, appName);
    }

    private static boolean matchesWxAppId(String s) {
        return !extractWxAppId(s).isEmpty();
    }

    private static String extractWxAppId(String s) {
        if (s == null || s.isEmpty()) return "";
        Matcher m = WX_APPID_PATTERN.matcher(s);
        return m.find() ? m.group(1) : "";
    }

    private void putPendingTask(PendingRequestTask task) {
        if (task == null) return;
        synchronized (pendingLock) {
            pendingTasks.put(task.taskId, task);
        }
    }

    private PendingRequestTask peekPendingTask(String taskId) {
        if (taskId == null || taskId.isEmpty()) return null;
        synchronized (pendingLock) {
            return pendingTasks.get(taskId);
        }
    }

    private PendingRequestTask removePendingTask(String taskId) {
        if (taskId == null || taskId.isEmpty()) return null;
        synchronized (pendingLock) {
            return pendingTasks.remove(taskId);
        }
    }

    private static Field findJsApiMapField(Object obj) {
        for (Field f : collectInstanceFields(obj.getClass())) {
            if (!Map.class.isAssignableFrom(f.getType())) {
                continue;
            }
            try {
                f.setAccessible(true);
                Object raw = f.get(obj);
                if (!(raw instanceof Map)) {
                    continue;
                }
                Map<?, ?> map = (Map<?, ?>) raw;
                synchronized (map) {
                    for (Object key : map.keySet()) {
                        if (key instanceof String && isRequestJsApiName((String) key)) {
                            return f;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static boolean isRequestJsApiName(String name) {
        return name != null && REQUEST_JSAPI_NAMES.contains(name);
    }

    private static boolean looksLikeNetworkDispatcherInterface(Class<?> iface, Class<?> implCls) {
        String in = iface.getName().toLowerCase(Locale.US);
        String cn = implCls.getName().toLowerCase(Locale.US);
        if (in.contains("networkrequest") || in.contains("requestexecutor") || in.contains("requestclient")
                || cn.contains("appbrandnetworkrequest")) {
            return true;
        }
        try {
            for (Method m : iface.getMethods()) {
                String mn = m.getName().toLowerCase(Locale.US);
                if (mn.contains("request") || mn.contains("send") || mn.contains("execute")) {
                    if (m.getParameterTypes().length >= 2) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean looksLikeJsEventEmitterInterface(Class<?> iface, Class<?> implCls) {
        String in = iface.getName().toLowerCase(Locale.US);
        if (in.contains("event") || in.contains("publish") || in.contains("dispatch")) {
            return true;
        }
        try {
            for (Method m : iface.getMethods()) {
                String mn = m.getName().toLowerCase(Locale.US);
                if (mn.contains("dispatch") || mn.contains("publish") || mn.contains("onrequesttask")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean looksLikeCallbackObject(Object arg) {
        if (arg == null) return false;
        Class<?> cls = arg.getClass();
        if (cls == String.class || cls.isPrimitive() || arg instanceof Map
                || arg instanceof JSONObject || arg instanceof JSONArray || arg instanceof Number
                || arg instanceof Boolean || cls.isArray()) {
            return false;
        }
        Class<?>[] ifaces = ChainProxySupport.collectAllInterfaces(cls);
        if (ifaces.length == 0) {
            return false;
        }
        for (Class<?> iface : ifaces) {
            String in = iface.getName().toLowerCase(Locale.US);
            if (isFrameworkClass(iface.getName())) {
                continue;
            }
            if (in.contains("callback") || in.contains("listener") || in.contains("result")
                    || in.contains("handler")) {
                return true;
            }
            try {
                for (Method m : iface.getMethods()) {
                    String mn = m.getName().toLowerCase(Locale.US);
                    if (mn.contains("success") || mn.contains("fail") || mn.contains("result")
                            || mn.contains("callback") || mn.contains("response") || mn.contains("header")) {
                        return true;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static Object findComponentArg(Object[] args, Object fallbackOwner) {
        for (Object arg : args) {
            if (arg == null) continue;
            String cn = arg.getClass().getName();
            if (cn.contains("AppBrandComponent") || AppRuntimeContext.findMethodOrNull(arg.getClass(), "getAppId") != null) {
                return arg;
            }
        }
        return fallbackOwner;
    }

    private static JSONObject extractJsonPayloadFromArgs(Object[] args) {
        for (Object arg : args) {
            JSONObject obj = tryCoerceJsonObject(arg);
            if (obj != null) {
                return obj;
            }
        }
        return null;
    }

    private static JSONObject tryCoerceJsonObject(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof JSONObject) {
            return (JSONObject) raw;
        }
        if (raw instanceof Map) {
            try {
                JSONObject out = new JSONObject();
                for (Map.Entry<?, ?> e : ((Map<?, ?>) raw).entrySet()) {
                    if (e.getKey() != null) {
                        out.put(String.valueOf(e.getKey()), e.getValue());
                    }
                }
                return out;
            } catch (Throwable ignored) {
                return null;
            }
        }
        if (raw instanceof String) {
            return parseJsonQuietly((String) raw);
        }
        return null;
    }

    private static JSONObject parseJsonQuietly(String s) {
        if (s == null) return null;
        String trimmed = s.trim();
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
            return null;
        }
        try {
            return new JSONObject(trimmed);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Map<String, String> extractHeadersFromArgs(Object[] args) {
        Map<String, String> out = new LinkedHashMap<>();
        if (args == null) return out;
        for (Object arg : args) {
            if (arg instanceof Map) {
                out.putAll(coerceStringMap((Map<?, ?>) arg));
            } else if (arg instanceof JSONObject) {
                out.putAll(extractHeadersFromJson(arg));
            }
        }
        return out;
    }

    private static Map<String, String> extractHeadersFromJson(Object raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw instanceof JSONObject) {
            JSONObject obj = (JSONObject) raw;
            Iterator<String> it = obj.keys();
            while (it.hasNext()) {
                String k = it.next();
                Object v = obj.opt(k);
                if (k != null && !k.isEmpty() && v != null && v != JSONObject.NULL) {
                    out.put(k, String.valueOf(v));
                }
            }
        } else if (raw instanceof Map) {
            out.putAll(coerceStringMap((Map<?, ?>) raw));
        }
        return out;
    }

    private static Map<String, String> coerceStringMap(Map<?, ?> raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null) return out;
        for (Map.Entry<?, ?> e : raw.entrySet()) {
            if (e.getKey() != null && e.getValue() != null) {
                out.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
            }
        }
        return out;
    }

    private static String encodeResponseBytes(byte[] raw, String contentType) {
        if (raw == null || raw.length == 0) {
            return "";
        }
        if (CapturePipeline.isBinaryContentTypeRequiringBase64(contentType)) {
            return CapturePipeline.encodeBinaryBody(raw, CapturePipeline.MAX_BINARY_CAPTURE_BYTES);
        }
        int cap = Math.min(raw.length, CapturePipeline.MAX_BINARY_CAPTURE_BYTES);
        return new String(raw, 0, cap, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static String findHeaderIgnoreCase(Map<String, String> headers, String key) {
        if (headers == null || headers.isEmpty()) return "";
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key) && e.getValue() != null) {
                return e.getValue();
            }
        }
        return "";
    }

    private static boolean isHttpMethod(String s) {
        String u = s.toUpperCase(Locale.US);
        return "GET".equals(u) || "POST".equals(u) || "PUT".equals(u)
                || "DELETE".equals(u) || "PATCH".equals(u) || "HEAD".equals(u) || "OPTIONS".equals(u);
    }

    private static boolean isTrivialAccessorMethod(String name) {
        return "getName".equals(name) || "toString".equals(name)
                || "hashCode".equals(name) || "equals".equals(name);
    }

    private static List<Field> collectInstanceFields(Class<?> cls) {
        List<Field> out = new ArrayList<>();
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                for (Field f : c.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers()) && !f.isSynthetic()) {
                        out.add(f);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static boolean isFrameworkClass(String name) {
        return name == null
                || name.startsWith("java.")
                || name.startsWith("javax.")
                || name.startsWith("android.")
                || name.startsWith("androidx.")
                || name.startsWith("kotlin.")
                || name.startsWith("kotlinx.")
                || name.startsWith("dalvik.")
                || name.startsWith("sun.")
                || name.startsWith("com.sun.")
                || name.startsWith("org.json.");
    }

    /**
     * Transparent {@link ConcurrentHashMap} subclass that automatically wraps newly registered
     * request JsApi entries while preserving full {@link Map} semantics.
     */
    private final class ObservingJsApiMap extends ConcurrentHashMap<Object, Object> {
        private static final long serialVersionUID = 1L;
        private final Object ownerComponent;
        private final ClassLoader fallbackCl;
        private final EventReporter reporter;

        ObservingJsApiMap(
                Map<Object, Object> initial,
                Object ownerComponent,
                ClassLoader fallbackCl,
                EventReporter reporter
        ) {
            this.ownerComponent = ownerComponent;
            this.fallbackCl = fallbackCl;
            this.reporter = reporter;
            if (initial != null) {
                for (Map.Entry<Object, Object> e : initial.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        super.put(e.getKey(), maybeWrap(e.getKey(), e.getValue()));
                    }
                }
            }
        }

        @Override
        public Object put(Object key, Object value) {
            if (key == null || value == null) {
                return null;
            }
            return super.put(key, maybeWrap(key, value));
        }

        private Object maybeWrap(Object key, Object value) {
            try {
                String apiName = String.valueOf(key);
                if (isRequestJsApiName(apiName) && !ChainProxySupport.isManagedProxy(value)) {
                    Object wrapped = wrapJsApiHandler(apiName, value, ownerComponent, fallbackCl, reporter);
                    if (wrapped != null) {
                        return wrapped;
                    }
                }
            } catch (Throwable ignored) {
            }
            return value;
        }
    }
}
