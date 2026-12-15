package com.aha.zygisk.probe.rpc;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pure-Java bounded reflective POJO / Protobuf serializer producing clean JSON structures.
 *
 * <p>Protects against circular references ({@link IdentityHashMap} ancestor tracking), enforces
 * depth, node, and total character ceilings, prefers semantic {@code toJSON()} methods on WeChat
 * Protobuf POJOs (with bounded normalization and re-entrancy guards), unwraps common Protobuf
 * {@code ByteString} / WeChat {@code com.tencent.mm.protobuf.b} wrappers, and represents
 * {@code byte[]} values as readable UTF-8 text when printable or {@code "base64:<...>"} for
 * binary payloads.
 */
public final class ReflectiveObjectSerializer {

    public static final int DEFAULT_MAX_DEPTH = 6;
    public static final int DEFAULT_MAX_NODES = 512;
    public static final int DEFAULT_MAX_COLLECTION_ITEMS = 64;
    public static final int DEFAULT_MAX_STRING_LEN = 4096;
    public static final int DEFAULT_MAX_BYTES = 16 * 1024;

    public static final int RPC_MAX_DEPTH = 10;
    public static final int RPC_MAX_NODES = 2048;
    public static final int RPC_MAX_COLLECTION_ITEMS = 128;
    public static final int RPC_MAX_STRING_LEN = 128 * 1024;
    public static final int RPC_MAX_BYTES = 128 * 1024;
    public static final int RPC_MAX_TOTAL_CHARS = 128 * 1024;

    private static final int MAX_TO_JSON_CACHE_SIZE = 2048;
    private static final Object NO_TO_JSON = new Object();
    private static final ConcurrentHashMap<Class<?>, Object> TO_JSON_METHOD_CACHE =
            new ConcurrentHashMap<>();
    private static final ThreadLocal<IdentityHashMap<Object, Boolean>> ACTIVE_TO_JSON =
            ThreadLocal.withInitial(IdentityHashMap::new);

    private static final class Options {
        final int maxDepth;
        final int maxNodes;
        final int maxCollectionItems;
        final int maxStringLen;
        final int maxBytes;
        final int maxTotalChars;
        final boolean preferSemanticToJson;

        Options(
                int maxDepth,
                int maxNodes,
                int maxCollectionItems,
                int maxStringLen,
                int maxBytes,
                int maxTotalChars,
                boolean preferSemanticToJson
        ) {
            this.maxDepth = maxDepth;
            this.maxNodes = maxNodes;
            this.maxCollectionItems = maxCollectionItems;
            this.maxStringLen = maxStringLen;
            this.maxBytes = maxBytes;
            this.maxTotalChars = maxTotalChars;
            this.preferSemanticToJson = preferSemanticToJson;
        }
    }

    private static final class Counter {
        int nodes = 0;
        int approxChars = 0;
        final int maxNodes;

        Counter(int maxNodes) {
            this.maxNodes = maxNodes;
        }

        boolean consume() {
            nodes++;
            return nodes <= maxNodes;
        }
    }

    private ReflectiveObjectSerializer() {}

    public static String toJsonString(Object obj) {
        return toJsonString(obj, DEFAULT_MAX_DEPTH);
    }

    public static String toJsonString(Object obj, int maxDepth) {
        int depthCap = maxDepth > 0 ? maxDepth : DEFAULT_MAX_DEPTH;
        Options opts = new Options(
                depthCap,
                DEFAULT_MAX_NODES,
                DEFAULT_MAX_COLLECTION_ITEMS,
                DEFAULT_MAX_STRING_LEN,
                DEFAULT_MAX_BYTES,
                0,
                true
        );
        return serializeToString(obj, opts);
    }

    public static Object toJsonValue(Object obj, int maxDepth) {
        int depthCap = maxDepth > 0 ? maxDepth : DEFAULT_MAX_DEPTH;
        Options opts = new Options(
                depthCap,
                DEFAULT_MAX_NODES,
                DEFAULT_MAX_COLLECTION_ITEMS,
                DEFAULT_MAX_STRING_LEN,
                DEFAULT_MAX_BYTES,
                0,
                true
        );
        return serializeToValue(obj, opts);
    }

