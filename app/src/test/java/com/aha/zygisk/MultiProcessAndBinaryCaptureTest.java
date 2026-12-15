package com.aha.zygisk;

import com.aha.zygisk.bridge.CompositeProtocolExecutor;
import com.aha.zygisk.bridge.HostBridgeServer;
import com.aha.zygisk.bridge.HostClientRegistry;
import com.aha.zygisk.capture.AuthSnapshotVault;
import com.aha.zygisk.capture.CaptureFileLock;
import com.aha.zygisk.capture.CapturePipeline;
import com.aha.zygisk.capture.CapturePolicyRegistry;
import com.aha.zygisk.capture.CaptureRecord;
import com.aha.zygisk.capture.CaptureRecordProcessor;
import com.aha.zygisk.capture.CapturedEndpointIndex;
import com.aha.zygisk.capture.EndpointNormalizer;
import com.aha.zygisk.capture.PreciseRedundancySampler;
import com.aha.zygisk.capture.RotatingNdjsonWriter;
import com.aha.zygisk.capture.SettledEndpointRegistry;
import com.aha.zygisk.capture.TrafficNoiseFilter;
import com.aha.zygisk.runtime.AppRuntimeContext;

import org.json.JSONArray;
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
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class MultiProcessAndBinaryCaptureTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void rotatingWriterTagsChildProcessShardsAndSerializesSubAppFields() throws Exception {
        File capDir = tempFolder.newFolder("mp_shards");

        assertEquals("", RotatingNdjsonWriter.extractProcessTag("com.tencent.mm"));
        assertEquals("appbrand1", RotatingNdjsonWriter.extractProcessTag("com.tencent.mm:appbrand1"));
        assertEquals("tools_mp", RotatingNdjsonWriter.extractProcessTag("com.tencent.mm:tools/mp"));

        RotatingNdjsonWriter mainWriter = new RotatingNdjsonWriter(
                capDir, 32, 64 * 1024L, 512 * 1024L, 8,
                RotatingNdjsonWriter.extractProcessTag("com.tencent.mm"));
        RotatingNdjsonWriter childWriter = new RotatingNdjsonWriter(
                capDir, 32, 64 * 1024L, 512 * 1024L, 8,
                RotatingNdjsonWriter.extractProcessTag("com.tencent.mm:appbrand1"));

        try {
            mainWriter.offer(CaptureRecord.builder()
                    .processName("com.tencent.mm")
                    .packageName("com.tencent.mm")
                    .method("GET")
                    .url("https://api.main.test/v1/info")
                    .statusCode(200)
                    .responseBody("{\"ok\":true}")
                    .build());
            childWriter.offer(CaptureRecord.builder()
                    .processName("com.tencent.mm:appbrand1")
                    .packageName("com.tencent.mm")
                    .subAppId("wx1111111111111111")
                    .subAppName("DemoMini")
                    .stack("appbrand-jsapi")
                    .method("POST")
                    .url("https://api.mini.test/v1/items")
                    .statusCode(200)
                    .responseBody("{\"items\":[1,2]}")
                    .build());
            mainWriter.flush(2000L);
            childWriter.flush(2000L);
        } finally {
            mainWriter.close();
            childWriter.close();
        }

        File[] files = capDir.listFiles((dir, name) -> name.endsWith(".jsonl"));
        assertNotNull(files);
        assertEquals(2, files.length);

        File mainShard = null;
        File childShard = null;
        for (File f : files) {
            if (f.getName().startsWith("capture-appbrand1-")) {
                childShard = f;
            } else if (f.getName().startsWith("capture-")) {
                mainShard = f;
            }
        }
        assertNotNull("Expected main shard capture-<ts>-<seq>.jsonl", mainShard);
        assertNotNull("Expected child shard capture-appbrand1-<ts>-<seq>.jsonl", childShard);

        JSONObject mainRec = new JSONObject(readFileUtf8(mainShard).trim());
        assertFalse(mainRec.has("sub_app_id"));
        assertFalse(mainRec.has("sub_app_name"));

        JSONObject childRec = new JSONObject(readFileUtf8(childShard).trim());
        assertEquals("wx1111111111111111", childRec.getString("sub_app_id"));
        assertEquals("DemoMini", childRec.getString("sub_app_name"));
        assertEquals("appbrand-jsapi", childRec.getString("stack"));
    }

    @Test
    public void hostBridgeServerIsolatesPerProcessEndpointsAndSubAppIds() throws Exception {
        File capDir = tempFolder.newFolder("mp_bridge");
        SettledEndpointRegistry settled = SettledEndpointRegistry.forCaptureDir(capDir);
        HostClientRegistry mainReg = new HostClientRegistry();
        HostClientRegistry childReg = new HostClientRegistry();
        CompositeProtocolExecutor exec = new CompositeProtocolExecutor();

        AppRuntimeContext mainCtx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.tencent.mm", "com.tencent.mm");
        AppRuntimeContext childCtx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.tencent.mm:appbrand1", "com.tencent.mm");

        HostBridgeServer mainServer = new HostBridgeServer(
                capDir, "com.tencent.mm", mainReg, exec, mainCtx, settled);
        HostBridgeServer childServer = new HostBridgeServer(
                capDir, "com.tencent.mm", childReg, exec, childCtx, settled);

        assertTrue(mainServer.start());
        assertTrue(childServer.start());
        try {
            File legacyEp = new File(capDir, HostBridgeServer.ENDPOINT_FILENAME);
            File epDir = new File(capDir, HostBridgeServer.ENDPOINTS_DIRNAME);
            File mainEp = new File(epDir, "com.tencent.mm.json");
            File childEp = new File(epDir, "com.tencent.mm__appbrand1.json");

            assertTrue(legacyEp.isFile());
            assertTrue(mainEp.isFile());
            assertTrue(childEp.isFile());

            // Legacy .bridge_endpoint must still point to main process, NOT overwritten by child!
            JSONObject legacyMeta = new JSONObject(readFileUtf8(legacyEp));
            assertEquals("com.tencent.mm", legacyMeta.getString("process"));
            assertEquals(mainServer.getPort(), legacyMeta.getInt("port"));

            // Register sub-app dynamically on child bridge and verify both disk meta and ping RPC
            childServer.registerSubAppId("wxaaaaaaaaaaaaaaaa");
            JSONObject childMeta = new JSONObject(readFileUtf8(childEp));
            assertEquals("com.tencent.mm:appbrand1", childMeta.getString("process"));
            assertEquals(childServer.getPort(), childMeta.getInt("port"));
            JSONArray subs = childMeta.getJSONArray("sub_app_ids");
            assertEquals(1, subs.length());
            assertEquals("wxaaaaaaaaaaaaaaaa", subs.getString(0));

            JSONObject childPing = rpc(
                    childServer.getPort(),
                    new JSONObject().put("token", childMeta.getString("token")).put("action", "ping")
            );
            assertTrue(childPing.getBoolean("ok"));
            assertEquals("com.tencent.mm:appbrand1", childPing.getString("process"));
            assertEquals("wxaaaaaaaaaaaaaaaa", childPing.getJSONArray("sub_app_ids").getString(0));

            // Stopping child server must delete ONLY child endpoint file and leave main files intact
            childServer.stop();
            assertFalse(childEp.exists());
            assertTrue(mainEp.isFile());
            assertTrue(legacyEp.isFile());
        } finally {
            childServer.stop();
            mainServer.stop();
        }
    }

    @Test
    public void authSnapshotVaultMergesCrossProcessAndIsolatesSubApps() throws Throwable {
        File capDir = tempFolder.newFolder("mp_auth");
        File snapFile = new File(capDir, AuthSnapshotVault.FILENAME);
        AtomicLong clock = new AtomicLong(2_000_000L);

        AuthSnapshotVault procA = new AuthSnapshotVault(
                snapFile, "com.tencent.mm", "8.0.79", 2800L, 1797200000000L, 0L, 0L, clock::get);
        AuthSnapshotVault procB = new AuthSnapshotVault(
                snapFile, "com.tencent.mm", "8.0.79", 2800L, 1797200000000L, 0L, 0L, clock::get);

        // Process A observes main host + MiniApp A on api.mini.test
        Map<String, String> hdrMain = new LinkedHashMap<>();
        hdrMain.put("Cookie", "wxsid=main-sid");
        procA.observe("https://mp.weixin.qq.com/mp/getappmsgext?pass_ticket=pt123&uin=u999&key=k888", hdrMain, null);

        Map<String, String> hdrSubA = new LinkedHashMap<>();
        hdrSubA.put("Authorization", "Bearer token-mini-A");
        procA.observe("https://api.mini.test/v1/feed", hdrSubA, null, "wx000000000000000a");

        // Process B (opened before procA flushed) observes MiniApp B on the SAME host api.mini.test
        clock.addAndGet(500L);
        Map<String, String> hdrSubB = new LinkedHashMap<>();
        hdrSubB.put("Authorization", "Bearer token-mini-B");
        procB.observe("https://api.mini.test/v1/feed", hdrSubB, null, "wx000000000000000b");

        // Reload-Merge-AtomicRename via CaptureFileLock must preserve ALL three entries!
        JSONObject doc = new JSONObject(readFileUtf8(snapFile));
        JSONObject hosts = doc.getJSONObject("hosts");
        assertTrue(hosts.has("mp.weixin.qq.com"));
        JSONObject mpQps = hosts.getJSONObject("mp.weixin.qq.com").getJSONObject("query_params");
        assertEquals("pt123", mpQps.getString("pass_ticket"));
        assertEquals("u999", mpQps.getString("uin"));
        assertEquals("k888", mpQps.getString("key"));

        JSONObject subApps = hosts.getJSONObject("api.mini.test").getJSONObject("sub_apps");
        assertEquals("Bearer token-mini-A",
                subApps.getJSONObject("wx000000000000000a").getJSONObject("headers").getString("Authorization"));
        assertEquals("Bearer token-mini-B",
                subApps.getJSONObject("wx000000000000000b").getJSONObject("headers").getString("Authorization"));

        // Smoke-check CaptureFileLock fail-open guard directly
        String lockedResult = CaptureFileLock.executeLocked(
                new File(capDir, ".smoke.lock"),
                () -> "locked-ok"
        );
        assertEquals("locked-ok", lockedResult);
    }

    @Test
    public void capturedEndpointIndexCrossProcessMergeAndBinaryCompleteness() throws Exception {
        File capDir = tempFolder.newFolder("mp_idx");
        // Seed an empty capture shard so CapturedEndpointIndex.initializeOnStartup() retains the index
        writeUtf8(new File(capDir, "capture-seed-0001.jsonl"), "");
        AtomicLong clock = new AtomicLong(3_000_000L);

        CapturedEndpointIndex idxA = new CapturedEndpointIndex(capDir, 100L, 0L, clock::get);
        CapturedEndpointIndex idxB = new CapturedEndpointIndex(capDir, 100L, 0L, clock::get);

        CaptureRecord partialA = CaptureRecord.builder()
                .method("GET")
                .url("https://api.test/v1/feed?page=1")
                .statusCode(200)
                .responseBody("{\"data\":[]}")
                .build();
        CapturedEndpointIndex.SubmitDecision decA = idxA.evaluateForSubmit("GET api.test/v1/feed", partialA, true);
        idxA.commitAfterEmit("GET api.test/v1/feed", decA.incoming, "fp-a", clock.get());

        // Process B records a COMPLETE upgrade for feed plus a brand-new binary endpoint
        clock.addAndGet(1000L);
        CaptureRecord completeB = CaptureRecord.builder()
                .method("GET")
                .url("https://api.test/v1/feed?page=1&cursor=c1")
                .statusCode(200)
                .responseBody("{\"data\":[{\"id\":1,\"title\":\"hello\"}]}")
                .build();
        CapturedEndpointIndex.SubmitDecision decB = idxB.evaluateForSubmit("GET api.test/v1/feed", completeB, true);
        idxB.commitAfterEmit("GET api.test/v1/feed", decB.incoming, "fp-b", clock.get());

        String b64Body = CapturePipeline.encodeBinaryBody(new byte[]{0x08, 0x01, 0x12, 0x05, 'h', 'e', 'l', 'l', 'o'}, 1024);
        CaptureRecord binRec = CaptureRecord.builder()
                .method("POST")
                .url("https://grpc.test/bapis/View")
                .statusCode(200)
                .responseContentType("application/grpc")
                .responseBody(b64Body)
                .build();
        CapturedEndpointIndex.CompletenessResult binComp = CapturedEndpointIndex.evaluateCompleteness(binRec);
        assertEquals(CapturedEndpointIndex.CompletenessLevel.COMPLETE, binComp.level);
        idxB.commitAfterEmit("POST grpc.test/bapis/View", binComp, "binary:1234", clock.get());

        // Process A (still holding PARTIAL for feed in memory) flushes another endpoint:
        // monotonic Reload-Merge must preserve feed=COMPLETE and grpc=COMPLETE without downgrading!
        clock.addAndGet(1000L);
        CaptureRecord profileA = CaptureRecord.builder()
                .method("GET")
                .url("https://api.test/v1/profile")
                .statusCode(200)
                .responseBody("{\"data\":{\"uid\":7,\"name\":\"ada\",\"verified\":true}}")
                .build();
        CapturedEndpointIndex.CompletenessResult profComp = CapturedEndpointIndex.evaluateCompleteness(profileA);
        idxA.commitAfterEmit("GET api.test/v1/profile", profComp, "fp-p", clock.get());

        // Fresh reader verifies merged state never downgraded feed and preserved all three endpoints
        CapturedEndpointIndex reloaded = new CapturedEndpointIndex(capDir, 100L, 0L, clock::get);
        assertEquals(3, reloaded.getCompleteCount());
        assertTrue(reloaded.isCompleteKey("GET api.test/v1/feed"));
        assertTrue(reloaded.isCompleteKey("POST grpc.test/bapis/View"));
        assertTrue(reloaded.isCompleteKey("GET api.test/v1/profile"));
    }

    @Test
    public void capturePolicyAllowsProtobufAndBinaryPatternsWithBase64Encoding() throws Exception {
        File capDir = tempFolder.newFolder("bin_policy");
        File policyFile = new File(capDir, CapturePolicyRegistry.FILENAME);
        writeUtf8(policyFile, "allow_protobuf=false\nallow_binary_pattern=POST api.bin.test/v1/pb*\n");

        CapturePolicyRegistry policy = new CapturePolicyRegistry(policyFile, 0L);
        CapturePipeline pipe = new CapturePipeline(
                new TrafficNoiseFilter(),
                new PreciseRedundancySampler(),
                null,
                CaptureRecordProcessor.PASSTHROUGH,
                null
        );
        pipe.setPolicyRegistry(policy);

        // Default allow_protobuf=false skips unrelated protobuf/gRPC traffic
        assertFalse(policy.isAllowProtobuf());
        assertEquals(1, policy.getAllowBinaryRuleCount());
        assertTrue(pipe.shouldSkipResponse("POST", "https://other.test/grpc", "application/grpc", 64));

        // Pattern-matched binary endpoint is allowed
        assertFalse(pipe.shouldSkipRequest("POST", "https://api.bin.test/v1/pbQuery", "application/x-protobuf", 32));
        assertFalse(pipe.shouldSkipResponse("POST", "https://api.bin.test/v1/pbQuery", "application/x-protobuf", 64));

        // Enabling allow_protobuf=true globally allows gRPC/Protobuf across any host
        writeUtf8(policyFile, "allow_protobuf=true\n");
        policy.forceReload();
        assertTrue(policy.isAllowProtobuf());
        assertFalse(pipe.shouldSkipResponse("POST", "https://other.test/grpc", "application/grpc", 64));
        // Media assets like image/png remain skipped
        assertTrue(pipe.shouldSkipResponse("GET", "https://cdn.test/a.png", "image/png", 1024));

        String encoded = CapturePipeline.encodeBinaryBody(new byte[]{0x08, 0x2a, 0x12, 0x03, 'a', 'b', 'c'}, 128);
        assertTrue(encoded.startsWith("base64:"));
        String fp = EndpointNormalizer.computeStructureFingerprint(encoded, "application/x-protobuf");
        assertTrue(fp.startsWith("binary:"));
    }

    private static JSONObject rpc(int port, JSONObject request) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(3000);
            OutputStream os = socket.getOutputStream();
            os.write((request.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            os.flush();
            BufferedReader br = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String line = br.readLine();
            assertNotNull(line);
            return new JSONObject(line);
        }
    }

    private static void writeUtf8(File file, String content) throws Exception {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String readFileUtf8(File file) throws Exception {
        byte[] buf = new byte[(int) file.length()];
        try (FileInputStream fis = new FileInputStream(file)) {
            int off = 0;
            while (off < buf.length) {
                int r = fis.read(buf, off, buf.length - off);
                if (r < 0) break;
                off += r;
            }
        }
        return new String(buf, StandardCharsets.UTF_8);
    }
}
