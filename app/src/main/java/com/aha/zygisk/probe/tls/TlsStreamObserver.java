package com.aha.zygisk.probe.tls;

import com.aha.zygisk.capture.CaptureRecord;

import java.io.ByteArrayOutputStream;
import java.util.Map;

/**
 * Per-socket fail-open protocol detector and coordinator for plaintext TLS socket streams.
 *
 * <p>Auto-detects HTTP/2 ({@code PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n}) vs HTTP/1.x request prefixes
 * from the first client-written bytes, routes bytes to {@link Http1StreamParser} or
 * {@link Http2StreamParser}, and immediately switches to zero-overhead passthrough for non-HTTP
 * binary protocols or on any internal parser exception.
 */
public final class TlsStreamObserver {

    private static final int PROTO_DETECTING = 0;
    private static final int PROTO_HTTP1 = 1;
    private static final int PROTO_HTTP2 = 2;
    private static final int PROTO_PASSTHROUGH = 3;

    private static final int MAX_EARLY_SERVER_BUFFER = 4096;

    /**
     * Live stream observation policy controlling zero-overhead bypass, headers-only mode,
     * early body skipping for settled endpoints, and header-only auth refresh callbacks.
     */
    public interface StreamPolicy {
        StreamPolicy DEFAULT = new StreamPolicy() {};

        default boolean shouldBypassStream() {
            return false;
        }

        default boolean isHeadersOnlyMode() {
            return false;
        }

        default boolean shouldSkipEndpoint(String method, String url) {
            return false;
        }

        default boolean isBinaryAllowed(String method, String url, String contentType) {
            return false;
        }

        default void onAuthHeadersObserved(
                String url,
                Map<String, String> requestHeaders,
                Map<String, String> responseHeaders
        ) {
        }

        default void onEarlyBodySkipped() {
        }
    }

    private volatile String peerHost;
    private volatile int peerPort;
    private final boolean isTls;
    private final Http1StreamParser.RecordEmitter emitter;
    private final Runnable onSuppressedCallback;
    private final StreamPolicy policy;

    private volatile int protocol = PROTO_DETECTING;
    private final ByteArrayOutputStream sniffClientBuf = new ByteArrayOutputStream(32);
    private boolean sniffClientProbeActive = false;
    private ByteArrayOutputStream earlyServerBuf;

    private Http1StreamParser http1;
    private Http2StreamParser http2;

    public TlsStreamObserver(
            String peerHost,
            int peerPort,
            boolean isTls,
            Http1StreamParser.RecordEmitter emitter,
            Runnable onSuppressedCallback
    ) {
        this(peerHost, peerPort, isTls, emitter, onSuppressedCallback, StreamPolicy.DEFAULT);
    }

    public TlsStreamObserver(
            String peerHost,
            int peerPort,
            boolean isTls,
            Http1StreamParser.RecordEmitter emitter,
            Runnable onSuppressedCallback,
            StreamPolicy policy
    ) {
        this.peerHost = peerHost != null ? peerHost : "";
        this.peerPort = peerPort;
        this.isTls = isTls;
        this.emitter = emitter;
        this.onSuppressedCallback = onSuppressedCallback;
        this.policy = policy != null ? policy : StreamPolicy.DEFAULT;
    }

    public void updatePeer(String host, int port) {
        if (host != null && !host.isEmpty()) {
            this.peerHost = host;
        }
        if (port > 0) {
            this.peerPort = port;
        }
    }

    public boolean isPassthrough() {
        return protocol == PROTO_PASSTHROUGH || policy.shouldBypassStream();
    }

