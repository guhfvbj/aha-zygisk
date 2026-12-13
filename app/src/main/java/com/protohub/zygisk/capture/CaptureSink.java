package com.protohub.zygisk.capture;

/**
 * Non-blocking sink receiving sampled {@link CaptureRecord} instances from {@link CapturePipeline}.
 */
public interface CaptureSink {

    /**
     * Enqueues or writes a record without blocking the caller.
     *
     * @return {@code true} if accepted, {@code false} if dropped due to backpressure or closed state.
     */
    boolean offer(CaptureRecord record);

    /**
     * Flushes pending records up to {@code timeoutMs}.
     */
    default void flush(long timeoutMs) {}

    /**
     * Releases background resources cleanly.
     */
    default void close() {}
}
