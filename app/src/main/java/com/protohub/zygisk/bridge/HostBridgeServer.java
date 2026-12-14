package com.protohub.zygisk.bridge;

import android.os.Process;

import com.protohub.zygisk.capture.AuthSnapshotVault;
import com.protohub.zygisk.capture.CaptureObservationScope;
import com.protohub.zygisk.capture.CapturePolicyRegistry;
import com.protohub.zygisk.capture.CapturedEndpointIndex;
import com.protohub.zygisk.capture.SettledEndpointRegistry;
import com.protohub.zygisk.probe.JsseTlsNetworkProbe;
import com.protohub.zygisk.runtime.AppRuntimeContext;
import com.protohub.zygisk.runtime.RuntimeLogger;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight, strictly fail-open in-host loopback JSON-RPC bridge server.
 *
 * <p>Binds an ephemeral port on {@code 127.0.0.1}, writes connection metadata (port + random
 * 32-hex auth token + pid) to {@code <captureDir>/.bridge_endpoint}, and allows out-of-process
 * CLI / MCP tools to ping live bridge state, reload {@code settled_endpoints.txt}, or execute
 * {@link ProtocolRequest} calls directly through the host's live {@link CompositeProtocolExecutor}
 * (inside {@link CaptureObservationScope} so bridge calls are never re-captured).
 */
public final class HostBridgeServer {

    public static final String ENDPOINT_FILENAME = ".bridge_endpoint";
    private static final int MAX_REQUEST_BYTES = 256 * 1024;
    private static final int SOCKET_TIMEOUT_MS = 15_000;
    private static final int MAX_WORKERS = 4;
    private static final int WORKER_QUEUE_CAPACITY = 16;

    private final File endpointFile;
    private final String packageName;
    private final HostClientRegistry registry;
    private final CompositeProtocolExecutor executor;
    private final AppRuntimeContext runtimeContext;
    private final SettledEndpointRegistry settledRegistry;
    private final AuthSnapshotVault authVault;
    private final CapturedEndpointIndex capturedIndex;
    private final CapturePolicyRegistry policyRegistry;

    private final String authToken;
    private final byte[] authTokenBytes;
    private final AtomicBoolean running = new AtomicBoolean(false);

    private volatile ServerSocket serverSocket;
    private volatile Thread acceptThread;
    private volatile ExecutorService workerPool;
    private volatile int boundPort = 0;

    public HostBridgeServer(
            File captureDir,
            String packageName,
            HostClientRegistry registry,
            CompositeProtocolExecutor executor,
            AppRuntimeContext runtimeContext,
            SettledEndpointRegistry settledRegistry
    ) {
        this(captureDir, packageName, registry, executor, runtimeContext, settledRegistry, null);
    }

    public HostBridgeServer(
            File captureDir,
            String packageName,
            HostClientRegistry registry,
            CompositeProtocolExecutor executor,
            AppRuntimeContext runtimeContext,
            SettledEndpointRegistry settledRegistry,
            AuthSnapshotVault authVault
    ) {
        this(captureDir, packageName, registry, executor, runtimeContext, settledRegistry, authVault, null);
    }

    public HostBridgeServer(
            File captureDir,
            String packageName,
            HostClientRegistry registry,
            CompositeProtocolExecutor executor,
            AppRuntimeContext runtimeContext,
            SettledEndpointRegistry settledRegistry,
            AuthSnapshotVault authVault,
            CapturedEndpointIndex capturedIndex
    ) {
        this(captureDir, packageName, registry, executor, runtimeContext, settledRegistry, authVault, capturedIndex, null);
    }

    public HostBridgeServer(
            File captureDir,
            String packageName,
            HostClientRegistry registry,
            CompositeProtocolExecutor executor,
            AppRuntimeContext runtimeContext,
            SettledEndpointRegistry settledRegistry,
            AuthSnapshotVault authVault,
            CapturedEndpointIndex capturedIndex,
            CapturePolicyRegistry policyRegistry
    ) {
        this.endpointFile = captureDir != null ? new File(captureDir, ENDPOINT_FILENAME) : null;
        this.packageName = packageName != null ? packageName : "";
        this.registry = registry;
        this.executor = executor;
        this.runtimeContext = runtimeContext;
        this.settledRegistry = settledRegistry;
        this.authVault = authVault;
        this.capturedIndex = capturedIndex;
        this.policyRegistry = policyRegistry;
        this.authToken = generateRandomHexToken();
        this.authTokenBytes = this.authToken.getBytes(StandardCharsets.UTF_8);
    }

