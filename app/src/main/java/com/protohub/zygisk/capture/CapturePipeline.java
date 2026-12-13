package com.protohub.zygisk.capture;

import java.util.concurrent.atomic.AtomicLong;

/**
 * End-to-end on-device traffic capture pipeline:
 * {@link TrafficNoiseFilter} -> {@link PageContextTracker} -> {@link PreciseRedundancySampler}
 * -> {@link CaptureRecordProcessor} -> {@link CaptureSink}.
 */
public final class CapturePipeline {

    private final TrafficNoiseFilter noiseFilter;
    private final PreciseRedundancySampler sampler;
    private final PageContextTracker pageTracker;
    private final CaptureRecordProcessor processor;
    private final CaptureSink sink;

    private final AtomicLong totalSubmitted = new AtomicLong(0L);
    private final AtomicLong totalEmitted = new AtomicLong(0L);
    private final AtomicLong droppedByProcessor = new AtomicLong(0L);
    private final AtomicLong droppedBySink = new AtomicLong(0L);

    public CapturePipeline(
            TrafficNoiseFilter noiseFilter,
            PreciseRedundancySampler sampler,
            PageContextTracker pageTracker,
            CaptureRecordProcessor processor,
            CaptureSink sink
    ) {
        this.noiseFilter = noiseFilter != null ? noiseFilter : new TrafficNoiseFilter();
        this.sampler = sampler != null ? sampler : new PreciseRedundancySampler();
        this.pageTracker = pageTracker;
        this.processor = processor != null ? processor : CaptureRecordProcessor.PASSTHROUGH;
        this.sink = sink;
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

    public boolean shouldSkipRequest(String method, String url, String contentType, long contentLength) {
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

        if (sink != null) {
            if (sink.offer(processed)) {
                totalEmitted.incrementAndGet();
            } else {
                droppedBySink.incrementAndGet();
            }
        } else {
            totalEmitted.incrementAndGet();
        }
        return decision;
    }

    public void flush(long timeoutMs) {
        if (sink != null) {
            sink.flush(timeoutMs);
        }
    }

    public void close() {
        if (sink != null) {
            sink.close();
        }
    }

    public long getTotalSubmitted() { return totalSubmitted.get(); }
    public long getTotalEmitted() { return totalEmitted.get(); }
    public long getDroppedByProcessor() { return droppedByProcessor.get(); }
    public long getDroppedBySink() { return droppedBySink.get(); }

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
