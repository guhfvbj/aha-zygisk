package com.protohub.zygisk.probe.tls;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * Bounded HTTP payload decoder shared by {@link Http1StreamParser} and {@link Http2StreamParser}.
 *
 * <p>Handles {@code gzip} and {@code deflate} decompression with hard output byte caps, emits a
 * compact marker for unsupported external codecs ({@code br}, {@code zstd}) instead of garbled
 * binary text, and safely extracts UTF-8 strings from captured slices.
 */
final class HttpBodyDecoder {

    static final class DecodedBody {
        final String text;
        final boolean truncated;

        DecodedBody(String text, boolean truncated) {
            this.text = text != null ? text : "";
            this.truncated = truncated;
        }
    }

    private HttpBodyDecoder() {}

    static DecodedBody decode(
            byte[] rawBytes,
            boolean rawTruncated,
            String contentEncoding,
            String contentType,
            int maxOutputBytes
    ) {
        if (rawBytes == null || rawBytes.length == 0) {
            return new DecodedBody("", rawTruncated);
        }
        String enc = contentEncoding != null ? contentEncoding.trim().toLowerCase(Locale.US) : "";
        if (!enc.isEmpty() && !"identity".equals(enc)) {
            if (enc.contains("gzip")) {
                return decompressGzip(rawBytes, rawTruncated, maxOutputBytes);
            }
            if (enc.contains("deflate")) {
                return decompressDeflate(rawBytes, rawTruncated, maxOutputBytes);
            }
            if (enc.contains("br") || enc.contains("zstd")) {
                // Unsupported external compression codec in stdlib: avoid emitting garbled binary
                return new DecodedBody("", rawTruncated);
            }
        }
        if (isObviouslyBinaryContentType(contentType)) {
            return new DecodedBody("", rawTruncated);
        }
        int limit = Math.min(rawBytes.length, maxOutputBytes);
        boolean truncated = rawTruncated || rawBytes.length > maxOutputBytes;
        return new DecodedBody(new String(rawBytes, 0, limit, StandardCharsets.UTF_8), truncated);
    }

