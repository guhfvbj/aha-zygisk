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

import static org.junit.Assert.assertEquals;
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
