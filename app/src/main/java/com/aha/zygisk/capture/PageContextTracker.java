package com.aha.zygisk.capture;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Lightweight foreground Activity tracker using {@link Application.ActivityLifecycleCallbacks}.
 *
 * <p>Performs zero View hierarchy traversal on the main thread; records the active Activity class
 * name, transition timestamp, and a bounded set of weak Activity references so captured requests
 * carry UI context and bounded probe scans can inspect active Activity roots without retaining
 * strong references. Also provides a reflection fallback over {@code ActivityThread.mActivities}
 * to recover Activities created before callback registration.
 */
public final class PageContextTracker implements Application.ActivityLifecycleCallbacks {

    private static final int MAX_TRACKED_ACTIVITIES = 8;
    private static final int MAX_ACTIVITY_THREAD_HARVEST = 16;

    public static final class PageSnapshot {
        public final String activityName;
        public final long offsetMs;

        public PageSnapshot(String activityName, long offsetMs) {
            this.activityName = activityName != null ? activityName : "";
            this.offsetMs = offsetMs;
        }
    }

    private final AtomicReference<Application> attachedApp = new AtomicReference<>();
    private final CopyOnWriteArrayList<WeakReference<Activity>> liveActivityRefs =
            new CopyOnWriteArrayList<>();
    private final Set<String> observedActivityClasses = ConcurrentHashMap.newKeySet();
    private volatile String currentActivityName = "";
    private volatile long lastTransitionMs = 0L;
    private volatile Runnable onNewActivityObserved;
    private volatile Consumer<String> onActivityResumedCallback;

    public void setOnNewActivityObserved(Runnable callback) {
        this.onNewActivityObserved = callback;
    }

    public void setOnActivityResumed(Consumer<String> callback) {
        this.onActivityResumedCallback = callback;
    }

    public void attach(Application application) {
        if (application == null) {
            return;
        }
        Application previous = attachedApp.getAndSet(application);
        if (previous == application) {
            return;
        }
        if (previous != null) {
            try {
                previous.unregisterActivityLifecycleCallbacks(this);
            } catch (Throwable ignored) {
            }
        }
        try {
            application.registerActivityLifecycleCallbacks(this);
        } catch (Throwable ignored) {
        }
    }

    public void detach() {
        Application app = attachedApp.getAndSet(null);
        if (app != null) {
            try {
                app.unregisterActivityLifecycleCallbacks(this);
            } catch (Throwable ignored) {
            }
        }
        liveActivityRefs.clear();
        observedActivityClasses.clear();
    }

    public void recordActivityResumed(String activityClassName, long timestampMs) {
        if (activityClassName != null && !activityClassName.isEmpty()) {
            this.currentActivityName = activityClassName;
            this.lastTransitionMs = timestampMs;
        }
    }