    public boolean start() {
        if (!running.compareAndSet(false, true)) {
            return true;
        }
        try {
            InetAddress loopback = InetAddress.getByName("127.0.0.1");
            ServerSocket ss = new ServerSocket(0, 8, loopback);
            this.serverSocket = ss;
            this.boundPort = ss.getLocalPort();

            this.workerPool = new ThreadPoolExecutor(
                    1,
                    MAX_WORKERS,
                    30L,
                    TimeUnit.SECONDS,
                    new LinkedBlockingQueue<>(WORKER_QUEUE_CAPACITY),
                    r -> {
                        Thread t = new Thread(r, "protohub-bridge-worker");
                        t.setDaemon(true);
                        return t;
                    },
                    new ThreadPoolExecutor.AbortPolicy()
            );

            writeEndpointMetadata();

            Thread accepter = new Thread(this::acceptLoop, "protohub-bridge-accept");
            accepter.setDaemon(true);
            this.acceptThread = accepter;
            accepter.start();

            RuntimeLogger.i("HostBridgeServer listening on 127.0.0.1:" + boundPort
                    + " (package=" + packageName + ")");
            return true;
        } catch (Throwable t) {
            running.set(false);
            closeQuietly();
            RuntimeLogger.w("HostBridgeServer start skipped: " + t.getClass().getSimpleName());
            return false;
        }
    }

    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        closeQuietly();
        deleteEndpointFile();
    }

    public boolean isRunning() {
        return running.get() && boundPort > 0;
    }

    public int getPort() {
        return boundPort;
    }

    public String getAuthToken() {
        return authToken;
    }

    public File getEndpointFile() {
        return endpointFile;
    }

    private void acceptLoop() {
        while (running.get()) {
            ServerSocket ss = this.serverSocket;
            if (ss == null || ss.isClosed()) {
                break;
            }
            try {
                Socket client = ss.accept();
                ExecutorService pool = this.workerPool;
                if (pool == null || pool.isShutdown()) {
                    closeSocket(client);
                    break;
                }
                try {
                    pool.execute(() -> handleClient(client));
                } catch (Throwable rejected) {
                    writeJsonLineQuietly(client, errorJson("bridge-busy"));
                    closeSocket(client);
                }
            } catch (IOException ignored) {
                if (!running.get()) {
                    break;
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void handleClient(Socket socket) {
        try {
            socket.setSoTimeout(SOCKET_TIMEOUT_MS);
            String line = readBoundedLine(socket.getInputStream(), MAX_REQUEST_BYTES);
            if (line == null || line.isEmpty()) {
                writeJsonLineQuietly(socket, errorJson("empty-request"));
                return;
            }
            JSONObject resp = processRequestJson(line);
            writeJsonLineQuietly(socket, resp);
        } catch (Throwable t) {
            writeJsonLineQuietly(socket, errorJson(t.getClass().getSimpleName() + ": " + t.getMessage()));
        } finally {
            closeSocket(socket);
        }
    }

    private JSONObject processRequestJson(String rawLine) {
        JSONObject req;
        try {
            req = new JSONObject(rawLine);
        } catch (Throwable t) {
            return errorJson("invalid-json");
        }

        String providedToken = req.optString("token", "");
        if (!isTokenValid(providedToken)) {
            return errorJson("unauthorized");
        }

        String action = req.optString("action", "").trim().toLowerCase(Locale.US);
        switch (action) {
            case "ping":
                return handlePing();
            case "reload_settled":
                return handleReloadSettled();
            case "reload_policy":
                return handleReloadPolicy();
            case "reset_captured_index":
                return handleResetCapturedIndex(req.optString("endpoint_key", ""));
            case "lock_captured_endpoint":
                return handleLockCapturedEndpoint(req.optString("endpoint_key", ""));
            case "auth_snapshot":
                return handleAuthSnapshot();
            case "execute":
                return handleExecute(req.optJSONObject("request"));
            default:
                return errorJson("unsupported-action:" + action);
        }
    }

    private JSONObject handlePing() {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("package", packageName);
            out.put("pid", resolvePid());
            out.put("port", boundPort);
            JSONObject clients = new JSONObject();
            if (registry != null) {
                clients.put("okhttp", registry.countAlive(HostClientRegistry.ClientType.OKHTTP));
                clients.put("retrofit", registry.countAlive(HostClientRegistry.ClientType.RETROFIT));
                clients.put("mtop", registry.countAlive(HostClientRegistry.ClientType.MTOP));
                clients.put("ttnet", registry.countAlive(HostClientRegistry.ClientType.TTNET));
            }
            out.put("clients", clients);
            out.put("settled_rules", settledRegistry != null ? settledRegistry.getRuleCount() : 0);
            out.put("settled_skipped", settledRegistry != null ? settledRegistry.getSuppressedCount() : 0L);
            out.put("captured_index_count", capturedIndex != null ? capturedIndex.getCompleteCount() : 0);
            out.put("captured_index_complete", capturedIndex != null ? capturedIndex.getCompleteCount() : 0);
            out.put("captured_index_partial", capturedIndex != null ? capturedIndex.getPartialCount() : 0);
            out.put("captured_index_skipped", capturedIndex != null ? capturedIndex.getSuppressedCount() : 0L);
            out.put("capture_mode", settledRegistry != null ? settledRegistry.getExternalModeName() : "full");
            out.put("dedup_mode", policyRegistry != null ? policyRegistry.getDedupModeName() : "once_complete");
            out.put("upgrade_on_new_params", policyRegistry == null || policyRegistry.isUpgradeOnNewParams());
            out.put("policy_include_count", policyRegistry != null ? policyRegistry.getIncludeRuleCount() : 0);
            out.put("policy_exclude_count", policyRegistry != null ? policyRegistry.getExcludeRuleCount() : 0);
            out.put("policy_skipped", policyRegistry != null ? policyRegistry.getSuppressedCount() : 0L);
            out.put("auth_hosts", authVault != null ? authVault.getHostCount() : 0);
            JsseTlsNetworkProbe jsse = JsseTlsNetworkProbe.getInstance();
            out.put("jsse_passthrough", jsse.shouldBypassNewSocket());
            out.put("jsse_early_body_skips", jsse.getTotalEarlyBodySkips());
        } catch (Throwable ignored) {
        }
        return out;
    }

    private JSONObject handleAuthSnapshot() {
        if (authVault == null) {
            return errorJson("auth-vault-unavailable");
        }
        authVault.flushNow();
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("snapshot", authVault.toSnapshotJson());
        } catch (Throwable ignored) {
        }
        return out;
    }

    private JSONObject handleReloadSettled() {
        int rules = settledRegistry != null ? settledRegistry.forceReload() : 0;
        if (policyRegistry != null) {
            policyRegistry.forceReload();
        }
        if (capturedIndex != null) {
            capturedIndex.reloadFromDisk();
        }
        JsseTlsNetworkProbe jsse = JsseTlsNetworkProbe.getInstance();
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("settled_rules", rules);
            out.put("capture_mode", settledRegistry != null ? settledRegistry.getExternalModeName() : "full");
            out.put("dedup_mode", policyRegistry != null ? policyRegistry.getDedupModeName() : "once_complete");
            out.put("upgrade_on_new_params", policyRegistry == null || policyRegistry.isUpgradeOnNewParams());
            out.put("policy_include_count", policyRegistry != null ? policyRegistry.getIncludeRuleCount() : 0);
            out.put("policy_exclude_count", policyRegistry != null ? policyRegistry.getExcludeRuleCount() : 0);
            out.put("captured_index_complete", capturedIndex != null ? capturedIndex.getCompleteCount() : 0);
            out.put("captured_index_partial", capturedIndex != null ? capturedIndex.getPartialCount() : 0);
            out.put("jsse_passthrough", jsse.shouldBypassNewSocket());
            out.put("jsse_early_body_skips", jsse.getTotalEarlyBodySkips());
        } catch (Throwable ignored) {
        }
        return out;
    }

    private JSONObject handleReloadPolicy() {
        if (policyRegistry != null) {
            policyRegistry.forceReload();
        }
        int rules = settledRegistry != null ? settledRegistry.forceReload() : 0;
        if (capturedIndex != null) {
            capturedIndex.reloadFromDisk();
        }
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("settled_rules", rules);
            out.put("capture_mode", settledRegistry != null ? settledRegistry.getExternalModeName() : "full");
            out.put("dedup_mode", policyRegistry != null ? policyRegistry.getDedupModeName() : "once_complete");
            out.put("upgrade_on_new_params", policyRegistry == null || policyRegistry.isUpgradeOnNewParams());
            out.put("policy_include_count", policyRegistry != null ? policyRegistry.getIncludeRuleCount() : 0);
            out.put("policy_exclude_count", policyRegistry != null ? policyRegistry.getExcludeRuleCount() : 0);
            out.put("captured_index_complete", capturedIndex != null ? capturedIndex.getCompleteCount() : 0);
            out.put("captured_index_partial", capturedIndex != null ? capturedIndex.getPartialCount() : 0);
        } catch (Throwable ignored) {
        }
        return out;
    }

    private JSONObject handleResetCapturedIndex(String endpointKey) {
        JSONObject out = new JSONObject();
        String trimmedKey = endpointKey != null ? endpointKey.trim() : "";
        int cleared = 0;
        boolean resetDone = false;
        if (capturedIndex != null) {
            if (!trimmedKey.isEmpty()) {
                resetDone = capturedIndex.resetEndpoint(trimmedKey);
                cleared = resetDone ? 1 : 0;
            } else {
                cleared = capturedIndex.reset();
                resetDone = true;
            }
        }
        try {
            out.put("ok", true);
            out.put("reset", resetDone);
            out.put("endpoint_key", trimmedKey);
            out.put("cleared", cleared);
            out.put("captured_index_count", capturedIndex != null ? capturedIndex.getCompleteCount() : 0);
            out.put("captured_index_complete", capturedIndex != null ? capturedIndex.getCompleteCount() : 0);
            out.put("captured_index_partial", capturedIndex != null ? capturedIndex.getPartialCount() : 0);
        } catch (Throwable ignored) {
        }
        return out;
    }

    private JSONObject handleLockCapturedEndpoint(String endpointKey) {
        String trimmedKey = endpointKey != null ? endpointKey.trim() : "";
        if (trimmedKey.isEmpty()) {
            return errorJson("missing-endpoint-key");
        }
        boolean locked = capturedIndex != null && capturedIndex.lockEndpoint(trimmedKey);
        JSONObject out = new JSONObject();
        try {
            out.put("ok", locked);
            if (!locked) {
                out.put("error", capturedIndex == null ? "captured-index-unavailable" : "invalid-endpoint-key");
            }
            out.put("endpoint_key", trimmedKey);
            out.put("locked", locked);
            out.put("captured_index_complete", capturedIndex != null ? capturedIndex.getCompleteCount() : 0);
            out.put("captured_index_partial", capturedIndex != null ? capturedIndex.getPartialCount() : 0);
        } catch (Throwable ignored) {
        }
        return out;
    }

    private JSONObject handleExecute(JSONObject reqJson) {
        if (reqJson == null) {
            return errorJson("missing-request-object");
        }
        if (executor == null || registry == null) {
            return errorJson("bridge-executor-unavailable");
        }

        ProtocolRequest protoReq = buildProtocolRequest(reqJson);
        ProtocolResponse protoResp;
        long beforeObs = authVault != null ? authVault.getObserveCount() : 0L;
        CaptureObservationScope.enter();
        try {
            protoResp = executor.execute(protoReq, registry, runtimeContext);
        } catch (Throwable t) {
            protoResp = ProtocolResponse.failure("host-bridge", t.getClass().getSimpleName() + ": " + t.getMessage(), 0L);
        } finally {
            CaptureObservationScope.exit();
        }

        if (authVault != null) {
            try {
                boolean interceptorObserved = authVault.getObserveCount() > beforeObs;
                authVault.observe(
                        protoReq.url,
                        interceptorObserved ? null : protoReq.headers,
                        protoResp.headers
                );
                authVault.flushNow();
            } catch (Throwable ignored) {
            }
        }

        JSONObject respObj = new JSONObject();
        JSONObject out = new JSONObject();
        try {
            respObj.put("success", protoResp.success);
            respObj.put("status_code", protoResp.statusCode);
            respObj.put("ret_code", protoResp.retCode);
            respObj.put("ret_message", protoResp.retMessage);
            JSONObject hdrs = new JSONObject();
            for (Map.Entry<String, String> e : protoResp.headers.entrySet()) {
                hdrs.put(e.getKey(), e.getValue());
            }
            respObj.put("headers", hdrs);
            respObj.put("body", protoResp.body);
            respObj.put("duration_ms", protoResp.durationMs);
            respObj.put("error", protoResp.error);
            respObj.put("executed_by", protoResp.executedBy);

            out.put("ok", true);
            out.put("response", respObj);
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static ProtocolRequest buildProtocolRequest(JSONObject json) {
        ProtocolRequest.Builder b = ProtocolRequest.builder();
        String pref = json.optString("preferred_client", "OKHTTP").trim().toUpperCase(Locale.US);
        try {
            b.preferredClient(HostClientRegistry.ClientType.valueOf(pref));
        } catch (IllegalArgumentException ignored) {
            b.preferredClient(HostClientRegistry.ClientType.OKHTTP);
        }
        b.clientTag(json.optString("client_tag", ""));
        b.method(json.optString("method", "GET"));
        b.url(json.optString("url", ""));
        b.apiName(json.optString("api_name", ""));
        b.apiVersion(json.optString("api_version", "1.0"));
        b.contentType(json.optString("content_type", "application/json; charset=utf-8"));
        b.body(json.optString("body", ""));
        b.needEcode(json.optBoolean("need_ecode", false));
        b.needSession(json.optBoolean("need_session", false));
        int timeoutMs = json.optInt("timeout_ms", 15000);
        if (timeoutMs > 0) {
            b.timeoutMs(timeoutMs);
        }

        JSONObject headers = json.optJSONObject("headers");
        if (headers != null) {
            Iterator<String> it = headers.keys();
            while (it.hasNext()) {
                String k = it.next();
                Object v = headers.opt(k);
                if (k != null && v != null) {
                    b.header(k, String.valueOf(v));
                }
            }
        }
        JSONObject queryParams = json.optJSONObject("query_params");
        if (queryParams != null) {
            Iterator<String> it = queryParams.keys();
            while (it.hasNext()) {
                String k = it.next();
                Object v = queryParams.opt(k);
                if (k != null && v != null) {
                    b.queryParam(k, String.valueOf(v));
                }
            }
        }
        return b.build();
    }

    private boolean isTokenValid(String provided) {
        if (provided == null || provided.isEmpty()) {
            return false;
        }
        byte[] given = provided.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(authTokenBytes, given);
    }

    private void writeEndpointMetadata() {
        if (endpointFile == null) {
            return;
        }
        try {
            File parent = endpointFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            JSONObject meta = new JSONObject();
            meta.put("port", boundPort);
            meta.put("token", authToken);
            meta.put("pid", resolvePid());
            meta.put("package", packageName);
            meta.put("started_at_ms", System.currentTimeMillis());
            byte[] payload = (meta.toString() + "\n").getBytes(StandardCharsets.UTF_8);

            File tmp = new File(parent, ENDPOINT_FILENAME + ".tmp." + System.nanoTime());
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(payload);
                fos.flush();
            }
            if (!tmp.renameTo(endpointFile)) {
                try (FileOutputStream fos = new FileOutputStream(endpointFile)) {
                    fos.write(payload);
                    fos.flush();
                }
                tmp.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    private void deleteEndpointFile() {
        if (endpointFile == null) return;
        try {
            if (endpointFile.exists()) {
                endpointFile.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    private void closeQuietly() {
        ServerSocket ss = this.serverSocket;
        this.serverSocket = null;
        if (ss != null) {
            try {
                ss.close();
            } catch (Throwable ignored) {
            }
        }
        Thread t = this.acceptThread;
        this.acceptThread = null;
        if (t != null) {
            t.interrupt();
        }
        ExecutorService pool = this.workerPool;
        this.workerPool = null;
        if (pool != null) {
            pool.shutdownNow();
        }
        this.boundPort = 0;
    }

    private static int resolvePid() {
        try {
            int pid = Process.myPid();
            if (pid > 0) return pid;
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static String generateRandomHexToken() {
        byte[] raw = new byte[16];
        new SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : raw) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static String readBoundedLine(InputStream in, int maxBytes) throws IOException {
        BufferedInputStream bis = new BufferedInputStream(in, 2048);
        ByteArrayOutputStream baos = new ByteArrayOutputStream(256);
        int b;
        while ((b = bis.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b == '\r') {
                continue;
            }
            if (baos.size() >= maxBytes) {
                throw new IOException("request-too-large");
            }
            baos.write(b);
        }
        return new String(baos.toByteArray(), StandardCharsets.UTF_8).trim();
    }

    private static void writeJsonLineQuietly(Socket socket, JSONObject obj) {
        try {
            OutputStream out = socket.getOutputStream();
            out.write((obj.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Throwable ignored) {
        }
    }

    private static void closeSocket(Socket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (Throwable ignored) {
        }
    }

    private static JSONObject errorJson(String err) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("ok", false);
            obj.put("error", err != null ? err : "unknown-error");
        } catch (Throwable ignored) {
        }
        return obj;
    }
}
