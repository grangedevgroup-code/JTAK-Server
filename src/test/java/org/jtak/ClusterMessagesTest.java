package org.jtak;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLSocket;
import org.jtak.core.ClusterTestAccess;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.fed.FedProto;
import org.jtak.http.HttpServer;
import org.jtak.http.Response;
import org.jtak.net.ConnectionGuard;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.jtak.util.Interruptible;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a cluster node does with everything another node may send it, and with codes it cannot use. */
class ClusterMessagesTest {
    private static final String SECRET = "cluster-secret-for-tests";
    private static final long WAIT_MILLIS = 15_000;
    private static final Duration SHORT = Duration.ofMillis(300);
    private static final long DAY_NANOS = 86_400_000_000_000L;
    private static final int MESSAGE_LIMIT = 64 << 20;
    private static final int FRAME_LIMIT = 1 << 20;
    private static final int BIG_TEXT = 1 << 20;
    // The first byte of a WebSocket frame.
    private static final int WHOLE_TEXT = 0x81;
    private static final int START_OF_TEXT = 0x01;
    private static final int END_OF_TEXT = 0x80;
    private static final int RESERVED_BITS = 0xF1;
    private static final int PING = 0x89;
    private static final int SHORT_FRAME = 126;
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
            assertTrue(live.server.cluster.callsignElsewhere("FAR-1") != null && live.server.cluster.callsignElsewhere("D-1") == null);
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
    void anEventForADeviceGoesOnlyToTheNodeThatHasIt() throws Exception {
        try (Node two = new Node(live.config.httpPort, hello("two", ""))) {
            two.next("\"t\":\"synced\"");
            two.say("t", "here", "uid", "D-2", "name", "DEE", "on", true);
            CotEvent forNobody = CotEvent.parse(event("FOR-NOBODY"));
            CotEvent forTheDevice = CotEvent.parse(event("FOR-D-2"));
            ServerTest.waitFor(() -> String.valueOf(live.server.cluster.callsignElsewhere("D-2")), "DEE", WAIT_MILLIS);
            live.server.cluster.sendTo(List.of("D-9"), forNobody);
            live.server.cluster.sendTo(List.of("D-2", "D-9"), forTheDevice);
            String first = two.next("deliver");
            assertTrue(first.contains("FOR-D-2") && !first.contains("D-9"), first);
        }
    }

    /** Without its hops and the servers it passed, a partner linked to two nodes would pass a message around for ever. */
    @Test
    void otherNodesHandleAFederatedMessageTheSameWay() throws Exception {
        BlockingQueue<Message> routed = new LinkedBlockingQueue<>();
        try (Node two = new Node(live.config.httpPort, hello("two", ""))) {
            two.next("\"t\":\"synced\"");
            live.server.broker.addListener(routed::add);
            Message sent = new Message(CotEvent.parse(event("RELAYED").getBytes(StandardCharsets.UTF_8)), null, Set.of("Blue"));
            sent.hops = 2;
            sent.passed = List.of(new FedProto.Provenance("first", "First"), new FedProto.Provenance("second", ""));
            live.server.broker.publish(sent);
            String told = two.next("RELAYED");
            routed.clear();
            two.say(told.replace("RELAYED", "RETURNED"));
            Message got = routed.poll(WAIT_MILLIS, TimeUnit.MILLISECONDS);
            assertEquals("RETURNED", got.event.uid);
            assertEquals(sent.hops, got.hops);
            assertEquals(sent.passed, got.passed);
        }
    }

