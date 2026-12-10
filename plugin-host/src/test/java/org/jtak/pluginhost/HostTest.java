package org.jtak.pluginhost;

import org.jtak.Config;
import org.jtak.Server;
import org.jtak.cot.CotEvent;
import org.jtak.cot.StreamReader;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import tak.server.plugins.PluginInfo;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Runs plugins written against the TAK Server plugin SDK on a live JTAK server. */
class HostTest {
    static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    /** A plain TCP TAK client. */
    static final class Tak implements AutoCloseable {
        final Socket socket;
        final OutputStream out;
        final BlockingQueue<CotEvent> events = new ArrayBlockingQueue<>(1000);

        Tak(int port) throws IOException {
            socket = new Socket("127.0.0.1", port);
            out = socket.getOutputStream();
            StreamReader reader = new StreamReader(socket.getInputStream(), 1 << 20);
            Thread.ofVirtual().start(() -> {
                try {
                    StreamReader.Frame f;
                    while ((f = reader.next()) != null) {
                        if (!f.protobuf()) {
                            events.add(CotEvent.parse(f.data()));
                        }
                    }
                } catch (IOException | RuntimeException e) {
                    events.add(CotEvent.create("closed", "closed", 1));
                }
            });
        }

        void send(String uid, String type, String callsign) throws IOException {
            CotEvent e = CotEvent.create(uid, type, 300);
            e.lat = 10;
            e.lon = 20;
            e.detail.add("contact").attr("callsign", callsign).attr("endpoint", "*:-1:stcp");
            out.write(e.toXmlString().getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        CotEvent next(String uid, long ms) throws InterruptedException {
            long end = System.currentTimeMillis() + ms;
            while (System.currentTimeMillis() < end) {
                CotEvent e = events.poll(Math.max(1, end - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
                if (e != null && uid.equals(e.uid)) {
                    return e;
                }
            }
            return null;
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    /** Compiles the example plugins, against the official SDK jar when jtak.officialSdk names one. */
    static Path buildPlugins(Path dir) throws Exception {
        Path src = Path.of(HostTest.class.getResource("/testplugins").toURI());
        Path classes = Files.createDirectories(dir.resolve("classes"));
        List<String> files;
        try (Stream<Path> s = Files.walk(src)) {
            files = s.filter(p -> p.toString().endsWith(".java")).map(Path::toString).toList();
        }
        String sdk = System.getProperty("jtak.officialSdk", "");
        String cp = (sdk.isEmpty() ? "" : sdk + java.io.File.pathSeparator) + System.getProperty("java.class.path");
        List<String> args = new ArrayList<>(List.of("-d", classes.toString(), "-cp", cp, "--release", "21", "-proc:none"));
        args.addAll(files);
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assertEquals(0, javac.run(null, null, null, args.toArray(String[]::new)), "the example plugins did not compile");
        Path lib = Files.createDirectories(dir.resolve("lib"));
        Path jar = lib.resolve("example-plugins.jar");
        try (JarOutputStream j = new JarOutputStream(Files.newOutputStream(jar));
                Stream<Path> s = Files.walk(classes)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) {
                j.putNextEntry(new JarEntry(classes.relativize(p).toString().replace('\\', '/')));
                j.write(Files.readAllBytes(p));
                j.closeEntry();
            }
        }
        return lib;
    }

    @Test
    void officialStylePluginsSendReceiveInterceptAndAnswerData() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        Path dir = Files.createTempDirectory("jtak-host");
        Path lib = buildPlugins(dir);
        Path conf = Files.createDirectories(dir.resolve("conf").resolve("plugins"));
        Files.writeString(conf.resolve("example.EchoPlugin.yaml"), "echo:\n  prefix: ECHO-\nsystem:\n  enable: true\nserver: secret\n");
        Path data = Files.createDirectories(dir.resolve("data"));
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = freePort();
        c.httpPort = freePort();
        c.udpPort = 0;
        c.tlsPort = 0;
        c.httpsPort = 0;
        c.enrollPort = 0;
        c.multicastEnabled = false;
        c.video.put("enabled", false);
        c.save(data.resolve("config.json"));
        Server s = new Server(data, "test");
        s.directory.putUser("pluginhost", "pluginhostpass1", true, List.of(), List.of());
        String token = s.tokens.create("pluginhost", "plugin host", 1).token();
        Manager manager = new Manager();
        HttpApi http = new HttpApi(manager);
        Bridge bridge = null;
        try {
            s.start();
            Jtak jtak = new Jtak("http://127.0.0.1:" + c.httpPort, token);
            bridge = new Bridge(jtak, manager);
            RestApis rest = new RestApis(jtak);
            Host.init(conf, () -> "http://127.0.0.1:" + c.httpPort, rest, rest, rest, rest, bridge, n -> { });
            manager.load(lib);
            assertEquals(3, manager.all().size(), "the plugin classes were not all found");
            int hp = freePort();
            http.start("127.0.0.1:" + hp);
            bridge.start();
            manager.startEnabled();

            PluginInfo broken = manager.find("example.BrokenPlugin").info;
            assertTrue(!broken.isStarted() && String.valueOf(broken.getExceptionMessage()).contains("broken on purpose"));
            PluginInfo echo = manager.find("Echo").info;
            assertTrue(echo.isStarted() && echo.isSender() && echo.isReceiver() && !echo.isInterceptor());
            assertEquals("1.2.3", echo.getVersion());
            assertTrue(manager.find("Tagger").info.isInterceptor());

            try (Tak a = new Tak(c.tcpPort); Tak b = new Tak(c.tcpPort)) {
                Thread.sleep(300);
                CotEvent tagged = null;
                long until = System.currentTimeMillis() + 15_000;
                for (int i = 0; tagged == null && System.currentTimeMillis() < until; i++) {
                    a.send("ANDROID-" + i, "a-f-G-U-C", "Alpha");
                    CotEvent got = b.next("ANDROID-" + i, 1500);
                    if (got != null && got.callsign().equals("Alpha [tagged]")) {
                        tagged = got;
                    } else {
                        Thread.sleep(250);
                    }
                }
                assertNotNull(tagged, "the interceptor never changed a message");
                CotEvent echoed = b.next("ECHO-" + tagged.uid, 5000);
                assertNotNull(echoed, "the receiver's reply never reached a TAK client");
                assertEquals("a-u-G", echoed.type);
                assertTrue(echoed.callsign().startsWith("echo of Alpha [tagged]"), echoed.callsign());

                a.send("HOSTILE-1", "a-h-G", "Bad");
                a.send("ANDROID-AFTER", "a-f-G-U-C", "Bravo");
                assertNotNull(b.next("ANDROID-AFTER", 5000));
                assertNull(b.next("HOSTILE-1", 1000), "the interceptor did not drop the hostile marker");

                HttpClient hc = HttpClient.newHttpClient();
                String base = "http://127.0.0.1:" + hp + "/official/";
                HttpResponse<String> got = hc.send(HttpRequest.newBuilder(URI.create(base + "example.EchoPlugin/submit?q=hi")).build(),
                        HttpResponse.BodyHandlers.ofString());
                Map<String, Object> v = Json.parseObject(got.body());
                assertEquals("hi", v.get("q"));
                assertTrue(Json.num(v, "seen", 0) >= 1);
                HttpResponse<String> up = hc.send(HttpRequest.newBuilder(URI.create(base + "example.EchoPlugin/submit/result"))
                        .PUT(HttpRequest.BodyPublishers.ofString("abc")).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals("ABC", up.body());

                assertEquals(
                        403,
                        hc.send(
                                        HttpRequest.newBuilder(
                                                        URI.create(
                                                                "http://127.0.0.1:"
                                                                        + hp
                                                                        + "/official/toggle?name=Tagger&status=false"))
                                                .POST(HttpRequest.BodyPublishers.noBody())
                                                .build(),
                                        HttpResponse.BodyHandlers.ofString())
                                .statusCode());
                assertEquals(
                        200,
                        hc.send(
                                        HttpRequest.newBuilder(
                                                        URI.create(
                                                                "http://127.0.0.1:"
                                                                        + hp
                                                                        + "/official/toggle?name=Tagger&status=false"))
                                                .header("X-JTAK-Admin", "true")
                                                .POST(HttpRequest.BodyPublishers.noBody())
                                                .build(),
                                        HttpResponse.BodyHandlers.ofString())
                                .statusCode());
                a.send("ANDROID-PLAIN", "a-f-G-U-C", "Charlie");
                CotEvent plain = b.next("ANDROID-PLAIN", 5000);
                assertNotNull(plain);
                assertEquals("Charlie", plain.callsign(), "a stopped interceptor still changed messages");
            }

            com.bbn.marti.sync.Metadata md = new com.bbn.marti.sync.Metadata();
            md.set(com.bbn.marti.sync.Metadata.Field.Name, "notes.txt");
            md.set(com.bbn.marti.sync.Metadata.Field.MIMEType, "text/plain");
            md.set(com.bbn.marti.sync.Metadata.Field.Keywords, new String[] {"plugin"});
            com.bbn.marti.sync.Metadata stored =
                    rest.newFile(
                            md,
                            new java.io.ByteArrayInputStream(
                                    "hello file".getBytes(StandardCharsets.UTF_8)));
            String hash = stored.getHash();
            assertNotNull(hash, "newFile returned no hash");
            assertEquals("hello file", new String(rest.readFileContent(hash).readAllBytes(), StandardCharsets.UTF_8));
            assertEquals("notes.txt", rest.getMetadataByHash(hash).getFirst().getFirst(com.bbn.marti.sync.Metadata.Field.Name));

            rest.create("feed-1", "Plugin feed", List.of("t"));
            assertTrue(rest.getAllPluginDataFeeds().stream().anyMatch(f -> f.getUuid().equals("feed-1")), "the data feed was not created");

            com.bbn.marti.sync.model.Mission m = rest.createMission("plugin-mission", "PLUGIN-1", new String[0], "made by a plugin", null, null,
                    null, null, null, null, "public", null, null, null, null);
            assertNotNull(m);
            assertEquals("plugin-mission", m.getName());
            com.bbn.marti.remote.sync.MissionContent mc = new com.bbn.marti.remote.sync.MissionContent();
            mc.getHashes().add(hash);
            rest.addMissionContent("plugin-mission", mc, "PLUGIN-1");
            rest.setKeywords("plugin-mission", List.of("alpha", "bravo"), "PLUGIN-1");
            com.bbn.marti.sync.model.Mission read = rest.readMission("plugin-mission", false, false, null, null, null);
            assertEquals("made by a plugin", read.getDescription());
            assertTrue(read.getContents().stream().anyMatch(r -> hash.equals(r.getHash())), "the file was not added to the mission");
            assertEquals(java.util.Set.of("alpha", "bravo"), read.getKeywords());
            assertTrue(rest.getAllMissions(false, false, null).stream().anyMatch(x -> x.getName().equals("plugin-mission")));
            rest.deleteMission("plugin-mission", "PLUGIN-1", false);
            rest.deleteFile(hash);
        } finally {
            manager.stopAll();
            if (bridge != null) {
                bridge.close();
            }
            http.stop();
            s.close();
        }
    }

    @Test
    void configurationHidesReservedKeysAndReadsNestedValues() throws Exception {
        Path conf = Files.createTempDirectory("jtak-conf");
        Files.writeString(conf.resolve(FakeY.class.getName() + ".yaml"), "a:\n  b: 3\n  c: [1, 2]\nsystem:\n  enable: false\ntak: hidden\n");
        Host.init(conf, () -> "", null, null, null, null, (p, m, f) -> { }, n -> { });
        tak.server.plugins.PluginConfiguration pc = new tak.server.plugins.PluginConfiguration(FakeY.class);
        assertEquals(3, pc.getProperty("a.b"));
        assertEquals(List.of("a", "a.b", "a.c"), pc.getProperties());
        assertNull(pc.getProperty("system"));
        assertNull(pc.getProperty("tak"));
    }

    @Test
    void configurationParsesWithTheCallersMapper() throws Exception {
        Path conf = Files.createTempDirectory("jtak-conf");
        Files.writeString(conf.resolve(FakeZ.class.getName() + ".yaml"), "name: alpha\nextra: 1\n");
        Host.init(conf, () -> "", null, null, null, null, (p, m, f) -> { }, n -> { });
        tak.server.plugins.PluginConfiguration pc = new tak.server.plugins.PluginConfiguration(FakeZ.class);
        assertThrows(Exception.class, () -> pc.parseConfigToObject(Settings.class));
        var lenient = new com.fasterxml.jackson.databind.ObjectMapper(
                new com.fasterxml.jackson.dataformat.yaml.YAMLFactory())
                .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        assertEquals("alpha", pc.parseConfigToObject(Settings.class, lenient).name);
    }

    /** A plugin settings object with one field. */
    public static final class Settings {
        public String name;
    }

    /** Stands in for a plugin class. */
    static final class FakeY {
    }

    /** Stands in for a second plugin class. */
    static final class FakeZ {
    }
}
