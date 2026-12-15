package com.aha.zygisk.bridge;

import com.aha.zygisk.capture.EndpointNormalizer;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
        RPC_QUEUE,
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

    private static final int MAX_HOST_AFFINITY_ENTRIES = 128;

    private static final class WeakSlot {
        final String tag;
        final WeakReference<Object> ref;
        int interceptorCount;

        WeakSlot(String tag, Object instance) {
            this.tag = tag;
            this.ref = new WeakReference<>(instance);
            this.interceptorCount = 0;
        }
    }

    private final Object lock = new Object();
    private final Map<ClientType, List<WeakSlot>> slotsByType = new EnumMap<>(ClientType.class);
    private final LinkedHashMap<String, WeakReference<Object>> okHttpHostAffinity =
            new LinkedHashMap<String, WeakReference<Object>>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, WeakReference<Object>> eldest) {
                    return size() > MAX_HOST_AFFINITY_ENTRIES;
                }
            };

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

    /**
     * Records the observed interceptor count on a registered client so host-bridge execution can
     * prefer API clients carrying host signing interceptors over bare image/push clients.
     */
    public void recordInterceptorCount(ClientType type, Object client, int count) {
        if (type == null || client == null || count < 0) {
            return;
        }
        synchronized (lock) {
            List<WeakSlot> list = slotsByType.get(type);
            if (list == null) return;
            pruneClearedLocked(list);
            for (WeakSlot slot : list) {
                if (slot.ref.get() == client) {
                    slot.interceptorCount = count;
                    return;
                }
            }
        }
    }

    /**
     * Records that {@code client} recently handled traffic for {@code host} (weakly referenced).
     */
    public void recordHostAffinity(String host, Object client) {
        if (host == null || host.isEmpty() || client == null) {
            return;
        }
        String normHost = host.trim().toLowerCase(Locale.US);
        if (normHost.isEmpty()) {
            return;
        }
        synchronized (lock) {
            WeakReference<Object> existing = okHttpHostAffinity.get(normHost);
            if (existing != null && existing.get() == client) {
                return;
            }
            okHttpHostAffinity.put(normHost, new WeakReference<>(client));
        }
    }

    /**
     * Resolves the best live client for {@code url}:
     * <ol>
     *   <li>If {@code tag} is explicitly provided, uses {@link #getByTag};</li>
     *   <li>For {@link ClientType#OKHTTP}, prefers the live client with exact host or parent-domain
     *       affinity for {@code url};</li>
     *   <li>Falls back to the live client with the highest recorded interceptor count, then
     *       {@link #getPrimary}.</li>
     * </ol>
     */
    public Object resolveBestClientForUrl(ClientType type, String tag, String url) {
        if (type == null) {
            return null;
        }
        if (tag != null && !tag.isEmpty()) {
            return getByTag(type, tag);
        }
        synchronized (lock) {
            if (type == ClientType.OKHTTP && url != null && !url.isEmpty()) {
                String targetHost = EndpointNormalizer.parseUrl(url).host;
                if (!targetHost.isEmpty()) {
                    Object exact = lookupLiveAffinityLocked(targetHost);
                    if (exact != null) {
                        return exact;
                    }
                    String targetDomain = extractRegistrableSuffix(targetHost);
                    if (!targetDomain.isEmpty()) {
                        Object bestDomainClient = null;
                        int bestDomainInterceptors = -1;
                        for (Map.Entry<String, WeakReference<Object>> e : okHttpHostAffinity.entrySet()) {
                            Object live = e.getValue() != null ? e.getValue().get() : null;
                            if (live != null && targetDomain.equals(extractRegistrableSuffix(e.getKey()))) {
                                int cnt = getInterceptorCountLocked(type, live);
                                if (bestDomainClient == null || cnt > bestDomainInterceptors) {
                                    bestDomainClient = live;
                                    bestDomainInterceptors = cnt;
                                }
                            }
                        }
                        if (bestDomainClient != null) {
                            int globalMax = getMaxInterceptorCountLocked(type);
                            // Avoid picking a bare telemetry/HTTPDNS sibling client (e.g. 1-2 interceptors)
                            // over the main signing API client (e.g. 44 interceptors) on parent-domain fallback!
                            if (bestDomainInterceptors * 2 >= globalMax) {
                                return bestDomainClient;
                            }
                        }
                    }
                }
            }

            List<WeakSlot> list = slotsByType.get(type);
            if (list == null) {
                return null;
            }
            pruneClearedLocked(list);
            Object best = null;
            int bestInterceptors = -1;
            for (WeakSlot slot : list) {
                Object live = slot.ref.get();
                if (live != null && slot.interceptorCount > bestInterceptors) {
                    best = live;
                    bestInterceptors = slot.interceptorCount;
                }
            }
            return best;
        }
    }

    private Object lookupLiveAffinityLocked(String host) {
        WeakReference<Object> ref = okHttpHostAffinity.get(host);
        if (ref == null) return null;
        Object live = ref.get();
        if (live == null) {
            okHttpHostAffinity.remove(host);
        }
        return live;
    }

    private int getInterceptorCountLocked(ClientType type, Object client) {
        if (type == null || client == null) return 0;
        List<WeakSlot> list = slotsByType.get(type);
        if (list == null) return 0;
        for (WeakSlot slot : list) {
            if (slot.ref.get() == client) {
                return slot.interceptorCount;
            }
        }
        return 0;
    }

    private int getMaxInterceptorCountLocked(ClientType type) {
        if (type == null) return 0;
        List<WeakSlot> list = slotsByType.get(type);
        if (list == null) return 0;
        int max = 0;
        for (WeakSlot slot : list) {
            if (slot.ref.get() != null && slot.interceptorCount > max) {
                max = slot.interceptorCount;
            }
        }
        return max;
    }

    private static String extractRegistrableSuffix(String host) {
        if (host == null || host.isEmpty()) return "";
        int lastDot = host.lastIndexOf('.');
        if (lastDot <= 0) return host;
        int prevDot = host.lastIndexOf('.', lastDot - 1);
        return prevDot >= 0 ? host.substring(prevDot + 1) : host;
    }

    public void clear() {
        synchronized (lock) {
            for (List<WeakSlot> list : slotsByType.values()) {
                list.clear();
            }
            okHttpHostAffinity.clear();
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
