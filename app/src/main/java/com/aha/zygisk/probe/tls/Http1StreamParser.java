package com.aha.zygisk.probe.tls;

import com.aha.zygisk.capture.CapturePipeline;
import com.aha.zygisk.capture.CaptureRecord;
import com.aha.zygisk.capture.TrafficNoiseFilter;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java stateful HTTP/1.x stream parser for a single TLS socket.
 *
 * <p>Tracks client requests and server responses in order (supporting keep-alive reuse,
 * {@code Content-Length}, {@code Transfer-Encoding: chunked}, {@code gzip}/{@code deflate}
 * decompression, interim {@code 100 Continue}, and {@code 101 Switching Protocols} passthrough)
 * with strict per-message header and body byte caps.
 */
public final class Http1StreamParser {

    public static final int MAX_HEADER_BYTES = 16 * 1024;
    public static final int MAX_REQUEST_BODY_BYTES = 16 * 1024;
    public static final int MAX_RESPONSE_BODY_BYTES = 64 * 1024;
    private static final int MAX_PENDING_REQUESTS = 16;
    private static final int MAX_CHUNK_LINE_BYTES = 128;

    @FunctionalInterface
    public interface RecordEmitter {
        void onRecord(CaptureRecord record);
    }

    private static final class PendingRequest {
        final long startMs;
        final long startNs;
        final String method;
        final String url;
        final Map<String, String> headers;
        final String contentType;
        final String contentEncoding;
        final boolean suppressedByClientProbe;
        final boolean staticAssetUrl;
        final boolean allowBinaryRequest;
        final boolean skipBodyOnRequest;
        byte[] rawBody;
        boolean rawBodyTruncated;
        boolean bodyComplete;

        PendingRequest(
                long startMs,
                long startNs,
                String method,
                String url,
                Map<String, String> headers,
                String contentType,
                String contentEncoding,
                boolean suppressedByClientProbe,
                boolean staticAssetUrl,
                boolean allowBinaryRequest,
                boolean skipBodyOnRequest
        ) {
            this.startMs = startMs;
            this.startNs = startNs;
            this.method = method;
            this.url = url;
            this.headers = headers;
            this.contentType = contentType;
            this.contentEncoding = contentEncoding;
            this.suppressedByClientProbe = suppressedByClientProbe;
            this.staticAssetUrl = staticAssetUrl;
            this.allowBinaryRequest = allowBinaryRequest;
            this.skipBodyOnRequest = skipBodyOnRequest;
        }
    }

    private static final int STATE_HEADERS = 0;
    private static final int STATE_BODY_FIXED = 1;
    private static final int STATE_BODY_CHUNK_SIZE = 2;
    private static final int STATE_BODY_CHUNK_DATA = 3;
    private static final int STATE_BODY_CHUNK_CRLF = 4;
    private static final int STATE_BODY_CHUNK_TRAILERS = 5;
    private static final int STATE_BODY_CLOSE_DELIMITED = 6;

    private final String peerHost;
    private final int peerPort;
    private final String scheme;
    private final RecordEmitter emitter;
    private final Runnable onSuppressedCallback;
    private final TlsStreamObserver.StreamPolicy policy;

    private final ArrayDeque<PendingRequest> pendingRequests = new ArrayDeque<>();
    private PendingRequest activeClientReq;
    private boolean passthrough = false;

    // Client-side framing state
    private int reqState = STATE_HEADERS;
    private final ByteArrayOutputStream reqHeaderBuf = new ByteArrayOutputStream(512);
    private final ByteArrayOutputStream reqBodyBuf = new ByteArrayOutputStream(256);
    private boolean reqBodyTruncated = false;
    private long reqRemaining = 0L;
    private final ByteArrayOutputStream reqChunkLineBuf = new ByteArrayOutputStream(32);
    private int reqCrlfSkip = 0;
    private int reqTrailerLineLen = 0;

