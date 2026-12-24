package org.jtak;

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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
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

    private static String sha256(byte[] data) throws Exception {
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
}
