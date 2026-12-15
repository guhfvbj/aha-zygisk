package com.aha.zygisk.probe;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;

import com.aha.zygisk.ZygiskEntry;
import com.aha.zygisk.bridge.CompositeProtocolExecutor;
import com.aha.zygisk.bridge.HostBridgeServer;
import com.aha.zygisk.bridge.HostClientRegistry;
import com.aha.zygisk.bridge.RpcProtocolExecutor;
import com.aha.zygisk.probe.rpc.RpcQueueAdapter;
import com.aha.zygisk.probe.rpc.WeChatNetSceneAdapter;
import com.aha.zygisk.capture.AuthSnapshotVault;
import com.aha.zygisk.capture.CapturePipeline;
import com.aha.zygisk.capture.CapturePolicyRegistry;
import com.aha.zygisk.capture.CaptureRecordProcessor;
import com.aha.zygisk.capture.CaptureSink;
import com.aha.zygisk.capture.CapturedEndpointIndex;
import com.aha.zygisk.capture.PageContextTracker;
import com.aha.zygisk.capture.PreciseRedundancySampler;
import com.aha.zygisk.capture.RotatingNdjsonWriter;
import com.aha.zygisk.capture.SettledEndpointRegistry;
import com.aha.zygisk.capture.TrafficNoiseFilter;
import com.aha.zygisk.runtime.AppRuntimeContext;
import com.aha.zygisk.runtime.DexStaticHolderIndexer;
import com.aha.zygisk.runtime.HostPlugin;
import com.aha.zygisk.runtime.ObjectGraphScanner;
import com.aha.zygisk.runtime.PluginRegistry;
import com.aha.zygisk.runtime.RuntimeLogger;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Unified {@link HostPlugin} coordinating multi-stack zero-ART-hook traffic probing,
 * precise-redundancy NDJSON capture, foreground page tracking, weak-reference client
 * registration, and lightweight protocol execution.
 *
 * <p>Performs one immediate bounded scan upon attach plus a strictly finite low-frequency
 * deferred rescan schedule (and bounded debounced scans on newly observed Activities while no
 * clients are attached yet) over 5 pure-Java root sources: live Applications & callbacks, live
 * Activities + ViewModels + Fragments, live network Threads/ThreadPoolExecutors, passive
 * well-known open-source SDK holders, and bounded non-framework static singletons.
 */
public final class TrafficProbePlugin implements HostPlugin {

    public static final String PLUGIN_ID = "aha.traffic.probe";
    private static final long[] DEFAULT_RESCAN_DELAYS_MS = {1500L, 3000L, 6000L, 10000L};
    private static final int MAX_STATIC_ROOTS_PER_SCAN = 48;
    private static final int MAX_APP_CALLBACK_ROOTS = 32;
    private static final int MAX_THREAD_ENUM = 256;
    private static final int MAX_QUEUE_SNAPSHOT_TASKS = 16;
    private static final int MAX_FRAGMENT_DEPTH = 2;
    private static final int MAX_ACTIVITY_TRIGGERED_SCANS = 6;
    private static final int MAX_APPBRAND_TRIGGERED_SCANS = 64;
    private static final long ACTIVITY_RESCAN_DEBOUNCE_MS = 3000L;
    private static final long APPBRAND_RESCAN_DEBOUNCE_MS = 3000L;

    private static final String[] WELL_KNOWN_SDK_HOLDERS = {
            "com.facebook.react.modules.network.OkHttpClientProvider",
            "com.bumptech.glide.Glide",
            "com.facebook.imagepipeline.core.ImagePipelineFactory",
            "coil.Coil",
            "com.squareup.picasso.Picasso",
            "com.bytedance.ttnet.utils.RetrofitUtils",
    };

    private static final String[] NETWORK_THREAD_KEYWORDS = {
            "okhttp", "retrofit", "mtop", "ttnet", "cronet", "network", "http", "api",
            "dispatcher", "connectionpool", "taskrunner",
    };

    private static final class RootCollectionStats {
        int totalRoots;
        int liveActivities;
        int viewModels;
        int fragments;
        int netThreads;
        int sdkHolders;
        int staticRoots;
        String dexSource = "none";
        int dexCandidateHolders;
        int dexLoadedHolders;
        int dexLiveRoots;
        int mapsDexRegions;
        boolean procMemReadOk;
    }

    private final Set<String> targets;
    private final HostClientRegistry clientRegistry;
    private final CompositeProtocolExecutor protocolExecutor;
    private final PageContextTracker pageTracker;
    private final DexStaticHolderIndexer dexIndexer;
    private final OkHttpNetworkProbe okHttpProbe;
    private final RetrofitNetworkProbe retrofitProbe;
    private final ByteDanceTtnetProbe ttnetProbe;
    private final MtopNetworkProbe mtopProbe;
    private final GenericJsBridgeProbe jsBridgeProbe;
    private final GenericRpcSceneProbe rpcSceneProbe;
    private final JsseTlsNetworkProbe jsseProbe;
    private final CopyOnWriteArrayList<NetworkProbe> probes = new CopyOnWriteArrayList<>();
    private final long[] rescanDelaysMs;

