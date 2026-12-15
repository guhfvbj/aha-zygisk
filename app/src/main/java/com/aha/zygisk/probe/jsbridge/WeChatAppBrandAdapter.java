package com.aha.zygisk.probe.jsbridge;

import android.app.Activity;

import com.aha.zygisk.capture.CapturePipeline;
import com.aha.zygisk.capture.PageContextTracker;
import com.aha.zygisk.runtime.AppRuntimeContext;
import com.aha.zygisk.runtime.ChainProxySupport;
import com.aha.zygisk.runtime.ObjectGraphScanner;
import com.aha.zygisk.runtime.WeakIdentitySet;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java zero-ART-hook {@link JsBridgeAdapter} for WeChat AppBrand ({@code :appbrand*})
 * MiniApp containers.
 *
 * <p>Uses structural discovery over {@code AppBrandComponent} (including obfuscated
 * {@code com.tencent.mm.plugin.appbrand.jsapi.l}/{@code m} implementations exposing
 * {@code getAppId()} + 4-method {@code Interceptor}), {@code AppBrandRuntime},
 * {@code AppBrandNetworkRequestManager}, and {@code Map<String, AppBrandJsApi>} containers to
 * wrap component interceptors, network JsApi handlers, request callbacks, or request-task
 * registries using standard JDK {@link java.lang.reflect.Proxy} and transparent {@link Map}
 * wrappers. Captures plaintext request/response payloads before they reach native
 * Cronet/BoringSSL, tagged with the active MiniApp {@code sub_app_id} ({@code wx...}) and
 * {@code sub_app_name}.
 */
public final class WeChatAppBrandAdapter implements JsBridgeAdapter {

    public static final String ADAPTER_ID = "wechat-appbrand";
    public static final String STACK_NAME = "appbrand-jsapi";

    private static final int MAX_PENDING_TASKS = 128;
    private static final int MAX_UNBOUND_COMPONENTS = 32;
    private static final long UNBOUND_MATCH_WINDOW_MS = 5_000L;
    private static final Pattern WX_APPID_PATTERN = Pattern.compile("\\b(wx[a-fA-F0-9]{16})\\b");
    private static final Pattern API_NAME_PATTERN = Pattern.compile("^[a-zA-Z][a-zA-Z0-9_.:-]{1,80}$");

    private static final String[] ENV_PROBE_CLASSES = {
            "com.tencent.mm.plugin.appbrand.jsapi.AppBrandComponent",
            "com.tencent.mm.plugin.appbrand.AppBrandRuntime",
            "com.tencent.mm.plugin.appbrand.AppBrandRuntimeContainer",
            "com.tencent.mm.plugin.appbrand.ui.AppBrandUI",
            "com.tencent.mm.plugin.appbrand.jsapi.l",
            "com.tencent.mm.plugin.appbrand.jsapi.m",
            "com.tencent.mm.plugin.appbrand.network.AppBrandNetworkRequest",
            "com.tencent.mm.plugin.appbrand.network.AppBrandNetworkRequestManager",
    };

