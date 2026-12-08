package org.jtak;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class MainTest {
    @Test
    void loggingSetupKeepsStandardErrorOpen() throws Exception {
        PrintStream saved = System.err;
        AtomicBoolean closed = new AtomicBoolean();
        PrintStream err = new PrintStream(new ByteArrayOutputStream() {
            @Override
            public void close() {
                closed.set(true);
            }
        }, true);
        System.setErr(err);
        try {
            Main.setupLogging(null);
        } finally {
            System.setErr(saved);
        }
        assertFalse(closed.get(), "setting up logging closed standard error");
    }

    @Test
    void closingTheServerClosesEveryStore(@TempDir Path dir) throws Exception {
        System.setProperty("jtak.localAgent", "false");
        int before = org.jtak.store.Collection.openCount();
        try (Server s = new Server(dir, "test")) {
            s.store("extra.jsonl");
        }
        assertEquals(before, org.jtak.store.Collection.openCount(), "a store stayed open after the server closed");
    }
}
