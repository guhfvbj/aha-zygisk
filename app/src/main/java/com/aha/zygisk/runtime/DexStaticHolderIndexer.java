package com.aha.zygisk.runtime;

import android.content.Context;
import android.content.pm.ApplicationInfo;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.ProxySelector;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import javax.net.SocketFactory;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLSocketFactory;

/**
 * Pure-Java, zero-ART-hook DEX static/singleton holder indexer and safe already-loaded class
 * discovery engine.
 *
 * <p>Operates in three strictly read-only, zero-{@code <clinit>} layers:
 * <ol>
 *   <li><b>Layer A (Binary DEX Indexer)</b>: parses only DEX header, {@code string_ids},
 *       {@code type_ids}, {@code field_ids}, and {@code class_defs}/{@code class_data_item}
 *       from APK/split/on-disk DEX files to locate classes declaring static or self-singleton
 *       references to {@code OkHttpClient}, {@code Call.Factory}, {@code Retrofit}, {@code Mtop},
 *       or their R8-obfuscated structural equivalents.</li>
 *   <li><b>Layer B (In-Memory Unpacked DEX Scanner)</b>: for packed apps whose main DEX lives
 *       in memory ({@code BaseDexClassLoader.pathList.dexElements[].dexFile}), iterates
 *       {@code DexFile.entries()} under strict count/time ceilings and queries ONLY already-loaded
 *       classes via {@code ClassLoader.findLoadedClass(String)}.</li>
 *   <li><b>Layer C (Safe Live Root Extraction)</b>: on each scan pass, resolves already-loaded
 *       candidate holder classes via {@code findLoadedClass} and extracts non-null live static
 *       instances as high-priority {@link ObjectGraphScanner.NamedRoot} entries.</li>
 * </ol>
 */
public final class DexStaticHolderIndexer {

    public static final int MAX_CANDIDATE_HOLDERS = 256;
    private static final int MAX_DEX_BYTES = 48 * 1024 * 1024;
    private static final long MAX_APK_INDEX_TIME_MS = 2500L;
    private static final int MAX_INMEM_ENTRIES = 60_000;
    private static final long MAX_INMEM_SCAN_TIME_MS = 200L;
    private static final int MAX_CLASSLOADER_DEPTH = 8;
    private static final long MIN_MAPS_DEX_BYTES = 64L * 1024L;
    private static final long MIN_UNNAMED_ANON_BYTES = 256L * 1024L;
    private static final long MAX_SINGLE_MAPS_DEX_BYTES = 32L * 1024L * 1024L;
    private static final int MIN_PROC_MEM_DEX_FILE_BYTES = 4096;
    private static final int MAX_PROC_MEM_PROBED_REGIONS = 256;
    private static final int MAX_PROC_MEM_CONFIRMED_DEXES = 24;
    private static final long MAX_TOTAL_PROC_MEM_READ_BYTES = 160L * 1024L * 1024L;
    private static final long MAX_PROC_MEM_TIME_MS = 3000L;

