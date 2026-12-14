package com.aha.zygisk;

import com.aha.zygisk.runtime.RuntimeLogger;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class RuntimeLoggerTest {

    @Test
    public void defaultTagMatchesAhaRuntime() {
        assertEquals("AhaRuntime", RuntimeLogger.DEFAULT_TAG);
    }

    @Test
    public void ringBufferEnforcesCapacityAndOverwritesOldestEntries() {
        RuntimeLogger logger = new RuntimeLogger("TestTag", 4, 256);

        for (int i = 1; i <= 10; i++) {
            logger.info("event-" + i);
        }

        assertEquals(4, logger.size());
        assertEquals(10L, logger.getTotalRecordedCount());
        assertEquals(6L, logger.getOverwrittenCount());

        List<String> lines = logger.snapshotLines();
        assertEquals(4, lines.size());
        assertTrue(lines.get(0).contains("event-7"));
        assertTrue(lines.get(1).contains("event-8"));
        assertTrue(lines.get(2).contains("event-9"));
        assertTrue(lines.get(3).contains("event-10"));

        List<String> tail = logger.snapshotTailLines(2);
        assertEquals(2, tail.size());
        assertTrue(tail.get(0).contains("event-9"));
        assertTrue(tail.get(1).contains("event-10"));
    }

    @Test
    public void verboseFlagFiltersDebugMessagesAndTruncatesLongLines() {
        RuntimeLogger logger = new RuntimeLogger("TestTag", 8, 32);
        logger.setVerbose(false);

        logger.debug("suppressed-debug");
        assertEquals(0, logger.size());
        assertEquals(0L, logger.getTotalRecordedCount());

        logger.setVerbose(true);
        logger.debug("visible-debug");
        logger.info("0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ");

        List<String> lines = logger.snapshotLines();
        assertEquals(2, lines.size());
        assertTrue(lines.get(0).contains("[D] visible-debug"));
        assertEquals(32, lines.get(1).length());
        assertTrue(lines.get(1).endsWith("..."));

        logger.clearBuffer();
        assertEquals(0, logger.size());
        assertTrue(logger.snapshotLines().isEmpty());
    }
}
