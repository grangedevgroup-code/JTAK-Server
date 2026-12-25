package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.jtak.LiveServer.ADMIN;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.jtak.core.ServerPlugins;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
            assertNull(plugins.saveSettings("show", Map.of("rate", "", "loud", "true", "mode", "fast", "city", "Olympia", "pin", "1234")));
            logged(live, "show", "\"city\":\"Olympia\"");
            assertNull(plugins.saveSettings("show", Map.of("pin", ServerPlugins.SECRET_MASK)));
            logged(live, "show", "\"pin\":\"1234\"");
            live.get(ADMIN, "/api/server-plugins", "Olympia", "!1234");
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
}
