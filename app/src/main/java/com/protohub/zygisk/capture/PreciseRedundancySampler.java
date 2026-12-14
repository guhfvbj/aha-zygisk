package com.protohub.zygisk.capture;

import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Compact, strictly bounded precise-redundancy sampler and cross-layer deduplicator.
 *
 * <p>Key design goals:
 * <ul>
 *   <li>Cross-layer dedup: prevents duplicate writes when the same exchange is observed across
 *       multiple network layers within a short time window;</li>
 *   <li>Contrasting sample retention: keeps a small bounded number of differing input samples per
 *       normalized endpoint group (e.g. different query params or pagination cursors);</li>
 *   <li>Dedicated reserved slots: even when normal 2xx slots are full, preserves non-2xx error
 *       statuses and newly discovered response structure variants;</li>
 *   <li>Duplicate suppression: suppresses identical repeat calls while counting them accurately.</li>
 * </ul>
 */
public final class PreciseRedundancySampler {

    public enum Reason {
        ACCEPT_INITIAL,
        ACCEPT_CONTRAST,
        ACCEPT_ERROR_RESERVE,
        ACCEPT_VARIANT_RESERVE,
        ACCEPT_COMPLETENESS_UPGRADE,
        DROP_CROSS_LAYER_DUP,
        DROP_SETTLED_ENDPOINT,
        DROP_POLICY_EXCLUDED,
        DROP_ALREADY_CAPTURED,
        DROP_DUPLICATE_INPUT,
        DROP_BUDGET_FULL
    }

    public static final class Config {
        public final int maxGroups;
        public final int maxNormalSamplesPerGroup;
        public final int maxErrorSamplesPerGroup;
        public final int maxVariantSamplesPerGroup;
        public final int crossLayerDedupCapacity;
        public final long crossLayerDedupWindowMs;

        public Config(
                int maxGroups,
                int maxNormalSamplesPerGroup,
                int maxErrorSamplesPerGroup,
                int maxVariantSamplesPerGroup,
                int crossLayerDedupCapacity,
                long crossLayerDedupWindowMs
        ) {
            this.maxGroups = Math.max(8, maxGroups);
            this.maxNormalSamplesPerGroup = Math.max(1, maxNormalSamplesPerGroup);
            this.maxErrorSamplesPerGroup = Math.max(1, maxErrorSamplesPerGroup);
            this.maxVariantSamplesPerGroup = Math.max(1, maxVariantSamplesPerGroup);
            this.crossLayerDedupCapacity = Math.max(16, crossLayerDedupCapacity);
            this.crossLayerDedupWindowMs = Math.max(0L, crossLayerDedupWindowMs);
        }

        public static Config defaults() {
            return new Config(128, 3, 2, 2, 128, 1500L);
        }
    }

    public static final class Decision {
        public final boolean accepted;
        public final Reason reason;
        public final String endpointKey;
        public final String normalizedPath;
        public final String schemaFingerprint;
        public final int groupTotalSeen;
        public final int suppressedBeforeEmit;

        Decision(
                boolean accepted,
                Reason reason,
                String endpointKey,
                String normalizedPath,
                String schemaFingerprint,
                int groupTotalSeen,
                int suppressedBeforeEmit
        ) {
            this.accepted = accepted;
            this.reason = reason;
            this.endpointKey = endpointKey;
            this.normalizedPath = normalizedPath;
            this.schemaFingerprint = schemaFingerprint;
            this.groupTotalSeen = groupTotalSeen;
            this.suppressedBeforeEmit = suppressedBeforeEmit;
        }
    }

    public static final class Stats {
        public final long totalEvaluated;
        public final long accepted;
        public final long acceptedErrorReserve;
        public final long acceptedVariantReserve;
        public final long droppedCrossLayerDup;
        public final long droppedDuplicateInput;
        public final long droppedBudgetFull;
        public final int activeGroups;

        Stats(
                long totalEvaluated,
                long accepted,
                long acceptedErrorReserve,
                long acceptedVariantReserve,
                long droppedCrossLayerDup,
                long droppedDuplicateInput,
                long droppedBudgetFull,
                int activeGroups
        ) {
            this.totalEvaluated = totalEvaluated;
            this.accepted = accepted;
            this.acceptedErrorReserve = acceptedErrorReserve;
            this.acceptedVariantReserve = acceptedVariantReserve;
            this.droppedCrossLayerDup = droppedCrossLayerDup;
            this.droppedDuplicateInput = droppedDuplicateInput;
            this.droppedBudgetFull = droppedBudgetFull;
            this.activeGroups = activeGroups;
        }
    }

