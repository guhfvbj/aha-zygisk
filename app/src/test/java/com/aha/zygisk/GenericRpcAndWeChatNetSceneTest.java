package com.aha.zygisk;

import com.aha.zygisk.bridge.HostClientRegistry;
import com.aha.zygisk.bridge.ProtocolRequest;
import com.aha.zygisk.bridge.ProtocolResponse;
import com.aha.zygisk.bridge.RpcProtocolExecutor;
import com.aha.zygisk.capture.CapturePipeline;
import com.aha.zygisk.capture.CaptureRecord;
import com.aha.zygisk.capture.CaptureRecordProcessor;
import com.aha.zygisk.capture.CaptureSink;
import com.aha.zygisk.capture.PreciseRedundancySampler;
import com.aha.zygisk.capture.TrafficNoiseFilter;
import com.aha.zygisk.probe.GenericRpcSceneProbe;
import com.aha.zygisk.probe.NetworkProbe;
import com.aha.zygisk.probe.rpc.ReflectiveObjectSerializer;
import com.aha.zygisk.probe.rpc.RpcQueueAdapter;
import com.aha.zygisk.probe.rpc.WeChatNetSceneAdapter;
import com.aha.zygisk.runtime.AppRuntimeContext;
import com.aha.zygisk.runtime.ObjectGraphScanner;

