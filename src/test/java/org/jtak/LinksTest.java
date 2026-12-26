package org.jtak;

import org.jtak.cot.CotEvent;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Two servers joined by a link code relay positions both ways without looping. */
class LinksTest {
    static Server a;
    static Server b;
    static int aTcp;
    static int bTcp;
    static String code;

    static Server server(String name, boolean tls) throws Exception {
        Path dir = Files.createTempDirectory("jtak-link-" + name);
        Config c = new Config();
        c.name = name;
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = FederationTest.freePort();
        c.udpPort = 0;
        c.tlsPort = tls ? FederationTest.freePort() : 0;
        c.httpPort = 0;
        c.httpsPort = 0;
        c.enrollPort = 0;
        c.multicastEnabled = false;
        c.save(dir.resolve("config.json"));
        return new Server(dir, "test");
    }

    static String state(Server s, String role) {
        for (Map<String, Object> m : s.links.status()) {
            if (role.equals(m.get("role"))) {
                return Json.str(m, "state", "");
            }
        }
        return "";
    }

    @BeforeAll
    static void start() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        a = server("Alpha", true);
        b = server("Bravo", false);
        aTcp = a.config().tcpPort;
        bTcp = b.config().tcpPort;
        a.start();
        b.start();
        code = Json.str(a.links.invite("bravo", List.of("__ANON__")), "code", "");
        assertTrue(code.startsWith("jtak-link:"), code);
        assertThrows(IllegalArgumentException.class, () -> a.links.join(code, "alpha", List.of()), "a server joined its own link code");
        Map<String, Object> joined = b.links.join(code, "alpha", List.of("__ANON__"));
        assertEquals("alpha", joined.get("name"));
        FederationTest.await(() -> "connected".equals(state(a, "invited")) && "connected".equals(state(b, "joined")), 15_000);
    }

    @AfterAll
    static void stop() {
        b.close();
        a.close();
    }

    @Test
    void positionsCrossBothWaysAndCarryTheSendersFlowTag() throws Exception {
        try (FederationTest.Tak ca = new FederationTest.Tak(aTcp);
                FederationTest.Tak cb = new FederationTest.Tak(bTcp)) {
            Thread.sleep(300);
            ca.sa("LINK-ALPHA-1", "AlphaOne");
            CotEvent got = cb.next("a-f-G-U-C", "LINK-ALPHA-1", 5000);
            assertNotNull(got, "Bravo never saw Alpha's position");
            assertNotNull(got.detail.child("_flow-tags_"), "Alpha did not tag what it relayed");
            assertTrue(!got.detail.child("_flow-tags_").attr(a.broker.flowKey()).isEmpty());
            cb.sa("LINK-BRAVO-1", "BravoOne");
            assertNotNull(ca.next("a-f-G-U-C", "LINK-BRAVO-1", 5000), "Alpha never saw Bravo's position");
            FederationTest.await(() -> a.broker.byUid("LINK-BRAVO-1") != null && a.broker.byUid("LINK-BRAVO-1").relay, 5000);
            assertNotNull(a.broker.byUid("LINK-ALPHA-1"), "Alpha lost its own client");
            assertTrue(!a.broker.byUid("LINK-ALPHA-1").relay, "a relayed copy replaced Alpha's own client");
        }
    }

    @Test
    void eventsThatAlreadyPassedThroughAServerAreDroppedThere() throws Exception {
        try (FederationTest.Tak ca = new FederationTest.Tak(aTcp);
                FederationTest.Tak cb = new FederationTest.Tak(bTcp)) {
            Thread.sleep(300);
            String looped = "<event version=\"2.0\" uid=\"LOOPED-1\" type=\"a-f-G-U-C\" how=\"m-g\" time=\"%1$s\" start=\"%1$s\""
                    + " stale=\"%2$s\"><point lat=\"1\" lon=\"2\" hae=\"0\" ce=\"9\" le=\"9\"/><detail>"
                    + "<_flow-tags_ " + a.broker.flowKey() + "=\"%1$s\"/></detail></event>";
            java.time.Instant now = java.time.Instant.now();
            cb.out.write(String.format(looped, now, now.plusSeconds(300)).getBytes(StandardCharsets.UTF_8));
            cb.out.flush();
            cb.sa("NOT-LOOPED-1", "Fresh");
            assertNotNull(ca.next("a-f-G-U-C", "NOT-LOOPED-1", 5000));
            assertNotNull(b.history.latest("LOOPED-1"), "Bravo never accepted the test event");
            FederationTest.await(() -> a.history.latest("NOT-LOOPED-1") != null, 5000);
            Thread.sleep(500);
            assertNull(a.history.latest("LOOPED-1"), "Alpha accepted an event it had already relayed");
        }
    }

    // The link code for Alpha with one of its parts replaced.
    private static String changed(String key, String value) {
        Map<String, Object> body = Json.parseObject(new String(Base64.getUrlDecoder().decode(code.substring("jtak-link:".length())), StandardCharsets.UTF_8));
        body.put(key, value);
        return "jtak-link:" + Base64.getUrlEncoder().withoutPadding().encodeToString(Json.write(body).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void aLinkReconnectsAfterADropAndAfterARestart() throws Exception {
        try (ServerSocket other = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            other.setSoTimeout(15_000);
            Server s = server("Dana", false);
            s.start();
            assertEquals("alpha", s.links.join(changed("url", "tcp://127.0.0.1:" + other.getLocalPort()), " ", List.of()).get("name"));
            try (Socket first = other.accept()) {
                first.getOutputStream().write(("<event><broken></event>" + ServerTest.sa("DROPPED-1", "Dropped")).getBytes(StandardCharsets.UTF_8));
                FederationTest.await(() -> s.history.latest("DROPPED-1") != null, 10_000);
                assertEquals("connected", state(s, "joined"));
                first.setSoLinger(true, 0);
            }
            other.accept().close();
            s.close();
            Server again = new Server(s.dataDir, "test");
            again.start();
            other.accept().close();
            FederationTest.await(() -> again.links.status().getFirst().get("state").equals("retrying"), 10_000);
            assertTrue(again.links.remove("alpha"));
            assertTrue(again.links.status().isEmpty());
            again.close();
        }
    }

    @Test
    void removingAnInvitedServerEndsItsAccess() throws Exception {
        Server host = server("Erin", true);
        host.start();
        Server guest = server("Finn", false);
        guest.start();
        String own = Json.str(host.links.invite("Finn's team", List.of()), "code", "");
        assertTrue(host.links.isLinkUser("link-finn-s-team"));
        host.links.invite("Finn's team", List.of());
        guest.links.join(own, "erin", List.of());
        FederationTest.await(() -> "connected".equals(state(host, "invited")), 15_000);
        List<org.jtak.core.Client> connected = host.broker.clients().stream().filter(c -> c.identity().name().equals("link-finn-s-team")).toList();
        assertEquals(1, connected.size());
        assertTrue(host.links.remove("LINK-finn-s-team"));
        assertTrue(connected.getFirst().isClosed(), "a removed server is still connected");
        assertNull(host.directory.user("link-finn-s-team"), "the account stayed");
        FederationTest.await(() -> "retrying".equals(state(guest, "joined")), 15_000);
        Thread.sleep(2_000);
        assertEquals("retrying", state(guest, "joined"), "a removed server connected again");
        guest.close();
        host.close();
    }

    /** The second of two links with the same name must not replace the first. */
    @Test
    void linksAddedAtTheSameTimeGetTheirOwnNames() throws Exception {
        Server s = server("Gale", false);
        s.start();
        String own = changed("url", "tcp://127.0.0.1:" + FederationTest.freePort());
        try (java.util.concurrent.ExecutorService threads = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for (int round = 0; round < 5; round++) {
                String name = "same" + round;
                List<java.util.concurrent.Callable<String>> joins = java.util.Collections.nCopies(4, () -> Json.str(s.links.join(own, name, List.of()), "name", ""));
                for (java.util.concurrent.Future<String> joined : threads.invokeAll(joins)) {
                    assertTrue(s.links.remove(joined.get()), "a link lost its place to another one");
                }
            }
        }
        s.close();
    }

    // Starts a server that was saved with this link, whose settings a test chooses.
    private static Server linkedServer(String name, Object... settings) throws Exception {
        Server first = server(name, false);
        first.close();
        Map<String, Object> link = Json.map("name", "far", "enabled", true, "direction", "both", "groups", List.of("__ANON__"), "certFile", "", "trustFile", "");
        link.putAll(Json.map(settings));
        Files.writeString(first.dataDir.resolve("db/links.jsonl"), Json.write(Json.map("k", "far", "v", link)) + "\n");
        Server again = new Server(first.dataDir, "test");
        again.start();
        return again;
    }

    /** Reads what a link sends until this text came, or returns what came when the time is over. */
    private static String readUntil(Socket s, String text, int waitMillis) throws java.io.IOException {
        s.setSoTimeout(waitMillis);
        StringBuilder all = new StringBuilder();
        try {
            for (int b; all.indexOf(text) < 0 && (b = s.getInputStream().read()) >= 0; ) {
                all.append((char) b);
            }
        } catch (java.net.SocketTimeoutException e) {
            all.append(" (nothing more)");
        }
        return all.toString();
    }

    @Test
    void aLinkSendsAndTakesOnlyWhatItIsSetTo() throws Exception {
        try (ServerSocket other = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            other.setSoTimeout(15_000);
            String url = "tcp://127.0.0.1:" + other.getLocalPort();
            for (String direction : List.of("in", "out")) {
                Server s = linkedServer("One-way-" + direction, "url", url, "direction", direction, "noPresence", true);
                try (Socket far = other.accept(); FederationTest.Tak own = new FederationTest.Tak(s.config().tcpPort)) {
                    FederationTest.await(() -> "connected".equals(state(s, "joined")), 5000);
                    far.getOutputStream().write(ServerTest.sa("FAR-" + direction, "Far").getBytes(StandardCharsets.UTF_8));
                    own.sa("OWN-" + direction, "Own");
                    boolean takes = direction.equals("in");
                    String sent = readUntil(far, "OWN-" + direction, takes ? 1000 : 5000);
                    assertEquals(!takes, sent.contains("OWN-" + direction), sent);
                    assertTrue(!sent.contains("JTAK-"), "a link set to hide the server announced it: " + sent);
                    FederationTest.await(() -> Json.num(s.links.status().getFirst(), "received", 0) > 0, 5000);
                    assertEquals(takes, s.history.latest("FAR-" + direction) != null, "direction " + direction);
                }
                s.close();
            }
        }
    }

    @Test
    void aQuietLinkSendsPings() throws Exception {
        try (ServerSocket other = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            other.setSoTimeout(15_000);
            Server s = linkedServer("Quiet", "url", "tcp://127.0.0.1:" + other.getLocalPort());
            try (Socket far = other.accept()) {
                String sent = readUntil(far, "link:far-ping", 20_000);
                assertTrue(sent.contains("JTAK-") && sent.endsWith("link:far-ping"), sent);
            }
            s.close();
        }
    }

    @Test
    void aSwitchedOffOrBrokenLinkStaysListedAndTheRestRuns() throws Exception {
        Server off = linkedServer("Off", "url", "tcp://127.0.0.1:1", "enabled", false);
        Map<String, Object> shown = off.links.status().getFirst();
        assertEquals("far stopped 0 0", shown.get("name") + " " + shown.get("state") + " " + shown.get("attempts") + " " + shown.get("contacts"));
        assertTrue(off.links.remove("far"));
        assertEquals(List.of(), off.links.status());
        off.close();
        Server broken = linkedServer("Broken", "url", "tls://127.0.0.1:1", "certFile", "/nowhere/far.pem");
        FederationTest.await(() -> Json.str(broken.links.status().getFirst(), "error", "").contains(Path.of("/nowhere/far.pem").toString()), 5000);
        assertEquals("retrying", state(broken, "joined"));
        broken.close();
    }

    @Test
    void aServerThatNeverAnswersIsTriedAgain() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Server s = server("Patient", false);
            org.jtak.core.LinkTestAccess.readTimeout(s.links, 300);
            s.start();
            s.links.join(changed("url", "tls://127.0.0.1:" + silent.getLocalPort()), "...", List.of());
            FederationTest.await(() -> "retrying".equals(state(s, "joined")), 10_000);
            try (Socket given = silent.accept()) {
                given.setSoTimeout(3000);
                assertTrue(given.getInputStream().readAllBytes().length > 0, "the link did not greet the other server");
            }
            s.close();
        }
    }

    @Test
    void aFullServerDoesNotTakeALink() throws Exception {
        try (ServerSocket other = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Server s = server("Full", false);
            s.config().maxClients = 0;
            s.start();
            s.links.join(changed("url", "tcp://127.0.0.1:" + other.getLocalPort()), "...", List.of());
            FederationTest.await(() -> "retrying".equals(state(s, "joined")), 5000);
            Map<String, Object> shown = s.links.status().getFirst();
            assertEquals("link: the server is at its client limit", shown.get("name") + ": " + shown.get("error"));
            try (Socket refused = other.accept()) {
                refused.setSoTimeout(5000);
                assertEquals(-1, refused.getInputStream().read(), "the connection stays open although it is not used");
            }
            s.close();
        }
    }

    @Test
    void unusableCodesAndAddressesAreExplained() {
        for (String[] bad : new String[][] {{"cert", ""}, {"cert", "nonsense"}, {"url", "gopher://x:1"}, {"url", "not an address"}, {"ca", "nonsense"}, {"url", ""}, {"ca", ""}, {"v", "2"}, {"url", "//x:1"}, {"url", "tcp:x"}}) {
            assertThrows(IllegalArgumentException.class, () -> b.links.join(changed(bad[0], bad[1]), "", List.of()), List.of(bad).toString());
        }
        assertEquals("the TLS CoT port is turned off, so no other server can connect", assertThrows(IllegalArgumentException.class, () -> b.links.invite("x", null)).getMessage());
    }

    @Test
    void codesAreCheckedAndGolangTakServerCodesAreAccepted() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> b.links.join("not-a-code", "", List.of()));
        assertThrows(IllegalArgumentException.class, () -> b.links.join(null, "", List.of()));
        assertThrows(IllegalArgumentException.class, () -> b.links.join("jtak-link:%%%", "", List.of()));
        Map<String, Object> other = b.links.join(code.replace("jtak-link:", "golangtakserver-link:"), "alpha", List.of("__ANON__"));
        assertEquals("alpha-2", other.get("name"));
        assertTrue(b.links.remove("alpha-2"));
        assertTrue(!Files.exists(b.dataDir.resolve("links").resolve("alpha-2.pem")), "the removed link kept its key file");
        assertTrue(b.links.remove("alpha-2") == false);
        a.directory.putUser("link-carol", "carolpass1", false, List.of("Blue"), List.of("Blue"));
        assertThrows(IllegalArgumentException.class, () -> a.links.invite("carol", List.of()));
        assertThrows(IllegalArgumentException.class, () -> a.links.invite("  ", List.of()));
    }

    @Test
    void aLinkTakesEveryKindOfMessageUntilItIsClosed() throws Exception {
        try (ServerSocket other = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            other.setSoTimeout(15_000);
            Server s = linkedServer("Kinds", "url", "tcp://127.0.0.1:" + other.getLocalPort());
            assertTrue(!s.links.isLinkUser(null) && !s.links.isLinkUser("link-partner"));
            org.jtak.store.Collection.find(s.dataDir.resolve("db"), "link-invites.jsonl").put("link-partner", Json.map("user", "link-partner", "name", "partner", "created", "2026-12-25T00:00:00Z"));
            s.broker.addListener(m -> {
                if (m.event.uid.equals("CLOSING") && m.from != null) {
                    m.from.close();
                }
            });
            try (Socket far = other.accept()) {
                FederationTest.await(() -> "connected".equals(state(s, "joined")), 5000);
                assertEquals("waiting", state(s, "invited"), "our own link was taken for the invited server");
                java.io.ByteArrayOutputStream sent = new java.io.ByteArrayOutputStream();
                sent.writeBytes(org.jtak.proto.TakProto.streamFrame(new byte[0]));
                sent.writeBytes(org.jtak.proto.TakProto.streamFrame(org.jtak.proto.TakProto.encodeEvent(CotEvent.create("BINARY", "a-f-G", 300))));
                for (CotEvent e : List.of(CotEvent.create("CONTROL", "t-x-note", 300), CotEvent.create("CLOSING", "a-f-G", 300), CotEvent.create("TOO-LATE", "a-f-G", 300))) {
                    sent.writeBytes(e.toXmlString().getBytes(StandardCharsets.UTF_8));
                }
                far.getOutputStream().write(sent.toByteArray());
                FederationTest.await(() -> "retrying".equals(state(s, "joined")), 5000);
                assertTrue(s.history.latest("BINARY") != null && s.history.latest("CONTROL") == null && s.history.latest("TOO-LATE") == null);
            }
            s.links.close();
            s.links.start();
            FederationTest.await(() -> "stopped".equals(state(s, "joined")), 5000);
            assertEquals("stopped", state(s, "joined"), "a link started after the server closed");
            s.close();
        }
    }
}
