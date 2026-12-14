package com.protohub.zygisk.capture;

/**
 * Thread-local re-entrant scope counter used to coordinate higher-layer client probes
 * ({@code okhttp}, {@code ttnet}, {@code mtop}) with the lower-layer {@code jsse-tls} stream tap.
 *
 * <p>When a higher-layer probe enters {@code chain.proceed(...)} on the calling thread, the JSSE
 * socket wrapper sees {@link #isClientProbeActive()} == {@code true} and marks the corresponding
 * HTTP/1.1 request or HTTP/2 stream as suppressed to prevent duplicate capture work.
 */
public final class CaptureObservationScope {

    private static final ThreadLocal<int[]> DEPTH = ThreadLocal.withInitial(() -> new int[1]);

    private CaptureObservationScope() {}

    public static void enter() {
        DEPTH.get()[0]++;
    }

    public static void exit() {
        int[] box = DEPTH.get();
        if (box[0] > 0) {
            box[0]--;
        }
    }

    public static boolean isClientProbeActive() {
        return DEPTH.get()[0] > 0;
    }
}
