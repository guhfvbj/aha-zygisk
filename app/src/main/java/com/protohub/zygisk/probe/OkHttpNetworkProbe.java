package com.protohub.zygisk.probe;

import com.protohub.zygisk.bridge.HostClientRegistry;
import com.protohub.zygisk.capture.CapturePipeline;
import com.protohub.zygisk.capture.CaptureRecord;
import com.protohub.zygisk.runtime.AppRuntimeContext;
import com.protohub.zygisk.runtime.ChainProxySupport;
import com.protohub.zygisk.runtime.ObjectGraphScanner;
import com.protohub.zygisk.runtime.RuntimeLogger;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Pure-Java zero-ART-hook OkHttp responsibility-chain probe.
 *
 * <p>Discovers live {@code OkHttpClient} instances (via bounded {@link ObjectGraphScanner} traversal
 * and {@link HostClientRegistry}), atomically appends a JDK dynamic {@link java.lang.reflect.Proxy}
 * interceptor via {@link ChainProxySupport}, skips noisy traffic on the hot path, and reads
 * response bodies non-destructively via {@code Response.peekBody(long)} so the host stream is
 * never consumed.
 */
public final class OkHttpNetworkProbe implements NetworkProbe {

    private static final int MAX_REQUEST_BODY_BYTES = 64 * 1024;
    private static final int MAX_RESPONSE_BODY_BYTES = 128 * 1024;

    private final Set<Object> attachedClients =
            Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
    private final CopyOnWriteArrayList<ObjectGraphScanner.RootProvider> rootProviders =
            new CopyOnWriteArrayList<>();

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

