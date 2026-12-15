package com.aha.zygisk.capture;

import com.aha.zygisk.runtime.RuntimeLogger;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lock-free hot-path per-app capture policy registry loaded from
 * {@code <captureDir>/capture_policy.conf}.
 *
 * <p>Supports CLI-controlled capture scope filtering ({@code include=} whitelist,
 * {@code exclude=} blacklist) and deduplication tuning ({@code dedup_mode=once_complete|off},
 * {@code upgrade_on_new_params=true|false}) with 15s lazy mtime reload and instant
 * {@link #forceReload()} via {@code HostBridgeServer}.
 */
public final class CapturePolicyRegistry {

    public static final String FILENAME = "capture_policy.conf";
    public static final int MAX_FILE_BYTES = 64 * 1024;
    public static final int MAX_RULES = 256;
    public static final long RELOAD_INTERVAL_MS = 15_000L;

    public enum DedupMode {
        ONCE_COMPLETE,
        OFF
    }

    public static final class PatternRule {
        public final String rawPattern;
        final String method;          // empty means ANY
        final String hostPattern;     // lowercase exact host, or suffix starting with "." for "*.domain.com", or "*"
        final boolean hostWildcard;   // true when hostPattern is "*.domain.com" (stored as ".domain.com") or "*"
        final String pathPattern;     // empty means any path; otherwise exact or prefix
        final boolean pathPrefix;     // true when ending with "*"

        PatternRule(
                String rawPattern,
                String method,
                String hostPattern,
                boolean hostWildcard,
                String pathPattern,
                boolean pathPrefix
        ) {
            this.rawPattern = rawPattern;
            this.method = method;
            this.hostPattern = hostPattern;
            this.hostWildcard = hostWildcard;
            this.pathPattern = pathPattern;
            this.pathPrefix = pathPrefix;
        }

        boolean matches(String reqMethod, String lowerHost, String rawPath, String normalizedPath) {
            if (!method.isEmpty() && !method.equals(reqMethod)) {
                return false;
            }
            if (!matchesHost(lowerHost)) {
                return false;
            }
            if (pathPattern.isEmpty()) {
                return true;
            }
            if (pathPrefix) {
                return (rawPath != null && rawPath.startsWith(pathPattern))
                        || (normalizedPath != null && normalizedPath.startsWith(pathPattern));
            }
            return pathPattern.equals(rawPath) || pathPattern.equals(normalizedPath);
        }

        private boolean matchesHost(String lowerHost) {
            if ("*".equals(hostPattern)) {
                return true;
            }
            if (!hostWildcard) {
                return hostPattern.equals(lowerHost);
            }
            // hostPattern is ".domain.com": match both "domain.com" and "sub.domain.com"
            String bare = hostPattern.substring(1);
            return lowerHost.equals(bare) || lowerHost.endsWith(hostPattern);
        }
    }

    private static final class Snapshot {
        static final Snapshot DEFAULT = new Snapshot(
                DedupMode.ONCE_COMPLETE,
                true,
                false,
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                -1L
        );

        final DedupMode dedupMode;
        final boolean upgradeOnNewParams;
        final boolean allowProtobuf;
        final List<PatternRule> includeRules;
        final List<PatternRule> excludeRules;
        final List<PatternRule> allowBinaryRules;
        final long fileLastModified;

        Snapshot(
                DedupMode dedupMode,
                boolean upgradeOnNewParams,
                boolean allowProtobuf,
                List<PatternRule> includeRules,
                List<PatternRule> excludeRules,
                List<PatternRule> allowBinaryRules,
                long fileLastModified
        ) {
            this.dedupMode = dedupMode;
            this.upgradeOnNewParams = upgradeOnNewParams;
            this.allowProtobuf = allowProtobuf;
            this.includeRules = includeRules;
            this.excludeRules = excludeRules;
            this.allowBinaryRules = allowBinaryRules;
            this.fileLastModified = fileLastModified;
        }
    }

    private final File policyFile;
    private final long reloadIntervalMs;
    private final Object reloadLock = new Object();
    private final AtomicLong lastCheckMs = new AtomicLong(0L);
    private final AtomicLong suppressedCount = new AtomicLong(0L);
    private final AtomicBoolean loggedReadWarning = new AtomicBoolean(false);
    private volatile Snapshot snapshot = Snapshot.DEFAULT;

    public CapturePolicyRegistry(File policyFile) {
        this(policyFile, RELOAD_INTERVAL_MS);
    }

    public CapturePolicyRegistry(File policyFile, long reloadIntervalMs) {
        this.policyFile = policyFile;
        this.reloadIntervalMs = Math.max(0L, reloadIntervalMs);
        forceReload();
    }

    public static CapturePolicyRegistry forCaptureDir(File captureDir) {
        if (captureDir == null) {
            return null;
        }
        return new CapturePolicyRegistry(new File(captureDir, FILENAME));
    }

    public File getPolicyFile() {
        return policyFile;
    }

    public DedupMode getDedupMode() {
        maybeReload();
        return snapshot.dedupMode;
    }

    public String getDedupModeName() {
        return getDedupMode() == DedupMode.OFF ? "off" : "once_complete";
    }

    public boolean isDedupEnabled() {
        return getDedupMode() == DedupMode.ONCE_COMPLETE;
    }

    public boolean isUpgradeOnNewParams() {
        maybeReload();
        return snapshot.upgradeOnNewParams;
    }

    public boolean isAllowProtobuf() {
        maybeReload();
        return snapshot.allowProtobuf;
    }

    public int getIncludeRuleCount() {
        maybeReload();
        return snapshot.includeRules.size();
    }

    public int getExcludeRuleCount() {
        maybeReload();
        return snapshot.excludeRules.size();
    }

    public int getAllowBinaryRuleCount() {
        maybeReload();
        return snapshot.allowBinaryRules.size();
    }

    public List<String> getAllowBinaryPatterns() {
        maybeReload();
        List<PatternRule> rules = snapshot.allowBinaryRules;
        if (rules.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<>(rules.size());
        for (PatternRule r : rules) {
            out.add(r.rawPattern);
        }
        return Collections.unmodifiableList(out);
    }

    /**
     * Returns {@code true} if binary/Protobuf payload capture is explicitly allowed for this
     * request/response either via a matching {@code allow_binary_pattern=} rule or via
     * {@code allow_protobuf=true} combined with a Protobuf/gRPC/octet-stream {@code Content-Type}.
     */
    public boolean isBinaryAllowed(String method, String url, String contentType) {
        maybeReload();
        Snapshot s = this.snapshot;
        if (s.allowProtobuf && TrafficNoiseFilter.isProtobufOrGrpcContentType(contentType)) {
            return true;
        }
        if (s.allowBinaryRules.isEmpty() || url == null || url.isEmpty()) {
            return false;
        }
        EndpointNormalizer.ParsedUrl parsed = EndpointNormalizer.parseUrl(url);
        if (parsed.host.isEmpty()) {
            return false;
        }
        String upperMethod = method != null ? method.trim().toUpperCase(Locale.US) : "";
        String lowerHost = parsed.host.toLowerCase(Locale.US);
        String rawPath = parsed.path;
        String normPath = EndpointNormalizer.normalizePath(rawPath);
        for (PatternRule rule : s.allowBinaryRules) {
            if (rule.matches(upperMethod, lowerHost, rawPath, normPath)) {
                return true;
            }
        }
        return false;
    }

    public long getSuppressedCount() {
        return suppressedCount.get();
    }

    public void forceReload() {
        lastCheckMs.set(System.currentTimeMillis());
        synchronized (reloadLock) {
            this.snapshot = loadFromDisk(policyFile);
        }
    }

    public void maybeReload() {
        if (policyFile == null) {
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
            boolean exists = policyFile.isFile();
            long mtime = exists ? policyFile.lastModified() : -1L;
            Snapshot cur = this.snapshot;
            if (mtime != cur.fileLastModified || (exists && cur.fileLastModified < 0L)) {
                synchronized (reloadLock) {
                    this.snapshot = loadFromDisk(policyFile);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Evaluates {@code exclude} and {@code include} scope rules for a request.
     *
     * @return {@code true} if the request is excluded by policy and should be skipped before body capture
     */
    public boolean shouldExclude(String method, String url) {
        maybeReload();
        Snapshot s = this.snapshot;
        if (s.includeRules.isEmpty() && s.excludeRules.isEmpty()) {
            return false;
        }
        if (url == null || url.isEmpty()) {
            return false;
        }
        EndpointNormalizer.ParsedUrl parsed = EndpointNormalizer.parseUrl(url);
        if (parsed.host.isEmpty()) {
            return false;
        }
        String upperMethod = method != null ? method.trim().toUpperCase(Locale.US) : "";
        String lowerHost = parsed.host.toLowerCase(Locale.US);
        String rawPath = parsed.path;
        String normPath = EndpointNormalizer.normalizePath(rawPath);

        for (PatternRule rule : s.excludeRules) {
            if (rule.matches(upperMethod, lowerHost, rawPath, normPath)) {
                suppressedCount.incrementAndGet();
                return true;
            }
        }
        if (!s.includeRules.isEmpty()) {
            for (PatternRule rule : s.includeRules) {
                if (rule.matches(upperMethod, lowerHost, rawPath, normPath)) {
                    return false;
                }
            }
            suppressedCount.incrementAndGet();
            return true;
        }
        return false;
    }

    private Snapshot loadFromDisk(File file) {
        if (file == null || !file.isFile()) {
            return Snapshot.DEFAULT;
        }
        long len = file.length();
        long mtime = file.lastModified();
        if (len <= 0L || len > MAX_FILE_BYTES) {
            return new Snapshot(
                    DedupMode.ONCE_COMPLETE,
                    true,
                    false,
                    Collections.emptyList(),
                    Collections.emptyList(),
                    Collections.emptyList(),
                    mtime
            );
        }

        DedupMode dedupMode = DedupMode.ONCE_COMPLETE;
        boolean upgradeOnNewParams = true;
        boolean allowProtobuf = false;
        List<PatternRule> includes = new ArrayList<>();
        List<PatternRule> excludes = new ArrayList<>();
        List<PatternRule> allowBinary = new ArrayList<>();

        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            loggedReadWarning.set(false);
            String rawLine;
            while ((rawLine = br.readLine()) != null) {
                String trimmed = rawLine.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                int eq = trimmed.indexOf('=');
                if (eq <= 0 || eq + 1 >= trimmed.length()) {
                    continue;
                }
                String key = trimmed.substring(0, eq).trim().toLowerCase(Locale.US);
                String val = trimmed.substring(eq + 1).trim();
                int hash = val.indexOf('#');
                if (hash >= 0) {
                    val = val.substring(0, hash).trim();
                }
                if (val.isEmpty()) {
                    continue;
                }
                if ("dedup_mode".equals(key)) {
                    String lowerVal = val.toLowerCase(Locale.US);
                    if ("off".equals(lowerVal) || "none".equals(lowerVal) || "disabled".equals(lowerVal)) {
                        dedupMode = DedupMode.OFF;
                    } else if ("once_complete".equals(lowerVal) || "on".equals(lowerVal)) {
                        dedupMode = DedupMode.ONCE_COMPLETE;
                    }
                } else if ("upgrade_on_new_params".equals(key)) {
                    String lowerVal = val.toLowerCase(Locale.US);
                    if ("false".equals(lowerVal) || "0".equals(lowerVal) || "off".equals(lowerVal) || "no".equals(lowerVal)) {
                        upgradeOnNewParams = false;
                    } else if ("true".equals(lowerVal) || "1".equals(lowerVal) || "on".equals(lowerVal) || "yes".equals(lowerVal)) {
                        upgradeOnNewParams = true;
                    }
                } else if ("allow_protobuf".equals(key)) {
                    String lowerVal = val.toLowerCase(Locale.US);
                    if ("true".equals(lowerVal) || "1".equals(lowerVal) || "on".equals(lowerVal) || "yes".equals(lowerVal)) {
                        allowProtobuf = true;
                    } else if ("false".equals(lowerVal) || "0".equals(lowerVal) || "off".equals(lowerVal) || "no".equals(lowerVal)) {
                        allowProtobuf = false;
                    }
                } else if ("include".equals(key)) {
                    if (includes.size() < MAX_RULES) {
                        PatternRule rule = parsePatternRule(val);
                        if (rule != null) {
                            includes.add(rule);
                        }
                    }
                } else if ("exclude".equals(key)) {
                    if (excludes.size() < MAX_RULES) {
                        PatternRule rule = parsePatternRule(val);
                        if (rule != null) {
                            excludes.add(rule);
                        }
                    }
                } else if ("allow_binary_pattern".equals(key)) {
                    if (allowBinary.size() < MAX_RULES) {
                        PatternRule rule = parsePatternRule(val);
                        if (rule != null) {
                            allowBinary.add(rule);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            if (loggedReadWarning.compareAndSet(false, true)) {
                RuntimeLogger.w("CapturePolicyRegistry failed to read " + file.getAbsolutePath()
                        + ": " + t.getClass().getSimpleName());
            }
            return Snapshot.DEFAULT;
        }

        return new Snapshot(
                dedupMode,
                upgradeOnNewParams,
                allowProtobuf,
                Collections.unmodifiableList(includes),
                Collections.unmodifiableList(excludes),
                Collections.unmodifiableList(allowBinary),
                mtime
        );
    }

    static PatternRule parsePatternRule(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        String method = "";
        String target = trimmed;
        int sp = trimmed.indexOf(' ');
        if (sp > 0 && sp + 1 < trimmed.length()) {
            String candidateMethod = trimmed.substring(0, sp).trim().toUpperCase(Locale.US);
            if ("ANY".equals(candidateMethod) || "*".equals(candidateMethod)) {
                method = "";
                target = trimmed.substring(sp + 1).trim();
            } else if (isHttpMethodToken(candidateMethod)) {
                method = candidateMethod;
                target = trimmed.substring(sp + 1).trim();
            }
        }
        if (target.startsWith("https://")) {
            target = target.substring(8);
        } else if (target.startsWith("http://")) {
            target = target.substring(7);
        }
        int q = target.indexOf('?');
        if (q >= 0) {
            target = target.substring(0, q);
        }
        if (target.isEmpty()) {
            return null;
        }

        int slash = target.indexOf('/');
        String hostPart;
        String pathPart;
        if (slash >= 0) {
            hostPart = target.substring(0, slash).trim().toLowerCase(Locale.US);
            pathPart = target.substring(slash).trim();
        } else {
            hostPart = target.trim().toLowerCase(Locale.US);
            pathPart = "";
        }
        if (hostPart.isEmpty()) {
            return null;
        }

        boolean hostWildcard = false;
        String hostPattern = hostPart;
        if ("*".equals(hostPart)) {
            hostWildcard = true;
            hostPattern = "*";
        } else if (hostPart.startsWith("*.")) {
            String suffix = hostPart.substring(1); // ".domain.com"
            if (suffix.length() <= 1) {
                return null;
            }
            hostWildcard = true;
            hostPattern = suffix;
        }

        boolean pathPrefix = false;
        String pathPattern = "";
        if (!pathPart.isEmpty()) {
            if ("/*".equals(pathPart) || "*".equals(pathPart)) {
                pathPattern = "";
            } else if (pathPart.endsWith("*")) {
                pathPrefix = true;
                pathPattern = pathPart.substring(0, pathPart.length() - 1);
            } else {
                pathPattern = EndpointNormalizer.normalizePath(pathPart);
            }
        }
        return new PatternRule(trimmed, method, hostPattern, hostWildcard, pathPattern, pathPrefix);
    }

    private static boolean isHttpMethodToken(String s) {
        if (s == null || s.isEmpty() || s.length() > 12) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 'A' || c > 'Z') {
                return false;
            }
        }
        return true;
    }
}
