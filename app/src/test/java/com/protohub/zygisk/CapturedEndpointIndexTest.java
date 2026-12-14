package com.protohub.zygisk;

import com.protohub.zygisk.capture.AuthSnapshotVault;
import com.protohub.zygisk.capture.CapturePipeline;
import com.protohub.zygisk.capture.CaptureRecord;
import com.protohub.zygisk.capture.CaptureRecordProcessor;
import com.protohub.zygisk.capture.CaptureSink;
import com.protohub.zygisk.capture.CapturedEndpointIndex;
import com.protohub.zygisk.capture.PreciseRedundancySampler;
import com.protohub.zygisk.capture.SettledEndpointRegistry;
import com.protohub.zygisk.capture.TrafficNoiseFilter;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class CapturedEndpointIndexTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static final class RecordingShardSink implements CaptureSink {
        final File shardFile;
        final List<CaptureRecord> records = new ArrayList<>();

        RecordingShardSink(File capDir) {
            this.shardFile = new File(capDir, "capture-1797250000000-0001.jsonl");
        }

        @Override
        public boolean offer(CaptureRecord record) {
            records.add(record);
            try (FileOutputStream fos = new FileOutputStream(shardFile, true)) {
                fos.write((record.toJsonLine() + "\n").getBytes(StandardCharsets.UTF_8));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            return true;
        }

        @Override
        public void flush(long timeoutMs) {
        }

        @Override
        public void close() {
        }
    }

    @Test
    public void completenessClassifierDistinguishesIncompletePartialAndComplete() {
        // Non-2xx / error / empty non-204 -> INCOMPLETE
        assertEquals(
                CapturedEndpointIndex.CompletenessLevel.INCOMPLETE,
                CapturedEndpointIndex.evaluateCompleteness(CaptureRecord.builder()
                        .method("GET").url("https://api.example.com/v1/feed").statusCode(500)
                        .responseBody("{\"err\":\"boom\"}").build()).level
        );
        assertEquals(
                CapturedEndpointIndex.CompletenessLevel.INCOMPLETE,
                CapturedEndpointIndex.evaluateCompleteness(CaptureRecord.builder()
                        .method("GET").url("https://api.example.com/v1/feed").statusCode(200)
                        .error("timeout").responseBody("{\"ok\":true}").build()).level
        );
        assertEquals(
                CapturedEndpointIndex.CompletenessLevel.INCOMPLETE,
                CapturedEndpointIndex.evaluateCompleteness(CaptureRecord.builder()
                        .method("GET").url("https://api.example.com/v1/feed").statusCode(200)
                        .responseBody("").build()).level
        );

        // Hollow 2xx: empty list, data=null, business error envelope -> PARTIAL (never COMPLETE)
        CapturedEndpointIndex.CompletenessResult emptyList = CapturedEndpointIndex.evaluateCompleteness(
                CaptureRecord.builder().method("GET").url("https://api.example.com/v1/feed")
                        .statusCode(200).responseBody("{\"data\":[]}").build());
        assertEquals(CapturedEndpointIndex.CompletenessLevel.PARTIAL, emptyList.level);

        CapturedEndpointIndex.CompletenessResult nullData = CapturedEndpointIndex.evaluateCompleteness(
                CaptureRecord.builder().method("GET").url("https://api.example.com/v1/feed")
                        .statusCode(200).responseBody("{\"code\":0,\"data\":null}").build());
        assertEquals(CapturedEndpointIndex.CompletenessLevel.PARTIAL, nullData.level);

        CapturedEndpointIndex.CompletenessResult bizErr = CapturedEndpointIndex.evaluateCompleteness(
                CaptureRecord.builder().method("GET").url("https://api.example.com/v1/feed")
                        .statusCode(200).responseBody("{\"status\":1004,\"message\":\"请求未验证\"}").build());
        assertEquals(CapturedEndpointIndex.CompletenessLevel.PARTIAL, bizErr.level);
        assertTrue(bizErr.richnessScore <= 150);

        // Substantive 2xx: populated array, rich object, 204, or truncated 64 KiB JSON -> COMPLETE
        CapturedEndpointIndex.CompletenessResult richList = CapturedEndpointIndex.evaluateCompleteness(
                CaptureRecord.builder().method("GET").url("https://api.example.com/v1/feed?page=1")
                        .statusCode(200).responseBody("{\"data\":[{\"id\":1,\"title\":\"ok\"}]}").build());
        assertEquals(CapturedEndpointIndex.CompletenessLevel.COMPLETE, richList.level);
        assertTrue(richList.richnessScore >= 500);
        assertTrue(richList.paramKeys.contains("page"));

        assertTrue(CapturedEndpointIndex.isCompleteRecord(CaptureRecord.builder()
                .method("DELETE").url("https://api.example.com/v1/item/42")
                .statusCode(204).responseBody("").build()));

        assertTrue(CapturedEndpointIndex.isCompleteRecord(CaptureRecord.builder()
                .method("GET").url("https://api.example.com/v1/feed")
                .statusCode(200).responseBody("{\"data\":[{\"id\":1,\"title\":\"cut")
                .responseBodyTruncated(true).build()));
    }

    @Test
    public void monotonicAutoSeedFromShardsAndAutoClearWhenShardsDeleted() throws Exception {
        File capDir = tempFolder.newFolder("cap_idx_seed");
        File shard = new File(capDir, "capture-1797250000000-0001.jsonl");
        try (FileOutputStream fos = new FileOutputStream(shard)) {
            // Line 1: hollow empty list (PARTIAL)
            fos.write((CaptureRecord.builder()
                    .method("GET")
                    .url("https://api.example.com/v1/items/12345?page=1")
                    .endpointKey("GET api.example.com/v1/items/{id}")
                    .statusCode(200)
                    .responseBody("{\"data\":[]}")
                    .timestampMs(1797250001000L)
                    .build().toJsonLine() + "\n").getBytes(StandardCharsets.UTF_8));
            // Line 2: populated response with extra param -> monotonically upgrades seed to COMPLETE
            fos.write((CaptureRecord.builder()
                    .method("GET")
                    .url("https://api.example.com/v1/items/12345?page=2&lastItem=99")
                    .endpointKey("GET api.example.com/v1/items/{id}")
                    .statusCode(200)
                    .responseBody("{\"data\":[{\"id\":10,\"title\":\"ok\"}]}")
                    .schemaFingerprint("fp_item_2")
                    .timestampMs(1797250002000L)
                    .build().toJsonLine() + "\n").getBytes(StandardCharsets.UTF_8));
            // Line 3: hollow only endpoint -> seeded as PARTIAL (NOT complete)
            fos.write((CaptureRecord.builder()
                    .method("POST")
                    .url("https://api.example.com/v1/search")
                    .endpointKey("POST api.example.com/v1/search")
                    .statusCode(200)
                    .responseBody("{\"data\":[]}")
                    .timestampMs(1797250003000L)
                    .build().toJsonLine() + "\n").getBytes(StandardCharsets.UTF_8));
        }

        CapturedEndpointIndex seeded = new CapturedEndpointIndex(capDir, 2612081L);
        assertEquals(1, seeded.getCompleteCount());
        assertEquals(1, seeded.getPartialCount());
        assertTrue(seeded.isComplete("GET", "https://api.example.com/v1/items/77777"));
        assertFalse(seeded.isComplete("POST", "https://api.example.com/v1/search"));
        assertFalse(seeded.shouldSkipBeforeBody("POST", "https://api.example.com/v1/search", true));

        CapturedEndpointIndex.Entry itemEntry = seeded.getEntry("GET api.example.com/v1/items/{id}");
        assertNotNull(itemEntry);
        assertTrue(itemEntry.seenParamKeys.contains("page"));
        assertTrue(itemEntry.seenParamKeys.contains("lastItem"));

        // Deleting all shards auto-clears stale index on cold start
        assertTrue(shard.delete());
        CapturedEndpointIndex afterClear = new CapturedEndpointIndex(capDir, 2612081L);
        assertEquals(0, afterClear.getCompleteCount());
        assertEquals(0, afterClear.getPartialCount());
        assertFalse(new File(capDir, CapturedEndpointIndex.FILENAME).exists());
    }

    @Test
    public void monotonicUpgradeNoDowngradeNewParamsRestartAndTargetedControl() throws Exception {
        File capDir = tempFolder.newFolder("cap_idx_monotonic");
        RecordingShardSink sink1 = new RecordingShardSink(capDir);
        AtomicLong fakeNow = new AtomicLong(1797250000000L);
        CapturedEndpointIndex idx1 = new CapturedEndpointIndex(capDir, 100L, 0L, fakeNow::get);
        AuthSnapshotVault vault1 = new AuthSnapshotVault(capDir, "com.example.app", "1.0", 100L, 1797200000000L);

        CapturePipeline pipe1 = new CapturePipeline(
                new TrafficNoiseFilter(),
                new PreciseRedundancySampler(),
                null,
                CaptureRecordProcessor.PASSTHROUGH,
                sink1
        );
        pipe1.setCapturedIndex(idx1);
        pipe1.setAuthVault(vault1);

        String baseUrl = "https://api.example.com/v6/main/indexV8?page=1";
        String epKey = "GET api.example.com/v6/main/indexV8";

        // 1. First visit returns empty list {"data":[]} -> captured as PARTIAL (NOT pre-body skipped)
        assertFalse(pipe1.shouldSkipRequest("GET", baseUrl));
        PreciseRedundancySampler.Decision d1 = pipe1.submit(CaptureRecord.builder()
                .method("GET").url(baseUrl).statusCode(200)
                .responseContentType("application/json").responseBody("{\"data\":[]}")
                .timestampMs(fakeNow.incrementAndGet()).build());
        assertTrue(d1.accepted);
        assertEquals(1, sink1.records.size());
        assertEquals(0, idx1.getCompleteCount());
        assertEquals(1, idx1.getPartialCount());
        assertFalse(pipe1.shouldSkipRequest("GET", baseUrl));

        // 2. Second visit also returns empty list {"data":[]} -> dropped (no duplicate hollow spam)
        PreciseRedundancySampler.Decision d2 = pipe1.submit(CaptureRecord.builder()
                .method("GET").url(baseUrl).statusCode(200)
                .responseContentType("application/json").responseBody("{\"data\":[]}")
                .timestampMs(fakeNow.incrementAndGet()).build());
        assertFalse(d2.accepted);
        assertEquals(PreciseRedundancySampler.Reason.DROP_ALREADY_CAPTURED, d2.reason);
        assertEquals(1, sink1.records.size());

        // 3. Third visit returns populated list -> UPGRADED & CAPTURED, promoted to COMPLETE!
        PreciseRedundancySampler.Decision d3 = pipe1.submit(CaptureRecord.builder()
                .method("GET").url(baseUrl).statusCode(200)
                .responseContentType("application/json")
                .responseBody("{\"data\":[{\"id\":1,\"title\":\"full\"}]}")
                .timestampMs(fakeNow.incrementAndGet()).build());
        assertTrue(d3.accepted);
        assertEquals(PreciseRedundancySampler.Reason.ACCEPT_COMPLETENESS_UPGRADE, d3.reason);
        assertEquals(2, sink1.records.size());
        assertEquals(1, idx1.getCompleteCount());
        assertEquals(0, idx1.getPartialCount());
        int completeScore = idx1.getEntry(epKey).richnessScore;
        assertTrue(completeScore >= 500);

        // 4. Fourth visit returns empty list or HTTP 500 -> NEVER downgraded, NOT captured!
        PreciseRedundancySampler.Decision d4a = pipe1.submit(CaptureRecord.builder()
                .method("GET").url(baseUrl).statusCode(200)
                .responseContentType("application/json").responseBody("{\"data\":[]}")
                .timestampMs(fakeNow.incrementAndGet()).build());
        assertFalse(d4a.accepted);
        assertEquals(PreciseRedundancySampler.Reason.DROP_ALREADY_CAPTURED, d4a.reason);

        PreciseRedundancySampler.Decision d4b = pipe1.submit(CaptureRecord.builder()
                .method("GET").url(baseUrl).statusCode(500)
                .responseContentType("application/json").responseBody("{\"error\":\"fail\"}")
                .timestampMs(fakeNow.incrementAndGet()).build());
        assertFalse(d4b.accepted);
        assertEquals(PreciseRedundancySampler.Reason.DROP_ALREADY_CAPTURED, d4b.reason);
        assertEquals(CapturedEndpointIndex.CompletenessLevel.COMPLETE, idx1.getEntry(epKey).level);
        assertEquals(completeScore, idx1.getEntry(epKey).richnessScore);
        assertEquals(2, sink1.records.size());

        // 5. Fifth visit with same param key -> short-circuits BEFORE body reading!
        assertTrue(pipe1.shouldSkipRequest("GET", "https://api.example.com/v6/main/indexV8?page=2"));

        // 6. Sixth visit with brand-new query param (?page=2&lastItem=99) -> allowed & upgraded!
        String richerUrl = "https://api.example.com/v6/main/indexV8?page=2&lastItem=99";
        assertFalse(pipe1.shouldSkipRequest("GET", richerUrl));
        PreciseRedundancySampler.Decision d6 = pipe1.submit(CaptureRecord.builder()
                .method("GET").url(richerUrl).statusCode(200)
                .responseContentType("application/json")
                .responseBody("{\"data\":[{\"id\":2,\"title\":\"page2\"}]}")
                .timestampMs(fakeNow.incrementAndGet()).build());
        assertTrue(d6.accepted);
        assertEquals(PreciseRedundancySampler.Reason.ACCEPT_COMPLETENESS_UPGRADE, d6.reason);
        assertEquals(3, sink1.records.size());
        assertTrue(idx1.getEntry(epKey).seenParamKeys.contains("lastItem"));

        // Seventh visit with already-seen param keys (?page=3&lastItem=50) -> pre-body short-circuit!
        assertTrue(pipe1.shouldSkipRequest("GET", "https://api.example.com/v6/main/indexV8?page=3&lastItem=50"));

        // Also capture a second distinct endpoint so we can verify targeted resetEndpoint()
        String otherUrl = "https://api.example.com/v6/topic/detail?tag=oneplus";
        String otherKey = "GET api.example.com/v6/topic/detail";
        assertFalse(pipe1.shouldSkipRequest("GET", otherUrl));
        pipe1.submit(CaptureRecord.builder()
                .method("GET").url(otherUrl).statusCode(200)
                .responseContentType("application/json")
                .responseBody("{\"data\":{\"id\":7,\"name\":\"oneplus\",\"count\":100}}")
                .timestampMs(fakeNow.incrementAndGet()).build());
        assertEquals(2, idx1.getCompleteCount());
        pipe1.flush(1000L);

        // 7. Simulated process restart: brand-new CapturePipeline + reloaded index v2
        CapturedEndpointIndex idx2 = new CapturedEndpointIndex(capDir, 100L);
        AuthSnapshotVault vault2 = new AuthSnapshotVault(capDir, "com.example.app", "1.0", 100L, 1797200000000L);
        CapturePipeline pipe2 = new CapturePipeline(
                new TrafficNoiseFilter(),
                new PreciseRedundancySampler(),
                null,
                CaptureRecordProcessor.PASSTHROUGH,
                sink1
        );
        pipe2.setCapturedIndex(idx2);
        pipe2.setAuthVault(vault2);

        assertEquals(2, idx2.getCompleteCount());
        assertTrue(pipe2.shouldSkipRequest("GET", "https://api.example.com/v6/main/indexV8?page=9&lastItem=10"));
        // Still keeps auth headers fresh on skipped requests
        pipe2.observeAuthHeaders(
                baseUrl,
                Collections.singletonMap("X-App-Token", "tok-after-restart"),
                Collections.singletonMap("Set-Cookie", "SESSID=fresh-cookie; Path=/")
        );
        vault2.flushNow();
        JSONObject snapHost = vault2.toSnapshotJson().getJSONObject("hosts").getJSONObject("api.example.com");
        assertEquals("tok-after-restart", snapHost.getJSONObject("headers").getString("X-App-Token"));
        assertEquals("fresh-cookie", snapHost.getJSONObject("cookies").getString("SESSID"));

        // 8. Targeted resetEndpoint unlocks ONLY epKey while keeping otherKey locked; lockEndpoint locks manually
        assertTrue(idx2.resetEndpoint(epKey));
        assertFalse(pipe2.shouldSkipRequest("GET", baseUrl));
        assertTrue(pipe2.shouldSkipRequest("GET", otherUrl));

        assertTrue(idx2.lockEndpoint(epKey));
        assertTrue(pipe2.shouldSkipRequest("GET", "https://api.example.com/v6/main/indexV8?brandNewParam=1"));
    }

    @Test
    public void settledEndpointAlwaysTakesPrecedenceEvenOverNewParams() throws Exception {
        File capDir = tempFolder.newFolder("cap_idx_settled_prec");
        File settledFile = new File(capDir, SettledEndpointRegistry.FILENAME);
        try (FileOutputStream fos = new FileOutputStream(settledFile)) {
            fos.write("GET api.example.com/v6/main/indexV8\n".getBytes(StandardCharsets.UTF_8));
        }

        SettledEndpointRegistry settled = new SettledEndpointRegistry(settledFile);
        CapturedEndpointIndex idx = new CapturedEndpointIndex(capDir, 100L, 0L, System::currentTimeMillis);
        CapturePipeline pipe = new CapturePipeline(
                new TrafficNoiseFilter(),
                new PreciseRedundancySampler(),
                null,
                CaptureRecordProcessor.PASSTHROUGH,
                null
        );
        pipe.setSettledRegistry(settled);
        pipe.setCapturedIndex(idx);

        String urlWithNewParams = "https://api.example.com/v6/main/indexV8?brandNew=123";
        assertTrue(pipe.shouldSkipRequest("GET", urlWithNewParams));

        PreciseRedundancySampler.Decision dec = pipe.submit(CaptureRecord.builder()
                .method("GET").url(urlWithNewParams).statusCode(200)
                .responseBody("{\"data\":[{\"id\":1}]}").build());
        assertFalse(dec.accepted);
        assertEquals(PreciseRedundancySampler.Reason.DROP_SETTLED_ENDPOINT, dec.reason);
    }
}
