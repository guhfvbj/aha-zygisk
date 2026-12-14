package com.protohub.zygisk.probe;

import com.protohub.zygisk.bridge.HostClientRegistry;
import com.protohub.zygisk.capture.CaptureObservationScope;
import com.protohub.zygisk.capture.CapturePipeline;
import com.protohub.zygisk.capture.CaptureRecord;
import com.protohub.zygisk.runtime.AppRuntimeContext;
import com.protohub.zygisk.runtime.ChainProxySupport;
import com.protohub.zygisk.runtime.RuntimeLogger;
import com.protohub.zygisk.runtime.WeakIdentitySet;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Pure-Java zero-ART-hook MTOP responsibility-chain probe.
 *
 * <p>Discovers live {@code Mtop} instances via {@code Mtop.instanceMap} (or registered instances),
 * wraps target {@code beforeFilters} / {@code afterFilters} slots in {@code AbstractFilterManager}
 * with full-interface JDK dynamic proxies (preserving {@code getName()} and original return
 * semantics) via {@link ChainProxySupport#replaceWithCopyOnWriteList}, and correlates request/response
 * timings with a {@link WeakHashMap} to guarantee zero memory leaks.
 */
public final class MtopNetworkProbe implements NetworkProbe {

    private static final String CLS_MTOP = "mtopsdk.mtop.intf.Mtop";
    private static final int MAX_BODY_CHARS = 128 * 1024;

    private final WeakIdentitySet<Object> attachedManagers = new WeakIdentitySet<>();
    private final Map<Object, Long> startTimestampsByCtx =
            Collections.synchronizedMap(new WeakHashMap<>());

    @Override
    public String name() {
        return "mtop";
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

        Map<String, Object> discovered = discoverLiveMtopInstances(context.getClassLoader());
        for (HostClientRegistry.ClientEntry entry : registry.getAll(HostClientRegistry.ClientType.MTOP)) {
            if (entry.instance != null && !discovered.containsValue(entry.instance)) {
                discovered.put(entry.tag, entry.instance);
            }
        }
        if (discovered.isEmpty()) {
            return new AttachResult(0, 0, "no-mtop-instances");
        }

        int newlyAttached = 0;
        for (Map.Entry<String, Object> e : discovered.entrySet()) {
            if (attachMtopInstance(e.getKey(), e.getValue(), context, pipeline, registry)) {
                newlyAttached++;
            }
        }
        return new AttachResult(discovered.size(), newlyAttached, "mtop-scan");
    }

    /**
     * Attaches zero-ART-hook before/after filter observers to a single live MTOP instance.
     */
    public boolean attachMtopInstance(
            String instanceKey,
            Object mtopInstance,
            AppRuntimeContext context,
            CapturePipeline pipeline,
            HostClientRegistry registry
    ) {
        if (mtopInstance == null || pipeline == null) {
            return false;
        }
        String key = (instanceKey != null && !instanceKey.isEmpty()) ? instanceKey : "default";
        if (registry != null) {
            registry.register(HostClientRegistry.ClientType.MTOP, key, mtopInstance);
        }

        Object mtopConfig = extractMtopConfig(mtopInstance);
        if (mtopConfig == null) return false;

        Object filterManager = extractFilterManager(mtopConfig);
        if (filterManager == null) return false;

        if (attachedManagers.contains(filterManager)) {
            return false;
        }

        Field beforeField = findFilterListField(filterManager, true);
        Field afterField = findFilterListField(filterManager, false);
        if (beforeField == null || afterField == null) {
            return false;
        }

        List<Object> beforeSnap = ChainProxySupport.snapshotListField(filterManager, beforeField);
        List<Object> afterSnap = ChainProxySupport.snapshotListField(filterManager, afterField);
        if (beforeSnap.isEmpty() || afterSnap.isEmpty()) {
            return false;
        }

        ClassLoader fallbackCl = mtopInstance.getClass().getClassLoader();
        if (fallbackCl == null && context != null) {
            fallbackCl = context.getClassLoader();
        }
        final String procName = context != null ? context.getProcessName() : "";
        final String pkgName = context != null ? context.getPackageName() : "";
        final ClassLoader proxyCl = fallbackCl;

        Object targetBefore = selectTargetFilter(beforeSnap, true);
        Object targetAfter = selectTargetFilter(afterSnap, false);
        if (targetBefore == null || targetAfter == null) {
            return false;
        }

        ChainProxySupport.ReplaceResult beforeRes = ChainProxySupport.replaceWithCopyOnWriteList(
                filterManager,
                beforeField,
                elem -> elem == targetBefore,
                elem -> ChainProxySupport.wrapObserver(
                        elem,
                        new ChainProxySupport.InvocationObserver() {
                            @Override
                            public void beforeInvoke(Object target, Method method, Object[] args) {
                                if ("doBefore".equals(method.getName())) {
                                    CaptureObservationScope.enter();
                                    if (args != null && args.length >= 1 && args[0] != null) {
                                        startTimestampsByCtx.put(args[0], System.nanoTime());
                                    }
                                }
                            }

                            @Override
                            public void afterInvoke(
                                    Object target,
                                    Method method,
                                    Object[] args,
                                    Object result,
                                    Throwable error
                            ) {
                                if ("doBefore".equals(method.getName())) {
                                    CaptureObservationScope.exit();
                                }
                            }
                        },
                        proxyCl
                )
        );

        ChainProxySupport.ReplaceResult afterRes = ChainProxySupport.replaceWithCopyOnWriteList(
                filterManager,
                afterField,
                elem -> elem == targetAfter,
                elem -> ChainProxySupport.wrapObserver(
                        elem,
                        new ChainProxySupport.InvocationObserver() {
                            @Override
                            public void afterInvoke(
                                    Object target,
                                    Method method,
                                    Object[] args,
                                    Object result,
                                    Throwable error
                            ) {
                                if ("doAfter".equals(method.getName()) && args != null && args.length >= 1 && args[0] != null) {
                                    observeMtopAfter(key, args[0], procName, pkgName, pipeline);
                                }
                            }
                        },
                        proxyCl
                )
        );

        if (beforeRes.success && afterRes.success) {
            attachedManagers.add(filterManager);
            RuntimeLogger.i("MtopNetworkProbe attached (instance=" + key
                    + ", beforeSwapped=" + beforeRes.atomicListSwapped
                    + ", afterSwapped=" + afterRes.atomicListSwapped + ")");
            return true;
        }
        return false;
    }

    public static Map<String, Object> discoverLiveMtopInstances(ClassLoader cl) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (cl == null) {
            return out;
        }
        Class<?> mtopCls = AppRuntimeContext.findClassOrNull(CLS_MTOP, cl);
        if (mtopCls == null) {
            return out;
        }
        Field named = AppRuntimeContext.findStaticFieldOrNull(mtopCls, "instanceMap");
        if (named != null) {
            collectMapEntries(named, mtopCls, out);
        }
        if (out.isEmpty()) {
            for (Class<?> c = mtopCls; c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers()) || !Map.class.isAssignableFrom(f.getType())) {
                        continue;
                    }
                    f.setAccessible(true);
                    collectMapEntries(f, mtopCls, out);
                }
            }
        }
        return out;
    }

    private static void collectMapEntries(Field mapField, Class<?> mtopCls, Map<String, Object> out) {
        try {
            Object raw = mapField.get(null);
            if (!(raw instanceof Map)) return;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) raw).entrySet()) {
                Object val = e.getValue();
                if (val != null && mtopCls.isInstance(val)) {
                    String k = e.getKey() != null ? String.valueOf(e.getKey()) : "default";
                    out.put(k, val);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static Object extractMtopConfig(Object mtopInstance) {
        Object cfg = AppRuntimeContext.invokeNoArg(mtopInstance, "getMtopConfig");
        if (cfg != null) return cfg;
        return AppRuntimeContext.getFieldValue(mtopInstance, "mtopConfig");
    }

    private static Object extractFilterManager(Object mtopConfig) {
        Object fm = AppRuntimeContext.getFieldValue(mtopConfig, "filterManager");
        if (fm != null) return fm;
        for (Class<?> c = mtopConfig.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(mtopConfig);
                    if (v != null && v.getClass().getName().contains("FilterManager")) {
                        return v;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static Field findFilterListField(Object filterManager, boolean isBefore) {
        String name = isBefore ? "beforeFilters" : "afterFilters";
        Field named = AppRuntimeContext.findFieldOrNull(filterManager.getClass(), name);
        if (named != null && List.class.isAssignableFrom(named.getType())) {
            return named;
        }
        String targetMethod = isBefore ? "doBefore" : "doAfter";
        for (Class<?> c = filterManager.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || !List.class.isAssignableFrom(f.getType())) {
                    continue;
                }
                List<Object> snap = ChainProxySupport.snapshotListField(filterManager, f);
                for (Object elem : snap) {
                    if (elem != null && hasMethodNamed(elem.getClass(), targetMethod)) {
                        return f;
                    }
                }
            }
        }
        return null;
    }

    private static Object selectTargetFilter(List<Object> filters, boolean isBefore) {
        String preferredSuffix = isBefore ? "ExecuteCallBeforeFilter" : "ExecuteCallbackAfterFilter";
        for (Object elem : filters) {
            if (elem == null) continue;
            Object nameObj = AppRuntimeContext.invokeNoArg(elem, "getName");
            String filterName = nameObj instanceof String ? (String) nameObj : elem.getClass().getName();
            if (filterName.contains(preferredSuffix) || elem.getClass().getName().contains(preferredSuffix)) {
                return elem;
            }
        }
        return null;
    }

    private static boolean hasMethodNamed(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (name.equals(m.getName())) return true;
            }
        }
        for (Class<?> iface : ChainProxySupport.collectAllInterfaces(cls)) {
            for (Method m : iface.getMethods()) {
                if (name.equals(m.getName())) return true;
            }
        }
        return false;
    }

    private void observeMtopAfter(
            String instanceKey,
            Object mtopCtx,
            String processName,
            String packageName,
            CapturePipeline pipeline
    ) {
        try {
            Long startNs = startTimestampsByCtx.remove(mtopCtx);
            long durationMs = startNs != null ? Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L) : 0L;

            Object mtopReq = AppRuntimeContext.getFieldValue(mtopCtx, "mtopRequest");
            Object mtopResp = AppRuntimeContext.getFieldValue(mtopCtx, "mtopResponse");
            Object property = AppRuntimeContext.getFieldValue(mtopCtx, "property");

            String apiName = firstNonEmpty(
                    readString(mtopReq, "getApiName", "apiName"),
                    readString(mtopResp, "getApi", "api")
            );
            String version = firstNonEmpty(
                    readString(mtopReq, "getVersion", "version"),
                    readString(mtopResp, "getV", "v")
            );
            if (apiName.isEmpty()) {
                return;
            }

            String host = "mtop." + instanceKey.toLowerCase(java.util.Locale.US);
            String path = "/" + apiName + (version.isEmpty() ? "" : "/" + version);
            String syntheticUrl = "mtop://" + host + path;

            if (pipeline.shouldSkipRequest("MTOP", syntheticUrl, "application/json", -1L)) {
                return;
            }

            String reqData = readString(mtopReq, "getData", "data");
            Map<String, String> reqHeaders = extractStringMap(property, "getRequestHeaders", "requestHeaders");
            int statusCode = readInt(mtopResp, "getResponseCode", "responseCode");
            if (statusCode <= 0) statusCode = 200;
            Map<String, String> respHeaders = extractHeaderFields(mtopResp);
            String respBody = extractMtopResponseBody(mtopResp);
            boolean respTruncated = respBody.length() > MAX_BODY_CHARS;
            if (respTruncated) {
                respBody = respBody.substring(0, MAX_BODY_CHARS);
            }

            CaptureRecord record = CaptureRecord.builder()
                    .timestampMs(System.currentTimeMillis())
                    .processName(processName)
                    .packageName(packageName)
                    .stack("mtop")
                    .method("MTOP")
                    .url(syntheticUrl)
                    .host(host)
                    .path(path)
                    .normalizedPath(path)
                    .requestHeaders(reqHeaders)
                    .requestContentType("application/json")
                    .requestBody(reqData)
                    .statusCode(statusCode)
                    .responseHeaders(respHeaders)
                    .responseContentType("application/json")
                    .responseBody(respBody)
                    .responseBodyTruncated(respTruncated)
                    .durationMs(durationMs)
                    .build();
            pipeline.submit(record);
        } catch (Throwable ignored) {
        }
    }

    private static String extractMtopResponseBody(Object mtopResp) {
        if (mtopResp == null) return "";
        Object bytes = AppRuntimeContext.invokeNoArg(mtopResp, "getBytedata");
        if (bytes == null) bytes = AppRuntimeContext.getFieldValue(mtopResp, "bytedata");
        if (bytes instanceof byte[]) {
            return new String((byte[]) bytes, StandardCharsets.UTF_8);
        }
        Object json = AppRuntimeContext.invokeNoArg(mtopResp, "getDataJsonObject");
        return json != null ? json.toString() : "";
    }

    private static Map<String, String> extractStringMap(Object target, String getter, String field) {
        Map<String, String> out = new LinkedHashMap<>();
        if (target == null) return out;
        Object raw = AppRuntimeContext.invokeNoArg(target, getter);
        if (raw == null) raw = AppRuntimeContext.getFieldValue(target, field);
        if (raw instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) raw).entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    out.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                }
            }
        }
        return out;
    }

    private static Map<String, String> extractHeaderFields(Object mtopResp) {
        Map<String, String> out = new LinkedHashMap<>();
        if (mtopResp == null) return out;
        Object raw = AppRuntimeContext.invokeNoArg(mtopResp, "getHeaderFields");
        if (raw == null) raw = AppRuntimeContext.getFieldValue(mtopResp, "headerFields");
        if (raw instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) raw).entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                Object val = e.getValue();
                if (val instanceof List) {
                    List<?> list = (List<?>) val;
                    if (!list.isEmpty() && list.get(0) != null) {
                        out.put(String.valueOf(e.getKey()), String.valueOf(list.get(0)));
                    }
                } else {
                    out.put(String.valueOf(e.getKey()), String.valueOf(val));
                }
            }
        }
        return out;
    }

    private static String readString(Object target, String getter, String field) {
        if (target == null) return "";
        Object val = AppRuntimeContext.invokeNoArg(target, getter);
        if (val == null) val = AppRuntimeContext.getFieldValue(target, field);
        return val instanceof String ? (String) val : "";
    }

    private static int readInt(Object target, String getter, String field) {
        if (target == null) return 0;
        Object val = AppRuntimeContext.invokeNoArg(target, getter);
        if (val == null) val = AppRuntimeContext.getFieldValue(target, field);
        return val instanceof Number ? ((Number) val).intValue() : 0;
    }

    private static String firstNonEmpty(String a, String b) {
        return (a != null && !a.isEmpty()) ? a : (b != null ? b : "");
    }
}