    private static final Set<String> REQUEST_CREATE_JSAPI_NAMES = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList("createRequestTask", "createRequestTaskAsync", "request")
    ));

    private static final Set<String> REQUEST_JSAPI_NAMES = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList("createRequestTask", "createRequestTaskAsync", "operateRequestTask", "request")
    ));

    private static final ThreadLocal<Boolean> REFLECTION_GUARD = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private static final class InterceptorMethods {
        final Method preInvoke;   // (JsApiBase, String, String, int, ProceedCb) -> boolean
        final Method postInvoke;  // (JsApiBase, String, String, int, String) -> void
        final Method onCallback;  // (int, String) -> void
        final Method onDispatch;  // (JsApiEventBase, JsRuntime, ProceedCb) -> void

        InterceptorMethods(Method preInvoke, Method postInvoke, Method onCallback, Method onDispatch) {
            this.preInvoke = preInvoke;
            this.postInvoke = postInvoke;
            this.onCallback = onCallback;
            this.onDispatch = onDispatch;
        }
    }

    private static final class InterceptorSlot {
        final Class<?> interceptorIface;
        final InterceptorMethods methods;
        final Field backingField;
        final Method getInterceptorMethod;
        final Method setInterceptorMethod;

        InterceptorSlot(
                Class<?> interceptorIface,
                InterceptorMethods methods,
                Field backingField,
                Method getInterceptorMethod,
                Method setInterceptorMethod
        ) {
            this.interceptorIface = interceptorIface;
            this.methods = methods;
            this.backingField = backingField;
            this.getInterceptorMethod = getInterceptorMethod;
            this.setInterceptorMethod = setInterceptorMethod;
        }
    }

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
        final boolean hasExplicitTaskId;
        final long startMs;
        final long startNs;
        volatile String resolvedTaskId;
        volatile String subAppId;
        volatile String subAppName;
        final String method;
        final String url;
        final Map<String, String> requestHeaders;
        final String requestContentType;
        final String requestBody;
        volatile Map<String, String> earlyResponseHeaders = Collections.emptyMap();
        final AtomicBoolean completed = new AtomicBoolean(false);

        PendingRequestTask(
                String taskId,
                boolean hasExplicitTaskId,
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
            this.resolvedTaskId = taskId;
            this.hasExplicitTaskId = hasExplicitTaskId;
            this.startMs = startMs;
            this.startNs = startNs;
            this.subAppId = subAppId != null ? subAppId : "";
            this.subAppName = subAppName != null ? subAppName : "";
            this.method = method;
            this.url = url;
            this.requestHeaders = requestHeaders;
            this.requestContentType = requestContentType;
            this.requestBody = requestBody;
        }
    }

    private final boolean forceEnvironmentPresent;
    private final AppBrandJsRuntimeObserver jsRuntimeObserver;
    private final WeakIdentitySet<Object> attachedObjects = new WeakIdentitySet<>();
    private final ConcurrentHashMap<String, String> knownSubAppNames = new ConcurrentHashMap<>();
    private final Object pendingLock = new Object();
    private final LinkedHashMap<String, PendingRequestTask> pendingTasks =
            new LinkedHashMap<String, PendingRequestTask>(32, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, PendingRequestTask> eldest) {
                    return size() > MAX_PENDING_TASKS;
                }
            };
    private final LinkedHashMap<String, PendingRequestTask> pendingByCallback =
            new LinkedHashMap<String, PendingRequestTask>(32, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, PendingRequestTask> eldest) {
                    return size() > MAX_PENDING_TASKS;
                }
            };
    private final LinkedHashMap<Integer, PendingRequestTask> lastUnboundTaskByComponent =
            new LinkedHashMap<Integer, PendingRequestTask>(16, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Integer, PendingRequestTask> eldest) {
                    return size() > MAX_UNBOUND_COMPONENTS;
                }
            };
    private final AtomicLong syntheticTaskSeq = new AtomicLong(1L);

    public WeChatAppBrandAdapter() {
        this(false, new AppBrandJsRuntimeObserver());
    }

    /**
     * Test-friendly constructor allowing offline JUnit tests to activate the adapter with
     * simulated AppBrand component/network doubles.
     */
    public WeChatAppBrandAdapter(boolean forceEnvironmentPresent) {
        this(forceEnvironmentPresent, new AppBrandJsRuntimeObserver());
    }

    WeChatAppBrandAdapter(boolean forceEnvironmentPresent, AppBrandJsRuntimeObserver jsRuntimeObserver) {
        this.forceEnvironmentPresent = forceEnvironmentPresent;
        this.jsRuntimeObserver = jsRuntimeObserver != null ? jsRuntimeObserver : new AppBrandJsRuntimeObserver();
    }

    @Override
    public String getDiagnosticsSuffix() {
        return jsRuntimeObserver.formatDiagnosticsSuffix();
    }

    public int getJsRuntimeAttachedCount() {
        return jsRuntimeObserver.getAttachedRuntimeCount();
    }

    public long getJsCapturedExchangeCount() {
        return jsRuntimeObserver.getCapturedExchangeCount();
    }

    public AppBrandJsRuntimeObserver getJsRuntimeObserver() {
        return jsRuntimeObserver;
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
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        ClassLoader cl = context.getClassLoader();
        String[] holders = {
                "com.tencent.mm.plugin.appbrand.network.AppBrandNetworkRequestManager",
                "com.tencent.mm.plugin.appbrand.AppBrandRuntimeContainer",
                "com.tencent.mm.plugin.appbrand.AppBrandRuntimeContainerWC",
                "com.tencent.mm.plugin.appbrand.l",
                "com.tencent.mm.plugin.appbrand.g2",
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
                    if (val != null && seen.add(val)) {
                        roots.add(new ObjectGraphScanner.NamedRoot(
                                "appbrand:" + cls.getSimpleName() + "." + f.getName(), val));
                        // If this static Map/Collection holds AppBrandRuntime instances (e.g. l.a / g2.b),
                        // promote their direct AppBrandService/Component children right to the front!
                        if (val instanceof Map) {
                            List<Object> vals;
                            synchronized (val) {
                                vals = new ArrayList<>(((Map<?, ?>) val).values());
                            }
                            int checked = 0;
                            for (Object rt : vals) {
                                if (++checked > 32) break;
                                if (rt != null && looksLikeAppBrandRuntimeOrComponent(rt)) {
                                    if (seen.add(rt)) {
                                        roots.add(0, new ObjectGraphScanner.NamedRoot(
                                                "appbrand:static-rt:" + rt.getClass().getSimpleName(), rt));
                                    }
                                    extractDirectComponentChildren(rt, roots, seen);
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        // Cross-version fallback: scan already-loaded com.tencent.mm.plugin.appbrand.* classes
        // (zero <clinit>) for static Map/Collection registries holding AppBrandRuntime instances.
        try {
            List<Class<?>> loadedAppBrand = com.aha.zygisk.runtime.DexStaticHolderIndexer.findLoadedClassesWithPrefix(
                    cl, "com.tencent.mm.plugin.appbrand.", 64, 80L);
            for (Class<?> cls : loadedAppBrand) {
                if (cls == null || cls.isInterface() || cls.isEnum()) {
                    continue;
                }
                // Only inspect top-level package classes (e.g. com.tencent.mm.plugin.appbrand.<name>)
                String cn = cls.getName();
                int afterPrefix = "com.tencent.mm.plugin.appbrand.".length();
                if (cn.indexOf('.', afterPrefix) >= 0 || cn.indexOf('$', afterPrefix) >= 0) {
                    continue;
                }
                try {
                    for (Field f : cls.getDeclaredFields()) {
                        if (!Modifier.isStatic(f.getModifiers()) || f.isSynthetic()) {
                            continue;
                        }
                        Class<?> ft = f.getType();
                        if (!Map.class.isAssignableFrom(ft) && !Collection.class.isAssignableFrom(ft)) {
                            continue;
                        }
                        f.setAccessible(true);
                        Object val = f.get(null);
                        if (val != null && seen.add(val)) {
                            roots.add(new ObjectGraphScanner.NamedRoot(
                                    "appbrand-static:" + cls.getSimpleName() + "." + f.getName(), val));
                            promoteRuntimesFromContainer(val, roots, seen);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }

        // Direct AppBrandUI -> mRuntimeContainer -> AppBrandRuntime -> AppBrandService/PageView extraction
        try {
            for (Activity act : PageContextTracker.collectLiveActivitiesFromActivityThread()) {
                if (act == null) {
                    continue;
                }
                collectRootsFromAppBrandActivity(act, roots, seen);
            }
        } catch (Throwable ignored) {
        }
        return roots;
    }

    private static void collectRootsFromAppBrandActivity(
            Activity act,
            List<ObjectGraphScanner.NamedRoot> roots,
            Set<Object> seen
    ) {
        if (act == null) {
            return;
        }
        Object container = AppRuntimeContext.getFieldValue(act, "mRuntimeContainer");
        if (container == null && act.getClass().getName().contains("AppBrand")) {
            for (Field f : collectInstanceFields(act.getClass())) {
                try {
                    if (f.getType().isPrimitive() || isFrameworkClass(f.getType().getName())) {
                        continue;
                    }
                    f.setAccessible(true);
                    Object v = f.get(act);
                    if (v != null && v.getClass().getName().contains("RuntimeContainer")) {
                        container = v;
                        break;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        if (container == null) {
            return;
        }
        if (seen.add(container)) {
            roots.add(new ObjectGraphScanner.NamedRoot(
                    "appbrand:container:" + container.getClass().getSimpleName(), container));
        }
        List<Object> runtimes = new ArrayList<>();
        Object activeRt = AppRuntimeContext.invokeNoArg(container, "getActiveRuntime");
        if (activeRt != null) {
            runtimes.add(activeRt);
        }
        // Inspect LinkedList r / HashMap s (or any Collection/Map of AppBrandRuntime on container)
        for (Field f : collectInstanceFields(container.getClass())) {
            try {
                boolean isCol = Collection.class.isAssignableFrom(f.getType());
                boolean isMap = Map.class.isAssignableFrom(f.getType());
                if (!isCol && !isMap) {
                    continue;
                }
                f.setAccessible(true);
                Object raw = f.get(container);
                if (raw instanceof Collection) {
                    List<Object> snapshot;
                    synchronized (raw) {
                        snapshot = new ArrayList<>((Collection<?>) raw);
                    }
                    int taken = 0;
                    for (Object elem : snapshot) {
                        if (taken >= 32) break;
                        if (elem != null && looksLikeAppBrandRuntimeOrComponent(elem)) {
                            runtimes.add(elem);
                            taken++;
                        }
                    }
                } else if (raw instanceof Map) {
                    List<Object> snapshot;
                    synchronized (raw) {
                        snapshot = new ArrayList<>(((Map<?, ?>) raw).values());
                    }
                    int taken = 0;
                    for (Object elem : snapshot) {
                        if (taken >= 32) break;
                        if (elem != null && looksLikeAppBrandRuntimeOrComponent(elem)) {
                            runtimes.add(elem);
                            taken++;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        for (Object rt : runtimes) {
            if (rt != null && seen.add(rt)) {
                roots.add(new ObjectGraphScanner.NamedRoot(
                        "appbrand:runtime:" + rt.getClass().getSimpleName(), rt));
                // Promote direct AppBrandComponent / AppBrandService children of AppBrandRuntime
                // to depth-0 roots (e.g. AppBrandRuntime.q -> AppBrandService z9 extending jsapi/m)
                // so they are always attached even under tight BFS node budgets.
                extractDirectComponentChildren(rt, roots, seen);
            }
        }
    }

    private static void promoteRuntimesFromContainer(
            Object containerVal,
            List<ObjectGraphScanner.NamedRoot> roots,
            Set<Object> seen
    ) {
        if (containerVal == null) {
            return;
        }
        List<Object> candidates = new ArrayList<>();
        try {
            if (containerVal instanceof Map) {
                synchronized (containerVal) {
                    candidates.addAll(((Map<?, ?>) containerVal).values());
                }
            } else if (containerVal instanceof Collection) {
                synchronized (containerVal) {
                    candidates.addAll((Collection<?>) containerVal);
                }
            }
        } catch (Throwable ignored) {
            return;
        }
        int checked = 0;
        for (Object rt : candidates) {
            if (++checked > 32) break;
            if (rt != null && looksLikeAppBrandRuntimeOrComponent(rt)) {
                if (seen.add(rt)) {
                    roots.add(0, new ObjectGraphScanner.NamedRoot(
                            "appbrand:static-rt:" + rt.getClass().getSimpleName(), rt));
                }
                extractDirectComponentChildren(rt, roots, seen);
            }
        }
    }

    private static void extractDirectComponentChildren(
            Object runtime,
            List<ObjectGraphScanner.NamedRoot> roots,
            Set<Object> seen
    ) {
        if (runtime == null) {
            return;
        }
        for (Field f : collectInstanceFields(runtime.getClass())) {
            try {
                if (f.getType().isPrimitive() || isFrameworkClass(f.getType().getName())) {
                    continue;
                }
                f.setAccessible(true);
                Object val = f.get(runtime);
                if (val == null || val == runtime) {
                    continue;
                }
                if (isPromotableAppBrandComponent(val)) {
                    if (seen.add(val)) {
                        addComponentRootPrioritized(val, roots);
                    }
                } else if (val instanceof Collection) {
                    List<Object> snap;
                    synchronized (val) {
                        snap = new ArrayList<>((Collection<?>) val);
                    }
                    int checked = 0;
                    for (Object item : snap) {
                        if (++checked > 32) break;
                        if (item != null && isPromotableAppBrandComponent(item) && seen.add(item)) {
                            addComponentRootPrioritized(item, roots);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean isPromotableAppBrandComponent(Object obj) {
        if (obj == null) {
            return false;
        }
        if (findInterceptorSlot(obj) != null) {
            return true;
        }
        if (AppBrandJsRuntimeObserver.isRenderingLayerObject(obj)) {
            return false;
        }
        Class<?> cls = obj.getClass();
        return AppRuntimeContext.findMethodOrNull(cls, "getAppId") != null
                && AppBrandJsRuntimeObserver.hasJsRuntimeGetter(cls);
    }

    private static void addComponentRootPrioritized(
            Object component,
            List<ObjectGraphScanner.NamedRoot> roots
    ) {
        String clsName = component.getClass().getName();
        String lower = clsName.toLowerCase(Locale.US);
        boolean isService = lower.contains(".service.") || clsName.contains("AppBrandService");
        ObjectGraphScanner.NamedRoot namedRoot = new ObjectGraphScanner.NamedRoot(
                (isService ? "appbrand:service:" : "appbrand:component:") + component.getClass().getSimpleName(),
                component
        );
        if (isService) {
            roots.add(0, namedRoot);
        } else {
            int insertIdx = 0;
            while (insertIdx < roots.size() && roots.get(insertIdx).name.startsWith("appbrand:service:")) {
                insertIdx++;
            }
            roots.add(insertIdx, namedRoot);
        }
    }

    private static boolean looksLikeAppBrandRuntimeOrComponent(Object obj) {
        if (obj == null) return false;
        String cn = obj.getClass().getName();
        if (isFrameworkClass(cn)) return false;
        return cn.contains("AppBrandRuntime")
                || cn.contains("AppBrandService")
                || cn.contains("AppBrandPageView")
                || cn.contains("AppBrandComponent")
                || cn.contains(".appbrand.");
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
        if (cls.isSynthetic() || name.contains("$$Lambda") || Proxy.isProxyClass(cls)) {
            return false;
        }
        // Strategy 0 structural match: any AppBrand component exposing getAppId() + 4-method Interceptor
        if (findInterceptorSlot(candidate) != null) {
            return true;
        }
        // Structural V8 JsRuntime component match: getAppId() + getJsRuntime() (logic layer only)
        if (!AppBrandJsRuntimeObserver.isRenderingLayerObject(candidate)
                && AppRuntimeContext.findMethodOrNull(cls, "getAppId") != null
                && AppBrandJsRuntimeObserver.hasJsRuntimeGetter(cls)) {
            return true;
        }
        if (name.contains("AppBrandComponent")
                || name.contains("AppBrandNetworkRequest")
                || name.contains("AppBrandRuntime")
                || name.contains("AppBrandService")
                || name.contains("AppBrandPageView")) {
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

        ClassLoader fallbackCl = context != null ? context.getClassLoader() : target.getClass().getClassLoader();
        SubAppIdentity identity = extractSubAppIdentity(target, 0);
        if (!identity.appId.isEmpty()) {
            reporter.onSubAppObserved(identity.appId, identity.appName);
        }

        // Strategy 0 (highest priority, structural): Wrap 4-method AppBrandComponent.Interceptor
        // (covers obfuscated WeChat 8.0.79 com.tencent.mm.plugin.appbrand.jsapi.l/m/k) and
        // attach the V8 JsRuntime transparent observer if getJsRuntime() is ready.
        // Checked before attachedObjects so that if WeChat later replaces a null/pre-warmed
        // interceptor via setInterceptor(realInterceptor) or creates JsRuntime lazily, a
        // subsequent rescan safely re-wraps / attaches it.
        InterceptorSlot interceptorSlot = findInterceptorSlot(target);
        if (interceptorSlot != null) {
            Object current = readCurrentInterceptor(target, interceptorSlot);
            if (current != null && ChainProxySupport.isManagedProxy(current)) {
                boolean jsNewlyAttached = ensureJsRuntimeAttached(target, identity, reporter);
                attachedObjects.add(target);
                return jsNewlyAttached;
            }
            if (attachInterceptorSlot(target, interceptorSlot, identity, fallbackCl, reporter)) {
                ensureJsRuntimeAttached(target, identity, reporter);
                attachedObjects.add(target);
                return true;
            }
        }

        boolean jsNewlyAttached = ensureJsRuntimeAttached(target, identity, reporter);
        if (attachedObjects.contains(target)) {
            return jsNewlyAttached;
        }

        boolean anyAttached = jsNewlyAttached;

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

    // ---------------- Strategy 0: AppBrandComponent 4-Method Interceptor Proxy ----------------

    private boolean attachInterceptorSlot(
            Object component,
            InterceptorSlot slot,
            SubAppIdentity initialIdentity,
            ClassLoader fallbackCl,
            EventReporter reporter
    ) {
        try {
            Object original = readCurrentInterceptor(component, slot);
            if (original != null && ChainProxySupport.isManagedProxy(original)) {
                return false;
            }

            LinkedHashSet<Class<?>> ifaceSet = new LinkedHashSet<>();
            ifaceSet.add(slot.interceptorIface);
            if (original != null) {
                for (Class<?> extra : ChainProxySupport.collectAllInterfaces(original.getClass())) {
                    if (extra != null && extra.isInterface()) {
                        ifaceSet.add(extra);
                    }
                }
            }
            Class<?>[] proxyInterfaces = ifaceSet.toArray(new Class<?>[0]);
            final Object delegateObj = original;
            final Object proxyAnchor = original != null ? original : new Object();

            Object proxy = ChainProxySupport.wrapWithInterfaces(
                    proxyAnchor,
                    proxyInterfaces,
                    (ignoredTarget, method, args) -> handleInterceptorInvocation(
                            component,
                            slot.methods,
                            delegateObj,
                            initialIdentity,
                            method,
                            args,
                            reporter
                    ),
                    fallbackCl
            );
            if (proxy == null) {
                return false;
            }

            return writeInterceptorProxy(component, slot, proxy);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private Object handleInterceptorInvocation(
            Object component,
            InterceptorMethods methods,
            Object originalInterceptor,
            SubAppIdentity fallbackIdentity,
            Method method,
            Object[] args,
            EventReporter reporter
    ) throws Throwable {
        if (sameMethodSignature(method, methods.preInvoke)) {
            try {
                observeInterceptorPreInvoke(component, fallbackIdentity, args, reporter);
            } catch (Throwable ignored) {
                // Strictly fail-open: observation failure must never block JsApi invocation.
            }
            if (originalInterceptor != null) {
                return ChainProxySupport.invokeTarget(originalInterceptor, method, args);
            }
            // Returning false tells AppBrandComponentImpl not to block execution and proceed normally.
            return Boolean.FALSE;
        }

        if (sameMethodSignature(method, methods.postInvoke)) {
            try {
                observeInterceptorPostInvoke(component, args, reporter);
            } catch (Throwable ignored) {
            }
            if (originalInterceptor != null) {
                return ChainProxySupport.invokeTarget(originalInterceptor, method, args);
            }
            return null;
        }

        if (sameMethodSignature(method, methods.onCallback)) {
            try {
                observeInterceptorCallback(component, args, reporter);
            } catch (Throwable ignored) {
            }
            if (originalInterceptor != null) {
                return ChainProxySupport.invokeTarget(originalInterceptor, method, args);
            }
            return null;
        }

        if (sameMethodSignature(method, methods.onDispatch)) {
            try {
                observeInterceptorDispatch(component, fallbackIdentity, args, reporter);
            } catch (Throwable ignored) {
                // Strictly fail-open: observation failure must never block event dispatch.
            }
            if (originalInterceptor != null) {
                return ChainProxySupport.invokeTarget(originalInterceptor, method, args);
            }
            // When original interceptor was null, AppBrandComponentImpl waits for proceedCb.a()/proceed().
            Object proceedCb = (args != null && args.length >= 3) ? args[2] : null;
            invokeProceedCallback(proceedCb);
            return null;
        }

        if (originalInterceptor != null) {
            return ChainProxySupport.invokeTarget(originalInterceptor, method, args);
        }
        return defaultReturnValue(method.getReturnType());
    }

    private void observeInterceptorPreInvoke(
            Object component,
            SubAppIdentity fallbackIdentity,
            Object[] args,
            EventReporter reporter
    ) {
        if (component != null && reporter != null
                && !AppBrandJsRuntimeObserver.isRenderingLayerObject(component)) {
            try {
                ensureJsRuntimeAttached(component, fallbackIdentity, reporter);
            } catch (Throwable ignored) {
                // Strictly fail-open and non-blocking on preInvoke hot path.
            }
        }
        if (args == null || args.length < 4) {
            return;
        }
        Object jsApi = args[0];
        String dataJson = args[1] instanceof String ? (String) args[1] : "";
        int callbackId = args[3] instanceof Number ? ((Number) args[3]).intValue() : 0;

        SubAppIdentity id = resolveLiveSubAppIdentity(component, fallbackIdentity);
        if (!id.appId.isEmpty()) {
            reporter.onSubAppObserved(id.appId, id.appName);
        }

        String apiName = extractJsApiOrEventName(jsApi);
        JSONObject params = parseJsonQuietly(dataJson);
        if (params == null) {
            return;
        }

        if ("operateRequestTask".equals(apiName)) {
            String opType = optNonNullString(params, "operationType");
            String taskId = optNonNullString(params, "requestTaskId");
            if ("abort".equalsIgnoreCase(opType) && !taskId.isEmpty()) {
                removePendingTask(taskId);
            }
            return;
        }

        String candidateUrl = optNonNullString(params, "url");
        boolean isRequestApi = isRequestCreateJsApiName(apiName)
                || (looksLikeHttpUrl(candidateUrl)
                    && (apiName.isEmpty()
                        || apiName.toLowerCase(Locale.US).contains("request")
                        || params.has("method")
                        || params.has("header")
                        || params.has("headers")
                        || params.has("data")
                        || params.has("requestTaskId")));
        if (!isRequestApi) {
            return;
        }

        PendingRequestTask task = buildPendingTask(params, id, null);
        if (task == null) {
            return;
        }
        putPendingTask(task);
        int compId = System.identityHashCode(component);
        if (callbackId != 0) {
            putPendingCallbackTask(compId, callbackId, task);
        }
        if (!task.hasExplicitTaskId) {
            putLastUnboundTask(compId, task);
        }
    }

    private void observeInterceptorPostInvoke(
            Object component,
            Object[] args,
            EventReporter reporter
    ) {
        if (args == null || args.length < 5) {
            return;
        }
        int callbackId = args[3] instanceof Number ? ((Number) args[3]).intValue() : 0;
        String retJson = args[4] instanceof String ? (String) args[4] : "";
        JSONObject ret = parseJsonQuietly(retJson);
        if (ret == null) {
            return;
        }

        int compId = System.identityHashCode(component);
        PendingRequestTask task = null;
        if (callbackId != 0) {
            task = peekPendingCallbackTask(compId, callbackId);
        }
        if (task == null) {
            task = peekRecentUnboundTask(compId);
        }
        if (task == null) {
            String retTaskId = optNonNullString(ret, "requestTaskId");
            if (!retTaskId.isEmpty()) {
                task = peekPendingTask(retTaskId);
            }
        }
        if (task == null) {
            return;
        }

        String retTaskId = optNonNullString(ret, "requestTaskId");
        if (!retTaskId.isEmpty()) {
            bindTaskToRequestTaskId(compId, task, retTaskId);
        }

        // Sync response or immediate fail in postInvoke return JSON
        String errMsg = optNonNullString(ret, "errMsg");
        boolean immediateFail = isFailureErrMsg(errMsg);
        if (ret.has("statusCode") || ret.has("data") || immediateFail) {
            if (callbackId != 0) {
                removePendingCallbackTask(compId, callbackId);
            }
            completePendingTaskFromJson(task, ret, reporter);
        }
    }

    private void observeInterceptorCallback(
            Object component,
            Object[] args,
            EventReporter reporter
    ) {
        if (args == null || args.length < 2) {
            return;
        }
        int callbackId = args[0] instanceof Number ? ((Number) args[0]).intValue() : 0;
        String resultJson = args[1] instanceof String ? (String) args[1] : "";
        if (callbackId == 0) {
            return;
        }
        int compId = System.identityHashCode(component);
        PendingRequestTask task = removePendingCallbackTask(compId, callbackId);
        if (task == null) {
            return;
        }
        JSONObject res = parseJsonQuietly(resultJson);
        if (res == null) {
            return;
        }
        String resTaskId = optNonNullString(res, "requestTaskId");
        if (!resTaskId.isEmpty()) {
            bindTaskToRequestTaskId(compId, task, resTaskId);
        }
        String errMsg = optNonNullString(res, "errMsg");
        boolean failed = isFailureErrMsg(errMsg);
        if (res.has("statusCode") || res.has("data") || res.has("state") || failed) {
            completePendingTaskFromJson(task, res, reporter);
        }
    }

    private void observeInterceptorDispatch(
            Object component,
            SubAppIdentity fallbackIdentity,
            Object[] args,
            EventReporter reporter
    ) {
        if (args == null || args.length == 0 || args[0] == null) {
            return;
        }
        Object event = args[0];
        String eventName = extractJsApiOrEventName(event);
        boolean namedRequestEvent = "onRequestTaskStateChange".equals(eventName)
                || eventName.contains("RequestTaskStateChange");

        JSONObject payload = extractJsApiEventPayload(event);
        if (payload == null) {
            return;
        }
        if (!namedRequestEvent
                && !(payload.has("requestTaskId")
                    && (payload.has("state") || payload.has("statusCode") || payload.has("data")))) {
            return;
        }

        String taskId = optNonNullString(payload, "requestTaskId");
        if (taskId.isEmpty()) {
            return;
        }

        int compId = System.identityHashCode(component);
        PendingRequestTask pending = peekPendingTask(taskId);
        if (pending == null) {
            PendingRequestTask unbound = peekRecentUnboundTask(compId);
            if (unbound != null) {
                bindTaskToRequestTaskId(compId, unbound, taskId);
                pending = unbound;
            }
        }
        if (pending == null) {
            return;
        }

        // Refresh sub-app identity if component's appId/appName became available after attach
        if (pending.subAppId.isEmpty() || pending.subAppName.isEmpty()) {
            SubAppIdentity liveId = resolveLiveSubAppIdentity(component, fallbackIdentity);
            if (liveId.appId.isEmpty()) {
                liveId = extractSubAppIdentity(event, 0);
            }
            if (!liveId.appId.isEmpty()) {
                if (pending.subAppId.isEmpty()) {
                    pending.subAppId = liveId.appId;
                }
                if (pending.subAppName.isEmpty() && !liveId.appName.isEmpty()) {
                    pending.subAppName = liveId.appName;
                }
                reporter.onSubAppObserved(pending.subAppId, pending.subAppName);
            }
        }

        String state = optNonNullString(payload, "state");
        if ("headersReceived".equalsIgnoreCase(state)) {
            Map<String, String> hdrs = extractHeadersFromJson(payload.opt("header"));
            if (hdrs.isEmpty()) {
                hdrs = extractHeadersFromJson(payload.opt("headers"));
            }
            if (!hdrs.isEmpty()) {
                Map<String, String> merged = new LinkedHashMap<>(pending.earlyResponseHeaders);
                merged.putAll(hdrs);
                pending.earlyResponseHeaders = merged;
            }
            return;
        }
        if ("success".equalsIgnoreCase(state)
                || "fail".equalsIgnoreCase(state)
                || payload.has("statusCode")
                || payload.has("data")) {
            completePendingTaskFromJson(pending, payload, reporter);
        }
    }

    private boolean ensureJsRuntimeAttached(
            Object component,
            SubAppIdentity fallbackIdentity,
            EventReporter reporter
    ) {
        if (component == null || reporter == null
                || AppBrandJsRuntimeObserver.isRenderingLayerObject(component)) {
            return false;
        }
        return jsRuntimeObserver.ensureAttached(
                component,
                liveComp -> {
                    SubAppIdentity resolved = liveComp != null
                            ? resolveLiveSubAppIdentity(liveComp, fallbackIdentity)
                            : resolveFallbackSubAppIdentity(fallbackIdentity);
                    return new AppBrandJsRuntimeObserver.SubAppInfo(resolved.appId, resolved.appName);
                },
                reporter
        );
    }

    private SubAppIdentity resolveFallbackSubAppIdentity(SubAppIdentity fallbackIdentity) {
        String appId = fallbackIdentity != null ? fallbackIdentity.appId : "";
        String appName = fallbackIdentity != null ? fallbackIdentity.appName : "";
        if (!appId.isEmpty() && appName.isEmpty()) {
            String cachedName = knownSubAppNames.get(appId);
            if (cachedName != null) {
                appName = cachedName;
            }
        }
        return new SubAppIdentity(appId, appName);
    }

    private SubAppIdentity resolveLiveSubAppIdentity(Object component, SubAppIdentity fallbackIdentity) {
        SubAppIdentity live = extractSubAppIdentity(component, 0);
        String appId = !live.appId.isEmpty() ? live.appId
                : (fallbackIdentity != null ? fallbackIdentity.appId : "");
        String appName = !live.appName.isEmpty() ? live.appName
                : (fallbackIdentity != null ? fallbackIdentity.appName : "");
        if (!appId.isEmpty() && appName.isEmpty()) {
            String cachedName = knownSubAppNames.get(appId);
            if (cachedName != null) {
                appName = cachedName;
            }
        }
        return new SubAppIdentity(appId, appName);
    }

    private static InterceptorSlot findInterceptorSlot(Object candidate) {
        if (candidate == null) {
            return null;
        }
        Class<?> cls = candidate.getClass();
        Method getMethod = AppRuntimeContext.findMethodOrNull(cls, "getInterceptor");
        if (getMethod != null && getMethod.getReturnType().isInterface()) {
            Class<?> iface = getMethod.getReturnType();
            InterceptorMethods methods = inspectInterceptorInterface(iface);
            if (methods != null) {
                Field backing = findFieldByInterfaceType(cls, iface);
                Method setter = findSetInterceptorMethod(cls, iface);
                if (backing != null || setter != null) {
                    return new InterceptorSlot(iface, methods, backing, getMethod, setter);
                }
            }
        }
        // Fallback when getInterceptor() is renamed but component still exposes getAppId() + Interceptor field
        if (AppRuntimeContext.findMethodOrNull(cls, "getAppId") != null) {
            for (Field f : collectInstanceFields(cls)) {
                Class<?> ft = f.getType();
                if (!ft.isInterface() || isFrameworkClass(ft.getName())) {
                    continue;
                }
                InterceptorMethods methods = inspectInterceptorInterface(ft);
                if (methods != null) {
                    Method setter = findSetInterceptorMethod(cls, ft);
                    return new InterceptorSlot(ft, methods, f, getMethod, setter);
                }
            }
        }
        return null;
    }

    private static InterceptorMethods inspectInterceptorInterface(Class<?> iface) {
        if (iface == null || !iface.isInterface() || isFrameworkClass(iface.getName())) {
            return null;
        }
        Method preInvoke = null;
        Method postInvoke = null;
        Method onCallback = null;
        List<Method> dispatchCandidates = new ArrayList<>();

        Method[] declared;
        try {
            declared = iface.getMethods();
        } catch (Throwable ignored) {
            return null;
        }
        for (Method m : declared) {
            if (m.getDeclaringClass() == Object.class || Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) {
                continue;
            }
            Class<?>[] pt = m.getParameterTypes();
            Class<?> rt = m.getReturnType();
            if (pt.length == 5
                    && !pt[0].isPrimitive()
                    && pt[1] == String.class
                    && pt[2] == String.class
                    && pt[3] == int.class
                    && !pt[4].isPrimitive()
                    && pt[4] != String.class
                    && (rt == boolean.class || rt == Boolean.class)) {
                preInvoke = m;
            } else if (pt.length == 5
                    && !pt[0].isPrimitive()
                    && pt[1] == String.class
                    && pt[2] == String.class
                    && pt[3] == int.class
                    && pt[4] == String.class
                    && rt == void.class) {
                postInvoke = m;
            } else if (pt.length == 2
                    && pt[0] == int.class
                    && pt[1] == String.class
                    && rt == void.class) {
                onCallback = m;
            } else if (pt.length == 3
                    && !pt[0].isPrimitive()
                    && pt[0] != String.class
                    && !pt[1].isPrimitive()
                    && !pt[2].isPrimitive()
                    && pt[2] != String.class
                    && rt == void.class) {
                dispatchCandidates.add(m);
            }
        }
        if (preInvoke == null || dispatchCandidates.isEmpty()) {
            return null;
        }

        Class<?> proceedCbType = preInvoke.getParameterTypes()[4];
        Method onDispatch = null;
        for (Method cand : dispatchCandidates) {
            if (cand.getParameterTypes()[2] == proceedCbType) {
                onDispatch = cand;
                break;
            }
        }
        if (onDispatch == null) {
            for (Method cand : dispatchCandidates) {
                if (cand.getParameterTypes()[2].isInterface()) {
                    onDispatch = cand;
                    break;
                }
            }
        }
        if (onDispatch == null) {
            onDispatch = dispatchCandidates.get(0);
        }
        return new InterceptorMethods(preInvoke, postInvoke, onCallback, onDispatch);
    }

    private static Field findFieldByInterfaceType(Class<?> cls, Class<?> iface) {
        Field assignableFallback = null;
        for (Field f : collectInstanceFields(cls)) {
            Class<?> ft = f.getType();
            if (ft == iface) {
                return f;
            }
            if (assignableFallback == null && ft.isInterface() && ft.isAssignableFrom(iface)) {
                assignableFallback = f;
            }
        }
        return assignableFallback;
    }

    private static Method findSetInterceptorMethod(Class<?> cls, Class<?> iface) {
        Method named = AppRuntimeContext.findMethodOrNull(cls, "setInterceptor", iface);
        if (named != null) {
            return named;
        }
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                for (Method m : c.getDeclaredMethods()) {
                    if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 1 && pt[0] == iface && "setInterceptor".equals(m.getName())) {
                        m.setAccessible(true);
                        return m;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Object readCurrentInterceptor(Object component, InterceptorSlot slot) {
        if (slot.getInterceptorMethod != null) {
            try {
                slot.getInterceptorMethod.setAccessible(true);
                return slot.getInterceptorMethod.invoke(component);
            } catch (Throwable ignored) {
            }
        }
        if (slot.backingField != null) {
            try {
                slot.backingField.setAccessible(true);
                return slot.backingField.get(component);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static boolean writeInterceptorProxy(Object component, InterceptorSlot slot, Object proxy) {
        if (slot.setInterceptorMethod != null) {
            try {
                slot.setInterceptorMethod.setAccessible(true);
                slot.setInterceptorMethod.invoke(component, proxy);
                if (readCurrentInterceptor(component, slot) == proxy) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        if (slot.backingField != null) {
            try {
                slot.backingField.setAccessible(true);
                slot.backingField.set(component, proxy);
                return slot.backingField.get(component) == proxy;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static void invokeProceedCallback(Object proceedCb) throws Throwable {
        if (proceedCb == null) {
            return;
        }
        Method proceedMethod = findProceedNoArgVoidMethod(proceedCb.getClass());
        if (proceedMethod != null) {
            proceedMethod.setAccessible(true);
            ChainProxySupport.invokeTarget(proceedCb, proceedMethod, null);
        }
    }

    private static Method findProceedNoArgVoidMethod(Class<?> cls) {
        Method firstFallback = null;
        for (Class<?> iface : ChainProxySupport.collectAllInterfaces(cls)) {
            if (isFrameworkClass(iface.getName())) {
                continue;
            }
            try {
                for (Method m : iface.getMethods()) {
                    if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
                    if (m.getParameterTypes().length == 0 && m.getReturnType() == void.class) {
                        String mn = m.getName();
                        if ("proceed".equals(mn) || "a".equals(mn)) {
                            return m;
                        }
                        if (firstFallback == null) {
                            firstFallback = m;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (firstFallback != null) {
            return firstFallback;
        }
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                for (Method m : c.getDeclaredMethods()) {
                    if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
                    if (m.getParameterTypes().length == 0 && m.getReturnType() == void.class) {
                        String mn = m.getName();
                        if ("proceed".equals(mn) || "a".equals(mn)) {
                            return m;
                        }
                        if (firstFallback == null && !"finalize".equals(mn)) {
                            firstFallback = m;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return firstFallback;
    }

    private static boolean sameMethodSignature(Method a, Method b) {
        if (a == b) {
            return a != null;
        }
        if (a == null || b == null) {
            return false;
        }
        return a.getName().equals(b.getName())
                && Arrays.equals(a.getParameterTypes(), b.getParameterTypes());
    }

    private static Object defaultReturnValue(Class<?> returnType) {
        if (returnType == null || returnType == void.class || returnType == Void.class) {
            return null;
        }
        if (returnType == boolean.class) return Boolean.FALSE;
        if (returnType == int.class) return 0;
        if (returnType == long.class) return 0L;
        if (returnType == short.class) return (short) 0;
        if (returnType == byte.class) return (byte) 0;
        if (returnType == char.class) return '\0';
        if (returnType == float.class) return 0.0f;
        if (returnType == double.class) return 0.0d;
        return null;
    }

    private static String extractJsApiOrEventName(Object jsApiOrEvent) {
        if (jsApiOrEvent == null) {
            return "";
        }
        if (jsApiOrEvent instanceof String) {
            String s = ((String) jsApiOrEvent).trim();
            return looksLikeApiName(s) ? s : "";
        }

        // 1. Explicit getName()
        Object direct = AppRuntimeContext.invokeNoArg(jsApiOrEvent, "getName");
        if (direct instanceof String) {
            String s = ((String) direct).trim();
            if (looksLikeApiName(s)) {
                return s;
            }
        }

        // 2. Static NAME field (standard WeChat JsApi / JsApiEvent convention)
        Field staticName = AppRuntimeContext.findStaticFieldOrNull(jsApiOrEvent.getClass(), "NAME");
        if (staticName != null && staticName.getType() == String.class) {
            try {
                Object val = staticName.get(null);
                if (val instanceof String) {
                    String s = ((String) val).trim();
                    if (looksLikeApiName(s)) {
                        return s;
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        // 3. Instance String fields (e.g. superclass h.d in WeChat 8.0.79)
        String fallback = "";
        for (Field f : collectInstanceFields(jsApiOrEvent.getClass())) {
            if (f.getType() != String.class) continue;
            try {
                f.setAccessible(true);
                Object val = f.get(jsApiOrEvent);
                if (val instanceof String) {
                    String s = ((String) val).trim();
                    if (isPriorityJsApiOrEventName(s)) {
                        return s;
                    }
                    if (fallback.isEmpty() && looksLikeApiName(s)) {
                        fallback = s;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (isPriorityJsApiOrEventName(fallback)) {
            return fallback;
        }

        // 4. Zero-arg String-returning methods (e.g. superclass h.k() in WeChat 8.0.79)
        if (!Boolean.TRUE.equals(REFLECTION_GUARD.get())) {
            REFLECTION_GUARD.set(Boolean.TRUE);
            try {
                for (Class<?> c = jsApiOrEvent.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                    if (isFrameworkClass(c.getName())) continue;
                    Method[] ms;
                    try {
                        ms = c.getDeclaredMethods();
                    } catch (Throwable ignored) {
                        continue;
                    }
                    for (Method m : ms) {
                        if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
                        if (m.getParameterTypes().length != 0 || m.getReturnType() != String.class) continue;
                        String mn = m.getName();
                        if ("toString".equals(mn)) continue;
                        try {
                            m.setAccessible(true);
                            Object res = m.invoke(jsApiOrEvent);
                            if (res instanceof String) {
                                String s = ((String) res).trim();
                                if (isPriorityJsApiOrEventName(s)) {
                                    return s;
                                }
                                if (fallback.isEmpty() && looksLikeApiName(s)) {
                                    fallback = s;
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } finally {
                REFLECTION_GUARD.set(Boolean.FALSE);
            }
        }
        return fallback;
    }

    private static JSONObject extractJsApiEventPayload(Object event) {
        if (event == null) {
            return null;
        }
        JSONObject direct = tryCoerceJsonObject(event);
        if (direct != null) {
            return direct;
        }
        Object fromGetter = AppRuntimeContext.invokeNoArg(event, "getData");
        JSONObject getterObj = tryCoerceJsonObject(fromGetter);
        if (getterObj != null) {
            return getterObj;
        }

        // 1. Inspect instance fields first (zero side effects; covers p5.f String & p5.g Map)
        JSONObject fallback = null;
        for (Field f : collectInstanceFields(event.getClass())) {
            try {
                Class<?> ft = f.getType();
                if (ft != String.class && !Map.class.isAssignableFrom(ft) && ft != JSONObject.class) {
                    continue;
                }
                f.setAccessible(true);
                Object val = f.get(event);
                if (val == null) continue;
                JSONObject parsed = tryCoerceJsonObject(val);
                if (parsed == null) continue;
                if (hasRequestEventPayloadKeys(parsed)) {
                    return parsed;
                }
                if (fallback == null && parsed.length() > 0) {
                    fallback = parsed;
                }
            } catch (Throwable ignored) {
            }
        }
        if (fallback != null) {
            return fallback;
        }

        // 2. Fallback: zero-arg String / Map / JSONObject getter (e.g. p5.o() in WeChat 8.0.79)
        if (!Boolean.TRUE.equals(REFLECTION_GUARD.get())) {
            REFLECTION_GUARD.set(Boolean.TRUE);
            try {
                for (Class<?> c = event.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                    if (isFrameworkClass(c.getName())) continue;
                    Method[] ms;
                    try {
                        ms = c.getDeclaredMethods();
                    } catch (Throwable ignored) {
                        continue;
                    }
                    for (Method m : ms) {
                        if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
                        if (m.getParameterTypes().length != 0) continue;
                        Class<?> rt = m.getReturnType();
                        if (rt != String.class && !Map.class.isAssignableFrom(rt) && rt != JSONObject.class) {
                            continue;
                        }
                        if ("toString".equals(m.getName()) || "getName".equals(m.getName())) {
                            continue;
                        }
                        try {
                            m.setAccessible(true);
                            Object res = m.invoke(event);
                            JSONObject parsed = tryCoerceJsonObject(res);
                            if (parsed == null) continue;
                            if (hasRequestEventPayloadKeys(parsed)) {
                                return parsed;
                            }
                            if (fallback == null && parsed.length() > 0) {
                                fallback = parsed;
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } finally {
                REFLECTION_GUARD.set(Boolean.FALSE);
            }
        }
        return fallback;
    }

    private static boolean hasRequestEventPayloadKeys(JSONObject obj) {
        return obj != null && (obj.has("requestTaskId")
                || obj.has("state")
                || obj.has("statusCode")
                || obj.has("header")
                || obj.has("headers"));
    }

    private static boolean isPriorityJsApiOrEventName(String s) {
        if (s == null || s.isEmpty()) return false;
        return REQUEST_JSAPI_NAMES.contains(s)
                || "onRequestTaskStateChange".equals(s)
                || s.contains("RequestTask");
    }

    private static boolean looksLikeApiName(String s) {
        if (s == null || s.length() < 2 || s.length() > 80) return false;
        if (s.startsWith("{") || s.startsWith("[") || s.contains("://") || s.contains(" ")) {
            return false;
        }
        return API_NAME_PATTERN.matcher(s).matches();
    }

    private static boolean isRequestCreateJsApiName(String name) {
        return name != null && REQUEST_CREATE_JSAPI_NAMES.contains(name);
    }

    private static boolean looksLikeHttpUrl(String s) {
        if (s == null) return false;
        String lower = s.trim().toLowerCase(Locale.US);
        return lower.startsWith("https://") || lower.startsWith("http://");
    }

    static boolean isFailureErrMsg(String errMsg) {
        if (errMsg == null || errMsg.isEmpty()) {
            return false;
        }
        String lower = errMsg.trim().toLowerCase(Locale.US);
        if (lower.isEmpty() || lower.endsWith(":ok") || "ok".equals(lower)) {
            return false;
        }
        return lower.contains("fail")
                || lower.contains("error")
                || lower.contains("cancel")
                || lower.contains("abort");
    }

    private static String optNonNullString(JSONObject obj, String key) {
        if (obj == null || key == null || obj.isNull(key)) {
            return "";
        }
        Object val = obj.opt(key);
        if (val == null || val == JSONObject.NULL) {
            return "";
        }
        String s = String.valueOf(val).trim();
        return "null".equalsIgnoreCase(s) ? "" : s;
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
        String state = optNonNullString(payload, "state");
        if ("headersReceived".equalsIgnoreCase(state)) {
            Map<String, String> hdrs = extractHeadersFromJson(payload.opt("header"));
            if (hdrs.isEmpty()) {
                hdrs = extractHeadersFromJson(payload.opt("headers"));
            }
            if (!hdrs.isEmpty()) {
                Map<String, String> merged = new LinkedHashMap<>(task.earlyResponseHeaders);
                merged.putAll(hdrs);
                task.earlyResponseHeaders = merged;
            }
            return;
        }
        removePendingTask(task.taskId);
        if (task.resolvedTaskId != null && !task.resolvedTaskId.equals(task.taskId)) {
            removePendingTask(task.resolvedTaskId);
        }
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
        } else if (dataObj instanceof ByteBuffer) {
            byte[] bufBytes = readByteBufferSafely((ByteBuffer) dataObj, CapturePipeline.MAX_BINARY_CAPTURE_BYTES);
            respBody = encodeResponseBytes(bufBytes, findHeaderIgnoreCase(respHeaders, "content-type"));
        } else if (dataObj != null && dataObj != JSONObject.NULL) {
            respBody = String.valueOf(dataObj);
        }

        String errMsg = optNonNullString(payload, "errMsg");
        boolean failed = "fail".equalsIgnoreCase(state) || isFailureErrMsg(errMsg);
        String error = failed ? (!errMsg.isEmpty() ? errMsg : "request-failed") : "";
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
        if (task == null || !task.completed.compareAndSet(false, true)) {
            return;
        }
        removePendingTask(task.taskId);
        if (task.resolvedTaskId != null && !task.resolvedTaskId.equals(task.taskId)) {
            removePendingTask(task.resolvedTaskId);
        }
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
        String url = optNonNullString(params, "url");
        if (url.isEmpty()) {
            return null;
        }
        String method = optNonNullString(params, "method").toUpperCase(Locale.US);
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
        } else if (dataObj instanceof ByteBuffer) {
            byte[] bufBytes = readByteBufferSafely((ByteBuffer) dataObj, CapturePipeline.MAX_BINARY_CAPTURE_BYTES);
            reqBody = CapturePipeline.encodeBinaryBody(bufBytes, CapturePipeline.MAX_BINARY_CAPTURE_BYTES);
        } else if (dataObj != null && dataObj != JSONObject.NULL) {
            reqBody = String.valueOf(dataObj);
        }

        String taskId = optNonNullString(params, "requestTaskId");
        boolean explicitTaskId = !taskId.isEmpty();
        if (taskId.isEmpty() && rawArgs != null) {
            for (Object a : rawArgs) {
                if (a instanceof String) {
                    String s = ((String) a).trim();
                    if (!s.isEmpty() && !s.startsWith("{") && !s.startsWith("http") && s.length() <= 64) {
                        taskId = s;
                        explicitTaskId = true;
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
                explicitTaskId,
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
            } else if (arg instanceof ByteBuffer) {
                byte[] bufBytes = readByteBufferSafely((ByteBuffer) arg, CapturePipeline.MAX_BINARY_CAPTURE_BYTES);
                body = CapturePipeline.encodeBinaryBody(bufBytes, CapturePipeline.MAX_BINARY_CAPTURE_BYTES);
            }
        }
        if (url.isEmpty()) {
            return null;
        }
        boolean explicitTaskId = !taskId.isEmpty();
        if (taskId.isEmpty()) {
            taskId = "syn-" + syntheticTaskSeq.getAndIncrement();
        }
        String reqCt = findHeaderIgnoreCase(headers, "content-type");
        return new PendingRequestTask(
                taskId,
                explicitTaskId,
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
        return extractSubAppIdentity(obj, depth, Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private SubAppIdentity extractSubAppIdentity(Object obj, int depth, Set<Object> visited) {
        if (obj == null || depth > 3 || !visited.add(obj)) {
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

        // 2. Direct field scan (wx[a-f0-9]{16} or appId/appName/brandName/wxaName)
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
                            && (fn.contains("appname") || fn.contains("brandname")
                                || fn.contains("wxaname") || fn.contains("nickname"))) {
                        appName = s;
                    }
                } else if (!val.getClass().isPrimitive() && !isFrameworkClass(val.getClass().getName())) {
                    String cn = val.getClass().getName().toLowerCase(Locale.US);
                    if (cn.contains("runtime") || cn.contains("config") || cn.contains("component")
                            || cn.contains("appbrand")) {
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
                SubAppIdentity nested = extractSubAppIdentity(sub, depth + 1, visited);
                if (appId.isEmpty() && !nested.appId.isEmpty()) {
                    appId = nested.appId;
                }
                if (appName.isEmpty() && !nested.appName.isEmpty()) {
                    appName = nested.appName;
                }
            }
        }
        if (!appId.isEmpty()) {
            if (!appName.isEmpty()) {
                knownSubAppNames.put(appId, appName);
            } else {
                String cached = knownSubAppNames.get(appId);
                if (cached != null) {
                    appName = cached;
                }
            }
        }
        return new SubAppIdentity(appId, appName);
    }

    private static byte[] readByteBufferSafely(ByteBuffer buffer, int maxBytes) {
        if (buffer == null) {
            return new byte[0];
        }
        try {
            ByteBuffer dup = buffer.duplicate();
            int len = Math.min(dup.remaining(), maxBytes);
            if (len <= 0) {
                return new byte[0];
            }
            byte[] out = new byte[len];
            dup.get(out);
            return out;
        } catch (Throwable ignored) {
            return new byte[0];
        }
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
            pendingTasks.put(task.resolvedTaskId, task);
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

    private void putPendingCallbackTask(int compId, int callbackId, PendingRequestTask task) {
        if (task == null) return;
        synchronized (pendingLock) {
            pendingByCallback.put(compId + ":" + callbackId, task);
        }
    }

    private PendingRequestTask peekPendingCallbackTask(int compId, int callbackId) {
        synchronized (pendingLock) {
            return pendingByCallback.get(compId + ":" + callbackId);
        }
    }

    private PendingRequestTask removePendingCallbackTask(int compId, int callbackId) {
        synchronized (pendingLock) {
            return pendingByCallback.remove(compId + ":" + callbackId);
        }
    }

    private void putLastUnboundTask(int compId, PendingRequestTask task) {
        if (task == null) return;
        synchronized (pendingLock) {
            lastUnboundTaskByComponent.put(compId, task);
        }
    }

    private PendingRequestTask peekRecentUnboundTask(int compId) {
        long now = System.currentTimeMillis();
        synchronized (pendingLock) {
            PendingRequestTask task = lastUnboundTaskByComponent.get(compId);
            if (task == null || task.completed.get()) {
                return null;
            }
            if ((now - task.startMs) > UNBOUND_MATCH_WINDOW_MS) {
                lastUnboundTaskByComponent.remove(compId);
                return null;
            }
            return task;
        }
    }

    private void bindTaskToRequestTaskId(int compId, PendingRequestTask task, String realTaskId) {
        if (task == null || realTaskId == null || realTaskId.isEmpty()) {
            return;
        }
        synchronized (pendingLock) {
            String prev = task.resolvedTaskId;
            if (!realTaskId.equals(prev)) {
                if (prev != null && pendingTasks.get(prev) == task) {
                    pendingTasks.remove(prev);
                }
                task.resolvedTaskId = realTaskId;
            }
            pendingTasks.put(realTaskId, task);
            if (lastUnboundTaskByComponent.get(compId) == task) {
                lastUnboundTaskByComponent.remove(compId);
            }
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
        } else if (raw instanceof String) {
            JSONObject parsed = parseJsonQuietly((String) raw);
            if (parsed != null) {
                return extractHeadersFromJson(parsed);
            }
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
        return new String(raw, 0, cap, StandardCharsets.UTF_8);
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
