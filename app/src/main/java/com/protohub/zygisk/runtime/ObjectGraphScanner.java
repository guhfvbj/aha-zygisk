package com.protohub.zygisk.runtime;

import java.lang.ref.Reference;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Lightweight, strictly budgeted breadth-first object graph scanner for pure-Java runtime
 * object discovery.
 *
 * <p>Prunes noisy Android UI/graphics/resource/system plumbing subgraphs so the traversal budget
 * stays focused on application-domain objects, supports safe static-field inspection on already
 * instantiated non-framework classes (including R8-repackaged classes), and enforces hard ceilings
 * on depth, visited nodes, matches, static classes, and wall-clock time.
 */
public final class ObjectGraphScanner {

    public static final class ScanBudget {
        public static final int DEFAULT_MAX_DEPTH = 6;
        public static final int DEFAULT_MAX_NODES = 1024;
        public static final int DEFAULT_MAX_MATCHES = 32;
        public static final long DEFAULT_MAX_TIME_MS = 120L;
        public static final int DEFAULT_MAX_STATIC_CLASSES = 128;

        private final int maxDepth;
        private final int maxNodes;
        private final int maxMatches;
        private final long maxTimeMs;
        private final List<String> staticClassPrefixes;
        private final int maxStaticClasses;
        private final boolean scanAllNonFrameworkStatics;

        public ScanBudget(int maxDepth, int maxNodes, int maxMatches, long maxTimeMs) {
            this(maxDepth, maxNodes, maxMatches, maxTimeMs, Collections.emptyList(), 0, false);
        }

        public ScanBudget(
                int maxDepth,
                int maxNodes,
                int maxMatches,
                long maxTimeMs,
                List<String> staticClassPrefixes,
                int maxStaticClasses
        ) {
            this(maxDepth, maxNodes, maxMatches, maxTimeMs, staticClassPrefixes, maxStaticClasses, false);
        }

        private ScanBudget(
                int maxDepth,
                int maxNodes,
                int maxMatches,
                long maxTimeMs,
                List<String> staticClassPrefixes,
                int maxStaticClasses,
                boolean scanAllNonFrameworkStatics
        ) {
            if (maxDepth < 0) {
                throw new IllegalArgumentException("maxDepth must be >= 0: " + maxDepth);
            }
            if (maxNodes <= 0) {
                throw new IllegalArgumentException("maxNodes must be > 0: " + maxNodes);
            }
            if (maxMatches <= 0) {
                throw new IllegalArgumentException("maxMatches must be > 0: " + maxMatches);
            }
            this.maxDepth = maxDepth;
            this.maxNodes = maxNodes;
            this.maxMatches = maxMatches;
            this.maxTimeMs = Math.max(0L, maxTimeMs);
            this.scanAllNonFrameworkStatics = scanAllNonFrameworkStatics && maxStaticClasses > 0;
            if (this.scanAllNonFrameworkStatics) {
                this.staticClassPrefixes = Collections.emptyList();
                this.maxStaticClasses = maxStaticClasses;
            } else if (staticClassPrefixes != null && !staticClassPrefixes.isEmpty() && maxStaticClasses > 0) {
                List<String> cleaned = new ArrayList<>();
                for (String prefix : staticClassPrefixes) {
                    if (prefix != null && !prefix.isEmpty()) {
                        cleaned.add(prefix);
                    }
                }
                this.staticClassPrefixes = Collections.unmodifiableList(cleaned);
                this.maxStaticClasses = cleaned.isEmpty() ? 0 : maxStaticClasses;
            } else {
                this.staticClassPrefixes = Collections.emptyList();
                this.maxStaticClasses = 0;
            }
        }

        public static ScanBudget defaults() {
            return new ScanBudget(
                    DEFAULT_MAX_DEPTH,
                    DEFAULT_MAX_NODES,
                    DEFAULT_MAX_MATCHES,
                    DEFAULT_MAX_TIME_MS
            );
        }

        public ScanBudget withStaticClassPrefixes(List<String> prefixes, int maxStaticClasses) {
            return new ScanBudget(maxDepth, maxNodes, maxMatches, maxTimeMs, prefixes, maxStaticClasses, false);
        }

