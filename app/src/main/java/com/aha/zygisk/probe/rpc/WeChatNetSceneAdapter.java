package com.aha.zygisk.probe.rpc;

import com.aha.zygisk.bridge.ProtocolRequest;
import com.aha.zygisk.bridge.ProtocolResponse;
import com.aha.zygisk.capture.CaptureObservationScope;
import com.aha.zygisk.runtime.AppRuntimeContext;
import com.aha.zygisk.runtime.ChainProxySupport;
import com.aha.zygisk.runtime.DexStaticHolderIndexer;
import com.aha.zygisk.runtime.ObjectGraphScanner;
import com.aha.zygisk.runtime.WeakIdentitySet;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Proxy;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.Vector;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-Java zero-ART-hook {@link RpcQueueAdapter} for WeChat {@code NetSceneQueue} /
 * {@code NetSceneBase} / {@code CommReqResp} / {@code RunCgi} / {@code IOnSceneEnd}.
 *
 * <p>Attaches a strictly read-only {@link java.lang.reflect.Proxy} listener implementing
 * {@code IOnSceneEnd} to observe completed scenes, cache {@link CgiBlueprint} metadata (and
 * read-only request byte templates), and serialize request/response Protobuf POJOs with semantic
 * {@code toJSON()} field names via {@link ReflectiveObjectSerializer#toRpcJsonString(Object)}.
 *
 * <p>Supports read-only RPC execution through WeChat's generic {@code CommReqResp.Builder} +
 * {@code RunCgi} channel (WeChat 8.0.79: {@code modelbase.l -> modelbase.o -> modelbase.a3.d}),
 * with automatic template cloning, semantic-to-obfuscated field mapping, {@code d3 + doScene}
 * fallback, and legacy no-arg {@code NetSceneBase} fallback.
 *
 * <p>Includes a mandatory built-in safety guardrail blocking state-mutating, sync-critical,
 * messaging, social-write, or account/payment CGIs from bridge execution unless
 * {@link ProtocolRequest#allowUnsafeRpc} is explicitly set to {@code true}.
 */
public final class WeChatNetSceneAdapter implements RpcQueueAdapter {

    public static final String ADAPTER_ID = "wechat-netscene";
    public static final String STACK_NAME = "wechat-netscene";
    private static final String EXECUTOR_NAME = "rpc-executor";

    public static final int MAX_BLUEPRINTS = 256;
    public static final int MAX_TEMPLATE_REQ_BYTES = 16 * 1024;
    private static final int MAX_HEADER_TEMPLATE_BYTES = 64 * 1024;
    private static final int MAX_SEMANTIC_CACHE_CLASSES = 512;
    private static final int MAX_DEDUP_ENTRIES = 128;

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
     * CGI URI substrings that mutate sync state, send messages/media, post social interactions,
     * alter contacts/profile/auth, or initiate financial transactions. Strictly blocked by default
     * during bridge RPC execution and schema export.
     */
    private static final List<String> UNSAFE_URI_SUBSTRINGS = Collections.unmodifiableList(Arrays.asList(
            "newsync",
            "synccheck",
            "sync",
            "newinit",
            "oplog",
            "newsendmsg",
            "sendmsg",
            "sendappmsg",
            "sendpat",
            "send",
            "uploadmsgimg",
            "uploadvideo",
            "uploadvoice",
            "upload",
            "revokemsg",
            "revoke",
            "delete",
            "del",
            "verifyuser",
            "verify",
            "manualauth",
            "autoauth",
            "logout",
            "bindopmobile",
            "unbind",
            "bind",
            "setpwd",
            "moduser",
            "modcontact",
            "modprofile",
            "modify",
            "update",
            "create",
            "report",
            "mmsnscomment",
            "mmsnspost",
            "mmsnsop",
            "post",
            "comment",
            "like",
            "thumbup",
            "favor",
            "follow",
            "subscribe",
            "chatroom",
            "addcontact",
            "addfriend",
            "forward",
            "repost",
            "wow",
            "zan",
            "tenpay",
            "wcpay",
            "offlinepay",
            "f2fpay",
            "pay",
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

    /**
     * Immutable cached blueprint of an observed WeChat CGI exchange.
     */
    public static final class CgiBlueprint {
        public final String uri;
        public final int sceneType;
        public final int reqCmdId;
        public final int respCmdId;
        public final Class<?> sceneClass;
        public final Class<?> reqProtoClass;
        public final Class<?> respProtoClass;
        public final Class<?> commReqRespClass;
        public final byte[] templateReqBytes;
        public final long observedAtMs;

        CgiBlueprint(
                String uri,
                int sceneType,
                int reqCmdId,
                int respCmdId,
                Class<?> sceneClass,
                Class<?> reqProtoClass,
                Class<?> respProtoClass,
                Class<?> commReqRespClass,
                byte[] templateReqBytes,
                long observedAtMs
        ) {
            this.uri = uri != null ? uri : "";
            this.sceneType = sceneType;
            this.reqCmdId = reqCmdId;
            this.respCmdId = respCmdId;
            this.sceneClass = sceneClass;
            this.reqProtoClass = reqProtoClass;
            this.respProtoClass = respProtoClass;
            this.commReqRespClass = commReqRespClass;
            this.templateReqBytes = templateReqBytes != null ? Arrays.copyOf(templateReqBytes, templateReqBytes.length) : null;
            this.observedAtMs = observedAtMs;
        }

        public boolean hasTemplate() {
            return templateReqBytes != null && templateReqBytes.length > 0;
        }
    }

    private static final class RunCgiEntry {
        final Method method;
        final Class<?> callbackInterface;
        final int mode; // 3 = (rr, cb, boolean), 4 = (rr, cb, Executor, boolean), 2 = (rr, cb)

        RunCgiEntry(Method method, Class<?> callbackInterface, int mode) {
            this.method = method;
            this.callbackInterface = callbackInterface;
            this.mode = mode;
        }
    }

    private static final class D3SceneConstructor {
        final Constructor<?> constructor;
        final Class<?> sceneClass;
        final Class<?> callbackInterface;
        final boolean takesExecutor;

        D3SceneConstructor(Constructor<?> constructor, Class<?> sceneClass, Class<?> callbackInterface, boolean takesExecutor) {
            this.constructor = constructor;
            this.sceneClass = sceneClass;
            this.callbackInterface = callbackInterface;
            this.takesExecutor = takesExecutor;
        }
    }

    private final boolean forceEnvironmentPresent;
    private final WeakIdentitySet<Object> attachedQueues = new WeakIdentitySet<>();
    private final WeakIdentitySet<Object> activeBridgeScenes = new WeakIdentitySet<>();
    private final WeakIdentitySet<Object> activeBridgeReqResps = new WeakIdentitySet<>();
    private final ConcurrentHashMap<String, Class<?>> observedSceneClassByUri = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, Class<?>> observedSceneClassByType = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Class<?>, Map<String, Field>> semanticFieldMapCache = new ConcurrentHashMap<>();

    private volatile Class<?> observedCommReqRespClass;

    private final Object blueprintLock = new Object();
    private final LinkedHashMap<String, CgiBlueprint> blueprintsByUri =
            new LinkedHashMap<String, CgiBlueprint>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CgiBlueprint> eldest) {
                    return size() > MAX_BLUEPRINTS;
                }
            };
    private final LinkedHashMap<Integer, CgiBlueprint> blueprintsByType =
            new LinkedHashMap<Integer, CgiBlueprint>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Integer, CgiBlueprint> eldest) {
                    return size() > MAX_BLUEPRINTS;
                }
            };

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

    // ---------------- Read-Only Blueprint Diagnostics ----------------

    public CgiBlueprint getBlueprintByUri(String uri) {
        if (uri == null || uri.trim().isEmpty()) {
            return null;
        }
        String norm = normalizeUri(uri);
        synchronized (blueprintLock) {
            return blueprintsByUri.get(norm);
        }
    }

    public CgiBlueprint getBlueprintByType(int sceneType) {
        if (sceneType <= 0) {
            return null;
        }
        synchronized (blueprintLock) {
            return blueprintsByType.get(sceneType);
        }
    }

    @Override
    public int getBlueprintCount() {
        synchronized (blueprintLock) {
            return Math.max(blueprintsByUri.size(), blueprintsByType.size());
        }
    }

    @Override
    public JSONArray exportRpcCatalog() {
        List<CgiBlueprint> snapshot = snapshotBlueprints();
        JSONArray arr = new JSONArray();
        for (CgiBlueprint bp : snapshot) {
            JSONObject item = new JSONObject();
            boolean unsafe = isUnsafeOperation(bp.uri, bp.sceneType);
            try {
                item.put("adapter", ADAPTER_ID);
                item.put("uri", bp.uri);
                item.put("scene_type", bp.sceneType);
                item.put("req_cmd_id", bp.reqCmdId);
                item.put("resp_cmd_id", bp.respCmdId);
                item.put("scene_class", bp.sceneClass != null ? bp.sceneClass.getName() : "");
                item.put("req_proto_class", bp.reqProtoClass != null ? bp.reqProtoClass.getName() : "");
                item.put("resp_proto_class", bp.respProtoClass != null ? bp.respProtoClass.getName() : "");
                item.put("comm_req_resp_class", bp.commReqRespClass != null ? bp.commReqRespClass.getName() : "");
                item.put("has_template", !unsafe && bp.hasTemplate());
                item.put("unsafe", unsafe);
                item.put("observed_at_ms", bp.observedAtMs);
                arr.put(item);
            } catch (Throwable ignored) {
            }
        }
        return arr;
    }

    @Override
    public JSONObject describeRpcSchema(String uri, int sceneType) {
        CgiBlueprint bp = null;
        if (uri != null && !uri.trim().isEmpty()) {
            bp = getBlueprintByUri(uri);
        }
        if (bp == null && sceneType > 0) {
            bp = getBlueprintByType(sceneType);
        }
        if (bp == null) {
            return null;
        }

        String effUri = !bp.uri.isEmpty() ? bp.uri : normalizeUri(uri);
        int effType = bp.sceneType > 0 ? bp.sceneType : sceneType;
        if (isUnsafeOperation(effUri, effType)) {
            JSONObject blocked = new JSONObject();
            try {
                blocked.put("blocked", true);
                blocked.put("unsafe", true);
                blocked.put("uri", effUri);
                blocked.put("scene_type", effType);
                blocked.put("error", "blocked-unsafe-rpc:" + (!effUri.isEmpty() ? effUri : ("type=" + effType)));
            } catch (Throwable ignored) {
            }
            return blocked;
        }

        JSONObject schema = new JSONObject();
        try {
            schema.put("adapter", ADAPTER_ID);
            schema.put("uri", effUri);
            schema.put("scene_type", effType);
            schema.put("req_cmd_id", bp.reqCmdId);
            schema.put("resp_cmd_id", bp.respCmdId);
            schema.put("scene_class", bp.sceneClass != null ? bp.sceneClass.getName() : "");
            schema.put("req_proto_class", bp.reqProtoClass != null ? bp.reqProtoClass.getName() : "");
            schema.put("resp_proto_class", bp.respProtoClass != null ? bp.respProtoClass.getName() : "");
            schema.put("has_template", bp.hasTemplate());
            schema.put("unsafe", false);

            JSONArray fieldsArr = new JSONArray();
            JSONArray declaredArr = new JSONArray();
            if (bp.reqProtoClass != null) {
                Map<String, Field> semanticMap = inferSemanticFieldMap(bp.reqProtoClass);
                Set<String> mappedFieldNames = new HashSet<>();
                for (Map.Entry<String, Field> e : semanticMap.entrySet()) {
                    Field f = e.getValue();
                    mappedFieldNames.add(f.getName());
                    JSONObject fObj = new JSONObject();
                    fObj.put("name", e.getKey());
                    fObj.put("obfuscated_field", f.getName());
                    fObj.put("type", f.getType().getSimpleName());
                    fieldsArr.put(fObj);
                }
                for (Field f : collectProtoDataFields(bp.reqProtoClass)) {
                    JSONObject dObj = new JSONObject();
                    dObj.put("field", f.getName());
                    dObj.put("type", f.getType().getSimpleName());
                    dObj.put("mapped", mappedFieldNames.contains(f.getName()));
                    declaredArr.put(dObj);
                }
            }
            schema.put("fields", fieldsArr);
            schema.put("declared_fields", declaredArr);
        } catch (Throwable ignored) {
        }
        return schema;
    }

    private List<CgiBlueprint> snapshotBlueprints() {
        synchronized (blueprintLock) {
            List<CgiBlueprint> out = new ArrayList<>();
            Set<CgiBlueprint> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            for (CgiBlueprint bp : blueprintsByUri.values()) {
                if (bp != null && seen.add(bp)) {
                    out.add(bp);
                }
            }
            for (CgiBlueprint bp : blueprintsByType.values()) {
                if (bp != null && seen.add(bp)) {
                    out.add(bp);
                }
            }
            return out;
        }
    }

    private void recordBlueprint(
            String uri,
            int sceneType,
            int reqCmdId,
            int respCmdId,
            Class<?> sceneClass,
            Class<?> reqProtoClass,
            Class<?> respProtoClass,
            Class<?> commReqRespClass,
            byte[] templateReqBytes,
            long nowMs
    ) {
        String normUri = normalizeUri(uri);
        if (normUri.isEmpty() && sceneType <= 0) {
            return;
        }
        boolean unsafe = isUnsafeOperation(normUri, sceneType);
        byte[] safeTemplate = (!unsafe && templateReqBytes != null && templateReqBytes.length > 0
                && templateReqBytes.length <= MAX_TEMPLATE_REQ_BYTES)
                ? templateReqBytes
                : null;

        synchronized (blueprintLock) {
            CgiBlueprint prev = !normUri.isEmpty() ? blueprintsByUri.get(normUri) : null;
            if (prev == null && sceneType > 0) {
                prev = blueprintsByType.get(sceneType);
            }
            String mergedUri = !normUri.isEmpty() ? normUri : (prev != null ? prev.uri : "");
            int mergedType = sceneType > 0 ? sceneType : (prev != null ? prev.sceneType : 0);
            int mergedReqCmd = reqCmdId != 0 ? reqCmdId : (prev != null ? prev.reqCmdId : 0);
            int mergedRespCmd = respCmdId != 0 ? respCmdId : (prev != null ? prev.respCmdId : 0);
            Class<?> mergedScene = sceneClass != null ? sceneClass : (prev != null ? prev.sceneClass : null);
            Class<?> mergedReq = reqProtoClass != null ? reqProtoClass : (prev != null ? prev.reqProtoClass : null);
            Class<?> mergedResp = respProtoClass != null ? respProtoClass : (prev != null ? prev.respProtoClass : null);
            Class<?> mergedRr = commReqRespClass != null ? commReqRespClass : (prev != null ? prev.commReqRespClass : null);
            byte[] mergedTpl = unsafe
                    ? null
                    : (safeTemplate != null ? safeTemplate : (prev != null ? prev.templateReqBytes : null));

            CgiBlueprint next = new CgiBlueprint(
                    mergedUri,
                    mergedType,
                    mergedReqCmd,
                    mergedRespCmd,
                    mergedScene,
                    mergedReq,
                    mergedResp,
                    mergedRr,
                    mergedTpl,
                    nowMs
            );
            if (!mergedUri.isEmpty()) {
                blueprintsByUri.put(mergedUri, next);
            }
            if (mergedType > 0) {
                blueprintsByType.put(mergedType, next);
            }
        }
    }

    // ---------------- Queue Discovery & Read-Only Observer Attachment ----------------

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
                    return defaultReturnValue(method.getReturnType());
                },
                fallbackCl
        );
        if (observerProxy == null) {
            return false;
        }

        boolean attached = false;

        // Strategy A: Use explicit addSceneEndListener(int, iface) when plaintext name is present.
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

    // ---------------- Read-Only RPC Execution (RunCgi + Legacy Fallback) ----------------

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

        String rawUri = normalizeUri(resolveTargetUri(request));
        int rawSceneType = resolveTargetSceneType(request);
        if (rawUri.isEmpty() && rawSceneType <= 0) {
            return ProtocolResponse.failure(EXECUTOR_NAME, "missing-rpc-uri-or-type", elapsedMs(startNs));
        }

        // Resolve cached blueprint first so safety guardrail sees both URI and sceneType even if caller passed only one.
        CgiBlueprint bp = !rawUri.isEmpty() ? getBlueprintByUri(rawUri) : null;
        if (bp == null && rawSceneType > 0) {
            bp = getBlueprintByType(rawSceneType);
        }
        String uri = !rawUri.isEmpty() ? rawUri : (bp != null ? bp.uri : "");
        int sceneType = rawSceneType > 0 ? rawSceneType : (bp != null ? bp.sceneType : 0);

        // Mandatory safety guardrail (hard red line): never skip before any construction or dispatch.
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

        // Strategy 1 (preferred): Generic RunCgi / CommReqResp channel (no per-CGI constructor guessing)
        Class<?> reqProtoClass = resolveProtoClassFromHeaderOrBlueprint(request, "X-Rpc-Req-Class",
                bp != null ? bp.reqProtoClass : null, cl);
        Class<?> respProtoClass = resolveProtoClassFromHeaderOrBlueprint(request, "X-Rpc-Resp-Class",
                bp != null ? bp.respProtoClass : null, cl);
        Class<?> commReqRespClass = resolveCommReqRespClass(bp, queue, cl);

        if (reqProtoClass != null && respProtoClass != null && !uri.isEmpty() && sceneType > 0 && commReqRespClass != null) {
            Class<?> builderClass = findCommReqRespBuilderClass(request, commReqRespClass, reqProtoClass, respProtoClass, queue, cl);
            if (builderClass != null) {
                int reqCmdId = resolveIntHeader(request, "X-Rpc-Req-Cmd-Id", bp != null ? bp.reqCmdId : 0);
                int respCmdId = resolveIntHeader(request, "X-Rpc-Resp-Cmd-Id", bp != null ? bp.respCmdId : 0);
                byte[] templateBytes = resolveTemplateBytes(request, bp);

                ProtocolResponse runCgiResp = executeViaRunCgiOrD3(
                        queue,
                        request,
                        cl,
                        uri,
                        sceneType,
                        reqCmdId,
                        respCmdId,
                        reqProtoClass,
                        respProtoClass,
                        commReqRespClass,
                        builderClass,
                        templateBytes,
                        startNs
                );
                if (runCgiResp != null) {
                    return runCgiResp;
                }
            }
        }

        // Strategy 2 (fallback): Legacy no-arg NetSceneBase + NetSceneQueue.doScene + temp IOnSceneEnd
        return executeViaLegacyScene(queue, request, cl, uri, sceneType, bp, startNs);
    }

    private ProtocolResponse executeViaRunCgiOrD3(
            Object queue,
            ProtocolRequest request,
            ClassLoader cl,
            String uri,
            int sceneType,
            int reqCmdId,
            int respCmdId,
            Class<?> reqProtoClass,
            Class<?> respProtoClass,
            Class<?> commReqRespClass,
            Class<?> builderClass,
            byte[] templateBytes,
            long startNs
    ) {
        Object reqProto;
        Object respProto;
        try {
            reqProto = buildRequestProto(reqProtoClass, templateBytes, request.body);
            respProto = instantiateNoArg(respProtoClass);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            return ProtocolResponse.failure(
                    EXECUTOR_NAME,
                    "proto-build-failed:" + cause.getClass().getSimpleName() + ": " + cause.getMessage(),
                    elapsedMs(startNs)
            );
        }

        Object commReqResp;
        try {
            commReqResp = buildCommReqRespViaBuilder(
                    builderClass, commReqRespClass, reqProto, respProto, uri, sceneType, reqCmdId, respCmdId);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            return ProtocolResponse.failure(
                    EXECUTOR_NAME,
                    "commreqresp-build-failed:" + cause.getClass().getSimpleName() + ": " + cause.getMessage(),
                    elapsedMs(startNs)
            );
        }
        if (commReqResp == null) {
            return null;
        }

        Class<?> sceneBaseType = resolveSceneBaseTypeFromQueue(queue);
        RunCgiEntry runCgi = findRunCgiEntry(request, commReqRespClass, sceneBaseType, queue, cl);
        D3SceneConstructor d3Ctor = (runCgi == null)
                ? findD3SceneConstructor(commReqRespClass, sceneBaseType, queue, cl)
                : null;
        if (runCgi == null && d3Ctor == null) {
            // Let caller fall back to Strategy 2 if a no-arg NetSceneBase class is available.
            return null;
        }

        Class<?> callbackIface = runCgi != null ? runCgi.callbackInterface : d3Ctor.callbackInterface;
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<ProtocolResponse> resultRef = new AtomicReference<>();

        Object callbackProxy = ChainProxySupport.wrapWithInterfaces(
                new Object(),
                new Class<?>[]{callbackIface},
                (delegate, method, args) -> {
                    if (args != null && args.length >= 4 && args[0] instanceof Number && args[1] instanceof Number) {
                        int errType = ((Number) args[0]).intValue();
                        int errCode = ((Number) args[1]).intValue();
                        String errMsg = args[2] instanceof String ? (String) args[2]
                                : (args[2] != null ? String.valueOf(args[2]) : "");
                        Object cbRr = args[3];
                        Object cbScene = args.length >= 5 ? args[4] : null;
                        Object actualResp = extractResponseProtoFromHolder(cbRr != null ? cbRr : commReqResp, cbScene);
                        if (actualResp == null) {
                            actualResp = respProto;
                        }
                        String respJson = ReflectiveObjectSerializer.toRpcJsonString(actualResp);
                        boolean ok = errType == 0 && errCode == 0;
                        ProtocolResponse pr = ProtocolResponse.builder()
                                .success(ok)
                                .statusCode(ok ? 200 : 500)
                                .retCode(String.valueOf(errCode))
                                .retMessage(errMsg)
                                .header("X-Rpc-Type", String.valueOf(sceneType))
                                .header("X-Rpc-ErrType", String.valueOf(errType))
                                .header("X-Rpc-ErrCode", String.valueOf(errCode))
                                .header("X-Rpc-Req-Class", reqProtoClass.getName())
                                .header("X-Rpc-Resp-Class", actualResp != null ? actualResp.getClass().getName() : respProtoClass.getName())
                                .header("X-Rpc-Mode", runCgi != null ? "runcgi" : "d3-doscene")
                                .body(respJson)
                                .durationMs(elapsedMs(startNs))
                                .error(ok ? "" : ("errType=" + errType + ", errCode=" + errCode
                                        + (!errMsg.isEmpty() ? ", errMsg=" + errMsg : "")))
                                .executedBy(EXECUTOR_NAME)
                                .build();
                        resultRef.compareAndSet(null, pr);
                        latch.countDown();
                    }
                    return defaultReturnValue(method.getReturnType());
                },
                cl
        );
        if (callbackProxy == null) {
            return ProtocolResponse.failure(EXECUTOR_NAME, "runcgi-callback-proxy-failed", elapsedMs(startNs));
        }

        // Register CommReqResp before dispatch so our passive IOnSceneEnd observer never re-captures this call.
        activeBridgeReqResps.add(commReqResp);

        try {
            if (runCgi != null) {
                CaptureObservationScope.enter();
                try {
                    runCgi.method.setAccessible(true);
                    Object createdScene;
                    if (runCgi.mode == 3) {
                        createdScene = runCgi.method.invoke(null, commReqResp, callbackProxy, Boolean.FALSE);
                    } else if (runCgi.mode == 4) {
                        Executor directExec = Runnable::run;
                        createdScene = runCgi.method.invoke(null, commReqResp, callbackProxy, directExec, Boolean.FALSE);
                    } else {
                        createdScene = runCgi.method.invoke(null, commReqResp, callbackProxy);
                    }
                    if (createdScene != null) {
                        activeBridgeScenes.add(createdScene);
                    }
                } finally {
                    CaptureObservationScope.exit();
                }
            } else {
                Method doSceneMethod = findDoSceneMethod(queue.getClass(), d3Ctor.sceneClass);
                if (doSceneMethod == null) {
                    return ProtocolResponse.failure(EXECUTOR_NAME, "doScene-method-not-found", elapsedMs(startNs));
                }
                d3Ctor.constructor.setAccessible(true);
                Object d3Scene = d3Ctor.takesExecutor
                        ? d3Ctor.constructor.newInstance(commReqResp, (Executor) Runnable::run, callbackProxy)
                        : d3Ctor.constructor.newInstance(commReqResp, callbackProxy);
                activeBridgeScenes.add(d3Scene);

                CaptureObservationScope.enter();
                try {
                    doSceneMethod.setAccessible(true);
                    Object accepted = invokeDoScene(doSceneMethod, queue, d3Scene);
                    if (Boolean.FALSE.equals(accepted)) {
                        return ProtocolResponse.failure(EXECUTOR_NAME, "doScene-returned-false", elapsedMs(startNs));
                    }
                } finally {
                    CaptureObservationScope.exit();
                }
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
        }
    }

    private ProtocolResponse executeViaLegacyScene(
            Object queue,
            ProtocolRequest request,
            ClassLoader cl,
            String uri,
            int sceneType,
            CgiBlueprint bp,
            long startNs
    ) {
        Class<?> sceneClass = resolveSceneClassForRequest(request, uri, sceneType, bp, cl);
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
        Object sceneRr = extractCommReqResp(scene);
        Object reqProto = extractRequestProtoFromHolder(sceneRr, scene);
        String reqClassName = reqProto != null ? reqProto.getClass().getName()
                : (bp != null && bp.reqProtoClass != null ? bp.reqProtoClass.getName() : "");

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
                                ? ReflectiveObjectSerializer.toRpcJsonString(respProto)
                                : ReflectiveObjectSerializer.toRpcJsonString(parsed.scene);
                        boolean ok = parsed.errType == 0 && parsed.errCode == 0;
                        ProtocolResponse.Builder prb = ProtocolResponse.builder()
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
                                .executedBy(EXECUTOR_NAME);
                        if (!reqClassName.isEmpty()) {
                            prb.header("X-Rpc-Req-Class", reqClassName);
                        }
                        if (respProto != null) {
                            prb.header("X-Rpc-Resp-Class", respProto.getClass().getName());
                        }
                        resultRef.compareAndSet(null, prb.build());
                        latch.countDown();
                    }
                    return defaultReturnValue(method.getReturnType());
                },
                cl
        );
        if (tempListener == null) {
            return ProtocolResponse.failure(EXECUTOR_NAME, "listener-proxy-creation-failed", elapsedMs(startNs));
        }

        int registerKey = effectiveType > 0 ? effectiveType : -1;
        activeBridgeScenes.add(scene);
        if (sceneRr != null) {
            activeBridgeReqResps.add(sceneRr);
        }
        addTempListener(queue, registerKey, tempListener);
        try {
            CaptureObservationScope.enter();
            try {
                doSceneMethod.setAccessible(true);
                Object accepted = invokeDoScene(doSceneMethod, queue, scene);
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

    private static Object invokeDoScene(Method doSceneMethod, Object queue, Object scene) throws Exception {
        if (doSceneMethod.getParameterTypes().length == 2) {
            return doSceneMethod.invoke(queue, scene, 0);
        }
        return doSceneMethod.invoke(queue, scene);
    }

    // ---------------- Protobuf Request Construction & Semantic Field Mapping ----------------

    private Object buildRequestProto(Class<?> reqProtoClass, byte[] templateBytes, String rawBody) throws Exception {
        Object reqProto = instantiateNoArg(reqProtoClass);
        if (templateBytes != null && templateBytes.length > 0) {
            reqProto = tryApplyParseFrom(reqProto, reqProtoClass, templateBytes);
        }
        if (rawBody != null && rawBody.trim().startsWith("{")) {
            JSONObject json = new JSONObject(rawBody.trim());
            applyJsonToProto(reqProto, json, 0);
        }
        return reqProto;
    }

    private static Object tryApplyParseFrom(Object reqProto, Class<?> reqProtoClass, byte[] templateBytes) {
        if (reqProto == null || templateBytes == null || templateBytes.length == 0) {
            return reqProto;
        }
        Method parseFrom = AppRuntimeContext.findMethodOrNull(reqProtoClass, "parseFrom", byte[].class);
        if (parseFrom == null) {
            return reqProto;
        }
        try {
            parseFrom.setAccessible(true);
            Object target = Modifier.isStatic(parseFrom.getModifiers()) ? null : reqProto;
            Object res = parseFrom.invoke(target, new Object[]{templateBytes});
            if (res != null && reqProtoClass.isInstance(res)) {
                return res;
            }
        } catch (Throwable ignored) {
        }
        return reqProto;
    }

    private static byte[] tryToByteArray(Object proto) {
        if (proto == null) {
            return null;
        }
        Method toBytes = AppRuntimeContext.findMethodOrNull(proto.getClass(), "toByteArray");
        if (toBytes == null || Modifier.isStatic(toBytes.getModifiers()) || toBytes.getReturnType() != byte[].class) {
            return null;
        }
        try {
            toBytes.setAccessible(true);
            Object res = toBytes.invoke(proto);
            if (res instanceof byte[]) {
                byte[] arr = (byte[]) res;
                return arr.length > 0 ? arr : null;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Infers a semantic-name to Java {@link Field} mapping for a WeChat Protobuf POJO by probing
     * a fresh, isolated temporary instance via its {@code toJSON()} method. Never touches any live
     * host object; results are cached permanently per class (bounded at {@value #MAX_SEMANTIC_CACHE_CLASSES}).
     */
    public Map<String, Field> inferSemanticFieldMap(Class<?> protoClass) {
        if (protoClass == null || protoClass.isInterface() || Modifier.isAbstract(protoClass.getModifiers())
                || isFrameworkClass(protoClass.getName())) {
            return Collections.emptyMap();
        }
        Map<String, Field> cached = semanticFieldMapCache.get(protoClass);
        if (cached != null) {
            return cached;
        }

        Map<String, Field> inferred = probeSemanticFieldMap(protoClass);
        Map<String, Field> immutable = inferred.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(inferred);
        if (semanticFieldMapCache.size() < MAX_SEMANTIC_CACHE_CLASSES) {
            semanticFieldMapCache.put(protoClass, immutable);
        }
        return immutable;
    }

    private static Map<String, Field> probeSemanticFieldMap(Class<?> protoClass) {
        Method toJsonMethod = findPublicNoArgToJsonMethod(protoClass);
        if (toJsonMethod == null) {
            return Collections.emptyMap();
        }
        Object probe;
        try {
            probe = instantiateNoArg(protoClass);
        } catch (Throwable ignored) {
            return Collections.emptyMap();
        }

        JSONObject baseJson = invokeToJsonObjectSafe(probe, toJsonMethod);
        if (baseJson == null) {
            baseJson = new JSONObject();
        }

        List<Field> fields = collectProtoDataFields(protoClass);
        if (fields.isEmpty()) {
            return Collections.emptyMap();
        }

        Map<String, Field> mapping = new LinkedHashMap<>();
        Set<String> claimedKeys = new HashSet<>();
        int idx = 0;

        for (Field f : fields) {
            idx++;
            Class<?> ft = f.getType();
            Object origVal;
            try {
                f.setAccessible(true);
                origVal = f.get(probe);
            } catch (Throwable ignored) {
                continue;
            }

            Object sentinel = buildProbeSentinel(f, ft, origVal, idx);
            if (sentinel == PROBE_SKIP) {
                continue;
            }

            try {
                f.set(probe, sentinel);
                JSONObject afterJson = invokeToJsonObjectSafe(probe, toJsonMethod);
                if (afterJson != null) {
                    String matchedKey = findChangedSemanticKey(baseJson, afterJson, ft, sentinel, claimedKeys);
                    if (matchedKey != null && !matchedKey.isEmpty()) {
                        mapping.put(matchedKey, f);
                        claimedKeys.add(matchedKey);
                    }
                }
            } catch (Throwable ignored) {
                try {
                    probe = instantiateNoArg(protoClass);
                } catch (Throwable ignored2) {
                    break;
                }
            } finally {
                try {
                    f.set(probe, origVal);
                } catch (Throwable ignored) {
                }
            }
        }
        return mapping;
    }

    private static final Object PROBE_SKIP = new Object();

    private static Object buildProbeSentinel(Field f, Class<?> ft, Object origVal, int idx) {
        if (ft == String.class) {
            return "__aha_s_" + idx + "__";
        }
        if (ft == int.class || ft == Integer.class) {
            int v = 73918200 + idx;
            if (origVal instanceof Number && ((Number) origVal).intValue() == v) {
                v += 1000;
            }
            return v;
        }
        if (ft == long.class || ft == Long.class) {
            long v = 73918200000L + idx;
            if (origVal instanceof Number && ((Number) origVal).longValue() == v) {
                v += 1000L;
            }
            return v;
        }
        if (ft == double.class || ft == Double.class) {
            return 17391.25d + idx;
        }
        if (ft == float.class || ft == Float.class) {
            return 1739.25f + idx;
        }
        if (ft == boolean.class || ft == Boolean.class) {
            return !Boolean.TRUE.equals(origVal);
        }
        if (ft == byte[].class) {
            return ("__aha_b_" + idx + "__").getBytes(StandardCharsets.UTF_8);
        }
        if (isByteWrapperClass(ft)) {
            Object wrapped = tryWrapByteWrapper(ft, ("__aha_b_" + idx + "__").getBytes(StandardCharsets.UTF_8));
            return wrapped != null ? wrapped : PROBE_SKIP;
        }
        if (List.class.isAssignableFrom(ft)) {
            Class<?> elemType = extractCollectionElementType(f);
            List<Object> list = LinkedList.class.isAssignableFrom(ft) ? new LinkedList<>() : new ArrayList<>();
            if (elemType == String.class) {
                list.add("__aha_l_" + idx + "__");
            } else if (elemType == Integer.class) {
                list.add(73918200 + idx);
            } else if (elemType == Long.class) {
                list.add(73918200000L + idx);
            } else if (elemType != null && !elemType.isInterface() && !Modifier.isAbstract(elemType.getModifiers())
                    && !isFrameworkClass(elemType.getName())) {
                try {
                    Object elem = instantiateNoArg(elemType);
                    seedOneSimpleField(elem, idx);
                    list.add(elem);
                } catch (Throwable ignored) {
                    return PROBE_SKIP;
                }
            } else {
                list.add("__aha_l_" + idx + "__");
            }
            return list;
        }
        if (!ft.isPrimitive() && !ft.isArray() && !ft.isInterface()
                && !Modifier.isAbstract(ft.getModifiers()) && !isFrameworkClass(ft.getName())) {
            if (origVal != null) {
                return null;
            }
            try {
                Object nested = instantiateNoArg(ft);
                seedOneSimpleField(nested, idx);
                return nested;
            } catch (Throwable ignored) {
                return PROBE_SKIP;
            }
        }
        return PROBE_SKIP;
    }

    private static void seedOneSimpleField(Object nested, int idx) {
        if (nested == null) return;
        for (Field nf : collectProtoDataFields(nested.getClass())) {
            try {
                nf.setAccessible(true);
                Class<?> nft = nf.getType();
                if (nft == String.class) {
                    nf.set(nested, "__aha_n_" + idx + "__");
                    return;
                }
                if (nft == int.class || nft == Integer.class) {
                    nf.set(nested, 73918200 + idx);
                    return;
                }
                if (nft == long.class || nft == Long.class) {
                    nf.set(nested, 73918200000L + idx);
                    return;
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static String findChangedSemanticKey(
            JSONObject baseJson,
            JSONObject afterJson,
            Class<?> fieldType,
            Object sentinel,
            Set<String> claimedKeys
    ) {
        // Pass 1: Exact sentinel value match (unambiguous for String / numeric types)
        if (sentinel instanceof String || sentinel instanceof Number) {
            Iterator<String> it = afterJson.keys();
            while (it != null && it.hasNext()) {
                String k = it.next();
                if (k == null || claimedKeys.contains(k) || ReflectiveObjectSerializer.isIgnoredProtobufField(k)) {
                    continue;
                }
                Object av = afterJson.opt(k);
                if (matchesSentinelValue(av, fieldType, sentinel)) {
                    return k;
                }
            }
        }

        // Pass 2: Diff keys between baseJson and afterJson (newly added, removed, or value changed)
        List<String> changed = new ArrayList<>();
        Set<String> allKeys = new LinkedHashSet<>();
        Iterator<String> it1 = afterJson.keys();
        while (it1 != null && it1.hasNext()) {
            allKeys.add(it1.next());
        }
        Iterator<String> it2 = baseJson.keys();
        while (it2 != null && it2.hasNext()) {
            allKeys.add(it2.next());
        }
        for (String k : allKeys) {
            if (k == null || claimedKeys.contains(k) || ReflectiveObjectSerializer.isIgnoredProtobufField(k)) {
                continue;
            }
            Object bv = baseJson.opt(k);
            Object av = afterJson.opt(k);
            if (!jsonValuesEqual(bv, av)) {
                changed.add(k);
            }
        }
        return changed.size() == 1 ? changed.get(0) : null;
    }

    private static boolean matchesSentinelValue(Object actual, Class<?> fieldType, Object sentinel) {
        if (actual == null || actual == JSONObject.NULL) {
            return false;
        }
        if (sentinel instanceof String) {
            return sentinel.equals(String.valueOf(actual));
        }
        if (fieldType == int.class || fieldType == Integer.class) {
            int exp = ((Number) sentinel).intValue();
            if (actual instanceof Number) {
                return ((Number) actual).intValue() == exp;
            }
            return String.valueOf(exp).equals(String.valueOf(actual));
        }
        if (fieldType == long.class || fieldType == Long.class) {
            long exp = ((Number) sentinel).longValue();
            if (actual instanceof Number) {
                return ((Number) actual).longValue() == exp;
            }
            return String.valueOf(exp).equals(String.valueOf(actual));
        }
        if (fieldType == double.class || fieldType == Double.class) {
            double exp = ((Number) sentinel).doubleValue();
            if (actual instanceof Number) {
                return Math.abs(((Number) actual).doubleValue() - exp) < 1e-4;
            }
        }
        if (fieldType == float.class || fieldType == Float.class) {
            float exp = ((Number) sentinel).floatValue();
            if (actual instanceof Number) {
                return Math.abs(((Number) actual).floatValue() - exp) < 1e-2f;
            }
        }
        return false;
    }

    private static boolean jsonValuesEqual(Object a, Object b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (a instanceof byte[] && b instanceof byte[]) {
            return Arrays.equals((byte[]) a, (byte[]) b);
        }
        return String.valueOf(a).equals(String.valueOf(b));
    }

    private void applyJsonToProto(Object target, JSONObject json, int depth) {
        if (target == null || json == null || depth > 6) {
            return;
        }
        Map<String, Field> semanticMap = inferSemanticFieldMap(target.getClass());
        Iterator<String> keys = json.keys();
        while (keys != null && keys.hasNext()) {
            String key = keys.next();
            if (key == null || key.isEmpty()) {
                continue;
            }
            Object rawVal = json.opt(key);
            if (rawVal == null || rawVal == JSONObject.NULL) {
                continue;
            }
            // Support dotted nested paths such as "Location.Latitude" or "d.e"
            int dot = key.indexOf('.');
            if (dot > 0 && dot < key.length() - 1) {
                String head = key.substring(0, dot);
                String tail = key.substring(dot + 1);
                Field headField = resolveTargetField(target.getClass(), semanticMap, head);
                if (headField == null) {
                    continue;
                }
                Object child = ensureNestedInstance(target, headField);
                if (child != null) {
                    JSONObject sub = new JSONObject();
                    try {
                        sub.put(tail, rawVal);
                    } catch (Throwable ignored) {
                    }
                    applyJsonToProto(child, sub, depth + 1);
                }
                continue;
            }

            Field f = resolveTargetField(target.getClass(), semanticMap, key);
            if (f == null || Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            assignFieldValue(target, f, rawVal, depth);
        }
    }

    private static Field resolveTargetField(Class<?> cls, Map<String, Field> semanticMap, String key) {
        // 1. Exact semantic name (from toJSON())
        Field f = semanticMap.get(key);
        if (f != null) {
            return f;
        }
        // 2. Exact declared Java field name (supports obfuscated fields directly)
        f = AppRuntimeContext.findFieldOrNull(cls, key);
        if (f != null && !Modifier.isStatic(f.getModifiers())) {
            return f;
        }
        // 3. Case-insensitive semantic name match
        for (Map.Entry<String, Field> e : semanticMap.entrySet()) {
            if (e.getKey().equalsIgnoreCase(key)) {
                return e.getValue();
            }
        }
        // 4. Case-insensitive declared field name match
        for (Field cand : collectProtoDataFields(cls)) {
            if (cand.getName().equalsIgnoreCase(key)) {
                return cand;
            }
        }
        return null;
    }

    private Object ensureNestedInstance(Object owner, Field field) {
        try {
            field.setAccessible(true);
            Object existing = field.get(owner);
            if (existing != null) {
                return existing;
            }
            Class<?> ft = field.getType();
            if (ft.isPrimitive() || ft.isInterface() || Modifier.isAbstract(ft.getModifiers())
                    || isFrameworkClass(ft.getName())) {
                return null;
            }
            Object created = instantiateNoArg(ft);
            field.set(owner, created);
            return created;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void assignFieldValue(Object target, Field f, Object rawVal, int depth) {
        try {
            f.setAccessible(true);
            Class<?> ft = f.getType();
            if (ft == String.class) {
                f.set(target, String.valueOf(rawVal));
            } else if (ft == int.class || ft == Integer.class) {
                Integer v = coerceInt(rawVal);
                if (v != null) f.set(target, v);
            } else if (ft == long.class || ft == Long.class) {
                Long v = coerceLong(rawVal);
                if (v != null) f.set(target, v);
            } else if (ft == double.class || ft == Double.class) {
                Double v = coerceDouble(rawVal);
                if (v != null) f.set(target, v);
            } else if (ft == float.class || ft == Float.class) {
                Double v = coerceDouble(rawVal);
                if (v != null) f.set(target, v.floatValue());
            } else if (ft == boolean.class || ft == Boolean.class) {
                Boolean v = coerceBoolean(rawVal);
                if (v != null) f.set(target, v);
            } else if (ft == byte[].class) {
                byte[] bytes = decodeBytesValue(rawVal);
                if (bytes != null) f.set(target, bytes);
            } else if (isByteWrapperClass(ft)) {
                byte[] bytes = decodeBytesValue(rawVal);
                if (bytes != null) {
                    Object wrapped = tryWrapByteWrapper(ft, bytes);
                    if (wrapped != null) f.set(target, wrapped);
                }
            } else if (List.class.isAssignableFrom(ft) && rawVal instanceof JSONArray) {
                List<Object> list = buildTypedList(f, ft, (JSONArray) rawVal, depth);
                if (list != null) {
                    f.set(target, list);
                }
            } else if (rawVal instanceof JSONObject
                    && !ft.isPrimitive() && !ft.isArray() && !ft.isInterface()
                    && !Modifier.isAbstract(ft.getModifiers()) && !isFrameworkClass(ft.getName())) {
                Object nested = ensureNestedInstance(target, f);
                if (nested != null) {
                    applyJsonToProto(nested, (JSONObject) rawVal, depth + 1);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private List<Object> buildTypedList(Field listField, Class<?> fieldType, JSONArray arr, int depth) {
        Class<?> elemType = extractCollectionElementType(listField);
        List<Object> out = LinkedList.class.isAssignableFrom(fieldType) ? new LinkedList<>() : new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            Object raw = arr.opt(i);
            if (raw == null || raw == JSONObject.NULL) {
                continue;
            }
            if (elemType == null || elemType == Object.class) {
                out.add(raw);
            } else if (elemType == String.class) {
                out.add(String.valueOf(raw));
            } else if (elemType == Integer.class) {
                Integer v = coerceInt(raw);
                if (v != null) out.add(v);
            } else if (elemType == Long.class) {
                Long v = coerceLong(raw);
                if (v != null) out.add(v);
            } else if (elemType == Double.class) {
                Double v = coerceDouble(raw);
                if (v != null) out.add(v);
            } else if (elemType == Float.class) {
                Double v = coerceDouble(raw);
                if (v != null) out.add(v.floatValue());
            } else if (elemType == Boolean.class) {
                Boolean v = coerceBoolean(raw);
                if (v != null) out.add(v);
            } else if (elemType == byte[].class) {
                byte[] bytes = decodeBytesValue(raw);
                if (bytes != null) out.add(bytes);
            } else if (isByteWrapperClass(elemType)) {
                byte[] bytes = decodeBytesValue(raw);
                if (bytes != null) {
                    Object wrapped = tryWrapByteWrapper(elemType, bytes);
                    if (wrapped != null) out.add(wrapped);
                }
            } else if (raw instanceof JSONObject && !elemType.isInterface() && !Modifier.isAbstract(elemType.getModifiers())
                    && !isFrameworkClass(elemType.getName())) {
                try {
                    Object itemObj = instantiateNoArg(elemType);
                    applyJsonToProto(itemObj, (JSONObject) raw, depth + 1);
                    out.add(itemObj);
                } catch (Throwable ignored) {
                }
            }
        }
        return out;
    }

    private static Integer coerceInt(Object raw) {
        if (raw instanceof Number) return ((Number) raw).intValue();
        if (raw instanceof Boolean) return ((Boolean) raw) ? 1 : 0;
        if (raw instanceof String) {
            try {
                return Integer.parseInt(((String) raw).trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    private static Long coerceLong(Object raw) {
        if (raw instanceof Number) return ((Number) raw).longValue();
        if (raw instanceof Boolean) return ((Boolean) raw) ? 1L : 0L;
        if (raw instanceof String) {
            try {
                return Long.parseLong(((String) raw).trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    private static Double coerceDouble(Object raw) {
        if (raw instanceof Number) return ((Number) raw).doubleValue();
        if (raw instanceof String) {
            try {
                return Double.parseDouble(((String) raw).trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    private static Boolean coerceBoolean(Object raw) {
        if (raw instanceof Boolean) return (Boolean) raw;
        if (raw instanceof Number) return ((Number) raw).intValue() != 0;
        if (raw instanceof String) {
            String s = ((String) raw).trim().toLowerCase(Locale.US);
            if ("true".equals(s) || "1".equals(s)) return Boolean.TRUE;
            if ("false".equals(s) || "0".equals(s)) return Boolean.FALSE;
        }
        return null;
    }

    private static byte[] decodeBytesValue(Object raw) {
        if (raw instanceof byte[]) {
            return (byte[]) raw;
        }
        if (raw instanceof String) {
            String s = (String) raw;
            if (s.startsWith("base64:")) {
                try {
                    return Base64.getDecoder().decode(s.substring(7).trim());
                } catch (Throwable ignored) {
                    return null;
                }
            }
            return s.getBytes(StandardCharsets.UTF_8);
        }
        return null;
    }

    private static boolean isByteWrapperClass(Class<?> cls) {
        if (cls == null) return false;
        String name = cls.getName();
        return "com.tencent.mm.protobuf.b".equals(name) || name.endsWith(".ByteString");
    }

    private static Object tryWrapByteWrapper(Class<?> wrapperCls, byte[] bytes) {
        if (wrapperCls == null || bytes == null) return null;
        try {
            Constructor<?> ctor = wrapperCls.getDeclaredConstructor(byte[].class);
            ctor.setAccessible(true);
            return ctor.newInstance(new Object[]{bytes});
        } catch (Throwable ignored) {
        }
        try {
            for (Method m : wrapperCls.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length == 1 && pt[0] == byte[].class && wrapperCls.isAssignableFrom(m.getReturnType())) {
                    m.setAccessible(true);
                    Object res = m.invoke(null, new Object[]{bytes});
                    if (res != null) return res;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Class<?> extractCollectionElementType(Field f) {
        try {
            Type g = f.getGenericType();
            if (g instanceof ParameterizedType) {
                Type[] args = ((ParameterizedType) g).getActualTypeArguments();
                if (args.length == 1) {
                    Type arg = args[0];
                    if (arg instanceof WildcardType) {
                        Type[] upper = ((WildcardType) arg).getUpperBounds();
                        if (upper.length > 0) arg = upper[0];
                    }
                    if (arg instanceof Class<?>) {
                        return (Class<?>) arg;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Method findPublicNoArgToJsonMethod(Class<?> cls) {
        try {
            Method m = cls.getMethod("toJSON");
            if (!Modifier.isStatic(m.getModifiers())
                    && Modifier.isPublic(m.getModifiers())
                    && m.getParameterTypes().length == 0
                    && m.getReturnType() != void.class) {
                m.setAccessible(true);
                return m;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static JSONObject invokeToJsonObjectSafe(Object obj, Method toJsonMethod) {
        try {
            Object res = toJsonMethod.invoke(obj);
            if (res instanceof JSONObject) {
                return (JSONObject) res;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static List<Field> collectProtoDataFields(Class<?> cls) {
        List<Field> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            if (isFrameworkClass(c.getName())) {
                break;
            }
            try {
                for (Field f : c.getDeclaredFields()) {
                    int mods = f.getModifiers();
                    if (Modifier.isStatic(mods) || f.isSynthetic()) {
                        continue;
                    }
                    String fn = f.getName();
                    if (fn.startsWith("this$") || ReflectiveObjectSerializer.isIgnoredProtobufField(fn) || !seen.add(fn)) {
                        continue;
                    }
                    out.add(f);
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    // ---------------- Structural Discovery for CommReqResp.Builder / RunCgi / d3 ----------------

    private Class<?> resolveCommReqRespClass(CgiBlueprint bp, Object queue, ClassLoader cl) {
        if (bp != null && bp.commReqRespClass != null) {
            return bp.commReqRespClass;
        }
        if (observedCommReqRespClass != null) {
            return observedCommReqRespClass;
        }
        if (cl != null) {
            Class<?> obf = AppRuntimeContext.findClassOrNull("com.tencent.mm.modelbase.o", cl);
            if (obf != null && looksLikeCommReqRespClass(obf)) {
                return obf;
            }
            Class<?> std = AppRuntimeContext.findClassOrNull("com.tencent.mm.modelbase.CommReqResp", cl);
            if (std != null && looksLikeCommReqRespClass(std)) {
                return std;
            }
        }
        // Inspect enclosing test double classes when running offline JUnit doubles
        if (queue != null) {
            Class<?> enclosing = queue.getClass().getEnclosingClass();
            if (enclosing != null) {
                try {
                    for (Class<?> sibling : enclosing.getDeclaredClasses()) {
                        if (looksLikeCommReqRespClass(sibling)) {
                            return sibling;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static boolean looksLikeCommReqRespClass(Class<?> cls) {
        if (cls == null || cls.isInterface() || Modifier.isAbstract(cls.getModifiers())
                || isFrameworkClass(cls.getName())) {
            return false;
        }
        if (cls.getName().contains("CommReqResp")) {
            return true;
        }
        return AppRuntimeContext.findMethodOrNull(cls, "getUri") != null
                && (AppRuntimeContext.findMethodOrNull(cls, "getReqObj") != null
                || AppRuntimeContext.findMethodOrNull(cls, "getRequestProtoBuf") != null);
    }

    private static List<Class<?>> collectPeerCandidateClasses(
            Class<?> commReqRespClass,
            Object queue,
            ClassLoader cl,
            String... explicitNames
    ) {
        List<Class<?>> candidates = new ArrayList<>();
        Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());

        if (explicitNames != null && cl != null) {
            for (String name : explicitNames) {
                if (name == null || name.isEmpty()) continue;
                Class<?> c = AppRuntimeContext.findClassOrNull(name, cl);
                if (c != null && seen.add(c)) {
                    candidates.add(c);
                }
            }
        }
        if (commReqRespClass != null) {
            Class<?> enclosing = commReqRespClass.getEnclosingClass();
            if (enclosing != null) {
                try {
                    for (Class<?> nested : enclosing.getDeclaredClasses()) {
                        if (nested != null && seen.add(nested)) {
                            candidates.add(nested);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            try {
                for (Class<?> nested : commReqRespClass.getDeclaredClasses()) {
                    if (nested != null && seen.add(nested)) {
                        candidates.add(nested);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (queue != null) {
            Class<?> qEnclosing = queue.getClass().getEnclosingClass();
            if (qEnclosing != null) {
                try {
                    for (Class<?> nested : qEnclosing.getDeclaredClasses()) {
                        if (nested != null && seen.add(nested)) {
                            candidates.add(nested);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        if (commReqRespClass != null && cl != null) {
            String cn = commReqRespClass.getName();
            int lastDot = cn.lastIndexOf('.');
            if (lastDot > 0) {
                String pkgPrefix = cn.substring(0, lastDot + 1);
                List<Class<?>> loaded = DexStaticHolderIndexer.findLoadedClassesWithPrefix(cl, pkgPrefix, 256, 150L);
                for (Class<?> c : loaded) {
                    if (c != null && seen.add(c)) {
                        candidates.add(c);
                    }
                }
            }
        }
        return candidates;
    }

    private static Class<?> findCommReqRespBuilderClass(
            ProtocolRequest request,
            Class<?> commReqRespClass,
            Class<?> reqProtoClass,
            Class<?> respProtoClass,
            Object queue,
            ClassLoader cl
    ) {
        String explicit = findHeaderIgnoreCase(request.headers, "X-Rpc-Builder-Class").trim();
        List<String> names = new ArrayList<>();
        if (!explicit.isEmpty()) {
            names.add(explicit);
        }
        names.add(commReqRespClass.getName() + "$Builder");
        if (commReqRespClass.getName().startsWith("com.tencent.mm.modelbase.")) {
            names.add("com.tencent.mm.modelbase.l");
            names.add("com.tencent.mm.modelbase.CommReqResp$Builder");
        }
        List<Class<?>> candidates = collectPeerCandidateClasses(
                commReqRespClass, queue, cl, names.toArray(new String[0]));
        for (Class<?> cand : candidates) {
            if (looksLikeCommReqRespBuilder(cand, commReqRespClass, reqProtoClass, respProtoClass)) {
                return cand;
            }
        }
        return null;
    }

    private static boolean looksLikeCommReqRespBuilder(
            Class<?> cand,
            Class<?> commReqRespClass,
            Class<?> reqProtoClass,
            Class<?> respProtoClass
    ) {
        if (cand == null || cand == commReqRespClass || cand.isInterface()
                || Modifier.isAbstract(cand.getModifiers()) || isFrameworkClass(cand.getName())) {
            return false;
        }
        if (!hasNoArgConstructor(cand)) {
            return false;
        }
        if (findBuilderBuildMethod(cand, commReqRespClass) == null) {
            return false;
        }
        int protoSlots = 0;
        boolean hasString = false;
        boolean hasInt = false;
        for (Field f : collectInstanceFields(cand)) {
            Class<?> ft = f.getType();
            if (ft == String.class) {
                hasString = true;
            } else if (ft == int.class) {
                hasInt = true;
            } else if (isProtoSlotType(ft, reqProtoClass, respProtoClass)) {
                protoSlots++;
            }
        }
        return protoSlots >= 2 && hasString && hasInt;
    }

    private static boolean isProtoSlotType(Class<?> fieldType, Class<?> reqProtoClass, Class<?> respProtoClass) {
        if (fieldType == null || fieldType.isPrimitive() || fieldType == String.class || fieldType.isArray()) {
            return false;
        }
        if (fieldType == Object.class) {
            // Only accept Object slots if req/resp share no narrower non-Object superclass
            Class<?> common = findCommonNonObjectSuperclass(reqProtoClass, respProtoClass);
            return common == null;
        }
        return fieldType.isAssignableFrom(reqProtoClass) || fieldType.isAssignableFrom(respProtoClass);
    }

    private static Class<?> findCommonNonObjectSuperclass(Class<?> a, Class<?> b) {
        if (a == null || b == null) return null;
        Set<Class<?>> supers = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Class<?> c = a; c != null && c != Object.class; c = c.getSuperclass()) {
            supers.add(c);
        }
        for (Class<?> c = b; c != null && c != Object.class; c = c.getSuperclass()) {
            if (supers.contains(c)) {
                return c;
            }
        }
        return null;
    }

    private static Method findBuilderBuildMethod(Class<?> builderClass, Class<?> commReqRespClass) {
        Method fallback = null;
        for (Class<?> c = builderClass; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                for (Method m : c.getDeclaredMethods()) {
                    if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
                    if (m.getParameterTypes().length == 0 && commReqRespClass.isAssignableFrom(m.getReturnType())) {
                        String mn = m.getName();
                        if ("buildInstance".equals(mn) || "build".equals(mn) || "a".equals(mn)) {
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

    /**
     * Instantiates {@code CommReqResp.Builder} (e.g., WeChat 8.0.79 {@code modelbase.l}), sets
     * request/response protos, URI, funcId/sceneType, reqCmdId, and respCmdId, builds the
     * {@code CommReqResp} ({@code modelbase.o}), and self-verifies the resulting object's URI,
     * type, and request/response proto slots before returning.
     */
    private static Object buildCommReqRespViaBuilder(
            Class<?> builderClass,
            Class<?> commReqRespClass,
            Object reqProto,
            Object respProto,
            String uri,
            int sceneType,
            int reqCmdId,
            int respCmdId
    ) throws Exception {
        Method buildMethod = findBuilderBuildMethod(builderClass, commReqRespClass);
        if (buildMethod == null) {
            return null;
        }
        buildMethod.setAccessible(true);

        List<Field> fields = collectInstanceFields(builderClass);
        List<Field> protoFields = new ArrayList<>();
        List<Field> stringFields = new ArrayList<>();
        List<Field> intFields = new ArrayList<>();
        for (Field f : fields) {
            Class<?> ft = f.getType();
            if (ft == String.class) {
                stringFields.add(f);
            } else if (ft == int.class) {
                intFields.add(f);
            } else if (isProtoSlotType(ft, reqProto.getClass(), respProto.getClass())) {
                protoFields.add(f);
            }
        }
        if (protoFields.size() < 2 || stringFields.isEmpty() || intFields.isEmpty()) {
            return null;
        }

        Field reqField = pickNamedField(protoFields, "req", "request", "a");
        Field respField = pickNamedField(protoFields, "resp", "response", "b");
        if (reqField == null) reqField = protoFields.get(0);
        if (respField == null || respField == reqField) {
            for (Field pf : protoFields) {
                if (pf != reqField) {
                    respField = pf;
                    break;
                }
            }
        }

        Field uriField = pickNamedField(stringFields, "uri", "url", "c");
        if (uriField == null) uriField = stringFields.get(0);

        Field typeField = pickNamedField(intFields, "funcid", "type", "scenetype", "d");
        Field reqCmdField = pickNamedField(intFields, "reqcmdid", "requestcmdid", "e");
        Field respCmdField = pickNamedField(intFields, "respcmdid", "responsecmdid", "f");
        if (typeField == null) typeField = intFields.get(0);
        if (reqCmdField == null) {
            for (Field fi : intFields) {
                if (fi != typeField) {
                    reqCmdField = fi;
                    break;
                }
            }
        }
        if (respCmdField == null) {
            for (Field fi : intFields) {
                if (fi != typeField && fi != reqCmdField) {
                    respCmdField = fi;
                    break;
                }
            }
        }

        Object rr = invokeBuilderWithFields(
                builderClass, buildMethod, reqField, respField, uriField, typeField, reqCmdField, respCmdField,
                reqProto, respProto, uri, sceneType, reqCmdId, respCmdId);

        // Self-verify proto slots & type on the built CommReqResp (handles shifted obfuscated field layouts safely).
        if (rr != null) {
            Object builtReq = extractRequestProtoFromHolder(rr, null);
            Object builtResp = extractResponseProtoFromHolder(rr, null);
            boolean protosSwapped = (builtReq == respProto && builtResp == reqProto);
            int builtType = extractSceneTypeFromCommReqResp(rr);
            Field verifiedTypeField = typeField;

            if (builtType != sceneType && intFields.size() > 1) {
                for (Field candInt : intFields) {
                    if (candInt == typeField) continue;
                    try {
                        Object probeRr = invokeBuilderWithFields(
                                builderClass, buildMethod,
                                protosSwapped ? respField : reqField,
                                protosSwapped ? reqField : respField,
                                uriField, candInt, null, null,
                                reqProto, respProto, uri, sceneType, 0, 0);
                        if (probeRr != null && extractSceneTypeFromCommReqResp(probeRr) == sceneType) {
                            verifiedTypeField = candInt;
                            break;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }

            if (protosSwapped || verifiedTypeField != typeField) {
                Field finalReqF = protosSwapped ? respField : reqField;
                Field finalRespF = protosSwapped ? reqField : respField;
                Field finalReqCmd = (reqCmdField != verifiedTypeField) ? reqCmdField : null;
                Field finalRespCmd = (respCmdField != verifiedTypeField && respCmdField != finalReqCmd) ? respCmdField : null;
                rr = invokeBuilderWithFields(
                        builderClass, buildMethod, finalReqF, finalRespF, uriField, verifiedTypeField,
                        finalReqCmd, finalRespCmd, reqProto, respProto, uri, sceneType, reqCmdId, respCmdId);
            }
        }
        return rr;
    }

    private static Object invokeBuilderWithFields(
            Class<?> builderClass,
            Method buildMethod,
            Field reqField,
            Field respField,
            Field uriField,
            Field typeField,
            Field reqCmdField,
            Field respCmdField,
            Object reqProto,
            Object respProto,
            String uri,
            int sceneType,
            int reqCmdId,
            int respCmdId
    ) throws Exception {
        Object builder = instantiateNoArg(builderClass);
        reqField.setAccessible(true);
        reqField.set(builder, reqProto);
        respField.setAccessible(true);
        respField.set(builder, respProto);
        uriField.setAccessible(true);
        uriField.set(builder, uri);
        typeField.setAccessible(true);
        typeField.setInt(builder, sceneType);
        if (reqCmdField != null) {
            reqCmdField.setAccessible(true);
            reqCmdField.setInt(builder, reqCmdId);
        }
        if (respCmdField != null) {
            respCmdField.setAccessible(true);
            respCmdField.setInt(builder, respCmdId);
        }
        return buildMethod.invoke(builder);
    }

    private static Field pickNamedField(List<Field> fields, String... preferredNames) {
        for (String want : preferredNames) {
            for (Field f : fields) {
                String low = f.getName().toLowerCase(Locale.US);
                if (low.equals(want)) {
                    return f;
                }
            }
        }
        for (String want : preferredNames) {
            if (want.length() <= 1) continue;
            for (Field f : fields) {
                String low = f.getName().toLowerCase(Locale.US);
                if (low.contains(want)) {
                    return f;
                }
            }
        }
        return null;
    }

    private static RunCgiEntry findRunCgiEntry(
            ProtocolRequest request,
            Class<?> commReqRespClass,
            Class<?> sceneBaseType,
            Object queue,
            ClassLoader cl
    ) {
        String explicit = findHeaderIgnoreCase(request.headers, "X-Rpc-RunCgi-Class").trim();
        List<String> names = new ArrayList<>();
        if (!explicit.isEmpty()) {
            names.add(explicit);
        }
        if (commReqRespClass.getName().startsWith("com.tencent.mm.modelbase.")) {
            names.add("com.tencent.mm.modelbase.a3");
            names.add("com.tencent.mm.modelbase.RunCgi");
        }
        List<Class<?>> candidates = collectPeerCandidateClasses(
                commReqRespClass, queue, cl, names.toArray(new String[0]));

        RunCgiEntry best4 = null;
        RunCgiEntry best2 = null;
        for (Class<?> cand : candidates) {
            if (cand == null || cand.isInterface() || isFrameworkClass(cand.getName())) {
                continue;
            }
            try {
                for (Method m : cand.getDeclaredMethods()) {
                    if (!Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length < 2 || pt[0] == Object.class || !pt[0].isAssignableFrom(commReqRespClass)) {
                        continue;
                    }
                    if (!looksLikeRunCgiCallbackInterface(pt[1], commReqRespClass, sceneBaseType)) {
                        continue;
                    }
                    if (pt.length == 3 && pt[2] == boolean.class) {
                        return new RunCgiEntry(m, pt[1], 3);
                    }
                    if (pt.length == 4 && Executor.class.isAssignableFrom(pt[2]) && pt[3] == boolean.class) {
                        if (best4 == null) {
                            best4 = new RunCgiEntry(m, pt[1], 4);
                        }
                    }
                    if (pt.length == 2) {
                        if (best2 == null) {
                            best2 = new RunCgiEntry(m, pt[1], 2);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return best4 != null ? best4 : best2;
    }

    private static D3SceneConstructor findD3SceneConstructor(
            Class<?> commReqRespClass,
            Class<?> sceneBaseType,
            Object queue,
            ClassLoader cl
    ) {
        if (sceneBaseType == null) {
            return null;
        }
        List<String> names = new ArrayList<>();
        if (commReqRespClass.getName().startsWith("com.tencent.mm.modelbase.")) {
            names.add("com.tencent.mm.modelbase.d3");
        }
        List<Class<?>> candidates = collectPeerCandidateClasses(
                commReqRespClass, queue, cl, names.toArray(new String[0]));

        D3SceneConstructor twoArg = null;
        for (Class<?> cand : candidates) {
            if (cand == null || cand.isInterface() || Modifier.isAbstract(cand.getModifiers())
                    || !sceneBaseType.isAssignableFrom(cand)) {
                continue;
            }
            try {
                for (Constructor<?> ctor : cand.getDeclaredConstructors()) {
                    Class<?>[] pt = ctor.getParameterTypes();
                    if (pt.length == 3
                            && pt[0] != Object.class && pt[0].isAssignableFrom(commReqRespClass)
                            && Executor.class.isAssignableFrom(pt[1])
                            && looksLikeRunCgiCallbackInterface(pt[2], commReqRespClass, sceneBaseType)) {
                        return new D3SceneConstructor(ctor, cand, pt[2], true);
                    }
                    if (pt.length == 2
                            && pt[0] != Object.class && pt[0].isAssignableFrom(commReqRespClass)
                            && looksLikeRunCgiCallbackInterface(pt[1], commReqRespClass, sceneBaseType)) {
                        if (twoArg == null) {
                            twoArg = new D3SceneConstructor(ctor, cand, pt[1], false);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return twoArg;
    }

    private static boolean looksLikeRunCgiCallbackInterface(
            Class<?> iface,
            Class<?> commReqRespClass,
            Class<?> sceneBaseType
    ) {
        if (iface == null || !iface.isInterface() || isFrameworkClass(iface.getName())) {
            return false;
        }
        try {
            for (Method m : iface.getMethods()) {
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length == 5
                        && pt[0] == int.class
                        && pt[1] == int.class
                        && pt[2] == String.class
                        && pt[3] != Object.class
                        && pt[3].isAssignableFrom(commReqRespClass)
                        && isValidSceneBaseType(pt[4])
                        && (sceneBaseType == null || pt[4].isAssignableFrom(sceneBaseType) || sceneBaseType.isAssignableFrom(pt[4]))
                        && (m.getReturnType() == int.class || m.getReturnType() == void.class)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static Class<?> resolveSceneBaseTypeFromQueue(Object queue) {
        if (queue == null) return null;
        Method onSceneEnd = findOnSceneEndMethod(queue.getClass());
        if (onSceneEnd != null) {
            return onSceneEnd.getParameterTypes()[3];
        }
        Class<?> iface = resolveSceneEndListenerInterface(queue);
        if (iface != null) {
            try {
                for (Method m : iface.getMethods()) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 4 && pt[0] == int.class && pt[1] == int.class && pt[2] == String.class) {
                        return pt[3];
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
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
        Object commReqResp = extractCommReqResp(parsed.scene);
        if (commReqResp != null && activeBridgeReqResps.contains(commReqResp)) {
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
        String uri = normalizeUri(extractUri(commReqResp, parsed.scene));
        String sceneClassName = parsed.scene.getClass().getName();

        if (!uri.isEmpty()) {
            observedSceneClassByUri.put(uri, parsed.scene.getClass());
        }
        if (sceneType > 0) {
            observedSceneClassByType.put(sceneType, parsed.scene.getClass());
        }
        if (commReqResp != null) {
            observedCommReqRespClass = commReqResp.getClass();
        }

        Object reqProto = extractRequestProtoFromHolder(commReqResp, parsed.scene);
        Object respProto = extractResponseProtoFromHolder(commReqResp, parsed.scene);
        int[] cmdIds = extractCmdIds(commReqResp, sceneType);
        byte[] templateBytes = (!isUnsafeOperation(uri, sceneType) && reqProto != null)
                ? tryToByteArray(reqProto)
                : null;
        if (templateBytes != null && templateBytes.length > MAX_TEMPLATE_REQ_BYTES) {
            templateBytes = null;
        }

        recordBlueprint(
                uri,
                sceneType,
                cmdIds[0],
                cmdIds[1],
                parsed.scene.getClass(),
                reqProto != null ? reqProto.getClass() : null,
                respProto != null ? respProto.getClass() : null,
                commReqResp != null ? commReqResp.getClass() : null,
                templateBytes,
                nowMs
        );

        String reqJson = reqProto != null
                ? ReflectiveObjectSerializer.toRpcJsonString(reqProto)
                : "{}";
        String respJson = respProto != null
                ? ReflectiveObjectSerializer.toRpcJsonString(respProto)
                : "{}";

        RpcExchangeEvent event = RpcExchangeEvent.builder()
                .timestampMs(nowMs)
                .stack(STACK_NAME)
                .sceneType(sceneType)
                .uri(uri)
                .sceneClass(sceneClassName)
                .reqProtoClass(reqProto != null ? reqProto.getClass().getName() : "")
                .respProtoClass(respProto != null ? respProto.getClass().getName() : "")
                .errType(parsed.errType)
                .errCode(parsed.errCode)
                .errMsg(parsed.errMsg)
                .requestJson(reqJson)
                .responseJson(respJson)
                .build();
        reporter.onRpcCompleted(event);
    }

    private static int[] extractCmdIds(Object commReqResp, int sceneType) {
        int reqCmdId = 0;
        int respCmdId = 0;
        if (commReqResp == null) {
            return new int[]{0, 0};
        }
        Object reqHolder = AppRuntimeContext.invokeNoArg(commReqResp, "getReqObj");
        if (reqHolder != null) {
            Object v = AppRuntimeContext.invokeNoArg(reqHolder, "getCmdId");
            if (v instanceof Number) {
                reqCmdId = ((Number) v).intValue();
            }
        }
        Object respHolder = AppRuntimeContext.invokeNoArg(commReqResp, "getRespObj");
        if (respHolder != null) {
            Object v = AppRuntimeContext.invokeNoArg(respHolder, "getCmdId");
            if (v instanceof Number) {
                respCmdId = ((Number) v).intValue();
            }
        }
        if (reqCmdId != 0 || respCmdId != 0) {
            return new int[]{reqCmdId, respCmdId};
        }
        // Fallback: inspect CommReqResp int fields (in WeChat 8.0.79 modelbase.o: d=type, e=reqCmdId, f=respCmdId)
        try {
            List<Field> intFields = new ArrayList<>();
            for (Field f : commReqResp.getClass().getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && !f.isSynthetic() && f.getType() == int.class) {
                    intFields.add(f);
                }
            }
            Field namedReq = pickNamedField(intFields, "reqcmdid", "requestcmdid");
            Field namedResp = pickNamedField(intFields, "respcmdid", "responsecmdid");
            if (namedReq != null) {
                namedReq.setAccessible(true);
                reqCmdId = namedReq.getInt(commReqResp);
            }
            if (namedResp != null) {
                namedResp.setAccessible(true);
                respCmdId = namedResp.getInt(commReqResp);
            }
            if (namedReq == null && namedResp == null && sceneType > 0) {
                for (int i = 0; i < intFields.size(); i++) {
                    Field f = intFields.get(i);
                    f.setAccessible(true);
                    if (f.getInt(commReqResp) == sceneType) {
                        if (i + 1 < intFields.size()) {
                            Field fReq = intFields.get(i + 1);
                            fReq.setAccessible(true);
                            int v = fReq.getInt(commReqResp);
                            if (v >= 0 && v < 1_000_000) reqCmdId = v;
                        }
                        if (i + 2 < intFields.size()) {
                            Field fResp = intFields.get(i + 2);
                            fResp.setAccessible(true);
                            int v = fResp.getInt(commReqResp);
                            if (v >= 0 && v < 1_000_000) respCmdId = v;
                        }
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return new int[]{reqCmdId, respCmdId};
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
            int t = ((Number) val).intValue();
            if (t > 0) return t;
        }
        Object rr = extractCommReqResp(scene);
        return extractSceneTypeFromCommReqResp(rr);
    }

    private static int extractSceneTypeFromCommReqResp(Object rr) {
        if (rr == null) return 0;
        Object rrType = AppRuntimeContext.invokeNoArg(rr, "getType");
        if (rrType instanceof Number) {
            return ((Number) rrType).intValue();
        }
        Object dVal = AppRuntimeContext.getFieldValue(rr, "d");
        if (dVal instanceof Number) {
            return ((Number) dVal).intValue();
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

    static String extractUri(Object commReqResp, Object scene) {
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

    static Object extractRequestProtoFromHolder(Object commReqResp, Object scene) {
        if (commReqResp != null) {
            Object p = AppRuntimeContext.invokeNoArg(commReqResp, "getRequestProtoBuf");
            if (p != null) return p;
            Object holder = AppRuntimeContext.invokeNoArg(commReqResp, "getReqObj");
            if (holder == null) holder = AppRuntimeContext.getFieldValue(commReqResp, "reqObj");
            if (holder == null) holder = AppRuntimeContext.getFieldValue(commReqResp, "a");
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

    static Object extractResponseProtoFromHolder(Object commReqResp, Object scene) {
        if (commReqResp != null) {
            Object p = AppRuntimeContext.invokeNoArg(commReqResp, "getResponseProtoBuf");
            if (p != null) return p;
            Object holder = AppRuntimeContext.invokeNoArg(commReqResp, "getRespObj");
            if (holder == null) holder = AppRuntimeContext.getFieldValue(commReqResp, "respObj");
            if (holder == null) holder = AppRuntimeContext.getFieldValue(commReqResp, "b");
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
        for (Class<?> iface : ChainProxySupport.collectAllInterfaces(queue.getClass())) {
            if (looksLikeSceneEndInterface(iface)) {
                return iface;
            }
        }
        Method addMid = findExplicitAddSceneEndListenerMethod(queue.getClass());
        if (addMid != null) {
            Class<?> param = addMid.getParameterTypes()[1];
            if (param.isInterface()) {
                return param;
            }
        }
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

    /**
     * Resolves {@code NetSceneQueue.doScene(NetSceneBase)} or {@code doScene(NetSceneBase, int)}.
     * Strictly requires {@code boolean} return type on obfuscated methods (WeChat 8.0.79
     * {@code s1.g(n1) -> boolean} / {@code s1.h(n1, int) -> boolean}) so {@code void} cancel
     * methods (such as {@code s1.d(n1) -> void}) are NEVER selected.
     */
    private static Method findDoSceneMethod(Class<?> queueCls, Class<?> sceneCls) {
        Method explicitTwoArg = null;
        Method obfBoolOneArg = null;
        Method obfBoolTwoArg = null;
        for (Class<?> c = queueCls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                for (Method m : c.getDeclaredMethods()) {
                    if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) continue;
                    String mn = m.getName();
                    String lower = mn.toLowerCase(Locale.US);
                    if (lower.contains("cancel") || lower.contains("remove") || "onsceneend".equals(lower)) {
                        continue;
                    }
                    Class<?>[] pt = m.getParameterTypes();
                    Class<?> rt = m.getReturnType();
                    if (pt.length == 1 && pt[0] != Object.class && pt[0].isAssignableFrom(sceneCls)) {
                        if ("doScene".equals(mn)) {
                            return m;
                        }
                        if (obfBoolOneArg == null && rt == boolean.class) {
                            obfBoolOneArg = m;
                        }
                    } else if (pt.length == 2 && pt[0] != Object.class && pt[0].isAssignableFrom(sceneCls) && pt[1] == int.class) {
                        if ("doScene".equals(mn)) {
                            explicitTwoArg = m;
                        } else if (obfBoolTwoArg == null && rt == boolean.class) {
                            obfBoolTwoArg = m;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (explicitTwoArg != null) return explicitTwoArg;
        if (obfBoolOneArg != null) return obfBoolOneArg;
        return obfBoolTwoArg;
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

    private static String normalizeUri(String uri) {
        if (uri == null) return "";
        String t = uri.trim();
        if (t.isEmpty()) return "";
        int q = t.indexOf('?');
        if (q > 0) {
            t = t.substring(0, q);
        }
        return t;
    }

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

    private static int resolveIntHeader(ProtocolRequest request, String headerName, int fallback) {
        String raw = findHeaderIgnoreCase(request.headers, headerName);
        if (!raw.isEmpty()) {
            try {
                return Integer.parseInt(raw.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return fallback;
    }

    private static Class<?> resolveProtoClassFromHeaderOrBlueprint(
            ProtocolRequest request,
            String headerName,
            Class<?> blueprintClass,
            ClassLoader cl
    ) {
        String explicit = findHeaderIgnoreCase(request.headers, headerName).trim();
        if (!explicit.isEmpty() && cl != null) {
            Class<?> cls = AppRuntimeContext.findClassOrNull(explicit, cl);
            if (cls != null) {
                return cls;
            }
        }
        return blueprintClass;
    }

    private static byte[] resolveTemplateBytes(ProtocolRequest request, CgiBlueprint bp) {
        String hdr = findHeaderIgnoreCase(request.headers, "X-Rpc-Template-Base64").trim();
        if (!hdr.isEmpty()) {
            try {
                byte[] decoded = Base64.getDecoder().decode(hdr);
                if (decoded.length > 0 && decoded.length <= MAX_HEADER_TEMPLATE_BYTES) {
                    return decoded;
                }
            } catch (Throwable ignored) {
            }
        }
        return (bp != null && bp.templateReqBytes != null) ? bp.templateReqBytes : null;
    }

    private Class<?> resolveSceneClassForRequest(
            ProtocolRequest request,
            String uri,
            int sceneType,
            CgiBlueprint bp,
            ClassLoader cl
    ) {
        String explicitClass = findHeaderIgnoreCase(request.headers, "X-Rpc-Scene-Class");
        if (!explicitClass.isEmpty() && cl != null) {
            Class<?> cls = AppRuntimeContext.findClassOrNull(explicitClass.trim(), cl);
            if (cls != null) {
                return cls;
            }
        }
        if (bp != null && bp.sceneClass != null) {
            return bp.sceneClass;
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

    private Object instantiateScene(Class<?> sceneClass, ProtocolRequest request) throws Exception {
        Object scene = null;
        try {
            Constructor<?> noArg = sceneClass.getDeclaredConstructor();
            noArg.setAccessible(true);
            scene = noArg.newInstance();
        } catch (NoSuchMethodException ignored) {
        }
        if (scene == null) {
            Constructor<?> strCtor = sceneClass.getDeclaredConstructor(String.class);
            strCtor.setAccessible(true);
            scene = strCtor.newInstance(request.body != null ? request.body : "");
        }
        if (request.body != null && request.body.trim().startsWith("{")) {
            try {
                JSONObject json = new JSONObject(request.body.trim());
                Object reqProto = extractRequestProtoFromHolder(extractCommReqResp(scene), scene);
                applyJsonToProto(reqProto != null ? reqProto : scene, json, 0);
            } catch (Throwable ignored) {
            }
        }
        return scene;
    }

    private static Object instantiateNoArg(Class<?> cls) throws Exception {
        Constructor<?> ctor = cls.getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
    }

    private static boolean hasNoArgConstructor(Class<?> cls) {
        try {
            cls.getDeclaredConstructor();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Object defaultReturnValue(Class<?> returnType) {
        if (returnType == null || returnType == void.class || !returnType.isPrimitive()) {
            return null;
        }
        if (returnType == int.class) return 0;
        if (returnType == boolean.class) return Boolean.FALSE;
        if (returnType == long.class) return 0L;
        if (returnType == double.class) return 0.0d;
        if (returnType == float.class) return 0.0f;
        if (returnType == short.class) return (short) 0;
        if (returnType == byte.class) return (byte) 0;
        if (returnType == char.class) return '\0';
        return null;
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
