package com.aha.zygisk.probe;

import com.aha.zygisk.bridge.HostClientRegistry;
import com.aha.zygisk.capture.CaptureObservationScope;
import com.aha.zygisk.capture.CapturePipeline;
import com.aha.zygisk.capture.CaptureRecord;
import com.aha.zygisk.capture.EndpointNormalizer;
import com.aha.zygisk.runtime.AppRuntimeContext;
import com.aha.zygisk.runtime.ChainProxySupport;
import com.aha.zygisk.runtime.ObjectGraphScanner;
import com.aha.zygisk.runtime.RuntimeLogger;
import com.aha.zygisk.runtime.WeakIdentitySet;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.net.ProxySelector;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;

import javax.net.SocketFactory;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Pure-Java zero-ART-hook OkHttp responsibility-chain probe supporting both standard
 * {@code okhttp3.OkHttpClient} and R8-obfuscated OkHttp builds.
 *
 * <p>Discovers live OkHttp clients (via bounded {@link ObjectGraphScanner} traversal and
 * {@link HostClientRegistry}), resolves the interceptor list and {@code Interceptor} interface
 * via standard names or generic/structural type signatures, atomically appends a JDK dynamic
 * {@link java.lang.reflect.Proxy} interceptor via {@link ChainProxySupport}, skips noisy traffic
 * on the hot path, and reads response bodies non-destructively via {@code peekBody(long)} or
 * {@code BufferedSource.peek()} so the host stream is never consumed.
 */
public final class OkHttpNetworkProbe implements NetworkProbe {

    private static final int MAX_REQUEST_BODY_BYTES = 64 * 1024;
    private static final int MAX_RESPONSE_BODY_BYTES = 128 * 1024;
    private static final int MAX_DESCRIPTOR_CACHE_SIZE = 512;
    private static final int MAX_CLASS_CACHE_SIZE = 2048;

