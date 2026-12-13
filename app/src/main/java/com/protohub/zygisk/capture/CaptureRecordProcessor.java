package com.protohub.zygisk.capture;

/**
 * Extension point for transforming or filtering a {@link CaptureRecord} immediately before
 * export.
 *
 * <p>Initial builds use {@link #PASSTHROUGH} to preserve complete raw traffic for offline
 * protocol analysis; configurable redaction/scrubbing can plug in here without changing probes
 * or writers.
 */
@FunctionalInterface
public interface CaptureRecordProcessor {

    CaptureRecordProcessor PASSTHROUGH = record -> record;

    /**
     * Transforms {@code record} or returns {@code null} to drop it before export.
     */
    CaptureRecord process(CaptureRecord record);
}
