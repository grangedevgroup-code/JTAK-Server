package org.jtak;

import org.jtak.cot.CotEvent;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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

    @Test
    void codesAreCheckedAndGolangTakServerCodesAreAccepted() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> b.links.join("not-a-code", "", List.of()));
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
}
