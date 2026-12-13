package com.protohub.zygisk.runtime;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;

/**
 * Thread-safe, weak-reference set using object identity ({@code ==} and
 * {@link System#identityHashCode(Object)}) semantics.
 *
 * <p>Allows probes and runtime trackers to remember already-attached host instances without
 * preventing the garbage collector from reclaiming rebuilt or short-lived host objects.
 */
public final class WeakIdentitySet<T> {

    private static final class IdentityKey<T> extends WeakReference<T> {
        private final int identityHash;

        IdentityKey(T referent, ReferenceQueue<T> queue) {
            super(referent, queue);
            this.identityHash = System.identityHashCode(referent);
        }

        @Override
        public int hashCode() {
            return identityHash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof IdentityKey<?>)) {
                return false;
            }
            Object mine = this.get();
            Object theirs = ((IdentityKey<?>) obj).get();
            return mine != null && mine == theirs;
        }
    }

    private final Object lock = new Object();
    private final ReferenceQueue<T> queue = new ReferenceQueue<>();
    private final Set<IdentityKey<T>> keys = new HashSet<>();

    /**
     * Adds {@code item} by weak object identity.
     *
     * @return {@code true} if {@code item} is non-null and was not already tracked.
     */
    public boolean add(T item) {
        if (item == null) {
            return false;
        }
        synchronized (lock) {
            expungeStaleLocked();
            IdentityKey<T> lookup = new IdentityKey<>(item, null);
            if (keys.contains(lookup)) {
                return false;
            }
            keys.add(new IdentityKey<>(item, queue));
            return true;
        }
    }

    /**
     * Returns {@code true} if the exact instance {@code item} is currently tracked and alive.
     */
    public boolean contains(T item) {
        if (item == null) {
            return false;
        }
        synchronized (lock) {
            expungeStaleLocked();
            return keys.contains(new IdentityKey<>(item, null));
        }
    }

    /**
     * Removes {@code item} by object identity.
     */
    public boolean remove(T item) {
        if (item == null) {
            return false;
        }
        synchronized (lock) {
            expungeStaleLocked();
            return keys.remove(new IdentityKey<>(item, null));
        }
    }

    /**
     * Returns the exact number of currently live (non-cleared) tracked instances, pruning any
     * cleared weak references first.
     */
    public int size() {
        synchronized (lock) {
            expungeStaleLocked();
            Iterator<IdentityKey<T>> it = keys.iterator();
            while (it.hasNext()) {
                if (it.next().get() == null) {
                    it.remove();
                }
            }
            return keys.size();
        }
    }

    public void clear() {
        synchronized (lock) {
            keys.clear();
            while (queue.poll() != null) {
                // drain queue
            }
        }
    }

    private void expungeStaleLocked() {
        Reference<? extends T> ref;
        while ((ref = queue.poll()) != null) {
            keys.remove(ref);
        }
    }
}
