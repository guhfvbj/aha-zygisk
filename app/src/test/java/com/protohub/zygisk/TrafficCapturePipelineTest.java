package com.protohub.zygisk;

import com.protohub.zygisk.capture.AuthSnapshotVault;
import com.protohub.zygisk.capture.CapturePipeline;
import com.protohub.zygisk.capture.CaptureRecord;
import com.protohub.zygisk.capture.CaptureSink;
import com.protohub.zygisk.capture.EndpointNormalizer;
import com.protohub.zygisk.capture.PageContextTracker;
import com.protohub.zygisk.capture.PreciseRedundancySampler;
import com.protohub.zygisk.capture.RotatingNdjsonWriter;
import com.protohub.zygisk.capture.SettledEndpointRegistry;
import com.protohub.zygisk.capture.TrafficNoiseFilter;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

public class TrafficCapturePipelineTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void noiseFilterSkipsStaticAssetsTelemetryBinaryAndOversizedPayloads() {
        TrafficNoiseFilter filter = new TrafficNoiseFilter(1024L, 2048L);

        assertTrue(filter.shouldSkipRequest("GET", "https://cdn.example.com/assets/logo.png", "", -1L));
        assertTrue(filter.shouldSkipRequest("GET", "https://cdn.example.com/video/seg01.m4s?token=1", "", -1L));
        assertTrue(filter.shouldSkipRequest("GET", "https://static.example.com/app.bundle.js", "", -1L));
        assertTrue(filter.shouldSkipRequest("POST", "https://api.example.com/v1/telemetry/report", "application/json", 120L));
        assertTrue(filter.shouldSkipRequest("POST", "https://umeng.com/v2/events", "application/json", 120L));
        assertTrue(filter.shouldSkipRequest("GET", "https://api.example.com/v1/heartbeat", "", -1L));
        assertTrue(filter.shouldSkipRequest("POST", "https://api.example.com/v1/upload", "application/octet-stream", 512L));
        assertTrue(filter.shouldSkipRequest("POST", "https://api.example.com/v1/items", "application/json", 4096L));
        assertTrue(filter.shouldSkipResponse("image/webp", 512L));
        assertTrue(filter.shouldSkipResponse("application/json", 4096L));

