package com.aha.zygisk;

import com.aha.zygisk.bridge.CompositeProtocolExecutor;
import com.aha.zygisk.bridge.HostBridgeServer;
import com.aha.zygisk.bridge.HostClientRegistry;
import com.aha.zygisk.bridge.ProtocolRequest;
import com.aha.zygisk.bridge.ProtocolResponse;
import com.aha.zygisk.bridge.RpcProtocolExecutor;
import com.aha.zygisk.capture.CapturePipeline;
import com.aha.zygisk.capture.CaptureRecord;
import com.aha.zygisk.capture.CaptureRecordProcessor;
import com.aha.zygisk.capture.CaptureSink;
import com.aha.zygisk.capture.PreciseRedundancySampler;
import com.aha.zygisk.capture.SettledEndpointRegistry;
import com.aha.zygisk.capture.TrafficNoiseFilter;
import com.aha.zygisk.probe.GenericRpcSceneProbe;
import com.aha.zygisk.probe.NetworkProbe;
import com.aha.zygisk.probe.rpc.ReflectiveObjectSerializer;
import com.aha.zygisk.probe.rpc.RpcQueueAdapter;
import com.aha.zygisk.probe.rpc.WeChatNetSceneAdapter;
import com.aha.zygisk.runtime.AppRuntimeContext;
import com.aha.zygisk.runtime.ObjectGraphScanner;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Vector;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Offline unit tests exercising WeChat 8.0.79-like obfuscated Protobuf semantic {@code toJSON()},
 * {@link WeChatNetSceneAdapter} blueprint recording, {@code CommReqResp.Builder} ({@code l -> o}) +
 * {@code RunCgi} / {@code d3} fallback execution, {@link HostBridgeServer} {@code rpc_catalog} /
 * {@code rpc_schema} actions, and unsafe CGI guardrails.
 */
public class WeChatRunCgiAndSemanticJsonTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    // ---- Shared WeChat 8.0.79-style obfuscated Protobuf doubles ----

    public static abstract class FakeProtoBase {
    }

    public static final class FakeSubProto extends FakeProtoBase {
        public String a = "";
        public int b = 0;
        public byte[] __initialProtobufBytes;
        public boolean __includeUnKnownField;

        public FakeSubProto() {
        }

        public FakeSubProto(String city, int code) {
            this.a = city;
            this.b = code;
        }

        public JSONObject toJSON() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("City", a != null ? a : "");
                obj.put("Code", b);
                if (__initialProtobufBytes != null) {
                    obj.put("__initialProtobufBytes", __initialProtobufBytes);
                }
                if (__includeUnKnownField) {
                    obj.put("__includeUnKnownField", true);
                }
            } catch (Throwable ignored) {
            }
            return obj;
        }
    }

    /**
     * Simulates a WeChat 8.0.79 obfuscated Protobuf POJO ({@code d}/{@code e}/{@code f}/nested
     * {@code g}) exposing semantic {@code toJSON()} field names plus {@code toByteArray()} /
     * {@code parseFrom(byte[])}.
     */
    public static final class FakeWeChatProto extends FakeProtoBase {
        public String d = "";
        public int e = 0;
        public String f = "";
        public FakeSubProto g;
        public int h = 0;
        public String i = "";
        public byte[] __initialProtobufBytes;
        public boolean __includeUnKnownField;

        public JSONObject toJSON() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("Keyword", d != null ? d : "");
                obj.put("Offset", e);
                if (f != null && !f.isEmpty()) {
                    obj.put("Json", f);
                }
                if (g != null) {
                    obj.put("Location", g.toJSON());
                }
                obj.put("Scene", h);
                obj.put("SessionId", i != null ? i : "");
                if (__initialProtobufBytes != null) {
                    obj.put("__initialProtobufBytes", __initialProtobufBytes);
                }
                if (__includeUnKnownField) {
                    obj.put("__includeUnKnownField", true);
                }
            } catch (Throwable ignored) {
            }
            return obj;
        }

        public byte[] toByteArray() {
            JSONObject raw = new JSONObject();
            try {
                raw.put("d", d != null ? d : "");
                raw.put("e", e);
                raw.put("f", f != null ? f : "");
                raw.put("h", h);
                raw.put("i", i != null ? i : "");
                if (g != null) {
                    JSONObject sub = new JSONObject();
                    sub.put("a", g.a != null ? g.a : "");
                    sub.put("b", g.b);
                    raw.put("g", sub);
                }
            } catch (Throwable ignored) {
            }
            return raw.toString().getBytes(StandardCharsets.UTF_8);
        }

        public FakeWeChatProto parseFrom(byte[] data) {
            if (data == null || data.length == 0) {
                return this;
            }
            try {
                JSONObject raw = new JSONObject(new String(data, StandardCharsets.UTF_8));
                this.d = raw.optString("d", "");
                this.e = raw.optInt("e", 0);
                this.f = raw.optString("f", "");
                this.h = raw.optInt("h", 0);
                this.i = raw.optString("i", "");
                JSONObject sub = raw.optJSONObject("g");
                if (sub != null) {
                    this.g = new FakeSubProto(sub.optString("a", ""), sub.optInt("b", 0));
                } else {
                    this.g = null;
                }
            } catch (Throwable ignored) {
            }
            return this;
        }
    }

    public static final class FakeRawPojoWithoutToJson {
        public String payload = "visible";
        public byte[] __initialProtobufBytes = new byte[]{0x01, 0x02, 0x03};
        public boolean __includeUnKnownField = true;
    }

    // ---- Environment 1: Generic RunCgi channel (modelbase.l -> modelbase.o -> a3.d) ----

    public static final class RunCgiEnv {

        public interface FakeU0 {
            void onSceneEnd(int errType, int errCode, String errMsg, FakeN1 scene);
        }

        public interface FakeCallback {
            int callback(int errType, int errCode, String errMsg, FakeCommReqResp rr, FakeN1 scene);
        }

        public static final class FakeReqHolderM {
            public final FakeProtoBase a;
            private final int cmdId;

            public FakeReqHolderM(FakeProtoBase proto, int cmdId) {
                this.a = proto;
                this.cmdId = cmdId;
            }

            public int getCmdId() {
                return cmdId;
            }
        }

        public static final class FakeRespHolderN {
            public FakeProtoBase a;
            private final int cmdId;

            public FakeRespHolderN(FakeProtoBase proto, int cmdId) {
                this.a = proto;
                this.cmdId = cmdId;
            }

            public int getCmdId() {
                return cmdId;
            }
        }

        public static final class FakeCommReqResp {
            public final FakeReqHolderM a;
            public final FakeRespHolderN b;
            public final String c;
            public final int d;
            public final int e;
            public final int f;

            public FakeCommReqResp(
                    String uri,
                    int type,
                    int reqCmdId,
                    int respCmdId,
                    FakeProtoBase req,
                    FakeProtoBase resp
            ) {
                this.c = uri;
                this.d = type;
                this.e = reqCmdId;
                this.f = respCmdId;
                this.a = new FakeReqHolderM(req, reqCmdId);
                this.b = new FakeRespHolderN(resp, respCmdId);
            }

            public String getUri() {
                return c;
            }

            public int getType() {
                return d;
            }

            public FakeReqHolderM getReqObj() {
                return a;
            }

            public FakeRespHolderN getRespObj() {
                return b;
            }
        }

        public static final class FakeCommReqRespBuilder {
            public FakeProtoBase a;
            public FakeProtoBase b;
            public String c;
            public int d;
            public int e;
            public int f;

            public FakeCommReqResp a() {
                return new FakeCommReqResp(c, d, e, f, a, b);
            }
        }

        public static abstract class FakeN1 {
            public abstract int getType();

            public abstract FakeCommReqResp getReqResp();
        }

        public static final class FakeObservedScene extends FakeN1 {
            private final FakeCommReqResp rr;

            public FakeObservedScene(FakeCommReqResp rr) {
                this.rr = rr;
            }

            @Override
            public int getType() {
                return rr.getType();
            }

            @Override
            public FakeCommReqResp getReqResp() {
                return rr;
            }
        }

        public static final class FakeObfuscatedQueue implements FakeU0 {
            final Vector<FakeN1> g = new Vector<>();
            final Vector<FakeN1> hQueue = new Vector<>();
            final Map<Integer, Set<FakeU0>> i = new HashMap<>();
            final AtomicInteger cancelCalls = new AtomicInteger(0);
            final AtomicInteger doSceneWithDelayCalls = new AtomicInteger(0);

            public void d(FakeN1 scene) {
                cancelCalls.incrementAndGet();
                throw new AssertionError("Adapter must never invoke void cancel method d(n1)");
            }

            public boolean h(FakeN1 scene, int delay) {
                doSceneWithDelayCalls.incrementAndGet();
                g.add(scene);
                onSceneEnd(0, 0, "", scene);
                return true;
            }

            @Override
            public void onSceneEnd(int errType, int errCode, String errMsg, FakeN1 scene) {
                Set<FakeU0> snapshot = new HashSet<>();
                synchronized (this.i) {
                    Set<FakeU0> specific = this.i.get(scene.getType());
                    if (specific != null) snapshot.addAll(specific);
                    Set<FakeU0> global = this.i.get(-1);
                    if (global != null) snapshot.addAll(global);
                }
                for (FakeU0 listener : snapshot) {
                    listener.onSceneEnd(errType, errCode, errMsg, scene);
                }
            }
        }

        public static final class FakeRunCgi {
            static final AtomicInteger callCount = new AtomicInteger(0);
            static volatile FakeCommReqResp lastCommReqResp;
            static volatile String responseJsonPayload = "";
            static volatile FakeObfuscatedQueue activeQueue;

            static void reset() {
                callCount.set(0);
                lastCommReqResp = null;
                responseJsonPayload = "";
                activeQueue = null;
            }

            public static FakeN1 d(FakeCommReqResp rr, FakeCallback cb, boolean keepOnUiThread) {
                callCount.incrementAndGet();
                lastCommReqResp = rr;
                if (rr.b != null && rr.b.a instanceof FakeWeChatProto) {
                    FakeWeChatProto resp = (FakeWeChatProto) rr.b.a;
                    FakeWeChatProto req = (rr.a != null && rr.a.a instanceof FakeWeChatProto)
                            ? (FakeWeChatProto) rr.a.a
                            : null;
                    if (req != null) {
                        resp.d = req.d;
                        resp.e = req.e;
                        resp.h = req.h;
                        resp.i = req.i;
                        resp.g = req.g;
                    }
                    resp.f = responseJsonPayload;
                }
                FakeObservedScene scene = new FakeObservedScene(rr);
                if (activeQueue != null) {
                    activeQueue.onSceneEnd(0, 0, "", scene);
                }
                cb.callback(0, 0, "", rr, scene);
                return scene;
            }
        }
    }

    // ---- Environment 2: d3 + obfuscated NetSceneQueue fallback (no RunCgi sibling) ----

    public static final class D3FallbackEnv {

        public interface FakeU0 {
            void onSceneEnd(int errType, int errCode, String errMsg, FakeN1 scene);
        }

        public interface FakeCallback {
            int callback(int errType, int errCode, String errMsg, FakeCommReqResp rr, FakeN1 scene);
        }

        public static final class FakeReqHolderM {
            public final FakeProtoBase a;
            private final int cmdId;

            public FakeReqHolderM(FakeProtoBase proto, int cmdId) {
                this.a = proto;
                this.cmdId = cmdId;
            }

            public int getCmdId() {
                return cmdId;
            }
        }

        public static final class FakeRespHolderN {
            public FakeProtoBase a;
            private final int cmdId;

            public FakeRespHolderN(FakeProtoBase proto, int cmdId) {
                this.a = proto;
                this.cmdId = cmdId;
            }

            public int getCmdId() {
                return cmdId;
            }
        }

        public static final class FakeCommReqResp {
            public final FakeReqHolderM a;
            public final FakeRespHolderN b;
            public final String c;
            public final int d;
            public final int e;
            public final int f;

            public FakeCommReqResp(
                    String uri,
                    int type,
                    int reqCmdId,
                    int respCmdId,
                    FakeProtoBase req,
                    FakeProtoBase resp
            ) {
                this.c = uri;
                this.d = type;
                this.e = reqCmdId;
                this.f = respCmdId;
                this.a = new FakeReqHolderM(req, reqCmdId);
                this.b = new FakeRespHolderN(resp, respCmdId);
            }

            public String getUri() {
                return c;
            }

            public int getType() {
                return d;
            }

            public FakeReqHolderM getReqObj() {
                return a;
            }

            public FakeRespHolderN getRespObj() {
                return b;
            }
        }

        public static final class FakeCommReqRespBuilder {
            public FakeProtoBase a;
            public FakeProtoBase b;
            public String c;
            public int d;
            public int e;
            public int f;

            public FakeCommReqResp a() {
                return new FakeCommReqResp(c, d, e, f, a, b);
            }
        }

        public static abstract class FakeN1 {
            public abstract int getType();

            public abstract FakeCommReqResp getReqResp();
        }

        public static final class FakeObservedScene extends FakeN1 {
            private final FakeCommReqResp rr;

            public FakeObservedScene(FakeCommReqResp rr) {
                this.rr = rr;
            }

            @Override
            public int getType() {
                return rr.getType();
            }

            @Override
            public FakeCommReqResp getReqResp() {
                return rr;
            }
        }

        public static final class FakeD3Scene extends FakeN1 {
            private final FakeCommReqResp rr;
            private final Executor executor;
            private final FakeCallback callback;

            public FakeD3Scene(FakeCommReqResp rr, Executor executor, FakeCallback callback) {
                this.rr = rr;
                this.executor = executor;
                this.callback = callback;
            }

            @Override
            public int getType() {
                return rr.getType();
            }

            @Override
            public FakeCommReqResp getReqResp() {
                return rr;
            }

            void completeWithPayload(String largePayload) {
                if (rr.b != null && rr.b.a instanceof FakeWeChatProto) {
                    FakeWeChatProto resp = (FakeWeChatProto) rr.b.a;
                    FakeWeChatProto req = (rr.a != null && rr.a.a instanceof FakeWeChatProto)
                            ? (FakeWeChatProto) rr.a.a
                            : null;
                    if (req != null) {
                        resp.d = req.d;
                        resp.e = req.e;
                        resp.h = req.h;
                        resp.i = req.i;
                        resp.g = req.g;
                    }
                    resp.f = largePayload;
                }
                executor.execute(() -> callback.callback(0, 0, "", rr, this));
            }
        }

        public static final class FakeObfuscatedQueue implements FakeU0 {
            final Vector<FakeN1> g = new Vector<>();
            final Map<Integer, Set<FakeU0>> i = new HashMap<>();
            final AtomicInteger cancelCalls = new AtomicInteger(0);
            final AtomicInteger doSceneWithDelayCalls = new AtomicInteger(0);
            volatile int lastDelayArg = -1;
            volatile FakeCommReqResp lastDispatchedRr;
            volatile String responseJsonPayload = "";

            public void d(FakeN1 scene) {
                cancelCalls.incrementAndGet();
                throw new AssertionError("Fallback path must never invoke void cancel method d(n1)");
            }

            public boolean h(FakeN1 scene, int delay) {
                doSceneWithDelayCalls.incrementAndGet();
                lastDelayArg = delay;
                lastDispatchedRr = scene.getReqResp();
                g.add(scene);
                onSceneEnd(0, 0, "", scene);
                if (scene instanceof FakeD3Scene) {
                    ((FakeD3Scene) scene).completeWithPayload(responseJsonPayload);
                }
                return true;
            }

            @Override
            public void onSceneEnd(int errType, int errCode, String errMsg, FakeN1 scene) {
                Set<FakeU0> snapshot = new HashSet<>();
                synchronized (this.i) {
                    Set<FakeU0> specific = this.i.get(scene.getType());
                    if (specific != null) snapshot.addAll(specific);
                    Set<FakeU0> global = this.i.get(-1);
                    if (global != null) snapshot.addAll(global);
                }
                for (FakeU0 listener : snapshot) {
                    listener.onSceneEnd(errType, errCode, errMsg, scene);
                }
            }
        }
    }

    // ---- Test Cases ----

    @Test
    public void reflectiveRpcSerializerPrefersSemanticToJsonPreservesLargeStringsAndStripsInternalFields() throws Exception {
        String largeJson = buildLargeSearchJson(24_000);
        assertTrue("Fixture JSON must exceed 20 KB", largeJson.length() > 20_000);

        FakeSubProto sub = new FakeSubProto("Shenzhen", 755);
        sub.__initialProtobufBytes = new byte[]{0x0a, 0x0b};
        sub.__includeUnKnownField = true;

        FakeWeChatProto proto = new FakeWeChatProto();
        proto.d = "AI芯片";
        proto.e = 20;
        proto.f = largeJson;
        proto.g = sub;
        proto.h = 14;
        proto.i = "sess_8079";
        proto.__initialProtobufBytes = new byte[]{0x01, 0x02, 0x03};
        proto.__includeUnKnownField = true;

        String rpcSerialized = ReflectiveObjectSerializer.toRpcJsonString(proto);
        JSONObject rpcJson = new JSONObject(rpcSerialized);

        assertEquals("AI芯片", rpcJson.getString("Keyword"));
        assertEquals(20, rpcJson.getInt("Offset"));
        assertEquals(largeJson, rpcJson.getString("Json"));
        assertTrue(rpcJson.getString("Json").length() > 20_000);
        assertFalse("Obfuscated field names should not leak when toJSON() succeeds", rpcJson.has("d"));
        assertFalse(rpcJson.has("e"));
        assertFalse(rpcJson.has("f"));
        assertFalse(rpcJson.has("__initialProtobufBytes"));
        assertFalse(rpcJson.has("__includeUnKnownField"));

        JSONObject loc = rpcJson.getJSONObject("Location");
        assertEquals("Shenzhen", loc.getString("City"));
        assertEquals(755, loc.getInt("Code"));
        assertFalse(loc.has("__initialProtobufBytes"));
        assertFalse(loc.has("__includeUnKnownField"));

        // Default toJsonString caps strings at 4096 while toRpcJsonString retains 20 KB+ payloads
        JSONObject defaultJson = new JSONObject(ReflectiveObjectSerializer.toJsonString(proto));
        assertEquals(ReflectiveObjectSerializer.DEFAULT_MAX_STRING_LEN, defaultJson.getString("Json").length());

        // Plain POJO without toJSON() also strips protobuf internal noise fields
        JSONObject rawPojoJson = new JSONObject(
                ReflectiveObjectSerializer.toRpcJsonString(new FakeRawPojoWithoutToJson()));
        assertEquals("visible", rawPojoJson.getString("payload"));
        assertFalse(rawPojoJson.has("__initialProtobufBytes"));
        assertFalse(rawPojoJson.has("__includeUnKnownField"));
    }

    @Test
    public void observationRecordsBlueprintsAndBridgeCatalogSchemaRespectSafetyGuardrail() throws Exception {
        List<CaptureRecord> captured = new CopyOnWriteArrayList<>();
        CapturePipeline pipeline = createMemoryPipeline(captured);

        WeChatNetSceneAdapter adapter = new WeChatNetSceneAdapter(true);
        List<RpcQueueAdapter> adapters = Collections.singletonList(adapter);
        GenericRpcSceneProbe probe = new GenericRpcSceneProbe(adapters);
        HostClientRegistry registry = new HostClientRegistry();

        RunCgiEnv.FakeObfuscatedQueue queue = new RunCgiEnv.FakeObfuscatedQueue();
        probe.addRootProvider(ctx -> Collections.singletonList(
                new ObjectGraphScanner.NamedRoot("obf-queue-8079", queue)));

        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.tencent.mm", "com.tencent.mm");
        NetworkProbe.AttachResult attach = probe.scanAndAttach(ctx, pipeline, registry);
        assertEquals(1, attach.discoveredClients);
        assertEquals(1, attach.newlyAttachedClients);

        // 1. Observe a safe read-only search CGI and an unsafe message-send CGI
        FakeWeChatProto safeReq = buildTemplateRequestProto("初始词", 0, 14, "sess_tpl_8079", "Shenzhen", 755);
        FakeWeChatProto safeResp = new FakeWeChatProto();
        safeResp.f = "{\"data\":[{\"items\":[{\"title\":\"观测文章\"}]}]}";
        RunCgiEnv.FakeCommReqResp safeRr = new RunCgiEnv.FakeCommReqResp(
                "/cgi-bin/micromsg-bin/mmwebsearch", 719, 1001, 2001, safeReq, safeResp);
        queue.onSceneEnd(0, 0, "", new RunCgiEnv.FakeObservedScene(safeRr));

        FakeWeChatProto unsafeReq = buildTemplateRequestProto("hello", 0, 1, "sess_unsafe", "Beijing", 10);
        FakeWeChatProto unsafeResp = new FakeWeChatProto();
        RunCgiEnv.FakeCommReqResp unsafeRr = new RunCgiEnv.FakeCommReqResp(
                "/cgi-bin/micromsg-bin/newsendmsg", 522, 1002, 2002, unsafeReq, unsafeResp);
        queue.onSceneEnd(0, 0, "", new RunCgiEnv.FakeObservedScene(unsafeRr));

        assertEquals(2, captured.size());
        assertEquals(2, adapter.getBlueprintCount());

        WeChatNetSceneAdapter.CgiBlueprint safeBp = adapter.getBlueprintByUri("/cgi-bin/micromsg-bin/mmwebsearch");
        assertNotNull(safeBp);
        assertEquals(719, safeBp.sceneType);
        assertEquals(1001, safeBp.reqCmdId);
        assertEquals(2001, safeBp.respCmdId);
        assertEquals(FakeWeChatProto.class, safeBp.reqProtoClass);
        assertEquals(FakeWeChatProto.class, safeBp.respProtoClass);
        assertEquals(RunCgiEnv.FakeCommReqResp.class, safeBp.commReqRespClass);
        assertTrue(safeBp.hasTemplate());
        assertNotNull(safeBp.templateReqBytes);
        assertTrue(safeBp.templateReqBytes.length > 0);

        WeChatNetSceneAdapter.CgiBlueprint unsafeBp = adapter.getBlueprintByUri("/cgi-bin/micromsg-bin/newsendmsg");
        assertNotNull(unsafeBp);
        assertFalse("Unsafe CGI must never cache executable template bytes", unsafeBp.hasTemplate());

        // 2. Verify adapter.exportRpcCatalog() and adapter.describeRpcSchema()
        JSONArray catalog = adapter.exportRpcCatalog();
        assertEquals(2, catalog.length());
        JSONObject safeCatEntry = findByUri(catalog, "/cgi-bin/micromsg-bin/mmwebsearch");
        JSONObject unsafeCatEntry = findByUri(catalog, "/cgi-bin/micromsg-bin/newsendmsg");
        assertNotNull(safeCatEntry);
        assertNotNull(unsafeCatEntry);
        assertFalse(safeCatEntry.getBoolean("unsafe"));
        assertTrue(safeCatEntry.getBoolean("has_template"));
        assertEquals(FakeWeChatProto.class.getName(), safeCatEntry.getString("req_proto_class"));
        assertEquals(FakeWeChatProto.class.getName(), safeCatEntry.getString("resp_proto_class"));
        assertTrue(unsafeCatEntry.getBoolean("unsafe"));
        assertFalse(unsafeCatEntry.getBoolean("has_template"));

        JSONObject safeSchema = adapter.describeRpcSchema("/cgi-bin/micromsg-bin/mmwebsearch", 719);
        assertNotNull(safeSchema);
        assertFalse(safeSchema.getBoolean("unsafe"));
        assertTrue(safeSchema.getBoolean("has_template"));
        Map<String, String> fieldToObf = extractFieldMap(safeSchema.getJSONArray("fields"));
        assertEquals("d", fieldToObf.get("Keyword"));
        assertEquals("e", fieldToObf.get("Offset"));
        assertEquals("f", fieldToObf.get("Json"));
        assertEquals("g", fieldToObf.get("Location"));
        assertEquals("h", fieldToObf.get("Scene"));
        assertEquals("i", fieldToObf.get("SessionId"));

        JSONObject unsafeSchema = adapter.describeRpcSchema("/cgi-bin/micromsg-bin/newsendmsg", 522);
        assertNotNull(unsafeSchema);
        assertTrue(unsafeSchema.getBoolean("blocked"));
        assertTrue(unsafeSchema.getBoolean("unsafe"));
        assertTrue(unsafeSchema.getString("error").startsWith("blocked-unsafe-rpc:"));

        // 3. Verify HostBridgeServer ping / rpc_catalog / rpc_schema over loopback JSON-RPC
        File capDir = tempFolder.newFolder("wechat_rpc_bridge");
        CompositeProtocolExecutor composite = new CompositeProtocolExecutor(new RpcProtocolExecutor(adapters));
        HostBridgeServer server = new HostBridgeServer(
                capDir,
                "com.tencent.mm",
                registry,
                composite,
                ctx,
                SettledEndpointRegistry.forCaptureDir(capDir)
        );
        assertTrue(server.start());
        try {
            int port = server.getPort();
            String token = server.getAuthToken();

            JSONObject ping = rpc(port, new JSONObject().put("token", token).put("action", "ping"));
            assertTrue(ping.getBoolean("ok"));
            assertEquals(2, ping.getInt("rpc_blueprints"));

            JSONObject allCat = rpc(port, new JSONObject().put("token", token).put("action", "rpc_catalog"));
            assertTrue(allCat.getBoolean("ok"));
            assertEquals(2, allCat.getInt("count"));
            assertEquals(1, allCat.getInt("read_only_count"));
            JSONObject bridgeUnsafe = findByUri(allCat.getJSONArray("blueprints"), "/cgi-bin/micromsg-bin/newsendmsg");
            assertNotNull(bridgeUnsafe);
            assertTrue(bridgeUnsafe.getBoolean("unsafe"));

            JSONObject roCat = rpc(port, new JSONObject()
                    .put("token", token)
                    .put("action", "rpc_catalog")
                    .put("read_only_only", true));
            assertTrue(roCat.getBoolean("ok"));
            assertEquals(1, roCat.getInt("count"));
            assertEquals(1, roCat.getInt("read_only_count"));
            assertEquals(
                    "/cgi-bin/micromsg-bin/mmwebsearch",
                    roCat.getJSONArray("blueprints").getJSONObject(0).getString("uri")
            );

            JSONObject bridgeSafeSchema = rpc(port, new JSONObject()
                    .put("token", token)
                    .put("action", "rpc_schema")
                    .put("uri", "/cgi-bin/micromsg-bin/mmwebsearch")
                    .put("scene_type", 719));
            assertTrue(bridgeSafeSchema.getBoolean("ok"));
            JSONObject innerSchema = bridgeSafeSchema.getJSONObject("schema");
            assertFalse(innerSchema.getBoolean("unsafe"));
            assertEquals("d", extractFieldMap(innerSchema.getJSONArray("fields")).get("Keyword"));

            JSONObject bridgeUnsafeSchema = rpc(port, new JSONObject()
                    .put("token", token)
                    .put("action", "rpc_schema")
                    .put("uri", "/cgi-bin/micromsg-bin/newsendmsg"));
            assertFalse(bridgeUnsafeSchema.getBoolean("ok"));
            assertTrue(bridgeUnsafeSchema.getString("error").startsWith("blocked-unsafe-rpc:"));
        } finally {
            server.stop();
        }
    }

    @Test
    public void executeReadOnlyRpcClonesTemplateAppliesSemanticOverridesViaRunCgiAndFallbackNeverInvokesCancel()
            throws Exception {
        String largeRespPayload = buildLargeSearchJson(24_000);
        assertTrue(largeRespPayload.length() > 20_000);

        // ---- Part 1: Generic RunCgi path ----
        RunCgiEnv.FakeRunCgi.reset();
        List<CaptureRecord> runCgiCaptured = new CopyOnWriteArrayList<>();
        WeChatNetSceneAdapter runCgiAdapter = new WeChatNetSceneAdapter(true);
        GenericRpcSceneProbe runCgiProbe = new GenericRpcSceneProbe(Collections.singletonList(runCgiAdapter));
        HostClientRegistry runCgiRegistry = new HostClientRegistry();

        RunCgiEnv.FakeObfuscatedQueue runCgiQueue = new RunCgiEnv.FakeObfuscatedQueue();
        RunCgiEnv.FakeRunCgi.activeQueue = runCgiQueue;
        RunCgiEnv.FakeRunCgi.responseJsonPayload = largeRespPayload;

        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.tencent.mm", "com.tencent.mm");
        assertTrue(runCgiProbe.attachQueue(runCgiQueue, ctx, createMemoryPipeline(runCgiCaptured), runCgiRegistry));

        // Passive observation records blueprint + templateReqBytes
        FakeWeChatProto tplProto = buildTemplateRequestProto("旧关键词", 0, 14, "sess_tpl_8079", "Shenzhen", 755);
        RunCgiEnv.FakeCommReqResp observedRr = new RunCgiEnv.FakeCommReqResp(
                "/cgi-bin/micromsg-bin/mmwebsearch", 719, 1001, 2001, tplProto, new FakeWeChatProto());
        runCgiQueue.onSceneEnd(0, 0, "", new RunCgiEnv.FakeObservedScene(observedRr));
        assertEquals(1, runCgiCaptured.size());

        // Execute via RunCgi overriding obfuscated fields by semantic names (and dotted nested path)
        ProtocolRequest runCgiReq = ProtocolRequest.builder()
                .preferredClient(HostClientRegistry.ClientType.RPC_QUEUE)
                .clientTag(WeChatNetSceneAdapter.ADAPTER_ID)
                .apiName("/cgi-bin/micromsg-bin/mmwebsearch")
                .body("{\"Keyword\":\"AI芯片\",\"Offset\":20,\"Location.City\":\"Shanghai\"}")
                .timeoutMs(3000)
                .build();
        ProtocolResponse runCgiResp = runCgiAdapter.executeReadOnlyRpc(runCgiQueue, runCgiReq, ctx);

        assertTrue("RunCgi execution failed: " + runCgiResp.error, runCgiResp.success);
        assertEquals(200, runCgiResp.statusCode);
        assertEquals("runcgi", runCgiResp.headers.get("X-Rpc-Mode"));
        assertEquals(1, RunCgiEnv.FakeRunCgi.callCount.get());
        assertEquals(0, runCgiQueue.cancelCalls.get());
        assertEquals("Bridge execution must not re-capture passively", 1, runCgiCaptured.size());

        // Verify cloned template preserved untouched fields and semantic overrides updated d/e/g.a
        RunCgiEnv.FakeCommReqResp sentRr = RunCgiEnv.FakeRunCgi.lastCommReqResp;
        assertNotNull(sentRr);
        assertEquals(719, sentRr.getType());
        assertEquals(1001, sentRr.e);
        assertEquals(2001, sentRr.f);
        FakeWeChatProto sentReq = (FakeWeChatProto) sentRr.a.a;
        assertEquals("AI芯片", sentReq.d);
        assertEquals(20, sentReq.e);
        assertEquals(14, sentReq.h);
        assertEquals("sess_tpl_8079", sentReq.i);
        assertNotNull(sentReq.g);
        assertEquals("Shanghai", sentReq.g.a);
        assertEquals(755, sentReq.g.b);

        // Verify full 20 KB+ response Json field is preserved without 4096 truncation
        JSONObject runCgiRespJson = new JSONObject(runCgiResp.body);
        assertEquals("AI芯片", runCgiRespJson.getString("Keyword"));
        assertEquals(20, runCgiRespJson.getInt("Offset"));
        assertEquals(largeRespPayload, runCgiRespJson.getString("Json"));
        assertTrue(runCgiRespJson.getString("Json").length() > 20_000);

        // ---- Part 2: d3 + obfuscated NetSceneQueue fallback path (void d(n1) cancel vs boolean h(n1, int) doScene) ----
        List<CaptureRecord> d3Captured = new CopyOnWriteArrayList<>();
        WeChatNetSceneAdapter d3Adapter = new WeChatNetSceneAdapter(true);
        GenericRpcSceneProbe d3Probe = new GenericRpcSceneProbe(Collections.singletonList(d3Adapter));
        HostClientRegistry d3Registry = new HostClientRegistry();

        D3FallbackEnv.FakeObfuscatedQueue d3Queue = new D3FallbackEnv.FakeObfuscatedQueue();
        d3Queue.responseJsonPayload = largeRespPayload;
        assertTrue(d3Probe.attachQueue(d3Queue, ctx, createMemoryPipeline(d3Captured), d3Registry));

        D3FallbackEnv.FakeCommReqResp d3ObservedRr = new D3FallbackEnv.FakeCommReqResp(
                "/cgi-bin/micromsg-bin/mmwebsearch",
                719,
                1001,
                2001,
                buildTemplateRequestProto("旧词", 0, 14, "sess_d3_tpl", "Guangzhou", 20),
                new FakeWeChatProto()
        );
        d3Queue.onSceneEnd(0, 0, "", new D3FallbackEnv.FakeObservedScene(d3ObservedRr));
        assertEquals(1, d3Captured.size());

        ProtocolRequest d3Req = ProtocolRequest.builder()
                .preferredClient(HostClientRegistry.ClientType.RPC_QUEUE)
                .clientTag(WeChatNetSceneAdapter.ADAPTER_ID)
                .apiName("/cgi-bin/micromsg-bin/mmwebsearch")
                .body("{\"Keyword\":\"量子计算\",\"Offset\":40}")
                .timeoutMs(3000)
                .build();
        ProtocolResponse d3Resp = d3Adapter.executeReadOnlyRpc(d3Queue, d3Req, ctx);

        assertTrue("d3 fallback execution failed: " + d3Resp.error, d3Resp.success);
        assertEquals(200, d3Resp.statusCode);
        assertEquals("d3-doscene", d3Resp.headers.get("X-Rpc-Mode"));
        assertEquals("void cancel d(n1) must NEVER be invoked", 0, d3Queue.cancelCalls.get());
        assertEquals("boolean h(n1, int) doScene must be invoked once", 1, d3Queue.doSceneWithDelayCalls.get());
        assertEquals(0, d3Queue.lastDelayArg);
        assertEquals(1, d3Captured.size());

        FakeWeChatProto d3SentReq = (FakeWeChatProto) d3Queue.lastDispatchedRr.a.a;
        assertEquals("量子计算", d3SentReq.d);
        assertEquals(40, d3SentReq.e);
        assertEquals(14, d3SentReq.h);
        assertEquals("sess_d3_tpl", d3SentReq.i);

        JSONObject d3RespJson = new JSONObject(d3Resp.body);
        assertEquals("量子计算", d3RespJson.getString("Keyword"));
        assertEquals(40, d3RespJson.getInt("Offset"));
        assertEquals(largeRespPayload, d3RespJson.getString("Json"));
    }

    @Test
    public void safetyGuardrailBlocksAllUnsafeOperationsInClassifierAndExecution() {
        RunCgiEnv.FakeRunCgi.reset();
        WeChatNetSceneAdapter adapter = new WeChatNetSceneAdapter(true);
        RunCgiEnv.FakeObfuscatedQueue queue = new RunCgiEnv.FakeObfuscatedQueue();
        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.tencent.mm", "com.tencent.mm");

        String[] unsafeUris = {
                "/cgi-bin/micromsg-bin/sendmsg",
                "/cgi-bin/micromsg-bin/mmsnscomment",
                "/cgi-bin/micromsg-bin/mmsnslike",
                "/cgi-bin/micromsg-bin/finderthumbup",
                "/cgi-bin/micromsg-bin/addfavor",
                "/cgi-bin/mmpay-bin/tenpay",
                "/cgi-bin/mmpay-bin/transferoperation",
                "/cgi-bin/micromsg-bin/newsync",
                "/cgi-bin/micromsg-bin/addcontact",
        };

        for (String uri : unsafeUris) {
            assertTrue("Expected unsafe URI to be classified unsafe: " + uri,
                    adapter.isUnsafeOperation(uri, 0));
            ProtocolRequest req = ProtocolRequest.builder()
                    .preferredClient(HostClientRegistry.ClientType.RPC_QUEUE)
                    .apiName(uri)
                    .body("{\"Keyword\":\"blocked\"}")
                    .timeoutMs(2000)
                    .build();
            ProtocolResponse resp = adapter.executeReadOnlyRpc(queue, req, ctx);
            assertFalse("Unsafe URI must be blocked: " + uri, resp.success);
            assertTrue("Unexpected error for " + uri + ": " + resp.error,
                    resp.error.startsWith("blocked-unsafe-rpc:"));
        }

        int[] unsafeTypes = {138, 237, 522, 681};
        for (int sceneType : unsafeTypes) {
            assertTrue("Expected unsafe sceneType to be classified unsafe: " + sceneType,
                    adapter.isUnsafeOperation("", sceneType));
            ProtocolRequest req = ProtocolRequest.builder()
                    .preferredClient(HostClientRegistry.ClientType.RPC_QUEUE)
                    .header("X-Rpc-Type", String.valueOf(sceneType))
                    .timeoutMs(2000)
                    .build();
            ProtocolResponse resp = adapter.executeReadOnlyRpc(queue, req, ctx);
            assertFalse(resp.success);
            assertTrue(resp.error.startsWith("blocked-unsafe-rpc:"));
        }

        // Verify safe read-only URIs are not falsely classified as unsafe
        assertFalse(adapter.isUnsafeOperation("/cgi-bin/micromsg-bin/mmwebsearch", 719));
        assertFalse(adapter.isUnsafeOperation("/cgi-bin/micromsg-bin/getprofile", 302));
        assertFalse(adapter.isUnsafeOperation("/cgi-bin/micromsg-bin/getappmsgext", 1882));

        assertEquals(0, RunCgiEnv.FakeRunCgi.callCount.get());
        assertEquals(0, queue.doSceneWithDelayCalls.get());
        assertEquals(0, queue.cancelCalls.get());
    }

    // ---- Test Helpers ----

    private static FakeWeChatProto buildTemplateRequestProto(
            String keyword,
            int offset,
            int scene,
            String sessionId,
            String city,
            int code
    ) {
        FakeWeChatProto p = new FakeWeChatProto();
        p.d = keyword;
        p.e = offset;
        p.h = scene;
        p.i = sessionId;
        p.g = new FakeSubProto(city, code);
        return p;
    }

    private static String buildLargeSearchJson(int minChars) {
        StringBuilder sb = new StringBuilder(minChars + 256);
        sb.append("{\"data\":[{\"items\":[");
        int idx = 0;
        while (sb.length() < minChars) {
            if (idx > 0) {
                sb.append(',');
            }
            sb.append("{\"title\":\"文章").append(idx)
                    .append("\",\"docUrl\":\"https://mp.weixin.qq.com/s/item_").append(idx)
                    .append("\",\"snippet\":\"长文本搜索摘要内容用于验证超过4096字节不被截断_")
                    .append(idx).append("\"}");
            idx++;
        }
        sb.append("]}]}");
        return sb.toString();
    }

    private static CapturePipeline createMemoryPipeline(List<CaptureRecord> sinkList) {
        CaptureSink memSink = new CaptureSink() {
            @Override
            public boolean offer(CaptureRecord record) {
                sinkList.add(record);
                return true;
            }

            @Override
            public void flush(long timeoutMs) {
            }

            @Override
            public void close() {
            }
        };
        return new CapturePipeline(
                new TrafficNoiseFilter(),
                new PreciseRedundancySampler(),
                null,
                CaptureRecordProcessor.PASSTHROUGH,
                memSink
        );
    }

    private static JSONObject findByUri(JSONArray arr, String uri) {
        for (int i = 0; i < arr.length(); i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj != null && uri.equals(obj.optString("uri", ""))) {
                return obj;
            }
        }
        return null;
    }

    private static Map<String, String> extractFieldMap(JSONArray fieldsArr) {
        Map<String, String> map = new HashMap<>();
        for (int i = 0; i < fieldsArr.length(); i++) {
            JSONObject obj = fieldsArr.optJSONObject(i);
            if (obj != null) {
                map.put(obj.optString("name", ""), obj.optString("obfuscated_field", ""));
            }
        }
        return map;
    }

    private static JSONObject rpc(int port, JSONObject req) throws Exception {
        try (Socket sock = new Socket("127.0.0.1", port)) {
            sock.setSoTimeout(5000);
            OutputStream out = sock.getOutputStream();
            out.write((req.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
            String line = br.readLine();
            return new JSONObject(line);
        }
    }
}
