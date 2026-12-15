package com.aha.zygisk.probe.tls;

import com.aha.zygisk.capture.CapturePipeline;
import com.aha.zygisk.capture.CaptureRecord;
import com.aha.zygisk.capture.TrafficNoiseFilter;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java stateful RFC 7540 HTTP/2 frame parser + RFC 7541 HPACK header decoder for a single
 * TLS socket.
 *
 * <p>Independently parses client and server frames, handles {@code HEADERS} + {@code CONTINUATION}
 * + {@code PADDED} + {@code PRIORITY}, streams bounded {@code DATA} payloads (16 KiB request /
 * 64 KiB response), decompresses {@code gzip}/{@code deflate} response bodies, tracks up to
 * {@value #MAX_ACTIVE_STREAMS} concurrent streams, and cleans up on {@code END_STREAM},
 * {@code RST_STREAM}, {@code GOAWAY}, or socket close.
 */
public final class Http2StreamParser {

    public static final byte[] CLIENT_PREFACE =
            "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    public static final int MAX_ACTIVE_STREAMS = 32;
    public static final int MAX_REQUEST_BODY_BYTES = 16 * 1024;
    public static final int MAX_RESPONSE_BODY_BYTES = 64 * 1024;
    private static final int MAX_HEADER_BLOCK_BYTES = 32 * 1024;
    private static final int MAX_CONTROL_FRAME_BYTES = 32 * 1024;

    private static final int TYPE_DATA = 0x0;
    private static final int TYPE_HEADERS = 0x1;
    private static final int TYPE_RST_STREAM = 0x3;
    private static final int TYPE_GOAWAY = 0x7;
    private static final int TYPE_CONTINUATION = 0x9;

    private static final int FLAG_END_STREAM = 0x1;
    private static final int FLAG_END_HEADERS = 0x4;
    private static final int FLAG_PADDED = 0x8;
    private static final int FLAG_PRIORITY = 0x20;

    private static final class StreamState {
        final int streamId;
        final long startMs;
        final long startNs;
        boolean suppressedByClientProbe;

        String method = "";
        String scheme = "https";
        String authority = "";
        String path = "/";
        String fullUrl = "";
        boolean staticAssetUrl = false;
        boolean allowBinaryRequest = false;
        boolean allowBinaryResponse = false;
        boolean skipRequestBody = false;
        boolean skipResponseBody = false;
        boolean authNotifiedOnSkip = false;
        final Map<String, String> requestHeaders = new LinkedHashMap<>();
        ByteArrayOutputStream requestBody;
        boolean requestBodyTruncated = false;

        int statusCode = 0;
        final Map<String, String> responseHeaders = new LinkedHashMap<>();
        ByteArrayOutputStream responseBody;
        boolean responseBodyTruncated = false;

        StreamState(int streamId, boolean suppressedByClientProbe) {
            this.streamId = streamId;
            this.startMs = System.currentTimeMillis();
            this.startNs = System.nanoTime();
            this.suppressedByClientProbe = suppressedByClientProbe;
        }
    }

    private final class DirectionReader {
        final boolean isClient;
        final HpackDecoder hpack = new HpackDecoder();
        final byte[] header = new byte[9];
        int headerPos = 0;

        int frameLen = 0;
        int frameType = 0;
        int frameFlags = 0;
        int frameStreamId = 0;
        int payloadRead = 0;

        // Buffered control/header frame payload
        final ByteArrayOutputStream controlBuf = new ByteArrayOutputStream(256);
        boolean bufferControlPayload = false;

        // Streaming DATA frame state (zero large-frame allocation)
        boolean streamingData = false;
        int dataPadLen = 0;
        boolean needDataPadByte = false;
        StreamState activeDataStream = null;

        // Cross-frame HEADERS + CONTINUATION block assembly
        int pendingHeaderStreamId = 0;
        boolean pendingHeaderEndStream = false;
        boolean pendingHeaderSuppressed = false;
        final ByteArrayOutputStream pendingHeaderBlock = new ByteArrayOutputStream(256);
        boolean pendingHeaderOverflow = false;

        DirectionReader(boolean isClient) {
            this.isClient = isClient;
        }

        void feed(byte[] buf, int off, int len, boolean clientProbeActive) {
            int idx = off;
            int end = off + len;
            while (idx < end && !passthrough) {
                if (headerPos < 9) {
                    int take = Math.min(9 - headerPos, end - idx);
                    System.arraycopy(buf, idx, header, headerPos, take);
                    headerPos += take;
                    idx += take;
                    if (headerPos == 9) {
                        beginFrame(clientProbeActive);
                        if (frameLen == 0) {
                            finishFrame(clientProbeActive);
                        }
                    }
                    continue;
                }

                int remaining = frameLen - payloadRead;
                int take = Math.min(remaining, end - idx);
                if (streamingData) {
                    consumeDataBytes(buf, idx, take);
                } else if (bufferControlPayload) {
                    controlBuf.write(buf, idx, take);
                }
                payloadRead += take;
                idx += take;

                if (payloadRead >= frameLen) {
                    finishFrame(clientProbeActive);
                }
            }
        }

        private void beginFrame(boolean clientProbeActive) {
            frameLen = ((header[0] & 0xFF) << 16)
                    | ((header[1] & 0xFF) << 8)
                    | (header[2] & 0xFF);
            frameType = header[3] & 0xFF;
            frameFlags = header[4] & 0xFF;
            frameStreamId = ((header[5] & 0x7F) << 24)
                    | ((header[6] & 0xFF) << 16)
                    | ((header[7] & 0xFF) << 8)
                    | (header[8] & 0xFF);
            payloadRead = 0;
            controlBuf.reset();
            bufferControlPayload = false;
            streamingData = false;
            dataPadLen = 0;
            needDataPadByte = false;
            activeDataStream = null;

            if (frameType == TYPE_DATA) {
                if (frameStreamId > 0) {
                    StreamState st = activeStreams.get(frameStreamId);
                    if (st != null) {
                        if (isClient && clientProbeActive) {
                            st.suppressedByClientProbe = true;
                        }
                        streamingData = true;
                        activeDataStream = st;
                        needDataPadByte = (frameFlags & FLAG_PADDED) != 0 && frameLen > 0;
                    }
                }
            } else if (frameType == TYPE_HEADERS || frameType == TYPE_CONTINUATION
                    || frameType == TYPE_RST_STREAM || frameType == TYPE_GOAWAY) {
                if (frameLen <= MAX_CONTROL_FRAME_BYTES) {
                    bufferControlPayload = true;
                }
            }
        }

        private void consumeDataBytes(byte[] buf, int off, int len) {
            int idx = off;
            int end = off + len;
            int offsetInFrame = payloadRead;
            if (needDataPadByte && idx < end) {
                dataPadLen = buf[idx++] & 0xFF;
                needDataPadByte = false;
                offsetInFrame++;
            }
            if (idx >= end || activeDataStream == null || activeDataStream.suppressedByClientProbe) {
                return;
            }
            if (isClient && activeDataStream.skipRequestBody) {
                return;
            }
            if (!isClient && activeDataStream.skipResponseBody) {
                return;
            }
            int dataEndInFrame = frameLen - dataPadLen;
            if (offsetInFrame >= dataEndInFrame) {
                return;
            }
            int usable = Math.min(end - idx, dataEndInFrame - offsetInFrame);
            if (usable <= 0) {
                return;
            }
            if (isClient) {
                appendStreamBody(activeDataStream, buf, idx, usable, true);
            } else {
                appendStreamBody(activeDataStream, buf, idx, usable, false);
            }
        }

        private void finishFrame(boolean clientProbeActive) {
            try {
                if (frameType == TYPE_DATA) {
                    if (!isClient && frameStreamId > 0 && (frameFlags & FLAG_END_STREAM) != 0) {
                        completeResponseStream(frameStreamId);
                    }
                } else if (frameType == TYPE_HEADERS && bufferControlPayload) {
                    handleHeadersFrame(controlBuf.toByteArray(), clientProbeActive);
                } else if (frameType == TYPE_CONTINUATION && bufferControlPayload) {
                    handleContinuationFrame(controlBuf.toByteArray());
                } else if (frameType == TYPE_RST_STREAM && frameStreamId > 0) {
                    activeStreams.remove(frameStreamId);
                } else if (frameType == TYPE_GOAWAY && bufferControlPayload) {
                    byte[] payload = controlBuf.toByteArray();
                    if (payload.length >= 4) {
                        int lastStreamId = ((payload[0] & 0x7F) << 24)
                                | ((payload[1] & 0xFF) << 16)
                                | ((payload[2] & 0xFF) << 8)
                                | (payload[3] & 0xFF);
                        Iterator<Map.Entry<Integer, StreamState>> it = activeStreams.entrySet().iterator();
                        while (it.hasNext()) {
                            if (it.next().getKey() > lastStreamId) {
                                it.remove();
                            }
                        }
                    }
                }
            } finally {
                headerPos = 0;
                frameLen = 0;
                payloadRead = 0;
                controlBuf.reset();
                streamingData = false;
                activeDataStream = null;
            }
        }

        private void handleHeadersFrame(byte[] payload, boolean clientProbeActive) {
            if (frameStreamId <= 0) return;
            int off = 0;
            int end = payload.length;
            if ((frameFlags & FLAG_PADDED) != 0) {
                if (off >= end) return;
                int padLen = payload[off++] & 0xFF;
                end -= padLen;
            }
            if ((frameFlags & FLAG_PRIORITY) != 0) {
                off += 5; // E + Stream Dependency (4) + Weight (1)
            }
            if (off > end) return;

            pendingHeaderStreamId = frameStreamId;
            pendingHeaderEndStream = (frameFlags & FLAG_END_STREAM) != 0;
            pendingHeaderSuppressed = isClient && clientProbeActive;
            pendingHeaderBlock.reset();
            pendingHeaderOverflow = false;

            int fragLen = end - off;
            if (fragLen > MAX_HEADER_BLOCK_BYTES) {
                pendingHeaderOverflow = true;
            } else if (fragLen > 0) {
                pendingHeaderBlock.write(payload, off, fragLen);
            }

            if ((frameFlags & FLAG_END_HEADERS) != 0) {
                flushPendingHeaders();
            }
        }

        private void handleContinuationFrame(byte[] payload) {
            if (frameStreamId <= 0 || frameStreamId != pendingHeaderStreamId) {
                return;
            }
            if (!pendingHeaderOverflow) {
                if (pendingHeaderBlock.size() + payload.length > MAX_HEADER_BLOCK_BYTES) {
                    pendingHeaderOverflow = true;
                } else {
                    pendingHeaderBlock.write(payload, 0, payload.length);
                }
            }
            if ((frameFlags & FLAG_END_HEADERS) != 0) {
                flushPendingHeaders();
            }
        }

        private void flushPendingHeaders() {
            int sid = pendingHeaderStreamId;
            boolean endStream = pendingHeaderEndStream;
            boolean suppressed = pendingHeaderSuppressed;
            byte[] block = pendingHeaderOverflow ? null : pendingHeaderBlock.toByteArray();

            pendingHeaderStreamId = 0;
            pendingHeaderEndStream = false;
            pendingHeaderSuppressed = false;
            pendingHeaderBlock.reset();
            pendingHeaderOverflow = false;

            if (sid <= 0 || block == null) return;
            List<HpackDecoder.HeaderField> decoded = hpack.decode(block, 0, block.length);
            if (isClient) {
                StreamState st = activeStreams.get(sid);
                if (st == null) {
                    if (activeStreams.size() >= MAX_ACTIVE_STREAMS) {
                        return;
                    }
                    st = new StreamState(sid, suppressed);
                    activeStreams.put(sid, st);
                } else if (suppressed) {
                    st.suppressedByClientProbe = true;
                }
                for (HpackDecoder.HeaderField hf : decoded) {
                    String n = hf.name;
                    String v = hf.value;
                    if (":method".equals(n)) st.method = v.toUpperCase(Locale.US);
                    else if (":scheme".equals(n)) st.scheme = v;
                    else if (":authority".equals(n)) st.authority = v;
                    else if (":path".equals(n)) st.path = v;
                    else if (!n.isEmpty() && !n.startsWith(":")) {
                        String prev = st.requestHeaders.get(n);
                        st.requestHeaders.put(n, prev == null ? v : (prev + ", " + v));
                    }
                }
                String auth = !st.authority.isEmpty()
                        ? st.authority
                        : HttpBodyDecoder.findHeaderIgnoreCase(st.requestHeaders, "host");
                st.fullUrl = HttpBodyDecoder.buildFullUrl(st.scheme, auth, peerHost, peerPort, st.path);
                st.staticAssetUrl = HttpBodyDecoder.isStaticAssetUrl(st.fullUrl);
                String reqCt = HttpBodyDecoder.findHeaderIgnoreCase(st.requestHeaders, "content-type");
                st.allowBinaryRequest = policy.isBinaryAllowed(st.method, st.fullUrl, reqCt);
                boolean isBinaryReq = HttpBodyDecoder.isBinaryOrMediaContentType(reqCt)
                        || TrafficNoiseFilter.isProtobufOrGrpcContentType(reqCt);
                if (st.suppressedByClientProbe
                        || st.staticAssetUrl
                        || (isBinaryReq && !st.allowBinaryRequest)
                        || policy.isHeadersOnlyMode()
                        || policy.shouldSkipEndpoint(st.method, st.fullUrl)) {
                    st.skipRequestBody = true;
                    st.skipResponseBody = true;
                }
            } else {
                StreamState st = activeStreams.get(sid);
                if (st == null) return;
                boolean isInterim = false;
                for (HpackDecoder.HeaderField hf : decoded) {
                    String n = hf.name;
                    String v = hf.value;
                    if (":status".equals(n)) {
                        try {
                            int code = Integer.parseInt(v.trim());
                            if (code == 100 || code == 102 || code == 103) {
                                isInterim = true;
                            } else {
                                st.statusCode = code;
                            }
                        } catch (NumberFormatException ignored) {
                        }
                    } else if (!n.isEmpty() && !n.startsWith(":") && !isInterim) {
                        if ("set-cookie".equalsIgnoreCase(n)) {
                            String prev = st.responseHeaders.get(n);
                            st.responseHeaders.put(n, prev == null ? v : (prev + "\n" + v));
                        } else {
                            String prev = st.responseHeaders.get(n);
                            st.responseHeaders.put(n, prev == null ? v : (prev + ", " + v));
                        }
                    }
                }
                if (!isInterim) {
                    String respCt = HttpBodyDecoder.findHeaderIgnoreCase(st.responseHeaders, "content-type");
                    st.allowBinaryResponse = policy.isBinaryAllowed(st.method, st.fullUrl, respCt);
                    boolean mediaResp = HttpBodyDecoder.isBinaryOrMediaContentType(respCt)
                            || TrafficNoiseFilter.isProtobufOrGrpcContentType(respCt);
                    if (mediaResp && !st.allowBinaryResponse) {
                        st.skipResponseBody = true;
                    }
                    if (st.skipResponseBody && !st.suppressedByClientProbe) {
                        policy.onEarlyBodySkipped();
                        if (!st.staticAssetUrl && !(mediaResp && !st.allowBinaryResponse) && !st.authNotifiedOnSkip) {
                            st.authNotifiedOnSkip = true;
                            policy.onAuthHeadersObserved(st.fullUrl, st.requestHeaders, st.responseHeaders);
                        }
                    }
                }
                if (endStream && !isInterim) {
                    completeResponseStream(sid);
                }
            }
        }
    }

    private final String peerHost;
    private final int peerPort;
    private final Http1StreamParser.RecordEmitter emitter;
    private final Runnable onSuppressedCallback;
    private final TlsStreamObserver.StreamPolicy policy;

    private final Map<Integer, StreamState> activeStreams = new HashMap<>();
    private final DirectionReader clientReader = new DirectionReader(true);
    private final DirectionReader serverReader = new DirectionReader(false);
    private int clientPrefacePos = 0;
    private boolean passthrough = false;

    public Http2StreamParser(
            String peerHost,
            int peerPort,
            Http1StreamParser.RecordEmitter emitter,
            Runnable onSuppressedCallback
    ) {
        this(peerHost, peerPort, emitter, onSuppressedCallback, TlsStreamObserver.StreamPolicy.DEFAULT);
    }

    public Http2StreamParser(
            String peerHost,
            int peerPort,
            Http1StreamParser.RecordEmitter emitter,
            Runnable onSuppressedCallback,
            TlsStreamObserver.StreamPolicy policy
    ) {
        this.peerHost = peerHost != null ? peerHost : "";
        this.peerPort = peerPort;
        this.emitter = emitter;
        this.onSuppressedCallback = onSuppressedCallback;
        this.policy = policy != null ? policy : TlsStreamObserver.StreamPolicy.DEFAULT;
    }

    public boolean isPassthrough() {
        return passthrough;
    }

    public static boolean looksLikeHttp2PrefacePrefix(byte[] buf, int len) {
        if (buf == null || len <= 0) return false;
        int cmp = Math.min(len, CLIENT_PREFACE.length);
        for (int i = 0; i < cmp; i++) {
            if (buf[i] != CLIENT_PREFACE[i]) {
                return false;
            }
        }
        return true;
    }

    public static boolean matchesFullHttp2Preface(byte[] buf, int len) {
        return buf != null && len >= CLIENT_PREFACE.length && looksLikeHttp2PrefacePrefix(buf, CLIENT_PREFACE.length);
    }

    public void onClientBytes(byte[] buf, int off, int len, boolean clientProbeActive) {
        if (passthrough || buf == null || len <= 0) return;
        int idx = off;
        int end = off + len;
        if (clientPrefacePos < CLIENT_PREFACE.length) {
            while (idx < end && clientPrefacePos < CLIENT_PREFACE.length) {
                if (buf[idx] != CLIENT_PREFACE[clientPrefacePos]) {
                    passthrough = true;
                    activeStreams.clear();
                    return;
                }
                idx++;
                clientPrefacePos++;
            }
        }
        if (idx < end) {
            clientReader.feed(buf, idx, end - idx, clientProbeActive);
        }
    }

    public void onServerBytes(byte[] buf, int off, int len) {
        if (passthrough || buf == null || len <= 0) return;
        serverReader.feed(buf, off, len, false);
    }

    public void onClose() {
        activeStreams.clear();
    }

    private static void appendStreamBody(
            StreamState st,
            byte[] buf,
            int off,
            int len,
            boolean isReq
    ) {
        ByteArrayOutputStream target;
        if (isReq) {
            if (st.requestBody == null) {
                st.requestBody = new ByteArrayOutputStream(128);
            }
            target = st.requestBody;
        } else {
            if (st.responseBody == null) {
                st.responseBody = new ByteArrayOutputStream(256);
            }
            target = st.responseBody;
        }
        int maxBytes = isReq
                ? MAX_REQUEST_BODY_BYTES
                : (st.allowBinaryResponse
                        ? Math.max(MAX_RESPONSE_BODY_BYTES, CapturePipeline.MAX_BINARY_CAPTURE_BYTES)
                        : MAX_RESPONSE_BODY_BYTES);
        int room = maxBytes - target.size();
        if (room > 0) {
            int keep = Math.min(room, len);
            target.write(buf, off, keep);
            if (len > room) {
                if (isReq) st.requestBodyTruncated = true;
                else st.responseBodyTruncated = true;
            }
        } else {
            if (isReq) st.requestBodyTruncated = true;
            else st.responseBodyTruncated = true;
        }
    }

    private void completeResponseStream(int streamId) {
        StreamState st = activeStreams.remove(streamId);
        if (st == null || st.method.isEmpty()) {
            return;
        }
        if (st.suppressedByClientProbe) {
            if (onSuppressedCallback != null) {
                onSuppressedCallback.run();
            }
            return;
        }
        if (st.skipResponseBody) {
            return;
        }

        String url = !st.fullUrl.isEmpty()
                ? st.fullUrl
                : HttpBodyDecoder.buildFullUrl(
                        st.scheme,
                        !st.authority.isEmpty() ? st.authority : HttpBodyDecoder.findHeaderIgnoreCase(st.requestHeaders, "host"),
                        peerHost,
                        peerPort,
                        st.path
                );
        String reqContentType = HttpBodyDecoder.findHeaderIgnoreCase(st.requestHeaders, "content-type");
        String reqContentEncoding = HttpBodyDecoder.findHeaderIgnoreCase(st.requestHeaders, "content-encoding");
        String respContentType = HttpBodyDecoder.findHeaderIgnoreCase(st.responseHeaders, "content-type");
        String respContentEncoding = HttpBodyDecoder.findHeaderIgnoreCase(st.responseHeaders, "content-encoding");

        int respMaxCap = st.allowBinaryResponse
                ? Math.max(MAX_RESPONSE_BODY_BYTES, CapturePipeline.MAX_BINARY_CAPTURE_BYTES)
                : MAX_RESPONSE_BODY_BYTES;
        HttpBodyDecoder.DecodedBody reqDecoded = HttpBodyDecoder.decode(
                st.requestBody != null ? st.requestBody.toByteArray() : new byte[0],
                st.requestBodyTruncated,
                reqContentEncoding,
                reqContentType,
                MAX_REQUEST_BODY_BYTES,
                st.allowBinaryRequest
        );
        HttpBodyDecoder.DecodedBody respDecoded = HttpBodyDecoder.decode(
                st.responseBody != null ? st.responseBody.toByteArray() : new byte[0],
                st.responseBodyTruncated,
                respContentEncoding,
                respContentType,
                respMaxCap,
                st.allowBinaryResponse
        );

        long durationMs = Math.max(0L, (System.nanoTime() - st.startNs) / 1_000_000L);
        CaptureRecord record = CaptureRecord.builder()
                .timestampMs(st.startMs)
                .stack("jsse-tls")
                .method(st.method)
                .url(url)
                .requestHeaders(st.requestHeaders)
                .requestContentType(reqContentType)
                .requestBody(reqDecoded.text)
                .requestBodyTruncated(reqDecoded.truncated)
                .statusCode(st.statusCode)
                .responseHeaders(st.responseHeaders)
                .responseContentType(respContentType)
                .responseBody(respDecoded.text)
                .responseBodyTruncated(respDecoded.truncated)
                .durationMs(durationMs)
                .build();
        if (emitter != null) {
            emitter.onRecord(record);
        }
    }
}
