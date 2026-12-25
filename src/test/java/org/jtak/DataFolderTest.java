package org.jtak;

import org.jtak.store.DataFolderLock;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DataFolderTest {
    private static final String OLD_PASSWORD = "Old-password-2026!";
    private static final String NEW_PASSWORD = "New-password-2026!";
    private static final long CLI_TIMEOUT_SECONDS = 90;
    private static final long REQUEST_POLL_MILLIS = 20;
    private static final Pattern SHOWN_PASSWORD = Pattern.compile("(?m)^password: (\\S+)$");

    @BeforeAll
    static void noAgent() {
        System.setProperty("jtak.localAgent", "false");
    }

    // Writes settings that open no network ports.
    private static void quietConfig(Path dir) throws IOException {
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = 0;
        c.udpPort = 0;
        c.tlsPort = 0;
        c.httpPort = 0;
        c.httpsPort = 0;
        c.enrollPort = 0;
        c.save(dir.resolve("config.json"));
    }

    private record Cli(int code, String output) {
    }

    // Starts the jtak command line in a separate Java process, as a person on the server computer would.
    private static Process startJtak(Path dir, String... args) throws IOException {
        List<String> cmd = new ArrayList<>(ChildJava.java());
        cmd.addAll(List.of("-Djtak.localAgent=false", "-cp", System.getProperty("java.class.path"), "org.jtak.Main"));
        cmd.addAll(List.of(args));
        cmd.addAll(List.of("--data", dir.toString()));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        p.getOutputStream().close();
        return p;
    }

    private static Cli finish(Process p) throws Exception {
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(CLI_TIMEOUT_SECONDS, TimeUnit.SECONDS), "the command did not finish: " + out);
        return new Cli(p.exitValue(), out);
    }

    private static Cli jtak(Path dir, String... args) throws Exception {
        return finish(startJtak(dir, args));
    }

    // Waits for the command line to leave a request for the server and returns its text.
    private static String waitingRequest(Path dir, Process p) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CLI_TIMEOUT_SECONDS);
        while (System.nanoTime() < deadline && p.isAlive()) {
            if (Files.isDirectory(AdminRequests.requests(dir))) {
                try (Stream<Path> files = Files.list(AdminRequests.requests(dir))) {
                    List<Path> sent = files.filter(f -> f.toString().endsWith(".json")).toList();
                    if (!sent.isEmpty()) {
                        return Files.readString(sent.getFirst(), StandardCharsets.UTF_8);
                    }
                }
            }
            Thread.sleep(REQUEST_POLL_MILLIS);
        }
        throw new AssertionError("the command left no request: " + finish(p).output());
    }

    private static List<Path> leftoverRequests(Path dir) throws IOException {
        List<Path> left = new ArrayList<>();
        for (Path d : List.of(AdminRequests.requests(dir), AdminRequests.results(dir))) {
            if (Files.isDirectory(d)) {
                try (Stream<Path> files = Files.list(d)) {
                    files.forEach(left::add);
                }
            }
        }
        return left;
    }

    @Test
    void aSecondServerCannotOpenAFolderThatIsInUse(@TempDir Path dir) throws Exception {
        quietConfig(dir);
        try (Server s = new Server(dir, "test")) {
            assertNotNull(s.directory);
            assertThrows(DataFolderLock.InUseException.class, () -> new Server(dir, "test"));
        }
        try (Server again = new Server(dir, "test")) {
            assertNotNull(again.directory, "closing the server did not free the data folder");
        }
    }

    @Test
    void aServerThatFailsToOpenLetsGoOfTheFolder(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("config.json"), "{ not json");
        assertThrows(RuntimeException.class, () -> new Server(dir, "test"));
        quietConfig(dir);
        try (Server s = new Server(dir, "test")) {
            assertNotNull(s.directory, "a failed open kept the data folder locked");
        }
    }

    @Test
    void aPasswordChangedWhileTheServerRunsTakesEffectAndIsKept(@TempDir Path dir) throws Exception {
        quietConfig(dir);
        try (Server s = new Server(dir, "test")) {
            s.directory.putUser("bob", OLD_PASSWORD, false, List.of("Blue"), List.of("Blue"));
            s.start();
            Cli r = jtak(dir, "user", "passwd", "bob", "--password", NEW_PASSWORD);
            assertEquals(0, r.code(), r.output());
            assertTrue(r.output().contains("password changed for bob"), r.output());
            assertNotNull(s.directory.authenticate("bob", NEW_PASSWORD), "the running server kept the old password");
            assertNull(s.directory.authenticate("bob", OLD_PASSWORD), "the running server takes the old password");
            s.directory.putUser("carol", OLD_PASSWORD, false, List.of("Red"), List.of("Red"));
        }
        try (Server s = new Server(dir, "test")) {
            assertNotNull(s.directory.authenticate("bob", NEW_PASSWORD), "the new password was lost on restart");
            assertNotNull(s.directory.user("carol"), "a change the server made after the command was lost");
        }
        assertEquals(List.of(), leftoverRequests(dir));
    }

    @Test
    void aPasswordHandedToTheRunningServerIsNeverWrittenInPlainText(@TempDir Path dir) throws Exception {
        quietConfig(dir);
        try (Server s = new Server(dir, "test")) {
            s.directory.putUser("bob", OLD_PASSWORD, false, List.of("Blue"), List.of("Blue"));
            Process p = startJtak(dir, "user", "passwd", "bob", "--password", NEW_PASSWORD);
            String request = waitingRequest(dir, p);
            assertFalse(request.contains(NEW_PASSWORD), "the request holds the password in plain text");
            AdminRequests.serve(s);
            Cli r = finish(p);
            assertEquals(0, r.code(), r.output());
            assertNotNull(s.directory.authenticate("bob", NEW_PASSWORD), "the hashed password does not sign in");
        }
        assertEquals(List.of(), leftoverRequests(dir));
    }

    @Test
    void aTooShortPasswordIsRefusedBeforeItReachesTheServer(@TempDir Path dir) throws Exception {
        quietConfig(dir);
        try (Server s = new Server(dir, "test")) {
            s.directory.putUser("bob", OLD_PASSWORD, false, List.of("Blue"), List.of("Blue"));
            s.start();
            Cli r = jtak(dir, "user", "passwd", "bob", "--password", "short");
            assertEquals(1, r.code(), r.output());
            assertTrue(r.output().contains("at least 8 characters"), r.output());
            assertNotNull(s.directory.authenticate("bob", OLD_PASSWORD), "a refused password replaced the old one");
        }
    }

    @Test
    void aPasswordMadeUpForPasswdIsShownAndSignsIn(@TempDir Path dir) throws Exception {
        quietConfig(dir);
        try (Server s = new Server(dir, "test")) {
            s.directory.putUser("bob", OLD_PASSWORD, false, List.of("Blue"), List.of("Blue"));
            s.start();
            Cli r = jtak(dir, "user", "passwd", "bob");
            assertEquals(0, r.code(), r.output());
            Matcher shown = SHOWN_PASSWORD.matcher(r.output());
            assertTrue(shown.find(), "the made up password was not shown: " + r.output());
            assertNotNull(s.directory.authenticate("bob", shown.group(1)), "the shown password does not sign in");
        }
    }

    @Test
    void anEmptyPasswordLeavesTheOldOneAndSaysSo(@TempDir Path dir) throws Exception {
        quietConfig(dir);
        try (Server s = new Server(dir, "test")) {
            s.directory.putUser("bob", OLD_PASSWORD, false, List.of("Blue"), List.of("Blue"));
            s.start();
            Cli r = jtak(dir, "user", "passwd", "bob", "--password", "");
            assertEquals(2, r.code(), r.output());
            assertFalse(r.output().contains("password changed"), r.output());
            assertNotNull(s.directory.authenticate("bob", OLD_PASSWORD));
        }
    }

    @Test
    void aCertificatePackageFromTheRunningServerIsWrittenByTheCommand(@TempDir Path dir, @TempDir Path out)
            throws Exception {
        quietConfig(dir);
        Path zip = out.resolve("bob.zip");
        try (Server s = new Server(dir, "test")) {
            s.directory.putUser("bob", OLD_PASSWORD, false, List.of("Blue"), List.of("Blue"));
            s.start();
            Cli r = jtak(dir, "package", "cert", "--user", "bob", "--out", zip.toString());
            assertEquals(0, r.code(), r.output());
        }
        List<String> names = new ArrayList<>();
        try (ZipInputStream z = new ZipInputStream(Files.newInputStream(zip))) {
            for (var e = z.getNextEntry(); e != null; e = z.getNextEntry()) {
                names.add(e.getName());
            }
        }
        assertTrue(names.stream().anyMatch(n -> n.endsWith(".p12")), "no certificate in " + names);
        assertEquals(List.of(), leftoverRequests(dir));
    }

    @Test
    void aCommandRunsDirectlyWhenNoServerIsRunning(@TempDir Path dir) throws Exception {
        quietConfig(dir);
        AdminCommands.Result r = Main.adminResult(dir, "user", List.of("user", "add", "dave"),
                Map.of("password", NEW_PASSWORD), List.of());
        assertEquals(0, r.code(), r.err());
        try (Server s = new Server(dir, "test")) {
            assertNotNull(s.directory.authenticate("dave", NEW_PASSWORD));
        }
        assertFalse(Files.exists(AdminRequests.requests(dir)), "a direct command used the hand-off folder");
    }

    // Reads what a program prints until a line has the text, and returns everything up to there.
    private static String readUntil(java.io.BufferedReader printed, String text) throws IOException {
        StringBuilder seen = new StringBuilder();
        for (String line = printed.readLine(); line != null; line = printed.readLine()) {
            seen.append(line).append('\n');
            if (line.contains(text)) {
                return seen.toString();
            }
        }
        throw new AssertionError("the program ended after " + seen);
    }

    @Test
    void theServerProgramRunsUntilItIsStopped(@TempDir Path dir) throws Exception {
        quietConfig(dir);
        Process p = startJtak(dir, "run");
        try (java.io.BufferedReader printed = p.inputReader(StandardCharsets.UTF_8)) {
            String log = readUntil(printed, "started: tcp=0");
            assertTrue(log.contains("created user admin, password saved in"), log);
            assertTrue(Files.readString(dir.resolve("admin-password.txt")).startsWith("admin\n"));
            assertThrows(DataFolderLock.InUseException.class, () -> new Server(dir, "test"));
            p.destroy();
            assertTrue(p.waitFor(CLI_TIMEOUT_SECONDS, TimeUnit.SECONDS), "the server did not stop");
        } finally {
            p.destroyForcibly();
        }
        try (Server s = new Server(dir, "test")) {
            assertNotNull(s.directory.user("admin"), "the stopped server lost the account it made");
        }
    }

    @Test
    void aServerThatCannotOpenItsPortEndsAndSaysWhy(@TempDir Path dir) throws Exception {
        try (java.net.ServerSocket taken = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            quietConfig(dir);
            Config c = Config.load(dir.resolve("config.json"));
            c.tcpPort = taken.getLocalPort();
            c.save(dir.resolve("config.json"));
            Cli ended = jtak(dir, "run");
            assertTrue(ended.code() != 0, ended.output());
            assertTrue(ended.output().contains(String.valueOf(taken.getLocalPort())), ended.output());
        }
    }
}
