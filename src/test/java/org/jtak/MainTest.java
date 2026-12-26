package org.jtak;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
    void anAccountMadeWhileTheServerWaitedKeepsItsPassword(@TempDir Path dir) throws Exception {
        System.setProperty("jtak.localAgent", "false");
        try (Server s = new Server(dir, "test")) {
            s.directory.putUser("admin", "Mine-pass-2026", true, List.of("Blue"), List.of("Blue"));
            Main.createFirstAdmin(s.directory, dir);
            assertNotNull(s.directory.authenticate("admin", "Mine-pass-2026"), "the password an administrator just set was replaced");
            assertFalse(Files.exists(dir.resolve("admin-password.txt")), "a password file names an account that has another password");
        }
    }

    @Test
    void aNewServerGetsAnAdministrator(@TempDir Path dir) throws Exception {
        System.setProperty("jtak.localAgent", "false");
        try (Server s = new Server(dir, "test")) {
            Main.createFirstAdmin(s.directory, dir);
            String password = Files.readAllLines(dir.resolve("admin-password.txt")).get(1);
            assertTrue(s.directory.authenticate("admin", password).admin());
        }
    }

    @Test
    void noAdministratorIsCreatedWhenThePasswordCannotBeSaved(@TempDir Path dir) throws Exception {
        System.setProperty("jtak.localAgent", "false");
        Path passwordFile = Files.createDirectory(dir.resolve("admin-password.txt"));
        Files.createFile(passwordFile.resolve("in the way"));
        try (Server s = new Server(dir, "test")) {
            assertThrows(IOException.class, () -> Main.createAdmin(s.directory, dir));
            assertEquals(0, s.directory.userCount(), "an administrator exists whose password nobody was told");
        }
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

    @Test
    void aStoreThatCannotBeOpenedIsNamed(@TempDir Path dir) throws Exception {
        System.setProperty("jtak.localAgent", "false");
        try (Server s = new Server(dir, "test")) {
            java.nio.file.Files.createDirectories(dir.resolve("db/blocked.jsonl/x"));
            assertEquals("could not open blocked.jsonl", assertThrows(java.io.UncheckedIOException.class, () -> s.store("blocked.jsonl")).getMessage());
        }
    }

    @Test
    void aBuildWithoutReadableDetailsIsADevelopmentBuild() {
        java.io.InputStream broken = new java.io.InputStream() {
            @Override
            public int read() throws java.io.IOException {
                throw new java.io.IOException("the program file is damaged");
            }
        };
        assertEquals("dev", Main.version(null));
        assertEquals("dev", Main.version(broken));
        assertEquals("1.2.3", Main.version(new java.io.ByteArrayInputStream("version=1.2.3".getBytes(java.nio.charset.StandardCharsets.US_ASCII))));
    }
}