    // Server-side framing state
    private int respState = STATE_HEADERS;
    private final ByteArrayOutputStream respHeaderBuf = new ByteArrayOutputStream(512);
    private final ByteArrayOutputStream respBodyBuf = new ByteArrayOutputStream(512);
    private boolean respBodyTruncated = false;
    private long respRemaining = 0L;
    private final ByteArrayOutputStream respChunkLineBuf = new ByteArrayOutputStream(32);
    private int respCrlfSkip = 0;
    private int respTrailerLineLen = 0;

    private int respStatusCode = 0;
    private Map<String, String> respHeaders = new LinkedHashMap<>();
    private String respContentType = "";
    private String respContentEncoding = "";
    private boolean respAllowBinary = false;
    private boolean respSkipBody = false;

    public Http1StreamParser(
            String peerHost,
            int peerPort,
            boolean isTls,
            RecordEmitter emitter,
            Runnable onSuppressedCallback
    ) {
        this(peerHost, peerPort, isTls, emitter, onSuppressedCallback, TlsStreamObserver.StreamPolicy.DEFAULT);
    }

    public Http1StreamParser(
            String peerHost,
            int peerPort,
            boolean isTls,
            RecordEmitter emitter,
            Runnable onSuppressedCallback,
            TlsStreamObserver.StreamPolicy policy
    ) {
        this.peerHost = peerHost != null ? peerHost : "";
        this.peerPort = peerPort;
        this.scheme = isTls ? "https" : "http";
        this.emitter = emitter;
        this.onSuppressedCallback = onSuppressedCallback;
        this.policy = policy != null ? policy : TlsStreamObserver.StreamPolicy.DEFAULT;
    }

    public boolean isPassthrough() {
        return passthrough;
    }

    public static boolean looksLikeHttp1Prefix(byte[] buf, int len) {
        if (buf == null || len <= 0) return false;
        String[] methods = {"GET ", "POST ", "PUT ", "DELETE ", "PATCH ", "HEAD ", "OPTIONS "};
        for (String m : methods) {
            int cmp = Math.min(len, m.length());
            boolean match = true;
            for (int i = 0; i < cmp; i++) {
                if ((buf[i] & 0xFF) != m.charAt(i)) {
                    match = false;
                    break;
                }
            }
            if (match) return true;
        }
        return false;
    }

    public static boolean matchesCompleteHttp1Method(byte[] buf, int len) {
        if (buf == null || len < 4) return false;
        String[] methods = {"GET ", "POST ", "PUT ", "DELETE ", "PATCH ", "HEAD ", "OPTIONS "};
        for (String m : methods) {
            if (len >= m.length()) {
                boolean match = true;
                for (int i = 0; i < m.length(); i++) {
                    if ((buf[i] & 0xFF) != m.charAt(i)) {
                        match = false;
                        break;
                    }
                }
                if (match) return true;
            }
        }
        return false;
    }

