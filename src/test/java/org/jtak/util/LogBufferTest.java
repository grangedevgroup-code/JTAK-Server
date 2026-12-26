package org.jtak.util;

import java.util.List;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The recent log lines shown on the dashboard. */
class LogBufferTest {
    private final LogBuffer buffer = new LogBuffer(3);

    private void log(Level level, String logger, String message, Throwable thrown) {
        LogRecord r = new LogRecord(level, message);
        r.setLoggerName(logger);
        r.setThrown(thrown);
        buffer.publish(r);
    }

    private List<String> shown(long after, int limit) {
        return buffer.since(after, limit).stream().map(l -> l.get("source") + " " + l.get("message")).toList();
    }

    @Test
    void theNewestLinesAreKept() {
        for (int n = 1; n <= 5; n++) {
            log(Level.INFO, "org.jtak.Server", "line " + n, null);
        }
        buffer.flush();
        buffer.close();
        assertEquals(List.of("Server line 3", "Server line 4", "Server line 5"), shown(0, 10));
        assertEquals(List.of("Server line 5"), shown(4, 10));
        assertEquals(List.of("Server line 4", "Server line 5"), shown(0, 2));
    }

    @Test
    void theSourceAndTheErrorAreShown() {
        log(Level.FINE, "org.jtak.Server", "too detailed", null);
        log(Level.WARNING, null, "no logger", null);
        log(Level.SEVERE, "main", "failed", new IllegalStateException("why"));
        assertEquals(List.of(" no logger", "main failed: java.lang.IllegalStateException: why"), shown(0, 10));
    }
}
