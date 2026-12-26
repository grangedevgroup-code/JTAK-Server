package org.jtak;

import org.jtak.cot.CotEvent;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Two nodes joined into one cluster share their stores, keys and live traffic. */
class ClusterTest {
    static Path node(String name) throws Exception {
        Path dir = Files.createTempDirectory("jtak-cluster-" + name);
        Config c = new Config();
        c.name = name;
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = FederationTest.freePort();
        c.udpPort = 0;
        c.tlsPort = 0;
        c.httpPort = 0;
        c.httpsPort = FederationTest.freePort();
        c.enrollPort = 0;
        c.multicastEnabled = false;
        c.video.put("enabled", false);
        c.save(dir.resolve("config.json"));
        return dir;
    }

    static boolean synced(Server s) {
        List<Map<String, Object>> nodes = Json.objects(s.cluster.status(), "nodes");
        return !nodes.isEmpty() && nodes.stream().allMatch(n -> Json.bool(n, "synced", false));
    }

    @Test
    void joinedNodesShareStoresKeysAndTraffic() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        Path aDir = node("Alpha");
        Path bDir = node("Bravo");
        Server a = new Server(aDir, "test");
        Server b = new Server(bDir, "test");
        Server b2 = null;
        try {
            a.start();
            b.start();
            a.directory.putUser("alice", "alicepass1", false, List.of("Blue"), List.of("Blue"));
            a.missions.put(Json.map("name", "Op Early", "guid", "g-early", "groups", List.of("Blue"), "created", "2026-12-09T00:00:00Z"));
            var stored = a.files.put("cluster file body".getBytes(StandardCharsets.UTF_8));
            a.files.record(Json.map("uid", "file-1", "name", "orders.txt", "hash", stored.hash(), "size", stored.size(), "groups", List.of()));
            b.directory.putUser("alice", "otherpass1", false, List.of("Red"), List.of("Red"));
            String code = a.cluster.invite();
            assertTrue(code.startsWith("jtak-cluster:"));
            assertThrows(IllegalArgumentException.class, () -> a.cluster.join(code), "a node joined its own cluster");
            assertThrows(IllegalArgumentException.class, () -> b.cluster.join("jtak-cluster:" + "x".repeat(40)));
            b.cluster.join(code);
            b.close();
            b2 = new Server(bDir, "test");
            Server bb = b2;
            bb.start();
            FederationTest.await(() -> synced(a) && synced(bb), 30_000);
            assertEquals(a.ca.cert(), bb.ca.cert(), "the joined node kept its own CA");
            assertArrayEquals(Files.readAllBytes(aDir.resolve("certs/oauth-token.key")), Files.readAllBytes(bDir.resolve("certs/oauth-token.key")));
            assertNotNull(bb.directory.user("alice"), "a user made before joining did not arrive");
            assertEquals(List.of("Blue"), bb.directory.user("alice").inGroups(), "the joining node's own copy won over the cluster's");
            assertNotNull(bb.missions.get("Op Early"), "a mission made before joining did not arrive");
            FederationTest.await(() -> bb.files.get("file-1") != null && bb.files.exists(stored.hash()), 15_000);
            assertEquals("cluster file body", Files.readString(bb.files.blob(stored.hash())));

            bb.directory.putUser("bob", "bobpass123", false, List.of("Blue"), List.of("Blue"));
            FederationTest.await(() -> a.directory.user("bob") != null, 10_000);
            a.directory.deleteUser("alice");
            FederationTest.await(() -> bb.directory.user("alice") == null, 10_000);
            assertNull(bb.directory.user("alice"), "a delete did not replicate");
            assertNotNull(a.directory.authenticate("bob", "bobpass123"), "a password set on one node does not work on the other");

            try (FederationTest.Tak ta = new FederationTest.Tak(a.config().tcpPort);
                    FederationTest.Tak tb = new FederationTest.Tak(bb.config().tcpPort)) {
                Thread.sleep(400);
                ta.sa("CLUSTER-A-1", "AlphaUser");
                CotEvent seen = tb.next("a-f-G-U-C", "CLUSTER-A-1", 8000);
                assertNotNull(seen, "a position on one node did not reach a device on the other");
                tb.sa("CLUSTER-B-1", "BravoUser");
                assertNotNull(ta.next("a-f-G-U-C", "CLUSTER-B-1", 8000), "traffic did not flow back");
                FederationTest.await(
                        () ->
                                Json.objects(a.cluster.status(), "nodes").stream()
                                        .anyMatch(n -> Json.num(n, "devices", 0) > 0),
                        8000);
            }

            a.cluster.leave();
            FederationTest.await(
                    () ->
                            Json.objects(bb.cluster.status(), "nodes").stream()
                                    .noneMatch(n -> "connected".equals(n.get("state"))),
                    15_000);
            a.directory.putUser("carol", "carolpass1", false, List.of("Blue"), List.of("Blue"));
            Thread.sleep(1500);
            assertNull(bb.directory.user("carol"), "a node kept replicating after leaving");
        } finally {
            a.close();
            if (b2 != null) {
                b2.close();
            }
        }
    }

    @Test
    void missionContentReachesSubscribersOnEveryNode() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        Path bDir = node("Bravo");
        try (Server a = new Server(node("Alpha"), "test")) {
            a.start();
            try (Server joining = new Server(bDir, "test")) {
                joining.start();
                joining.cluster.join(a.cluster.invite());
            }
            try (Server b = new Server(bDir, "test")) {
                b.start();
                FederationTest.await(() -> synced(a) && synced(b), 30_000);
                String group = a.config().anonymousGroup;
                a.missions.put(Json.map("name", "Op Shared", "guid", "g-shared", "groups", List.of(group), "defaultRole", "MISSION_SUBSCRIBER",
                        "created", "2026-12-09T00:00:00Z", "subs", List.of(Json.map("clientUid", "CLUSTER-B-1", "username", "anonymous",
                                "role", "MISSION_SUBSCRIBER", "created", "2026-12-09T00:00:00Z"))));
                FederationTest.await(() -> b.missions.get("Op Shared") != null, 10_000);
                try (FederationTest.Tak ta = new FederationTest.Tak(a.config().tcpPort); FederationTest.Tak tb = new FederationTest.Tak(b.config().tcpPort)) {
                    tb.sa("CLUSTER-B-1", "BravoUser");
                    ta.sa("CLUSTER-A-1", "AlphaUser");
                    assertNotNull(tb.next("a-f-G-U-C", "CLUSTER-A-1", 8000));
                    CotEvent point = CotEvent.create("SHARED-POINT", "a-h-G", 300);
                    point.detail.add("contact").attr("callsign", "Hostile");
                    point.detail.add("marti").add("dest").attr("mission", "Op Shared");
                    ta.out.write(point.toXmlString().getBytes(StandardCharsets.UTF_8));
                    ta.out.flush();
                    assertNotNull(tb.next("a-h-G", "SHARED-POINT", 8000), "a subscriber on another node never got the mission's new point");
                }
            }
        }
    }
}