    /**
     * RPC-oriented serializer preferring semantic {@code toJSON()} output with deeper nesting
     * ({@value #RPC_MAX_DEPTH}), higher node cap ({@value #RPC_MAX_NODES}), and large string
     * preservation up to 128 KiB so nested JSON strings (such as {@code mmwebsearch.Json}) are
     * never truncated at 4096 bytes.
     */
    public static String toRpcJsonString(Object obj) {
        return toRpcJsonString(obj, RPC_MAX_DEPTH);
    }

    public static String toRpcJsonString(Object obj, int maxDepth) {
        int depthCap = maxDepth > 0 ? maxDepth : RPC_MAX_DEPTH;
        Options opts = new Options(
                depthCap,
                RPC_MAX_NODES,
                RPC_MAX_COLLECTION_ITEMS,
                RPC_MAX_STRING_LEN,
                RPC_MAX_BYTES,
                RPC_MAX_TOTAL_CHARS,
                true
        );
        return serializeToString(obj, opts);
    }

    public static Object toRpcJsonValue(Object obj) {
        return toRpcJsonValue(obj, RPC_MAX_DEPTH);
    }

    public static Object toRpcJsonValue(Object obj, int maxDepth) {
        int depthCap = maxDepth > 0 ? maxDepth : RPC_MAX_DEPTH;
        Options opts = new Options(
                depthCap,
                RPC_MAX_NODES,
                RPC_MAX_COLLECTION_ITEMS,
                RPC_MAX_STRING_LEN,
                RPC_MAX_BYTES,
                RPC_MAX_TOTAL_CHARS,
                true
        );
        return serializeToValue(obj, opts);
    }

    private static String serializeToString(Object obj, Options opts) {
        if (obj == null) {
            return "{}";
        }
        try {
            Object val = serializeToValue(obj, opts);
            if (val == null || val == JSONObject.NULL) {
                return "{}";
            }
            if (val instanceof JSONObject || val instanceof JSONArray) {
                return val.toString();
            }
            JSONObject wrapper = new JSONObject();
            wrapper.put("value", val);
            return wrapper.toString();
        } catch (Throwable ignored) {
            return "{}";
        }
    }

    private static Object serializeToValue(Object obj, Options opts) {
        IdentityHashMap<Object, Boolean> ancestors = new IdentityHashMap<>();
        Counter counter = new Counter(opts.maxNodes);
        return serialize(obj, 0, opts, ancestors, counter);
    }

