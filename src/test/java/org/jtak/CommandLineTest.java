package org.jtak;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class CommandLineTest {
    private static final int OK = 0;
    private static final int FAILED = 1;
    private static final int WRONG_USE = 2;
    // What a terminal sends for Ctrl and D.
    private static final String END_OF_INPUT = "\u0004";
    private static final Path TERMINAL = Path.of("/usr/bin/script");

    @TempDir
    private Path dir;
    private final PrintStream savedOut = System.out;
    private final PrintStream savedErr = System.err;
    private final InputStream savedIn = System.in;
    private final Handler[] savedHandlers = Logger.getLogger("").getHandlers();
    private final ByteArrayOutputStream printed = new ByteArrayOutputStream();

    @BeforeEach
    void captureOutput() {
        System.setProperty("jtak.localAgent", "false");
        PrintStream both = new PrintStream(printed, true, StandardCharsets.UTF_8);
        System.setOut(both);
        System.setErr(both);
        System.setIn(InputStream.nullInputStream());
    }

    @AfterEach
    void restoreOutput() {
        System.setOut(savedOut);
        System.setErr(savedErr);
        System.setIn(savedIn);
        Logger root = Logger.getLogger("");
        for (Handler h : root.getHandlers()) {
            root.removeHandler(h);
        }
        for (Handler h : savedHandlers) {
            root.addHandler(h);
        }
    }

    // Runs a command on the test's data folder and checks its exit code and one part of what it printed.
    private String run(int code, String expected, String... args) throws Exception {
        printed.reset();
        List<String> all = new ArrayList<>(List.of("--data", dir.toString()));
        all.addAll(List.of(args));
        int got = Main.execute(all.toArray(String[]::new));
        String text = printed.toString(StandardCharsets.UTF_8);
        assertEquals(code, got, String.join(" ", args) + " printed\n" + text);
        assertTrue(text.contains(expected), String.join(" ", args) + " printed\n" + text);
        return text;
    }

    @Test
    void helpVersionAndUnknownCommands() throws Exception {
        run(OK, "usage: jtak", "--help");
        run(OK, "usage: jtak", "help");
        run(OK, "JTAK Server " + Main.version(), "version");
        run(WRONG_USE, "usage: jtak", "dance");
        run(WRONG_USE, "usage: jtak", "user");
        run(WRONG_USE, "usage: jtak", "user", "dance");
        run(WRONG_USE, "usage: jtak", "users", "export");
        run(WRONG_USE, "usage: jtak", "users", "export", "file.xml");
        run(WRONG_USE, "usage: jtak", "package", "tcp");
        run(WRONG_USE, "usage: jtak", "package");
        run(OK, "JTAK Server", "version", "--log");
        run(OK, "JTAK Server", "version", "--admin", "--dry-run", "value");
        run(OK, "JTAK Server", "--log=", "version");
        run(WRONG_USE, "usage: jtak", "--", "--version");
        run(WRONG_USE, "usage: jtak", "plugin", "dance");
        assertFalse(Files.exists(dir.resolve("plugins.json")));
    }

    @Test
    void usersAreAddedChangedAndRemoved() throws Exception {
        run(OK, "CA fingerprint", "init");
        assertTrue(Files.isRegularFile(dir.resolve("admin-password.txt")));
        assertFalse(run(OK, "CA fingerprint", "init").contains("password"), "a second administrator was made");
        run(FAILED, "no such user", "user", "passwd");
        run(WRONG_USE, "needs a name", "user", "add");
        run(OK, "saved user dana", "user", "add", "dana", "--groups=Red, ,Blue", "--password", "Dana-pass-2026");
        run(OK, "dana in=[Red, Blue] out=[Red, Blue]", "user", "list");
        run(FAILED, "already exists", "user", "add", "dana", "--password", "Dana-pass-2026");
        run(FAILED, "user failed", "user", "add", "weak", "--password", "x");
        run(FAILED, "needs a password", "user", "add", "weak", "--password=");
        run(OK, "saved user moved", "user", "add", "moved", "--password", org.jtak.auth.Bcrypt.hash("Moved-pass-2026"));
        String made = run(OK, "password: ", "user", "add", "erin", "--admin");
        String password = made.substring(made.indexOf("password: ") + "password: ".length()).strip();
        System.setIn(new ByteArrayInputStream("Typed-pass-2026\n".getBytes(StandardCharsets.UTF_8)));
        assertFalse(run(OK, "password changed for dana", "user", "passwd", "dana").contains("Typed-pass"));
        run(FAILED, "no such user", "user", "passwd", "nobody", "--password", "Nobody-pass-2026");
        try (Server s = new Server(dir, "test")) {
            s.directory.setDisabled("moved", true);
        }
        String all = run(OK, "moved (disabled) in=", "user", "list");
        assertTrue(all.contains("erin (admin) in="), all);
        try (Server s = new Server(dir, "test")) {
            assertNotNull(s.directory.authenticate("dana", "Typed-pass-2026"));
            assertNull(s.directory.authenticate("dana", "Dana-pass-2026"));
            assertTrue(s.directory.authenticate("erin", password).admin());
        }
        run(OK, "deleted dana", "user", "del", "dana");
        run(FAILED, "no such user", "user", "del", "dana");
        run(FAILED, "no such user", "user", "del");
    }

    @Test
    void userFilesAreImported() throws Exception {
        Path file = dir.resolve("users.xml");
        Files.writeString(file, "<UserAuthenticationFile xmlns=\"http://bbn.com/marti/xml/bindings\"><User identifier=\"fay\" password=\"Fay-pass-2026\" "
                + "role=\"ROLE_ADMIN\"><groupList>Green</groupList></User></UserAuthenticationFile>");
        run(OK, "imported 1 users", "users", "import", file.toString());
        run(OK, "fay (admin) in=[Green] out=[Green]", "user", "list");
        run(FAILED, "missing.xml", "users", "import", dir.resolve("missing.xml").toString());
        Files.writeString(file, "<broken");
        run(FAILED, "users failed", "users", "import", file.toString());
    }

    @Test
    void connectionPackagesAreWritten() throws Exception {
        run(OK, "saved user gail", "user", "add", "gail", "--password", "Gail-pass-2026");
        for (String kind : List.of("tcp", "enroll", "cert")) {
            Path out = dir.resolve(kind + ".zip");
            run(OK, "wrote " + out, "package", kind, "--user", "gail", "--host", "tak.example", "--out", out.toString());
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(out.toFile())) {
                StringBuilder all = new StringBuilder();
                for (var e : java.util.Collections.list(zip.entries())) {
                    all.append(e.getName()).append(new String(zip.getInputStream(e).readAllBytes(), StandardCharsets.ISO_8859_1));
                }
                assertTrue(all.indexOf("tak.example") >= 0, kind + " does not name the server");
                assertEquals(kind.equals("cert"), all.indexOf("gail-") >= 0, kind);
            }
        }
        String out = dir.resolve("none.zip").toString();
        run(FAILED, "existing --user", "package", "cert", "--user", "nobody", "--out", out);
        run(WRONG_USE, "unknown package kind", "package", "gold", "--out", out);
        assertFalse(Files.exists(Path.of(out)));
        assertTrue(run(OK, "Scan in iTAK", "qr", "--host", "2001:db8::1").contains("https://[2001:db8::1]:"));
        for (List<String> command : List.of(List.of("qr"), List.of("package", "tcp", "--out", out))) {
            List<String> all = new ArrayList<>(command);
            all.addAll(List.of("--host", "tak example"));
            assertFalse(run(FAILED, "the server address \"tak example\" cannot be used", all.toArray(String[]::new)).contains("Scan"));
        }
        assertFalse(Files.exists(Path.of(out)));
    }

    @Test
    void pluginsAreListedAddedAndRemoved() throws Exception {
        run(OK, "No server plugins", "plugin", "list");
        run(WRONG_USE, "needs a name and a command", "plugin", "add", "alone");
        run(WRONG_USE, "plugin names use letters", "plugin", "add", "bad name", "--", "run");
        run(OK, "Saved plugin watch", "plugin", "add", "watch", "--admin", "--disabled", "--groups", "Red,,Blue", "--", "tool", "--flag", "x");
        run(OK, "watch (disabled) (admin): tool --flag x", "plugin");
        assertEquals(List.of("Red", "Blue"), org.jtak.core.ServerPlugins.readDefs(dir.resolve("plugins.json")).getFirst().groups());
        run(OK, "Saved plugin early", "plugin", "add", "--disabled", "early", "tool");
        run(OK, "early (disabled): tool", "plugin", "list");
        run(OK, "Removed plugin early", "plugin", "del", "early");
        run(OK, "Saved plugin WATCH", "plugin", "add", "WATCH", "--", "other");
        assertEquals("WATCH: other", run(OK, "WATCH", "plugin", "list").strip());
        run(OK, "Removed plugin watch", "plugin", "del", "watch");
        run(FAILED, "no server plugin named", "plugin", "del", "watch");
        run(FAILED, "no server plugin named", "plugin", "del");
    }

    @Test
    void installingCanBeTriedWithoutChangingTheComputer() throws Exception {
        String text = run(OK, "would run: ", "install", "--dry-run", "--address", "tak.example");
        assertFalse(text.contains("is installed"), text);
        assertFalse(text.contains("call relay"), "a command opened a port of the server");
        assertEquals("tak.example", Config.load(dir.resolve("config.json")).address);
        run(FAILED, "the server address \"https://tak example\" cannot be used", "install", "--dry-run", "--address", "https://tak example");
        assertEquals("tak.example", Config.load(dir.resolve("config.json")).address);
        run(OK, "would run: ", "uninstall", "--dry-run");
    }

    @Test
    void controlCommandsNeedAnAdministrator() throws Exception {
        assumeFalse(org.jtak.util.Proc.isAdministrator(), "this account may control the computer");
        for (String command : List.of("restart", "reboot", "update", "tailscale", "zerotier")) {
            run(FAILED, command + " needs root", command);
        }
        run(FAILED, "install needs root", "install");
        run(FAILED, "uninstall needs root", "uninstall");
        run(FAILED, "the agent needs root", "agent");
    }

    private Process start(String... line) throws IOException {
        List<String> command = new ArrayList<>(ChildJava.java());
        command.addAll(List.of("-cp", System.getProperty("java.class.path"), Main.class.getName(), "--data", dir.toString()));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.command().addAll(List.of(line));
        builder.environment().put("JTAK_LOG", "debug");
        return builder.start();
    }

    private static String ended(Process program, int code) throws Exception {
        String text = new String(program.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(program.waitFor(60, TimeUnit.SECONDS), text);
        assertEquals(code, program.exitValue(), text);
        return text;
    }

    @Test
    void theProgramEndsWithTheCommandsCode() throws Exception {
        Process good = start("user", "add", "pat", "--password", "Long-enough-2026");
        assertTrue(ended(good, OK).contains(" FINE "), "the debug log is missing");
        assertTrue(ended(start("sideways"), WRONG_USE).contains("sideways"));
    }

    // Waits until a command asks for the password, types this and returns what it printed after that.
    private static String typed(Process program, String text, int code) throws Exception {
        StringBuilder shown = new StringBuilder();
        while (!shown.toString().endsWith("password: ")) {
            int next = program.getInputStream().read();
            assertTrue(next >= 0, "the command ended after " + shown);
            shown.append((char) next);
        }
        program.getOutputStream().write(text.getBytes(StandardCharsets.UTF_8));
        program.getOutputStream().flush();
        return ended(program, code);
    }

    @Test
    void theDataFolderComesFromTheEnvironment() throws Exception {
        for (Map.Entry<String, String> each : Map.of(dir.toString(), dir.toString(), " ", Path.of("data").toAbsolutePath().toString(), "none", Path.of("data").toAbsolutePath().toString()).entrySet()) {
            List<String> command = new ArrayList<>(ChildJava.java());
            command.addAll(List.of("-cp", System.getProperty("java.class.path"), Main.class.getName(), "version"));
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
            builder.environment().put("JTAK_LOG", "debug");
            builder.environment().remove("JTAK_DATA");
            if (!each.getKey().equals("none")) {
                builder.environment().put("JTAK_DATA", each.getKey());
            }
            assertTrue(ended(builder.start(), OK).contains("with the data folder " + each.getValue()), each.getKey());
        }
    }

    @Test
    void anEmptyProgramFolderIsNotUsed() {
        String saved = System.getProperty("jtak.home");
        try {
            System.setProperty("jtak.home", " ");
            assertEquals(org.jtak.util.Proc.programFile().getParent().getParent(), Main.home());
        } finally {
            if (saved == null) {
                System.clearProperty("jtak.home");
            } else {
                System.setProperty("jtak.home", saved);
            }
        }
    }

    // The system's program that runs a command in a terminal takes the command in its own way on a Mac.
    private static Process inTerminal(List<String> command) throws IOException {
        List<String> whole = new ArrayList<>(List.of(TERMINAL.toString()));
        if (System.getProperty("os.name").startsWith("Mac")) {
            whole.addAll(List.of("-qe", "/dev/null"));
            whole.addAll(command);
        } else {
            whole.addAll(List.of("-qec", "'" + String.join("' '", command) + "'", "/dev/null"));
        }
        return new ProcessBuilder(whole).redirectErrorStream(true).start();
    }

    /** A terminal asks for the password without showing it. */
    @Test
    void aPasswordCanBeTypedInATerminal() throws Exception {
        assumeTrue(Files.isExecutable(TERMINAL), "this system has no program that makes a terminal");
        List<String> command = new ArrayList<>(ChildJava.java());
        command.addAll(List.of("-Djdk.console=java.base", "-cp", System.getProperty("java.class.path"), Main.class.getName(), "--data", dir.toString(), "user", "add", "typed"));
        assertFalse(typed(inTerminal(command), "Typed-pass-2026\n", OK).contains("Typed-pass-2026"), "the password was shown");
        command.set(command.size() - 1, "nobody");
        String refused = typed(inTerminal(command), END_OF_INPUT, FAILED);
        assertTrue(refused.contains("needs a password"), refused);
        run(OK, "typed", "user", "list");
        try (Server server = new Server(dir, "test")) {
            assertNotNull(server.directory.authenticate("typed", "Typed-pass-2026"));
        }
    }

    @Test
    void theLogIsAlsoWrittenToAFile() throws Exception {
        Path log = dir.resolve("logs").resolve("jtak.log");
        Files.createDirectories(log.getParent());
        run(FAILED, "missing.xml", "--log", log.toString(), "users", "import", dir.resolve("missing.xml").toString());
        assertTrue(Files.readString(log).contains("SEVERE JTAK Server stopped"));
    }

    @Test
    void hostNamesAreAddedOnceAndPutInTheCertificate() throws Exception {
        try (Server s = new Server(dir, "test")) {
            java.util.Map<String, String> names = java.util.Map.of("names", " tak.example.org, ,tak.example.org");
            for (int i = 0; i < 2; i++) {
                assertEquals(OK, AdminCommands.run(s, AdminCommands.ADD_HOST_NAMES, List.of(), names, List.of()).code());
                assertFalse(s.certNeedsRestart(), "the certificate in use does not name the new host");
                assertEquals(1, s.config().extraHostNames.stream().filter("tak.example.org"::equals).count());
                assertFalse(s.config().extraHostNames.contains(""));
            }
            assertEquals(OK, AdminCommands.run(s, AdminCommands.ADD_HOST_NAMES, List.of(), java.util.Map.of(), List.of()).code());
        }
    }
}
