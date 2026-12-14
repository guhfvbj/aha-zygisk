package com.protohub.zygisk.probe;

import com.protohub.zygisk.bridge.HostClientRegistry;
import com.protohub.zygisk.capture.CapturePipeline;
import com.protohub.zygisk.runtime.AppRuntimeContext;
import com.protohub.zygisk.runtime.ChainProxySupport;
import com.protohub.zygisk.runtime.ObjectGraphScanner;
import com.protohub.zygisk.runtime.RuntimeLogger;
import com.protohub.zygisk.runtime.WeakIdentitySet;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Pure-Java zero-ART-hook Retrofit probe compatible with both standard {@code retrofit2.Retrofit}
 * and R8-obfuscated Retrofit builds.
 *
 * <p>Identifies Retrofit instances by class name or structural field combination
 * ({@code baseUrl} + {@code callFactory} + {@code serviceMethodCache} {@link Map}), registers
 * them in {@link HostClientRegistry}, extracts and unwraps their underlying {@code callFactory},
 * and links directly into {@link OkHttpNetworkProbe}.
 */
public final class RetrofitNetworkProbe implements NetworkProbe {

    private static final int MAX_UNWRAP_DEPTH = 3;

    private final OkHttpNetworkProbe okHttpProbe;
    private final WeakIdentitySet<Object> discoveredRetrofits = new WeakIdentitySet<>();
    private final CopyOnWriteArrayList<ObjectGraphScanner.RootProvider> rootProviders =
            new CopyOnWriteArrayList<>();

    public RetrofitNetworkProbe(OkHttpNetworkProbe okHttpProbe) {
        this.okHttpProbe = okHttpProbe != null ? okHttpProbe : new OkHttpNetworkProbe();
    }

    public void addRootProvider(ObjectGraphScanner.RootProvider provider) {
        if (provider != null) {
            rootProviders.addIfAbsent(provider);
        }
    }

    @Override
    public String name() {
        return "retrofit";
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
        if (roots.isEmpty()) {
            return new AttachResult(0, 0, "no-roots");
        }

        ObjectGraphScanner.ScanResult scan = ObjectGraphScanner.scanRoots(
                roots,
                RetrofitNetworkProbe::isRetrofitLike,
                OkHttpNetworkProbe.buildProbeScanBudget(context)
        );

        int discovered = 0;
        int newlyAttachedOkHttp = 0;
        for (ObjectGraphScanner.Match match : scan.matches) {
            Object retrofit = match.value;
            if (retrofit == null) continue;
            discovered++;
            if (attachRetrofitInstance(retrofit, context, pipeline, registry)) {
                newlyAttachedOkHttp++;
            }
        }
        return new AttachResult(discovered, newlyAttachedOkHttp, "retrofit-scan");
    }

    public boolean attachRetrofitInstance(
            Object retrofit,
            AppRuntimeContext context,
            CapturePipeline pipeline,
            HostClientRegistry registry
    ) {
        if (retrofit == null) {
            return false;
        }
        String baseUrl = extractBaseUrl(retrofit);
        if (registry != null) {
            String tag = !baseUrl.isEmpty() ? baseUrl : retrofit.getClass().getSimpleName();
            registry.register(HostClientRegistry.ClientType.RETROFIT, tag, retrofit);
        }
        boolean isNew = discoveredRetrofits.add(retrofit);
        if (isNew) {
            RuntimeLogger.i("RetrofitNetworkProbe discovered " + retrofit.getClass().getName()
                    + (baseUrl.isEmpty() ? "" : " (baseUrl=" + baseUrl + ")"));
        }

        Object callFactory = extractCallFactory(retrofit);
        if (callFactory == null) {
            return false;
        }
        Object okHttpClient = unwrapOkHttpClient(callFactory, 0, new IdentityHashMap<>());
        if (okHttpClient != null) {
            return okHttpProbe.attachClient(okHttpClient, context, pipeline, registry);
        }
        return false;
    }