    private static Object serialize(
            Object obj,
            int depth,
            Options opts,
            IdentityHashMap<Object, Boolean> ancestors,
            Counter counter
    ) {
        if (obj == null || obj == JSONObject.NULL) {
            return JSONObject.NULL;
        }
        if (obj instanceof Boolean) {
            return obj;
        }
        if (obj instanceof Number) {
            if (obj instanceof Double) {
                double d = (Double) obj;
                return (Double.isNaN(d) || Double.isInfinite(d)) ? String.valueOf(d) : obj;
            }
            if (obj instanceof Float) {
                float f = (Float) obj;
                return (Float.isNaN(f) || Float.isInfinite(f)) ? String.valueOf(f) : obj;
            }
            return obj;
        }
        if (obj instanceof Character) {
            return String.valueOf(obj);
        }
        if (obj instanceof CharSequence) {
            return boundString(obj.toString(), opts, counter);
        }
        if (obj instanceof Enum<?>) {
            return ((Enum<?>) obj).name();
        }
        if (obj instanceof byte[]) {
            return encodeBytes((byte[]) obj, opts, counter);
        }
        if (obj instanceof ByteBuffer) {
            return encodeByteBuffer((ByteBuffer) obj, opts, counter);
        }
        if (obj instanceof Class<?>) {
            return ((Class<?>) obj).getName();
        }

        Class<?> cls = obj.getClass();
        if (isSkippedFrameworkObject(cls)) {
            return "<" + cls.getSimpleName() + ">";
        }

        // Unwrap common Protobuf ByteString / WeChat protobuf.b byte wrappers directly
        byte[] unwrappedBytes = tryUnwrapByteString(obj, cls);
        if (unwrappedBytes != null) {
            return encodeBytes(unwrappedBytes, opts, counter);
        }

        if (depth >= opts.maxDepth) {
            return "<max-depth:" + cls.getSimpleName() + ">";
        }
        if (!counter.consume()) {
            return "<max-nodes>";
        }
        if (ancestors.containsKey(obj)) {
            return "<circular:" + cls.getSimpleName() + ">";
        }

        ancestors.put(obj, Boolean.TRUE);
        try {
            if (obj instanceof JSONObject) {
                return normalizeJsonObject((JSONObject) obj, depth, opts, ancestors, counter);
            }
            if (obj instanceof JSONArray) {
                return normalizeJsonArray((JSONArray) obj, depth, opts, ancestors, counter);
            }
            if (cls.isArray()) {
                return serializeArray(obj, depth, opts, ancestors, counter);
            }
            if (obj instanceof Map<?, ?>) {
                return serializeMap((Map<?, ?>) obj, depth, opts, ancestors, counter);
            }
            if (obj instanceof Collection<?>) {
                return serializeCollection((Collection<?>) obj, depth, opts, ancestors, counter);
            }
            if (opts.preferSemanticToJson) {
                Object semantic = tryInvokeSemanticToJson(obj, cls);
                if (semantic instanceof JSONObject) {
                    JSONObject norm = normalizeJsonObject((JSONObject) semantic, depth, opts, ancestors, counter);
                    if (norm.length() > 0) {
                        return norm;
                    }
                } else if (semantic instanceof JSONArray) {
                    JSONArray norm = normalizeJsonArray((JSONArray) semantic, depth, opts, ancestors, counter);
                    if (norm.length() > 0) {
                        return norm;
                    }
                }
            }
            return serializePojo(obj, cls, depth, opts, ancestors, counter);
        } finally {
            ancestors.remove(obj);
        }
    }