    private final CaptureSink injectedSink;
    private final CaptureRecordProcessor recordProcessor;
    private final AtomicBoolean detached = new AtomicBoolean(false);
    private final AtomicInteger activityTriggeredScans = new AtomicInteger(0);
    private final AtomicInteger appBrandTriggeredScans = new AtomicInteger(0);
    private final AtomicLong lastActivityScanMs = new AtomicLong(0L);
    private final AtomicLong lastAppBrandScanMs = new AtomicLong(0L);
    private final AtomicBoolean activityScanRunning = new AtomicBoolean(false);
    private final AtomicInteger completedScanPasses = new AtomicInteger(0);
    private final ConcurrentHashMap<String, String> lastProbeSummaries = new ConcurrentHashMap<>();
    private final Object scanLock = new Object();

    private volatile CapturePipeline pipeline;
    private volatile SettledEndpointRegistry settledRegistry;
    private volatile CapturePolicyRegistry policyRegistry;
    private volatile CapturedEndpointIndex capturedIndex;
    private volatile AuthSnapshotVault authVault;
    private volatile HostBridgeServer bridgeServer;
    private volatile AppRuntimeContext currentContext;
    private volatile Thread rescanThread;
    private volatile String captureDirLabel = "none";
    private volatile String lastResumedActivityClass = "";
    private volatile RootCollectionStats lastRootStats = new RootCollectionStats();
    private volatile List<ObjectGraphScanner.NamedRoot> activePassRoots;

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
        RpcQueueAdapter sharedWeChatRpcAdapter = new WeChatNetSceneAdapter();
        List<RpcQueueAdapter> sharedRpcAdapters = Collections.singletonList(sharedWeChatRpcAdapter);
        this.protocolExecutor = new CompositeProtocolExecutor(new RpcProtocolExecutor(sharedRpcAdapters));
        this.pageTracker = new PageContextTracker();
        this.dexIndexer = new DexStaticHolderIndexer();
        this.okHttpProbe = new OkHttpNetworkProbe();
        this.retrofitProbe = new RetrofitNetworkProbe(okHttpProbe);
        this.ttnetProbe = new ByteDanceTtnetProbe();
        this.mtopProbe = new MtopNetworkProbe();
        this.jsBridgeProbe = new GenericJsBridgeProbe();
        this.rpcSceneProbe = new GenericRpcSceneProbe(sharedRpcAdapters);
        this.jsseProbe = JsseTlsNetworkProbe.getInstance();
        this.injectedSink = customSink;
        this.recordProcessor = processor != null ? processor : CaptureRecordProcessor.PASSTHROUGH;
        this.rescanDelaysMs = rescanDelaysMs != null ? rescanDelaysMs.clone() : new long[0];

        ObjectGraphScanner.RootProvider runtimeRootsProvider = ctx -> {
            List<ObjectGraphScanner.NamedRoot> cached = activePassRoots;
            return cached != null ? cached : collectRuntimeDiscoveryRoots(ctx);
        };
        this.retrofitProbe.addRootProvider(runtimeRootsProvider);
        this.okHttpProbe.addRootProvider(runtimeRootsProvider);
        this.ttnetProbe.addRootProvider(runtimeRootsProvider);
        this.jsBridgeProbe.addRootProvider(runtimeRootsProvider);
        this.rpcSceneProbe.addRootProvider(runtimeRootsProvider);

        this.pageTracker.setOnNewActivityObserved(this::scheduleActivityTriggeredRescan);
        this.pageTracker.setOnActivityResumed(this::onActivityResumedObserved);

