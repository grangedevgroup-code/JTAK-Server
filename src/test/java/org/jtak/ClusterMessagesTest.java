package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What a cluster node does with everything another node may send it, and with codes it cannot use. */
class ClusterMessagesTest {
    private static final String SECRET = "cluster-secret-for-tests";
    private static final long WAIT_MILLIS = 15_000;
    private static final long DAY_NANOS = 86_400_000_000_000L;
    private LiveServer live;
    private int closedPort;

    @BeforeEach
    void start() throws Exception {
        closedPort = ServerTest.freePort();
        live = new LiveServer(c -> c.cluster = Json.map("enabled", true, "secret", SECRET, "dial", List.of("http://plain.example", "https://127.0.0.1:" + closedPort)));
    }

    @AfterEach
    void stop() {
        live.close();
    }

    /** A second node that connects to the server and says whatever a test wants. */
    private static final class Node implements AutoCloseable {
        private final ServerTest.WsClient heard = new ServerTest.WsClient();
        private final HttpClient http = HttpClient.newHttpClient();
        private final WebSocket ws;

        Node(int port, String hello) throws Exception {
            ws = http.newWebSocketBuilder().header("Authorization", "Cluster " + SECRET)
                    .buildAsync(URI.create("ws://127.0.0.1:" + port + "/api/cluster/ws"), heard).get(WAIT_MILLIS, TimeUnit.MILLISECONDS);
            say(hello);
        }

        void say(String text) throws Exception {
            ws.sendText(text, true).get(WAIT_MILLIS, TimeUnit.MILLISECONDS);
        }

        void say(Object... pairs) throws Exception {
            say(LiveServer.json(pairs));
        }

        String next(String part) throws Exception {
            for (Object m = heard.got.poll(WAIT_MILLIS, TimeUnit.MILLISECONDS); m != null; m = heard.got.poll(WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
                if (m.toString().contains(part)) {
                    return m.toString();
                }
            }
            throw new AssertionError("the node never heard " + part);
        }

        boolean isEnded() throws Exception {
            return ServerTest.waitFor(() -> String.valueOf(ws.isInputClosed()), "true", WAIT_MILLIS).equals("true");
        }

        @Override
        public void close() {
            ws.abort();
            http.close();
        }
    }

    private static String hello(String node, String url) {
        return LiveServer.json("t", "hello", "node", node, "name", node + "-name", "url", url);
    }

    @Test
    void nodesAreListedWithTheirState() throws Exception {
        live.until(ADMIN, "/api/cluster", "\"state\":\"connecting\"");
        live.get(ADMIN, "/api/cluster", "https://127.0.0.1:" + closedPort, "!plain.example");
        live.server.missions.put(Json.map("name", "kept", "guid", "g-1", "groups", List.of("Blue"), "created", "2026-12-09T00:00:00Z"));
        live.server.directory.deleteUser(LiveServer.RED);
        try (Node two = new Node(live.config.httpPort, hello("two", "")); ServerTest.TakClient bea = live.device(BLUE, "D-1", "BEA")) {
            bea.send(ServerTest.sa("D-1", "BEA"));
            two.next("\"kept\"");
            two.next("\"t\":\"synced\"");
            live.until(ADMIN, "/api/cluster", "two-name");
            try (Node again = new Node(live.config.httpPort, hello("two", ""))) {
                assertTrue(again.isEnded(), "a second link to the same node stayed open");
            }
            two.say("t", "here", "uid", "FAR-1", "name", "FAR", "on", true);
            live.until(ADMIN, "/api/cluster", "\"devices\":1");
            assertTrue(live.server.cluster.elsewhere("FAR-1") && !live.server.cluster.elsewhere("D-1"));
            two.say("t", "here", "uid", "FAR-1", "on", false);
            live.until(ADMIN, "/api/cluster", "\"devices\":0");
        }
        assertFalse(live.until(ADMIN, "/api/cluster", "\"state\":\"connecting\"").contains("two-name"));
        for (String bad : List.of("not json", "{\"t\":\"other\",\"node\":\"x\"}", hello("", ""), hello(live.config.nodeId, ""))) {
            try (Node wrong = new Node(live.config.httpPort, bad)) {
                assertTrue(wrong.isEnded(), bad + " was accepted as a hello");
            }
        }
        live.expect(403, ADMIN, "GET", "/api/cluster/ws", null, "cluster");
    }

    private static String event(String uid) {
        return LiveServer.event(uid, "a-h-G", 1, 2);
    }

