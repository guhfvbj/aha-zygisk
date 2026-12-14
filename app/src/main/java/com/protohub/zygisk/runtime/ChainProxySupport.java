package com.protohub.zygisk.runtime;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * Pure-Java dynamic proxy and {@link CopyOnWriteArrayList} atomic replacement helpers for
 * chain-of-responsibility containers (such as HTTP interceptors or filter pipelines).
 *
 * <p>Operates strictly through standard JVM reflection and {@link Proxy} without any ART
 * method modification or external hooking framework.
 */
public final class ChainProxySupport {

    private static final int MAX_INTERFACE_TRAVERSAL_DEPTH = 16;

    @FunctionalInterface
    public interface ChainInvocationDecorator {
        Object invoke(Object target, Method method, Object[] args) throws Throwable;
    }

    public interface InvocationObserver {
        default void beforeInvoke(Object target, Method method, Object[] args) {}

        default void afterInvoke(
                Object target,
                Method method,
                Object[] args,
                Object result,
                Throwable error
        ) {}
    }

    public static final class ReplaceResult {
        public final boolean success;
        public final int replacedCount;
        public final int alreadyWrappedCount;
        public final int totalElements;
        public final boolean atomicListSwapped;
        public final String detail;

        public ReplaceResult(
                boolean success,
                int replacedCount,
                int alreadyWrappedCount,
                int totalElements,
                boolean atomicListSwapped,
                String detail
        ) {
            this.success = success;
            this.replacedCount = replacedCount;
            this.alreadyWrappedCount = alreadyWrappedCount;
            this.totalElements = totalElements;
            this.atomicListSwapped = atomicListSwapped;
            this.detail = detail != null ? detail : "";
        }
    }

    private static final class ManagedProxyHandler implements InvocationHandler {
        private final Object target;
        private final ChainInvocationDecorator decorator;

        ManagedProxyHandler(Object target, ChainInvocationDecorator decorator) {
            this.target = target;
            this.decorator = decorator;
        }

