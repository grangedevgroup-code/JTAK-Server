package org.jtak;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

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

    @Test
    void theServerWritesItsKeysAndTheAdminPasswordPrivately(@TempDir Path dir) throws Exception {
        System.setProperty("jtak.localAgent", "false");
        try (Server s = new Server(dir, "test")) {
            Main.createAdmin(s.directory, dir);
        }
        org.jtak.util.PrivateFilesTest.assertPrivate(dir.resolve("certs").resolve("server-key.pem"));
        org.jtak.util.PrivateFilesTest.assertPrivate(dir.resolve("certs").resolve("ca-key.pem"));
        org.jtak.util.PrivateFilesTest.assertPrivate(dir.resolve("admin-password.txt"));
    }

    @Test
    void aDataFileHasOneOpenStoreAtATime(@TempDir Path dir) throws Exception {
        System.setProperty("jtak.localAgent", "false");
        try (Server s = new Server(dir, "test")) {
            org.jtak.store.Collection first = s.store("extra.jsonl");
            assertSame(first, s.store("extra.jsonl"), "asking for an open store opened the file a second time");
            first.put("k", new java.util.HashMap<>(java.util.Map.of("v", 1)));
            assertThrows(IllegalStateException.class,
                    () -> new org.jtak.store.Collection(dir.resolve("db").resolve("extra.jsonl")));
            assertEquals(1, first.size(), "the refused second open changed the store");
        }
        org.jtak.store.Collection again = new org.jtak.store.Collection(dir.resolve("db").resolve("extra.jsonl"));
        assertEquals(1, again.size(), "the store could not be opened again after it closed");
        again.close();
    }
}
