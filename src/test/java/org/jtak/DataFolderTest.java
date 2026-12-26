package org.jtak;

import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.store.DataFolderLock;
import org.jtak.store.Restore;
import org.jtak.util.Json;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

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

    /** Partners and cluster nodes know a server by its id, so settings written by hand without one must not change it each time. */
    @Test
    void aServerKeepsItsIdWhenItsSettingsNameNone(@TempDir Path dir) throws Exception {
        quietConfig(dir);
        Path file = dir.resolve("config.json");
        Map<String, Object> settings = org.jtak.util.Json.parseObject(Files.readString(file));
        settings.remove("nodeId");
        settings.put("name", "By hand");
        Files.writeString(file, org.jtak.util.Json.write(settings));
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            try (Server server = new Server(dir, "test")) {
                ids.add(server.config().nodeId);
                assertEquals("By hand", server.config().name);
            }
        }
        assertEquals(ids.get(0), ids.get(1));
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
    void onlyAlertsNobodyCancelledGoOnAfterARestart(@TempDir Path dir) throws Exception {
        quietConfig(dir);
        try (Server s = new Server(dir, "test")) {
            s.broker.publish(blueAlert("HURT-9-1-1", "b-a-o-tbl"));
            s.broker.publish(blueAlert("SAFE-9-1-1", "b-a-o-tbl"));
            s.broker.publish(blueAlert("SAFE-9-1-1", "b-a-o-can"));
        }
        try (Server s = new Server(dir, "test")) {
            assertEquals(List.of("HURT-9-1-1"), s.broker.repeating().stream().map(m -> m.event.uid).toList());
            assertEquals(Set.of("Blue"), s.broker.repeating().iterator().next().groups);
            s.broker.publish(blueAlert("HURT-9-1-1", "b-a-o-can"));
        }
        try (Server s = new Server(dir, "test")) {
            assertTrue(s.broker.repeating().isEmpty(), "a cancelled alert came back");
        }
    }

    @Test
    void anAlertForOnePersonStaysPrivateAfterARestart(@TempDir Path dir) throws Exception {
        quietConfig(dir);
        Set<String> readers;
        try (Server s = new Server(dir, "test")) {
            Message alert = blueAlert("QUIET-9-1-1", "b-a-o-tbl");
            alert.event.detail.add("marti").add("dest").attr("uid", "MEDIC");
            s.broker.publish(alert);
            readers = s.broker.repeating().iterator().next().readers();
        }
        assertNotNull(readers, "the alert was not limited to the person it named");
        try (Server s = new Server(dir, "test")) {
            assertEquals(readers, s.broker.repeating().iterator().next().readers());
        }
    }

    /** Who has a callsign is only known while that device is connected. */
    @Test
    void somebodyNamedByCallsignCanEndTheAlertAfterARestart(@TempDir Path dir) throws Exception {
        quietConfig(dir);
        Identity medic = new Identity("medic", false, Set.of("Blue"), Set.of("Blue"), "tcp");
        Identity other = new Identity("other", false, Set.of("Blue"), Set.of("Blue"), "tcp");
        try (Server s = new Server(dir, "test")) {
            Client device = new Client("tcp", "test", medic, new Unread(), 10);
            assertTrue(s.broker.register(device));
            CotEvent position = CotEvent.create("MEDIC-1", "a-f-G-U-C", 60);
            position.detail.add("contact").attr("callsign", "MEDIC").attr("endpoint", "*:-1:stcp");
            s.broker.receive(device, position);
            Message alert = blueAlert("CALL-9-1-1", "b-a-o-tbl");
            alert.event.detail.add("marti").add("dest").attr("callsign", "MEDIC");
            s.broker.publish(alert);
            assertTrue(s.broker.repeating().iterator().next().visibleTo(medic));
        }
        try (Server s = new Server(dir, "test")) {
            assertFalse(s.broker.cancelRepeat("CALL-9-1-1", other), "somebody the alert did not name ended it");
            assertTrue(s.broker.cancelRepeat("CALL-9-1-1", medic), "the person the alert named cannot end it any more");
        }
    }

    /** A device whose messages nobody looks at. */
    private static final class Unread implements Client.Sink {
        @Override
        public void write(byte[] data) {
            assertTrue(data.length > 0);
        }

        @Override
        public void flush() {
            // Nothing is held back.
        }

        @Override
        public void close() {
            // Nothing is open.
        }
    }

    private static Message blueAlert(String uid, String type) {
        CotEvent e = CotEvent.create(uid, type, 10);
        e.detail.add("emergency").attr("type", "911 Alert");
        return new Message(e, null, Set.of("Blue"));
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

    private static Path backupOf(Path data, Path file) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file)); Stream<Path> all = Files.walk(data)) {
            for (Path each : all.filter(Files::isRegularFile).filter(f -> !f.endsWith(DataFolderLock.FILE_NAME)).toList()) {
                zip.putNextEntry(Restore.entry(each, data.relativize(each).toString().replace('\\', '/')));
                Files.copy(each, zip);
            }
        }
        return file;
    }

    @Test
    void theRestoreCommandBringsBackTheAccountsOfTheBackup(@TempDir Path folder) throws Exception {
        Path dir = Files.createDirectory(folder.resolve("data"));
        quietConfig(dir);
        try (Server s = new Server(dir, "test")) {
            s.directory.putUser("bob", OLD_PASSWORD, false, List.of("Blue"), List.of("Blue"));
        }
        Path backup = backupOf(dir, folder.resolve("backup.zip"));
        try (Server s = new Server(dir, "test")) {
            s.directory.deleteUser("bob");
            s.directory.putUser("carol", OLD_PASSWORD, false, List.of("Red"), List.of("Red"));
        }
        assertEquals(1, jtak(dir, "restore", folder.resolve("missing.zip").toString()).code());
        assertEquals(2, jtak(dir, "restore").code());
        Cli restore = jtak(dir, "restore", backup.toString());
        assertTrue(restore.output().contains("takes effect when JTAK Server starts"), restore.output());
        Process server = startJtak(dir);
        try {
            String users = ServerTest.waitFor(() -> jtak(dir, "user", "list").output(), "bob", TimeUnit.SECONDS.toMillis(CLI_TIMEOUT_SECONDS));
            assertTrue(users.contains("bob"), "the server did not restore the accounts: " + users);
        } finally {
            server.destroy();
            assertTrue(server.waitFor(CLI_TIMEOUT_SECONDS, TimeUnit.SECONDS), "the server did not stop");
        }
        try (Server s = new Server(dir, "test")) {
            assertNotNull(s.directory.authenticate("bob", OLD_PASSWORD), "the account of the backup is missing");
            assertNull(s.directory.user("carol"), "an account made after the backup is still there");
        }
    }

    @Test
    void aDataFolderOfAnotherAccountIsExplained(@TempDir Path dir) throws Exception {
        quietConfig(dir);
        Files.createDirectories(dir.resolve("db"));
        LockedFolder database = LockedFolder.readOnly(dir.resolve("db"));
        try (database) {
            Cli run = jtak(dir, "run");
            assertEquals(1, run.code(), run.output());
            assertTrue(run.output().contains("may not change " + dir.resolve("db")), run.output());
            assertTrue(run.output().contains("Make it the owner"), run.output());
        }
        LockedFolder everything = LockedFolder.closed(dir);
        try (everything) {
            Cli run = jtak(dir, "run");
            assertEquals(1, run.code(), run.output());
            assertTrue(run.output().contains("may not change " + dir + ","), run.output());
        }
    }

    // Answers one command in place of the server, as a program that took over the server's account could.
    private static Cli answered(Path dir, Map<String, Object> answer, String... args) throws Exception {
        DataFolderLock lock = DataFolderLock.acquire(dir);
        try (lock) {
            Process command = startJtak(dir, args);
            String id = Json.str(Json.parseObject(waitingRequest(dir, command)), "id", "");
            Files.delete(AdminRequests.requests(dir).resolve(id + ".json"));
            Path unfinished = Files.writeString(AdminRequests.results(dir).resolve(id + ".part"), Json.write(answer));
            Files.move(unfinished, AdminRequests.results(dir).resolve(id + ".json"));
            Cli result = finish(command);
            assertFalse(DataFolderLock.isFree(dir), "the test lost its lock on the data folder");
            return result;
        }
    }

    /** An administrator may run the command as root, and the answer comes from an account with fewer rights. */
    @Test
    void anAnswerOnlyFillsTheFileTheCommandAskedFor(@TempDir Path folder) throws Exception {
        Path dir = Files.createDirectory(folder.resolve("data"));
        quietConfig(dir);
        Path wanted = folder.resolve("wanted.zip");
        Path other = folder.resolve("other");
        String content = Base64.getEncoder().encodeToString("planted".getBytes(StandardCharsets.UTF_8));
        Map<String, Object> planted = Json.map("code", 0, "files", Json.map(other.toString(), content));
        for (List<String> command : List.of(List.of("user", "list"), List.of("init"), List.of("package", "tcp", "--out", wanted.toString()))) {
            Cli run = answered(dir, planted, command.toArray(String[]::new));
            assertFalse(Files.exists(other), command + " wrote a file nobody asked for");
            assertEquals(1, run.code(), run.output());
            assertTrue(run.output().contains("did not ask for"), run.output());
        }
        Cli run = answered(dir, Json.map("code", 0, "files", Json.map(wanted.toString(), content)), "package", "tcp", "--out", wanted.toString());
        assertEquals(0, run.code(), run.output());
        assertEquals("planted", Files.readString(wanted));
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
        Process again = startJtak(dir);
        try (java.io.BufferedReader printed = again.inputReader(StandardCharsets.UTF_8)) {
            assertFalse(readUntil(printed, "started: tcp=0").contains("created user admin"), "a second start made the account again");
            again.destroy();
            assertTrue(again.waitFor(CLI_TIMEOUT_SECONDS, TimeUnit.SECONDS), "the server did not stop");
        } finally {
            again.destroyForcibly();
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

    @Test
    void commandsThatMakeNoSenseSaySo(@TempDir Path dir) throws Exception {
        quietConfig(dir);
        AdminCommands.Result unknown = Main.adminResult(dir, "dance", List.of("dance"), Map.of(), List.of());
        assertEquals(List.of(2, "unknown command dance"), List.of(unknown.code(), unknown.err().strip()));
        AdminCommands.Result nameless = Main.adminResult(dir, "user", List.of("user", "add"), Map.of(), List.of());
        assertEquals(List.of(2, "user add needs a name"), List.of(nameless.code(), nameless.err().strip()));
        for (List<String> words : List.of(List.of("users"), List.of("users", "export", "x"), List.of("users", "import", "x"))) {
            AdminCommands.Result usage = Main.adminResult(dir, "users", words, Map.of(), List.of());
            assertEquals(List.of(2, Main.USAGE), List.of(usage.code(), usage.err()));
        }
    }
}
