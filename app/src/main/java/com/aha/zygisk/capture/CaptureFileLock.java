package com.aha.zygisk.capture;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lightweight, strictly fail-open cross-process and intra-JVM file lock helper built on
 * {@link FileChannel#tryLock()}.
 *
 * <p>Serializes intra-JVM callers on a per-canonical-path mutex before acquiring the OS-level
 * advisory lock so concurrent instances within the same JVM (or unit tests) never throw
 * {@link java.nio.channels.OverlappingFileLockException}, while separate Android processes
 * coordinate safely on the shared {@code .lock} file.
 */
public final class CaptureFileLock {

    private static final int MAX_ATTEMPTS = 6;
    private static final long RETRY_SLEEP_MS = 15L;
    private static final ConcurrentHashMap<String, Object> JVM_LOCKS = new ConcurrentHashMap<>();

    @FunctionalInterface
    public interface LockedAction<T> {
        T run() throws Throwable;
    }

    private CaptureFileLock() {}

    public static <T> T executeLocked(File lockFile, LockedAction<T> action) throws Throwable {
        if (lockFile == null) {
            return action.run();
        }
        String key = canonicalKey(lockFile);
        Object jvmMutex = JVM_LOCKS.computeIfAbsent(key, k -> new Object());
        synchronized (jvmMutex) {
            RandomAccessFile raf = null;
            FileChannel channel = null;
            FileLock fileLock = null;
            try {
                File parent = lockFile.getParentFile();
                if (parent != null && !parent.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                }
                raf = new RandomAccessFile(lockFile, "rw");
                channel = raf.getChannel();
                for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
                    try {
                        fileLock = channel.tryLock();
                        if (fileLock != null) {
                            break;
                        }
                    } catch (Throwable ignored) {
                        // Fail-open if OS/FUSE rejects advisory locking or lock is contended.
                    }
                    if (attempt + 1 < MAX_ATTEMPTS) {
                        try {
                            Thread.sleep(RETRY_SLEEP_MS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
            } catch (Throwable ignored) {
                // Strictly fail-open: proceed with action even if lock file cannot be opened.
            }

            try {
                return action.run();
            } finally {
                if (fileLock != null) {
                    try {
                        fileLock.release();
                    } catch (Throwable ignored) {
                    }
                }
                if (channel != null) {
                    try {
                        channel.close();
                    } catch (Throwable ignored) {
                    }
                }
                if (raf != null) {
                    try {
                        raf.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    private static String canonicalKey(File file) {
        try {
            return file.getCanonicalPath();
        } catch (Throwable ignored) {
            return file.getAbsolutePath();
        }
    }
}
