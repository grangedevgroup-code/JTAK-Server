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
import static org.junit.jupiter.api.Assertions.assertTrue;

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
}
