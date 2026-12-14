package com.protohub.zygisk;

import com.protohub.zygisk.bridge.HostClientRegistry;
import com.protohub.zygisk.capture.AuthSnapshotVault;
import com.protohub.zygisk.capture.CaptureObservationScope;
import com.protohub.zygisk.capture.CapturePipeline;
import com.protohub.zygisk.capture.CaptureRecord;
import com.protohub.zygisk.capture.CaptureRecordProcessor;
import com.protohub.zygisk.capture.PreciseRedundancySampler;
import com.protohub.zygisk.capture.SettledEndpointRegistry;
import com.protohub.zygisk.capture.TrafficNoiseFilter;
import com.protohub.zygisk.probe.JsseTlsNetworkProbe;
import com.protohub.zygisk.probe.tls.HpackDecoder;
import com.protohub.zygisk.probe.tls.Http2StreamParser;
import com.protohub.zygisk.probe.tls.ObservingSSLSocket;
import com.protohub.zygisk.probe.tls.ObservingSSLSocketFactory;
import com.protohub.zygisk.probe.tls.ProtoHubJsseProvider;
import com.protohub.zygisk.probe.tls.TlsStreamObserver;
import com.protohub.zygisk.runtime.AppRuntimeContext;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

import javax.net.ssl.HandshakeCompletedListener;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class JsseTlsProbeTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    // ---- Mock Conscrypt-like SSLSocket for deterministic unit testing ----

    private static final class MockConscryptSSLSocket extends SSLSocket {
        final ByteArrayOutputStream writtenByClient = new ByteArrayOutputStream();
        final InputStream serverToClient;
        String capturedHostname;
        boolean capturedSessionTickets;
        byte[] capturedAlpn;

        MockConscryptSSLSocket(byte[] serverResponseBytes) {
            this.serverToClient = new ByteArrayInputStream(
                    serverResponseBytes != null ? serverResponseBytes : new byte[0]);
        }

        @SuppressWarnings("unused")
        public void setHostname(String hostname) {
            this.capturedHostname = hostname;
        }

        @SuppressWarnings("unused")
        public void setUseSessionTickets(boolean use) {
            this.capturedSessionTickets = use;
        }

        @SuppressWarnings("unused")
        public void setAlpnProtocols(byte[] protocols) {
            this.capturedAlpn = protocols;
        }

        @SuppressWarnings("unused")
        public byte[] getAlpnSelectedProtocol() {
            return "http/1.1".getBytes(StandardCharsets.US_ASCII);
        }

        @Override public InputStream getInputStream() { return serverToClient; }
        @Override public OutputStream getOutputStream() { return writtenByClient; }
        @Override public String[] getSupportedCipherSuites() { return new String[0]; }
        @Override public String[] getEnabledCipherSuites() { return new String[0]; }
        @Override public void setEnabledCipherSuites(String[] suites) {}
        @Override public String[] getSupportedProtocols() { return new String[0]; }
        @Override public String[] getEnabledProtocols() { return new String[0]; }
        @Override public void setEnabledProtocols(String[] protocols) {}
        @Override public SSLSession getSession() { return null; }
        @Override public void addHandshakeCompletedListener(HandshakeCompletedListener listener) {}
        @Override public void removeHandshakeCompletedListener(HandshakeCompletedListener listener) {}
        @Override public void startHandshake() {}
        @Override public void setUseClientMode(boolean mode) {}
        @Override public boolean getUseClientMode() { return true; }
        @Override public void setNeedClientAuth(boolean need) {}
        @Override public boolean getNeedClientAuth() { return false; }
        @Override public void setWantClientAuth(boolean want) {}
        @Override public boolean getWantClientAuth() { return false; }
        @Override public void setEnableSessionCreation(boolean flag) {}
        @Override public boolean getEnableSessionCreation() { return true; }
    }

    @Test
    public void http1StreamParserHandlesContentLengthChunkedGzipKeepAliveAndBinaryPassthrough() throws Exception {
        List<CaptureRecord> records = new ArrayList<>();
        TlsStreamObserver observer = new TlsStreamObserver("api.example.com", 443, true, records::add, null);

        // Exchange 1: GET with Content-Length response
        byte[] req1 = ("GET /api/v1/feed?page=1 HTTP/1.1\r\n"
                + "Host: api.example.com\r\n"
                + "X-Client: unit\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        String body1 = "{\"items\":[1,2]}";
        byte[] resp1 = ("HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/json\r\n"
                + "Content-Length: " + body1.length() + "\r\n\r\n"
                + body1).getBytes(StandardCharsets.UTF_8);

        observer.onWrite(req1, 0, req1.length, false);
        observer.onRead(resp1, 0, resp1.length);

        assertEquals(1, records.size());
        assertEquals("jsse-tls", records.get(0).stack);
        assertEquals("GET", records.get(0).method);
        assertEquals("https://api.example.com/api/v1/feed?page=1", records.get(0).url);
        assertEquals(200, records.get(0).statusCode);
        assertEquals(body1, records.get(0).responseBody);

        // Exchange 2 on same keep-alive socket: POST + chunked gzipped response split across chunks
        String reqBody2 = "{\"action\":\"like\",\"id\":42}";
        byte[] req2 = ("POST /api/v1/submit HTTP/1.1\r\n"
                + "Host: api.example.com:443\r\n"
                + "Content-Type: application/json\r\n"
                + "Content-Length: " + reqBody2.length() + "\r\n\r\n"
                + reqBody2).getBytes(StandardCharsets.UTF_8);
        String respJson2 = "{\"ok\":true,\"liked\":42}";
        byte[] gzipped2 = gzip(respJson2.getBytes(StandardCharsets.UTF_8));

        ByteArrayOutputStream resp2Out = new ByteArrayOutputStream();
        resp2Out.write(("HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Encoding: gzip\r\n"
                + "Transfer-Encoding: chunked\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        int split = gzipped2.length / 2;
        resp2Out.write((Integer.toHexString(split) + "\r\n").getBytes(StandardCharsets.US_ASCII));
        resp2Out.write(gzipped2, 0, split);
        resp2Out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
        resp2Out.write((Integer.toHexString(gzipped2.length - split) + "\r\n").getBytes(StandardCharsets.US_ASCII));
        resp2Out.write(gzipped2, split, gzipped2.length - split);
        resp2Out.write("\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        byte[] resp2 = resp2Out.toByteArray();

        observer.onWrite(req2, 0, req2.length, false);
        // Feed server response in small 11-byte fragments
        for (int i = 0; i < resp2.length; i += 11) {
            observer.onRead(resp2, i, Math.min(11, resp2.length - i));
        }

        assertEquals(2, records.size());
        assertEquals("POST", records.get(1).method);
        assertEquals("https://api.example.com/api/v1/submit", records.get(1).url);
        assertEquals(reqBody2, records.get(1).requestBody);
        assertEquals(200, records.get(1).statusCode);
        assertEquals(respJson2, records.get(1).responseBody);

        // Non-HTTP binary protocol switches immediately to passthrough
        List<CaptureRecord> binRecords = new ArrayList<>();
        TlsStreamObserver binObs = new TlsStreamObserver("binary.example.com", 9000, true, binRecords::add, null);
        byte[] binPayload = new byte[]{0x00, 0x01, 0x02, 0x7f, (byte) 0x80, 0x55, 0x44, 0x33};
        binObs.onWrite(binPayload, 0, binPayload.length, false);
        assertTrue(binObs.isPassthrough());
        assertTrue(binRecords.isEmpty());
    }

    @Test
    public void http2StreamParserAndHpackDecodeMultiplexedGzipAndRstStream() throws Exception {
        List<CaptureRecord> records = new ArrayList<>();
        TlsStreamObserver observer = new TlsStreamObserver("h2.example.com", 443, true, records::add, null);

        ByteArrayOutputStream clientWire = new ByteArrayOutputStream();
        clientWire.write(Http2StreamParser.CLIENT_PREFACE);

        // Stream 1 HEADERS: :method POST (idx 3), :scheme https (idx 7),
        // literal incremental :authority (idx 1) Huffman("api.example.com"),
        // literal without index :path (idx 4) Huffman("/v2/items?p=1"),
        // literal incremental custom header "x-trace" = "abc"
        ByteArrayOutputStream h1 = new ByteArrayOutputStream();
        h1.write(0x80 | 3); // :method POST
        h1.write(0x80 | 7); // :scheme https
        h1.write(0x40 | 1); // incremental :authority -> enters dynamic table at index 62!
        writeHpackString(h1, "api.example.com", true);
        h1.write(0x04); // without indexing :path
        writeHpackString(h1, "/v2/items?p=1", true);
        h1.write(0x40); // incremental new name
        writeHpackString(h1, "x-trace", true);
        writeHpackString(h1, "abc", false);
        writeH2Frame(clientWire, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1, h1.toByteArray());

        // Stream 1 DATA with END_STREAM
        byte[] reqBody = "{\"q\":\"test\"}".getBytes(StandardCharsets.UTF_8);
        writeH2Frame(clientWire, 0x0 /* DATA */, 0x1 /* END_STREAM */, 1, reqBody);

        // Stream 3 HEADERS (interleaved): :method GET (idx 2), :scheme https (idx 7),
        // indexed dynamic :authority (idx 62!), :path /v2/cancel
        ByteArrayOutputStream h3 = new ByteArrayOutputStream();
        h3.write(0x80 | 2);
        h3.write(0x80 | 7);
        h3.write(0x80 | 62); // dynamic table entry from stream 1!
        h3.write(0x04);
        writeHpackString(h3, "/v2/cancel", false);
        writeH2Frame(clientWire, 0x1 /* HEADERS */, 0x5 /* END_HEADERS|END_STREAM */, 3, h3.toByteArray());

        byte[] clientBytes = clientWire.toByteArray();
        // Feed fragmented client bytes
        for (int i = 0; i < clientBytes.length; i += 9) {
            observer.onWrite(clientBytes, i, Math.min(9, clientBytes.length - i), false);
        }

        // Server wire: RST_STREAM on stream 3, then HEADERS + PADDED gzipped DATA on stream 1
        ByteArrayOutputStream serverWire = new ByteArrayOutputStream();
        writeH2Frame(serverWire, 0x3 /* RST_STREAM */, 0, 3, new byte[]{0, 0, 0, 8});

        ByteArrayOutputStream sh1 = new ByteArrayOutputStream();
        sh1.write(0x80 | 8); // :status 200
        sh1.write(0x00 | 15); // literal without index (nameIdx >= 15 -> use 4-bit prefix 15 + ext)
        // Simpler: use incremental indexing (6-bit prefix) for content-type (31) and content-encoding (26)
        sh1.reset();
        sh1.write(0x80 | 8); // :status 200
        sh1.write(0x40 | 31); // content-type
        writeHpackString(sh1, "application/json", true);
        sh1.write(0x40 | 26); // content-encoding
        writeHpackString(sh1, "gzip", true);
        writeH2Frame(serverWire, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1, sh1.toByteArray());

        String respJson = "{\"items\":[{\"id\":7,\"name\":\"h2-ok\"}]}";
        byte[] gz = gzip(respJson.getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream paddedData = new ByteArrayOutputStream();
        paddedData.write(3); // padLength = 3
        paddedData.write(gz);
        paddedData.write(new byte[]{0, 0, 0}); // 3 padding bytes
        writeH2Frame(serverWire, 0x0 /* DATA */, 0x9 /* PADDED|END_STREAM */, 1, paddedData.toByteArray());

        byte[] serverBytes = serverWire.toByteArray();
        for (int i = 0; i < serverBytes.length; i += 7) {
            observer.onRead(serverBytes, i, Math.min(7, serverBytes.length - i));
        }

        assertEquals(1, records.size());
        CaptureRecord rec = records.get(0);
        assertEquals("jsse-tls", rec.stack);
        assertEquals("POST", rec.method);
        assertEquals("https://api.example.com/v2/items?p=1", rec.url);
        assertEquals("abc", rec.requestHeaders.get("x-trace"));
        assertEquals("{\"q\":\"test\"}", rec.requestBody);
        assertEquals(200, rec.statusCode);
        assertEquals(respJson, rec.responseBody);
    }

    @Test
    public void protoHubJsseProviderResolvesWithoutRecursionCapturesEarlyAndSuppressesUnderClientScope()
            throws Exception {
        JsseTlsNetworkProbe probe = JsseTlsNetworkProbe.getInstance();
        probe.uninstallForTest();
        try {
            assertTrue(JsseTlsNetworkProbe.installEarly("com.example.demo"));
            assertTrue(probe.isInstalled());

            // SSLContext.getInstance("TLS") must resolve ProtoHubJSSE cleanly without infinite recursion
            SSLContext ctx = SSLContext.getInstance("TLS");
            assertEquals(ProtoHubJsseProvider.PROVIDER_NAME, ctx.getProvider().getName());
            ctx.init(null, null, null);
            SSLSocketFactory factory = ctx.getSocketFactory();
            assertTrue(factory instanceof ObservingSSLSocketFactory);

            // Simulate two HTTP/1.1 exchanges on an ObservingSSLSocket:
            // #1 before bindPipeline (must buffer early and flush upon bind)
            // #2 while CaptureObservationScope is active (must be suppressed)
            String body1 = "{\"boot\":true}";
            String body2 = "{\"dup\":true}";
            byte[] serverWire = ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                    + body1.length() + "\r\n\r\n" + body1
                    + "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                    + body2.length() + "\r\n\r\n" + body2).getBytes(StandardCharsets.UTF_8);

            MockConscryptSSLSocket delegate = new MockConscryptSSLSocket(serverWire);
            ObservingSSLSocket observing = new ObservingSSLSocket(
                    delegate, probe.createStreamObserver("api.demo.test", 443));

            // Conscrypt reflection methods must delegate cleanly
            observing.setHostname("api.demo.test");
            observing.setUseSessionTickets(true);
            byte[] alpn = new byte[]{2, 'h', '2'};
            observing.setAlpnProtocols(alpn);
            assertEquals("api.demo.test", delegate.capturedHostname);
            assertTrue(delegate.capturedSessionTickets);
            assertArrayEquals(alpn, delegate.capturedAlpn);
            assertArrayEquals("http/1.1".getBytes(StandardCharsets.US_ASCII), observing.getAlpnSelectedProtocol());

            // Exchange 1: early boot call (not suppressed)
            byte[] req1 = "GET /v1/boot HTTP/1.1\r\nHost: api.demo.test\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
            observing.getOutputStream().write(req1);
            readExact(observing.getInputStream(), serverWire.length - ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                    + body2.length() + "\r\n\r\n" + body2).length());

            // Exchange 2: inside CaptureObservationScope (must be suppressed!)
            byte[] req2 = "GET /v1/okhttp-owned HTTP/1.1\r\nHost: api.demo.test\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
            CaptureObservationScope.enter();
            try {
                observing.getOutputStream().write(req2);
            } finally {
                CaptureObservationScope.exit();
            }
            readToEof(observing.getInputStream());
            observing.close();

            List<CaptureRecord> captured = new ArrayList<>();
            CapturePipeline pipeline = new CapturePipeline(
                    new TrafficNoiseFilter(),
                    new PreciseRedundancySampler(),
                    null,
                    CaptureRecordProcessor.PASSTHROUGH,
                    captured::add
            );
            AppRuntimeContext runtimeCtx = new AppRuntimeContext(
                    null, getClass().getClassLoader(), "com.example.demo", "com.example.demo");
            int flushed = probe.bindPipeline(runtimeCtx, pipeline);

            assertEquals(1, flushed);
            assertEquals(1, captured.size());
            assertEquals("https://api.demo.test/v1/boot", captured.get(0).url);
            assertEquals("com.example.demo", captured.get(0).packageName);
            assertEquals(1L, probe.getTotalSuppressed());

            // Fail-open check: throwing emitter must never throw into socket I/O
            AtomicInteger emitterCalls = new AtomicInteger(0);
            TlsStreamObserver throwingObs = new TlsStreamObserver(
                    "failopen.test", 443, true,
                    rec -> {
                        emitterCalls.incrementAndGet();
                        throw new IllegalStateException("simulated observer error");
                    },
                    null
            );
            byte[] respOk = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".getBytes(StandardCharsets.US_ASCII);
            MockConscryptSSLSocket failOpenDelegate = new MockConscryptSSLSocket(respOk);
            ObservingSSLSocket failOpenSocket = new ObservingSSLSocket(failOpenDelegate, throwingObs);
            failOpenSocket.getOutputStream().write("GET /ping HTTP/1.1\r\nHost: failopen.test\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            byte[] readBack = readToEof(failOpenSocket.getInputStream());
            assertArrayEquals(respOk, readBack);
            assertEquals(1, emitterCalls.get());
            assertTrue(throwingObs.isPassthrough());
        } finally {
            probe.uninstallForTest();
        }
    }

    @Test
    public void earlyDropsMediaAndSettledBodiesInHttp1AndHttp2AndSupportsAuthOnlyPassthroughAndHeadersOnly()
            throws Exception {
        // 1. HTTP/1.1 early-drop for image/jpeg & settled endpoint (calling onAuthHeadersObserved for settled!)
        List<CaptureRecord> h1Records = new ArrayList<>();
        AtomicInteger earlySkips = new AtomicInteger(0);
        AtomicInteger authCallbacks = new AtomicInteger(0);
        List<String> authCookies = new ArrayList<>();

        TlsStreamObserver.StreamPolicy policy = new TlsStreamObserver.StreamPolicy() {
            @Override
            public boolean shouldSkipEndpoint(String method, String url) {
                return url != null && url.contains("/v1/settled");
            }

            @Override
            public void onAuthHeadersObserved(String url, Map<String, String> reqH, Map<String, String> respH) {
                authCallbacks.incrementAndGet();
                if (respH != null && respH.containsKey("Set-Cookie")) {
                    authCookies.add(respH.get("Set-Cookie"));
                }
            }

            @Override
            public void onEarlyBodySkipped() {
                earlySkips.incrementAndGet();
            }
        };

        TlsStreamObserver h1Obs = new TlsStreamObserver("cdn.demo.test", 443, true, h1Records::add, null, policy);

        // Exchange A: binary image/jpeg response -> skipped early without emitting CaptureRecord or auth callback
        byte[] imgReq = "GET /pic/123 HTTP/1.1\r\nHost: cdn.demo.test\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        byte[] fakeJpeg = new byte[4096];
        byte[] imgRespHdr = ("HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: "
                + fakeJpeg.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        h1Obs.onWrite(imgReq, 0, imgReq.length, false);
        h1Obs.onRead(imgRespHdr, 0, imgRespHdr.length);
        h1Obs.onRead(fakeJpeg, 0, fakeJpeg.length);
        assertEquals(0, h1Records.size());
        assertEquals(1, earlySkips.get());
        assertEquals(0, authCallbacks.get());

        // Exchange B: settled API endpoint -> skipped early, NO CaptureRecord, BUT invokes onAuthHeadersObserved!
        byte[] settledReq = ("GET /v1/settled HTTP/1.1\r\nHost: api.demo.test\r\n"
                + "X-App-Token: tok-123\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        String settledBody = "{\"big\":\"ignored\"}";
        byte[] settledResp = ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                + "Set-Cookie: SESSID=jsse-h1; Path=/\r\nContent-Length: "
                + settledBody.length() + "\r\n\r\n" + settledBody).getBytes(StandardCharsets.UTF_8);
        h1Obs.onWrite(settledReq, 0, settledReq.length, false);
        h1Obs.onRead(settledResp, 0, settledResp.length);
        assertEquals(0, h1Records.size());
        assertEquals(2, earlySkips.get());
        assertEquals(1, authCallbacks.get());
        assertTrue(authCookies.get(0).contains("SESSID=jsse-h1"));

        // 2. HTTP/2 early-drop for video/mp4 response without buffering or emitting
        List<CaptureRecord> h2Records = new ArrayList<>();
        TlsStreamObserver h2Obs = new TlsStreamObserver("video.demo.test", 443, true, h2Records::add, null, policy);
        ByteArrayOutputStream cWire = new ByteArrayOutputStream();
        cWire.write(Http2StreamParser.CLIENT_PREFACE);
        ByteArrayOutputStream reqH = new ByteArrayOutputStream();
        reqH.write(0x80 | 2); // :method GET
        reqH.write(0x80 | 7); // :scheme https
        reqH.write(0x40 | 1);
        writeHpackString(reqH, "video.demo.test", false);
        reqH.write(0x04);
        writeHpackString(reqH, "/stream/chunk", false);
        writeH2Frame(cWire, 0x1, 0x5, 1, reqH.toByteArray());
        byte[] cb = cWire.toByteArray();
        h2Obs.onWrite(cb, 0, cb.length, false);

        ByteArrayOutputStream sWire = new ByteArrayOutputStream();
        ByteArrayOutputStream respH = new ByteArrayOutputStream();
        respH.write(0x80 | 8); // :status 200
        respH.write(0x40 | 31); // content-type
        writeHpackString(respH, "video/mp4", false);
        writeH2Frame(sWire, 0x1, 0x4, 1, respH.toByteArray());
        writeH2Frame(sWire, 0x0, 0x1, 1, new byte[2048]);
        byte[] sb = sWire.toByteArray();
        h2Obs.onRead(sb, 0, sb.length);
        assertEquals(0, h2Records.size());
        assertEquals(3, earlySkips.get());

        // 3. JsseTlsNetworkProbe AUTH_ONLY mode: headers-only when liveClients==0, full passthrough when liveClients>0
        File capDir = tempFolder.newFolder("jsse_auth_only");
        File settledFile = new File(capDir, SettledEndpointRegistry.FILENAME);
        try (FileOutputStream fos = new FileOutputStream(settledFile)) {
            fos.write("# mode=auth_only\n".getBytes(StandardCharsets.UTF_8));
        }
        SettledEndpointRegistry settledReg = new SettledEndpointRegistry(settledFile, 0L);
        AuthSnapshotVault vault = new AuthSnapshotVault(
                new File(capDir, AuthSnapshotVault.FILENAME),
                "com.example.jsse", "1.0", 1L, 1000L, 60_000L, 0L, System::currentTimeMillis
        );
        List<CaptureRecord> pipeRecords = new ArrayList<>();
        CapturePipeline pipeline = new CapturePipeline(
                new TrafficNoiseFilter(), new PreciseRedundancySampler(), null, null, pipeRecords::add);
        pipeline.setSettledRegistry(settledReg);
        pipeline.setAuthVault(vault);

        JsseTlsNetworkProbe probe = JsseTlsNetworkProbe.getInstance();
        probe.uninstallForTest();
        try {
            HostClientRegistry emptyRegistry = new HostClientRegistry();
            probe.setClientRegistry(emptyRegistry);
            probe.bindPipeline(null, pipeline);

            // JSSE-only app (0 live clients): headers-only mode -> creates observer, updates AuthSnapshotVault, emits 0 records
            assertFalse(probe.shouldBypassNewSocket());
            assertTrue(probe.isHeadersOnlyMode());
            TlsStreamObserver hdrOnlyObs = probe.createStreamObserver("api.kimi.test", 443);
            assertTrue(hdrOnlyObs != null && !hdrOnlyObs.isPassthrough());
            byte[] kReq = ("GET /v1/chat HTTP/1.1\r\nHost: api.kimi.test\r\n"
                    + "Authorization: Bearer kimi-jwt\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
            byte[] kResp = ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                    + "Set-Cookie: sid=k99; Path=/\r\nContent-Length: 10\r\n\r\n{\"ok\":123}").getBytes(StandardCharsets.UTF_8);
            hdrOnlyObs.onWrite(kReq, 0, kReq.length, false);
            hdrOnlyObs.onRead(kResp, 0, kResp.length);
            assertEquals(0, pipeRecords.size());
            assertEquals(1, vault.getHostCount());
            assertEquals("Bearer kimi-jwt", vault.toSnapshotJson().getJSONObject("hosts")
                    .getJSONObject("api.kimi.test").getJSONObject("headers").getString("Authorization"));

            // Once a client-level probe (OkHttp) is registered: JSSE switches immediately to zero-overhead passthrough!
            emptyRegistry.register(HostClientRegistry.ClientType.OKHTTP, "main", new Object());
            assertTrue(probe.shouldBypassNewSocket());
            assertFalse(probe.isHeadersOnlyMode());
            assertNull(probe.createStreamObserver("api.cool.test", 443));
            assertTrue(hdrOnlyObs.isPassthrough());
        } finally {
            probe.uninstallForTest();
        }
    }

    private static byte[] gzip(byte[] raw) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gos = new GZIPOutputStream(out)) {
            gos.write(raw);
        }
        return out.toByteArray();
    }

    private static void writeHpackString(ByteArrayOutputStream out, String s, boolean huffman) throws IOException {
        byte[] raw = s.getBytes(StandardCharsets.UTF_8);
        byte[] payload = huffman ? HpackDecoder.encodeHuffman(raw) : raw;
        int flag = huffman ? 0x80 : 0x00;
        if (payload.length < 127) {
            out.write(flag | payload.length);
        } else {
            out.write(flag | 127);
            int rem = payload.length - 127;
            while (rem >= 128) {
                out.write((rem & 0x7F) | 0x80);
                rem >>>= 7;
            }
            out.write(rem);
        }
        out.write(payload);
    }

    private static void writeH2Frame(
            ByteArrayOutputStream out,
            int type,
            int flags,
            int streamId,
            byte[] payload
    ) throws IOException {
        int len = payload != null ? payload.length : 0;
        out.write((len >>> 16) & 0xFF);
        out.write((len >>> 8) & 0xFF);
        out.write(len & 0xFF);
        out.write(type & 0xFF);
        out.write(flags & 0xFF);
        out.write((streamId >>> 24) & 0x7F);
        out.write((streamId >>> 16) & 0xFF);
        out.write((streamId >>> 8) & 0xFF);
        out.write(streamId & 0xFF);
        if (len > 0) {
            out.write(payload);
        }
    }

    private static void readExact(InputStream in, int n) throws IOException {
        int remaining = n;
        byte[] buf = new byte[64];
        while (remaining > 0) {
            int r = in.read(buf, 0, Math.min(buf.length, remaining));
            if (r == -1) break;
            remaining -= r;
        }
    }

    private static byte[] readToEof(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[64];
        int r;
        while ((r = in.read(buf)) != -1) {
            out.write(buf, 0, r);
        }
        return out.toByteArray();
    }
}
