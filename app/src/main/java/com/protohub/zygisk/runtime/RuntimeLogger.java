package com.protohub.zygisk.runtime;

import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded in-memory ring-buffer logger with Android Logcat forwarding.
 *
 * <p>Memory usage is strictly bounded by both maximum entry count and maximum per-line character
 * length, ensuring predictable heap footprint inside host processes. Both a shared default instance
 * (via static methods) and isolated instances (for testing or scoped subsystems) are supported.
 */
public final class RuntimeLogger {

    public interface Listener {
        void onLogAppended(String line);
    }

    public static final String DEFAULT_TAG = "ProtoHubZygisk";
    public static final int DEFAULT_CAPACITY = 512;
    public static final int DEFAULT_MAX_LINE_LENGTH = 1024;

    private static final RuntimeLogger DEFAULT =
            new RuntimeLogger(DEFAULT_TAG, DEFAULT_CAPACITY, DEFAULT_MAX_LINE_LENGTH);

    private static final ThreadLocal<SimpleDateFormat> TIME_FMT =
            ThreadLocal.withInitial(() -> {
                SimpleDateFormat fmt = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
                fmt.setTimeZone(TimeZone.getDefault());
                return fmt;
            });

    private final String tag;
    private final int capacity;
    private final int maxLineLength;
    private final ArrayDeque<String> ring;
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final AtomicLong totalRecorded = new AtomicLong(0L);
    private final AtomicLong overwrittenCount = new AtomicLong(0L);
    private volatile boolean verbose = true;

    public RuntimeLogger(String tag, int capacity, int maxLineLength) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive: " + capacity);
        }
        if (maxLineLength <= 0) {
            throw new IllegalArgumentException("maxLineLength must be positive: " + maxLineLength);
        }
        this.tag = (tag != null && !tag.isEmpty()) ? tag : DEFAULT_TAG;
        this.capacity = capacity;
        this.maxLineLength = maxLineLength;
        this.ring = new ArrayDeque<>(capacity);
    }

    public static RuntimeLogger getDefault() {
        return DEFAULT;
    }

    public static void configure(boolean verboseEnabled) {
        DEFAULT.setVerbose(verboseEnabled);
    }

    public static void d(String msg) {
        DEFAULT.debug(msg);
    }

    public static void i(String msg) {
        DEFAULT.info(msg);
    }

    public static void w(String msg) {
        DEFAULT.warn(msg, null);
    }

    public static void w(String msg, Throwable t) {
        DEFAULT.warn(msg, t);
    }

    public static void e(String msg, Throwable t) {
        DEFAULT.error(msg, t);
    }

    public static List<String> snapshot() {
        return DEFAULT.snapshotLines();
    }

    public static List<String> snapshotTail(int maxLines) {
        return DEFAULT.snapshotTailLines(maxLines);
    }

    public static void clear() {
        DEFAULT.clearBuffer();
    }

    public void setVerbose(boolean verboseEnabled) {
        this.verbose = verboseEnabled;
    }

    public boolean isVerbose() {
        return verbose;
    }

    public int getCapacity() {
        return capacity;
    }

    public int getMaxLineLength() {
        return maxLineLength;
    }

    public long getTotalRecordedCount() {
        return totalRecorded.get();
    }

    public long getOverwrittenCount() {
        return overwrittenCount.get();
    }

    public void addListener(Listener listener) {
        if (listener != null) {
            listeners.addIfAbsent(listener);
        }
    }

    public void removeListener(Listener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    public void debug(String msg) {
        if (!verbose) {
            return;
        }
        logInternal(Log.DEBUG, "D", msg, null);
    }

    public void info(String msg) {
        logInternal(Log.INFO, "I", msg, null);
    }

    public void warn(String msg) {
        logInternal(Log.WARN, "W", msg, null);
    }

    public void warn(String msg, Throwable t) {
        logInternal(Log.WARN, "W", msg, t);
    }

    public void error(String msg, Throwable t) {
        logInternal(Log.ERROR, "E", msg, t);
    }

    public int size() {
        synchronized (ring) {
            return ring.size();
        }
    }

    public List<String> snapshotLines() {
        synchronized (ring) {
            return Collections.unmodifiableList(new ArrayList<>(ring));
        }
    }

    public List<String> snapshotTailLines(int maxLines) {
        if (maxLines <= 0) {
            return Collections.emptyList();
        }
        synchronized (ring) {
            int currentSize = ring.size();
            if (currentSize == 0) {
                return Collections.emptyList();
            }
            int take = Math.min(maxLines, currentSize);
            ArrayList<String> out = new ArrayList<>(take);
            Iterator<String> desc = ring.descendingIterator();
            while (desc.hasNext() && out.size() < take) {
                out.add(desc.next());
            }
            Collections.reverse(out);
            return Collections.unmodifiableList(out);
        }
    }

    public void clearBuffer() {
        synchronized (ring) {
            ring.clear();
        }
    }

    private void logInternal(int priority, String level, String msg, Throwable t) {
        String safeMsg = msg != null ? msg : "";
        forwardToLogcat(priority, safeMsg, t);

        String ts = formatTimestamp();
        String suffix = (t != null)
                ? " (" + t.getClass().getSimpleName() + ": " + t.getMessage() + ")"
                : "";
        String formatted = truncate(ts + " [" + level + "] " + safeMsg + suffix);

        totalRecorded.incrementAndGet();
        synchronized (ring) {
            if (ring.size() >= capacity) {
                ring.removeFirst();
                overwrittenCount.incrementAndGet();
            }
            ring.addLast(formatted);
        }

        for (Listener listener : listeners) {
            try {
                listener.onLogAppended(formatted);
            } catch (Throwable ignored) {
            }
        }
    }

    private String truncate(String line) {
        if (line.length() <= maxLineLength) {
            return line;
        }
        if (maxLineLength <= 3) {
            return line.substring(0, maxLineLength);
        }
        return line.substring(0, maxLineLength - 3) + "...";
    }

    private String formatTimestamp() {
        try {
            SimpleDateFormat fmt = TIME_FMT.get();
            TimeZone tz = TimeZone.getDefault();
            if (tz != null && !tz.equals(fmt.getTimeZone())) {
                fmt.setTimeZone(tz);
            }
            return fmt.format(new Date());
        } catch (Throwable ignored) {
            return "--:--:--.---";
        }
    }

    private void forwardToLogcat(int priority, String message, Throwable t) {
        try {
            if (t != null) {
                Log.println(priority, tag, message + "\n" + Log.getStackTraceString(t));
            } else {
                Log.println(priority, tag, message);
            }
        } catch (Throwable ignored) {
            // Safe no-op on non-Android JVM unit test environments.
        }
    }
}