    public synchronized void onWrite(byte[] buf, int off, int len, boolean clientProbeActive) {
        if (isPassthrough() || buf == null || len <= 0) {
            return;
        }
        try {
            if (protocol == PROTO_DETECTING) {
                if (clientProbeActive) {
                    sniffClientProbeActive = true;
                }
                int needed = Math.min(len, Http2StreamParser.CLIENT_PREFACE.length - sniffClientBuf.size());
                if (needed > 0) {
                    sniffClientBuf.write(buf, off, needed);
                }
                byte[] prefix = sniffClientBuf.toByteArray();
                if (Http2StreamParser.matchesFullHttp2Preface(prefix, prefix.length)) {
                    protocol = PROTO_HTTP2;
                    http2 = new Http2StreamParser(peerHost, peerPort, emitter, onSuppressedCallback, policy);
                    http2.onClientBytes(prefix, 0, prefix.length, sniffClientProbeActive);
                    if (len > needed) {
                        http2.onClientBytes(buf, off + needed, len - needed, clientProbeActive);
                    }
                    sniffClientBuf.reset();
                    replayEarlyServerBytes();
                    return;
                }
                boolean couldBeH2 = Http2StreamParser.looksLikeHttp2PrefacePrefix(prefix, prefix.length);
                boolean isH1 = Http1StreamParser.matchesCompleteHttp1Method(prefix, prefix.length);
                boolean couldBeH1 = Http1StreamParser.looksLikeHttp1Prefix(prefix, prefix.length);

                if (isH1 && !couldBeH2) {
                    protocol = PROTO_HTTP1;
                    http1 = new Http1StreamParser(peerHost, peerPort, isTls, emitter, onSuppressedCallback, policy);
                    http1.onClientBytes(prefix, 0, prefix.length, sniffClientProbeActive);
                    if (len > needed) {
                        http1.onClientBytes(buf, off + needed, len - needed, clientProbeActive);
                    }
                    sniffClientBuf.reset();
                    replayEarlyServerBytes();
                    return;
                }
                if (!couldBeH2 && !couldBeH1) {
                    enterPassthrough();
                    return;
                }
                if (prefix.length >= Http2StreamParser.CLIENT_PREFACE.length) {
                    enterPassthrough();
                }
                return;
            }

            if (protocol == PROTO_HTTP1) {
                http1.onClientBytes(buf, off, len, clientProbeActive);
                if (http1.isPassthrough()) {
                    enterPassthrough();
                }
            } else if (protocol == PROTO_HTTP2) {
                http2.onClientBytes(buf, off, len, clientProbeActive);
                if (http2.isPassthrough()) {
                    enterPassthrough();
                }
            }
        } catch (Throwable ignored) {
            enterPassthrough();
        }
    }

    public synchronized void onRead(byte[] buf, int off, int len) {
        if (isPassthrough() || buf == null || len <= 0) {
            return;
        }
        try {
            if (protocol == PROTO_DETECTING) {
                if (earlyServerBuf == null) {
                    earlyServerBuf = new ByteArrayOutputStream(256);
                }
                int room = MAX_EARLY_SERVER_BUFFER - earlyServerBuf.size();
                if (room > 0) {
                    earlyServerBuf.write(buf, off, Math.min(room, len));
                }
                return;
            }
            if (protocol == PROTO_HTTP1) {
                http1.onServerBytes(buf, off, len);
                if (http1.isPassthrough()) {
                    enterPassthrough();
                }
            } else if (protocol == PROTO_HTTP2) {
                http2.onServerBytes(buf, off, len);
                if (http2.isPassthrough()) {
                    enterPassthrough();
                }
            }
        } catch (Throwable ignored) {
            enterPassthrough();
        }
    }

    public synchronized void onServerEof() {
        if (protocol == PROTO_PASSTHROUGH) return;
        try {
            if (protocol == PROTO_HTTP1 && http1 != null) {
                http1.onServerEof();
            }
        } catch (Throwable ignored) {
            enterPassthrough();
        }
    }

    public synchronized void onClose() {
        if (protocol == PROTO_PASSTHROUGH) return;
        try {
            if (http1 != null) http1.onClose();
            if (http2 != null) http2.onClose();
        } catch (Throwable ignored) {
        } finally {
            enterPassthrough();
        }
    }

    private void replayEarlyServerBytes() {
        if (earlyServerBuf == null || earlyServerBuf.size() == 0) {
            earlyServerBuf = null;
            return;
        }
        byte[] buffered = earlyServerBuf.toByteArray();
        earlyServerBuf = null;
        if (protocol == PROTO_HTTP1 && http1 != null) {
            http1.onServerBytes(buffered, 0, buffered.length);
        } else if (protocol == PROTO_HTTP2 && http2 != null) {
            http2.onServerBytes(buffered, 0, buffered.length);
        }
    }

    private void enterPassthrough() {
        protocol = PROTO_PASSTHROUGH;
        http1 = null;
        http2 = null;
        sniffClientBuf.reset();
        earlyServerBuf = null;
    }
}
