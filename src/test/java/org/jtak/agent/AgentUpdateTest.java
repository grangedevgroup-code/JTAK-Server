package org.jtak.agent;

import org.jtak.UpdatesTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

// The control service's program swap, which must leave a whole old or new program at every step.
class AgentUpdateTest {
    @Test
    void theProgramIsReplacedInOneStepAndALeftoverFromACrashIsOverwritten(@TempDir Path dir) throws Exception {
        Path home = Files.createDirectories(dir.resolve("home"));
        Path lib = Files.createDirectories(home.resolve("lib"));
        byte[] old = UpdatesTest.jar("0.9.0");
        byte[] fresh = UpdatesTest.jar("0.9.1");
        Path jar = lib.resolve("jtak-server.jar");
        Files.write(jar, old);
        Files.writeString(home.resolve("VERSION"), "0.9.0\n");
        Files.write(lib.resolve("jtak-server.jar.new"), new byte[] {1, 2, 3});
        AgentFiles files = new AgentFiles(dir.resolve("data"));
        Files.createDirectories(files.staged());
        Path staged = files.staged().resolve(UpdatesTest.sha(fresh) + ".jar");
        Files.write(staged, fresh);
        boolean posix = dir.getFileSystem().supportedFileAttributeViews().contains("posix");
        if (posix) {
            Files.setPosixFilePermissions(jar, PosixFilePermissions.fromString("rw-r--r--"));
            Files.setPosixFilePermissions(staged, PosixFilePermissions.fromString("rw-------"));
        }
        Agent agent = new Agent(dir.resolve("data"), home);

        Path next = agent.prepareProgram(staged, jar);
        assertArrayEquals(old, Files.readAllBytes(jar), "the running program changed before the swap");
        assertArrayEquals(fresh, Files.readAllBytes(next), "a leftover from an interrupted update was kept");
        assertFalse(Files.exists(staged));

        agent.swapProgram(next, jar, "0.9.1");
        assertArrayEquals(fresh, Files.readAllBytes(jar));
        assertArrayEquals(old, Files.readAllBytes(lib.resolve("jtak-server.jar.prev")));
        assertEquals("0.9.1\n", Files.readString(home.resolve("VERSION")));
        assertFalse(Files.exists(next));
        assertFalse(Files.exists(home.resolve("VERSION.new")));
        assertEquals("0.9.1", Agent.jarVersion(jar));
        if (posix) {
            assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(jar)),
                    "the service user could not read the new program");
        }
    }

    @Test
    void onlyOldUnfinishedFilesAreClearedFromStaging(@TempDir Path dir) throws Exception {
        AgentFiles files = new AgentFiles(dir);
        Files.createDirectories(files.staged());
        java.nio.file.attribute.FileTime twoHoursAgo = java.nio.file.attribute.FileTime.from(
                java.time.Instant.now().minus(java.time.Duration.ofHours(2)));
        Path crashed = Files.writeString(files.staged().resolve(".download-1.jar"), "partial");
        Files.setLastModifiedTime(crashed, twoHoursAgo);
        Path inProgress = Files.writeString(files.staged().resolve(".up-2.tmp"), "partial");
        Path ready = Files.writeString(files.staged().resolve("ab.jar"), "whole");
        Files.setLastModifiedTime(ready, twoHoursAgo);
        files.removeUnfinished(java.time.Duration.ofHours(1));
        assertFalse(Files.exists(crashed), "a download a crash left behind was kept");
        assertEquals(true, Files.exists(inProgress), "a download still in progress was removed");
        assertEquals(true, Files.exists(ready), "a finished staged program was removed");
    }
}
