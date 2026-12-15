package com.aha.zygisk.bridge;

import android.os.Process;

import com.aha.zygisk.capture.AuthSnapshotVault;
import com.aha.zygisk.capture.CaptureObservationScope;
import com.aha.zygisk.capture.CapturePolicyRegistry;
import com.aha.zygisk.capture.CapturedEndpointIndex;
import com.aha.zygisk.capture.SettledEndpointRegistry;
import com.aha.zygisk.probe.JsseTlsNetworkProbe;
import com.aha.zygisk.probe.rpc.RpcQueueAdapter;
import com.aha.zygisk.runtime.AppRuntimeContext;
import com.aha.zygisk.runtime.RuntimeLogger;

import org.json.JSONArray;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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
    public static final String ENDPOINTS_DIRNAME = ".bridge_endpoints";
    private static final int MAX_REQUEST_BYTES = 256 * 1024;
    private static final int SOCKET_TIMEOUT_MS = 15_000;
    private static final int MAX_WORKERS = 4;
    private static final int WORKER_QUEUE_CAPACITY = 16;

    /**
     * Read-only diagnostic & on-demand rescan hook wired by {@code TrafficProbePlugin}.
     */
    public interface ProbeDiagnosticsProvider {
        Map<String, String> getProbeSummaries();

        int getScanPasses();

        int triggerRescan();
    }

    private final File endpointFile;
    private final File processEndpointFile;
    private final String packageName;
    private final String processName;
    private final boolean mainProcess;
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
    private final Set<String> activeSubAppIds = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Object metaWriteLock = new Object();

    private volatile ProbeDiagnosticsProvider diagnosticsProvider;
    private volatile ServerSocket serverSocket;
    private volatile Thread acceptThread;
    private volatile ExecutorService workerPool;
    private volatile int boundPort = 0;
    private volatile long startedAtMs = 0L;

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
        this.packageName = packageName != null ? packageName : "";
        String resolvedProc = (runtimeContext != null && !runtimeContext.getProcessName().isEmpty())
                ? runtimeContext.getProcessName()
                : this.packageName;
        this.processName = resolvedProc;
        this.mainProcess = resolvedProc.isEmpty()
                || resolvedProc.equals(this.packageName)
                || resolvedProc.indexOf(':') < 0;
        this.endpointFile = captureDir != null ? new File(captureDir, ENDPOINT_FILENAME) : null;
        this.processEndpointFile = captureDir != null
                ? new File(new File(captureDir, ENDPOINTS_DIRNAME), sanitizeProcessName(resolvedProc) + ".json")
                : null;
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

    /**
     * Converts a concrete Android process name into a safe single-segment filename stem
     * (for example {@code com.tencent.mm:appbrand1} -> {@code com.tencent.mm__appbrand1}).
     */
    public static String sanitizeProcessName(String procName) {
        if (procName == null || procName.trim().isEmpty()) {
            return "default";
        }
        String replaced = procName.trim().replace(":", "__");
        StringBuilder sb = new StringBuilder(replaced.length());
        for (int i = 0; i < replaced.length(); i++) {
            char c = replaced.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        String out = sb.toString();
        return out.isEmpty() ? "default" : out;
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
            this.startedAtMs = System.currentTimeMillis();

            this.workerPool = new ThreadPoolExecutor(
                    1,
                    MAX_WORKERS,
                    30L,
                    TimeUnit.SECONDS,
                    new LinkedBlockingQueue<>(WORKER_QUEUE_CAPACITY),
                    r -> {
                        Thread t = new Thread(r, "aha-bridge-worker");
                        t.setDaemon(true);
                        return t;
                    },
                    new ThreadPoolExecutor.AbortPolicy()
            );

            writeEndpointMetadata();

            Thread accepter = new Thread(this::acceptLoop, "aha-bridge-accept");
            accepter.setDaemon(true);
            this.acceptThread = accepter;
            accepter.start();

            RuntimeLogger.i("HostBridgeServer listening on 127.0.0.1:" + boundPort
                    + " (package=" + packageName + ", process=" + processName + ")");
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

    public File getProcessEndpointFile() {
        return processEndpointFile;
    }

    public String getProcessName() {
        return processName;
    }

    public boolean isMainProcess() {
        return mainProcess;
    }

    /**
     * Dynamically advertises a hosted sub-app ID (such as a mini-app ID) in this process's
     * endpoint metadata so out-of-process tools can route directly to this process bridge.
     */
    public void registerSubAppId(String subAppId) {
        if (subAppId == null) {
            return;
        }
        String trimmed = subAppId.trim();
        if (trimmed.isEmpty() || activeSubAppIds.size() >= 64) {
            return;
        }
        if (activeSubAppIds.add(trimmed) && running.get() && boundPort > 0) {
            writeEndpointMetadata();
        }
    }

    public List<String> getActiveSubAppIds() {
        List<String> list = new ArrayList<>(activeSubAppIds);
        Collections.sort(list);
        return Collections.unmodifiableList(list);
    }

    public void setProbeDiagnosticsProvider(ProbeDiagnosticsProvider provider) {
        this.diagnosticsProvider = provider;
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
            case "rescan":
                return handleRescan();
            case "logs":
                return handleLogs(req.optInt("limit", 80));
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
            case "rpc_catalog":
                return handleRpcCatalog(req.optBoolean("read_only_only", false));
            case "rpc_schema":
                return handleRpcSchema(req.optString("uri", ""), req.optInt("scene_type", 0));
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
            out.put("process", processName);
            out.put("pid", resolvePid());
            out.put("port", boundPort);
            out.put("sub_app_ids", new JSONArray(getActiveSubAppIds()));
            out.put("clients", buildClientsJson());
            out.put("probe_summaries", buildProbeSummariesJson());
            out.put("scan_passes", resolveScanPasses());
            out.put("settled_rules", settledRegistry != null ? settledRegistry.getRuleCount() : 0);
            out.put("settled_skipped", settledRegistry != null ? settledRegistry.getSuppressedCount() : 0L);
            out.put("captured_index_count", capturedIndex != null ? capturedIndex.getCompleteCount() : 0);
            out.put("captured_index_complete", capturedIndex != null ? capturedIndex.getCompleteCount() : 0);
            out.put("captured_index_partial", capturedIndex != null ? capturedIndex.getPartialCount() : 0);
            out.put("captured_index_skipped", capturedIndex != null ? capturedIndex.getSuppressedCount() : 0L);
            out.put("capture_mode", settledRegistry != null ? settledRegistry.getExternalModeName() : "full");
            out.put("dedup_mode", policyRegistry != null ? policyRegistry.getDedupModeName() : "once_complete");
            out.put("upgrade_on_new_params", policyRegistry == null || policyRegistry.isUpgradeOnNewParams());
            out.put("allow_protobuf", policyRegistry != null && policyRegistry.isAllowProtobuf());
            out.put("policy_include_count", policyRegistry != null ? policyRegistry.getIncludeRuleCount() : 0);
            out.put("policy_exclude_count", policyRegistry != null ? policyRegistry.getExcludeRuleCount() : 0);
            out.put("policy_allow_binary_count", policyRegistry != null ? policyRegistry.getAllowBinaryRuleCount() : 0);
            out.put("policy_skipped", policyRegistry != null ? policyRegistry.getSuppressedCount() : 0L);
            out.put("auth_hosts", authVault != null ? authVault.getHostCount() : 0);
            out.put("rpc_blueprints", countRpcBlueprints());
            JsseTlsNetworkProbe jsse = JsseTlsNetworkProbe.getInstance();
            out.put("jsse_passthrough", jsse.shouldBypassNewSocket());
            out.put("jsse_early_body_skips", jsse.getTotalEarlyBodySkips());
        } catch (Throwable ignored) {
        }
        return out;
    }

    private JSONObject handleRescan() {
        ProbeDiagnosticsProvider provider = this.diagnosticsProvider;
        int newlyAttached = 0;
        String rescanError = "";
        if (provider != null) {
            try {
                newlyAttached = provider.triggerRescan();
            } catch (Throwable t) {
                rescanError = t.getClass().getSimpleName() + ": " + t.getMessage();
            }
        }
        JSONObject out = new JSONObject();
        try {
            out.put("ok", rescanError.isEmpty());
            if (!rescanError.isEmpty()) {
                out.put("error", rescanError);
            }
            out.put("package", packageName);
            out.put("process", processName);
            out.put("pid", resolvePid());
            out.put("rescan_supported", provider != null);
            out.put("newly_attached", newlyAttached);
            out.put("scan_passes", resolveScanPasses());
            out.put("sub_app_ids", new JSONArray(getActiveSubAppIds()));
            out.put("clients", buildClientsJson());
            out.put("probe_summaries", buildProbeSummariesJson());
        } catch (Throwable ignored) {
        }
        return out;
    }

    private JSONObject handleLogs(int limit) {
        int capped = Math.max(1, Math.min(limit <= 0 ? 80 : limit, 512));
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("package", packageName);
            out.put("process", processName);
            out.put("pid", resolvePid());
            out.put("lines", new JSONArray(RuntimeLogger.snapshotTail(capped)));
        } catch (Throwable ignored) {
        }
        return out;
    }

    private JSONObject buildClientsJson() {
        JSONObject clients = new JSONObject();
        try {
            if (registry != null) {
                clients.put("okhttp", registry.countAlive(HostClientRegistry.ClientType.OKHTTP));
                clients.put("retrofit", registry.countAlive(HostClientRegistry.ClientType.RETROFIT));
                clients.put("mtop", registry.countAlive(HostClientRegistry.ClientType.MTOP));
                clients.put("ttnet", registry.countAlive(HostClientRegistry.ClientType.TTNET));
                clients.put("rpc_queue", registry.countAlive(HostClientRegistry.ClientType.RPC_QUEUE));
            }
        } catch (Throwable ignored) {
        }
        return clients;
    }

    private JSONObject buildProbeSummariesJson() {
        JSONObject obj = new JSONObject();
        ProbeDiagnosticsProvider provider = this.diagnosticsProvider;
        if (provider == null) {
            return obj;
        }
        try {
            Map<String, String> summaries = provider.getProbeSummaries();
            if (summaries != null) {
                for (Map.Entry<String, String> e : summaries.entrySet()) {
                    if (e.getKey() != null && !e.getKey().isEmpty()) {
                        obj.put(e.getKey(), e.getValue() != null ? e.getValue() : "");
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return obj;
    }

    private int resolveScanPasses() {
        ProbeDiagnosticsProvider provider = this.diagnosticsProvider;
        if (provider == null) {
            return 0;
        }
        try {
            return Math.max(0, provider.getScanPasses());
        } catch (Throwable ignored) {
            return 0;
        }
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

    private int countRpcBlueprints() {
        if (executor == null || executor.getRpcExecutor() == null) {
            return 0;
        }
        int total = 0;
        for (RpcQueueAdapter adapter : executor.getRpcExecutor().getAdapters()) {
            try {
                total += Math.max(0, adapter.getBlueprintCount());
            } catch (Throwable ignored) {
            }
        }
        return total;
    }

    private JSONObject handleRpcCatalog(boolean readOnlyOnly) {
        JSONObject out = new JSONObject();
        JSONArray blueprints = new JSONArray();
        int readOnlyCount = 0;
        try {
            if (executor != null && executor.getRpcExecutor() != null) {
                for (RpcQueueAdapter adapter : executor.getRpcExecutor().getAdapters()) {
                    JSONArray part = adapter.exportRpcCatalog();
                    if (part == null) continue;
                    for (int i = 0; i < part.length(); i++) {
                        JSONObject item = part.optJSONObject(i);
                        if (item == null) continue;
                        boolean unsafe = item.optBoolean("unsafe", false);
                        if (!unsafe) {
                            readOnlyCount++;
                        }
                        if (readOnlyOnly && unsafe) {
                            continue;
                        }
                        blueprints.put(item);
                    }
                }
            }
            out.put("ok", true);
            out.put("package", packageName);
            out.put("process", processName);
            out.put("pid", resolvePid());
            out.put("count", blueprints.length());
            out.put("read_only_count", readOnlyCount);
            out.put("blueprints", blueprints);
        } catch (Throwable t) {
            return errorJson("rpc-catalog-error:" + t.getClass().getSimpleName());
        }
        return out;
    }

    private JSONObject handleRpcSchema(String uri, int sceneType) {
        String trimmedUri = uri != null ? uri.trim() : "";
        if (trimmedUri.isEmpty() && sceneType <= 0) {
            return errorJson("missing-uri-or-scene-type");
        }
        if (executor == null || executor.getRpcExecutor() == null) {
            return errorJson("rpc-executor-unavailable");
        }
        for (RpcQueueAdapter adapter : executor.getRpcExecutor().getAdapters()) {
            try {
                JSONObject schema = adapter.describeRpcSchema(trimmedUri, sceneType);
                if (schema == null) {
                    continue;
                }
                if (schema.optBoolean("blocked", false)) {
                    return errorJson(schema.optString("error", "blocked-unsafe-rpc:" + trimmedUri));
                }
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("package", packageName);
                out.put("process", processName);
                out.put("pid", resolvePid());
                out.put("schema", schema);
                return out;
            } catch (Throwable ignored) {
            }
        }
        return errorJson("rpc-blueprint-not-found:" + (!trimmedUri.isEmpty() ? trimmedUri : ("type=" + sceneType)));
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
            out.put("allow_protobuf", policyRegistry != null && policyRegistry.isAllowProtobuf());
            out.put("policy_include_count", policyRegistry != null ? policyRegistry.getIncludeRuleCount() : 0);
            out.put("policy_exclude_count", policyRegistry != null ? policyRegistry.getExcludeRuleCount() : 0);
            out.put("policy_allow_binary_count", policyRegistry != null ? policyRegistry.getAllowBinaryRuleCount() : 0);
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
            out.put("allow_protobuf", policyRegistry != null && policyRegistry.isAllowProtobuf());
            out.put("policy_include_count", policyRegistry != null ? policyRegistry.getIncludeRuleCount() : 0);
            out.put("policy_exclude_count", policyRegistry != null ? policyRegistry.getExcludeRuleCount() : 0);
            out.put("policy_allow_binary_count", policyRegistry != null ? policyRegistry.getAllowBinaryRuleCount() : 0);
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
        b.allowUnsafeRpc(json.optBoolean("allow_unsafe_rpc", false));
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
        if (processEndpointFile == null && endpointFile == null) {
            return;
        }
        synchronized (metaWriteLock) {
            try {
                JSONObject meta = new JSONObject();
                meta.put("port", boundPort);
                meta.put("token", authToken);
                meta.put("pid", resolvePid());
                meta.put("package", packageName);
                meta.put("process", processName);
                meta.put("sub_app_ids", new JSONArray(getActiveSubAppIds()));
                meta.put("started_at_ms", startedAtMs > 0L ? startedAtMs : System.currentTimeMillis());
                byte[] payload = (meta.toString() + "\n").getBytes(StandardCharsets.UTF_8);

                if (processEndpointFile != null) {
                    writeAtomically(processEndpointFile, payload);
                }
                // Preserve legacy .bridge_endpoint exclusively for the main process so child
                // processes never overwrite or delete the main process endpoint file.
                if (mainProcess && endpointFile != null) {
                    writeAtomically(endpointFile, payload);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void writeAtomically(File target, byte[] payload) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        File tmp = new File(parent, "." + target.getName() + ".tmp." + System.nanoTime());
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(payload);
            fos.flush();
        }
        if (!tmp.renameTo(target)) {
            try (FileOutputStream fos = new FileOutputStream(target)) {
                fos.write(payload);
                fos.flush();
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private void deleteEndpointFile() {
        synchronized (metaWriteLock) {
            if (processEndpointFile != null) {
                try {
                    if (processEndpointFile.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        processEndpointFile.delete();
                    }
                } catch (Throwable ignored) {
                }
            }
            if (mainProcess && endpointFile != null) {
                try {
                    if (endpointFile.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        endpointFile.delete();
                    }
                } catch (Throwable ignored) {
                }
            }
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
