package com.protohub.zygisk;

import android.app.Application;
import android.util.Log;

import com.protohub.zygisk.runtime.RuntimeLogger;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Standalone Zygisk Java runtime entry point (zero ART hooking, zero external framework dependency).
 *
 * <p>Invoked from native {@code zygisk_entry.cpp} during {@code postAppSpecialize} via
 * {@code dalvik.system.InMemoryDexClassLoader}:
 * <ul>
 *   <li>Retains a strong reference to the backing DEX {@link ByteBuffer} for the lifetime of the
 *       loaded {@link ClassLoader};</li>
 *   <li>Caches the JNI-resolved {@code ActivityThread.currentApplication()} {@link Method} handle;</li>
 *   <li>Starts a bounded daemon waiter thread until the host {@link Application} is initialized
 *       (with a grace window for multi-stage wrapper/stub Application loaders), then hands off to
 *       {@link RuntimeBootstrap}.</li>
 * </ul>
 */
public final class ZygiskEntry {

    private static final AtomicBoolean LOADED = new AtomicBoolean(false);
    private static final int APP_WAIT_MAX_ROUNDS = 200; // 200 * 150ms = 30s
    private static final int STUB_APP_GRACE_ROUNDS = 30; // ~4.5s grace window for wrapper Application swaps
    private static final long APP_WAIT_INTERVAL_MS = 150L;

    @SuppressWarnings("unused")
    private static volatile ByteBuffer keepAliveDexBuffer;
    private static volatile String loadedProcessName = "";
    private static volatile Method jniCurrentAppMethod;

    private ZygiskEntry() {}

    /**
     * Entry method invoked via JNI from {@code app/src/main/cpp/zygisk_entry.cpp}.
     *
     * <p>JNI signature:
     * {@code (Ljava/nio/ByteBuffer;Ljava/lang/String;Ljava/lang/reflect/Method;)V}
     */
    public static void onZygiskLoad(
            ByteBuffer dexBuffer,
            String processName,
            Method currentAppMethod
    ) {
        if (!LOADED.compareAndSet(false, true)) {
            return;
        }
        keepAliveDexBuffer = dexBuffer;
        loadedProcessName = processName != null ? processName : "";
        jniCurrentAppMethod = currentAppMethod;

        try {
            RuntimeLogger.configure(BuildConfig.VERBOSE_LOGS);
            RuntimeLogger.i("ProtoHub Zygisk DEX loaded v" + BuildConfig.MODULE_VERSION
                    + " (process=" + loadedProcessName
                    + ", zero-ART-hook, preResolvedAppMethod=" + (currentAppMethod != null) + ")");
        } catch (Throwable t) {
            try {
                Log.w(RuntimeLogger.DEFAULT_TAG, "ZygiskEntry logger init error", t);
            } catch (Throwable ignored) {
            }
        }

        startApplicationWaiter();
    }

    public static String getLoadedProcessName() {
        return loadedProcessName;
    }

    /**
     * Resolves the active {@link Application} instance for the current process, preferring the
     * JNI-reflected {@code ActivityThread.currentApplication()} handle passed during load.
     */
    public static Application resolveCurrentApplication() {
        Method m = jniCurrentAppMethod;
        if (m != null) {
            try {
                Object app = m.invoke(null);
                if (app instanceof Application) {
                    return (Application) app;
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            if (app instanceof Application) {
                return (Application) app;
            }
        } catch (Throwable ignored) {
        }
        try {
            Class<?> ag = Class.forName("android.app.AppGlobals");
            Object app = ag.getMethod("getInitialApplication").invoke(null);
            if (app instanceof Application) {
                return (Application) app;
            }
        } catch (Throwable ignored) {
        }
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("currentActivityThread").invoke(null);
            if (thread != null) {
                Field f = at.getDeclaredField("mInitialApplication");
                f.setAccessible(true);
                Object app = f.get(thread);
                if (app instanceof Application) {
                    return (Application) app;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Identifies common multi-stage wrapper/stub {@link Application} classes that swap in the
     * real {@link Application} shortly after initial creation.
     */
    public static boolean isStubApplication(Application app) {
        if (app == null) {
            return false;
        }
        String clsName = app.getClass().getName();
        String lower = clsName.toLowerCase(Locale.US);
        return lower.contains("stubapplication")
                || lower.contains("proxyapplication")
                || lower.contains("wrapperapplication")
                || lower.contains("stubshell")
                || clsName.startsWith("com.ali.mobisecenhance.");
    }

    private static void startApplicationWaiter() {
        Thread waiter = new Thread(() -> {
            Application lastObservedApp = null;
            for (int round = 1; round <= APP_WAIT_MAX_ROUNDS; round++) {
                try {
                    Application app = resolveCurrentApplication();
                    if (app != null) {
                        lastObservedApp = app;
                        if (isStubApplication(app) && round < STUB_APP_GRACE_ROUNDS) {
                            // Allow multi-stage wrapper loaders to complete real Application swap.
                        } else {
                            RuntimeBootstrap.start(app, loadedProcessName, app.getClassLoader());
                            return;
                        }
                    }
                } catch (Throwable ignored) {
                }
                try {
                    Thread.sleep(APP_WAIT_INTERVAL_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (lastObservedApp != null) {
                RuntimeBootstrap.start(lastObservedApp, loadedProcessName, lastObservedApp.getClassLoader());
                return;
            }
            RuntimeLogger.w("Timed out waiting for Application in process=" + loadedProcessName);
        }, "protohub-app-wait");
        waiter.setDaemon(true);
        waiter.start();
    }
}