import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Vector;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class GenericRpcAndWeChatNetSceneTest {

    public interface FakeIOnSceneEnd {
        void onSceneEnd(int errType, int errCode, String errMsg, FakeNetSceneBase scene);
    }

    public static final class FakeReqProto {
        public String username = "wxid_demo";
        public byte[] utf8Note = "hello".getBytes(StandardCharsets.UTF_8);
        public byte[] rawBin = new byte[]{0x00, 0x01, (byte) 0xff};
    }

    public static final class FakeRespProto {
        public String nickname = "Alice";
        public int followerCount = 42;
    }

    public static final class FakeCommReqResp {
        private final String uri;
        private final Object reqProto;
        private final Object respProto;

        public FakeCommReqResp(String uri, Object reqProto, Object respProto) {
            this.uri = uri;
            this.reqProto = reqProto;
            this.respProto = respProto;
        }

        public String getUri() {
            return uri;
        }

        public Object getRequestProtoBuf() {
            return reqProto;
        }

        public Object getResponseProtoBuf() {
            return respProto;
        }
    }

    public static abstract class FakeNetSceneBase {
        public abstract int getType();

        public abstract FakeCommReqResp getReqResp();
    }

    public static final class SafeProfileNetScene extends FakeNetSceneBase {
        private final FakeCommReqResp rr;

        public SafeProfileNetScene() {
            this.rr = new FakeCommReqResp(
                    "/cgi-bin/micromsg-bin/getprofile",
                    new FakeReqProto(),
                    new FakeRespProto()
            );
        }

        @Override
        public int getType() {
            return 302;
        }

        @Override
        public FakeCommReqResp getReqResp() {
            return rr;
        }
    }

    public static final class UnsafeNewSyncNetScene extends FakeNetSceneBase {
        private final FakeCommReqResp rr;

        public UnsafeNewSyncNetScene() {
            this.rr = new FakeCommReqResp(
                    "/cgi-bin/micromsg-bin/newsync",
                    new FakeReqProto(),
                    new FakeRespProto()
            );
        }

        @Override
        public int getType() {
            return 138;
        }

        @Override
        public FakeCommReqResp getReqResp() {
            return rr;
        }
    }

    public static final class FakeNetSceneQueue {
        private Map<Integer, Set<FakeIOnSceneEnd>> listeners = new HashMap<>();
        final AtomicInteger doSceneCount = new AtomicInteger(0);

        public synchronized void addSceneEndListener(int type, FakeIOnSceneEnd listener) {
            Set<FakeIOnSceneEnd> set = listeners.get(type);
            if (set == null) {
                set = new HashSet<>();
                listeners.put(type, set);
            }
            set.add(listener);
        }

        public synchronized void removeSceneEndListener(int type, FakeIOnSceneEnd listener) {
            Set<FakeIOnSceneEnd> set = listeners.get(type);
            if (set != null) {
                set.remove(listener);
            }
        }

        public boolean doScene(FakeNetSceneBase scene) {
            doSceneCount.incrementAndGet();
            dispatchSceneEnd(0, 0, "", scene);
            return true;
        }

        public void dispatchSceneEnd(int errType, int errCode, String errMsg, FakeNetSceneBase scene) {
            Set<FakeIOnSceneEnd> snapshot = new HashSet<>();
            synchronized (this) {
                Set<FakeIOnSceneEnd> specific = listeners.get(scene.getType());
                if (specific != null) snapshot.addAll(specific);
                Set<FakeIOnSceneEnd> global = listeners.get(-1);
                if (global != null) snapshot.addAll(global);
            }
            for (FakeIOnSceneEnd l : snapshot) {
                l.onSceneEnd(errType, errCode, errMsg, scene);
            }
        }
    }

    public static final class CyclicPojo {
        public String name = "root";
        public CyclicPojo self;
    }

    @Test
    public void reflectiveSerializerHandlesBytesAndCircularReferencesSafely() throws Exception {
        FakeReqProto req = new FakeReqProto();
        JSONObject json = new JSONObject(ReflectiveObjectSerializer.toJsonString(req));
        assertEquals("wxid_demo", json.getString("username"));
        assertEquals("hello", json.getString("utf8Note"));
        assertTrue(json.getString("rawBin").startsWith("base64:"));

        CyclicPojo cyclic = new CyclicPojo();
        cyclic.self = cyclic;
        JSONObject cycJson = new JSONObject(ReflectiveObjectSerializer.toJsonString(cyclic));
        assertEquals("root", cycJson.getString("name"));
        assertTrue(cycJson.getString("self").startsWith("<circular:"));
    }

    @Test
    public void skipsScanningWithZeroOverheadWhenRpcEnvironmentAbsent() {
        GenericRpcSceneProbe probe = new GenericRpcSceneProbe(
                Collections.singletonList(new WeChatNetSceneAdapter(false)));
        AppRuntimeContext plainCtx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.example.plain", "com.example.plain");
        CapturePipeline pipe = new CapturePipeline(
                new TrafficNoiseFilter(), new PreciseRedundancySampler(), null, CaptureRecordProcessor.PASSTHROUGH, null);

        NetworkProbe.AttachResult res = probe.scanAndAttach(plainCtx, pipe, new HostClientRegistry());
        assertEquals(0, res.discoveredClients);
        assertEquals(0, res.newlyAttachedClients);
        assertEquals("skipped(env-absent)", probe.getLastScanSummary());
    }

    @Test
    public void observesNetSceneReadOnlyAndEnforcesUnsafeRpcSafetyGuardrail() throws Exception {
        List<CaptureRecord> captured = new CopyOnWriteArrayList<>();
        CaptureSink memSink = new CaptureSink() {
            @Override
            public boolean offer(CaptureRecord record) {
                captured.add(record);
                return true;
            }

            @Override
            public void flush(long timeoutMs) {}

            @Override
            public void close() {}
        };
        CapturePipeline pipeline = new CapturePipeline(
                new TrafficNoiseFilter(),
                new PreciseRedundancySampler(),
                null,
                CaptureRecordProcessor.PASSTHROUGH,
                memSink
        );

        WeChatNetSceneAdapter sharedAdapter = new WeChatNetSceneAdapter(true);
        List<RpcQueueAdapter> adapterList = Collections.singletonList(sharedAdapter);
        GenericRpcSceneProbe probe = new GenericRpcSceneProbe(adapterList);
        RpcProtocolExecutor executor = new RpcProtocolExecutor(adapterList);
        HostClientRegistry registry = new HostClientRegistry();

        FakeNetSceneQueue queue = new FakeNetSceneQueue();
        // Pre-register a host listener on type 302 so both type 302 and -1 listeners get populated
        queue.addSceneEndListener(302, (errType, errCode, errMsg, scene) -> {});

        probe.addRootProvider(ctx -> Collections.singletonList(
                new ObjectGraphScanner.NamedRoot("fake-netscene-queue", queue)));

        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.tencent.mm", "com.tencent.mm");
        NetworkProbe.AttachResult attach = probe.scanAndAttach(ctx, pipeline, registry);
        assertEquals(1, attach.discoveredClients);
        assertEquals(1, attach.newlyAttachedClients);
        assertEquals(1, registry.countAlive(HostClientRegistry.ClientType.RPC_QUEUE));

        // 1. Passive read-only observation of completed NetScene (deduplicates across type 302 and -1)
        SafeProfileNetScene observedScene = new SafeProfileNetScene();
        queue.dispatchSceneEnd(0, 0, "", observedScene);
        assertEquals(1, captured.size());

        CaptureRecord rec = captured.get(0);
        assertEquals("wechat-netscene", rec.stack);
        assertEquals("RPC", rec.method);
        assertEquals("rpc://wechat-netscene/cgi-bin/micromsg-bin/getprofile", rec.url);
        assertEquals(200, rec.statusCode);
        assertTrue(rec.requestBody.contains("wxid_demo"));
        assertTrue(rec.responseBody.contains("Alice"));

        // 2. Safe read-only RPC bridge execution succeeds using observed scene class
        ProtocolRequest safeReq = ProtocolRequest.builder()
                .preferredClient(HostClientRegistry.ClientType.RPC_QUEUE)
                .apiName("/cgi-bin/micromsg-bin/getprofile")
                .body("{\"username\":\"wxid_target\"}")
                .timeoutMs(3000)
                .build();
        ProtocolResponse safeResp = executor.execute(safeReq, registry, ctx);
        assertTrue(safeResp.success);
        assertEquals(200, safeResp.statusCode);
        assertTrue(safeResp.body.contains("Alice"));
        assertEquals(1, queue.doSceneCount.get());
        // Bridge execution must NOT duplicate back into passive capture
        assertEquals(1, captured.size());

        // 3. Safety guardrail BLOCKS unsafe state-mutating CGIs by default (newsync / newsendmsg)
        ProtocolRequest unsafeSyncReq = ProtocolRequest.builder()
                .preferredClient(HostClientRegistry.ClientType.RPC_QUEUE)
                .apiName("/cgi-bin/micromsg-bin/newsync")
                .header("X-Rpc-Type", "138")
                .header("X-Rpc-Scene-Class", UnsafeNewSyncNetScene.class.getName())
                .build();
        ProtocolResponse blockedResp = executor.execute(unsafeSyncReq, registry, ctx);
        assertFalse(blockedResp.success);
        assertTrue(blockedResp.error.startsWith("blocked-unsafe-rpc:"));
        assertEquals(1, queue.doSceneCount.get());

        ProtocolRequest unsafeSendReq = ProtocolRequest.builder()
                .preferredClient(HostClientRegistry.ClientType.RPC_QUEUE)
                .apiName("/cgi-bin/micromsg-bin/newsendmsg")
                .header("X-Rpc-Type", "522")
                .build();
        ProtocolResponse blockedSend = executor.execute(unsafeSendReq, registry, ctx);
        assertFalse(blockedSend.success);
        assertTrue(blockedSend.error.startsWith("blocked-unsafe-rpc:"));

        // 4. Explicit allowUnsafeRpc(true) overrides the guardrail cleanly
        ProtocolRequest overrideReq = ProtocolRequest.builder()
                .preferredClient(HostClientRegistry.ClientType.RPC_QUEUE)
                .apiName("/cgi-bin/micromsg-bin/newsync")
                .header("X-Rpc-Type", "138")
                .header("X-Rpc-Scene-Class", UnsafeNewSyncNetScene.class.getName())
                .allowUnsafeRpc(true)
                .timeoutMs(3000)
                .build();
        ProtocolResponse overrideResp = executor.execute(overrideReq, registry, ctx);
        assertTrue(overrideResp.success);
        assertEquals(2, queue.doSceneCount.get());
    }

    // ---- WeChat 8.0.79 obfuscated NetSceneQueue (s1 / u0 / n1 / o / m / n) doubles ----

    public interface ObfU0 {
        void onSceneEnd(int errType, int errCode, String errMsg, ObfN1 scene);
    }

    public static final class ObfReqProto {
        public String biz = "MzA1ODAw";
        public int sceneId = 1882;
    }

    public static final class ObfRespProto {
        public String articleTitle = "Deep Dive";
        public int readCount = 9876;
    }

    public static final class ObfReqWrapperM {
        public final ObfReqProto a;

        public ObfReqWrapperM(ObfReqProto proto) {
            this.a = proto;
        }
    }

    public static final class ObfRespWrapperN {
        public final ObfRespProto a;

        public ObfRespWrapperN(ObfRespProto proto) {
            this.a = proto;
        }
    }

    public static final class ObfCommReqRespO {
        private final String uri;
        private final int type;
        private final ObfReqWrapperM a;
        private final ObfRespWrapperN b;

        public ObfCommReqRespO(String uri, int type, ObfReqProto req, ObfRespProto resp) {
            this.uri = uri;
            this.type = type;
            this.a = new ObfReqWrapperM(req);
            this.b = new ObfRespWrapperN(resp);
        }

        public String getUri() {
            return uri;
        }

        public int getType() {
            return type;
        }

        public ObfReqWrapperM getReqObj() {
            return a;
        }

        public ObfRespWrapperN getRespObj() {
            return b;
        }
    }

    public static abstract class ObfN1 {
        public abstract int getType();

        public abstract ObfCommReqRespO getReqResp();
    }

    public static final class ObfArticleScene extends ObfN1 {
        private final ObfCommReqRespO rr;

        public ObfArticleScene() {
            this.rr = new ObfCommReqRespO(
                    "/cgi-bin/micromsg-bin/getappmsgext",
                    1882,
                    new ObfReqProto(),
                    new ObfRespProto()
            );
        }

        @Override
        public int getType() {
            return 1882;
        }

        @Override
        public ObfCommReqRespO getReqResp() {
            return rr;
        }
    }

    /**
     * Simulates WeChat 8.0.79 {@code com.tencent.mm.modelbase.s1} without "NetSceneQueue" in the
     * class name: implements {@code ObfU0}, holds {@code Vector g/h} and {@code Map<Integer, Set<ObfU0>> i},
     * and exposes obfuscated {@code p(int, ObfU0)} (remove) which must NEVER be blindly invoked.
     */
    public static final class ObfQueueS1 implements ObfU0 {
        final Vector<ObfN1> g = new Vector<>();
        final Vector<ObfN1> h = new Vector<>();
        final Map<Integer, Set<ObfU0>> i = new HashMap<>();
        final AtomicInteger obfuscatedRemoveCalls = new AtomicInteger(0);

        public void p(int type, ObfU0 listener) {
            obfuscatedRemoveCalls.incrementAndGet();
            synchronized (this.i) {
                Set<ObfU0> set = this.i.get(type);
                if (set != null) {
                    set.remove(listener);
                }
            }
        }

        public boolean g(ObfN1 scene) {
            g.add(scene);
            onSceneEnd(0, 0, "", scene);
            return true;
        }

        @Override
        public void onSceneEnd(int errType, int errCode, String errMsg, ObfN1 scene) {
            Set<ObfU0> snapshot = new HashSet<>();
            synchronized (this.i) {
                Set<ObfU0> specific = this.i.get(scene.getType());
                if (specific != null) snapshot.addAll(specific);
                Set<ObfU0> global = this.i.get(-1);
                if (global != null) snapshot.addAll(global);
            }
            for (ObfU0 l : snapshot) {
                l.onSceneEnd(errType, errCode, errMsg, scene);
            }
        }
    }

    @Test
    public void observesObfuscated8079NetSceneQueueViaGlobalBucketWithoutReplacingMap() throws Exception {
        List<CaptureRecord> captured = new CopyOnWriteArrayList<>();
        CaptureSink memSink = new CaptureSink() {
            @Override
            public boolean offer(CaptureRecord record) {
                captured.add(record);
                return true;
            }

            @Override
            public void flush(long timeoutMs) {}

            @Override
            public void close() {}
        };
        CapturePipeline pipeline = new CapturePipeline(
                new TrafficNoiseFilter(),
                new PreciseRedundancySampler(),
                null,
                CaptureRecordProcessor.PASSTHROUGH,
                memSink
        );

        WeChatNetSceneAdapter adapter = new WeChatNetSceneAdapter(true);
        GenericRpcSceneProbe probe = new GenericRpcSceneProbe(Collections.singletonList(adapter));
        HostClientRegistry registry = new HostClientRegistry();

        ObfQueueS1 queue = new ObfQueueS1();
        Map<Integer, Set<ObfU0>> originalMapRef = queue.i;
        Set<ObfU0> preExisting = new HashSet<>();
        preExisting.add((et, ec, em, sc) -> {});
        queue.i.put(1882, preExisting);

        probe.addRootProvider(ctx -> Collections.singletonList(
                new ObjectGraphScanner.NamedRoot("obf-s1-singleton", queue)));

        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.tencent.mm", "com.tencent.mm");
        NetworkProbe.AttachResult attach = probe.scanAndAttach(ctx, pipeline, registry);
        assertEquals(1, attach.discoveredClients);
        assertEquals(1, attach.newlyAttachedClients);
        assertEquals(1, registry.countAlive(HostClientRegistry.ClientType.RPC_QUEUE));

        // Verify strict safety invariants: Map reference untouched, obfuscated p(int, u0) NOT called,
        // and global -1 listener bucket populated!
        assertSame("Listener Map reference must never be replaced", originalMapRef, queue.i);
        assertEquals("Obfuscated (int, u0) method must never be blindly invoked", 0, queue.obfuscatedRemoveCalls.get());
        assertTrue("Global -1 listener bucket must contain read-only proxy",
                queue.i.containsKey(-1) && !queue.i.get(-1).isEmpty());

        // Dispatch an obfuscated scene and verify nested getReqResp().getReqObj().a / getRespObj().a serialization
        queue.onSceneEnd(0, 0, "", new ObfArticleScene());
        assertEquals(1, captured.size());

        CaptureRecord rec = captured.get(0);
        assertEquals("wechat-netscene", rec.stack);
        assertEquals("RPC", rec.method);
        assertEquals("rpc://wechat-netscene/cgi-bin/micromsg-bin/getappmsgext", rec.url);
        assertEquals("1882", rec.requestHeaders.get("X-Rpc-Type"));
        assertEquals(200, rec.statusCode);
        assertTrue(rec.requestBody.contains("MzA1ODAw"));
        assertTrue(rec.responseBody.contains("Deep Dive"));
        assertTrue(rec.responseBody.contains("9876"));
    }
}