    private static JSONObject normalizeJsonObject(
            JSONObject src,
            int depth,
            Options opts,
            IdentityHashMap<Object, Boolean> ancestors,
            Counter counter
    ) {
        JSONObject out = new JSONObject();
        if (src == null || src.length() == 0) {
            return out;
        }
        boolean addedSelf = !ancestors.containsKey(src);
        if (addedSelf) {
            ancestors.put(src, Boolean.TRUE);
        }
        try {
            Iterator<String> keys = src.keys();
            while (keys != null && keys.hasNext()) {
                String key = keys.next();
                if (key == null || key.isEmpty() || isIgnoredProtobufField(key)) {
                    continue;
                }
                Object rawVal = src.opt(key);
                if (rawVal == null) {
                    continue;
                }
                if (rawVal == JSONObject.NULL) {
                    try {
                        out.put(key, JSONObject.NULL);
                    } catch (Throwable ignored) {
                    }
                    continue;
                }
                Object normVal = serialize(rawVal, depth + 1, opts, ancestors, counter);
                try {
                    out.put(key, normVal);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (addedSelf) {
                ancestors.remove(src);
            }
        }
        return out;
    }

    private static JSONArray normalizeJsonArray(
            JSONArray src,
            int depth,
            Options opts,
            IdentityHashMap<Object, Boolean> ancestors,
            Counter counter
    ) {
        JSONArray out = new JSONArray();
        if (src == null || src.length() == 0) {
            return out;
        }
        boolean addedSelf = !ancestors.containsKey(src);
        if (addedSelf) {
            ancestors.put(src, Boolean.TRUE);
        }
        try {
            int limit = Math.min(src.length(), opts.maxCollectionItems);
            for (int i = 0; i < limit; i++) {
                Object elem = src.opt(i);
                out.put(serialize(elem, depth + 1, opts, ancestors, counter));
            }
        } catch (Throwable ignored) {
        } finally {
            if (addedSelf) {
                ancestors.remove(src);
            }
        }
        return out;
    }

    private static Object tryInvokeSemanticToJson(Object obj, Class<?> cls) {
        if (obj == null || cls == null || isSkippedDeclaringClass(cls.getName())) {
            return null;
        }
        Method m = findPublicNoArgToJsonMethod(cls);
        if (m == null) {
            return null;
        }
        IdentityHashMap<Object, Boolean> active = ACTIVE_TO_JSON.get();
        if (active.containsKey(obj)) {
            return null;
        }
        active.put(obj, Boolean.TRUE);
        try {
            Object res = m.invoke(obj);
            if (res instanceof JSONObject) {
                return ((JSONObject) res).length() > 0 ? res : null;
            }
            if (res instanceof JSONArray) {
                return ((JSONArray) res).length() > 0 ? res : null;
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            active.remove(obj);
        }
    }

    private static Method findPublicNoArgToJsonMethod(Class<?> cls) {
        Object cached = TO_JSON_METHOD_CACHE.get(cls);
        if (cached != null) {
            return cached == NO_TO_JSON ? null : (Method) cached;
        }
        Method found = null;
        try {
            Method candidate = cls.getMethod("toJSON");
            int mods = candidate.getModifiers();
            if (!Modifier.isStatic(mods)
                    && Modifier.isPublic(mods)
                    && candidate.getParameterTypes().length == 0
                    && candidate.getReturnType() != void.class) {
                candidate.setAccessible(true);
                found = candidate;
            }
        } catch (Throwable ignored) {
        }
        if (TO_JSON_METHOD_CACHE.size() < MAX_TO_JSON_CACHE_SIZE) {
            TO_JSON_METHOD_CACHE.put(cls, found != null ? found : NO_TO_JSON);
        }
        return found;
    }

    private static JSONArray serializeArray(
            Object arrayObj,
            int depth,
            Options opts,
            IdentityHashMap<Object, Boolean> ancestors,
            Counter counter
    ) {
        JSONArray arr = new JSONArray();
        int len = Array.getLength(arrayObj);
        int limit = Math.min(len, opts.maxCollectionItems);
        for (int i = 0; i < limit; i++) {
            arr.put(serialize(Array.get(arrayObj, i), depth + 1, opts, ancestors, counter));
        }
        return arr;
    }

    private static JSONArray serializeCollection(
            Collection<?> col,
            int depth,
            Options opts,
            IdentityHashMap<Object, Boolean> ancestors,
            Counter counter
    ) {
        JSONArray arr = new JSONArray();
        int count = 0;
        try {
            for (Object item : col) {
                if (count >= opts.maxCollectionItems) {
                    break;
                }
                arr.put(serialize(item, depth + 1, opts, ancestors, counter));
                count++;
            }
        } catch (Throwable ignored) {
        }
        return arr;
    }

    private static JSONObject serializeMap(
            Map<?, ?> map,
            int depth,
            Options opts,
            IdentityHashMap<Object, Boolean> ancestors,
            Counter counter
    ) {
        JSONObject out = new JSONObject();
        int count = 0;
        try {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (count >= opts.maxCollectionItems) {
                    break;
                }
                if (entry.getKey() == null) {
                    continue;
                }
                String k = String.valueOf(entry.getKey());
                out.put(k, serialize(entry.getValue(), depth + 1, opts, ancestors, counter));
                count++;
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static JSONObject serializePojo(
            Object obj,
            Class<?> cls,
            int depth,
            Options opts,
            IdentityHashMap<Object, Boolean> ancestors,
            Counter counter
    ) {
        JSONObject out = new JSONObject();
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            if (isSkippedDeclaringClass(c.getName())) {
                break;
            }
            Field[] fields;
            try {
                fields = c.getDeclaredFields();
            } catch (Throwable ignored) {
                continue;
            }
            for (Field f : fields) {
                int mods = f.getModifiers();
                if (Modifier.isStatic(mods) || f.isSynthetic()) {
                    continue;
                }
                String name = f.getName();
                if (name.startsWith("this$") || isIgnoredProtobufField(name) || out.has(name)) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object val = f.get(obj);
                    if (val == null) {
                        continue;
                    }
                    out.put(name, serialize(val, depth + 1, opts, ancestors, counter));
                } catch (Throwable ignored) {
                }
            }
        }
        return out;
    }

    private static byte[] tryUnwrapByteString(Object obj, Class<?> cls) {
        String name = cls.getName();
        boolean looksLikeByteWrapper = "com.tencent.mm.protobuf.b".equals(name)
                || name.endsWith(".ByteString")
                || name.contains("ByteString$");
        if (!looksLikeByteWrapper) {
            return null;
        }
        try {
            Method toBytes = cls.getMethod("toByteArray");
            Object res = toBytes.invoke(obj);
            if (res instanceof byte[]) {
                return (byte[]) res;
            }
        } catch (Throwable ignored) {
        }
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                for (Field f : c.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers()) && f.getType() == byte[].class) {
                        f.setAccessible(true);
                        Object v = f.get(obj);
                        if (v instanceof byte[]) {
                            return (byte[]) v;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static String encodeByteBuffer(ByteBuffer buf, Options opts, Counter counter) {
        try {
            ByteBuffer dup = buf.duplicate();
            int len = Math.min(dup.remaining(), opts.maxBytes);
            if (len <= 0) {
                return "";
            }
            byte[] arr = new byte[len];
            dup.get(arr);
            return encodeBytes(arr, opts, counter);
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static String encodeBytes(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return "";
        }
        int cap = Math.min(raw.length, DEFAULT_MAX_BYTES);
        byte[] slice = (cap == raw.length) ? raw : Arrays.copyOf(raw, cap);
        if (isPrintableUtf8(slice)) {
            return truncateString(new String(slice, StandardCharsets.UTF_8), DEFAULT_MAX_STRING_LEN);
        }
        return "base64:" + Base64.getEncoder().encodeToString(slice);
    }

    private static String encodeBytes(byte[] raw, Options opts, Counter counter) {
        if (raw == null || raw.length == 0) {
            return "";
        }
        int cap = Math.min(raw.length, opts.maxBytes);
        byte[] slice = (cap == raw.length) ? raw : Arrays.copyOf(raw, cap);
        if (isPrintableUtf8(slice)) {
            return boundString(new String(slice, StandardCharsets.UTF_8), opts, counter);
        }
        String b64 = "base64:" + Base64.getEncoder().encodeToString(slice);
        return boundString(b64, opts, counter);
    }

    private static boolean isPrintableUtf8(byte[] data) {
        if (data.length == 0) {
            return true;
        }
        for (byte b : data) {
            int ub = b & 0xFF;
            if (ub == 0x00 || (ub < 0x20 && ub != '\t' && ub != '\r' && ub != '\n') || ub == 0x7F) {
                return false;
            }
        }
        String decoded = new String(data, StandardCharsets.UTF_8);
        if (decoded.indexOf('\uFFFD') >= 0) {
            return false;
        }
        return Arrays.equals(decoded.getBytes(StandardCharsets.UTF_8), data);
    }

    private static String boundString(String s, Options opts, Counter counter) {
        String clipped = truncateString(s, opts.maxStringLen);
        if (opts.maxTotalChars > 0 && counter != null) {
            int remaining = opts.maxTotalChars - counter.approxChars;
            if (remaining <= 0) {
                return "<truncated>";
            }
            if (clipped.length() > remaining) {
                clipped = remaining >= 16 ? clipped.substring(0, remaining) : "<truncated>";
            }
            counter.approxChars += clipped.length();
        }
        return clipped;
    }

    private static String truncateString(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    static boolean isIgnoredProtobufField(String name) {
        return "__initialProtobufBytes".equals(name)
                || "__includeUnKnownField".equals(name)
                || "__includeUnknownField".equals(name);
    }

    private static boolean isSkippedFrameworkObject(Class<?> cls) {
        String name = cls.getName();
        return name.startsWith("android.content.")
                || name.startsWith("android.app.")
                || name.startsWith("android.view.")
                || name.startsWith("android.os.Looper")
                || name.startsWith("android.os.Handler")
                || name.startsWith("java.lang.ClassLoader")
                || name.startsWith("java.lang.Thread")
                || name.startsWith("java.io.")
                || name.startsWith("java.net.Socket");
    }

    private static boolean isSkippedDeclaringClass(String name) {
        return "java.lang.Object".equals(name)
                || name.startsWith("android.")
                || name.startsWith("java.lang.");
    }
}
