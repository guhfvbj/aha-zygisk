package com.aha.zygisk.capture;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Hot-path low-overhead pre-filter invoked on network callback threads before reading or cloning
 * request/response bodies.
 *
 * <p>Drops static assets (images, media, fonts, frontend bundles), common telemetry/heartbeat
 * endpoints, non-business binary payloads, and oversized bodies with zero regex overhead.
 */
public final class TrafficNoiseFilter {

    public static final long DEFAULT_MAX_REQUEST_BYTES = 256L * 1024L;
    public static final long DEFAULT_MAX_RESPONSE_BYTES = 512L * 1024L;

    private static final String[] STATIC_EXTENSIONS = {
            ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico", ".bmp", ".avif", ".heic",
            ".mp4", ".m4s", ".ts", ".m3u8", ".mp3", ".aac", ".ogg", ".wav", ".flac", ".flv",
            ".woff", ".woff2", ".ttf", ".otf", ".eot",
            ".css", ".js", ".mjs", ".map", ".wasm",
            ".apk", ".so", ".dex", ".zip", ".gz", ".br", ".rar", ".7z", ".pdf"
    };

    private static final String[] BINARY_CONTENT_TYPE_PREFIXES = {
            "image/", "video/", "audio/", "font/",
            "application/octet-stream", "application/wasm", "application/pdf",
            "application/zip", "application/gzip", "application/x-gzip",
            "application/vnd.android.package-archive",
            "text/css", "application/javascript", "text/javascript"
    };

    private static final String[] PROTOBUF_CONTENT_TYPE_PREFIXES = {
            "application/grpc",
            "application/x-protobuf",
            "application/protobuf",
            "application/vnd.google.protobuf",
            "application/octet-stream"
    };

    private static final String[] TELEMETRY_HOST_SUBSTRINGS = {
            "umeng.com", "bugly.qq.com", "sentry.io", "crashlytics.com",
            "doubleclick.net", "googlesyndication.com", "app-measurement.com",
            "adash", "amdc.", "log-api.", "metrics.", "telemetry."
    };

    private static final String[] TELEMETRY_PATH_SEGMENTS = {
            "/log", "/logs", "/report", "/beacon", "/heartbeat", "/ping",
            "/metrics", "/stat", "/stats", "/track", "/tracking",
            "/telemetry", "/analytics", "/crash", "/apm", "/monitor",
            "/collect", "/eventlog", "/buried", "/trace/report"
    };

    private final long maxRequestBytes;
    private final long maxResponseBytes;

    private final AtomicLong droppedStatic = new AtomicLong(0L);
    private final AtomicLong droppedTelemetry = new AtomicLong(0L);
    private final AtomicLong droppedBinary = new AtomicLong(0L);
    private final AtomicLong droppedOversized = new AtomicLong(0L);

    public TrafficNoiseFilter() {
        this(DEFAULT_MAX_REQUEST_BYTES, DEFAULT_MAX_RESPONSE_BYTES);
    }

    public TrafficNoiseFilter(long maxRequestBytes, long maxResponseBytes) {
        this.maxRequestBytes = maxRequestBytes > 0 ? maxRequestBytes : DEFAULT_MAX_REQUEST_BYTES;
        this.maxResponseBytes = maxResponseBytes > 0 ? maxResponseBytes : DEFAULT_MAX_RESPONSE_BYTES;
    }

    public long getMaxRequestBytes() {
        return maxRequestBytes;
    }

    public long getMaxResponseBytes() {
        return maxResponseBytes;
    }

    /**
     * Fast check prior to reading/cloning a request body.
     */
    public boolean shouldSkipRequest(
            String method,
            String url,
            String contentType,
            long contentLength
    ) {
        return shouldSkipRequest(method, url, contentType, contentLength, false);
    }

    public boolean shouldSkipRequest(
            String method,
            String url,
            String contentType,
            long contentLength,
            boolean allowBinary
    ) {
        if (url == null || url.isEmpty()) {
            return true;
        }
        if ("HEAD".equalsIgnoreCase(method) || "OPTIONS".equalsIgnoreCase(method)) {
            droppedStatic.incrementAndGet();
            return true;
        }
        if (contentLength > 0 && contentLength > maxRequestBytes) {
            droppedOversized.incrementAndGet();
            return true;
        }
        if (!allowBinary && (isBinaryContentType(contentType) || isProtobufOrGrpcContentType(contentType))) {
            droppedBinary.incrementAndGet();
            return true;
        }

        String lowerUrl = url.toLowerCase(Locale.US);
        String pathWithoutQuery = extractPathLower(lowerUrl);
        if (hasStaticExtension(pathWithoutQuery)) {
            droppedStatic.incrementAndGet();
            return true;
        }

        String hostLower = extractHostLower(lowerUrl);
        if (isTelemetryHost(hostLower) || isTelemetryPath(pathWithoutQuery)) {
            droppedTelemetry.incrementAndGet();
            return true;
        }
        return false;
    }

