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

    // ---- WeChat 8.0.79 RunCgi (modelbase.l / o / a3 / d3) & Semantic toJSON() doubles ----

    public static final class FakeWeChatSearchReqProto {
        public String e = "old_keyword";
        public int f = 0;
        public int g = 3;
        public String h = "device_ctx_8079";
        public byte[] __initialProtobufBytes = new byte[]{1, 2, 3};
        public boolean __includeUnKnownField = false;

        public Object toJSON() throws Exception {
            JSONObject obj = new JSONObject();
            obj.put("Keyword", e != null ? e : "");
            obj.put("Offset", f);
            obj.put("Scene", g);
            obj.put("DeviceCtx", h != null ? h : "");
            return obj;
        }

        public byte[] toByteArray() {
            return (e + "|" + f + "|" + g + "|" + h).getBytes(StandardCharsets.UTF_8);
        }

        public FakeWeChatSearchReqProto parseFrom(byte[] data) {
            String s = new String(data, StandardCharsets.UTF_8);
            String[] parts = s.split("\\|", -1);
            if (parts.length >= 4) {
                this.e = parts[0];
                this.f = Integer.parseInt(parts[1]);
                this.g = Integer.parseInt(parts[2]);
                this.h = parts[3];
            }
            return this;
        }
    }

    public static final class FakeWeChatSearchRespProto {
        public int d = 0;
        public int e = 20;
        public String f = "";

        public Object toJSON() throws Exception {
            JSONObject obj = new JSONObject();
            obj.put("UpdateCode", d);
            obj.put("Offset", e);
            obj.put("Json", f != null ? f : "");
            return obj;
        }
    }

    public static final class FakeRunCgiM {
        public final Object a;
        public final int b;

        public FakeRunCgiM(Object proto, int cmdId) {
            this.a = proto;
            this.b = cmdId;
        }

        public int getCmdId() {
            return b;
        }
    }

    public static final class FakeRunCgiN {
        public final Object a;
        public final int b;

        public FakeRunCgiN(Object proto, int cmdId) {
            this.a = proto;
            this.b = cmdId;
        }

        public int getCmdId() {
            return b;
        }
    }

    public static final class FakeRunCgiCommReqRespO {
        public final FakeRunCgiM a;
        public final FakeRunCgiN b;
        public final String c;
        public final int d;

        public FakeRunCgiCommReqRespO(Object req, Object resp, String uri, int type, int reqCmdId, int respCmdId) {
            this.a = new FakeRunCgiM(req, reqCmdId);
            this.b = new FakeRunCgiN(resp, respCmdId);
            this.c = uri;
            this.d = type;
        }

        public String getUri() {
            return c;
        }

        public int getType() {
            return d;
        }
    }

    public static final class FakeRunCgiBuilderL {
        public Object a;
        public Object b;
        public String c;
        public int d;
        public int e;
        public int f;

        public FakeRunCgiCommReqRespO a() {
            return new FakeRunCgiCommReqRespO(a, b, c, d, e, f);
        }
    }

    public interface FakeRunCgiCallbackF3 {
        int callback(int errType, int errCode, String errMsg, FakeRunCgiCommReqRespO rr, FakeRunCgiN1 scene);
    }

    public static abstract class FakeRunCgiN1 {
        public abstract int getType();
        public abstract FakeRunCgiCommReqRespO getReqResp();
    }

    public interface FakeRunCgiU0 {
        void onSceneEnd(int errType, int errCode, String errMsg, FakeRunCgiN1 scene);
    }

    public static final class FakeParameterizedSearchScene extends FakeRunCgiN1 {
        private final FakeRunCgiCommReqRespO rr;

        public FakeParameterizedSearchScene(FakeRunCgiCommReqRespO rr) {
            this.rr = rr;
        }

        @Override
        public int getType() {
            return rr.getType();
        }

        @Override
        public FakeRunCgiCommReqRespO getReqResp() {
            return rr;
        }
    }

    public static final class FakeRunCgiD3 extends FakeRunCgiN1 {
        public final FakeRunCgiCommReqRespO m;
        public final java.util.concurrent.Executor n;
        public final FakeRunCgiCallbackF3 o;

        public FakeRunCgiD3(FakeRunCgiCommReqRespO rr, java.util.concurrent.Executor exec, FakeRunCgiCallbackF3 cb) {
            this.m = rr;
            this.n = exec;
            this.o = cb;
        }

        @Override
        public int getType() {
            return m.getType();
        }

        @Override
        public FakeRunCgiCommReqRespO getReqResp() {
            return m;
        }
    }

    public static final class FakeRunCgiA3 {
        static volatile FakeRunCgiQueueS1 activeQueue;
        static final AtomicInteger runCgiCalls = new AtomicInteger(0);

        public static FakeRunCgiN1 d(FakeRunCgiCommReqRespO rr, FakeRunCgiCallbackF3 cb, boolean onCallbackThread) {
            runCgiCalls.incrementAndGet();
            FakeRunCgiD3 d3 = new FakeRunCgiD3(rr, Runnable::run, cb);
            FakeRunCgiQueueS1 q = activeQueue;
            if (q != null) {
                q.h(d3, 0);
            }
            return d3;
        }
    }

    public static final class FakeRunCgiQueueS1 implements FakeRunCgiU0 {
        final Vector<FakeRunCgiN1> g = new Vector<>();
        final Map<Integer, Set<FakeRunCgiU0>> i = new HashMap<>();
        final AtomicInteger voidCancelCalls = new AtomicInteger(0);
        final AtomicInteger booleanDoSceneCalls = new AtomicInteger(0);
        volatile FakeWeChatSearchReqProto lastExecutedReq;

        public void d(FakeRunCgiN1 scene) {
            voidCancelCalls.incrementAndGet();
        }

        public boolean h(FakeRunCgiN1 scene, int delay) {
            booleanDoSceneCalls.incrementAndGet();
            if (scene instanceof FakeRunCgiD3) {
                FakeRunCgiD3 d3 = (FakeRunCgiD3) scene;
                FakeWeChatSearchReqProto req = (FakeWeChatSearchReqProto) d3.m.a.a;
                FakeWeChatSearchRespProto resp = (FakeWeChatSearchRespProto) d3.m.b.a;
                lastExecutedReq = req;
                StringBuilder bigPayload = new StringBuilder("{\"data\":[{\"items\":[{\"title\":\"");
                bigPayload.append(req.e).append("\",\"ctx\":\"").append(req.h).append("\",\"pad\":\"");
                for (int k = 0; k < 6000; k++) {
                    bigPayload.append('A');
                }
                bigPayload.append("\"}]}]}");
                resp.e = req.f + 10;
                resp.f = bigPayload.toString();
                d3.o.callback(0, 0, "", d3.m, d3);
            }
            return true;
        }

        @Override
        public void onSceneEnd(int errType, int errCode, String errMsg, FakeRunCgiN1 scene) {
            Set<FakeRunCgiU0> snapshot = new HashSet<>();
            synchronized (this.i) {
                Set<FakeRunCgiU0> global = this.i.get(-1);
                if (global != null) snapshot.addAll(global);
            }
            for (FakeRunCgiU0 l : snapshot) {
                l.onSceneEnd(errType, errCode, errMsg, scene);
            }
        }
    }

    @Test
    public void observesBlueprintWithSemanticToJsonAndExecutesViaRunCgiWithoutCallingVoidCancel() throws Exception {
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
        List<RpcQueueAdapter> adapterList = Collections.singletonList(adapter);
        GenericRpcSceneProbe probe = new GenericRpcSceneProbe(adapterList);
        RpcProtocolExecutor executor = new RpcProtocolExecutor(adapterList);
        HostClientRegistry registry = new HostClientRegistry();

        FakeRunCgiQueueS1 queue = new FakeRunCgiQueueS1();
        probe.addRootProvider(ctx -> Collections.singletonList(
                new ObjectGraphScanner.NamedRoot("fake-runcgi-s1", queue)));

        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.tencent.mm", "com.tencent.mm");
        NetworkProbe.AttachResult attach = probe.scanAndAttach(ctx, pipeline, registry);
        assertEquals(1, attach.newlyAttachedClients);

        // 1. Observe a completed parameterized scene (no no-arg ctor!) with large > 6KB Json field
        FakeWeChatSearchReqProto obsReq = new FakeWeChatSearchReqProto();
        obsReq.e = "initial_query";
        obsReq.f = 0;
        obsReq.g = 3;
        obsReq.h = "preserved_device_ctx_8079";
        FakeWeChatSearchRespProto obsResp = new FakeWeChatSearchRespProto();
        StringBuilder largeObsJson = new StringBuilder("{\"items\":[\"");
        for (int i = 0; i < 6500; i++) largeObsJson.append('Z');
        largeObsJson.append("\"]}");
        obsResp.f = largeObsJson.toString();

        FakeRunCgiCommReqRespO obsRr = new FakeRunCgiCommReqRespO(
                obsReq, obsResp, "/cgi-bin/micromsg-bin/mmwebsearch", 719, 0, 0);
        queue.onSceneEnd(0, 0, "", new FakeParameterizedSearchScene(obsRr));

        assertEquals(1, captured.size());
        CaptureRecord rec = captured.get(0);
        assertEquals(FakeWeChatSearchReqProto.class.getName(), rec.requestHeaders.get("X-Rpc-Req-Class"));
        assertEquals(FakeWeChatSearchRespProto.class.getName(), rec.requestHeaders.get("X-Rpc-Resp-Class"));
        JSONObject reqJson = new JSONObject(rec.requestBody);
        assertEquals("initial_query", reqJson.getString("Keyword"));
        assertFalse(reqJson.has("__initialProtobufBytes"));
        JSONObject respJson = new JSONObject(rec.responseBody);
        assertTrue("Large Json string > 6KB must not be truncated at 4096",
                respJson.getString("Json").length() > 6500);
        assertEquals(1, adapter.getBlueprintCount());

        // Verify read-only rpc_schema returns inferred semantic field names
        JSONObject schema = adapter.describeRpcSchema("/cgi-bin/micromsg-bin/mmwebsearch", 719);
        assertTrue(schema != null && schema.toString().contains("Keyword"));

        // 2. Execute read-only RPC using semantic field overrides + template baseline preservation!
        FakeRunCgiA3.activeQueue = queue;
        FakeRunCgiA3.runCgiCalls.set(0);
        ProtocolRequest execReq = ProtocolRequest.builder()
                .preferredClient(HostClientRegistry.ClientType.RPC_QUEUE)
                .apiName("/cgi-bin/micromsg-bin/mmwebsearch")
                .header("X-Rpc-Type", "719")
                .header("X-Rpc-Builder-Class", FakeRunCgiBuilderL.class.getName())
                .header("X-Rpc-RunCgi-Class", FakeRunCgiA3.class.getName())
                .body("{\"Keyword\":\"AI芯片\",\"Offset\":20}")
                .timeoutMs(3000)
                .build();
        ProtocolResponse execResp = executor.execute(execReq, registry, ctx);
        assertTrue("Expected success but got: " + execResp.error, execResp.success);
        assertEquals(1, FakeRunCgiA3.runCgiCalls.get());
        assertEquals(0, queue.voidCancelCalls.get());
        assertEquals(1, queue.booleanDoSceneCalls.get());
        assertEquals("AI芯片", queue.lastExecutedReq.e);
        assertEquals(20, queue.lastExecutedReq.f);
        assertEquals("preserved_device_ctx_8079", queue.lastExecutedReq.h);
        JSONObject outBody = new JSONObject(execResp.body);
        assertEquals(30, outBody.getInt("Offset"));
        assertTrue(outBody.getString("Json").contains("AI芯片"));
        assertTrue(outBody.getString("Json").length() > 6000);

        // 3. Hard safety guardrail blocks message/like/comment/pay/follow operations
        for (String blockedUri : new String[]{
                "/cgi-bin/micromsg-bin/newsendmsg",
                "/cgi-bin/micromsg-bin/mmsnscomment",
                "/cgi-bin/micromsg-bin/thumbup",
                "/cgi-bin/micromsg-bin/tenpay",
                "/cgi-bin/micromsg-bin/followbiz"
        }) {
            ProtocolResponse blocked = executor.execute(
                    ProtocolRequest.builder()
                            .preferredClient(HostClientRegistry.ClientType.RPC_QUEUE)
                            .apiName(blockedUri)
                            .build(),
                    registry,
                    ctx
            );
            assertFalse("Must block " + blockedUri, blocked.success);
            assertTrue(blocked.error.startsWith("blocked-unsafe-rpc:"));
        }
    }
}
