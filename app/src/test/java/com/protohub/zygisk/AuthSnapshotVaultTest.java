package com.protohub.zygisk;

import com.protohub.zygisk.capture.AuthSnapshotVault;
import com.protohub.zygisk.capture.CapturePipeline;
import com.protohub.zygisk.capture.CaptureRecord;
import com.protohub.zygisk.capture.PreciseRedundancySampler;
import com.protohub.zygisk.capture.SettledEndpointRegistry;
import com.protohub.zygisk.capture.TrafficNoiseFilter;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AuthSnapshotVaultTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void filtersHeadersMergesMultiSetCookieAndThrottlesIdenticalFlushes() throws Exception {
        File capDir = tempFolder.newFolder("auth_cap");
        File snapFile = new File(capDir, AuthSnapshotVault.FILENAME);
        AtomicLong clockMs = new AtomicLong(1_000_000L);

        AuthSnapshotVault vault = new AuthSnapshotVault(
                snapFile,
                "com.example.cool",
                "16.7.5",
                2612081L,
                1797200000000L,
                60_000L,
                2_000L,
                clockMs::get
        );

        Map<String, String> reqHeaders = new LinkedHashMap<>();
        reqHeaders.put("Host", "api.cool.test");
        reqHeaders.put("Content-Length", "42");
        reqHeaders.put("Content-Type", "application/json");
        reqHeaders.put("Accept-Encoding", "gzip");
        reqHeaders.put(":method", "GET");
        reqHeaders.put("User-Agent", "CoolApp/16.7.5");
        reqHeaders.put("X-App-Token", "tok-v1");
        reqHeaders.put("X-App-Device", "dev-abc");
        reqHeaders.put("Cookie", "SESSID=old-sess; theme=dark");

        Map<String, String> respHeaders = new LinkedHashMap<>();
        respHeaders.put("Content-Type", "application/json");
        respHeaders.put(
                "Set-Cookie",
                "SESSID=fresh-sess; Expires=Thu, 14 Dec 2026 10:00:00 GMT; Path=/; HttpOnly\nuid=9001; Path=/"
        );

        vault.observe("https://api.cool.test/v6/main/indexV8?page=1", reqHeaders, respHeaders);
        assertEquals(1L, vault.getFlushCount());
        assertTrue(snapFile.isFile());

        JSONObject doc = new JSONObject(readUtf8(snapFile));
        assertEquals(AuthSnapshotVault.SCHEMA_VERSION, doc.getString("schema_version"));
        assertEquals("com.example.cool", doc.getString("package_name"));
        assertEquals("16.7.5", doc.getString("app_version_name"));
        assertEquals(2612081L, doc.getLong("app_version_code"));

        JSONObject hostObj = doc.getJSONObject("hosts").getJSONObject("api.cool.test");
        JSONObject savedHdrs = hostObj.getJSONObject("headers");
        JSONObject savedCookies = hostObj.getJSONObject("cookies");

        // Hop-by-hop headers stripped
        assertFalse(savedHdrs.has("Host"));
        assertFalse(savedHdrs.has("Content-Length"));
        assertFalse(savedHdrs.has("Content-Type"));
        assertFalse(savedHdrs.has("Accept-Encoding"));
        assertFalse(savedHdrs.has(":method"));

        // Auth headers & merged Set-Cookie preserved
        assertEquals("CoolApp/16.7.5", savedHdrs.getString("User-Agent"));
        assertEquals("tok-v1", savedHdrs.getString("X-App-Token"));
        assertEquals("dev-abc", savedHdrs.getString("X-App-Device"));
        assertEquals("fresh-sess", savedCookies.getString("SESSID"));
        assertEquals("dark", savedCookies.getString("theme"));
        assertEquals("9001", savedCookies.getString("uid"));
        assertTrue(savedHdrs.getString("Cookie").contains("SESSID=fresh-sess"));
        assertTrue(savedHdrs.getString("Cookie").contains("uid=9001"));

        // Identical observation within hostFlushIntervalMs must NOT trigger another disk write
        clockMs.addAndGet(5_000L);
        Map<String, String> sameReq = new LinkedHashMap<>();
        sameReq.put("User-Agent", "CoolApp/16.7.5");
        sameReq.put("X-App-Token", "tok-v1");
        sameReq.put("X-App-Device", "dev-abc");
        sameReq.put("Cookie", "SESSID=fresh-sess; theme=dark; uid=9001");
        vault.observe("https://api.cool.test/v6/main/indexV8?page=2", sameReq, null);
        assertEquals(1L, vault.getFlushCount());

        // Token change after debounce flushes immediately
        clockMs.addAndGet(3_000L);
        sameReq.put("X-App-Token", "tok-v2");
        vault.observe("https://api.cool.test/v6/main/indexV8?page=3", sameReq, null);
        assertEquals(2L, vault.getFlushCount());

        JSONObject doc2 = new JSONObject(readUtf8(snapFile));
        assertEquals("tok-v2", doc2.getJSONObject("hosts").getJSONObject("api.cool.test")
                .getJSONObject("headers").getString("X-App-Token"));

        // Same fingerprint after >= 60s elapsed refreshes timestamp on disk
        clockMs.addAndGet(61_000L);
        vault.observe("https://api.cool.test/v6/main/indexV8?page=4", sameReq, null);
        assertEquals(3L, vault.getFlushCount());
    }

    @Test
    public void detectsAppVersionUpgradeOnReloadAndReplacesStaleHeadersCleanly() throws Exception {
        File capDir = tempFolder.newFolder("auth_ver");
        File snapFile = new File(capDir, AuthSnapshotVault.FILENAME);
        AtomicLong clockMs = new AtomicLong(2_000_000L);

        AuthSnapshotVault v1 = new AuthSnapshotVault(
                snapFile, "com.example.cool", "16.7.5", 2612081L, 1000L, 60_000L, 0L, clockMs::get);
        Map<String, String> h1 = new LinkedHashMap<>();
        h1.put("X-App-Version", "16.7.5");
        h1.put("X-App-Code", "2612081");
        h1.put("X-Legacy-Only", "old-val");
        v1.observe("https://api.cool.test/v6/feed", h1, null);
        assertEquals(1, v1.getHostCount());

        // Simulate app upgrade to 16.8.0 (2612999)
        clockMs.addAndGet(10_000L);
        AuthSnapshotVault v2 = new AuthSnapshotVault(
                snapFile, "com.example.cool", "16.8.0", 2612999L, 2000L, 60_000L, 0L, clockMs::get);
        assertTrue(v2.isVersionChanged());

        JSONObject upgradedMeta = new JSONObject(readUtf8(snapFile));
        assertEquals("16.8.0", upgradedMeta.getString("app_version_name"));
        assertEquals(2612999L, upgradedMeta.getLong("app_version_code"));
        assertTrue(upgradedMeta.getJSONObject("hosts").getJSONObject("api.cool.test")
                .optBoolean("stale_from_prev_version", false));

        // First fresh request under new app version replaces stale headers completely
        clockMs.addAndGet(5_000L);
        Map<String, String> h2 = new LinkedHashMap<>();
        h2.put("X-App-Version", "16.8.0");
        h2.put("X-App-Code", "2612999");
        h2.put("X-App-Token", "fresh-new-ver-token");
        v2.observe("https://api.cool.test/v6/feed", h2, null);

        JSONObject refreshed = new JSONObject(readUtf8(snapFile));
        JSONObject hostObj = refreshed.getJSONObject("hosts").getJSONObject("api.cool.test");
        assertFalse(hostObj.optBoolean("stale_from_prev_version", false));
        JSONObject hdrs = hostObj.getJSONObject("headers");
        assertEquals("16.8.0", hdrs.getString("X-App-Version"));
        assertEquals("fresh-new-ver-token", hdrs.getString("X-App-Token"));
        assertFalse(hdrs.has("X-Legacy-Only"));
    }

    @Test
    public void settledEndpointSkipsCaptureWhileStillRefreshingAuthSnapshotVault() throws Exception {
        File capDir = tempFolder.newFolder("auth_settled");
        File settledFile = new File(capDir, SettledEndpointRegistry.FILENAME);
        try (FileOutputStream fos = new FileOutputStream(settledFile)) {
            fos.write("GET api.cool.test/v6/main/indexV8\n".getBytes(StandardCharsets.UTF_8));
        }

        SettledEndpointRegistry settled = new SettledEndpointRegistry(settledFile, 0L);
        AuthSnapshotVault vault = new AuthSnapshotVault(
                new File(capDir, AuthSnapshotVault.FILENAME),
                "com.example.cool", "16.7.5", 2612081L, 1000L, 60_000L, 0L, System::currentTimeMillis
        );

        List<CaptureRecord> captured = new ArrayList<>();
        CapturePipeline pipeline = new CapturePipeline(
                new TrafficNoiseFilter(),
                new PreciseRedundancySampler(),
                null,
                null,
                captured::add
        );
        pipeline.setSettledRegistry(settled);
        pipeline.setAuthVault(vault);

        // 1. Hot-path shouldSkipRequest skips settled endpoint, yet header-only observeAuthHeaders updates vault
        assertTrue(pipeline.shouldSkipRequest("GET", "https://api.cool.test/v6/main/indexV8?page=1", "", -1L));
        Map<String, String> reqHdrs = new LinkedHashMap<>();
        reqHdrs.put("X-App-Token", "settled-fresh-token");
        Map<String, String> respHdrs = new LinkedHashMap<>();
        respHdrs.put("Set-Cookie", "SESSID=settled-sess; Path=/");
        pipeline.observeAuthHeaders("https://api.cool.test/v6/main/indexV8?page=1", reqHdrs, respHdrs);

        assertEquals(0, captured.size());
        assertEquals(1, vault.getHostCount());
        JSONObject hostHdrs = vault.toSnapshotJson().getJSONObject("hosts")
                .getJSONObject("api.cool.test").getJSONObject("headers");
        assertEquals("settled-fresh-token", hostHdrs.getString("X-App-Token"));
        assertTrue(hostHdrs.getString("Cookie").contains("SESSID=settled-sess"));

        // 2. Second defense on submit(): dropped by DROP_SETTLED_ENDPOINT, yet still updates auth vault
        Map<String, String> submitReqHdrs = new LinkedHashMap<>();
        submitReqHdrs.put("X-App-Token", "submit-fresh-token");
        CaptureRecord settledRec = CaptureRecord.builder()
                .timestampMs(50_000L)
                .stack("jsse-tls")
                .method("GET")
                .url("https://api.cool.test/v6/main/indexV8?page=2")
                .requestHeaders(submitReqHdrs)
                .statusCode(200)
                .responseBody("{\"ok\":true}")
                .build();
        PreciseRedundancySampler.Decision dec = pipeline.submit(settledRec);
        assertFalse(dec.accepted);
        assertEquals(PreciseRedundancySampler.Reason.DROP_SETTLED_ENDPOINT, dec.reason);
        assertEquals(0, captured.size());
        assertEquals("submit-fresh-token", vault.toSnapshotJson().getJSONObject("hosts")
                .getJSONObject("api.cool.test").getJSONObject("headers").getString("X-App-Token"));
    }

    private static String readUtf8(File file) throws Exception {
        byte[] buf = new byte[(int) file.length()];
        try (FileInputStream fis = new FileInputStream(file)) {
            int off = 0;
            while (off < buf.length) {
                int n = fis.read(buf, off, buf.length - off);
                if (n < 0) break;
                off += n;
            }
        }
        return new String(buf, StandardCharsets.UTF_8);
    }
}
