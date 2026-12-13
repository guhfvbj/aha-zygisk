package com.protohub.zygisk;

import com.protohub.zygisk.runtime.ChainProxySupport;

import org.junit.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ChainProxySupportTest {

    public interface NamedComponent {
        String getName();
    }

    public interface PipelineFilter extends NamedComponent {
        String execute(String input) throws IOException;
    }

    public interface TelemetryAware {
        int getPriority();
    }

    public static final class SampleFilter implements PipelineFilter, TelemetryAware {
        private final String name;
        private final int priority;
        private final boolean shouldThrow;
        final AtomicInteger callCount = new AtomicInteger(0);

        SampleFilter(String name, int priority, boolean shouldThrow) {
            this.name = name;
            this.priority = priority;
            this.shouldThrow = shouldThrow;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public int getPriority() {
            return priority;
        }

        @Override
        public String execute(String input) throws IOException {
            callCount.incrementAndGet();
            if (shouldThrow) {
                throw new IOException("simulated-io-error");
            }
            return name + ":" + input;
        }
    }

    public static final class InterfaceListHolder {
        public List<PipelineFilter> filters = new ArrayList<>();
    }

    public static final class ConcreteLinkedListHolder {
        public LinkedList<PipelineFilter> filters = new LinkedList<>();
    }

    @Test
    public void wrapObserverPreservesAllInterfacesReturnValuesAndCheckedExceptions() throws Exception {
        SampleFilter original = new SampleFilter("exec", 10, false);
        AtomicInteger beforeCount = new AtomicInteger(0);
        AtomicReference<Object> lastResult = new AtomicReference<>();

        Object wrappedObj = ChainProxySupport.wrapObserver(
                original,
                new ChainProxySupport.InvocationObserver() {
                    @Override
                    public void beforeInvoke(Object target, Method method, Object[] args) {
                        if ("execute".equals(method.getName())) {
                            beforeCount.incrementAndGet();
                        }
                    }

                    @Override
                    public void afterInvoke(
                            Object target,
                            Method method,
                            Object[] args,
                            Object result,
                            Throwable error
                    ) {
                        if ("execute".equals(method.getName())) {
                            lastResult.set(result);
                        }
                    }
                },
                getClass().getClassLoader()
        );

        assertTrue(ChainProxySupport.isManagedProxy(wrappedObj));
        assertSame(original, ChainProxySupport.unwrap(wrappedObj));
        assertTrue(wrappedObj instanceof PipelineFilter);
        assertTrue(wrappedObj instanceof NamedComponent);
        assertTrue(wrappedObj instanceof TelemetryAware);

        PipelineFilter proxy = (PipelineFilter) wrappedObj;
        assertEquals("exec", proxy.getName());
        assertEquals(10, ((TelemetryAware) wrappedObj).getPriority());
        assertEquals("exec:payload", proxy.execute("payload"));
        assertEquals(1, original.callCount.get());
        assertEquals(1, beforeCount.get());
        assertEquals("exec:payload", lastResult.get());

        // Checked exceptions must be unwrapped from InvocationTargetException
        SampleFilter failing = new SampleFilter("fail", 1, true);
        AtomicReference<Throwable> observedError = new AtomicReference<>();
        PipelineFilter failingProxy = (PipelineFilter) ChainProxySupport.wrapObserver(
                failing,
                new ChainProxySupport.InvocationObserver() {
                    @Override
                    public void afterInvoke(
                            Object target,
                            Method method,
                            Object[] args,
                            Object result,
                            Throwable error
                    ) {
                        observedError.set(error);
                    }
                },
                getClass().getClassLoader()
        );
        try {
            failingProxy.execute("boom");
            fail("Expected IOException to propagate transparently");
        } catch (IOException expected) {
            assertEquals("simulated-io-error", expected.getMessage());
            assertSame(expected, observedError.get());
        }
    }

    @Test
    public void replaceWithCopyOnWriteListSwapsAtomicallyAndIsIdempotent() throws Exception {
        InterfaceListHolder holder = new InterfaceListHolder();
        SampleFilter first = new SampleFilter("auth", 1, false);
        SampleFilter second = new SampleFilter("dispatch", 2, false);
        holder.filters.add(first);
        holder.filters.add(second);

        Field field = InterfaceListHolder.class.getDeclaredField("filters");
        AtomicInteger observedDispatch = new AtomicInteger(0);

        ChainProxySupport.ReplaceResult firstResult = ChainProxySupport.replaceWithCopyOnWriteList(
                holder,
                field,
                elem -> elem instanceof PipelineFilter && "dispatch".equals(((PipelineFilter) elem).getName()),
                elem -> ChainProxySupport.wrapObserver(
                        elem,
                        new ChainProxySupport.InvocationObserver() {
                            @Override
                            public void beforeInvoke(Object target, Method method, Object[] args) {
                                if ("execute".equals(method.getName())) {
                                    observedDispatch.incrementAndGet();
                                }
                            }
                        },
                        getClass().getClassLoader()
                )
        );

        assertTrue(firstResult.success);
        assertTrue(firstResult.atomicListSwapped);
        assertEquals(1, firstResult.replacedCount);
        assertEquals(2, firstResult.totalElements);
        assertTrue(holder.filters instanceof CopyOnWriteArrayList);

        // First element untouched; second element wrapped
        assertSame(first, holder.filters.get(0));
        assertNotSame(second, holder.filters.get(1));
        assertTrue(ChainProxySupport.isManagedProxy(holder.filters.get(1)));
        assertEquals("dispatch:req1", holder.filters.get(1).execute("req1"));
        assertEquals(1, observedDispatch.get());

        // Second call must be idempotent and never double-wrap
        ChainProxySupport.ReplaceResult secondResult = ChainProxySupport.replaceWithCopyOnWriteList(
                holder,
                field,
                elem -> elem instanceof PipelineFilter && "dispatch".equals(((PipelineFilter) elem).getName()),
                elem -> ChainProxySupport.wrapElement(elem, ChainProxySupport::invokeTarget, getClass().getClassLoader())
        );

        assertTrue(secondResult.success);
        assertEquals(0, secondResult.replacedCount);
        assertEquals(1, secondResult.alreadyWrappedCount);
        assertSame(second, ChainProxySupport.unwrap(holder.filters.get(1)));
    }

    @Test
    public void replaceFallsBackInPlaceForConcreteLinkedListField() throws Exception {
        ConcreteLinkedListHolder holder = new ConcreteLinkedListHolder();
        SampleFilter target = new SampleFilter("tail", 5, false);
        holder.filters.add(target);

        Field field = ConcreteLinkedListHolder.class.getDeclaredField("filters");
        ChainProxySupport.ReplaceResult result = ChainProxySupport.replaceWithCopyOnWriteList(
                holder,
                field,
                elem -> elem == target,
                elem -> ChainProxySupport.wrapElement(elem, ChainProxySupport::invokeTarget, getClass().getClassLoader())
        );

        assertTrue(result.success);
        assertFalse(result.atomicListSwapped);
        assertEquals(1, result.replacedCount);
        assertTrue(holder.filters instanceof LinkedList);
        assertTrue(ChainProxySupport.isManagedProxy(holder.filters.get(0)));
        assertEquals("tail:ok", holder.filters.get(0).execute("ok"));
    }
}
