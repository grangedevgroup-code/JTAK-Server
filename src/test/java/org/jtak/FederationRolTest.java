package org.jtak;

import org.jtak.fed.FedConfig;
import org.jtak.fed.FigProto;
import org.jtak.fed.Rol;
import org.jtak.pki.Pem;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Missions, files and logs crossing a federation v2 link as ROL programs. */
class FederationRolTest {
    static Server e;
    static Server f;
    static int eHttp;
    static int fHttp;
    static final Map<String, Integer> TCP = new java.util.concurrent.ConcurrentHashMap<>();
    static final String ALICE = "Basic " + Base64.getEncoder().encodeToString("alice:alicepass1".getBytes(StandardCharsets.UTF_8));

    static Server server(String name, int http) throws Exception {
        Path dir = Files.createTempDirectory("jtak-rol-" + name);
        Config c = new Config();
        c.name = name;
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = FederationTest.freePort();
        c.udpPort = 0;
        c.tlsPort = 0;
        c.httpPort = http;
        c.httpsPort = 0;
        c.enrollPort = 0;
        c.multicastEnabled = false;
        c.save(dir.resolve("config.json"));
        Server s = new Server(dir, "test");
        TCP.put(name, c.tcpPort);
        s.directory.putUser("alice", "alicepass1", false, List.of("Blue"), List.of("Blue"));
        return s;
    }