    @Test
    void trafficAndRecordsFromAnotherNodeAreChecked() throws Exception {
        try (ServerTest.TakClient bea = live.device(BLUE, "D-1", "BEA"); Node two = new Node(live.config.httpPort, hello("two", ""))) {
            two.next("\"t\":\"synced\"");
            two.say("broken {");
            two.say("t", "something new");
            two.say("t", "ping");
            two.say("t", "cot", "x", "<event", "g", List.of("Blue"));
            two.say("t", "cot", "x", event("OTHERS"), "g", List.of("Red"));
            two.say("t", "cot", "x", event("ROUTED"), "g", List.of("Blue"), "r", true);
            two.say("t", "cot", "x", event("STORED"), "g", List.of("Blue"));
            assertEquals("ROUTED", bea.next("a-h-G", WAIT_MILLIS).uid);
            assertEquals("STORED", bea.next("a-h-G", WAIT_MILLIS).uid);
            live.until(BLUE, "/api/cot/history?uid=STORED", "STORED");
            live.get(BLUE, "/api/cot/history?uid=ROUTED", "!ROUTED");

            long now = System.currentTimeMillis() * 1_000_000L + DAY_NANOS;
            Map<String, Object> mission = Json.map("name", "shared", "guid", "g-2", "groups", List.of("Blue"), "description", "new");
            two.say("t", "kv", "c", "db/nothing.jsonl", "k", "x", "v", Map.of(), "ts", now);
            two.say("t", "kv", "c", "db/missions.jsonl", "k", "", "v", mission, "ts", now);
            two.say("t", "kv", "c", "db/missions.jsonl", "k", "shared", "v", mission, "ts", now);
            Map<String, Object> older = new LinkedHashMap<>(mission);
            older.put("description", "old");
            two.say("t", "kv", "c", "db/missions.jsonl", "k", "shared", "v", older, "ts", now - 1);
            live.until(BLUE, "/Marti/api/missions/shared", "\"description\":\"new\"");
            two.say("t", "kv", "c", "db/missions.jsonl", "k", "shared", "d", true, "ts", now + 1);
            String gone = ServerTest.waitFor(() -> String.valueOf(live.server.missions.get("shared")), "null", WAIT_MILLIS);
            assertEquals("null", gone, "a deleted mission stayed");
        }
    }

    @Test
    void addressesFromAnotherNodeAreDialed() throws Exception {
        String url = "https://127.0.0.1:" + ServerTest.freePort();
        String more = "https://127.0.0.1:" + ServerTest.freePort();
        try (Node two = new Node(live.config.httpPort, hello("two", url))) {
            assertTrue(two.next("\"t\":\"members\"").contains("" + closedPort));
            String broken = "https://[broken";
            two.say("t", "members", "urls", List.of("", "http://plain.example", more, url, broken));
            live.until(ADMIN, "/api/cluster", more);
            live.until(ADMIN, "/api/cluster", "Expected closing bracket");
        }
        Map<String, Object> saved = live.server.config().cluster;
        assertEquals(List.of(url), Json.strings(saved, "members"));
        assertTrue(Json.strings(saved, "dial").contains(more));
    }

