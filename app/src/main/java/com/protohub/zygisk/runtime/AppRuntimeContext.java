package com.protohub.zygisk.runtime;

import android.app.Application;
import android.content.Context;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Immutable snapshot of host process runtime state passed to {@link HostPlugin} instances.
 *
 * <p>Encapsulates the host {@link Application}, {@link ClassLoader}, process/package names,
 * and lightweight cached reflection helpers to avoid repeated superclass chain traversal.
 */
public final class AppRuntimeContext {

    private static final Object NULL_SENTINEL = new Object();
    private static final ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, Object>> FIELD_CACHE =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, Object>> METHOD_CACHE =
            new ConcurrentHashMap<>();

    private final Application application;
    private final Context applicationContext;
    private final ClassLoader classLoader;
    private final String processName;
    private final String packageName;
    private final long attachedAtMs;

    public AppRuntimeContext(
            Application application,
            ClassLoader classLoader,
            String processName,
            String packageName
    ) {
        this(application, resolveAppContext(application), classLoader, processName, packageName, System.currentTimeMillis());
    }

    private AppRuntimeContext(
            Application application,
            Context applicationContext,
            ClassLoader classLoader,
            String processName,
            String packageName,
            long attachedAtMs
    ) {
        this.application = application;
        this.applicationContext = applicationContext;
        this.classLoader = classLoader;
        this.processName = processName != null ? processName : "";
        this.packageName = packageName != null ? packageName : derivePackageName(this.processName);
        this.attachedAtMs = attachedAtMs;
    }

    private static Context resolveAppContext(Application app) {
        if (app == null) {
            return null;
        }
        try {
            Context ctx = app.getApplicationContext();
            return ctx != null ? ctx : app;
        } catch (Throwable ignored) {
            return app;
        }
    }

    public static String derivePackageName(String processName) {
        if (processName == null || processName.isEmpty()) {
            return "";
        }
        int colon = processName.indexOf(':');
        return colon > 0 ? processName.substring(0, colon) : processName;
    }

    public Application getApplication() {
        return application;
    }

    public Context getApplicationContext() {
        return applicationContext;
    }

    public ClassLoader getClassLoader() {
        return classLoader;
    }

    public String getProcessName() {
        return processName;
    }

    public String getPackageName() {
        return packageName;
    }

    public long getAttachedAtMs() {
        return attachedAtMs;
    }

    public boolean isMainProcess() {
        return !processName.isEmpty() && processName.equals(packageName);
    }

    public AppRuntimeContext withApplication(Application newApp, ClassLoader newClassLoader) {
        Context nextCtx = resolveAppContext(newApp);
        ClassLoader effectiveCl = newClassLoader;
        if (effectiveCl == null && nextCtx != null) {
            try {
                effectiveCl = nextCtx.getClassLoader();
            } catch (Throwable ignored) {
            }
        }
        if (effectiveCl == null && newApp != null) {
            try {
                effectiveCl = newApp.getClassLoader();
            } catch (Throwable ignored) {
            }
        }
        if (effectiveCl == null) {
            effectiveCl = this.classLoader;
        }
        String nextPkg = this.packageName;
        if ((nextPkg == null || nextPkg.isEmpty()) && nextCtx != null) {
            try {
                String p = nextCtx.getPackageName();
                if (p != null && !p.isEmpty()) {
                    nextPkg = p;
                }
            } catch (Throwable ignored) {
            }
        }
        return new AppRuntimeContext(newApp, nextCtx, effectiveCl, this.processName, nextPkg, System.currentTimeMillis());
    }

    // ---- Lightweight cached reflection helpers ----

    public Class<?> findClassOrNull(String binaryName) {
        return findClassOrNull(binaryName, this.classLoader);
    }

