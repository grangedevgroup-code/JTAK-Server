package org.jtak.util;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.ErrorManager;
import java.util.logging.Formatter;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** The log file, its older copies and what happens when a copy cannot be made. */
class LogFileTest {
    private static final int LIMIT_BYTES = 10;
    private static final String UNREADABLE = "unreadable";
    @TempDir
    Path dir;
    private final List<String> problems = new ArrayList<>();

    private LogFile open(int keep) throws Exception {
        LogFile log = new LogFile(dir.resolve("logs/app.log"), LIMIT_BYTES, keep);
        log.setFormatter(new Formatter() {
            @Override
            public String format(LogRecord r) {
                if (r.getMessage().equals(UNREADABLE)) {
                    throw new UncheckedIOException(new IOException(UNREADABLE));
                }
                return r.getMessage() + "\n";
            }
        });
        log.setErrorManager(new ErrorManager() {
            @Override
            public synchronized void error(String message, Exception e, int code) {
                problems.add(message);
            }
        });
        return log;
    }

    private static void write(LogFile log, String... lines) {
        for (String line : lines) {
            log.publish(new LogRecord(Level.INFO, line));
        }
    }

    private String read(String name) throws Exception {
        return Files.readString(dir.resolve("logs").resolve(name));
    }

    @Test
    void olderCopiesMoveUpAndTheOldestIsDropped() throws Exception {
        LogFile log = open(2);
        write(log, "aaaaaaaa", "bbbbbbbb", "cccccccc", "a line longer than the whole limit", "d");
        log.close();
        assertEquals("d\n", read("app.log"));
        assertEquals("a line longer than the whole limit\n", read("app.log.1"));
        assertEquals("cccccccc\n", read("app.log.2"));
        assertFalse(Files.exists(dir.resolve("logs/app.log.3")));
    }

    @Test
    void aRestartAddsToTheSameFile() throws Exception {
        LogFile first = open(0);
        write(first, "one");
        first.flush();
        first.close();
        write(first, "after the end");
        first.flush();
        first.close();
        LogFile second = open(0);
        write(second, "two");
        assertEquals("one\ntwo\n", read("app.log"));
        write(second, "three");
        second.setLevel(Level.WARNING);
        write(second, "a detail nobody asked for");
        second.close();
        assertEquals("three\n", read("app.log"), "with no copies kept a full log starts over");
        assertEquals(List.of(), problems);
    }

    @Test
    void aLineThatCannotBeWrittenIsReportedAndTheNextOneIsKept() throws Exception {
        LogFile log = open(1);
        write(log, "a", UNREADABLE, "b");
        log.flush();
        log.close();
        write(log, "after the end");
        log.close();
        assertEquals(List.of("could not write the log file"), problems);
        assertEquals("a\nb\n", read("app.log"));
    }

    @Test
    void noLineIsLostWhenACopyCannotBeMade() throws Exception {
        Files.createDirectories(dir.resolve("logs/app.log.1/in the way"));
        LogFile log = open(1);
        write(log, "aaaaaaaa", "bbbbbbbb", "cccccccc");
        log.close();
        assertEquals("aaaaaaaa\nbbbbbbbb\ncccccccc\n", read("app.log"));
        assertEquals("could not start a new log file", problems.getFirst());
    }
}
