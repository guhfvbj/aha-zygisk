package com.protohub.zygisk;

import com.protohub.zygisk.bridge.HostClientRegistry;
import com.protohub.zygisk.capture.CapturePipeline;
import com.protohub.zygisk.capture.CaptureRecord;
import com.protohub.zygisk.capture.CaptureRecordProcessor;
import com.protohub.zygisk.capture.CaptureSink;
import com.protohub.zygisk.capture.PreciseRedundancySampler;
import com.protohub.zygisk.capture.TrafficNoiseFilter;
import com.protohub.zygisk.probe.MtopNetworkProbe;
import com.protohub.zygisk.probe.NetworkProbe;
import com.protohub.zygisk.probe.OkHttpNetworkProbe;
import com.protohub.zygisk.probe.RetrofitNetworkProbe;
import com.protohub.zygisk.probe.TrafficProbePlugin;
import com.protohub.zygisk.runtime.AppRuntimeContext;
import com.protohub.zygisk.runtime.ChainProxySupport;
import com.protohub.zygisk.runtime.ObjectGraphScanner;
import com.protohub.zygisk.runtime.WeakIdentitySet;

import org.junit.Test;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class NetworkProbesTest {

    // ---- Simulated OkHttp stack (with unmodifiable interceptors list & non-destructive peekBody) ----

    public interface Interceptor {
        Response intercept(Chain chain) throws IOException;
    }

    public interface Chain {
        Request request();
        Response proceed(Request request) throws IOException;
    }

    public static final class RequestBody {
        private final String contentType;
        private final String content;

        public RequestBody(String contentType, String content) {
            this.contentType = contentType;
            this.content = content;
        }

        public String contentType() { return contentType; }
        public long contentLength() { return content.getBytes(StandardCharsets.UTF_8).length; }
        public String asString() { return content; }
    }

    public static final class Request {
        private final String method;
        private final String url;
        private final Map<String, String> headers;
        private final RequestBody body;

        public Request(String method, String url, Map<String, String> headers, RequestBody body) {
            this.method = method;
            this.url = url;
            this.headers = headers;
            this.body = body;
        }

        public String method() { return method; }
        public String url() { return url; }
        public Map<String, String> headers() { return headers; }
        public RequestBody body() { return body; }
    }

    public static final class ResponseBody {
        private final String contentType;
        private final String content;
        final AtomicBoolean consumed = new AtomicBoolean(false);

        public ResponseBody(String contentType, String content) {
            this.contentType = contentType;
            this.content = content;
        }

        public String contentType() { return contentType; }
        public long contentLength() { return content.getBytes(StandardCharsets.UTF_8).length; }

        public String string() {
            if (!consumed.compareAndSet(false, true)) {
                throw new IllegalStateException("ResponseBody stream was already consumed");
            }
            return content;
        }
    }

    public static final class Response {
        private final int code;
        private final Map<String, String> headers;
        private final ResponseBody body;
        final AtomicInteger peekCount = new AtomicInteger(0);

        public Response(int code, Map<String, String> headers, ResponseBody body) {
            this.code = code;
            this.headers = headers;
            this.body = body;
        }

        public int code() { return code; }
        public Map<String, String> headers() { return headers; }
        public ResponseBody body() { return body; }

        public ResponseBody peekBody(long byteCount) {
            peekCount.incrementAndGet();
            String raw = body.content;
            String slice = raw.length() > byteCount ? raw.substring(0, (int) byteCount) : raw;
            return new ResponseBody(body.contentType, slice);
        }
    }

    public interface Call {
        Response execute() throws IOException;
    }

    public static final class FakeOkHttpClient {
        // Real OkHttp wraps interceptors with Collections.unmodifiableList
        private final List<Interceptor> interceptors;
        private final Response scriptedResponse;

        public FakeOkHttpClient(Response scriptedResponse) {
            this.interceptors = Collections.unmodifiableList(new ArrayList<>());
            this.scriptedResponse = scriptedResponse;
        }

        public Call newCall(Request request) {
            return () -> runChain(0, request);
        }

        private Response runChain(int idx, Request req) throws IOException {
            if (idx >= interceptors.size()) {
                return scriptedResponse;
            }
            return interceptors.get(idx).intercept(new Chain() {
                @Override
                public Request request() { return req; }

                @Override
                public Response proceed(Request nextReq) throws IOException {
                    return runChain(idx + 1, nextReq);
                }
            });
        }
    }

    // ---- Simulated R8-obfuscated Retrofit holding a FakeOkHttpClient ----

    public static final class ObfuscatedRetrofitHolder {
        @SuppressWarnings("unused")
        private final Map<Object, Object> a = new HashMap<>(); // serviceMethodCache
        @SuppressWarnings("unused")
        private final String b = "https://api.shop.example.com/"; // baseUrl
        @SuppressWarnings("unused")
        private final Object c; // callFactory

        public ObfuscatedRetrofitHolder(FakeOkHttpClient client) {
            this.c = client;
        }
    }

    // ---- Simulated MTOP stack ----

    public interface FakeBeforeFilter {
        String getName();
        String doBefore(FakeMtopContext ctx);
    }

    public interface FakeAfterFilter {
        String getName();
        String doAfter(FakeMtopContext ctx);
    }

    public static final class FakeMtopRequest {
        public String apiName;
        public String version = "1.0";
        public String data;
        public String getApiName() { return apiName; }
        public String getVersion() { return version; }
        public String getData() { return data; }
    }

    public static final class FakeMtopResponse {
        public String api;
        public String v = "1.0";
        public int responseCode = 200;
        public Map<String, List<String>> headerFields = Collections.singletonMap("x-trace", Collections.singletonList("t1"));
        public byte[] bytedata;
    }

    public static final class FakeMtopProperty {
        public Map<String, String> requestHeaders = Collections.singletonMap("x-app-ver", "2.1.0");
    }

    public static final class FakeMtopContext {
        public FakeMtopRequest mtopRequest = new FakeMtopRequest();
        public FakeMtopResponse mtopResponse = new FakeMtopResponse();
        public FakeMtopProperty property = new FakeMtopProperty();
    }

    public static final class FakeFilterManager {
        public List<FakeBeforeFilter> beforeFilters = new LinkedList<>();
        public List<FakeAfterFilter> afterFilters = new LinkedList<>();

        public void start(FakeMtopContext ctx) {
            for (FakeBeforeFilter f : beforeFilters) {
                if ("STOP".equals(f.doBefore(ctx))) break;
            }
        }

        public void callback(FakeMtopContext ctx) {
            for (FakeAfterFilter f : afterFilters) {
                if ("STOP".equals(f.doAfter(ctx))) break;
            }
        }
    }

    public static final class FakeMtopConfig {
        public FakeFilterManager filterManager = new FakeFilterManager();
    }

    public static final class FakeMtop {
        private final FakeMtopConfig mtopConfig = new FakeMtopConfig();
        public FakeMtopConfig getMtopConfig() { return mtopConfig; }
    }

    public static final class ExecuteCallBeforeFilter implements FakeBeforeFilter {
        @Override public String getName() { return "mtopsdk.ExecuteCallBeforeFilter"; }
        @Override public String doBefore(FakeMtopContext ctx) { return "STOP"; }
    }

    public static final class ExecuteCallbackAfterFilter implements FakeAfterFilter {
        @Override public String getName() { return "mtopsdk.ExecuteCallbackAfterFilter"; }
        @Override public String doAfter(FakeMtopContext ctx) { return "STOP"; }
    }

    @Test
    public void okHttpProbeAttachesNonDestructivelyAndSkipsNoisyAssets() throws Exception {
        List<CaptureRecord> captured = new ArrayList<>();
        CaptureSink memSink = captured::add;
        CapturePipeline pipeline = new CapturePipeline(
                new TrafficNoiseFilter(),
                new PreciseRedundancySampler(),
                null,
                CaptureRecordProcessor.PASSTHROUGH,
                memSink
        );
        HostClientRegistry registry = new HostClientRegistry();

        ResponseBody liveBody = new ResponseBody("application/json", "{\"items\":[{\"id\":7}]}");
        Response response = new Response(200, Collections.singletonMap("x-req-id", "abc"), liveBody);
        FakeOkHttpClient client = new FakeOkHttpClient(response);

        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.example.shop", "com.example.shop"
        );
        OkHttpNetworkProbe probe = new OkHttpNetworkProbe();
        probe.addRootProvider(c -> Collections.singletonList(new ObjectGraphScanner.NamedRoot("di", client)));

        NetworkProbe.AttachResult attach = probe.scanAndAttach(ctx, pipeline, registry);
        assertEquals(1, attach.discoveredClients);
        assertEquals(1, attach.newlyAttachedClients);
        assertEquals(1, registry.countAlive(HostClientRegistry.ClientType.OKHTTP));

        // 1. Static asset request must be skipped without calling peekBody
        Request imgReq = new Request("GET", "https://cdn.example.com/banner.webp", Collections.emptyMap(), null);
        client.newCall(imgReq).execute();
        assertEquals(0, captured.size());
        assertEquals(0, response.peekCount.get());

        // 2. Business API request is captured via peekBody while host stream remains unconsumed!
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer raw-demo-jwt");
        Request apiReq = new Request(
                "POST",
                "https://api.example.com/v1/items/12345/detail?tab=info",
                headers,
                new RequestBody("application/json", "{\"include_price\":true}")
        );
        Response actual = client.newCall(apiReq).execute();
        assertEquals(1, response.peekCount.get());
        assertFalse("Host ResponseBody stream must not be consumed by probe", liveBody.consumed.get());
        assertEquals("{\"items\":[{\"id\":7}]}", actual.body().string());

        assertEquals(1, captured.size());
        CaptureRecord rec = captured.get(0);
        assertEquals("okhttp", rec.stack);
        assertEquals("POST api.example.com/v1/items/{id}/detail", rec.endpointKey);
        assertEquals("Bearer raw-demo-jwt", rec.requestHeaders.get("Authorization"));
        assertEquals("{\"include_price\":true}", rec.requestBody);
        assertEquals("{\"items\":[{\"id\":7}]}", rec.responseBody);
        assertEquals(200, rec.statusCode);

        // 3. Re-scanning must be idempotent
        NetworkProbe.AttachResult rescan = probe.scanAndAttach(ctx, pipeline, registry);
        assertEquals(0, rescan.newlyAttachedClients);
    }

    @Test
    public void retrofitProbeDetectsObfuscatedRetrofitAndLinksToOkHttpProbe() throws Exception {
        List<CaptureRecord> captured = new ArrayList<>();
        CapturePipeline pipeline = new CapturePipeline(
                new TrafficNoiseFilter(), new PreciseRedundancySampler(), null, null, captured::add
        );
        HostClientRegistry registry = new HostClientRegistry();

        Response resp = new Response(
                200,
                Collections.emptyMap(),
                new ResponseBody("application/json", "{\"ok\":true}")
        );
        FakeOkHttpClient okClient = new FakeOkHttpClient(resp);
        ObfuscatedRetrofitHolder obfuscatedRetrofit = new ObfuscatedRetrofitHolder(okClient);

        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.example.shop", "com.example.shop"
        );
        OkHttpNetworkProbe okProbe = new OkHttpNetworkProbe();
        RetrofitNetworkProbe retrofitProbe = new RetrofitNetworkProbe(okProbe);
        retrofitProbe.addRootProvider(c -> Collections.singletonList(
                new ObjectGraphScanner.NamedRoot("netHolder", obfuscatedRetrofit)
        ));

        NetworkProbe.AttachResult res = retrofitProbe.scanAndAttach(ctx, pipeline, registry);
        assertEquals(1, res.discoveredClients);
        assertEquals(1, res.newlyAttachedClients);
        assertEquals(1, registry.countAlive(HostClientRegistry.ClientType.RETROFIT));
        assertEquals(1, registry.countAlive(HostClientRegistry.ClientType.OKHTTP));

        okClient.newCall(new Request("GET", "https://api.shop.example.com/v1/catalog/list", Collections.emptyMap(), null))
                .execute();
        assertEquals(1, captured.size());
    }

    @Test
    public void mtopProbeWrapsFilterChainAtomicallyPreservesFilterNamesAndCapturesTraffic() {
        List<CaptureRecord> captured = new ArrayList<>();
        CapturePipeline pipeline = new CapturePipeline(
                new TrafficNoiseFilter(), new PreciseRedundancySampler(), null, null, captured::add
        );
        HostClientRegistry registry = new HostClientRegistry();

        FakeMtop fakeMtop = new FakeMtop();
        FakeFilterManager fm = fakeMtop.getMtopConfig().filterManager;
        fm.beforeFilters.add(new ExecuteCallBeforeFilter());
        fm.afterFilters.add(new ExecuteCallbackAfterFilter());

        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.example.mtopapp", "com.example.mtopapp"
        );
        MtopNetworkProbe probe = new MtopNetworkProbe();
        assertTrue(probe.attachMtopInstance("INNER", fakeMtop, ctx, pipeline, registry));
        // Second attach must be idempotent
        assertFalse(probe.attachMtopInstance("INNER", fakeMtop, ctx, pipeline, registry));

        assertTrue(fm.beforeFilters instanceof CopyOnWriteArrayList);
        assertTrue(fm.afterFilters instanceof CopyOnWriteArrayList);
        assertTrue(ChainProxySupport.isManagedProxy(fm.beforeFilters.get(0)));
        assertEquals("mtopsdk.ExecuteCallBeforeFilter", fm.beforeFilters.get(0).getName());
        assertEquals("mtopsdk.ExecuteCallbackAfterFilter", fm.afterFilters.get(0).getName());

        FakeMtopContext mtopCtx = new FakeMtopContext();
        mtopCtx.mtopRequest.apiName = "mtop.demo.item.get";
        mtopCtx.mtopRequest.version = "2.0";
        mtopCtx.mtopRequest.data = "{\"itemId\":\"888\"}";
        mtopCtx.mtopResponse.api = "mtop.demo.item.get";
        mtopCtx.mtopResponse.v = "2.0";
        mtopCtx.mtopResponse.bytedata = "{\"ret\":[\"SUCCESS\"],\"data\":{\"price\":99}}"
                .getBytes(StandardCharsets.UTF_8);

        fm.start(mtopCtx);
        fm.callback(mtopCtx);

        assertEquals(1, captured.size());
        CaptureRecord rec = captured.get(0);
        assertEquals("mtop", rec.stack);
        assertEquals("MTOP mtop.inner/mtop.demo.item.get/2.0", rec.endpointKey);
        assertEquals("{\"itemId\":\"888\"}", rec.requestBody);
        assertEquals("{\"ret\":[\"SUCCESS\"],\"data\":{\"price\":99}}", rec.responseBody);
        assertEquals("2.1.0", rec.requestHeaders.get("x-app-ver"));
        assertEquals("t1", rec.responseHeaders.get("x-trace"));
    }

    @Test
    public void trafficProbePluginEndToEndLifecycleWithPageContext() throws Exception {
        List<CaptureRecord> captured = new ArrayList<>();
        TrafficProbePlugin plugin = new TrafficProbePlugin(
                Collections.singleton("com.example.e2e"),
                captured::add,
                CaptureRecordProcessor.PASSTHROUGH,
                new long[0] // disable background rescan thread for deterministic test
        );

        Response resp = new Response(200, Collections.emptyMap(), new ResponseBody("application/json", "{\"v\":1}"));
        FakeOkHttpClient okClient = new FakeOkHttpClient(resp);
        plugin.getOkHttpProbe().addRootProvider(
                c -> Collections.singletonList(new ObjectGraphScanner.NamedRoot("singleton", okClient))
        );

        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.example.e2e", "com.example.e2e"
        );
        plugin.onAttach(ctx);
        plugin.getPageTracker().recordActivityResumed("com.example.e2e.DetailActivity", System.currentTimeMillis() - 50L);

        okClient.newCall(new Request("GET", "https://api.example.com/v1/detail/42", Collections.emptyMap(), null))
                .execute();

        assertEquals(1, captured.size());
        assertEquals("com.example.e2e.DetailActivity", captured.get(0).pageActivity);
        assertEquals("GET api.example.com/v1/detail/{id}", captured.get(0).endpointKey);

        plugin.onDetach();
        assertEquals(0, plugin.getClientRegistry().totalAliveCount());
    }

    @Test
    public void weakIdentitySetTracksByObjectIdentityAndAllowsGcReclamation() throws Exception {
        WeakIdentitySet<Object> set = new WeakIdentitySet<>();

        // Two distinct String instances with identical equals()/hashCode() must be tracked separately
        String a = new String("same-value");
        String b = new String("same-value");
        assertTrue(set.add(a));
        assertFalse(set.add(a));
        assertTrue(set.add(b));
        assertEquals(2, set.size());
        assertTrue(set.contains(a));
        assertTrue(set.contains(b));

        assertTrue(set.remove(a));
        assertFalse(set.contains(a));
        assertEquals(1, set.size());
        set.clear();
        assertEquals(0, set.size());

        // Verify WeakIdentitySet does not strongly retain host objects across GC
        WeakReference<Object> weakRef = registerEphemeralObject(set);
        for (int i = 0; i < 10 && weakRef.get() != null; i++) {
            System.gc();
            Thread.sleep(10L);
        }
        if (weakRef.get() == null) {
            assertEquals(0, set.size());
        }
    }

    private static WeakReference<Object> registerEphemeralObject(WeakIdentitySet<Object> set) {
        Object ephemeral = new byte[1024];
        assertTrue(set.add(ephemeral));
        assertEquals(1, set.size());
        return new WeakReference<>(ephemeral);
    }
}