    public static Class<?> findClassOrNull(String binaryName, ClassLoader cl) {
        if (binaryName == null || binaryName.isEmpty() || cl == null) {
            return null;
        }
        try {
            return Class.forName(binaryName, false, cl);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static Field findFieldOrNull(Class<?> cls, String fieldName) {
        if (cls == null || fieldName == null || fieldName.isEmpty()) {
            return null;
        }
        ConcurrentHashMap<String, Object> perClass =
                FIELD_CACHE.computeIfAbsent(cls, k -> new ConcurrentHashMap<>());
        Object cached = perClass.get(fieldName);
        if (cached != null) {
            return cached == NULL_SENTINEL ? null : (Field) cached;
        }
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true);
                perClass.put(fieldName, f);
                return f;
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable ignored) {
                break;
            }
        }
        perClass.put(fieldName, NULL_SENTINEL);
        return null;
    }

    public static Field findStaticFieldOrNull(Class<?> cls, String fieldName) {
        Field f = findFieldOrNull(cls, fieldName);
        return (f != null && Modifier.isStatic(f.getModifiers())) ? f : null;
    }

    public static Object getFieldValue(Object target, String fieldName) {
        if (target == null || fieldName == null) {
            return null;
        }
        Field f = findFieldOrNull(target.getClass(), fieldName);
        if (f == null) {
            return null;
        }
        try {
            return f.get(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean setFieldValue(Object target, String fieldName, Object value) {
        if (target == null || fieldName == null) {
            return false;
        }
        Field f = findFieldOrNull(target.getClass(), fieldName);
        if (f == null) {
            return false;
        }
        try {
            f.set(target, value);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static Method findMethodOrNull(Class<?> cls, String name, Class<?>... paramTypes) {
        if (cls == null || name == null || name.isEmpty()) {
            return null;
        }
        String key = buildMethodKey(name, paramTypes);
        ConcurrentHashMap<String, Object> perClass =
                METHOD_CACHE.computeIfAbsent(cls, k -> new ConcurrentHashMap<>());
        Object cached = perClass.get(key);
        if (cached != null) {
            return cached == NULL_SENTINEL ? null : (Method) cached;
        }
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, paramTypes);
                m.setAccessible(true);
                perClass.put(key, m);
                return m;
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable ignored) {
                break;
            }
        }
        perClass.put(key, NULL_SENTINEL);
        return null;
    }

    public static Object invokeNoArg(Object target, String methodName) {
        if (target == null || methodName == null) {
            return null;
        }
        Method m = findMethodOrNull(target.getClass(), methodName);
        if (m == null) {
            return null;
        }
        try {
            return m.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static Object invokeOneArg(Object target, String methodName, Class<?> paramType, Object arg) {
        if (target == null || methodName == null) {
            return null;
        }
        Method m = findMethodOrNull(target.getClass(), methodName, paramType);
        if (m == null) {
            return null;
        }
        try {
            return m.invoke(target, arg);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean matchesHierarchy(Class<?> cls, String expectedTypeName) {
        if (cls == null || expectedTypeName == null || expectedTypeName.isEmpty()) {
            return false;
        }
        for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            if (expectedTypeName.equals(cur.getName())) {
                return true;
            }
            for (Class<?> iface : cur.getInterfaces()) {
                if (matchesInterfaceHierarchy(iface, expectedTypeName, 0)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean matchesInterfaceHierarchy(Class<?> iface, String expectedTypeName, int depth) {
        if (iface == null || depth > 16) {
            return false;
        }
        if (expectedTypeName.equals(iface.getName())) {
            return true;
        }
        for (Class<?> parent : iface.getInterfaces()) {
            if (matchesInterfaceHierarchy(parent, expectedTypeName, depth + 1)) {
                return true;
            }
        }
        return false;
    }

    private static String buildMethodKey(String name, Class<?>[] paramTypes) {
        if (paramTypes == null || paramTypes.length == 0) {
            return name + "()";
        }
        StringBuilder sb = new StringBuilder(name.length() + paramTypes.length * 24 + 2);
        sb.append(name).append('(');
        for (int i = 0; i < paramTypes.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(paramTypes[i] != null ? paramTypes[i].getName() : "null");
        }
        sb.append(')');
        return sb.toString();
    }
}
