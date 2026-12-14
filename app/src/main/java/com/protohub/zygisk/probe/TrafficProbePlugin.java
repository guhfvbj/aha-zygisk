package com.protohub.zygisk.probe;

import android.app.Activity;
import android.app.Application;

import com.protohub.zygisk.bridge.CompositeProtocolExecutor;
import com.protohub.zygisk.bridge.HostClientRegistry;
import com.protohub.zygisk.capture.CapturePipeline;
import com.protohub.zygisk.capture.CaptureRecordProcessor;
import com.protohub.zygisk.capture.CaptureSink;
import com.protohub.zygisk.capture.PageContextTracker;
import com.protohub.zygisk.capture.PreciseRedundancySampler;
import com.protohub.zygisk.capture.RotatingNdjsonWriter;
import com.protohub.zygisk.capture.TrafficNoiseFilter;
import com.protohub.zygisk.runtime.AppRuntimeContext;
import com.protohub.zygisk.runtime.HostPlugin;
import com.protohub.zygisk.runtime.ObjectGraphScanner;
import com.protohub.zygisk.runtime.PluginRegistry;
import com.protohub.zygisk.runtime.RuntimeLogger;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Unified {@link HostPlugin} coordinating multi-stack zero-ART-hook traffic probing,
 * precise-redundancy NDJSON capture, foreground page tracking, weak-reference client
 * registration, and lightweight protocol execution.
 *
 * <p>Performs one immediate bounded scan upon attach plus a strictly finite low-frequency
 * deferred rescan schedule to catch lazily constructed host network clients (from Application,
 * live foreground Activities, and bounded host-package static singletons), then exits the
 * rescan thread completely so steady-state polling overhead is zero.
 */
public final class TrafficProbePlugin implements HostPlugin {

    public static final String PLUGIN_ID = "protohub.traffic.probe";
    private static final long[] DEFAULT_RESCAN_DELAYS_MS = {1500L, 3000L, 6000L, 10000L};
    private static final int MAX_STATIC_ROOTS_PER_SCAN = 24;

    private final Set<String> targets;
    private final HostClientRegistry clientRegistry;
    private final CompositeProtocolExecutor protocolExecutor;
    private final PageContextTracker pageTracker;
    private final OkHttpNetworkProbe okHttpProbe;
    private final RetrofitNetworkProbe retrofitProbe;
    private final MtopNetworkProbe mtopProbe;
    private final CopyOnWriteArrayList<NetworkProbe> probes = new CopyOnWriteArrayList<>();
    private final long[] rescanDelaysMs;

    private final CaptureSink injectedSink;
    private final CaptureRecordProcessor recordProcessor;
    private final AtomicBoolean detached = new AtomicBoolean(false);

    private volatile CapturePipeline pipeline;
    private volatile AppRuntimeContext currentContext;
    private volatile Thread rescanThread;

    public TrafficProbePlugin() {
        this(
                Collections.singleton(PluginRegistry.WILDCARD_ALL),
                null,
                CaptureRecordProcessor.PASSTHROUGH,
                DEFAULT_RESCAN_DELAYS_MS
        );
    }

    public TrafficProbePlugin(
            Set<String> targetProcesses,
            CaptureSink customSink,
            CaptureRecordProcessor processor,
            long[] rescanDelaysMs
    ) {
        this.targets = targetProcesses != null
                ? Collections.unmodifiableSet(targetProcesses)
                : Collections.emptySet();
        this.clientRegistry = new HostClientRegistry();
        this.protocolExecutor = new CompositeProtocolExecutor();
        this.pageTracker = new PageContextTracker();
        this.okHttpProbe = new OkHttpNetworkProbe();
        this.retrofitProbe = new RetrofitNetworkProbe(okHttpProbe);
        this.mtopProbe = new MtopNetworkProbe();
        this.injectedSink = customSink;
        this.recordProcessor = processor != null ? processor : CaptureRecordProcessor.PASSTHROUGH;
        this.rescanDelaysMs = rescanDelaysMs != null ? rescanDelaysMs.clone() : new long[0];

        ObjectGraphScanner.RootProvider runtimeRootsProvider = this::collectRuntimeDiscoveryRoots;
        this.retrofitProbe.addRootProvider(runtimeRootsProvider);
        this.okHttpProbe.addRootProvider(runtimeRootsProvider);

        // Order matters: Retrofit first so extracted OkHttp clients register before OkHttp scan.
        this.probes.add(retrofitProbe);
        this.probes.add(okHttpProbe);
        this.probes.add(mtopProbe);
    }

