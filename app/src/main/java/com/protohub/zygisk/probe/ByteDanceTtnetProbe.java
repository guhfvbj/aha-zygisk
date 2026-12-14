package com.protohub.zygisk.probe;

import com.protohub.zygisk.bridge.HostClientRegistry;
import com.protohub.zygisk.capture.CaptureObservationScope;
import com.protohub.zygisk.capture.CapturePipeline;
import com.protohub.zygisk.capture.CaptureRecord;
import com.protohub.zygisk.runtime.AppRuntimeContext;
import com.protohub.zygisk.runtime.ChainProxySupport;
import com.protohub.zygisk.runtime.DexStaticHolderIndexer;
import com.protohub.zygisk.runtime.ObjectGraphScanner;
import com.protohub.zygisk.runtime.RuntimeLogger;
import com.protohub.zygisk.runtime.WeakIdentitySet;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Pure-Java zero-ART-hook ByteDance TTNet / {@code com.bytedance.retrofit2.Retrofit} probe.
 *
 * <p>Discovers live {@code com.bytedance.retrofit2.Retrofit} instances (from the shared runtime
 * roots + bounded {@link ObjectGraphScanner}) and already-loaded
 * {@code com.bytedance.ttnet.utils.RetrofitUtils#sInterceptors} static registries, then appends a
 * dynamic proxy implementing {@code com.bytedance.retrofit2.intercept.Interceptor} via
 * {@link ChainProxySupport#appendWithCopyOnWriteList} to emit {@code stack="ttnet"} records.
 */
public final class ByteDanceTtnetProbe implements NetworkProbe {

    private static final String CLS_BD_RETROFIT = "com.bytedance.retrofit2.Retrofit";
    private static final String CLS_BD_INTERCEPTOR = "com.bytedance.retrofit2.intercept.Interceptor";
    private static final String CLS_RETROFIT_UTILS = "com.bytedance.ttnet.utils.RetrofitUtils";

    private static final int MAX_REQUEST_BODY_BYTES = 64 * 1024;
    private static final int MAX_RESPONSE_BODY_BYTES = 128 * 1024;

    private final WeakIdentitySet<Object> attachedTargets = new WeakIdentitySet<>();
    private final CopyOnWriteArrayList<ObjectGraphScanner.RootProvider> rootProviders =
            new CopyOnWriteArrayList<>();

    public void addRootProvider(ObjectGraphScanner.RootProvider provider) {
        if (provider != null) {
            rootProviders.addIfAbsent(provider);
        }
    }

    @Override
    public String name() {
        return "ttnet";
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
            roots.add(new ObjectGraphScanner.NamedRoot("application", context.getApplication()));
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

        int discovered = 0;
        int newlyAttached = 0;

        // 1. Scan object graph for live com.bytedance.retrofit2.Retrofit instances
        Set<Object> seenClients = Collections.newSetFromMap(new IdentityHashMap<>());
        for (HostClientRegistry.ClientEntry entry : registry.getAll(HostClientRegistry.ClientType.TTNET)) {
            if (entry.instance != null && isByteDanceRetrofit(entry.instance) && seenClients.add(entry.instance)) {
                discovered++;
                if (attachRetrofit(entry.instance, context, pipeline, registry)) {
                    newlyAttached++;
                }
            }
        }

        if (!roots.isEmpty()) {
            ObjectGraphScanner.ScanBudget budget = ObjectGraphScanner.ScanBudget.defaults()
                    .withAllNonFrameworkStatics(ObjectGraphScanner.ScanBudget.DEFAULT_MAX_STATIC_CLASSES);
            ObjectGraphScanner.ScanResult scan = ObjectGraphScanner.scanRoots(
                    roots,
                    ByteDanceTtnetProbe::isByteDanceRetrofit,
                    budget
            );
            for (ObjectGraphScanner.Match m : scan.matches) {
                if (m.value != null && seenClients.add(m.value)) {
                    discovered++;
                    if (attachRetrofit(m.value, context, pipeline, registry)) {
                        newlyAttached++;
                    }
                }
            }
        }

        // 2. Check already-loaded com.bytedance.ttnet.utils.RetrofitUtils.sInterceptors (zero <clinit>)
        ClassLoader cl = context.getClassLoader();
        if (cl != null) {
            Class<?> utilsCls = DexStaticHolderIndexer.findLoadedClassDefault(cl, CLS_RETROFIT_UTILS);
            if (utilsCls != null) {
                discovered++;
                if (attachStaticRegistry(utilsCls, context, pipeline, registry)) {
                    newlyAttached++;
                }
            }
        }

        return new AttachResult(discovered, newlyAttached, "ttnet-scan");
    }

    /**
     * Recognizes {@code com.bytedance.retrofit2.Retrofit} and compatible ByteDance Retrofit forks
     * (carrying {@code mInterceptors} list alongside {@code mHttpClient}/{@code mServer}/{@code serviceMethodCache}).
     */
    public static boolean isByteDanceRetrofit(Object candidate) {
        if (candidate == null) {
            return false;
        }
        Class<?> cls = candidate.getClass();
        String name = cls.getName();
        if (CLS_BD_RETROFIT.equals(name) || AppRuntimeContext.matchesHierarchy(cls, CLS_BD_RETROFIT)) {
            return true;
        }
        if (name.startsWith("java.") || name.startsWith("javax.")
                || name.startsWith("android.") || name.startsWith("androidx.")
                || name.startsWith("retrofit2.") || OkHttpNetworkProbe.isOkHttpClient(candidate)) {
            return false;
        }
        Field interceptors = AppRuntimeContext.findFieldOrNull(cls, "mInterceptors");
        if (interceptors == null || Modifier.isStatic(interceptors.getModifiers())
                || !List.class.isAssignableFrom(interceptors.getType())) {
            return false;
        }
        return AppRuntimeContext.findFieldOrNull(cls, "mHttpClient") != null
                || AppRuntimeContext.findFieldOrNull(cls, "mServer") != null
                || AppRuntimeContext.findFieldOrNull(cls, "serviceMethodCache") != null
                || AppRuntimeContext.findFieldOrNull(cls, "mConverterFactories") != null;
    }

    /**
     * Attaches a read-only interceptor proxy to a live ByteDance {@code Retrofit} instance.
     */
    public boolean attachRetrofit(
            Object retrofit,
            AppRuntimeContext context,
            CapturePipeline pipeline,
            HostClientRegistry registry
    ) {
        if (retrofit == null || pipeline == null) {
            return false;
        }
        if (registry != null) {
            registry.register(HostClientRegistry.ClientType.TTNET, retrofit.getClass().getSimpleName(), retrofit);
        }
        if (attachedTargets.contains(retrofit)) {
            return false;
        }

        Field listField = findInterceptorsField(retrofit.getClass(), false);
        if (listField == null) {
            return false;
        }
        ClassLoader cl = retrofit.getClass().getClassLoader();
        if (cl == null && context != null) {
            cl = context.getClassLoader();
        }
        Class<?> interceptorIface = resolveInterceptorInterface(retrofit, listField, cl);
        if (interceptorIface == null || !interceptorIface.isInterface()) {
            return false;
        }

        Object proxy = buildInterceptorProxy(interceptorIface, context, pipeline, cl);
        if (proxy == null) {
            return false;
        }

        ChainProxySupport.ReplaceResult res = ChainProxySupport.appendWithCopyOnWriteList(
                retrofit,
                listField,
                proxy,
                ChainProxySupport::isManagedProxy
        );
        if (res.success) {
            attachedTargets.add(retrofit);
            if (res.replacedCount > 0) {
                RuntimeLogger.i("ByteDanceTtnetProbe attached to " + retrofit.getClass().getName()
                        + " (slot=" + listField.getName() + ", totalInterceptors=" + res.totalElements + ")");
                return true;
            }
        }
        return false;
    }

    /**
     * Attaches a read-only interceptor proxy to a static TTNet interceptor list holder (such as
     * {@code com.bytedance.ttnet.utils.RetrofitUtils#sInterceptors}).
     */
    public boolean attachStaticRegistry(
            Class<?> utilsClass,
            AppRuntimeContext context,
            CapturePipeline pipeline,
            HostClientRegistry registry
    ) {
        if (utilsClass == null || pipeline == null) {
            return false;
        }
        if (attachedTargets.contains(utilsClass)) {
            return false;
        }

        Field listField = findInterceptorsField(utilsClass, true);
        if (listField == null) {
            return false;
        }
        ClassLoader cl = utilsClass.getClassLoader();
        if (cl == null && context != null) {
            cl = context.getClassLoader();
        }
        Class<?> interceptorIface = resolveInterceptorInterface(null, listField, cl);
        if (interceptorIface == null || !interceptorIface.isInterface()) {
            return false;
        }

        Object proxy = buildInterceptorProxy(interceptorIface, context, pipeline, cl);
        if (proxy == null) {
            return false;
        }

        ChainProxySupport.ReplaceResult res = ChainProxySupport.appendWithCopyOnWriteList(
                null,
                listField,
                proxy,
                ChainProxySupport::isManagedProxy
        );
        if (res.success) {
            attachedTargets.add(utilsClass);
            if (registry != null) {
                registry.register(HostClientRegistry.ClientType.TTNET, utilsClass.getSimpleName(), utilsClass);
            }
            if (res.replacedCount > 0) {
                RuntimeLogger.i("ByteDanceTtnetProbe attached static registry " + utilsClass.getName()
                        + "." + listField.getName() + " (totalInterceptors=" + res.totalElements + ")");
                return true;
            }
        }
        return false;
    }

    private Object buildInterceptorProxy(
            Class<?> interceptorIface,
            AppRuntimeContext context,
            CapturePipeline pipeline,
            ClassLoader fallbackCl
    ) {
        final String procName = context != null ? context.getProcessName() : "";
        final String pkgName = context != null ? context.getPackageName() : "";
        return ChainProxySupport.wrapWithInterfaces(
                new Object(),
                new Class<?>[]{interceptorIface},
                (target, method, args) -> {
                    if (args != null && args.length == 1 && args[0] != null) {
                        return handleInterceptCall(args[0], procName, pkgName, pipeline);
                    }
                    return ChainProxySupport.invokeTarget(target, method, args);
                },
                fallbackCl
        );
    }

    private static Field findInterceptorsField(Class<?> cls, boolean staticOnly) {
        String[] preferred = staticOnly
                ? new String[]{"sInterceptors", "interceptors"}
                : new String[]{"mInterceptors", "interceptors"};
        for (String name : preferred) {
            Field f = staticOnly
                    ? AppRuntimeContext.findStaticFieldOrNull(cls, name)
                    : AppRuntimeContext.findFieldOrNull(cls, name);
            if (f != null
                    && Modifier.isStatic(f.getModifiers()) == staticOnly
                    && List.class.isAssignableFrom(f.getType())) {
                return f;
            }
        }
        return null;
    }

    private static Class<?> resolveInterceptorInterface(Object owner, Field listField, ClassLoader cl) {
        // 1. Standard com.bytedance.retrofit2.intercept.Interceptor
        if (cl != null) {
            Class<?> std = AppRuntimeContext.findClassOrNull(CLS_BD_INTERCEPTOR, cl);
            if (std != null && std.isInterface()) {
                return std;
            }
        }

        // 2. Generic signature List<I>
        try {
            Type g = listField.getGenericType();
            if (g instanceof ParameterizedType) {
                Type[] args = ((ParameterizedType) g).getActualTypeArguments();
                if (args != null && args.length == 1) {
                    Type arg = args[0];
                    if (arg instanceof WildcardType) {
                        Type[] upper = ((WildcardType) arg).getUpperBounds();
                        if (upper != null && upper.length > 0) arg = upper[0];
                    }
                    if (arg instanceof Class<?> && ((Class<?>) arg).isInterface()
                            && isTtnetInterceptorInterface((Class<?>) arg)) {
                        return (Class<?>) arg;
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        // 3. Runtime elements in the list
        List<Object> snap = ChainProxySupport.snapshotListField(owner, listField);
        for (Object elem : snap) {
            if (elem == null) continue;
            for (Class<?> iface : ChainProxySupport.collectAllInterfaces(elem.getClass())) {
                if (isTtnetInterceptorInterface(iface)) {
                    return iface;
                }
            }
        }
        return null;
    }

    private static boolean isTtnetInterceptorInterface(Class<?> iface) {
        if (iface == null || !iface.isInterface()) return false;
        Method[] methods = iface.getMethods();
        int nonObject = 0;
        boolean hasInterceptShape = false;
        for (Method m : methods) {
            if (Modifier.isStatic(m.getModifiers())) continue;
            String n = m.getName();
            if ("equals".equals(n) || "hashCode".equals(n) || "toString".equals(n)) continue;
            nonObject++;
            if (m.getParameterTypes().length == 1 && !m.getReturnType().isPrimitive()) {
                if ("intercept".equals(n)) {
                    return true;
                }
                hasInterceptShape = true;
            }
        }
        return nonObject == 1 && hasInterceptShape;
    }

    private Object handleInterceptCall(
            Object chain,
            String processName,
            String packageName,
            CapturePipeline pipeline
    ) throws Throwable {
        Method requestMethod = findMethodOrNull(chain.getClass(), "request", 0);
        Method proceedMethod = findMethodOrNull(chain.getClass(), "proceed", 1);
        if (requestMethod == null || proceedMethod == null) {
            return null;
        }

        Object request = AppRuntimeContext.invokeNoArg(chain, requestMethod.getName());
        if (request == null) {
            return null;
        }

        String methodName = readString(request, "getMethod", "method");
        if (methodName.isEmpty()) methodName = "GET";
        methodName = methodName.toUpperCase(Locale.US);
        String url = readString(request, "getUrl", "url");
        Object reqBodyObj = readObject(request, "getBody", "body");
        String reqContentType = readString(reqBodyObj, "mimeType", "mimeType");
        long reqContentLength = readLong(reqBodyObj, "length", "length");

        boolean insideBridgeScope = CaptureObservationScope.isClientProbeActive();
        if (insideBridgeScope || pipeline.shouldSkipRequest(methodName, url, reqContentType, reqContentLength)) {
            boolean trackAuth = pipeline.getAuthVault() != null && url != null && !url.isEmpty();
            Map<String, String> authReqHeaders = trackAuth
                    ? extractHeaderList(readObject(request, "getHeaders", "headers"))
                    : null;
            Object skippedResp;
            CaptureObservationScope.enter();
            try {
                skippedResp = ChainProxySupport.invokeTarget(chain, proceedMethod, new Object[]{request});
            } finally {
                CaptureObservationScope.exit();
            }
            if (trackAuth) {
                Map<String, String> authRespHeaders = null;
                if (skippedResp != null) {
                    try {
                        authRespHeaders = extractHeaderList(AppRuntimeContext.invokeNoArg(skippedResp, "headers"));
                        if (authRespHeaders.isEmpty()) {
                            Object rawResp = AppRuntimeContext.invokeNoArg(skippedResp, "raw");
                            if (rawResp != null) {
                                authRespHeaders = extractHeaderList(readObject(rawResp, "getHeaders", "headers"));
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
                pipeline.observeAuthHeaders(url, authReqHeaders, authRespHeaders);
            }
            return skippedResp;
        }

        Map<String, String> reqHeaders = extractHeaderList(readObject(request, "getHeaders", "headers"));
        if (reqContentType.isEmpty()) {
            reqContentType = findHeaderIgnoreCase(reqHeaders, "content-type");
        }
        BodySlice reqSlice = readTypedOutputSafely(reqBodyObj);

        long startMs = System.currentTimeMillis();
        long startNs = System.nanoTime();
        Object ssResponse;
        CaptureObservationScope.enter();
        try {
            ssResponse = ChainProxySupport.invokeTarget(chain, proceedMethod, new Object[]{request});
        } catch (Throwable t) {
            long durationMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
            CaptureRecord errRecord = CaptureRecord.builder()
                    .timestampMs(startMs)
                    .processName(processName)
                    .packageName(packageName)
                    .stack("ttnet")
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
        if (ssResponse == null) {
            return null;
        }

        try {
            Object rawResp = AppRuntimeContext.invokeNoArg(ssResponse, "raw");
            int statusCode = readInt(ssResponse, "code", "code");
            if (statusCode <= 0 && rawResp != null) {
                statusCode = readInt(rawResp, "getStatus", "status");
            }
            Map<String, String> respHeaders = extractHeaderList(AppRuntimeContext.invokeNoArg(ssResponse, "headers"));
            if (respHeaders.isEmpty() && rawResp != null) {
                respHeaders = extractHeaderList(readObject(rawResp, "getHeaders", "headers"));
            }

            Object rawTypedInput = rawResp != null ? readObject(rawResp, "getBody", "body") : null;
            String respContentType = readString(rawTypedInput, "mimeType", "mimeType");
            if (respContentType.isEmpty()) {
                respContentType = findHeaderIgnoreCase(respHeaders, "content-type");
            }
            long respContentLength = readLong(rawTypedInput, "length", "length");

            if (pipeline.shouldSkipResponse(respContentType, respContentLength)) {
                pipeline.observeAuthHeaders(url, reqHeaders, respHeaders);
            } else {
                BodySlice respSlice = readResponseBodyNonDestructive(ssResponse, rawTypedInput);
                CaptureRecord record = CaptureRecord.builder()
                        .timestampMs(startMs)
                        .processName(processName)
                        .packageName(packageName)
                        .stack("ttnet")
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
            }
        } catch (Throwable ignored) {
        }

        return ssResponse;
    }

    private static final class BodySlice {
        final String text;
        final boolean truncated;

        BodySlice(String text, boolean truncated) {
            this.text = text != null ? text : "";
            this.truncated = truncated;
        }
    }

    private static BodySlice readTypedOutputSafely(Object typedOutput) {
        if (typedOutput == null) {
            return new BodySlice("", false);
        }
        try {
            Object rawBytes = AppRuntimeContext.invokeNoArg(typedOutput, "getBytes");
            if (rawBytes instanceof byte[]) {
                return sliceUtf8((byte[]) rawBytes, MAX_REQUEST_BODY_BYTES);
            }
            Method writeTo = typedOutput.getClass().getMethod("writeTo", OutputStream.class);
            writeTo.setAccessible(true);
            BoundedOutputStream bos = new BoundedOutputStream(MAX_REQUEST_BODY_BYTES);
            writeTo.invoke(typedOutput, bos);
            return new BodySlice(bos.toUtf8String(), bos.truncated);
        } catch (Throwable ignored) {
            return new BodySlice("", false);
        }
    }

    private static BodySlice readResponseBodyNonDestructive(Object ssResponse, Object rawTypedInput) {
        try {
            // 1. TypedByteArray.getBytes() is non-destructive (in-memory byte array)
            if (rawTypedInput != null) {
                Object rawBytes = AppRuntimeContext.invokeNoArg(rawTypedInput, "getBytes");
                if (rawBytes instanceof byte[]) {
                    return sliceUtf8((byte[]) rawBytes, MAX_RESPONSE_BODY_BYTES);
                }
            }
            // 2. Deserialized SsResponse.body() if already a String / CharSequence / TypedByteArray
            Object parsedBody = AppRuntimeContext.invokeNoArg(ssResponse, "body");
            if (parsedBody instanceof CharSequence) {
                String s = parsedBody.toString();
                if (s.length() > MAX_RESPONSE_BODY_BYTES) {
                    return new BodySlice(s.substring(0, MAX_RESPONSE_BODY_BYTES), true);
                }
                return new BodySlice(s, false);
            }
            if (parsedBody != null) {
                Object parsedBytes = AppRuntimeContext.invokeNoArg(parsedBody, "getBytes");
                if (parsedBytes instanceof byte[]) {
                    return sliceUtf8((byte[]) parsedBytes, MAX_RESPONSE_BODY_BYTES);
                }
            }
        } catch (Throwable ignored) {
        }
        return new BodySlice("", false);
    }

    private static BodySlice sliceUtf8(byte[] data, int maxBytes) {
        if (data == null || data.length == 0) {
            return new BodySlice("", false);
        }
        boolean truncated = data.length > maxBytes;
        int len = Math.min(data.length, maxBytes);
        return new BodySlice(new String(data, 0, len, StandardCharsets.UTF_8), truncated);
    }

    private static final class BoundedOutputStream extends OutputStream {
        private final int maxBytes;
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream(256);
        boolean truncated = false;

        BoundedOutputStream(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public void write(int b) {
            if (buf.size() < maxBytes) {
                buf.write(b);
            } else {
                truncated = true;
            }
        }

        @Override
        public void write(byte[] b, int off, int len) {
            if (b == null || len <= 0) return;
            int room = maxBytes - buf.size();
            if (room > 0) {
                int keep = Math.min(room, len);
                buf.write(b, off, keep);
                if (len > room) truncated = true;
            } else {
                truncated = true;
            }
        }

        String toUtf8String() {
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static Map<String, String> extractHeaderList(Object rawList) {
        Map<String, String> out = new LinkedHashMap<>();
        if (!(rawList instanceof List)) {
            return out;
        }
        for (Object item : (List<?>) rawList) {
            if (item == null) continue;
            String k = readString(item, "getName", "name");
            String v = readString(item, "getValue", "value");
            if (!k.isEmpty()) {
                String prev = out.get(k);
                out.put(k, prev == null ? v : (prev + ", " + v));
            }
        }
        return out;
    }

    private static Method findMethodOrNull(Class<?> cls, String name, int paramCount) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (name.equals(m.getName()) && m.getParameterTypes().length == paramCount) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        for (Class<?> iface : ChainProxySupport.collectAllInterfaces(cls)) {
            for (Method m : iface.getMethods()) {
                if (name.equals(m.getName()) && m.getParameterTypes().length == paramCount) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        return null;
    }

    private static Object readObject(Object target, String getter, String field) {
        if (target == null) return null;
        Object val = AppRuntimeContext.invokeNoArg(target, getter);
        if (val != null) return val;
        return AppRuntimeContext.getFieldValue(target, field);
    }

    private static String readString(Object target, String getter, String field) {
        Object val = readObject(target, getter, field);
        return val instanceof String ? (String) val : "";
    }

    private static int readInt(Object target, String getter, String field) {
        Object val = readObject(target, getter, field);
        return val instanceof Number ? ((Number) val).intValue() : 0;
    }

    private static long readLong(Object target, String getter, String field) {
        Object val = readObject(target, getter, field);
        return val instanceof Number ? ((Number) val).longValue() : -1L;
    }

    private static String findHeaderIgnoreCase(Map<String, String> headers, String keyLower) {
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(keyLower)) {
                return e.getValue() != null ? e.getValue() : "";
            }
        }
        return "";
    }
}