    public void onClientBytes(byte[] buf, int off, int len, boolean clientProbeActive) {
        if (passthrough || buf == null || len <= 0) return;
        int idx = off;
        int end = off + len;
        while (idx < end && !passthrough) {
            switch (reqState) {
                case STATE_HEADERS: {
                    byte b = buf[idx++];
                    if (reqHeaderBuf.size() >= MAX_HEADER_BYTES) {
                        enterPassthrough();
                        return;
                    }
                    reqHeaderBuf.write(b);
                    if (endsWithCrlfCrlf(reqHeaderBuf)) {
                        parseRequestHeaders(clientProbeActive);
                    }
                    break;
                }
                case STATE_BODY_FIXED: {
                    int take = (int) Math.min(reqRemaining, (long) (end - idx));
                    if (activeClientReq != null && !activeClientReq.skipBodyOnRequest) {
                        appendBounded(reqBodyBuf, buf, idx, take, MAX_REQUEST_BODY_BYTES, true);
                    }
                    idx += take;
                    reqRemaining -= take;
                    if (reqRemaining <= 0L) {
                        finishClientRequestBody();
                    }
                    break;
                }
                case STATE_BODY_CHUNK_SIZE: {
                    byte b = buf[idx++];
                    if (b == '\n') {
                        long chunkSize = parseChunkSize(reqChunkLineBuf);
                        reqChunkLineBuf.reset();
                        if (chunkSize < 0L) {
                            enterPassthrough();
                            return;
                        }
                        if (chunkSize == 0L) {
                            reqTrailerLineLen = 0;
                            reqState = STATE_BODY_CHUNK_TRAILERS;
                        } else {
                            reqRemaining = chunkSize;
                            reqState = STATE_BODY_CHUNK_DATA;
                        }
                    } else if (reqChunkLineBuf.size() < MAX_CHUNK_LINE_BYTES) {
                        reqChunkLineBuf.write(b);
                    } else {
                        enterPassthrough();
                        return;
                    }
                    break;
                }
                case STATE_BODY_CHUNK_DATA: {
                    int take = (int) Math.min(reqRemaining, (long) (end - idx));
                    if (activeClientReq != null && !activeClientReq.skipBodyOnRequest) {
                        appendBounded(reqBodyBuf, buf, idx, take, MAX_REQUEST_BODY_BYTES, true);
                    }
                    idx += take;
                    reqRemaining -= take;
                    if (reqRemaining <= 0L) {
                        reqCrlfSkip = 2;
                        reqState = STATE_BODY_CHUNK_CRLF;
                    }
                    break;
                }
                case STATE_BODY_CHUNK_CRLF: {
                    idx++;
                    reqCrlfSkip--;
                    if (reqCrlfSkip <= 0) {
                        reqState = STATE_BODY_CHUNK_SIZE;
                    }
                    break;
                }
                case STATE_BODY_CHUNK_TRAILERS: {
                    byte b = buf[idx++];
                    if (b == '\n') {
                        if (reqTrailerLineLen == 0) {
                            finishClientRequestBody();
                        } else {
                            reqTrailerLineLen = 0;
                        }
                    } else if (b != '\r') {
                        reqTrailerLineLen++;
                    }
                    break;
                }
                default:
                    enterPassthrough();
                    return;
            }
        }
    }