    @BeforeAll
    static void start() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        eHttp = FederationTest.freePort();
        fHttp = FederationTest.freePort();
        e = server("Echo", eHttp);
        f = server("Foxtrot", fHttp);
        e.start();
        f.start();
        int v2 = FederationTest.freePort();
        String eCa = Pem.certificate(e.ca.cert());
        String fCa = Pem.certificate(f.ca.cert());
        e.federation.config.update(x -> {
            x.put("enabled", true);
            x.put("v1Port", 0);
            x.put("v2Port", v2);
            x.put("groups", List.of("Blue", "__ANON__"));
            FedConfig.list(x, "trustedCAs").add(fCa);
        });
        e.federation.apply();
        assertEquals(201, call(eHttp, "PUT", "/Marti/api/missions/Op%20Before?creatorUid=e-1&description=early", null).statusCode());
        assertEquals(201, call(eHttp, "POST", "/Marti/api/missions/logs/entries",
                "{\"missionNames\":[\"Op Before\"],\"content\":\"made before the link\",\"creatorUid\":\"e-1\"}").statusCode());
        assertEquals(201, call(fHttp, "PUT", "/Marti/api/missions/Op%20Fox?creatorUid=f-1", null).statusCode());
        f.federation.config.update(x -> {
            x.put("enabled", true);
            x.put("v1Port", 0);
            x.put("v2Port", 0);
            x.put("groups", List.of("Blue", "__ANON__"));
            FedConfig.list(x, "trustedCAs").add(eCa);
            FedConfig.list(x, "outgoing").add(Json.map("name", "Echo", "address", "127.0.0.1", "port", v2,
                    "protocolVersion", 2, "enabled", true, "reconnectInterval", 1));
        });
        f.federation.apply();
        FederationTest.await(() -> e.federation.connectedCount() == 1 && f.federation.connectedCount() == 1, 15_000);
    }

    @AfterAll
    static void stop() {
        f.close();
        e.close();
    }

    static HttpResponse<String> call(int port, String method, String path, String body) throws Exception {
        HttpRequest.Builder b =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .method(
                                method,
                                body == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofString(body))
                        .header("Authorization", ALICE);
        if (body != null) {
            b.header("Content-Type", "application/json");
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    static Map<String, Object> mission(Server s, String name) {
        return s.missions.get(name);
    }

    @Test
    void missionsMadeBeforeTheLinkArriveWhenItOpens() throws Exception {
        FederationTest.await(() -> mission(f, "Op Before") != null, 10_000);
        Map<String, Object> m = mission(f, "Op Before");
        assertEquals("early", m.get("description"));
        assertEquals(List.of("Blue"), Json.strings(m, "groups"));
        FederationTest.await(() -> Json.objects(mission(f, "Op Before"), "logs").stream()
                .anyMatch(l -> "made before the link".equals(l.get("content"))), 10_000);
        FederationTest.await(() -> mission(e, "Op Fox") != null, 10_000);
    }

    @Test
    void aMissionPasswordStillAppliesOnTheOtherServer() throws Exception {
        String path = "/Marti/api/missions/Op%20Locked";
        assertEquals(201, call(eHttp, "PUT", path + "?creatorUid=e-1&password=open-sesame", null).statusCode());
        FederationTest.await(() -> mission(f, "Op Locked") != null, 10_000);
        String hash = Json.str(mission(e, "Op Locked"), "passwordHash", "");
        assertFalse(hash.isEmpty());
        assertEquals(hash, Json.str(mission(f, "Op Locked"), "passwordHash", ""));
        assertEquals(401, call(fHttp, "GET", path, null).statusCode());
        assertEquals(200, call(fHttp, "GET", path + "?password=open-sesame", null).statusCode());
    }

    @Test
    void liveMissionFilesAndLogsCrossBothWays() throws Exception {
        assertEquals(201, call(eHttp, "PUT", "/Marti/api/missions/Op%20Live?creatorUid=e-1", null).statusCode());
        FederationTest.await(() -> mission(f, "Op Live") != null, 10_000);

        byte[] data = "federated mission file".getBytes(StandardCharsets.UTF_8);
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        HttpResponse<String> up = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + eHttp + "/Marti/sync/upload?name=note.txt"))
                .header("Authorization", ALICE).header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofByteArray(data)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, up.statusCode(), up.body());
        HttpResponse<String> add = call(eHttp, "PUT", "/Marti/api/missions/Op%20Live/contents?creatorUid=e-1",
                "{\"hashes\":[\"" + hash + "\"]}");
        assertEquals(200, add.statusCode(), add.body());
        FederationTest.await(() -> Json.objects(mission(f, "Op Live"), "contents").stream()
                .anyMatch(c -> hash.equals(c.get("hash"))), 10_000);
        Map<String, Object> rec = f.files.get(hash);
        assertNotNull(rec, "the file itself did not cross");
        assertEquals("note.txt", rec.get("name"));
        assertTrue(f.files.exists(hash));

        assertEquals(201, call(fHttp, "POST", "/Marti/api/missions/logs/entries",
                "{\"missionNames\":[\"Op Live\"],\"content\":\"reply from foxtrot\",\"creatorUid\":\"f-1\"}").statusCode());
        FederationTest.await(() -> Json.objects(mission(e, "Op Live"), "logs").stream()
                .anyMatch(l -> "reply from foxtrot".equals(l.get("content"))), 10_000);

        assertEquals(200, call(eHttp, "DELETE", "/Marti/api/missions/Op%20Live?creatorUid=e-1", null).statusCode());
        Thread.sleep(800);
        assertNotNull(mission(f, "Op Live"), "a federated delete went through although deletes are off");
    }

    private static void toFoxtrot(String op, String resource, Map<String, Object> params) {
        e.federation.rol().broadcast(new Rol.Program(op, resource, params, List.of("Blue")));
    }

    private static void fileToFoxtrot(String op, Map<String, Object> params, byte[] data) {
        e.federation.rol().broadcast(new Rol.Program(op, "resource", params, List.of("Blue"))
                .withPayload(List.of(new FigProto.Blob(1, data, "file"))));
    }

    /** Waits until Foxtrot has handled everything sent so far, since the link keeps the order. */
    private static void settle() throws Exception {
        String marker = "Marker " + java.util.UUID.randomUUID();
        toFoxtrot("create", "mission", Json.map("name", marker));
        FederationTest.await(() -> mission(f, marker) != null, 10_000);
    }

    private static void contentChange(String mission, String change, List<String> hashes, List<String> uids) {
        toFoxtrot("update", "mission", Json.map("missionName", mission, "changeType", change, "creatorUid", "e-1",
                "content", Json.map("hashes", hashes, "uids", uids)));
    }

    private static void allowDeletes(boolean allowed) throws Exception {
        f.federation.config.update(x -> x.put("allowFederatedDelete", allowed));
    }

    @Test
    void filesOfAnotherGroupStayHiddenFromAFederate() throws Exception {
        byte[] data = "red file".getBytes(StandardCharsets.UTF_8);
        String hash = sha256(data);
        f.files.put(data);
        f.files.record(Json.map("uid", "red-file", "hash", hash, "name", "red-plan.txt", "groups", List.of("Red")));
        contentChange("Op Files", "ADD_CONTENT", List.of(hash, "not-a-hash"), List.of());
        settle();
        assertEquals(List.of(), Json.objects(mission(f, "Op Files"), "contents"));
        fileToFoxtrot("create", Json.map("name", "blue.txt", "hash", hash, "uid", "red-file", "latitude", 47.0,
                "longitude", -122.9, "altitude", 10.0, "tool", "public", "submissionTime", "2026-12-24T10:00:00.000Z"), data);
        contentChange("Op Files", "ADD_CONTENT", List.of(hash), List.of());
        settle();
        assertEquals(1, Json.objects(mission(f, "Op Files"), "contents").size());
        assertEquals("red-plan.txt", f.files.get("red-file").get("name"));
        Map<String, Object> blue = f.files.get(hash, r -> Json.strings(r, "groups").contains("Blue"));
        assertEquals("blue.txt", blue.get("name"));
        assertEquals(47.0, Json.dbl(blue, "lat", 0));

        toFoxtrot("update", "resource", Json.map("hash", hash, "name", "renamed.txt", "keywords", List.of("k"), "expiration", 5L));
        fileToFoxtrot("create", Json.map("name", "bad.txt", "hash", "0".repeat(64)), data);
        toFoxtrot("create", "resource", Json.map("name", "empty.txt", "hash", hash));
        toFoxtrot("update", "resource", Json.map("hash", "0".repeat(64), "name", "none"));
        toFoxtrot("dance", "resource", Json.map("hash", hash));
        settle();
        blue = f.files.get(hash, r -> Json.strings(r, "groups").contains("Blue"));
        assertEquals("renamed.txt", blue.get("name"));
        assertEquals(-1L, Json.num(blue, "expiration", 0), "a federate shortened a file's life although deletes are off");
        assertEquals("red-plan.txt", f.files.get("red-file").get("name"));
        assertTrue(f.files.get("0".repeat(64)) == null);
    }

    @Test
    void aMissionKeptFromAFederateStaysClosedInEveryKindOfChange() throws Exception {
        for (String name : List.of("Op Shared", "Op Private")) {
            toFoxtrot("create", "mission", Json.map("name", name));
        }
        settle();
        String echo = f.federation.connections().getFirst().get("federateId").toString();
        f.federation.config.update(x -> FedConfig.list(x, "federates").add(Json.map("id", echo, "name", "Echo", "missions", Json.map("op private", false))));
        f.federation.apply();
        FederationTest.await(() -> e.federation.connectedCount() == 1 && f.federation.connectedCount() == 1, 15_000);
        Map<String, Object> entry = Json.map("missionNames", List.of("Op Shared", "Op Private"), "content", "both");
        toFoxtrot("update", "mission", Json.map("id", "LOG-BOTH", "logEntry", entry, "missionUpdateDetailsForLogEntryType", "ADD_UPDATE_LOG_ENTRY"));
        Map<String, Object> hidden = Json.map("missionNames", List.of("Op Private"), "content", "hidden");
        toFoxtrot("update", "mission", Json.map("id", "LOG-HIDDEN", "missionName", "Op Shared", "logEntry", hidden, "missionUpdateDetailsForLogEntryType", "ADD_UPDATE_LOG_ENTRY"));
        toFoxtrot("assign", "mission", Json.map("missionName", "Op Shared", "parentMissionName", "Op Private"));
        settle();
        try {
            assertEquals(List.of("both"), Json.objects(mission(f, "Op Shared"), "logs").stream().map(l -> l.get("content")).toList());
            assertEquals(List.of(), Json.objects(mission(f, "Op Private"), "logs"), "a federate wrote in a mission it is kept from");
            assertEquals("", Json.str(mission(f, "Op Shared"), "parent", ""));
        } finally {
            f.federation.config.update(x -> FedConfig.list(x, "federates").clear());
            f.federation.apply();
            FederationTest.await(() -> e.federation.connectedCount() == 1 && f.federation.connectedCount() == 1, 15_000);
        }
    }

    @Test
    void aFederateCannotUseAParentItMayNotSee() throws Exception {
        f.missions.put(Json.map("name", "Op Red Parent", "groups", List.of("Red"), "tool", "public"));
        toFoxtrot("create", "mission", Json.map("name", "Op Child"));
        toFoxtrot("assign", "mission", Json.map("missionName", "Op Child", "parentMissionName", "Op Red Parent"));
        settle();
        assertEquals("", Json.str(mission(f, "Op Child"), "parent", ""));
    }

    @Test
    void feedsOfAnotherGroupStayOutOfAFederatedMission() throws Exception {
        f.inputs.save(Json.map("kind", "feed", "uuid", "RED-FEED", "name", "Red trackers", "type", "Federation",
                "filterGroups", List.of("Red"), "enabled", true), null);
        toFoxtrot("create", "mission", Json.map("name", "Op Feeds"));
        Map<String, Object> red = Json.map("missionName", "Op Feeds", "missionFeedUid", "MF-R", "dataFeedUid", "RED-FEED", "feedName", "Taken");
        toFoxtrot("create", "data_feed", red);
        toFoxtrot("update", "data_feed", red);
        Map<String, Object> buses = Json.map("missionName", "Op Feeds", "missionFeedUid", "MF-1", "dataFeedUid", "BUS-FEED", "feedName", "Buses");
        toFoxtrot("create", "data_feed", buses);
        toFoxtrot("create", "data_feed", buses);
        toFoxtrot("create", "data_feed", Json.map("missionName", "Op Feeds"));
        toFoxtrot("create", "data_feed", Json.map("dataFeedUid", "ODD-FEED", "feedName", "<odd>"));
        toFoxtrot("delete", "data_feed", buses);
        settle();
        List<Map<String, Object>> feeds = Json.objects(mission(f, "Op Feeds"), "feeds");
        assertEquals(1, feeds.size(), feeds.toString());
        assertEquals("BUS-FEED", feeds.getFirst().get("dataFeedUid"));
        assertEquals("Red trackers", f.inputs.find("RED-FEED", true).get("name"));
        assertEquals(List.of("Red"), Json.strings(f.inputs.find("RED-FEED", true), "filterGroups"));
        assertEquals("ODD-FEED", f.inputs.find("ODD-FEED", true).get("name"));
        buses.put("filterCallsign", "BUS 7");
        toFoxtrot("update", "data_feed", buses);
        settle();
        assertEquals("BUS 7", Json.objects(mission(f, "Op Feeds"), "feeds").getFirst().get("filterCallsign"));
    }

    @Test
    void filesAndFeedsAreRemovedOnlyWhenDeletesAreOn() throws Exception {
        String mission = "Op Tidy";
        toFoxtrot("create", "mission", Json.map("name", mission));
        byte[] kept = "a file that is still stored".getBytes(StandardCharsets.UTF_8);
        byte[] lost = "a file whose record is gone".getBytes(StandardCharsets.UTF_8);
        fileToFoxtrot("create", Json.map("name", "kept.txt", "hash", sha256(kept), "uid", "TIDY-1"), kept);
        fileToFoxtrot("create", Json.map("name", "lost.txt", "hash", sha256(lost), "uid", "TIDY-2"), lost);
        contentChange(mission, "ADD_CONTENT", List.of(sha256(kept), sha256(lost)), List.of());
        Map<String, Object> feed = Json.map("missionName", mission, "missionFeedUid", "MF-T", "dataFeedUid", "TIDY-FEED", "feedName", "Tidy");
        toFoxtrot("create", "data_feed", feed);
        settle();
        assertEquals(List.of(2, 1), List.of(Json.objects(mission(f, mission), "contents").size(), Json.objects(mission(f, mission), "feeds").size()));

        contentChange(mission, "REMOVE_CONTENT", List.of(sha256(kept)), List.of());
        toFoxtrot("delete", "data_feed", feed);
        settle();
        assertEquals(List.of(2, 1), List.of(Json.objects(mission(f, mission), "contents").size(), Json.objects(mission(f, mission), "feeds").size()),
                "a partner removed something although deletes are off");
        allowDeletes(true);
        try {
            f.files.delete(Json.str(f.files.get(sha256(lost)), "uid", ""));
            contentChange(mission, "REMOVE_CONTENT", List.of(sha256(kept).toUpperCase(java.util.Locale.ROOT), sha256(lost)), List.of());
            toFoxtrot("delete", "data_feed", feed);
            toFoxtrot("delete", "data_feed", feed);
            settle();
        } finally {
            allowDeletes(false);
        }
        Map<String, Object> m = mission(f, mission);
        assertEquals(List.of(), Json.objects(m, "contents"));
        assertEquals(List.of(), Json.objects(m, "feeds"));
        List<Object> changes = Json.objects(m, "changes").stream().map(c -> c.get("type")).toList();
        assertEquals(2, Collections.frequency(changes, "REMOVE_CONTENT"), changes.toString());
        assertEquals(1, Collections.frequency(changes, "DELETE_DATA_FEED"), changes.toString());
    }

    @Test
    void contentLayersLogsAndParentsFollowTheOtherServer() throws Exception {
        toFoxtrot("create", "mission", Json.map("name", "Op Parent"));
        toFoxtrot("create", "mission", Json.map("name", "Op Full", "description", "first", "defaultRoleId", 3, "inviteOnly", false));
        toFoxtrot("create", "mission", Json.map("name", "Op Full", "description", "second"));
        toFoxtrot("create", "mission", Json.map("name", "Op Tool", "tool", "ExCheck"));
        contentChange("Op Full", "ADD_CONTENT", List.of(), List.of("UID-1", "", "UID-1"));
        contentChange("Op Full", "SHUFFLE", List.of(), List.of("UID-2"));
        Map<String, Object> layer = Json.map("uid", "L-1", "name", "Roads", "type", "WMS", "url", "https://maps.example/wms");
        for (String kind : List.of("ADD_MAPLAYER_TO_MISSION", "ADD_MAPLAYER_TO_MISSION", "PAINT_MAPLAYER")) {
            toFoxtrot("update", "mission", Json.map("missionName", "Op Full", "type", kind, "mapLayer", layer));
        }
        toFoxtrot("update", "mission", Json.map("missionName", "Op Full", "type", "UPDATE_MAPLAYER",
                "mapLayer", Json.map("uid", "L-1", "name", "Rivers", "type", "WMS")));
        toFoxtrot("update", "mission", Json.map("missionName", "Op Full", "type", "UPDATE_MAPLAYER",
                "mapLayer", Json.map("uid", "L-2", "name", "Bad", "type", "WMS", "url", "javascript:alert(1)")));
        Map<String, Object> entry = Json.map("missionNames", List.of("Op Full", "Op Nowhere"), "content", "seen", "keywords", List.of("a"));
        for (String text : List.of("seen", "seen", "corrected")) {
            entry.put("content", text);
            toFoxtrot("update", "mission", Json.map("id", "LOG-1", "logEntry", entry, "missionUpdateDetailsForLogEntryType", "ADD_UPDATE_LOG_ENTRY"));
        }
        toFoxtrot("update", "mission", Json.map("missionName", "Op Full"));
        toFoxtrot("dance", "mission", Json.map("missionName", "Op Full"));
        toFoxtrot("assign", "mission", Json.map("missionName", "Op Full", "parentMissionName", "Op Parent"));
        toFoxtrot("assign", "mission", Json.map("missionName", "Op Parent", "parentMissionName", "Op Full"));
        toFoxtrot("assign", "mission", Json.map("missionName", "Op Parent", "parentMissionName", "Op Nowhere"));
        toFoxtrot("assign", "mission", Json.map("missionName", "Op Full", "missionExpiration", 5L));
        settle();
        Map<String, Object> m = mission(f, "Op Full");
        assertEquals("first", m.get("description"));
        assertEquals("MISSION_READONLY_SUBSCRIBER", m.get("defaultRole"));
        assertTrue(mission(f, "Op Tool") == null);
        assertEquals(List.of("UID-1"), Json.objects(m, "items").stream().map(i -> i.get("uid")).toList());
        assertEquals(List.of("Rivers"), Json.objects(m, "mapLayers").stream().map(l -> l.get("name")).toList());
        assertEquals(List.of("corrected"), Json.objects(m, "logs").stream().map(l -> l.get("content")).toList());
        assertEquals("Op Parent", m.get("parent"));
        assertEquals("", Json.str(mission(f, "Op Parent"), "parent", ""));
        assertEquals(-1L, Json.num(m, "expiration", 0), "a federate shortened a mission although deletes are off");
        removeEverything("Op Full", layer);
        m = mission(f, "Op Full");
        assertEquals(1, Json.objects(m, "items").size(), "a federate removed content although deletes are off");
        assertEquals(1, Json.objects(m, "mapLayers").size());
        assertEquals(1, Json.objects(m, "logs").size());

        allowDeletes(true);
        try {
            removeEverything("Op Full", layer);
            removeEverything("Op Full", layer);
            m = mission(f, "Op Full");
            assertEquals(List.of(), Json.objects(m, "items"));
            assertEquals(List.of(), Json.objects(m, "mapLayers"));
            assertEquals(List.of(), Json.objects(m, "logs"));
            assertEquals("", Json.str(m, "parent", ""));
            toFoxtrot("assign", "mission", Json.map("missionName", "Op Full", "missionExpiration", 4_000_000_000L));
            settle();
            assertEquals(4_000_000_000L, Json.num(mission(f, "Op Full"), "expiration", 0));
            toFoxtrot("delete", "mission", Json.map("name", "Op Full"));
            toFoxtrot("delete", "mission", Json.map("name", ""));
            settle();
            assertTrue(mission(f, "Op Full") == null);
        } finally {
            allowDeletes(false);
        }
    }

    private static void removeEverything(String mission, Map<String, Object> layer) throws Exception {
        contentChange(mission, "REMOVE_CONTENT", List.of("0".repeat(64)), List.of("UID-1"));
        toFoxtrot("update", "mission", Json.map("missionName", mission, "type", "REMOVE_MAPLAYER_FROM_MISSION", "mapLayer", layer));
        toFoxtrot("update", "mission", Json.map("id", "LOG-1", "logEntry", Json.map("missionNames", List.of(mission)),
                "missionUpdateDetailsForLogEntryType", "DELETE_LOG_ENTRY"));
        toFoxtrot("assign", "mission", Json.map("missionName", mission, "parentMissionName", ""));
        settle();
    }

    private static HttpResponse<String> uploadPackage(byte[] data, String hash, String auth) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + eHttp + "/Marti/sync/missionupload?hash=" + hash + "&filename=pkg.zip"))
                .header("Content-Type", "application/zip").POST(HttpRequest.BodyPublishers.ofByteArray(data));
        if (auth != null) {
            b.header("Authorization", auth);
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static org.jtak.cot.CotEvent share(String hash, String sender, String receiver) {
        org.jtak.cot.CotEvent share = org.jtak.cot.CotEvent.create("share-" + sender, "b-f-t-r", 300);
        share.detail.add("fileshare").attr("filename", "pkg.zip").attr("name", "pkg.zip").attr("sha256", hash)
                .attr("senderUrl", "http://127.0.0.1:" + eHttp + "/Marti/sync/content?hash=" + hash)
                .attr("sizeInBytes", "5000").attr("senderCallsign", sender).attr("senderUid", sender);
        share.detail.add("marti").add("dest").attr("callsign", receiver);
        return share;
    }

    private static org.jtak.cot.CotEvent nextShare(FederationTest.Tak device) throws InterruptedException {
        long end = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < end) {
            org.jtak.cot.CotEvent ev = device.events.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (ev != null && ev.type.equals("b-f-t-r")) {
                return ev;
            }
        }
        return null;
    }

    private static byte[] packageData(int seed) {
        byte[] data = new byte[5000];
        java.util.Arrays.fill(data, (byte) seed);
        return data;
    }

    static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    @Test
    void aDataPackageSentToAFederatedCallsignArrivesWithALocalLink() throws Exception {
        byte[] data = packageData(7);
        String hash = sha256(data);
        HttpResponse<String> up = uploadPackage(data, hash, null);
        assertEquals(200, up.statusCode(), up.body());
        try (FederationTest.Tak te = new FederationTest.Tak(TCP.get("Echo"));
                FederationTest.Tak tf = new FederationTest.Tak(TCP.get("Foxtrot"))) {
            te.sa("PKG-SENDER", "PkgSender");
            tf.sa("PKG-RECEIVER", "PkgReceiver");
            FederationTest.await(() -> e.broker.byCallsign("PkgReceiver") != null, 5000);
            te.out.write(share(hash, "PkgSender", "PkgReceiver").toXmlString().getBytes(StandardCharsets.UTF_8));
            te.out.flush();
            org.jtak.cot.CotEvent got = nextShare(tf);
            assertNotNull(got, "the receiver never got the data package");
            String url = got.detail.child("fileshare").attr("senderUrl");
            assertTrue(url.startsWith("http://127.0.0.1:" + fHttp + "/"), url);
            assertTrue(f.files.exists(hash));
        }
    }

    @Test
    void aDeviceCannotSendAFederateAPackageItMayNotSee() throws Exception {
        byte[] data = packageData(8);
        String hash = sha256(data);
        assertEquals(200, uploadPackage(data, hash, ALICE).statusCode());
        try (FederationTest.Tak te = new FederationTest.Tak(TCP.get("Echo"));
                FederationTest.Tak tf = new FederationTest.Tak(TCP.get("Foxtrot"))) {
            te.sa("LEAK-SENDER", "LeakSender");
            tf.sa("LEAK-RECEIVER", "LeakReceiver");
            FederationTest.await(() -> e.broker.byCallsign("LeakReceiver") != null, 5000);
            te.out.write(share(hash, "LeakSender", "LeakReceiver").toXmlString().getBytes(StandardCharsets.UTF_8));
            te.out.flush();
            assertNotNull(nextShare(tf), "the share itself still arrives");
            assertFalse(f.files.exists(hash), "the federate got a file its sender may not see");
        }
    }

    private static void hasArrived(String mission, String part, String field, String value) throws Exception {
        FederationTest.await(() -> mission(f, mission) != null
                && Json.objects(mission(f, mission), part).stream().anyMatch(o -> value.equals(o.get(field))), 10_000);
    }

    private static void hasEverything(String mission, String parent, String hash) throws Exception {
        hasArrived(mission, "mapLayers", "name", "Roads");
        hasArrived(mission, "feeds", "dataFeedUid", "TRAMS");
        hasArrived(mission, "contents", "hash", hash);
        FederationTest.await(() -> parent.equals(mission(f, mission).get("parent")), 10_000);
    }

    @Test
    void layersFeedsParentsAndExpiryReachTheOtherServer() throws Exception {
        String branch = "/Marti/api/missions/Op%20Branch";
        byte[] data = "branch plan".getBytes(StandardCharsets.UTF_8);
        String hash = sha256(data);
        e.files.put(data);
        e.files.record(Json.map("uid", "branch-file", "hash", hash, "name", "plan.txt", "groups", List.of("Blue")));
        e.inputs.save(Json.map("kind", "feed", "uuid", "TRAMS", "name", "City trams", "type", "Streaming", "authType", "X_509", "tags", List.of("city"),
                "filterGroups", List.of("Blue"), "enabled", true), null);
        for (String name : List.of("Op%20Trunk", "Op%20Branch")) {
            assertEquals(201, call(eHttp, "PUT", "/Marti/api/missions/" + name + "?creatorUid=e-1", null).statusCode());
        }
        assertEquals(200, call(eHttp, "PUT", branch + "/parent/Op%20Trunk", null).statusCode());
        assertEquals(200, call(eHttp, "POST", branch + "/feed?dataFeedUid=TRAMS&filterCallsign=T1", null).statusCode());
        assertEquals(200, call(eHttp, "PUT", branch + "/contents?creatorUid=e-1", "{\"hashes\":[\"" + hash + "\"]}").statusCode());
        HttpResponse<String> layer = call(eHttp, "POST", branch + "/maplayers?creatorUid=e-1", "{\"name\":\"Roads\",\"type\":\"WMS\",\"url\":\"https://maps.example/wms\"}");
        assertEquals(2, layer.statusCode() / 100, layer.body());
        hasEverything("Op Branch", "Op Trunk", hash);
        allowDeletes(true);
        try {
            assertEquals(200, call(eHttp, "PUT", branch + "/expiration?expiration=4000000000", null).statusCode());
            FederationTest.await(() -> Json.num(mission(f, "Op Branch"), "expiration", 0) == 4_000_000_000L, 10_000);
        } finally {
            allowDeletes(false);
        }
        assertEquals("City trams", f.inputs.find("TRAMS", true).get("name"));

        for (String name : List.of("Op Branch", "Op Trunk")) {
            f.missions.delete(name);
        }
        for (boolean isOn : new boolean[] {false, true}) {
            f.federation.config.update(x -> Json.objects(x, "outgoing").getFirst().put("enabled", isOn));
            f.federation.apply();
            FederationTest.await(() -> f.federation.connectedCount() == (isOn ? 1 : 0), 15_000);
        }
        hasEverything("Op Branch", "Op Trunk", hash);
    }

    @Test
    void packagesReachDevicesNamedByIdAndUnknownFilesStayPlainEvents() throws Exception {
        byte[] data = packageData(11);
        String hash = sha256(data);
        assertEquals(200, uploadPackage(data, hash, null).statusCode());
        try (FederationTest.Tak te = new FederationTest.Tak(TCP.get("Echo"));
                FederationTest.Tak tf = new FederationTest.Tak(TCP.get("Foxtrot"))) {
            te.sa("ID-SENDER", "IdSender");
            tf.sa("ID-RECEIVER", "IdReceiver");
            FederationTest.await(() -> e.broker.byCallsign("IdReceiver") != null, 5000);
            for (String sent : List.of(hash, "1".repeat(64))) {
                org.jtak.cot.CotEvent share = share(sent, "IdSender", "IdReceiver");
                share.detail.child("marti").child("dest").attr("callsign", "").attr("uid", "ID-RECEIVER");
                share.detail.child("fileshare").attr("sizeInBytes", "unknown");
                te.out.write(share.toXmlString().getBytes(StandardCharsets.UTF_8));
                te.out.flush();
                org.jtak.cot.CotEvent got = nextShare(tf);
                assertNotNull(got, "the receiver never got the share of " + sent);
                String size = got.detail.child("fileshare").attr("sizeInBytes");
                assertEquals(sent.equals(hash) ? "5000" : "unknown", size);
            }
            assertTrue(f.files.exists(hash));
        }
    }

    @Test
    void aFederatedMissionKeepsItsInvitationRuleAndFilesStillToCome() throws Exception {
        toFoxtrot("create", "mission", Json.map("name", "Closed Op", "inviteOnly", true));
        String missing = "2".repeat(64);
        contentChange("Closed Op", "ADD_CONTENT", List.of(missing, "not a hash"), List.of(""));
        settle();
        assertEquals(true, mission(f, "Closed Op").get("inviteOnly"));
        assertEquals(List.of(missing), Json.objects(mission(f, "Closed Op"), "contents").stream().map(c -> c.get("hash")).toList());
    }

    private static Rol.Program packageProgram(String op, String hash, String to, byte[] data) {
        Rol.Program p = new Rol.Program(op, "package", Json.map("sha256", hash, "filename", "../pkg?.zip", "senderCallsign", "Echo One", "senderUid", to), List.of("Blue"));
        return data == null ? p : p.withPayload(List.of(new FigProto.Blob(0, data, "pkg.zip")));
    }

    @Test
    void onlyWholeDataPackagesAreTakenFromAFederate() throws Exception {
        byte[] data = packageData(9);
        String hash = sha256(data);
        List<org.jtak.cot.CotEvent> shares = new java.util.concurrent.CopyOnWriteArrayList<>();
        f.broker.addListener(m -> {
            if (m.event.type.equals("b-f-t-r") && m.event.detail.child("fileshare").attr("senderCallsign").equals("Echo One")) {
                shares.add(m.event);
            }
        });
        String to = "{\"uids\":[\"DEVICE-1\"],\"callsigns\":[\"Medic\"]}";
        Rol rol = e.federation.rol();
        rol.broadcast(packageProgram("dance", hash, to, data));
        rol.broadcast(packageProgram("announce", "not-a-hash", to, data));
        rol.broadcast(packageProgram("announce", hash, to, null));
        rol.broadcast(packageProgram("announce", "0".repeat(64), to, data));
        settle();
        assertEquals(0, shares.size());
        assertFalse(f.files.exists(hash));
        rol.broadcast(packageProgram("announce", hash, to, data));
        rol.broadcast(packageProgram("announce", hash, "not json", null));
        FederationTest.await(() -> shares.size() == 2, 10_000);
        assertTrue(f.files.exists(hash));
        assertEquals(List.of("DEVICE-1", "Medic"), shares.getFirst().destinations().stream().map(d -> d.uid + d.callsign).toList());
        assertEquals(List.of(), shares.getLast().destinations());
        String name = shares.getFirst().detail.child("fileshare").attr("filename");
        assertEquals(".._pkg_.zip", name);
    }
}