        // 2. Bounded BFS scan from Application and custom root providers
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
            ObjectGraphScanner.ScanResult scan = ObjectGraphScanner.scanRoots(
                    roots,
                    OkHttpNetworkProbe::isOkHttpClient,
                    ObjectGraphScanner.ScanBudget.defaults()
            );
            for (ObjectGraphScanner.Match match : scan.matches) {
                if (match.value != null && seen.add(match.value)) {
                    candidates.add(match.value);
                }
            }
        }

        int newlyAttached = 0;
        for (Object client : candidates) {
            if (attachClient(client, context, pipeline, registry)) {
                newlyAttached++;
            }
        }
        return new AttachResult(candidates.size(), newlyAttached, "okhttp-scan");
    }

    /**
     * Attaches a pure-Java observing interceptor to a single {@code OkHttpClient} instance.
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

        Field interceptorsField = findInterceptorsField(client.getClass());
        if (interceptorsField == null) {
            return false;
        }

        ClassLoader fallbackCl = context != null ? context.getClassLoader() : client.getClass().getClassLoader();
        Class<?> interceptorIface = resolveInterceptorInterface(client, interceptorsField, fallbackCl);
        if (interceptorIface == null || !interceptorIface.isInterface()) {
            return false;
        }

        final String procName = context != null ? context.getProcessName() : "";
        final String pkgName = context != null ? context.getPackageName() : "";

        Object anchor = new Object();
        Object proxyInterceptor = ChainProxySupport.wrapWithInterfaces(
                anchor,
                new Class<?>[]{interceptorIface},
                (target, method, args) -> {
                    if (args != null && args.length == 1 && args[0] != null) {
                        return handleInterceptCall(args[0], procName, pkgName, pipeline);
                    }
                    return ChainProxySupport.invokeTarget(target, method, args);
                },
                fallbackCl
        );
        if (proxyInterceptor == null) {
            return false;
        }

        ChainProxySupport.ReplaceResult res = ChainProxySupport.appendWithCopyOnWriteList(
                client,
                interceptorsField,
                proxyInterceptor,
                ChainProxySupport::isManagedProxy
        );
        if (res.success) {
            attachedClients.add(client);
            if (res.replacedCount > 0) {
                RuntimeLogger.i("OkHttpNetworkProbe attached to " + client.getClass().getName()
                        + " (totalInterceptors=" + res.totalElements + ")");
                return true;
            }
        }
        return false;
    }

    public static boolean isOkHttpClient(Object candidate) {
        if (candidate == null) {
            return false;
        }
        Class<?> cls = candidate.getClass();
        String name = cls.getName();
        if ("okhttp3.OkHttpClient".equals(name)) {
            return true;
        }
        // Structural duck-type match for shaded/obfuscated/simulated OkHttp clients:
        // has a List field named "interceptors" and a 1-arg "newCall" method.
        Field interceptors = AppRuntimeContext.findFieldOrNull(cls, "interceptors");
        if (interceptors == null || !List.class.isAssignableFrom(interceptors.getType())) {
            return false;
        }
        return hasSingleArgMethodNamed(cls, "newCall");
    }

    private static boolean hasSingleArgMethodNamed(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (name.equals(m.getName()) && m.getParameterTypes().length == 1) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Field findInterceptorsField(Class<?> clientCls) {
        Field named = AppRuntimeContext.findFieldOrNull(clientCls, "interceptors");
        if (named != null && !Modifier.isStatic(named.getModifiers())
                && List.class.isAssignableFrom(named.getType())) {
            return named;
        }
        return null;
    }

    private static Class<?> resolveInterceptorInterface(
            Object client,
            Field interceptorsField,
            ClassLoader fallbackCl
    ) {
        ClassLoader cl = client.getClass().getClassLoader();
        if (cl == null) cl = fallbackCl;

        // 1. Sibling Interceptor interface in same enclosing/package namespace (supports test doubles & shaded OkHttp)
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

        // 3. Inspect existing interceptor elements for an interface with a 1-arg intercept method
        List<Object> existing = ChainProxySupport.snapshotListField(client, interceptorsField);
        for (Object elem : existing) {
            if (elem == null) continue;
            for (Class<?> iface : ChainProxySupport.collectAllInterfaces(elem.getClass())) {
                if (hasSingleArgMethodNamed(iface, "intercept")) {
                    return iface;
                }
            }
        }
        return null;
    }

    private Object handleInterceptCall(
            Object chain,
            String processName,
            String packageName,
            CapturePipeline pipeline
    ) throws Throwable {
        Object request = AppRuntimeContext.invokeNoArg(chain, "request");
        Method proceedMethod = findProceedMethod(chain, request);
        if (proceedMethod == null || request == null) {
            return null;
        }

        String methodName = extractStringMethod(request, "method");
        Object urlObj = AppRuntimeContext.invokeNoArg(request, "url");
        String url = urlObj != null ? urlObj.toString() : "";

        Object reqBodyObj = AppRuntimeContext.invokeNoArg(request, "body");
        String reqContentType = extractContentType(reqBodyObj);
        long reqContentLength = extractContentLength(reqBodyObj);

        // Hot-path noise filter: skip body cloning and record allocation immediately
        if (pipeline.shouldSkipRequest(methodName, url, reqContentType, reqContentLength)) {
            return ChainProxySupport.invokeTarget(chain, proceedMethod, new Object[]{request});
        }

        Map<String, String> reqHeaders = extractHeaders(request);
        if (reqContentType.isEmpty()) {
            reqContentType = findHeaderIgnoreCase(reqHeaders, "content-type");
        }
        BodySlice reqSlice = readRequestBodySafely(reqBodyObj, request.getClass().getClassLoader());

        long startMs = System.currentTimeMillis();
        long startNs = System.nanoTime();
        Object response;
        try {
            response = ChainProxySupport.invokeTarget(chain, proceedMethod, new Object[]{request});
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
        }

        long durationMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
        if (response == null) {
            return null;
        }

        try {
            int statusCode = extractIntMethod(response, "code");
            Map<String, String> respHeaders = extractHeaders(response);
            Object respBodyObj = AppRuntimeContext.invokeNoArg(response, "body");
            String respContentType = extractContentType(respBodyObj);
            if (respContentType.isEmpty()) {
                respContentType = findHeaderIgnoreCase(respHeaders, "content-type");
            }
            long respContentLength = extractContentLength(respBodyObj);
            if (pipeline.shouldSkipResponse(respContentType, respContentLength)) {
                return response;
            }

            // Non-destructive peekBody(long) clone: NEVER consumes the host's live ResponseBody stream.
            BodySlice respSlice = peekResponseBodySafely(response);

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

    private static Method findProceedMethod(Object chain, Object request) {
        if (chain == null) return null;
        if (request != null) {
            Method exact = AppRuntimeContext.findMethodOrNull(chain.getClass(), "proceed", request.getClass());
            if (exact != null) return exact;
        }
        for (Class<?> c = chain.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if ("proceed".equals(m.getName()) && m.getParameterTypes().length == 1) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        return null;
    }

    private static final class BodySlice {
        static final BodySlice EMPTY = new BodySlice("", false);
        final String text;
        final boolean truncated;

        BodySlice(String text, boolean truncated) {
            this.text = text != null ? text : "";
            this.truncated = truncated;
        }
    }

    private static BodySlice readRequestBodySafely(Object reqBody, ClassLoader cl) {
        if (reqBody == null) {
            return BodySlice.EMPTY;
        }
        try {
            // Skip one-shot streaming request bodies so uploads are never consumed prematurely.
            Object oneShot = AppRuntimeContext.invokeNoArg(reqBody, "isOneShot");
            if (Boolean.TRUE.equals(oneShot)) {
                return BodySlice.EMPTY;
            }
            // 1. Standard OkHttp path: writeTo(okio.Buffer)
            Class<?> okioBufferCls = AppRuntimeContext.findClassOrNull("okio.Buffer", cl);
            Class<?> bufferedSinkCls = AppRuntimeContext.findClassOrNull("okio.BufferedSink", cl);
            if (okioBufferCls != null && bufferedSinkCls != null) {
                Method writeTo = AppRuntimeContext.findMethodOrNull(reqBody.getClass(), "writeTo", bufferedSinkCls);
                if (writeTo != null) {
                    Object buffer = okioBufferCls.getDeclaredConstructor().newInstance();
                    writeTo.invoke(reqBody, buffer);
                    Object sizeObj = AppRuntimeContext.invokeNoArg(buffer, "size");
                    long size = sizeObj instanceof Number ? ((Number) sizeObj).longValue() : 0L;
                    boolean truncated = size > MAX_REQUEST_BODY_BYTES;
                    Method readUtf8 = AppRuntimeContext.findMethodOrNull(okioBufferCls, "readUtf8", long.class);
                    Object textObj;
                    if (readUtf8 != null && size > 0L) {
                        textObj = readUtf8.invoke(buffer, Math.min(size, (long) MAX_REQUEST_BODY_BYTES));
                    } else {
                        textObj = AppRuntimeContext.invokeNoArg(buffer, "readUtf8");
                    }
                    return new BodySlice(textObj instanceof String ? (String) textObj : "", truncated);
                }
            }

            // 2. OutputStream fallback (supports lightweight custom/test RequestBody)
            Method writeOs = AppRuntimeContext.findMethodOrNull(reqBody.getClass(), "writeTo", OutputStream.class);
            if (writeOs != null) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream(256);
                writeOs.invoke(reqBody, baos);
                return sliceBytes(baos.toByteArray(), MAX_REQUEST_BODY_BYTES);
            }

            // 3. Direct UTF-8 string accessor fallback for test doubles
            Object asStr = AppRuntimeContext.invokeNoArg(reqBody, "asString");
            if (asStr instanceof String) {
                return sliceString((String) asStr, MAX_REQUEST_BODY_BYTES);
            }
        } catch (Throwable ignored) {
        }
        return BodySlice.EMPTY;
    }

    private static BodySlice peekResponseBodySafely(Object response) {
        if (response == null) {
            return BodySlice.EMPTY;
        }
        try {
            Method peekMid = AppRuntimeContext.findMethodOrNull(response.getClass(), "peekBody", long.class);
            if (peekMid == null) {
                return BodySlice.EMPTY;
            }
            Object peeked = peekMid.invoke(response, (long) MAX_RESPONSE_BODY_BYTES + 1L);
            if (peeked == null) {
                return BodySlice.EMPTY;
            }
            Object strObj = AppRuntimeContext.invokeNoArg(peeked, "string");
            if (strObj instanceof String) {
                return sliceString((String) strObj, MAX_RESPONSE_BODY_BYTES);
            }
        } catch (Throwable ignored) {
        }
        return BodySlice.EMPTY;
    }

    private static BodySlice sliceBytes(byte[] bytes, int maxBytes) {
        if (bytes == null || bytes.length == 0) {
            return BodySlice.EMPTY;
        }
        boolean truncated = bytes.length > maxBytes;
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
        return ct != null ? ct.toString() : "";
    }

    private static long extractContentLength(Object bodyObj) {
        if (bodyObj == null) return -1L;
        Object len = AppRuntimeContext.invokeNoArg(bodyObj, "contentLength");
        return len instanceof Number ? ((Number) len).longValue() : -1L;
    }

    private static String extractStringMethod(Object target, String methodName) {
        Object v = AppRuntimeContext.invokeNoArg(target, methodName);
        return v instanceof String ? (String) v : "";
    }

    private static int extractIntMethod(Object target, String methodName) {
        Object v = AppRuntimeContext.invokeNoArg(target, methodName);
        return v instanceof Number ? ((Number) v).intValue() : 0;
    }

    private static Map<String, String> extractHeaders(Object carrier) {
        Map<String, String> out = new LinkedHashMap<>();
        Object headersObj = AppRuntimeContext.invokeNoArg(carrier, "headers");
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
                            out.put(String.valueOf(k), String.valueOf(v));
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return out;
    }

    private static String findHeaderIgnoreCase(Map<String, String> headers, String targetKey) {
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (targetKey.equalsIgnoreCase(e.getKey())) {
                return e.getValue();
            }
        }
        return "";
    }
}
