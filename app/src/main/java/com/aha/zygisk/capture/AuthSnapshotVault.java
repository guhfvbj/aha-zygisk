package com.aha.zygisk.capture;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Passive, zero-ART-hook authentication & session header snapshot vault persisted to
 * {@code <captureDir>/auth_snapshot.json}.
 *
 * <p>Records authentication, session, device, signature, and app-version headers per host
 * (plus merged response {@code Set-Cookie} updates) with strict overhead bounds:
 * <ul>
 *   <li>Strips hop-by-hop and per-request framing headers.</li>
 *   <li>Caps stored hosts at {@value #MAX_HOSTS} (LRU) and header values at
 *       {@value #MAX_HEADER_VALUE_LEN} characters.</li>
 *   <li>Throttles disk writes: flushes only when a host is new, its auth fingerprint changed,
 *       or at least {@value #DEFAULT_HOST_FLUSH_INTERVAL_MS} ms elapsed, subject to a
 *       {@value #DEFAULT_GLOBAL_DEBOUNCE_MS} ms global debounce (unless {@link #flushNow()} is
 *       called explicitly).</li>
 *   <li>Tracks {@code app_version_name}, {@code app_version_code}, and {@code apk_mtime_ms} so
 *       stale headers from a prior app version are replaced cleanly upon the first fresh request
 *       after an upgrade.</li>
 * </ul>
 */
public final class AuthSnapshotVault {

    public static final String FILENAME = "auth_snapshot.json";
    public static final String LOCK_FILENAME = ".auth_snapshot.lock";
    public static final String SCHEMA_VERSION = "aha.auth_snapshot.v1";
    public static final int MAX_HOSTS = 32;
    public static final int MAX_SUB_APPS_PER_HOST = 32;
    public static final int MAX_HEADER_VALUE_LEN = 8192;
    public static final int MAX_SNAPSHOT_FILE_BYTES = 512 * 1024;
    public static final long DEFAULT_HOST_FLUSH_INTERVAL_MS = 60_000L;
    public static final long DEFAULT_GLOBAL_DEBOUNCE_MS = 2_000L;

    @FunctionalInterface
    public interface Clock {
        long nowMs();
    }

    private static final Set<String> STRIPPED_HEADERS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "host",
            "content-length",
            "content-type",
            "connection",
            "accept-encoding",
            "transfer-encoding",
            "te",
            "upgrade",
            "range",
            "if-none-match",
            "if-modified-since",
            "keep-alive",
            "proxy-connection",
            "expect",
            ":method",
            ":path",
            ":scheme",
            ":authority"
    )));

    private static final Set<String> EXPLICIT_KEEP_HEADERS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "user-agent",
            "authorization",
            "cookie",
            "origin",
            "referer",
            "accept-language",
            "x-requested-with",
            "exportkey"
    )));

    private static final String[] AUTH_HEADER_KEYWORDS = {
            "token", "auth", "sign", "cookie", "session", "device", "app", "api",
            "version", "shield", "uid", "client", "nonce", "timestamp", "csrf",
            "key", "secret", "ticket", "sid"
    };

    private static final Set<String> COOKIE_ATTRIBUTES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "expires", "max-age", "domain", "path", "secure", "httponly", "samesite", "priority", "partitioned"
    )));

    private static final Set<String> AUTH_QUERY_PARAM_NAMES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "access_key",
            "access_token",
            "auth_token",
            "oauth_token",
            "token",
            "sid",
            "session_id",
            "session_key",
            "skey",
            "uid",
            "mid",
            "appkey",
            "appmsg_token",
            "pass_ticket",
            "exportkey",
            "wxtoken",
            "uin",
            "key"
    )));

    private static final class SubAppState {
        long updatedAtMs;
        boolean staleFromPrevVersion;
        final LinkedHashMap<String, String> headers = new LinkedHashMap<>();
        final LinkedHashMap<String, String> cookies = new LinkedHashMap<>();
        final LinkedHashMap<String, String> queryParams = new LinkedHashMap<>();
    }

    private static final class HostState {
        long updatedAtMs;
        long lastFlushedMs;
        String lastFlushedFingerprint = "";
        boolean staleFromPrevVersion;
        final LinkedHashMap<String, String> headers = new LinkedHashMap<>();
        final LinkedHashMap<String, String> cookies = new LinkedHashMap<>();
        final LinkedHashMap<String, String> queryParams = new LinkedHashMap<>();
        final LinkedHashMap<String, SubAppState> subApps = new LinkedHashMap<String, SubAppState>(8, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, SubAppState> eldest) {
                return size() > MAX_SUB_APPS_PER_HOST;
            }
        };
    }

    private final File snapshotFile;
    private final File lockFile;
    private final String packageName;
    private final String appVersionName;
    private final long appVersionCode;
    private final long apkMtimeMs;
    private final long hostFlushIntervalMs;
    private final long globalDebounceMs;
    private final Clock clock;

    private final Object lock = new Object();
    private final LinkedHashMap<String, HostState> hosts;
    private long updatedAtMs;
    private long lastDiskFlushMs;
    private boolean dirty;
    private boolean versionChanged;

    private final AtomicLong observeCount = new AtomicLong(0L);
    private final AtomicLong flushCount = new AtomicLong(0L);

    public AuthSnapshotVault(
            File captureDir,
            String packageName,
            String appVersionName,
            long appVersionCode,
            long apkMtimeMs
    ) {
        this(
                captureDir != null ? new File(captureDir, FILENAME) : null,
                packageName,
                appVersionName,
                appVersionCode,
                apkMtimeMs,
                DEFAULT_HOST_FLUSH_INTERVAL_MS,
                DEFAULT_GLOBAL_DEBOUNCE_MS,
                System::currentTimeMillis
        );
    }

    public AuthSnapshotVault(
            File snapshotFile,
            String packageName,
            String appVersionName,
            long appVersionCode,
            long apkMtimeMs,
            long hostFlushIntervalMs,
            long globalDebounceMs,
            Clock clock
    ) {
        this.snapshotFile = snapshotFile;
        this.lockFile = (snapshotFile != null && snapshotFile.getParentFile() != null)
                ? new File(snapshotFile.getParentFile(), LOCK_FILENAME)
                : null;
        this.packageName = packageName != null ? packageName : "";
        this.appVersionName = appVersionName != null ? appVersionName : "";
        this.appVersionCode = Math.max(0L, appVersionCode);
        this.apkMtimeMs = Math.max(0L, apkMtimeMs);
        this.hostFlushIntervalMs = Math.max(0L, hostFlushIntervalMs);
        this.globalDebounceMs = Math.max(0L, globalDebounceMs);
        this.clock = clock != null ? clock : System::currentTimeMillis;
        this.hosts = new LinkedHashMap<String, HostState>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, HostState> eldest) {
                return size() > MAX_HOSTS;
            }
        };
        loadExistingFromDisk();
    }

    public File getSnapshotFile() {
        return snapshotFile;
    }

    public int getHostCount() {
        synchronized (lock) {
            return hosts.size();
        }
    }

    public long getObserveCount() {
        return observeCount.get();
    }

    public long getFlushCount() {
        return flushCount.get();
    }

    public boolean isVersionChanged() {
        synchronized (lock) {
            return versionChanged;
        }
    }

    /**
     * Passively records authentication/session headers and query parameters for {@code url}
     * from an observed exchange. Safe to invoke from any probe or bridge execution path; never throws.
     */
    public void observe(String url, Map<String, String> requestHeaders, Map<String, String> responseHeaders) {
        observe(url, requestHeaders, responseHeaders, "");
    }

    /**
     * Passively records authentication/session headers and query parameters for {@code url},
     * optionally isolated under {@code subAppId} (e.g. a mini-app identifier) so sibling sub-apps
     * sharing the same API host never overwrite each other's credentials.
     */
    public void observe(
            String url,
            Map<String, String> requestHeaders,
            Map<String, String> responseHeaders,
            String subAppId
    ) {
        if (url == null || url.isEmpty()) {
            return;
        }
        EndpointNormalizer.ParsedUrl parsed = EndpointNormalizer.parseUrl(url);
        if (parsed.host.isEmpty()) {
            return;
        }
        Map<String, String> authQueryParams = extractAuthQueryParams(parsed.queryParams);
        observeHost(parsed.host, requestHeaders, responseHeaders, authQueryParams, subAppId);
    }

    /**
     * Passively records authentication/session headers directly for a known {@code host}.
     */
    public void observeHost(String rawHost, Map<String, String> requestHeaders, Map<String, String> responseHeaders) {
        observeHost(rawHost, requestHeaders, responseHeaders, null, "");
    }

    /**
     * Passively records authentication/session headers and query parameters directly for a known {@code host}.
     */
    public void observeHost(
            String rawHost,
            Map<String, String> requestHeaders,
            Map<String, String> responseHeaders,
            Map<String, String> queryParams
    ) {
        observeHost(rawHost, requestHeaders, responseHeaders, queryParams, "");
    }

    /**
     * Passively records authentication/session headers and query parameters directly for a known
     * {@code host}, optionally scoped under {@code subAppId}.
     */
    public void observeHost(
            String rawHost,
            Map<String, String> requestHeaders,
            Map<String, String> responseHeaders,
            Map<String, String> queryParams,
            String rawSubAppId
    ) {
        if (rawHost == null) {
            return;
        }
        String host = rawHost.trim().toLowerCase(Locale.US);
        if (host.isEmpty()) {
            return;
        }
        String subAppId = rawSubAppId != null ? rawSubAppId.trim() : "";
        boolean hasReq = requestHeaders != null && !requestHeaders.isEmpty();
        boolean hasResp = responseHeaders != null && !responseHeaders.isEmpty();
        boolean hasQuery = queryParams != null && !queryParams.isEmpty();
        if (!hasReq && !hasResp && !hasQuery) {
            return;
        }

        try {
            Map<String, String> filteredReq = hasReq ? filterAuthHeaders(requestHeaders) : Collections.emptyMap();
            String setCookieRaw = hasResp ? extractSetCookieValues(responseHeaders) : "";
            Map<String, String> filteredQuery = hasQuery ? filterAuthQueryParams(queryParams) : Collections.emptyMap();
            if (filteredReq.isEmpty() && setCookieRaw.isEmpty() && filteredQuery.isEmpty()) {
                return;
            }

            observeCount.incrementAndGet();
            long now = clock.nowMs();
            boolean shouldFlushNow = false;

            synchronized (lock) {
                HostState state = hosts.get(host);
                boolean isNewHost = (state == null);
                if (state == null) {
                    state = new HostState();
                    hosts.put(host, state);
                }

                if (subAppId.isEmpty()) {
                    if (state.staleFromPrevVersion && (!filteredReq.isEmpty() || !filteredQuery.isEmpty())) {
                        state.headers.clear();
                        state.cookies.clear();
                        state.queryParams.clear();
                        state.staleFromPrevVersion = false;
                    }
                    applyAuthUpdate(state.headers, state.cookies, state.queryParams,
                            filteredReq, setCookieRaw, filteredQuery);
                } else {
                    SubAppState sub = state.subApps.get(subAppId);
                    if (sub == null) {
                        sub = new SubAppState();
                        state.subApps.put(subAppId, sub);
                    } else if (sub.staleFromPrevVersion && (!filteredReq.isEmpty() || !filteredQuery.isEmpty())) {
                        sub.headers.clear();
                        sub.cookies.clear();
                        sub.queryParams.clear();
                        sub.staleFromPrevVersion = false;
                    }
                    applyAuthUpdate(sub.headers, sub.cookies, sub.queryParams,
                            filteredReq, setCookieRaw, filteredQuery);
                    if (sub.headers.isEmpty() && sub.cookies.isEmpty() && sub.queryParams.isEmpty()) {
                        state.subApps.remove(subAppId);
                    } else {
                        sub.updatedAtMs = now;
                    }
                }

                if (state.headers.isEmpty() && state.cookies.isEmpty()
                        && state.queryParams.isEmpty() && state.subApps.isEmpty()) {
                    if (isNewHost) {
                        hosts.remove(host);
                    }
                    return;
                }

                state.updatedAtMs = now;
                String fp = computeFingerprint(state);
                boolean fpChanged = !fp.equals(state.lastFlushedFingerprint);
                boolean intervalElapsed = state.lastFlushedMs > 0L
                        && (now - state.lastFlushedMs) >= hostFlushIntervalMs;

                if (isNewHost || fpChanged || intervalElapsed) {
                    this.updatedAtMs = now;
                    this.dirty = true;
                    boolean debounceElapsed = (lastDiskFlushMs == 0L)
                            || ((now - lastDiskFlushMs) >= globalDebounceMs);
                    if (debounceElapsed) {
                        shouldFlushNow = true;
                    }
                }

                if (shouldFlushNow) {
                    writeSnapshotLocked(now);
                }
            }
        } catch (Throwable ignored) {
            // Strictly fail-open: never disrupt host application traffic.
        }
    }

    private static void applyAuthUpdate(
            Map<String, String> targetHeaders,
            Map<String, String> targetCookies,
            Map<String, String> targetQueryParams,
            Map<String, String> filteredReq,
            String setCookieRaw,
            Map<String, String> filteredQuery
    ) {
        if (!filteredReq.isEmpty()) {
            for (Map.Entry<String, String> e : filteredReq.entrySet()) {
                String k = e.getKey();
                String v = e.getValue();
                if ("cookie".equalsIgnoreCase(k)) {
                    parseCookieHeader(v, targetCookies);
                }
                putCaseInsensitive(targetHeaders, k, v);
            }
        }
        if (!filteredQuery.isEmpty()) {
            for (Map.Entry<String, String> e : filteredQuery.entrySet()) {
                putCaseInsensitive(targetQueryParams, e.getKey(), e.getValue());
            }
        }
        boolean cookiesUpdatedByResponse = false;
        if (!setCookieRaw.isEmpty()) {
            cookiesUpdatedByResponse = parseSetCookieHeader(setCookieRaw, targetCookies);
        }
        if (!targetCookies.isEmpty()) {
            String synthesized = buildCookieHeader(targetCookies);
            if (!synthesized.isEmpty()
                    && (cookiesUpdatedByResponse || !containsKeyIgnoreCase(targetHeaders, "cookie"))) {
                putCaseInsensitive(targetHeaders, "Cookie", capValue(synthesized));
            }
        }
    }

    /**
     * Immediately flushes any pending snapshot changes (or creates/updates the snapshot file if
     * hosts are present) synchronously on the calling thread.
     */
    public boolean flushNow() {
        synchronized (lock) {
            if (!dirty && lastDiskFlushMs > 0L) {
                return true;
            }
            if (hosts.isEmpty() && !dirty) {
                return false;
            }
            long now = clock.nowMs();
            if (updatedAtMs <= 0L) {
                updatedAtMs = now;
            }
            return writeSnapshotLocked(now);
        }
    }

    /**
     * Returns the current in-memory snapshot formatted as a JSON object matching schema
     * {@value #SCHEMA_VERSION}.
     */
    public JSONObject toSnapshotJson() {
        synchronized (lock) {
            return buildJsonLocked();
        }
    }

    static boolean isAuthHeaderName(String rawName) {
        if (rawName == null) {
            return false;
        }
        String lower = rawName.trim().toLowerCase(Locale.US);
        if (lower.isEmpty() || STRIPPED_HEADERS.contains(lower)) {
            return false;
        }
        if (EXPLICIT_KEEP_HEADERS.contains(lower) || lower.startsWith("x-")) {
            return true;
        }
        for (String kw : AUTH_HEADER_KEYWORDS) {
            if (lower.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    static Map<String, String> filterAuthHeaders(Map<String, String> rawHeaders) {
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        if (rawHeaders == null || rawHeaders.isEmpty()) {
            return out;
        }
        for (Map.Entry<String, String> e : rawHeaders.entrySet()) {
            String k = e.getKey();
            String v = e.getValue();
            if (k == null || v == null) {
                continue;
            }
            String trimmedKey = k.trim();
            String trimmedVal = v.trim();
            if (trimmedKey.isEmpty() || trimmedVal.isEmpty()) {
                continue;
            }
            if (isAuthHeaderName(trimmedKey)) {
                putCaseInsensitive(out, trimmedKey, capValue(trimmedVal));
            }
        }
        return out;
    }

    static boolean isAuthQueryParamName(String rawName) {
        if (rawName == null) {
            return false;
        }
        String lower = rawName.trim().toLowerCase(Locale.US);
        return !lower.isEmpty() && AUTH_QUERY_PARAM_NAMES.contains(lower);
    }

    static Map<String, String> extractAuthQueryParams(Map<String, List<String>> parsedQueryParams) {
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        if (parsedQueryParams == null || parsedQueryParams.isEmpty()) {
            return out;
        }
        for (Map.Entry<String, List<String>> e : parsedQueryParams.entrySet()) {
            String k = e.getKey();
            List<String> vals = e.getValue();
            if (k == null || vals == null || vals.isEmpty()) {
                continue;
            }
            String trimmedKey = k.trim();
            if (!isAuthQueryParamName(trimmedKey)) {
                continue;
            }
            String chosen = "";
            for (String v : vals) {
                if (v != null) {
                    String tv = v.trim();
                    if (!tv.isEmpty()) {
                        chosen = tv;
                        break;
                    }
                }
            }
            if (!chosen.isEmpty()) {
                putCaseInsensitive(out, trimmedKey, capValue(chosen));
            }
        }
        return out;
    }

    static Map<String, String> filterAuthQueryParams(Map<String, String> rawParams) {
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        if (rawParams == null || rawParams.isEmpty()) {
            return out;
        }
        for (Map.Entry<String, String> e : rawParams.entrySet()) {
            String k = e.getKey();
            String v = e.getValue();
            if (k == null || v == null) {
                continue;
            }
            String trimmedKey = k.trim();
            String trimmedVal = v.trim();
            if (trimmedKey.isEmpty() || trimmedVal.isEmpty()) {
                continue;
            }
            if (isAuthQueryParamName(trimmedKey)) {
                putCaseInsensitive(out, trimmedKey, capValue(trimmedVal));
            }
        }
        return out;
    }

    static String extractSetCookieValues(Map<String, String> respHeaders) {
        if (respHeaders == null || respHeaders.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : respHeaders.entrySet()) {
            if (e.getKey() != null && "set-cookie".equalsIgnoreCase(e.getKey().trim()) && e.getValue() != null) {
                String v = e.getValue().trim();
                if (!v.isEmpty()) {
                    if (sb.length() > 0) {
                        sb.append('\n');
                    }
                    sb.append(v);
                }
            }
        }
        return sb.toString();
    }

    static void parseCookieHeader(String cookieHeader, Map<String, String> out) {
        if (cookieHeader == null || cookieHeader.isEmpty() || out == null) {
            return;
        }
        String[] parts = cookieHeader.split(";");
        for (String part : parts) {
            String trimmed = part.trim();
            int eq = trimmed.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String name = trimmed.substring(0, eq).trim();
            String val = trimmed.substring(eq + 1).trim();
            if (!name.isEmpty()) {
                out.put(name, capValue(val));
            }
        }
    }

    /**
     * Parses one or more {@code Set-Cookie} header strings (newline-separated or comma-joined,
     * safely ignoring commas inside {@code Expires=Day, DD Mon YYYY ...} dates) into {@code out}.
     */
    static boolean parseSetCookieHeader(String rawSetCookie, Map<String, String> out) {
        if (rawSetCookie == null || rawSetCookie.isEmpty() || out == null) {
            return false;
        }
        boolean anyChanged = false;
        String[] lines = rawSetCookie.split("\\r?\\n");
        for (String line : lines) {
            String trimmedLine = line.trim();
            if (trimmedLine.isEmpty()) {
                continue;
            }
            // Split comma-joined Set-Cookie entries carefully (avoiding Expires=Thu, 01 Jan ...).
            int start = 0;
            int len = trimmedLine.length();
            for (int i = 0; i <= len; i++) {
                boolean atEnd = (i == len);
                boolean splitHere = false;
                if (!atEnd && trimmedLine.charAt(i) == ',') {
                    // Look ahead: next non-space token before ';' or ',' must look like "name=value"
                    // and must NOT start with a digit (as in "Thu, 14 Dec ...").
                    int j = i + 1;
                    while (j < len && trimmedLine.charAt(j) == ' ') {
                        j++;
                    }
                    if (j < len && !Character.isDigit(trimmedLine.charAt(j))) {
                        int eq = trimmedLine.indexOf('=', j);
                        int semi = trimmedLine.indexOf(';', j);
                        int nextComma = trimmedLine.indexOf(',', j);
                        int limit = len;
                        if (semi >= 0 && semi < limit) limit = semi;
                        if (nextComma >= 0 && nextComma < limit) limit = nextComma;
                        if (eq > j && eq < limit) {
                            String candidateName = trimmedLine.substring(j, eq).trim();
                            if (isValidCookieName(candidateName)
                                    && !COOKIE_ATTRIBUTES.contains(candidateName.toLowerCase(Locale.US))) {
                                splitHere = true;
                            }
                        }
                    }
                }
                if (atEnd || splitHere) {
                    String segment = trimmedLine.substring(start, i).trim();
                    if (applySingleSetCookie(segment, out)) {
                        anyChanged = true;
                    }
                    start = i + 1;
                }
            }
        }
        return anyChanged;
    }

    private static boolean applySingleSetCookie(String segment, Map<String, String> out) {
        if (segment == null || segment.isEmpty()) {
            return false;
        }
        int semi = segment.indexOf(';');
        String pair = (semi >= 0 ? segment.substring(0, semi) : segment).trim();
        int eq = pair.indexOf('=');
        if (eq <= 0) {
            return false;
        }
        String name = pair.substring(0, eq).trim();
        String val = pair.substring(eq + 1).trim();
        if (!isValidCookieName(name) || COOKIE_ATTRIBUTES.contains(name.toLowerCase(Locale.US))) {
            return false;
        }
        String capped = capValue(val);
        String prev = out.get(name);
        if (capped.equals(prev)) {
            return false;
        }
        out.put(name, capped);
        return true;
    }

    private static boolean isValidCookieName(String name) {
        if (name == null || name.isEmpty() || name.length() > 128) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c <= 0x20 || c >= 0x7f || c == ';' || c == ',' || c == '=') {
                return false;
            }
        }
        return true;
    }

    private static String buildCookieHeader(Map<String, String> cookies) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : cookies.entrySet()) {
            if (e.getKey() == null || e.getKey().isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(e.getKey()).append('=').append(e.getValue() != null ? e.getValue() : "");
        }
        return sb.toString();
    }

    private static void putCaseInsensitive(Map<String, String> map, String key, String value) {
        String existingKey = null;
        for (String k : map.keySet()) {
            if (k.equalsIgnoreCase(key)) {
                existingKey = k;
                break;
            }
        }
        if (existingKey != null && !existingKey.equals(key)) {
            map.remove(existingKey);
        }
        map.put(key, value);
    }

    private static boolean containsKeyIgnoreCase(Map<String, String> map, String key) {
        for (String k : map.keySet()) {
            if (k.equalsIgnoreCase(key)) {
                return true;
            }
        }
        return false;
    }

    private static String capValue(String val) {
        if (val == null) {
            return "";
        }
        return val.length() <= MAX_HEADER_VALUE_LEN ? val : val.substring(0, MAX_HEADER_VALUE_LEN);
    }

    private static String computeFingerprint(HostState state) {
        TreeMap<String, String> sorted = new TreeMap<>();
        for (Map.Entry<String, String> e : state.headers.entrySet()) {
            sorted.put("h:" + e.getKey().toLowerCase(Locale.US), e.getValue());
        }
        for (Map.Entry<String, String> e : state.cookies.entrySet()) {
            sorted.put("c:" + e.getKey(), e.getValue());
        }
        for (Map.Entry<String, String> e : state.queryParams.entrySet()) {
            sorted.put("q:" + e.getKey().toLowerCase(Locale.US), e.getValue());
        }
        for (Map.Entry<String, SubAppState> se : state.subApps.entrySet()) {
            String sid = se.getKey();
            SubAppState sub = se.getValue();
            if (sid == null || sub == null) continue;
            for (Map.Entry<String, String> e : sub.headers.entrySet()) {
                sorted.put("s:" + sid + ":h:" + e.getKey().toLowerCase(Locale.US), e.getValue());
            }
            for (Map.Entry<String, String> e : sub.cookies.entrySet()) {
                sorted.put("s:" + sid + ":c:" + e.getKey(), e.getValue());
            }
            for (Map.Entry<String, String> e : sub.queryParams.entrySet()) {
                sorted.put("s:" + sid + ":q:" + e.getKey().toLowerCase(Locale.US), e.getValue());
            }
        }
        long h1 = 0xcbf29ce484222325L;
        long h2 = 0x84222325cbf29ce4L;
        int totalChars = 0;
        for (Map.Entry<String, String> e : sorted.entrySet()) {
            String k = e.getKey();
            String v = e.getValue();
            totalChars += k.length() + v.length() + 2;
            for (int i = 0; i < k.length(); i++) {
                h1 ^= k.charAt(i);
                h1 *= 0x100000001b3L;
                h2 = (h2 * 31L) + k.charAt(i);
            }
            h1 ^= '=';
            h1 *= 0x100000001b3L;
            for (int i = 0; i < v.length(); i++) {
                h1 ^= v.charAt(i);
                h1 *= 0x100000001b3L;
                h2 = (h2 * 31L) + v.charAt(i);
            }
            h1 ^= '\n';
            h1 *= 0x100000001b3L;
        }
        return Long.toHexString(h1) + ":" + Long.toHexString(h2) + ":" + totalChars;
    }

    private void loadExistingFromDisk() {
        if (snapshotFile == null || !snapshotFile.isFile()) {
            return;
        }
        long len = snapshotFile.length();
        if (len <= 0L || len > MAX_SNAPSHOT_FILE_BYTES) {
            return;
        }
        try {
            byte[] raw = readAllBytes(snapshotFile, MAX_SNAPSHOT_FILE_BYTES);
            JSONObject root = new JSONObject(new String(raw, StandardCharsets.UTF_8));
            long storedVerCode = root.optLong("app_version_code", 0L);
            long storedApkMtime = root.optLong("apk_mtime_ms", 0L);
            String storedVerName = root.optString("app_version_name", "");

            boolean changed = false;
            if (appVersionCode > 0L && storedVerCode > 0L && storedVerCode != appVersionCode) {
                changed = true;
            } else if (apkMtimeMs > 0L && storedApkMtime > 0L && storedApkMtime != apkMtimeMs) {
                changed = true;
            } else if (!appVersionName.isEmpty() && !storedVerName.isEmpty() && !appVersionName.equals(storedVerName)) {
                changed = true;
            }

            synchronized (lock) {
                this.updatedAtMs = root.optLong("updated_at_ms", 0L);
                this.versionChanged = changed;

                JSONObject hostsObj = root.optJSONObject("hosts");
                if (hostsObj != null) {
                    Iterator<String> it = hostsObj.keys();
                    while (it.hasNext()) {
                        String hostKey = it.next();
                        JSONObject hObj = hostsObj.optJSONObject(hostKey);
                        if (hostKey == null || hostKey.trim().isEmpty() || hObj == null) {
                            continue;
                        }
                        HostState state = parseHostStateFromJson(hObj, changed);
                        state.lastFlushedMs = state.updatedAtMs;
                        state.lastFlushedFingerprint = computeFingerprint(state);
                        hosts.put(hostKey.trim().toLowerCase(Locale.US), state);
                    }
                }

                if (changed) {
                    long now = clock.nowMs();
                    this.updatedAtMs = now;
                    this.dirty = true;
                    writeSnapshotLocked(now);
                }
            }
        } catch (Throwable ignored) {
            // Corrupt or unreadable previous snapshot is safely ignored and overwritten on next flush.
        }
    }

    private static HostState parseHostStateFromJson(JSONObject hObj, boolean forceStale) {
        HostState state = new HostState();
        state.updatedAtMs = hObj.optLong("updated_at_ms", 0L);
        state.staleFromPrevVersion = forceStale || hObj.optBoolean("stale_from_prev_version", false);
        populateAuthMapsFromJson(hObj, state.headers, state.cookies, state.queryParams);

        JSONObject subAppsObj = hObj.optJSONObject("sub_apps");
        if (subAppsObj != null) {
            Iterator<String> sit = subAppsObj.keys();
            while (sit.hasNext()) {
                String sid = sit.next();
                JSONObject sObj = subAppsObj.optJSONObject(sid);
                if (sid == null || sid.trim().isEmpty() || sObj == null) {
                    continue;
                }
                SubAppState sub = new SubAppState();
                sub.updatedAtMs = sObj.optLong("updated_at_ms", state.updatedAtMs);
                sub.staleFromPrevVersion = forceStale || sObj.optBoolean("stale_from_prev_version", false);
                populateAuthMapsFromJson(sObj, sub.headers, sub.cookies, sub.queryParams);
                if (!sub.headers.isEmpty() || !sub.cookies.isEmpty() || !sub.queryParams.isEmpty()) {
                    state.subApps.put(sid.trim(), sub);
                }
            }
        }
        return state;
    }

    private static void populateAuthMapsFromJson(
            JSONObject obj,
            Map<String, String> headersOut,
            Map<String, String> cookiesOut,
            Map<String, String> queryOut
    ) {
        JSONObject hdrs = obj.optJSONObject("headers");
        if (hdrs != null) {
            Iterator<String> hit = hdrs.keys();
            while (hit.hasNext()) {
                String hk = hit.next();
                String hv = hdrs.optString(hk, "");
                if (hk != null && !hv.isEmpty() && isAuthHeaderName(hk)) {
                    putCaseInsensitive(headersOut, hk, capValue(hv));
                }
            }
        }
        JSONObject cks = obj.optJSONObject("cookies");
        if (cks != null) {
            Iterator<String> cit = cks.keys();
            while (cit.hasNext()) {
                String ck = cit.next();
                String cv = cks.optString(ck, "");
                if (ck != null && !ck.isEmpty()) {
                    cookiesOut.put(ck, capValue(cv));
                }
            }
        }
        JSONObject qps = obj.optJSONObject("query_params");
        if (qps != null) {
            Iterator<String> qit = qps.keys();
            while (qit.hasNext()) {
                String qk = qit.next();
                String qv = qps.optString(qk, "");
                if (qk != null && !qv.isEmpty() && isAuthQueryParamName(qk)) {
                    putCaseInsensitive(queryOut, qk, capValue(qv));
                }
            }
        }
    }

    private void mergeDiskIntoMemoryLocked() {
        if (snapshotFile == null || !snapshotFile.isFile()) {
            return;
        }
        long len = snapshotFile.length();
        if (len <= 0L || len > MAX_SNAPSHOT_FILE_BYTES) {
            return;
        }
        try {
            byte[] raw = readAllBytes(snapshotFile, MAX_SNAPSHOT_FILE_BYTES);
            JSONObject root = new JSONObject(new String(raw, StandardCharsets.UTF_8));
            long storedVerCode = root.optLong("app_version_code", 0L);
            long storedApkMtime = root.optLong("apk_mtime_ms", 0L);
            String storedVerName = root.optString("app_version_name", "");
            if ((appVersionCode > 0L && storedVerCode > 0L && storedVerCode != appVersionCode)
                    || (apkMtimeMs > 0L && storedApkMtime > 0L && storedApkMtime != apkMtimeMs)
                    || (!appVersionName.isEmpty() && !storedVerName.isEmpty() && !appVersionName.equals(storedVerName))) {
                return;
            }
            JSONObject hostsObj = root.optJSONObject("hosts");
            if (hostsObj == null) {
                return;
            }
            Iterator<String> it = hostsObj.keys();
            while (it.hasNext()) {
                String rawKey = it.next();
                JSONObject hObj = hostsObj.optJSONObject(rawKey);
                if (rawKey == null || rawKey.trim().isEmpty() || hObj == null) {
                    continue;
                }
                String hostKey = rawKey.trim().toLowerCase(Locale.US);
                HostState diskState = parseHostStateFromJson(hObj, false);
                HostState memState = hosts.get(hostKey);
                if (memState == null) {
                    hosts.put(hostKey, diskState);
                    continue;
                }
                // Merge host-level auth by updated_at_ms without resurrecting stale pre-upgrade headers.
                boolean memHasHostData = !memState.headers.isEmpty() || !memState.cookies.isEmpty()
                        || !memState.queryParams.isEmpty();
                boolean diskHasHostData = !diskState.headers.isEmpty() || !diskState.cookies.isEmpty()
                        || !diskState.queryParams.isEmpty();
                if (diskHasHostData && !diskState.staleFromPrevVersion) {
                    if (!memHasHostData || memState.staleFromPrevVersion || diskState.updatedAtMs > memState.updatedAtMs) {
                        if (memState.staleFromPrevVersion) {
                            memState.headers.clear();
                            memState.cookies.clear();
                            memState.queryParams.clear();
                            memState.staleFromPrevVersion = false;
                        }
                        for (Map.Entry<String, String> e : diskState.headers.entrySet()) {
                            putCaseInsensitive(memState.headers, e.getKey(), e.getValue());
                        }
                        memState.cookies.putAll(diskState.cookies);
                        for (Map.Entry<String, String> e : diskState.queryParams.entrySet()) {
                            putCaseInsensitive(memState.queryParams, e.getKey(), e.getValue());
                        }
                        if (diskState.updatedAtMs > memState.updatedAtMs) {
                            memState.updatedAtMs = diskState.updatedAtMs;
                        }
                    }
                }
                // Merge per-sub-app states independently by updated_at_ms.
                for (Map.Entry<String, SubAppState> se : diskState.subApps.entrySet()) {
                    String sid = se.getKey();
                    SubAppState diskSub = se.getValue();
                    if (diskSub == null || diskSub.staleFromPrevVersion) {
                        continue;
                    }
                    SubAppState memSub = memState.subApps.get(sid);
                    if (memSub == null || memSub.staleFromPrevVersion || diskSub.updatedAtMs > memSub.updatedAtMs) {
                        SubAppState target = (memSub == null || memSub.staleFromPrevVersion)
                                ? new SubAppState()
                                : memSub;
                        for (Map.Entry<String, String> e : diskSub.headers.entrySet()) {
                            putCaseInsensitive(target.headers, e.getKey(), e.getValue());
                        }
                        target.cookies.putAll(diskSub.cookies);
                        for (Map.Entry<String, String> e : diskSub.queryParams.entrySet()) {
                            putCaseInsensitive(target.queryParams, e.getKey(), e.getValue());
                        }
                        target.updatedAtMs = Math.max(target.updatedAtMs, diskSub.updatedAtMs);
                        target.staleFromPrevVersion = false;
                        memState.subApps.put(sid, target);
                        if (target.updatedAtMs > memState.updatedAtMs) {
                            memState.updatedAtMs = target.updatedAtMs;
                        }
                    }
                }
            }
            long diskUpdated = root.optLong("updated_at_ms", 0L);
            if (diskUpdated > this.updatedAtMs) {
                this.updatedAtMs = diskUpdated;
            }
        } catch (Throwable ignored) {
            // Fail-open if another process wrote partial content or file disappeared.
        }
    }

    private JSONObject buildJsonLocked() {
        JSONObject root = new JSONObject();
        try {
            root.put("schema_version", SCHEMA_VERSION);
            root.put("package_name", packageName);
            root.put("app_version_name", appVersionName);
            root.put("app_version_code", appVersionCode);
            root.put("apk_mtime_ms", apkMtimeMs);
            root.put("updated_at_ms", updatedAtMs);
            JSONObject hostsObj = new JSONObject();
            for (Map.Entry<String, HostState> entry : hosts.entrySet()) {
                HostState st = entry.getValue();
                JSONObject hObj = new JSONObject();
                hObj.put("updated_at_ms", st.updatedAtMs);
                if (st.staleFromPrevVersion) {
                    hObj.put("stale_from_prev_version", true);
                }
                JSONObject hdrs = new JSONObject();
                for (Map.Entry<String, String> h : st.headers.entrySet()) {
                    hdrs.put(h.getKey(), h.getValue());
                }
                hObj.put("headers", hdrs);
                JSONObject cks = new JSONObject();
                for (Map.Entry<String, String> c : st.cookies.entrySet()) {
                    cks.put(c.getKey(), c.getValue());
                }
                hObj.put("cookies", cks);
                JSONObject qps = new JSONObject();
                for (Map.Entry<String, String> q : st.queryParams.entrySet()) {
                    qps.put(q.getKey(), q.getValue());
                }
                hObj.put("query_params", qps);
                if (!st.subApps.isEmpty()) {
                    JSONObject subAppsObj = new JSONObject();
                    for (Map.Entry<String, SubAppState> se : st.subApps.entrySet()) {
                        SubAppState sub = se.getValue();
                        if (sub == null) continue;
                        JSONObject sObj = new JSONObject();
                        sObj.put("updated_at_ms", sub.updatedAtMs);
                        if (sub.staleFromPrevVersion) {
                            sObj.put("stale_from_prev_version", true);
                        }
                        JSONObject sHdrs = new JSONObject();
                        for (Map.Entry<String, String> h : sub.headers.entrySet()) {
                            sHdrs.put(h.getKey(), h.getValue());
                        }
                        sObj.put("headers", sHdrs);
                        JSONObject sCks = new JSONObject();
                        for (Map.Entry<String, String> c : sub.cookies.entrySet()) {
                            sCks.put(c.getKey(), c.getValue());
                        }
                        sObj.put("cookies", sCks);
                        JSONObject sQps = new JSONObject();
                        for (Map.Entry<String, String> q : sub.queryParams.entrySet()) {
                            sQps.put(q.getKey(), q.getValue());
                        }
                        sObj.put("query_params", sQps);
                        subAppsObj.put(se.getKey(), sObj);
                    }
                    hObj.put("sub_apps", subAppsObj);
                }
                hostsObj.put(entry.getKey(), hObj);
            }
            root.put("hosts", hostsObj);
        } catch (Throwable ignored) {
        }
        return root;
    }

    private boolean writeSnapshotLocked(long now) {
        if (snapshotFile == null) {
            this.dirty = false;
            this.lastDiskFlushMs = now;
            return false;
        }
        try {
            return Boolean.TRUE.equals(CaptureFileLock.executeLocked(lockFile, () -> {
                File parent = snapshotFile.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                // Cross-process Reload-Merge-AtomicRename so sibling processes never clobber each other.
                mergeDiskIntoMemoryLocked();
                JSONObject doc = buildJsonLocked();
                byte[] payload = (doc.toString(2) + "\n").getBytes(StandardCharsets.UTF_8);

                File tmp = new File(parent, "." + FILENAME + ".tmp." + System.nanoTime());
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(payload);
                    fos.flush();
                }
                if (!tmp.renameTo(snapshotFile)) {
                    try (FileOutputStream fos = new FileOutputStream(snapshotFile)) {
                        fos.write(payload);
                        fos.flush();
                    }
                    tmp.delete();
                }
                for (HostState st : hosts.values()) {
                    st.lastFlushedMs = now;
                    st.lastFlushedFingerprint = computeFingerprint(st);
                }
                this.lastDiskFlushMs = now;
                this.dirty = false;
                flushCount.incrementAndGet();
                return Boolean.TRUE;
            }));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static byte[] readAllBytes(File file, int maxBytes) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(1024);
        byte[] buf = new byte[4096];
        try (FileInputStream fis = new FileInputStream(file)) {
            int n;
            while ((n = fis.read(buf)) != -1) {
                if (baos.size() + n > maxBytes) {
                    throw new IllegalStateException("snapshot-too-large");
                }
                baos.write(buf, 0, n);
            }
        }
        return baos.toByteArray();
    }
}
