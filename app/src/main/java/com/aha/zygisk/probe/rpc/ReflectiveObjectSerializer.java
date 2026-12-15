package com.aha.zygisk.probe.rpc;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Pure-Java bounded reflective POJO / Protobuf serializer producing clean JSON structures.
 *
 * <p>Protects against circular references ({@link IdentityHashMap} ancestor tracking), enforces
 * depth and node ceilings, unwraps common Protobuf {@code ByteString} / WeChat
 * {@code com.tencent.mm.protobuf.b} wrappers, and represents {@code byte[]} values as readable
 * UTF-8 text when printable or {@code "base64:<...>"} for binary payloads.
 */
public final class ReflectiveObjectSerializer {

    public static final int DEFAULT_MAX_DEPTH = 6;
    public static final int DEFAULT_MAX_NODES = 512;
    public static final int DEFAULT_MAX_COLLECTION_ITEMS = 64;
    public static final int DEFAULT_MAX_STRING_LEN = 4096;
    public static final int DEFAULT_MAX_BYTES = 16 * 1024;

    private static final class Counter {
        int nodes = 0;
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
        if (obj == null) {
            return "{}";
        }
        try {
            Object val = toJsonValue(obj, maxDepth);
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

    public static Object toJsonValue(Object obj, int maxDepth) {
        int depthCap = maxDepth > 0 ? maxDepth : DEFAULT_MAX_DEPTH;
        IdentityHashMap<Object, Boolean> ancestors = new IdentityHashMap<>();
        Counter counter = new Counter(DEFAULT_MAX_NODES);
        return serialize(obj, 0, depthCap, ancestors, counter);
    }

    private static Object serialize(
            Object obj,
            int depth,
            int maxDepth,
            IdentityHashMap<Object, Boolean> ancestors,
            Counter counter
    ) {
        if (obj == null) {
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
            return truncateString(obj.toString());
        }
        if (obj instanceof Enum<?>) {
            return ((Enum<?>) obj).name();
        }
        if (obj instanceof JSONObject || obj instanceof JSONArray) {
            return obj;
        }
        if (obj instanceof byte[]) {
            return encodeBytes((byte[]) obj);
        }
        if (obj instanceof ByteBuffer) {
            return encodeByteBuffer((ByteBuffer) obj);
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
            return encodeBytes(unwrappedBytes);
        }

        if (depth >= maxDepth) {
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
            if (cls.isArray()) {
                return serializeArray(obj, depth, maxDepth, ancestors, counter);
            }
            if (obj instanceof Map<?, ?>) {
                return serializeMap((Map<?, ?>) obj, depth, maxDepth, ancestors, counter);
            }
            if (obj instanceof Collection<?>) {
                return serializeCollection((Collection<?>) obj, depth, maxDepth, ancestors, counter);
            }
            return serializePojo(obj, cls, depth, maxDepth, ancestors, counter);
        } finally {
            ancestors.remove(obj);
        }
    }

    private static JSONArray serializeArray(
            Object arrayObj,
            int depth,
            int maxDepth,
            IdentityHashMap<Object, Boolean> ancestors,
            Counter counter
    ) {
        JSONArray arr = new JSONArray();
        int len = Array.getLength(arrayObj);
        int limit = Math.min(len, DEFAULT_MAX_COLLECTION_ITEMS);
        for (int i = 0; i < limit; i++) {
            arr.put(serialize(Array.get(arrayObj, i), depth + 1, maxDepth, ancestors, counter));
        }
        return arr;
    }

    private static JSONArray serializeCollection(
            Collection<?> col,
            int depth,
            int maxDepth,
            IdentityHashMap<Object, Boolean> ancestors,
            Counter counter
    ) {
        JSONArray arr = new JSONArray();
        int count = 0;
        try {
            for (Object item : col) {
                if (count >= DEFAULT_MAX_COLLECTION_ITEMS) {
                    break;
                }
                arr.put(serialize(item, depth + 1, maxDepth, ancestors, counter));
                count++;
            }
        } catch (Throwable ignored) {
        }
        return arr;
    }

    private static JSONObject serializeMap(
            Map<?, ?> map,
            int depth,
            int maxDepth,
            IdentityHashMap<Object, Boolean> ancestors,
            Counter counter
    ) {
        JSONObject out = new JSONObject();
        int count = 0;
        try {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (count >= DEFAULT_MAX_COLLECTION_ITEMS) {
                    break;
                }
                if (entry.getKey() == null) {
                    continue;
                }
                String k = String.valueOf(entry.getKey());
                out.put(k, serialize(entry.getValue(), depth + 1, maxDepth, ancestors, counter));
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
            int maxDepth,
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
                if (name.startsWith("this$") || out.has(name)) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object val = f.get(obj);
                    if (val == null) {
                        continue;
                    }
                    out.put(name, serialize(val, depth + 1, maxDepth, ancestors, counter));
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
            java.lang.reflect.Method toBytes = cls.getMethod("toByteArray");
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

    private static String encodeByteBuffer(ByteBuffer buf) {
        try {
            ByteBuffer dup = buf.duplicate();
            int len = Math.min(dup.remaining(), DEFAULT_MAX_BYTES);
            if (len <= 0) {
                return "";
            }
            byte[] arr = new byte[len];
            dup.get(arr);
            return encodeBytes(arr);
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
            return truncateString(new String(slice, StandardCharsets.UTF_8));
        }
        return "base64:" + Base64.getEncoder().encodeToString(slice);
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

    private static String truncateString(String s) {
        if (s == null) return "";
        return s.length() <= DEFAULT_MAX_STRING_LEN ? s : s.substring(0, DEFAULT_MAX_STRING_LEN);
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