    private HttpsServer files(Map<String, byte[]> served) throws Exception {
        CertAuthority.Issued own = live.server.ca.issueServer("node two", List.of("127.0.0.1"), Duration.ofDays(1));
        HttpsServer files = HttpsServer.create(new InetSocketAddress("127.0.0.1", ServerTest.freePort()), 0);
        files.setHttpsConfigurator(new HttpsConfigurator(Tls.context(own.key(), new X509Certificate[] {own.cert()}, List.of(live.server.ca.cert()))));
        files.createContext("/", exchange -> {
            byte[] body = served.get(exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(body == null ? 404 : 200, body == null ? -1 : body.length);
            if (body != null) {
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        files.start();
        return files;
    }

    @Test
    void filesAreCopiedOnlyWhenTheirContentIsRight() throws Exception {
        String good = FederationRolTest.sha256("good".getBytes(StandardCharsets.UTF_8));
        String bad = FederationRolTest.sha256("bad".getBytes(StandardCharsets.UTF_8));
        String missing = FederationRolTest.sha256("missing".getBytes(StandardCharsets.UTF_8));
        Map<String, byte[]> served = new ConcurrentHashMap<>();
        served.put("/api/cluster/blob/files/" + bad, "something else".getBytes(StandardCharsets.UTF_8));
        HttpsServer files = files(served);
        try (Node two = new Node(live.config.httpPort, hello("two", "https://127.0.0.1:" + files.getAddress().getPort()))) {
            two.next("\"t\":\"synced\"");
            long now = System.currentTimeMillis() * 1_000_000L + DAY_NANOS;
            for (String hash : List.of(good, bad, missing)) {
                two.say("t", "kv", "c", "files/files.jsonl", "k", hash, "v", Json.map("uid", hash, "hash", hash, "name", "a.txt", "groups", List.of()), "ts", now);
            }
            live.until(BLUE, "/Marti/sync/search?hash=" + missing, missing);
            served.put("/api/cluster/blob/files/" + good, "good".getBytes(StandardCharsets.UTF_8));
            two.say("t", "synced");
            FederationTest.await(() -> live.server.files.exists(good), WAIT_MILLIS);
            assertTrue(live.server.files.exists(good), "a file lost in an earlier copy was not fetched again");
            assertFalse(live.server.files.exists(bad), "a file with the wrong content was kept");
            assertFalse(live.server.files.exists(missing));
            assertNotNull(live.server.cluster.blob("files", good));
            assertNull(live.server.cluster.blob("files", missing));
            assertNull(live.server.cluster.blob("db", good));
        } finally {
            files.stop(0);
        }
    }

    private String refused(Map<String, Object> code) {
        String text = "jtak-cluster:" + Base64.getUrlEncoder().withoutPadding().encodeToString(Json.write(code).getBytes(StandardCharsets.UTF_8));
        return assertThrows(IllegalArgumentException.class, () -> live.server.cluster.join(text)).getMessage();
    }

    @Test
    void codesThatCannotBeUsedChangeNothing() throws Exception {
        String own = live.server.cluster.invite().substring("jtak-cluster:".length());
        Map<String, Object> code = Json.parseObject(new String(Base64.getUrlDecoder().decode(own), StandardCharsets.UTF_8));
        code.put("url", "https://other.example:8443");
        Path ca = live.dir.resolve("certs/ca.pem");
        String before = Files.readString(ca);
        assertThrows(IllegalArgumentException.class, () -> live.server.cluster.join(null));
        assertThrows(IllegalArgumentException.class, () -> live.server.cluster.join("hello"));
        for (Map.Entry<String, Object> change : Map.<String, Object>of("v", 2, "url", "http://other.example", "secret", "").entrySet()) {
            Map<String, Object> wrong = new LinkedHashMap<>(code);
            wrong.put(change.getKey(), change.getValue());
            assertEquals("the cluster code is damaged; copy it again in full", refused(wrong), change.toString());
        }
        Map<String, Object> noKeys = new LinkedHashMap<>(code);
        noKeys.put("oauthKey", "AAAA");
        assertEquals("the cluster code has no signing keys", refused(noKeys));
        Map<String, Object> otherCa = new LinkedHashMap<>(code);
        otherCa.put("caKey", Pem.privateKey(live.server.ca.issueClient("someone", Duration.ofDays(1)).key()));
        assertTrue(refused(otherCa).contains("certificate authority") || refused(otherCa).contains("CA key"));
        assertEquals(before, Files.readString(ca), "a refused code replaced the certificate authority");
        live.expect(200, ADMIN, "POST", "/api/cluster/leave", "", "true");
        live.get(ADMIN, "/api/cluster", "\"enabled\":false");
        live.expect(200, ADMIN, "POST", "/api/cluster/invite", "", "jtak-cluster:");
        live.get(ADMIN, "/api/cluster", "\"enabled\":true");
    }

    @Test
    void anInvitationNeedsTheHttpsPort() throws Exception {
        try (LiveServer plain = new LiveServer(c -> c.httpsPort = 0)) {
            assertEquals("the HTTPS port is off, so no other node can connect",
                    assertThrows(IllegalArgumentException.class, () -> plain.server.cluster.invite()).getMessage());
        }
    }

    @Test
    void deletionsAreRememberedForALimitedTime() throws Exception {
        Path dir = Files.createTempDirectory("jtak-deletions");
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.tcpPort = ServerTest.freePort();
        c.udpPort = 0;
        c.tlsPort = 0;
        c.httpPort = 0;
        c.httpsPort = 0;
        c.enrollPort = 0;
        c.multicastEnabled = false;
        c.cluster = Json.map("enabled", true, "secret", SECRET);
        c.save(dir.resolve("config.json"));
        try (Server s = new Server(dir, "test")) {
            var versions = s.store("cluster-versions.jsonl");
            long now = System.currentTimeMillis() * 1_000_000L;
            versions.put("old", Json.map("t", now - 100 * DAY_NANOS, "d", true));
            versions.put("recent", Json.map("t", now - DAY_NANOS, "d", true));
            versions.put("live", Json.map("t", now - 100 * DAY_NANOS, "d", false));
            s.start();
            assertNull(versions.get("old"));
            assertNotNull(versions.get("recent"));
            assertNotNull(versions.get("live"));
        }
    }
}