        // Legitimate business API requests must pass
        assertFalse(filter.shouldSkipRequest("GET", "https://api.example.com/v1/feed/list?page=1", "", -1L));
        assertFalse(filter.shouldSkipRequest("POST", "https://api.example.com/v1/order/query", "application/json", 256L));
        assertFalse(filter.shouldSkipResponse("application/json; charset=utf-8", 1024L));
        assertTrue(filter.getTotalDroppedCount() >= 8L);
    }

    @Test
    public void endpointNormalizerNormalizesDynamicSegmentsAndFingerprintsJsonShapes() {
        String norm = EndpointNormalizer.normalizePath(
                "/api/v2/users/987654321/orders/550e8400-e29b-41d4-a716-446655440000/items/a9f38b12c4d56789ef01"
        );
        assertEquals("/api/v2/users/{id}/orders/{uuid}/items/{token}", norm);

        // Long alphabetic words without digits must NOT be collapsed into {token}
        assertEquals("/api/v1/recommendations_list",
                EndpointNormalizer.normalizePath("/api/v1/recommendations_list"));

        // JSON structural fingerprint ignores scalar values and key order, detects added/changed fields
        String jsonA = "{\"code\":0,\"data\":{\"id\":101,\"title\":\"hello\",\"items\":[{\"sku\":1}]}}";
        String jsonB = "{\"data\":{\"title\":\"world\",\"id\":202,\"items\":[{\"sku\":99}]},\"code\":0}";
        String jsonC = "{\"code\":0,\"data\":{\"id\":101,\"title\":\"hello\",\"extra_flag\":true}}";

        String fpA = EndpointNormalizer.computeStructureFingerprint(jsonA, "application/json");
        String fpB = EndpointNormalizer.computeStructureFingerprint(jsonB, "application/json");
        String fpC = EndpointNormalizer.computeStructureFingerprint(jsonC, "application/json");

        assertEquals(fpA, fpB);
        assertNotEquals(fpA, fpC);
    }

    @Test
    public void preciseRedundancySamplerKeepsContrastsSuppressesDuplicatesAndReservesErrorAndVariantSlots() {
        PreciseRedundancySampler.Config cfg = new PreciseRedundancySampler.Config(
                16,
                2, // max 2 normal contrasting samples per group
                2, // 2 reserved error slots
                2, // 2 reserved new-schema variant slots
                64,
                1000L
        );
        PreciseRedundancySampler sampler = new PreciseRedundancySampler(cfg);

        // 1. Initial sample accepted
        CaptureRecord r1 = sampleFeedRecord(10_000L, "1", 200, "{\"items\":[{\"id\":1}],\"cursor\":\"c1\"}");
        PreciseRedundancySampler.Decision d1 = sampler.evaluate(r1);
        assertTrue(d1.accepted);
        assertEquals(PreciseRedundancySampler.Reason.ACCEPT_INITIAL, d1.reason);

        // 2. Cross-layer duplicate within 1000ms window dropped
        CaptureRecord r1DupLayer = sampleFeedRecord(10_200L, "1", 200, "{\"items\":[{\"id\":1}],\"cursor\":\"c1\"}");
        PreciseRedundancySampler.Decision dDupLayer = sampler.evaluate(r1DupLayer);
        assertFalse(dDupLayer.accepted);
        assertEquals(PreciseRedundancySampler.Reason.DROP_CROSS_LAYER_DUP, dDupLayer.reason);

        // 3. Same input repeated after dedup window -> suppressed as duplicate input
        CaptureRecord r1Repeat = sampleFeedRecord(15_000L, "1", 200, "{\"items\":[{\"id\":9}],\"cursor\":\"c1\"}");
        PreciseRedundancySampler.Decision dRepeat = sampler.evaluate(r1Repeat);
        assertFalse(dRepeat.accepted);
        assertEquals(PreciseRedundancySampler.Reason.DROP_DUPLICATE_INPUT, dRepeat.reason);

        // 4. Contrasting input (page=2) accepted within normal budget and carries suppressed count=1
        CaptureRecord r2 = sampleFeedRecord(20_000L, "2", 200, "{\"items\":[{\"id\":2}],\"cursor\":\"c2\"}");
        PreciseRedundancySampler.Decision d2 = sampler.evaluate(r2);
        assertTrue(d2.accepted);
        assertEquals(PreciseRedundancySampler.Reason.ACCEPT_CONTRAST, d2.reason);
        assertEquals(1, d2.suppressedBeforeEmit);

        // 5. Third contrasting normal input (page=3) exceeds normal budget (2) -> dropped
        CaptureRecord r3 = sampleFeedRecord(25_000L, "3", 200, "{\"items\":[{\"id\":3}],\"cursor\":\"c3\"}");
        PreciseRedundancySampler.Decision d3 = sampler.evaluate(r3);
        assertFalse(d3.accepted);
        assertEquals(PreciseRedundancySampler.Reason.DROP_BUDGET_FULL, d3.reason);

        // 6. Non-2xx error still accepted via reserved error slot even though normal budget is full!
        CaptureRecord rErr = sampleFeedRecord(30_000L, "4", 429, "{\"error\":\"rate_limited\",\"retry_after\":5}");
        PreciseRedundancySampler.Decision dErr = sampler.evaluate(rErr);
        assertTrue(dErr.accepted);
        assertEquals(PreciseRedundancySampler.Reason.ACCEPT_ERROR_RESERVE, dErr.reason);

        // 7. New 2xx structural variant still accepted via reserved variant slot even though normal budget is full!
        CaptureRecord rVariant = sampleFeedRecord(35_000L, "5", 200, "{\"items\":[{\"id\":5}],\"has_more\":false,\"banner\":{\"url\":\"x\"}}");
        PreciseRedundancySampler.Decision dVariant = sampler.evaluate(rVariant);
        assertTrue(dVariant.accepted);
        assertEquals(PreciseRedundancySampler.Reason.ACCEPT_VARIANT_RESERVE, dVariant.reason);

        PreciseRedundancySampler.Stats stats = sampler.snapshotStats();
        assertEquals(7L, stats.totalEvaluated);
        assertEquals(4L, stats.accepted);
        assertEquals(1L, stats.acceptedErrorReserve);
        assertEquals(1L, stats.acceptedVariantReserve);
        assertEquals(1L, stats.droppedCrossLayerDup);
        assertEquals(1L, stats.droppedDuplicateInput);
        assertEquals(1L, stats.droppedBudgetFull);
    }

    @Test
    public void rotatingNdjsonWriterRotatesShardsEnforcesQuotaAndWritesValidRawJson() throws Exception {
        File dir = tempFolder.newFolder("ndjson_out");
        // Small shard cap (450B) and small total quota (1400B) to verify deterministic rotation + eviction
        RotatingNdjsonWriter writer = new RotatingNdjsonWriter(dir, 64, 450L, 1400L, 3);
        PageContextTracker pageTracker = new PageContextTracker();
        pageTracker.recordActivityResumed("com.example.demo.FeedActivity", 1000L);

        CapturePipeline pipeline = new CapturePipeline(
                new TrafficNoiseFilter(),
                new PreciseRedundancySampler(new PreciseRedundancySampler.Config(32, 20, 4, 4, 64, 0L)),
                pageTracker,
                null,
                writer
        );

        for (int i = 1; i <= 10; i++) {
            CaptureRecord rec = CaptureRecord.builder()
                    .timestampMs(2000L + i * 100L)
                    .processName("com.example.demo")
                    .packageName("com.example.demo")
                    .stack("okhttp")
                    .method("GET")
                    .url("https://api.example.com/v1/feed?page=" + i)
                    .requestHeaders(Collections.singletonMap("Authorization", "Bearer raw-token-" + i))
                    .statusCode(200)
                    .responseContentType("application/json")
                    .responseBody("{\"page\":" + i + ",\"items\":[{\"id\":" + i + ",\"note\":\"raw-body-data-" + i + "\"}]}")
                    .durationMs(42L)
                    .build();
            pipeline.submit(rec);
        }

        pipeline.flush(2000L);
        pipeline.close();

        assertEquals(10L, writer.getWrittenRecords());
        assertTrue("expected multiple rotated shards", writer.getRotatedFiles() >= 3L);
        assertTrue("expected oldest shards to be evicted under quota", writer.getEvictedFiles() >= 1L);

        File[] shards = dir.listFiles((d, name) -> name.endsWith(".jsonl"));
        assertTrue(shards != null && shards.length > 0 && shards.length <= 3);
        Arrays.sort(shards, Comparator.comparing(File::getName));

        // Verify every written line is valid JSON with raw unredacted headers, page context, and normalized endpoint
        List<JSONObject> parsed = new ArrayList<>();
        for (File shard : shards) {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(new FileInputStream(shard), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (!line.trim().isEmpty()) {
                        parsed.add(new JSONObject(line));
                    }
                }
            }
        }
        assertFalse(parsed.isEmpty());
        JSONObject last = parsed.get(parsed.size() - 1);
        assertEquals("com.example.demo", last.getString("package_name"));
        assertEquals("GET api.example.com/v1/feed", last.getString("endpoint_key"));
        assertEquals("com.example.demo.FeedActivity", last.getString("page_activity"));
        assertTrue(last.getLong("page_offset_ms") >= 1000L);
        assertTrue(last.getJSONObject("request_headers").getString("Authorization").startsWith("Bearer raw-token-"));
    }

    @Test
    public void pipelineSupportsCustomRecordProcessorExtensionHook() {
        List<CaptureRecord> collected = new ArrayList<>();
        CaptureSink memSink = collected::add;

        CapturePipeline pipeline = new CapturePipeline(
                new TrafficNoiseFilter(),
                new PreciseRedundancySampler(),
                null,
                rec -> rec.toBuilder().requestHeaders(Collections.singletonMap("X-Processed", "yes")).build(),
                memSink
        );

        CaptureRecord input = CaptureRecord.builder()
                .timestampMs(5000L)
                .method("POST")
                .url("https://api.example.com/v1/submit")
                .requestHeaders(Collections.singletonMap("X-Raw", "1"))
                .requestBody("{\"k\":\"v\"}")
                .statusCode(200)
                .responseBody("{\"ok\":true}")
                .build();

        pipeline.submit(input);
        assertEquals(1, collected.size());
        assertEquals("yes", collected.get(0).requestHeaders.get("X-Processed"));
        assertFalse(collected.get(0).requestHeaders.containsKey("X-Raw"));
    }

    @Test
    public void pipelineCrossLayerShortWindowDeduplicatesJsseTlsAfterHigherLayerCapture() {
        List<CaptureRecord> collected = new ArrayList<>();
        CapturePipeline pipeline = new CapturePipeline(
                new TrafficNoiseFilter(),
                new PreciseRedundancySampler(),
                null,
                null,
                collected::add,
                2000L
        );

        CaptureRecord okHttpRec = CaptureRecord.builder()
                .timestampMs(50_000L)
                .stack("okhttp")
                .method("POST")
                .url("https://api.example.com/v1/order")
                .requestBody("{\"sku\":1}")
                .statusCode(200)
                .responseContentType("application/json")
                .responseBody("{\"ok\":true}")
                .build();
        assertTrue(pipeline.submit(okHttpRec).accepted);

        // Matching jsse-tls observation within 2000ms (with explicit :443 port and slightly different body slice)
        // must be suppressed cleanly.
        CaptureRecord jsseDup = CaptureRecord.builder()
                .timestampMs(50_300L)
                .stack("jsse-tls")
                .method("POST")
                .url("https://api.example.com:443/v1/order")
                .requestBody("{\"sku\":1,\"extra\":\"wire\"}")
                .statusCode(200)
                .responseContentType("application/json")
                .responseBody("{\"ok\":true}")
                .build();
        PreciseRedundancySampler.Decision dupDecision = pipeline.submit(jsseDup);
        assertFalse(dupDecision.accepted);
        assertEquals(PreciseRedundancySampler.Reason.DROP_CROSS_LAYER_DUP, dupDecision.reason);
        assertEquals(1L, pipeline.getSuppressedJsseDuplicates());

        // Distinct jsse-tls observation not captured by higher layers must pass through intact.
        CaptureRecord jsseUnique = CaptureRecord.builder()
                .timestampMs(50_400L)
                .stack("jsse-tls")
                .method("GET")
                .url("https://api.example.com/v1/unhooked-client")
                .statusCode(200)
                .responseContentType("application/json")
                .responseBody("{\"source\":\"httpurlconnection\"}")
                .build();
        assertTrue(pipeline.submit(jsseUnique).accepted);

        assertEquals(2, collected.size());
        assertEquals("okhttp", collected.get(0).stack);
        assertEquals("jsse-tls", collected.get(1).stack);
    }

    @Test
    public void authOnlyModeDropsAllNdjsonWritesWhileKeepingAuthSnapshotVaultFresh() throws Exception {
        File capDir = tempFolder.newFolder("pipe_auth_only");
        File settledFile = new File(capDir, SettledEndpointRegistry.FILENAME);
        try (FileOutputStream fos = new FileOutputStream(settledFile)) {
            fos.write("# mode=auth_only\n".getBytes(StandardCharsets.UTF_8));
        }
        SettledEndpointRegistry settled = new SettledEndpointRegistry(settledFile, 0L);
        AuthSnapshotVault vault = new AuthSnapshotVault(
                new File(capDir, AuthSnapshotVault.FILENAME),
                "com.example.daily", "2.0.0", 200L, 1000L, 60_000L, 0L, System::currentTimeMillis
        );

        List<CaptureRecord> written = new ArrayList<>();
        CapturePipeline pipeline = new CapturePipeline(
                new TrafficNoiseFilter(), new PreciseRedundancySampler(), null, null, written::add);
        pipeline.setSettledRegistry(settled);
        pipeline.setAuthVault(vault);

        assertTrue(pipeline.isAuthOnlyMode());
        assertEquals("auth_only", pipeline.getCaptureModeName());
        assertTrue(pipeline.shouldSkipRequest("GET", "https://api.daily.test/v1/feed"));

        CaptureRecord rec = CaptureRecord.builder()
                .timestampMs(60_000L)
                .stack("okhttp")
                .method("GET")
                .url("https://api.daily.test/v1/feed")
                .requestHeaders(Collections.singletonMap("Authorization", "Bearer daily-fresh"))
                .statusCode(200)
                .responseBody("{\"items\":[]}")
                .build();
        PreciseRedundancySampler.Decision d = pipeline.submit(rec);
        assertFalse(d.accepted);
        assertEquals(PreciseRedundancySampler.Reason.DROP_SETTLED_ENDPOINT, d.reason);
        assertEquals(0, written.size());
        assertEquals("Bearer daily-fresh", vault.toSnapshotJson().getJSONObject("hosts")
                .getJSONObject("api.daily.test").getJSONObject("headers").getString("Authorization"));
    }

    private static CaptureRecord sampleFeedRecord(long ts, String page, int status, String respBody) {
        return CaptureRecord.builder()
                .timestampMs(ts)
                .processName("com.example.demo")
                .packageName("com.example.demo")
                .stack("okhttp")
                .method("GET")
                .url("https://api.example.com/v1/feed?page=" + page)
                .host("api.example.com")
                .path("/v1/feed")
                .queryParams(Collections.singletonMap("page", Collections.singletonList(page)))
                .statusCode(status)
                .responseContentType("application/json")
                .responseBody(respBody)
                .build();
    }
}
