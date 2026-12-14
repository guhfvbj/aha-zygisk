package com.protohub.zygisk.capture;

import com.protohub.zygisk.runtime.RuntimeLogger;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lock-free hot-path registry of already-settled endpoints loaded from
 * {@code <captureDir>/settled_endpoints.txt}.
 *
 * <p>Allows probes and {@link CapturePipeline} to skip body buffering, decompression, and NDJSON
 * writes for endpoints already distilled into contracts, while checking {@code file.lastModified()}
 * at most once every {@value #RELOAD_INTERVAL_MS} ms (or immediately on {@link #forceReload()}).
 */
public final class SettledEndpointRegistry {

    public static final String FILENAME = "settled_endpoints.txt";
    public static final int MAX_FILE_BYTES = 64 * 1024;
    public static final int MAX_RULES = 512;
    public static final long RELOAD_INTERVAL_MS = 15_000L;

    public enum Mode {
        DROP,
        ERRORS_ONLY,
        AUTH_ONLY
    }

    private static final class PrefixRule {
        final String method; // empty means ANY
        final String targetPrefix; // lowerHost + normalizedPathPrefix

        PrefixRule(String method, String targetPrefix) {
            this.method = method;
            this.targetPrefix = targetPrefix;
        }
    }

    private static final class Snapshot {
        static final Snapshot EMPTY = new Snapshot(
                Mode.DROP,
                Collections.emptySet(),
                Collections.emptySet(),
                Collections.emptyList(),
                0,
                -1L
        );

        final Mode mode;
        final Set<String> exactKeys;
        final Set<String> anyMethodTargets;
        final List<PrefixRule> prefixRules;
        final int ruleCount;
        final long fileLastModified;

        Snapshot(
                Mode mode,
                Set<String> exactKeys,
                Set<String> anyMethodTargets,
                List<PrefixRule> prefixRules,
                int ruleCount,
                long fileLastModified
        ) {
            this.mode = mode;
            this.exactKeys = exactKeys;
            this.anyMethodTargets = anyMethodTargets;
            this.prefixRules = prefixRules;
            this.ruleCount = ruleCount;
            this.fileLastModified = fileLastModified;
        }
    }

    private final File manifestFile;
    private final long reloadIntervalMs;
    private final Object reloadLock = new Object();
    private final AtomicLong lastCheckMs = new AtomicLong(0L);
    private final AtomicLong suppressedCount = new AtomicLong(0L);
    private final AtomicBoolean loggedReadWarning = new AtomicBoolean(false);
    private volatile Snapshot snapshot = Snapshot.EMPTY;

    public SettledEndpointRegistry(File manifestFile) {
        this(manifestFile, RELOAD_INTERVAL_MS);
    }

    public SettledEndpointRegistry(File manifestFile, long reloadIntervalMs) {
        this.manifestFile = manifestFile;
        this.reloadIntervalMs = Math.max(0L, reloadIntervalMs);
        forceReload();
    }

    public static SettledEndpointRegistry forCaptureDir(File captureDir) {
        if (captureDir == null) {
            return null;
        }
        return new SettledEndpointRegistry(new File(captureDir, FILENAME));
    }

    public File getManifestFile() {
        return manifestFile;
    }

    public int getRuleCount() {
        return snapshot.ruleCount;
    }

    public Mode getMode() {
        return snapshot.mode;
    }

    public boolean isAuthOnly() {
        return snapshot.mode == Mode.AUTH_ONLY;
    }

    public String getExternalModeName() {
        Mode m = snapshot.mode;
        if (m == Mode.AUTH_ONLY) {
            return "auth_only";
        }
        if (m == Mode.ERRORS_ONLY) {
            return "errors_only";
        }
        return "full";
    }

    public long getSuppressedCount() {
        return suppressedCount.get();
    }

    /**
     * Reloads {@code settled_endpoints.txt} immediately regardless of {@link #RELOAD_INTERVAL_MS}.
     *
     * @return current active rule count after reload
     */
    public int forceReload() {
        lastCheckMs.set(System.currentTimeMillis());
        synchronized (reloadLock) {
            this.snapshot = loadFromDisk(manifestFile);
            return this.snapshot.ruleCount;
        }
    }

    /**
     * Checks {@code file.lastModified()} at most once per {@link #reloadIntervalMs} and reloads
     * only if the manifest changed or disappeared.
     */
    public void maybeReload() {
        if (manifestFile == null) {
            return;
        }
        long now = System.currentTimeMillis();
        long prev = lastCheckMs.get();
        if (now - prev < reloadIntervalMs) {
            return;
        }
        if (!lastCheckMs.compareAndSet(prev, now)) {
            return;
        }
        try {
            boolean exists = manifestFile.isFile();
            long mtime = exists ? manifestFile.lastModified() : -1L;
            Snapshot cur = this.snapshot;
            if (mtime != cur.fileLastModified || (exists && cur.fileLastModified < 0L)) {
                synchronized (reloadLock) {
                    this.snapshot = loadFromDisk(manifestFile);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Fast hot-path check executed before reading request/response bodies.
     * Returns {@code true} immediately in {@link Mode#AUTH_ONLY} (for all endpoints) or in
     * {@link Mode#DROP} when the endpoint is settled.
     */
    public boolean shouldSkipOnRequestPath(String method, String url) {
        maybeReload();
        Snapshot s = this.snapshot;
        if (s.mode == Mode.AUTH_ONLY) {
            suppressedCount.incrementAndGet();
            return true;
        }
        if (s.ruleCount == 0 || s.mode != Mode.DROP) {
            return false;
        }
        if (matchesUrl(s, method, url)) {
            suppressedCount.incrementAndGet();
            return true;
        }
        return false;
    }

    /** Convenience alias for {@link #shouldSkipOnRequestPath(String, String)}. */
    public boolean shouldSkip(String method, String url) {
        return shouldSkipOnRequestPath(method, url);
    }

    /**
     * Checks whether a {@link CaptureRecord} should be dropped during {@link CapturePipeline#submit}.
     * In {@link Mode#AUTH_ONLY}, all records are dropped; in {@link Mode#ERRORS_ONLY}, non-2xx or
     * error records are allowed through for drift detection.
     */
    public boolean shouldDropOnSubmit(CaptureRecord record, String endpointKey) {
        maybeReload();
        Snapshot s = this.snapshot;
        if (record == null) {
            return false;
        }
        if (s.mode == Mode.AUTH_ONLY) {
            suppressedCount.incrementAndGet();
            return true;
        }
        if (s.ruleCount == 0) {
            return false;
        }
        if (!matchesEndpointKey(s, endpointKey)) {
            return false;
        }
        if (s.mode == Mode.ERRORS_ONLY
                && (record.statusCode < 200 || record.statusCode >= 300 || !record.error.isEmpty())) {
            return false;
        }
        suppressedCount.incrementAndGet();
        return true;
    }

    /** Convenience alias deriving the normalized endpoint key from {@code record}. */
    public boolean shouldDrop(CaptureRecord record) {
        if (record == null) {
            return false;
        }
        String epKey = record.endpointKey;
        if (epKey == null || epKey.isEmpty()) {
            EndpointNormalizer.ParsedUrl parsed = EndpointNormalizer.parseUrl(record.url);
            String host = !record.host.isEmpty() ? record.host : parsed.host;
            String path = !record.path.isEmpty() ? record.path : parsed.path;
            epKey = EndpointNormalizer.buildEndpointKey(record.method, host, EndpointNormalizer.normalizePath(path));
        }
        return shouldDropOnSubmit(record, epKey);
    }

    /**
     * Returns {@code true} if {@code (method, url)} matches any loaded settled rule.
     */
    public boolean isSettled(String method, String url) {
        maybeReload();
        return matchesUrl(this.snapshot, method, url);
    }

    /**
     * Returns {@code true} if a normalized {@code endpointKey} ({@code "METHOD host/path"})
     * matches any loaded settled rule.
     */
    public boolean isSettledKey(String endpointKey) {
        maybeReload();
        return matchesEndpointKey(this.snapshot, endpointKey);
    }

    private static boolean matchesUrl(Snapshot s, String method, String url) {
        if (s.ruleCount == 0 || url == null || url.isEmpty()) {
            return false;
        }
        EndpointNormalizer.ParsedUrl parsed = EndpointNormalizer.parseUrl(url);
        if (parsed.host.isEmpty()) {
            return false;
        }
        String normPath = EndpointNormalizer.normalizePath(parsed.path);
        String epKey = EndpointNormalizer.buildEndpointKey(method, parsed.host, normPath);
        return matchesEndpointKey(s, epKey);
    }

    private static boolean matchesEndpointKey(Snapshot s, String endpointKey) {
        if (s.ruleCount == 0 || endpointKey == null || endpointKey.isEmpty()) {
            return false;
        }
        int sp = endpointKey.indexOf(' ');
        if (sp <= 0 || sp + 1 >= endpointKey.length()) {
            return false;
        }
        String method = endpointKey.substring(0, sp).trim().toUpperCase(Locale.US);
        String target = endpointKey.substring(sp + 1).trim();
        String canonical = method + " " + target;

        if (s.exactKeys.contains(canonical)) {
            return true;
        }
        if (s.anyMethodTargets.contains(target)) {
            return true;
        }
        if (!s.prefixRules.isEmpty()) {
            for (PrefixRule pr : s.prefixRules) {
                if ((pr.method.isEmpty() || pr.method.equals(method)) && target.startsWith(pr.targetPrefix)) {
                    return true;
                }
            }
        }
        return false;
    }

    private Snapshot loadFromDisk(File file) {
        if (file == null || !file.isFile()) {
            return Snapshot.EMPTY;
        }
        long len = file.length();
        long mtime = file.lastModified();
        if (len <= 0L || len > MAX_FILE_BYTES) {
            return new Snapshot(Mode.DROP, Collections.emptySet(), Collections.emptySet(),
                    Collections.emptyList(), 0, mtime);
        }

        Mode mode = Mode.DROP;
        Set<String> exact = new HashSet<>();
        Set<String> anyTargets = new HashSet<>();
        List<PrefixRule> prefixes = new ArrayList<>();
        int count = 0;

        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            loggedReadWarning.set(false);
            String rawLine;
            while ((rawLine = br.readLine()) != null) {
                String trimmed = rawLine.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                if (trimmed.startsWith("#")) {
                    String lower = trimmed.toLowerCase(Locale.US);
                    if (lower.contains("mode=auth_only")
                            || lower.contains("mode=auth-only")
                            || lower.contains("mode=silent")) {
                        mode = Mode.AUTH_ONLY;
                    } else if (lower.contains("mode=errors_only") || lower.contains("mode=errors-only")) {
                        mode = Mode.ERRORS_ONLY;
                    } else if (lower.contains("mode=drop") || lower.contains("mode=full")) {
                        mode = Mode.DROP;
                    }
                    continue;
                }
                int hash = trimmed.indexOf('#');
                if (hash >= 0) {
                    trimmed = trimmed.substring(0, hash).trim();
                }
                if (trimmed.isEmpty() || count >= MAX_RULES) {
                    continue;
                }
                if (addNormalizedRule(trimmed, exact, anyTargets, prefixes)) {
                    count++;
                }
            }
        } catch (Throwable t) {
            if (loggedReadWarning.compareAndSet(false, true)) {
                RuntimeLogger.w("SettledEndpointRegistry failed to read " + file.getAbsolutePath()
                        + ": " + t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            return Snapshot.EMPTY;
        }

        return new Snapshot(
                mode,
                Collections.unmodifiableSet(exact),
                Collections.unmodifiableSet(anyTargets),
                Collections.unmodifiableList(prefixes),
                count,
                mtime
        );
    }

    private static boolean addNormalizedRule(
            String line,
            Set<String> exact,
            Set<String> anyTargets,
            List<PrefixRule> prefixes
    ) {
        int sp = line.indexOf(' ');
        if (sp <= 0 || sp + 1 >= line.length()) {
            return false;
        }
        String rawMethod = line.substring(0, sp).trim().toUpperCase(Locale.US);
        String rawTarget = line.substring(sp + 1).trim();
        if (rawMethod.isEmpty() || rawTarget.isEmpty()) {
            return false;
        }

        // Normalize host to lowercase and strip any accidental scheme/query
        if (rawTarget.startsWith("https://")) {
            rawTarget = rawTarget.substring(8);
        } else if (rawTarget.startsWith("http://")) {
            rawTarget = rawTarget.substring(7);
        }
        int q = rawTarget.indexOf('?');
        if (q >= 0) {
            rawTarget = rawTarget.substring(0, q);
        }

        boolean isPrefix = rawTarget.endsWith("*");
        if (isPrefix) {
            rawTarget = rawTarget.substring(0, rawTarget.length() - 1);
        }

        int slash = rawTarget.indexOf('/');
        String host;
        String path;
        if (slash >= 0) {
            host = rawTarget.substring(0, slash).toLowerCase(Locale.US);
            path = rawTarget.substring(slash);
        } else {
            host = rawTarget.toLowerCase(Locale.US);
            path = "/";
        }
        if (host.isEmpty()) {
            return false;
        }

        String normTarget = host + (isPrefix ? path : EndpointNormalizer.normalizePath(path));
        if (isPrefix) {
            prefixes.add(new PrefixRule("ANY".equals(rawMethod) || "*".equals(rawMethod) ? "" : rawMethod, normTarget));
            return true;
        }
        if ("ANY".equals(rawMethod) || "*".equals(rawMethod)) {
            return anyTargets.add(normTarget);
        }
        return exact.add(rawMethod + " " + normTarget);
    }
}
