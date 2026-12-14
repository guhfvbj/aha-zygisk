package com.protohub.zygisk.capture;

import com.protohub.zygisk.runtime.RuntimeLogger;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Cross-restart persistent endpoint deduplication index stored at
 * {@code <captureDir>/captured_endpoints.idx}.
 *
 * <p>Records normalized endpoint keys ({@code "METHOD host/normalized_path"}) for which at least
 * one complete 2xx sample has already been persisted on disk. Subsequent requests to already
 * complete endpoints short-circuit before body cloning/decompression across process restarts until
 * captures are cleared or {@link #reset()} is called.
 */
public final class CapturedEndpointIndex {

    public static final String FILENAME = "captured_endpoints.idx";
    public static final String HEADER_VERSION = "# protohub.captured_index.v1";
    public static final int MAX_ENTRIES = 512;
    public static final int MAX_FILE_BYTES = 128 * 1024;
    public static final int MAX_SEED_SCAN_BYTES = 2 * 1024 * 1024;
    public static final long DEFAULT_FLUSH_DEBOUNCE_MS = 2_000L;

    @FunctionalInterface
    public interface Clock {
        long nowMs();
    }

    public static final class Entry {
        public final String endpointKey;
        public final boolean complete;
        public final int samplesKept;
        public final long capturedAtMs;
        public final String schemaFingerprint;

        Entry(String endpointKey, boolean complete, int samplesKept, long capturedAtMs, String schemaFingerprint) {
            this.endpointKey = endpointKey;
            this.complete = complete;
            this.samplesKept = Math.max(0, samplesKept);
            this.capturedAtMs = Math.max(0L, capturedAtMs);
            this.schemaFingerprint = sanitizeToken(schemaFingerprint);
        }
    }

    private final File captureDir;
    private final File indexFile;
    private final long appVersionCode;
    private final long flushDebounceMs;
    private final Clock clock;

    private final Object ioLock = new Object();
    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final AtomicLong suppressedCount = new AtomicLong(0L);
    private final AtomicBoolean dirty = new AtomicBoolean(false);
    private final AtomicLong lastFlushMs = new AtomicLong(0L);

    public CapturedEndpointIndex(File captureDir, long appVersionCode) {
        this(captureDir, appVersionCode, DEFAULT_FLUSH_DEBOUNCE_MS, System::currentTimeMillis);
    }

    public CapturedEndpointIndex(File captureDir, long appVersionCode, long flushDebounceMs, Clock clock) {
        this.captureDir = captureDir;
        this.indexFile = captureDir != null ? new File(captureDir, FILENAME) : null;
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
            if (e != null && e.complete) {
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

    /**
     * Defines what constitutes a complete response worth locking so repeat visits are skipped.
     * Non-2xx responses, transport errors, and empty non-204 bodies are NOT marked complete,
     * allowing a subsequent valid 2xx response to be captured.
     */
    public static boolean isCompleteRecord(CaptureRecord record) {
        if (record == null) {
            return false;
        }
        return isCompletePayload(record.statusCode, record.error, record.responseBody);
    }

    static boolean isCompletePayload(int statusCode, String error, String responseBody) {
        if (statusCode < 200 || statusCode >= 300) {
            return false;
        }
        if (error != null && !error.isEmpty()) {
            return false;
        }
        if (statusCode == 204) {
            return true;
        }
        return responseBody != null && !responseBody.isEmpty();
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
        return e != null && e.complete;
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
        return e != null && e.complete;
    }

    /**
     * Marks a normalized endpoint key as having at least one complete 2xx sample persisted on disk.
     * Flushes immediately when outside the debounce window (including the first entry so a quick
     * process stop never loses it), coalescing bursts within {@link #flushDebounceMs}.
     */
    public boolean markComplete(String endpointKey, String schemaFingerprint, long capturedAtMs) {
        String canonical = canonicalizeEndpointKey(endpointKey);
        if (canonical.isEmpty()) {
            return false;
        }
        long ts = capturedAtMs > 0L ? capturedAtMs : clock.nowMs();
        String fp = sanitizeToken(schemaFingerprint);

        boolean changed = false;
        synchronized (ioLock) {
            Entry existing = entries.get(canonical);
            if (existing != null && existing.complete) {
                return false;
            }
            if (existing == null && entries.size() >= MAX_ENTRIES) {
                evictOldestLocked();
            }
            int kept = existing != null ? Math.max(1, existing.samplesKept + 1) : 1;
            entries.put(canonical, new Entry(canonical, true, kept, ts, fp));
            dirty.set(true);
            changed = true;
        }

        if (changed) {
            maybeFlushDebounced();
        }
        return changed;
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
     * @return number of complete entries cleared
     */
    public int reset() {
        int previous = getCompleteCount();
        synchronized (ioLock) {
            entries.clear();
            dirty.set(false);
            lastFlushMs.set(0L);
            deleteIndexFilesLocked();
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
            // Captures were cleared (or never written yet): remove any stale index file.
            synchronized (ioLock) {
                entries.clear();
                dirty.set(false);
                deleteIndexFilesLocked();
            }
            return;
        }

        if (indexFile != null && indexFile.isFile()) {
            loadFromDisk();
            return;
        }

        // Index missing but capture shards exist: bounded auto-seed from existing .jsonl shards.
        int seeded = seedFromExistingShards(shards);
        if (seeded > 0) {
            flushNow();
        }
    }

    private void loadFromDisk() {
        if (indexFile == null || !indexFile.isFile()) {
            return;
        }
        long len = indexFile.length();
        if (len <= 0L || len > MAX_FILE_BYTES) {
            return;
        }
        synchronized (ioLock) {
            entries.clear();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(new FileInputStream(indexFile), StandardCharsets.UTF_8))) {
                String rawLine;
                while ((rawLine = br.readLine()) != null) {
                    if (entries.size() >= MAX_ENTRIES) {
                        break;
                    }
                    String trimmed = rawLine.trim();
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) {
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
                    boolean complete = "1".equals(parts[1].trim())
                            || "true".equalsIgnoreCase(parts[1].trim());
                    int kept = parts.length >= 3 ? parseIntSafe(parts[2], complete ? 1 : 0) : (complete ? 1 : 0);
                    long ts = parts.length >= 4 ? parseLongSafe(parts[3], 0L) : 0L;
                    String fp = parts.length >= 5 ? sanitizeToken(parts[4]) : "";
                    if (complete) {
                        entries.put(canonical, new Entry(canonical, true, Math.max(1, kept), ts, fp));
                    }
                }
            } catch (Throwable t) {
                RuntimeLogger.w("CapturedEndpointIndex load skipped: " + t.getClass().getSimpleName());
            }
            dirty.set(false);
            lastFlushMs.set(clock.nowMs());
        }
    }

    private int seedFromExistingShards(File[] shards) {
        // Scan newest shards first within the bounded byte budget.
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
                        if (scannedBytes > MAX_SEED_SCAN_BYTES || entries.size() >= MAX_ENTRIES) {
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
                            if (!isCompletePayload(status, err, body)) {
                                continue;
                            }
                            String epKey = obj.optString("endpoint_key", "");
                            if (epKey.isEmpty()) {
                                String method = obj.optString("method", "");
                                String url = obj.optString("url", "");
                                epKey = buildCanonicalKeyFromUrl(method, url);
                            } else {
                                epKey = canonicalizeEndpointKey(epKey);
                            }
                            if (epKey.isEmpty() || entries.containsKey(epKey)) {
                                continue;
                            }
                            String fp = sanitizeToken(obj.optString("schema_fingerprint", ""));
                            long ts = obj.optLong("timestamp_ms", shard.lastModified());
                            entries.put(epKey, new Entry(epKey, true, 1, ts, fp));
                            seeded++;
                        } catch (Throwable ignored) {
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            if (seeded > 0) {
                dirty.set(true);
            }
        }
        return seeded;
    }

    private void writeIndexLocked() {
        if (indexFile == null) {
            return;
        }
        try {
            File parent = indexFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            List<Entry> snapshot = new ArrayList<>(entries.values());
            snapshot.sort(Comparator.comparing(e -> e.endpointKey));

            StringBuilder sb = new StringBuilder(128 + snapshot.size() * 64);
            sb.append(HEADER_VERSION).append('\n');
            sb.append("# app_version_code=").append(appVersionCode).append('\n');
            for (Entry e : snapshot) {
                if (e == null || !e.complete || e.endpointKey.isEmpty()) {
                    continue;
                }
                sb.append(e.endpointKey)
                        .append('\t').append('1')
                        .append('\t').append(Math.max(1, e.samplesKept))
                        .append('\t').append(e.capturedAtMs);
                if (!e.schemaFingerprint.isEmpty()) {
                    sb.append('\t').append(e.schemaFingerprint);
                }
                sb.append('\n');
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
            dirty.set(false);
            lastFlushMs.set(clock.nowMs());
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

    private static String sanitizeToken(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        String trimmed = s.trim();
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
