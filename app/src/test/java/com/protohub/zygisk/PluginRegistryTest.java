package com.protohub.zygisk;

import com.protohub.zygisk.runtime.AppRuntimeContext;
import com.protohub.zygisk.runtime.HostPlugin;
import com.protohub.zygisk.runtime.PluginRegistry;
import com.protohub.zygisk.sample.SampleNoopPlugin;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class PluginRegistryTest {

    private static final class StubPlugin implements HostPlugin {
        private final String id;
        private final Set<String> targets;

        StubPlugin(String id, String... targets) {
            this.id = id;
            this.targets = new LinkedHashSet<>(Arrays.asList(targets));
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public Set<String> targetProcesses() {
            return targets;
        }

        @Override
        public void onAttach(AppRuntimeContext context) {}

        @Override
        public void onApplicationReplaced(AppRuntimeContext context) {}

        @Override
        public void onDetach() {}
    }

    @Test
    public void registerRejectsNullEmptyAndDuplicateIds() {
        PluginRegistry registry = new PluginRegistry();
        assertFalse(registry.register(null));
        assertFalse(registry.register(new StubPlugin("", "com.example.app")));
        assertFalse(registry.register(new StubPlugin("   ", "com.example.app")));

        HostPlugin first = new StubPlugin("plugin.alpha", "com.example.app");
        HostPlugin duplicate = new StubPlugin("plugin.alpha", "com.example.other");

        assertTrue(registry.register(first));
        assertFalse(registry.register(duplicate));
        assertEquals(1, registry.size());
        assertSame(first, registry.findById("plugin.alpha"));
    }

    @Test
    public void matchRoutesExactPackageWildcardAndGlobalWildcardInRegistrationOrder() {
        PluginRegistry registry = new PluginRegistry();
        HostPlugin exactMain = new StubPlugin("p.exact.main", "com.demo.alpha");
        HostPlugin exactWorker = new StubPlugin("p.exact.worker", "com.demo.alpha:worker");
        HostPlugin pkgWildcard = new StubPlugin("p.pkg.all", "com.demo.alpha:*");
        HostPlugin globalWildcard = new SampleNoopPlugin();
        HostPlugin disabled = new StubPlugin("p.disabled");
        HostPlugin multiRule = new StubPlugin("p.multi", "com.demo.alpha", "com.demo.alpha:*", "*");

        assertTrue(registry.register(exactMain));
        assertTrue(registry.register(exactWorker));
        assertTrue(registry.register(pkgWildcard));
        assertTrue(registry.register(globalWildcard));
        assertTrue(registry.register(disabled));
        assertTrue(registry.register(multiRule));

        List<HostPlugin> mainMatches = registry.matchForProcess("com.demo.alpha");
        assertEquals(4, mainMatches.size());
        assertEquals("p.exact.main", mainMatches.get(0).id());
        assertEquals("p.pkg.all", mainMatches.get(1).id());
        assertEquals(SampleNoopPlugin.PLUGIN_ID, mainMatches.get(2).id());
        // Must not appear multiple times despite matching exact, pkg:*, and * rules
        assertEquals("p.multi", mainMatches.get(3).id());

        List<HostPlugin> workerMatches = registry.matchForProcess("com.demo.alpha:worker");
        assertEquals(4, workerMatches.size());
        assertEquals("p.exact.worker", workerMatches.get(0).id());
        assertEquals("p.pkg.all", workerMatches.get(1).id());
        assertEquals(SampleNoopPlugin.PLUGIN_ID, workerMatches.get(2).id());
        assertEquals("p.multi", workerMatches.get(3).id());

        List<HostPlugin> otherMatches = registry.matchForProcess("com.other.app");
        assertEquals(2, otherMatches.size());
        assertEquals(SampleNoopPlugin.PLUGIN_ID, otherMatches.get(0).id());
        assertEquals("p.multi", otherMatches.get(1).id());
    }

    @Test
    public void unregisterAndClearUpdateRoutingTable() {
        PluginRegistry registry = new PluginRegistry();
        HostPlugin p1 = new StubPlugin("p.one", "com.demo.one");
        HostPlugin p2 = new StubPlugin("p.two", "com.demo.two");

        assertTrue(registry.register(p1));
        assertTrue(registry.register(p2));
        assertEquals(2, registry.size());

        HostPlugin removed = registry.unregister("p.one");
        assertSame(p1, removed);
        assertNull(registry.findById("p.one"));
        assertTrue(registry.matchForProcess("com.demo.one").isEmpty());
        assertEquals(1, registry.matchForProcess("com.demo.two").size());

        registry.clear();
        assertEquals(0, registry.size());
        assertTrue(registry.allPlugins().isEmpty());
    }

    @Test
    public void sampleNoopPluginTracksLifecycleCallbacks() {
        SampleNoopPlugin plugin = new SampleNoopPlugin(Collections.singleton("com.demo.app"));
        AppRuntimeContext ctx = new AppRuntimeContext(
                null,
                getClass().getClassLoader(),
                "com.demo.app",
                "com.demo.app"
        );

        assertEquals(SampleNoopPlugin.PLUGIN_ID, plugin.id());
        assertTrue(plugin.targetProcesses().contains("com.demo.app"));

        plugin.onAttach(ctx);
        plugin.onApplicationReplaced(ctx);
        plugin.onDetach();

        assertEquals(1, plugin.getAttachCount());
        assertEquals(1, plugin.getReplaceCount());
        assertEquals(1, plugin.getDetachCount());
        assertNotNull(plugin.getLastContext());
        assertTrue(plugin.getLastContext().isMainProcess());
    }
}
