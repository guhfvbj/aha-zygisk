package com.aha.zygisk.capture;

import android.content.Context;

import com.aha.zygisk.runtime.RuntimeLogger;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Non-blocking bounded-queue asynchronous NDJSON ({@code .jsonl}) rotating file writer.
 *
 * <p>Design properties:
 * <ul>
 *   <li>Single daemon consumer thread that sleeps on {@link ArrayBlockingQueue#take()} when idle
 *       (zero busy-polling, zero WakeLock);</li>
 *   <li>Hard per-shard size cap and total directory byte/file quotas with automatic oldest-shard
 *       eviction;</li>
 *   <li>Writes into the host application's private external/internal directory so no extra
 *       storage permission is required.</li>
 * </ul>
 */
public final class RotatingNdjsonWriter implements CaptureSink {

    public static final String DEFAULT_SUBDIR = "aha_captures";
    public static final int DEFAULT_QUEUE_CAPACITY = 256;
    public static final long DEFAULT_MAX_FILE_BYTES = 512L * 1024L;
    public static final long DEFAULT_MAX_TOTAL_BYTES = 8L * 1024L * 1024L;
    public static final int DEFAULT_MAX_FILES = 32;

    private static final Object STOP_SENTINEL = new Object();

    private static final class FlushToken {
        final CountDownLatch latch = new CountDownLatch(1);
    }

    private final File outputDir;
    private final String processTag;
    private final long maxFileBytes;
    private final long maxTotalBytes;
    private final int maxFiles;
    private final ArrayBlockingQueue<Object> queue;
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicLong writtenRecords = new AtomicLong(0L);
    private final AtomicLong droppedQueueFull = new AtomicLong(0L);
    private final AtomicLong rotatedFiles = new AtomicLong(0L);
    private final AtomicLong evictedFiles = new AtomicLong(0L);
    private final AtomicLong shardSeq = new AtomicLong(0L);

    private volatile Thread workerThread;
    private File activeFile;
    private OutputStream activeStream;
    private long activeFileBytes = 0L;

    public RotatingNdjsonWriter(
            File outputDir,
            int queueCapacity,
            long maxFileBytes,
            long maxTotalBytes,
            int maxFiles
    ) {
        this(outputDir, queueCapacity, maxFileBytes, maxTotalBytes, maxFiles, "");
    }

    public RotatingNdjsonWriter(
            File outputDir,
            int queueCapacity,
            long maxFileBytes,
            long maxTotalBytes,
            int maxFiles,
            String processTag
    ) {
        if (outputDir == null) {
            throw new IllegalArgumentException("outputDir must not be null");
        }
        this.outputDir = outputDir;
        this.processTag = sanitizeProcessTag(processTag);
        this.maxFileBytes = Math.max(256L, maxFileBytes);
        this.maxTotalBytes = Math.max(this.maxFileBytes, maxTotalBytes);
        this.maxFiles = Math.max(2, maxFiles);
        this.queue = new ArrayBlockingQueue<>(Math.max(8, queueCapacity));
    }

    /**
     * Derives a filesystem-safe shard tag from an Android process name.
     * Returns an empty string for the main process (preserving {@code capture-<ts>-<seq>.jsonl})
     * and the sanitized suffix (e.g. {@code appbrand1}, {@code tools}) for child processes.
     */
    public static String extractProcessTag(String processName) {
        if (processName == null || processName.isEmpty()) {
            return "";
        }
        int colon = processName.indexOf(':');
        if (colon < 0 || colon + 1 >= processName.length()) {
            return "";
        }
        return sanitizeProcessTag(processName.substring(colon + 1));
    }

    public static String sanitizeProcessTag(String rawTag) {
        if (rawTag == null) {
            return "";
        }
        String trimmed = rawTag.trim();
        if (trimmed.isEmpty() || "main".equalsIgnoreCase(trimmed)) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(trimmed.length(), 32));
        for (int i = 0; i < trimmed.length() && sb.length() < 32; i++) {
            char c = trimmed.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '.') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        String clean = sb.toString();
        return "main".equalsIgnoreCase(clean) ? "" : clean;
    }

    public static File resolveDefaultCaptureDir(Context appContext) {
        if (appContext == null) {
            return null;
        }
        try {
            File ext = appContext.getExternalFilesDir(DEFAULT_SUBDIR);
            if (ext != null && (ext.exists() || ext.mkdirs())) {
                return ext;
            }
        } catch (Throwable ignored) {
        }
        try {
            File internal = new File(appContext.getFilesDir(), DEFAULT_SUBDIR);
            if (internal.exists() || internal.mkdirs()) {
                return internal;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static RotatingNdjsonWriter createForContext(Context appContext) {
        return createForContext(appContext, "");
    }

    public static RotatingNdjsonWriter createForContext(Context appContext, String processName) {
        File dir = resolveDefaultCaptureDir(appContext);
        if (dir == null) {
            RuntimeLogger.w("RotatingNdjsonWriter could not resolve capture directory");
            return null;
        }
        String tag = extractProcessTag(processName);
        RuntimeLogger.i("RotatingNdjsonWriter output dir: " + dir.getAbsolutePath()
                + (tag.isEmpty() ? "" : (" (processTag=" + tag + ")")));
        return new RotatingNdjsonWriter(
                dir,
                DEFAULT_QUEUE_CAPACITY,
                DEFAULT_MAX_FILE_BYTES,
                DEFAULT_MAX_TOTAL_BYTES,
                DEFAULT_MAX_FILES,
                tag
        );
    }

    public String getProcessTag() {
        return processTag;
    }

    public File getOutputDir() {
        return outputDir;
    }

    public long getWrittenRecords() {
        return writtenRecords.get();
    }

    public long getDroppedQueueFull() {
        return droppedQueueFull.get();
    }

    public long getRotatedFiles() {
        return rotatedFiles.get();
    }

    public long getEvictedFiles() {
        return evictedFiles.get();
    }

    @Override
    public boolean offer(CaptureRecord record) {
        if (record == null || closed.get()) {
            return false;
        }
        ensureStarted();
        if (!queue.offer(record)) {
            droppedQueueFull.incrementAndGet();
            return false;
        }
        return true;
    }

    @Override
    public void flush(long timeoutMs) {
        if (!started.get() || closed.get()) {
            return;
        }
        FlushToken token = new FlushToken();
        try {
            if (queue.offer(token, Math.max(50L, timeoutMs), TimeUnit.MILLISECONDS)) {
                token.latch.await(Math.max(50L, timeoutMs), TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        Thread t = workerThread;
        if (t == null) {
            return;
        }
        if (!queue.offer(STOP_SENTINEL)) {
            t.interrupt();
        }
        try {
            t.join(2000L);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private void ensureStarted() {
        if (started.compareAndSet(false, true)) {
            Thread t = new Thread(this::runWriterLoop, "aha-ndjson-writer");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            workerThread = t;
            t.start();
        }
    }

    private void runWriterLoop() {
        List<Object> batch = new ArrayList<>(32);
        try {
            if (!outputDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                outputDir.mkdirs();
            }
            boolean running = true;
            while (running) {
                Object first;
                try {
                    first = queue.take();
                } catch (InterruptedException ie) {
                    running = false;
                    queue.drainTo(batch);
                    processBatch(batch);
                    batch.clear();
                    break;
                }
                batch.add(first);
                queue.drainTo(batch, 31);
                running = processBatch(batch);
                batch.clear();
            }
        } catch (Throwable t) {
            RuntimeLogger.w("RotatingNdjsonWriter loop stopped", t);
        } finally {
            closeActiveStream();
        }
    }

    private boolean processBatch(List<Object> batch) {
        boolean keepRunning = true;
        boolean wroteAny = false;
        List<FlushToken> flushes = null;

        for (Object item : batch) {
            if (item == STOP_SENTINEL) {
                keepRunning = false;
            } else if (item instanceof FlushToken) {
                if (flushes == null) {
                    flushes = new ArrayList<>(2);
                }
                flushes.add((FlushToken) item);
            } else if (item instanceof CaptureRecord) {
                if (writeRecord((CaptureRecord) item)) {
                    wroteAny = true;
                }
            }
        }

        if (wroteAny || flushes != null) {
            flushActiveStream();
        }
        if (flushes != null) {
            for (FlushToken token : flushes) {
                token.latch.countDown();
            }
        }
        return keepRunning;
    }

    private boolean writeRecord(CaptureRecord record) {
        try {
            byte[] payload = (record.toJsonLine() + "\n").getBytes(StandardCharsets.UTF_8);
            if (activeStream != null && activeFileBytes > 0L && (activeFileBytes + payload.length) > maxFileBytes) {
                closeActiveStream();
                enforceDiskQuotas();
            }
            if (activeStream == null) {
                openNewShard();
            }
            if (activeStream == null) {
                return false;
            }
            activeStream.write(payload);
            activeFileBytes += payload.length;
            writtenRecords.incrementAndGet();
            if (activeFileBytes >= maxFileBytes) {
                closeActiveStream();
                enforceDiskQuotas();
            }
            return true;
        } catch (Throwable t) {
            RuntimeLogger.w("RotatingNdjsonWriter write failed", t);
            closeActiveStream();
            return false;
        }
    }

    private void openNewShard() {
        try {
            if (!outputDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                outputDir.mkdirs();
            }
            long seq = shardSeq.incrementAndGet();
            String name = processTag.isEmpty()
                    ? String.format(Locale.US, "capture-%013d-%04d.jsonl", System.currentTimeMillis(), seq)
                    : String.format(Locale.US, "capture-%s-%013d-%04d.jsonl", processTag, System.currentTimeMillis(), seq);
            File shard = new File(outputDir, name);
            activeFile = shard;
            activeStream = new BufferedOutputStream(new FileOutputStream(shard, true), 8192);
            activeFileBytes = shard.length();
            rotatedFiles.incrementAndGet();
            enforceDiskQuotas();
        } catch (Throwable t) {
            RuntimeLogger.w("RotatingNdjsonWriter openNewShard failed", t);
            activeFile = null;
            activeStream = null;
            activeFileBytes = 0L;
        }
    }

    private void flushActiveStream() {
        OutputStream out = activeStream;
        if (out != null) {
            try {
                out.flush();
            } catch (Throwable ignored) {
            }
        }
    }

    private void closeActiveStream() {
        OutputStream out = activeStream;
        activeStream = null;
        activeFile = null;
        activeFileBytes = 0L;
        if (out != null) {
            try {
                out.flush();
                out.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private void enforceDiskQuotas() {
        File[] files = outputDir.listFiles((dir, name) -> name.startsWith("capture-") && name.endsWith(".jsonl"));
        if (files == null || files.length == 0) {
            return;
        }
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).thenComparing(File::getName));
        long totalBytes = 0L;
        for (File f : files) {
            totalBytes += f.length();
        }
        int remainingCount = files.length;
        for (File f : files) {
            if (totalBytes <= maxTotalBytes && remainingCount <= maxFiles) {
                break;
            }
            if (activeFile != null && activeFile.equals(f)) {
                continue;
            }
            long len = f.length();
            if (f.delete()) {
                totalBytes -= len;
                remainingCount--;
                evictedFiles.incrementAndGet();
            }
        }
    }
}