    private static DecodedBody decompressGzip(byte[] raw, boolean rawTruncated, int maxOutputBytes) {
        try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(raw))) {
            return readBounded(gis, rawTruncated, maxOutputBytes);
        } catch (Throwable ignored) {
            // If raw input was truncated mid-stream, still return whatever prefix decompressed cleanly
            return decompressGzipBestEffort(raw, maxOutputBytes);
        }
    }

    private static DecodedBody decompressGzipBestEffort(byte[] raw, int maxOutputBytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(4096, maxOutputBytes));
        byte[] buf = new byte[1024];
        try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(raw))) {
            int remaining = maxOutputBytes;
            while (remaining > 0) {
                int r = gis.read(buf, 0, Math.min(buf.length, remaining));
                if (r == -1) break;
                out.write(buf, 0, r);
                remaining -= r;
            }
        } catch (Throwable ignored) {
        }
        if (out.size() == 0) {
            return new DecodedBody("", true);
        }
        return new DecodedBody(new String(out.toByteArray(), StandardCharsets.UTF_8), true);
    }

    private static DecodedBody decompressDeflate(byte[] raw, boolean rawTruncated, int maxOutputBytes) {
        try (InflaterInputStream iis = new InflaterInputStream(new ByteArrayInputStream(raw))) {
            return readBounded(iis, rawTruncated, maxOutputBytes);
        } catch (Throwable ignored) {
            // Retry with raw deflate (nowrap=true) for servers omitting the zlib header
            Inflater rawInflater = new Inflater(true);
            try (InflaterInputStream iis = new InflaterInputStream(new ByteArrayInputStream(raw), rawInflater)) {
                return readBounded(iis, rawTruncated, maxOutputBytes);
            } catch (Throwable ignored2) {
                return new DecodedBody("", rawTruncated);
            } finally {
                rawInflater.end();
            }
        }
    }

    private static DecodedBody readBounded(InputStream is, boolean rawTruncated, int maxOutputBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(4096, maxOutputBytes));
        byte[] buf = new byte[2048];
        int total = 0;
        boolean truncated = rawTruncated;
        while (true) {
            int toRead = Math.min(buf.length, (maxOutputBytes + 1) - total);
            if (toRead <= 0) {
                truncated = true;
                break;
            }
            int r = is.read(buf, 0, toRead);
            if (r == -1) {
                break;
            }
            if (total + r > maxOutputBytes) {
                int keep = maxOutputBytes - total;
                if (keep > 0) {
                    out.write(buf, 0, keep);
                }
                truncated = true;
                break;
            }
            out.write(buf, 0, r);
            total += r;
        }
        return new DecodedBody(new String(out.toByteArray(), StandardCharsets.UTF_8), truncated);
    }

    static boolean isObviouslyBinaryContentType(String contentType) {
        return isBinaryOrMediaContentType(contentType);
    }

    static boolean isBinaryOrMediaContentType(String contentType) {
        if (contentType == null || contentType.isEmpty()) {
            return false;
        }
        String lower = contentType.trim().toLowerCase(Locale.US);
        return lower.startsWith("image/")
                || lower.startsWith("video/")
                || lower.startsWith("audio/")
                || lower.startsWith("font/")
                || lower.startsWith("application/octet-stream")
                || lower.startsWith("application/zip")
                || lower.startsWith("application/pdf")
                || lower.startsWith("application/wasm")
                || lower.startsWith("application/vnd.android.package-archive")
                || lower.startsWith("text/event-stream");
    }

    private static final String[] STATIC_ASSET_EXTENSIONS = {
            ".png", ".jpg", ".jpeg", ".webp", ".gif", ".avif", ".heic", ".ico", ".svg",
            ".mp4", ".m4s", ".ts", ".webm", ".mp3", ".aac", ".ogg",
            ".woff", ".woff2", ".ttf", ".otf",
            ".apk", ".so", ".zip", ".css", ".js",
    };

    static boolean isStaticAssetUrl(String url) {
        if (url == null || url.isEmpty()) {
            return false;
        }
        int end = url.length();
        int q = url.indexOf('?');
        if (q >= 0 && q < end) end = q;
        int hash = url.indexOf('#');
        if (hash >= 0 && hash < end) end = hash;
        int schemeIdx = url.indexOf("://");
        int pathStart = schemeIdx >= 0 ? url.indexOf('/', schemeIdx + 3) : 0;
        if (pathStart < 0 || pathStart >= end) {
            return false;
        }
        int lastSlash = url.lastIndexOf('/', end - 1);
        int dot = url.lastIndexOf('.', end - 1);
        if (dot <= lastSlash || dot < pathStart) {
            return false;
        }
        int extLen = end - dot;
        if (extLen < 3 || extLen > 8) {
            return false;
        }
        String ext = url.substring(dot, end).toLowerCase(Locale.US);
        for (String s : STATIC_ASSET_EXTENSIONS) {
            if (s.equals(ext)) {
                return true;
            }
        }
        return false;
    }

    static String findHeaderIgnoreCase(Map<String, String> headers, String keyLower) {
        if (headers == null || headers.isEmpty()) return "";
        String direct = headers.get(keyLower);
        if (direct != null) return direct;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(keyLower)) {
                return e.getValue() != null ? e.getValue() : "";
            }
        }
        return "";
    }

    static String buildFullUrl(String scheme, String authority, String peerHost, int peerPort, String rawTarget) {
        if (rawTarget == null || rawTarget.isEmpty()) {
            rawTarget = "/";
        }
        if (rawTarget.startsWith("http://") || rawTarget.startsWith("https://")) {
            return rawTarget;
        }
        String effectiveScheme = (scheme != null && !scheme.isEmpty()) ? scheme : "https";
        String hostPort = (authority != null && !authority.isEmpty()) ? authority.trim() : "";
        if (hostPort.isEmpty()) {
            String h = (peerHost != null && !peerHost.isEmpty()) ? peerHost.trim() : "unknown";
            if (peerPort > 0
                    && !(("https".equals(effectiveScheme) && peerPort == 443)
                        || ("http".equals(effectiveScheme) && peerPort == 80))) {
                hostPort = h + ":" + peerPort;
            } else {
                hostPort = h;
            }
        } else {
            // Strip redundant default port so URLs align cleanly with OkHttp / Retrofit probes
            if ("https".equals(effectiveScheme) && hostPort.endsWith(":443")) {
                hostPort = hostPort.substring(0, hostPort.length() - 4);
            } else if ("http".equals(effectiveScheme) && hostPort.endsWith(":80")) {
                hostPort = hostPort.substring(0, hostPort.length() - 3);
            }
        }
        String path = rawTarget.startsWith("/") ? rawTarget : ("/" + rawTarget);
        return effectiveScheme + "://" + hostPort + path;
    }
}
