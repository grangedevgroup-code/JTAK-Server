package org.jtak;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import org.jtak.core.ServerPlugins;
import org.jtak.util.Json;
import org.jtak.util.KeptLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.jtak.LiveServer.ADMIN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** How plugins.json is read, and how plugin programs are started, set up, restarted and removed. */
class ServerPluginsTest {
    private static final long START_MILLIS = 60_000;
    private static final String PROGRAM = """
            public class Show {
                public static void main(String[] args) throws Exception {
                    for (int i = 0; i < Integer.parseInt(args[0]); i++) {
                        System.out.println("line " + i);
                    }
                    System.out.println("url " + System.getenv("JTAK_URL") + " stream " + System.getenv("JTAK_STREAM_URL"));
                    System.out.println("settings " + System.getenv("JTAK_PLUGIN_SETTINGS") + " extra " + System.getenv("EXTRA"));
                    System.out.println("folder " + java.nio.file.Path.of("").toAbsolutePath().getFileName());
                    if (args.length > 1) {
                        System.exit(Integer.parseInt(args[1]));
                    }
                    Thread.sleep(Long.MAX_VALUE);
                }
            }
            """;
    private static final String MANIFEST = """
            {"settings":[{"key":"rate","label":"Rate","type":"number","default":"5"},{"key":"loud","label":"Loud","type":"bool"},
            {"key":"mode","label":"Mode","type":"select","options":["slow","fast"]},{"key":"city","label":"City","required":true},
            {"key":"pin","label":"Pin","type":"secret"},{"label":"no key"},"not a setting"]}
            """;

    @TempDir
    private Path dir;

    private String refusal(String json) throws IOException {
        Path file = Files.writeString(dir.resolve("plugins.json"), json);
        return assertThrows(IOException.class, () -> ServerPlugins.readDefs(file)).getMessage();
    }

    @Test
    void mistakesInThePluginFileAreExplained() throws Exception {
        assertEquals(List.of(), ServerPlugins.readDefs(dir.resolve("missing.json")));
        assertEquals("plugins.json must hold a list of plugins", refusal("{}"));
        assertEquals("every entry in plugins.json must be an object", refusal("[1]"));
        assertTrue(refusal("[{\"name\":\"-a\",\"command\":\"x\"}]").contains("must start with a letter or digit"));
        assertEquals("two plugins are named A", refusal("[{\"name\":\"a\",\"command\":\"x\"},{\"name\":\"A\",\"command\":\"x\"}]"));
        assertEquals("plugin a has no command", refusal("[{\"name\":\"a\",\"command\":\" \"}]"));
        assertEquals("plugin a has an invalid environment variable name", refusal("[{\"name\":\"a\",\"command\":\"x\",\"env\":{\"B=C\":\"1\"}}]"));
        assertEquals("plugin a has an invalid environment variable name", refusal("[{\"name\":\"a\",\"command\":\"x\",\"env\":{\"\":\"1\"}}]"));
        assertEquals("plugin a has an invalid environment variable name", refusal("[{\"name\":\"a\",\"command\":\"x\",\"env\":{\"B\\u0000C\":\"1\"}}]"));
        List<ServerPlugins.Def> defs = List.of(new ServerPlugins.Def("full", "x", List.of("1"), "sub", Map.of("K", "v"), true, List.of("Blue"), false));
        ServerPlugins.writeDefs(dir.resolve("saved.json"), defs);
        assertEquals(defs, ServerPlugins.readDefs(dir.resolve("saved.json")));
    }

    private static ServerPlugins.Def show(LiveServer live, String name, String folder, String... args) throws IOException {
        Path work = live.server.plugins.pluginDir(name).resolve(folder);
        Files.createDirectories(work);
        Files.writeString(work.resolve("Show.java"), PROGRAM);
        Files.writeString(work.resolve("plugin.json"), MANIFEST);
        List<String> all = new java.util.ArrayList<>(List.of("Show.java"));
        all.addAll(List.of(args));
        return new ServerPlugins.Def(name, "java", all, folder, Map.of("EXTRA", "yes"), false, List.of("Blue"), true);
    }

