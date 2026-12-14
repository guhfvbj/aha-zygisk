package com.protohub.zygisk;

import com.protohub.zygisk.bridge.CompositeProtocolExecutor;
import com.protohub.zygisk.bridge.HostClientRegistry;
import com.protohub.zygisk.bridge.ProtocolRequest;
import com.protohub.zygisk.bridge.ProtocolResponse;
import com.protohub.zygisk.runtime.AppRuntimeContext;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class HostBridgeTest {

    // ---- Simulated OkHttp classes in enclosing namespace for OkHttpProtocolExecutor ----

    public static final class MediaType {
        final String raw;
        private MediaType(String raw) { this.raw = raw; }
        public static MediaType parse(String raw) { return new MediaType(raw); }
    }

    public static final class RequestBody {
        final MediaType mediaType;
        final String content;

        private RequestBody(MediaType mediaType, String content) {
            this.mediaType = mediaType;
            this.content = content;
        }

        public static RequestBody create(MediaType mediaType, String content) {
            return new RequestBody(mediaType, content);
        }
    }

    public static final class Request {
        final String url;
        final String method;
        final Map<String, String> headers;
        final RequestBody body;

        Request(String url, String method, Map<String, String> headers, RequestBody body) {
            this.url = url;
            this.method = method;
            this.headers = headers;
            this.body = body;
        }

        public static final class Builder {
            private String url = "";
            private String method = "GET";
            private final Map<String, String> headers = new LinkedHashMap<>();
            private RequestBody body;

            public Builder url(String url) { this.url = url; return this; }
            public Builder header(String k, String v) { this.headers.put(k, v); return this; }
            public Builder method(String method, RequestBody body) {
                this.method = method;
                this.body = body;
                return this;
            }
            public Request build() { return new Request(url, method, headers, body); }
        }
    }

    public static final class ResponseBody {
        private final String content;
        ResponseBody(String content) { this.content = content; }
        public String string() { return content; }
    }

    public static final class Response {
        private final int code;
        private final Map<String, String> headers;
        private final ResponseBody body;
        boolean closed = false;

        Response(int code, Map<String, String> headers, String body) {
            this.code = code;
            this.headers = headers;
            this.body = new ResponseBody(body);
        }

        public int code() { return code; }
        public Map<String, String> headers() { return headers; }
        public ResponseBody body() { return body; }
        public void close() { closed = true; }
    }

    public static final class Call {
        private final Request req;
        Call(Request req) { this.req = req; }
        public Response execute() {
            String echo = "{\"method\":\"" + req.method
                    + "\",\"url\":\"" + req.url
                    + "\",\"body\":" + (req.body != null ? req.body.content : "null") + "}";
            return new Response(200, Collections.singletonMap("x-bridge", "ok"), echo);
        }
    }

    public static final class FakeExecOkHttpClient {
        Request lastRequest;
        public Call newCall(Request req) {
            this.lastRequest = req;
            return new Call(req);
        }
    }

    // ---- Simulated MTOP classes in enclosing namespace for MtopProtocolExecutor ----

    public static final class MtopRequest {
        public String apiName;
        public String version;
        public String data;
        public boolean needEcode;
        public boolean needSession;

        public void setApiName(String v) { this.apiName = v; }
        public void setVersion(String v) { this.version = v; }
        public void setData(String v) { this.data = v; }
        public void setNeedEcode(boolean v) { this.needEcode = v; }
        public void setNeedSession(boolean v) { this.needSession = v; }
    }

    public static final class MtopResponse {
        public int responseCode = 200;
        public String retCode = "SUCCESS";
        public String retMsg = "OK";
        public Map<String, List<String>> headerFields = Collections.singletonMap("x-mtop", Collections.singletonList("yes"));
        public byte[] bytedata;

        public int getResponseCode() { return responseCode; }
        public String getRetCode() { return retCode; }
        public String getRetMsg() { return retMsg; }
        public Map<String, List<String>> getHeaderFields() { return headerFields; }
        public byte[] getBytedata() { return bytedata; }
    }

    public static final class MtopBusiness {
        private final MtopRequest req;
        private Map<String, String> headers = Collections.emptyMap();

        private MtopBusiness(MtopRequest req) { this.req = req; }

        public static MtopBusiness build(FakeExecMtop mtop, MtopRequest req) {
            mtop.lastRequest = req;
            return new MtopBusiness(req);
        }

        public MtopBusiness headers(Map<String, String> h) {
            this.headers = h;
            return this;
        }

        public MtopResponse syncRequest() {
            MtopResponse r = new MtopResponse();
            String json = "{\"api\":\"" + req.apiName + "\",\"v\":\"" + req.version
                    + "\",\"hdrCount\":" + headers.size() + "}";
            r.bytedata = json.getBytes(StandardCharsets.UTF_8);
            return r;
        }
    }

    public static final class FakeExecMtop {
        MtopRequest lastRequest;
    }

    @Test
    public void hostClientRegistryDeduplicatesByIdentityAndSupportsTags() {
        HostClientRegistry registry = new HostClientRegistry();
        Object clientA = new Object();
        Object clientB = new Object();

        assertTrue(registry.register(HostClientRegistry.ClientType.OKHTTP, "primary", clientA));
        assertFalse("duplicate object identity must be rejected",
                registry.register(HostClientRegistry.ClientType.OKHTTP, "alias", clientA));
        assertTrue(registry.register(HostClientRegistry.ClientType.OKHTTP, "secondary", clientB));

        assertEquals(2, registry.countAlive(HostClientRegistry.ClientType.OKHTTP));
        assertSame(clientA, registry.getPrimary(HostClientRegistry.ClientType.OKHTTP));
        assertSame(clientB, registry.getByTag(HostClientRegistry.ClientType.OKHTTP, "secondary"));

        registry.clear();
        assertEquals(0, registry.totalAliveCount());
    }

    @Test
    public void compositeProtocolExecutorDispatchesOkHttpAndMtopRequests() {
        HostClientRegistry registry = new HostClientRegistry();
        FakeExecOkHttpClient okClient = new FakeExecOkHttpClient();
        FakeExecMtop mtopClient = new FakeExecMtop();

        registry.register(HostClientRegistry.ClientType.OKHTTP, "default", okClient);
        registry.register(HostClientRegistry.ClientType.MTOP, "INNER", mtopClient);

        CompositeProtocolExecutor executor = new CompositeProtocolExecutor();
        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.example.demo", "com.example.demo"
        );

        // 1. Declarative OkHttp POST execution
        ProtocolRequest okReq = ProtocolRequest.builder()
                .preferredClient(HostClientRegistry.ClientType.OKHTTP)
                .method("POST")
                .url("https://api.example.com/v1/search")
                .queryParam("q", "coffee")
                .header("X-Client", "protohub")
                .body("{\"page\":1}")
                .build();

        ProtocolResponse okResp = executor.execute(okReq, registry, ctx);
        assertTrue(okResp.success);
        assertEquals(200, okResp.statusCode);
        assertEquals("okhttp-executor", okResp.executedBy);
        assertEquals("ok", okResp.headers.get("x-bridge"));
        assertTrue(okResp.body.contains("q=coffee"));
        assertTrue(okResp.body.contains("\"page\":1"));
        assertNotNull(okClient.lastRequest);
        assertEquals("protohub", okClient.lastRequest.headers.get("X-Client"));

        // 2. Declarative MTOP execution
        ProtocolRequest mtopReq = ProtocolRequest.builder()
                .preferredClient(HostClientRegistry.ClientType.MTOP)
                .clientTag("INNER")
                .apiName("mtop.demo.feed.list")
                .apiVersion("1.2")
                .needSession(true)
                .header("x-custom", "1")
                .body("{\"cursor\":0}")
                .build();

        ProtocolResponse mtopResp = executor.execute(mtopReq, registry, ctx);
        assertTrue(mtopResp.success);
        assertEquals(200, mtopResp.statusCode);
        assertEquals("SUCCESS", mtopResp.retCode);
        assertEquals("mtop-executor", mtopResp.executedBy);
        assertEquals("yes", mtopResp.headers.get("x-mtop"));
        assertTrue(mtopResp.body.contains("mtop.demo.feed.list"));
        assertNotNull(mtopClient.lastRequest);
        assertTrue(mtopClient.lastRequest.needSession);

        // 3. Unsupported client type fails cleanly
        ProtocolRequest unsupported = ProtocolRequest.builder()
                .preferredClient(HostClientRegistry.ClientType.HTTPGROUP)
                .url("https://api.example.com/v1/test")
                .build();
        ProtocolResponse failResp = executor.execute(unsupported, registry, ctx);
        assertFalse(failResp.success);
        assertTrue(failResp.error.contains("unsupported-client-type"));
    }

    @Test
    public void okHttpProtocolExecutorPrefersHostAffinityAndHighestInterceptorClient() {
        HostClientRegistry registry = new HostClientRegistry();
        FakeExecOkHttpClient imageClient = new FakeExecOkHttpClient();
        FakeExecOkHttpClient apiClient = new FakeExecOkHttpClient();

        // Register bare imageClient FIRST (so getPrimary would otherwise pick it!)
        registry.register(HostClientRegistry.ClientType.OKHTTP, "glide", imageClient);
        registry.register(HostClientRegistry.ClientType.OKHTTP, "api", apiClient);
        registry.recordInterceptorCount(HostClientRegistry.ClientType.OKHTTP, imageClient, 1);
        registry.recordInterceptorCount(HostClientRegistry.ClientType.OKHTTP, apiClient, 5);
        registry.recordHostAffinity("api.coolapk.com", apiClient);

        CompositeProtocolExecutor executor = new CompositeProtocolExecutor();
        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.coolapk.market", "com.coolapk.market"
        );

        // Request to sibling subdomain api2.coolapk.com must select apiClient via parent-domain affinity
        ProtocolRequest req = ProtocolRequest.builder()
                .preferredClient(HostClientRegistry.ClientType.OKHTTP)
                .method("GET")
                .url("https://api2.coolapk.com/v6/main/indexV8")
                .build();
        ProtocolResponse resp = executor.execute(req, registry, ctx);
        assertTrue(resp.success);
        assertNotNull(apiClient.lastRequest);
        assertEquals(null, imageClient.lastRequest);
    }
}
