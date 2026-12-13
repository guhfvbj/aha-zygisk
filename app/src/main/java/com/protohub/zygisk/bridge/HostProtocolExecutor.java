package com.protohub.zygisk.bridge;

import com.protohub.zygisk.runtime.AppRuntimeContext;

/**
 * Pure-Java SPI for executing a declarative {@link ProtocolRequest} using a live host network
 * client registered in {@link HostClientRegistry}.
 */
public interface HostProtocolExecutor {

    boolean supports(HostClientRegistry.ClientType clientType);

    ProtocolResponse execute(
            ProtocolRequest request,
            HostClientRegistry registry,
            AppRuntimeContext context
    );
}