    private static void apply(LiveServer live, ServerPlugins.Def... defs) throws IOException {
        ServerPlugins.writeDefs(live.server.dataDir.resolve("plugins.json"), List.of(defs));
        live.server.plugins.reload();
    }

    private static void logged(LiveServer live, String name, String text) throws Exception {
        String seen = ServerTest.waitFor(() -> String.valueOf(live.server.plugins.logs(name)), text, START_MILLIS);
        assertTrue(seen.contains(text), text + " in " + seen);
    }

    @Test
    void pluginsGetTheirSettingsAndAddress() throws Exception {
        try (LiveServer live = new LiveServer(c -> { })) {
            ServerPlugins plugins = live.server.plugins;
            apply(live, show(live, "Show", "work", "400"));
            logged(live, "show", "folder work");
            logged(live, "show", "url http://127.0.0.1:" + live.config.httpPort + " stream ws://");
            logged(live, "show", "settings {\"rate\":\"5\"} extra yes");
            assertTrue(plugins.logs("show").size() <= 300 && !plugins.logs("show").toString().contains("line 0,"), "the log keeps growing");
            String settings = "/api/server-plugins/show/settings";
            for (Map.Entry<String, String> bad : Map.of("rate", "fast", "loud", "maybe", "mode", "medium", "city", " ", "size", "1").entrySet()) {
                live.expect(400, ADMIN, "PUT", settings, LiveServer.json(bad.getKey(), bad.getValue()));
            }
            for (String odd : List.of("NaN", "1d", "0x1p3", "Infinity")) {
                assertEquals("Rate must be a number", plugins.saveSettings("show", Map.of("rate", odd)), odd);
            }
            assertEquals("setting city is too long", plugins.saveSettings("show", Map.of("city", "x".repeat(9000))));
            assertEquals("no server plugin named none", plugins.saveSettings("none", Map.of()));
            assertNull(plugins.saveSettings("show", Map.of("loud", "false", "mode", "", "city", "Olympia")));
            assertNull(plugins.saveSettings("show", Map.of("rate", "", "loud", "true", "mode", "fast", "city", "Olympia", "pin", "hidden-pin")));
            logged(live, "show", "\"city\":\"Olympia\"");
            assertNull(plugins.saveSettings("show", Map.of("pin", ServerPlugins.SECRET_MASK)));
            logged(live, "show", "\"pin\":\"hidden-pin\"");
            live.get(ADMIN, "/api/server-plugins", "Olympia", "!hidden-pin");
            assertFalse(plugins.setEnabled("none", true) || plugins.restart("none") || plugins.exists("none"));
            assertNull(plugins.logs("none"));
            assertNull(plugins.def("none"));
            assertTrue(plugins.setEnabled("show", false) && plugins.restart("show"));
            assertEquals("", plugins.httpAddr("show"));
            live.get(ADMIN, "/api/server-plugins", "\"disabled\"");
            Path token = plugins.pluginDir("Show").resolve(".token");
            Files.writeString(token, "damaged");
            assertTrue(plugins.setEnabled("show", true));
            assertEquals("true", ServerTest.waitFor(() -> String.valueOf(!Files.readString(token).equals("damaged")), "true", START_MILLIS));
            assertEquals(1, live.server.tokens.list(ServerPlugins.user("show")).size(), "the plugin kept its unusable token");
        }
    }