    private static final Set<String> EXACT_TARGET_DESCRIPTORS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "Lokhttp3/OkHttpClient;",
            "Lokhttp3/Call$Factory;",
            "Lretrofit2/Retrofit;",
            "Lcom/bytedance/retrofit2/Retrofit;",
            "Lmtopsdk/mtop/intf/Mtop;"
    )));

    private static final Set<String> EXACT_TARGET_CLASS_NAMES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "okhttp3.OkHttpClient",
            "okhttp3.Call$Factory",
            "retrofit2.Retrofit",
            "com.bytedance.retrofit2.Retrofit",
            "mtopsdk.mtop.intf.Mtop"
    )));

    private static final Set<String> JDK_NET_DESCRIPTORS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "Ljavax/net/ssl/SSLSocketFactory;",
            "Ljavax/net/ssl/HostnameVerifier;",
            "Ljava/net/ProxySelector;",
            "Ljavax/net/SocketFactory;"
    )));

    private static final String DESC_LIST = "Ljava/util/List;";
    private static final String DESC_MAP = "Ljava/util/Map;";
    private static final String DESC_HTTP_URL = "Lokhttp3/HttpUrl;";

    private static volatile Method findLoadedClassMethod;
    private static volatile boolean findLoadedClassInitAttempted = false;
    private static final AtomicBoolean findLoadedWarned = new AtomicBoolean(false);

    @FunctionalInterface
    public interface ClassLookup {
        Class<?> findLoaded(ClassLoader classLoader, String binaryName);
    }

    public static final class DexScanOutcome {
        public final Set<String> discoveredTargetDescriptors;
        public final Set<String> instanceHolderDescriptors;
        public final List<String> directStaticHolders;
        public final List<String> selfSingletonHolders;
        public final List<String> oneHopStaticHolders;

        public DexScanOutcome(
                Set<String> discoveredTargetDescriptors,
                List<String> directStaticHolders,
                List<String> selfSingletonHolders,
                List<String> oneHopStaticHolders
        ) {
            this(discoveredTargetDescriptors, Collections.emptySet(),
                    directStaticHolders, selfSingletonHolders, oneHopStaticHolders);
        }

        public DexScanOutcome(
                Set<String> discoveredTargetDescriptors,
                Set<String> instanceHolderDescriptors,
                List<String> directStaticHolders,
                List<String> selfSingletonHolders,
                List<String> oneHopStaticHolders
        ) {
            this.discoveredTargetDescriptors = Collections.unmodifiableSet(discoveredTargetDescriptors);
            this.instanceHolderDescriptors = Collections.unmodifiableSet(instanceHolderDescriptors);
            this.directStaticHolders = Collections.unmodifiableList(directStaticHolders);
            this.selfSingletonHolders = Collections.unmodifiableList(selfSingletonHolders);
            this.oneHopStaticHolders = Collections.unmodifiableList(oneHopStaticHolders);
        }

        public List<String> allHoldersPrioritized() {
            LinkedHashSet<String> merged = new LinkedHashSet<>();
            merged.addAll(directStaticHolders);
            merged.addAll(selfSingletonHolders);
            merged.addAll(oneHopStaticHolders);
            return new ArrayList<>(merged);
        }
    }

    public static final class DexHeaderProbe {
        public static final int LAYOUT_STANDARD = 1;
        public static final int LAYOUT_STRIPPED_PREFIX_4 = 2;
        public static final int LAYOUT_ERASED_MAGIC = 3;

        public final int layout;
        public final int fileSize;
        public final int rawReadBytes;

        public DexHeaderProbe(int layout, int fileSize, int rawReadBytes) {
            this.layout = layout;
            this.fileSize = fileSize;
            this.rawReadBytes = rawReadBytes;
        }
    }

    public static final class MapsRegion {
        public static final int KIND_NONE = 0;
        public static final int KIND_ON_DISK_DEX = 1;
        public static final int KIND_NAMED_ANON_DEX = 2;
        public static final int KIND_UNNAMED_ANON = 3;

        public final long startAddr;
        public final long endAddr;
        public final long size;
        public final String perms;
        public final String path;
        public final int kind;
        public final boolean isAnonDex;
        public final boolean isOnDiskDataDex;
        public final boolean isUnnamedAnon;

        public MapsRegion(
                long startAddr,
                long endAddr,
                String perms,
                String path,
                int kind
        ) {
            this.startAddr = startAddr;
            this.endAddr = endAddr;
            this.size = Math.max(0L, endAddr - startAddr);
            this.perms = perms != null ? perms : "";
            this.path = path != null ? path : "";
            this.kind = kind;
            this.isAnonDex = (kind == KIND_NAMED_ANON_DEX);
            this.isOnDiskDataDex = (kind == KIND_ON_DISK_DEX);
            this.isUnnamedAnon = (kind == KIND_UNNAMED_ANON);
        }

        public MapsRegion(
                long startAddr,
                long endAddr,
                String perms,
                String path,
                boolean isAnonDex,
                boolean isOnDiskDataDex
        ) {
            this(
                    startAddr,
                    endAddr,
                    perms,
                    path,
                    isAnonDex ? KIND_NAMED_ANON_DEX : (isOnDiskDataDex ? KIND_ON_DISK_DEX : KIND_NONE)
            );
        }
    }

    public static final class CollectionResult {
        public final List<ObjectGraphScanner.NamedRoot> roots;
        public final String indexSource;
        public final int candidateHolders;
        public final int loadedHolders;
        public final int liveRoots;
        public final int mapsDexRegions;
        public final boolean procMemReadOk;

        public CollectionResult(
                List<ObjectGraphScanner.NamedRoot> roots,
                String indexSource,
                int candidateHolders,
                int loadedHolders,
                int liveRoots
        ) {
            this(roots, indexSource, candidateHolders, loadedHolders, liveRoots, 0, false);
        }

        public CollectionResult(
                List<ObjectGraphScanner.NamedRoot> roots,
                String indexSource,
                int candidateHolders,
                int loadedHolders,
                int liveRoots,
                int mapsDexRegions,
                boolean procMemReadOk
        ) {
            this.roots = roots;
            this.indexSource = indexSource;
            this.candidateHolders = candidateHolders;
            this.loadedHolders = loadedHolders;
            this.liveRoots = liveRoots;
            this.mapsDexRegions = mapsDexRegions;
            this.procMemReadOk = procMemReadOk;
        }
    }

    // Per-process instance state (cached across rescans)
    private final Object indexLock = new Object();
    private final Set<String> scannedArchivePaths = new HashSet<>();
    private final Set<Long> scannedProcMemAddrs = new HashSet<>();
    private final Set<String> knownTargetDescriptors = new LinkedHashSet<>(EXACT_TARGET_DESCRIPTORS);
    private final Set<String> knownInstanceHolderDescriptors = new LinkedHashSet<>();
    private final LinkedHashSet<String> cachedDirectHolders = new LinkedHashSet<>();
    private final LinkedHashSet<String> cachedSingletonHolders = new LinkedHashSet<>();
    private final LinkedHashSet<String> cachedOneHopHolders = new LinkedHashSet<>();
    private final Set<String> checkedNonHolderLoadedClasses = ConcurrentHashMap.newKeySet();
    private volatile boolean apkIndexAttempted = false;
    private volatile boolean usedApkDex = false;
    private volatile boolean usedInMemDex = false;
    private volatile boolean usedProcMemDex = false;
    private volatile int procMemAttempts = 0;
    private volatile boolean procMemDenied = false;
    private volatile int totalConfirmedProcMemDexes = 0;
    private volatile int lastMapsDexRegions = 0;
    private volatile boolean lastProcMemReadOk = false;
    private final AtomicBoolean procMemWarned = new AtomicBoolean(false);
    private volatile ClassLookup classLookup = DexStaticHolderIndexer::findLoadedClassDefault;

    public void setClassLookup(ClassLookup lookup) {
        this.classLookup = lookup != null ? lookup : DexStaticHolderIndexer::findLoadedClassDefault;
    }

    public void addCandidateHolderClass(String binaryClassName) {
        if (binaryClassName == null || binaryClassName.isEmpty()) return;
        synchronized (indexLock) {
            if (totalCandidateCountLocked() < MAX_CANDIDATE_HOLDERS) {
                cachedDirectHolders.add(binaryClassName);
            }
        }
    }

    public void reset() {
        synchronized (indexLock) {
            scannedArchivePaths.clear();
            scannedProcMemAddrs.clear();
            knownTargetDescriptors.clear();
            knownTargetDescriptors.addAll(EXACT_TARGET_DESCRIPTORS);
            knownInstanceHolderDescriptors.clear();
            cachedDirectHolders.clear();
            cachedSingletonHolders.clear();
            cachedOneHopHolders.clear();
            checkedNonHolderLoadedClasses.clear();
            apkIndexAttempted = false;
            usedApkDex = false;
            usedInMemDex = false;
            usedProcMemDex = false;
            procMemAttempts = 0;
            procMemDenied = false;
            totalConfirmedProcMemDexes = 0;
            lastMapsDexRegions = 0;
            lastProcMemReadOk = false;
        }
    }

    /**
     * Indexes candidate holder classes (once for APK/on-disk DEXes, incrementally for in-memory
     * unpacked DEXes and {@code /proc/self/maps}+{@code /proc/self/mem} when needed) and extracts
     * currently non-null live static root objects from already-loaded holder classes.
     */
    public CollectionResult collectRoots(
            AppRuntimeContext context,
            Set<ClassLoader> classLoaders,
            boolean allowInMemoryScan
    ) {
        Set<ClassLoader> effectiveCls = new LinkedHashSet<>();
        if (classLoaders != null) {
            for (ClassLoader cl : classLoaders) {
                if (cl != null) effectiveCls.add(cl);
            }
        }
        if (context != null && context.getClassLoader() != null) {
            effectiveCls.add(context.getClassLoader());
        }

        // Layer A: Binary DEX index over APK / split APKs / on-disk ClassLoader paths (cached per path)
        ensureApkAndDiskDexIndexed(context, effectiveCls);

        // Layer B2: /proc/self/maps + /proc/self/mem unpacked anonymous DEX binary indexer
        // (zero hidden API; triggered only when Layer A found < 3 holders, e.g. packed apps).
        int currentCandidates;
        synchronized (indexLock) {
            currentCandidates = totalCandidateCountLocked();
        }
        if (allowInMemoryScan && currentCandidates < 3 && !procMemDenied && procMemAttempts < 2) {
            scanProcSelfMapsAndMem();
            synchronized (indexLock) {
                currentCandidates = totalCandidateCountLocked();
            }
        }

        // Layer B1: BaseDexClassLoader DexFile.entries() + findLoadedClass supplement when available
        if (allowInMemoryScan && (currentCandidates < 3 || hasInMemoryDexElements(effectiveCls))) {
            scanInMemoryDexFiles(effectiveCls);
        }

        List<String> holdersSnapshot;
        String sourceTag;
        synchronized (indexLock) {
            holdersSnapshot = snapshotPrioritizedHoldersLocked();
            sourceTag = formatSourceTagLocked();
        }

        // Layer C: Safely extract non-null static client/singleton roots from already-loaded classes
        CollectionResult raw = collectLoadedStaticRoots(holdersSnapshot, effectiveCls, this.classLookup, sourceTag);
        return new CollectionResult(
                raw.roots,
                raw.indexSource,
                raw.candidateHolders,
                raw.loadedHolders,
                raw.liveRoots,
                lastMapsDexRegions,
                lastProcMemReadOk
        );
    }

    private String formatSourceTagLocked() {
        List<String> parts = new ArrayList<>(3);
        if (usedApkDex) parts.add("apk");
        if (usedProcMemDex) parts.add("proc-mem");
        if (usedInMemDex) parts.add("inmem");
        if (parts.isEmpty()) return "none";
        if (parts.size() == 1) return parts.get(0) + "-dex";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) sb.append('+');
            sb.append(parts.get(i));
        }
        return sb.toString();
    }

    /**
     * Layer C core (package/test-accessible): resolves only already-loaded classes from
     * {@code candidateHolderNames} using {@code lookup} and reads non-null static reference fields.
     */
    public static CollectionResult collectLoadedStaticRoots(
            List<String> candidateHolderNames,
            Set<ClassLoader> classLoaders,
            ClassLookup lookup,
            String sourceTag
    ) {
        List<ObjectGraphScanner.NamedRoot> roots = new ArrayList<>();
        if (candidateHolderNames == null || candidateHolderNames.isEmpty()
                || classLoaders == null || classLoaders.isEmpty() || lookup == null) {
            return new CollectionResult(
                    roots,
                    sourceTag != null ? sourceTag : "none",
                    candidateHolderNames != null ? candidateHolderNames.size() : 0,
                    0,
                    0
            );
        }

        Set<Object> seenValues = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Class<?>> seenClasses = Collections.newSetFromMap(new IdentityHashMap<>());
        int loadedHolders = 0;

        for (String className : candidateHolderNames) {
            if (className == null || className.isEmpty()) continue;
            Class<?> cls = findLoadedAcrossLoaders(classLoaders, className, lookup);
            if (cls == null || !seenClasses.add(cls)) {
                continue;
            }
            loadedHolders++;
            extractStaticRootsFromLoadedClass(cls, roots, seenValues);
        }

        return new CollectionResult(
                roots,
                sourceTag != null ? sourceTag : "none",
                candidateHolderNames.size(),
                loadedHolders,
                roots.size()
        );
    }

    private static void extractStaticRootsFromLoadedClass(
            Class<?> cls,
            List<ObjectGraphScanner.NamedRoot> roots,
            Set<Object> seenValues
    ) {
        Field[] fields;
        try {
            fields = cls.getDeclaredFields();
        } catch (Throwable ignored) {
            return;
        }
        for (Field f : fields) {
            if (!Modifier.isStatic(f.getModifiers()) || f.isSynthetic()) {
                continue;
            }
            Class<?> ft = f.getType();
            if (ft.isPrimitive() || ObjectGraphScanner.shouldSkipNode(ft)) {
                continue;
            }
            if (!isCandidateStaticFieldType(cls, f, ft)) {
                continue;
            }
            try {
                f.setAccessible(true);
                Object val = f.get(null);
                if (val != null && !ObjectGraphScanner.shouldSkipNode(val.getClass()) && seenValues.add(val)) {
                    roots.add(new ObjectGraphScanner.NamedRoot(
                            "dex-static:" + cls.getSimpleName() + "." + f.getName(), val));
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean isCandidateStaticFieldType(Class<?> ownerCls, Field f, Class<?> ft) {
        if (isTargetClientClass(ft)) {
            return true;
        }
        if (ownerCls.isAssignableFrom(ft) || ft.isAssignableFrom(ownerCls)) {
            return true;
        }
        String fn = f.getName();
        if ("INSTANCE".equals(fn) || "sInstance".equals(fn) || "instance".equals(fn)
                || "defaultInstance".equals(fn) || "sClient".equals(fn)) {
            return true;
        }
        // Allow Object, non-framework interfaces (e.g. Call.Factory, Lazy), and non-framework holder objects
        if (ft == Object.class) {
            return true;
        }
        return !isFrameworkClassName(ft.getName());
    }

    // ---------------- Layer A: Binary DEX Header / Field / ClassDef Indexer ----------------

    private void ensureApkAndDiskDexIndexed(AppRuntimeContext context, Set<ClassLoader> classLoaders) {
        List<String> candidatePaths = new ArrayList<>();
        if (context != null) {
            Context appCtx = context.getApplicationContext();
            if (appCtx != null) {
                try {
                    ApplicationInfo ai = appCtx.getApplicationInfo();
                    if (ai != null) {
                        if (ai.sourceDir != null && !ai.sourceDir.isEmpty()) {
                            candidatePaths.add(ai.sourceDir);
                        }
                        if (ai.splitSourceDirs != null) {
                            for (String split : ai.splitSourceDirs) {
                                if (split != null && !split.isEmpty()) {
                                    candidatePaths.add(split);
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        collectDiskPathsFromClassLoaders(classLoaders, candidatePaths);

        List<String> pathsToScan = new ArrayList<>();
        synchronized (indexLock) {
            for (String p : candidatePaths) {
                if (p != null && !p.isEmpty() && !scannedArchivePaths.contains(p)) {
                    pathsToScan.add(p);
                }
            }
            if (pathsToScan.isEmpty() && apkIndexAttempted) {
                return;
            }
            apkIndexAttempted = true;
        }
        if (pathsToScan.isEmpty()) {
            return;
        }

        long deadlineNs = System.nanoTime() + MAX_APK_INDEX_TIME_MS * 1_000_000L;
        for (String path : pathsToScan) {
            if (System.nanoTime() >= deadlineNs) {
                break;
            }
            File f = new File(path);
            if (!f.isFile() || !f.canRead()) {
                synchronized (indexLock) {
                    scannedArchivePaths.add(path);
                }
                continue;
            }
            String lower = path.toLowerCase(Locale.US);
            if (lower.endsWith(".dex")) {
                indexSingleDexFile(f);
            } else if (lower.endsWith(".apk") || lower.endsWith(".jar") || lower.endsWith(".zip")) {
                indexZipArchiveDexes(f, deadlineNs);
            }
            synchronized (indexLock) {
                scannedArchivePaths.add(path);
            }
        }
    }

    private void indexSingleDexFile(File dexFile) {
        if (dexFile.length() <= 112L || dexFile.length() > MAX_DEX_BYTES) {
            return;
        }
        try (FileInputStream fis = new FileInputStream(dexFile)) {
            byte[] bytes = readAllBounded(fis, MAX_DEX_BYTES);
            if (bytes != null) {
                DexScanOutcome outcome = parseDexBytes(
                        bytes, snapshotTargetDescriptors(), snapshotInstanceHolderDescriptors());
                mergeOutcome(outcome, true);
            }
        } catch (Throwable ignored) {
        }
    }

    private void indexZipArchiveDexes(File archive, long deadlineNs) {
        try (ZipFile zip = new ZipFile(archive)) {
            List<ZipEntry> dexEntries = new ArrayList<>();
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String name = e.getName();
                if (name != null && !e.isDirectory() && name.startsWith("classes") && name.endsWith(".dex")
                        && !name.contains("/")) {
                    dexEntries.add(e);
                }
            }
            if (dexEntries.isEmpty()) {
                return;
            }
            dexEntries.sort((a, b) -> a.getName().compareTo(b.getName()));

            Set<String> targetsBefore = snapshotTargetDescriptors();
            boolean discoveredNewObfTarget = false;

            for (int i = 0; i < dexEntries.size(); i++) {
                if (System.nanoTime() >= deadlineNs) {
                    break;
                }
                ZipEntry entry = dexEntries.get(i);
                if (entry.getSize() > MAX_DEX_BYTES) continue;
                byte[] bytes;
                try (InputStream is = zip.getInputStream(entry)) {
                    bytes = readAllBounded(is, MAX_DEX_BYTES);
                }
                if (bytes == null) continue;
                DexScanOutcome outcome = parseDexBytes(
                        bytes, snapshotTargetDescriptors(), snapshotInstanceHolderDescriptors());
                if (i > 0 && !targetsBefore.containsAll(outcome.discoveredTargetDescriptors)) {
                    discoveredNewObfTarget = true;
                }
                mergeOutcome(outcome, true);
            }

            // Cross-DEX second pass ONLY if a later DEX introduced a newly discovered obfuscated
            // OkHttpClient / Retrofit descriptor that earlier DEXes might hold in static fields.
            if (discoveredNewObfTarget && dexEntries.size() > 1 && System.nanoTime() < deadlineNs) {
                Set<String> fullTargets = snapshotTargetDescriptors();
                Set<String> fullInstanceHolders = snapshotInstanceHolderDescriptors();
                for (int i = 0; i < dexEntries.size() - 1; i++) {
                    if (System.nanoTime() >= deadlineNs) break;
                    ZipEntry entry = dexEntries.get(i);
                    if (entry.getSize() > MAX_DEX_BYTES) continue;
                    byte[] bytes;
                    try (InputStream is = zip.getInputStream(entry)) {
                        bytes = readAllBounded(is, MAX_DEX_BYTES);
                    }
                    if (bytes == null) continue;
                    DexScanOutcome outcome = parseDexBytes(bytes, fullTargets, fullInstanceHolders);
                    mergeOutcome(outcome, true);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private Set<String> snapshotTargetDescriptors() {
        synchronized (indexLock) {
            return new LinkedHashSet<>(knownTargetDescriptors);
        }
    }

    private Set<String> snapshotInstanceHolderDescriptors() {
        synchronized (indexLock) {
            return new LinkedHashSet<>(knownInstanceHolderDescriptors);
        }
    }

    private void mergeOutcome(DexScanOutcome outcome, boolean fromApk) {
        if (outcome == null) return;
        synchronized (indexLock) {
            if (fromApk) usedApkDex = true;
            knownTargetDescriptors.addAll(outcome.discoveredTargetDescriptors);
            knownInstanceHolderDescriptors.addAll(outcome.instanceHolderDescriptors);
            for (String h : outcome.directStaticHolders) {
                if (totalCandidateCountLocked() < MAX_CANDIDATE_HOLDERS) {
                    cachedDirectHolders.add(h);
                }
            }
            for (String h : outcome.selfSingletonHolders) {
                if (totalCandidateCountLocked() < MAX_CANDIDATE_HOLDERS) {
                    cachedSingletonHolders.add(h);
                }
            }
            for (String h : outcome.oneHopStaticHolders) {
                if (totalCandidateCountLocked() < MAX_CANDIDATE_HOLDERS) {
                    cachedOneHopHolders.add(h);
                }
            }
        }
    }

    private int totalCandidateCountLocked() {
        return cachedDirectHolders.size() + cachedSingletonHolders.size() + cachedOneHopHolders.size();
    }

    private List<String> snapshotPrioritizedHoldersLocked() {
        LinkedHashSet<String> ordered = new LinkedHashSet<>();
        ordered.addAll(cachedDirectHolders);
        ordered.addAll(cachedSingletonHolders);
        ordered.addAll(cachedOneHopHolders);
        return new ArrayList<>(ordered);
    }

    /**
     * Parses a single binary DEX image (header, {@code string_ids}, {@code type_ids},
     * {@code field_ids}, and {@code class_defs}/{@code class_data_item}) to discover target
     * network client descriptors and their static/singleton holder classes.
     */
    public static DexScanOutcome parseDexBytes(byte[] dex) {
        return parseDexBytes(dex, EXACT_TARGET_DESCRIPTORS, Collections.emptySet());
    }

    public static DexScanOutcome parseDexBytes(byte[] dex, Set<String> seedTargetDescriptors) {
        return parseDexBytes(dex, seedTargetDescriptors, Collections.emptySet());
    }

    public static DexScanOutcome parseDexBytes(
            byte[] dex,
            Set<String> seedTargetDescriptors,
            Set<String> seedInstanceHolderDescriptors
    ) {
        Set<String> targetDescriptors = new LinkedHashSet<>(EXACT_TARGET_DESCRIPTORS);
        if (seedTargetDescriptors != null) {
            targetDescriptors.addAll(seedTargetDescriptors);
        }
        Set<String> instanceHolderDescriptors = new LinkedHashSet<>();
        if (seedInstanceHolderDescriptors != null) {
            instanceHolderDescriptors.addAll(seedInstanceHolderDescriptors);
        }
        List<String> directHolders = new ArrayList<>();
        List<String> singletonHolders = new ArrayList<>();
        List<String> oneHopHolders = new ArrayList<>();

        if (dex == null || dex.length < 112) {
            return new DexScanOutcome(targetDescriptors, instanceHolderDescriptors,
                    directHolders, singletonHolders, oneHopHolders);
        }
        // Verify magic "dex\nDDD\0" and little-endian tag 0x12345678
        if (dex[0] != 'd' || dex[1] != 'e' || dex[2] != 'x' || dex[3] != '\n' || dex[7] != 0) {
            return new DexScanOutcome(targetDescriptors, instanceHolderDescriptors,
                    directHolders, singletonHolders, oneHopHolders);
        }
        int endianTag = readIntLE(dex, 40);
        if (endianTag != 0x12345678) {
            return new DexScanOutcome(targetDescriptors, instanceHolderDescriptors,
                    directHolders, singletonHolders, oneHopHolders);
        }

        int stringIdsSize = readIntLE(dex, 56);
        int stringIdsOff = readIntLE(dex, 60);
        int typeIdsSize = readIntLE(dex, 64);
        int typeIdsOff = readIntLE(dex, 68);
        int fieldIdsSize = readIntLE(dex, 80);
        int fieldIdsOff = readIntLE(dex, 84);
        int classDefsSize = readIntLE(dex, 96);
        int classDefsOff = readIntLE(dex, 100);

        if (stringIdsSize <= 0 || typeIdsSize <= 0 || classDefsSize <= 0
                || !inBounds(dex.length, stringIdsOff, (long) stringIdsSize * 4L)
                || !inBounds(dex.length, typeIdsOff, (long) typeIdsSize * 4L)
                || (fieldIdsSize > 0 && !inBounds(dex.length, fieldIdsOff, (long) fieldIdsSize * 8L))
                || !inBounds(dex.length, classDefsOff, (long) classDefsSize * 32L)) {
            return new DexScanOutcome(targetDescriptors, instanceHolderDescriptors,
                    directHolders, singletonHolders, oneHopHolders);
        }

        // Decode only type_ids descriptors (much smaller than all strings in DEX)
        String[] typeDesc = new String[typeIdsSize];
        for (int i = 0; i < typeIdsSize; i++) {
            int strIdx = readIntLE(dex, typeIdsOff + i * 4);
            if (strIdx >= 0 && strIdx < stringIdsSize) {
                typeDesc[i] = readDexString(dex, stringIdsOff, strIdx);
            }
        }

        // Pre-index field_ids -> (classTypeIdx, fieldTypeIdx)
        int[] fieldTypeIdx = new int[Math.max(0, fieldIdsSize)];
        for (int i = 0; i < fieldIdsSize; i++) {
            fieldTypeIdx[i] = readUShortLE(dex, fieldIdsOff + i * 8 + 2);
        }

        // Pre-mark well-known type indices for O(1) lookup
        boolean[] isJdkNetType = new boolean[typeIdsSize];
        boolean[] isTargetType = new boolean[typeIdsSize];
        int listTypeIdx = -1;
        int mapTypeIdx = -1;
        int httpUrlTypeIdx = -1;
        for (int i = 0; i < typeIdsSize; i++) {
            String d = typeDesc[i];
            if (d == null) continue;
            if (DESC_LIST.equals(d)) listTypeIdx = i;
            else if (DESC_MAP.equals(d)) mapTypeIdx = i;
            else if (DESC_HTTP_URL.equals(d)) httpUrlTypeIdx = i;
            if (JDK_NET_DESCRIPTORS.contains(d)) isJdkNetType[i] = true;
            if (targetDescriptors.contains(d)) isTargetType[i] = true;
        }

        // Lightweight per-class field lists extracted once from class_data_item
        int[] classTypeIndices = new int[classDefsSize];
        int[][] classStaticFieldTypes = new int[classDefsSize][];
        int[][] classInstanceFieldTypes = new int[classDefsSize][];
        int[] cursor = new int[1];

        for (int i = 0; i < classDefsSize; i++) {
            int defOff = classDefsOff + i * 32;
            int clsIdx = readIntLE(dex, defOff);
            int classDataOff = readIntLE(dex, defOff + 24);
            classTypeIndices[i] = clsIdx;
            if (clsIdx < 0 || clsIdx >= typeIdsSize || classDataOff <= 0 || classDataOff >= dex.length) {
                continue;
            }
            String clsDesc = typeDesc[clsIdx];
            if (clsDesc == null || isFrameworkDescriptor(clsDesc)) {
                continue;
            }

            cursor[0] = classDataOff;
            int staticCount = readUleb128(dex, cursor);
            int instanceCount = readUleb128(dex, cursor);
            readUleb128(dex, cursor); // direct_methods_size
            readUleb128(dex, cursor); // virtual_methods_size
            if (staticCount < 0 || instanceCount < 0 || staticCount > 4096 || instanceCount > 4096) {
                continue;
            }

            if (staticCount > 0) {
                int[] sTypes = new int[staticCount];
                int fieldIdx = 0;
                int filled = 0;
                for (int s = 0; s < staticCount && cursor[0] < dex.length; s++) {
                    int diff = readUleb128(dex, cursor);
                    if (diff < 0) break;
                    fieldIdx += diff;
                    if (readUleb128(dex, cursor) < 0) break; // access_flags
                    if (fieldIdx >= 0 && fieldIdx < fieldIdsSize) {
                        sTypes[filled++] = fieldTypeIdx[fieldIdx];
                    }
                }
                classStaticFieldTypes[i] = (filled == staticCount) ? sTypes : Arrays.copyOf(sTypes, filled);
            }

            if (instanceCount > 0) {
                int[] iTypes = new int[instanceCount];
                int fieldIdx = 0;
                int filled = 0;
                for (int n = 0; n < instanceCount && cursor[0] < dex.length; n++) {
                    int diff = readUleb128(dex, cursor);
                    if (diff < 0) break;
                    fieldIdx += diff;
                    if (readUleb128(dex, cursor) < 0) break; // access_flags
                    if (fieldIdx >= 0 && fieldIdx < fieldIdsSize) {
                        iTypes[filled++] = fieldTypeIdx[fieldIdx];
                    }
                }
                classInstanceFieldTypes[i] = (filled == instanceCount) ? iTypes : Arrays.copyOf(iTypes, filled);
            }
        }

        // Step A1a: Detect R8-obfuscated OkHttpClient classes (>= 2 distinct JDK net/TLS types + >= 2 List fields)
        for (int i = 0; i < classDefsSize; i++) {
            int clsIdx = classTypeIndices[i];
            int[] iTypes = classInstanceFieldTypes[i];
            if (clsIdx < 0 || clsIdx >= typeIdsSize || iTypes == null || iTypes.length < 4) continue;
            String clsDesc = typeDesc[clsIdx];
            if (clsDesc == null || isExcludedObfuscatedClientDescriptor(clsDesc)) continue;
            int listFields = 0;
            int netMask = 0;
            for (int ft : iTypes) {
                if (ft == listTypeIdx) {
                    listFields++;
                } else if (ft >= 0 && ft < typeIdsSize && isJdkNetType[ft]) {
                    String td = typeDesc[ft];
                    if ("Ljavax/net/ssl/SSLSocketFactory;".equals(td)) netMask |= 1;
                    else if ("Ljavax/net/ssl/HostnameVerifier;".equals(td)) netMask |= 2;
                    else if ("Ljava/net/ProxySelector;".equals(td)) netMask |= 4;
                    else if ("Ljavax/net/SocketFactory;".equals(td)) netMask |= 8;
                }
            }
            if (listFields >= 2 && Integer.bitCount(netMask) >= 2) {
                isTargetType[clsIdx] = true;
                targetDescriptors.add(clsDesc);
            }
        }

        // Step A1b: Detect R8-obfuscated Retrofit classes (target/HttpUrl field + Map + >= 2 List fields)
        for (int i = 0; i < classDefsSize; i++) {
            int clsIdx = classTypeIndices[i];
            int[] iTypes = classInstanceFieldTypes[i];
            if (clsIdx < 0 || clsIdx >= typeIdsSize || iTypes == null || iTypes.length < 4 || isTargetType[clsIdx]) {
                continue;
            }
            int listFields = 0;
            boolean hasMap = false;
            boolean hasClientOrUrl = false;
            for (int ft : iTypes) {
                if (ft == listTypeIdx) listFields++;
                else if (ft == mapTypeIdx) hasMap = true;
                else if (ft == httpUrlTypeIdx || (ft >= 0 && ft < typeIdsSize && isTargetType[ft])) {
                    hasClientOrUrl = true;
                }
            }
            if (hasMap && listFields >= 2 && hasClientOrUrl) {
                isTargetType[clsIdx] = true;
                targetDescriptors.add(typeDesc[clsIdx]);
            }
        }

        // Step A2: Identify Priority 1 (direct static holders), Priority 2 (self-singleton holders),
        // and classes holding target client instance fields (for Priority 3 one-hop static wrappers).
        boolean[] holdsTargetInstance = new boolean[typeIdsSize];
        for (int i = 0; i < typeIdsSize; i++) {
            String d = typeDesc[i];
            if (d != null && instanceHolderDescriptors.contains(d)) {
                holdsTargetInstance[i] = true;
            }
        }
        Set<String> directSet = new LinkedHashSet<>();
        Set<String> singletonSet = new LinkedHashSet<>();

        for (int i = 0; i < classDefsSize; i++) {
            int clsIdx = classTypeIndices[i];
            if (clsIdx < 0 || clsIdx >= typeIdsSize) continue;
            String clsDesc = typeDesc[clsIdx];
            if (clsDesc == null || isFrameworkDescriptor(clsDesc) || isTargetType[clsIdx]) continue;

            int[] sTypes = classStaticFieldTypes[i];
            int[] iTypes = classInstanceFieldTypes[i];

            boolean hasDirectStaticTarget = false;
            boolean hasSelfStatic = false;
            if (sTypes != null) {
                for (int ft : sTypes) {
                    if (ft >= 0 && ft < typeIdsSize && isTargetType[ft]) {
                        hasDirectStaticTarget = true;
                    }
                    if (ft == clsIdx) {
                        hasSelfStatic = true;
                    }
                }
            }

            boolean hasInstanceTarget = false;
            if (iTypes != null) {
                for (int ft : iTypes) {
                    if (ft >= 0 && ft < typeIdsSize && isTargetType[ft]) {
                        hasInstanceTarget = true;
                        break;
                    }
                }
            }
            if (hasInstanceTarget) {
                holdsTargetInstance[clsIdx] = true;
                instanceHolderDescriptors.add(clsDesc);
            }

            if (hasDirectStaticTarget) {
                directSet.add(descriptorToClassName(clsDesc));
            } else if (hasInstanceTarget && hasSelfStatic) {
                singletonSet.add(descriptorToClassName(clsDesc));
            }
        }

        // Priority 3: 1-hop static wrapper (class P has a static field pointing to instance holder H,
        // including nested $SingletonHolder classes)
        Set<String> oneHopSet = new LinkedHashSet<>();
        for (int i = 0; i < classDefsSize; i++) {
            int clsIdx = classTypeIndices[i];
            int[] sTypes = classStaticFieldTypes[i];
            if (clsIdx < 0 || clsIdx >= typeIdsSize || sTypes == null) continue;
            String clsDesc = typeDesc[clsIdx];
            if (clsDesc == null || isFrameworkDescriptor(clsDesc) || isTargetType[clsIdx]) continue;
            String binaryName = descriptorToClassName(clsDesc);
            if (directSet.contains(binaryName) || singletonSet.contains(binaryName)) continue;

            for (int ft : sTypes) {
                if (ft >= 0 && ft < typeIdsSize && holdsTargetInstance[ft]) {
                    oneHopSet.add(binaryName);
                    break;
                }
            }
        }

        directHolders.addAll(directSet);
        singletonHolders.addAll(singletonSet);
        oneHopHolders.addAll(oneHopSet);
        return new DexScanOutcome(targetDescriptors, instanceHolderDescriptors,
                directHolders, singletonHolders, oneHopHolders);
    }

    private static boolean isExcludedObfuscatedClientDescriptor(String desc) {
        return desc.endsWith("$Builder;")
                || desc.endsWith("Builder;")
                || desc.endsWith("/Address;")
                || "LAddress;".equals(desc);
    }

    // ---------------- Layer B: ClassLoader.toString() + /proc/self/maps & /proc/self/mem + DexFile ----------------

    /**
     * Extracts on-disk {@code .apk}/{@code .jar}/{@code .zip}/{@code .dex} paths from the public
     * {@code BaseDexClassLoader.toString()} output without accessing any hidden API fields.
     */
    public static List<String> extractPathsFromClassLoaderToString(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return out;
        }
        Set<String> seen = new LinkedHashSet<>();
        int idx = 0;
        while (idx < text.length()) {
            int open = text.indexOf('"', idx);
            if (open < 0) break;
            int close = text.indexOf('"', open + 1);
            if (close < 0) break;
            String candidate = text.substring(open + 1, close).trim();
            idx = close + 1;
            if (candidate.startsWith("/") && isArchiveOrDexPath(candidate) && seen.add(candidate)) {
                out.add(candidate);
            }
        }
        return out;
    }

    private static boolean isArchiveOrDexPath(String path) {
        String lower = path.toLowerCase(Locale.US);
        return lower.endsWith(".apk")
                || lower.endsWith(".dex")
                || lower.endsWith(".jar")
                || lower.endsWith(".zip");
    }

    /**
     * Parses one line from {@code /proc/self/maps} and classifies whether it is a readable
     * anonymous/memfd DEX region or a readable on-disk {@code /data/} DEX/APK mapping.
     */
    public static MapsRegion parseMapsLine(String line) {
        if (line == null || line.isEmpty()) {
            return null;
        }
        int dash = line.indexOf('-');
        int sp1 = line.indexOf(' ');
        if (dash <= 0 || sp1 <= dash) {
            return null;
        }
        long startAddr;
        long endAddr;
        try {
            startAddr = Long.parseLong(line.substring(0, dash), 16);
            endAddr = Long.parseLong(line.substring(dash + 1, sp1), 16);
        } catch (NumberFormatException ignored) {
            return null;
        }
        if (startAddr < 0L || endAddr <= startAddr) {
            return null;
        }

        // Parse permissions token (field 2)
        int pStart = sp1 + 1;
        while (pStart < line.length() && line.charAt(pStart) == ' ') pStart++;
        int pEnd = line.indexOf(' ', pStart);
        if (pEnd <= pStart) {
            return null;
        }
        String perms = line.substring(pStart, pEnd);
        if (perms.isEmpty() || perms.charAt(0) != 'r') {
            return null;
        }

        // Skip offset, dev, inode (fields 3, 4, 5) to locate optional pathname (field 6)
        int pos = pEnd;
        for (int field = 0; field < 3; field++) {
            while (pos < line.length() && line.charAt(pos) == ' ') pos++;
            int nextSp = line.indexOf(' ', pos);
            if (nextSp < 0) {
                pos = line.length();
                break;
            }
            pos = nextSp;
        }
        while (pos < line.length() && line.charAt(pos) == ' ') pos++;
        String path = (pos < line.length()) ? line.substring(pos).trim() : "";
        long size = endAddr - startAddr;

        if (path.isEmpty()) {
            boolean isUnnamedAnon = startAddr > 0L
                    && size >= MIN_UNNAMED_ANON_BYTES
                    && size <= MAX_SINGLE_MAPS_DEX_BYTES;
            return new MapsRegion(
                    startAddr,
                    endAddr,
                    perms,
                    "",
                    isUnnamedAnon ? MapsRegion.KIND_UNNAMED_ANON : MapsRegion.KIND_NONE
            );
        }

        String lower = path.toLowerCase(Locale.US);

        boolean excluded = lower.contains("jit-cache")
                || lower.contains("jit-zygote-cache")
                || lower.contains("webview")
                || lower.endsWith(".so")
                || lower.contains(".so ")
                || lower.startsWith("/system/")
                || lower.startsWith("/apex/")
                || lower.startsWith("/vendor/")
                || lower.startsWith("/product/")
                || lower.startsWith("/data/adb/");
        if (excluded) {
            return new MapsRegion(startAddr, endAddr, perms, path, MapsRegion.KIND_NONE);
        }

        boolean isAnonDex = size >= MIN_MAPS_DEX_BYTES
                && size <= MAX_SINGLE_MAPS_DEX_BYTES
                && (path.contains("dalvik-DEX")
                    || path.contains("dalvik-classes")
                    || lower.contains("dalvik-dex")
                    || path.startsWith("/memfd:"));

        boolean isOnDiskDataDex = !isAnonDex
                && path.startsWith("/data/")
                && isArchiveOrDexPath(path);

        int kind = isAnonDex
                ? MapsRegion.KIND_NAMED_ANON_DEX
                : (isOnDiskDataDex ? MapsRegion.KIND_ON_DISK_DEX : MapsRegion.KIND_NONE);
        return new MapsRegion(startAddr, endAddr, perms, path, kind);
    }

    private void scanProcSelfMapsAndMem() {
        procMemAttempts++;
        List<MapsRegion> namedAnonRegions = new ArrayList<>();
        List<MapsRegion> unnamedAnonRegions = new ArrayList<>();
        List<String> diskPaths = new ArrayList<>();
        Set<String> seenDiskPaths = new HashSet<>();

        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/self/maps"))) {
            String line;
            while ((line = reader.readLine()) != null) {
                MapsRegion region = parseMapsLine(line);
                if (region == null) continue;
                if (region.isAnonDex) {
                    namedAnonRegions.add(region);
                } else if (region.isUnnamedAnon) {
                    unnamedAnonRegions.add(region);
                } else if (region.isOnDiskDataDex && seenDiskPaths.add(region.path)) {
                    diskPaths.add(region.path);
                }
            }
        } catch (Throwable ignored) {
            return;
        }

        // First feed any newly discovered on-disk /data/ DEX/APK mappings into Layer A
        long deadlineNs = System.nanoTime() + MAX_PROC_MEM_TIME_MS * 1_000_000L;
        for (String p : diskPaths) {
            if (System.nanoTime() >= deadlineNs) break;
            boolean alreadyScanned;
            synchronized (indexLock) {
                alreadyScanned = scannedArchivePaths.contains(p);
            }
            if (alreadyScanned) continue;
            File f = new File(p);
            if (f.isFile() && f.canRead()) {
                String lower = p.toLowerCase(Locale.US);
                if (lower.endsWith(".dex")) {
                    indexSingleDexFile(f);
                } else {
                    indexZipArchiveDexes(f, deadlineNs);
                }
            }
            synchronized (indexLock) {
                scannedArchivePaths.add(p);
            }
        }

        // Prioritize named dalvik-DEX / memfd mappings first, then unnamed anonymous mappings
        // (sorted largest-first so multi-MiB unpacked DEXes are probed ahead of small buffers).
        namedAnonRegions.sort((a, b) -> Long.compare(b.size, a.size));
        unnamedAnonRegions.sort((a, b) -> Long.compare(b.size, a.size));
        List<MapsRegion> candidateRegions = new ArrayList<>(namedAnonRegions.size() + unnamedAnonRegions.size());
        candidateRegions.addAll(namedAnonRegions);
        candidateRegions.addAll(unnamedAnonRegions);

        if (totalConfirmedProcMemDexes == 0) {
            lastMapsDexRegions = namedAnonRegions.size();
        }
        if (candidateRegions.isEmpty()) {
            return;
        }

        long totalReadBytes = 0L;
        int probedRegions = 0;
        int confirmedDexes = 0;
        byte[] header = new byte[112];
        Set<String> targetsBefore = snapshotTargetDescriptors();
        Set<String> instanceHoldersBefore = snapshotInstanceHolderDescriptors();
        boolean discoveredNewObfTarget = false;
        boolean discoveredNewInstanceHolder = false;
        List<long[]> confirmedDexSlices = new ArrayList<>(); // { addr, availableBytes }

        try (RandomAccessFile mem = new RandomAccessFile("/proc/self/mem", "r")) {
            lastProcMemReadOk = true;
            for (MapsRegion region : candidateRegions) {
                if (probedRegions >= MAX_PROC_MEM_PROBED_REGIONS
                        || confirmedDexes >= MAX_PROC_MEM_CONFIRMED_DEXES
                        || totalReadBytes >= MAX_TOTAL_PROC_MEM_READ_BYTES
                        || System.nanoTime() >= deadlineNs) {
                    break;
                }
                boolean alreadyDone;
                synchronized (indexLock) {
                    alreadyDone = scannedProcMemAddrs.contains(region.startAddr);
                }
                if (alreadyDone) continue;
                probedRegions++;

                boolean regionHadDex = false;
                long offsetInRegion = 0L;
                while (offsetInRegion + 112L <= region.size
                        && confirmedDexes < MAX_PROC_MEM_CONFIRMED_DEXES
                        && totalReadBytes < MAX_TOTAL_PROC_MEM_READ_BYTES
                        && System.nanoTime() < deadlineNs) {
                    long curAddr = region.startAddr + offsetInRegion;
                    long avail = region.size - offsetInRegion;
                    try {
                        mem.seek(curAddr);
                        mem.readFully(header, 0, 112);
                    } catch (Throwable ignored) {
                        break;
                    }
                    DexHeaderProbe probe = probeDexHeader(header, avail, MIN_PROC_MEM_DEX_FILE_BYTES);
                    if (probe == null) {
                        break;
                    }
                    if (totalReadBytes + probe.fileSize > MAX_TOTAL_PROC_MEM_READ_BYTES) {
                        break;
                    }
                    byte[] dexBytes = readAndReconstructDexFromProcMem(mem, header, probe);
                    if (dexBytes == null) {
                        break;
                    }
                    regionHadDex = true;
                    confirmedDexes++;
                    totalReadBytes += probe.fileSize;
                    confirmedDexSlices.add(new long[]{curAddr, avail});

                    DexScanOutcome outcome = parseDexBytes(
                            dexBytes, snapshotTargetDescriptors(), snapshotInstanceHolderDescriptors());
                    if (confirmedDexes > 1) {
                        if (!targetsBefore.containsAll(outcome.discoveredTargetDescriptors)) {
                            discoveredNewObfTarget = true;
                        }
                        if (!instanceHoldersBefore.containsAll(outcome.instanceHolderDescriptors)) {
                            discoveredNewInstanceHolder = true;
                        }
                    }
                    mergeOutcome(outcome, false);
                    synchronized (indexLock) {
                        usedProcMemDex = true;
                    }

                    // Advance 4-byte aligned in case multiple DEXes are packed back-to-back in one region
                    long nextOff = (offsetInRegion + probe.rawReadBytes + 3L) & ~3L;
                    if (nextOff <= offsetInRegion) break;
                    offsetInRegion = nextOff;
                }

                if (regionHadDex) {
                    synchronized (indexLock) {
                        scannedProcMemAddrs.add(region.startAddr);
                    }
                }
            }

            // Cross-DEX second pass ONLY when a later region introduced a newly discovered
            // obfuscated client descriptor, OR pass 1 found instance-holder types but 0 static wrappers.
            int holdersAfterPass1;
            synchronized (indexLock) {
                holdersAfterPass1 = totalCandidateCountLocked();
            }
            boolean runSecondPass = confirmedDexSlices.size() > 1
                    && (discoveredNewObfTarget || (holdersAfterPass1 == 0 && discoveredNewInstanceHolder));
            if (runSecondPass && totalReadBytes < MAX_TOTAL_PROC_MEM_READ_BYTES && System.nanoTime() < deadlineNs) {
                Set<String> fullTargets = snapshotTargetDescriptors();
                Set<String> fullInstanceHolders = snapshotInstanceHolderDescriptors();
                for (int i = 0; i < confirmedDexSlices.size() - 1; i++) {
                    if (totalReadBytes >= MAX_TOTAL_PROC_MEM_READ_BYTES || System.nanoTime() >= deadlineNs) {
                        break;
                    }
                    long[] slice = confirmedDexSlices.get(i);
                    try {
                        mem.seek(slice[0]);
                        mem.readFully(header, 0, 112);
                    } catch (Throwable ignored) {
                        continue;
                    }
                    DexHeaderProbe probe = probeDexHeader(header, slice[1], MIN_PROC_MEM_DEX_FILE_BYTES);
                    if (probe == null || totalReadBytes + probe.fileSize > MAX_TOTAL_PROC_MEM_READ_BYTES) {
                        continue;
                    }
                    byte[] dexBytes = readAndReconstructDexFromProcMem(mem, header, probe);
                    if (dexBytes == null) continue;
                    totalReadBytes += probe.fileSize;
                    DexScanOutcome outcome = parseDexBytes(dexBytes, fullTargets, fullInstanceHolders);
                    mergeOutcome(outcome, false);
                }
            }

            totalConfirmedProcMemDexes += confirmedDexes;
            if (totalConfirmedProcMemDexes > 0) {
                lastMapsDexRegions = totalConfirmedProcMemDexes;
            }
        } catch (Throwable e) {
            procMemDenied = true;
            lastProcMemReadOk = false;
            if (procMemWarned.compareAndSet(false, true)) {
                RuntimeLogger.i("DexStaticHolderIndexer /proc/self/mem unavailable: "
                        + e.getClass().getSimpleName());
            }
        }
    }

    /**
     * Probes a 112-byte header buffer for standard, 4-byte stripped-prefix, or erased-magic DEX
     * layouts, validating section table bounds before any full-image allocation.
     */
    public static DexHeaderProbe probeDexHeader(byte[] hdr, long availableRegionBytes) {
        return probeDexHeader(hdr, availableRegionBytes, 112);
    }

    public static DexHeaderProbe probeDexHeader(byte[] hdr, long availableRegionBytes, int minFileSize) {
        if (hdr == null || hdr.length < 108 || availableRegionBytes < 108L) {
            return null;
        }
        int effectiveMin = Math.max(112, minFileSize);

        // Layout 1: Standard DEX header at offset 0 ("dex\n0..\0")
        if (hdr.length >= 112
                && hdr[0] == 'd' && hdr[1] == 'e' && hdr[2] == 'x' && hdr[3] == '\n'
                && hdr[4] == '0' && hdr[7] == 0
                && readIntLE(hdr, 36) == 0x70
                && readIntLE(hdr, 40) == 0x12345678) {
            int fsize = readIntLE(hdr, 32);
            if (fsize >= effectiveMin
                    && (long) fsize <= availableRegionBytes
                    && (long) fsize <= MAX_SINGLE_MAPS_DEX_BYTES
                    && validateHeaderSections(hdr, 0, fsize)) {
                return new DexHeaderProbe(DexHeaderProbe.LAYOUT_STANDARD, fsize, fsize);
            }
        }

        // Layout 2: 4-byte stripped "dex\n" prefix (version "035\0".."041\0" at offset 0)
        boolean validStrippedVersion = hdr[0] == '0'
                && ((hdr[1] == '3' && hdr[2] >= '5' && hdr[2] <= '9')
                    || (hdr[1] == '4' && hdr[2] >= '0' && hdr[2] <= '9'))
                && hdr[3] == 0;
        if (validStrippedVersion
                && readIntLE(hdr, 32) == 0x70
                && readIntLE(hdr, 36) == 0x12345678) {
            int fsize = readIntLE(hdr, 28);
            if (fsize >= effectiveMin
                    && fsize > 4
                    && (long) fsize <= availableRegionBytes + 4L
                    && (long) fsize <= MAX_SINGLE_MAPS_DEX_BYTES
                    && validateHeaderSections(hdr, -4, fsize)) {
                return new DexHeaderProbe(DexHeaderProbe.LAYOUT_STRIPPED_PREFIX_4, fsize, fsize - 4);
            }
        }

        // Layout 3: Erased/zeroed 8-byte magic in-place at offset 0 (intact header_size/endian/sections)
        if (hdr.length >= 112
                && readIntLE(hdr, 36) == 0x70
                && readIntLE(hdr, 40) == 0x12345678) {
            int fsize = readIntLE(hdr, 32);
            if (fsize >= effectiveMin
                    && (long) fsize <= availableRegionBytes
                    && (long) fsize <= MAX_SINGLE_MAPS_DEX_BYTES
                    && validateHeaderSections(hdr, 0, fsize)) {
                return new DexHeaderProbe(DexHeaderProbe.LAYOUT_ERASED_MAGIC, fsize, fsize);
            }
        }

        return null;
    }

    private static boolean validateHeaderSections(byte[] hdr, int shift, int fsize) {
        int stringIdsSize = readIntLE(hdr, 56 + shift);
        int stringIdsOff = readIntLE(hdr, 60 + shift);
        int typeIdsSize = readIntLE(hdr, 64 + shift);
        int typeIdsOff = readIntLE(hdr, 68 + shift);
        int fieldIdsSize = readIntLE(hdr, 80 + shift);
        int fieldIdsOff = readIntLE(hdr, 84 + shift);
        int classDefsSize = readIntLE(hdr, 96 + shift);
        int classDefsOff = readIntLE(hdr, 100 + shift);

        if (stringIdsSize <= 0 || typeIdsSize <= 0 || classDefsSize <= 0 || fieldIdsSize < 0) {
            return false;
        }
        if (stringIdsOff < 112 || typeIdsOff < 112 || classDefsOff < 112) {
            return false;
        }
        if (fieldIdsSize > 0 && fieldIdsOff < 112) {
            return false;
        }
        return inBounds(fsize, stringIdsOff, (long) stringIdsSize * 4L)
                && inBounds(fsize, typeIdsOff, (long) typeIdsSize * 4L)
                && (fieldIdsSize == 0 || inBounds(fsize, fieldIdsOff, (long) fieldIdsSize * 8L))
                && inBounds(fsize, classDefsOff, (long) classDefsSize * 32L);
    }

    /**
     * Reconstructs a standard DEX byte image from raw bytes matching {@code probe}.
     */
    public static byte[] reconstructDexBytes(byte[] rawBytes, DexHeaderProbe probe) {
        if (rawBytes == null || probe == null || probe.fileSize < 112
                || probe.rawReadBytes <= 0 || rawBytes.length < probe.rawReadBytes) {
            return null;
        }
        if (probe.layout == DexHeaderProbe.LAYOUT_STANDARD) {
            return Arrays.copyOf(rawBytes, probe.fileSize);
        }
        if (probe.layout == DexHeaderProbe.LAYOUT_STRIPPED_PREFIX_4) {
            byte[] out = new byte[probe.fileSize];
            out[0] = 'd';
            out[1] = 'e';
            out[2] = 'x';
            out[3] = '\n';
            System.arraycopy(rawBytes, 0, out, 4, probe.rawReadBytes);
            return out;
        }
        if (probe.layout == DexHeaderProbe.LAYOUT_ERASED_MAGIC) {
            byte[] out = Arrays.copyOf(rawBytes, probe.fileSize);
            patchStandardMagic(out);
            return out;
        }
        return null;
    }

    private static byte[] readAndReconstructDexFromProcMem(
            RandomAccessFile mem,
            byte[] alreadyReadHeader,
            DexHeaderProbe probe
    ) {
        try {
            byte[] out = new byte[probe.fileSize];
            if (probe.layout == DexHeaderProbe.LAYOUT_STRIPPED_PREFIX_4) {
                out[0] = 'd';
                out[1] = 'e';
                out[2] = 'x';
                out[3] = '\n';
                int copied = Math.min(alreadyReadHeader.length, probe.rawReadBytes);
                System.arraycopy(alreadyReadHeader, 0, out, 4, copied);
                int remaining = probe.rawReadBytes - copied;
                if (remaining > 0) {
                    mem.readFully(out, 4 + copied, remaining);
                }
                return out;
            }
            int copied = Math.min(alreadyReadHeader.length, probe.fileSize);
            System.arraycopy(alreadyReadHeader, 0, out, 0, copied);
            int remaining = probe.fileSize - copied;
            if (remaining > 0) {
                mem.readFully(out, copied, remaining);
            }
            if (probe.layout == DexHeaderProbe.LAYOUT_ERASED_MAGIC) {
                patchStandardMagic(out);
            }
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void patchStandardMagic(byte[] dex) {
        dex[0] = 'd';
        dex[1] = 'e';
        dex[2] = 'x';
        dex[3] = '\n';
        dex[4] = '0';
        dex[5] = '3';
        dex[6] = '5';
        dex[7] = 0;
    }

    private static void collectDiskPathsFromClassLoaders(Set<ClassLoader> classLoaders, List<String> outPaths) {
        Set<String> seen = new HashSet<>(outPaths);
        // 1. Public API path extraction via BaseDexClassLoader.toString() (zero hidden APIs)
        Set<Object> visitedCl = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ClassLoader rootCl : classLoaders) {
            int depth = 0;
            for (ClassLoader cl = rootCl; cl != null && depth < MAX_CLASSLOADER_DEPTH; cl = cl.getParent(), depth++) {
                if (!visitedCl.add(cl)) continue;
                try {
                    for (String p : extractPathsFromClassLoaderToString(cl.toString())) {
                        if (seen.add(p)) {
                            outPaths.add(p);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        // 2. Best-effort reflection on pathList.dexElements when permitted
        for (Object elem : collectDexElements(classLoaders)) {
            if (elem == null) continue;
            String path = extractElementFilePath(elem);
            if (path != null && !path.isEmpty() && seen.add(path)) {
                outPaths.add(path);
            }
        }
    }

    private static boolean hasInMemoryDexElements(Set<ClassLoader> classLoaders) {
        for (Object elem : collectDexElements(classLoaders)) {
            if (elem == null) continue;
            Object dexFile = AppRuntimeContext.getFieldValue(elem, "dexFile");
            if (dexFile != null) {
                String path = extractElementFilePath(elem);
                if (path == null || path.isEmpty() || !(new File(path).isFile())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<Object> collectDexElements(Set<ClassLoader> classLoaders) {
        List<Object> elements = new ArrayList<>();
        Set<Object> visitedCl = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ClassLoader rootCl : classLoaders) {
            int depth = 0;
            for (ClassLoader cl = rootCl; cl != null && depth < MAX_CLASSLOADER_DEPTH; cl = cl.getParent(), depth++) {
                if (!visitedCl.add(cl)) continue;
                Object pathList = AppRuntimeContext.getFieldValue(cl, "pathList");
                if (pathList == null) continue;
                Object dexElements = AppRuntimeContext.getFieldValue(pathList, "dexElements");
                if (dexElements == null || !dexElements.getClass().isArray()) continue;
                int len = Array.getLength(dexElements);
                for (int i = 0; i < len; i++) {
                    Object elem = Array.get(dexElements, i);
                    if (elem != null) elements.add(elem);
                }
            }
        }
        return elements;
    }

    private static String extractElementFilePath(Object elem) {
        Object pathObj = AppRuntimeContext.getFieldValue(elem, "path");
        if (pathObj instanceof File) {
            return ((File) pathObj).getAbsolutePath();
        }
        Object fileObj = AppRuntimeContext.getFieldValue(elem, "file");
        if (fileObj instanceof File) {
            return ((File) fileObj).getAbsolutePath();
        }
        Object dexFile = AppRuntimeContext.getFieldValue(elem, "dexFile");
        if (dexFile != null) {
            Object fn = AppRuntimeContext.getFieldValue(dexFile, "mFileName");
            if (fn instanceof String && !((String) fn).isEmpty()) {
                return (String) fn;
            }
        }
        return null;
    }

    private void scanInMemoryDexFiles(Set<ClassLoader> classLoaders) {
        if (classLoaders == null || classLoaders.isEmpty()) return;
        List<Object> dexFiles = new ArrayList<>();
        Set<Object> seenDexFiles = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Object elem : collectDexElements(classLoaders)) {
            Object df = AppRuntimeContext.getFieldValue(elem, "dexFile");
            if (df != null && seenDexFiles.add(df)) {
                dexFiles.add(df);
            }
        }
        if (dexFiles.isEmpty()) return;

        long deadlineNs = System.nanoTime() + MAX_INMEM_SCAN_TIME_MS * 1_000_000L;
        int entriesScanned = 0;
        Map<Class<?>, Boolean> structuralClientCache = new HashMap<>();

        for (Object dexFile : dexFiles) {
            if (entriesScanned >= MAX_INMEM_ENTRIES || System.nanoTime() >= deadlineNs) {
                break;
            }
            Object rawEnum = AppRuntimeContext.invokeNoArg(dexFile, "entries");
            if (!(rawEnum instanceof Enumeration)) {
                continue;
            }
            Enumeration<?> en = (Enumeration<?>) rawEnum;
            while (entriesScanned < MAX_INMEM_ENTRIES && System.nanoTime() < deadlineNs) {
                boolean hasMore;
                try {
                    hasMore = en.hasMoreElements();
                } catch (Throwable ignored) {
                    break;
                }
                if (!hasMore) break;
                Object nextObj;
                try {
                    nextObj = en.nextElement();
                } catch (Throwable ignored) {
                    break;
                }
                entriesScanned++;
                if (!(nextObj instanceof String)) continue;
                String className = (String) nextObj;
                if (shouldSkipEntryClassName(className) || checkedNonHolderLoadedClasses.contains(className)) {
                    continue;
                }

                // Strictly zero class loading & zero <clinit>: inspect ONLY classes already in ART ClassTable.
                Class<?> loaded = findLoadedAcrossLoaders(classLoaders, className, this.classLookup);
                if (loaded == null) {
                    continue;
                }

                int holderKind = classifyLoadedHolderClass(loaded, structuralClientCache);
                if (holderKind == 1) {
                    synchronized (indexLock) {
                        usedInMemDex = true;
                        if (totalCandidateCountLocked() < MAX_CANDIDATE_HOLDERS) {
                            cachedDirectHolders.add(className);
                        }
                    }
                } else if (holderKind == 2) {
                    synchronized (indexLock) {
                        usedInMemDex = true;
                        if (totalCandidateCountLocked() < MAX_CANDIDATE_HOLDERS) {
                            cachedSingletonHolders.add(className);
                        }
                    }
                } else {
                    checkedNonHolderLoadedClasses.add(className);
                }
            }
        }
    }

    /**
     * Classifies an already-loaded class strictly by declared field types (NEVER invoking Field.get):
     * returns 1 for direct static client holder, 2 for self-singleton client holder, 0 otherwise.
     */
    static int classifyLoadedHolderClass(Class<?> cls, Map<Class<?>, Boolean> clientClassCache) {
        if (cls == null || cls.isInterface() || cls.isEnum() || cls.isPrimitive() || cls.isArray()) {
            return 0;
        }
        if (isTargetClientClassCached(cls, clientClassCache)) {
            return 0;
        }
        Field[] fields;
        try {
            fields = cls.getDeclaredFields();
        } catch (Throwable ignored) {
            return 0;
        }

        boolean hasStaticTarget = false;
        boolean hasInstanceTarget = false;
        boolean hasSelfStatic = false;

        for (Field f : fields) {
            if (f.isSynthetic()) continue;
            Class<?> ft = f.getType();
            if (ft.isPrimitive()) continue;
            boolean isStatic = Modifier.isStatic(f.getModifiers());
            if (isStatic) {
                if (isTargetClientClassCached(ft, clientClassCache)) {
                    hasStaticTarget = true;
                } else if (cls.isAssignableFrom(ft) || ft.isAssignableFrom(cls)
                        || "INSTANCE".equals(f.getName()) || "sInstance".equals(f.getName())
                        || "instance".equals(f.getName()) || "defaultInstance".equals(f.getName())) {
                    hasSelfStatic = true;
                }
            } else {
                if (isTargetClientClassCached(ft, clientClassCache)) {
                    hasInstanceTarget = true;
                }
            }
        }

        if (hasStaticTarget) return 1;
        if (hasInstanceTarget && hasSelfStatic) return 2;
        return 0;
    }

    private static boolean isTargetClientClassCached(Class<?> cls, Map<Class<?>, Boolean> cache) {
        if (cls == null) return false;
        Boolean cached = cache != null ? cache.get(cls) : null;
        if (cached != null) return cached;
        boolean matched = isTargetClientClass(cls);
        if (cache != null) cache.put(cls, matched);
        return matched;
    }

    static boolean isTargetClientClass(Class<?> cls) {
        if (cls == null || cls.isPrimitive() || cls.isArray() || cls.isEnum()) {
            return false;
        }
        String name = cls.getName();
        if (EXACT_TARGET_CLASS_NAMES.contains(name)) {
            return true;
        }
        if (isFrameworkClassName(name)) {
            return false;
        }
        if (isLikelyOkHttpClientClass(cls) || isLikelyRetrofitClass(cls)) {
            return true;
        }
        // Check if interface is Call.Factory-like (single abstract 1-arg method returning non-JDK object)
        return false;
    }

    private static boolean isLikelyOkHttpClientClass(Class<?> cls) {
        String name = cls.getName();
        if (name.endsWith("$Builder") || name.endsWith("Builder")
                || name.endsWith(".Address") || "Address".equals(name)) {
            return false;
        }
        int listFields = 0;
        int netMask = 0;
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            Field[] fields;
            try {
                fields = c.getDeclaredFields();
            } catch (Throwable ignored) {
                continue;
            }
            for (Field f : fields) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                Class<?> ft = f.getType();
                if (List.class.isAssignableFrom(ft)) listFields++;
                else if (SSLSocketFactory.class.isAssignableFrom(ft)) netMask |= 1;
                else if (HostnameVerifier.class.isAssignableFrom(ft)) netMask |= 2;
                else if (ProxySelector.class.isAssignableFrom(ft)) netMask |= 4;
                else if (SocketFactory.class.isAssignableFrom(ft)) netMask |= 8;
            }
        }
        return listFields >= 2 && Integer.bitCount(netMask) >= 2;
    }

    private static boolean isLikelyRetrofitClass(Class<?> cls) {
        int listFields = 0;
        boolean hasMap = false;
        boolean hasCreateClassMethod = false;
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    Class<?> ft = f.getType();
                    if (List.class.isAssignableFrom(ft)) listFields++;
                    else if (Map.class.isAssignableFrom(ft)) hasMap = true;
                }
                for (Method m : c.getDeclaredMethods()) {
                    if (!Modifier.isStatic(m.getModifiers())
                            && m.getParameterTypes().length == 1
                            && m.getParameterTypes()[0] == Class.class
                            && m.getReturnType() != void.class
                            && !m.getReturnType().isPrimitive()) {
                        hasCreateClassMethod = true;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return hasMap && listFields >= 2 && hasCreateClassMethod;
    }

    // ---------------- Safe ClassLoader.findLoadedClass Reflection Helper ----------------

    private static Class<?> findLoadedAcrossLoaders(
            Set<ClassLoader> classLoaders,
            String binaryName,
            ClassLookup lookup
    ) {
        Set<ClassLoader> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ClassLoader rootCl : classLoaders) {
            int depth = 0;
            for (ClassLoader cl = rootCl; cl != null && depth < MAX_CLASSLOADER_DEPTH; cl = cl.getParent(), depth++) {
                if (!visited.add(cl)) continue;
                try {
                    Class<?> found = lookup.findLoaded(cl, binaryName);
                    if (found != null) {
                        return found;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    /**
     * Bounded, strictly zero-{@code <clinit>} lookup of already-loaded classes whose binary name
     * begins with {@code packagePrefix}, by inspecting {@code BaseDexClassLoader.pathList}
     * {@code dexElements[].dexFile.entries()} and checking {@link #findLoadedClassDefault}.
     */
    public static List<Class<?>> findLoadedClassesWithPrefix(
            ClassLoader rootCl,
            String packagePrefix,
            int maxResults,
            long maxTimeMs
    ) {
        if (rootCl == null || packagePrefix == null || packagePrefix.isEmpty() || maxResults <= 0) {
            return Collections.emptyList();
        }
        Set<ClassLoader> loaders = Collections.newSetFromMap(new IdentityHashMap<>());
        loaders.add(rootCl);
        List<Object> elements = collectDexElements(loaders);
        if (elements.isEmpty()) {
            return Collections.emptyList();
        }

        List<Object> dexFiles = new ArrayList<>();
        Set<Object> seenDexFiles = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Object elem : elements) {
            Object df = AppRuntimeContext.getFieldValue(elem, "dexFile");
            if (df != null && seenDexFiles.add(df)) {
                dexFiles.add(df);
            }
        }
        if (dexFiles.isEmpty()) {
            return Collections.emptyList();
        }

        List<Class<?>> out = new ArrayList<>();
        Set<Class<?>> seenClasses = Collections.newSetFromMap(new IdentityHashMap<>());
        long deadlineNs = maxTimeMs > 0L ? (System.nanoTime() + maxTimeMs * 1_000_000L) : 0L;
        int entriesScanned = 0;

        for (Object dexFile : dexFiles) {
            if (out.size() >= maxResults || entriesScanned >= MAX_INMEM_ENTRIES
                    || (deadlineNs > 0L && System.nanoTime() >= deadlineNs)) {
                break;
            }
            Object rawEnum = AppRuntimeContext.invokeNoArg(dexFile, "entries");
            if (!(rawEnum instanceof Enumeration<?>)) {
                continue;
            }
            Enumeration<?> en = (Enumeration<?>) rawEnum;
            try {
                while (en.hasMoreElements()) {
                    if (out.size() >= maxResults || entriesScanned >= MAX_INMEM_ENTRIES
                            || (deadlineNs > 0L && System.nanoTime() >= deadlineNs)) {
                        break;
                    }
                    entriesScanned++;
                    Object rawName = en.nextElement();
                    if (!(rawName instanceof String)) {
                        continue;
                    }
                    String clsName = (String) rawName;
                    if (!clsName.startsWith(packagePrefix)) {
                        continue;
                    }
                    Class<?> loaded = findLoadedAcrossLoaders(
                            loaders,
                            clsName,
                            DexStaticHolderIndexer::findLoadedClassDefault
                    );
                    if (loaded != null && seenClasses.add(loaded)) {
                        out.add(loaded);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    public static Class<?> findLoadedClassDefault(ClassLoader cl, String binaryName) {
        if (cl == null || binaryName == null || binaryName.isEmpty()) {
            return null;
        }
        Method m = resolveFindLoadedClassMethod();
        if (m == null) {
            return null;
        }
        try {
            Object res = m.invoke(cl, binaryName);
            return (res instanceof Class<?>) ? (Class<?>) res : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method resolveFindLoadedClassMethod() {
        if (findLoadedClassInitAttempted) {
            return findLoadedClassMethod;
        }
        synchronized (DexStaticHolderIndexer.class) {
            if (findLoadedClassInitAttempted) {
                return findLoadedClassMethod;
            }
            try {
                Method m = ClassLoader.class.getDeclaredMethod("findLoadedClass", String.class);
                m.setAccessible(true);
                findLoadedClassMethod = m;
            } catch (Throwable t) {
                if (findLoadedWarned.compareAndSet(false, true)) {
                    RuntimeLogger.w("DexStaticHolderIndexer: ClassLoader.findLoadedClass reflection unavailable: "
                            + t.getClass().getSimpleName());
                }
                findLoadedClassMethod = null;
            }
            findLoadedClassInitAttempted = true;
            return findLoadedClassMethod;
        }
    }

    // ---------------- Low-Level Binary DEX Helpers ----------------

    private static boolean inBounds(int totalLen, int offset, long byteLen) {
        return offset >= 0 && byteLen >= 0 && ((long) offset + byteLen) <= (long) totalLen;
    }

    private static int readIntLE(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }

    private static int readUShortLE(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static int readUleb128(byte[] b, int[] cursor) {
        int pos = cursor[0];
        int result = 0;
        int shift = 0;
        while (pos < b.length && shift < 35) {
            int cur = b[pos++] & 0xFF;
            result |= (cur & 0x7F) << shift;
            if ((cur & 0x80) == 0) {
                cursor[0] = pos;
                return result;
            }
            shift += 7;
        }
        cursor[0] = b.length;
        return -1;
    }

    private static String readDexString(byte[] dex, int stringIdsOff, int stringIdx) {
        int strDataOff = readIntLE(dex, stringIdsOff + stringIdx * 4);
        if (strDataOff <= 0 || strDataOff >= dex.length) {
            return null;
        }
        int[] cursor = {strDataOff};
        int utf16Len = readUleb128(dex, cursor);
        if (utf16Len < 0 || utf16Len > 1024) {
            return null;
        }
        int pos = cursor[0];
        char[] out = new char[utf16Len];
        int outIdx = 0;
        while (pos < dex.length && outIdx < utf16Len) {
            int a = dex[pos++] & 0xFF;
            if (a == 0) break;
            if (a < 0x80) {
                out[outIdx++] = (char) a;
            } else if ((a & 0xE0) == 0xC0) {
                if (pos >= dex.length) break;
                int b = dex[pos++] & 0xFF;
                out[outIdx++] = (char) (((a & 0x1F) << 6) | (b & 0x3F));
            } else if ((a & 0xF0) == 0xE0) {
                if (pos + 1 >= dex.length) break;
                int b = dex[pos++] & 0xFF;
                int c = dex[pos++] & 0xFF;
                out[outIdx++] = (char) (((a & 0x0F) << 12) | ((b & 0x3F) << 6) | (c & 0x3F));
            } else {
                break;
            }
        }
        return new String(out, 0, outIdx);
    }

    private static byte[] readAllBounded(InputStream is, int maxBytes) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(8192);
            byte[] buf = new byte[8192];
            int total = 0;
            int r;
            while ((r = is.read(buf)) != -1) {
                total += r;
                if (total > maxBytes) return null;
                baos.write(buf, 0, r);
            }
            return baos.toByteArray();
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static String descriptorToClassName(String desc) {
        if (desc == null || desc.length() < 3 || desc.charAt(0) != 'L' || desc.charAt(desc.length() - 1) != ';') {
            return "";
        }
        return desc.substring(1, desc.length() - 1).replace('/', '.');
    }

    private static boolean isFrameworkDescriptor(String desc) {
        if (desc == null || desc.length() < 3 || desc.charAt(0) != 'L') return true;
        return desc.startsWith("Ljava/")
                || desc.startsWith("Ljavax/")
                || desc.startsWith("Landroid/")
                || desc.startsWith("Landroidx/")
                || desc.startsWith("Lkotlin/")
                || desc.startsWith("Lkotlinx/")
                || desc.startsWith("Ldalvik/")
                || desc.startsWith("Lsun/")
                || desc.startsWith("Lcom/sun/")
                || desc.startsWith("Lcom/google/android/material/")
                || desc.startsWith("Lorg/json/")
                || desc.startsWith("Lorg/intellij/")
                || desc.startsWith("Lorg/jetbrains/");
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
                || name.startsWith("com.google.android.material.")
                || name.startsWith("org.json.")
                || name.startsWith("org.intellij.")
                || name.startsWith("org.jetbrains.");
    }

    private static boolean shouldSkipEntryClassName(String name) {
        if (isFrameworkClassName(name)) return true;
        if (name.endsWith(".R") || name.endsWith(".BuildConfig")
                || name.contains(".R$") || name.contains("$R$")) {
            return true;
        }
        return false;
    }
}
