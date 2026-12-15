package com.aha.zygisk.capture;

import java.util.Arrays;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * End-to-end on-device traffic capture pipeline:
 * {@link TrafficNoiseFilter} -> {@link PageContextTracker} -> cross-layer JSSE deduplicator
 * -> {@link PreciseRedundancySampler} -> {@link CaptureRecordProcessor} -> {@link CaptureSink}.
 */
public final class CapturePipeline {

    public static final String STACK_JSSE_TLS = "jsse-tls";
    public static final int MAX_BINARY_CAPTURE_BYTES = 128 * 1024;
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
    private final AtomicLong suppressedByPolicy = new AtomicLong(0L);
    private final AtomicLong suppressedByCapturedIndex = new AtomicLong(0L);
    private volatile SettledEndpointRegistry settledRegistry;
    private volatile CapturePolicyRegistry policyRegistry;
    private volatile CapturedEndpointIndex capturedIndex;
    private volatile AuthSnapshotVault authVault;
    private volatile Consumer<String> subAppObserver;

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

    public void setPolicyRegistry(CapturePolicyRegistry registry) {
        this.policyRegistry = registry;
    }

    public CapturePolicyRegistry getPolicyRegistry() {
        return policyRegistry;
    }

    public void setCapturedIndex(CapturedEndpointIndex index) {
        this.capturedIndex = index;
    }

    public CapturedEndpointIndex getCapturedIndex() {
        return capturedIndex;
    }