    private Process running(String name) throws IOException {
        Path program = Files.writeString(Files.createDirectories(dir.resolve(name)).resolve("Show.java"), PROGRAM);
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), program.toString(), "1")
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
    }

    /** The record of a killed server names a process by number and start time, and the number may belong to another program by now. */
    @Test
    void onlyThePluginsOfAKilledServerAreEnded() throws Exception {
        Process left = running("left");
        Process other = running("other");
        try (org.jtak.Server server = FederationTest.server("Restarted", ServerTest.freePort())) {
            ServerPlugins plugins = server.plugins;
            long started = left.info().startInstant().orElseThrow().toEpochMilli();
            Map<String, String> records = Map.of("left", left.pid() + " " + started, "other", other.pid() + " " + (started - 3_600_000),
                    "number", String.valueOf(other.pid()), "damaged", "damaged", "empty", "");
            for (Map.Entry<String, String> e : records.entrySet()) {
                Files.writeString(Files.createDirectories(plugins.pluginDir(e.getKey())).resolve(".running"), e.getValue());
            }
            Files.createDirectories(plugins.pluginDir("stopped"));
            server.start();
            assertTrue(left.waitFor(5, java.util.concurrent.TimeUnit.SECONDS), "the plugin of the killed server still runs");
            assertTrue(other.isAlive(), "a program with a reused process number was ended");
            for (String name : records.keySet()) {
                assertFalse(Files.exists(plugins.pluginDir(name).resolve(".running")), name + " kept its record");
            }
        } finally {
            left.destroyForcibly();
            other.destroyForcibly();
        }
    }

    @Test
    void aPluginIsRecordedOnlyWhileItRuns() throws Exception {
        try (LiveServer live = new LiveServer(c -> { })) {
            apply(live, show(live, "Show", "", "1"));
            logged(live, "show", "line 0");
            Path record = live.server.plugins.pluginDir("Show").resolve(".running");
            assertTrue(Files.readString(record).startsWith(Json.objects(Json.map("all", live.server.plugins.status()), "all").getFirst().get("pid") + " "));
            assertTrue(live.server.plugins.setEnabled("show", false));
            assertFalse(Files.exists(record), "a stopped plugin kept its record");
        }
    }

    @Test
    void aPluginOnAServerWithOnlyHttpsGetsItsHttpsAddress() throws Exception {
        try (LiveServer live = new LiveServer(c -> {
            c.httpPort = 0;
            c.bind = "0.0.0.0";
        })) {
            apply(live, show(live, "show", "", "1"));
            logged(live, "show", "url https://127.0.0.1:" + live.config.httpsPort + " stream wss://127.0.0.1:" + live.config.httpsPort + "/api/stream");
        }
    }

    @Test
    void aPluginThatIgnoresStoppingIsEnded() throws Exception {
        try (LiveServer live = new LiveServer(c -> { })) {
            Path work = Files.createDirectories(live.server.plugins.pluginDir("stubborn"));
            Files.writeString(work.resolve("Stubborn.java"), """
                    public class Stubborn {
                        public static void main(String[] args) throws Exception {
                            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                                while (true) {
                                    java.util.concurrent.locks.LockSupport.park();
                                }
                            }));
                            System.out.println("pid " + ProcessHandle.current().pid() + ".");
                            Thread.sleep(Long.MAX_VALUE);
                        }
                    }
                    """);
            apply(live, new ServerPlugins.Def("stubborn", "java", List.of("Stubborn.java"), "", Map.of(), false, List.of(), true));
            logged(live, "stubborn", "pid ");
            String log = live.server.plugins.logs("stubborn").toString();
            int start = log.indexOf("pid ") + "pid ".length();
            ProcessHandle process = ProcessHandle.of(org.jtak.util.Numbers.wholeNumber(log.substring(start, log.indexOf('.', start)))).orElseThrow();
            assertTrue(live.server.plugins.setEnabled("stubborn", false));
            process.onExit().get(START_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertFalse(process.isAlive());
        }
    }

    @Test
    void aPluginThatStopsIsStartedAgain() throws Exception {
        try (LiveServer live = new LiveServer(c -> { })) {
            ServerPlugins plugins = live.server.plugins;
            Path tool = plugins.pluginDir("lost").resolve("bin");
            Files.createDirectories(tool);
            apply(live, show(live, "quits", "", "1", "3"), new ServerPlugins.Def("lost", "bin/none", List.of(), "", Map.of(), false, List.of(), true));
            logged(live, "quits", "plugin exited with status 3; starting again in 1s");
            logged(live, "quits", "starting again in 2s");
            logged(live, "lost", "starting again in 1s");
            live.get(ADMIN, "/api/server-plugins", "exited with status 3");
            Path file = live.server.dataDir.resolve("plugins.json");
            Files.writeString(file, "not json at all");
            plugins.reload();
            assertEquals(List.of("lost", "quits"), plugins.names(), "a damaged plugins.json stopped the plugins");
            assertNotNull(live.server.directory.user(ServerPlugins.user("quits")));
            apply(live);
            assertEquals(List.of(), plugins.names());
            assertNull(live.server.directory.user(ServerPlugins.user("quits")), "a removed plugin kept its account");
            assertEquals(List.of(), live.server.tokens.list(ServerPlugins.user("quits")));
        }
    }

    @Test
    void aPluginManifestThatCannotBeUsedCountsAsNone() throws Exception {
        try (LiveServer live = new LiveServer(c -> {
            c.httpsPort = c.httpPort;
            c.httpPort = 0;
        })) {
            ServerPlugins plugins = live.server.plugins;
            ServerPlugins.Def def = show(live, "secure", "", "1");
            apply(live, def);
            logged(live, "secure", "url https://127.0.0.1:" + live.config.httpsPort + " stream wss://");
            Path manifest = plugins.pluginDir("secure").resolve("plugin.json");
            Files.writeString(manifest, "{");
            assertEquals(Map.of(), plugins.manifest(def));
            Files.writeString(manifest, Json.write(Json.map("name", "x".repeat(1 << 20))));
            assertEquals(Map.of(), plugins.manifest(def));
            Path away = dir.toAbsolutePath();
            assertEquals(away, plugins.workDir(new ServerPlugins.Def("away", "x", List.of(), away.toString(), Map.of(), false, List.of(), true)));
        }
    }

    private static Object processOf(LiveServer live, String name) {
        return live.server.plugins.status().stream().filter(p -> name.equals(p.get("name"))).findFirst().orElseThrow().get("pid");
    }

    @Test
    void changingOnePluginLeavesTheOthersRunning() throws Exception {
        try (LiveServer live = new LiveServer(c -> c.bind = "::1")) {
            ServerPlugins.Def stays = show(live, "stays", "", "1");
            ServerPlugins.Def changes = show(live, "changes", "", "1");
            ServerPlugins.Def off = new ServerPlugins.Def("off", "java", List.of("None.java"), "", Map.of(), false, List.of(), false);
            apply(live, stays, changes, off);
            logged(live, "stays", "url http://[::1]:" + live.config.httpPort);
            logged(live, "changes", "folder");
            Object kept = processOf(live, "stays");
            Object replaced = processOf(live, "changes");
            assertNull(live.server.plugins.saveSettings("off", Map.of("any", "value")));
            apply(live, stays, new ServerPlugins.Def("changes", "java", changes.args(), "", Map.of("EXTRA", "new"), false, List.of("Blue"), true), off);
            logged(live, "changes", "extra new");
            assertEquals(kept, processOf(live, "stays"), "a plugin that did not change was restarted");
            assertFalse(replaced.equals(processOf(live, "changes")));
        }
    }

    /** What a plugin prints without ever ending the line must not fill the memory of the server. */
    @Test
    void endlessAndOddLinesAreCut() throws Exception {
        try (LiveServer live = new LiveServer(c -> { })) {
            Path work = Files.createDirectories(live.server.plugins.pluginDir("loud"));
            Files.writeString(work.resolve("Loud.java"), """
                    public class Loud {
                        public static void main(String[] args) throws Exception {
                            System.out.print("both\\r\\nprogress 1\\rprogress 2\\n");
                            String block = "x".repeat(1 << 16);
                            for (int i = 0; i < 100; i++) {
                                System.out.print(block);
                            }
                            System.out.print("\\nno end");
                            System.out.flush();
                        }
                    }
                    """);
            apply(live, new ServerPlugins.Def("loud", "java", List.of("Loud.java"), "", Map.of(), false, List.of(), true));
            logged(live, "loud", "exited with status 0");
            List<String> lines = live.server.plugins.logs("loud");
            assertTrue(lines.stream().allMatch(l -> l.length() < 5000), "a line was kept whole");
            assertEquals(List.of("both", "progress 1", "progress 2"), lines.stream().skip(1).limit(3).map(l -> l.substring(l.indexOf("  ") + 2)).toList());
            assertTrue(lines.toString().contains("  no end"), "the last line without an end is missing");
        }
    }

    @Test
    void theMenuShowsOnlyPagesThatCanBeOpened() throws Exception {
        try (LiveServer live = new LiveServer(c -> { })) {
            ServerPlugins.Def open = show(live, "open", "", "1");
            ServerPlugins.Def chiefs = show(live, "chiefs", "", "1");
            ServerPlugins.Def plain = show(live, "plain", "", "1");
            ServerPlugins.Def off = show(live, "off", "", "1");
            Path folder = live.server.plugins.pluginDir("open").getParent();
            Files.writeString(folder.resolve("open/plugin.json"), "{\"http\":true,\"page\":\"Weather\"}");
            Files.writeString(folder.resolve("chiefs/plugin.json"), "{\"http\":true,\"adminOnly\":true}");
            Files.writeString(folder.resolve("off/plugin.json"), "{\"http\":true}");
            apply(live, open, chiefs, plain, new ServerPlugins.Def("off", "java", off.args(), "", Map.of(), false, List.of(), false));
            assertEquals(List.of("Weather"), live.server.plugins.pages(false).stream().map(p -> p.get("page")).toList());
            assertEquals(List.of("chiefs", "Weather"), live.server.plugins.pages(true).stream().map(p -> p.get("page")).toList());
        }
    }

    private static void whileClosed(Path folder, Runnable step) throws Exception {
        try (LockedFolder closed = LockedFolder.closed(folder)) {
            step.run();
            assertNotNull(closed);
        }
    }

    /** A plugin that is taken off the list loses its account and settings, so an unreadable list must not count as an empty one. */
    @Test
    void pluginsKeepTheirSettingsWhileTheListCannotBeRead() throws Exception {
        try (LiveServer live = new LiveServer(c -> { })) {
            ServerPlugins plugins = live.server.plugins;
            apply(live, show(live, "Show", "", "1"));
            logged(live, "show", "line 0");
            assertNull(plugins.saveSettings("show", Map.of("city", "Olympia")));
            try (KeptLog log = new KeptLog(ServerPlugins.class)) {
                Path list = live.server.dataDir.resolve("plugins.json");
                Path aside = live.server.dataDir.resolve("plugins.aside");
                // The server looks at the list on its own, but not while this holds the lock.
                synchronized (plugins) {
                    Files.move(list, aside);
                    Files.createDirectory(list);
                    plugins.reload();
                    plugins.reload();
                    Files.delete(list);
                    Files.move(aside, list);
                }
                assertEquals(1, log.count("plugins.json cannot be read"), "the same trouble was reported at every check");
            }
            assertTrue(plugins.exists("show"), "the plugin was removed because its list could not be read");
            assertTrue(plugins.status().toString().contains("Olympia"), "the settings of the plugin were deleted");
            Files.delete(live.server.dataDir.resolve("plugins.json"));
            plugins.reload();
            assertFalse(plugins.exists("show"));
        }
    }

    @Test
    void aServerStartsWhenThePluginFoldersCannotBeOpened() throws Exception {
        try (LiveServer live = new LiveServer(c -> { })) {
            Path folders = Files.createDirectories(live.server.dataDir.resolve("plugins"));
            whileClosed(folders, live.server.plugins::start);
            apply(live, show(live, "Show", "", "1"));
            logged(live, "show", "line 0");
        }
    }

    @Test
    void aPluginRunsEvenWhenItCannotBeRecorded() throws Exception {
        try (LiveServer live = new LiveServer(c -> { })) {
            Files.createDirectories(live.server.plugins.pluginDir("Show").resolve(".running/in the way"));
            apply(live, show(live, "Show", "", "1"));
            logged(live, "show", "line 0");
        }
    }

    @Test
    void aFolderOfSomeoneElseCanHoldTheList() throws Exception {
        Path shared = Path.of(System.getProperty("java.io.tmpdir"));
        Path list = Files.createTempDirectory(dir, "own").resolve("plugins.json");
        Path elsewhere = shared.resolve("jtak-plugins-" + java.util.UUID.randomUUID() + ".json");
        try {
            for (Path file : List.of(list, elsewhere)) {
                ServerPlugins.writeDefs(file, List.of(new ServerPlugins.Def("a", "java", List.of(), "", Map.of(), false, List.of(), true)));
                assertEquals("a", ServerPlugins.readDefs(file).getFirst().name());
            }
        } finally {
            Files.deleteIfExists(elsewhere);
        }
    }

    @Test
    void whatIsLeftOfARemovedPluginIsReported() throws Exception {
        try (LiveServer live = new LiveServer(c -> { }); KeptLog log = new KeptLog(ServerPlugins.class)) {
            ServerPlugins plugins = live.server.plugins;
            apply(live, show(live, "Show", "", "1"));
            logged(live, "show", "line 0");
            assertNull(plugins.saveSettings("show", Map.of("rate", " 2.5 ")));
            Path token = plugins.pluginDir("Show").resolve(".token");
            plugins.setEnabled("show", false);
            Files.delete(token);
            Files.createDirectories(token.resolve("in the way"));
            apply(live);
            assertFalse(plugins.exists("show"));
            assertTrue(log.has("could not remove the account of plugin Show"), log.lines::toString);
        }
    }

    @Test
    void theListIsSavedInAFolderOfSomeoneElse() throws Exception {
        Path shared = Path.of("/dev/shm");
        assumeTrue(Files.isWritable(shared) && Files.getOwner(shared).getName().equals("root") && !org.jtak.util.Proc.isAdministrator(),
                "no folder here is writable and owned by someone else");
        Path file = shared.resolve("jtak-test-" + java.util.UUID.randomUUID() + ".json");
        try {
            ServerPlugins.writeDefs(file, List.of());
            assertEquals("[]", Files.readString(file).strip());
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        } finally {
            Files.deleteIfExists(file);
        }
    }

    /** A quick second edit can leave a file with a time and size that look like the first one's. */
    @Test
    void everyEditOfThePluginListIsNoticed() throws Exception {
        try (LiveServer live = new LiveServer(c -> { })) {
            Path file = live.server.dataDir.resolve("plugins.json");
            ServerPlugins.Def one = new ServerPlugins.Def("one", "bin/none", List.of(), "", Map.of(), false, List.of(), false);
            ServerPlugins.Def two = new ServerPlugins.Def("two", "bin/none", List.of(), "", Map.of(), false, List.of(), false);
            long time = 1_800_000_000_000L;
            ServerPlugins.writeDefs(file, List.of(one));
            Files.setLastModifiedTime(file, FileTime.fromMillis(time));
            live.server.plugins.reload();
            long firstSize = Files.size(file);
            ServerPlugins.writeDefs(file, List.of(two));
            Files.setLastModifiedTime(file, FileTime.fromMillis(time));
            live.server.plugins.reload();
            assertEquals(List.of("two"), live.server.plugins.names(), "an edit of the same size was missed");
            ServerPlugins.writeDefs(file, List.of(one, two));
            Files.setLastModifiedTime(file, FileTime.fromMillis(time ^ firstSize ^ Files.size(file)));
            live.server.plugins.reload();
            assertEquals(List.of("one", "two"), live.server.plugins.names(), "an edit moments later was missed");
            Files.delete(file);
            live.server.plugins.reload();
            assertEquals(List.of(), live.server.plugins.names(), "the plugins outlived their list");
        }
    }

    @Test
    void aPluginProgramIsFoundByItsNameOrItsPath() throws Exception {
        try (LiveServer live = new LiveServer(c -> { })) {
            ServerPlugins.Def byName = new ServerPlugins.Def("by-name", "java.exe", List.of("--version"), "", Map.of(), false, List.of(), true);
            ServerPlugins.Def longName = new ServerPlugins.Def("long-name", "x".repeat(5000), List.of(), "", Map.of(), false, List.of(), true);
            apply(live, byName, longName);
            logged(live, "by-name", "Runtime Environment");
            logged(live, "long-name", "JTAK: ");
            assertTrue(live.server.plugins.logs("long-name").stream().allMatch(l -> l.length() < 2100), "a long line was kept whole");
            assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "the programs of this test are shell scripts");
            Path folder = Files.createDirectories(live.server.plugins.pluginDir("scripts"));
            for (String name : List.of("run.sh", "odd\\run.sh")) {
                assertTrue(Files.writeString(folder.resolve(name), "#!/bin/sh\nprintf '%s\\n' \"this is $0\"\n").toFile().setExecutable(true));
            }
            for (String command : List.of("./run.sh", "odd\\run.sh", folder.resolve("run.sh").toString())) {
                apply(live, new ServerPlugins.Def("scripts", command, List.of(), "", Map.of(), false, List.of(), true));
                logged(live, "scripts", "this is " + folder.resolve(command));
            }
        }
    }

    @Test
    void theAccountOfAPluginFollowsItsSettings() throws Exception {
        try (LiveServer live = new LiveServer(c -> c.bind = "")) {
            String user = ServerPlugins.user("show");
            apply(live, show(live, "show", "", "1"));
            logged(live, "show", "url http://127.0.0.1:" + live.config.httpPort);
            Path token = live.server.plugins.pluginDir("show").resolve(".token");
            String first = Files.readString(token);
            for (boolean isAdmin : new boolean[] {true, false}) {
                apply(live, new ServerPlugins.Def("show", "java", List.of("Show.java", "2"), "", Map.of(), isAdmin, List.of("Red"), true));
                logged(live, "show", "url ");
                assertEquals(isAdmin, live.server.directory.user(user).admin());
                assertEquals(List.of("Red"), live.server.directory.user(user).inGroups());
            }
            for (List<List<String>> groups : List.of(List.of(List.of("Red"), List.of("Blue")), List.of(List.of("Blue"), List.of("Red")))) {
                live.server.directory.putUser(user, null, false, groups.getFirst(), groups.getLast());
                assertTrue(live.server.plugins.restart("show"));
                ServerTest.waitFor(() -> live.server.directory.user(user).inGroups() + " " + live.server.directory.user(user).outGroups(), "[Red] [Red]", START_MILLIS);
                assertEquals(List.of("Red"), live.server.directory.user(user).inGroups());
                assertEquals(List.of("Red"), live.server.directory.user(user).outGroups());
            }
            assertEquals(first, Files.readString(token), "a changed plugin lost its token");
        }
    }

    @Test
    void aServerWithoutWebOrDevicePortsSaysSoToItsPlugins() throws Exception {
        try (LiveServer live = new LiveServer(c -> {
            c.httpPort = 0;
            c.httpsPort = 0;
            c.tcpPort = 0;
            c.bind = "::";
        })) {
            apply(live, show(live, "show", "", "1"));
            logged(live, "show", "url null stream null");
        }
    }

    @Test
    void switchingAndRenamingPluginsInTheFile() throws Exception {
        LiveServer live = new LiveServer(c -> { });
        ServerPlugins plugins = live.server.plugins;
        try (live) {
            ServerPlugins.Def on = show(live, "show", "", "1");
            ServerPlugins.Def off = new ServerPlugins.Def("show", on.command(), on.args(), on.dir(), on.env(), on.admin(), on.groups(), false);
            ServerPlugins.Def renamed = new ServerPlugins.Def("SHOW", on.command(), on.args(), on.dir(), on.env(), on.admin(), on.groups(), false);
            apply(live, on);
            logged(live, "show", "url ");
            apply(live, off);
            live.get(ADMIN, "/api/server-plugins", "\"disabled\"");
            apply(live, renamed);
            assertEquals(List.of("SHOW"), plugins.names());
            assertEquals("", plugins.httpAddr("none"));
            Map<String, Object> empty = new java.util.HashMap<>();
            empty.put("rate", null);
            empty.put("mode", "");
            empty.put("loud", "false");
            assertNull(plugins.saveSettings("show", empty));
            assertEquals(Map.of("loud", "false", "mode", "", "rate", ""), plugins.settings(plugins.def("show"), Map.of()));
        }
        ServerPlugins.writeDefs(live.server.dataDir.resolve("plugins.json"), List.of());
        plugins.reload();
        assertEquals(List.of("SHOW"), plugins.names(), "a closed server read the list of plugins");
    }

    @Test
    void aPluginSwitchedOnWhileTheServerClosesIsNotStarted() throws Exception {
        try (LiveServer live = new LiveServer(c -> { })) {
            apply(live, new ServerPlugins.Def("late", "java", List.of("--version"), "", Map.of(), false, List.of(), false));
            live.server.plugins.close();
            assertTrue(live.server.plugins.setEnabled("late", true));
            Thread.sleep(300);
            assertEquals(List.of(), live.server.plugins.logs("late"));
        }
    }
}
