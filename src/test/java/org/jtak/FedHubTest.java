package org.jtak;

import org.jtak.cot.CotEvent;
import org.jtak.fed.FedConfig;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A hub server with two federates: the hub policy decides what passes between them and to the hub's own clients. */
class FedHubTest {
    static Server hub;
    static Server alpha;
    static Server bravo;
    static int hubTcp;
    static int alphaTcp;
    static int bravoTcp;

    @BeforeAll
    static void start() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        hubTcp = FederationTest.freePort();
        alphaTcp = FederationTest.freePort();
        bravoTcp = FederationTest.freePort();
        hub = FederationTest.server("Hub", hubTcp);
        alpha = FederationTest.server("Alpha", alphaTcp);
        bravo = FederationTest.server("Bravo", bravoTcp);
        hub.start();
        alpha.start();
        bravo.start();
        int fedPort = FederationTest.freePort();
        String hubCa = Pem.certificate(hub.ca.cert());
        hub.federation.config.update(c -> {
            c.put("enabled", true);
            c.put("v1Port", fedPort);
            FedConfig.list(c, "trustedCAs").add(Pem.certificate(alpha.ca.cert()));
            FedConfig.list(c, "trustedCAs").add(Pem.certificate(bravo.ca.cert()));
        });
        hub.federation.apply();
        for (Server s : new Server[] {alpha, bravo}) {
            s.federation.config.update(c -> {
                c.put("enabled", true);
                c.put("v1Port", 0);
                FedConfig.list(c, "trustedCAs").add(hubCa);
                FedConfig.list(c, "outgoing").add(Json.map("name", "Hub", "address", "127.0.0.1", "port", fedPort,
                        "protocolVersion", 1, "enabled", true, "reconnectInterval", 1));
            });
            s.federation.apply();
        }
        FederationTest.await(() -> hub.federation.connectedCount() == 2, 15_000);
    }

    @AfterAll
    static void stop() {
        bravo.close();
        alpha.close();
        hub.close();
    }

    private static String fingerprint(Server s) {
        return FedConfig.norm(CertAuthority.fingerprint(s.serverCert()));
    }

    /** Sends a position from Alpha and returns what a Bravo client and a hub client saw. */
    private static CotEvent[] send(String uid) throws Exception {
        try (FederationTest.Tak a = new FederationTest.Tak(alphaTcp);
                FederationTest.Tak b = new FederationTest.Tak(bravoTcp);
                FederationTest.Tak h = new FederationTest.Tak(hubTcp)) {
            b.sa("BRAVO-" + uid, "Bravo " + uid);
            h.sa("HUB-" + uid, "Hub " + uid);
            Thread.sleep(400);
            b.events.clear();
            h.events.clear();
            a.sa(uid, "From Alpha");
            return new CotEvent[] {find(b, uid, 3000), find(h, uid, 1500)};
        }
    }

    private static CotEvent find(FederationTest.Tak t, String uid, long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            CotEvent e = t.events.poll(100, TimeUnit.MILLISECONDS);
            if (e != null && e.uid.equals(uid)) {
                return e;
            }
        }
        return null;
    }

    @Test
    void hubPolicyDecidesWhatPasses() throws Exception {
        CotEvent[] open = send("ALPHA-OPEN");
        assertNotNull(open[0], "with the hub off, Alpha's position did not reach Bravo");
        assertNotNull(open[1], "with the hub off, Alpha's position did not reach the hub's client");

        hub.federation.hub().setPolicy(Json.map("enabled", true));
        CotEvent[] closed = send("ALPHA-CLOSED");
        assertNull(closed[0], "with no rules, Alpha's position still reached Bravo");
        assertNotNull(closed[1], "the hub's own client stopped getting federated traffic without broker-only mode");

        List<Map<String, Object>> conns = hub.federation.hub().connections();
        assertEquals(2, conns.size());
        List<String> names = conns.stream().map(c -> (String) c.get("name")).toList();
        assertEquals(names.stream().sorted().toList(), names, "the list is not in the order of the names");
        String aName = "";
        String bName = "";
        for (Map<String, Object> c : conns) {
            if (c.get("certificateFingerprint").equals(fingerprint(alpha))) {
                aName = (String) c.get("name");
            } else {
                bName = (String) c.get("name");
            }
        }
        hub.federation.hub().setPolicy(Json.map("enabled", true, "brokerOnly", true,
                "rules", List.of(Json.map("from", aName, "to", bName, "types", List.of("a-*")))));
        CotEvent[] ruled = send("ALPHA-RULE");
        assertNotNull(ruled[0], "a matching name rule did not let Alpha's position through");
        assertNull(ruled[1], "broker-only mode still delivered federated traffic to the hub's own client");

        hub.federation.hub().setPolicy(Json.map("enabled", true,
                "nodes", List.of(Json.map("id", "a", "type", "federate", "federate", fingerprint(alpha)),
                        Json.map("id", "b", "type", "federate", "federate", fingerprint(bravo))),
                "edges", List.of(Json.map("from", "a", "to", "b", "filter", "disallowed", "disallowedGroups", List.of("__ANON__")))));
        assertNull(send("ALPHA-GRAPH-BLOCKED")[0], "an edge that disallows the message's group let it through");

        hub.federation.hub().setPolicy(Json.map("enabled", true,
                "nodes", List.of(Json.map("id", "a", "type", "federate", "federate", fingerprint(alpha)),
                        Json.map("id", "b", "type", "federate", "federate", fingerprint(bravo))),
                "edges", List.of(Json.map("from", "a", "to", "b"))));
        assertNotNull(send("ALPHA-GRAPH")[0], "a graph edge from Alpha to Bravo did not pass the position");

        hub.federation.hub().setPolicy(Json.map("enabled", true, "denyUnlisted", true,
                "nodes", List.of(Json.map("id", "a", "type", "federate", "federate", fingerprint(alpha)))));
        FederationTest.await(() -> hub.federation.connectedCount() == 1, 10_000);

        hub.federation.hub().setPolicy(Json.map("enabled", false));
        FederationTest.await(() -> hub.federation.connectedCount() == 2, 15_000);
    }

    @Test
    void policyChecksAndTokens() throws Exception {
        var h = hub.federation.hub();
        assertThrows(IllegalArgumentException.class, () -> h.setPolicy(Json.map("enabled", true,
                "nodes", List.of(Json.map("id", "x", "type", "bogus")))));
        assertThrows(IllegalArgumentException.class, () -> h.setPolicy(Json.map("enabled", true,
                "nodes", List.of(Json.map("id", "x", "type", "token")), "edges", List.of(Json.map("from", "x", "to", "nope")))));
        assertThrows(IllegalArgumentException.class, () -> h.setPolicy(Json.map("enabled", true,
                "nodes", List.of(Json.map("id", "x", "type", "token")), "edges", List.of(Json.map("from", "x", "to", "x", "allowedGroupSets", List.of("missing"))))));

        Map<String, Object> saved = h.setPolicy(Json.map("enabled", false,
                "nodes", List.of(Json.map("id", "tg", "name", "Partners", "type", "token"))));
        assertEquals(1, Json.objects(saved, "nodes").size());
        Map<String, Object> tok = h.createToken("tg", "partner-1", 3600);
        assertNotNull(tok);
        assertNull(h.createToken("missing", "x", 0));
        Map<String, Object> claims = hub.federation.tokens().verify((String) tok.get("token"));
        assertEquals("tg", claims.get("grp"));

        h.setPolicy(Json.map("enabled", true, "nodes", List.of(Json.map("id", "tg", "name", "Partners", "type", "token"))));
        assertEquals(1, Json.objects(Json.objects(h.policy(), "nodes").get(0), "tokens").size(), "an update without tokens dropped them");
        assertTrue(h.deleteToken("tg", (String) tok.get("id")));
        assertTrue(!h.deleteToken("tg", (String) tok.get("id")));
        h.setPolicy(Json.map("enabled", false));
    }
}
