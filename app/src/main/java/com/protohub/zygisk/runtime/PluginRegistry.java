package com.protohub.zygisk.runtime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Thread-safe registry and process-name router for {@link HostPlugin} implementations.
 *
 * <p>Preserves registration order and prevents duplicate plugin IDs or duplicate routing matches.
 */
public final class PluginRegistry {

    public static final String WILDCARD_ALL = "*";
    private static final String PACKAGE_WILDCARD_SUFFIX = ":*";

    private final Object lock = new Object();
    private final Map<String, HostPlugin> pluginsById = new LinkedHashMap<>();

    /**
     * Registers a plugin if its ID is valid and not already present.
     *
     * @return {@code true} if registered; {@code false} if {@code plugin} is null, has an empty ID,
     *         or another plugin with the same ID is already registered.
     */
    public boolean register(HostPlugin plugin) {
        if (plugin == null) {
            return false;
        }
        String id = plugin.id();
        if (id == null || id.trim().isEmpty()) {
            return false;
        }
        synchronized (lock) {
            if (pluginsById.containsKey(id)) {
                return false;
            }
            pluginsById.put(id, plugin);
            return true;
        }
    }

    /**
     * Unregisters a plugin by ID.
     *
     * @return the removed plugin, or {@code null} if not found.
     */
    public HostPlugin unregister(String pluginId) {
        if (pluginId == null || pluginId.isEmpty()) {
            return null;
        }
        synchronized (lock) {
            return pluginsById.remove(pluginId);
        }
    }

    public HostPlugin findById(String pluginId) {
        if (pluginId == null || pluginId.isEmpty()) {
            return null;
        }
        synchronized (lock) {
            return pluginsById.get(pluginId);
        }
    }

    public List<HostPlugin> allPlugins() {
        synchronized (lock) {
            return Collections.unmodifiableList(new ArrayList<>(pluginsById.values()));
        }
    }

    public int size() {
        synchronized (lock) {
            return pluginsById.size();
        }
    }

    public void clear() {
        synchronized (lock) {
            pluginsById.clear();
        }
    }

    /**
     * Returns all registered plugins whose {@link HostPlugin#targetProcesses()} matches the given
     * process name, in registration order without duplicates.
     */
    public List<HostPlugin> matchForProcess(String processName) {
        return matchForProcess(processName, AppRuntimeContext.derivePackageName(processName));
    }

    /**
     * Returns all registered plugins matching {@code processName} or {@code packageName}
     * (supporting exact process names, {@code "<package>:*"}, and global {@code "*"}).
     */
    public List<HostPlugin> matchForProcess(String processName, String packageName) {
        String normProc = processName != null ? processName.trim() : "";
        String normPkg = (packageName != null && !packageName.trim().isEmpty())
                ? packageName.trim()
                : AppRuntimeContext.derivePackageName(normProc);
        if (normProc.isEmpty() && normPkg.isEmpty()) {
            return Collections.emptyList();
        }

        List<HostPlugin> snapshot;
        synchronized (lock) {
            snapshot = new ArrayList<>(pluginsById.values());
        }

        List<HostPlugin> matched = new ArrayList<>();
        for (HostPlugin plugin : snapshot) {
            Set<String> targets = plugin.targetProcesses();
            if (targets == null || targets.isEmpty()) {
                continue;
            }
            if (matchesAnyRule(targets, normProc, normPkg)) {
                matched.add(plugin);
            }
        }
        return Collections.unmodifiableList(matched);
    }

    private static boolean matchesAnyRule(Set<String> targets, String processName, String packageName) {
        for (String rawRule : targets) {
            if (rawRule == null) {
                continue;
            }
            String rule = rawRule.trim();
            if (rule.isEmpty()) {
                continue;
            }
            if (WILDCARD_ALL.equals(rule)) {
                return true;
            }
            if (!processName.isEmpty() && rule.equals(processName)) {
                return true;
            }
            if (rule.endsWith(PACKAGE_WILDCARD_SUFFIX) && !packageName.isEmpty()) {
                String prefixPkg = rule.substring(0, rule.length() - PACKAGE_WILDCARD_SUFFIX.length());
                if (prefixPkg.equals(packageName)) {
                    return true;
                }
            }
        }
        return false;
    }
}
