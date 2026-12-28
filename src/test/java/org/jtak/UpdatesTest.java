package org.jtak;

import com.sun.net.httpserver.HttpServer;
import org.jtak.agent.AgentFiles;
import org.jtak.agent.ReleaseSignature;
import org.jtak.core.Updates;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Provider;
import java.security.Security;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Release checks and verified downloads against a fake release server. */
public class UpdatesTest {
    // A minimal JTAK Server program file that reports the given version.
    public static byte[] jar(String version) throws Exception {
        Manifest m = new Manifest();
        m.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        m.getMainAttributes().put(Attributes.Name.IMPLEMENTATION_VERSION, version);
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (JarOutputStream j = new JarOutputStream(b, m)) {
            j.putNextEntry(new JarEntry("org/jtak/Main.class"));
            j.write(new byte[] {(byte) 0xCA, (byte) 0xFE});
            j.closeEntry();
        }
        return b.toByteArray();
    }

    public static String sha(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    public static KeyPair newKey() throws Exception {
        return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    }

    // Signs a release program the way the release workflow does.
    public static String sign(KeyPair key, String version, byte[] program) throws Exception {
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(key.getPrivate());
        s.update(ReleaseSignature.signedLine(version, sha(program)));
        return Base64.getEncoder().encodeToString(s.sign());
    }

    /** The Java in the NetBSD packages up to 0.1.68 came without elliptic curves. */
    @Test
    void aJavaThatCannotCheckSignaturesStillRunsTheServer() throws Exception {
        Provider curves = Security.getProvider("SunEC");
        int place = List.of(Security.getProviders()).indexOf(curves) + 1;
        Security.removeProvider(curves.getName());
        try (LiveServer live = new LiveServer(c -> { })) {
            live.expect(200, LiveServer.ADMIN, "GET", "/api/update", null);
            AgentFiles agent = aliveAgent(Files.createTempDirectory("jtak-update"));
            assertEquals(ReleaseSignature.UNSUPPORTED, new Updates(Config::new, agent, "0.9.0").blocked());
            assertTrue(!ReleaseSignature.valid(ReleaseSignature.releaseKey(), "0.9.1", "", ""), "accepted without a check");
        } finally {
            Security.insertProviderAt(curves, place);
        }
        assertTrue(ReleaseSignature.isSupported());
    }

    @Test
    void aSignatureCoversOneVersionOfOneProgram() throws Exception {
        KeyPair key = newKey();
        byte[] program = jar("0.9.1");
        String signature = sign(key, "0.9.1", program);
        assertTrue(ReleaseSignature.valid(key.getPublic(), "0.9.1", sha(program), signature + "\n"));
        assertTrue(!ReleaseSignature.valid(key.getPublic(), "0.9.2", sha(program), signature), "accepted for another version");
        assertTrue(!ReleaseSignature.valid(key.getPublic(), "0.9.1", sha(jar("0.9.3")), signature), "accepted for another program");
        assertTrue(!ReleaseSignature.valid(newKey().getPublic(), "0.9.1", sha(program), signature), "accepted from another key");
        for (String bad : List.of("", "not base64!", "AAAA")) {
            assertTrue(!ReleaseSignature.valid(key.getPublic(), "0.9.1", sha(program), bad), bad);
        }
        assertEquals("EdDSA", ReleaseSignature.releaseKey().getAlgorithm());
    }

    @Test
    void versionsCompareNumerically() {
        assertTrue(Updates.newer("0.1.10", "0.1.9"));
        assertTrue(Updates.newer("v1.0.0", "0.9.99"));
        assertTrue(!Updates.newer("0.1.9", "0.1.10"));
        assertTrue(!Updates.newer("0.1.9", "0.1.9"));
        assertTrue(!Updates.newer("0.2.0-rc1", "0.1.0"));
        assertTrue(!Updates.newer("0.2.0", "test"));
    }

    @Test
    void installsOnlyAVerifiedNewerRelease() throws Exception {
        byte[] good = jar("0.9.1");
        byte[] wrongVersion = jar("0.9.5");
        String[] sums = {sha(good) + "  jtak-server-0.9.1.jar\n" + sha(wrongVersion) + "  jtak-server-0.9.5.jar\n"};
        String[] list = {""};
        KeyPair key = newKey();
        String[] signature = {sign(key, "0.9.1", good)};
        HttpServer rs = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + rs.getAddress().getPort();
        rs.createContext("/releases", x -> reply(x, list[0].getBytes(StandardCharsets.UTF_8)));
        rs.createContext("/dl/SHA256SUMS", x -> reply(x, sums[0].getBytes(StandardCharsets.UTF_8)));
        rs.createContext("/dl/jtak-server-0.9.1.jar", x -> reply(x, good));
        rs.createContext("/dl/jtak-server-0.9.1.jar.sig", x -> reply(x, signature[0].getBytes(StandardCharsets.UTF_8)));
        rs.createContext("/dl/jtak-server-0.9.5.jar", x -> reply(x, wrongVersion));
        rs.createContext("/dl/jtak-server-0.9.5.jar.sig", x -> reply(x, signature[0].getBytes(StandardCharsets.UTF_8)));
        rs.start();
        try {
            AgentFiles agent = aliveAgent(Files.createTempDirectory("jtak-update"));
            Config cfg = new Config();
            cfg.updates = new java.util.LinkedHashMap<>(Json.map("url", base + "/releases"));
            Updates u = new Updates(() -> cfg, agent, "0.9.0", key.getPublic());
            list[0] = Json.write(List.of(
                    release("v0.9.1", false, false, base),
                    release("v0.9.9", false, true, base),
                    release("v1.0.0", true, false, base)));
            assertEquals("0.9.1", u.check().version(), "a draft or prerelease was picked");
            assertEquals(true, u.status().get("available"));
            assertEquals("0.9.1", u.install("tester"));
            List<Path> requests;
            try (var s = Files.list(agent.requests())) {
                requests = s.toList();
            }
            assertEquals(1, requests.size());
            Map<String, Object> req = Json.parseObject(Files.readString(requests.getFirst()));
            assertTrue(Json.write(req).contains(sha(good)), Json.write(req));
            assertTrue(Files.exists(agent.staged().resolve(sha(good) + ".jar")));
            assertEquals(signature[0], Json.str(Json.obj(req, "args"), "signature", ""));

            Updates realKey = new Updates(() -> cfg, agent, "0.9.0");
            assertTrue(assertThrows(java.io.IOException.class, () -> realKey.install("tester")).getMessage().contains("release key"));
            Map<String, Object> unsigned = release("v0.9.1", false, false, base);
            unsigned.put("assets", Json.objects(unsigned, "assets").stream().filter(a -> !Json.str(a, "name", "").endsWith(".sig")).toList());
            list[0] = Json.write(List.of(unsigned));
            assertTrue(assertThrows(java.io.IOException.class, () -> u.install("tester")).getMessage().contains("not signed"));
            list[0] = Json.write(List.of(release("v0.9.1", false, false, base)));

            sums[0] = sha(wrongVersion).replace('a', 'b').replace('0', '1') + "  jtak-server-0.9.1.jar\n";
            assertTrue(assertThrows(java.io.IOException.class, () -> u.install("tester")).getMessage().contains("release key"));
            sums[0] = "0  jtak-server-0.9.1.jar\n";
            assertTrue(assertThrows(java.io.IOException.class, () -> u.install("tester")).getMessage().contains("checksum"));
            assertTrue(Files.exists(agent.staged().resolve(sha(good) + ".jar")), "a failed check removed the staged program of an earlier request");

            list[0] = Json.write(List.of(release("v0.9.5", false, false, base)));
            sums[0] = sha(wrongVersion) + "  jtak-server-0.9.5.jar\n";
            byte[] lying = jar("0.9.4");
            rs.removeContext("/dl/jtak-server-0.9.5.jar");
            rs.createContext("/dl/jtak-server-0.9.5.jar", x -> reply(x, lying));
            sums[0] = sha(lying) + "  jtak-server-0.9.5.jar\n";
            signature[0] = sign(key, "0.9.5", lying);
            assertTrue(assertThrows(java.io.IOException.class, () -> u.install("tester")).getMessage().contains("reports version"));

            Updates current = new Updates(() -> cfg, agent, "0.9.5");
            assertTrue(assertThrows(java.io.IOException.class, () -> current.install("tester")).getMessage().contains("up to date"));
            Updates dev = new Updates(() -> cfg, agent, "test");
            assertTrue(assertThrows(java.io.IOException.class, () -> dev.install("tester")).getMessage().contains("development build"));
        } finally {
            rs.stop(0);
        }
    }

    @Test
    void automaticUpdatesInstallAtTheNextHourlyCheckUnlessTurnedOff() throws Exception {
        byte[] good = jar("0.9.1");
        KeyPair key = newKey();
        byte[] signature = sign(key, "0.9.1", good).getBytes(StandardCharsets.UTF_8);
        HttpServer rs = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + rs.getAddress().getPort();
        byte[] list = Json.write(List.of(release("v0.9.1", false, false, base))).getBytes(StandardCharsets.UTF_8);
        rs.createContext("/releases", x -> reply(x, list));
        byte[] sums = (sha(good) + "  jtak-server-0.9.1.jar\n").getBytes(StandardCharsets.UTF_8);
        rs.createContext("/dl/SHA256SUMS", x -> reply(x, sums));
        rs.createContext("/dl/jtak-server-0.9.1.jar", x -> reply(x, good));
        rs.createContext("/dl/jtak-server-0.9.1.jar.sig", x -> reply(x, signature));
        rs.start();
        try {
            int otherHour = (java.time.LocalTime.now().getHour() + 12) % 24;
            Map<String, Integer> requests = new java.util.LinkedHashMap<>();
            for (Map<String, Object> settings : List.of(Json.map(),
                    Json.map("auto", false), Json.map("hour", otherHour))) {
                AgentFiles agent = aliveAgent(Files.createTempDirectory("jtak-auto-update"));
                Config cfg = new Config();
                cfg.updates = new java.util.LinkedHashMap<>(settings);
                cfg.updates.put("url", base + "/releases");
                Updates u = new Updates(() -> cfg, agent, "0.9.0", key.getPublic());
                if (settings.isEmpty()) {
                    assertEquals(Json.map("auto", true, "hour", Updates.ANY_HOUR), u.status().get("settings"));
                }
                u.job();
                try (var s = Files.list(agent.requests())) {
                    requests.put(Json.write(settings), (int) s.count());
                }
            }
            assertEquals(Map.of("{}", 1, "{\"auto\":false}", 0, "{\"hour\":" + otherHour + "}", 0), requests);
        } finally {
            rs.stop(0);
        }
    }

    /** Serves these pages, and answers 404 for every other path. */
    private static HttpServer serve(Map<String, byte[]> pages) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            byte[] page = pages.get(x.getRequestURI().getPath());
            if (page == null) {
                x.sendResponseHeaders(404, -1);
                x.close();
            } else {
                reply(x, page);
            }
        });
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        return server;
    }

    private static String refusal(Updates updates) {
        return assertThrows(java.io.IOException.class, () -> updates.install("tester")).getMessage();
    }

    private static byte[] text(Object json) {
        return Json.write(json).getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void aReleaseServerThatAnswersBadlyIsNamedInTheRefusal() throws Exception {
        byte[] good = jar("0.9.1");
        KeyPair key = newKey();
        Map<String, byte[]> pages = new java.util.concurrent.ConcurrentHashMap<>();
        HttpServer server = serve(pages);
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            Config cfg = new Config();
            cfg.updates = new java.util.LinkedHashMap<>(Map.of("url", "nowhere"));
            AgentFiles agent = aliveAgent(Files.createTempDirectory("jtak-bad-release"));
            Updates updates = new Updates(() -> cfg, agent, "0.9.0", key.getPublic());
            assertEquals("the release server address nowhere is not a web address", refusal(updates));
            cfg.updates.put("url", base + "/releases");
            assertEquals("no published releases were found at " + base + "/releases", refusal(updates));
            pages.put("/releases", text(Map.of("message", "rate limited")));
            assertEquals("the release server sent something other than a release list", refusal(updates));
            server.createContext("/busy", x -> {
                x.sendResponseHeaders(503, -1);
                x.close();
            });
            cfg.updates.put("url", base + "/busy");
            assertEquals("the release server answered 503", refusal(updates));
            cfg.updates.put("url", base + "/releases");
            Map<String, Object> noSums = release("v0.9.2", false, false, base);
            noSums.put("assets", Json.objects(noSums, "assets").subList(0, 1));
            pages.put("/releases", text(List.of(7, Map.of("tag_name", "nightly"), noSums)));
            assertEquals("no release with a program file was found", refusal(updates));
            assertEquals("", updates.status().get("latest"));

            pages.put("/releases", text(List.of(release("v0.9.1", false, false, base))));
            assertEquals("no published releases were found at " + base + "/dl/SHA256SUMS", refusal(updates));
            pages.put("/dl/SHA256SUMS", ("a line with more words\n" + sha(good) + " *jtak-server-0.9.1.jar\n").getBytes(StandardCharsets.UTF_8));
            pages.put("/dl/jtak-server-0.9.1.jar.sig", sign(key, "0.9.1", good).getBytes(StandardCharsets.UTF_8));
            assertEquals("no published releases were found at " + base + "/dl/jtak-server-0.9.1.jar", refusal(updates));
            pages.put("/dl/jtak-server-0.9.1.jar", jar("0.9.3"));
            assertEquals("the downloaded program does not match the release checksum", refusal(updates));
            assertEquals("the downloaded program does not match the release checksum", updates.status().get("error"));

            Map<String, Object> oddAddress = release("v0.9.1", false, false, base);
            Json.objects(oddAddress, "assets").getFirst().put("browser_download_url", "not an address");
            pages.put("/releases", text(List.of(oddAddress)));
            assertEquals("the release server address not an address is not a web address", refusal(updates));
            assertEquals(false, updates.status().get("busy"), "a failed install still counts as running");

            java.io.ByteArrayOutputStream unnamed = new java.io.ByteArrayOutputStream();
            try (JarOutputStream j = new JarOutputStream(unnamed)) {
                j.putNextEntry(new JarEntry("org/jtak/Main.class"));
            }
            pages.put("/releases", text(List.of(release("v0.9.1", false, false, base))));
            pages.put("/dl/SHA256SUMS", (sha(unnamed.toByteArray()) + "  jtak-server-0.9.1.jar\n").getBytes(StandardCharsets.UTF_8));
            pages.put("/dl/jtak-server-0.9.1.jar", unnamed.toByteArray());
            pages.put("/dl/jtak-server-0.9.1.jar.sig", sign(key, "0.9.1", unnamed.toByteArray()).getBytes(StandardCharsets.UTF_8));
            assertEquals("the downloaded program reports version none, not 0.9.1", refusal(updates));
            pages.put("/dl/SHA256SUMS", (sha(good) + " *jtak-server-0.9.1.jar\n").getBytes(StandardCharsets.UTF_8));
            pages.put("/dl/jtak-server-0.9.1.jar.sig", sign(key, "0.9.1", good).getBytes(StandardCharsets.UTF_8));
            Map<String, Object> onlySums = release("v0.9.4", false, false, base);
            onlySums.put("assets", Json.objects(onlySums, "assets").stream().filter(a -> "SHA256SUMS".equals(a.get("name"))).toList());
            pages.put("/releases", text(List.of(onlySums, release("v0.9.0", false, false, base), release("v0.9.1", false, false, base))));
            assertEquals("0.9.1", updates.check().version(), "the newest complete release was not found");

            pages.put("/releases", text(List.of(release("v0.9.1", false, false, base), release("v0.9.0", false, false, base))));
            pages.put("/dl/jtak-server-0.9.1.jar", good);
            assertEquals("0.9.1", updates.install("tester"));
            Updates uncontrolled = new Updates(() -> cfg, new AgentFiles(Files.createTempDirectory("jtak-no-agent")), "0.9.0", key.getPublic());
            assertTrue(refusal(uncontrolled).contains("server control is not running"));
            uncontrolled.job();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aSecondInstallIsRefusedWhileOneRuns() throws Exception {
        CountDownLatch asked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        HttpServer server = serve(Map.of());
        server.createContext("/releases", x -> {
            asked.countDown();
            org.jtak.util.Interruptible.finished(release::await);
            reply(x, text(List.of()));
        });
        try {
            Config cfg = new Config();
            cfg.updates = Map.of("url", "http://127.0.0.1:" + server.getAddress().getPort() + "/releases");
            Updates updates = new Updates(() -> cfg, aliveAgent(Files.createTempDirectory("jtak-two-installs")), "0.9.0");
            CompletableFuture<String> first = CompletableFuture.supplyAsync(() -> refusal(updates));
            assertTrue(asked.await(10, TimeUnit.SECONDS), "the first install never asked for the releases");
            CompletableFuture<String> second = CompletableFuture.supplyAsync(() -> refusal(updates));
            assertEquals("an update is already being installed", second.get(5, TimeUnit.SECONDS));
            assertEquals(true, updates.status().get("busy"));
            release.countDown();
            assertEquals("no release with a program file was found", first.get(10, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    private static AgentFiles aliveAgent(Path data) throws Exception {
        AgentFiles agent = new AgentFiles(data);
        Files.createDirectories(agent.results());
        Files.createDirectories(agent.requests());
        Files.createDirectories(agent.staged());
        Files.writeString(agent.results().resolve("agent.json"), Json.write(Json.map("alive", Instant.now().toString())));
        dropBox(agent.staged());
        return agent;
    }

    // Lets the server add files to a folder without listing it, as the installed staging folder does.
    private static void dropBox(Path dir) throws Exception {
        if (dir.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(dir, java.nio.file.attribute.PosixFilePermissions.fromString("-wx------"));
        }
    }

    static Map<String, Object> release(String tag, boolean draft, boolean pre, String base) {
        String v = tag.substring(1);
        return Json.map("tag_name", tag, "draft", draft, "prerelease", pre, "html_url", base + "/r/" + tag,
                "published_at", "2026-12-01T00:00:00Z", "assets", List.of(
                        Json.map("name", "jtak-server-" + v + ".jar", "browser_download_url", base + "/dl/jtak-server-" + v + ".jar"),
                        Json.map("name", "jtak-server-" + v + ".jar.sig", "browser_download_url", base + "/dl/jtak-server-" + v + ".jar.sig"),
                        Json.map("name", "SHA256SUMS", "browser_download_url", base + "/dl/SHA256SUMS")));
    }

    static void reply(com.sun.net.httpserver.HttpExchange x, byte[] b) throws java.io.IOException {
        x.sendResponseHeaders(200, b.length);
        x.getResponseBody().write(b);
        x.close();
    }

    /** Asks inside a container whether the server can update itself. */
    public static final class InContainer {
        private InContainer() {
        }

        public static void main(String[] args) throws Exception {
            Files.createFile(Path.of("/run/.containerenv"));
            System.out.println(new Updates(Config::new, new AgentFiles(Path.of(args[0])), "0.9.0").blocked());
        }
    }

    @Test
    void aServerInAContainerIsUpdatedWithItsImage(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        String shown = new ChildJava(dir.resolve("tools")).sandboxed().run(InContainer.class, Map.of(), dir.toString());
        assertTrue(shown.contains("pull the new image"), shown);
    }

    @Test
    void theDashboardInstallsAnUpdate() throws Exception {
        byte[] program = jar("9.9.9");
        KeyPair key = newKey();
        Map<String, byte[]> pages = new java.util.concurrent.ConcurrentHashMap<>();
        HttpServer server = serve(pages);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        pages.put("/releases", text(List.of(release("v9.9.9", false, false, base))));
        pages.put("/dl/SHA256SUMS", (sha(program) + "  jtak-server-9.9.9.jar\n").getBytes(StandardCharsets.UTF_8));
        pages.put("/dl/jtak-server-9.9.9.jar.sig", sign(key, "9.9.9", program).getBytes(StandardCharsets.UTF_8));
        pages.put("/dl/jtak-server-9.9.9.jar", program);
        Config cfg = new Config();
        cfg.updates = Map.of("url", base + "/releases");
        try (LiveServer live = new LiveServer(c -> { })) {
            live.expect(409, LiveServer.ADMIN, "POST", "/api/update/install", "{}", "error");
            java.lang.reflect.Field field = Server.class.getField("updates");
            field.setAccessible(true);
            field.set(live.server, new Updates(() -> cfg, aliveAgent(Files.createTempDirectory("jtak-dashboard-update")), "0.9.0", key.getPublic()));
            live.expect(200, LiveServer.ADMIN, "POST", "/api/update/install", "{}", "\"version\":\"9.9.9\"");
            live.expect(403, LiveServer.BLUE, "POST", "/api/update/install", "{}");
        } finally {
            server.stop(0);
        }
    }
}
