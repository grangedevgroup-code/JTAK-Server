package org.jtak.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class PrivateFilesTest {
    // Accounts that a private file must never let in on an English Windows runner.
    private static final List<String> BROAD = List.of("\\users", "everyone", "authenticated users", "\\interactive");

    // Fails unless only the owner, SYSTEM and administrators can read the file.
    public static void assertPrivate(Path file) throws Exception {
        if (Files.getFileAttributeView(file, PosixFileAttributeView.class) != null) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)),
                    file + " is readable by other accounts");
            return;
        }
        AclFileAttributeView view = Files.getFileAttributeView(file, AclFileAttributeView.class);
        for (AclEntry e : view.getAcl()) {
            String who = e.principal().getName().toLowerCase(Locale.ROOT);
            assertTrue(BROAD.stream().noneMatch(who::endsWith), file + " lets " + who + " in");
        }
    }

    @Test
    void aNewFileIsPrivateAndHoldsTheBytes(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("nested").resolve("secret.key");
        PrivateFiles.write(f, "top secret\n");
        assertEquals("top secret\n", Files.readString(f, StandardCharsets.UTF_8));
        assertPrivate(f);
    }

    @Test
    void replacingAReadableFileMakesItPrivateAndLeavesNoTemporaryFile(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("admin-password.txt");
        Files.writeString(f, "old");
        if (Files.getFileAttributeView(f, PosixFileAttributeView.class) != null) {
            Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r--r--"));
        }
        PrivateFiles.write(f, new byte[] {1, 2, 3});
        assertEquals(3, Files.size(f));
        assertPrivate(f);
        try (Stream<Path> left = Files.list(dir)) {
            assertEquals(List.of(f), left.toList(), "a temporary file was left behind");
        }
    }

    @Test
    void filesThatBelongTogetherAreReplacedTogether(@TempDir Path dir) throws Exception {
        Path key = dir.resolve("key.pem");
        Path cert = dir.resolve("cert.pem");
        PrivateFiles.replace(content(key, "old key", true), content(cert, "old cert", false));
        assertPrivate(key);
        assertThrows(java.io.IOException.class,
                () -> PrivateFiles.replace(content(key, "new key", true), content(cert.resolve("inside a file"), "new cert", false)));
        assertEquals(List.of("old key", "old cert"), List.of(Files.readString(key), Files.readString(cert)));
        Path fresh = dir.resolve("new.key");
        Path folder = dir.resolve("folder.pem");
        Files.createDirectories(folder.resolve("inside"));
        assertThrows(java.io.IOException.class,
                () -> PrivateFiles.replace(content(fresh, "new", true), content(key, "new key", true), content(folder, "new cert", false)));
        assertEquals("old key", Files.readString(key), "the key was replaced without its certificate");
        assertPrivate(key);
        assertTrue(Files.notExists(fresh), "a new file stayed without the others");
        Files.delete(folder.resolve("inside"));
        Files.delete(folder);
        PrivateFiles.replace(content(key, "new key", true), content(cert, "new cert", false));
        assertEquals(List.of("new key", "new cert"), List.of(Files.readString(key), Files.readString(cert)));
        try (Stream<Path> all = Files.list(dir)) {
            assertEquals(2, all.count(), "a temporary file was left behind");
        }
    }

    @Test
    void anUpdatedSystemFileKeepsItsLinkAndPermissions(@TempDir Path dir) throws Exception {
        assumeTrue(Files.getFileAttributeView(dir, PosixFileAttributeView.class) != null, "this system has no POSIX permissions");
        Path real = Files.writeString(Files.createDirectory(dir.resolve("real")).resolve("pf.conf"), "pass all\n");
        Files.setPosixFilePermissions(real, PosixFilePermissions.fromString("rw-r-----"));
        Path link = Files.createSymbolicLink(dir.resolve("pf.conf"), real);
        PrivateFiles.update(link, "block all\n");
        assertTrue(Files.isSymbolicLink(link), "the link was replaced by a file");
        assertEquals("block all\n", Files.readString(real));
        assertEquals("rw-r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(real)));
        try (Stream<Path> all = Files.list(real.getParent())) {
            assertEquals(List.of(real), all.toList(), "a temporary file was left behind");
        }
    }

    private static PrivateFiles.Content content(Path file, String text, boolean isPrivate) {
        return new PrivateFiles.Content(file, text.getBytes(StandardCharsets.UTF_8), isPrivate);
    }
}