    /**
     * Matches standard {@code retrofit2.Retrofit} as well as R8-obfuscated Retrofit instances by
     * inspecting the structural trio: {@code baseUrl} + {@code callFactory} + {@code Map} cache.
     */
    public static boolean isRetrofitLike(Object candidate) {
        if (candidate == null) {
            return false;
        }
        Class<?> cls = candidate.getClass();
        if ("retrofit2.Retrofit".equals(cls.getName())) {
            return true;
        }
        // Reject common JDK/collection/Android framework types early
        String pkg = cls.getName();
        if (pkg.startsWith("java.") || pkg.startsWith("javax.")
                || pkg.startsWith("android.") || pkg.startsWith("androidx.")
                || pkg.startsWith("kotlin.") || pkg.startsWith("kotlinx.")) {
            return false;
        }
        if (OkHttpNetworkProbe.isOkHttpClient(candidate)) {
            return false;
        }

        boolean hasServiceMap = false;
        boolean hasBaseUrl = false;
        boolean hasCallFactory = false;

        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            Field[] fields;
            try {
                fields = c.getDeclaredFields();
            } catch (Throwable ignored) {
                continue;
            }
            for (Field f : fields) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    Object val = f.get(candidate);
                    if (val == null) continue;
                    if (val instanceof Map) {
                        hasServiceMap = true;
                    } else if (isUrlLike(val)) {
                        hasBaseUrl = true;
                    } else if (isCallFactoryLike(val)) {
                        hasCallFactory = true;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return hasServiceMap && hasBaseUrl && hasCallFactory;
    }

    private static boolean isUrlLike(Object val) {
        if (val instanceof URL) {
            return true;
        }
        if (val instanceof String) {
            String s = (String) val;
            return s.startsWith("http://") || s.startsWith("https://");
        }
        if (val instanceof Map || val instanceof List || val instanceof Throwable) {
            return false;
        }
        String typeName = val.getClass().getName();
        if (typeName.endsWith("HttpUrl")) {
            return true;
        }
        // Duck-type obfuscated HttpUrl: toString() yields http(s)://... and holds String URL/host fields
        try {
            String str = val.toString();
            if (str != null && (str.startsWith("http://") || str.startsWith("https://"))) {
                if (AppRuntimeContext.findMethodOrNull(val.getClass(), "host") != null
                        || AppRuntimeContext.findMethodOrNull(val.getClass(), "url") != null) {
                    return true;
                }
                for (Field f : val.getClass().getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers()) && f.getType() == String.class) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean isCallFactoryLike(Object val) {
        if (val == null) {
            return false;
        }
        if (OkHttpNetworkProbe.isOkHttpClient(val)) {
            return true;
        }
        if (AppRuntimeContext.matchesHierarchy(val.getClass(), "okhttp3.Call$Factory")) {
            return true;
        }
        for (Class<?> c = val.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                for (Method m : c.getDeclaredMethods()) {
                    if ("newCall".equals(m.getName()) && m.getParameterTypes().length == 1) {
                        return true;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        // Obfuscated Call.Factory wrapper/lambda implementing a single-method interface (Req) -> Call
        for (Class<?> iface : ChainProxySupport.collectAllInterfaces(val.getClass())) {
            String iname = iface.getName();
            if (iname.startsWith("java.") || iname.startsWith("javax.")
                    || iname.startsWith("android.") || iname.startsWith("kotlin.")) {
                continue;
            }
            Method sam = null;
            boolean multi = false;
            for (Method m : iface.getMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic() || m.isBridge()) continue;
                if (Modifier.isAbstract(m.getModifiers())) {
                    if (sam != null) {
                        multi = true;
                        break;
                    }
                    sam = m;
                }
            }
            if (!multi && sam != null && sam.getParameterTypes().length == 1
                    && !sam.getParameterTypes()[0].isPrimitive()
                    && sam.getReturnType() != void.class && !sam.getReturnType().isPrimitive()) {
                if (unwrapOkHttpClient(val, 0, new IdentityHashMap<>()) != null) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String extractBaseUrl(Object retrofit) {
        Object named = AppRuntimeContext.getFieldValue(retrofit, "baseUrl");
        if (named != null) {
            return named.toString();
        }
        for (Class<?> c = retrofit.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            Field[] fields;
            try {
                fields = c.getDeclaredFields();
            } catch (Throwable ignored) {
                continue;
            }
            for (Field f : fields) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    Object val = f.get(retrofit);
                    if (val != null && isUrlLike(val)) {
                        return val.toString();
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return "";
    }

    private static Object extractCallFactory(Object retrofit) {
        Object named = AppRuntimeContext.getFieldValue(retrofit, "callFactory");
        if (named != null && (isCallFactoryLike(named)
                || unwrapOkHttpClient(named, 0, new IdentityHashMap<>()) != null)) {
            return named;
        }
        Object fallback = null;
        for (Class<?> c = retrofit.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            Field[] fields;
            try {
                fields = c.getDeclaredFields();
            } catch (Throwable ignored) {
                continue;
            }
            for (Field f : fields) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    Object val = f.get(retrofit);
                    if (val == null || val instanceof Map || val instanceof List || val instanceof String) {
                        continue;
                    }
                    if (OkHttpNetworkProbe.isOkHttpClient(val)) {
                        return val;
                    }
                    if (fallback == null && (isCallFactoryLike(val)
                            || unwrapOkHttpClient(val, 0, new IdentityHashMap<>()) != null)) {
                        fallback = val;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return fallback;
    }

    private static Object unwrapOkHttpClient(
            Object callFactory,
            int depth,
            IdentityHashMap<Object, Boolean> visited
    ) {
        if (callFactory == null || depth > MAX_UNWRAP_DEPTH || visited.put(callFactory, Boolean.TRUE) != null) {
            return null;
        }
        if (OkHttpNetworkProbe.isOkHttpClient(callFactory)) {
            return callFactory;
        }
        for (Class<?> c = callFactory.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            Field[] fields;
            try {
                fields = c.getDeclaredFields();
            } catch (Throwable ignored) {
                continue;
            }
            for (Field f : fields) {
                if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
                try {
                    f.setAccessible(true);
                    Object val = f.get(callFactory);
                    if (val != null) {
                        Object found = unwrapOkHttpClient(val, depth + 1, visited);
                        if (found != null) {
                            return found;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }
}
