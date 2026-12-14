package com.protohub.zygisk.capture;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * End-to-end on-device traffic capture pipeline:
 * {@link TrafficNoiseFilter} -> {@link PageContextTracker} -> cross-layer JSSE deduplicator
 * -> {@link PreciseRedundancySampler} -> {@link CaptureRecordProcessor} -> {@link CaptureSink}.
 */
public final class CapturePipeline {

    public static final String STACK_JSSE_TLS = "jsse-tls";
    private static final int HIGHER_LAYER_DEDUP_CAPACITY = 128;
    private static final long DEFAULT_HIGHER_LAYER_DEDUP_WINDOW_MS = 2000L;

    private final TrafficNoiseFilter noiseFilter;
    private final PreciseRedundancySampler sampler;
    private final PageContextTracker pageTracker;
    private final CaptureRecordProcessor processor;
    private final CaptureSink sink;
    private final long higherLayerDedupWindowMs;

    private final Object dedupLock = new Object();
    private final LinkedHashMap<String, Long> recentHigherLayerExchanges;

    private final AtomicLong totalSubmitted = new AtomicLong(0L);
    private final AtomicLong totalEmitted = new AtomicLong(0L);
    private final AtomicLong droppedByProcessor = new AtomicLong(0L);
    private final AtomicLong droppedBySink = new AtomicLong(0L);
    private final AtomicLong suppressedJsseDuplicates = new AtomicLong(0L);
    private final AtomicLong suppressedBySettled = new AtomicLong(0L);
    private final AtomicLong suppressedByCapturedIndex = new AtomicLong(0L);
    private volatile SettledEndpointRegistry settledRegistry;
    private volatile CapturedEndpointIndex capturedIndex;
    private volatile AuthSnapshotVault authVault;

    public CapturePipeline(
            TrafficNoiseFilter noiseFilter,
            PreciseRedundancySampler sampler,
            PageContextTracker pageTracker,
            CaptureRecordProcessor processor,
            CaptureSink sink
    ) {
        this(noiseFilter, sampler, pageTracker, processor, sink, DEFAULT_HIGHER_LAYER_DEDUP_WINDOW_MS);
    }

