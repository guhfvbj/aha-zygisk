package com.protohub.zygisk.probe;

import com.protohub.zygisk.bridge.HostClientRegistry;
import com.protohub.zygisk.capture.CapturePipeline;
import com.protohub.zygisk.runtime.AppRuntimeContext;

/**
 * Stack-specific pure-Java network discovery and read-only observation probe.
 *
 * <p>Implementations discover live host network clients without ART hooking, register them in
 * {@link HostClientRegistry} via weak references, and attach non-destructive chain observers that
 * emit into {@link CapturePipeline}. Additional stacks (for example {@code HttpGroup}) can plug in
 * by implementing this interface and registering with {@link TrafficProbePlugin}.
 */
public interface NetworkProbe {

    final class AttachResult {
        public final int discoveredClients;
        public final int newlyAttachedClients;
        public final String detail;

        public AttachResult(int discoveredClients, int newlyAttachedClients, String detail) {
            this.discoveredClients = discoveredClients;
            this.newlyAttachedClients = newlyAttachedClients;
            this.detail = detail != null ? detail : "";
        }
    }

    String name();

    AttachResult scanAndAttach(
            AppRuntimeContext context,
            CapturePipeline pipeline,
            HostClientRegistry registry
    );
}