        /**
         * Enables bounded static-field scanning on any non-framework class whose live instance is
         * reached during BFS (safe against {@code <clinit>} side effects and compatible with
         * R8-repackaged classes).
         */
        public ScanBudget withAllNonFrameworkStatics(int maxStaticClasses) {
            return new ScanBudget(maxDepth, maxNodes, maxMatches, maxTimeMs,
                    Collections.emptyList(), maxStaticClasses, true);
        }

        public int getMaxDepth() {
            return maxDepth;
        }

        public int getMaxNodes() {
            return maxNodes;
        }

        public int getMaxMatches() {
            return maxMatches;
        }

        public long getMaxTimeMs() {
            return maxTimeMs;
        }

        public List<String> getStaticClassPrefixes() {
            return staticClassPrefixes;
        }

        public int getMaxStaticClasses() {
            return maxStaticClasses;
        }

        public boolean isScanAllNonFrameworkStatics() {
            return scanAllNonFrameworkStatics;
        }
    }

    public static final class NamedRoot {
        public final String name;
        public final Object instance;

        public NamedRoot(String name, Object instance) {
            this.name = (name != null && !name.isEmpty()) ? name : "root";
            this.instance = instance;
        }
    }

    /**
     * SPI hook allowing plugins to supply custom starting roots (such as singleton registries,
     * live Activities, ViewModels, or network threads) for bounded graph scanning.
     */
    @FunctionalInterface
    public interface RootProvider {
        List<NamedRoot> collectRoots(AppRuntimeContext context);
    }

    public static final class Match {
        public final Object value;
        public final String path;
        public final int depth;

        public Match(Object value, String path, int depth) {
            this.value = value;
            this.path = path;
            this.depth = depth;
        }
    }

    public static final class ScanResult {
        public final List<Match> matches;
        public final int visitedNodes;
        public final int maxDepthReached;
        public final boolean budgetExhausted;
        public final String stopReason;
        public final int staticClassesScanned;

        public ScanResult(
                List<Match> matches,
                int visitedNodes,
                int maxDepthReached,
                boolean budgetExhausted,
                String stopReason
        ) {
            this(matches, visitedNodes, maxDepthReached, budgetExhausted, stopReason, 0);
        }

        public ScanResult(
                List<Match> matches,
                int visitedNodes,
                int maxDepthReached,
                boolean budgetExhausted,
                String stopReason,
                int staticClassesScanned
        ) {
            this.matches = Collections.unmodifiableList(matches);
            this.visitedNodes = visitedNodes;
            this.maxDepthReached = maxDepthReached;
            this.budgetExhausted = budgetExhausted;
            this.stopReason = stopReason != null ? stopReason : "";
            this.staticClassesScanned = staticClassesScanned;
        }
    }

    private static final class Frame {
        final Object value;
        final String path;
        final int depth;

        Frame(Object value, String path, int depth) {
            this.value = value;
            this.path = path;
            this.depth = depth;
        }
    }

    private ObjectGraphScanner() {}

    /**
     * Derives safe host-application class prefixes (exact package and first two segments when
     * non-framework) for bounded static-singleton inspection.
     */
    public static List<String> deriveHostPackagePrefixes(String packageName, String appClassName) {
        Set<String> prefixes = new LinkedHashSet<>();
        addDerivedPrefixes(prefixes, packageName);
        if (appClassName != null && !appClassName.isEmpty()) {
            int lastDot = appClassName.lastIndexOf('.');
            if (lastDot > 0) {
                String clsPkg = appClassName.substring(0, lastDot);
                if (!isFrameworkPrefix(clsPkg + ".")) {
                    addDerivedPrefixes(prefixes, clsPkg);
                }
            }
        }
        return new ArrayList<>(prefixes);
    }