    /**
     * Fast check prior to peeking/cloning a response body.
     */
    public boolean shouldSkipResponse(String contentType, long contentLength) {
        return shouldSkipResponse(contentType, contentLength, false);
    }

    public boolean shouldSkipResponse(String contentType, long contentLength, boolean allowBinary) {
        if (contentLength > 0 && contentLength > maxResponseBytes) {
            droppedOversized.incrementAndGet();
            return true;
        }
        if (!allowBinary && (isBinaryContentType(contentType) || isProtobufOrGrpcContentType(contentType))) {
            droppedBinary.incrementAndGet();
            return true;
        }
        return false;
    }

    public static boolean isProtobufOrGrpcContentType(String contentType) {
        if (contentType == null || contentType.isEmpty()) {
            return false;
        }
        String norm = contentType.trim().toLowerCase(Locale.US);
        int semi = norm.indexOf(';');
        if (semi > 0) {
            norm = norm.substring(0, semi).trim();
        }
        for (String prefix : PROTOBUF_CONTENT_TYPE_PREFIXES) {
            if (norm.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    public long getDroppedStaticCount() { return droppedStatic.get(); }
    public long getDroppedTelemetryCount() { return droppedTelemetry.get(); }
    public long getDroppedBinaryCount() { return droppedBinary.get(); }
    public long getDroppedOversizedCount() { return droppedOversized.get(); }

    public long getTotalDroppedCount() {
        return droppedStatic.get() + droppedTelemetry.get()
                + droppedBinary.get() + droppedOversized.get();
    }

    static boolean isBinaryContentType(String contentType) {
        if (contentType == null || contentType.isEmpty()) {
            return false;
        }
        String norm = contentType.trim().toLowerCase(Locale.US);
        int semi = norm.indexOf(';');
        if (semi > 0) {
            norm = norm.substring(0, semi).trim();
        }
        for (String prefix : BINARY_CONTENT_TYPE_PREFIXES) {
            if (norm.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasStaticExtension(String pathLower) {
        if (pathLower.isEmpty()) {
            return false;
        }
        for (String ext : STATIC_EXTENSIONS) {
            if (pathLower.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isTelemetryHost(String hostLower) {
        if (hostLower.isEmpty()) {
            return false;
        }
        for (String sub : TELEMETRY_HOST_SUBSTRINGS) {
            if (hostLower.contains(sub)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isTelemetryPath(String pathLower) {
        if (pathLower.isEmpty()) {
            return false;
        }
        for (String seg : TELEMETRY_PATH_SEGMENTS) {
            int idx = pathLower.indexOf(seg);
            if (idx >= 0) {
                int end = idx + seg.length();
                if (end == pathLower.length() || pathLower.charAt(end) == '/' || pathLower.charAt(end) == '.') {
                    return true;
                }
            }
        }
        return false;
    }

    private static String extractHostLower(String lowerUrl) {
        int schemeIdx = lowerUrl.indexOf("://");
        int start = schemeIdx >= 0 ? schemeIdx + 3 : 0;
        int end = lowerUrl.length();
        for (int i = start; i < lowerUrl.length(); i++) {
            char c = lowerUrl.charAt(i);
            if (c == '/' || c == '?' || c == '#' || c == ':') {
                end = i;
                break;
            }
        }
        return start < end ? lowerUrl.substring(start, end) : "";
    }

    private static String extractPathLower(String lowerUrl) {
        int q = lowerUrl.indexOf('?');
        int hash = lowerUrl.indexOf('#');
        int end = lowerUrl.length();
        if (q >= 0 && q < end) end = q;
        if (hash >= 0 && hash < end) end = hash;
        int schemeIdx = lowerUrl.indexOf("://");
        int searchFrom = schemeIdx >= 0 ? schemeIdx + 3 : 0;
        int slash = lowerUrl.indexOf('/', searchFrom);
        if (slash < 0 || slash >= end) {
            return "";
        }
        return lowerUrl.substring(slash, end);
    }
}
