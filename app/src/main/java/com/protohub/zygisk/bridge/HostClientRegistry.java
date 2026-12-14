package com.protohub.zygisk.bridge;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * WeakReference-backed registry of discovered host network clients.
 *
 * <p>Holding only {@link WeakReference} handles ensures the container never prevents host
 * applications from garbage-collecting short-lived or rebuilt network clients.
 */
public final class HostClientRegistry {

    public enum ClientType {
        OKHTTP,
        RETROFIT,
        MTOP,
        TTNET,
        HTTPGROUP,
        CUSTOM
    }

    public static final class ClientEntry {
        public final ClientType type;
        public final String tag;
        public final Object instance;

        ClientEntry(ClientType type, String tag, Object instance) {
            this.type = type;
            this.tag = tag;
            this.instance = instance;
        }
    }

    private static final class WeakSlot {
        final String tag;
        final WeakReference<Object> ref;

        WeakSlot(String tag, Object instance) {
            this.tag = tag;
            this.ref = new WeakReference<>(instance);
        }
    }

    private final Object lock = new Object();
    private final Map<ClientType, List<WeakSlot>> slotsByType = new EnumMap<>(ClientType.class);

    public HostClientRegistry() {
        for (ClientType t : ClientType.values()) {
            slotsByType.put(t, new ArrayList<>());
        }
    }

    /**
     * Registers a host client instance by weak reference, deduplicating by object identity.
     *
     * @return {@code true} if newly registered, {@code false} if null or already tracked.
     */
    public boolean register(ClientType type, String tag, Object client) {
        if (type == null || client == null) {
            return false;
        }
        String safeTag = (tag != null && !tag.isEmpty()) ? tag : "default";
        synchronized (lock) {
            List<WeakSlot> list = slotsByType.get(type);
            if (list == null) {
                return false;
            }
            pruneClearedLocked(list);
            for (WeakSlot slot : list) {
                if (slot.ref.get() == client) {
                    return false;
                }
            }
            list.add(new WeakSlot(safeTag, client));
            return true;
        }
    }

    /**
     * Returns the first still-live client for {@code type}, or {@code null} if none exist.
     */
    public Object getPrimary(ClientType type) {
        if (type == null) {
            return null;
        }
        synchronized (lock) {
            List<WeakSlot> list = slotsByType.get(type);
            if (list == null) {
                return null;
            }
            pruneClearedLocked(list);
            for (WeakSlot slot : list) {
                Object live = slot.ref.get();
                if (live != null) {
                    return live;
                }
            }
            return null;
        }
    }

    /**
     * Returns the first still-live client matching both {@code type} and {@code tag}.
     */
    public Object getByTag(ClientType type, String tag) {
        if (type == null) {
            return null;
        }
        if (tag == null || tag.isEmpty()) {
            return getPrimary(type);
        }
        synchronized (lock) {
            List<WeakSlot> list = slotsByType.get(type);
            if (list == null) {
                return null;
            }
            pruneClearedLocked(list);
            for (WeakSlot slot : list) {
                if (tag.equals(slot.tag)) {
                    Object live = slot.ref.get();
                    if (live != null) {
                        return live;
                    }
                }
            }
            return null;
        }
    }

    /**
     * Returns a snapshot of all currently live clients of {@code type}.
     */
    public List<ClientEntry> getAll(ClientType type) {
        if (type == null) {
            return Collections.emptyList();
        }
        synchronized (lock) {
            List<WeakSlot> list = slotsByType.get(type);
            if (list == null) {
                return Collections.emptyList();
            }
            pruneClearedLocked(list);
            List<ClientEntry> out = new ArrayList<>(list.size());
            for (WeakSlot slot : list) {
                Object live = slot.ref.get();
                if (live != null) {
                    out.add(new ClientEntry(type, slot.tag, live));
                }
            }
            return Collections.unmodifiableList(out);
        }
    }

    public int countAlive(ClientType type) {
        if (type == null) {
            return 0;
        }
        synchronized (lock) {
            List<WeakSlot> list = slotsByType.get(type);
            if (list == null) {
                return 0;
            }
            pruneClearedLocked(list);
            return list.size();
        }
    }

    public int totalAliveCount() {
        synchronized (lock) {
            int total = 0;
            for (List<WeakSlot> list : slotsByType.values()) {
                pruneClearedLocked(list);
                total += list.size();
            }
            return total;
        }
    }

    public void clear() {
        synchronized (lock) {
            for (List<WeakSlot> list : slotsByType.values()) {
                list.clear();
            }
        }
    }

    private static void pruneClearedLocked(List<WeakSlot> list) {
        Iterator<WeakSlot> it = list.iterator();
        while (it.hasNext()) {
            if (it.next().ref.get() == null) {
                it.remove();
            }
        }
    }
}