    /**
     * Tracks an Activity weakly for bounded probe root discovery without retaining it across GC.
     */
    public void recordActivityInstance(Activity activity) {
        if (activity == null) {
            return;
        }
        List<WeakReference<Activity>> updated = new ArrayList<>(MAX_TRACKED_ACTIVITIES);
        updated.add(new WeakReference<>(activity));
        for (WeakReference<Activity> ref : liveActivityRefs) {
            if (updated.size() >= MAX_TRACKED_ACTIVITIES) {
                break;
            }
            Activity existing = ref.get();
            if (existing != null && existing != activity) {
                updated.add(ref);
            }
        }
        liveActivityRefs.clear();
        liveActivityRefs.addAll(updated);

        String clsName = activity.getClass().getName();
        if (observedActivityClasses.add(clsName)) {
            Runnable cb = this.onNewActivityObserved;
            if (cb != null) {
                try {
                    cb.run();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * Returns currently live tracked Activities (most recent first) and prunes cleared weak refs.
     */
    public List<Activity> getLiveActivities() {
        List<Activity> result = new ArrayList<>();
        List<WeakReference<Activity>> stale = null;
        for (WeakReference<Activity> ref : liveActivityRefs) {
            Activity act = ref.get();
            if (act == null) {
                if (stale == null) stale = new ArrayList<>();
                stale.add(ref);
                continue;
            }
            boolean usable = true;
            try {
                if (act.isDestroyed()) {
                    usable = false;
                }
            } catch (Throwable ignored) {
            }
            if (usable) {
                result.add(act);
            } else {
                if (stale == null) stale = new ArrayList<>();
                stale.add(ref);
            }
        }
        if (stale != null) {
            liveActivityRefs.removeAll(stale);
        }
        return result;
    }

    /**
     * Recovers live {@link Activity} instances already registered in {@code ActivityThread.mActivities},
     * including Activities created before {@code registerActivityLifecycleCallbacks} attached.
     */
    public static List<Activity> collectLiveActivitiesFromActivityThread() {
        List<Activity> result = new ArrayList<>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("currentActivityThread").invoke(null);
            if (thread == null) {
                return result;
            }
            Field mActivitiesField = at.getDeclaredField("mActivities");
            mActivitiesField.setAccessible(true);
            Object rawMap = mActivitiesField.get(thread);
            if (!(rawMap instanceof Map)) {
                return result;
            }
            List<Object> records;
            synchronized (rawMap) {
                records = new ArrayList<>(((Map<?, ?>) rawMap).values());
            }
            Field activityField = null;
            for (Object record : records) {
                if (result.size() >= MAX_ACTIVITY_THREAD_HARVEST) {
                    break;
                }
                if (record == null) continue;
                if (activityField == null) {
                    activityField = record.getClass().getDeclaredField("activity");
                    activityField.setAccessible(true);
                }
                Object rawAct = activityField.get(record);
                if (rawAct instanceof Activity && seen.add(rawAct)) {
                    Activity act = (Activity) rawAct;
                    boolean usable = true;
                    try {
                        if (act.isDestroyed()) usable = false;
                    } catch (Throwable ignored) {
                    }
                    if (usable) {
                        result.add(act);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return result;
    }

    private void removeActivityInstance(Activity activity) {
        if (activity == null) {
            return;
        }
        List<WeakReference<Activity>> toRemove = null;
        Iterator<WeakReference<Activity>> it = liveActivityRefs.iterator();
        while (it.hasNext()) {
            WeakReference<Activity> ref = it.next();
            Activity existing = ref.get();
            if (existing == null || existing == activity) {
                if (toRemove == null) toRemove = new ArrayList<>();
                toRemove.add(ref);
            }
        }
        if (toRemove != null) {
            liveActivityRefs.removeAll(toRemove);
        }
    }

    public PageSnapshot snapshot(long nowMs) {
        String name = this.currentActivityName;
        long ts = this.lastTransitionMs;
        if (name == null || name.isEmpty() || ts <= 0L) {
            return new PageSnapshot("", -1L);
        }
        long offset = Math.max(0L, nowMs - ts);
        return new PageSnapshot(name, offset);
    }

    public PageSnapshot snapshot() {
        return snapshot(System.currentTimeMillis());
    }

    @Override
    public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
        if (activity != null) {
            recordActivityInstance(activity);
            if (currentActivityName == null || currentActivityName.isEmpty()) {
                recordActivityResumed(activity.getClass().getName(), System.currentTimeMillis());
            }
        }
    }

    @Override
    public void onActivityStarted(Activity activity) {
        if (activity != null) {
            recordActivityInstance(activity);
        }
    }

    @Override
    public void onActivityResumed(Activity activity) {
        if (activity != null) {
            String clsName = activity.getClass().getName();
            recordActivityInstance(activity);
            recordActivityResumed(clsName, System.currentTimeMillis());
            Consumer<String> cb = this.onActivityResumedCallback;
            if (cb != null) {
                try {
                    cb.accept(clsName);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    @Override
    public void onActivityPaused(Activity activity) {}

    @Override
    public void onActivityStopped(Activity activity) {}

    @Override
    public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}

    @Override
    public void onActivityDestroyed(Activity activity) {
        removeActivityInstance(activity);
    }
}
