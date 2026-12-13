package com.protohub.zygisk.capture;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Lightweight foreground Activity tracker using {@link Application.ActivityLifecycleCallbacks}.
 *
 * <p>Performs zero View hierarchy traversal on the main thread; records only the active Activity
 * class name and transition timestamp so captured requests carry lightweight UI context.
 */
public final class PageContextTracker implements Application.ActivityLifecycleCallbacks {

    public static final class PageSnapshot {
        public final String activityName;
        public final long offsetMs;

        public PageSnapshot(String activityName, long offsetMs) {
            this.activityName = activityName != null ? activityName : "";
            this.offsetMs = offsetMs;
        }
    }

    private final AtomicReference<Application> attachedApp = new AtomicReference<>();
    private volatile String currentActivityName = "";
    private volatile long lastTransitionMs = 0L;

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
    }

    public void recordActivityResumed(String activityClassName, long timestampMs) {
        if (activityClassName != null && !activityClassName.isEmpty()) {
            this.currentActivityName = activityClassName;
            this.lastTransitionMs = timestampMs;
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
        if (activity != null && (currentActivityName == null || currentActivityName.isEmpty())) {
            recordActivityResumed(activity.getClass().getName(), System.currentTimeMillis());
        }
    }

    @Override
    public void onActivityStarted(Activity activity) {}

    @Override
    public void onActivityResumed(Activity activity) {
        if (activity != null) {
            recordActivityResumed(activity.getClass().getName(), System.currentTimeMillis());
        }
    }

    @Override
    public void onActivityPaused(Activity activity) {}

    @Override
    public void onActivityStopped(Activity activity) {}

    @Override
    public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}

    @Override
    public void onActivityDestroyed(Activity activity) {}
}