    public void onServerBytes(byte[] buf, int off, int len) {
        if (passthrough || buf == null || len <= 0) return;
        int idx = off;
        int end = off + len;
        while (idx < end && !passthrough) {
            switch (respState) {
                case STATE_HEADERS: {
                    byte b = buf[idx++];
                    if (respHeaderBuf.size() >= MAX_HEADER_BYTES) {
                        enterPassthrough();
                        return;
                    }
                    respHeaderBuf.write(b);
                    if (endsWithCrlfCrlf(respHeaderBuf)) {
                        parseResponseHeaders();
                    }
                    break;
                }
                case STATE_BODY_FIXED: {
                    int take = (int) Math.min(respRemaining, (long) (end - idx));
                    if (!respSkipBody) {
                        int cap = respAllowBinary ? Math.max(MAX_RESPONSE_BODY_BYTES, CapturePipeline.MAX_BINARY_CAPTURE_BYTES) : MAX_RESPONSE_BODY_BYTES;
                        appendBounded(respBodyBuf, buf, idx, take, cap, false);
                    }
                    idx += take;
                    respRemaining -= take;
                    if (respRemaining <= 0L) {
                        finishServerResponse();
                    }
                    break;
                }
                case STATE_BODY_CHUNK_SIZE: {
                    byte b = buf[idx++];
                    if (b == '\n') {
                        long chunkSize = parseChunkSize(respChunkLineBuf);
                        respChunkLineBuf.reset();
                        if (chunkSize < 0L) {
                            enterPassthrough();
                            return;
                        }
                        if (chunkSize == 0L) {
                            respTrailerLineLen = 0;
                            respState = STATE_BODY_CHUNK_TRAILERS;
                        } else {
                            respRemaining = chunkSize;
                            respState = STATE_BODY_CHUNK_DATA;
                        }
                    } else if (respChunkLineBuf.size() < MAX_CHUNK_LINE_BYTES) {
                        respChunkLineBuf.write(b);
                    } else {
                        enterPassthrough();
                        return;
                    }
                    break;
                }
                case STATE_BODY_CHUNK_DATA: {
                    int take = (int) Math.min(respRemaining, (long) (end - idx));
                    if (!respSkipBody) {
                        int cap = respAllowBinary ? Math.max(MAX_RESPONSE_BODY_BYTES, CapturePipeline.MAX_BINARY_CAPTURE_BYTES) : MAX_RESPONSE_BODY_BYTES;
                        appendBounded(respBodyBuf, buf, idx, take, cap, false);
                    }
                    idx += take;
                    respRemaining -= take;
                    if (respRemaining <= 0L) {
                        respCrlfSkip = 2;
                        respState = STATE_BODY_CHUNK_CRLF;
                    }
                    break;
                }
                case STATE_BODY_CHUNK_CRLF: {
                    idx++;
                    respCrlfSkip--;
                    if (respCrlfSkip <= 0) {
                        respState = STATE_BODY_CHUNK_SIZE;
                    }
                    break;
                }
                case STATE_BODY_CHUNK_TRAILERS: {
                    byte b = buf[idx++];
                    if (b == '\n') {
                        if (respTrailerLineLen == 0) {
                            finishServerResponse();
                        } else {
                            respTrailerLineLen = 0;
                        }
                    } else if (b != '\r') {
                        respTrailerLineLen++;
                    }
                    break;
                }
                case STATE_BODY_CLOSE_DELIMITED: {
                    int take = end - idx;
                    if (!respSkipBody) {
                        int cap = respAllowBinary ? Math.max(MAX_RESPONSE_BODY_BYTES, CapturePipeline.MAX_BINARY_CAPTURE_BYTES) : MAX_RESPONSE_BODY_BYTES;
                        appendBounded(respBodyBuf, buf, idx, take, cap, false);
                    }
                    idx = end;
                    break;
                }
                default:
                    enterPassthrough();
                    return;
            }
        }
    }

    public void onServerEof() {
        if (passthrough) return;
        if (respState == STATE_BODY_CLOSE_DELIMITED && !pendingRequests.isEmpty()) {
            finishServerResponse();
        }
    }

    public void onClose() {
        onServerEof();
        pendingRequests.clear();
        activeClientReq = null;
        reqHeaderBuf.reset();
        reqBodyBuf.reset();
        respHeaderBuf.reset();
        respBodyBuf.reset();
    }

