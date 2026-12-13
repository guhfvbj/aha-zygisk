package com.protohub.zygisk.runtime;

import java.lang.ref.Reference;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Lightweight, strictly budgeted breadth-first object graph scanner for pure-Java runtime
 * object discovery.
 *
 * <p>Enforces hard ceilings on traversal depth, visited node count, matched results, and
 * wall-clock budget to prevent CPU spikes or memory pressure inside host processes.
 */
public final class ObjectGraphScanner {

    public static final class ScanBudget {
        public static final int DEFAULT_MAX_DEPTH = 4;
        public static final int DEFAULT_MAX_NODES = 256;
        public static final int DEFAULT_MAX_MATCHES = 16;
        public static final long DEFAULT_MAX_TIME_MS = 50L;

        private final int maxDepth;
        private final int maxNodes;
        private final int maxMatches;
        private final long maxTimeMs;

        public ScanBudget(int maxDepth, int maxNodes, int maxMatches, long maxTimeMs) {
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
        }

        public static ScanBudget defaults() {
            return new ScanBudget(
                    DEFAULT_MAX_DEPTH,
                    DEFAULT_MAX_NODES,
                    DEFAULT_MAX_MATCHES,
                    DEFAULT_MAX_TIME_MS
            );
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
     * SPI hook allowing plugins to supply custom starting roots (such as singleton registries
     * or host framework managers) for bounded graph scanning.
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

        public ScanResult(
                List<Match> matches,
                int visitedNodes,
                int maxDepthReached,
                boolean budgetExhausted,
                String stopReason
        ) {
            this.matches = Collections.unmodifiableList(matches);
            this.visitedNodes = visitedNodes;
            this.maxDepthReached = maxDepthReached;
            this.budgetExhausted = budgetExhausted;
            this.stopReason = stopReason != null ? stopReason : "";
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

    public static ScanResult scan(
            Object root,
            String rootName,
            Predicate<Object> matcher,
            ScanBudget budget
    ) {
        if (root == null) {
            return new ScanResult(Collections.emptyList(), 0, 0, false, "null-root");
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
            return new ScanResult(Collections.emptyList(), 0, 0, false, "empty-input");
        }
        ScanBudget effectiveBudget = budget != null ? budget : ScanBudget.defaults();

        ArrayDeque<Frame> queue = new ArrayDeque<>();
        IdentityHashMap<Object, Boolean> visited = new IdentityHashMap<>();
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

            expandChildren(current, queue, visited, effectiveBudget.getMaxNodes());
        }

        return new ScanResult(matches, visitedNodes, maxDepthReached, budgetExhausted, stopReason);
    }

    private static void expandChildren(
            Frame frame,
            ArrayDeque<Frame> queue,
            IdentityHashMap<Object, Boolean> visited,
            int maxNodes
    ) {
        Object node = frame.value;
        if (node == null || isLeafType(node.getClass())) {
            return;
        }
        int nextDepth = frame.depth + 1;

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

        for (Class<?> c = node.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            Field[] fields;
            try {
                fields = c.getDeclaredFields();
            } catch (Throwable ignored) {
                continue;
            }
            for (Field f : fields) {
                if (visited.size() >= maxNodes * 2) {
                    return;
                }
                if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object child = f.get(node);
                    enqueueIfUnseen(child, frame.path + "." + f.getName(), nextDepth, queue, visited);
                } catch (Throwable ignored) {
                }
            }
        }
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
        if (visited.put(child, Boolean.TRUE) == null) {
            queue.addLast(new Frame(child, path, depth));
        }
    }

    private static boolean isLeafType(Class<?> cls) {
        if (cls.isPrimitive() || cls.isEnum()) {
            return true;
        }
        if (cls == String.class
                || cls == Class.class
                || cls == Boolean.class
                || cls == Character.class
                || Number.class.isAssignableFrom(cls)
                || Reference.class.isAssignableFrom(cls)) {
            return true;
        }
        String name = cls.getName();
        return name.startsWith("java.lang.ClassLoader")
                || name.startsWith("java.lang.Thread");
    }
}
