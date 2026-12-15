package com.aha.zygisk;

import com.aha.zygisk.capture.AuthSnapshotVault;
import com.aha.zygisk.capture.CapturePipeline;
import com.aha.zygisk.capture.CaptureRecord;
import com.aha.zygisk.capture.PreciseRedundancySampler;
import com.aha.zygisk.capture.SettledEndpointRegistry;
import com.aha.zygisk.capture.TrafficNoiseFilter;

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

    @Test
    public void capturesWhitelistedAuthQueryParamsFiltersEphemeralAndHandlesReloadAndUpgrade() throws Exception {
        File capDir = tempFolder.newFolder("auth_query");
        File snapFile = new File(capDir, AuthSnapshotVault.FILENAME);
        AtomicLong clockMs = new AtomicLong(3_000_000L);

        AuthSnapshotVault vault = new AuthSnapshotVault(
                snapFile,
                "tv.danmaku.bili",
                "9.22.0",
                9220000L,
                1797200000000L,
                60_000L,
                2_000L,
                clockMs::get
        );

        Map<String, String> reqHeaders = new LinkedHashMap<>();
        reqHeaders.put("User-Agent", "Mozilla/5.0 BiliDroid/9.22.0");

        String url1 = "https://app.bilibili.com/x/v2/feed/index?access_key=ak_live_111&appkey=1d8b6e7d45233436&mid=42001&sign=ephemeral_sig&ts=1797200001&nonce=abc&page=1";
        vault.observe(url1, reqHeaders, null);
        assertEquals(1L, vault.getFlushCount());

        JSONObject doc1 = new JSONObject(readUtf8(snapFile));
        JSONObject hostObj = doc1.getJSONObject("hosts").getJSONObject("app.bilibili.com");
        JSONObject qps = hostObj.getJSONObject("query_params");
        assertEquals("ak_live_111", qps.getString("access_key"));
        assertEquals("1d8b6e7d45233436", qps.getString("appkey"));
        assertEquals("42001", qps.getString("mid"));
        assertFalse(qps.has("sign"));
        assertFalse(qps.has("ts"));
        assertFalse(qps.has("nonce"));
        assertFalse(qps.has("page"));

        // Identical auth query params within flush interval must not trigger another write
        clockMs.addAndGet(5_000L);
        String urlSame = "https://app.bilibili.com/x/v2/feed/index?access_key=ak_live_111&appkey=1d8b6e7d45233436&mid=42001&sign=new_sig&ts=1797200006&page=2";
        vault.observe(urlSame, reqHeaders, null);
        assertEquals(1L, vault.getFlushCount());

        // Rotating access_key changes fingerprint and flushes immediately (even with null headers)
        clockMs.addAndGet(3_000L);
        String urlRotated = "https://app.bilibili.com/x/v2/feed/index?ACCESS_KEY=ak_live_222&sign=sig3";
        vault.observe(urlRotated, null, null);
        assertEquals(2L, vault.getFlushCount());

        JSONObject doc2 = new JSONObject(readUtf8(snapFile));
        JSONObject qps2 = doc2.getJSONObject("hosts").getJSONObject("app.bilibili.com").getJSONObject("query_params");
        assertEquals("ak_live_222", qps2.getString("ACCESS_KEY"));
        assertFalse(qps2.has("access_key"));
        assertEquals("1d8b6e7d45233436", qps2.getString("appkey"));

        // Long query param value is capped at MAX_HEADER_VALUE_LEN
        StringBuilder longVal = new StringBuilder(AuthSnapshotVault.MAX_HEADER_VALUE_LEN + 64);
        for (int i = 0; i < AuthSnapshotVault.MAX_HEADER_VALUE_LEN + 64; i++) {
            longVal.append('a');
        }
        clockMs.addAndGet(3_000L);
        vault.observe("https://api.bilibili.com/x/web-interface/nav?token=" + longVal, null, null);
        JSONObject apiQps = vault.toSnapshotJson().getJSONObject("hosts")
                .getJSONObject("api.bilibili.com").getJSONObject("query_params");
        assertEquals(AuthSnapshotVault.MAX_HEADER_VALUE_LEN, apiQps.getString("token").length());

        // Reloading under same version preserves query_params
        AuthSnapshotVault reloaded = new AuthSnapshotVault(
                snapFile, "tv.danmaku.bili", "9.22.0", 9220000L, 1797200000000L, 60_000L, 0L, clockMs::get);
        assertFalse(reloaded.isVersionChanged());
        assertEquals("ak_live_222", reloaded.toSnapshotJson().getJSONObject("hosts")
                .getJSONObject("app.bilibili.com").getJSONObject("query_params").getString("ACCESS_KEY"));

        // App upgrade clears stale query_params on first fresh request
        clockMs.addAndGet(5_000L);
        AuthSnapshotVault upgraded = new AuthSnapshotVault(
                snapFile, "tv.danmaku.bili", "9.23.0", 9230000L, 1797300000000L, 60_000L, 0L, clockMs::get);
        assertTrue(upgraded.isVersionChanged());
        upgraded.observe("https://app.bilibili.com/x/v2/feed/index?access_key=ak_v923", reqHeaders, null);
        JSONObject upgradedQps = upgraded.toSnapshotJson().getJSONObject("hosts")
                .getJSONObject("app.bilibili.com").getJSONObject("query_params");
        assertEquals("ak_v923", upgradedQps.getString("access_key"));
        assertFalse(upgradedQps.has("appkey"));

        // Legacy snapshot JSON without query_params loads cleanly
        File legacySnap = new File(tempFolder.newFolder("legacy_snap"), AuthSnapshotVault.FILENAME);
        String legacyJson = "{\n"
                + "  \"schema_version\": \"aha.auth_snapshot.v1\",\n"
                + "  \"package_name\": \"tv.danmaku.bili\",\n"
                + "  \"app_version_name\": \"9.20.0\",\n"
                + "  \"app_version_code\": 9200000,\n"
                + "  \"apk_mtime_ms\": 1000,\n"
                + "  \"updated_at_ms\": 2000,\n"
                + "  \"hosts\": {\n"
                + "    \"api.bilibili.com\": {\n"
                + "      \"updated_at_ms\": 2000,\n"
                + "      \"headers\": {\"User-Agent\": \"BiliDroid/9.20.0\"},\n"
                + "      \"cookies\": {\"SESSDATA\": \"legacy-sess\"}\n"
                + "    }\n"
                + "  }\n"
                + "}\n";
        try (FileOutputStream fos = new FileOutputStream(legacySnap)) {
            fos.write(legacyJson.getBytes(StandardCharsets.UTF_8));
        }
        AuthSnapshotVault fromLegacy = new AuthSnapshotVault(
                legacySnap, "tv.danmaku.bili", "9.20.0", 9200000L, 1000L, 60_000L, 0L, clockMs::get);
        assertEquals(1, fromLegacy.getHostCount());
        JSONObject legacyHost = fromLegacy.toSnapshotJson().getJSONObject("hosts").getJSONObject("api.bilibili.com");
        assertEquals("BiliDroid/9.20.0", legacyHost.getJSONObject("headers").getString("User-Agent"));
        assertEquals(0, legacyHost.getJSONObject("query_params").length());
    }

    @Test
    public void capturesWeChatMpAuthQueryParamsAndWeChatHeaders() throws Exception {
        File capDir = tempFolder.newFolder("auth_wechat_mp");
        File snapFile = new File(capDir, AuthSnapshotVault.FILENAME);
        AtomicLong clockMs = new AtomicLong(4_000_000L);

        AuthSnapshotVault vault = new AuthSnapshotVault(
                snapFile,
                "com.tencent.mm",
                "8.0.79",
                3200L,
                1797200000000L,
                60_000L,
                0L,
                clockMs::get
        );

        Map<String, String> reqHeaders = new LinkedHashMap<>();
        reqHeaders.put("User-Agent", "MicroMessenger/8.0.79");
        reqHeaders.put("Cookie", "wap_sid2=sid_mp_live; wxuin=123456");
        reqHeaders.put("X-WECHAT-UIN", "MTIzNDU2");
        reqHeaders.put("X-WECHAT-KEY", "wk_live_001");
        reqHeaders.put("X-WECHAT-ACCTMODE", "1");
        reqHeaders.put("exportkey", "ek_header_002");

        String url = "https://mp.weixin.qq.com/mp/getappmsgext?__biz=MzA1&mid=999"
                + "&appmsg_token=1300_abc_token"
                + "&pass_ticket=pt_live_77"
                + "&exportkey=ek_query_88"
                + "&wxtoken=777"
                + "&uin=u_99"
                + "&key=k_100"
                + "&f=json";
        vault.observe(url, reqHeaders, null);

        assertTrue(snapFile.isFile());
        JSONObject doc = new JSONObject(readUtf8(snapFile));
        JSONObject mpHost = doc.getJSONObject("hosts").getJSONObject("mp.weixin.qq.com");

        JSONObject qps = mpHost.getJSONObject("query_params");
        assertEquals("1300_abc_token", qps.getString("appmsg_token"));
        assertEquals("pt_live_77", qps.getString("pass_ticket"));
        assertEquals("ek_query_88", qps.getString("exportkey"));
        assertEquals("777", qps.getString("wxtoken"));
        assertEquals("u_99", qps.getString("uin"));
        assertEquals("k_100", qps.getString("key"));
        assertFalse(qps.has("__biz"));
        assertFalse(qps.has("f"));

        JSONObject hdrs = mpHost.getJSONObject("headers");
        assertEquals("MTIzNDU2", hdrs.getString("X-WECHAT-UIN"));
        assertEquals("wk_live_001", hdrs.getString("X-WECHAT-KEY"));
        assertEquals("1", hdrs.getString("X-WECHAT-ACCTMODE"));
        assertEquals("ek_header_002", hdrs.getString("exportkey"));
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
