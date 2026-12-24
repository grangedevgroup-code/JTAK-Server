package org.jtak;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

class CommandLineTest {
    private static final int OK = 0;
    private static final int FAILED = 1;
    private static final int WRONG_USE = 2;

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
        run(WRONG_USE, "usage: jtak", "package", "tcp");
        run(WRONG_USE, "usage: jtak", "plugin", "dance");
        assertFalse(Files.exists(dir.resolve("plugins.json")));
    }

    @Test
    void usersAreAddedChangedAndRemoved() throws Exception {
        run(OK, "CA fingerprint", "init");
        assertTrue(Files.isRegularFile(dir.resolve("admin-password.txt")));
        run(WRONG_USE, "needs a name", "user", "add");
        run(OK, "saved user dana", "user", "add", "dana", "--groups=Red, ,Blue", "--password", "Dana-pass-2026");
        run(OK, "dana in=[Red, Blue] out=[Red, Blue]", "user", "list");
        run(FAILED, "already exists", "user", "add", "dana", "--password", "Dana-pass-2026");
        run(FAILED, "user failed", "user", "add", "weak", "--password", "x");
        String made = run(OK, "password: ", "user", "add", "erin", "--admin");
        String password = made.substring(made.indexOf("password: ") + "password: ".length()).strip();
        System.setIn(new ByteArrayInputStream("Typed-pass-2026\n".getBytes(StandardCharsets.UTF_8)));
        assertFalse(run(OK, "password changed for dana", "user", "passwd", "dana").contains("Typed-pass"));
        run(FAILED, "no such user", "user", "passwd", "nobody", "--password", "Nobody-pass-2026");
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
    }

    @Test
    void pluginsAreListedAddedAndRemoved() throws Exception {
        run(OK, "No server plugins", "plugin", "list");
        run(WRONG_USE, "needs a name and a command", "plugin", "add", "alone");
        run(WRONG_USE, "plugin names use letters", "plugin", "add", "bad name", "--", "run");
        run(OK, "Saved plugin watch", "plugin", "add", "watch", "--admin", "--disabled", "--groups", "Red,,Blue", "--", "tool", "--flag", "x");
        run(OK, "watch (disabled) (admin): tool --flag x", "plugin");
        assertEquals(List.of("Red", "Blue"), org.jtak.core.ServerPlugins.readDefs(dir.resolve("plugins.json")).getFirst().groups());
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
        assertEquals("tak.example", Config.load(dir.resolve("config.json")).address);
        run(OK, "would run: ", "uninstall", "--dry-run");
    }

    @Test
    void controlCommandsNeedAnAdministrator() throws Exception {
        assumeFalse(Main.isAdmin(), "this account may control the computer");
        for (String command : List.of("restart", "reboot", "update", "tailscale", "zerotier")) {
            run(FAILED, command + " needs root", command);
        }
        run(FAILED, "install needs root", "install");
        run(FAILED, "uninstall needs root", "uninstall");
        run(FAILED, "the agent needs root", "agent");
    }

    @Test
    void theLogIsAlsoWrittenToAFile() throws Exception {
        Path log = dir.resolve("logs").resolve("jtak.log");
        Files.createDirectories(log.getParent());
        run(FAILED, "missing.xml", "--log", log.toString(), "users", "import", dir.resolve("missing.xml").toString());
        assertTrue(Files.readString(log).contains("SEVERE JTAK Server stopped"));
    }
}
