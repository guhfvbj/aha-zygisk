package com.aha.zygisk.bridge;

import com.aha.zygisk.probe.rpc.RpcQueueAdapter;
import com.aha.zygisk.probe.rpc.WeChatNetSceneAdapter;
import com.aha.zygisk.runtime.AppRuntimeContext;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Pure-Java {@link HostProtocolExecutor} dispatching read-only RPC invocations through live
 * {@link HostClientRegistry.ClientType#RPC_QUEUE} clients using pluggable {@link RpcQueueAdapter}
 * implementations with built-in safety guardrails.
 */
public final class RpcProtocolExecutor implements HostProtocolExecutor {

    private static final String NAME = "rpc-executor";

    private final CopyOnWriteArrayList<RpcQueueAdapter> adapters = new CopyOnWriteArrayList<>();

    public RpcProtocolExecutor() {
        this(Collections.singletonList(new WeChatNetSceneAdapter()));
    }

    public RpcProtocolExecutor(List<RpcQueueAdapter> initialAdapters) {
        if (initialAdapters != null) {
            for (RpcQueueAdapter adapter : initialAdapters) {
                if (adapter != null) {
                    adapters.addIfAbsent(adapter);
                }
            }
        }
    }

    public void registerAdapter(RpcQueueAdapter adapter) {
        if (adapter != null) {
            adapters.addIfAbsent(adapter);
        }
    }

    public List<RpcQueueAdapter> getAdapters() {
        return Collections.unmodifiableList(new ArrayList<>(adapters));
    }

    @Override
    public boolean supports(HostClientRegistry.ClientType clientType) {
        return clientType == HostClientRegistry.ClientType.RPC_QUEUE;
    }

    @Override
    public ProtocolResponse execute(
            ProtocolRequest request,
            HostClientRegistry registry,
            AppRuntimeContext context
    ) {
        long startNs = System.nanoTime();
        if (request == null || registry == null) {
            return ProtocolResponse.failure(NAME, "invalid-request-or-registry", 0L);
        }

        Object queue = registry.getByTag(HostClientRegistry.ClientType.RPC_QUEUE, request.clientTag);
        if (queue == null) {
            queue = registry.getPrimary(HostClientRegistry.ClientType.RPC_QUEUE);
        }
        if (queue == null) {
            return ProtocolResponse.failure(NAME, "no-live-rpc-queue", elapsedMs(startNs));
        }

        RpcQueueAdapter matchedAdapter = resolveAdapter(queue, request.clientTag);
        if (matchedAdapter == null) {
            return ProtocolResponse.failure(
                    NAME,
                    "no-matching-rpc-adapter:" + queue.getClass().getName(),
                    elapsedMs(startNs)
            );
        }

        try {
            return matchedAdapter.executeReadOnlyRpc(queue, request, context);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            return ProtocolResponse.failure(
                    NAME,
                    cause.getClass().getSimpleName() + ": " + cause.getMessage(),
                    elapsedMs(startNs)
            );
        }
    }

    private RpcQueueAdapter resolveAdapter(Object queue, String clientTag) {
        if (clientTag != null && !clientTag.isEmpty()) {
            for (RpcQueueAdapter adapter : adapters) {
                if (clientTag.equals(adapter.adapterId())) {
                    return adapter;
                }
            }
        }
        for (RpcQueueAdapter adapter : adapters) {
            try {
                if (adapter.matchesQueue(queue)) {
                    return adapter;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static long elapsedMs(long startNs) {
        return Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
    }
}
