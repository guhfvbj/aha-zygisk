package com.protohub.zygisk;

import android.app.Application;
import android.content.Context;
import android.os.Build;

import com.protohub.zygisk.bridge.CompositeProtocolExecutor;
import com.protohub.zygisk.bridge.HostClientRegistry;
import com.protohub.zygisk.probe.TrafficProbePlugin;
import com.protohub.zygisk.runtime.AppRuntimeContext;
import com.protohub.zygisk.runtime.HostPlugin;
import com.protohub.zygisk.runtime.PluginRegistry;
import com.protohub.zygisk.runtime.RuntimeLogger;
import com.protohub.zygisk.sample.SampleNoopPlugin;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Process-wide coordinator for plugin registration, process routing, lifecycle dispatch,
 * and post-bootstrap {@link Application} replacement rebinding.
 */
public final class RuntimeBootstrap {

    private static final int APP_SWAP_WATCH_SWEEPS = 20;
    private static final long APP_SWAP_WATCH_INTERVAL_MS = 500L;

    private static final AtomicBoolean STARTED = new AtomicBoolean(false);
    private static final PluginRegistry REGISTRY = new PluginRegistry();
    private static final CopyOnWriteArrayList<HostPlugin> ATTACHED_PLUGINS =
            new CopyOnWriteArrayList<>();

    private static final TrafficProbePlugin TRAFFIC_PROBE_PLUGIN = new TrafficProbePlugin();
    private static volatile AppRuntimeContext activeContext;

    static {
        registerBuiltInPlugins();
    }

    private RuntimeBootstrap() {}

    private static void registerBuiltInPlugins() {
        REGISTRY.register(TRAFFIC_PROBE_PLUGIN);
        REGISTRY.register(new SampleNoopPlugin());
    }

    public static TrafficProbePlugin getTrafficProbePlugin() {
        return TRAFFIC_PROBE_PLUGIN;
    }

    public static HostClientRegistry getClientRegistry() {
        return TRAFFIC_PROBE_PLUGIN.getClientRegistry();
    }

    public static CompositeProtocolExecutor getProtocolExecutor() {
        return TRAFFIC_PROBE_PLUGIN.getProtocolExecutor();
    }

    public static PluginRegistry getRegistry() {
        return REGISTRY;
    }

    public static AppRuntimeContext getActiveContext() {
        return activeContext;
    }

    public static List<HostPlugin> getAttachedPlugins() {
        return Collections.unmodifiableList(new ArrayList<>(ATTACHED_PLUGINS));
    }

    public static void start(Application app, String nativeProcessName, ClassLoader initialClassLoader) {
        if (app == null || !STARTED.compareAndSet(false, true)) {
            return;
        }

        RuntimeLogger.configure(BuildConfig.VERBOSE_LOGS);

        Context appContext = resolveAppContext(app);
        ClassLoader effectiveCl = resolveClassLoader(app, appContext, initialClassLoader);
        String processName = resolveProcessName(nativeProcessName, appContext);
        String packageName = resolvePackageName(appContext, processName);

        AppRuntimeContext context = new AppRuntimeContext(app, effectiveCl, processName, packageName);
        activeContext = context;

        RuntimeLogger.i("RuntimeBootstrap starting v" + BuildConfig.MODULE_VERSION
                + " (process=" + processName
                + ", package=" + packageName
                + ", appClass=" + app.getClass().getName() + ")");

        List<HostPlugin> matched = REGISTRY.matchForProcess(processName, packageName);
        if (matched.isEmpty()) {
            RuntimeLogger.i("No HostPlugin matched process=" + processName + "; runtime idle.");
            return;
        }

        for (HostPlugin plugin : matched) {
            try {
                plugin.onAttach(context);
                ATTACHED_PLUGINS.add(plugin);
            } catch (Throwable t) {
                RuntimeLogger.w("Plugin onAttach failed: " + plugin.id(), t);
            }
        }

        RuntimeLogger.i("RuntimeBootstrap ready (attachedPlugins=" + ATTACHED_PLUGINS.size() + ")");
        startApplicationSwapWatcher(app);
    }

