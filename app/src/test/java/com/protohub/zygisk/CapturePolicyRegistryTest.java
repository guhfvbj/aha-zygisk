package com.protohub.zygisk;

import com.protohub.zygisk.capture.CapturePipeline;
import com.protohub.zygisk.capture.CapturePolicyRegistry;
import com.protohub.zygisk.capture.CaptureRecord;
import com.protohub.zygisk.capture.CaptureRecordProcessor;
import com.protohub.zygisk.capture.CapturedEndpointIndex;
import com.protohub.zygisk.capture.PreciseRedundancySampler;
import com.protohub.zygisk.capture.TrafficNoiseFilter;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class CapturePolicyRegistryTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void parsesIncludeExcludeWildcardsDedupModeAndReloadsLive() throws Exception {
        File capDir = tempFolder.newFolder("policy_test");
        File policyFile = new File(capDir, CapturePolicyRegistry.FILENAME);

        writeUtf8(policyFile,
                "# Per-app capture policy\n"
                        + "dedup_mode=once_complete\n"
                        + "upgrade_on_new_params=false\n"
                        + "include=api.coolapk.com/*\n"
                        + "include=*.example.com/v1/*\n"
                        + "include=GET api.test/feed*\n"
                        + "exclude=api.coolapk.com/v6/report/*\n"
        );

        CapturePolicyRegistry policy = new CapturePolicyRegistry(policyFile, 0L);
        assertEquals(CapturePolicyRegistry.DedupMode.ONCE_COMPLETE, policy.getDedupMode());
        assertEquals("once_complete", policy.getDedupModeName());
        assertTrue(policy.isDedupEnabled());
        assertFalse(policy.isUpgradeOnNewParams());
        assertEquals(3, policy.getIncludeRuleCount());
        assertEquals(1, policy.getExcludeRuleCount());

        // Included hosts/paths pass
        assertFalse(policy.shouldExclude("GET", "https://api.coolapk.com/v6/main/indexV8"));
        assertFalse(policy.shouldExclude("POST", "https://sub.example.com/v1/items/42"));
        assertFalse(policy.shouldExclude("GET", "https://api.test/feedList?page=1"));

        // Method-scoped include rejects wrong method
        assertTrue(policy.shouldExclude("POST", "https://api.test/feedList"));
        // Exclude wins over include
        assertTrue(policy.shouldExclude("POST", "https://api.coolapk.com/v6/report/log"));
        // Unlisted host rejected when include whitelist is active
        assertTrue(policy.shouldExclude("GET", "https://other.domain.net/v1/data"));

        // Live reload with dedup_mode=off and cleared rules
        writeUtf8(policyFile, "dedup_mode=off\nupgrade_on_new_params=true\n");
        policy.forceReload();
        assertFalse(policy.isDedupEnabled());
        assertEquals("off", policy.getDedupModeName());
        assertTrue(policy.isUpgradeOnNewParams());
        assertEquals(0, policy.getIncludeRuleCount());
        assertEquals(0, policy.getExcludeRuleCount());
        assertFalse(policy.shouldExclude("GET", "https://other.domain.net/v1/data"));
    }

    @Test
    public void pipelineEnforcesPolicyExcludeAndDedupOff() throws Exception {
        File capDir = tempFolder.newFolder("policy_pipe_test");
        File policyFile = new File(capDir, CapturePolicyRegistry.FILENAME);
        writeUtf8(policyFile,
                "dedup_mode=once_complete\n"
                        + "upgrade_on_new_params=false\n"
                        + "exclude=log.example.com/*\n"
        );

        CapturePolicyRegistry policy = new CapturePolicyRegistry(policyFile, 0L);
        CapturedEndpointIndex idx = new CapturedEndpointIndex(capDir, 100L, 0L, System::currentTimeMillis);
        CapturePipeline pipe = new CapturePipeline(
                new TrafficNoiseFilter(),
                new PreciseRedundancySampler(),
                null,
                CaptureRecordProcessor.PASSTHROUGH,
                null
        );
        pipe.setPolicyRegistry(policy);
        pipe.setCapturedIndex(idx);

        // Excluded by policy before body reading & on submit
        assertTrue(pipe.shouldSkipRequest("POST", "https://log.example.com/v1/track"));
        PreciseRedundancySampler.Decision dExcl = pipe.submit(CaptureRecord.builder()
                .method("POST").url("https://log.example.com/v1/track").statusCode(200)
                .responseBody("{\"ok\":true,\"a\":1,\"b\":2}").build());
        assertFalse(dExcl.accepted);
        assertEquals(PreciseRedundancySampler.Reason.DROP_POLICY_EXCLUDED, dExcl.reason);

        // With upgrade_on_new_params=false, brand-new query param is still skipped once COMPLETE
        String url1 = "https://api.example.com/v1/list?page=1";
        assertTrue(pipe.submit(CaptureRecord.builder()
                .method("GET").url(url1).statusCode(200)
                .responseBody("{\"data\":[{\"id\":1}]}").build()).accepted);
        assertTrue(pipe.shouldSkipRequest("GET", "https://api.example.com/v1/list?page=2&newCursor=xyz"));

        // Switching dedup_mode=off disables CapturedEndpointIndex short-circuiting immediately
        writeUtf8(policyFile, "dedup_mode=off\nupgrade_on_new_params=true\n");
        policy.forceReload();
        assertFalse(pipe.shouldSkipRequest("GET", "https://api.example.com/v1/list?page=2"));
    }

    private static void writeUtf8(File file, String content) throws Exception {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }
}