    private void parseRequestHeaders(boolean clientProbeActive) {
        String raw = new String(reqHeaderBuf.toByteArray(), StandardCharsets.ISO_8859_1);
        reqHeaderBuf.reset();

        int firstCrlf = raw.indexOf("\r\n");
        if (firstCrlf <= 0) {
            enterPassthrough();
            return;
        }
        String reqLine = raw.substring(0, firstCrlf).trim();
        String[] parts = reqLine.split(" ");
        if (parts.length < 3 || !parts[2].startsWith("HTTP/1.")) {
            enterPassthrough();
            return;
        }
        String method = parts[0].toUpperCase(Locale.US);
        String target = parts[1];
        Map<String, String> headers = parseHeaderLines(raw, firstCrlf + 2);

        String hostHeader = HttpBodyDecoder.findHeaderIgnoreCase(headers, "host");
        String url = HttpBodyDecoder.buildFullUrl(scheme, hostHeader, peerHost, peerPort, target);
        String contentType = HttpBodyDecoder.findHeaderIgnoreCase(headers, "content-type");
        String contentEncoding = HttpBodyDecoder.findHeaderIgnoreCase(headers, "content-encoding");
        String te = HttpBodyDecoder.findHeaderIgnoreCase(headers, "transfer-encoding").toLowerCase(Locale.US);
        long contentLength = parseContentLength(HttpBodyDecoder.findHeaderIgnoreCase(headers, "content-length"));

        boolean isStaticAsset = HttpBodyDecoder.isStaticAssetUrl(url);
        boolean allowBinReq = policy.isBinaryAllowed(method, url, contentType);
        boolean isBinaryReq = HttpBodyDecoder.isBinaryOrMediaContentType(contentType)
                || TrafficNoiseFilter.isProtobufOrGrpcContentType(contentType);
        boolean skipOnReq = clientProbeActive
                || isStaticAsset
                || (isBinaryReq && !allowBinReq)
                || policy.isHeadersOnlyMode()
                || policy.shouldSkipEndpoint(method, url);

        PendingRequest req = new PendingRequest(
                System.currentTimeMillis(),
                System.nanoTime(),
                method,
                url,
                headers,
                contentType,
                contentEncoding,
                clientProbeActive,
                isStaticAsset,
                allowBinReq,
                skipOnReq
        );
        if (pendingRequests.size() >= MAX_PENDING_REQUESTS) {
            pendingRequests.removeFirst();
        }
        pendingRequests.addLast(req);
        activeClientReq = req;
        reqBodyBuf.reset();
        reqBodyTruncated = false;

        if (te.contains("chunked")) {
            reqChunkLineBuf.reset();
            reqState = STATE_BODY_CHUNK_SIZE;
        } else if (contentLength > 0L) {
            reqRemaining = contentLength;
            reqState = STATE_BODY_FIXED;
        } else {
            finishClientRequestBody();
        }
    }

    private void finishClientRequestBody() {
        if (activeClientReq != null) {
            activeClientReq.rawBody = reqBodyBuf.toByteArray();
            activeClientReq.rawBodyTruncated = reqBodyTruncated;
            activeClientReq.bodyComplete = true;
            activeClientReq = null;
        }
        reqBodyBuf.reset();
        reqBodyTruncated = false;
        reqRemaining = 0L;
        reqState = STATE_HEADERS;
    }

