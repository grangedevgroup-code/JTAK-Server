package org.jtak.agent;

import org.jtak.MapPointsTest;
import org.jtak.UpdatesTest;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

        Agent.keepPrevious(jar);
        agent.swapProgram(next, jar, "0.9.1");
        assertArrayEquals(fresh, Files.readAllBytes(jar));
        assertArrayEquals(old, Files.readAllBytes(lib.resolve("jtak-server.jar.prev")));
        assertEquals("0.9.1\n", Files.readString(home.resolve("VERSION")));
        assertFalse(Files.exists(next));
        assertFalse(Files.exists(home.resolve("VERSION.new")));
        assertEquals("0.9.1", Agent.jarVersion(jar));
        for (Map<String, String> other : List.of(Map.of("org/jtak/Main.class", "x"), Map.of("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nImplementation-Version: 9.9\n"))) {
            Files.write(dir.resolve("other.jar"), MapPointsTest.zip(other));
            assertEquals("", Agent.jarVersion(dir.resolve("other.jar")), other.toString());
        }
        if (posix) {
            assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(jar)),
                    "the service user could not read the new program");
        }
    }

    private static Map<String, Object> request(byte[] program, String version, String signature) throws Exception {
        String sha = UpdatesTest.sha(program);
        return Json.map("file", sha + ".jar", "sha256", sha, "version", version, "signature", signature);
    }

    @Test
    void theServerAccountCanOnlyInstallSignedReleasesThatAreNotOlder(@TempDir Path dir) throws Exception {
        KeyPair key = UpdatesTest.newKey();
        Agent agent = new Agent(dir.resolve("data"), dir, key.getPublic());
        Path installed = Files.write(dir.resolve("jtak-server.jar"), UpdatesTest.jar("0.9.1"));
        byte[] newer = UpdatesTest.jar("0.9.2");
        Path next = Files.write(dir.resolve("next.jar"), newer);
        String signature = UpdatesTest.sign(key, "0.9.2", newer);
        assertEquals("", agent.problemWith(next, installed, request(newer, "0.9.2", signature), true));
        assertTrue(agent.problemWith(next, installed, request(newer, "0.9.2", ""), true).contains("not signed"));
        assertTrue(agent.problemWith(next, installed, request(newer, "0.9.2", UpdatesTest.sign(UpdatesTest.newKey(), "0.9.2", newer)), true)
                .contains("not signed"));
        assertTrue(agent.problemWith(next, installed, request(newer, "0.9.3", UpdatesTest.sign(key, "0.9.3", newer)), true)
                .contains("reports version"));

        Files.write(next, UpdatesTest.jar("0.9.4"));
        assertTrue(agent.problemWith(next, installed, request(newer, "0.9.2", signature), true).contains("checksum"),
                "a program swapped in after the request was accepted");

        byte[] older = UpdatesTest.jar("0.9.0");
        Files.write(next, older);
        Map<String, Object> downgrade = request(older, "0.9.0", UpdatesTest.sign(key, "0.9.0", older));
        assertTrue(agent.problemWith(next, installed, downgrade, true).contains("older"));
        assertEquals("", agent.problemWith(next, installed, request(older, "", ""), false),
                "an administrator could not go back to an older release");

        byte[] notAProgram = {1, 2, 3};
        Files.write(next, notAProgram);
        assertTrue(agent.problemWith(next, installed, request(notAProgram, "", ""), false).contains("not a JTAK Server program"));
    }

    @Test
    void theAgentNoticesOnlyAWholeNewProgram(@TempDir Path dir) throws Exception {
        Path program = Files.write(dir.resolve("jtak-server.jar"), UpdatesTest.jar("0.9.1"));
        java.nio.file.attribute.FileTime started = Files.getLastModifiedTime(program);
        java.nio.file.attribute.FileTime later = java.nio.file.attribute.FileTime.from(started.toInstant().plusSeconds(5));
        assertFalse(Agent.isNewProgram(program, started));
        Files.write(program, new byte[] {1, 2, 3});
        Files.setLastModifiedTime(program, later);
        assertFalse(Agent.isNewProgram(program, started), "restarted into a half-written program");
        Files.write(program, UpdatesTest.jar("0.9.2"));
        Files.setLastModifiedTime(program, later);
        assertTrue(Agent.isNewProgram(program, started));
        Files.delete(program);
        assertFalse(Agent.isNewProgram(program, started));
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

    @Test
    void aProgramWithoutPosixPermissionsIsLeftAsItIs(@TempDir Path folder) throws Exception {
        try (java.nio.file.FileSystem zip = java.nio.file.FileSystems.newFileSystem(folder.resolve("plain.zip"), Map.of("create", "true"))) {
            Path plain = Files.writeString(zip.getPath("/file"), "text");
            Path file = Files.writeString(folder.resolve("file"), "text");
            Agent.matchAccess(plain, file);
            Agent.matchAccess(file, plain);
            assertEquals("text", Files.readString(plain));
        }
    }

    @Test
    void onlyOldFilesNobodyWritesCountAsAbandoned(@TempDir Path dir) throws Exception {
        Path file = dir.resolve(".req.tmp");
        assertFalse(Agent.isAbandoned(file), "a file that is gone has no age");
        Files.writeString(file, "half");
        assertFalse(Agent.isAbandoned(file));
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.from(java.time.Instant.now().minus(java.time.Duration.ofDays(2))));
        assertEquals(true, Agent.isAbandoned(file));
        AgentFiles files = new AgentFiles(Files.createDirectories(dir.resolve("asked")));
        Path folder = Files.createDirectories(files.requests().resolve(".req-folder.tmp"));
        Files.setLastModifiedTime(folder, java.nio.file.attribute.FileTime.from(java.time.Instant.EPOCH));
        assertEquals(java.util.List.of(), new Agent(dir.resolve("asked"), dir).pending());
        assertEquals(true, Files.exists(folder), "a folder somebody made was deleted");
    }

    /** The control service runs as administrator, so it must never start a program from the folder it happens to be in. */
    @Test
    void theCurrentFolderIsNeverSearchedForPrograms() {
        String divider = java.io.File.pathSeparator;
        java.util.List<String> usual = Agent.searched(null);
        assertEquals(true, usual.contains("/usr/bin"));
        assertFalse(usual.stream().anyMatch(String::isBlank));
        java.util.List<String> own = Agent.searched("/opt/a" + divider + divider + " " + divider + "/opt/b");
        assertEquals(java.util.List.of("/opt/a", "/opt/b"), own.subList(0, own.size() - usual.size()));
    }

    @Test
    void aProgramWithoutAVersionReportsNone(@TempDir Path dir) throws Exception {
        java.util.jar.Manifest manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.MANIFEST_VERSION, "1.0");
        Path jar = dir.resolve("unnamed.jar");
        try (java.util.jar.JarOutputStream out = new java.util.jar.JarOutputStream(Files.newOutputStream(jar), manifest)) {
            out.putNextEntry(new java.util.jar.JarEntry("org/jtak/Main.class"));
        }
        assertEquals("", Agent.jarVersion(jar));
    }
}