        // Order matters: Retrofit first so extracted OkHttp clients register before OkHttp scan.
        this.probes.add(retrofitProbe);
        this.probes.add(okHttpProbe);
        this.probes.add(ttnetProbe);
        this.probes.add(mtopProbe);
        this.probes.add(jsBridgeProbe);
        this.probes.add(rpcSceneProbe);
        this.probes.add(jsseProbe);
        for (NetworkProbe p : this.probes) {
            this.lastProbeSummaries.put(summaryKeyForProbe(p), "idle");
        }
    }

    /**
     * Supplies bounded pure-Java discovery roots from 5 runtime sources:
     * Applications & callbacks, live Activities + ViewModels + Fragments, live network threads,
     * well-known open-source SDK singletons, and non-framework static fields on visited roots.
     */
    private List<ObjectGraphScanner.NamedRoot> collectRuntimeDiscoveryRoots(AppRuntimeContext context) {
        RootCollectionStats stats = new RootCollectionStats();
        List<ObjectGraphScanner.NamedRoot> roots = new ArrayList<>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<ClassLoader> classLoaders = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Class<?>> staticSeedClasses = new ArrayList<>();

        if (context != null && context.getClassLoader() != null) {
            classLoaders.add(context.getClassLoader());
        }

        // Source 1: Real Applications (context + ActivityThread.mAllApplications + callbacks)
        List<Application> liveApps = new ArrayList<>();
        if (context != null && context.getApplication() != null) {
            liveApps.add(context.getApplication());
        }
        for (Application extraApp : ZygiskEntry.collectAllLiveApplications()) {
            if (extraApp != null && !liveApps.contains(extraApp)) {
                liveApps.add(extraApp);
            }
        }
        for (Application app : liveApps) {
            addRootIfUnseen("app:" + app.getClass().getSimpleName(), app, roots, seen);
            if (app.getClassLoader() != null) {
                classLoaders.add(app.getClassLoader());
            }
            staticSeedClasses.add(app.getClass());
            collectApplicationCallbacks(app, roots, seen);
        }

        // Source 2: Live Activities (PageContextTracker + ActivityThread.mActivities) + ViewModels + Fragments
        List<Activity> activities = new ArrayList<>();
        Set<Object> actSeen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Activity a : pageTracker.getLiveActivities()) {
            if (a != null && actSeen.add(a)) activities.add(a);
        }
        for (Activity a : PageContextTracker.collectLiveActivitiesFromActivityThread()) {
            if (a != null && actSeen.add(a)) activities.add(a);
        }
        stats.liveActivities = activities.size();

        for (Activity act : activities) {
            addRootIfUnseen("activity:" + act.getClass().getSimpleName(), act, roots, seen);
            staticSeedClasses.add(act.getClass());
            try {
                if (act.getClassLoader() != null) {
                    classLoaders.add(act.getClassLoader());
                }
            } catch (Throwable ignored) {
            }
            try {
                Application actApp = act.getApplication();
                if (actApp != null && addRootIfUnseen("actApp:" + actApp.getClass().getSimpleName(), actApp, roots, seen)) {
                    staticSeedClasses.add(actApp.getClass());
                    if (actApp.getClassLoader() != null) {
                        classLoaders.add(actApp.getClassLoader());
                    }
                    collectApplicationCallbacks(actApp, roots, seen);
                }
            } catch (Throwable ignored) {
            }
            extractViewModelsFromStoreOwner(act, "actVm", roots, seen, staticSeedClasses, stats);
            extractFragmentsFromActivity(act, roots, seen, staticSeedClasses, stats);
        }

        // Source 3: Live network threads (ThreadGroup.enumerate, zero stack traces)
        collectLiveNetworkThreadRoots(roots, seen, classLoaders, stats);

        // Source 4: Passive well-known open-source SDK network singletons across active ClassLoaders
        collectWellKnownSdkRoots(classLoaders, roots, seen, stats);

        // Source 5: Bounded non-framework static fields on Application/Activity/ViewModel/Fragment classes
        int staticCount = 0;
        Set<Class<?>> staticVisited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Class<?> seedCls : staticSeedClasses) {
            if (staticCount >= MAX_STATIC_ROOTS_PER_SCAN) {
                break;
            }
            staticCount = collectNonFrameworkStaticRoots(seedCls, roots, seen, staticVisited, staticCount);
        }
        stats.staticRoots = staticCount;

        // Priority 0: DEX static/singleton holder discovery (placed at FRONT so BFS never exhausts
        // its node budget before inspecting standalone static network client singletons).
        DexStaticHolderIndexer.CollectionResult dexRes = dexIndexer.collectRoots(context, classLoaders, true);
        stats.dexSource = dexRes.indexSource;
        stats.dexCandidateHolders = dexRes.candidateHolders;
        stats.dexLoadedHolders = dexRes.loadedHolders;
        stats.dexLiveRoots = dexRes.liveRoots;
        stats.mapsDexRegions = dexRes.mapsDexRegions;
        stats.procMemReadOk = dexRes.procMemReadOk;

        if (!dexRes.roots.isEmpty()) {
            List<ObjectGraphScanner.NamedRoot> prioritized = new ArrayList<>(dexRes.roots.size() + roots.size());
            Set<Object> dedup = Collections.newSetFromMap(new IdentityHashMap<>());
            for (ObjectGraphScanner.NamedRoot dr : dexRes.roots) {
                if (dr != null && dr.instance != null && dedup.add(dr.instance)) {
                    prioritized.add(dr);
                }
            }
            for (ObjectGraphScanner.NamedRoot r : roots) {
                if (r != null && r.instance != null && dedup.add(r.instance)) {
                    prioritized.add(r);
                }
            }
            roots = prioritized;
        }

        stats.totalRoots = roots.size();
        this.lastRootStats = stats;
        return roots;
    }

    private static boolean addRootIfUnseen(
            String name,
            Object obj,
            List<ObjectGraphScanner.NamedRoot> roots,
            Set<Object> seen
    ) {
        if (obj == null || ObjectGraphScanner.shouldSkipNode(obj.getClass())) {
            return false;
        }
        if (seen.add(obj)) {
            roots.add(new ObjectGraphScanner.NamedRoot(name, obj));
            return true;
        }
        return false;
    }

    private static void collectApplicationCallbacks(
            Application app,
            List<ObjectGraphScanner.NamedRoot> roots,
            Set<Object> seen
    ) {
        String[] callbackFields = {"mActivityLifecycleCallbacks", "mComponentCallbacks"};
        for (String fieldName : callbackFields) {
            Object raw = AppRuntimeContext.getFieldValue(app, fieldName);
            if (!(raw instanceof Collection)) {
                continue;
            }
            List<Object> copy;
            try {
                synchronized (raw) {
                    copy = new ArrayList<>((Collection<?>) raw);
                }
            } catch (Throwable ignored) {
                continue;
            }
            int added = 0;
            for (Object cb : copy) {
                if (added >= MAX_APP_CALLBACK_ROOTS) break;
                if (cb == null || cb instanceof PageContextTracker) continue;
                if (addRootIfUnseen("cb:" + cb.getClass().getSimpleName(), cb, roots, seen)) {
                    added++;
                }
            }
        }
    }

    private static void extractViewModelsFromStoreOwner(
            Object storeOwner,
            String tagPrefix,
            List<ObjectGraphScanner.NamedRoot> roots,
            Set<Object> seen,
            List<Class<?>> staticSeedClasses,
            RootCollectionStats stats
    ) {
        if (storeOwner == null) return;
        Object store = AppRuntimeContext.invokeNoArg(storeOwner, "getViewModelStore");
        if (store == null) {
            store = AppRuntimeContext.getFieldValue(storeOwner, "mViewModelStore");
        }
        if (store == null) return;

        Object rawMap = AppRuntimeContext.getFieldValue(store, "mMap");
        if (rawMap == null) {
            rawMap = AppRuntimeContext.getFieldValue(store, "map");
        }
        if (rawMap == null) {
            // Structural fallback: find any Map field on ViewModelStore
            for (Class<?> c = store.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    for (Field f : c.getDeclaredFields()) {
                        if (!Modifier.isStatic(f.getModifiers()) && Map.class.isAssignableFrom(f.getType())) {
                            f.setAccessible(true);
                            rawMap = f.get(store);
                            if (rawMap instanceof Map) break;
                        }
                    }
                } catch (Throwable ignored) {
                }
                if (rawMap instanceof Map) break;
            }
        }
        if (!(rawMap instanceof Map)) return;

        try {
            List<Object> values;
            synchronized (rawMap) {
                values = new ArrayList<>(((Map<?, ?>) rawMap).values());
            }
            for (Object vm : values) {
                if (vm != null && addRootIfUnseen(tagPrefix + ":" + vm.getClass().getSimpleName(), vm, roots, seen)) {
                    stats.viewModels++;
                    staticSeedClasses.add(vm.getClass());
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void extractFragmentsFromActivity(
            Activity act,
            List<ObjectGraphScanner.NamedRoot> roots,
            Set<Object> seen,
            List<Class<?>> staticSeedClasses,
            RootCollectionStats stats
    ) {
        Object fm = AppRuntimeContext.invokeNoArg(act, "getSupportFragmentManager");
        if (fm != null) {
            collectFragmentsRecursive(fm, 0, roots, seen, staticSeedClasses, stats);
        }
    }

    private static void collectFragmentsRecursive(
            Object fragmentManager,
            int depth,
            List<ObjectGraphScanner.NamedRoot> roots,
            Set<Object> seen,
            List<Class<?>> staticSeedClasses,
            RootCollectionStats stats
    ) {
        if (fragmentManager == null || depth > MAX_FRAGMENT_DEPTH) {
            return;
        }
        List<Object> fragments = new ArrayList<>();
        Object rawList = AppRuntimeContext.invokeNoArg(fragmentManager, "getFragments");
        if (rawList instanceof Collection) {
            try {
                fragments.addAll((Collection<?>) rawList);
            } catch (Throwable ignored) {
            }
        }
        // Fallback: inspect mFragmentStore.mActive / mAdded when getFragments() is empty or renamed
        if (fragments.isEmpty()) {
            Object store = AppRuntimeContext.getFieldValue(fragmentManager, "mFragmentStore");
            if (store != null) {
                Object added = AppRuntimeContext.getFieldValue(store, "mAdded");
                if (added instanceof Collection) {
                    try {
                        synchronized (added) {
                            fragments.addAll((Collection<?>) added);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        for (Object frag : fragments) {
            if (frag == null) continue;
            if (addRootIfUnseen("frag:" + frag.getClass().getSimpleName(), frag, roots, seen)) {
                stats.fragments++;
                staticSeedClasses.add(frag.getClass());
                extractViewModelsFromStoreOwner(frag, "fragVm", roots, seen, staticSeedClasses, stats);
                Object childFm = AppRuntimeContext.invokeNoArg(frag, "getChildFragmentManager");
                if (childFm != null && childFm != fragmentManager) {
                    collectFragmentsRecursive(childFm, depth + 1, roots, seen, staticSeedClasses, stats);
                }
            }
        }
    }

    private static void collectLiveNetworkThreadRoots(
            List<ObjectGraphScanner.NamedRoot> roots,
            Set<Object> seen,
            Set<ClassLoader> classLoaders,
            RootCollectionStats stats
    ) {
        try {
            ThreadGroup group = Thread.currentThread().getThreadGroup();
            while (group != null && group.getParent() != null) {
                group = group.getParent();
            }
            if (group == null) return;

            Thread[] threads = new Thread[MAX_THREAD_ENUM];
            int count = group.enumerate(threads, true);
            Field targetField = AppRuntimeContext.findFieldOrNull(Thread.class, "target");

            for (int i = 0; i < count && i < threads.length; i++) {
                Thread t = threads[i];
                if (t == null || t == Thread.currentThread()) continue;
                String name = t.getName();
                if (name == null || !matchesNetworkThreadName(name)) continue;

                stats.netThreads++;
                try {
                    ClassLoader tcl = t.getContextClassLoader();
                    if (tcl != null) classLoaders.add(tcl);
                } catch (Throwable ignored) {
                }

                if (targetField == null) continue;
                Object target;
                try {
                    target = targetField.get(t);
                } catch (Throwable ignored) {
                    continue;
                }
                if (target == null) continue;
                addRootIfUnseen("thread:" + name, target, roots, seen);

                // If target is ThreadPoolExecutor$Worker, extract enclosing ThreadPoolExecutor + queued tasks
                Object enclosing = AppRuntimeContext.getFieldValue(target, "this$0");
                if (enclosing instanceof ThreadPoolExecutor) {
                    ThreadPoolExecutor tpe = (ThreadPoolExecutor) enclosing;
                    addRootIfUnseen("tpe:" + name, tpe, roots, seen);
                    try {
                        int taken = 0;
                        for (Runnable task : tpe.getQueue()) {
                            if (taken >= MAX_QUEUE_SNAPSHOT_TASKS) break;
                            if (task != null) {
                                addRootIfUnseen("task:" + name, task, roots, seen);
                                taken++;
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
                Object firstTask = AppRuntimeContext.getFieldValue(target, "firstTask");
                if (firstTask != null) {
                    addRootIfUnseen("firstTask:" + name, firstTask, roots, seen);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean matchesNetworkThreadName(String name) {
        String lower = name.toLowerCase(Locale.US);
        for (String kw : NETWORK_THREAD_KEYWORDS) {
            if (lower.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private static void collectWellKnownSdkRoots(
            Set<ClassLoader> classLoaders,
            List<ObjectGraphScanner.NamedRoot> roots,
            Set<Object> seen,
            RootCollectionStats stats
    ) {
        Set<Class<?>> inspectedHolders = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ClassLoader cl : classLoaders) {
            if (cl == null) continue;
            for (String holderName : WELL_KNOWN_SDK_HOLDERS) {
                Class<?> cls = AppRuntimeContext.findClassOrNull(holderName, cl);
                if (cls == null || !inspectedHolders.add(cls)) {
                    continue;
                }
                Field[] fields;
                try {
                    fields = cls.getDeclaredFields();
                } catch (Throwable ignored) {
                    continue;
                }
                for (Field f : fields) {
                    if (!Modifier.isStatic(f.getModifiers()) || f.isSynthetic() || f.getType().isPrimitive()) {
                        continue;
                    }
                    if (ObjectGraphScanner.shouldSkipNode(f.getType())) {
                        continue;
                    }
                    try {
                        f.setAccessible(true);
                        Object val = f.get(null);
                        if (val != null && addRootIfUnseen("sdk:" + cls.getSimpleName() + "." + f.getName(), val, roots, seen)) {
                            stats.sdkHolders++;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    private static int collectNonFrameworkStaticRoots(
            Class<?> startClass,
            List<ObjectGraphScanner.NamedRoot> out,
            Set<Object> seen,
            Set<Class<?>> visitedClasses,
            int currentCount
    ) {
        int count = currentCount;
        for (Class<?> c = startClass; c != null && c != Object.class && count < MAX_STATIC_ROOTS_PER_SCAN; c = c.getSuperclass()) {
            String name = c.getName();
            if (isFrameworkClassName(name) || !visitedClasses.add(c)) {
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
                if (ObjectGraphScanner.shouldSkipNode(f.getType())) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object val = f.get(null);
                    if (val != null && addRootIfUnseen("static:" + c.getSimpleName() + "." + f.getName(), val, out, seen)) {
                        count++;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return count;
    }

    private static boolean isFrameworkClassName(String name) {
        return name == null
                || name.startsWith("java.")
                || name.startsWith("javax.")
                || name.startsWith("android.")
                || name.startsWith("androidx.")
                || name.startsWith("kotlin.")
                || name.startsWith("kotlinx.")
                || name.startsWith("dalvik.")
                || name.startsWith("sun.")
                || name.startsWith("com.sun.")
                || name.startsWith("com.google.android.material.");
    }

    public void registerProbe(NetworkProbe probe) {
        if (probe != null) {
            probes.addIfAbsent(probe);
            lastProbeSummaries.putIfAbsent(summaryKeyForProbe(probe), "idle");
        }
    }

    public List<NetworkProbe> getProbes() {
        return Collections.unmodifiableList(new ArrayList<>(probes));
    }

    public Map<String, String> getProbeSummariesSnapshot() {
        Map<String, String> ordered = new LinkedHashMap<>();
        for (NetworkProbe p : probes) {
            String key = summaryKeyForProbe(p);
            String val = lastProbeSummaries.get(key);
            if (p == jsBridgeProbe && val != null && !"idle".equals(val)) {
                val = jsBridgeProbe.getLastScanSummary();
            }
            ordered.put(key, val != null ? val : "idle");
        }
        return Collections.unmodifiableMap(ordered);
    }

    public int getCompletedScanPasses() {
        return completedScanPasses.get();
    }

    public int triggerManualRescan() {
        AppRuntimeContext ctx = currentContext;
        if (detached.get() || ctx == null || pipeline == null) {
            return 0;
        }
        int newlyAttached = runProbesOnce(ctx);
        logScanSummary("bridge-rescan", ctx, newlyAttached);
        return newlyAttached;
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

    public DexStaticHolderIndexer getDexIndexer() {
        return dexIndexer;
    }

    public OkHttpNetworkProbe getOkHttpProbe() {
        return okHttpProbe;
    }

    public RetrofitNetworkProbe getRetrofitProbe() {
        return retrofitProbe;
    }

    public ByteDanceTtnetProbe getTtnetProbe() {
        return ttnetProbe;
    }

    public MtopNetworkProbe getMtopProbe() {
        return mtopProbe;
    }

    public GenericJsBridgeProbe getJsBridgeProbe() {
        return jsBridgeProbe;
    }

    public GenericRpcSceneProbe getRpcSceneProbe() {
        return rpcSceneProbe;
    }

    public JsseTlsNetworkProbe getJsseProbe() {
        return jsseProbe;
    }

    public CapturePipeline getPipeline() {
        return pipeline;
    }

    public SettledEndpointRegistry getSettledRegistry() {
        return settledRegistry;
    }

    public CapturePolicyRegistry getPolicyRegistry() {
        return policyRegistry;
    }

    public CapturedEndpointIndex getCapturedIndex() {
        return capturedIndex;
    }

    public AuthSnapshotVault getAuthVault() {
        return authVault;
    }

    public HostBridgeServer getBridgeServer() {
        return bridgeServer;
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
        activityTriggeredScans.set(0);
        appBrandTriggeredScans.set(0);
        completedScanPasses.set(0);
        lastResumedActivityClass = "";
        currentContext = context;
        pageTracker.attach(context.getApplication());

        CaptureSink sink = injectedSink;
        File captureDir = null;
        if (sink == null && context.getApplicationContext() != null) {
            RotatingNdjsonWriter writer = RotatingNdjsonWriter.createForContext(
                    context.getApplicationContext(),
                    context.getProcessName()
            );
            sink = writer;
            if (writer != null) {
                captureDir = writer.getOutputDir();
            }
        } else if (sink instanceof RotatingNdjsonWriter) {
            captureDir = ((RotatingNdjsonWriter) sink).getOutputDir();
        }
        this.captureDirLabel = (captureDir != null)
                ? captureDir.getAbsolutePath()
                : (sink != null ? sink.getClass().getSimpleName() : "none");
        pipeline = new CapturePipeline(
                new TrafficNoiseFilter(),
                new PreciseRedundancySampler(),
                pageTracker,
                recordProcessor,
                sink
        );
        if (captureDir != null) {
            SettledEndpointRegistry settled = SettledEndpointRegistry.forCaptureDir(captureDir);
            this.settledRegistry = settled;
            pipeline.setSettledRegistry(settled);

            CapturePolicyRegistry policy = CapturePolicyRegistry.forCaptureDir(captureDir);
            this.policyRegistry = policy;
            pipeline.setPolicyRegistry(policy);

            PackageVersionInfo verInfo = resolvePackageVersionInfo(context);
            CapturedEndpointIndex capIdx = CapturedEndpointIndex.forCaptureDir(captureDir, verInfo.versionCode);
            this.capturedIndex = capIdx;
            pipeline.setCapturedIndex(capIdx);

            AuthSnapshotVault vault = new AuthSnapshotVault(
                    captureDir,
                    context.getPackageName(),
                    verInfo.versionName,
                    verInfo.versionCode,
                    verInfo.apkMtimeMs
            );
            this.authVault = vault;
            pipeline.setAuthVault(vault);

            HostBridgeServer srv = new HostBridgeServer(
                    captureDir,
                    context.getPackageName(),
                    clientRegistry,
                    protocolExecutor,
                    context,
                    settled,
                    vault,
                    capIdx,
                    policy
            );
            srv.setProbeDiagnosticsProvider(new HostBridgeServer.ProbeDiagnosticsProvider() {
                @Override
                public Map<String, String> getProbeSummaries() {
                    return getProbeSummariesSnapshot();
                }

                @Override
                public int getScanPasses() {
                    return getCompletedScanPasses();
                }

                @Override
                public int triggerRescan() {
                    return triggerManualRescan();
                }
            });
            if (srv.start()) {
                this.bridgeServer = srv;
                pipeline.setSubAppObserver(srv::registerSubAppId);
                jsBridgeProbe.setSubAppObserver(srv::registerSubAppId);
            }
        }

        int attached = runProbesOnce(context);
        logScanSummary("initial", context, attached);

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
        logScanSummary("app-swap", context, attached);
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
        jsseProbe.unbindPipeline();
        HostBridgeServer srv = this.bridgeServer;
        this.bridgeServer = null;
        if (srv != null) {
            srv.stop();
        }
        CapturePipeline activePipeline = pipeline;
        if (activePipeline != null) {
            activePipeline.flush(1000L);
            activePipeline.close();
        }
        CapturedEndpointIndex idx = this.capturedIndex;
        if (idx != null) {
            idx.flushNow();
        }
        clientRegistry.clear();
        dexIndexer.reset();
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
        synchronized (scanLock) {
            int totalNewlyAttached = 0;
            activePassRoots = collectRuntimeDiscoveryRoots(context);
            try {
                for (NetworkProbe probe : probes) {
                    String key = summaryKeyForProbe(probe);
                    try {
                        NetworkProbe.AttachResult res = probe.scanAndAttach(context, activePipeline, clientRegistry);
                        if (res != null) {
                            totalNewlyAttached += res.newlyAttachedClients;
                        }
                        lastProbeSummaries.put(key, formatProbeSummary(probe, res));
                    } catch (Throwable t) {
                        lastProbeSummaries.put(key, "error:" + t.getClass().getSimpleName());
                        RuntimeLogger.w("NetworkProbe failed: " + probe.name(), t);
                    }
                }
            } finally {
                activePassRoots = null;
            }
            completedScanPasses.incrementAndGet();
            return totalNewlyAttached;
        }
    }

    private static String summaryKeyForProbe(NetworkProbe probe) {
        String name = probe != null && probe.name() != null ? probe.name() : "unknown";
        if ("jsse-tls".equals(name)) {
            return "jsse";
        }
        if ("rpc-scene".equals(name)) {
            return "rpc";
        }
        return name;
    }

    private String formatProbeSummary(NetworkProbe probe, NetworkProbe.AttachResult res) {
        if (probe == retrofitProbe) {
            return retrofitProbe.getLastScanSummary();
        }
        if (probe == okHttpProbe) {
            return okHttpProbe.getLastScanSummary();
        }
        if (probe == jsBridgeProbe) {
            return jsBridgeProbe.getLastScanSummary();
        }
        if (probe == rpcSceneProbe) {
            return rpcSceneProbe.getLastScanSummary();
        }
        if (probe == jsseProbe) {
            return jsseProbe.formatStatusSummary();
        }
        if (res == null) {
            return "no-result";
        }
        String base = !res.detail.isEmpty() ? res.detail : summaryKeyForProbe(probe);
        return base + "(discovered=" + res.discoveredClients + ",attached=" + res.newlyAttachedClients + ")";
    }

    private void logScanSummary(String trigger, AppRuntimeContext context, int newlyAttached) {
        RootCollectionStats s = this.lastRootStats;
        String appCls = (context != null && context.getApplication() != null)
                ? context.getApplication().getClass().getName()
                : "null";
        String proc = context != null ? context.getProcessName() : "";
        RuntimeLogger.i("TrafficProbePlugin scan [" + trigger + "] (process=" + proc
                + ", appClass=" + appCls
                + ", roots=" + s.totalRoots
                + ", dexSource=" + s.dexSource
                + ", dexHolders=" + s.dexLoadedHolders + "/" + s.dexCandidateHolders
                + ", dexRoots=" + s.dexLiveRoots
                + ", mapsDex=" + s.mapsDexRegions + "/" + (s.procMemReadOk ? "ok" : "na")
                + ", liveActivities=" + s.liveActivities
                + ", viewModels=" + s.viewModels
                + ", fragments=" + s.fragments
                + ", netThreads=" + s.netThreads
                + ", sdkHolders=" + s.sdkHolders
                + ", retrofitScan=" + retrofitProbe.getLastScanSummary()
                + ", okhttpScan=" + okHttpProbe.getLastScanSummary()
                + ", newlyAttached=" + newlyAttached
                + ", retrofit=" + clientRegistry.countAlive(HostClientRegistry.ClientType.RETROFIT)
                + ", okhttp=" + clientRegistry.countAlive(HostClientRegistry.ClientType.OKHTTP)
                + ", ttnet=" + clientRegistry.countAlive(HostClientRegistry.ClientType.TTNET)
                + ", mtop=" + clientRegistry.countAlive(HostClientRegistry.ClientType.MTOP)
                + ", rpcQueue=" + clientRegistry.countAlive(HostClientRegistry.ClientType.RPC_QUEUE)
                + ", jsbridge=" + jsBridgeProbe.getLastScanSummary()
                + ", rpcScene=" + rpcSceneProbe.getLastScanSummary()
                + ", jsse=" + jsseProbe.formatStatusSummary()
                + ", captureMode=" + (pipeline != null ? pipeline.getCaptureModeName() : "full")
                + ", dedup=" + (policyRegistry != null ? policyRegistry.getDedupModeName() : "once_complete")
                + ", settledRules=" + (settledRegistry != null ? settledRegistry.getRuleCount() : 0)
                + "(skipped=" + (settledRegistry != null ? settledRegistry.getSuppressedCount() : 0L) + ")"
                + ", capturedIdx=" + (capturedIndex != null ? capturedIndex.getCompleteCount() : 0)
                + "/" + (capturedIndex != null ? capturedIndex.getPartialCount() : 0)
                + "(skipped=" + (pipeline != null ? pipeline.getSuppressedByCapturedIndex() : 0L) + ")"
                + ", jsseBodySkips=" + jsseProbe.getTotalEarlyBodySkips()
                + ", authHosts=" + (authVault != null ? authVault.getHostCount() : 0)
                + ", bridgePort=" + (bridgeServer != null && bridgeServer.isRunning() ? bridgeServer.getPort() : 0)
                + ", liveClients=" + clientRegistry.totalAliveCount()
                + ", captureDir=" + captureDirLabel + ")");
    }

    private void onActivityResumedObserved(String activityClassName) {
        if (detached.get() || activityClassName == null || activityClassName.isEmpty()) {
            return;
        }
        boolean isAppBrand = activityClassName.contains("AppBrand");
        boolean switched = !activityClassName.equals(lastResumedActivityClass);
        lastResumedActivityClass = activityClassName;
        if (isAppBrand) {
            scheduleAppBrandRescan();
        } else if (switched) {
            scheduleActivityTriggeredRescan();
        }
    }

    private void scheduleAppBrandRescan() {
        if (detached.get() || pipeline == null || currentContext == null) {
            return;
        }
        if (appBrandTriggeredScans.get() >= MAX_APPBRAND_TRIGGERED_SCANS) {
            return;
        }
        long now = System.currentTimeMillis();
        long prev = lastAppBrandScanMs.get();
        if (now - prev < APPBRAND_RESCAN_DEBOUNCE_MS) {
            return;
        }
        if (!activityScanRunning.compareAndSet(false, true)) {
            return;
        }
        lastAppBrandScanMs.set(now);
        appBrandTriggeredScans.incrementAndGet();

        Thread worker = new Thread(() -> {
            try {
                try {
                    Thread.sleep(400L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (detached.get()) {
                    return;
                }
                AppRuntimeContext ctx = currentContext;
                if (ctx != null) {
                    int newlyAttached = runProbesOnce(ctx);
                    if (newlyAttached > 0) {
                        logScanSummary("appbrand-resume", ctx, newlyAttached);
                    }
                    // Cold-launching MiniApps often initialize AppBrandService ~1-3s after Activity resume
                    // (and sometimes replace a pre-warmed null interceptor later), so always run a
                    // bounded follow-up pass.
                    long[] followUpDelays = {1500L, 3000L};
                    for (long delay : followUpDelays) {
                        try {
                            Thread.sleep(delay);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                        if (detached.get() || currentContext == null) {
                            return;
                        }
                        int followUp = runProbesOnce(currentContext);
                        if (followUp > 0 || appBrandTriggeredScans.get() == 1) {
                            logScanSummary("appbrand-resume-followup", currentContext, followUp);
                        }
                    }
                }
            } finally {
                activityScanRunning.set(false);
            }
        }, "aha-appbrand-rescan");
        worker.setDaemon(true);
        worker.start();
    }

    private void scheduleActivityTriggeredRescan() {
        if (detached.get() || pipeline == null || currentContext == null) {
            return;
        }
        if (pipeline.isAuthOnlyMode() && clientRegistry.totalAliveCount() > 0) {
            return;
        }
        if (activityTriggeredScans.get() >= MAX_ACTIVITY_TRIGGERED_SCANS) {
            return;
        }
        long now = System.currentTimeMillis();
        long prev = lastActivityScanMs.get();
        if (now - prev < ACTIVITY_RESCAN_DEBOUNCE_MS) {
            return;
        }
        if (!activityScanRunning.compareAndSet(false, true)) {
            return;
        }
        lastActivityScanMs.set(now);
        activityTriggeredScans.incrementAndGet();

        Thread worker = new Thread(() -> {
            try {
                try {
                    Thread.sleep(250L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (detached.get()) {
                    return;
                }
                AppRuntimeContext ctx = currentContext;
                if (ctx != null) {
                    int newlyAttached = runProbesOnce(ctx);
                    if (newlyAttached > 0 || activityTriggeredScans.get() == 1) {
                        logScanSummary("activity-resume", ctx, newlyAttached);
                    }
                }
            } finally {
                activityScanRunning.set(false);
            }
        }, "aha-act-rescan");
        worker.setDaemon(true);
        worker.start();
    }

    private void startBoundedRescan() {
        if (rescanDelaysMs.length == 0 || detached.get()) {
            return;
        }
        Thread worker = new Thread(() -> {
            for (int idx = 0; idx < rescanDelaysMs.length; idx++) {
                long delayMs = rescanDelaysMs[idx];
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
                    boolean isFirst = (idx == 0);
                    boolean isLast = (idx == rescanDelaysMs.length - 1);
                    if (newlyAttached > 0 || isFirst || (isLast && clientRegistry.totalAliveCount() == 0)) {
                        logScanSummary(isLast ? "rescan-final" : ("rescan-" + (idx + 1)), ctx, newlyAttached);
                    }
                }
            }
        }, "aha-probe-rescan");
        worker.setDaemon(true);
        rescanThread = worker;
        worker.start();
    }

    private static final class PackageVersionInfo {
        final String versionName;
        final long versionCode;
        final long apkMtimeMs;

        PackageVersionInfo(String versionName, long versionCode, long apkMtimeMs) {
            this.versionName = versionName != null ? versionName : "";
            this.versionCode = Math.max(0L, versionCode);
            this.apkMtimeMs = Math.max(0L, apkMtimeMs);
        }
    }

    @SuppressWarnings("deprecation")
    private static PackageVersionInfo resolvePackageVersionInfo(AppRuntimeContext context) {
        String verName = "";
        long verCode = 0L;
        long apkMtime = 0L;
        if (context == null) {
            return new PackageVersionInfo(verName, verCode, apkMtime);
        }
        Context appCtx = context.getApplicationContext();
        String pkg = context.getPackageName();
        if (appCtx == null || pkg == null || pkg.isEmpty()) {
            return new PackageVersionInfo(verName, verCode, apkMtime);
        }
        try {
            PackageManager pm = appCtx.getPackageManager();
            if (pm != null) {
                PackageInfo pi = pm.getPackageInfo(pkg, 0);
                if (pi != null) {
                    if (pi.versionName != null) {
                        verName = pi.versionName;
                    }
                    if (Build.VERSION.SDK_INT >= 28) {
                        verCode = pi.getLongVersionCode();
                    } else {
                        verCode = pi.versionCode;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            ApplicationInfo ai = appCtx.getApplicationInfo();
            if (ai != null && ai.sourceDir != null && !ai.sourceDir.isEmpty()) {
                File apk = new File(ai.sourceDir);
                if (apk.isFile()) {
                    apkMtime = apk.lastModified();
                }
            }
        } catch (Throwable ignored) {
        }
        return new PackageVersionInfo(verName, verCode, apkMtime);
    }
}
