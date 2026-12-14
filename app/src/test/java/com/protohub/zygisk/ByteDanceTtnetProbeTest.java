package com.protohub.zygisk;

import com.protohub.zygisk.bridge.HostClientRegistry;
import com.protohub.zygisk.capture.CaptureObservationScope;
import com.protohub.zygisk.capture.CapturePipeline;
import com.protohub.zygisk.capture.CaptureRecord;
import com.protohub.zygisk.capture.CaptureRecordProcessor;
import com.protohub.zygisk.capture.PreciseRedundancySampler;
import com.protohub.zygisk.capture.TrafficNoiseFilter;
import com.protohub.zygisk.probe.ByteDanceTtnetProbe;
import com.protohub.zygisk.runtime.AppRuntimeContext;

import org.junit.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ByteDanceTtnetProbeTest {

    // ---- Synthetic ByteDance Retrofit2 / TTNet fakes ----

    public interface FakeTtnetInterceptor {
        FakeTtnetSsResponse intercept(FakeTtnetChain chain) throws Exception;
    }

    public interface FakeTtnetChain {
        FakeTtnetRequest request();
        FakeTtnetSsResponse proceed(FakeTtnetRequest request) throws Exception;
    }

    public static final class FakeTtnetHeader {
        private final String name;
        private final String value;

        public FakeTtnetHeader(String name, String value) {
            this.name = name;
            this.value = value;
        }

        public String getName() { return name; }
        public String getValue() { return value; }
    }

    public static final class FakeTtnetTypedByteArray {
        private final String mimeType;
        private final byte[] bytes;

        public FakeTtnetTypedByteArray(String mimeType, String text) {
            this.mimeType = mimeType;
            this.bytes = text.getBytes(StandardCharsets.UTF_8);
        }

        public String mimeType() { return mimeType; }
        public long length() { return bytes.length; }
        public byte[] getBytes() { return bytes; }
        public void writeTo(OutputStream out) throws IOException { out.write(bytes); }
    }

    public static final class FakeTtnetRequest {
        private final String method;
        private final String url;
        private final List<FakeTtnetHeader> headers;
        private final FakeTtnetTypedByteArray body;

        public FakeTtnetRequest(String method, String url, List<FakeTtnetHeader> headers, FakeTtnetTypedByteArray body) {
            this.method = method;
            this.url = url;
            this.headers = headers;
            this.body = body;
        }

        public String getMethod() { return method; }
        public String getUrl() { return url; }
        public List<FakeTtnetHeader> getHeaders() { return headers; }
        public FakeTtnetTypedByteArray getBody() { return body; }
    }

    public static final class FakeTtnetRawResponse {
        private final int status;
        private final List<FakeTtnetHeader> headers;
        private final FakeTtnetTypedByteArray body;

        public FakeTtnetRawResponse(int status, List<FakeTtnetHeader> headers, FakeTtnetTypedByteArray body) {
            this.status = status;
            this.headers = headers;
            this.body = body;
        }

        public int getStatus() { return status; }
        public List<FakeTtnetHeader> getHeaders() { return headers; }
        public FakeTtnetTypedByteArray getBody() { return body; }
    }

    public static final class FakeTtnetSsResponse {
        private final FakeTtnetRawResponse raw;
        private final Object body;

        public FakeTtnetSsResponse(FakeTtnetRawResponse raw, Object body) {
            this.raw = raw;
            this.body = body;
        }

        public int code() { return raw.getStatus(); }
        public List<FakeTtnetHeader> headers() { return raw.getHeaders(); }
        public FakeTtnetRawResponse raw() { return raw; }
        public Object body() { return body; }
    }

    public static final class FakeTtnetRetrofit {
        @SuppressWarnings("unused")
        public final Object mHttpClient = new Object();
        public List<FakeTtnetInterceptor> mInterceptors = new ArrayList<>();

        public FakeTtnetSsResponse execute(FakeTtnetRequest req, FakeTtnetSsResponse terminal, AtomicBoolean scopeSeen)
                throws Exception {
            return dispatch(0, req, terminal, scopeSeen);
        }

        private FakeTtnetSsResponse dispatch(
                int idx,
                FakeTtnetRequest req,
                FakeTtnetSsResponse terminal,
                AtomicBoolean scopeSeen
        ) throws Exception {
            if (idx >= mInterceptors.size()) {
                if (scopeSeen != null && CaptureObservationScope.isClientProbeActive()) {
                    scopeSeen.set(true);
                }
                return terminal;
            }
            FakeTtnetInterceptor cur = mInterceptors.get(idx);
            return cur.intercept(new FakeTtnetChain() {
                @Override public FakeTtnetRequest request() { return req; }
                @Override public FakeTtnetSsResponse proceed(FakeTtnetRequest r) throws Exception {
                    return dispatch(idx + 1, r, terminal, scopeSeen);
                }
            });
        }
    }

    public static final class FakeRetrofitUtils {
        public static List<FakeTtnetInterceptor> sInterceptors = new ArrayList<>();
    }

    @Test
    public void attachesToByteDanceRetrofitAndStaticRegistryAndCapturesTtnetTraffic() throws Exception {
        List<CaptureRecord> captured = new ArrayList<>();
        CapturePipeline pipeline = new CapturePipeline(
                new TrafficNoiseFilter(),
                new PreciseRedundancySampler(),
                null,
                CaptureRecordProcessor.PASSTHROUGH,
                captured::add
        );
        HostClientRegistry registry = new HostClientRegistry();
        AppRuntimeContext ctx = new AppRuntimeContext(
                null, getClass().getClassLoader(), "com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme");

        FakeTtnetRetrofit retrofit = new FakeTtnetRetrofit();
        assertTrue(ByteDanceTtnetProbe.isByteDanceRetrofit(retrofit));

        ByteDanceTtnetProbe probe = new ByteDanceTtnetProbe();
        assertTrue(probe.attachRetrofit(retrofit, ctx, pipeline, registry));
        assertEquals(1, registry.countAlive(HostClientRegistry.ClientType.TTNET));
        assertEquals(1, retrofit.mInterceptors.size());

        FakeTtnetRequest req = new FakeTtnetRequest(
                "POST",
                "https://api.amemv.com/aweme/v1/feed/?cursor=0",
                Collections.singletonList(new FakeTtnetHeader("X-Gorgon", "raw-sig")),
                new FakeTtnetTypedByteArray("application/json", "{\"count\":20}")
        );
        String respJson = "{\"status_code\":0,\"aweme_list\":[{\"id\":\"123\"}]}";
        FakeTtnetSsResponse terminal = new FakeTtnetSsResponse(
                new FakeTtnetRawResponse(
                        200,
                        Collections.singletonList(new FakeTtnetHeader("Content-Type", "application/json")),
                        new FakeTtnetTypedByteArray("application/json", respJson)
                ),
                respJson
        );
        AtomicBoolean scopeActiveDuringProceed = new AtomicBoolean(false);
        FakeTtnetSsResponse returned = retrofit.execute(req, terminal, scopeActiveDuringProceed);

        assertEquals(terminal, returned);
        assertTrue(scopeActiveDuringProceed.get());
        assertEquals(1, captured.size());
        CaptureRecord rec = captured.get(0);
        assertEquals("ttnet", rec.stack);
        assertEquals("POST", rec.method);
        assertEquals("https://api.amemv.com/aweme/v1/feed/?cursor=0", rec.url);
        assertEquals("raw-sig", rec.requestHeaders.get("X-Gorgon"));
        assertEquals("{\"count\":20}", rec.requestBody);
        assertEquals(200, rec.statusCode);
        assertEquals(respJson, rec.responseBody);

        // Also verify static RetrofitUtils.sInterceptors attachment
        FakeRetrofitUtils.sInterceptors = new ArrayList<>();
        try {
            assertTrue(probe.attachStaticRegistry(FakeRetrofitUtils.class, ctx, pipeline, registry));
            assertEquals(1, FakeRetrofitUtils.sInterceptors.size());
            FakeTtnetRequest req2 = new FakeTtnetRequest(
                    "GET",
                    "https://api.amemv.com/aweme/v1/user/profile/",
                    Arrays.asList(new FakeTtnetHeader("X-Token", "t1")),
                    null
            );
            FakeTtnetSsResponse resp2 = new FakeTtnetSsResponse(
                    new FakeTtnetRawResponse(
                            200,
                            Collections.singletonList(new FakeTtnetHeader("Content-Type", "application/json")),
                            new FakeTtnetTypedByteArray("application/json", "{\"user\":\"demo\"}")
                    ),
                    "{\"user\":\"demo\"}"
            );
            FakeRetrofitUtils.sInterceptors.get(0).intercept(new FakeTtnetChain() {
                @Override public FakeTtnetRequest request() { return req2; }
                @Override public FakeTtnetSsResponse proceed(FakeTtnetRequest r) { return resp2; }
            });
            assertEquals(2, captured.size());
            assertEquals("ttnet", captured.get(1).stack);
            assertEquals("GET api.amemv.com/aweme/v1/user/profile/", captured.get(1).endpointKey);
        } finally {
            FakeRetrofitUtils.sInterceptors = new ArrayList<>();
        }
    }
}
