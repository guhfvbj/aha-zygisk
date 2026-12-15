package com.aha.zygisk.capture;

import com.aha.zygisk.runtime.RuntimeLogger;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Cross-restart monotonic completeness-aware endpoint deduplication index stored at
 * {@code <captureDir>/captured_endpoints.idx}.
 *
 * <p>Tracks normalized endpoint keys ({@code "METHOD host/normalized_path"}) with monotonic
 * completeness levels ({@link CompletenessLevel#INCOMPLETE} &lt; {@link CompletenessLevel#PARTIAL}
 * &lt; {@link CompletenessLevel#COMPLETE}), richness score ({@code 0..1000}), and observed request
 * parameter keys:
 * <ul>
 *   <li>Upgrades when an endpoint progresses from incomplete/hollow ({@code PARTIAL}) to a
 *       substantive 2xx response ({@code COMPLETE}), or when a {@code COMPLETE} call introduces
 *       brand-new request parameter keys while {@code upgradeOnNewParams} is enabled;</li>
 *   <li>Strictly never downgrades a {@code COMPLETE} endpoint when later calls return empty lists,
 *       business errors, or non-2xx failures;</li>
 *   <li>Short-circuits before body cloning/decompression once an endpoint is {@code COMPLETE} and
 *       no new query parameter keys are present.</li>
 * </ul>
 */
public final class CapturedEndpointIndex {

    public static final String FILENAME = "captured_endpoints.idx";
    public static final String LOCK_FILENAME = ".captured_endpoints.lock";
    public static final String HEADER_VERSION = "# aha.captured_index.v2";
    public static final int MAX_ENTRIES = 512;
    public static final int MAX_FILE_BYTES = 192 * 1024;
    public static final int MAX_SEED_SCAN_BYTES = 2 * 1024 * 1024;
    public static final long DEFAULT_FLUSH_DEBOUNCE_MS = 2_000L;
    public static final int MAX_PARAM_KEYS = 32;
    public static final int PARTIAL_UPGRADE_SCORE_DELTA = 25;

    private static final int MAX_JSON_TRAVERSE_DEPTH = 4;
    private static final int MAX_JSON_TRAVERSE_NODES = 128;
    private static final int MAX_COUNTED_LEAVES = 64;
    private static final int MAX_COUNTED_ARRAY_LEN = 32;

    private static final Set<String> PRIMARY_ARRAY_KEYS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "data", "items", "list", "results", "records", "feeds", "rows", "entries"
    )));

    private static final Set<String> ERROR_MESSAGE_KEYS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "message", "msg", "error", "errmsg", "err_msg", "errormessage"
    )));

    @FunctionalInterface
    public interface Clock {
        long nowMs();
    }

    public enum CompletenessLevel {
        INCOMPLETE(0),
        PARTIAL(1),
        COMPLETE(2);

        public final int rank;

        CompletenessLevel(int rank) {
            this.rank = rank;
        }

        public static CompletenessLevel fromRank(int rank) {
            if (rank >= 2) {
                return COMPLETE;
            }
            if (rank == 1) {
                return PARTIAL;
            }
            return INCOMPLETE;
        }
    }

    public static final class CompletenessResult {
        public final CompletenessLevel level;
        public final int richnessScore;
        public final Set<String> paramKeys;

        public CompletenessResult(CompletenessLevel level, int richnessScore, Set<String> paramKeys) {
            this.level = level != null ? level : CompletenessLevel.INCOMPLETE;
            this.richnessScore = Math.max(0, Math.min(1000, richnessScore));
            this.paramKeys = freezeSortedKeys(paramKeys);
        }
    }

    public enum SubmitAction {
        ALLOW_INITIAL,
        ALLOW_UPGRADE,
        DROP_ALREADY_COMPLETE
    }

    public static final class SubmitDecision {
        public final SubmitAction action;
        public final CompletenessResult incoming;

        public SubmitDecision(SubmitAction action, CompletenessResult incoming) {
            this.action = action;
            this.incoming = incoming;
        }

        public boolean shouldEmit() {
            return action == SubmitAction.ALLOW_INITIAL || action == SubmitAction.ALLOW_UPGRADE;
        }

        public boolean isUpgrade() {
            return action == SubmitAction.ALLOW_UPGRADE;
        }
    }

    public static final class Entry {
        public final String endpointKey;
        public final CompletenessLevel level;
        public final boolean complete;
        public final int richnessScore;
        public final int samplesKept;
        public final long capturedAtMs;
        public final String schemaFingerprint;
        public final Set<String> seenParamKeys;
        public final boolean manualLocked;

        Entry(
                String endpointKey,
                CompletenessLevel level,
                int richnessScore,
                int samplesKept,
                long capturedAtMs,
                String schemaFingerprint,
                Set<String> seenParamKeys,
                boolean manualLocked
        ) {
            this.endpointKey = endpointKey;
            this.level = level != null ? level : CompletenessLevel.INCOMPLETE;
            this.complete = this.level == CompletenessLevel.COMPLETE;
            this.richnessScore = Math.max(0, Math.min(1000, richnessScore));
            this.samplesKept = Math.max(0, samplesKept);
            this.capturedAtMs = Math.max(0L, capturedAtMs);
            this.schemaFingerprint = sanitizeToken(schemaFingerprint);
            this.seenParamKeys = freezeSortedKeys(seenParamKeys);
            this.manualLocked = manualLocked;
        }
    }

    private static final class JsonStats {
        int visitedNodes = 0;
        int nonNullLeafFields = 0;
        int maxArraySize = 0;
        boolean hasEmptyPrimaryArray = false;
    }

    private final File captureDir;
    private final File indexFile;
    private final File lockFile;
    private final long appVersionCode;
    private final long flushDebounceMs;
    private final Clock clock;

    private final Object ioLock = new Object();
    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final Set<String> pendingRemovals = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final AtomicLong suppressedCount = new AtomicLong(0L);
    private final AtomicBoolean dirty = new AtomicBoolean(false);
    private final AtomicLong lastFlushMs = new AtomicLong(0L);

    public CapturedEndpointIndex(File captureDir, long appVersionCode) {
        this(captureDir, appVersionCode, DEFAULT_FLUSH_DEBOUNCE_MS, System::currentTimeMillis);
    }

    public CapturedEndpointIndex(File captureDir, long appVersionCode, long flushDebounceMs, Clock clock) {
        this.captureDir = captureDir;
        this.indexFile = captureDir != null ? new File(captureDir, FILENAME) : null;
        this.lockFile = captureDir != null ? new File(captureDir, LOCK_FILENAME) : null;
        this.appVersionCode = Math.max(0L, appVersionCode);
        this.flushDebounceMs = Math.max(0L, flushDebounceMs);
        this.clock = clock != null ? clock : System::currentTimeMillis;
        initializeOnStartup();
    }

    public static CapturedEndpointIndex forCaptureDir(File captureDir, long appVersionCode) {
        if (captureDir == null) {
            return null;
        }
        return new CapturedEndpointIndex(captureDir, appVersionCode);
    }

    public File getCaptureDir() {
        return captureDir;
    }

    public File getIndexFile() {
        return indexFile;
    }

    public long getAppVersionCode() {
        return appVersionCode;
    }

    public int getCompleteCount() {
        int count = 0;
        for (Entry e : entries.values()) {
            if (e != null && e.level == CompletenessLevel.COMPLETE) {
                count++;
            }
        }
        return count;
    }

    public int getPartialCount() {
        int count = 0;
        for (Entry e : entries.values()) {
            if (e != null && e.level != CompletenessLevel.COMPLETE) {
                count++;
            }
        }
        return count;
    }

    public int getTotalEntryCount() {
        return entries.size();
    }

    public long getSuppressedCount() {
        return suppressedCount.get();
    }

    public void recordSuppressed() {
        suppressedCount.incrementAndGet();
    }

    public Entry getEntry(String endpointKey) {
        String canonical = canonicalizeEndpointKey(endpointKey);
        return canonical.isEmpty() ? null : entries.get(canonical);
    }

    public List<Entry> getEntriesSnapshot() {
        List<Entry> out = new ArrayList<>(entries.values());
        out.sort(Comparator.comparing(e -> e.endpointKey));
        return Collections.unmodifiableList(out);
    }

    /**
     * Returns {@code true} iff {@code record} reaches {@link CompletenessLevel#COMPLETE}.
     */
    public static boolean isCompleteRecord(CaptureRecord record) {
        return evaluateCompleteness(record).level == CompletenessLevel.COMPLETE;
    }

    /**
     * Evaluates deterministic completeness level, richness score (0..1000), and observed request
     * parameter keys for a {@link CaptureRecord}.
     */
    public static CompletenessResult evaluateCompleteness(CaptureRecord record) {
        if (record == null) {
            return new CompletenessResult(CompletenessLevel.INCOMPLETE, 0, Collections.emptySet());
        }
        Set<String> paramKeys = extractParamKeys(record);
        return evaluateCompletenessPayload(
                record.statusCode,
                record.error,
                record.responseBody,
                record.responseBodyTruncated,
                paramKeys
        );
    }

    static CompletenessResult evaluateCompletenessPayload(
            int statusCode,
            String error,
            String responseBody,
            boolean responseBodyTruncated,
            Set<String> paramKeys
    ) {
        Set<String> safeParams = freezeSortedKeys(paramKeys);
        if (statusCode < 200 || statusCode >= 300) {
            return new CompletenessResult(CompletenessLevel.INCOMPLETE, 0, safeParams);
        }
        if (error != null && !error.isEmpty()) {
            return new CompletenessResult(CompletenessLevel.INCOMPLETE, 0, safeParams);
        }
        if (statusCode == 204) {
            return new CompletenessResult(CompletenessLevel.COMPLETE, 600, safeParams);
        }
        if (responseBody == null) {
            return new CompletenessResult(CompletenessLevel.INCOMPLETE, 0, safeParams);
        }
        String trimmed = responseBody.trim();
        if (trimmed.isEmpty()) {
            return new CompletenessResult(CompletenessLevel.INCOMPLETE, 0, safeParams);
        }

        char first = trimmed.charAt(0);
        if (first == '{' || first == '[') {
            return evaluateJsonBody(trimmed, responseBodyTruncated, safeParams);
        }

        // Base64-encoded binary/Protobuf payload captured under allow_protobuf / allow_binary_pattern
        if (trimmed.startsWith("base64:")) {
            if (trimmed.length() > 11) {
                int score = Math.min(1000, 600 + Math.min(50, safeParams.size() * 10));
                return new CompletenessResult(CompletenessLevel.COMPLETE, score, safeParams);
            }
            return new CompletenessResult(CompletenessLevel.PARTIAL, 150, safeParams);
        }

        // Non-JSON text body (HTML/XML/plain text)
        if (trimmed.length() < 32) {
            return new CompletenessResult(CompletenessLevel.PARTIAL, 150, safeParams);
        }
        int score = Math.min(1000, 550 + Math.min(50, safeParams.size() * 10));
        return new CompletenessResult(CompletenessLevel.COMPLETE, score, safeParams);
    }

    private static CompletenessResult evaluateJsonBody(
            String trimmed,
            boolean truncated,
            Set<String> paramKeys
    ) {
        try {
            if (trimmed.charAt(0) == '[') {
                JSONArray rootArr = new JSONArray(trimmed);
                if (rootArr.length() == 0) {
                    return new CompletenessResult(CompletenessLevel.PARTIAL, 100, paramKeys);
                }
                JsonStats stats = new JsonStats();
                stats.maxArraySize = Math.min(MAX_COUNTED_ARRAY_LEN, rootArr.length());
                traverseJson(rootArr, 0, stats);
                int score = Math.min(1000, 500
                        + Math.min(250, stats.nonNullLeafFields * 8)
                        + Math.min(200, stats.maxArraySize * 20)
                        + Math.min(50, paramKeys.size() * 10));
                return new CompletenessResult(CompletenessLevel.COMPLETE, score, paramKeys);
            }

            JSONObject root = new JSONObject(trimmed);
            if (root.length() == 0) {
                return new CompletenessResult(CompletenessLevel.PARTIAL, 100, paramKeys);
            }

            if (isBusinessErrorEnvelope(root)) {
                return new CompletenessResult(CompletenessLevel.PARTIAL, 100, paramKeys);
            }

            JsonStats stats = new JsonStats();
            traverseJson(root, 0, stats);
            boolean hasNullOrEmptyData = hasNullOrEmptyDataField(root);
            boolean hasEmptyPrimary = stats.hasEmptyPrimaryArray || hasEmptyPrimaryArrayField(root);

            if ((hasEmptyPrimary && stats.maxArraySize == 0)
                    || (hasNullOrEmptyData && stats.maxArraySize == 0)
                    || (stats.maxArraySize == 0 && stats.nonNullLeafFields <= 2)) {
                int score = Math.min(399, 100 + stats.nonNullLeafFields * 20);
                return new CompletenessResult(CompletenessLevel.PARTIAL, score, paramKeys);
            }

            int score = Math.min(1000, 500
                    + Math.min(250, stats.nonNullLeafFields * 8)
                    + Math.min(200, stats.maxArraySize * 20)
                    + Math.min(50, paramKeys.size() * 10));
            return new CompletenessResult(CompletenessLevel.COMPLETE, score, paramKeys);
        } catch (Throwable ignored) {
            // Large JSON payloads truncated at the 64 KiB capture cap cannot parse closing braces,
            // yet represent substantive captured data.
            if (truncated || trimmed.length() >= 256) {
                int score = Math.min(1000, 650 + Math.min(50, paramKeys.size() * 10));
                return new CompletenessResult(CompletenessLevel.COMPLETE, score, paramKeys);
            }
            if (trimmed.length() < 32) {
                return new CompletenessResult(CompletenessLevel.PARTIAL, 120, paramKeys);
            }
            return new CompletenessResult(CompletenessLevel.PARTIAL, 200, paramKeys);
        }
    }

    private static boolean isBusinessErrorEnvelope(JSONObject root) {
        boolean hasErrorCode = false;
        boolean hasErrorMsg = false;

        Iterator<String> it = root.keys();
        while (it.hasNext()) {
            String key = it.next();
            if (key == null) continue;
            String lower = key.toLowerCase(Locale.US);
            Object val = root.opt(key);

            if ("status".equals(lower) || "code".equals(lower)) {
                if (val instanceof Number) {
                    int n = ((Number) val).intValue();
                    if (n != 0 && n != 200) {
                        hasErrorCode = true;
                    }
                }
            } else if ("errcode".equals(lower) || "err_code".equals(lower) || "error_code".equals(lower)) {
                if (val instanceof Number && ((Number) val).intValue() != 0) {
                    hasErrorCode = true;
                }
            } else if ("success".equals(lower) || "ok".equals(lower)) {
                if (Boolean.FALSE.equals(val)) {
                    hasErrorCode = true;
                }
            } else if (ERROR_MESSAGE_KEYS.contains(lower)) {
                if (val instanceof String && !((String) val).trim().isEmpty()) {
                    hasErrorMsg = true;
                }
            }
        }

        if (!hasErrorCode || !hasErrorMsg) {
            return false;
        }
        return !hasSubstantiveDataField(root);
    }

    private static boolean hasSubstantiveDataField(JSONObject root) {
        if (!root.has("data")) {
            return false;
        }
        Object data = root.opt("data");
        if (data == null || data == JSONObject.NULL) {
            return false;
        }
        if (data instanceof JSONArray) {
            return ((JSONArray) data).length() > 0;
        }
        if (data instanceof JSONObject) {
            return ((JSONObject) data).length() > 0;
        }
        if (data instanceof String) {
            return !((String) data).trim().isEmpty();
        }
        return true;
    }

    private static boolean hasNullOrEmptyDataField(JSONObject root) {
        if (!root.has("data")) {
            return false;
        }
        Object data = root.opt("data");
        if (data == null || data == JSONObject.NULL) {
            return true;
        }
        if (data instanceof String) {
            return ((String) data).trim().isEmpty();
        }
        if (data instanceof JSONObject) {
            return ((JSONObject) data).length() == 0;
        }
        if (data instanceof JSONArray) {
            return ((JSONArray) data).length() == 0;
        }
        return false;
    }

    private static boolean hasEmptyPrimaryArrayField(JSONObject root) {
        Iterator<String> it = root.keys();
        while (it.hasNext()) {
            String key = it.next();
            if (key == null) continue;
            Object val = root.opt(key);
            String lower = key.toLowerCase(Locale.US);
            if (PRIMARY_ARRAY_KEYS.contains(lower) && val instanceof JSONArray && ((JSONArray) val).length() == 0) {
                return true;
            }
            if ("data".equals(lower) && val instanceof JSONObject) {
                JSONObject dataObj = (JSONObject) val;
                Iterator<String> dit = dataObj.keys();
                while (dit.hasNext()) {
                    String dk = dit.next();
                    if (dk != null && PRIMARY_ARRAY_KEYS.contains(dk.toLowerCase(Locale.US))) {
                        Object dv = dataObj.opt(dk);
                        if (dv instanceof JSONArray && ((JSONArray) dv).length() == 0) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private static void traverseJson(Object node, int depth, JsonStats stats) {
        if (node == null || node == JSONObject.NULL
                || depth > MAX_JSON_TRAVERSE_DEPTH
                || stats.visitedNodes >= MAX_JSON_TRAVERSE_NODES) {
            return;
        }
        stats.visitedNodes++;
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            Iterator<String> it = obj.keys();
            while (it.hasNext() && stats.visitedNodes < MAX_JSON_TRAVERSE_NODES) {
                String k = it.next();
                if (k == null) continue;
                Object v = obj.opt(k);
                if (v == null || v == JSONObject.NULL) {
                    continue;
                }
                if (v instanceof JSONArray) {
                    JSONArray arr = (JSONArray) v;
                    if (arr.length() == 0) {
                        if (depth <= 1 && PRIMARY_ARRAY_KEYS.contains(k.toLowerCase(Locale.US))) {
                            stats.hasEmptyPrimaryArray = true;
                        }
                    } else {
                        int capped = Math.min(MAX_COUNTED_ARRAY_LEN, arr.length());
                        if (capped > stats.maxArraySize) {
                            stats.maxArraySize = capped;
                        }
                        traverseJson(arr, depth + 1, stats);
                    }
                } else if (v instanceof JSONObject) {
                    traverseJson(v, depth + 1, stats);
                } else {
                    countLeaf(v, stats);
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            int capped = Math.min(MAX_COUNTED_ARRAY_LEN, arr.length());
            if (capped > stats.maxArraySize) {
                stats.maxArraySize = capped;
            }
            int sampleElems = Math.min(arr.length(), 4);
            for (int i = 0; i < sampleElems && stats.visitedNodes < MAX_JSON_TRAVERSE_NODES; i++) {
                Object elem = arr.opt(i);
                if (elem instanceof JSONObject || elem instanceof JSONArray) {
                    traverseJson(elem, depth + 1, stats);
                } else {
                    countLeaf(elem, stats);
                }
            }
        } else {
            countLeaf(node, stats);
        }
    }

    private static void countLeaf(Object val, JsonStats stats) {
        if (val == null || val == JSONObject.NULL || stats.nonNullLeafFields >= MAX_COUNTED_LEAVES) {
            return;
        }
        if (val instanceof String) {
            if (!((String) val).trim().isEmpty()) {
                stats.nonNullLeafFields++;
            }
        } else if (val instanceof Number || val instanceof Boolean) {
            stats.nonNullLeafFields++;
        }
    }

    /**
     * Extracts sanitized request parameter keys from query parameters and top-level JSON request
     * body keys (capped at {@value #MAX_PARAM_KEYS}).
     */
    public static Set<String> extractParamKeys(CaptureRecord record) {
        if (record == null) {
            return Collections.emptySet();
        }
        TreeSet<String> keys = new TreeSet<>();
        if (record.queryParams != null && !record.queryParams.isEmpty()) {
            for (String k : record.queryParams.keySet()) {
                addSanitizedParamKey(keys, k);
            }
        } else if (record.url != null && !record.url.isEmpty()) {
            extractQueryParamKeysInto(record.url, keys);
        }
        if (record.requestBody != null && !record.requestBody.isEmpty() && keys.size() < MAX_PARAM_KEYS) {
            String trimmed = record.requestBody.trim();
            if (trimmed.startsWith("{")) {
                try {
                    JSONObject bodyObj = new JSONObject(trimmed);
                    Iterator<String> it = bodyObj.keys();
                    while (it.hasNext() && keys.size() < MAX_PARAM_KEYS) {
                        addSanitizedParamKey(keys, it.next());
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return keys.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(keys);
    }

    public static Set<String> extractQueryParamKeys(String url) {
        if (url == null || url.isEmpty() || url.indexOf('?') < 0) {
            return Collections.emptySet();
        }
        TreeSet<String> keys = new TreeSet<>();
        extractQueryParamKeysInto(url, keys);
        return keys.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(keys);
    }

    private static void extractQueryParamKeysInto(String url, TreeSet<String> out) {
        int q = url.indexOf('?');
        if (q < 0 || q + 1 >= url.length()) {
            return;
        }
        int hash = url.indexOf('#', q + 1);
        String query = hash > q ? url.substring(q + 1, hash) : url.substring(q + 1);
        int start = 0;
        while (start < query.length() && out.size() < MAX_PARAM_KEYS) {
            int amp = query.indexOf('&', start);
            String pair = amp >= 0 ? query.substring(start, amp) : query.substring(start);
            start = amp >= 0 ? amp + 1 : query.length();
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String rawKey = eq >= 0 ? pair.substring(0, eq) : pair;
            addSanitizedParamKey(out, rawKey);
        }
    }

    private static void addSanitizedParamKey(TreeSet<String> out, String rawKey) {
        if (rawKey == null || out.size() >= MAX_PARAM_KEYS) {
            return;
        }
        String cleaned = sanitizeParamKey(rawKey);
        if (!cleaned.isEmpty()) {
            out.add(cleaned);
        }
    }

    private static String sanitizeParamKey(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(trimmed.length(), 48));
        for (int i = 0; i < trimmed.length() && sb.length() < 48; i++) {
            char c = trimmed.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static boolean hasNewParamKeys(Set<String> existing, Set<String> incoming) {
        if (incoming == null || incoming.isEmpty()) {
            return false;
        }
        if (existing == null || existing.isEmpty()) {
            return true;
        }
        for (String k : incoming) {
            if (!existing.contains(k)) {
                return true;
            }
        }
        return false;
    }

    /**
     * O(1) lock-free pre-body check. Returns {@code true} only when the endpoint is already
     * {@link CompletenessLevel#COMPLETE} (or manually locked) and no unseen query parameter keys
     * require an upgrade check.
     */
    public boolean shouldSkipBeforeBody(String method, String url, boolean upgradeOnNewParams) {
        maybeFlushDebounced();
        if (entries.isEmpty() || url == null || url.isEmpty()) {
            return false;
        }
        String key = buildCanonicalKeyFromUrl(method, url);
        if (key.isEmpty()) {
            return false;
        }
        Entry e = entries.get(key);
        if (e == null) {
            return false;
        }
        if (e.manualLocked) {
            return true;
        }
        if (e.level != CompletenessLevel.COMPLETE) {
            return false;
        }
        if (!upgradeOnNewParams) {
            return true;
        }
        Set<String> queryKeys = extractQueryParamKeys(url);
        return queryKeys.isEmpty() || e.seenParamKeys.containsAll(queryKeys);
    }

    /**
     * O(1) lock-free check against already-complete normalized endpoints.
     */
    public boolean isComplete(String method, String url) {
        maybeFlushDebounced();
        if (entries.isEmpty() || url == null || url.isEmpty()) {
            return false;
        }
        String key = buildCanonicalKeyFromUrl(method, url);
        if (key.isEmpty()) {
            return false;
        }
        Entry e = entries.get(key);
        return e != null && e.level == CompletenessLevel.COMPLETE;
    }

    /**
     * O(1) lock-free check using a pre-normalized {@code endpointKey}
     * ({@code "METHOD host/normalized_path"}).
     */
    public boolean isCompleteKey(String endpointKey) {
        maybeFlushDebounced();
        if (entries.isEmpty() || endpointKey == null || endpointKey.isEmpty()) {
            return false;
        }
        String canonical = canonicalizeEndpointKey(endpointKey);
        if (canonical.isEmpty()) {
            return false;
        }
        Entry e = entries.get(canonical);
        return e != null && e.level == CompletenessLevel.COMPLETE;
    }

    /**
     * Monotonic submit evaluation: determines whether an incoming {@link CaptureRecord} should be
     * admitted as initial capture, admitted as a completeness/parameter upgrade, or dropped without
     * ever downgrading a stronger existing entry.
     */
    public SubmitDecision evaluateForSubmit(
            String endpointKey,
            CaptureRecord record,
            boolean upgradeOnNewParams
    ) {
        CompletenessResult incoming = evaluateCompleteness(record);
        String canonical = canonicalizeEndpointKey(endpointKey);
        if (canonical.isEmpty()) {
            return new SubmitDecision(SubmitAction.ALLOW_INITIAL, incoming);
        }
        Entry existing = entries.get(canonical);
        if (existing == null) {
            return new SubmitDecision(SubmitAction.ALLOW_INITIAL, incoming);
        }
        if (existing.manualLocked) {
            return new SubmitDecision(SubmitAction.DROP_ALREADY_COMPLETE, incoming);
        }
        if (existing.level == CompletenessLevel.COMPLETE) {
            if (incoming.level != CompletenessLevel.COMPLETE) {
                return new SubmitDecision(SubmitAction.DROP_ALREADY_COMPLETE, incoming);
            }
            if (upgradeOnNewParams && hasNewParamKeys(existing.seenParamKeys, incoming.paramKeys)) {
                return new SubmitDecision(SubmitAction.ALLOW_UPGRADE, incoming);
            }
            return new SubmitDecision(SubmitAction.DROP_ALREADY_COMPLETE, incoming);
        }

        // existing.level < COMPLETE (PARTIAL or INCOMPLETE)
        if (incoming.level.rank > existing.level.rank) {
            return new SubmitDecision(SubmitAction.ALLOW_UPGRADE, incoming);
        }
        if (incoming.level == CompletenessLevel.PARTIAL && existing.level == CompletenessLevel.PARTIAL) {
            if (incoming.richnessScore >= existing.richnessScore + PARTIAL_UPGRADE_SCORE_DELTA
                    || (upgradeOnNewParams && hasNewParamKeys(existing.seenParamKeys, incoming.paramKeys))) {
                return new SubmitDecision(SubmitAction.ALLOW_UPGRADE, incoming);
            }
        }
        return new SubmitDecision(SubmitAction.DROP_ALREADY_COMPLETE, incoming);
    }

    /**
     * Monotonically commits a persisted record's completeness state into the index. Never
     * downgrades an existing entry and never records {@link CompletenessLevel#INCOMPLETE} entries
     * so failed/empty calls remain retryable.
     */
    public boolean commitAfterEmit(
            String endpointKey,
            CompletenessResult incoming,
            String schemaFingerprint,
            long capturedAtMs
    ) {
        if (incoming == null || incoming.level == CompletenessLevel.INCOMPLETE) {
            return false;
        }
        String canonical = canonicalizeEndpointKey(endpointKey);
        if (canonical.isEmpty()) {
            return false;
        }
        long ts = capturedAtMs > 0L ? capturedAtMs : clock.nowMs();
        String fp = sanitizeToken(schemaFingerprint);

        boolean changed = false;
        synchronized (ioLock) {
            pendingRemovals.remove(canonical);
            Entry existing = entries.get(canonical);
            if (existing != null && existing.manualLocked) {
                return false;
            }
            if (existing != null && incoming.level.rank < existing.level.rank) {
                return false;
            }
            if (existing == null && entries.size() >= MAX_ENTRIES) {
                evictOldestLocked();
            }

            TreeSet<String> mergedParams = new TreeSet<>();
            if (existing != null) {
                mergedParams.addAll(existing.seenParamKeys);
            }
            for (String pk : incoming.paramKeys) {
                if (mergedParams.size() < MAX_PARAM_KEYS) {
                    mergedParams.add(pk);
                }
            }

            CompletenessLevel newLevel = (existing != null && existing.level.rank > incoming.level.rank)
                    ? existing.level
                    : incoming.level;
            int newScore = existing != null
                    ? Math.max(existing.richnessScore, incoming.richnessScore)
                    : incoming.richnessScore;
            int newKept = existing != null ? existing.samplesKept + 1 : 1;
            String newFp = !fp.isEmpty() ? fp : (existing != null ? existing.schemaFingerprint : "");

            entries.put(canonical, new Entry(
                    canonical,
                    newLevel,
                    newScore,
                    newKept,
                    ts,
                    newFp,
                    mergedParams,
                    false
            ));
            dirty.set(true);
            changed = true;
        }

        if (changed) {
            maybeFlushDebounced();
        }
        return changed;
    }

    /**
     * Marks a normalized endpoint key as {@link CompletenessLevel#COMPLETE}.
     */
    public boolean markComplete(String endpointKey, String schemaFingerprint, long capturedAtMs) {
        return commitAfterEmit(
                endpointKey,
                new CompletenessResult(CompletenessLevel.COMPLETE, 600, Collections.emptySet()),
                schemaFingerprint,
                capturedAtMs
        );
    }

    /**
     * Removes a single endpoint entry and flushes immediately so only that endpoint re-captures.
     */
    public boolean resetEndpoint(String endpointKey) {
        String canonical = canonicalizeEndpointKey(endpointKey);
        if (canonical.isEmpty()) {
            return false;
        }
        boolean removed;
        synchronized (ioLock) {
            removed = entries.remove(canonical) != null;
            if (removed) {
                pendingRemovals.add(canonical);
                dirty.set(true);
                writeIndexLocked();
            }
        }
        return removed;
    }

    /**
     * Manually locks an endpoint as {@link CompletenessLevel#COMPLETE} (never auto-downgraded or
     * re-captured) and flushes immediately.
     */
    public boolean lockEndpoint(String endpointKey) {
        String canonical = canonicalizeEndpointKey(endpointKey);
        if (canonical.isEmpty()) {
            return false;
        }
        long now = clock.nowMs();
        synchronized (ioLock) {
            pendingRemovals.remove(canonical);
            Entry existing = entries.get(canonical);
            if (existing == null && entries.size() >= MAX_ENTRIES) {
                evictOldestLocked();
            }
            Set<String> params = existing != null ? existing.seenParamKeys : Collections.emptySet();
            int kept = existing != null ? Math.max(1, existing.samplesKept) : 1;
            String fp = existing != null ? existing.schemaFingerprint : "";
            entries.put(canonical, new Entry(
                    canonical,
                    CompletenessLevel.COMPLETE,
                    1000,
                    kept,
                    now,
                    fp,
                    params,
                    true
            ));
            dirty.set(true);
            writeIndexLocked();
        }
        return true;
    }

    /**
     * Reloads {@code captured_endpoints.idx} from disk immediately (used after external CLI edits).
     */
    public int reloadFromDisk() {
        synchronized (ioLock) {
            if (indexFile == null || !indexFile.isFile()) {
                entries.clear();
                dirty.set(false);
                return 0;
            }
            loadFromDiskLocked();
            return entries.size();
        }
    }

    /**
     * Flushes any pending index updates to disk immediately using an atomic write-and-rename.
     */
    public void flushNow() {
        if (indexFile == null) {
            return;
        }
        synchronized (ioLock) {
            if (!dirty.get()) {
                return;
            }
            writeIndexLocked();
        }
    }

    /**
     * Clears all in-memory entries and deletes {@code captured_endpoints.idx} (plus any leftover
     * temporary files) so the next request to any endpoint captures a fresh sample.
     *
     * @return number of entries cleared
     */
    public int reset() {
        int previous = entries.size();
        synchronized (ioLock) {
            entries.clear();
            pendingRemovals.clear();
            dirty.set(false);
            lastFlushMs.set(0L);
            try {
                CaptureFileLock.executeLocked(lockFile, () -> {
                    deleteIndexFilesLocked();
                    return Boolean.TRUE;
                });
            } catch (Throwable ignored) {
                deleteIndexFilesLocked();
            }
        }
        return previous;
    }

    private void maybeFlushDebounced() {
        if (indexFile == null || !dirty.get()) {
            return;
        }
        long now = clock.nowMs();
        long prev = lastFlushMs.get();
        if (prev > 0L && flushDebounceMs > 0L && (now - prev) < flushDebounceMs) {
            return;
        }
        synchronized (ioLock) {
            if (!dirty.get()) {
                return;
            }
            long curNow = clock.nowMs();
            long curPrev = lastFlushMs.get();
            if (curPrev > 0L && flushDebounceMs > 0L && (curNow - curPrev) < flushDebounceMs) {
                return;
            }
            writeIndexLocked();
        }
    }

    private void initializeOnStartup() {
        if (captureDir == null || !captureDir.isDirectory()) {
            return;
        }
        File[] shards = listCaptureShards(captureDir);
        if (shards.length == 0) {
            // Preserve manually-locked entries only if an index explicitly has manual locks?
            // If captures were cleared, reset stale auto-captured index cleanly.
            synchronized (ioLock) {
                entries.clear();
                dirty.set(false);
                deleteIndexFilesLocked();
            }
            return;
        }

        if (indexFile != null && indexFile.isFile()) {
            synchronized (ioLock) {
                loadFromDiskLocked();
            }
            return;
        }

        // Index missing but capture shards exist: bounded monotonic auto-seed from existing .jsonl shards.
        int seeded = seedFromExistingShards(shards);
        if (seeded > 0) {
            flushNow();
        }
    }

    private void loadFromDiskLocked() {
        entries.clear();
        pendingRemovals.clear();
        Map<String, Entry> diskMap = parseIndexFile(indexFile);
        entries.putAll(diskMap);
        dirty.set(false);
        lastFlushMs.set(clock.nowMs());
    }

    private Map<String, Entry> parseIndexFile(File file) {
        Map<String, Entry> out = new java.util.LinkedHashMap<>();
        if (file == null || !file.isFile()) {
            return out;
        }
        long len = file.length();
        if (len <= 0L || len > MAX_FILE_BYTES) {
            return out;
        }
        boolean isV1 = false;
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String rawLine;
            while ((rawLine = br.readLine()) != null) {
                if (out.size() >= MAX_ENTRIES) {
                    break;
                }
                String trimmed = rawLine.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                if (trimmed.startsWith("#")) {
                    if (trimmed.contains("captured_index.v1")) {
                        isV1 = true;
                    } else if (trimmed.contains("captured_index.v2")) {
                        isV1 = false;
                    }
                    continue;
                }
                String[] parts = trimmed.split("\t", -1);
                if (parts.length < 2) {
                    continue;
                }
                String canonical = canonicalizeEndpointKey(parts[0]);
                if (canonical.isEmpty()) {
                    continue;
                }

                // v2 format: endpointKey \t level(0|1|2) \t richnessScore \t samplesKept \t capturedAtMs \t schemaFp \t paramKeys \t manualLocked
                // v1 format: endpointKey \t complete(0|1) \t samplesKept \t capturedAtMs [\t schemaFp]
                if (!isV1 && parts.length >= 6) {
                    int lvlRank = parseIntSafe(parts[1], 0);
                    CompletenessLevel level = CompletenessLevel.fromRank(lvlRank);
                    if (level == CompletenessLevel.INCOMPLETE) {
                        continue;
                    }
                    int score = parseIntSafe(parts[2], level == CompletenessLevel.COMPLETE ? 600 : 150);
                    int kept = Math.max(1, parseIntSafe(parts[3], 1));
                    long ts = parseLongSafe(parts[4], 0L);
                    String fp = sanitizeToken(parts[5]);
                    Set<String> params = parts.length >= 7 ? parseParamKeysCsv(parts[6]) : Collections.emptySet();
                    boolean locked = parts.length >= 8
                            && ("1".equals(parts[7].trim()) || "true".equalsIgnoreCase(parts[7].trim()));
                    if (locked) {
                        level = CompletenessLevel.COMPLETE;
                    }
                    out.put(canonical, new Entry(canonical, level, score, kept, ts, fp, params, locked));
                } else {
                    boolean complete = "1".equals(parts[1].trim())
                            || "true".equalsIgnoreCase(parts[1].trim())
                            || "2".equals(parts[1].trim());
                    if (!complete) {
                        continue;
                    }
                    int kept = parts.length >= 3 ? Math.max(1, parseIntSafe(parts[2], 1)) : 1;
                    long ts = parts.length >= 4 ? parseLongSafe(parts[3], 0L) : 0L;
                    String fp = parts.length >= 5 ? sanitizeToken(parts[4]) : "";
                    out.put(canonical, new Entry(
                            canonical,
                            CompletenessLevel.COMPLETE,
                            600,
                            kept,
                            ts,
                            fp,
                            Collections.emptySet(),
                            false
                    ));
                }
            }
        } catch (Throwable t) {
            RuntimeLogger.w("CapturedEndpointIndex load skipped: " + t.getClass().getSimpleName());
        }
        return out;
    }

    private void mergeDiskEntriesMonotonicallyLocked() {
        Map<String, Entry> diskMap = parseIndexFile(indexFile);
        if (diskMap.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Entry> de : diskMap.entrySet()) {
            String key = de.getKey();
            Entry disk = de.getValue();
            if (key == null || disk == null || pendingRemovals.contains(key)) {
                continue;
            }
            Entry mem = entries.get(key);
            if (mem == null) {
                if (entries.size() >= MAX_ENTRIES) {
                    evictOldestLocked();
                }
                entries.put(key, disk);
                continue;
            }
            boolean mergedLocked = mem.manualLocked || disk.manualLocked;
            CompletenessLevel mergedLevel = mergedLocked
                    ? CompletenessLevel.COMPLETE
                    : (disk.level.rank > mem.level.rank ? disk.level : mem.level);
            int mergedScore = Math.max(mem.richnessScore, disk.richnessScore);
            int mergedKept = Math.max(mem.samplesKept, disk.samplesKept);
            long mergedTs = Math.max(mem.capturedAtMs, disk.capturedAtMs);
            TreeSet<String> mergedParams = new TreeSet<>(mem.seenParamKeys);
            for (String pk : disk.seenParamKeys) {
                if (mergedParams.size() < MAX_PARAM_KEYS) {
                    mergedParams.add(pk);
                }
            }
            String mergedFp;
            if (disk.level.rank > mem.level.rank && !disk.schemaFingerprint.isEmpty()) {
                mergedFp = disk.schemaFingerprint;
            } else if (!mem.schemaFingerprint.isEmpty()) {
                mergedFp = mem.schemaFingerprint;
            } else {
                mergedFp = disk.schemaFingerprint;
            }
            entries.put(key, new Entry(
                    key,
                    mergedLevel,
                    mergedScore,
                    mergedKept,
                    mergedTs,
                    mergedFp,
                    mergedParams,
                    mergedLocked
            ));
        }
    }

    private int seedFromExistingShards(File[] shards) {
        // Scan newest shards first within the bounded byte budget, upgrading monotonically across lines.
        Arrays.sort(shards, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                int cmp = Long.compare(b.lastModified(), a.lastModified());
                if (cmp != 0) {
                    return cmp;
                }
                return b.getName().compareTo(a.getName());
            }
        });

        int scannedBytes = 0;
        int seeded = 0;
        synchronized (ioLock) {
            for (File shard : shards) {
                if (scannedBytes >= MAX_SEED_SCAN_BYTES || entries.size() >= MAX_ENTRIES) {
                    break;
                }
                if (shard == null || !shard.isFile()) {
                    continue;
                }
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(new FileInputStream(shard), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        scannedBytes += line.length() + 1;
                        if (scannedBytes > MAX_SEED_SCAN_BYTES) {
                            break;
                        }
                        String trimmed = line.trim();
                        if (trimmed.isEmpty() || trimmed.charAt(0) != '{') {
                            continue;
                        }
                        try {
                            JSONObject obj = new JSONObject(trimmed);
                            int status = obj.optInt("status_code", 0);
                            String err = obj.optString("error", "");
                            String body = obj.optString("response_body", "");
                            boolean trunc = obj.optBoolean("response_body_truncated", false);
                            String url = obj.optString("url", "");
                            Set<String> params = extractSeedParamKeys(obj, url);

                            CompletenessResult cr = evaluateCompletenessPayload(status, err, body, trunc, params);
                            if (cr.level == CompletenessLevel.INCOMPLETE) {
                                continue;
                            }

                            String epKey = obj.optString("endpoint_key", "");
                            if (epKey.isEmpty()) {
                                String method = obj.optString("method", "");
                                epKey = buildCanonicalKeyFromUrl(method, url);
                            } else {
                                epKey = canonicalizeEndpointKey(epKey);
                            }
                            if (epKey.isEmpty()) {
                                continue;
                            }

                            Entry existing = entries.get(epKey);
                            if (existing == null && entries.size() >= MAX_ENTRIES) {
                                continue;
                            }

                            TreeSet<String> mergedParams = new TreeSet<>();
                            if (existing != null) {
                                mergedParams.addAll(existing.seenParamKeys);
                            }
                            for (String pk : cr.paramKeys) {
                                if (mergedParams.size() < MAX_PARAM_KEYS) {
                                    mergedParams.add(pk);
                                }
                            }
                            CompletenessLevel newLevel = (existing != null && existing.level.rank > cr.level.rank)
                                    ? existing.level
                                    : cr.level;
                            int newScore = existing != null
                                    ? Math.max(existing.richnessScore, cr.richnessScore)
                                    : cr.richnessScore;
                            int newKept = existing != null ? existing.samplesKept + 1 : 1;
                            String fp = sanitizeToken(obj.optString("schema_fingerprint", ""));
                            if (fp.isEmpty() && existing != null) {
                                fp = existing.schemaFingerprint;
                            }
                            long ts = Math.max(
                                    obj.optLong("timestamp_ms", shard.lastModified()),
                                    existing != null ? existing.capturedAtMs : 0L
                            );
                            if (existing == null) {
                                seeded++;
                            }
                            entries.put(epKey, new Entry(epKey, newLevel, newScore, newKept, ts, fp, mergedParams, false));
                        } catch (Throwable ignored) {
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            if (!entries.isEmpty()) {
                dirty.set(true);
            }
        }
        return seeded;
    }

    private static Set<String> extractSeedParamKeys(JSONObject obj, String url) {
        TreeSet<String> out = new TreeSet<>();
        JSONObject qp = obj.optJSONObject("query_params");
        if (qp != null && qp.length() > 0) {
            Iterator<String> it = qp.keys();
            while (it.hasNext() && out.size() < MAX_PARAM_KEYS) {
                addSanitizedParamKey(out, it.next());
            }
        }
        if (url != null && !url.isEmpty() && out.size() < MAX_PARAM_KEYS) {
            extractQueryParamKeysInto(url, out);
        }
        String reqBody = obj.optString("request_body", "").trim();
        if (reqBody.startsWith("{") && out.size() < MAX_PARAM_KEYS) {
            try {
                JSONObject b = new JSONObject(reqBody);
                Iterator<String> it = b.keys();
                while (it.hasNext() && out.size() < MAX_PARAM_KEYS) {
                    addSanitizedParamKey(out, it.next());
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private void writeIndexLocked() {
        if (indexFile == null) {
            return;
        }
        try {
            CaptureFileLock.executeLocked(lockFile, () -> {
                File parent = indexFile.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                // Cross-process Reload-Merge-AtomicRename (strictly monotonic: INCOMPLETE < PARTIAL < COMPLETE).
                mergeDiskEntriesMonotonicallyLocked();

                List<Entry> snapshot = new ArrayList<>(entries.values());
                snapshot.sort(Comparator.comparing(e -> e.endpointKey));

                StringBuilder sb = new StringBuilder(128 + snapshot.size() * 96);
                sb.append(HEADER_VERSION).append('\n');
                sb.append("# app_version_code=").append(appVersionCode).append('\n');
                for (Entry e : snapshot) {
                    if (e == null || e.level == CompletenessLevel.INCOMPLETE || e.endpointKey.isEmpty()) {
                        continue;
                    }
                    sb.append(e.endpointKey)
                            .append('\t').append(e.level.rank)
                            .append('\t').append(e.richnessScore)
                            .append('\t').append(Math.max(1, e.samplesKept))
                            .append('\t').append(e.capturedAtMs)
                            .append('\t').append(e.schemaFingerprint.isEmpty() ? "-" : e.schemaFingerprint)
                            .append('\t').append(formatParamKeysCsv(e.seenParamKeys))
                            .append('\t').append(e.manualLocked ? '1' : '0')
                            .append('\n');
                }

                byte[] payload = sb.toString().getBytes(StandardCharsets.UTF_8);
                File tmp = new File(parent, "." + FILENAME + ".tmp." + System.nanoTime());
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(payload);
                    fos.flush();
                }
                if (!tmp.renameTo(indexFile)) {
                    try (FileOutputStream fos = new FileOutputStream(indexFile)) {
                        fos.write(payload);
                        fos.flush();
                    }
                    tmp.delete();
                }
                pendingRemovals.clear();
                dirty.set(false);
                lastFlushMs.set(clock.nowMs());
                return Boolean.TRUE;
            });
        } catch (Throwable t) {
            RuntimeLogger.w("CapturedEndpointIndex flush skipped: " + t.getClass().getSimpleName());
        }
    }

    private void deleteIndexFilesLocked() {
        if (indexFile != null) {
            try {
                if (indexFile.exists()) {
                    indexFile.delete();
                }
            } catch (Throwable ignored) {
            }
        }
        if (captureDir != null && captureDir.isDirectory()) {
            try {
                File[] tmpFiles = captureDir.listFiles((dir, name) ->
                        name != null && name.startsWith("." + FILENAME + ".tmp"));
                if (tmpFiles != null) {
                    for (File f : tmpFiles) {
                        f.delete();
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void evictOldestLocked() {
        String oldestKey = null;
        long oldestTs = Long.MAX_VALUE;
        for (Map.Entry<String, Entry> e : entries.entrySet()) {
            Entry val = e.getValue();
            if (val != null && val.manualLocked) {
                continue;
            }
            long ts = val != null ? val.capturedAtMs : 0L;
            if (oldestKey == null || ts < oldestTs) {
                oldestKey = e.getKey();
                oldestTs = ts;
            }
        }
        if (oldestKey != null) {
            entries.remove(oldestKey);
        }
    }

    private static File[] listCaptureShards(File dir) {
        if (dir == null || !dir.isDirectory()) {
            return new File[0];
        }
        File[] list = dir.listFiles((d, name) ->
                name != null && name.startsWith("capture-") && name.endsWith(".jsonl"));
        return list != null ? list : new File[0];
    }

    public static String buildCanonicalKeyFromUrl(String method, String url) {
        if (url == null || url.isEmpty()) {
            return "";
        }
        EndpointNormalizer.ParsedUrl parsed = EndpointNormalizer.parseUrl(url);
        if (parsed.host.isEmpty()) {
            return "";
        }
        String normPath = EndpointNormalizer.normalizePath(parsed.path);
        return canonicalizeEndpointKey(EndpointNormalizer.buildEndpointKey(method, parsed.host, normPath));
    }

    public static String canonicalizeEndpointKey(String endpointKey) {
        if (endpointKey == null) {
            return "";
        }
        String trimmed = endpointKey.trim();
        if (trimmed.isEmpty() || trimmed.indexOf('\t') >= 0 || trimmed.indexOf('\n') >= 0 || trimmed.indexOf('\r') >= 0) {
            return "";
        }
        int sp = trimmed.indexOf(' ');
        if (sp <= 0 || sp + 1 >= trimmed.length()) {
            return "";
        }
        String method = trimmed.substring(0, sp).trim().toUpperCase(Locale.US);
        String target = trimmed.substring(sp + 1).trim();
        if (method.isEmpty() || target.isEmpty()) {
            return "";
        }
        int slash = target.indexOf('/');
        String host = slash >= 0 ? target.substring(0, slash).toLowerCase(Locale.US) : target.toLowerCase(Locale.US);
        String path = slash >= 0 ? EndpointNormalizer.normalizePath(target.substring(slash)) : "/";
        if (host.isEmpty()) {
            return "";
        }
        return method + " " + host + path;
    }

    private static Set<String> freezeSortedKeys(Set<String> src) {
        if (src == null || src.isEmpty()) {
            return Collections.emptySet();
        }
        TreeSet<String> copy = new TreeSet<>();
        for (String s : src) {
            if (copy.size() >= MAX_PARAM_KEYS) break;
            String clean = sanitizeParamKey(s);
            if (!clean.isEmpty()) {
                copy.add(clean);
            }
        }
        return copy.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(copy);
    }

    private static String formatParamKeysCsv(Set<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return "-";
        }
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (String k : keys) {
            if (!first) sb.append(',');
            first = false;
            sb.append(k);
        }
        return sb.length() > 0 ? sb.toString() : "-";
    }

    private static Set<String> parseParamKeysCsv(String raw) {
        if (raw == null) {
            return Collections.emptySet();
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || "-".equals(trimmed)) {
            return Collections.emptySet();
        }
        TreeSet<String> out = new TreeSet<>();
        for (String part : trimmed.split(",")) {
            addSanitizedParamKey(out, part);
        }
        return out.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(out);
    }

    private static String sanitizeToken(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        String trimmed = s.trim();
        if ("-".equals(trimmed)) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(trimmed.length(), 64));
        for (int i = 0; i < trimmed.length() && sb.length() < 64; i++) {
            char c = trimmed.charAt(i);
            if (c >= 0x21 && c <= 0x7E) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static int parseIntSafe(String raw, int fallback) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static long parseLongSafe(String raw, long fallback) {
        try {
            return Long.parseLong(raw.trim());
        } catch (Throwable ignored) {
            return fallback;
        }
    }
}
