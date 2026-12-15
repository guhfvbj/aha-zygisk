package com.aha.zygisk.probe.rpc;

import com.aha.zygisk.bridge.ProtocolRequest;
import com.aha.zygisk.bridge.ProtocolResponse;
import com.aha.zygisk.capture.CaptureObservationScope;
import com.aha.zygisk.runtime.AppRuntimeContext;
import com.aha.zygisk.runtime.ChainProxySupport;
import com.aha.zygisk.runtime.DexStaticHolderIndexer;
import com.aha.zygisk.runtime.ObjectGraphScanner;
import com.aha.zygisk.runtime.WeakIdentitySet;

import org.json.JSONObject;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Proxy;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.Vector;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-Java zero-ART-hook {@link RpcQueueAdapter} for WeChat {@code NetSceneQueue} /
 * {@code NetSceneBase} / {@code CommReqResp} / {@code IOnSceneEnd}.
 *
 * <p>Attaches a strictly read-only {@link java.lang.reflect.Proxy} listener implementing
 * {@code IOnSceneEnd} to observe completed scenes and serialize their request/response Protobuf
 * POJOs via {@link ReflectiveObjectSerializer}.
 *
 * <p>Includes a mandatory built-in safety guardrail blocking state-mutating, sync-critical, or
 * account/payment CGIs (such as {@code newsync}, {@code newsendmsg}, {@code sendmsg},
 * {@code uploadmsgimg}, {@code oplog}, auth/payment CGIs) from bridge execution unless
 * {@link ProtocolRequest#allowUnsafeRpc} is explicitly set to {@code true}.
 */
public final class WeChatNetSceneAdapter implements RpcQueueAdapter {

    public static final String ADAPTER_ID = "wechat-netscene";
    public static final String STACK_NAME = "wechat-netscene";
    private static final String EXECUTOR_NAME = "rpc-executor";

    private static final String[] ENV_PROBE_CLASSES = {
            "com.tencent.mm.modelbase.NetSceneQueue",
            "com.tencent.mm.modelbase.NetSceneBase",
            "com.tencent.mm.modelbase.CommReqResp",
            "com.tencent.mm.modelbase.s1",
            "com.tencent.mm.modelbase.u0",
            "com.tencent.mm.modelbase.n1",
            "com.tencent.mm.modelbase.o",
    };

    /**
     * CGI URI substrings that mutate sync state, send messages/media, alter account auth, or
     * initiate financial transactions. Blocked by default during bridge RPC replay.
     */
    private static final List<String> UNSAFE_URI_SUBSTRINGS = Collections.unmodifiableList(Arrays.asList(
            "newsync",
            "synccheck",
            "newinit",
            "oplog",
            "newsendmsg",
            "sendmsg",
            "sendappmsg",
            "uploadmsgimg",
            "uploadvideo",
            "uploadvoice",
            "revokemsg",
            "sendpat",
            "verifyuser",
            "manualauth",
            "autoauth",
            "logout",
            "bindopmobile",
            "setpwd",
            "moduser",
            "tenpay",
            "wcpay",
            "offlinepay",
            "f2fpay",
            "transfer",
            "hongbao"
    ));

    /**
     * Known state-mutating / sync-critical WeChat NetScene type IDs blocked by default.
     */
    private static final Set<Integer> UNSAFE_SCENE_TYPES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            110,  // uploadmsgimg
            138,  // newsync
            139,  // newinit
            237,  // sendmsg
            252,  // manualauth
            522,  // newsendmsg
            681,  // oplog
            701,  // manualauth (legacy)
            702,  // autoauth
            763   // autoauth (newer)
    )));

    private static final int MAX_DEDUP_ENTRIES = 128;

    private final boolean forceEnvironmentPresent;
    private final WeakIdentitySet<Object> attachedQueues = new WeakIdentitySet<>();
    private final WeakIdentitySet<Object> activeBridgeScenes = new WeakIdentitySet<>();
    private final ConcurrentHashMap<String, Class<?>> observedSceneClassByUri = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, Class<?>> observedSceneClassByType = new ConcurrentHashMap<>();

    private final Object dedupLock = new Object();
    private final LinkedHashMap<String, Long> recentSceneCompletions =
            new LinkedHashMap<String, Long>(32, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                    return size() > MAX_DEDUP_ENTRIES;
                }
            };

    public WeChatNetSceneAdapter() {
        this(false);
    }

    /**
     * Test-friendly constructor allowing offline JUnit tests to run with mock NetScene doubles.
     */
    public WeChatNetSceneAdapter(boolean forceEnvironmentPresent) {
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
        if ("com.tencent.mm".equals(context.getPackageName())) {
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
        boolean foundVerifiedQueue = false;

        // 1. Structural check on known obfuscated NetSceneQueue candidate (WeChat 8.0.79: modelbase.s1)
        Class<?> s1Cls = DexStaticHolderIndexer.findLoadedClassDefault(cl, "com.tencent.mm.modelbase.s1");
        if (s1Cls == null && context.isMainProcess()) {
            s1Cls = AppRuntimeContext.findClassOrNull("com.tencent.mm.modelbase.s1", cl);
        }
        if (s1Cls != null && looksLikeNetSceneQueueClass(s1Cls)) {
            if (collectQueueStaticSingletons(s1Cls, roots, seen)) {
                foundVerifiedQueue = true;
            }
        }

        // 2. Un-obfuscated NetSceneQueue & kernel singleton holders
        String[] holders = {
                "com.tencent.mm.modelbase.NetSceneQueue",
                "com.tencent.mm.kernel.g",
                "com.tencent.mm.kernel.j1",
        };
        for (String holderName : holders) {
            Class<?> cls = DexStaticHolderIndexer.findLoadedClassDefault(cl, holderName);
            if (cls == null && context.isMainProcess()) {
                cls = AppRuntimeContext.findClassOrNull(holderName, cl);
            }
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
                                "netscene:" + cls.getSimpleName() + "." + f.getName(), val));
                        if (matchesQueue(val)) {
                            foundVerifiedQueue = true;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        // 3. Cross-version zero-<clinit> scan of already-loaded com.tencent.mm.modelbase.* classes
        if (!foundVerifiedQueue) {
            List<Class<?>> loadedModelbase = DexStaticHolderIndexer.findLoadedClassesWithPrefix(
                    cl, "com.tencent.mm.modelbase.", 128, 150L);
            for (Class<?> cls : loadedModelbase) {
                if (cls != null && cls != s1Cls && looksLikeNetSceneQueueClass(cls)) {
                    if (collectQueueStaticSingletons(cls, roots, seen)) {
                        break;
                    }
                }
            }
        }
        return roots;
    }

    private boolean collectQueueStaticSingletons(
            Class<?> queueCls,
            List<ObjectGraphScanner.NamedRoot> roots,
            Set<Object> seen
    ) {
        boolean found = false;
        try {
            for (Field f : queueCls.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) || f.isSynthetic() || f.getType().isPrimitive()) {
                    continue;
                }
                if (!f.getType().isAssignableFrom(queueCls) && !queueCls.isAssignableFrom(f.getType())) {
                    continue;
                }
                f.setAccessible(true);
                Object val = f.get(null);
                if (val != null && seen.add(val)) {
                    roots.add(new ObjectGraphScanner.NamedRoot(
                            "netscene:" + queueCls.getSimpleName() + "." + f.getName(), val));
                    found = true;
                }
            }
        } catch (Throwable ignored) {
        }
        return found;
    }

    private static boolean looksLikeNetSceneQueueClass(Class<?> cls) {
        if (cls == null || cls.isInterface() || Modifier.isAbstract(cls.getModifiers())
                || isFrameworkClass(cls.getName())) {
            return false;
        }
        Method onSceneEnd = findOnSceneEndMethod(cls);
        if (onSceneEnd == null) {
            return false;
        }
        Class<?> sceneBaseType = onSceneEnd.getParameterTypes()[3];
        if (!isValidSceneBaseType(sceneBaseType)) {
            return false;
        }
        boolean hasMap = false;
        boolean hasQueueCol = false;
        for (Field f : collectInstanceFields(cls)) {
            Class<?> ft = f.getType();
            if (Map.class.isAssignableFrom(ft)) {
                hasMap = true;
            } else if (isQueueCollectionType(ft)) {
                hasQueueCol = true;
            }
        }
        return hasMap && hasQueueCol && hasSceneAcceptingMethod(cls, sceneBaseType);
    }

    @Override
    public boolean matchesQueue(Object candidate) {
        if (candidate == null) {
            return false;
        }
        Class<?> cls = candidate.getClass();
        String name = cls.getName();
        if (isFrameworkClass(name) || Proxy.isProxyClass(cls)) {
            return false;
        }
        if (name.contains("NetSceneQueue")) {
            return true;
        }
        if (findExplicitAddSceneEndListenerMethod(cls) != null && findListenerMapField(candidate) != null) {
            return true;
        }
        // Structural check (covers obfuscated WeChat 8.0.79 com.tencent.mm.modelbase.s1):
        // has onSceneEnd(int, int, String, <SceneBase>) + Map<Integer, Set<...>> listener table
        // + Vector/List/Queue collection field + method accepting <SceneBase>.
        Method onSceneEnd = findOnSceneEndMethod(cls);
        if (onSceneEnd == null) {
            return false;
        }
        Class<?> sceneBaseType = onSceneEnd.getParameterTypes()[3];
        if (!isValidSceneBaseType(sceneBaseType)) {
            return false;
        }
        return hasQueueCollectionField(cls)
                && hasSceneAcceptingMethod(cls, sceneBaseType)
                && findListenerMapField(candidate) != null;
    }

    @Override
    public boolean attachObserver(
            Object queue,
            AppRuntimeContext context,
            RpcEventReporter reporter
    ) {
        if (queue == null || reporter == null) {
            return false;
        }
        if (attachedQueues.contains(queue)) {
            return false;
        }

        ClassLoader fallbackCl = context != null ? context.getClassLoader() : queue.getClass().getClassLoader();
        Class<?> listenerIface = resolveSceneEndListenerInterface(queue);
        if (listenerIface == null || !listenerIface.isInterface()) {
            return false;
        }

        Object observerProxy = ChainProxySupport.wrapWithInterfaces(
                new Object(),
                new Class<?>[]{listenerIface},
                (delegate, method, args) -> {
                    try {
                        handleSceneEndCallback(args, reporter);
                    } catch (Throwable ignored) {
                        // Fail-open: observer errors must never break NetSceneQueue dispatch.
                    }
                    return null;
                },
                fallbackCl
        );
        if (observerProxy == null) {
            return false;
        }

        boolean attached = false;

        // Strategy A: Use explicit addSceneEndListener(int, iface) when plaintext name is present.
        // Never blindly invoke obfuscated (int, iface) methods to avoid calling removeSceneEndListener!
        Method addMethod = findExplicitAddSceneEndListenerMethod(queue.getClass());
        if (addMethod != null) {
            try {
                addMethod.setAccessible(true);
                addMethod.invoke(queue, -1, observerProxy);
                attached = true;
            } catch (Throwable ignored) {
            }
        }

        // Strategy B: Inject read-only observer proxy directly into key -1 global bucket of the
        // queue's Map<Integer, Set<IOnSceneEnd>> field under synchronized(listenerMap) without
        // replacing the Map reference (preserves host synchronization semantics 100%).
        if (!attached) {
            Field listenerMapField = findListenerMapField(queue);
            if (listenerMapField != null) {
                if (injectGlobalBucketListener(queue, listenerMapField, observerProxy)) {
                    attached = true;
                }
            }
        }

        if (attached) {
            attachedQueues.add(queue);
        }
        return attached;
    }

    @Override
    public boolean isUnsafeOperation(String uri, int sceneType) {
        if (sceneType > 0 && UNSAFE_SCENE_TYPES.contains(sceneType)) {
            return true;
        }
        if (uri != null && !uri.isEmpty()) {
            String lower = uri.trim().toLowerCase(Locale.US);
            for (String kw : UNSAFE_URI_SUBSTRINGS) {
                if (lower.contains(kw)) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public ProtocolResponse executeReadOnlyRpc(
            Object queue,
            ProtocolRequest request,
            AppRuntimeContext context
    ) {
        long startNs = System.nanoTime();
        if (queue == null || request == null) {
            return ProtocolResponse.failure(EXECUTOR_NAME, "invalid-rpc-queue-or-request", 0L);
        }

        String uri = resolveTargetUri(request);
        int sceneType = resolveTargetSceneType(request);
        if (uri.isEmpty() && sceneType <= 0) {
            return ProtocolResponse.failure(EXECUTOR_NAME, "missing-rpc-uri-or-type", elapsedMs(startNs));
        }

        // Mandatory safety guardrail: block state-mutating / sync-critical CGIs unless explicitly overridden.
        if (!request.allowUnsafeRpc && isUnsafeOperation(uri, sceneType)) {
            return ProtocolResponse.failure(
                    EXECUTOR_NAME,
                    "blocked-unsafe-rpc:" + (!uri.isEmpty() ? uri : ("type=" + sceneType))
                            + " (set allow_unsafe_rpc=true to override)",
                    elapsedMs(startNs)
            );
        }

        ClassLoader cl = queue.getClass().getClassLoader();
        if (cl == null && context != null) {
            cl = context.getClassLoader();
        }
        Class<?> sceneClass = resolveSceneClassForRequest(request, uri, sceneType, cl);
        if (sceneClass == null) {
            return ProtocolResponse.failure(
                    EXECUTOR_NAME,
                    "scene-class-not-resolved:" + (!uri.isEmpty() ? uri : ("type=" + sceneType)),
                    elapsedMs(startNs)
            );
        }

        Method doSceneMethod = findDoSceneMethod(queue.getClass(), sceneClass);
        if (doSceneMethod == null) {
            return ProtocolResponse.failure(EXECUTOR_NAME, "doScene-method-not-found", elapsedMs(startNs));
        }
        Class<?> listenerIface = resolveSceneEndListenerInterface(queue);
        if (listenerIface == null) {
            return ProtocolResponse.failure(EXECUTOR_NAME, "scene-listener-interface-not-found", elapsedMs(startNs));
        }

        Object scene;
        try {
            scene = instantiateScene(sceneClass, request);
        } catch (Throwable t) {
            return ProtocolResponse.failure(
                    EXECUTOR_NAME,
                    "scene-instantiate-failed:" + t.getClass().getSimpleName() + ": " + t.getMessage(),
                    elapsedMs(startNs)
            );
        }

        int effectiveType = sceneType > 0 ? sceneType : extractSceneType(scene);
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<ProtocolResponse> resultRef = new AtomicReference<>();

        Object tempListener = ChainProxySupport.wrapWithInterfaces(
                new Object(),
                new Class<?>[]{listenerIface},
                (delegate, method, args) -> {
                    SceneEndArgs parsed = parseSceneEndArgs(args);
                    if (parsed != null && parsed.scene == scene) {
                        Object respProto = extractResponseProto(parsed.scene);
                        String respJson = respProto != null
                                ? ReflectiveObjectSerializer.toJsonString(respProto)
                                : ReflectiveObjectSerializer.toJsonString(parsed.scene);
                        boolean ok = parsed.errType == 0 && parsed.errCode == 0;
                        ProtocolResponse pr = ProtocolResponse.builder()
                                .success(ok)
                                .statusCode(ok ? 200 : 500)
                                .retCode(String.valueOf(parsed.errCode))
                                .retMessage(parsed.errMsg)
                                .header("X-Rpc-Type", String.valueOf(effectiveType))
                                .header("X-Rpc-ErrType", String.valueOf(parsed.errType))
                                .header("X-Rpc-ErrCode", String.valueOf(parsed.errCode))
                                .body(respJson)
                                .durationMs(elapsedMs(startNs))
                                .error(ok ? "" : ("errType=" + parsed.errType + ", errCode=" + parsed.errCode))
                                .executedBy(EXECUTOR_NAME)
                                .build();
                        resultRef.compareAndSet(null, pr);
                        latch.countDown();
                    }
                    return null;
                },
                cl
        );
        if (tempListener == null) {
            return ProtocolResponse.failure(EXECUTOR_NAME, "listener-proxy-creation-failed", elapsedMs(startNs));
        }

        int registerKey = effectiveType > 0 ? effectiveType : -1;
        activeBridgeScenes.add(scene);
        addTempListener(queue, registerKey, tempListener);
        try {
            CaptureObservationScope.enter();
            try {
                doSceneMethod.setAccessible(true);
                Object accepted;
                if (doSceneMethod.getParameterTypes().length == 2) {
                    accepted = doSceneMethod.invoke(queue, scene, 0);
                } else {
                    accepted = doSceneMethod.invoke(queue, scene);
                }
                if (Boolean.FALSE.equals(accepted)) {
                    return ProtocolResponse.failure(EXECUTOR_NAME, "doScene-returned-false", elapsedMs(startNs));
                }
            } finally {
                CaptureObservationScope.exit();
            }

            boolean completed = latch.await(request.timeoutMs, TimeUnit.MILLISECONDS);
            if (!completed) {
                return ProtocolResponse.failure(
                        EXECUTOR_NAME,
                        "rpc-timeout-after-" + request.timeoutMs + "ms",
                        elapsedMs(startNs)
                );
            }
            ProtocolResponse resp = resultRef.get();
            return resp != null
                    ? resp
                    : ProtocolResponse.failure(EXECUTOR_NAME, "empty-rpc-result", elapsedMs(startNs));
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            return ProtocolResponse.failure(
                    EXECUTOR_NAME,
                    cause.getClass().getSimpleName() + ": " + cause.getMessage(),
                    elapsedMs(startNs)
            );
        } finally {
            removeTempListener(queue, registerKey, tempListener);
        }
    }

    // ---------------- Scene Observation & Reflective Extraction ----------------

    private static final class SceneEndArgs {
        final int errType;
        final int errCode;
        final String errMsg;
        final Object scene;

        SceneEndArgs(int errType, int errCode, String errMsg, Object scene) {
            this.errType = errType;
            this.errCode = errCode;
            this.errMsg = errMsg != null ? errMsg : "";
            this.scene = scene;
        }
    }

    private void handleSceneEndCallback(Object[] args, RpcEventReporter reporter) {
        SceneEndArgs parsed = parseSceneEndArgs(args);
        if (parsed == null || parsed.scene == null) {
            return;
        }
        if (activeBridgeScenes.contains(parsed.scene)) {
            return;
        }

        // Deduplicate when NetSceneQueue notifies both specific sceneType and global -1 listener.
        String dedupKey = System.identityHashCode(parsed.scene) + ":" + parsed.errType + ":" + parsed.errCode;
        long nowMs = System.currentTimeMillis();
        synchronized (dedupLock) {
            Long prev = recentSceneCompletions.get(dedupKey);
            if (prev != null && (nowMs - prev) < 2000L) {
                return;
            }
            recentSceneCompletions.put(dedupKey, nowMs);
        }

        int sceneType = extractSceneType(parsed.scene);
        Object commReqResp = extractCommReqResp(parsed.scene);
        String uri = extractUri(commReqResp, parsed.scene);
        String sceneClassName = parsed.scene.getClass().getName();

        if (!uri.isEmpty()) {
            observedSceneClassByUri.put(uri, parsed.scene.getClass());
        }
        if (sceneType > 0) {
            observedSceneClassByType.put(sceneType, parsed.scene.getClass());
        }

        Object reqProto = extractRequestProtoFromHolder(commReqResp, parsed.scene);
        Object respProto = extractResponseProtoFromHolder(commReqResp, parsed.scene);
        String reqJson = reqProto != null
                ? ReflectiveObjectSerializer.toJsonString(reqProto)
                : "{}";
        String respJson = respProto != null
                ? ReflectiveObjectSerializer.toJsonString(respProto)
                : "{}";

        RpcExchangeEvent event = RpcExchangeEvent.builder()
                .timestampMs(nowMs)
                .stack(STACK_NAME)
                .sceneType(sceneType)
                .uri(uri)
                .sceneClass(sceneClassName)
                .errType(parsed.errType)
                .errCode(parsed.errCode)
                .errMsg(parsed.errMsg)
                .requestJson(reqJson)
                .responseJson(respJson)
                .build();
        reporter.onRpcCompleted(event);
    }

    private static SceneEndArgs parseSceneEndArgs(Object[] args) {
        if (args == null || args.length < 4) {
            return null;
        }
        if (!(args[0] instanceof Number) || !(args[1] instanceof Number)) {
            return null;
        }
        int errType = ((Number) args[0]).intValue();
        int errCode = ((Number) args[1]).intValue();
        String errMsg = args[2] instanceof String ? (String) args[2] : (args[2] != null ? String.valueOf(args[2]) : "");
        Object scene = args[3];
        if (scene == null) {
            return null;
        }
        return new SceneEndArgs(errType, errCode, errMsg, scene);
    }

    private static int extractSceneType(Object scene) {
        if (scene == null) return 0;
        Object val = AppRuntimeContext.invokeNoArg(scene, "getType");
        if (val instanceof Number) {
            return ((Number) val).intValue();
        }
        Object rr = extractCommReqResp(scene);
        if (rr != null) {
            Object rrType = AppRuntimeContext.invokeNoArg(rr, "getType");
            if (rrType instanceof Number) {
                return ((Number) rrType).intValue();
            }
        }
        return 0;
    }

    private static Object extractCommReqResp(Object scene) {
        if (scene == null) return null;
        Object rr = AppRuntimeContext.invokeNoArg(scene, "getReqResp");
        if (rr != null) {
            return rr;
        }
        for (Field f : collectInstanceFields(scene.getClass())) {
            try {
                f.setAccessible(true);
                Object val = f.get(scene);
                if (val == null || isFrameworkClass(val.getClass().getName())) continue;
                Class<?> vc = val.getClass();
                String cn = vc.getName();
                if (cn.contains("CommReqResp")
                        || cn.contains("IReqResp")
                        || AppRuntimeContext.findMethodOrNull(vc, "getUri") != null
                        || (AppRuntimeContext.findMethodOrNull(vc, "getReqObj") != null
                            && AppRuntimeContext.findMethodOrNull(vc, "getRespObj") != null)) {
                    return val;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static String extractUri(Object commReqResp, Object scene) {
        if (commReqResp != null) {
            Object u = AppRuntimeContext.invokeNoArg(commReqResp, "getUri");
            if (u instanceof String && !((String) u).isEmpty()) {
                return ((String) u).trim();
            }
            String fieldUri = findUriStringField(commReqResp);
            if (!fieldUri.isEmpty()) {
                return fieldUri;
            }
        }
        if (scene != null) {
            Object u = AppRuntimeContext.invokeNoArg(scene, "getUri");
            if (u instanceof String && !((String) u).isEmpty()) {
                return ((String) u).trim();
            }
            return findUriStringField(scene);
        }
        return "";
    }

    private static String findUriStringField(Object obj) {
        for (Field f : collectInstanceFields(obj.getClass())) {
            if (f.getType() != String.class) continue;
            try {
                f.setAccessible(true);
                Object val = f.get(obj);
                if (val instanceof String) {
                    String s = ((String) val).trim();
                    if (s.startsWith("/cgi-bin/") || s.startsWith("/")) {
                        return s;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return "";
    }

    private static Object extractRequestProtoFromHolder(Object commReqResp, Object scene) {
        if (commReqResp != null) {
            Object p = AppRuntimeContext.invokeNoArg(commReqResp, "getRequestProtoBuf");
            if (p != null) return p;
            Object holder = AppRuntimeContext.invokeNoArg(commReqResp, "getReqObj");
            if (holder == null) holder = AppRuntimeContext.getFieldValue(commReqResp, "reqObj");
            if (holder == null) holder = findSubHolderByKeyword(commReqResp, "req");
            if (holder != null) {
                Object inner = unwrapProtoHolder(holder);
                return inner != null ? inner : holder;
            }
        }
        return null;
    }

    private static Object extractResponseProto(Object scene) {
        return extractResponseProtoFromHolder(extractCommReqResp(scene), scene);
    }

    private static Object extractResponseProtoFromHolder(Object commReqResp, Object scene) {
        if (commReqResp != null) {
            Object p = AppRuntimeContext.invokeNoArg(commReqResp, "getResponseProtoBuf");
            if (p != null) return p;
            Object holder = AppRuntimeContext.invokeNoArg(commReqResp, "getRespObj");
            if (holder == null) holder = AppRuntimeContext.getFieldValue(commReqResp, "respObj");
            if (holder == null) holder = findSubHolderByKeyword(commReqResp, "resp");
            if (holder != null) {
                Object inner = unwrapProtoHolder(holder);
                return inner != null ? inner : holder;
            }
        }
        return null;
    }

    private static Object findSubHolderByKeyword(Object commReqResp, String keyword) {
        for (Field f : collectInstanceFields(commReqResp.getClass())) {
            try {
                f.setAccessible(true);
                Object val = f.get(commReqResp);
                if (val == null || isFrameworkClass(val.getClass().getName())) continue;
                String fn = f.getName().toLowerCase(Locale.US);
                String cn = val.getClass().getSimpleName().toLowerCase(Locale.US);
                if (fn.contains(keyword) || cn.contains(keyword)) {
                    return val;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Object unwrapProtoHolder(Object holder) {
        Object direct = AppRuntimeContext.invokeNoArg(holder, "getProto");
        if (direct != null) return direct;
        direct = AppRuntimeContext.invokeNoArg(holder, "getProtoBuf");
        if (direct != null) return direct;
        // Pass 1: Prefer explicit WeChat / Protobuf POJO subclass (e.g., com.tencent.mm.protobuf.f on m.a / n.a)
        // so base Req/Resp metadata objects (like RSAInfo) are not mistaken for the business payload.
        Object fallback = null;
        for (Field f : collectInstanceFields(holder.getClass())) {
            try {
                f.setAccessible(true);
                Object val = f.get(holder);
                if (val == null || val.getClass().isPrimitive() || val instanceof String
                        || val instanceof Number || val instanceof Boolean) {
                    continue;
                }
                if (isWeChatProtobufObject(val.getClass())) {
                    return val;
                }
                if (fallback == null
                        && !isFrameworkClass(val.getClass().getName())
                        && !(val instanceof Collection)
                        && !(val instanceof Map)
                        && !val.getClass().isArray()) {
                    fallback = val;
                }
            } catch (Throwable ignored) {
            }
        }
        return fallback;
    }

    private static boolean isWeChatProtobufObject(Class<?> cls) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            String cn = c.getName();
            if (cn.startsWith("com.tencent.mm.protobuf.")
                    || cn.startsWith("com.tencent.mm.wxpb.")
                    || cn.startsWith("com.google.protobuf.")) {
                return true;
            }
        }
        return false;
    }

    // ---------------- Listener Map Attachment & Dynamic Discovery ----------------

    /**
     * Safely registers {@code observerProxy} into the {@code -1} global wildcard listener bucket
     * under {@code synchronized (liveMap)} without replacing the host {@link Map} instance.
     */
    @SuppressWarnings("unchecked")
    private boolean injectGlobalBucketListener(Object queue, Field mapField, Object observerProxy) {
        try {
            mapField.setAccessible(true);
            Object raw = mapField.get(queue);
            if (!(raw instanceof Map)) {
                return false;
            }
            Map<Object, Object> liveMap = (Map<Object, Object>) raw;
            synchronized (liveMap) {
                Object bucket = liveMap.get(-1);
                if (bucket instanceof Collection) {
                    Collection<Object> col = (Collection<Object>) bucket;
                    synchronized (col) {
                        if (!containsIdentity(col, observerProxy)) {
                            col.add(observerProxy);
                        }
                    }
                    return true;
                }
                Set<Object> globalSet = new HashSet<>();
                globalSet.add(observerProxy);
                liveMap.put(-1, globalSet);
                return true;
            }
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Field findListenerMapField(Object queue) {
        Field best = null;
        int bestScore = -1;
        boolean implementsSceneEnd = false;
        for (Class<?> iface : ChainProxySupport.collectAllInterfaces(queue.getClass())) {
            if (looksLikeSceneEndInterface(iface)) {
                implementsSceneEnd = true;
                break;
            }
        }

        for (Field f : collectInstanceFields(queue.getClass())) {
            if (!Map.class.isAssignableFrom(f.getType())) {
                continue;
            }
            try {
                f.setAccessible(true);
                Object raw = f.get(queue);
                if (!(raw instanceof Map)) {
                    continue;
                }
                int score = -1;
                Type g = f.getGenericType();
                if (g instanceof ParameterizedType) {
                    Type[] args = ((ParameterizedType) g).getActualTypeArguments();
                    if (args.length == 2 && args[0] == Integer.class) {
                        score = isCollectionTypeArg(args[1]) ? 3 : 2;
                    }
                }
                Map<?, ?> m = (Map<?, ?>) raw;
                boolean isEmpty;
                synchronized (m) {
                    isEmpty = m.isEmpty();
                    if (score < 3) {
                        for (Map.Entry<?, ?> e : m.entrySet()) {
                            if (e.getKey() instanceof Integer && e.getValue() instanceof Collection) {
                                score = 3;
                                break;
                            }
                        }
                    }
                }
                if (score < 1) {
                    String fn = f.getName().toLowerCase(Locale.US);
                    if (fn.contains("listener") || fn.contains("callback") || fn.contains("scene")) {
                        score = 1;
                    } else if (isEmpty && implementsSceneEnd) {
                        score = 0;
                    }
                }
                if (score > bestScore) {
                    bestScore = score;
                    best = f;
                    if (bestScore >= 3) {
                        return best;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return best;
    }

    private static boolean isCollectionTypeArg(Type type) {
        if (type instanceof Class<?>) {
            return Collection.class.isAssignableFrom((Class<?>) type);
        }
        if (type instanceof ParameterizedType) {
            Type raw = ((ParameterizedType) type).getRawType();
            return raw instanceof Class<?> && Collection.class.isAssignableFrom((Class<?>) raw);
        }
        return false;
    }

    private static Class<?> resolveSceneEndListenerInterface(Object queue) {
        // 1. Direct interface implemented by queue itself (WeChat 8.0.79: s1 implements u0)
        for (Class<?> iface : ChainProxySupport.collectAllInterfaces(queue.getClass())) {
            if (looksLikeSceneEndInterface(iface)) {
                return iface;
            }
        }
        // 2. Explicit plaintext addSceneEndListener(int, iface)
        Method addMid = findExplicitAddSceneEndListenerMethod(queue.getClass());
        if (addMid != null) {
            Class<?> param = addMid.getParameterTypes()[1];
            if (param.isInterface()) {
                return param;
            }
        }
        // 3. Listener Map<Integer, Set<iface>> generic signature or live runtime elements
        Field mapField = findListenerMapField(queue);
        if (mapField != null) {
            Class<?> fromGeneric = extractNestedInterfaceFromMapField(mapField);
            if (fromGeneric != null && fromGeneric.isInterface()) {
                return fromGeneric;
            }
            try {
                mapField.setAccessible(true);
                Object raw = mapField.get(queue);
                if (raw instanceof Map) {
                    Map<?, ?> m = (Map<?, ?>) raw;
                    List<Object> values;
                    synchronized (m) {
                        values = new ArrayList<>(m.values());
                    }
                    for (Object val : values) {
                        if (val instanceof Collection) {
                            List<Object> elems;
                            synchronized (val) {
                                elems = new ArrayList<>((Collection<?>) val);
                            }
                            for (Object elem : elems) {
                                if (elem == null) continue;
                                for (Class<?> iface : ChainProxySupport.collectAllInterfaces(elem.getClass())) {
                                    if (looksLikeSceneEndInterface(iface)) {
                                        return iface;
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        // 4. Inspect (int, iface) method parameter metadata without invoking
        for (Class<?> c = queue.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                for (Method m : c.getDeclaredMethods()) {
                    if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 2 && pt[0] == int.class && looksLikeSceneEndInterface(pt[1])) {
                        return pt[1];
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        // 5. Fallback class lookup (un-obfuscated IOnSceneEnd / 8.0.79 u0)
        ClassLoader cl = queue.getClass().getClassLoader();
        if (cl != null) {
            Class<?> std = AppRuntimeContext.findClassOrNull("com.tencent.mm.modelbase.IOnSceneEnd", cl);
            if (std != null && std.isInterface()) {
                return std;
            }
            Class<?> obf = AppRuntimeContext.findClassOrNull("com.tencent.mm.modelbase.u0", cl);
            if (obf != null && looksLikeSceneEndInterface(obf)) {
                return obf;
            }
        }
        return null;
    }

    private static Class<?> extractNestedInterfaceFromMapField(Field mapField) {
        try {
            Type g = mapField.getGenericType();
            if (!(g instanceof ParameterizedType)) return null;
            Type[] mapArgs = ((ParameterizedType) g).getActualTypeArguments();
            if (mapArgs.length != 2 || !(mapArgs[1] instanceof ParameterizedType)) return null;
            Type[] setArgs = ((ParameterizedType) mapArgs[1]).getActualTypeArguments();
            if (setArgs.length != 1) return null;
            Type arg = setArgs[0];
            if (arg instanceof WildcardType) {
                Type[] upper = ((WildcardType) arg).getUpperBounds();
                if (upper.length > 0) arg = upper[0];
            }
            if (arg instanceof Class<?> && ((Class<?>) arg).isInterface()) {
                return (Class<?>) arg;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean looksLikeSceneEndInterface(Class<?> iface) {
        if (iface == null || !iface.isInterface() || isFrameworkClass(iface.getName())) {
            return false;
        }
        if (iface.getName().contains("OnSceneEnd")) {
            return true;
        }
        try {
            for (Method m : iface.getMethods()) {
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length == 4
                        && pt[0] == int.class
                        && pt[1] == int.class
                        && pt[2] == String.class
                        && isValidSceneBaseType(pt[3])) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * Matches ONLY explicit plaintext addSceneEndListener methods; never guesses obfuscated
     * single-letter {@code (int, iface)} methods which may be removeSceneEndListener.
     */
    private static Method findExplicitAddSceneEndListenerMethod(Class<?> queueCls) {
        for (Class<?> c = queueCls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                for (Method m : c.getDeclaredMethods()) {
                    if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 2 && pt[0] == int.class && pt[1].isInterface()) {
                        String mn = m.getName().toLowerCase(Locale.US);
                        if ("addsceneendlistener".equals(mn)
                                || (mn.contains("add") && mn.contains("listener") && !mn.contains("remove"))) {
                            return m;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Method findExplicitRemoveSceneEndListenerMethod(Class<?> queueCls) {
        for (Class<?> c = queueCls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                for (Method m : c.getDeclaredMethods()) {
                    if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 2 && pt[0] == int.class && pt[1].isInterface()) {
                        String mn = m.getName().toLowerCase(Locale.US);
                        if (mn.contains("remove") && (mn.contains("listener") || looksLikeSceneEndInterface(pt[1]))) {
                            return m;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Method findOnSceneEndMethod(Class<?> queueCls) {
        Method fallback = null;
        for (Class<?> c = queueCls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                for (Method m : c.getDeclaredMethods()) {
                    if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 4
                            && pt[0] == int.class
                            && pt[1] == int.class
                            && pt[2] == String.class
                            && isValidSceneBaseType(pt[3])) {
                        if ("onSceneEnd".equals(m.getName())) {
                            return m;
                        }
                        if (fallback == null) {
                            fallback = m;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return fallback;
    }

    private static boolean isValidSceneBaseType(Class<?> cls) {
        if (cls == null || cls.isPrimitive() || cls == Object.class || cls == String.class) {
            return false;
        }
        return !isFrameworkClass(cls.getName());
    }

    private static boolean hasQueueCollectionField(Class<?> cls) {
        for (Field f : collectInstanceFields(cls)) {
            if (isQueueCollectionType(f.getType())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isQueueCollectionType(Class<?> ft) {
        return Vector.class.isAssignableFrom(ft)
                || List.class.isAssignableFrom(ft)
                || Queue.class.isAssignableFrom(ft);
    }

    private static boolean hasSceneAcceptingMethod(Class<?> queueCls, Class<?> sceneBaseType) {
        for (Class<?> c = queueCls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                for (Method m : c.getDeclaredMethods()) {
                    if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
                    if ("onSceneEnd".equals(m.getName())) continue;
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 1 && pt[0].isAssignableFrom(sceneBaseType) && pt[0] != Object.class) {
                        return true;
                    }
                    if (pt.length == 2
                            && pt[0].isAssignableFrom(sceneBaseType)
                            && pt[0] != Object.class
                            && pt[1] == int.class) {
                        return true;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static Method findDoSceneMethod(Class<?> queueCls, Class<?> sceneCls) {
        Method namedOneArg = null;
        Method namedTwoArg = null;
        for (Class<?> c = queueCls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                for (Method m : c.getDeclaredMethods()) {
                    if (Modifier.isStatic(m.getModifiers())) continue;
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 1 && pt[0].isAssignableFrom(sceneCls)) {
                        if ("doScene".equals(m.getName())) {
                            return m;
                        }
                        if (namedOneArg == null && (m.getReturnType() == boolean.class || m.getReturnType() == void.class)) {
                            namedOneArg = m;
                        }
                    } else if (pt.length == 2 && pt[0].isAssignableFrom(sceneCls) && pt[1] == int.class) {
                        if ("doScene".equals(m.getName())) {
                            namedTwoArg = m;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return namedTwoArg != null ? namedTwoArg : namedOneArg;
    }

    @SuppressWarnings("unchecked")
    private void addTempListener(Object queue, int type, Object listener) {
        Method addMid = findExplicitAddSceneEndListenerMethod(queue.getClass());
        if (addMid != null) {
            try {
                addMid.setAccessible(true);
                addMid.invoke(queue, type, listener);
                return;
            } catch (Throwable ignored) {
            }
        }
        Field mapField = findListenerMapField(queue);
        if (mapField != null) {
            try {
                mapField.setAccessible(true);
                Object raw = mapField.get(queue);
                if (raw instanceof Map) {
                    Map<Object, Object> m = (Map<Object, Object>) raw;
                    synchronized (m) {
                        Object setObj = m.get(type);
                        if (setObj instanceof Collection) {
                            Collection<Object> col = (Collection<Object>) setObj;
                            synchronized (col) {
                                col.add(listener);
                            }
                        } else {
                            Set<Object> newSet = new HashSet<>();
                            newSet.add(listener);
                            m.put(type, newSet);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void removeTempListener(Object queue, int type, Object listener) {
        Method remMid = findExplicitRemoveSceneEndListenerMethod(queue.getClass());
        if (remMid != null) {
            try {
                remMid.setAccessible(true);
                remMid.invoke(queue, type, listener);
                return;
            } catch (Throwable ignored) {
            }
        }
        Field mapField = findListenerMapField(queue);
        if (mapField != null) {
            try {
                mapField.setAccessible(true);
                Object raw = mapField.get(queue);
                if (raw instanceof Map) {
                    Map<Object, Object> m = (Map<Object, Object>) raw;
                    synchronized (m) {
                        Object setObj = m.get(type);
                        if (setObj instanceof Collection) {
                            Collection<Object> col = (Collection<Object>) setObj;
                            synchronized (col) {
                                col.remove(listener);
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    // ---------------- Bridge Execution Helpers ----------------

    private static String resolveTargetUri(ProtocolRequest request) {
        if (!request.apiName.isEmpty()) {
            return request.apiName.trim();
        }
        if (!request.url.isEmpty()) {
            String u = request.url.trim();
            int schemeIdx = u.indexOf("://");
            if (schemeIdx > 0) {
                int slash = u.indexOf('/', schemeIdx + 3);
                if (slash >= 0) {
                    int q = u.indexOf('?', slash);
                    return q > slash ? u.substring(slash, q) : u.substring(slash);
                }
            }
            return u;
        }
        return "";
    }

    private static int resolveTargetSceneType(ProtocolRequest request) {
        String raw = findHeaderIgnoreCase(request.headers, "X-Rpc-Type");
        if (raw.isEmpty()) {
            raw = request.queryParams.getOrDefault("type", "");
        }
        if (!raw.isEmpty()) {
            try {
                return Integer.parseInt(raw.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return 0;
    }

    private Class<?> resolveSceneClassForRequest(
            ProtocolRequest request,
            String uri,
            int sceneType,
            ClassLoader cl
    ) {
        String explicitClass = findHeaderIgnoreCase(request.headers, "X-Rpc-Scene-Class");
        if (!explicitClass.isEmpty() && cl != null) {
            Class<?> cls = AppRuntimeContext.findClassOrNull(explicitClass.trim(), cl);
            if (cls != null) {
                return cls;
            }
        }
        if (!uri.isEmpty()) {
            Class<?> cached = observedSceneClassByUri.get(uri);
            if (cached != null) {
                return cached;
            }
        }
        if (sceneType > 0) {
            Class<?> cached = observedSceneClassByType.get(sceneType);
            if (cached != null) {
                return cached;
            }
        }
        return null;
    }

    private static Object instantiateScene(Class<?> sceneClass, ProtocolRequest request) throws Exception {
        Object scene = null;
        try {
            Constructor<?> noArg = sceneClass.getDeclaredConstructor();
            noArg.setAccessible(true);
            scene = noArg.newInstance();
        } catch (NoSuchMethodException ignored) {
        }
        if (scene == null) {
            // Fallback: try 1-arg String constructor if JSON body provides a single value
            Constructor<?> strCtor = sceneClass.getDeclaredConstructor(String.class);
            strCtor.setAccessible(true);
            scene = strCtor.newInstance(request.body != null ? request.body : "");
        }
        if (request.body != null && request.body.trim().startsWith("{")) {
            try {
                JSONObject json = new JSONObject(request.body.trim());
                Object reqProto = extractRequestProtoFromHolder(extractCommReqResp(scene), scene);
                applyJsonFields(reqProto != null ? reqProto : scene, json);
            } catch (Throwable ignored) {
            }
        }
        return scene;
    }

    private static void applyJsonFields(Object target, JSONObject json) {
        if (target == null || json == null) return;
        Iterator<String> keys = json.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            Field f = AppRuntimeContext.findFieldOrNull(target.getClass(), key);
            if (f == null || Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            Object rawVal = json.opt(key);
            if (rawVal == null || rawVal == JSONObject.NULL) {
                continue;
            }
            try {
                f.setAccessible(true);
                Class<?> ft = f.getType();
                if (ft == String.class) {
                    f.set(target, String.valueOf(rawVal));
                } else if ((ft == int.class || ft == Integer.class) && rawVal instanceof Number) {
                    f.set(target, ((Number) rawVal).intValue());
                } else if ((ft == long.class || ft == Long.class) && rawVal instanceof Number) {
                    f.set(target, ((Number) rawVal).longValue());
                } else if ((ft == boolean.class || ft == Boolean.class) && rawVal instanceof Boolean) {
                    f.set(target, rawVal);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean containsIdentity(Collection<?> col, Object target) {
        for (Object item : col) {
            if (item == target) {
                return true;
            }
        }
        return false;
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
                || name.startsWith("com.sun.");
    }

    private static long elapsedMs(long startNs) {
        return Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
    }
}