    private void parseResponseHeaders() {
        String raw = new String(respHeaderBuf.toByteArray(), StandardCharsets.ISO_8859_1);
        respHeaderBuf.reset();

        int firstCrlf = raw.indexOf("\r\n");
        if (firstCrlf <= 0) {
            enterPassthrough();
            return;
        }
        String statusLine = raw.substring(0, firstCrlf).trim();
        if (!statusLine.startsWith("HTTP/1.")) {
            enterPassthrough();
            return;
        }
        int sp1 = statusLine.indexOf(' ');
        if (sp1 < 0) {
            enterPassthrough();
            return;
        }
        int sp2 = statusLine.indexOf(' ', sp1 + 1);
        String codeStr = (sp2 > sp1) ? statusLine.substring(sp1 + 1, sp2) : statusLine.substring(sp1 + 1);
        int code;
        try {
            code = Integer.parseInt(codeStr.trim());
        } catch (NumberFormatException ignored) {
            enterPassthrough();
            return;
        }

        // 100 Continue / 103 Early Hints: ignore interim headers and wait for final response
        if (code == 100 || code == 102 || code == 103) {
            respState = STATE_HEADERS;
            return;
        }
        // 101 Switching Protocols (e.g. WebSocket upgrade): stop parsing this socket immediately
        if (code == 101) {
            enterPassthrough();
            return;
        }

        respStatusCode = code;
        respHeaders = parseHeaderLines(raw, firstCrlf + 2);
        respContentType = HttpBodyDecoder.findHeaderIgnoreCase(respHeaders, "content-type");
        respContentEncoding = HttpBodyDecoder.findHeaderIgnoreCase(respHeaders, "content-encoding");
        respBodyBuf.reset();
        respBodyTruncated = false;

        PendingRequest headReq = pendingRequests.peekFirst();
        boolean allowBinResp = headReq != null && policy.isBinaryAllowed(headReq.method, headReq.url, respContentType);
        boolean mediaResp = HttpBodyDecoder.isBinaryOrMediaContentType(respContentType)
                || TrafficNoiseFilter.isProtobufOrGrpcContentType(respContentType);
        boolean reqSkip = headReq != null && headReq.skipBodyOnRequest;
        respAllowBinary = allowBinResp;
        respSkipBody = reqSkip || (mediaResp && !allowBinResp);
        if (respSkipBody && (headReq == null || !headReq.suppressedByClientProbe)) {
            policy.onEarlyBodySkipped();
            if (headReq != null && !headReq.staticAssetUrl && !(mediaResp && !allowBinResp)) {
                policy.onAuthHeadersObserved(headReq.url, headReq.headers, respHeaders);
            }
        }

        boolean isHeadRequest = headReq != null && "HEAD".equals(headReq.method);
        if (isHeadRequest || code == 204 || code == 304 || (code >= 100 && code < 200)) {
            finishServerResponse();
            return;
        }

        String te = HttpBodyDecoder.findHeaderIgnoreCase(respHeaders, "transfer-encoding").toLowerCase(Locale.US);
        long contentLength = parseContentLength(HttpBodyDecoder.findHeaderIgnoreCase(respHeaders, "content-length"));
        if (te.contains("chunked")) {
            respChunkLineBuf.reset();
            respState = STATE_BODY_CHUNK_SIZE;
        } else if (contentLength == 0L) {
            finishServerResponse();
        } else if (contentLength > 0L) {
            respRemaining = contentLength;
            respState = STATE_BODY_FIXED;
        } else {
            respState = STATE_BODY_CLOSE_DELIMITED;
        }
    }

    private void finishServerResponse() {
        PendingRequest req = pendingRequests.pollFirst();
        boolean skipBody = respSkipBody;
        boolean allowBinResp = respAllowBinary;
        byte[] rawRespBytes = skipBody ? new byte[0] : respBodyBuf.toByteArray();
        boolean rawRespTruncated = respBodyTruncated;
        int code = respStatusCode;
        Map<String, String> rHeaders = respHeaders;
        String rContentType = respContentType;
        String rContentEncoding = respContentEncoding;

        respBodyBuf.reset();
        respBodyTruncated = false;
        respAllowBinary = false;
        respSkipBody = false;
        respRemaining = 0L;
        respStatusCode = 0;
        respHeaders = new LinkedHashMap<>();
        respContentType = "";
        respContentEncoding = "";
        respState = STATE_HEADERS;

        if (req == null) {
            return;
        }
        if (req.suppressedByClientProbe) {
            if (onSuppressedCallback != null) {
                onSuppressedCallback.run();
            }
            return;
        }
        if (skipBody) {
            return;
        }

        byte[] rawReqBytes = req.bodyComplete ? req.rawBody : reqBodyBuf.toByteArray();
        boolean rawReqTrunc = req.bodyComplete ? req.rawBodyTruncated : reqBodyTruncated;
        int respMaxCap = allowBinResp
                ? Math.max(MAX_RESPONSE_BODY_BYTES, CapturePipeline.MAX_BINARY_CAPTURE_BYTES)
                : MAX_RESPONSE_BODY_BYTES;
        HttpBodyDecoder.DecodedBody reqBody = HttpBodyDecoder.decode(
                rawReqBytes, rawReqTrunc, req.contentEncoding, req.contentType,
                MAX_REQUEST_BODY_BYTES, req.allowBinaryRequest);
        HttpBodyDecoder.DecodedBody respBody = HttpBodyDecoder.decode(
                rawRespBytes, rawRespTruncated, rContentEncoding, rContentType,
                respMaxCap, allowBinResp);

        long durationMs = Math.max(0L, (System.nanoTime() - req.startNs) / 1_000_000L);
        CaptureRecord record = CaptureRecord.builder()
                .timestampMs(req.startMs)
                .stack("jsse-tls")
                .method(req.method)
                .url(req.url)
                .requestHeaders(req.headers)
                .requestContentType(req.contentType)
                .requestBody(reqBody.text)
                .requestBodyTruncated(reqBody.truncated)
                .statusCode(code)
                .responseHeaders(rHeaders)
                .responseContentType(rContentType)
                .responseBody(respBody.text)
                .responseBodyTruncated(respBody.truncated)
                .durationMs(durationMs)
                .build();
        if (emitter != null) {
            emitter.onRecord(record);
        }
    }

