package com.protohub.zygisk;

import android.app.Activity;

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

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.ProxySelector;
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

import javax.net.SocketFactory;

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

    // ---- Simulated R8-obfuscated OkHttp stack (all class/field/method names obfuscated) ----

    public interface ObfInterceptor {
        ObfResponse a(ObfChain chain) throws IOException;
    }

    public interface ObfChain {
        ObfRequest a();
        ObfResponse b(ObfRequest req) throws IOException;
    }

    public interface ObfCall {
        ObfResponse a() throws IOException;
    }

    public interface ObfCallFactory {
        ObfCall a(ObfRequest req);
    }

    public static final class ObfHttpUrl {
        private final String a;

        public ObfHttpUrl(String rawUrl) {
            this.a = rawUrl;
        }

        @Override
        public String toString() {
            return a;
        }
    }

    public static final class ObfHeaders {
        @SuppressWarnings("unused")
        private final String[] a; // alternating name/value pairs like OkHttp Headers.namesAndValues

        public ObfHeaders(String... namesAndValues) {
            this.a = namesAndValues;
        }
    }

    public static final class ObfMediaType {
        private final String a;

        public ObfMediaType(String value) {
            this.a = value;
        }

        @Override
        public String toString() {
            return a;
        }
    }

    public static final class ObfRequestBody {
        private final ObfMediaType a;
        private final byte[] b;

        public ObfRequestBody(String contentType, String content) {
            this.a = new ObfMediaType(contentType);
            this.b = content.getBytes(StandardCharsets.UTF_8);
        }

        public ObfMediaType x() { return a; }
        public long y() { return b.length; }
        public void z(OutputStream out) throws IOException { out.write(b); }
    }

    public static final class ObfRequest {
        @SuppressWarnings("unused")
        private final ObfHttpUrl a;
        @SuppressWarnings("unused")
        private final String b;
        @SuppressWarnings("unused")
        private final ObfHeaders c;
        @SuppressWarnings("unused")
        private final ObfRequestBody d;

        public ObfRequest(String method, String url, ObfHeaders headers, ObfRequestBody body) {
            this.a = new ObfHttpUrl(url);
            this.b = method;
            this.c = headers;
            this.d = body;
        }
    }

    public static final class ObfResponseBody implements Closeable {
        private final ObfMediaType a;
        private final String b;
        final AtomicBoolean consumed = new AtomicBoolean(false);

        public ObfResponseBody(String contentType, String content) {
            this.a = new ObfMediaType(contentType);
            this.b = content;
        }

        public ObfMediaType x() { return a; }
        public long y() { return b.getBytes(StandardCharsets.UTF_8).length; }

        public String z() {
            if (!consumed.compareAndSet(false, true)) {
                throw new IllegalStateException("ObfResponseBody stream already consumed");
            }
            return b;
        }

        @Override
        public void close() {}
    }

    public static final class ObfResponse implements Closeable {
        @SuppressWarnings("unused")
        private final int a; // status code
        @SuppressWarnings("unused")
        private final ObfHeaders b;
        private final ObfResponseBody c;
        final AtomicInteger peekCount = new AtomicInteger(0);

        public ObfResponse(int code, ObfHeaders headers, ObfResponseBody body) {
            this.a = code;
            this.b = headers;
            this.c = body;
        }

        public ObfResponseBody d(long maxBytes) {
            peekCount.incrementAndGet();
            String raw = c.b;
            String slice = raw.length() > maxBytes ? raw.substring(0, (int) maxBytes) : raw;
            return new ObfResponseBody(c.a.toString(), slice);
        }

        public ObfResponseBody e() { return c; }

        @Override
        public void close() {}
    }

    public static final class ObfOkHttpClient implements ObfCallFactory {
        // Primary & network interceptor lists start empty; generic type List<ObfInterceptor> is preserved
        private final List<ObfInterceptor> c;
        @SuppressWarnings("unused")
        private final List<ObfInterceptor> d;
        @SuppressWarnings("unused")
        private final SocketFactory e = SocketFactory.getDefault();
        @SuppressWarnings("unused")
        private final ProxySelector f = ProxySelector.getDefault();
        private final ObfResponse scriptedResponse;

        public ObfOkHttpClient(ObfResponse scriptedResponse) {
            this.c = Collections.unmodifiableList(new ArrayList<>());
            this.d = Collections.unmodifiableList(new ArrayList<>());
            this.scriptedResponse = scriptedResponse;
        }

        @Override
        public ObfCall a(ObfRequest req) {
            return () -> run(0, req);
        }

        private ObfResponse run(int idx, ObfRequest req) throws IOException {
            if (idx >= c.size()) {
                return scriptedResponse;
            }
            return c.get(idx).a(new ObfChain() {
                @Override
                public ObfRequest a() { return req; }

                @Override
                public ObfResponse b(ObfRequest nextReq) throws IOException {
                    return run(idx + 1, nextReq);
                }
            });
        }
    }

    public static final class DelegatingObfCallFactory implements ObfCallFactory {
        private final ObfCallFactory inner;

        public DelegatingObfCallFactory(ObfCallFactory inner) {
            this.inner = inner;
        }

        @Override
        public ObfCall a(ObfRequest req) {
            return inner.a(req);
        }
    }

    public static final class ObfuscatedRetrofitWithObfClient {
        @SuppressWarnings("unused")
        private final Map<Object, Object> x = new HashMap<>();
        @SuppressWarnings("unused")
        private final ObfHttpUrl y = new ObfHttpUrl("https://api.obf.example.com/");
        @SuppressWarnings("unused")
        private final ObfCallFactory z;

        public ObfuscatedRetrofitWithObfClient(ObfCallFactory factory) {
            this.z = factory;
        }
    }

    public static final class HostStaticSingletonHolder {
        @SuppressWarnings("unused")
        public static Object INSTANCE;
    }

    public static final class FakeHostActivity extends Activity {
        @SuppressWarnings("unused")
        private final Object repo;

        public FakeHostActivity(Object repo) {
            this.repo = repo;
        }

        @Override
        public boolean isDestroyed() {
            return false;
        }
    }

    @Test
    public void obfuscatedOkHttpAndWrappedRetrofitCaptureEndToEndNonDestructively() throws Exception {
        List<CaptureRecord> captured = new ArrayList<>();
        CapturePipeline pipeline = new CapturePipeline(
                new TrafficNoiseFilter(),
                new PreciseRedundancySampler(),
                null,
                CaptureRecordProcessor.PASSTHROUGH,
                captured::add
        );
        HostClientRegistry registry = new HostClientRegistry();

        ObfResponseBody liveBody = new ObfResponseBody("application/json; charset=utf-8", "{\"feed\":[{\"id\":99}]}");
        ObfResponse scripted = new ObfResponse(
                201,
                new ObfHeaders("Content-Type", "application/json; charset=utf-8", "X-Server", "obf-edge"),
                liveBody
        );
        ObfOkHttpClient obfClient = new ObfOkHttpClient(scripted);
        assertTrue("Structural detection must recognize obfuscated OkHttpClient",
                OkHttpNetworkProbe.isOkHttpClient(obfClient));

        ObfCallFactory wrappedFactory = new DelegatingObfCallFactory(obfClient);
        ObfuscatedRetrofitWithObfClient obfRetrofit = new ObfuscatedRetrofitWithObfClient(wrappedFactory);
        assertTrue("Structural detection must recognize obfuscated Retrofit with wrapped CallFactory",
                RetrofitNetworkProbe.isRetrofitLike(obfRetrofit));

        OkHttpNetworkProbe okProbe = new OkHttpNetworkProbe();
        RetrofitNetworkProbe retrofitProbe = new RetrofitNetworkProbe(okProbe);
        retrofitProbe.addRootProvider(c -> Collections.singletonList(
                new ObjectGraphScanner.NamedRoot("obfRoot", obfRetrofit)
        ));

        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.protohub.zygisk", "com.protohub.zygisk"
        );
        NetworkProbe.AttachResult attach = retrofitProbe.scanAndAttach(ctx, pipeline, registry);
        assertEquals(1, attach.discoveredClients);
        assertEquals(1, attach.newlyAttachedClients);
        assertEquals(1, registry.countAlive(HostClientRegistry.ClientType.OKHTTP));

        ObfRequest req = new ObfRequest(
                "POST",
                "https://api.obf.example.com/v2/feed/5566?page=1",
                new ObfHeaders("X-Token", "tok-abc", "Accept", "application/json"),
                new ObfRequestBody("application/json", "{\"cursor\":\"c1\"}")
        );
        ObfResponse actual = obfClient.a(req).a();
        assertEquals(1, scripted.peekCount.get());
        assertFalse("Host obfuscated ResponseBody stream must remain unconsumed", liveBody.consumed.get());
        assertEquals("{\"feed\":[{\"id\":99}]}", actual.e().z());

        assertEquals(1, captured.size());
        CaptureRecord rec = captured.get(0);
        assertEquals("POST", rec.method);
        assertEquals("POST api.obf.example.com/v2/feed/{id}", rec.endpointKey);
        assertEquals("tok-abc", rec.requestHeaders.get("X-Token"));
        assertEquals("{\"cursor\":\"c1\"}", rec.requestBody);
        assertEquals(201, rec.statusCode);
        assertEquals("obf-edge", rec.responseHeaders.get("X-Server"));
        assertEquals("{\"feed\":[{\"id\":99}]}", rec.responseBody);
    }

    @Test
    public void trafficProbePluginDiscoversObfuscatedClientViaStaticSingletonAndLiveActivity() throws Exception {
        List<CaptureRecord> captured = new ArrayList<>();
        ObfResponseBody liveBody = new ObfResponseBody("application/json", "{\"ok\":1}");
        ObfResponse scripted = new ObfResponse(200, new ObfHeaders("Content-Type", "application/json"), liveBody);
        ObfOkHttpClient obfClient = new ObfOkHttpClient(scripted);
        ObfuscatedRetrofitWithObfClient retrofit = new ObfuscatedRetrofitWithObfClient(obfClient);

        // Place Retrofit inside a host-package static singleton referenced only via class static field
        HostStaticSingletonHolder.INSTANCE = retrofit;
        try {
            FakeHostActivity activity = new FakeHostActivity(new HostStaticSingletonHolder());

            TrafficProbePlugin plugin = new TrafficProbePlugin(
                    Collections.singleton("com.protohub.zygisk"),
                    captured::add,
                    CaptureRecordProcessor.PASSTHROUGH,
                    new long[0]
            );
            plugin.getPageTracker().recordActivityInstance(activity);
            plugin.getPageTracker().recordActivityResumed(activity.getClass().getName(), System.currentTimeMillis() - 20L);

            AppRuntimeContext ctx = new AppRuntimeContext(
                    null, getClass().getClassLoader(), "com.protohub.zygisk", "com.protohub.zygisk"
            );
            plugin.onAttach(ctx);

            assertEquals(1, plugin.getClientRegistry().countAlive(HostClientRegistry.ClientType.RETROFIT));
            assertEquals(1, plugin.getClientRegistry().countAlive(HostClientRegistry.ClientType.OKHTTP));

            obfClient.a(new ObfRequest(
                    "GET",
                    "https://api.obf.example.com/v1/profile/77",
                    new ObfHeaders("X-Client", "cool"),
                    null
            )).a();

            assertEquals(1, captured.size());
            assertEquals("GET api.obf.example.com/v1/profile/{id}", captured.get(0).endpointKey);
            plugin.onDetach();
        } finally {
            HostStaticSingletonHolder.INSTANCE = null;
        }
    }

    // ---- Obfuscated OkHttp with raw erased List fields (primary empty, network list populated) ----

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static final class RawListObfOkHttpClient implements ObfCallFactory {
        private final List c; // primary interceptors: empty raw List (no generic signature)
        private final List d; // networkInterceptors: raw List containing one ObfInterceptor
        @SuppressWarnings("unused")
        private final SocketFactory e = SocketFactory.getDefault();
        @SuppressWarnings("unused")
        private final ProxySelector f = ProxySelector.getDefault();
        private final ObfResponse scriptedResponse;

        public RawListObfOkHttpClient(ObfResponse scriptedResponse) {
            this.c = Collections.unmodifiableList(new ArrayList());
            List net = new ArrayList();
            net.add((ObfInterceptor) chain -> chain.b(chain.a()));
            this.d = Collections.unmodifiableList(net);
            this.scriptedResponse = scriptedResponse;
        }

        @Override
        public ObfCall a(ObfRequest req) {
            return () -> runAll(req);
        }

        private ObfResponse runAll(ObfRequest req) throws IOException {
            List combined = new ArrayList(c.size() + d.size());
            combined.addAll(c);
            combined.addAll(d);
            return runChain(combined, 0, req);
        }

        private ObfResponse runChain(List list, int idx, ObfRequest req) throws IOException {
            if (idx >= list.size()) {
                return scriptedResponse;
            }
            ObfInterceptor it = (ObfInterceptor) list.get(idx);
            return it.a(new ObfChain() {
                @Override
                public ObfRequest a() { return req; }

                @Override
                public ObfResponse b(ObfRequest nextReq) throws IOException {
                    return runChain(list, idx + 1, nextReq);
                }
            });
        }
    }

    // ---- Obfuscated Retrofit whose baseUrl has no http:// toString(), identified via Map + List + create(Class) ----

    public static final class ObfRetrofitNoUrlToString {
        @SuppressWarnings("unused")
        private final Map<Object, Object> a = new HashMap<>();
        @SuppressWarnings("unused")
        private final List<Object> b = Collections.singletonList(new Object());
        @SuppressWarnings("unused")
        private final Object c = new Object(); // obfuscated baseUrl without http:// toString()
        @SuppressWarnings("unused")
        private final ObfCallFactory d;

        public ObfRetrofitNoUrlToString(ObfCallFactory factory) {
            this.d = factory;
        }

        @SuppressWarnings("unused")
        public <T> T m(Class<T> service) {
            return null;
        }
    }

    public static final class FakeViewModelStore {
        @SuppressWarnings("unused")
        private final Map<String, Object> mMap = new HashMap<>();

        public void put(String key, Object vm) {
            mMap.put(key, vm);
        }
    }

    public static final class FakeFeedViewModel {
        @SuppressWarnings("unused")
        private final Object clientRef;

        public FakeFeedViewModel(Object clientRef) {
            this.clientRef = clientRef;
        }
    }

    public static final class FakeViewModelActivity extends Activity {
        private final FakeViewModelStore store = new FakeViewModelStore();

        public FakeViewModelStore getViewModelStore() {
            return store;
        }

        @Override
        public boolean isDestroyed() {
            return false;
        }
    }

    @Test
    public void obfuscatedOkHttpRecoversInterceptorFromSecondRawListAndObfuscatedRetrofit() throws Exception {
        List<CaptureRecord> captured = new ArrayList<>();
        CapturePipeline pipeline = new CapturePipeline(
                new TrafficNoiseFilter(),
                new PreciseRedundancySampler(),
                null,
                CaptureRecordProcessor.PASSTHROUGH,
                captured::add
        );
        HostClientRegistry registry = new HostClientRegistry();

        ObfResponseBody liveBody = new ObfResponseBody("application/json", "{\"ok\":true}");
        ObfResponse scripted = new ObfResponse(200, new ObfHeaders("Content-Type", "application/json"), liveBody);
        RawListObfOkHttpClient rawClient = new RawListObfOkHttpClient(scripted);
        assertTrue(OkHttpNetworkProbe.isOkHttpClient(rawClient));

        ObfRetrofitNoUrlToString obfRetrofit = new ObfRetrofitNoUrlToString(rawClient);
        assertTrue(RetrofitNetworkProbe.isRetrofitLike(obfRetrofit));

        OkHttpNetworkProbe okProbe = new OkHttpNetworkProbe();
        RetrofitNetworkProbe retrofitProbe = new RetrofitNetworkProbe(okProbe);
        retrofitProbe.addRootProvider(c -> Collections.singletonList(
                new ObjectGraphScanner.NamedRoot("xhsObf", obfRetrofit)
        ));

        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.xingin.xhs", "com.xingin.xhs"
        );
        NetworkProbe.AttachResult attach = retrofitProbe.scanAndAttach(ctx, pipeline, registry);
        assertEquals(1, attach.discoveredClients);
        assertEquals(1, attach.newlyAttachedClients);

        rawClient.a(new ObfRequest(
                "GET",
                "https://edith.xiaohongshu.com/api/sns/v1/feed",
                new ObfHeaders("X-Trace", "t99"),
                null
        )).a();

        assertEquals(1, captured.size());
        assertEquals("GET edith.xiaohongshu.com/api/sns/v1/feed", captured.get(0).endpointKey);
        assertFalse(liveBody.consumed.get());
    }

    @Test
    public void trafficProbePluginExtractsViewModelFromActivityAndRecognizesWrapperStubs() throws Exception {
        assertTrue(ZygiskEntry.isStubApplicationClassName("com.netease.nis.wrapper.MyApplication"));
        assertTrue(ZygiskEntry.isStubApplicationClassName("com.secneo.apkwrapper.AW"));
        assertTrue(ZygiskEntry.isStubApplicationClassName("com.qihoo.util.StubApplication"));
        assertTrue(ZygiskEntry.isStubApplicationClassName("s.h.e.l.l.S"));
        assertFalse(ZygiskEntry.isStubApplicationClassName("com.coolapk.market.CoolMarketApplication"));

        List<CaptureRecord> captured = new ArrayList<>();
        ObfResponseBody liveBody = new ObfResponseBody("application/json", "{\"items\":[]}");
        ObfResponse scripted = new ObfResponse(200, new ObfHeaders("Content-Type", "application/json"), liveBody);
        ObfOkHttpClient obfClient = new ObfOkHttpClient(scripted);

        FakeViewModelActivity act = new FakeViewModelActivity();
        act.getViewModelStore().put("feedVm", new FakeFeedViewModel(obfClient));

        TrafficProbePlugin plugin = new TrafficProbePlugin(
                Collections.singleton("com.coolapk.market"),
                captured::add,
                CaptureRecordProcessor.PASSTHROUGH,
                new long[0]
        );
        plugin.getPageTracker().recordActivityInstance(act);

        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.coolapk.market", "com.coolapk.market"
        );
        plugin.onAttach(ctx);

        assertEquals(1, plugin.getClientRegistry().countAlive(HostClientRegistry.ClientType.OKHTTP));
        obfClient.a(new ObfRequest(
                "GET",
                "https://api.coolapk.com/v6/main/indexV8",
                new ObfHeaders("X-App-Id", "com.coolapk.market"),
                null
        )).a();
        assertEquals(1, captured.size());
        assertEquals("GET api.coolapk.com/v6/main/indexV8", captured.get(0).endpointKey);
        plugin.onDetach();
    }

    @Test
    public void perClassClassificationCachesRemainConsistentAcrossRepeatedCalls() {
        ObfResponse scripted = new ObfResponse(
                200,
                new ObfHeaders("Content-Type", "application/json"),
                new ObfResponseBody("application/json", "{}")
        );
        ObfOkHttpClient okClient = new ObfOkHttpClient(scripted);
        ObfRetrofitNoUrlToString retrofit = new ObfRetrofitNoUrlToString(okClient);
        Object unrelated = new FakeFeedViewModel("not-a-client");

        for (int i = 0; i < 5; i++) {
            assertTrue(OkHttpNetworkProbe.isOkHttpClient(okClient));
            assertFalse(OkHttpNetworkProbe.isOkHttpClient(unrelated));
            assertFalse(OkHttpNetworkProbe.isOkHttpClient(retrofit));
            assertTrue(RetrofitNetworkProbe.isRetrofitLike(retrofit));
            assertFalse(RetrofitNetworkProbe.isRetrofitLike(unrelated));
            assertFalse(RetrofitNetworkProbe.isRetrofitLike(okClient));
        }
    }
}