        Object getTarget() {
            return target;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                String name = method.getName();
                if ("equals".equals(name) && args != null && args.length == 1) {
                    Object other = args[0];
                    if (other == proxy) {
                        return true;
                    }
                    return target.equals(unwrap(other));
                }
                if ("hashCode".equals(name) && (args == null || args.length == 0)) {
                    return target.hashCode();
                }
                if ("toString".equals(name) && (args == null || args.length == 0)) {
                    return target.toString();
                }
            }
            return decorator.invoke(target, method, args);
        }
    }

    private ChainProxySupport() {}

    /**
     * Collects all interfaces implemented by {@code type}, including superinterfaces and
     * interfaces declared on superclasses, in deterministic encounter order.
     */
    public static Class<?>[] collectAllInterfaces(Class<?> type) {
        if (type == null) {
            return new Class<?>[0];
        }
        LinkedHashSet<Class<?>> out = new LinkedHashSet<>();
        collectInterfacesRecursive(type, out, 0);
        return out.toArray(new Class<?>[0]);
    }

    private static void collectInterfacesRecursive(Class<?> type, Set<Class<?>> out, int depth) {
        if (type == null || depth > MAX_INTERFACE_TRAVERSAL_DEPTH) {
            return;
        }
        if (type.isInterface()) {
            out.add(type);
        }
        try {
            for (Class<?> iface : type.getInterfaces()) {
                if (iface != null && iface.isInterface() && out.add(iface)) {
                    collectInterfacesRecursive(iface, out, depth + 1);
                }
            }
            Class<?> sup = type.getSuperclass();
            if (sup != null && sup != Object.class) {
                collectInterfacesRecursive(sup, out, depth + 1);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Invokes {@code method} on {@code target} and unwraps {@link InvocationTargetException}
     * so checked and unchecked exceptions from the delegate propagate transparently.
     */
    public static Object invokeTarget(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException ite) {
            Throwable cause = ite.getTargetException();
            throw cause != null ? cause : ite;
        }
    }

    /**
     * Wraps {@code target} in a JDK dynamic {@link Proxy} implementing all of its runtime interfaces.
     * Returns {@code null} if {@code target} implements no interfaces or proxy creation fails.
     */
    public static Object wrapElement(
            Object target,
            ChainInvocationDecorator decorator,
            ClassLoader fallbackClassLoader
    ) {
        if (target == null || decorator == null) {
            return null;
        }
        if (isManagedProxy(target)) {
            return target;
        }
        Class<?>[] interfaces = collectAllInterfaces(target.getClass());
        if (interfaces.length == 0) {
            return null;
        }
        return wrapWithInterfaces(target, interfaces, decorator, fallbackClassLoader);
    }

    /**
     * Wraps {@code target} with a read-only {@link InvocationObserver} that transparently
     * delegates every call and rethrows original exceptions without alteration.
     */
    public static Object wrapObserver(
            Object target,
            InvocationObserver observer,
            ClassLoader fallbackClassLoader
    ) {
        if (target == null || observer == null) {
            return null;
        }
        return wrapElement(target, (delegate, method, args) -> {
            try {
                observer.beforeInvoke(delegate, method, args);
            } catch (Throwable ignored) {
            }
            Object result = null;
            Throwable thrown = null;
            try {
                result = invokeTarget(delegate, method, args);
                return result;
            } catch (Throwable t) {
                thrown = t;
                throw t;
            } finally {
                try {
                    observer.afterInvoke(delegate, method, args, result, thrown);
                } catch (Throwable ignored) {
                }
            }
        }, fallbackClassLoader);
    }

    /**
     * Wraps {@code target} with a dynamic {@link Proxy} implementing an explicit interface set.
     */
    public static Object wrapWithInterfaces(
            Object target,
            Class<?>[] interfaces,
            ChainInvocationDecorator decorator,
            ClassLoader fallbackClassLoader
    ) {
        if (target == null || decorator == null || interfaces == null || interfaces.length == 0) {
            return null;
        }
        ClassLoader cl = interfaces[0] != null ? interfaces[0].getClassLoader() : null;
        if (cl == null) {
            cl = target.getClass().getClassLoader();
        }
        if (cl == null) {
            cl = fallbackClassLoader;
        }
        if (cl == null) {
            cl = ChainProxySupport.class.getClassLoader();
        }
        try {
            return Proxy.newProxyInstance(cl, interfaces, new ManagedProxyHandler(target, decorator));
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Returns {@code true} if {@code candidate} was created by {@link ChainProxySupport}.
     */
    public static boolean isManagedProxy(Object candidate) {
        if (candidate == null || !Proxy.isProxyClass(candidate.getClass())) {
            return false;
        }
        try {
            return Proxy.getInvocationHandler(candidate) instanceof ManagedProxyHandler;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Unwraps a proxy created by {@link ChainProxySupport}, returning the underlying delegate
     * or {@code candidate} itself if it is not a managed proxy.
     */
    public static Object unwrap(Object candidate) {
        if (!isManagedProxy(candidate)) {
            return candidate;
        }
        try {
            InvocationHandler handler = Proxy.getInvocationHandler(candidate);
            if (handler instanceof ManagedProxyHandler) {
                return ((ManagedProxyHandler) handler).getTarget();
            }
        } catch (Throwable ignored) {
        }
        return candidate;
    }

    /**
     * Wraps matching elements inside a {@link List} field on {@code owner} and atomically swaps
     * the field to a {@link CopyOnWriteArrayList} so concurrent readers iterate safely without
     * {@link java.util.ConcurrentModificationException}.
     *
     * <p>If the declared field type is a concrete {@link List} subclass incompatible with
     * {@link CopyOnWriteArrayList} (for example {@link java.util.LinkedList}), falls back to
     * synchronized in-place {@link List#set(int, Object)} replacement.
     */
    @SuppressWarnings("unchecked")
    public static ReplaceResult replaceWithCopyOnWriteList(
            Object owner,
            Field listField,
            Predicate<Object> matcher,
            UnaryOperator<Object> wrapper
    ) {
        if (owner == null || listField == null || matcher == null || wrapper == null) {
            return new ReplaceResult(false, 0, 0, 0, false, "invalid-arguments");
        }
        try {
            listField.setAccessible(true);
            Object raw = listField.get(owner);
            if (!(raw instanceof List)) {
                return new ReplaceResult(false, 0, 0, 0, false, "field-not-list");
            }
            List<Object> liveList = (List<Object>) raw;
            List<Object> snapshot;
            synchronized (liveList) {
                snapshot = new ArrayList<>(liveList);
            }
            if (snapshot.isEmpty()) {
                return new ReplaceResult(false, 0, 0, 0, false, "empty-list");
            }

            List<Object> updated = new ArrayList<>(snapshot.size());
            int replacedCount = 0;
            int alreadyWrappedCount = 0;

            for (Object elem : snapshot) {
                if (elem != null && isManagedProxy(elem)) {
                    alreadyWrappedCount++;
                    updated.add(elem);
                    continue;
                }
                if (elem != null && matcher.test(elem)) {
                    Object wrapped = wrapper.apply(elem);
                    if (wrapped != null && wrapped != elem) {
                        updated.add(wrapped);
                        replacedCount++;
                        continue;
                    }
                }
                updated.add(elem);
            }

            if (replacedCount == 0) {
                boolean idempotentOk = alreadyWrappedCount > 0;
                return new ReplaceResult(
                        idempotentOk,
                        0,
                        alreadyWrappedCount,
                        snapshot.size(),
                        raw instanceof CopyOnWriteArrayList,
                        idempotentOk ? "already-wrapped" : "no-matching-elements"
                );
            }

            if (listField.getType().isAssignableFrom(CopyOnWriteArrayList.class)) {
                try {
                    CopyOnWriteArrayList<Object> cowList = new CopyOnWriteArrayList<>(updated);
                    listField.set(owner, cowList);
                    return new ReplaceResult(
                            true,
                            replacedCount,
                            alreadyWrappedCount,
                            updated.size(),
                            true,
                            "swapped-cow-list"
                    );
                } catch (Throwable ignored) {
                    // Fall through to in-place slot update if field assignment is rejected.
                }
            }

            synchronized (liveList) {
                int inPlaceCount = 0;
                for (int i = 0; i < liveList.size(); i++) {
                    Object elem = liveList.get(i);
                    if (elem == null || isManagedProxy(elem)) {
                        continue;
                    }
                    if (matcher.test(elem)) {
                        Object wrapped = wrapper.apply(elem);
                        if (wrapped != null && wrapped != elem) {
                            liveList.set(i, wrapped);
                            inPlaceCount++;
                        }
                    }
                }
                return new ReplaceResult(
                        inPlaceCount > 0,
                        inPlaceCount,
                        alreadyWrappedCount,
                        liveList.size(),
                        false,
                        inPlaceCount > 0 ? "in-place-set-fallback" : "in-place-no-match"
                );
            }
        } catch (Throwable t) {
            return new ReplaceResult(
                    false, 0, 0, 0, false, t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    /**
     * Atomically appends {@code element} into a {@link List} field using a new
     * {@link CopyOnWriteArrayList} if no existing element satisfies {@code duplicateCheck}.
     */
    @SuppressWarnings("unchecked")
    public static ReplaceResult appendWithCopyOnWriteList(
            Object owner,
            Field listField,
            Object element,
            Predicate<Object> duplicateCheck
    ) {
        boolean isStatic = listField != null && Modifier.isStatic(listField.getModifiers());
        if ((owner == null && !isStatic) || listField == null || element == null) {
            return new ReplaceResult(false, 0, 0, 0, false, "invalid-arguments");
        }
        try {
            listField.setAccessible(true);
            Object raw = listField.get(isStatic ? null : owner);
            if (!(raw instanceof List)) {
                return new ReplaceResult(false, 0, 0, 0, false, "field-not-list");
            }
            List<Object> liveList = (List<Object>) raw;
            List<Object> snapshot;
            synchronized (liveList) {
                snapshot = new ArrayList<>(liveList);
            }
            for (Object existing : snapshot) {
                if (existing == element || (duplicateCheck != null && existing != null && duplicateCheck.test(existing))) {
                    return new ReplaceResult(
                            true, 0, 1, snapshot.size(), raw instanceof CopyOnWriteArrayList, "already-present");
                }
            }
            List<Object> updated = new ArrayList<>(snapshot.size() + 1);
            updated.addAll(snapshot);
            updated.add(element);

            if (listField.getType().isAssignableFrom(CopyOnWriteArrayList.class)) {
                try {
                    CopyOnWriteArrayList<Object> cowList = new CopyOnWriteArrayList<>(updated);
                    listField.set(isStatic ? null : owner, cowList);
                    return new ReplaceResult(true, 1, 0, updated.size(), true, "appended-cow-list");
                } catch (Throwable ignored) {
                    // Fall through to in-place append (e.g. final static CopyOnWriteArrayList).
                }
            }
            if (listField.getType().isAssignableFrom(ArrayList.class)) {
                try {
                    listField.set(isStatic ? null : owner, updated);
                    return new ReplaceResult(true, 1, 0, updated.size(), false, "appended-array-list");
                } catch (Throwable ignored) {
                    // Fall through to in-place append.
                }
            }
            try {
                synchronized (liveList) {
                    liveList.add(element);
                    return new ReplaceResult(
                            true, 1, 0, liveList.size(), raw instanceof CopyOnWriteArrayList, "appended-in-place");
                }
            } catch (Throwable ignored) {
            }
            return new ReplaceResult(false, 0, 0, snapshot.size(), false, "field-type-not-cow-compatible");
        } catch (Throwable t) {
            return new ReplaceResult(
                    false, 0, 0, 0, false, t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    /**
     * Convenience wrapper to return an unmodifiable view of a list field snapshot.
     */
    @SuppressWarnings("unchecked")
    public static List<Object> snapshotListField(Object owner, Field listField) {
        boolean isStatic = listField != null && Modifier.isStatic(listField.getModifiers());
        if ((owner == null && !isStatic) || listField == null) {
            return Collections.emptyList();
        }
        try {
            listField.setAccessible(true);
            Object raw = listField.get(isStatic ? null : owner);
            if (!(raw instanceof List)) {
                return Collections.emptyList();
            }
            List<Object> list = (List<Object>) raw;
            synchronized (list) {
                return Collections.unmodifiableList(new ArrayList<>(list));
            }
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }
}
