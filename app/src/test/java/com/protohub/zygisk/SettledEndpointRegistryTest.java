package com.protohub.zygisk;

import com.protohub.zygisk.capture.CapturePipeline;
import com.protohub.zygisk.capture.CaptureRecord;
import com.protohub.zygisk.capture.PreciseRedundancySampler;
import com.protohub.zygisk.capture.SettledEndpointRegistry;
import com.protohub.zygisk.capture.TrafficNoiseFilter;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SettledEndpointRegistryTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void loadsExactAnyAndPrefixRulesNormalizesIdsHotReloadsAndSkipsInPipeline() throws Exception {
        File capDir = tempFolder.newFolder("cap_settled");
        File manifest = new File(capDir, SettledEndpointRegistry.FILENAME);
        writeUtf8(manifest,
                "# Auto-synced by ProtoHub\n"
                        + "# mode=drop\n"
                        + "GET api2.coolapk.com/v6/main/indexV8\n"
                        + "GET api2.coolapk.com/v6/feed/{id}\n"
                        + "ANY api.coolapk.com/v6/main/init\n"
                        + "GET api.coolapk.com/v6/banner/*\n"
        );

        SettledEndpointRegistry registry = new SettledEndpointRegistry(manifest, 0L);
        assertEquals(4, registry.getRuleCount());
        assertEquals(SettledEndpointRegistry.Mode.DROP, registry.getMode());

        // Exact match & dynamic numeric ID normalization
        assertTrue(registry.isSettled("GET", "https://api2.coolapk.com/v6/main/indexV8?page=1"));
        assertTrue(registry.isSettled("GET", "https://api2.coolapk.com/v6/feed/987654321"));
        assertFalse(registry.isSettled("POST", "https://api2.coolapk.com/v6/main/indexV8"));

        // Method-agnostic ANY rule
        assertTrue(registry.isSettled("GET", "https://api.coolapk.com/v6/main/init"));
        assertTrue(registry.isSettled("POST", "https://api.coolapk.com/v6/main/init"));

        // Prefix rule
        assertTrue(registry.isSettled("GET", "https://api.coolapk.com/v6/banner/home/top"));
        assertFalse(registry.isSettled("GET", "https://api2.coolapk.com/v6/feed/unsettledNewApi"));

        // Wire into CapturePipeline: settled endpoints skip directly on hot-path shouldSkipRequest
        List<CaptureRecord> collected = new ArrayList<>();
        CapturePipeline pipeline = new CapturePipeline(
                new TrafficNoiseFilter(),
                new PreciseRedundancySampler(),
                null,
                null,
                collected::add
        );
        pipeline.setSettledRegistry(registry);

        assertTrue(pipeline.shouldSkipRequest("GET", "https://api2.coolapk.com/v6/main/indexV8?page=2", "", -1L));
        assertFalse(pipeline.shouldSkipRequest("GET", "https://api2.coolapk.com/v6/new/endpoint", "", -1L));
        assertTrue(pipeline.getSuppressedBySettled() >= 1L);

        // Second defense on submit(): settled record dropped with DROP_SETTLED_ENDPOINT
        CaptureRecord settledRec = CaptureRecord.builder()
                .timestampMs(10_000L)
                .stack("jsse-tls")
                .method("GET")
                .url("https://api2.coolapk.com/v6/feed/555666")
                .statusCode(200)
                .responseBody("{\"ok\":true}")
                .build();
        PreciseRedundancySampler.Decision dDropped = pipeline.submit(settledRec);
        assertFalse(dDropped.accepted);
        assertEquals(PreciseRedundancySampler.Reason.DROP_SETTLED_ENDPOINT, dDropped.reason);

        // Unsettled record passes cleanly
        CaptureRecord unsettledRec = CaptureRecord.builder()
                .timestampMs(10_100L)
                .stack("okhttp")
                .method("GET")
                .url("https://api2.coolapk.com/v6/new/endpoint")
                .statusCode(200)
                .responseBody("{\"fresh\":true}")
                .build();
        assertTrue(pipeline.submit(unsettledRec).accepted);
        assertEquals(1, collected.size());

        // Hot reload on mtime change: switch to mode=errors_only & add new endpoint
        long nextMtime = Math.max(System.currentTimeMillis() + 2000L, manifest.lastModified() + 2000L);
        writeUtf8(manifest,
                "# mode=errors_only\n"
                        + "GET api2.coolapk.com/v6/new/endpoint\n"
        );
        manifest.setLastModified(nextMtime);

        // In errors_only mode, shouldSkipRequest returns false, 2xx is dropped on submit, 500 passes!
        assertFalse(pipeline.shouldSkipRequest("GET", "https://api2.coolapk.com/v6/new/endpoint", "", -1L));
        assertEquals(SettledEndpointRegistry.Mode.ERRORS_ONLY, registry.getMode());
        assertEquals(1, registry.getRuleCount());

        CaptureRecord okAgain = CaptureRecord.builder()
                .timestampMs(12_000L)
                .stack("okhttp")
                .method("GET")
                .url("https://api2.coolapk.com/v6/new/endpoint")
                .statusCode(200)
                .responseBody("{\"fresh\":2}")
                .build();
        assertEquals(PreciseRedundancySampler.Reason.DROP_SETTLED_ENDPOINT, pipeline.submit(okAgain).reason);

        CaptureRecord errRec = CaptureRecord.builder()
                .timestampMs(12_500L)
                .stack("okhttp")
                .method("GET")
                .url("https://api2.coolapk.com/v6/new/endpoint")
                .statusCode(500)
                .responseBody("{\"err\":\"server\"}")
                .build();
        assertTrue(pipeline.submit(errRec).accepted);
        assertEquals(2, collected.size());
    }

    @Test
    public void loadsManifestCreatedAfterInitialEmptyStartupWithoutStickingEmpty() throws Exception {
        File capDir = tempFolder.newFolder("cap_late_settled");
        File manifest = new File(capDir, SettledEndpointRegistry.FILENAME);

        // Start before manifest exists
        SettledEndpointRegistry registry = new SettledEndpointRegistry(manifest, 0L);
        assertEquals(0, registry.getRuleCount());

        // Manifest appears later (or becomes readable after permission alignment)
        writeUtf8(manifest, "# mode=drop\nGET api.coolapk.com/v6/topic/newTagDetail\n");
        assertTrue(registry.isSettled("GET", "https://api.coolapk.com/v6/topic/newTagDetail?tag=test"));
        assertEquals(1, registry.getRuleCount());
    }

    @Test
    public void authOnlyModeSkipsAllRequestsEvenWithZeroRulesAndHotReloads() throws Exception {
        File capDir = tempFolder.newFolder("cap_auth_only");
        File manifest = new File(capDir, SettledEndpointRegistry.FILENAME);
        writeUtf8(manifest, "# Auto-synced by ProtoHub\n# mode=auth_only\n");

        SettledEndpointRegistry registry = new SettledEndpointRegistry(manifest, 0L);
        assertTrue(registry.isAuthOnly());
        assertEquals(SettledEndpointRegistry.Mode.AUTH_ONLY, registry.getMode());
        assertEquals("auth_only", registry.getExternalModeName());
        assertEquals(0, registry.getRuleCount());

        // Even with 0 rules, auth_only skips every URL and drops every CaptureRecord
        assertTrue(registry.shouldSkip("GET", "https://api.any.test/v1/unseen"));
        assertTrue(registry.shouldSkip("POST", "https://api.any.test/v2/other"));
        CaptureRecord rec = CaptureRecord.builder()
                .timestampMs(1000L)
                .stack("okhttp")
                .method("GET")
                .url("https://api.any.test/v1/unseen")
                .statusCode(500)
                .responseBody("{\"err\":1}")
                .build();
        assertTrue(registry.shouldDrop(rec));

        // Hot-switch back to full (# mode=drop) without restart
        writeUtf8(manifest, "# mode=drop\nGET api.any.test/v1/settled\n");
        assertEquals(1, registry.forceReload());
        assertFalse(registry.isAuthOnly());
        assertEquals("full", registry.getExternalModeName());
        assertFalse(registry.shouldSkip("GET", "https://api.any.test/v1/unseen"));
        assertTrue(registry.shouldSkip("GET", "https://api.any.test/v1/settled"));
    }

    private static void writeUtf8(File file, String content) throws Exception {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }
}
