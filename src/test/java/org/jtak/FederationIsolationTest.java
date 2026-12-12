package org.jtak;

import org.jtak.FederationTest.Tak;
import org.jtak.core.Missions;
import org.jtak.fed.FedConfig;
import org.jtak.pki.Pem;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

// Mission changes a federate sends stay in the federate's own groups and never copy reports those groups may not see.
class FederationIsolationTest {
    private static final String BLUE_UID = "QZFED-BLUE";
    private static final String BLUE_CALLSIGN = "QZFEDBLUECALL";
    private static final String DELTA_UID = "QZFED-DELTA";
    private static final String DELTA_CALLSIGN = "QZFEDDELTACALL";
    private static final String SHARED = "QZFEDSHARED";
    private static final String LOCAL_ONLY = "QZFEDLOCAL";
    private static final long WAIT_MILLIS = 10_000;

    static Server charlie;
    static Server delta;
    static int charlieTcp;
    static int deltaTcp;
    static int deltaHttp;

    @BeforeAll
    static void start() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        charlieTcp = FederationTest.freePort();
        deltaTcp = FederationTest.freePort();
        deltaHttp = FederationTest.freePort();
        charlie = server("Charlie", charlieTcp, 0, "Blue");
        delta = server("Delta", deltaTcp, deltaHttp, "__ANON__");
        charlie.start();
        delta.start();
        int v2Port = FederationTest.freePort();
        String charlieCa = Pem.certificate(charlie.ca.cert());
        String deltaCa = Pem.certificate(delta.ca.cert());
        charlie.federation.config.update(x -> {
            x.put("enabled", true);
            x.put("v1Port", 0);
            x.put("v2Port", v2Port);
            FedConfig.list(x, "trustedCAs").add(deltaCa);
        });
        charlie.federation.apply();
        delta.federation.config.update(x -> {
            x.put("enabled", true);
            x.put("v1Port", 0);
            x.put("v2Port", 0);
            FedConfig.list(x, "trustedCAs").add(charlieCa);
            FedConfig.list(x, "outgoing").add(Json.map("name", "Charlie", "address", "127.0.0.1", "port", v2Port,
                    "protocolVersion", 2, "enabled", true, "reconnectInterval", 1));
        });
        delta.federation.apply();
        FederationTest.await(() -> charlie.federation.connectedCount() == 1 && delta.federation.connectedCount() == 1,
                15_000);
        String deltaId = charlie.federation.connections().getFirst().get("federateId").toString();
        charlie.federation.config.update(x -> FedConfig.list(x, "federates").add(Json.map("id", deltaId,
                "name", "Delta", "inboundGroups", List.of("Red"), "outboundGroups", List.of("Red"))));
        charlie.federation.apply();
        FederationTest.await(() -> charlie.federation.connectedCount() == 1 && delta.federation.connectedCount() == 1,
                15_000);
    }

    @AfterAll
    static void stop() {
        if (delta != null) {
            delta.close();
        }
        if (charlie != null) {
            charlie.close();
        }
    }

    private static Server server(String name, int tcp, int http, String anonymousGroup) throws Exception {
        Path dir = Files.createTempDirectory("jtak-fediso-" + name);
        Config c = new Config();
        c.name = name;
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = tcp;
        c.udpPort = 0;
        c.tlsPort = 0;
        c.httpPort = http;
        c.httpsPort = 0;
        c.enrollPort = 0;
        c.multicastEnabled = false;
        c.handshakeTimeoutSec = 1;
        c.anonymousGroup = anonymousGroup;
        c.save(dir.resolve("config.json"));
        return new Server(dir, "test");
    }

    private static void deltaSends(String method, String path, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + deltaHttp + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json");
        HttpResponse<String> r = HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(2, r.statusCode() / 100, method + " " + path + " on Delta: " + r.statusCode() + " " + r.body());
    }

    private static String stored(String mission) {
        return Json.write(charlie.missions.get(mission)) + " " + charlie.missions.cot(mission, BLUE_UID) + " "
                + charlie.missions.cot(mission, DELTA_UID);
    }

    private static int items(String mission) {
        Map<String, Object> m = charlie.missions.get(mission);
        return m == null ? 0 : Missions.list(m, "items").size();
    }

    @Test
    void federatedMissionChangesStayInsideTheFederatesGroups() throws Exception {
        charlie.missions.put(Json.map("name", LOCAL_ONLY, "guid", "QZFED-LOCAL-GUID", "tool", "ExCheck",
                "created", Instant.now().toString(), "groups", new ArrayList<>(List.of("Red")),
                "keywords", new ArrayList<>(), "expiration", -1L));
        try (Tak blue = new Tak(charlieTcp); Tak device = new Tak(deltaTcp)) {
            Thread.sleep(300);
            blue.sa(BLUE_UID, BLUE_CALLSIGN);
            device.sa(DELTA_UID, DELTA_CALLSIGN);
            FederationTest.await(() -> charlie.broker.latest(BLUE_UID) != null
                    && charlie.broker.latest(DELTA_UID) != null, WAIT_MILLIS);
            String uids = "{\"uids\":[\"" + BLUE_UID + "\",\"" + DELTA_UID + "\"]}";
            for (String mission : List.of(SHARED, LOCAL_ONLY)) {
                deltaSends("PUT", "/Marti/api/missions/" + mission + "?creatorUid=" + DELTA_UID, null);
                deltaSends("PUT", "/Marti/api/missions/" + mission + "/contents?creatorUid=" + DELTA_UID, uids);
            }
            FederationTest.await(() -> items(SHARED) == 2, WAIT_MILLIS);
            Thread.sleep(1000);
            assertEquals(List.of("Red"), Json.strings(charlie.missions.get(SHARED), "groups"));
            assertTrue(stored(SHARED).contains(DELTA_CALLSIGN),
                    "the report the federate may see was not copied, so this check proves nothing");
            assertFalse(stored(SHARED).contains(BLUE_CALLSIGN), "a federate copied a Blue report into a Red mission");
            assertEquals(0, items(LOCAL_ONLY), "a federate changed a mission that does not federate");
        }
    }
}