    public boolean isAlreadyCaptured(String method, String url) {
        CapturedEndpointIndex idx = this.capturedIndex;
        CapturePolicyRegistry policy = this.policyRegistry;
        boolean upgradeOnNewParams = policy == null || policy.isUpgradeOnNewParams();
        return idx != null && idx.shouldSkipBeforeBody(method, url, upgradeOnNewParams);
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

    public void setSubAppObserver(Consumer<String> observer) {
        this.subAppObserver = observer;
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
        observeAuthHeaders(url, requestHeaders, responseHeaders, "");
    }

    public void observeAuthHeaders(
            String url,
            Map<String, String> requestHeaders,
            Map<String, String> responseHeaders,
            String subAppId
    ) {
        AuthSnapshotVault vault = this.authVault;
        if (vault != null) {
            vault.observe(url, requestHeaders, responseHeaders, subAppId);
        }
        if (subAppId != null && !subAppId.isEmpty()) {
            Consumer<String> obs = this.subAppObserver;
            if (obs != null) {
                try {
                    obs.accept(subAppId);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public boolean isBinaryPayloadAllowed(String method, String url, String contentType) {
        CapturePolicyRegistry policy = this.policyRegistry;
        return policy != null && policy.isBinaryAllowed(method, url, contentType);
    }

    /**
     * Encodes bounded binary payload bytes as {@code "base64:<...>"} for safe NDJSON transport.
     */
    public static String encodeBinaryBody(byte[] rawBytes, int maxBytes) {
        if (rawBytes == null || rawBytes.length == 0) {
            return "";
        }
        int cap = maxBytes > 0 ? Math.min(rawBytes.length, maxBytes) : Math.min(rawBytes.length, MAX_BINARY_CAPTURE_BYTES);
        byte[] slice = (cap == rawBytes.length) ? rawBytes : Arrays.copyOf(rawBytes, cap);
        return "base64:" + Base64.getEncoder().encodeToString(slice);
    }

    public static boolean isBinaryContentTypeRequiringBase64(String contentType) {
        return TrafficNoiseFilter.isProtobufOrGrpcContentType(contentType)
                || TrafficNoiseFilter.isBinaryContentType(contentType);
    }

    public boolean shouldSkipRequest(String method, String url) {
        return shouldSkipRequest(method, url, "", -1L);
    }

    public boolean shouldSkipRequest(String method, String url, String contentType, long contentLength) {
        // Precedence 1: settled_endpoints.txt (and auth_only mode) ALWAYS wins
        SettledEndpointRegistry settled = this.settledRegistry;
        if (settled != null && settled.shouldSkipOnRequestPath(method, url)) {
            suppressedBySettled.incrementAndGet();
            return true;
        }
        // Precedence 2: per-app capture_policy.conf include/exclude rules
        CapturePolicyRegistry policy = this.policyRegistry;
        if (policy != null && policy.shouldExclude(method, url)) {
            suppressedByPolicy.incrementAndGet();
            return true;
        }
        // Precedence 3: monotonic captured_endpoints.idx (when dedup is enabled and not errors_only)
        boolean errorsOnly = settled != null && settled.getMode() == SettledEndpointRegistry.Mode.ERRORS_ONLY;
        boolean dedupEnabled = policy == null || policy.isDedupEnabled();
        boolean upgradeOnNewParams = policy == null || policy.isUpgradeOnNewParams();
        CapturedEndpointIndex idx = this.capturedIndex;
        if (!errorsOnly && dedupEnabled && idx != null && idx.shouldSkipBeforeBody(method, url, upgradeOnNewParams)) {
            idx.recordSuppressed();
            suppressedByCapturedIndex.incrementAndGet();
            return true;
        }
        // Precedence 4: static/media/telemetry noise filter (respecting binary/Protobuf policy allowlist)
        boolean allowBinary = isBinaryPayloadAllowed(method, url, contentType);
        return noiseFilter.shouldSkipRequest(method, url, contentType, contentLength, allowBinary);
    }

    public boolean shouldSkipResponse(String contentType, long contentLength) {
        boolean allowBinary = isBinaryPayloadAllowed("", "", contentType);
        return noiseFilter.shouldSkipResponse(contentType, contentLength, allowBinary);
    }

    public boolean shouldSkipResponse(String method, String url, String contentType, long contentLength) {
        boolean allowBinary = isBinaryPayloadAllowed(method, url, contentType);
        return noiseFilter.shouldSkipResponse(contentType, contentLength, allowBinary);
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
        observeAuthHeaders(enriched.url, enriched.requestHeaders, enriched.responseHeaders, enriched.subAppId);
        SettledEndpointRegistry settled = this.settledRegistry;
        CapturePolicyRegistry policy = this.policyRegistry;
        CapturedEndpointIndex idx = this.capturedIndex;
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
        if (policy != null && policy.shouldExclude(enriched.method, enriched.url)) {
            suppressedByPolicy.incrementAndGet();
            return new PreciseRedundancySampler.Decision(
                    false,
                    PreciseRedundancySampler.Reason.DROP_POLICY_EXCLUDED,
                    epKey,
                    normPath,
                    "",
                    0,
                    0
            );
        }
        if (shouldSuppressJsseDuplicate(enriched)) {
            suppressedJsseDuplicates.incrementAndGet();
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

        boolean dedupEnabled = policy == null || policy.isDedupEnabled();
        boolean upgradeOnNewParams = policy == null || policy.isUpgradeOnNewParams();
        boolean errorsOnly = settled != null && settled.getMode() == SettledEndpointRegistry.Mode.ERRORS_ONLY;
        boolean isError = enriched.statusCode < 200 || enriched.statusCode >= 300 || !enriched.error.isEmpty();

        CapturedEndpointIndex.SubmitDecision indexDecision = null;
        if (dedupEnabled && idx != null) {
            indexDecision = idx.evaluateForSubmit(epKey, enriched, upgradeOnNewParams);
            if (!indexDecision.shouldEmit() && !(errorsOnly && isError)) {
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

        PreciseRedundancySampler.Decision decision;
        if (indexDecision != null && indexDecision.isUpgrade()) {
            String schemaFp = !enriched.schemaFingerprint.isEmpty()
                    ? enriched.schemaFingerprint
                    : EndpointNormalizer.computeStructureFingerprint(enriched.responseBody, enriched.responseContentType);
            decision = new PreciseRedundancySampler.Decision(
                    true,
                    PreciseRedundancySampler.Reason.ACCEPT_COMPLETENESS_UPGRADE,
                    epKey,
                    normPath,
                    schemaFp,
                    0,
                    0
            );
        } else {
            decision = sampler.evaluate(enriched);
            if (!decision.accepted) {
                return decision;
            }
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
        if (emitted && dedupEnabled && idx != null && indexDecision != null) {
            idx.commitAfterEmit(
                    decision.endpointKey,
                    indexDecision.incoming,
                    decision.schemaFingerprint,
                    processed.timestampMs
            );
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
    public long getSuppressedByPolicy() { return suppressedByPolicy.get(); }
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
