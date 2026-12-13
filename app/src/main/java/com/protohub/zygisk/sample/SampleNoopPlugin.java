package com.protohub.zygisk.sample;

import com.protohub.zygisk.runtime.AppRuntimeContext;
import com.protohub.zygisk.runtime.HostPlugin;
import com.protohub.zygisk.runtime.PluginRegistry;
import com.protohub.zygisk.runtime.RuntimeLogger;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Minimal reference {@link HostPlugin} implementation with zero third-party app dependencies.
 *
 * <p>Demonstrates plugin registration, process routing, and lifecycle handling inside the
 * ProtoHub Zygisk runtime container.
 */
public final class SampleNoopPlugin implements HostPlugin {

    public static final String PLUGIN_ID = "protohub.sample.noop";

    private final Set<String> targets;
    private final AtomicInteger attachCount = new AtomicInteger(0);
    private final AtomicInteger replaceCount = new AtomicInteger(0);
    private final AtomicInteger detachCount = new AtomicInteger(0);
    private volatile AppRuntimeContext lastContext;

    public SampleNoopPlugin() {
        this(Collections.singleton(PluginRegistry.WILDCARD_ALL));
    }

    public SampleNoopPlugin(Set<String> targetProcesses) {
        this.targets = targetProcesses != null
                ? Collections.unmodifiableSet(targetProcesses)
                : Collections.emptySet();
    }

    @Override
    public String id() {
        return PLUGIN_ID;
    }

    @Override
    public Set<String> targetProcesses() {
        return targets;
    }

    @Override
    public void onAttach(AppRuntimeContext context) {
        lastContext = context;
        int n = attachCount.incrementAndGet();
        String clName = (context != null && context.getClassLoader() != null)
                ? context.getClassLoader().getClass().getName()
                : "null";
        RuntimeLogger.i("SampleNoopPlugin attached (#" + n
                + ", process=" + (context != null ? context.getProcessName() : "unknown")
                + ", package=" + (context != null ? context.getPackageName() : "unknown")
                + ", classLoader=" + clName + ")");
    }

    @Override
    public void onApplicationReplaced(AppRuntimeContext context) {
        lastContext = context;
        int n = replaceCount.incrementAndGet();
        String appCls = (context != null && context.getApplication() != null)
                ? context.getApplication().getClass().getName()
                : "null";
        RuntimeLogger.i("SampleNoopPlugin observed Application swap (#" + n
                + ", app=" + appCls + ")");
    }

    @Override
    public void onDetach() {
        int n = detachCount.incrementAndGet();
        RuntimeLogger.i("SampleNoopPlugin detached (#" + n + ")");
    }

    public int getAttachCount() {
        return attachCount.get();
    }

    public int getReplaceCount() {
        return replaceCount.get();
    }

    public int getDetachCount() {
        return detachCount.get();
    }

    public AppRuntimeContext getLastContext() {
        return lastContext;
    }
}
