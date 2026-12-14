package com.protohub.zygisk;

import com.protohub.zygisk.capture.AuthSnapshotVault;
import com.protohub.zygisk.capture.CapturePipeline;
import com.protohub.zygisk.capture.CaptureRecord;
import com.protohub.zygisk.capture.CaptureRecordProcessor;
import com.protohub.zygisk.capture.CaptureSink;
import com.protohub.zygisk.capture.CapturedEndpointIndex;
import com.protohub.zygisk.capture.PreciseRedundancySampler;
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
    public void completenessCriteriaDistinguishErrorsEmptyAndCompleteResponses() {
        CaptureRecord err500 = CaptureRecord.builder()
                .method("GET")
                .url("https://api.example.com/v1/feed")
                .statusCode(500)
                .responseBody("{\"err\":\"boom\"}")
                .build();
        assertFalse(CapturedEndpointIndex.isCompleteRecord(err500));

        CaptureRecord err401 = CaptureRecord.builder()
                .method("GET")
                .url("https://api.example.com/v1/feed")
                .statusCode(401)
                .responseBody("{\"err\":\"unauth\"}")
                .build();
        assertFalse(CapturedEndpointIndex.isCompleteRecord(err401));

        CaptureRecord transportErr = CaptureRecord.builder()
                .method("GET")
                .url("https://api.example.com/v1/feed")
                .statusCode(200)
                .error("timeout")
                .responseBody("{\"ok\":true}")
                .build();
        assertFalse(CapturedEndpointIndex.isCompleteRecord(transportErr));

        CaptureRecord empty200 = CaptureRecord.builder()
                .method("GET")
                .url("https://api.example.com/v1/feed")
                .statusCode(200)
                .responseBody("")
                .build();
        assertFalse(CapturedEndpointIndex.isCompleteRecord(empty200));

        CaptureRecord noContent204 = CaptureRecord.builder()
                .method("DELETE")
                .url("https://api.example.com/v1/item/42")
                .statusCode(204)
                .responseBody("")
                .build();
        assertTrue(CapturedEndpointIndex.isCompleteRecord(noContent204));

        CaptureRecord truncated200 = CaptureRecord.builder()
                .method("GET")
                .url("https://api.example.com/v1/feed")
                .statusCode(200)
                .responseBody("{\"data\":[1,2,3]}")
                .responseBodyTruncated(true)
                .build();
        assertTrue(CapturedEndpointIndex.isCompleteRecord(truncated200));
    }

    @Test
    public void persistsAcrossRestartsAutoClearsWhenShardsGoneAndAutoSeedsFromExistingShards() throws Exception {
        File capDir = tempFolder.newFolder("cap_idx_lifecycle");
        File shard = new File(capDir, "capture-1797250000000-0001.jsonl");
        try (FileOutputStream fos = new FileOutputStream(shard)) {
            fos.write((CaptureRecord.builder()
                    .method("GET")
                    .url("https://api.example.com/v1/items/12345")
                    .endpointKey("GET api.example.com/v1/items/{id}")
                    .statusCode(200)
                    .responseBody("{\"id\":12345}")
                    .schemaFingerprint("fp_item_1")
                    .timestampMs(1797250001000L)
                    .build().toJsonLine() + "\n").getBytes(StandardCharsets.UTF_8));
            // 500 error should NOT be auto-seeded as complete
            fos.write((CaptureRecord.builder()
                    .method("POST")
                    .url("https://api.example.com/v1/order")
                    .endpointKey("POST api.example.com/v1/order")
                    .statusCode(500)
                    .responseBody("{\"err\":\"fail\"}")
                    .timestampMs(1797250002000L)
                    .build().toJsonLine() + "\n").getBytes(StandardCharsets.UTF_8));
        }

        // 1. Index file missing but shard exists -> auto-seeds complete 2xx only and writes index
        CapturedEndpointIndex seeded = new CapturedEndpointIndex(capDir, 2612081L);
        assertEquals(1, seeded.getCompleteCount());
        assertTrue(seeded.isComplete("GET", "https://api.example.com/v1/items/99999"));
        assertFalse(seeded.isComplete("POST", "https://api.example.com/v1/order"));
        assertTrue(new File(capDir, CapturedEndpointIndex.FILENAME).isFile());

        // 2. Mark a second endpoint complete & verify fresh instance reloads both across restart
        AtomicLong fakeNow = new AtomicLong(1797250010000L);
        CapturedEndpointIndex writerIdx = new CapturedEndpointIndex(capDir, 2612081L, 2000L, fakeNow::get);
        assertTrue(writerIdx.markComplete("POST api.example.com/v1/order", "fp_ord_1", fakeNow.get()));
        writerIdx.flushNow();

        CapturedEndpointIndex reloaded = new CapturedEndpointIndex(capDir, 2612081L);
        assertEquals(2, reloaded.getCompleteCount());
        assertTrue(reloaded.isComplete("GET", "https://api.example.com/v1/items/77777"));
        assertTrue(reloaded.isComplete("POST", "https://api.example.com/v1/order"));

        // 3. Delete all capture-*.jsonl shards -> next cold start auto-clears stale index
        assertTrue(shard.delete());
        CapturedEndpointIndex afterClear = new CapturedEndpointIndex(capDir, 2612081L);
        assertEquals(0, afterClear.getCompleteCount());
        assertFalse(afterClear.isComplete("GET", "https://api.example.com/v1/items/77777"));
        assertFalse(new File(capDir, CapturedEndpointIndex.FILENAME).exists());
    }

    @Test
    public void pipelineSkipsAfterFirstCompleteCopyAcrossRestartWhileKeepingAuthVaultFresh() throws Exception {
        File capDir = tempFolder.newFolder("cap_idx_pipeline");
        RecordingShardSink sink1 = new RecordingShardSink(capDir);
        CapturedEndpointIndex idx1 = new CapturedEndpointIndex(capDir, 100L, 0L, System::currentTimeMillis);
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

        String url = "https://api.example.com/v6/main/indexV8?page=1";

        // Call 1: 500 error -> captured for diagnostics, NOT locked complete
        assertFalse(pipe1.shouldSkipRequest("GET", url));
        PreciseRedundancySampler.Decision d1 = pipe1.submit(CaptureRecord.builder()
                .method("GET")
                .url(url)
                .statusCode(500)
                .responseContentType("application/json")
                .responseBody("{\"error\":\"temporary\"}")
                .requestHeaders(Collections.singletonMap("X-App-Token", "tok-1"))
                .timestampMs(1000L)
                .build());
        assertTrue(d1.accepted);
        assertEquals(1, sink1.records.size());
        assertFalse(idx1.isComplete("GET", url));
        assertFalse(pipe1.shouldSkipRequest("GET", url));

        // Call 2: 200 OK complete response -> captured AND locked complete
        PreciseRedundancySampler.Decision d2 = pipe1.submit(CaptureRecord.builder()
                .method("GET")
                .url(url)
                .statusCode(200)
                .responseContentType("application/json")
                .responseBody("{\"data\":[{\"id\":1}]}")
                .requestHeaders(Collections.singletonMap("X-App-Token", "tok-2"))
                .timestampMs(2000L)
                .build());
        assertTrue(d2.accepted);
        assertEquals(2, sink1.records.size());
        assertTrue(idx1.isComplete("GET", url));

        // Call 3: Same process repeat -> short-circuits BEFORE body reading
        assertTrue(pipe1.shouldSkipRequest("GET", "https://api.example.com/v6/main/indexV8?page=2"));
        assertEquals(1L, pipe1.getSuppressedByCapturedIndex());
        assertEquals(1L, idx1.getSuppressedCount());

        // Even if an in-flight duplicate reaches submit(), DROP_ALREADY_CAPTURED drops it cleanly
        PreciseRedundancySampler.Decision d3 = pipe1.submit(CaptureRecord.builder()
                .method("GET")
                .url("https://api.example.com/v6/main/indexV8?page=3")
                .statusCode(200)
                .responseBody("{\"data\":[{\"id\":3}]}")
                .timestampMs(3000L)
                .build());
        assertFalse(d3.accepted);
        assertEquals(PreciseRedundancySampler.Reason.DROP_ALREADY_CAPTURED, d3.reason);
        assertEquals(2, sink1.records.size());
        pipe1.flush(1000L);

        // Simulated process restart hours/days later: brand-new CapturePipeline + reloaded index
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

        // Immediately skips pre-body across restart!
        assertTrue(pipe2.shouldSkipRequest("GET", "https://api.example.com/v6/main/indexV8?page=9"));
        assertTrue(pipe2.isAlreadyCaptured("GET", "https://api.example.com/v6/main/indexV8?page=9"));

        // Auth freshness STILL updates on skipped requests via observeAuthHeaders()
        pipe2.observeAuthHeaders(
                url,
                Collections.singletonMap("X-App-Token", "tok-after-restart"),
                Collections.singletonMap("Set-Cookie", "SESSID=fresh-cookie; Path=/")
        );
        vault2.flushNow();
        JSONObject snapHost = vault2.toSnapshotJson()
                .getJSONObject("hosts")
                .getJSONObject("api.example.com");
        assertEquals("tok-after-restart", snapHost.getJSONObject("headers").getString("X-App-Token"));
        assertEquals("fresh-cookie", snapHost.getJSONObject("cookies").getString("SESSID"));
    }
}