    private static final class GroupBucket {
        int totalSeen = 0;
        int normalEmitted = 0;
        int errorEmitted = 0;
        int variantEmitted = 0;
        int pendingSuppressed = 0;
        final Set<String> seenNormalInputSigs = new HashSet<>();
        final Set<String> seenSuccessSchemas = new HashSet<>();
        final Set<String> seenErrorKeys = new HashSet<>();
    }

    private final Config config;
    private final Object lock = new Object();
    private final LinkedHashMap<String, GroupBucket> groups;
    private final LinkedHashMap<String, Long> recentCrossLayer;

    private final AtomicLong totalEvaluated = new AtomicLong(0L);
    private final AtomicLong accepted = new AtomicLong(0L);
    private final AtomicLong acceptedErrorReserve = new AtomicLong(0L);
    private final AtomicLong acceptedVariantReserve = new AtomicLong(0L);
    private final AtomicLong droppedCrossLayerDup = new AtomicLong(0L);
    private final AtomicLong droppedDuplicateInput = new AtomicLong(0L);
    private final AtomicLong droppedBudgetFull = new AtomicLong(0L);

    public PreciseRedundancySampler() {
        this(Config.defaults());
    }

    public PreciseRedundancySampler(Config config) {
        this.config = config != null ? config : Config.defaults();
        this.groups = new LinkedHashMap<String, GroupBucket>(32, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, GroupBucket> eldest) {
                return size() > PreciseRedundancySampler.this.config.maxGroups;
            }
        };
        this.recentCrossLayer = new LinkedHashMap<String, Long>(32, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                return size() > PreciseRedundancySampler.this.config.crossLayerDedupCapacity;
            }
        };
    }

    public Decision evaluate(CaptureRecord record) {
        totalEvaluated.incrementAndGet();

        String normalizedPath = !record.normalizedPath.isEmpty()
                ? record.normalizedPath
                : EndpointNormalizer.normalizePath(record.path);
        String endpointKey = !record.endpointKey.isEmpty()
                ? record.endpointKey
                : EndpointNormalizer.buildEndpointKey(record.method, record.host, normalizedPath);
        String schemaFp = !record.schemaFingerprint.isEmpty()
                ? record.schemaFingerprint
                : EndpointNormalizer.computeStructureFingerprint(record.responseBody, record.responseContentType);

        String paramKeysSig = EndpointNormalizer.sortedParamKeysSignature(record.queryParams);
        String groupKey = endpointKey + "|" + paramKeysSig;
        String inputSig = computeInputSignature(record);
        String crossLayerKey = record.method + "|" + record.host + "|" + record.path
                + "|" + inputSig + "|" + record.statusCode;

        boolean isError = record.statusCode < 200 || record.statusCode >= 300 || !record.error.isEmpty();

        synchronized (lock) {
            if (isCrossLayerDuplicateLocked(crossLayerKey, record.timestampMs)) {
                droppedCrossLayerDup.incrementAndGet();
                GroupBucket existing = groups.get(groupKey);
                int seen = existing != null ? existing.totalSeen : 0;
                return new Decision(false, Reason.DROP_CROSS_LAYER_DUP, endpointKey, normalizedPath, schemaFp, seen, 0);
            }
            recentCrossLayer.put(crossLayerKey, record.timestampMs);

            GroupBucket bucket = groups.get(groupKey);
            if (bucket == null) {
                bucket = new GroupBucket();
                groups.put(groupKey, bucket);
            }
            bucket.totalSeen++;

            // 1. Dedicated error reserve slot (works even when normal 2xx budget is exhausted)
            if (isError) {
                String errorKey = record.statusCode + "|" + schemaFp + "|" + record.error;
                if (bucket.seenErrorKeys.contains(errorKey)) {
                    bucket.pendingSuppressed++;
                    droppedDuplicateInput.incrementAndGet();
                    return new Decision(false, Reason.DROP_DUPLICATE_INPUT, endpointKey, normalizedPath, schemaFp, bucket.totalSeen, 0);
                }
                if (bucket.errorEmitted < config.maxErrorSamplesPerGroup) {
                    bucket.seenErrorKeys.add(errorKey);
                    bucket.errorEmitted++;
                    int suppressed = bucket.pendingSuppressed;
                    bucket.pendingSuppressed = 0;
                    accepted.incrementAndGet();
                    acceptedErrorReserve.incrementAndGet();
                    return new Decision(true, Reason.ACCEPT_ERROR_RESERVE, endpointKey, normalizedPath, schemaFp, bucket.totalSeen, suppressed);
                }
                bucket.pendingSuppressed++;
                droppedBudgetFull.incrementAndGet();
                return new Decision(false, Reason.DROP_BUDGET_FULL, endpointKey, normalizedPath, schemaFp, bucket.totalSeen, 0);
            }

            // 2. Normal 2xx response path
            boolean isNewSchemaVariant = !bucket.seenSuccessSchemas.isEmpty()
                    && !bucket.seenSuccessSchemas.contains(schemaFp);

            // New response structure variant gets reserved variant slots even when normal budget is full
            if (isNewSchemaVariant) {
                if (bucket.variantEmitted < config.maxVariantSamplesPerGroup) {
                    bucket.seenSuccessSchemas.add(schemaFp);
                    bucket.seenNormalInputSigs.add(inputSig + "|" + schemaFp);
                    bucket.variantEmitted++;
                    int suppressed = bucket.pendingSuppressed;
                    bucket.pendingSuppressed = 0;
                    accepted.incrementAndGet();
                    acceptedVariantReserve.incrementAndGet();
                    return new Decision(true, Reason.ACCEPT_VARIANT_RESERVE, endpointKey, normalizedPath, schemaFp, bucket.totalSeen, suppressed);
                }
                bucket.pendingSuppressed++;
                droppedBudgetFull.incrementAndGet();
                return new Decision(false, Reason.DROP_BUDGET_FULL, endpointKey, normalizedPath, schemaFp, bucket.totalSeen, 0);
            }

            // Deduplicate identical input + schema repetitions
            String normalSampleSig = inputSig + "|" + schemaFp;
            if (bucket.seenNormalInputSigs.contains(normalSampleSig)) {
                bucket.pendingSuppressed++;
                droppedDuplicateInput.incrementAndGet();
                return new Decision(false, Reason.DROP_DUPLICATE_INPUT, endpointKey, normalizedPath, schemaFp, bucket.totalSeen, 0);
            }

            // Admit initial or contrasting input sample within normal group budget
            if (bucket.normalEmitted < config.maxNormalSamplesPerGroup) {
                boolean first = bucket.normalEmitted == 0;
                bucket.seenSuccessSchemas.add(schemaFp);
                bucket.seenNormalInputSigs.add(normalSampleSig);
                bucket.normalEmitted++;
                int suppressed = bucket.pendingSuppressed;
                bucket.pendingSuppressed = 0;
                accepted.incrementAndGet();
                return new Decision(
                        true,
                        first ? Reason.ACCEPT_INITIAL : Reason.ACCEPT_CONTRAST,
                        endpointKey,
                        normalizedPath,
                        schemaFp,
                        bucket.totalSeen,
                        suppressed
                );
            }

            bucket.pendingSuppressed++;
            droppedBudgetFull.incrementAndGet();
            return new Decision(false, Reason.DROP_BUDGET_FULL, endpointKey, normalizedPath, schemaFp, bucket.totalSeen, 0);
        }
    }

    public Stats snapshotStats() {
        int groupCount;
        synchronized (lock) {
            groupCount = groups.size();
        }
        return new Stats(
                totalEvaluated.get(),
                accepted.get(),
                acceptedErrorReserve.get(),
                acceptedVariantReserve.get(),
                droppedCrossLayerDup.get(),
                droppedDuplicateInput.get(),
                droppedBudgetFull.get(),
                groupCount
        );
    }

    public void reset() {
        synchronized (lock) {
            groups.clear();
            recentCrossLayer.clear();
        }
    }

    private boolean isCrossLayerDuplicateLocked(String key, long timestampMs) {
        if (config.crossLayerDedupWindowMs <= 0L) {
            return false;
        }
        Long lastTs = recentCrossLayer.get(key);
        if (lastTs != null && Math.abs(timestampMs - lastTs) <= config.crossLayerDedupWindowMs) {
            return true;
        }
        // Opportunistic prune of expired head entries
        Iterator<Map.Entry<String, Long>> it = recentCrossLayer.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Long> e = it.next();
            if (timestampMs - e.getValue() > config.crossLayerDedupWindowMs) {
                it.remove();
            } else {
                break;
            }
        }
        return false;
    }

    private static String computeInputSignature(CaptureRecord record) {
        StringBuilder sb = new StringBuilder(128);
        if (!record.queryParams.isEmpty()) {
            for (Map.Entry<String, java.util.List<String>> e : record.queryParams.entrySet()) {
                sb.append(e.getKey()).append('=').append(e.getValue()).append('&');
            }
        }
        if (!record.requestBody.isEmpty()) {
            sb.append('|').append(record.requestBody);
        }
        return EndpointNormalizer.fnv1a64Hex(sb.toString());
    }
}