    private static final Set<String> HTTP_METHODS = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS", "TRACE", "CONNECT")
    ));

    private static final ConcurrentHashMap<Class<?>, Boolean> CLASS_OKHTTP_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Class<?>, ChainDescriptor> CHAIN_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Class<?>, RequestDescriptor> REQUEST_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Class<?>, ResponseDescriptor> RESPONSE_CACHE = new ConcurrentHashMap<>();

    private final WeakIdentitySet<Object> attachedClients = new WeakIdentitySet<>();
    private final CopyOnWriteArrayList<ObjectGraphScanner.RootProvider> rootProviders =
            new CopyOnWriteArrayList<>();
    private volatile String lastScanSummary = "none";

    public String getLastScanSummary() {
        return lastScanSummary;
    }

    public void addRootProvider(ObjectGraphScanner.RootProvider provider) {
        if (provider != null) {
            rootProviders.addIfAbsent(provider);
        }
    }

    @Override
    public String name() {
        return "okhttp";
    }

    @Override
    public AttachResult scanAndAttach(
            AppRuntimeContext context,
            CapturePipeline pipeline,
            HostClientRegistry registry
    ) {
        if (context == null || pipeline == null || registry == null) {
            return new AttachResult(0, 0, "missing-context");
        }

        List<Object> candidates = new ArrayList<>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());

        // 1. Pick up clients already discovered by RetrofitNetworkProbe or other providers
        for (HostClientRegistry.ClientEntry entry : registry.getAll(HostClientRegistry.ClientType.OKHTTP)) {
            if (entry.instance != null && seen.add(entry.instance)) {
                candidates.add(entry.instance);
            }
        }

        // 2. Bounded BFS scan from Application and custom root providers (with host static-class support)
        List<ObjectGraphScanner.NamedRoot> roots = new ArrayList<>();
        if (context.getApplication() != null) {
            roots.add(new ObjectGraphScanner.NamedRoot("app", context.getApplication()));
        }
        for (ObjectGraphScanner.RootProvider provider : rootProviders) {
            try {
                List<ObjectGraphScanner.NamedRoot> extra = provider.collectRoots(context);
                if (extra != null) {
                    roots.addAll(extra);
                }
            } catch (Throwable ignored) {
            }
        }

        if (!roots.isEmpty()) {
            ObjectGraphScanner.ScanBudget budget = buildProbeScanBudget(context);
            ObjectGraphScanner.ScanResult scan = ObjectGraphScanner.scanRoots(
                    roots,
                    OkHttpNetworkProbe::isOkHttpClient,
                    budget
            );
            lastScanSummary = "visited=" + scan.visitedNodes
                    + "/static=" + scan.staticClassesScanned
                    + "/stop=" + scan.stopReason;
            for (ObjectGraphScanner.Match match : scan.matches) {
                if (match.value != null && seen.add(match.value)) {
                    candidates.add(match.value);
                }
            }
        } else {
            lastScanSummary = "no-roots";
        }

        int newlyAttached = 0;
        for (Object client : candidates) {
            if (attachClient(client, context, pipeline, registry)) {
                newlyAttached++;
            }
        }
        return new AttachResult(candidates.size(), newlyAttached, "okhttp-scan");
    }

    static ObjectGraphScanner.ScanBudget buildProbeScanBudget(AppRuntimeContext context) {
        return ObjectGraphScanner.ScanBudget.defaults()
                .withAllNonFrameworkStatics(ObjectGraphScanner.ScanBudget.DEFAULT_MAX_STATIC_CLASSES);
    }

    /**
     * Attaches a pure-Java observing interceptor to a single {@code OkHttpClient} instance
     * (standard or R8-obfuscated).
     *
     * @return {@code true} if newly attached, {@code false} if already attached or incompatible.
     */
    public boolean attachClient(
            Object client,
            AppRuntimeContext context,
            CapturePipeline pipeline,
            HostClientRegistry registry
    ) {
        if (client == null || pipeline == null) {
            return false;
        }
        if (registry != null) {
            registry.register(HostClientRegistry.ClientType.OKHTTP, client.getClass().getSimpleName(), client);
        }
        if (attachedClients.contains(client)) {
            return false;
        }

        ClassLoader fallbackCl = context != null ? context.getClassLoader() : client.getClass().getClassLoader();
        InterceptorSlot slot = resolveInterceptorSlot(client, fallbackCl);
        if (slot == null || slot.listField == null || slot.interceptorIface == null
                || !slot.interceptorIface.isInterface()) {
            RuntimeLogger.w("OkHttpNetworkProbe failed to attach to " + client.getClass().getName()
                    + ": reason=no-interceptor-slot");
            return false;
        }

        final String procName = context != null ? context.getProcessName() : "";
        final String pkgName = context != null ? context.getPackageName() : "";
        final WeakReference<Object> clientWeakRef = new WeakReference<>(client);

        Object anchor = new Object();
        Object proxyInterceptor = ChainProxySupport.wrapWithInterfaces(
                anchor,
                new Class<?>[]{slot.interceptorIface},
                (target, method, args) -> {
                    if (args != null && args.length == 1 && args[0] != null) {
                        return handleInterceptCall(args[0], procName, pkgName, pipeline, registry, clientWeakRef);
                    }
                    return ChainProxySupport.invokeTarget(target, method, args);
                },
                fallbackCl
        );
        if (proxyInterceptor == null) {
            RuntimeLogger.w("OkHttpNetworkProbe failed to attach to " + client.getClass().getName()
                    + ": reason=proxy-wrap-failed (iface=" + slot.interceptorIface.getName() + ")");
            return false;
        }

        ChainProxySupport.ReplaceResult res = ChainProxySupport.appendWithCopyOnWriteList(
                client,
                slot.listField,
                proxyInterceptor,
                ChainProxySupport::isManagedProxy
        );
        if (res.success) {
            attachedClients.add(client);
            if (registry != null) {
                registry.recordInterceptorCount(HostClientRegistry.ClientType.OKHTTP, client, res.totalElements);
            }
            if (res.replacedCount > 0) {
                RuntimeLogger.i("OkHttpNetworkProbe attached to " + client.getClass().getName()
                        + " (slot=" + slot.listField.getName()
                        + ", iface=" + slot.interceptorIface.getName()
                        + ", totalInterceptors=" + res.totalElements + ")");
                return true;
            }
        } else {
            RuntimeLogger.w("OkHttpNetworkProbe failed to attach to " + client.getClass().getName()
                    + ": reason=" + res.detail + " (slot=" + slot.listField.getName() + ")");
        }
        return false;
    }

    /**
     * Recognizes standard {@code okhttp3.OkHttpClient}, shaded clients, and R8-obfuscated
     * OkHttpClient instances via structural field/interface analysis while rejecting unrelated
     * framework and application objects.
     */
    public static boolean isOkHttpClient(Object candidate) {
        if (candidate == null) {
            return false;
        }
        Class<?> cls = candidate.getClass();
        Boolean cached = CLASS_OKHTTP_CACHE.get(cls);
        if (cached != null) {
            return cached;
        }
        String name = cls.getName();
        if ("okhttp3.OkHttpClient".equals(name) || AppRuntimeContext.matchesHierarchy(cls, "okhttp3.OkHttpClient")) {
            cacheOkHttpClass(cls, true);
            return true;
        }
        if (isFrameworkClass(name)) {
            cacheOkHttpClass(cls, false);
            return false;
        }

        // Fast path: standard unobfuscated/shaded OkHttpClient
        Field namedInterceptors = AppRuntimeContext.findFieldOrNull(cls, "interceptors");
        if (namedInterceptors != null
                && !Modifier.isStatic(namedInterceptors.getModifiers())
                && List.class.isAssignableFrom(namedInterceptors.getType())
                && hasSingleArgMethodNamed(cls, "newCall")) {
            cacheOkHttpClass(cls, true);
            return true;
        }

        // Structural path for R8-obfuscated OkHttpClient
        List<Field> listFields = new ArrayList<>();
        int networkSignals = 0;
        boolean hasDispatcherLike = false;

        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            Field[] fields;
            try {
                fields = c.getDeclaredFields();
            } catch (Throwable ignored) {
                continue;
            }
            for (Field f : fields) {
                if (Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                Class<?> ft = f.getType();
                if (List.class.isAssignableFrom(ft)) {
                    listFields.add(f);
                } else if (SocketFactory.class.isAssignableFrom(ft)
                        || SSLSocketFactory.class.isAssignableFrom(ft)
                        || HostnameVerifier.class.isAssignableFrom(ft)
                        || X509TrustManager.class.isAssignableFrom(ft)
                        || ProxySelector.class.isAssignableFrom(ft)
                        || java.net.Proxy.class.isAssignableFrom(ft)) {
                    networkSignals++;
                } else if (!hasDispatcherLike && !ft.isPrimitive() && !isFrameworkClass(ft.getName())) {
                    if (classHasExecutorServiceField(ft)) {
                        hasDispatcherLike = true;
                        networkSignals++;
                    }
                }
            }
        }

        if (listFields.size() < 2) {
            cacheOkHttpClass(cls, false);
            return false;
        }

        boolean hasSingleMethodFactoryIface = implementsCallFactoryInterface(cls);
        boolean hasCallFactoryMethod = hasSingleMethodFactoryIface || hasStructuralCallFactoryMethod(cls);
        if (!hasCallFactoryMethod || (networkSignals < 2 && !hasSingleMethodFactoryIface)) {
            cacheOkHttpClass(cls, false);
            return false;
        }

        boolean hasInterceptorList = false;
        for (Field f : listFields) {
            if (resolveInterceptorInterfaceFromField(candidate, f) != null) {
                hasInterceptorList = true;
                break;
            }
        }
        if (!hasInterceptorList) {
            hasInterceptorList = findInterceptorInterfaceViaBuilder(cls) != null;
        }
        if (!hasInterceptorList) {
            // Only cache false when lists are non-empty or generic-typed; avoid caching if a raw
            // list simply happened to be empty on a partial instance.
            if (networkSignals < 2) {
                cacheOkHttpClass(cls, false);
            }
            return false;
        }

        cacheOkHttpClass(cls, true);
        return true;
    }

    private static void cacheOkHttpClass(Class<?> cls, boolean value) {
        if (CLASS_OKHTTP_CACHE.size() >= MAX_CLASS_CACHE_SIZE) {
            CLASS_OKHTTP_CACHE.clear();
        }
        CLASS_OKHTTP_CACHE.put(cls, value);
    }

    private static boolean classHasExecutorServiceField(Class<?> cls) {
        try {
            for (Field f : cls.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers())
                        && ExecutorService.class.isAssignableFrom(f.getType())) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean implementsCallFactoryInterface(Class<?> cls) {
        for (Class<?> iface : ChainProxySupport.collectAllInterfaces(cls)) {
            if (isFrameworkClass(iface.getName())) {
                continue;
            }
            if ("okhttp3.Call$Factory".equals(iface.getName())) {
                return true;
            }
            Method sam = findSingleAbstractMethod(iface);
            if (sam != null && sam.getParameterTypes().length == 1) {
                Class<?> param = sam.getParameterTypes()[0];
                Class<?> ret = sam.getReturnType();
                if (isNonFrameworkObjectType(param) && isNonFrameworkObjectType(ret)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasStructuralCallFactoryMethod(Class<?> cls) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            Method[] methods;
            try {
                methods = c.getDeclaredMethods();
            } catch (Throwable ignored) {
                continue;
            }
            for (Method m : methods) {
                if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) {
                    continue;
                }
                if (m.getParameterTypes().length == 1) {
                    Class<?> param = m.getParameterTypes()[0];
                    Class<?> ret = m.getReturnType();
                    if (isNonFrameworkObjectType(param) && isNonFrameworkObjectType(ret) && ret != cls) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean hasSingleArgMethodNamed(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            Method[] methods;
            try {
                methods = c.getDeclaredMethods();
            } catch (Throwable ignored) {
                continue;
            }
            for (Method m : methods) {
                if (name.equals(m.getName()) && m.getParameterTypes().length == 1) {
                    return true;
                }
            }
        }
        return false;
    }

    private static final class InterceptorSlot {
        final Field listField;
        final Class<?> interceptorIface;

        InterceptorSlot(Field listField, Class<?> interceptorIface) {
            this.listField = listField;
            this.interceptorIface = interceptorIface;
        }
    }

    private static InterceptorSlot resolveInterceptorSlot(Object client, ClassLoader fallbackCl) {
        Class<?> clientCls = client.getClass();

        // 1. Fast path: standard "interceptors" field
        Field named = AppRuntimeContext.findFieldOrNull(clientCls, "interceptors");
        if (named != null && !Modifier.isStatic(named.getModifiers())
                && List.class.isAssignableFrom(named.getType())) {
            Class<?> iface = resolveStandardInterceptorInterface(client, named, fallbackCl);
            if (iface != null) {
                return new InterceptorSlot(named, iface);
            }
        }

        // 2. Obfuscated path: inspect all non-static List fields in declared order (covering both
        //    interceptors and networkInterceptors, even when R8 strips generic signatures on an empty list).
        List<Field> listFields = new ArrayList<>();
        for (Class<?> c = clientCls; c != null && c != Object.class; c = c.getSuperclass()) {
            Field[] fields;
            try {
                fields = c.getDeclaredFields();
            } catch (Throwable ignored) {
                continue;
            }
            for (Field f : fields) {
                if (!Modifier.isStatic(f.getModifiers()) && List.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    listFields.add(f);
                }
            }
        }

        InterceptorSlot genericSlot = null;
        InterceptorSlot runtimeSlot = null;
        Field firstEmptyListField = null;

        for (Field f : listFields) {
            Class<?> genericIface = extractGenericListInterface(f);
            if (genericSlot == null && genericIface != null && isInterceptorInterface(genericIface)) {
                genericSlot = new InterceptorSlot(f, genericIface);
            }
            List<Object> existing = ChainProxySupport.snapshotListField(client, f);
            if (existing.isEmpty()) {
                if (firstEmptyListField == null) {
                    firstEmptyListField = f;
                }
            } else if (runtimeSlot == null) {
                for (Object elem : existing) {
                    if (elem == null) continue;
                    for (Class<?> iface : ChainProxySupport.collectAllInterfaces(elem.getClass())) {
                        if (isInterceptorInterface(iface)) {
                            runtimeSlot = new InterceptorSlot(f, iface);
                            break;
                        }
                    }
                    if (runtimeSlot != null) break;
                }
            }
        }

        // If "interceptors" kept its name, attach to it using any discovered Interceptor interface
        if (named != null && !Modifier.isStatic(named.getModifiers())
                && List.class.isAssignableFrom(named.getType())) {
            Class<?> recovered = genericSlot != null ? genericSlot.interceptorIface
                    : (runtimeSlot != null ? runtimeSlot.interceptorIface : findInterceptorInterfaceViaBuilder(clientCls));
            if (recovered != null) {
                return new InterceptorSlot(named, recovered);
            }
        }

        if (genericSlot != null) {
            return genericSlot;
        }
        if (runtimeSlot != null) {
            return runtimeSlot;
        }
        // Fallback when both interceptor lists are empty and generic signatures were erased:
        // recover Interceptor interface from Builder.addInterceptor(I) and attach to the first empty List
        // (protocols & connectionSpecs are always non-empty on live OkHttpClient instances).
        if (firstEmptyListField != null) {
            Class<?> builderIface = findInterceptorInterfaceViaBuilder(clientCls);
            if (builderIface != null) {
                return new InterceptorSlot(firstEmptyListField, builderIface);
            }
        }
        return null;
    }

    private static Class<?> findInterceptorInterfaceViaBuilder(Class<?> clientCls) {
        List<Class<?>> builderCandidates = new ArrayList<>();
        try {
            for (Class<?> nested : clientCls.getDeclaredClasses()) {
                if (!nested.isInterface() && !nested.isEnum() && !isFrameworkClass(nested.getName())) {
                    builderCandidates.add(nested);
                }
            }
        } catch (Throwable ignored) {
        }
        // Also check 0-arg methods like newBuilder() returning a Builder type
        try {
            for (Method m : clientCls.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers()) && m.getParameterTypes().length == 0) {
                    Class<?> ret = m.getReturnType();
                    if (isNonFrameworkObjectType(ret) && !ret.isInterface() && !ret.isEnum()
                            && ret != clientCls && !builderCandidates.contains(ret)) {
                        builderCandidates.add(ret);
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        for (Class<?> builderCls : builderCandidates) {
            try {
                for (Method m : builderCls.getDeclaredMethods()) {
                    if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
                    if (m.getParameterTypes().length != 1) continue;
                    Class<?> param = m.getParameterTypes()[0];
                    if (param.isInterface() && isInterceptorInterface(param)) {
                        return param;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Class<?> resolveStandardInterceptorInterface(
            Object client,
            Field interceptorsField,
            ClassLoader fallbackCl
    ) {
        ClassLoader cl = client.getClass().getClassLoader();
        if (cl == null) cl = fallbackCl;

        // 1. Sibling Interceptor interface in same enclosing/package namespace
        String clsName = client.getClass().getName();
        int dollar = clsName.lastIndexOf('$');
        if (dollar > 0) {
            Class<?> sibling = AppRuntimeContext.findClassOrNull(clsName.substring(0, dollar + 1) + "Interceptor", cl);
            if (sibling != null && sibling.isInterface()) return sibling;
        }
        int dot = clsName.lastIndexOf('.');
        if (dot > 0) {
            Class<?> sibling = AppRuntimeContext.findClassOrNull(clsName.substring(0, dot + 1) + "Interceptor", cl);
            if (sibling != null && sibling.isInterface()) return sibling;
        }

        // 2. Standard okhttp3.Interceptor
        Class<?> std = AppRuntimeContext.findClassOrNull("okhttp3.Interceptor", cl);
        if (std != null && std.isInterface()) {
            return std;
        }

        // 3. Generic List<I> parameter or existing elements' interfaces
        return resolveInterceptorInterfaceFromField(client, interceptorsField);
    }

    private static Class<?> resolveInterceptorInterfaceFromField(Object client, Field listField) {
        // 1. Generic signature List<I> (works even when the list is currently empty!)
        Class<?> genericIface = extractGenericListInterface(listField);
        if (genericIface != null && isInterceptorInterface(genericIface)) {
            return genericIface;
        }

        // 2. Runtime elements in the list
        List<Object> existing = ChainProxySupport.snapshotListField(client, listField);
        for (Object elem : existing) {
            if (elem == null) continue;
            for (Class<?> iface : ChainProxySupport.collectAllInterfaces(elem.getClass())) {
                if (isInterceptorInterface(iface)) {
                    return iface;
                }
            }
        }
        return null;
    }

    private static Class<?> extractGenericListInterface(Field listField) {
        try {
            Type generic = listField.getGenericType();
            if (!(generic instanceof ParameterizedType)) {
                return null;
            }
            Type[] args = ((ParameterizedType) generic).getActualTypeArguments();
            if (args == null || args.length != 1) {
                return null;
            }
            Type arg = args[0];
            if (arg instanceof WildcardType) {
                Type[] upper = ((WildcardType) arg).getUpperBounds();
                if (upper != null && upper.length > 0) {
                    arg = upper[0];
                }
            }
            if (arg instanceof Class<?>) {
                Class<?> c = (Class<?>) arg;
                return c.isInterface() ? c : null;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Verifies whether an interface matches the OkHttp {@code Interceptor} contract:
     * a single abstract method {@code Response intercept(Chain)} where {@code Chain} exposes
     * a 0-arg {@code Request} accessor and a 1-arg {@code (Request) -> Response} proceed method.
     */
    static boolean isInterceptorInterface(Class<?> iface) {
        if (iface == null || !iface.isInterface() || isFrameworkClass(iface.getName())) {
            return false;
        }
        if ("okhttp3.Interceptor".equals(iface.getName())) {
            return true;
        }
        Method sam = findSingleAbstractMethod(iface);
        if (sam == null || sam.getParameterTypes().length != 1) {
            return false;
        }
        if ("intercept".equals(sam.getName())) {
            return true;
        }
        Class<?> chainType = sam.getParameterTypes()[0];
        Class<?> respType = sam.getReturnType();
        if (!isNonFrameworkObjectType(chainType) || !isNonFrameworkObjectType(respType)) {
            return false;
        }
        return looksLikeChainType(chainType, respType);
    }

    private static boolean looksLikeChainType(Class<?> chainType, Class<?> expectedRespType) {
        List<Method> zeroArgMethods = new ArrayList<>();
        List<Method> oneArgMethods = new ArrayList<>();
        collectHierarchyMethods(chainType, zeroArgMethods, oneArgMethods);

        for (Method proceedCandidate : oneArgMethods) {
            Class<?> ret = proceedCandidate.getReturnType();
            if (!expectedRespType.isAssignableFrom(ret) && !ret.isAssignableFrom(expectedRespType)) {
                continue;
            }
            Class<?> reqParam = proceedCandidate.getParameterTypes()[0];
            if (!isNonFrameworkObjectType(reqParam)) {
                continue;
            }
            for (Method reqCandidate : zeroArgMethods) {
                Class<?> reqRet = reqCandidate.getReturnType();
                if (reqParam.isAssignableFrom(reqRet) || reqRet.isAssignableFrom(reqParam)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Method findSingleAbstractMethod(Class<?> iface) {
        Method found = null;
        try {
            for (Method m : iface.getMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic() || m.isBridge()) {
                    continue;
                }
                if (isObjectMethod(m)) {
                    continue;
                }
                if (Modifier.isAbstract(m.getModifiers())) {
                    if (found != null) {
                        return null;
                    }
                    found = m;
                }
            }
        } catch (Throwable ignored) {
            return null;
        }
        return found;
    }

    private static boolean isObjectMethod(Method m) {
        String name = m.getName();
        int params = m.getParameterTypes().length;
        return (params == 0 && ("toString".equals(name) || "hashCode".equals(name)))
                || (params == 1 && "equals".equals(name) && m.getParameterTypes()[0] == Object.class);
    }

    private static void collectHierarchyMethods(
            Class<?> cls,
            List<Method> zeroArgOut,
            List<Method> oneArgOut
    ) {
        Set<Class<?>> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        collectHierarchyMethodsRec(cls, visited, zeroArgOut, oneArgOut);
    }

    private static void collectHierarchyMethodsRec(
            Class<?> cls,
            Set<Class<?>> visited,
            List<Method> zeroArgOut,
            List<Method> oneArgOut
    ) {
        if (cls == null || cls == Object.class || !visited.add(cls)) {
            return;
        }
        try {
            for (Method m : cls.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic() || m.isBridge() || isObjectMethod(m)) {
                    continue;
                }
                int pc = m.getParameterTypes().length;
                if (pc == 0) {
                    zeroArgOut.add(m);
                } else if (pc == 1) {
                    oneArgOut.add(m);
                }
            }
        } catch (Throwable ignored) {
        }
        collectHierarchyMethodsRec(cls.getSuperclass(), visited, zeroArgOut, oneArgOut);
        for (Class<?> iface : cls.getInterfaces()) {
            collectHierarchyMethodsRec(iface, visited, zeroArgOut, oneArgOut);
        }
    }

    // ---------------- Hot-path Intercept Execution with Cached Structural Descriptors ----------------

    private Object handleInterceptCall(
            Object chain,
            String processName,
            String packageName,
            CapturePipeline pipeline,
            HostClientRegistry registry,
            WeakReference<Object> clientWeakRef
    ) throws Throwable {
        ChainDescriptor chainDesc = resolveChainDescriptor(chain.getClass());
        if (chainDesc == null || chainDesc.requestMethod == null || chainDesc.proceedMethod == null) {
            return null;
        }

        Object request = invokeMethodQuietly(chain, chainDesc.requestMethod);
        if (request == null) {
            return null;
        }

        RequestDescriptor reqDesc = resolveRequestDescriptor(request);
        String methodName = reqDesc.readMethod(request);
        String url = reqDesc.readUrl(request);
        if (registry != null && url != null && !url.isEmpty()) {
            Object liveClient = clientWeakRef != null ? clientWeakRef.get() : null;
            if (liveClient != null) {
                String reqHost = EndpointNormalizer.parseUrl(url).host;
                if (!reqHost.isEmpty()) {
                    registry.recordHostAffinity(reqHost, liveClient);
                }
            }
        }
        Object reqBodyObj = reqDesc.readBody(request);
        String reqContentType = extractContentType(reqBodyObj);
        long reqContentLength = extractContentLength(reqBodyObj);

        boolean insideBridgeScope = CaptureObservationScope.isClientProbeActive();
        // Hot-path filter: settled endpoints, noisy traffic, or in-host bridge executions skip
        // body cloning and NDJSON capture while still keeping AuthSnapshotVault fresh via headers.
        if (insideBridgeScope || pipeline.shouldSkipRequest(methodName, url, reqContentType, reqContentLength)) {
            boolean trackAuth = pipeline.getAuthVault() != null && url != null && !url.isEmpty();
            Map<String, String> authReqHeaders = trackAuth
                    ? extractHeadersFromObject(reqDesc.readHeaders(request))
                    : null;
            Object resp;
            CaptureObservationScope.enter();
            try {
                resp = ChainProxySupport.invokeTarget(chain, chainDesc.proceedMethod, new Object[]{request});
            } finally {
                CaptureObservationScope.exit();
            }
            if (trackAuth) {
                Map<String, String> authRespHeaders = null;
                if (resp != null) {
                    try {
                        ResponseDescriptor respDesc = resolveResponseDescriptor(resp);
                        authRespHeaders = extractHeadersFromObject(respDesc.readHeaders(resp));
                    } catch (Throwable ignored) {
                    }
                }
                pipeline.observeAuthHeaders(url, authReqHeaders, authRespHeaders);
            }
            return resp;
        }

        Map<String, String> reqHeaders = extractHeadersFromObject(reqDesc.readHeaders(request));
        if (reqContentType.isEmpty()) {
            reqContentType = findHeaderIgnoreCase(reqHeaders, "content-type");
        }
        boolean reqBinaryMode = pipeline.isBinaryPayloadAllowed(methodName, url, reqContentType)
                && CapturePipeline.isBinaryContentTypeRequiringBase64(reqContentType);
        BodySlice reqSlice = readRequestBodySafely(
                reqBodyObj,
                request.getClass().getClassLoader(),
                reqBinaryMode
        );

        long startMs = System.currentTimeMillis();
        long startNs = System.nanoTime();
        Object response;
        CaptureObservationScope.enter();
        try {
            response = ChainProxySupport.invokeTarget(chain, chainDesc.proceedMethod, new Object[]{request});
        } catch (Throwable t) {
            long durationMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
            CaptureRecord errRecord = CaptureRecord.builder()
                    .timestampMs(startMs)
                    .processName(processName)
                    .packageName(packageName)
                    .stack("okhttp")
                    .method(methodName)
                    .url(url)
                    .requestHeaders(reqHeaders)
                    .requestContentType(reqContentType)
                    .requestBody(reqSlice.text)
                    .requestBodyTruncated(reqSlice.truncated)
                    .statusCode(0)
                    .durationMs(durationMs)
                    .error(t.getClass().getSimpleName() + ": " + t.getMessage())
                    .build();
            pipeline.submit(errRecord);
            throw t;
        } finally {
            CaptureObservationScope.exit();
        }

        long durationMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
        if (response == null) {
            return null;
        }

        try {
            ResponseDescriptor respDesc = resolveResponseDescriptor(response);
            int statusCode = respDesc.readCode(response);
            Map<String, String> respHeaders = extractHeadersFromObject(respDesc.readHeaders(response));
            Object respBodyObj = respDesc.readBody(response);
            String respContentType = extractContentType(respBodyObj);
            if (respContentType.isEmpty()) {
                respContentType = findHeaderIgnoreCase(respHeaders, "content-type");
            }
            long respContentLength = extractContentLength(respBodyObj);
            if (pipeline.shouldSkipResponse(methodName, url, respContentType, respContentLength)) {
                pipeline.observeAuthHeaders(url, reqHeaders, respHeaders);
                return response;
            }

            boolean respBinaryMode = pipeline.isBinaryPayloadAllowed(methodName, url, respContentType)
                    && CapturePipeline.isBinaryContentTypeRequiringBase64(respContentType);
            // Non-destructive peekBody(long) or BufferedSource.peek(): NEVER consumes host stream.
            BodySlice respSlice = peekResponseBodySafely(response, respBodyObj, respDesc, respBinaryMode);

            CaptureRecord record = CaptureRecord.builder()
                    .timestampMs(startMs)
                    .processName(processName)
                    .packageName(packageName)
                    .stack("okhttp")
                    .method(methodName)
                    .url(url)
                    .requestHeaders(reqHeaders)
                    .requestContentType(reqContentType)
                    .requestBody(reqSlice.text)
                    .requestBodyTruncated(reqSlice.truncated)
                    .statusCode(statusCode)
                    .responseHeaders(respHeaders)
                    .responseContentType(respContentType)
                    .responseBody(respSlice.text)
                    .responseBodyTruncated(respSlice.truncated)
                    .durationMs(durationMs)
                    .build();
            pipeline.submit(record);
        } catch (Throwable ignored) {
            // Never disrupt host request execution on observer errors.
        }
        return response;
    }

    // ---- Cached Structural Descriptors ----

    private static final class ChainDescriptor {
        final Method requestMethod;
        final Method proceedMethod;

        ChainDescriptor(Method requestMethod, Method proceedMethod) {
            this.requestMethod = requestMethod;
            this.proceedMethod = proceedMethod;
        }
    }

    private static ChainDescriptor resolveChainDescriptor(Class<?> chainCls) {
        ChainDescriptor cached = CHAIN_CACHE.get(chainCls);
        if (cached != null) {
            return cached;
        }

        // Fast path: standard request() + proceed(Request)
        Method reqMid = AppRuntimeContext.findMethodOrNull(chainCls, "request");
        Method procMid = null;
        if (reqMid != null) {
            procMid = AppRuntimeContext.findMethodOrNull(chainCls, "proceed", reqMid.getReturnType());
            if (procMid == null) {
                for (Class<?> c = chainCls; c != null && c != Object.class; c = c.getSuperclass()) {
                    for (Method m : c.getDeclaredMethods()) {
                        if ("proceed".equals(m.getName()) && m.getParameterTypes().length == 1) {
                            m.setAccessible(true);
                            procMid = m;
                            break;
                        }
                    }
                    if (procMid != null) break;
                }
            }
        }

        // Structural fallback for R8-obfuscated Chain: pair 0-arg () -> Req with 1-arg (Req) -> Resp
        if (reqMid == null || procMid == null) {
            List<Method> zeroArg = new ArrayList<>();
            List<Method> oneArg = new ArrayList<>();
            collectHierarchyMethods(chainCls, zeroArg, oneArg);
            outer:
            for (Method one : oneArg) {
                Class<?> paramType = one.getParameterTypes()[0];
                Class<?> respType = one.getReturnType();
                if (!isNonFrameworkObjectType(paramType) || !isNonFrameworkObjectType(respType)) {
                    continue;
                }
                for (Method zero : zeroArg) {
                    Class<?> retType = zero.getReturnType();
                    if (isNonFrameworkObjectType(retType)
                            && (paramType.isAssignableFrom(retType) || retType.isAssignableFrom(paramType))) {
                        zero.setAccessible(true);
                        one.setAccessible(true);
                        reqMid = zero;
                        procMid = one;
                        break outer;
                    }
                }
            }
        }

        ChainDescriptor desc = new ChainDescriptor(reqMid, procMid);
        if (CHAIN_CACHE.size() > MAX_DESCRIPTOR_CACHE_SIZE) {
            CHAIN_CACHE.clear();
        }
        CHAIN_CACHE.put(chainCls, desc);
        return desc;
    }

    private static final class Accessor {
        final Method method;
        final Field field;

        Accessor(Method method, Field field) {
            this.method = method;
            this.field = field;
            if (this.method != null) this.method.setAccessible(true);
            if (this.field != null) this.field.setAccessible(true);
        }

        Object read(Object target) {
            if (target == null) return null;
            try {
                if (method != null) return method.invoke(target);
                if (field != null) return field.get(target);
            } catch (Throwable ignored) {
            }
            return null;
        }
    }

    private static final class RequestDescriptor {
        final Accessor urlAccessor;
        final Accessor methodAccessor;
        final Accessor headersAccessor;
        final Accessor bodyAccessor;

        RequestDescriptor(
                Accessor urlAccessor,
                Accessor methodAccessor,
                Accessor headersAccessor,
                Accessor bodyAccessor
        ) {
            this.urlAccessor = urlAccessor;
            this.methodAccessor = methodAccessor;
            this.headersAccessor = headersAccessor;
            this.bodyAccessor = bodyAccessor;
        }

        String readUrl(Object req) {
            Object v = urlAccessor != null ? urlAccessor.read(req) : null;
            return v != null ? v.toString() : "";
        }

        String readMethod(Object req) {
            Object v = methodAccessor != null ? methodAccessor.read(req) : null;
            return v instanceof String ? (String) v : "";
        }

        Object readHeaders(Object req) {
            return headersAccessor != null ? headersAccessor.read(req) : null;
        }

        Object readBody(Object req) {
            return bodyAccessor != null ? bodyAccessor.read(req) : null;
        }
    }

    private static RequestDescriptor resolveRequestDescriptor(Object request) {
        Class<?> cls = request.getClass();
        RequestDescriptor cached = REQUEST_CACHE.get(cls);
        if (cached != null) {
            return cached;
        }

        Accessor urlAcc = methodAccessorOrNull(cls, "url");
        Accessor methodAcc = methodAccessorOrNull(cls, "method");
        Accessor headersAcc = methodAccessorOrNull(cls, "headers");
        Accessor bodyAcc = methodAccessorOrNull(cls, "body");

        Class<?> urlType = null;
        Class<?> headersType = null;

        // Inspect non-static fields for obfuscated Request members
        List<Field> fields = collectInstanceFields(cls);
        for (Field f : fields) {
            if (urlAcc != null && methodAcc != null && headersAcc != null && bodyAcc != null) {
                break;
            }
            f.setAccessible(true);
            Object val = null;
            try {
                val = f.get(request);
            } catch (Throwable ignored) {
            }

            if (methodAcc == null && f.getType() == String.class && val instanceof String
                    && HTTP_METHODS.contains(val)) {
                methodAcc = new Accessor(null, f);
                continue;
            }
            if (urlAcc == null && val != null && looksLikeHttpUrlValue(val)) {
                urlAcc = new Accessor(null, f);
                urlType = f.getType();
                continue;
            }
            if (headersAcc == null && val != null && looksLikeHeadersObject(val)) {
                headersAcc = new Accessor(null, f);
                headersType = f.getType();
                continue;
            }
            if (bodyAcc == null && isRequestBodyType(f.getType(), urlType, headersType)) {
                bodyAcc = new Accessor(null, f);
            }
        }

        // Second pass for bodyAcc now that urlType / headersType are known
        if (bodyAcc == null) {
            for (Field f : fields) {
                if (urlAcc != null && urlAcc.field == f) continue;
                if (headersAcc != null && headersAcc.field == f) continue;
                if (methodAcc != null && methodAcc.field == f) continue;
                if (isRequestBodyType(f.getType(), urlType, headersType)) {
                    bodyAcc = new Accessor(null, f);
                    break;
                }
            }
        }

        // Method fallbacks if fields were inaccessible or computed
        if (urlAcc == null || methodAcc == null || headersAcc == null) {
            List<Method> zeroArg = new ArrayList<>();
            collectHierarchyMethods(cls, zeroArg, new ArrayList<>());
            for (Method m : zeroArg) {
                if (m.getReturnType() == void.class || m.getReturnType().isPrimitive()) {
                    continue;
                }
                Object val = invokeMethodQuietly(request, m);
                if (val == null) continue;
                if (methodAcc == null && val instanceof String && HTTP_METHODS.contains(val)) {
                    methodAcc = new Accessor(m, null);
                } else if (urlAcc == null && looksLikeHttpUrlValue(val)) {
                    urlAcc = new Accessor(m, null);
                } else if (headersAcc == null && looksLikeHeadersObject(val)) {
                    headersAcc = new Accessor(m, null);
                }
            }
        }

        RequestDescriptor desc = new RequestDescriptor(urlAcc, methodAcc, headersAcc, bodyAcc);
        // Only cache once core URL & method are resolved so a partial object never poisons cache
        if (urlAcc != null && methodAcc != null) {
            if (REQUEST_CACHE.size() > MAX_DESCRIPTOR_CACHE_SIZE) {
                REQUEST_CACHE.clear();
            }
            REQUEST_CACHE.put(cls, desc);
        }
        return desc;
    }

    private static final class ResponseDescriptor {
        final Accessor codeAccessor;
        final Accessor headersAccessor;
        final Accessor bodyAccessor;
        final Method peekBodyMethod;

        ResponseDescriptor(
                Accessor codeAccessor,
                Accessor headersAccessor,
                Accessor bodyAccessor,
                Method peekBodyMethod
        ) {
            this.codeAccessor = codeAccessor;
            this.headersAccessor = headersAccessor;
            this.bodyAccessor = bodyAccessor;
            this.peekBodyMethod = peekBodyMethod;
            if (this.peekBodyMethod != null) {
                this.peekBodyMethod.setAccessible(true);
            }
        }

        int readCode(Object resp) {
            Object v = codeAccessor != null ? codeAccessor.read(resp) : null;
            return v instanceof Number ? ((Number) v).intValue() : 0;
        }

        Object readHeaders(Object resp) {
            return headersAccessor != null ? headersAccessor.read(resp) : null;
        }

        Object readBody(Object resp) {
            return bodyAccessor != null ? bodyAccessor.read(resp) : null;
        }
    }

    private static ResponseDescriptor resolveResponseDescriptor(Object response) {
        Class<?> cls = response.getClass();
        ResponseDescriptor cached = RESPONSE_CACHE.get(cls);
        if (cached != null) {
            return cached;
        }

        Accessor codeAcc = methodAccessorOrNull(cls, "code");
        Accessor headersAcc = methodAccessorOrNull(cls, "headers");
        Accessor bodyAcc = methodAccessorOrNull(cls, "body");
        Method peekMid = AppRuntimeContext.findMethodOrNull(cls, "peekBody", long.class);

        Class<?> bodyDeclaredType = bodyAcc != null && bodyAcc.method != null
                ? bodyAcc.method.getReturnType()
                : null;

        List<Field> fields = collectInstanceFields(cls);
        for (Field f : fields) {
            f.setAccessible(true);
            Class<?> ft = f.getType();
            if (codeAcc == null && (ft == int.class || ft == Integer.class)) {
                try {
                    Object val = f.get(response);
                    if (val instanceof Number) {
                        int n = ((Number) val).intValue();
                        if (n >= 100 && n <= 599) {
                            codeAcc = new Accessor(null, f);
                        }
                    }
                } catch (Throwable ignored) {
                }
                continue;
            }
            if (headersAcc == null && !ft.isPrimitive() && ft != String.class) {
                try {
                    Object val = f.get(response);
                    if (val != null && looksLikeHeadersObject(val)) {
                        headersAcc = new Accessor(null, f);
                    }
                } catch (Throwable ignored) {
                }
                continue;
            }
            if (bodyAcc == null && isResponseBodyType(ft, cls)) {
                bodyAcc = new Accessor(null, f);
                bodyDeclaredType = ft;
            }
        }

        // Fallback: find 0-arg int method returning HTTP status code 100..599
        if (codeAcc == null) {
            List<Method> zeroArg = new ArrayList<>();
            collectHierarchyMethods(cls, zeroArg, new ArrayList<>());
            for (Method m : zeroArg) {
                if (m.getReturnType() == int.class) {
                    Object v = invokeMethodQuietly(response, m);
                    if (v instanceof Number) {
                        int n = ((Number) v).intValue();
                        if (n >= 100 && n <= 599) {
                            codeAcc = new Accessor(m, null);
                            break;
                        }
                    }
                }
            }
        }

        // Structural fallback for obfuscated peekBody(long) -> ResponseBody
        if (peekMid == null) {
            List<Method> oneArg = new ArrayList<>();
            collectHierarchyMethods(cls, new ArrayList<>(), oneArg);
            for (Method m : oneArg) {
                if (m.getParameterTypes()[0] != long.class) {
                    continue;
                }
                Class<?> ret = m.getReturnType();
                if (ret == void.class || ret.isPrimitive() || ret == cls || cls.isAssignableFrom(ret)) {
                    continue;
                }
                if ((bodyDeclaredType != null && (bodyDeclaredType.isAssignableFrom(ret) || ret.isAssignableFrom(bodyDeclaredType)))
                        || isResponseBodyType(ret, cls)) {
                    m.setAccessible(true);
                    peekMid = m;
                    break;
                }
            }
        }

        ResponseDescriptor desc = new ResponseDescriptor(codeAcc, headersAcc, bodyAcc, peekMid);
        if (codeAcc != null) {
            if (RESPONSE_CACHE.size() > MAX_DESCRIPTOR_CACHE_SIZE) {
                RESPONSE_CACHE.clear();
            }
            RESPONSE_CACHE.put(cls, desc);
        }
        return desc;
    }

    private static Accessor methodAccessorOrNull(Class<?> cls, String name) {
        Method m = AppRuntimeContext.findMethodOrNull(cls, name);
        return m != null ? new Accessor(m, null) : null;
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

    private static boolean looksLikeHttpUrlValue(Object val) {
        if (val == null) return false;
        if (val instanceof String) {
            String s = (String) val;
            return s.startsWith("http://") || s.startsWith("https://");
        }
        if (val instanceof Map || val instanceof List || val instanceof Throwable) {
            return false;
        }
        try {
            String s = val.toString();
            return s != null && (s.startsWith("http://") || s.startsWith("https://"));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean looksLikeHeadersObject(Object val) {
        if (val == null) return false;
        if (val instanceof Map) {
            return true;
        }
        Class<?> cls = val.getClass();
        if (isFrameworkClass(cls.getName()) || cls == String.class) {
            return false;
        }
        if (AppRuntimeContext.findMethodOrNull(cls, "size") != null
                && AppRuntimeContext.findMethodOrNull(cls, "name", int.class) != null
                && AppRuntimeContext.findMethodOrNull(cls, "value", int.class) != null) {
            return true;
        }
        if (AppRuntimeContext.findMethodOrNull(cls, "toMultimap") != null) {
            return true;
        }
        // OkHttp Headers stores alternating [name0, val0, name1, val1, ...] in a String[] field.
        Field nav = findNamesAndValuesField(cls);
        if (nav != null) {
            try {
                Object raw = nav.get(val);
                return raw instanceof String[] && (((String[]) raw).length % 2 == 0);
            } catch (Throwable ignored) {
                return false;
            }
        }
        return false;
    }

    private static Field findNamesAndValuesField(Class<?> cls) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                for (Field f : c.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers()) && f.getType() == String[].class) {
                        f.setAccessible(true);
                        return f;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static boolean isRequestBodyType(Class<?> ft, Class<?> urlType, Class<?> headersType) {
        if (ft == null || ft.isPrimitive() || ft.isArray() || ft == String.class
                || ft == Object.class || Map.class.isAssignableFrom(ft) || List.class.isAssignableFrom(ft)) {
            return false;
        }
        if (isFrameworkClass(ft.getName())) {
            return false;
        }
        if (ft == urlType || ft == headersType) {
            return false;
        }
        if (findNamesAndValuesField(ft) != null) {
            return false;
        }
        // Standard or obfuscated RequestBody has a 1-arg void writeTo(BufferedSink/OutputStream)
        // or 0-arg long contentLength() method.
        List<Method> zeroArg = new ArrayList<>();
        List<Method> oneArg = new ArrayList<>();
        collectHierarchyMethods(ft, zeroArg, oneArg);
        boolean hasVoidOneArg = false;
        boolean hasLongZeroArg = false;
        for (Method m : oneArg) {
            if (m.getReturnType() == void.class && !m.getParameterTypes()[0].isPrimitive()) {
                hasVoidOneArg = true;
                break;
            }
        }
        for (Method m : zeroArg) {
            if (m.getReturnType() == long.class) {
                hasLongZeroArg = true;
                break;
            }
        }
        return hasVoidOneArg && hasLongZeroArg;
    }

    private static boolean isResponseBodyType(Class<?> ft, Class<?> responseCls) {
        if (ft == null || ft.isPrimitive() || ft.isArray() || ft == String.class
                || ft == Object.class || ft == responseCls || responseCls.isAssignableFrom(ft)) {
            return false;
        }
        if (isFrameworkClass(ft.getName())) {
            return false;
        }
        // Real OkHttp ResponseBody implements Closeable
        if (Closeable.class.isAssignableFrom(ft)) {
            return true;
        }
        // Lightweight test doubles without Closeable: has contentLength() + string()
        return AppRuntimeContext.findMethodOrNull(ft, "string") != null
                && AppRuntimeContext.findMethodOrNull(ft, "contentLength") != null;
    }

    private static Object invokeMethodQuietly(Object target, Method m) {
        if (target == null || m == null) return null;
        try {
            return m.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ---------------- Body Reading (Standard + Obfuscated, Strictly Non-Destructive) ----------------

    private static final class BodySlice {
        static final BodySlice EMPTY = new BodySlice("", false);
        final String text;
        final boolean truncated;

        BodySlice(String text, boolean truncated) {
            this.text = text != null ? text : "";
            this.truncated = truncated;
        }
    }

    private static BodySlice readRequestBodySafely(Object reqBody, ClassLoader cl, boolean binaryMode) {
        if (reqBody == null) {
            return BodySlice.EMPTY;
        }
        try {
            // Skip one-shot streaming request bodies so uploads are never consumed prematurely.
            Object oneShot = AppRuntimeContext.invokeNoArg(reqBody, "isOneShot");
            if (Boolean.TRUE.equals(oneShot)) {
                return BodySlice.EMPTY;
            }

            // 1. Standard OkHttp path: writeTo(okio.Buffer) or obfuscated 1-arg void(BufferedSink)
            Class<?> okioBufferCls = AppRuntimeContext.findClassOrNull("okio.Buffer", cl);
            if (okioBufferCls != null) {
                Method writeTo = findSinkWriteMethod(reqBody.getClass(), okioBufferCls);
                if (writeTo != null) {
                    Object buffer = okioBufferCls.getDeclaredConstructor().newInstance();
                    writeTo.invoke(reqBody, buffer);
                    return readOkioBufferText(buffer, okioBufferCls, MAX_REQUEST_BODY_BYTES, binaryMode);
                }
            }

            // 2. OutputStream fallback (supports lightweight custom/test RequestBody)
            Method writeOs = findOutputStreamWriteMethod(reqBody.getClass());
            if (writeOs != null) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream(256);
                writeOs.invoke(reqBody, baos);
                return sliceBytes(baos.toByteArray(), MAX_REQUEST_BODY_BYTES, binaryMode);
            }

            // 3. Direct UTF-8 string accessor fallback for test doubles
            if (!binaryMode) {
                Object asStr = AppRuntimeContext.invokeNoArg(reqBody, "asString");
                if (asStr instanceof String) {
                    return sliceString((String) asStr, MAX_REQUEST_BODY_BYTES);
                }
            }

            // 4. Obfuscated Okio Buffer fallback: find sibling concrete Buffer class implementing the sink param
            BodySlice obfSinkSlice = readViaObfuscatedBufferSink(reqBody, binaryMode);
            if (!obfSinkSlice.text.isEmpty()) {
                return obfSinkSlice;
            }
        } catch (Throwable ignored) {
        }
        return BodySlice.EMPTY;
    }

    private static Method findSinkWriteMethod(Class<?> bodyCls, Class<?> bufferCls) {
        Method named = null;
        Method structural = null;
        List<Method> oneArg = new ArrayList<>();
        collectHierarchyMethods(bodyCls, new ArrayList<>(), oneArg);
        for (Method m : oneArg) {
            if (m.getReturnType() != void.class) continue;
            Class<?> param = m.getParameterTypes()[0];
            if (param.isAssignableFrom(bufferCls)) {
                m.setAccessible(true);
                if ("writeTo".equals(m.getName())) {
                    named = m;
                    break;
                }
                if (structural == null) {
                    structural = m;
                }
            }
        }
        return named != null ? named : structural;
    }

    private static Method findOutputStreamWriteMethod(Class<?> bodyCls) {
        Method named = AppRuntimeContext.findMethodOrNull(bodyCls, "writeTo", OutputStream.class);
        if (named != null) {
            return named;
        }
        List<Method> oneArg = new ArrayList<>();
        collectHierarchyMethods(bodyCls, new ArrayList<>(), oneArg);
        for (Method m : oneArg) {
            if (m.getReturnType() == void.class && m.getParameterTypes()[0] == OutputStream.class) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private static BodySlice readOkioBufferText(
            Object buffer,
            Class<?> bufferCls,
            int maxBytes,
            boolean binaryMode
    ) {
        try {
            Object sizeObj = AppRuntimeContext.invokeNoArg(buffer, "size");
            long size = sizeObj instanceof Number ? ((Number) sizeObj).longValue() : -1L;
            boolean truncated = size > maxBytes;
            if (binaryMode) {
                Method readBytesLen = AppRuntimeContext.findMethodOrNull(bufferCls, "readByteArray", long.class);
                Object bytesObj;
                if (readBytesLen != null && size > 0L) {
                    bytesObj = readBytesLen.invoke(buffer, Math.min(size, (long) maxBytes));
                } else {
                    bytesObj = AppRuntimeContext.invokeNoArg(buffer, "readByteArray");
                }
                if (bytesObj instanceof byte[]) {
                    byte[] raw = (byte[]) bytesObj;
                    boolean tr = truncated || raw.length > maxBytes;
                    return new BodySlice(CapturePipeline.encodeBinaryBody(raw, maxBytes), tr);
                }
            }
            Method readUtf8Len = AppRuntimeContext.findMethodOrNull(bufferCls, "readUtf8", long.class);
            Object textObj;
            if (readUtf8Len != null && size > 0L) {
                textObj = readUtf8Len.invoke(buffer, Math.min(size, (long) maxBytes));
            } else {
                textObj = AppRuntimeContext.invokeNoArg(buffer, "readUtf8");
            }
            if (textObj instanceof String) {
                return truncated
                        ? new BodySlice((String) textObj, true)
                        : sliceString((String) textObj, maxBytes);
            }
        } catch (Throwable ignored) {
        }
        return BodySlice.EMPTY;
    }

    private static BodySlice readViaObfuscatedBufferSink(Object reqBody, boolean binaryMode) {
        try {
            List<Method> oneArg = new ArrayList<>();
            collectHierarchyMethods(reqBody.getClass(), new ArrayList<>(), oneArg);
            for (Method m : oneArg) {
                if (m.getReturnType() != void.class) continue;
                Class<?> sinkParam = m.getParameterTypes()[0];
                if (!sinkParam.isInterface() || isFrameworkClass(sinkParam.getName())) continue;
                // Check if reqBody itself holds a byte[] or String content field directly
                for (Field f : collectInstanceFields(reqBody.getClass())) {
                    f.setAccessible(true);
                    Object v = f.get(reqBody);
                    if (v instanceof byte[]) {
                        return sliceBytes((byte[]) v, MAX_REQUEST_BODY_BYTES, binaryMode);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return BodySlice.EMPTY;
    }

    private static BodySlice peekResponseBodySafely(
            Object response,
            Object respBodyObj,
            ResponseDescriptor desc,
            boolean binaryMode
    ) {
        if (response == null) {
            return BodySlice.EMPTY;
        }
        try {
            // 1. Primary path: Response.peekBody(long) (standard or obfuscated signature)
            if (desc != null && desc.peekBodyMethod != null) {
                Object peeked = desc.peekBodyMethod.invoke(response, (long) MAX_RESPONSE_BODY_BYTES + 1L);
                if (peeked != null) {
                    BodySlice extracted = readPeekedResponseBody(peeked, binaryMode);
                    if (!extracted.text.isEmpty()) {
                        return extracted;
                    }
                }
            }

            // 2. Non-destructive fallback if R8 stripped peekBody(long): BufferedSource.peek()
            if (respBodyObj != null) {
                return peekViaBufferedSource(respBodyObj, binaryMode);
            }
        } catch (Throwable ignored) {
        }
        return BodySlice.EMPTY;
    }

    private static BodySlice readPeekedResponseBody(Object peeked, boolean binaryMode) {
        if (binaryMode) {
            Object rawBytes = AppRuntimeContext.invokeNoArg(peeked, "bytes");
            if (rawBytes instanceof byte[]) {
                return sliceBytes((byte[]) rawBytes, MAX_RESPONSE_BODY_BYTES, true);
            }
            List<Method> zeroArg = new ArrayList<>();
            collectHierarchyMethods(peeked.getClass(), zeroArg, new ArrayList<>());
            for (Method m : zeroArg) {
                if (m.getReturnType() == byte[].class) {
                    m.setAccessible(true);
                    Object v = invokeMethodQuietly(peeked, m);
                    if (v instanceof byte[]) {
                        return sliceBytes((byte[]) v, MAX_RESPONSE_BODY_BYTES, true);
                    }
                }
            }
            Object src = AppRuntimeContext.invokeNoArg(peeked, "source");
            if (src != null) {
                Object srcBytes = AppRuntimeContext.invokeNoArg(src, "readByteArray");
                if (srcBytes instanceof byte[]) {
                    return sliceBytes((byte[]) srcBytes, MAX_RESPONSE_BODY_BYTES, true);
                }
            }
        }

        // 1. Fast path: ResponseBody.string()
        Object strObj = AppRuntimeContext.invokeNoArg(peeked, "string");
        if (strObj instanceof String) {
            if (binaryMode) {
                return sliceBytes(((String) strObj).getBytes(StandardCharsets.UTF_8), MAX_RESPONSE_BODY_BYTES, true);
            }
            return sliceString((String) strObj, MAX_RESPONSE_BODY_BYTES);
        }

        // 2. Obfuscated ResponseBody: 0-arg String-returning method (excluding toString)
        //    or 0-arg byte[]-returning method (bytes())
        List<Method> zeroArg = new ArrayList<>();
        collectHierarchyMethods(peeked.getClass(), zeroArg, new ArrayList<>());
        for (Method m : zeroArg) {
            if (m.getReturnType() == String.class) {
                m.setAccessible(true);
                Object v = invokeMethodQuietly(peeked, m);
                if (v instanceof String) {
                    return sliceString((String) v, MAX_RESPONSE_BODY_BYTES);
                }
            }
        }
        for (Method m : zeroArg) {
            if (m.getReturnType() == byte[].class) {
                m.setAccessible(true);
                Object v = invokeMethodQuietly(peeked, m);
                if (v instanceof byte[]) {
                    return sliceBytes((byte[]) v, MAX_RESPONSE_BODY_BYTES, binaryMode);
                }
            }
        }
        // 3. Fallback: source().readUtf8() on the already-cloned peeked body
        Object src = AppRuntimeContext.invokeNoArg(peeked, "source");
        if (src != null) {
            Object utf8 = AppRuntimeContext.invokeNoArg(src, "readUtf8");
            if (utf8 instanceof String) {
                return sliceString((String) utf8, MAX_RESPONSE_BODY_BYTES);
            }
        }
        return BodySlice.EMPTY;
    }

    private static BodySlice peekViaBufferedSource(Object respBodyObj, boolean binaryMode) {
        try {
            Object source = AppRuntimeContext.invokeNoArg(respBodyObj, "source");
            if (source == null) {
                List<Method> zeroArg = new ArrayList<>();
                collectHierarchyMethods(respBodyObj.getClass(), zeroArg, new ArrayList<>());
                for (Method m : zeroArg) {
                    Class<?> ret = m.getReturnType();
                    if (!ret.isPrimitive() && !isFrameworkClass(ret.getName())
                            && AppRuntimeContext.findMethodOrNull(ret, "peek") != null) {
                        m.setAccessible(true);
                        source = invokeMethodQuietly(respBodyObj, m);
                        if (source != null) break;
                    }
                }
            }
            if (source == null) {
                return BodySlice.EMPTY;
            }
            Object peekedSource = AppRuntimeContext.invokeNoArg(source, "peek");
            if (peekedSource == null) {
                return BodySlice.EMPTY;
            }
            Method reqMid = AppRuntimeContext.findMethodOrNull(peekedSource.getClass(), "request", long.class);
            if (reqMid != null) {
                reqMid.invoke(peekedSource, (long) MAX_RESPONSE_BODY_BYTES + 1L);
            }
            Object buf = AppRuntimeContext.invokeNoArg(peekedSource, "getBuffer");
            if (buf == null) {
                buf = AppRuntimeContext.invokeNoArg(peekedSource, "buffer");
            }
            if (buf != null) {
                Object cloned = AppRuntimeContext.invokeNoArg(buf, "clone");
                Object readable = cloned != null ? cloned : buf;
                return readOkioBufferText(readable, readable.getClass(), MAX_RESPONSE_BODY_BYTES, binaryMode);
            }
            if (binaryMode) {
                Object rawBytes = AppRuntimeContext.invokeNoArg(peekedSource, "readByteArray");
                if (rawBytes instanceof byte[]) {
                    return sliceBytes((byte[]) rawBytes, MAX_RESPONSE_BODY_BYTES, true);
                }
            }
            Object utf8 = AppRuntimeContext.invokeNoArg(peekedSource, "readUtf8");
            if (utf8 instanceof String) {
                return sliceString((String) utf8, MAX_RESPONSE_BODY_BYTES);
            }
        } catch (Throwable ignored) {
        }
        return BodySlice.EMPTY;
    }

    private static BodySlice sliceBytes(byte[] bytes, int maxBytes, boolean binaryMode) {
        if (bytes == null || bytes.length == 0) {
            return BodySlice.EMPTY;
        }
        boolean truncated = bytes.length > maxBytes;
        if (binaryMode) {
            return new BodySlice(CapturePipeline.encodeBinaryBody(bytes, maxBytes), truncated);
        }
        int take = Math.min(bytes.length, maxBytes);
        return new BodySlice(new String(bytes, 0, take, StandardCharsets.UTF_8), truncated);
    }

    private static BodySlice sliceString(String str, int maxChars) {
        if (str == null || str.isEmpty()) {
            return BodySlice.EMPTY;
        }
        if (str.length() <= maxChars) {
            return new BodySlice(str, false);
        }
        return new BodySlice(str.substring(0, maxChars), true);
    }

    private static String extractContentType(Object bodyObj) {
        if (bodyObj == null) return "";
        Object ct = AppRuntimeContext.invokeNoArg(bodyObj, "contentType");
        if (ct != null) {
            return ct.toString();
        }
        // Structural fallback: look for a MediaType-like 0-arg method or field whose toString() contains '/'
        List<Method> zeroArg = new ArrayList<>();
        collectHierarchyMethods(bodyObj.getClass(), zeroArg, new ArrayList<>());
        for (Method m : zeroArg) {
            Class<?> ret = m.getReturnType();
            if (ret == void.class || ret.isPrimitive() || ret == byte[].class || Closeable.class.isAssignableFrom(ret)) {
                continue;
            }
            if (ret == String.class) {
                continue; // Avoid invoking body string() method on live ResponseBody!
            }
            m.setAccessible(true);
            Object v = invokeMethodQuietly(bodyObj, m);
            if (v != null) {
                String s = v.toString();
                if (s != null && looksLikeMediaType(s)) {
                    return s;
                }
            }
        }
        return "";
    }

    private static boolean looksLikeMediaType(String s) {
        int slash = s.indexOf('/');
        if (slash <= 0 || slash >= s.length() - 1) return false;
        String type = s.substring(0, slash).trim();
        return "application".equalsIgnoreCase(type)
                || "text".equalsIgnoreCase(type)
                || "multipart".equalsIgnoreCase(type)
                || "image".equalsIgnoreCase(type)
                || "audio".equalsIgnoreCase(type)
                || "video".equalsIgnoreCase(type)
                || "font".equalsIgnoreCase(type);
    }

    private static long extractContentLength(Object bodyObj) {
        if (bodyObj == null) return -1L;
        Object len = AppRuntimeContext.invokeNoArg(bodyObj, "contentLength");
        if (len instanceof Number) {
            return ((Number) len).longValue();
        }
        List<Method> zeroArg = new ArrayList<>();
        collectHierarchyMethods(bodyObj.getClass(), zeroArg, new ArrayList<>());
        for (Method m : zeroArg) {
            if (m.getReturnType() == long.class) {
                m.setAccessible(true);
                Object v = invokeMethodQuietly(bodyObj, m);
                if (v instanceof Number) {
                    return ((Number) v).longValue();
                }
            }
        }
        return -1L;
    }

    private static Map<String, String> extractHeadersFromObject(Object headersObj) {
        Map<String, String> out = new LinkedHashMap<>();
        if (headersObj == null) {
            return out;
        }
        if (headersObj instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) headersObj).entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    out.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                }
            }
            return out;
        }
        // 1. Standard OkHttp Headers: size() + name(int) + value(int)
        Object sizeObj = AppRuntimeContext.invokeNoArg(headersObj, "size");
        if (sizeObj instanceof Integer) {
            int size = (Integer) sizeObj;
            Method nameMid = AppRuntimeContext.findMethodOrNull(headersObj.getClass(), "name", int.class);
            Method valMid = AppRuntimeContext.findMethodOrNull(headersObj.getClass(), "value", int.class);
            if (nameMid != null && valMid != null) {
                for (int i = 0; i < size; i++) {
                    try {
                        Object k = nameMid.invoke(headersObj, i);
                        Object v = valMid.invoke(headersObj, i);
                        if (k != null && v != null) {
                            putExtractedHeader(out, String.valueOf(k), String.valueOf(v));
                        }
                    } catch (Throwable ignored) {
                    }
                }
                return out;
            }
        }
        // 2. Direct String[] namesAndValues field (survives all R8 obfuscation)
        Field navField = findNamesAndValuesField(headersObj.getClass());
        if (navField != null) {
            try {
                Object raw = navField.get(headersObj);
                if (raw instanceof String[]) {
                    String[] pairs = (String[]) raw;
                    for (int i = 0; i + 1 < pairs.length; i += 2) {
                        if (pairs[i] != null && pairs[i + 1] != null) {
                            putExtractedHeader(out, pairs[i], pairs[i + 1]);
                        }
                    }
                    return out;
                }
            } catch (Throwable ignored) {
            }
        }
        // 3. toMultimap() fallback
        Object multimap = AppRuntimeContext.invokeNoArg(headersObj, "toMultimap");
        if (multimap instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) multimap).entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                String k = String.valueOf(e.getKey());
                if (e.getValue() instanceof List) {
                    List<?> vals = (List<?>) e.getValue();
                    for (Object v : vals) {
                        if (v != null) {
                            putExtractedHeader(out, k, String.valueOf(v));
                        }
                    }
                } else {
                    putExtractedHeader(out, k, String.valueOf(e.getValue()));
                }
            }
        }
        return out;
    }

    private static void putExtractedHeader(Map<String, String> out, String key, String value) {
        if ("set-cookie".equalsIgnoreCase(key)) {
            String prev = out.get(key);
            if (prev == null) {
                for (Map.Entry<String, String> e : out.entrySet()) {
                    if ("set-cookie".equalsIgnoreCase(e.getKey())) {
                        prev = e.getValue();
                        key = e.getKey();
                        break;
                    }
                }
            }
            out.put(key, prev == null ? value : (prev + "\n" + value));
        } else {
            out.put(key, value);
        }
    }

    private static String findHeaderIgnoreCase(Map<String, String> headers, String targetKey) {
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (targetKey.equalsIgnoreCase(e.getKey())) {
                return e.getValue();
            }
        }
        return "";
    }

    private static boolean isNonFrameworkObjectType(Class<?> cls) {
        return cls != null
                && !cls.isPrimitive()
                && cls != void.class
                && cls != Object.class
                && cls != String.class
                && !isFrameworkClass(cls.getName());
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
}