    private void appendBounded(
            ByteArrayOutputStream target,
            byte[] buf,
            int off,
            int len,
            int maxBytes,
            boolean isReq
    ) {
        if (len <= 0) return;
        int room = maxBytes - target.size();
        if (room > 0) {
            int keep = Math.min(room, len);
            target.write(buf, off, keep);
            if (len > room) {
                if (isReq) reqBodyTruncated = true;
                else respBodyTruncated = true;
            }
        } else {
            if (isReq) reqBodyTruncated = true;
            else respBodyTruncated = true;
        }
    }

    private void enterPassthrough() {
        passthrough = true;
        pendingRequests.clear();
        activeClientReq = null;
        reqHeaderBuf.reset();
        reqBodyBuf.reset();
        respHeaderBuf.reset();
        respBodyBuf.reset();
    }

    private static boolean endsWithCrlfCrlf(ByteArrayOutputStream baos) {
        int n = baos.size();
        if (n < 4) return false;
        byte[] arr = baos.toByteArray();
        return arr[n - 4] == '\r' && arr[n - 3] == '\n' && arr[n - 2] == '\r' && arr[n - 1] == '\n';
    }

    private static Map<String, String> parseHeaderLines(String raw, int startOff) {
        Map<String, String> map = new LinkedHashMap<>();
        int pos = startOff;
        int len = raw.length();
        while (pos < len) {
            int crlf = raw.indexOf("\r\n", pos);
            if (crlf <= pos) break;
            String line = raw.substring(pos, crlf);
            pos = crlf + 2;
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String name = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            if (!name.isEmpty()) {
                if ("set-cookie".equalsIgnoreCase(name)) {
                    String existingKey = name;
                    String prev = map.get(name);
                    if (prev == null) {
                        for (Map.Entry<String, String> e : map.entrySet()) {
                            if ("set-cookie".equalsIgnoreCase(e.getKey())) {
                                existingKey = e.getKey();
                                prev = e.getValue();
                                break;
                            }
                        }
                    }
                    map.put(existingKey, prev == null ? value : (prev + "\n" + value));
                } else {
                    String prev = map.get(name);
                    map.put(name, prev == null ? value : (prev + ", " + value));
                }
            }
        }
        return map;
    }

    private static long parseContentLength(String raw) {
        if (raw == null || raw.isEmpty()) return -1L;
        int comma = raw.indexOf(',');
        String s = (comma >= 0 ? raw.substring(0, comma) : raw).trim();
        try {
            long val = Long.parseLong(s);
            return val >= 0L ? val : -1L;
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    private static long parseChunkSize(ByteArrayOutputStream lineBuf) {
        String s = new String(lineBuf.toByteArray(), StandardCharsets.ISO_8859_1).trim();
        int semi = s.indexOf(';');
        if (semi >= 0) {
            s = s.substring(0, semi).trim();
        }
        if (s.isEmpty()) return -1L;
        try {
            long val = Long.parseLong(s, 16);
            return val >= 0L ? val : -1L;
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }
}
