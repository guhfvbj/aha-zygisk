package com.protohub.zygisk.runtime;

import java.util.Set;

/**
 * Service Provider Interface (SPI) implemented by runtime plugins hosted inside the
 * ProtoHub Zygisk container.
 *
 * <p>Each plugin declares its own target process routing patterns and receives isolated
 * lifecycle callbacks without depending on any ART hooking framework.
 */
public interface HostPlugin {

    /**
     * Globally unique, non-empty plugin identifier (for example, {@code "protohub.sample.noop"}).
     */
    String id();

    /**
     * Set of target process patterns this plugin attaches to:
     * <ul>
     *   <li>Exact process name: {@code "com.example.app"} or {@code "com.example.app:worker"}</li>
     *   <li>Package-wide prefix wildcard: {@code "com.example.app:*"} (matches main and all child processes)</li>
     *   <li>Global wildcard: {@code "*"} (matches any process already admitted by {@code scope.conf})</li>
     * </ul>
     *
     * <p>Returning an empty set disables automatic routing for this plugin.
     */
    Set<String> targetProcesses();

    /**
     * Invoked once after the host process {@link android.app.Application} is ready.
     */
    void onAttach(AppRuntimeContext context);

    /**
     * Invoked if the host process swaps its active {@link android.app.Application} instance
     * after initial attachment (for example, multi-stage bootstrap loaders).
     */
    void onApplicationReplaced(AppRuntimeContext context);

    /**
     * Invoked when the runtime container detaches plugins and releases resources.
     */
    void onDetach();
}