    /**
     * Supplies bounded additional BFS roots beyond {@code Application} instance fields:
     * live tracked foreground Activities and host-package static fields on Application/Activity
     * class hierarchies.
     */
    private List<ObjectGraphScanner.NamedRoot> collectRuntimeDiscoveryRoots(AppRuntimeContext context) {
        List<ObjectGraphScanner.NamedRoot> roots = new ArrayList<>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());

        List<Activity> activities = pageTracker.getLiveActivities();
        for (int i = 0; i < activities.size(); i++) {
            Activity act = activities.get(i);
            if (act != null && seen.add(act)) {
                roots.add(new ObjectGraphScanner.NamedRoot("activity:" + act.getClass().getSimpleName(), act));
            }
        }

        if (context == null) {
            return roots;
        }
        Application app = context.getApplication();
        String appClsName = app != null ? app.getClass().getName() : "";
        List<String> prefixes = ObjectGraphScanner.deriveHostPackagePrefixes(context.getPackageName(), appClsName);
        if (prefixes.isEmpty()) {
            return roots;
        }

        int staticAdded = 0;
        if (app != null) {
            staticAdded = collectHostStaticRoots(app.getClass(), prefixes, roots, seen, staticAdded);
        }
        for (Activity act : activities) {
            if (staticAdded >= MAX_STATIC_ROOTS_PER_SCAN) {
                break;
            }
            if (act != null) {
                staticAdded = collectHostStaticRoots(act.getClass(), prefixes, roots, seen, staticAdded);
            }
        }
        return roots;
    }

    private static int collectHostStaticRoots(
            Class<?> startClass,
            List<String> prefixes,
            List<ObjectGraphScanner.NamedRoot> out,
            Set<Object> seen,
            int currentCount
    ) {
        int count = currentCount;
        for (Class<?> c = startClass; c != null && c != Object.class && count < MAX_STATIC_ROOTS_PER_SCAN; c = c.getSuperclass()) {
            if (!matchesAnyPrefix(c.getName(), prefixes)) {
                continue;
            }
            Field[] fields;
            try {
                fields = c.getDeclaredFields();
            } catch (Throwable ignored) {
                continue;
            }
            for (Field f : fields) {
                if (count >= MAX_STATIC_ROOTS_PER_SCAN) {
                    break;
                }
                if (!Modifier.isStatic(f.getModifiers()) || f.isSynthetic() || f.getType().isPrimitive()) {
                    continue;
                }
                Class<?> ft = f.getType();
                if (ft == String.class || ft == Class.class || ft.isEnum()) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object val = f.get(null);
                    if (val != null && seen.add(val)) {
                        out.add(new ObjectGraphScanner.NamedRoot(
                                "static:" + c.getSimpleName() + "." + f.getName(), val));
                        count++;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return count;
    }

    private static boolean matchesAnyPrefix(String className, List<String> prefixes) {
        if (className == null || prefixes == null) return false;
        for (int i = 0; i < prefixes.size(); i++) {
            if (className.startsWith(prefixes.get(i))) {
                return true;
            }
        }
        return false;
    }

    public void registerProbe(NetworkProbe probe) {
        if (probe != null) {
            probes.addIfAbsent(probe);
        }
    }

    public List<NetworkProbe> getProbes() {
        return Collections.unmodifiableList(new ArrayList<>(probes));
    }

    public HostClientRegistry getClientRegistry() {
        return clientRegistry;
    }

    public CompositeProtocolExecutor getProtocolExecutor() {
        return protocolExecutor;
    }

    public PageContextTracker getPageTracker() {
        return pageTracker;
    }

    public OkHttpNetworkProbe getOkHttpProbe() {
        return okHttpProbe;
    }

    public RetrofitNetworkProbe getRetrofitProbe() {
        return retrofitProbe;
    }

    public MtopNetworkProbe getMtopProbe() {
        return mtopProbe;
    }

    public CapturePipeline getPipeline() {
        return pipeline;
    }

    @Override
    public String id() {
        return PLUGIN_ID;
    }

    @Override
    public Set<String> targetProcesses() {
        return targets;
    }

    @Override
    public void onAttach(AppRuntimeContext context) {
        if (context == null) {
            return;
        }
        detached.set(false);
        currentContext = context;
        pageTracker.attach(context.getApplication());

        CaptureSink sink = injectedSink;
        if (sink == null && context.getApplicationContext() != null) {
            sink = RotatingNdjsonWriter.createForContext(context.getApplicationContext());
        }
        String captureDirLabel = (sink instanceof RotatingNdjsonWriter)
                ? ((RotatingNdjsonWriter) sink).getOutputDir().getAbsolutePath()
                : (sink != null ? sink.getClass().getSimpleName() : "none");
        pipeline = new CapturePipeline(
                new TrafficNoiseFilter(),
                new PreciseRedundancySampler(),
                pageTracker,
                recordProcessor,
                sink
        );

        int attached = runProbesOnce(context);
        RuntimeLogger.i("TrafficProbePlugin attached (process=" + context.getProcessName()
                + ", initialProbesAttached=" + attached
                + ", retrofit=" + clientRegistry.countAlive(HostClientRegistry.ClientType.RETROFIT)
                + ", okhttp=" + clientRegistry.countAlive(HostClientRegistry.ClientType.OKHTTP)
                + ", mtop=" + clientRegistry.countAlive(HostClientRegistry.ClientType.MTOP)
                + ", liveClients=" + clientRegistry.totalAliveCount()
                + ", captureDir=" + captureDirLabel + ")");

        startBoundedRescan();
    }

    @Override
    public void onApplicationReplaced(AppRuntimeContext context) {
        if (context == null || detached.get()) {
            return;
        }
        currentContext = context;
        pageTracker.attach(context.getApplication());
        int attached = runProbesOnce(context);
        RuntimeLogger.i("TrafficProbePlugin rebound after Application swap (newlyAttached=" + attached
                + ", retrofit=" + clientRegistry.countAlive(HostClientRegistry.ClientType.RETROFIT)
                + ", okhttp=" + clientRegistry.countAlive(HostClientRegistry.ClientType.OKHTTP)
                + ", mtop=" + clientRegistry.countAlive(HostClientRegistry.ClientType.MTOP) + ")");
    }

    @Override
    public void onDetach() {
        if (!detached.compareAndSet(false, true)) {
            return;
        }
        Thread t = rescanThread;
        rescanThread = null;
        if (t != null) {
            t.interrupt();
        }
        pageTracker.detach();
        CapturePipeline activePipeline = pipeline;
        if (activePipeline != null) {
            activePipeline.flush(1000L);
            activePipeline.close();
        }
        clientRegistry.clear();
        RuntimeLogger.i("TrafficProbePlugin detached cleanly");
    }

    /**
     * Executes one bounded scan pass across all registered {@link NetworkProbe} implementations.
     */
    public int runProbesOnce(AppRuntimeContext context) {
        CapturePipeline activePipeline = pipeline;
        if (context == null || activePipeline == null) {
            return 0;
        }
        int totalNewlyAttached = 0;
        for (NetworkProbe probe : probes) {
            try {
                NetworkProbe.AttachResult res = probe.scanAndAttach(context, activePipeline, clientRegistry);
                if (res != null) {
                    totalNewlyAttached += res.newlyAttachedClients;
                }
            } catch (Throwable t) {
                RuntimeLogger.w("NetworkProbe failed: " + probe.name(), t);
            }
        }
        return totalNewlyAttached;
    }

    private void startBoundedRescan() {
        if (rescanDelaysMs.length == 0 || detached.get()) {
            return;
        }
        Thread worker = new Thread(() -> {
            for (long delayMs : rescanDelaysMs) {
                if (detached.get()) {
                    return;
                }
                if (delayMs > 0L) {
                    try {
                        Thread.sleep(delayMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (detached.get()) {
                    return;
                }
                AppRuntimeContext ctx = currentContext;
                if (ctx != null) {
                    int newlyAttached = runProbesOnce(ctx);
                    if (newlyAttached > 0) {
                        RuntimeLogger.i("TrafficProbePlugin deferred rescan attached "
                                + newlyAttached + " client(s) (retrofit="
                                + clientRegistry.countAlive(HostClientRegistry.ClientType.RETROFIT)
                                + ", okhttp=" + clientRegistry.countAlive(HostClientRegistry.ClientType.OKHTTP)
                                + ", mtop=" + clientRegistry.countAlive(HostClientRegistry.ClientType.MTOP) + ")");
                    }
                }
            }
            AppRuntimeContext finalCtx = currentContext;
            if (!detached.get() && finalCtx != null && clientRegistry.totalAliveCount() == 0) {
                RuntimeLogger.i("TrafficProbePlugin deferred rescans completed with 0 live clients (process="
                        + finalCtx.getProcessName() + ")");
            }
        }, "protohub-probe-rescan");
        worker.setDaemon(true);
        rescanThread = worker;
        worker.start();
    }
}
