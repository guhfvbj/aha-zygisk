package com.aha.zygisk;

import com.aha.zygisk.bridge.CompositeProtocolExecutor;
import com.aha.zygisk.bridge.HostBridgeServer;
import com.aha.zygisk.bridge.HostClientRegistry;
import com.aha.zygisk.bridge.HostProtocolExecutor;
import com.aha.zygisk.bridge.ProtocolRequest;
import com.aha.zygisk.bridge.ProtocolResponse;
import com.aha.zygisk.capture.AuthSnapshotVault;
import com.aha.zygisk.capture.CaptureObservationScope;
import com.aha.zygisk.capture.CapturePolicyRegistry;
import com.aha.zygisk.capture.CapturedEndpointIndex;
import com.aha.zygisk.capture.SettledEndpointRegistry;
import com.aha.zygisk.runtime.AppRuntimeContext;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class HostBridgeServerTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void bridgeServerAuthenticatesPingsExecutesInsideObservationScopeAndReloadsSettled() throws Exception {
        File capDir = tempFolder.newFolder("bridge_cap");
        File settledFile = new File(capDir, SettledEndpointRegistry.FILENAME);
        try (FileOutputStream fos = new FileOutputStream(settledFile)) {
            fos.write("GET api.example.com/v1/feed\n".getBytes(StandardCharsets.UTF_8));
        }

        SettledEndpointRegistry settled = new SettledEndpointRegistry(settledFile);
        HostClientRegistry registry = new HostClientRegistry();
        HostBridgeTest.FakeExecOkHttpClient fakeClient = new HostBridgeTest.FakeExecOkHttpClient();
        registry.register(HostClientRegistry.ClientType.OKHTTP, "api", fakeClient);

        AtomicBoolean scopeActiveDuringExecute = new AtomicBoolean(false);
        CompositeProtocolExecutor executor = new CompositeProtocolExecutor();
        // Wrap with an HTTP-group custom test executor OR observe via OkHttp + custom executor
        executor.registerExecutor(new HostProtocolExecutor() {
            @Override
            public boolean supports(HostClientRegistry.ClientType clientType) {
                return clientType == HostClientRegistry.ClientType.CUSTOM;
            }

            @Override
            public ProtocolResponse execute(ProtocolRequest request, HostClientRegistry reg, AppRuntimeContext ctx) {
                scopeActiveDuringExecute.set(CaptureObservationScope.isClientProbeActive());
                return ProtocolResponse.builder()
                        .success(true)
                        .statusCode(200)
                        .header("Set-Cookie", "SESSID=bridge-fresh-cookie; Path=/; HttpOnly")
                        .body("{\"echo\":\"" + request.url + "\"}")
                        .executedBy("scope-check-executor")
                        .build();
            }
        });

        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.example.bridge", "com.example.bridge");
        AuthSnapshotVault authVault = new AuthSnapshotVault(
                capDir, "com.example.bridge", "2.1.0", 210L, 1797200000000L);
        CapturedEndpointIndex capturedIndex = new CapturedEndpointIndex(capDir, 210L, 0L, System::currentTimeMillis);
        capturedIndex.markComplete("GET api.example.com/v1/feed", "fp1", 1797200001000L);
        capturedIndex.markComplete("GET api.example.com/v1/other", "fp2", 1797200002000L);
        capturedIndex.recordSuppressed();

        File policyFile = new File(capDir, CapturePolicyRegistry.FILENAME);
        try (FileOutputStream fos = new FileOutputStream(policyFile)) {
            fos.write("dedup_mode=once_complete\nupgrade_on_new_params=true\ninclude=api.example.com/*\n"
                    .getBytes(StandardCharsets.UTF_8));
        }
        CapturePolicyRegistry policy = new CapturePolicyRegistry(policyFile, 0L);

        HostBridgeServer server = new HostBridgeServer(
                capDir, "com.example.bridge", registry, executor, ctx, settled, authVault, capturedIndex, policy);
        assertTrue(server.start());
        try {
            File epFile = new File(capDir, HostBridgeServer.ENDPOINT_FILENAME);
            assertTrue(epFile.isFile());
            JSONObject meta = new JSONObject(readFileUtf8(epFile));
            int port = meta.getInt("port");
            String token = meta.getString("token");
            assertEquals(server.getPort(), port);
            assertEquals(32, token.length());

            // 1. Unauthorized token rejected
            JSONObject unauth = rpc(port, new JSONObject().put("token", "wrong").put("action", "ping"));
            assertFalse(unauth.getBoolean("ok"));
            assertEquals("unauthorized", unauth.getString("error"));

            // 2. Ping returns live client counts and settled rules
            JSONObject ping = rpc(port, new JSONObject().put("token", token).put("action", "ping"));
            assertTrue(ping.getBoolean("ok"));
            assertEquals("com.example.bridge", ping.getString("package"));
            assertEquals(1, ping.getJSONObject("clients").getInt("okhttp"));
            assertEquals(1, ping.getInt("settled_rules"));
            assertEquals(2, ping.getInt("captured_index_count"));
            assertEquals(2, ping.getInt("captured_index_complete"));
            assertEquals(0, ping.getInt("captured_index_partial"));
            assertEquals(1L, ping.getLong("captured_index_skipped"));
            assertEquals("once_complete", ping.getString("dedup_mode"));
            assertTrue(ping.getBoolean("upgrade_on_new_params"));
            assertEquals(1, ping.getInt("policy_include_count"));

            // 3. Execute through OkHttpProtocolExecutor
            JSONObject execReq = new JSONObject()
                    .put("token", token)
                    .put("action", "execute")
                    .put("request", new JSONObject()
                            .put("preferred_client", "OKHTTP")
                            .put("method", "POST")
                            .put("url", "https://api.example.com/v1/items")
                            .put("query_params", new JSONObject().put("page", "2"))
                            .put("headers", new JSONObject().put("X-Caller", "eta"))
                            .put("body", "{\"k\":1}"));
            JSONObject execResp = rpc(port, execReq);
            assertTrue(execResp.getBoolean("ok"));
            JSONObject protoResp = execResp.getJSONObject("response");
            assertTrue(protoResp.getBoolean("success"));
            assertEquals(200, protoResp.getInt("status_code"));
            assertEquals("okhttp-executor", protoResp.getString("executed_by"));
            assertTrue(protoResp.getString("body").contains("page=2"));

            // 4. Verify CaptureObservationScope is active during bridge execution (prevents self-capture)
            //    and that execute refreshes & flushes AuthSnapshotVault immediately!
            JSONObject scopeReq = new JSONObject()
                    .put("token", token)
                    .put("action", "execute")
                    .put("request", new JSONObject()
                            .put("preferred_client", "CUSTOM")
                            .put("headers", new JSONObject().put("X-App-Token", "bridge-signed-tok"))
                            .put("url", "https://api.example.com/v1/self"));
            JSONObject scopeResp = rpc(port, scopeReq);
            assertTrue(scopeResp.getBoolean("ok"));
            assertTrue(scopeActiveDuringExecute.get());

            File authFile = new File(capDir, AuthSnapshotVault.FILENAME);
            assertTrue(authFile.isFile());
            JSONObject authActionResp = rpc(port, new JSONObject().put("token", token).put("action", "auth_snapshot"));
            assertTrue(authActionResp.getBoolean("ok"));
            JSONObject snapHost = authActionResp.getJSONObject("snapshot")
                    .getJSONObject("hosts")
                    .getJSONObject("api.example.com");
            assertEquals("bridge-signed-tok", snapHost.getJSONObject("headers").getString("X-App-Token"));
            assertEquals("bridge-fresh-cookie", snapHost.getJSONObject("cookies").getString("SESSID"));
            assertTrue(snapHost.getJSONObject("headers").getString("Cookie").contains("SESSID=bridge-fresh-cookie"));

            // 5. Update settled_endpoints.txt and invoke reload_settled immediately
            try (FileOutputStream fos = new FileOutputStream(settledFile)) {
                fos.write("GET api.example.com/v1/feed\nPOST api.example.com/v1/items\n"
                        .getBytes(StandardCharsets.UTF_8));
            }
            JSONObject reload = rpc(port, new JSONObject().put("token", token).put("action", "reload_settled"));
            assertTrue(reload.getBoolean("ok"));
            assertEquals(2, reload.getInt("settled_rules"));

            // 6. reload_policy picks up updated capture_policy.conf immediately
            try (FileOutputStream fos = new FileOutputStream(policyFile)) {
                fos.write("dedup_mode=off\nupgrade_on_new_params=false\nexclude=log.example.com/*\n"
                        .getBytes(StandardCharsets.UTF_8));
            }
            JSONObject reloadPol = rpc(port, new JSONObject().put("token", token).put("action", "reload_policy"));
            assertTrue(reloadPol.getBoolean("ok"));
            assertEquals("off", reloadPol.getString("dedup_mode"));
            assertFalse(reloadPol.getBoolean("upgrade_on_new_params"));
            assertEquals(1, reloadPol.getInt("policy_exclude_count"));

            // 7. Targeted reset_captured_index removes only one endpoint, lock_captured_endpoint locks, full reset clears all
            assertTrue(new File(capDir, CapturedEndpointIndex.FILENAME).isFile());
            JSONObject resetOne = rpc(port, new JSONObject()
                    .put("token", token)
                    .put("action", "reset_captured_index")
                    .put("endpoint_key", "GET api.example.com/v1/feed"));
            assertTrue(resetOne.getBoolean("ok"));
            assertTrue(resetOne.getBoolean("reset"));
            assertEquals(1, resetOne.getInt("cleared"));
            assertEquals(1, resetOne.getInt("captured_index_complete"));

            JSONObject lockResp = rpc(port, new JSONObject()
                    .put("token", token)
                    .put("action", "lock_captured_endpoint")
                    .put("endpoint_key", "POST api.example.com/v1/manual"));
            assertTrue(lockResp.getBoolean("ok"));
            assertTrue(lockResp.getBoolean("locked"));
            assertEquals(2, lockResp.getInt("captured_index_complete"));

            JSONObject resetResp = rpc(port, new JSONObject().put("token", token).put("action", "reset_captured_index"));
            assertTrue(resetResp.getBoolean("ok"));
            assertTrue(resetResp.getBoolean("reset"));
            assertEquals(2, resetResp.getInt("cleared"));
            assertEquals(0, resetResp.getInt("captured_index_count"));
            assertFalse(new File(capDir, CapturedEndpointIndex.FILENAME).exists());
        } finally {
            server.stop();
        }
        assertFalse(server.isRunning());
        assertFalse(new File(capDir, HostBridgeServer.ENDPOINT_FILENAME).exists());
    }

    @Test
    public void pingExposesProbeSummariesAndRescanTriggersOnDemandScan() throws Exception {
        File capDir = tempFolder.newFolder("bridge_rescan");
        SettledEndpointRegistry settled = SettledEndpointRegistry.forCaptureDir(capDir);
        HostClientRegistry registry = new HostClientRegistry();
        CompositeProtocolExecutor executor = new CompositeProtocolExecutor();
        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.tencent.mm:appbrand0", "com.tencent.mm");

        HostBridgeServer server = new HostBridgeServer(
                capDir, "com.tencent.mm", registry, executor, ctx, settled);

        AtomicInteger scanPasses = new AtomicInteger(1);
        Map<String, String> summaries = new LinkedHashMap<>();
        summaries.put("retrofit", "skipped");
        summaries.put("okhttp", "visited=12/attached=0");
        summaries.put("ttnet", "ttnet-scan(discovered=0,attached=0)");
        summaries.put("mtop", "no-mtop-instances(discovered=0,attached=0)");
        summaries.put("jsse", "installed=true");
        summaries.put("jsbridge", "adapters=1/roots=4/visited=200/matched=0/attached=0");
        summaries.put("rpc", "skipped(env-absent)");

        server.setProbeDiagnosticsProvider(new HostBridgeServer.ProbeDiagnosticsProvider() {
            @Override
            public Map<String, String> getProbeSummaries() {
                synchronized (summaries) {
                    return new LinkedHashMap<>(summaries);
                }
            }

            @Override
            public int getScanPasses() {
                return scanPasses.get();
            }

            @Override
            public int triggerRescan() {
                scanPasses.incrementAndGet();
                server.registerSubAppId("wx8079rescan000001");
                registry.register(HostClientRegistry.ClientType.RPC_QUEUE, "wechat-netscene", new Object());
                synchronized (summaries) {
                    summaries.put("jsbridge", "adapters=1/roots=6/visited=320/matched=1/attached=1");
                    summaries.put("rpc", "adapters=1/roots=3/visited=40/matched=1/attached=1");
                }
                return 2;
            }
        });

        assertTrue(server.start());
        try {
            int port = server.getPort();
            String token = server.getAuthToken();

            // 1. Initial ping exposes probe_summaries and scan_passes
            JSONObject ping1 = rpc(port, new JSONObject().put("token", token).put("action", "ping"));
            assertTrue(ping1.getBoolean("ok"));
            assertEquals(1, ping1.getInt("scan_passes"));
            JSONObject ps1 = ping1.getJSONObject("probe_summaries");
            assertEquals("adapters=1/roots=4/visited=200/matched=0/attached=0", ps1.getString("jsbridge"));
            assertEquals("skipped(env-absent)", ps1.getString("rpc"));
            assertEquals("installed=true", ps1.getString("jsse"));

            // 2. On-demand rescan runs provider, updates summaries/sub_app_ids/clients, and returns them
            JSONObject rescan = rpc(port, new JSONObject().put("token", token).put("action", "rescan"));
            assertTrue(rescan.getBoolean("ok"));
            assertTrue(rescan.getBoolean("rescan_supported"));
            assertEquals(2, rescan.getInt("newly_attached"));
            assertEquals(2, rescan.getInt("scan_passes"));
            assertEquals("wx8079rescan000001", rescan.getJSONArray("sub_app_ids").getString(0));
            assertEquals(1, rescan.getJSONObject("clients").getInt("rpc_queue"));
            assertEquals(
                    "adapters=1/roots=6/visited=320/matched=1/attached=1",
                    rescan.getJSONObject("probe_summaries").getString("jsbridge")
            );

            // 3. Subsequent ping reflects updated scan_passes and probe_summaries
            JSONObject ping2 = rpc(port, new JSONObject().put("token", token).put("action", "ping"));
            assertTrue(ping2.getBoolean("ok"));
            assertEquals(2, ping2.getInt("scan_passes"));
            assertEquals(
                    "adapters=1/roots=3/visited=40/matched=1/attached=1",
                    ping2.getJSONObject("probe_summaries").getString("rpc")
            );
        } finally {
            server.stop();
        }
    }

    private static JSONObject rpc(int port, JSONObject req) throws Exception {
        try (Socket sock = new Socket("127.0.0.1", port)) {
            sock.setSoTimeout(5000);
            OutputStream out = sock.getOutputStream();
            out.write((req.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            BufferedReader br = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
            String line = br.readLine();
            return new JSONObject(line);
        }
    }

    private static String readFileUtf8(File f) throws Exception {
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
            return sb.toString();
        }
    }
}