    private HttpResponse<String> dashboard(String method, String path, String body, String cookie) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + live.config.httpPort + path)).header("Cookie", cookie)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return HttpClient.newHttpClient().send(b.header("X-Requested-With", "test").header("Content-Type", "application/json").build(), HttpResponse.BodyHandlers.ofString());
    }

    private Map<String, Object> account(String name, boolean disabled, String... groups) {
        Map<String, Object> rec = live.server.directory.user(name).toJson(true);
        rec.putAll(Json.map("disabled", disabled, "inGroups", List.of(groups), "outGroups", List.of(groups)));
        return rec;
    }

    @Test
    void changesMadeOnAnotherNodeReachOpenConnections() throws Exception {
        for (String name : List.of("moved", "muted", "blocked", "deleted", "revoked", "rekeyed")) {
            live.addUser(name, false, "Blue");
        }
        String token = live.token("deleted");
        String cookie = dashboard("POST", "/api/login", json("username", "rekeyed", "password", LiveServer.PASSWORD), "").headers()
                .firstValue("set-cookie").orElseThrow().split(";")[0];
        assertEquals(200, dashboard("GET", "/api/me", null, cookie).statusCode());
        List<ServerTest.TakClient> devices = new ArrayList<>();
        for (String name : List.of("moved", "muted", "blocked", "deleted", "revoked")) {
            devices.add(live.device(name, name.toUpperCase(Locale.ROOT), name));
        }
        try (Node two = new Node(live.config.httpPort, hello("two", ""))) {
            two.next("\"t\":\"synced\"");
            long now = System.currentTimeMillis() * 1_000_000L + DAY_NANOS;
            String serial = live.server.broker.byUid("REVOKED").certSerial;
            Map<String, Object> certificate = Json.map("serial", serial, "user", "revoked", "revoked", true);
            Map<String, Object> rekeyed = account("rekeyed", false, "Blue");
            rekeyed.put("hash", live.server.directory.user(ADMIN).hash());
            two.say("t", "kv", "c", "db/users.jsonl", "k", "moved", "v", account("moved", false, "Red"), "ts", now);
            two.say("t", "kv", "c", "db/inactive-groups.jsonl", "k", "muted", "v", Json.map("off", List.of("Blue|OUT")), "ts", now);
            two.say("t", "kv", "c", "db/users.jsonl", "k", "blocked", "v", account("blocked", true, "Blue"), "ts", now);
            two.say("t", "kv", "c", "db/users.jsonl", "k", "deleted", "d", true, "ts", now);
            two.say("t", "kv", "c", "db/certificates.jsonl", "k", serial, "v", certificate, "ts", now);
            two.say("t", "kv", "c", "db/users.jsonl", "k", "rekeyed", "v", rekeyed, "ts", now);
            for (String uid : List.of("BLOCKED", "DELETED", "REVOKED")) {
                live.gone(uid);
            }
            assertEquals("[Red]", ServerTest.waitFor(() -> live.server.broker.byUid("MOVED").identity().inGroups().toString(), "[Red]", WAIT_MILLIS));
            assertEquals("[]", ServerTest.waitFor(() -> live.server.broker.byUid("MUTED").identity().outGroups().toString(), "[]", WAIT_MILLIS));
            assertEquals("401", ServerTest.waitFor(() -> String.valueOf(dashboard("GET", "/api/me", null, cookie).statusCode()), "401", WAIT_MILLIS));
            assertNotNull(live.server.tokens.userFor(token), "this node deleted records that the other node deletes itself");
        } finally {
            for (ServerTest.TakClient device : devices) {
                device.close();
            }
        }
    }

    @Test
    void addressesFromAnotherNodeAreDialed() throws Exception {
        String url = "https://127.0.0.1:" + ServerTest.freePort();
        String more = "https://127.0.0.1:" + ServerTest.freePort();
        try (Node two = new Node(live.config.httpPort, hello("two", url))) {
            assertTrue(two.next("\"t\":\"members\"").contains("" + closedPort));
            String broken = "https://[broken";
            two.say("t", "members", "urls", List.of("", "http://plain.example", live.server.cluster.nodeUrl(), more, url, broken));
            live.until(ADMIN, "/api/cluster", more);
            live.until(ADMIN, "/api/cluster", "Expected closing bracket");
        }
        Map<String, Object> saved = live.server.config().cluster;
        assertEquals(List.of(url), Json.strings(saved, "members"));
        assertTrue(Json.strings(saved, "dial").contains(more));
        assertFalse(Json.strings(saved, "dial").contains(live.server.cluster.nodeUrl()), "the server connects to itself");
    }

    // Answers requests for files, and notes the ones it could not answer under an empty name.
    private HttpsServer files(Map<String, byte[]> served) throws Exception {
        CertAuthority.Issued own = live.server.ca.issueServer("node two", List.of("127.0.0.1"), Duration.ofDays(1));
        HttpsServer files = HttpsServer.create(new InetSocketAddress("127.0.0.1", ServerTest.freePort()), 0);
        files.setHttpsConfigurator(new HttpsConfigurator(Tls.context(own.key(), new X509Certificate[] {own.cert()}, List.of(live.server.ca.cert()))));
        files.createContext("/", exchange -> {
            byte[] body = served.get(exchange.getRequestURI().getPath());
            if (body == null) {
                served.put("", new byte[0]);
            }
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
        noKeys.put("missionKey", "AAAA");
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

    /** A node that this server dials, which does whatever a test wants with each connection in turn. */
    private static final class Dialed implements AutoCloseable {
        private final HttpServer server;
        private final AtomicInteger connections = new AtomicInteger();

        Dialed(CertAuthority authority, Response.Upgrade... turns) throws Exception {
            CertAuthority.Issued own = authority.issueServer("dialed", List.of("127.0.0.1"), Duration.ofDays(1));
            server = HttpServer.tls("127.0.0.1", 0, Tls.context(own.key(), new X509Certificate[] {own.cert()}, List.of(authority.cert())), HttpServer.ClientAuth.NONE, q -> {
                int turn = connections.getAndIncrement();
                Response r = org.jtak.http.WebSocket.accept(q, null, FRAME_LIMIT, ws -> { });
                r.upgrade = (socket, in, out) -> turns[Math.min(turn, turns.length - 1)].run(socket, in, out);
                return r;
            }, () -> 0, ConnectionGuard.uncapped());
            server.start();
        }

        String url() {
            return "https://127.0.0.1:" + server.port();
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }

    // Sends one frame, where the first byte says what it holds and whether it is the last of its message.
    private static void frame(OutputStream out, int first, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        ByteBuffer head = ByteBuffer.allocate(10).put((byte) first);
        if (body.length < SHORT_FRAME) {
            head.put((byte) body.length);
        } else {
            head.put((byte) (SHORT_FRAME + 1)).putLong(body.length);
        }
        out.write(head.array(), 0, head.position());
        out.write(body);
        out.flush();
    }

    // Reads until the other side ends the connection.
    private static void drain(InputStream in) {
        try {
            in.transferTo(OutputStream.nullOutputStream());
        } catch (IOException e) {
            assertNotNull(e, "an aborted connection may end with an error");
        }
    }

    @Test
    void aDialedNodeMaySplitItsMessagesAndIsDialedAgainWhenItBreaks() throws Exception {
        String here = json("t", "here", "uid", "FAR-9", "name", "FAR", "on", true);
        try (Dialed odd = new Dialed(live.server.ca, (socket, in, out) -> {
            frame(out, WHOLE_TEXT, hello("odd", ""));
            frame(out, START_OF_TEXT, here.substring(0, 5));
            frame(out, END_OF_TEXT, here.substring(5));
            frame(out, WHOLE_TEXT, "broken {");
            frame(out, WHOLE_TEXT, "{\"t\":\"ping\"}");
            frame(out, WHOLE_TEXT, here.replace("FAR-9", "FAR-10"));
            Interruptible.finished(() -> Interruptible.pauseUntil(Duration.ofMillis(WAIT_MILLIS), () -> live.server.cluster.callsignElsewhere("FAR-10") != null));
            frame(out, RESERVED_BITS, "x");
            drain(in);
        }, (socket, in, out) -> frame(out, WHOLE_TEXT, "x".repeat(MESSAGE_LIMIT + 1)), (socket, in, out) -> {
            frame(out, WHOLE_TEXT, hello("odd again", ""));
            drain(in);
        }); Node two = new Node(live.config.httpPort, hello("two", ""))) {
            two.say("t", "members", "urls", List.of(odd.url()));
            // The second connection sends more than 64 MB, which takes a slow computer a while.
            Interruptible.pauseUntil(Duration.ofMillis(4 * WAIT_MILLIS), () -> odd.connections.get() >= 3);
            live.until(ADMIN, "/api/cluster", "odd again-name");
            assertTrue(odd.connections.get() >= 3, "only " + odd.connections + " connections were made");
            assertFalse(live.server.cluster.callsignElsewhere("FAR-9") != null, "a device of a node that left is still listed");
        }
    }

    @Test
    void aNodeThatStopsReadingIsLetGo() throws Exception {
        CountDownLatch full = new CountDownLatch(1);
        try (Dialed deaf = new Dialed(live.server.ca, (socket, in, out) -> {
            frame(out, WHOLE_TEXT, hello("deaf", ""));
            Interruptible.succeeded(() -> full.await(WAIT_MILLIS, TimeUnit.MILLISECONDS));
            frame(out, RESERVED_BITS, "x");
        }, (socket, in, out) -> drain(in)); Node two = new Node(live.config.httpPort, hello("two", ""))) {
            two.say("t", "members", "urls", List.of(deaf.url()));
            live.until(ADMIN, "/api/cluster", "deaf-name");
            String big = "x".repeat(BIG_TEXT);
            for (int i = 0; i < 40; i++) {
                live.server.missions.put(Json.map("name", "big-" + i, "guid", "g-" + i, "groups", List.of("Blue"), "created", "2026-12-09T00:00:00Z", "description", big));
            }
            full.countDown();
            String gone = ServerTest.waitFor(() -> String.valueOf(live.server.cluster.status().toString().contains("deaf-name")), "false", WAIT_MILLIS);
            assertEquals("false", gone, "the link to a node that stopped reading stayed");
        }
    }

    @Test
    void anAddressIsKeptOnceAndNeverOurOwn() throws Exception {
        String url = "https://127.0.0.1:" + ServerTest.freePort();
        try (Node two = new Node(live.config.httpPort, hello("two", url)); Node three = new Node(live.config.httpPort, hello("three", url));
                Node liar = new Node(live.config.httpPort, hello("liar", live.server.cluster.nodeUrl()))) {
            for (Node n : List.of(two, three, liar)) {
                n.next("\"t\":\"members\"");
            }
        }
        assertEquals(List.of(url), Json.strings(live.server.config().cluster, "members"));
    }

    @Test
    void onlyTheAddressOfAServerIsKept() throws Exception {
        for (String odd : List.of("http://plain.example", "https://node.example/path", "https://user:password@node.example", "https://node.example\nWARNING: forged")) {
            try (Node other = new Node(live.config.httpPort, hello("odd", odd))) {
                other.next("\"t\":\"members\"");
            }
        }
        assertEquals(List.of(), Json.strings(live.server.config().cluster, "members"));
    }

    @Test
    void aNodeThatSaysNothingIsForgotten() throws Exception {
        try (Socket quiet = new Socket("127.0.0.1", live.config.httpPort)) {
            quiet.getOutputStream().write(("GET /api/cluster/ws HTTP/1.1\r\nHost: x\r\nAuthorization: Cluster " + SECRET + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            assertTrue(quiet.getInputStream().read() >= 0);
            quiet.shutdownOutput();
            drain(quiet.getInputStream());
        }
        live.get(ADMIN, "/api/cluster", "!connected");
    }

    @Test
    void addressesThatCannotBeSavedDoNotEndTheLink() throws Exception {
        Path settings = live.dir.resolve("config.json");
        String saved = Files.readString(settings);
        Files.delete(settings);
        Files.createDirectories(settings.resolve("in the way"));
        try (Node two = new Node(live.config.httpPort, hello("two", "https://127.0.0.1:" + closedPort + 1))) {
            two.next("\"t\":\"synced\"");
            assertEquals(List.of(), Json.strings(live.server.config().cluster, "members"));
        }
        Files.delete(settings.resolve("in the way"));
        Files.delete(settings);
        Files.writeString(settings, saved);
    }

    @Test
    void joiningForgetsWhatTheOldClusterKnew() throws Exception {
        try (LiveServer other = new LiveServer(c -> c.address = "localhost")) {
            other.server.cluster.invite();
            other.server.cluster.leave();
            other.server.changeConfig(c -> c.cluster.put("secret", "kept from before"));
            String code = other.server.cluster.invite();
            assertEquals("kept from before", Json.str(other.server.config().cluster, "secret", ""), "an old secret was replaced");
            live.server.missions.put(Json.map("name", "older", "guid", "g-9", "groups", List.of("Blue"), "created", "2026-12-09T00:00:00Z"));
            live.server.cluster.join(code);
            assertEquals(List.of(other.server.cluster.nodeUrl()), Json.strings(live.server.config().cluster, "dial"));
            assertEquals(Files.readString(other.dir.resolve("certs/ca.pem")), Files.readString(live.dir.resolve("certs/ca.pem")));
        }
    }

    // Has another node send us to an address and waits until the state of that link says this.
    private void dialedAndSeen(String url, String state) throws Exception {
        try (Node two = new Node(live.config.httpPort, hello("two", ""))) {
            two.say("t", "members", "urls", List.of(url));
            live.until(ADMIN, "/api/cluster", state);
        }
    }

    @Test
    void aNodeThatNeverAnswersIsReported() throws Exception {
        ClusterTestAccess.waitOnly(live.server.cluster, SHORT);
        try (java.net.ServerSocket silent = new java.net.ServerSocket(0)) {
            dialedAndSeen("https://127.0.0.1:" + silent.getLocalPort(), "the node did not answer");
        }
        try (Dialed shy = new Dialed(live.server.ca, (socket, in, out) -> drain(in))) {
            dialedAndSeen(shy.url(), "the node did not say hello");
        }
    }

    /** A network drops a connection without a word when a node gets a new address or a router forgets it. */
    @Test
    void onlyADialedNodeThatWentSilentIsDialedAgain() throws Exception {
        Duration silence = Duration.ofSeconds(1);
        ClusterTestAccess.endAfterSilence(live.server.cluster, silence);
        AtomicInteger seenWhileItSpoke = new AtomicInteger();
        CountDownLatch again = new CountDownLatch(1);
        AtomicReference<Dialed> dialed = new AtomicReference<>();
        try (Dialed far = new Dialed(live.server.ca, (socket, in, out) -> {
            frame(out, WHOLE_TEXT, hello("far", ""));
            for (int i = 0; i < 8; i++) {
                Interruptible.pause(silence.toMillis() / 4);
                frame(out, PING, "");
            }
            seenWhileItSpoke.set(dialed.get().connections.get());
            drain(in);
        }, (socket, in, out) -> {
            frame(out, WHOLE_TEXT, hello("far", ""));
            again.countDown();
            drain(in);
        }); Node two = new Node(live.config.httpPort, hello("two", ""))) {
            dialed.set(far);
            two.say("t", "members", "urls", List.of(far.url()));
            assertTrue(again.await(WAIT_MILLIS, TimeUnit.MILLISECONDS), "the silent node was not dialed again");
            assertEquals(1, seenWhileItSpoke.get(), "a node that said something was let go");
            live.until(ADMIN, "/api/cluster", "far-name");
        }
    }

    @Test
    void aNodeThatTakesNothingMoreIsLetGoInTime() throws Exception {
        ClusterTestAccess.waitOnly(live.server.cluster, SHORT);
        String big = "x".repeat(BIG_TEXT);
        for (int i = 0; i < 40; i++) {
            live.server.missions.put(Json.map("name", "big-" + i, "guid", "g-" + i, "groups", List.of("Blue"), "created", "2026-12-09T00:00:00Z", "description", big));
        }
        CountDownLatch test = new CountDownLatch(1);
        CountDownLatch again = new CountDownLatch(1);
        try (Dialed deaf = new Dialed(live.server.ca, (socket, in, out) -> {
            frame(out, WHOLE_TEXT, hello("deaf", ""));
            Interruptible.succeeded(() -> test.await(WAIT_MILLIS, TimeUnit.MILLISECONDS));
        }, (socket, in, out) -> {
            again.countDown();
            drain(in);
        }); Node two = new Node(live.config.httpPort, hello("two", ""))) {
            two.say("t", "members", "urls", List.of(deaf.url()));
            assertTrue(again.await(WAIT_MILLIS, TimeUnit.MILLISECONDS), "the link to a node that takes nothing stayed");
            test.countDown();
        }
    }

    @Test
    void aFileNobodyHadIsLookedForAgain() throws Exception {
        ClusterTestAccess.waitOnly(live.server.cluster, SHORT);
        String hash = FederationRolTest.sha256("late".getBytes(StandardCharsets.UTF_8));
        Map<String, byte[]> served = new ConcurrentHashMap<>();
        HttpsServer files = files(served);
        try (Node plain = new Node(live.config.httpPort, hello("plain", "")); Node two = new Node(live.config.httpPort, hello("two", "https://127.0.0.1:" + files.getAddress().getPort()))) {
            plain.next("\"t\":\"synced\"");
            two.say("t", "synced");
            two.say("t", "kv", "c", "files/files.jsonl", "k", "late", "v", Json.map("uid", "late", "hash", hash, "name", "a.txt", "groups", List.of()), "ts", System.currentTimeMillis() * 1_000_000L);
            live.until(BLUE, "/Marti/sync/search?hash=" + hash, hash);
            FederationTest.await(() -> served.containsKey(""), WAIT_MILLIS);
            served.put("/api/cluster/blob/files/" + hash, "late".getBytes(StandardCharsets.UTF_8));
            FederationTest.await(() -> live.server.files.exists(hash), WAIT_MILLIS);
            assertTrue(live.server.files.exists(hash), "the file was never looked for again");
        } finally {
            files.stop(0);
        }
    }

    /** A node that sends faster than its records can be stored must not stay listed after its link ended. */
    @Test
    void aFloodThatEndsTheLinkEndsItForGood() throws Exception {
        ClusterTestAccess.waitOnly(live.server.cluster, SHORT);
        org.jtak.store.Collection missions = org.jtak.store.Collection.find(live.dir.resolve("db"), "missions.jsonl");
        try (Node flood = new Node(live.config.httpPort, hello("flood", ""))) {
            flood.next("\"t\":\"synced\"");
            synchronized (missions) {
                for (int i = 0; i < 8300; i++) {
                    flood.say("t", "kv", "c", "db/missions.jsonl", "k", "m" + i, "d", true, "ts", 1);
                }
                Interruptible.pause(5 * SHORT.toMillis());
            }
            assertEquals("false", ServerTest.waitFor(() -> String.valueOf(live.server.cluster.status().toString().contains("flood-name")), "false", WAIT_MILLIS), "the ended link is still listed");
        }
    }

    /** A record made from a certificate in use must not undo a revocation this node has not heard of yet. */
    @Test
    void aRevocationFromAnotherNodeEndsACertificateThatWasNotOnRecord() throws Exception {
        CertAuthority.Issued lost = live.server.ca.issueClient(BLUE, Duration.ofDays(1));
        String serial = lost.cert().getSerialNumber().toString(16);
        SSLSocket s = (SSLSocket) Tls.context(lost.key(), new X509Certificate[] {lost.cert()}, List.of(live.server.ca.cert()))
                .getSocketFactory().createSocket("127.0.0.1", live.config.tlsPort);
        s.startHandshake();
        try (ServerTest.TakClient device = new ServerTest.TakClient(s); Node two = new Node(live.config.httpPort, hello("two", ""))) {
            assertNotNull(device.next("t-x-takp-v", WAIT_MILLIS), "the device was refused");
            two.next("\"t\":\"synced\"");
            two.say("t", "kv", "c", "db/certificates.jsonl", "k", serial, "v", Json.map("serial", serial, "user", BLUE, "revoked", true), "ts", 1L);
            String clients = ServerTest.waitFor(() -> live.server.broker.clients().stream().map(c -> c.certSerial).toList().toString(), "[]", WAIT_MILLIS);
            assertEquals("[]", clients, "the revoked device stayed connected");
        }
        assertTrue(live.server.directory.isRevoked(lost.cert()));
    }

    /** The same flood over a link this server opened itself. */
    @Test
    void aDialedNodeThatFloodsIsLetGo() throws Exception {
        org.jtak.store.Collection missions = org.jtak.store.Collection.find(live.dir.resolve("db"), "missions.jsonl");
        CountDownLatch isHeld = new CountDownLatch(1);
        CountDownLatch isEnded = new CountDownLatch(1);
        try (Dialed flood = new Dialed(live.server.ca, (socket, in, out) -> {
            frame(out, WHOLE_TEXT, hello("flood", ""));
            Interruptible.succeeded(() -> isHeld.await(WAIT_MILLIS, TimeUnit.MILLISECONDS));
            try {
                for (int i = 0; i < 8300; i++) {
                    frame(out, WHOLE_TEXT, json("t", "kv", "c", "db/missions.jsonl", "k", "m" + i, "d", true, "ts", 1));
                }
                drain(in);
            } finally {
                isEnded.countDown();
            }
        }, (socket, in, out) -> drain(in)); Node two = new Node(live.config.httpPort, hello("two", ""))) {
            two.say("t", "members", "urls", List.of(flood.url()));
            live.until(ADMIN, "/api/cluster", "flood-name");
            ClusterTestAccess.waitOnly(live.server.cluster, SHORT);
            synchronized (missions) {
                isHeld.countDown();
                assertTrue(isEnded.await(WAIT_MILLIS, TimeUnit.MILLISECONDS), "the link to a node that floods stayed");
            }
            assertEquals("false", ServerTest.waitFor(() -> String.valueOf(live.server.cluster.status().toString().contains("flood-name")), "false", WAIT_MILLIS), "the ended link is still listed");
        }
    }

    @Test
    void aConnectionThatBreaksOffEndsItsLink() throws Exception {
        try (Socket cut = new Socket("127.0.0.1", live.config.httpPort)) {
            cut.getOutputStream().write(("GET /api/cluster/ws HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n"
                    + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nAuthorization: Cluster " + SECRET + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            byte[] hello = hello("cut", "").getBytes(StandardCharsets.UTF_8);
            ByteBuffer masked = ByteBuffer.allocate(hello.length + 6).put((byte) WHOLE_TEXT).put((byte) (0x80 | hello.length)).putInt(0).put(hello);
            cut.getOutputStream().write(masked.array());
            live.until(ADMIN, "/api/cluster", "cut-name");
            cut.setSoLinger(true, 0);
        }
        assertEquals("false", ServerTest.waitFor(() -> String.valueOf(live.server.cluster.status().toString().contains("cut-name")), "false", WAIT_MILLIS), "the broken link is still listed");
    }

    @Test
    void aFileIsAskedForOnceEvenWhenTwoNodesAreInSync() throws Exception {
        String hash = FederationRolTest.sha256("slow".getBytes(StandardCharsets.UTF_8));
        String page = "/api/cluster/blob/files/" + hash;
        AtomicInteger asked = new AtomicInteger();
        CountDownLatch answer = new CountDownLatch(1);
        HttpsServer files = files(new ConcurrentHashMap<>());
        files.createContext(page, exchange -> {
            asked.incrementAndGet();
            Interruptible.succeeded(() -> answer.await(WAIT_MILLIS, TimeUnit.MILLISECONDS));
            exchange.sendResponseHeaders(200, 4);
            exchange.getResponseBody().write("slow".getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        live.server.files.update("slow", Json.map("uid", "slow", "hash", hash, "name", "a.txt", "groups", List.of()));
        try (Node plain = new Node(live.config.httpPort, hello("plain", "")); Node two = new Node(live.config.httpPort, hello("two", "https://127.0.0.1:" + files.getAddress().getPort()))) {
            two.next("\"t\":\"synced\"");
            two.say("t", "synced");
            assertEquals("1", ServerTest.waitFor(() -> asked.toString(), "1", WAIT_MILLIS));
            plain.say("t", "synced");
            plain.say("t", "here", "uid", "AFTER-SYNC", "name", "x", "on", true);
            FederationTest.await(() -> live.server.cluster.callsignElsewhere("AFTER-SYNC") != null, WAIT_MILLIS);
            answer.countDown();
            FederationTest.await(() -> live.server.files.exists(hash), WAIT_MILLIS);
            assertTrue(live.server.files.exists(hash), "the file never arrived");
            assertEquals(1, asked.get(), "the file was asked for twice");
        } finally {
            answer.countDown();
            files.stop(0);
        }
    }

    @Test
    void aQuietLinkIsKeptOpen() throws Exception {
        ClusterTestAccess.waitOnly(live.server.cluster, SHORT);
        try (Node two = new Node(live.config.httpPort, hello("two", ""))) {
            two.next("\"t\":\"synced\"");
            two.next("\"t\":\"ping\"");
        }
    }

    @Test
    void aServerThatStopsTakesNoMoreNodes() throws Exception {
        live.server.cluster.close();
        try (Node two = new Node(live.config.httpPort, hello("two", ""))) {
            assertTrue(two.isEnded());
        }
        live.get(ADMIN, "/api/cluster", "!connected");
    }

    @Test
    void anUnfinishedClusterLetsNobodyIn() throws Exception {
        live.server.changeConfig(c -> c.cluster.put("secret", ""));
        assertFalse(live.server.cluster.enabled());
        assertFalse(live.server.cluster.authorized("Cluster "));
    }

    @Test
    void aConnectedNodeIsListedOnceAndLeftBehindByAMove() throws Exception {
        try (LiveServer other = new LiveServer(c -> c.address = "localhost"); Dialed steady = new Dialed(live.server.ca, (socket, in, out) -> {
            frame(out, WHOLE_TEXT, hello("steady", ""));
            drain(in);
        }); Node two = new Node(live.config.httpPort, hello("two", ""))) {
            two.say("t", "members", "urls", List.of(steady.url()));
            live.until(ADMIN, "/api/cluster", "steady-name");
            assertEquals(1, Json.objects(live.server.cluster.status(), "nodes").stream().filter(n -> steady.url().equals(n.get("url"))).count());
            live.server.cluster.join(other.server.cluster.invite());
            String gone = ServerTest.waitFor(() -> String.valueOf(live.server.cluster.status().toString().contains("127.0.0.1:" + closedPort)), "false", 2 * WAIT_MILLIS);
            assertEquals("false", gone, "an address of the old cluster is still dialed");
        }
    }

    @Test
    void onlyFilesThatRecordsMayNameAreHandedOut() throws Exception {
        byte[] content = "kept".getBytes(StandardCharsets.UTF_8);
        String hash = FederationRolTest.sha256(content);
        Path blob = live.dir.resolve("files/blobs").resolve(hash.substring(0, 2)).resolve(hash);
        Files.createDirectories(blob.getParent());
        Files.write(blob, content);
        assertEquals(blob, live.server.cluster.blob("files", hash));
        assertNull(live.server.cluster.blob("db", hash));
        assertNull(live.server.cluster.blob("files", "../../ca/key"));
        assertNull(live.server.cluster.blob("files", "0".repeat(64)));
        try (Node two = new Node(live.config.httpPort, hello("two", ""))) {
            long now = System.currentTimeMillis() * 1_000_000L + DAY_NANOS;
            for (Map.Entry<String, String> each : Map.of("has-it", hash, "bad-name", "../../ca/key").entrySet()) {
                two.say("t", "kv", "c", "files/files.jsonl", "k", each.getKey(), "v", Json.map("uid", each.getKey(), "hash", each.getValue(), "name", each.getKey()), "ts", now);
            }
            var store = org.jtak.store.Collection.find(live.dir.resolve("files"), "files.jsonl");
            assertEquals("true", ServerTest.waitFor(() -> String.valueOf(store.has("has-it") && store.has("bad-name")), "true", WAIT_MILLIS));
            two.say("t", "synced");
            two.say("t", "kv", "c", "files/files.jsonl", "k", "has-it", "d", true, "ts", now + 1);
            assertEquals("false", ServerTest.waitFor(() -> String.valueOf(store.has("has-it")), "false", WAIT_MILLIS));
        }
        assertTrue(Files.exists(blob));
    }

    @Test
    void eventsForDevicesOfAnotherNodeAreHandedOver() throws Exception {
        live.server.config().storeForwardChat = true;
        String profiles = "/Marti/api/device/profile/";
        live.expect(200, ADMIN, "POST", profiles + "dots", null);
        live.expect(200, ADMIN, "PUT", profiles + "dots/file?filename=a.txt", "content");
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/far?creatorUid=B-1&group=Blue", "");
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/far/subscription?uid=FAR-1", "");
        try (ServerTest.TakClient bea = live.device(BLUE, "D-1", "BEA"); Node two = new Node(live.config.httpPort, hello("two", ""))) {
            two.next("\"t\":\"synced\"");
            live.get(BLUE, "/api/missions/far", "\"callsign\":\"\"");
            two.say("t", "here", "uid", "FAR-1", "name", "FARAWAY", "on", true);
            live.until(BLUE, "/api/missions/far", "\"callsign\":\"FARAWAY\"");

            live.expect(200, BLUE, "PUT", "/Marti/api/missions/far/keywords?creatorUid=B-1", "[\"new\"]");
            String notice = two.next("t-x-m-c-k");
            assertTrue(notice.contains("\"t\":\"deliver\"") && notice.contains("\"to\":[\"FAR-1\"]"), notice);
            for (String contact : List.of("FAR-1", "FARAWAY")) {
                live.expect(200, ADMIN, "POST", profiles + "dots/send", "[\"" + contact + "\",\"nobody\"]");
                String offer = two.next("b-f-t-r");
                assertTrue(offer.contains("\"to\":[\"FAR-1\"]"), offer);
            }

            for (String to : List.of("uid='FAR-1'", "callsign='FARAWAY'", "callsign='OFFLINE'")) {
                String chat = LiveServer.event("CHAT-" + to.replaceAll(".*='|'", ""), "b-t-f", 1, 2).replace("</detail>", "<marti><dest " + to + "/></marti></detail>");
                two.say("t", "cot", "x", chat.replace("CHAT", "THEIRS"), "g", List.of("Blue"));
                bea.send(chat);
            }
            org.jtak.store.Collection waiting = org.jtak.store.Collection.find(live.dir.resolve("db"), "pending-chat.jsonl");
            ServerTest.waitFor(() -> String.valueOf(waiting.size()), "1", WAIT_MILLIS);
            assertEquals(List.of("CHAT-OFFLINE|cs:OFFLINE"), waiting.keys());
            for (String to : List.of("AWAY", "FARAWAY")) {
                live.expect(200, BLUE, "POST", "/api/cot", LiveServer.event("POSTED-" + to, "b-t-f", 1, 2).replace("</detail>", "<marti><dest callsign='" + to + "'/></marti></detail>"));
            }
            ServerTest.waitFor(() -> String.valueOf(waiting.size()), "2", WAIT_MILLIS);
            assertEquals(List.of("CHAT-OFFLINE|cs:OFFLINE", "POSTED-AWAY|cs:AWAY"), waiting.keys());

            two.say("t", "deliver", "x", "<event", "to", List.of("D-1"));
            two.say("t", "deliver", "x", event("HANDED"), "to", List.of("NOBODY-1", "D-1"));
            assertEquals("HANDED", bea.next("a-h-G", WAIT_MILLIS).uid);
            bea.send(ServerTest.sa("D-1", "BEATRIX"));
            assertTrue(two.next("BEATRIX").contains("D-1"));
        }
    }
}
