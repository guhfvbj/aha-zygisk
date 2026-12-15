package com.aha.zygisk;

import android.util.SparseArray;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;

import com.aha.zygisk.bridge.HostClientRegistry;
import com.aha.zygisk.capture.AuthSnapshotVault;
import com.aha.zygisk.capture.CapturePipeline;
import com.aha.zygisk.capture.CaptureRecord;
import com.aha.zygisk.capture.CaptureRecordProcessor;
import com.aha.zygisk.capture.CaptureSink;
import com.aha.zygisk.capture.PreciseRedundancySampler;
import com.aha.zygisk.capture.TrafficNoiseFilter;
import com.aha.zygisk.page.FakeAppBrandPageDoubles;
import com.aha.zygisk.probe.GenericJsBridgeProbe;
import com.aha.zygisk.probe.NetworkProbe;
import com.aha.zygisk.probe.jsbridge.AppBrandJsRuntimeObserver;
import com.aha.zygisk.probe.jsbridge.WeChatAppBrandAdapter;
import com.aha.zygisk.runtime.AppRuntimeContext;
import com.aha.zygisk.runtime.ObjectGraphScanner;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileInputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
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

        public ObfRuntimeContainerHost(String appId, String brandName) {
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

    // ---- WeChat 8.0.79 V8 JsRuntime (addJavascriptInterface + evaluateJavascript) doubles ----

    public static class FakeJsRuntime implements ObfJsRuntimeB0 {
        private final Map<String, Object> interfaces = new LinkedHashMap<>();
        private final AtomicInteger addInterfaceCalls = new AtomicInteger(0);
        private final AtomicInteger evaluateCalls = new AtomicInteger(0);
        private volatile String lastEvaluatedScript = "";
        private volatile String evalReturnValue;
        private volatile boolean destroyed;

        FakeJsRuntime(String evalReturnValue, boolean destroyed) {
            this.evalReturnValue = evalReturnValue;
            this.destroyed = destroyed;
        }

        public boolean isDestroyed() {
            return destroyed;
        }

        public void addJavascriptInterface(Object obj, String name) {
            addInterfaceCalls.incrementAndGet();
            interfaces.put(name, obj);
        }

        public void evaluateJavascript(String script, ValueCallback<String> callback) {
            evaluateCalls.incrementAndGet();
            lastEvaluatedScript = script != null ? script : "";
            if (callback != null && evalReturnValue != null) {
                callback.onReceiveValue(evalReturnValue);
            }
        }

        public Object getRegisteredInterface(String name) {
            return interfaces.get(name);
        }

        public int getAddInterfaceCalls() {
            return addInterfaceCalls.get();
        }

        public int getEvaluateCalls() {
            return evaluateCalls.get();
        }

        public String getLastEvaluatedScript() {
            return lastEvaluatedScript;
        }
    }

    public static final class FakeAppBrandService {
        private volatile String appId;
        private final ObfRuntimeContainerHost runtime;
        private ObfInterceptorK interceptor;
        private volatile Object jsRuntime;

        FakeAppBrandService(String appId, String brandName, Object jsRuntime) {
            this.appId = appId;
            this.runtime = new ObfRuntimeContainerHost(appId, brandName);
            this.jsRuntime = jsRuntime;
        }

        public String getAppId() {
            return appId;
        }

        public ObfRuntimeContainerHost getRuntime() {
            return runtime;
        }

        public ObfInterceptorK getInterceptor() {
            return interceptor;
        }

        public void setInterceptor(ObfInterceptorK interceptor) {
            this.interceptor = interceptor;
        }

        public Object getJsRuntime() {
            return jsRuntime;
        }

        public void setJsRuntime(Object jsRuntime) {
            this.jsRuntime = jsRuntime;
        }

        public boolean invokeJsApi(
                ObfJsApiL0 api,
                String dataJson,
                int cbId,
                String syncRetJson,
                ObfProceedCbJ proceedCb
        ) {
            ObfInterceptorK cur = this.interceptor;
            if (cur != null && cur.c(api, dataJson, "", cbId, proceedCb)) {
                return true;
            }
            if (cur != null) {
                cur.a(api, dataJson, "", cbId, syncRetJson);
            }
            return false;
        }
    }

    @Test
    public void attachesV8JsRuntimeBridgeIdempotentlyAndCapturesPlaintextExchangeWithSubAppAuthVault() throws Exception {
        File capDir = tempFolder.newFolder("appbrand_v8_cap");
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
                3200L,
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
        WeChatAppBrandAdapter adapter = new WeChatAppBrandAdapter(true);
        GenericJsBridgeProbe probe = new GenericJsBridgeProbe(Collections.singletonList(adapter));
        probe.setSubAppObserver(observedSubApps::add);

        FakeJsRuntime jsRuntime = new FakeJsRuntime("\"installed:wx\"", false);
        FakeAppBrandService service = new FakeAppBrandService(
                "wx53552447d55d6a2d", "V8MiniShop", jsRuntime);
        probe.addRootProvider(ctx -> Collections.singletonList(
                new ObjectGraphScanner.NamedRoot("v8-service", service)));

        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.tencent.mm:appbrand0", "com.tencent.mm");
        NetworkProbe.AttachResult res = probe.scanAndAttach(ctx, pipeline, new HostClientRegistry());
        assertEquals(1, res.discoveredClients);
        assertEquals(1, res.newlyAttachedClients);
        assertEquals(1, jsRuntime.getAddInterfaceCalls());
        assertEquals(1, jsRuntime.getEvaluateCalls());
        assertEquals(1, adapter.getJsRuntimeAttachedCount());
        assertTrue(jsRuntime.getLastEvaluatedScript().contains(AppBrandJsRuntimeObserver.JS_BRIDGE_NAME));
        assertTrue(jsRuntime.getLastEvaluatedScript().contains("__ahaNetHooked"));
        assertTrue(probe.getLastScanSummary().contains("jsRuntimeAttached=1/jsCaptured=0"));

        // Verify bridge class and annotated methods are public + carry @JavascriptInterface
        Object bridgeObj = jsRuntime.getRegisteredInterface(AppBrandJsRuntimeObserver.JS_BRIDGE_NAME);
        assertNotNull(bridgeObj);
        assertTrue("Bridge class must be public for V8 registerJavaMethod",
                Modifier.isPublic(bridgeObj.getClass().getModifiers()));
        Method onExchangeMethod = bridgeObj.getClass().getMethod("onExchange", String.class);
        Method onDiagMethod = bridgeObj.getClass().getMethod("onDiag", String.class);
        assertTrue(Modifier.isPublic(onExchangeMethod.getModifiers()));
        assertTrue(Modifier.isPublic(onDiagMethod.getModifiers()));
        assertTrue(onExchangeMethod.isAnnotationPresent(JavascriptInterface.class));
        assertTrue(onDiagMethod.isAnnotationPresent(JavascriptInterface.class));

        // Second scan must be strictly idempotent (no duplicate addJavascriptInterface / evaluateJavascript)
        NetworkProbe.AttachResult res2 = probe.scanAndAttach(ctx, pipeline, new HostClientRegistry());
        assertEquals(0, res2.newlyAttachedClients);
        assertEquals(1, jsRuntime.getAddInterfaceCalls());
        assertEquals(1, jsRuntime.getEvaluateCalls());

        // Deliver a plaintext HTTP exchange through the registered @JavascriptInterface bridge
        JSONObject exchangePayload = new JSONObject()
                .put("source", "wx.request")
                .put("url", "https://api.v8mini.test/v3/orders?scene=home")
                .put("method", "POST")
                .put("requestHeaders", new JSONObject()
                        .put("Authorization", "Bearer v8-secret-token")
                        .put("Content-Type", "application/json"))
                .put("requestBody", "{\"tab\":\"recent\"}")
                .put("statusCode", 200)
                .put("responseHeaders", new JSONObject()
                        .put("Content-Type", "application/json; charset=utf-8")
                        .put("Set-Cookie", "v8_sid=abc999; Path=/"))
                .put("responseBody", "{\"code\":0,\"orders\":[{\"id\":\"o-1\"}]}")
                .put("durationMs", 43)
                .put("errMsg", "request:ok")
                .put("failed", false);
        onExchangeMethod.invoke(bridgeObj, exchangePayload.toString());

        assertEquals(1, captured.size());
        assertEquals(1L, adapter.getJsCapturedExchangeCount());
        assertTrue(probe.getLastScanSummary().contains("jsRuntimeAttached=1/jsCaptured=1"));
        assertTrue(observedSubApps.contains("wx53552447d55d6a2d"));

        CaptureRecord rec = captured.get(0);
        assertEquals("appbrand-jsapi", rec.stack);
        assertEquals("wx53552447d55d6a2d", rec.subAppId);
        assertEquals("V8MiniShop", rec.subAppName);
        assertEquals("POST", rec.method);
        assertEquals("https://api.v8mini.test/v3/orders?scene=home", rec.url);
        assertEquals("Bearer v8-secret-token", rec.requestHeaders.get("Authorization"));
        assertEquals("{\"tab\":\"recent\"}", rec.requestBody);
        assertEquals(200, rec.statusCode);
        assertEquals("application/json; charset=utf-8", rec.responseContentType);
        assertTrue(rec.responseBody.contains("\"o-1\""));
        assertEquals(43L, rec.durationMs);
        assertEquals("", rec.error);
        assertFalse(rec.responseBodyTruncated);

        // Verify AuthSnapshotVault isolated this MiniApp's auth header under hosts.<host>.sub_apps.<appId>
        vault.flushNow();
        JSONObject snap = new JSONObject(readFileUtf8(vault.getSnapshotFile()));
        JSONObject subBucket = snap.getJSONObject("hosts")
                .getJSONObject("api.v8mini.test")
                .getJSONObject("sub_apps")
                .getJSONObject("wx53552447d55d6a2d");
        assertEquals("Bearer v8-secret-token", subBucket.getJSONObject("headers").getString("Authorization"));

        // Verify failure & truncation propagation and tightened errMsg handling (:ok never treated as error)
        JSONObject failedTruncatedPayload = new JSONObject()
                .put("source", "wx.request")
                .put("url", "https://api.v8mini.test/v3/export")
                .put("method", "GET")
                .put("statusCode", 502)
                .put("responseBody", "partial-body")
                .put("responseTruncated", true)
                .put("failed", true)
                .put("error", "request:fail timeout");
        onExchangeMethod.invoke(bridgeObj, failedTruncatedPayload.toString());

        assertEquals(2, captured.size());
        CaptureRecord errRec = captured.get(1);
        assertEquals(502, errRec.statusCode);
        assertEquals("request:fail timeout", errRec.error);
        assertTrue(errRec.responseBodyTruncated);

        // Non-failure custom errMsg must not be misclassified as failure
        JSONObject okCustomPayload = new JSONObject()
                .put("source", "wx.request")
                .put("url", "https://api.v8mini.test/v3/status")
                .put("method", "GET")
                .put("statusCode", 200)
                .put("errMsg", "request:queued")
                .put("responseBody", "{\"ready\":true}");
        onExchangeMethod.invoke(bridgeObj, okCustomPayload.toString());
        assertEquals(3, captured.size());
        assertEquals("", captured.get(2).error);

        // Verify onDiag is strictly fail-open and bounded
        for (int i = 0; i < 20; i++) {
            onDiagMethod.invoke(bridgeObj, "diag-sample-" + i);
        }
        assertTrue(adapter.getJsRuntimeObserver().getDiagLogCount() >= AppBrandJsRuntimeObserver.MAX_DIAG_LOGS);
    }

    @Test
    public void triggersLateV8JsRuntimeAttachOnFirstPreInvokeAndSkipsDestroyedOrNoWxRuntimes() throws Exception {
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

        WeChatAppBrandAdapter adapter = new WeChatAppBrandAdapter(true);
        GenericJsBridgeProbe probe = new GenericJsBridgeProbe(Collections.singletonList(adapter));

        // 1. Service initially has null JsRuntime during first scan; Interceptor wraps first
        FakeAppBrandService service = new FakeAppBrandService("wx8079late00000001", "LateV8Mini", null);
        // 2. Destroyed runtime and rendering-layer "no-wx" runtime must not remain counted as attached
        FakeJsRuntime destroyedRt = new FakeJsRuntime("\"installed:wx\"", true);
        FakeAppBrandService destroyedComp = new FakeAppBrandService("wx8079dead00000001", "DeadMini", destroyedRt);
        FakeJsRuntime pageWebViewRt = new FakeJsRuntime("\"no-wx\"", false);
        FakeAppBrandService pageComp = new FakeAppBrandService("wx8079page00000001", "PageMini", pageWebViewRt);

        List<Object> holder = new ArrayList<>();
        holder.add(service);
        holder.add(destroyedComp);
        holder.add(pageComp);
        probe.addRootProvider(ctx -> Collections.singletonList(
                new ObjectGraphScanner.NamedRoot("v8-mixed", holder)));

        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.tencent.mm:appbrand0", "com.tencent.mm");
        NetworkProbe.AttachResult res = probe.scanAndAttach(ctx, pipeline, new HostClientRegistry());
        assertEquals(3, res.discoveredClients);
        assertEquals(3, res.newlyAttachedClients);
        assertEquals(0, destroyedRt.getAddInterfaceCalls());
        assertEquals(0, destroyedRt.getEvaluateCalls());
        assertEquals(1, pageWebViewRt.getEvaluateCalls());
        assertEquals("no-wx page runtime must not inflate attached count", 0, adapter.getJsRuntimeAttachedCount());

        // Subsequent scan does not re-evaluate terminal no-wx rendering runtime
        probe.scanAndAttach(ctx, pipeline, new HostClientRegistry());
        assertEquals(1, pageWebViewRt.getEvaluateCalls());

        // Now V8 JsRuntime becomes available on service before its first JsApi call
        FakeJsRuntime lateRuntime = new FakeJsRuntime("\"installed:wx\"", false);
        service.setJsRuntime(lateRuntime);

        ObfProceedCbJ noopProceed = new ObfProceedCbJ() {
            @Override
            public void a() {}

            @Override
            public void b(String err) {}
        };
        boolean blocked = service.invokeJsApi(
                new ObfJsApiL0("getSystemInfo"), "{}", 11, "{\"errMsg\":\"getSystemInfo:ok\"}", noopProceed);
        assertFalse(blocked);
        assertEquals("First preInvoke must attach V8 bridge immediately", 1, lateRuntime.getAddInterfaceCalls());
        assertEquals(1, lateRuntime.getEvaluateCalls());
        assertEquals(1, adapter.getJsRuntimeAttachedCount());

        // Subsequent preInvoke calls hit O(1) installed guard and do not re-inject
        service.invokeJsApi(
                new ObfJsApiL0("getNetworkType"), "{}", 12, "{\"errMsg\":\"getNetworkType:ok\"}", noopProceed);
        assertEquals(1, lateRuntime.getAddInterfaceCalls());
        assertEquals(1, lateRuntime.getEvaluateCalls());

        // Verify bridge attached via preInvoke delivers exchanges end-to-end
        Object lateBridge = lateRuntime.getRegisteredInterface(AppBrandJsRuntimeObserver.JS_BRIDGE_NAME);
        assertNotNull(lateBridge);
        Method onExchange = lateBridge.getClass().getMethod("onExchange", String.class);
        onExchange.invoke(lateBridge, new JSONObject()
                .put("url", "https://api.late.test/v1/init")
                .put("method", "GET")
                .put("statusCode", 200)
                .put("responseBody", "{\"ready\":true}")
                .toString());
        assertEquals(1, captured.size());
        assertEquals("wx8079late00000001", captured.get(0).subAppId);
        assertEquals("LateV8Mini", captured.get(0).subAppName);
    }

    /**
     * In-memory {@link SparseArray} subclass functional under JVM unit tests where
     * {@code android.jar} stubs return default values.
     */
    public static final class TestSparseArray<E> extends SparseArray<E> {
        private final List<Integer> keys = new ArrayList<>();
        private final List<E> values = new ArrayList<>();

        @Override
        public void put(int key, E value) {
            int idx = keys.indexOf(key);
            if (idx >= 0) {
                values.set(idx, value);
            } else {
                keys.add(key);
                values.add(value);
            }
        }

        @Override
        public int size() {
            return values.size();
        }

        @Override
        public int keyAt(int index) {
            return keys.get(index);
        }

        @Override
        public E valueAt(int index) {
            return values.get(index);
        }
    }

    /**
     * Mirrors WeChat 8.0.79 {@code com.tencent.mm.plugin.appbrand.jsruntime.o} holding live V8
     * sub-contexts inside {@code android.util.SparseArray c}.
     */
    public static final class FakeSubContextManagerO {
        private final SparseArray<Object> c = new TestSparseArray<>();

        void putContext(int id, Object ctx) {
            c.put(id, ctx);
        }
    }

    /**
     * Mirrors WeChat 8.0.79 {@code jsruntime.b} base class owning sub-context manager {@code h}.
     */
    public static class FakeBaseJsRuntimeB extends FakeJsRuntime {
        private final FakeSubContextManagerO h = new FakeSubContextManagerO();

        FakeBaseJsRuntimeB(String evalReturnValue, boolean destroyed) {
            super(evalReturnValue, destroyed);
        }

        void addSubContext(int id, Object ctx) {
            h.putContext(id, ctx);
        }
    }

    /**
     * Mirrors WeChat 8.0.79 {@code jsruntime.n0} main V8 runtime subclassing {@code jsruntime.b}.
     */
    public static final class FakeMainJsRuntime extends FakeBaseJsRuntimeB {
        FakeMainJsRuntime(String evalReturnValue, boolean destroyed) {
            super(evalReturnValue, destroyed);
        }
    }

    /**
     * Fallback runtime without a direct container field, exposing only a read-only
     * {@code (boolean) -> List} sub-context getter (like {@code jsruntime.b.v0(boolean)}).
     */
    public static final class FakeMethodFallbackJsRuntime extends FakeJsRuntime {
        private final Object[] backing;

        FakeMethodFallbackJsRuntime(String evalReturnValue, Object... contexts) {
            super(evalReturnValue, false);
            this.backing = contexts;
        }

        public List<Object> v0(boolean includeMain) {
            List<Object> out = new ArrayList<>();
            if (includeMain) {
                out.add(this);
            }
            if (backing != null) {
                for (Object obj : backing) {
                    out.add(obj);
                }
            }
            return out;
        }
    }

    @Test
    public void discoversAndAttachesMultiV8SubContextsIncludingDynamicSubPackageAndStaysIdempotent() throws Exception {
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

        WeChatAppBrandAdapter adapter = new WeChatAppBrandAdapter(true);
        GenericJsBridgeProbe probe = new GenericJsBridgeProbe(Collections.singletonList(adapter));

        FakeMainJsRuntime mainRt = new FakeMainJsRuntime("\"installed:native\"", false);
        FakeJsRuntime sub1 = new FakeJsRuntime("\"installed:wx\"", false);
        FakeJsRuntime destroyedSub = new FakeJsRuntime("\"installed:wx\"", true);
        mainRt.addSubContext(1, mainRt);       // self-reference must be deduplicated
        mainRt.addSubContext(2, sub1);         // active business sub-context
        mainRt.addSubContext(3, destroyedSub); // destroyed sub-context must be skipped

        List<Object> discovered = AppBrandJsRuntimeObserver.discoverAllJsContexts(mainRt);
        assertEquals(2, discovered.size());
        assertTrue(discovered.contains(mainRt));
        assertTrue(discovered.contains(sub1));
        assertFalse(discovered.contains(destroyedSub));

        FakeAppBrandService service = new FakeAppBrandService(
                "wx53552447d55d6a2d", "BikeMini8079", mainRt);
        probe.addRootProvider(ctx -> Collections.singletonList(
                new ObjectGraphScanner.NamedRoot("v8-multi", service)));

        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.tencent.mm:appbrand0", "com.tencent.mm");
        NetworkProbe.AttachResult res1 = probe.scanAndAttach(ctx, pipeline, new HostClientRegistry());
        assertEquals(1, res1.discoveredClients);
        assertEquals(1, res1.newlyAttachedClients);
        assertEquals(1, mainRt.getAddInterfaceCalls());
        assertEquals(1, mainRt.getEvaluateCalls());
        assertEquals(1, sub1.getAddInterfaceCalls());
        assertEquals(1, sub1.getEvaluateCalls());
        assertEquals(0, destroyedSub.getAddInterfaceCalls());
        assertEquals(0, destroyedSub.getEvaluateCalls());
        assertEquals(2, adapter.getJsRuntimeAttachedCount());
        assertTrue(probe.getLastScanSummary().contains("jsRuntimeAttached=2/jsCaptured=0"));

        // Immediate rescan with unchanged contexts must remain strictly idempotent
        NetworkProbe.AttachResult res2 = probe.scanAndAttach(ctx, pipeline, new HostClientRegistry());
        assertEquals(0, res2.newlyAttachedClients);
        assertEquals(1, mainRt.getAddInterfaceCalls());
        assertEquals(1, sub1.getAddInterfaceCalls());

        // Dynamically add a second sub-package V8 context after main context is already installed
        FakeJsRuntime sub2 = new FakeJsRuntime("\"installed:wx\"", false);
        mainRt.addSubContext(4, sub2);

        // preInvoke must NOT short-circuit because mainRt is already installed; it attaches sub2 immediately
        ObfProceedCbJ noopProceed = new ObfProceedCbJ() {
            @Override
            public void a() {}

            @Override
            public void b(String err) {}
        };
        assertFalse(service.invokeJsApi(
                new ObfJsApiL0("getSystemInfo"), "{}", 31, "{\"errMsg\":\"getSystemInfo:ok\"}", noopProceed));
        assertEquals("sub2 must be attached immediately on preInvoke", 1, sub2.getAddInterfaceCalls());
        assertEquals(1, sub2.getEvaluateCalls());
        assertEquals(1, mainRt.getAddInterfaceCalls());
        assertEquals(1, sub1.getAddInterfaceCalls());
        assertEquals(3, adapter.getJsRuntimeAttachedCount());

        // Dynamically add a third sub-context and verify rescan attaches it immediately as well
        FakeJsRuntime sub3 = new FakeJsRuntime("\"installed:wx\"", false);
        mainRt.addSubContext(5, sub3);
        NetworkProbe.AttachResult res3 = probe.scanAndAttach(ctx, pipeline, new HostClientRegistry());
        assertEquals(1, res3.newlyAttachedClients);
        assertEquals(1, sub3.getAddInterfaceCalls());
        assertEquals(1, sub3.getEvaluateCalls());
        assertEquals(4, adapter.getJsRuntimeAttachedCount());

        // Further rescan and preInvoke remain strictly idempotent across all 4 contexts
        assertEquals(0, probe.scanAndAttach(ctx, pipeline, new HostClientRegistry()).newlyAttachedClients);
        service.invokeJsApi(new ObfJsApiL0("getNetworkType"), "{}", 32, "{}", noopProceed);
        assertEquals(1, mainRt.getAddInterfaceCalls());
        assertEquals(1, sub1.getAddInterfaceCalls());
        assertEquals(1, sub2.getAddInterfaceCalls());
        assertEquals(1, sub3.getAddInterfaceCalls());

        // Cross-context deduplication: mainRt (native.RequestTask) + sub2 (wx.request) for same request -> 1 capture
        Object mainBridge = mainRt.getRegisteredInterface(AppBrandJsRuntimeObserver.JS_BRIDGE_NAME);
        Object sub2Bridge = sub2.getRegisteredInterface(AppBrandJsRuntimeObserver.JS_BRIDGE_NAME);
        assertNotNull(mainBridge);
        assertNotNull(sub2Bridge);
        Method onExchange = mainBridge.getClass().getMethod("onExchange", String.class);

        String sharedUrl = "https://api.bike.test/v1/nearby";
        onExchange.invoke(mainBridge, new JSONObject()
                .put("source", "native.RequestTask")
                .put("url", sharedUrl)
                .put("method", "POST")
                .put("statusCode", 200)
                .put("responseBody", "{\"bikes\":4}")
                .toString());
        onExchange.invoke(sub2Bridge, new JSONObject()
                .put("source", "wx.request")
                .put("url", sharedUrl)
                .put("method", "POST")
                .put("statusCode", 200)
                .put("responseBody", "{\"bikes\":4}")
                .toString());
        assertEquals("Cross-context native + wx pair for same request must emit only once", 1, captured.size());
        assertEquals("wx53552447d55d6a2d", captured.get(0).subAppId);

        // A distinct request on sub2 emits normally
        onExchange.invoke(sub2Bridge, new JSONObject()
                .put("source", "wx.request")
                .put("url", "https://api.bike.test/v1/unlock")
                .put("method", "POST")
                .put("statusCode", 200)
                .put("responseBody", "{\"unlocked\":true}")
                .toString());
        assertEquals(2, captured.size());

        // Verify read-only (boolean) -> List fallback discovery when no container field exists
        FakeJsRuntime fallbackSub = new FakeJsRuntime("\"installed:wx\"", false);
        FakeMethodFallbackJsRuntime fallbackMain = new FakeMethodFallbackJsRuntime("\"installed:native\"", fallbackSub);
        List<Object> fallbackDiscovered = AppBrandJsRuntimeObserver.discoverAllJsContexts(fallbackMain);
        assertEquals(2, fallbackDiscovered.size());
        assertTrue(fallbackDiscovered.contains(fallbackMain));
        assertTrue(fallbackDiscovered.contains(fallbackSub));
    }

    @Test
    public void skipsRenderingLayerPageComponentsAndMarksNoBridgeRuntimeTerminal() throws Exception {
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

        WeChatAppBrandAdapter adapter = new WeChatAppBrandAdapter(true);
        GenericJsBridgeProbe probe = new GenericJsBridgeProbe(Collections.singletonList(adapter));

        // 1. Rendering-layer .page. component (mirrors page.n7): keeps Interceptor proxy, skips V8 completely
        FakeJsRuntime pageInnerRt = new FakeJsRuntime("\"installed:wx\"", false);
        FakeAppBrandPageDoubles.FakePageComponentN7 pageComp = new FakeAppBrandPageDoubles.FakePageComponentN7(
                "wx53552447d55d6a2d",
                new ObfRuntimeContainerHost("wx53552447d55d6a2d", "PageRenderMini"),
                pageInnerRt
        );

        // 2. Logic component backed by a .page. WebView runtime (mirrors page.ed): skips V8 completely
        FakeAppBrandPageDoubles.FakePageWebViewRuntimeEd edRuntime =
                new FakeAppBrandPageDoubles.FakePageWebViewRuntimeEd();
        FakeAppBrandService edService = new FakeAppBrandService(
                "wx53552447d55d6a2d", "EdHostMini", edRuntime);

        // 3. Non-.page. runtime whose evaluateJavascript returns "no-bridge": tries once and becomes terminal
        FakeJsRuntime noBridgeRt = new FakeJsRuntime("\"no-bridge\"", false);
        FakeAppBrandService noBridgeService = new FakeAppBrandService(
                "wx53552447d55d6a2d", "NoBridgeMini", noBridgeRt);

        List<Object> holder = new ArrayList<>();
        holder.add(pageComp);
        holder.add(edService);
        holder.add(noBridgeService);
        probe.addRootProvider(ctx -> Collections.singletonList(
                new ObjectGraphScanner.NamedRoot("v8-rendering-and-nobridge", holder)));

        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.tencent.mm:appbrand0", "com.tencent.mm");
        NetworkProbe.AttachResult res1 = probe.scanAndAttach(ctx, pipeline, new HostClientRegistry());
        assertEquals(3, res1.discoveredClients);
        assertEquals(3, res1.newlyAttachedClients);

        // .page. component still has its 4-method Interceptor proxy attached, but 0 V8 injection calls
        assertNotNull("Rendering-layer page component must retain Interceptor proxy", pageComp.getInterceptor());
        assertEquals(0, pageInnerRt.getAddInterfaceCalls());
        assertEquals(0, pageInnerRt.getEvaluateCalls());

        // .page. runtime (ed) must receive 0 V8 injection calls
        assertEquals(0, edRuntime.getAddInterfaceCalls());
        assertEquals(0, edRuntime.getEvaluateCalls());

        // "no-bridge" runtime attempted exactly once, then marked terminal and excluded from attached count
        assertEquals(1, noBridgeRt.getAddInterfaceCalls());
        assertEquals(1, noBridgeRt.getEvaluateCalls());
        assertEquals(0, adapter.getJsRuntimeAttachedCount());

        // Repeated rescans and preInvoke calls must NEVER retry no-bridge or inject into .page. targets
        assertEquals(0, probe.scanAndAttach(ctx, pipeline, new HostClientRegistry()).newlyAttachedClients);
        assertEquals(0, probe.scanAndAttach(ctx, pipeline, new HostClientRegistry()).newlyAttachedClients);

        ObfProceedCbJ noopProceed = new ObfProceedCbJ() {
            @Override
            public void a() {}

            @Override
            public void b(String err) {}
        };
        assertFalse(pageComp.invokeJsApi(new ObfJsApiL0("getSystemInfo"), "{}", 41, "{}", noopProceed));
        assertFalse(edService.invokeJsApi(new ObfJsApiL0("getSystemInfo"), "{}", 42, "{}", noopProceed));
        assertFalse(noBridgeService.invokeJsApi(new ObfJsApiL0("getSystemInfo"), "{}", 43, "{}", noopProceed));

        assertEquals(0, pageInnerRt.getAddInterfaceCalls());
        assertEquals(0, pageInnerRt.getEvaluateCalls());
        assertEquals(0, edRuntime.getAddInterfaceCalls());
        assertEquals(0, edRuntime.getEvaluateCalls());
        assertEquals("no-bridge runtime must stay terminal after 1 attempt", 1, noBridgeRt.getAddInterfaceCalls());
        assertEquals("no-bridge runtime must never re-evaluate", 1, noBridgeRt.getEvaluateCalls());
        assertEquals(0, adapter.getJsRuntimeAttachedCount());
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
