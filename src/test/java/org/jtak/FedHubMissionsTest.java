package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.jtak.fed.FedConfig;
import org.jtak.fed.FigProto;
import org.jtak.fed.Rol;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

/** The hub policy also decides which missions pass from one federate to another. */
class FedHubMissionsTest {
    private static final int WAIT_MILLIS = 15_000;
    private static final List<String> GROUPS = List.of("Blue", "Red");

    @TempDir
    static Path dir;
    private static Server hub;
    private static Server alpha;
    private static Server bravo;
    private static int hubHttp;

    @BeforeAll
    static void start() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        hubHttp = FederationTest.freePort();
        hub = FederationRolTest.server("HubM", hubHttp);
        alpha = FederationRolTest.server("AlphaM", 0);
        bravo = FederationRolTest.server("BravoM", 0);
        hub.directory.putUser("alice", "alicepass1", false, GROUPS, GROUPS);
        int port = FederationTest.freePort();
        for (Server s : List.of(hub, alpha, bravo)) {
            s.start();
            s.federation.config.update(c -> {
                c.put("enabled", true);
                c.put("v1Port", 0);
                c.put("v2Port", s == hub ? port : 0);
                c.put("groups", GROUPS);
                for (Server other : List.of(hub, alpha, bravo)) {
                    if (other != s) {
                        FedConfig.list(c, "trustedCAs").add(Pem.certificate(other.ca.cert()));
                    }
                }
                if (s != hub) {
                    FedConfig.list(c, "outgoing").add(Json.map("name", "Hub", "address", "127.0.0.1", "port", port, "protocolVersion", 2, "enabled", true, "reconnectInterval", 1));
                }
            });
            s.federation.apply();
        }
        FederationTest.await(() -> hub.federation.connectedCount() == 2, WAIT_MILLIS);
    }

    @AfterAll
    static void stop() {
        for (Server s : List.of(bravo, alpha, hub)) {
            s.close();
        }
    }

    private static Map<String, Object> node(String id, Server s) {
        return Json.map("id", id, "type", "federate", "federate", FedConfig.norm(CertAuthority.fingerprint(s.serverCert())));
    }

    // Alpha may pass its Blue missions to Bravo, and nothing else goes through the hub.
    private static void onlyBlueToBravo(boolean relayOnly) throws Exception {
        hub.federation.hub().setPolicy(Json.map("enabled", true, "brokerOnly", relayOnly, "nodes", List.of(node("a", alpha), node("b", bravo)),
                "edges", List.of(Json.map("from", "a", "to", "b", "filter", "allowed", "allowedGroups", List.of("Blue")))));
    }

    private static void fromAlpha(String mission, String group) {
        alpha.federation.rol().broadcast(new Rol.Program("create", "mission", Json.map("name", mission, "description", "from Alpha"), List.of(group)));
    }

    private static void arrives(Server s, String mission) throws Exception {
        FederationTest.await(() -> s.missions.get(mission) != null, WAIT_MILLIS);
        assertNotNull(s.missions.get(mission), mission + " did not reach " + s.config().name);
    }

    // Waits until everything Alpha sent so far went through the hub to Bravo.
    private static void settle() throws Exception {
        String marker = "Marker " + UUID.randomUUID();
        fromAlpha(marker, "Blue");
        arrives(bravo, marker);
    }

    private static void log(String mission) throws Exception {
        assertEquals(201, FederationRolTest.call(hubHttp, "POST", "/Marti/api/missions/logs/entries",
                Json.write(Json.map("missionNames", List.of(mission), "content", "note on " + mission, "creatorUid", "hub-1"))).statusCode());
    }

    private static int logs(Server s, String mission) {
        Map<String, Object> m = s.missions.get(mission);
        return m == null ? 0 : Json.objects(m, "logs").size();
    }

    @Test
    void missionsFollowTheHubPolicy() throws Exception {
        fromAlpha("No Hub", "Red");
        arrives(hub, "No Hub");
        arrives(bravo, "No Hub");

        onlyBlueToBravo(false);
        alpha.federation.rol().broadcast(new Rol.Program("create", "mission", Json.map("name", "Closed"), List.of("Red")));
        alpha.missions.put(Json.map("name", "Closed", "groups", List.of("Red"), "tool", "public"));
        fromAlpha("Open", "Blue");
        arrives(bravo, "Open");
        arrives(hub, "Closed");
        assertNull(bravo.missions.get("Closed"), "a mission went where the hub policy does not let it");

        log("Closed");
        log("Open");
        FederationTest.await(() -> logs(bravo, "Open") == 1 && logs(alpha, "Closed") == 1, WAIT_MILLIS);
        assertEquals(1, logs(alpha, "Closed"), "a change made on the hub did not go back to the mission's own server");
        settle();
        assertNull(bravo.missions.get("Closed"));

        bravo.federation.config.update(c -> c.put("enabled", false));
        bravo.federation.apply();
        FederationTest.await(() -> hub.federation.connectedCount() == 1, WAIT_MILLIS);
        hub.missions.put(Json.map("name", "Zulu", "groups", List.of("Blue"), "tool", "public"));
        bravo.federation.config.update(c -> c.put("enabled", true));
        bravo.federation.apply();
        arrives(bravo, "Zulu");
        assertNull(bravo.missions.get("Closed"), "reconnecting gave Bravo a mission the hub policy keeps from it");

        onlyBlueToBravo(true);
        byte[] file = "relayed file".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String hash = FederationRolTest.sha256(file);
        alpha.federation.rol().broadcast(new Rol.Program("create", "resource", Json.map("name", "relayed.txt", "hash", hash), List.of("Blue")).withPayload(List.of(new FigProto.Blob(1, file, "relayed.txt"))));
        fromAlpha("Relayed", "Blue");
        arrives(bravo, "Relayed");
        assertNotNull(bravo.files.get(hash), "the file was not relayed");
        assertNull(hub.missions.get("Relayed"), "a relay-only hub kept a mission for its own devices");
        assertNull(hub.files.get(hash), "a relay-only hub kept a file for its own devices");
        hub.federation.hub().setPolicy(Json.map("enabled", false));
    }
}
