package com.protohub.zygisk;

import com.protohub.zygisk.runtime.ObjectGraphScanner;

import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class ObjectGraphScannerTest {

    private static final class TargetService {
        final String label;

        TargetService(String label) {
            this.label = label;
        }
    }

    private static final class Node {
        final String name;
        Node next;
        Object payload;
        final List<Object> children = new ArrayList<>();
        final Map<String, Object> registry = new LinkedHashMap<>();

        Node(String name) {
            this.name = name;
        }
    }

    @Test
    public void findsTargetsAcrossFieldsCollectionsAndMapsWithinBudget() {
        TargetService serviceA = new TargetService("alpha");
        TargetService serviceB = new TargetService("beta");

        Node root = new Node("root");
        Node child = new Node("child");
        child.payload = serviceA;
        root.children.add(child);
        root.registry.put("primary", serviceB);

        ObjectGraphScanner.ScanResult result = ObjectGraphScanner.scan(
                root,
                "app",
                obj -> obj instanceof TargetService,
                new ObjectGraphScanner.ScanBudget(4, 64, 8, 500L)
        );

        assertFalse(result.budgetExhausted);
        assertEquals("completed", result.stopReason);
        assertEquals(2, result.matches.size());

        boolean foundA = false;
        boolean foundB = false;
        for (ObjectGraphScanner.Match match : result.matches) {
            if (match.value == serviceA) {
                foundA = true;
            }
            if (match.value == serviceB) {
                foundB = true;
            }
        }
        assertTrue(foundA);
        assertTrue(foundB);
    }

    @Test
    public void enforcesMaxDepthCeiling() {
        TargetService deepTarget = new TargetService("deep");
        Node n0 = new Node("n0");
        Node n1 = new Node("n1");
        Node n2 = new Node("n2");
        Node n3 = new Node("n3");
        n0.next = n1;
        n1.next = n2;
        n2.next = n3;
        n3.payload = deepTarget; // depth = 4

        ObjectGraphScanner.ScanResult shallowResult = ObjectGraphScanner.scan(
                n0,
                "root",
                obj -> obj instanceof TargetService,
                new ObjectGraphScanner.ScanBudget(2, 100, 4, 500L)
        );

        assertEquals(0, shallowResult.matches.size());
        assertTrue(shallowResult.maxDepthReached <= 2);

        ObjectGraphScanner.ScanResult deeperResult = ObjectGraphScanner.scan(
                n0,
                "root",
                obj -> obj instanceof TargetService,
                new ObjectGraphScanner.ScanBudget(4, 100, 4, 500L)
        );

        assertEquals(1, deeperResult.matches.size());
        assertSame(deepTarget, deeperResult.matches.get(0).value);
        assertEquals(4, deeperResult.matches.get(0).depth);
    }

    @Test
    public void enforcesMaxNodesCeilingOnWideGraph() {
        Node root = new Node("wide");
        for (int i = 0; i < 50; i++) {
            root.children.add(new Node("leaf-" + i));
        }

        ObjectGraphScanner.ScanResult result = ObjectGraphScanner.scan(
                root,
                "wideRoot",
                obj -> false,
                new ObjectGraphScanner.ScanBudget(4, 10, 4, 500L)
        );

        assertTrue(result.budgetExhausted);
        assertEquals("max-nodes-reached", result.stopReason);
        assertEquals(10, result.visitedNodes);
    }

    @Test
    public void handlesCyclicObjectGraphsCleanlyWithoutInfiniteLoop() {
        TargetService target = new TargetService("cycle-target");
        Node a = new Node("a");
        Node b = new Node("b");
        a.next = b;
        b.next = a; // cycle
        b.payload = target;

        ObjectGraphScanner.ScanResult result = ObjectGraphScanner.scan(
                a,
                "cycleRoot",
                obj -> obj instanceof TargetService,
                new ObjectGraphScanner.ScanBudget(10, 64, 4, 500L)
        );

        assertFalse(result.budgetExhausted);
        assertEquals("completed", result.stopReason);
        assertEquals(1, result.matches.size());
        assertSame(target, result.matches.get(0).value);
    }

    private static final class StaticHolderNode {
        @SuppressWarnings("unused")
        static TargetService STATIC_TARGET;
    }

    private interface ServiceApi {
        void ping();
    }

    @Test
    public void scansHostPackageStaticFieldsWithinBudgetAndTraversesJdkProxyHandlers() {
        TargetService staticSvc = new TargetService("static-singleton");
        TargetService proxySvc = new TargetService("proxy-retrofit");
        StaticHolderNode.STATIC_TARGET = staticSvc;
        try {
            ServiceApi apiProxy = (ServiceApi) Proxy.newProxyInstance(
                    getClass().getClassLoader(),
                    new Class<?>[]{ServiceApi.class},
                    new java.lang.reflect.InvocationHandler() {
                        @SuppressWarnings("unused")
                        final TargetService owner = proxySvc;

                        @Override
                        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
                            return null;
                        }
                    }
            );

            Node root = new Node("root");
            root.children.add(new StaticHolderNode());
            root.payload = apiProxy;

            // Default budget (no static prefixes) finds proxy target but skips static field
            ObjectGraphScanner.ScanResult withoutStatic = ObjectGraphScanner.scan(
                    root,
                    "root",
                    obj -> obj instanceof TargetService,
                    new ObjectGraphScanner.ScanBudget(4, 64, 8, 500L)
            );
            assertEquals(1, withoutStatic.matches.size());
            assertSame(proxySvc, withoutStatic.matches.get(0).value);

            // Host-prefix static budget discovers both static singleton and proxy handler target
            ObjectGraphScanner.ScanResult withStatic = ObjectGraphScanner.scan(
                    root,
                    "root",
                    obj -> obj instanceof TargetService,
                    new ObjectGraphScanner.ScanBudget(4, 64, 8, 500L)
                            .withStaticClassPrefixes(Collections.singletonList("com.protohub.zygisk."), 16)
            );
            assertEquals(2, withStatic.matches.size());

            // All-non-framework static mode discovers static singletons without requiring a package prefix
            ObjectGraphScanner.ScanResult withAllStatics = ObjectGraphScanner.scan(
                    root,
                    "root",
                    obj -> obj instanceof TargetService,
                    new ObjectGraphScanner.ScanBudget(4, 64, 8, 500L)
                            .withAllNonFrameworkStatics(16)
            );
            assertEquals(2, withAllStatics.matches.size());
            assertTrue(withAllStatics.staticClassesScanned >= 1);
        } finally {
            StaticHolderNode.STATIC_TARGET = null;
        }
    }

    @Test
    public void prunesNoisyFrameworkTypesWhileKeepingConcurrentAndAppTypes() {
        assertTrue(ObjectGraphScanner.shouldSkipNode(java.util.Locale.class));
        assertTrue(ObjectGraphScanner.shouldSkipNode(java.io.File.class));
        assertTrue(ObjectGraphScanner.shouldSkipNode(java.util.regex.Pattern.class));
        assertFalse(ObjectGraphScanner.shouldSkipNode(java.util.concurrent.ConcurrentHashMap.class));
        assertFalse(ObjectGraphScanner.shouldSkipNode(java.util.concurrent.atomic.AtomicReference.class));
        assertFalse(ObjectGraphScanner.shouldSkipNode(TargetService.class));
    }
}