    /**
     * Dispatches {@link HostPlugin#onApplicationReplaced(AppRuntimeContext)} when a host process
     * replaces its initial {@link Application} instance after bootstrap.
     */
    public static void handleApplicationReplaced(Application newApp) {
        if (newApp == null) {
            return;
        }
        AppRuntimeContext previous = activeContext;
        if (previous == null || previous.getApplication() == newApp) {
            return;
        }
        ClassLoader nextCl = resolveClassLoader(newApp, resolveAppContext(newApp), previous.getClassLoader());
        AppRuntimeContext updated = previous.withApplication(newApp, nextCl);
        activeContext = updated;

        RuntimeLogger.i("Application replaced: "
                + (previous.getApplication() != null ? previous.getApplication().getClass().getName() : "null")
                + " -> " + newApp.getClass().getName());

        for (HostPlugin plugin : ATTACHED_PLUGINS) {
            try {
                plugin.onApplicationReplaced(updated);
            } catch (Throwable t) {
                RuntimeLogger.w("Plugin onApplicationReplaced failed: " + plugin.id(), t);
            }
        }
    }

    /**
     * Cleanly detaches all currently attached plugins.
     */
    public static void detachAll() {
        List<HostPlugin> snapshot = new ArrayList<>(ATTACHED_PLUGINS);
        ATTACHED_PLUGINS.clear();
        for (HostPlugin plugin : snapshot) {
            try {
                plugin.onDetach();
            } catch (Throwable t) {
                RuntimeLogger.w("Plugin onDetach failed: " + plugin.id(), t);
            }
        }
    }

    /**
     * Bounded low-frequency watcher that monitors for delayed Application swaps during startup
     * and exits cleanly after {@link #APP_SWAP_WATCH_SWEEPS} sweeps so steady-state thread count
     * remains zero.
     */
    private static void startApplicationSwapWatcher(Application initialApp) {
        Thread watcher = new Thread(() -> {
            Application current = initialApp;
            for (int sweep = 0; sweep < APP_SWAP_WATCH_SWEEPS; sweep++) {
                try {
                    Thread.sleep(APP_SWAP_WATCH_INTERVAL_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (ATTACHED_PLUGINS.isEmpty()) {
                    return;
                }
                Application live = ZygiskEntry.resolveCurrentApplication();
                if (live != null && live != current
                        && (!ZygiskEntry.isStubApplication(live) || ZygiskEntry.isStubApplication(current))) {
                    current = live;
                    handleApplicationReplaced(live);
                }
            }
        }, "protohub-app-watch");
        watcher.setDaemon(true);
        watcher.start();
    }

    private static Context resolveAppContext(Application app) {
        try {
            Context ctx = app.getApplicationContext();
            return ctx != null ? ctx : app;
        } catch (Throwable ignored) {
            return app;
        }
    }

    private static ClassLoader resolveClassLoader(
            Application app,
            Context appContext,
            ClassLoader fallback
    ) {
        if (appContext != null) {
            try {
                ClassLoader cl = appContext.getClassLoader();
                if (cl != null) return cl;
            } catch (Throwable ignored) {
            }
        }
        if (app != null) {
            try {
                ClassLoader cl = app.getClassLoader();
                if (cl != null) return cl;
            } catch (Throwable ignored) {
            }
        }
        return fallback;
    }

    private static String resolveProcessName(String nativeProcessName, Context appContext) {
        if (nativeProcessName != null && !nativeProcessName.trim().isEmpty()) {
            return nativeProcessName.trim();
        }
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                String proc = Application.getProcessName();
                if (proc != null && !proc.trim().isEmpty()) {
                    return proc.trim();
                }
            } catch (Throwable ignored) {
            }
        }
        if (appContext != null) {
            try {
                String pkg = appContext.getPackageName();
                if (pkg != null && !pkg.trim().isEmpty()) {
                    return pkg.trim();
                }
            } catch (Throwable ignored) {
            }
        }
        return "";
    }

    private static String resolvePackageName(Context appContext, String processName) {
        if (appContext != null) {
            try {
                String pkg = appContext.getPackageName();
                if (pkg != null && !pkg.trim().isEmpty()) {
                    return pkg.trim();
                }
            } catch (Throwable ignored) {
            }
        }
        return AppRuntimeContext.derivePackageName(processName);
    }
}
