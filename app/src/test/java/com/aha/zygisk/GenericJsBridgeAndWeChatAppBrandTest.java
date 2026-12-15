package com.aha.zygisk;

import com.aha.zygisk.bridge.HostClientRegistry;
import com.aha.zygisk.capture.AuthSnapshotVault;
import com.aha.zygisk.capture.CapturePipeline;
import com.aha.zygisk.capture.CaptureRecord;
import com.aha.zygisk.capture.CaptureRecordProcessor;
import com.aha.zygisk.capture.CaptureSink;
import com.aha.zygisk.capture.PreciseRedundancySampler;
import com.aha.zygisk.capture.TrafficNoiseFilter;
import com.aha.zygisk.probe.GenericJsBridgeProbe;
import com.aha.zygisk.probe.NetworkProbe;
import com.aha.zygisk.probe.jsbridge.WeChatAppBrandAdapter;
import com.aha.zygisk.runtime.AppRuntimeContext;
import com.aha.zygisk.runtime.ObjectGraphScanner;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class GenericJsBridgeAndWeChatAppBrandTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    public interface IRequestCallback {
        void onHeadersReceived(Map<String, String> headers);

        void onSuccess(int statusCode, Map<String, String> headers, String body);

        void onFail(String errMsg);
    }

    public interface IAppBrandJsApi {
        void invoke(FakeAppBrandComponent component, JSONObject params, IRequestCallback callback);
    }

    public static final class FakeAppBrandComponent {
        private final String appId;
        private final String brandName;
        private Map<String, IAppBrandJsApi> jsApiMap = new HashMap<>();

        FakeAppBrandComponent(String appId, String brandName) {
            this.appId = appId;
            this.brandName = brandName;
            this.jsApiMap.put("createRequestTask", (comp, params, cb) -> {
                String url = params.optString("url", "");
                if (url.contains("/boom")) {
                    throw new IllegalStateException("simulated-jsapi-failure");
                }
                Map<String, String> respHdrs = new LinkedHashMap<>();
                respHdrs.put("Content-Type", "application/json");
                respHdrs.put("Set-Cookie", "mini_sess=" + comp.getAppId() + "; Path=/");
                cb.onHeadersReceived(respHdrs);
                cb.onSuccess(200, respHdrs, "{\"ok\":true,\"from\":\"" + comp.getAppId() + "\"}");
            });
            this.jsApiMap.put("operateRequestTask", (comp, params, cb) -> {
                // No-op for abort/control
            });
        }

        public String getAppId() {
            return appId;
        }

        public String getBrandName() {
            return brandName;
        }

        public void invokeRequest(JSONObject params, IRequestCallback callback) {
            IAppBrandJsApi api = jsApiMap.get("createRequestTask");
            api.invoke(this, params, callback);
        }
    }

    @Test
    public void skipsScanningWithZeroOverheadWhenEnvironmentAbsent() {
        GenericJsBridgeProbe probe = new GenericJsBridgeProbe(
                Collections.singletonList(new WeChatAppBrandAdapter(false)));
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
    public void capturesConcurrentMiniAppsWithSubAppIsolationAndFailOpenSafety() throws Exception {
        File capDir = tempFolder.newFolder("appbrand_cap");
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

        AuthSnapshotVault vault = new AuthSnapshotVault(
                new File(capDir, AuthSnapshotVault.FILENAME),
                "com.tencent.mm",
                "8.0.79",
                2800L,
                1797200000000L,
                0L,
                0L,
                System::currentTimeMillis
        );
        CapturePipeline pipeline = new CapturePipeline(
                new TrafficNoiseFilter(),
                new PreciseRedundancySampler(),
                null,
                CaptureRecordProcessor.PASSTHROUGH,
                memSink
        );
        pipeline.setAuthVault(vault);

        List<String> observedSubApps = new CopyOnWriteArrayList<>();
        GenericJsBridgeProbe probe = new GenericJsBridgeProbe(
                Collections.singletonList(new WeChatAppBrandAdapter(true)));
        probe.setSubAppObserver(observedSubApps::add);

        FakeAppBrandComponent miniA = new FakeAppBrandComponent("wx1111111111111111", "ShopMini");
        FakeAppBrandComponent miniB = new FakeAppBrandComponent("wx2222222222222222", "NewsMini");
        List<FakeAppBrandComponent> holder = new ArrayList<>();
        holder.add(miniA);
        holder.add(miniB);
        probe.addRootProvider(ctx -> Collections.singletonList(
                new ObjectGraphScanner.NamedRoot("test-miniapps", holder)));

        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.tencent.mm:appbrand1", "com.tencent.mm");
        NetworkProbe.AttachResult res = probe.scanAndAttach(ctx, pipeline, new HostClientRegistry());
        assertEquals(2, res.discoveredClients);
        assertEquals(2, res.newlyAttachedClients);
        assertTrue(observedSubApps.contains("wx1111111111111111"));
        assertTrue(observedSubApps.contains("wx2222222222222222"));

        // Execute plaintext MiniApp requests for both sub-apps against the SAME host with distinct tokens
        JSONObject reqA = new JSONObject()
                .put("url", "https://api.miniapp.test/v1/catalog")
                .put("method", "POST")
                .put("header", new JSONObject()
                        .put("Authorization", "Bearer mini-token-A")
                        .put("Content-Type", "application/json"))
                .put("data", "{\"cat\":\"books\"}");
        JSONObject reqB = new JSONObject()
                .put("url", "https://api.miniapp.test/v1/headlines")
                .put("method", "GET")
                .put("header", new JSONObject().put("Authorization", "Bearer mini-token-B"));

        List<String> callbackBodies = new ArrayList<>();
        IRequestCallback noopCb = new IRequestCallback() {
            @Override
            public void onHeadersReceived(Map<String, String> headers) {}

            @Override
            public void onSuccess(int statusCode, Map<String, String> headers, String body) {
                callbackBodies.add(body);
            }

            @Override
            public void onFail(String errMsg) {}
        };

        miniA.invokeRequest(reqA, noopCb);
        miniB.invokeRequest(reqB, noopCb);

        assertEquals(2, callbackBodies.size());
        assertEquals(2, captured.size());

        CaptureRecord recA = captured.get(0);
        assertEquals("appbrand-jsapi", recA.stack);
        assertEquals("wx1111111111111111", recA.subAppId);
        assertEquals("ShopMini", recA.subAppName);
        assertEquals("POST", recA.method);
        assertEquals("https://api.miniapp.test/v1/catalog", recA.url);
        assertEquals("{\"cat\":\"books\"}", recA.requestBody);
        assertEquals(200, recA.statusCode);
        assertTrue(recA.responseBody.contains("wx1111111111111111"));

        CaptureRecord recB = captured.get(1);
        assertEquals("wx2222222222222222", recB.subAppId);
        assertEquals("NewsMini", recB.subAppName);
        assertEquals("GET", recB.method);

        // Verify AuthSnapshotVault strictly isolated miniA & miniB tokens under api.miniapp.test.sub_apps
        vault.flushNow();
        JSONObject snap = new JSONObject(readFileUtf8(vault.getSnapshotFile()));
        JSONObject subApps = snap.getJSONObject("hosts").getJSONObject("api.miniapp.test").getJSONObject("sub_apps");
        assertEquals("Bearer mini-token-A",
                subApps.getJSONObject("wx1111111111111111").getJSONObject("headers").getString("Authorization"));
        assertEquals("Bearer mini-token-B",
                subApps.getJSONObject("wx2222222222222222").getJSONObject("headers").getString("Authorization"));

        // Fail-open: host JsApi exception propagates cleanly untouched
        try {
            miniA.invokeRequest(new JSONObject().put("url", "https://api.miniapp.test/boom"), noopCb);
            fail("Expected simulated JsApi exception to propagate");
        } catch (IllegalStateException expected) {
            assertEquals("simulated-jsapi-failure", expected.getMessage());
        }
    }

    // ---- WeChat 8.0.79 obfuscated AppBrandComponent (jsapi.l / m / k / j / l0 / p5) doubles ----

    public interface ObfProceedCbJ {
        void a();

        void b(String err);
    }

    public interface ObfJsRuntimeB0 {}

    public static abstract class ObfJsApiBaseH {
        String d;

        ObfJsApiBaseH(String name) {
            this.d = name;
        }

        public String k() {
            return d;
        }
    }

    public static final class ObfJsApiL0 extends ObfJsApiBaseH {
        ObfJsApiL0(String name) {
            super(name);
        }
    }

    public static final class ObfJsApiEventP5 extends ObfJsApiBaseH {
        String f;
        Map<String, Object> g;

        ObfJsApiEventP5(String name, String jsonPayload, Map<String, Object> mapPayload) {
            super(name);
            this.f = jsonPayload;
            this.g = mapPayload;
        }

        public String o() {
            return f != null ? f : (g != null ? new JSONObject(g).toString() : "");
        }
    }

    public interface ObfInterceptorK {
        void a(ObfJsApiL0 jsApi, String data, String privateData, int cbId, String ret);

        void b(ObfJsApiEventP5 event, ObfJsRuntimeB0 jsRuntime, ObfProceedCbJ cb);

        boolean c(ObfJsApiL0 jsApi, String data, String privateData, int cbId, ObfProceedCbJ cb);

        void d(int cbId, String result);
    }

    public static final class ObfInitConfig {
        public final String appId;
        public final String brandName;

        ObfInitConfig(String appId, String brandName) {
            this.appId = appId;
            this.brandName = brandName;
        }
    }

    public static final class ObfRuntimeContainerHost {
        private final ObfInitConfig initConfig;

        ObfRuntimeContainerHost(String appId, String brandName) {
            this.initConfig = new ObfInitConfig(appId, brandName);
        }

        public ObfInitConfig getInitConfig() {
            return initConfig;
        }
    }

    /**
     * Deliberately avoids "AppBrand" in its class name to verify purely structural discovery via
     * {@code getAppId()} + 4-method {@code Interceptor} interface ({@code getInterceptor()}).
     */
    public static final class ObfuscatedJsApiComponentM {
        private final String appId;
        private final ObfRuntimeContainerHost runtime;
        private ObfInterceptorK h;
        private final ObfJsRuntimeB0 jsRuntime = new ObfJsRuntimeB0() {};

        ObfuscatedJsApiComponentM(String appId, String brandName, ObfInterceptorK initialInterceptor) {
            this.appId = appId;
            this.runtime = new ObfRuntimeContainerHost(appId, brandName);
            this.h = initialInterceptor;
        }

        public String getAppId() {
            return appId;
        }

        public ObfRuntimeContainerHost getRuntime() {
            return runtime;
        }

        public ObfInterceptorK getInterceptor() {
            return h;
        }

        public void setInterceptor(ObfInterceptorK interceptor) {
            this.h = interceptor;
        }

        public boolean invokeJsApi(
                ObfJsApiL0 api,
                String dataJson,
                int cbId,
                String syncRetJson,
                ObfProceedCbJ proceedCb
        ) {
            ObfInterceptorK cur = this.h;
            if (cur != null && cur.c(api, dataJson, "", cbId, proceedCb)) {
                return true;
            }
            if (cur != null) {
                cur.a(api, dataJson, "", cbId, syncRetJson);
            }
            return false;
        }

        public void emitCallback(int cbId, String resultJson) {
            ObfInterceptorK cur = this.h;
            if (cur != null) {
                cur.d(cbId, resultJson);
            }
        }

        public void dispatchEvent(ObfJsApiEventP5 event, ObfProceedCbJ proceedCb) {
            ObfInterceptorK cur = this.h;
            if (cur != null) {
                cur.b(event, jsRuntime, proceedCb);
            } else {
                proceedCb.a();
            }
        }
    }

    @Test
    public void capturesObfuscated8079InterceptorWithNullOriginalWithoutBlocking() throws Exception {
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

        List<String> observedSubApps = new CopyOnWriteArrayList<>();
        GenericJsBridgeProbe probe = new GenericJsBridgeProbe(
                Collections.singletonList(new WeChatAppBrandAdapter(true)));
        probe.setSubAppObserver(observedSubApps::add);

        // Original interceptor is null (pre-warmed or default AppBrandComponentImpl)
        ObfuscatedJsApiComponentM comp = new ObfuscatedJsApiComponentM("wx8079000000000001", "WeChatShop8079", null);
        probe.addRootProvider(ctx -> Collections.singletonList(
                new ObjectGraphScanner.NamedRoot("obf-root", comp)));

        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.tencent.mm:appbrand0", "com.tencent.mm");
        NetworkProbe.AttachResult res = probe.scanAndAttach(ctx, pipeline, new HostClientRegistry());
        assertEquals(1, res.discoveredClients);
        assertEquals(1, res.newlyAttachedClients);
        assertNotNull(comp.getInterceptor());
        assertTrue(observedSubApps.contains("wx8079000000000001"));

        // Second scan while proxy is still installed must be idempotent (0 newly attached)
        NetworkProbe.AttachResult res2 = probe.scanAndAttach(ctx, pipeline, new HostClientRegistry());
        assertEquals(0, res2.newlyAttachedClients);

        // Simulate wx.request: preInvoke has NO requestTaskId; postInvoke returns requestTaskId="7"
        ObfJsApiL0 createReqApi = new ObfJsApiL0("createRequestTask");
        String reqJson = new JSONObject()
                .put("url", "https://api.shop8079.test/v2/items")
                .put("method", "POST")
                .put("header", new JSONObject()
                        .put("Authorization", "Bearer tok-8079")
                        .put("Content-Type", "application/json"))
                .put("data", "{\"sku\":42}")
                .toString();
        String postRetJson = new JSONObject()
                .put("requestTaskId", "7")
                .put("errMsg", "createRequestTask:ok")
                .toString();

        AtomicBoolean preInvokeProceedCalled = new AtomicBoolean(false);
        boolean blocked = comp.invokeJsApi(createReqApi, reqJson, 101, postRetJson, new ObfProceedCbJ() {
            @Override
            public void a() {
                preInvokeProceedCalled.set(true);
            }

            @Override
            public void b(String err) {}
        });
        assertFalse("Null original interceptor MUST return false from preInvoke to proceed normally", blocked);
        assertFalse("preInvoke passthrough must not double-invoke proceedCb", preInvokeProceedCalled.get());

        // Dispatch headersReceived (via Map g) then success (via String f) — both MUST invoke proceedCb.a()!
        AtomicInteger dispatchedProceedCount = new AtomicInteger(0);
        ObfProceedCbJ dispatchProceed = new ObfProceedCbJ() {
            @Override
            public void a() {
                dispatchedProceedCount.incrementAndGet();
            }

            @Override
            public void b(String err) {}
        };

        Map<String, Object> hdrMap = new LinkedHashMap<>();
        hdrMap.put("requestTaskId", "7");
        hdrMap.put("state", "headersReceived");
        Map<String, String> earlyHdrs = new LinkedHashMap<>();
        earlyHdrs.put("X-Trace-Id", "tr-8079");
        earlyHdrs.put("Content-Type", "application/json; charset=utf-8");
        hdrMap.put("header", earlyHdrs);
        comp.dispatchEvent(new ObfJsApiEventP5("onRequestTaskStateChange", null, hdrMap), dispatchProceed);

        String successJson = new JSONObject()
                .put("requestTaskId", "7")
                .put("state", "success")
                .put("statusCode", 200)
                .put("header", new JSONObject().put("X-Server", "edge-1"))
                .put("data", "{\"items\":[{\"id\":42,\"name\":\"coffee\"}]}")
                .toString();
        comp.dispatchEvent(new ObfJsApiEventP5("onRequestTaskStateChange", successJson, null), dispatchProceed);

        assertEquals("Both dispatched events must be released via proceedCb.a()", 2, dispatchedProceedCount.get());
        assertEquals(1, captured.size());

        CaptureRecord rec = captured.get(0);
        assertEquals("appbrand-jsapi", rec.stack);
        assertEquals("wx8079000000000001", rec.subAppId);
        assertEquals("WeChatShop8079", rec.subAppName);
        assertEquals("POST", rec.method);
        assertEquals("https://api.shop8079.test/v2/items", rec.url);
        assertEquals("{\"sku\":42}", rec.requestBody);
        assertEquals(200, rec.statusCode);
        assertEquals("tr-8079", rec.responseHeaders.get("X-Trace-Id"));
        assertEquals("edge-1", rec.responseHeaders.get("X-Server"));
        assertTrue(rec.responseBody.contains("\"coffee\""));
    }

    @Test
    public void delegatesNonNullObfuscated8079InterceptorAndRewrapsIfReplaced() throws Exception {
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

        AtomicInteger origPreCount = new AtomicInteger(0);
        AtomicInteger origPostCount = new AtomicInteger(0);
        AtomicInteger origCallbackCount = new AtomicInteger(0);
        AtomicInteger origDispatchCount = new AtomicInteger(0);

        ObfInterceptorK originalInterceptor = new ObfInterceptorK() {
            @Override
            public void a(ObfJsApiL0 jsApi, String data, String privateData, int cbId, String ret) {
                origPostCount.incrementAndGet();
            }

            @Override
            public void b(ObfJsApiEventP5 event, ObfJsRuntimeB0 jsRuntime, ObfProceedCbJ cb) {
                origDispatchCount.incrementAndGet();
                cb.a();
            }

            @Override
            public boolean c(ObfJsApiL0 jsApi, String data, String privateData, int cbId, ObfProceedCbJ cb) {
                origPreCount.incrementAndGet();
                return data != null && data.contains("/denied-by-host");
            }

            @Override
            public void d(int cbId, String result) {
                origCallbackCount.incrementAndGet();
            }
        };

        ObfuscatedJsApiComponentM comp = new ObfuscatedJsApiComponentM(
                "wx8079000000000002", "NewsMini8079", originalInterceptor);

        GenericJsBridgeProbe probe = new GenericJsBridgeProbe(
                Collections.singletonList(new WeChatAppBrandAdapter(true)));
        probe.addRootProvider(ctx -> Collections.singletonList(
                new ObjectGraphScanner.NamedRoot("obf-nonnull", comp)));

        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.tencent.mm:appbrand1", "com.tencent.mm");
        NetworkProbe.AttachResult attach = probe.scanAndAttach(ctx, pipeline, new HostClientRegistry());
        assertEquals(1, attach.newlyAttachedClients);

        ObfProceedCbJ noopProceed = new ObfProceedCbJ() {
            @Override
            public void a() {}

            @Override
            public void b(String err) {}
        };

        // 1. Original interceptor return value (true) is preserved verbatim
        boolean hostBlocked = comp.invokeJsApi(
                new ObfJsApiL0("createRequestTask"),
                "{\"url\":\"https://api.news.test/denied-by-host\"}",
                201,
                "",
                noopProceed
        );
        assertTrue("Original interceptor's true return value must be preserved", hostBlocked);
        assertEquals(1, origPreCount.get());

        // 2. Async createRequestTaskAsync binding requestTaskId via onCallback(cbId, resultJson)
        boolean asyncBlocked = comp.invokeJsApi(
                new ObfJsApiL0("createRequestTaskAsync"),
                "{\"url\":\"https://api.news.test/v1/feed\",\"method\":\"GET\"}",
                202,
                "{}",
                noopProceed
        );
        assertFalse(asyncBlocked);
        comp.emitCallback(202, "{\"requestTaskId\":\"async-9\",\"errMsg\":\"createRequestTaskAsync:ok\"}");
        assertEquals(1, origPostCount.get());
        assertEquals(1, origCallbackCount.get());

        AtomicInteger delivered = new AtomicInteger(0);
        comp.dispatchEvent(
                new ObfJsApiEventP5(
                        "onRequestTaskStateChange",
                        "{\"requestTaskId\":\"async-9\",\"state\":\"success\",\"statusCode\":200,\"data\":\"{\\\"list\\\":[1,2]}\"}",
                        null
                ),
                new ObfProceedCbJ() {
                    @Override
                    public void a() {
                        delivered.incrementAndGet();
                    }

                    @Override
                    public void b(String err) {}
                }
        );
        assertEquals(1, origDispatchCount.get());
        assertEquals(1, delivered.get());
        assertEquals(1, captured.size());
        assertEquals("https://api.news.test/v1/feed", captured.get(0).url);
        assertEquals("wx8079000000000002", captured.get(0).subAppId);

        // 3. Self-healing: if host replaces interceptor later via setInterceptor, rescan re-wraps cleanly
        comp.setInterceptor(originalInterceptor);
        NetworkProbe.AttachResult reattach = probe.scanAndAttach(ctx, pipeline, new HostClientRegistry());
        assertEquals(1, reattach.newlyAttachedClients);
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