    public CapturePipeline(
            TrafficNoiseFilter noiseFilter,
            PreciseRedundancySampler sampler,
            PageContextTracker pageTracker,
            CaptureRecordProcessor processor,
            CaptureSink sink,
            long higherLayerDedupWindowMs
    ) {
        this.noiseFilter = noiseFilter != null ? noiseFilter : new TrafficNoiseFilter();
        this.sampler = sampler != null ? sampler : new PreciseRedundancySampler();
        this.pageTracker = pageTracker;
        this.processor = processor != null ? processor : CaptureRecordProcessor.PASSTHROUGH;
        this.sink = sink;
        this.higherLayerDedupWindowMs = Math.max(0L, higherLayerDedupWindowMs);
        this.recentHigherLayerExchanges = new LinkedHashMap<String, Long>(32, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                return size() > HIGHER_LAYER_DEDUP_CAPACITY;
            }
        };
    }

    public TrafficNoiseFilter getNoiseFilter() {
        return noiseFilter;
    }

    public PreciseRedundancySampler getSampler() {
        return sampler;
    }

    public PageContextTracker getPageTracker() {
        return pageTracker;
    }

    public void setSettledRegistry(SettledEndpointRegistry registry) {
        this.settledRegistry = registry;
    }

    public SettledEndpointRegistry getSettledRegistry() {
        return settledRegistry;
    }

    public void setCapturedIndex(CapturedEndpointIndex index) {
        this.capturedIndex = index;
    }

    public CapturedEndpointIndex getCapturedIndex() {
        return capturedIndex;
    }

    public boolean isAlreadyCaptured(String method, String url) {
        CapturedEndpointIndex idx = this.capturedIndex;
        return idx != null && idx.isComplete(method, url);
    }

    public boolean isAuthOnlyMode() {
        SettledEndpointRegistry settled = this.settledRegistry;
        return settled != null && settled.isAuthOnly();
    }

    public String getCaptureModeName() {
        SettledEndpointRegistry settled = this.settledRegistry;
        return settled != null ? settled.getExternalModeName() : "full";
    }

    public void setAuthVault(AuthSnapshotVault authVault) {
        this.authVault = authVault;
    }

    public AuthSnapshotVault getAuthVault() {
        return authVault;
    }

    /**
     * Header-only passive auth observation path. Safe to call even when a settled endpoint
     * bypasses full body capture and NDJSON recording.
     */
    public void observeAuthHeaders(
            String url,
            Map<String, String> requestHeaders,
            Map<String, String> responseHeaders
    ) {
        AuthSnapshotVault vault = this.authVault;
        if (vault != null) {
            vault.observe(url, requestHeaders, responseHeaders);
        }
    }

    public boolean shouldSkipRequest(String method, String url) {
        return shouldSkipRequest(method, url, "", -1L);
    }

    public boolean shouldSkipRequest(String method, String url, String contentType, long contentLength) {
        SettledEndpointRegistry settled = this.settledRegistry;
        if (settled != null && settled.shouldSkipOnRequestPath(method, url)) {
            suppressedBySettled.incrementAndGet();
            return true;
        }
        boolean errorsOnly = settled != null && settled.getMode() == SettledEndpointRegistry.Mode.ERRORS_ONLY;
        CapturedEndpointIndex idx = this.capturedIndex;
        if (!errorsOnly && idx != null && idx.isComplete(method, url)) {
            idx.recordSuppressed();
            suppressedByCapturedIndex.incrementAndGet();
            return true;
        }
        return noiseFilter.shouldSkipRequest(method, url, contentType, contentLength);
    }

    public boolean shouldSkipResponse(String contentType, long contentLength) {
        return noiseFilter.shouldSkipResponse(contentType, contentLength);
    }

    /**
     * Evaluates a captured exchange through precise-redundancy sampling and submits accepted
     * records non-blockingly to the configured sink.
     */
    public PreciseRedundancySampler.Decision submit(CaptureRecord rawRecord) {
        if (rawRecord == null) {
            return null;
        }
        totalSubmitted.incrementAndGet();

        CaptureRecord enriched = enrichUrlAndPage(rawRecord);
        observeAuthHeaders(enriched.url, enriched.requestHeaders, enriched.responseHeaders);
        SettledEndpointRegistry settled = this.settledRegistry;
        CapturedEndpointIndex idx = this.capturedIndex;
        if (settled != null || idx != null) {
            String normPath = EndpointNormalizer.normalizePath(enriched.path);
            String epKey = EndpointNormalizer.buildEndpointKey(enriched.method, enriched.host, normPath);
            if (settled != null && settled.shouldDropOnSubmit(enriched, epKey)) {
                suppressedBySettled.incrementAndGet();
                return new PreciseRedundancySampler.Decision(
                        false,
                        PreciseRedundancySampler.Reason.DROP_SETTLED_ENDPOINT,
                        epKey,
                        normPath,
                        "",
                        0,
                        0
                );
            }
            if (idx != null && idx.isCompleteKey(epKey)) {
                boolean errorsOnly = settled != null && settled.getMode() == SettledEndpointRegistry.Mode.ERRORS_ONLY;
                boolean isError = enriched.statusCode < 200 || enriched.statusCode >= 300 || !enriched.error.isEmpty();
                if (!errorsOnly || !isError) {
                    idx.recordSuppressed();
                    suppressedByCapturedIndex.incrementAndGet();
                    return new PreciseRedundancySampler.Decision(
                            false,
                            PreciseRedundancySampler.Reason.DROP_ALREADY_CAPTURED,
                            epKey,
                            normPath,
                            "",
                            0,
                            0
                    );
                }
            }
        }
        if (shouldSuppressJsseDuplicate(enriched)) {
            suppressedJsseDuplicates.incrementAndGet();
            String normPath = EndpointNormalizer.normalizePath(enriched.path);
            String epKey = EndpointNormalizer.buildEndpointKey(enriched.method, enriched.host, normPath);
            return new PreciseRedundancySampler.Decision(
                    false,
                    PreciseRedundancySampler.Reason.DROP_CROSS_LAYER_DUP,
                    epKey,
                    normPath,
                    "",
                    0,
                    0
            );
        }
        PreciseRedundancySampler.Decision decision = sampler.evaluate(enriched);
        if (!decision.accepted) {
            return decision;
        }

        CaptureRecord finalRecord = enriched.toBuilder()
                .normalizedPath(decision.normalizedPath)
                .endpointKey(decision.endpointKey)
                .schemaFingerprint(decision.schemaFingerprint)
                .sampleReason(decision.reason.name())
                .duplicateSuppressedCount(decision.suppressedBeforeEmit)
                .build();

        CaptureRecord processed;
        try {
            processed = processor.process(finalRecord);
        } catch (Throwable ignored) {
            processed = finalRecord;
        }
        if (processed == null) {
            droppedByProcessor.incrementAndGet();
            return decision;
        }

        boolean emitted = false;
        if (sink != null) {
            if (sink.offer(processed)) {
                totalEmitted.incrementAndGet();
                emitted = true;
            } else {
                droppedBySink.incrementAndGet();
            }
        } else {
            totalEmitted.incrementAndGet();
            emitted = true;
        }
        if (emitted && idx != null && CapturedEndpointIndex.isCompleteRecord(processed)) {
            idx.markComplete(decision.endpointKey, decision.schemaFingerprint, processed.timestampMs);
        }
        return decision;
    }

    public void flush(long timeoutMs) {
        AuthSnapshotVault vault = this.authVault;
        if (vault != null) {
            vault.flushNow();
        }
        CapturedEndpointIndex idx = this.capturedIndex;
        if (idx != null) {
            idx.flushNow();
        }
        if (sink != null) {
            sink.flush(timeoutMs);
        }
    }

    public void close() {
        AuthSnapshotVault vault = this.authVault;
        if (vault != null) {
            vault.flushNow();
        }
        CapturedEndpointIndex idx = this.capturedIndex;
        if (idx != null) {
            idx.flushNow();
        }
        if (sink != null) {
            sink.close();
        }
    }

    public long getTotalSubmitted() { return totalSubmitted.get(); }
    public long getTotalEmitted() { return totalEmitted.get(); }
    public long getDroppedByProcessor() { return droppedByProcessor.get(); }
    public long getDroppedBySink() { return droppedBySink.get(); }
    public long getSuppressedJsseDuplicates() { return suppressedJsseDuplicates.get(); }
    public long getSuppressedBySettled() { return suppressedBySettled.get(); }
    public long getSuppressedByCapturedIndex() { return suppressedByCapturedIndex.get(); }

    private boolean shouldSuppressJsseDuplicate(CaptureRecord record) {
        if (higherLayerDedupWindowMs <= 0L || record == null) {
            return false;
        }
        String key = buildHigherLayerDedupKey(record);
        if (key.isEmpty()) {
            return false;
        }
        long nowMs = record.timestampMs > 0L ? record.timestampMs : System.currentTimeMillis();
        boolean isJsse = STACK_JSSE_TLS.equals(record.stack);
        synchronized (dedupLock) {
            pruneExpiredHigherLayerLocked(nowMs);
            if (!isJsse) {
                recentHigherLayerExchanges.put(key, nowMs);
                return false;
            }
            Long seenAt = recentHigherLayerExchanges.get(key);
            return seenAt != null && Math.abs(nowMs - seenAt) <= higherLayerDedupWindowMs;
        }
    }

    private void pruneExpiredHigherLayerLocked(long nowMs) {
        Iterator<Map.Entry<String, Long>> it = recentHigherLayerExchanges.entrySet().iterator();
        while (it.hasNext()) {
            Long ts = it.next().getValue();
            if (ts == null || (nowMs - ts) > higherLayerDedupWindowMs) {
                it.remove();
            } else {
                break;
            }
        }
    }

    private static String buildHigherLayerDedupKey(CaptureRecord record) {
        if (record.method.isEmpty() || record.url.isEmpty()) {
            return "";
        }
        String normalizedUrl = stripDefaultPort(record.url);
        return record.method.toUpperCase(Locale.US) + "|" + normalizedUrl + "|" + record.statusCode;
    }

    private static String stripDefaultPort(String url) {
        if (url.startsWith("https://")) {
            int slash = url.indexOf('/', 8);
            String authority = slash > 0 ? url.substring(8, slash) : url.substring(8);
            if (authority.endsWith(":443")) {
                return "https://" + authority.substring(0, authority.length() - 4)
                        + (slash > 0 ? url.substring(slash) : "");
            }
        } else if (url.startsWith("http://")) {
            int slash = url.indexOf('/', 7);
            String authority = slash > 0 ? url.substring(7, slash) : url.substring(7);
            if (authority.endsWith(":80")) {
                return "http://" + authority.substring(0, authority.length() - 3)
                        + (slash > 0 ? url.substring(slash) : "");
            }
        }
        return url;
    }

    private CaptureRecord enrichUrlAndPage(CaptureRecord record) {
        CaptureRecord.Builder builder = record.toBuilder();
        if ((record.host.isEmpty() || record.path.isEmpty()) && !record.url.isEmpty()) {
            EndpointNormalizer.ParsedUrl parsed = EndpointNormalizer.parseUrl(record.url);
            if (record.host.isEmpty()) {
                builder.host(parsed.host);
            }
            if (record.path.isEmpty()) {
                builder.path(parsed.path);
            }
            if (record.queryParams.isEmpty() && !parsed.queryParams.isEmpty()) {
                builder.queryParams(parsed.queryParams);
            }
        }
        if (record.pageActivity.isEmpty() && pageTracker != null) {
            PageContextTracker.PageSnapshot page = pageTracker.snapshot(record.timestampMs);
            if (!page.activityName.isEmpty()) {
                builder.pageActivity(page.activityName);
                builder.pageOffsetMs(page.offsetMs);
            }
        }
        return builder.build();
    }
}
