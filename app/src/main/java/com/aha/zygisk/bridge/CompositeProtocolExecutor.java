package com.aha.zygisk.bridge;

import com.aha.zygisk.runtime.AppRuntimeContext;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Dispatches {@link ProtocolRequest} instances to the matching {@link HostProtocolExecutor}.
 */
public final class CompositeProtocolExecutor implements HostProtocolExecutor {

    private final CopyOnWriteArrayList<HostProtocolExecutor> executors = new CopyOnWriteArrayList<>();
    private final RpcProtocolExecutor rpcExecutor;

    public CompositeProtocolExecutor() {
        this(new RpcProtocolExecutor());
    }

    public CompositeProtocolExecutor(RpcProtocolExecutor rpcExecutor) {
        this.rpcExecutor = rpcExecutor != null ? rpcExecutor : new RpcProtocolExecutor();
        executors.add(new OkHttpProtocolExecutor());
        executors.add(new MtopProtocolExecutor());
        executors.add(this.rpcExecutor);
    }

    public RpcProtocolExecutor getRpcExecutor() {
        return rpcExecutor;
    }

    public void registerExecutor(HostProtocolExecutor executor) {
        if (executor != null) {
            executors.addIfAbsent(executor);
        }
    }

    public List<HostProtocolExecutor> getExecutors() {
        return Collections.unmodifiableList(new ArrayList<>(executors));
    }

    @Override
    public boolean supports(HostClientRegistry.ClientType clientType) {
        for (HostProtocolExecutor executor : executors) {
            if (executor.supports(clientType)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public ProtocolResponse execute(
            ProtocolRequest request,
            HostClientRegistry registry,
            AppRuntimeContext context
    ) {
        if (request == null) {
            return ProtocolResponse.failure("composite-executor", "null-request", 0L);
        }
        for (HostProtocolExecutor executor : executors) {
            if (executor.supports(request.preferredClient)) {
                return executor.execute(request, registry, context);
            }
        }
        return ProtocolResponse.failure(
                "composite-executor",
                "unsupported-client-type:" + request.preferredClient,
                0L
        );
    }
}