    private static void addDerivedPrefixes(Set<String> out, String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return;
        }
        String exact = pkg.endsWith(".") ? pkg : (pkg + ".");
        if (!isFrameworkPrefix(exact)) {
            out.add(exact);
        }
        int firstDot = pkg.indexOf('.');
        if (firstDot > 0) {
            int secondDot = pkg.indexOf('.', firstDot + 1);
            if (secondDot > firstDot + 1) {
                String twoSeg = pkg.substring(0, secondDot + 1);
                if (!isGenericTwoSegmentPrefix(twoSeg) && !isFrameworkPrefix(twoSeg)) {
                    out.add(twoSeg);
                }
            }
        }
    }

    private static boolean isFrameworkPrefix(String prefix) {
        return prefix.startsWith("java.")
                || prefix.startsWith("javax.")
                || prefix.startsWith("android.")
                || prefix.startsWith("androidx.")
                || prefix.startsWith("kotlin.")
                || prefix.startsWith("kotlinx.")
                || prefix.startsWith("dalvik.")
                || prefix.startsWith("sun.")
                || prefix.startsWith("com.sun.")
                || prefix.startsWith("com.google.android.material.");
    }

    private static boolean isGenericTwoSegmentPrefix(String twoSeg) {
        return "com.android.".equals(twoSeg)
                || "com.google.".equals(twoSeg)
                || "org.apache.".equals(twoSeg)
                || "org.json.".equals(twoSeg);
    }

    public static ScanResult scan(
            Object root,
            String rootName,
            Predicate<Object> matcher,
            ScanBudget budget
    ) {
        if (root == null) {
            return new ScanResult(Collections.emptyList(), 0, 0, false, "null-root", 0);
        }
        return scanRoots(
                Collections.singletonList(new NamedRoot(rootName, root)),
                matcher,
                budget
        );
    }

    public static ScanResult scanRoots(
            List<NamedRoot> roots,
            Predicate<Object> matcher,
            ScanBudget budget
    ) {
        if (roots == null || roots.isEmpty() || matcher == null) {
            return new ScanResult(Collections.emptyList(), 0, 0, false, "empty-input", 0);
        }
        ScanBudget effectiveBudget = budget != null ? budget : ScanBudget.defaults();

        ArrayDeque<Frame> queue = new ArrayDeque<>();
        IdentityHashMap<Object, Boolean> visited = new IdentityHashMap<>();
        IdentityHashMap<Class<?>, Boolean> visitedStaticClasses = new IdentityHashMap<>();
        List<Match> matches = new ArrayList<>();

        for (NamedRoot root : roots) {
            if (root != null && root.instance != null && visited.put(root.instance, Boolean.TRUE) == null) {
                queue.addLast(new Frame(root.instance, root.name, 0));
            }
        }

        int visitedNodes = 0;
        int maxDepthReached = 0;
        boolean budgetExhausted = false;
        String stopReason = "completed";
        long deadlineNs = effectiveBudget.getMaxTimeMs() > 0L
                ? System.nanoTime() + effectiveBudget.getMaxTimeMs() * 1_000_000L
                : 0L;

        while (!queue.isEmpty()) {
            if (visitedNodes >= effectiveBudget.getMaxNodes()) {
                budgetExhausted = true;
                stopReason = "max-nodes-reached";
                break;
            }
            if (deadlineNs > 0L && System.nanoTime() >= deadlineNs) {
                budgetExhausted = true;
                stopReason = "max-time-reached";
                break;
            }

            Frame current = queue.removeFirst();
            visitedNodes++;
            if (current.depth > maxDepthReached) {
                maxDepthReached = current.depth;
            }

            try {
                if (matcher.test(current.value)) {
                    matches.add(new Match(current.value, current.path, current.depth));
                    if (matches.size() >= effectiveBudget.getMaxMatches()) {
                        budgetExhausted = true;
                        stopReason = "max-matches-reached";
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }

            if (current.depth >= effectiveBudget.getMaxDepth()) {
                continue;
            }

            expandChildren(current, queue, visited, visitedStaticClasses, effectiveBudget);
        }

        return new ScanResult(
                matches,
                visitedNodes,
                maxDepthReached,
                budgetExhausted,
                stopReason,
                visitedStaticClasses.size()
        );
    }

    private static void expandChildren(
            Frame frame,
            ArrayDeque<Frame> queue,
            IdentityHashMap<Object, Boolean> visited,
            IdentityHashMap<Class<?>, Boolean> visitedStaticClasses,
            ScanBudget budget
    ) {
        Object node = frame.value;
        if (node == null || shouldSkipNode(node.getClass())) {
            return;
        }
        int nextDepth = frame.depth + 1;
        int maxNodes = budget.getMaxNodes();

        if (node.getClass().isArray()) {
            Class<?> comp = node.getClass().getComponentType();
            if (comp != null && comp.isPrimitive()) {
                return;
            }
            int len = Array.getLength(node);
            for (int i = 0; i < len && visited.size() < maxNodes * 2; i++) {
                enqueueIfUnseen(Array.get(node, i), frame.path + "[" + i + "]", nextDepth, queue, visited);
            }
            return;
        }

        if (node instanceof Collection) {
            int idx = 0;
            try {
                for (Object item : (Collection<?>) node) {
                    if (visited.size() >= maxNodes * 2) {
                        break;
                    }
                    enqueueIfUnseen(item, frame.path + "[" + idx + "]", nextDepth, queue, visited);
                    idx++;
                }
            } catch (Throwable ignored) {
            }
            return;
        }

        if (node instanceof Map) {
            try {
                for (Map.Entry<?, ?> entry : ((Map<?, ?>) node).entrySet()) {
                    if (visited.size() >= maxNodes * 2) {
                        break;
                    }
                    String keyLabel = entry.getKey() != null ? String.valueOf(entry.getKey()) : "null";
                    enqueueIfUnseen(entry.getValue(), frame.path + "{" + keyLabel + "}", nextDepth, queue, visited);
                }
            } catch (Throwable ignored) {
            }
            return;
        }

        // Public API traversal of JDK dynamic proxies (e.g. Retrofit service interfaces -> InvocationHandler -> Retrofit)
        if (Proxy.isProxyClass(node.getClass())) {
            try {
                InvocationHandler handler = Proxy.getInvocationHandler(node);
                enqueueIfUnseen(handler, frame.path + ".<handler>", nextDepth, queue, visited);
            } catch (Throwable ignored) {
            }
            return;
        }

        int maxStatic = budget.getMaxStaticClasses();
        List<String> staticPrefixes = budget.getStaticClassPrefixes();
        boolean allNonFrameworkStatics = budget.isScanAllNonFrameworkStatics();

        for (Class<?> c = node.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            if (shouldSkipDeclaringClass(c)) {
                continue;
            }
            Field[] fields;
            try {
                fields = c.getDeclaredFields();
            } catch (Throwable ignored) {
                continue;
            }
            boolean eligibleForStatic = maxStatic > 0
                    && visitedStaticClasses.size() < maxStatic
                    && (allNonFrameworkStatics
                        ? !isFrameworkPrefix(c.getName())
                        : matchesAnyPrefix(c.getName(), staticPrefixes));
            boolean scanStaticsOfClass = eligibleForStatic
                    && visitedStaticClasses.put(c, Boolean.TRUE) == null;

            for (Field f : fields) {
                if (visited.size() >= maxNodes * 2) {
                    return;
                }
                Class<?> ft = f.getType();
                if (ft.isPrimitive()) {
                    continue;
                }
                boolean isStatic = Modifier.isStatic(f.getModifiers());
                if (isStatic) {
                    if (!scanStaticsOfClass || f.isSynthetic() || shouldSkipNode(ft)) {
                        continue;
                    }
                    try {
                        f.setAccessible(true);
                        Object staticChild = f.get(null);
                        enqueueIfUnseen(staticChild, c.getSimpleName() + "." + f.getName(), nextDepth, queue, visited);
                    } catch (Throwable ignored) {
                    }
                } else {
                    try {
                        f.setAccessible(true);
                        Object child = f.get(node);
                        enqueueIfUnseen(child, frame.path + "." + f.getName(), nextDepth, queue, visited);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    private static boolean matchesAnyPrefix(String className, List<String> prefixes) {
        if (className == null || prefixes == null || prefixes.isEmpty()) {
            return false;
        }
        for (int i = 0; i < prefixes.size(); i++) {
            if (className.startsWith(prefixes.get(i))) {
                return true;
            }
        }
        return false;
    }

    private static void enqueueIfUnseen(
            Object child,
            String path,
            int depth,
            ArrayDeque<Frame> queue,
            IdentityHashMap<Object, Boolean> visited
    ) {
        if (child == null) {
            return;
        }
        if (shouldSkipNode(child.getClass())) {
            return;
        }
        if (visited.put(child, Boolean.TRUE) == null) {
            queue.addLast(new Frame(child, path, depth));
        }
    }

    /**
     * Skips Android UI/graphics/resource/system plumbing classes so BFS focuses its node budget
     * on application-domain, DI, ViewModel, Fragment, and networking objects.
     */
    public static boolean shouldSkipNode(Class<?> cls) {
        if (cls == null) {
            return true;
        }
        if (cls.isArray() || Collection.class.isAssignableFrom(cls) || Map.class.isAssignableFrom(cls)
                || Proxy.isProxyClass(cls)) {
            return false;
        }
        if (isLeafType(cls)) {
            return true;
        }
        String name = cls.getName();
        if (isAllowlistedNode(name)) {
            return false;
        }
        return name.startsWith("android.content.res.")
                || name.startsWith("android.graphics.")
                || name.startsWith("android.view.")
                || name.startsWith("android.widget.")
                || name.startsWith("android.text.")
                || name.startsWith("android.animation.")
                || name.startsWith("android.transition.")
                || name.startsWith("android.hardware.")
                || name.startsWith("android.media.")
                || name.startsWith("android.telephony.")
                || name.startsWith("android.location.")
                || name.startsWith("android.bluetooth.")
                || name.startsWith("android.webkit.")
                || name.startsWith("android.content.pm.")
                || name.startsWith("android.database.")
                || name.startsWith("android.app.Notification")
                || "android.os.Handler".equals(name)
                || "android.os.Looper".equals(name)
                || "android.os.MessageQueue".equals(name)
                || "android.os.Message".equals(name)
                || "android.os.Parcel".equals(name)
                || "android.os.Binder".equals(name)
                || "android.os.BinderProxy".equals(name)
                || "android.net.ConnectivityManager".equals(name)
                || "android.content.ContentResolver".equals(name)
                || "android.app.ContextImpl".equals(name)
                || "android.app.LoadedApk".equals(name)
                || "android.app.ActivityThread".equals(name)
                || "android.app.Instrumentation".equals(name)
                || "android.app.ResourcesManager".equals(name)
                || "android.app.SharedPreferencesImpl".equals(name)
                || name.startsWith("androidx.core.view.")
                || name.startsWith("androidx.recyclerview.")
                || name.startsWith("androidx.constraintlayout.")
                || name.startsWith("androidx.appcompat.widget.")
                || name.startsWith("com.google.android.material.")
                || "java.lang.ref.ReferenceQueue".equals(name)
                || name.startsWith("java.nio.")
                || name.startsWith("java.io.")
                || name.startsWith("java.security.")
                || "java.util.Locale".equals(name)
                || "java.util.TimeZone".equals(name)
                || "java.util.Calendar".equals(name)
                || "java.util.GregorianCalendar".equals(name)
                || "java.util.Date".equals(name)
                || name.startsWith("java.util.regex.")
                || name.startsWith("java.util.logging.");
    }

    private static boolean isAllowlistedNode(String name) {
        return name.startsWith("okhttp3.")
                || name.startsWith("retrofit2.")
                || name.startsWith("okio.")
                || name.startsWith("mtopsdk.")
                || name.startsWith("anet.")
                || name.startsWith("javax.net.")
                || name.startsWith("javax.inject.")
                || name.startsWith("dagger.")
                || name.startsWith("androidx.lifecycle.")
                || name.startsWith("androidx.fragment.app.")
                || name.startsWith("androidx.activity.")
                || name.startsWith("java.util.concurrent.")
                || "kotlin.SynchronizedLazyImpl".equals(name)
                || "kotlin.SafePublicationLazyImpl".equals(name)
                || "kotlin.InitializedLazyImpl".equals(name)
                || "kotlin.UnsafeLazyImpl".equals(name)
                || (name.startsWith("kotlin.") && name.contains("Lazy"));
    }

    /**
     * Avoids expanding internal framework base fields on {@code Activity}/{@code Application}/
     * {@code Context} while still expanding every concrete app subclass and Jetpack container.
     */
    private static boolean shouldSkipDeclaringClass(Class<?> declaringClass) {
        String name = declaringClass.getName();
        return "android.app.Activity".equals(name)
                || "android.app.Application".equals(name)
                || "android.app.Service".equals(name)
                || "android.content.ContextWrapper".equals(name)
                || "android.view.ContextThemeWrapper".equals(name)
                || "android.content.Context".equals(name)
                || "androidx.appcompat.app.AppCompatActivity".equals(name);
    }

    private static boolean isLeafType(Class<?> cls) {
        if (cls.isPrimitive() || cls.isEnum()) {
            return true;
        }
        if (cls == String.class
                || cls == Class.class
                || cls == Boolean.class
                || cls == Character.class
                || Throwable.class.isAssignableFrom(cls)
                || Number.class.isAssignableFrom(cls)
                || Reference.class.isAssignableFrom(cls)) {
            return true;
        }
        String name = cls.getName();
        return name.startsWith("java.lang.ClassLoader")
                || name.startsWith("java.lang.Thread");
    }
}
