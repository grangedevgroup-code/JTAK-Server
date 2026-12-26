package org.jtak;

import org.jtak.pki.Pem;
import org.jtak.cot.CotEvent;
import org.jtak.cot.StreamReader;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.jtak.proto.TakProto;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.zip.ZipInputStream;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(120)
class ServerTest {
    static Path dir;
    static Server server;
    static int tcp;
    static int udp;
    static int tls;
    static int http;
    static int https;
    static int enroll;

    static int freePort() throws IOException {
        return TestPorts.free();
    }

    @BeforeAll
    static void start() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        dir = Files.createTempDirectory("jtak-test");
        tcp = freePort();
        udp = TestPorts.free();
        tls = freePort();
        http = freePort();
        https = freePort();
        enroll = freePort();
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = tcp;
        c.udpPort = udp;
        c.tlsPort = tls;
        c.httpPort = http;
        c.httpsPort = https;
        c.enrollPort = enroll;
        c.historyDays = 1;
        c.save(dir.resolve("config.json"));
        server = new Server(dir, "test");
        server.directory.putUser("alice", "alicepass1", false, List.of("Blue"), List.of("Blue"));
        server.directory.putUser("bob", "bobpass12", false, List.of("Blue"), List.of("Blue"));
        server.directory.putUser("carol", "carolpass", false, List.of("Red"), List.of("Red"));
        server.directory.putUser("root", "rootpass1", true, List.of("Blue"), List.of("Blue"));
        server.start();
    }

    @AfterAll
    static void stop() {
        server.close();
    }

    static SSLContext clientContext(String user) throws Exception {
        CertAuthority.Issued is = server.ca.issueClient(user, Duration.ofDays(1));
        return Tls.context(is.key(), new X509Certificate[] {is.cert()}, List.of(server.ca.cert()));
    }

    /** A test TAK client reading events on a background thread. */
    static final class TakClient implements AutoCloseable {
        final Socket socket;
        final OutputStream out;
        final StreamReader reader;
        final BlockingQueue<CotEvent> events = new ArrayBlockingQueue<>(1000);
        /** Runs until the connection ends. */
        final Thread reading;

        TakClient(Socket s) throws IOException {
            socket = s;
            out = s.getOutputStream();
            reader = new StreamReader(s.getInputStream(), 1 << 20);
            reading = Thread.ofVirtual().start(() -> {
                try {
                    StreamReader.Frame f;
                    while ((f = reader.next()) != null) {
                        CotEvent e = f.protobuf() ? TakProto.decode(f.data()).event() : CotEvent.parse(f.data());
                        if (e != null) {
                            events.add(e);
                        }
                    }
                } catch (IOException e) {
                    events.add(CotEvent.create("closed", "closed", 1));
                }
            });
        }

        static TakClient tls(String user) throws Exception {
            SSLSocket s = (SSLSocket) clientContext(user).getSocketFactory().createSocket("127.0.0.1", tls);
            s.startHandshake();
            return new TakClient(s);
        }

        static TakClient tcp() throws Exception {
            return new TakClient(new Socket("127.0.0.1", tcp));
        }

        void send(String xml) throws IOException {
            out.write(xml.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        CotEvent next(String type, long ms) throws InterruptedException {
            return next(e -> e.type.equals(type), ms);
        }

        /** Skips events from other senders, such as the positions the server replays to a new client. */
        CotEvent next(String type, String uid, long ms) throws InterruptedException {
            return next(e -> e.type.equals(type) && e.uid.equals(uid), ms);
        }

        CotEvent next(Predicate<CotEvent> wanted, long ms) throws InterruptedException {
            long end = System.currentTimeMillis() + ms;
            while (true) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) {
                    return null;
                }
                CotEvent e = events.poll(left, TimeUnit.MILLISECONDS);
                if (e == null) {
                    return null;
                }
                if (wanted.test(e)) {
                    return e;
                }
            }
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    static String sa(String uid, String callsign) {
        CotEvent e = CotEvent.create(uid, "a-f-G-U-C", 300);
        e.lat = 47;
        e.lon = -122;
        e.detail.add("contact").attr("callsign", callsign).attr("endpoint", "*:-1:stcp");
        e.detail.add("takv").attr("platform", "ATAK-CIV").attr("version", "5.4");
        e.detail.add("__group").attr("name", "Cyan").attr("role", "Team Member");
        return e.toXmlString();
    }

    @Test
    void tlsClientsShareByGroup() throws Exception {
        try (TakClient a = TakClient.tls("alice"); TakClient b = TakClient.tls("bob");
             TakClient c = TakClient.tls("carol")) {
            assertNotNull(a.next("t-x-takp-v", 5000));
            assertNotNull(b.next("t-x-takp-v", 5000));
            a.send(sa("ALICE-UID", "ALICE"));
            CotEvent got = b.next("a-f-G-U-C", "ALICE-UID", 5000);
            assertNotNull(got);
            assertEquals("ALICE", got.callsign());
            assertNull(c.next("a-f-G-U-C", "ALICE-UID", 1000));

            CotEvent direct = CotEvent.create("chat-1", "b-t-f", 60);
            direct.detail.add("marti").add("dest").attr("callsign", "ALICE");
            b.send(sa("BOB-UID", "BOB"));
            assertNotNull(a.next("a-f-G-U-C", "BOB-UID", 5000));
            b.send(direct.toXmlString());
            CotEvent chat = a.next("b-t-f", 5000);
            assertNotNull(chat);
            assertNull(chat.detail.child("marti"), "the delivered chat still lists its destinations");

            b.send(CotEvent.create("ping", "t-x-c-t", 10).toXmlString());
            assertNotNull(b.next("t-x-c-t-r", 5000));
        }
    }

    @Test
    void clientEndpointsVideosAndIconsetsUseTheOfficialShapes() throws Exception {
        try (TakClient a = TakClient.tls("alice")) {
            assertNotNull(a.next("t-x-takp-v", 5000));
            a.send(sa("ENDPOINT-UID", "ENDPOINT"));
            Map<String, Object> entry = null;
            for (int tries = 0; tries < 50 && entry == null; tries++) {
                String body = call("GET", "/Marti/api/clientEndPoints", alice(), null).body();
                Map<String, Object> list = Json.parseObject(body);
                for (Map<String, Object> e : Json.objects(list, "data")) {
                    if ("ENDPOINT-UID".equals(e.get("uid")) && e.containsKey("team")) {
                        entry = e;
                    }
                }
                Thread.sleep(100);
            }
            assertNotNull(entry, "the connected client never listed its team");
            assertEquals("Cyan", entry.get("team"));
            assertEquals("Team Member", entry.get("role"));
        }
        Map<String, Object> videos = Json.parseObject(call("GET", "/Marti/api/video", alice(), null).body());
        assertTrue(videos.get("videoConnections") instanceof List, "video connections are not at the top level");
        assertFalse(videos.containsKey("data"), "video connections are wrapped");
        Map<String, Object> icons = Json.parseObject(call("GET", "/Marti/api/iconset/all/uid", alice(), null).body());
        assertTrue(icons.get("data") instanceof List, "iconset uids are not wrapped like the official server");
    }

    @Test
    void missionCotShowsOnlyPositionsTheCallerMaySeeAndKeepsDepartedOnes() throws Exception {
        String alice = basic("alice", "alicepass1");
        try (TakClient a = TakClient.tls("alice"); TakClient c = TakClient.tls("carol")) {
            assertNotNull(a.next("t-x-takp-v", 5000));
            assertNotNull(c.next("t-x-takp-v", 5000));
            a.send(sa("MCOT-ALICE", "MCOT-ALICE"));
            c.send(sa("MCOT-CAROL", "HIDDEN-CAROL"));
            Thread.sleep(500);
        }
        Thread.sleep(500);
        String base = "/Marti/api/missions/Op%20Cot";
        assertEquals(201, call("PUT", base + "?creatorUid=mcot-a&group=Blue", alice, null).statusCode());
        try {
            assertEquals(200, call("PUT", base + "/contents?creatorUid=mcot-a", alice,
                    "{\"uids\":[\"MCOT-ALICE\",\"MCOT-CAROL\"]}").statusCode());
            String cot = call("GET", base + "/cot", alice, null).body();
            assertTrue(cot.contains("MCOT-ALICE"), "a departed contact's last position is missing: " + cot);
            assertFalse(cot.contains("MCOT-CAROL"), "the mission showed a position from a group the caller is not in");
            String mission = call("GET", base, alice, null).body();
            assertFalse(mission.contains("HIDDEN-CAROL"), "the mission item described a hidden contact: " + mission);
        } finally {
            call("DELETE", base + "?creatorUid=mcot-a", alice, null);
        }
    }

    @Test
    void latestPositionIsReplayedToNewClients() throws Exception {
        try (TakClient a = TakClient.tls("alice")) {
            a.send(sa("REPLAY-UID", "REPLAY"));
            Thread.sleep(300);
            try (TakClient b = TakClient.tls("bob")) {
                CotEvent e = b.next("a-f-G-U-C", "REPLAY-UID", 5000);
                assertNotNull(e);
            }
        }
    }

    @Test
    void negotiatesTakProtocolVersion() throws Exception {
        try (TakClient a = TakClient.tls("alice"); TakClient b = TakClient.tls("bob")) {
            assertNotNull(a.next("t-x-takp-v", 5000));
            CotEvent q = CotEvent.create("proto-q", "t-x-takp-q", 60);
            q.detail.add("TakControl").add("TakRequest").attr("version", "1");
            a.send(q.toXmlString());
            CotEvent resp = a.next("t-x-takp-r", 5000);
            assertNotNull(resp);
            assertEquals("true", resp.detail.child("TakControl").child("TakResponse").attr("status"));
            a.reader.useProtobuf();
            a.out.write(TakProto.streamFrame(TakProto.encodeEvent(CotEvent.parse(sa("PB-UID", "PROTO")))));
            a.out.flush();
            CotEvent got = b.next("a-f-G-U-C", "PB-UID", 5000);
            assertNotNull(got);
            assertEquals("PROTO", got.callsign());
            b.send(sa("XML-UID", "XMLER"));
            CotEvent back = a.next("a-f-G-U-C", "XML-UID", 5000);
            assertNotNull(back);
            assertEquals("XMLER", back.callsign());
        }
    }

    @Test
    void anonymousTcpAndUdp() throws Exception {
        try (TakClient a = TakClient.tcp(); TakClient b = TakClient.tcp()) {
            a.send(sa("TCP-UID", "TCPA"));
            assertNotNull(b.next("a-f-G-U-C", "TCP-UID", 5000));
            byte[] dg = sa("UDP-UID", "UDPA").getBytes(StandardCharsets.UTF_8);
            try (DatagramSocket ds = new DatagramSocket()) {
                ds.send(new DatagramPacket(dg, dg.length, InetAddress.getLoopbackAddress(), udp));
            }
            CotEvent e = a.next("a-f-G-U-C", "UDP-UID", 5000);
            assertNotNull(e);
            assertEquals("UDPA", e.callsign());
        }
    }

    static HttpClient httpClient(SSLContext ctx) {
        return HttpClient.newBuilder().sslContext(ctx).connectTimeout(Duration.ofSeconds(5)).build();
    }

    static SSLContext trustOnly() throws Exception {
        KeyStore ts = KeyStore.getInstance("PKCS12");
        ts.load(null, null);
        ts.setCertificateEntry("ca", server.ca.cert());
        javax.net.ssl.TrustManagerFactory tmf = javax.net.ssl.TrustManagerFactory.getInstance("PKIX");
        tmf.init(ts);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    static String basic(String u, String p) {
        return "Basic " + Base64.getEncoder().encodeToString((u + ":" + p).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void enrollmentIssuesAWorkingCertificate() throws Exception {
        HttpClient hc = httpClient(trustOnly());
        String base = "https://127.0.0.1:" + enroll;
        HttpResponse<String> noAuth = hc.send(HttpRequest.newBuilder(URI.create(base + "/Marti/api/tls/config"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(401, noAuth.statusCode());
        HttpResponse<String> cfg = hc.send(HttpRequest.newBuilder(URI.create(base + "/Marti/api/tls/config"))
                .header("Authorization", basic("alice", "alicepass1")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, cfg.statusCode());
        assertTrue(cfg.body().contains("nameEntry"));

        Path ks = dir.resolve("enroll.p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        PkiTest.run(keytool, "-genkeypair", "-alias", "c", "-keyalg", "RSA", "-keysize", "2048", "-dname",
                "CN=alice", "-keystore", ks.toString(), "-storepass", "changeit", "-storetype", "PKCS12");
        Path csr = dir.resolve("enroll.csr");
        PkiTest.run(keytool, "-certreq", "-alias", "c", "-keystore", ks.toString(), "-storepass", "changeit",
                "-file", csr.toString());
        String body = Files.readString(csr).replaceAll("-----[^-]+-----", "").replaceAll("\\s", "");
        HttpResponse<String> signed = hc.send(HttpRequest.newBuilder(
                        URI.create(base + "/Marti/api/tls/signClient/v2?clientUid=ANDROID-x&version=5.4"))
                .header("Authorization", basic("alice", "alicepass1"))
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, signed.statusCode(), signed.body());
        Map<String, Object> m = Json.parseObject(signed.body());
        X509Certificate cert = CertAuthority.parse(Base64.getDecoder().decode(Json.str(m, "signedCert", "")));
        assertEquals("alice", CertAuthority.commonName(cert));

        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(Files.newInputStream(ks), "changeit".toCharArray());
        java.security.PrivateKey key = (java.security.PrivateKey) store.getKey("c", "changeit".toCharArray());
        SSLContext ctx = Tls.context(key, new X509Certificate[] {cert}, List.of(server.ca.cert()));
        try (SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket("127.0.0.1", tls)) {
            s.startHandshake();
            TakClient c = new TakClient(s);
            assertNotNull(c.next("t-x-takp-v", 5000));
        }

        HttpResponse<byte[]> prof = hc.send(HttpRequest.newBuilder(
                        URI.create(base + "/Marti/api/tls/profile/enrollment?clientUid=x"))
                .header("Authorization", basic("alice", "alicepass1")).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, prof.statusCode());
        assertTrue(zipNames(prof.body()).contains("MANIFEST/manifest.xml"));

        HttpResponse<String> wrong = hc.send(HttpRequest.newBuilder(URI.create(base + "/Marti/api/tls/config"))
                .header("Authorization", basic("alice", "nope")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(401, wrong.statusCode());
    }

    static List<String> zipNames(byte[] zip) throws IOException {
        List<String> names = new java.util.ArrayList<>();
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(zip))) {
            java.util.zip.ZipEntry e;
            while ((e = z.getNextEntry()) != null) {
                names.add(e.getName());
            }
        }
        return names;
    }

    @Test
    void dataPackageUploadAndDownload() throws Exception {
        HttpClient alice = httpClient(clientContext("alice"));
        HttpClient carol = httpClient(clientContext("carol"));
        String base = "https://127.0.0.1:" + https;
        byte[] content = "PK fake package bytes \r\n--boundary-ish\r\n".repeat(5000).getBytes(StandardCharsets.UTF_8);
        String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(content));
        String boundary = "XyZ123";
        ByteArrayOutputStream mp = new ByteArrayOutputStream();
        mp.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"assetfile\"; "
                + "filename=\"pkg.zip\"\r\nContent-Type: application/zip\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        mp.writeBytes(content);
        mp.writeBytes(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        HttpResponse<String> up = alice.send(HttpRequest.newBuilder(URI.create(base
                        + "/Marti/sync/missionupload?hash=" + hash + "&filename=pkg&creatorUid=ANDROID-a"))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(mp.toByteArray())).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, up.statusCode(), up.body());
        assertTrue(up.body().endsWith("/Marti/sync/content?hash=" + hash), up.body());

        HttpResponse<String> query = alice.send(HttpRequest.newBuilder(URI.create(base
                + "/Marti/sync/missionquery?hash=" + hash)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, query.statusCode());
        HttpResponse<byte[]> down = alice.send(HttpRequest.newBuilder(URI.create(base
                + "/Marti/sync/content?hash=" + hash)).build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, down.statusCode());
        assertTrue(java.util.Arrays.equals(content, down.body()));
        HttpResponse<byte[]> other = carol.send(HttpRequest.newBuilder(URI.create(base
                + "/Marti/sync/content?hash=" + hash)).build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(404, other.statusCode());

        HttpResponse<String> search = alice.send(HttpRequest.newBuilder(URI.create(base
                + "/Marti/sync/search?keywords=missionpackage")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(1L, Json.num(Json.parseObject(search.body()), "resultCount", 0));

        HttpResponse<String> del = carol.send(HttpRequest.newBuilder(URI.create(base
                + "/Marti/api/files/" + hash)).DELETE().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(404, del.statusCode());
        HttpResponse<String> del2 = alice.send(HttpRequest.newBuilder(URI.create(base
                + "/Marti/api/files/" + hash)).DELETE().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, del2.statusCode());
    }

    @Test
    void apiDescriptionIsServedToSignedInUsersOnly() throws Exception {
        assertEquals(401, call("GET", "/api/openapi.json", null, null).statusCode());
        HttpResponse<String> doc = call("GET", "/api/openapi.json", basic("root", "rootpass1"), null);
        assertEquals(200, doc.statusCode());
        assertTrue(doc.body().contains("\"/Marti/api/version\"") && doc.body().contains("\"openapi\":\"3.1.0\""),
                doc.body().substring(0, Math.min(200, doc.body().length())));
        assertEquals(doc.body(), call("GET", "/v3/api-docs", basic("root", "rootpass1"), null).body());
    }

    @Test
    void versionIsPublicAndUserListNeedsAdmin() throws Exception {
        HttpClient plain = HttpClient.newHttpClient();
        HttpResponse<String> v = plain.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http
                + "/Marti/api/version")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals("JTAK Server test", v.body());
        HttpResponse<String> admin = plain.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http
                + "/api/users")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(401, admin.statusCode());
        HttpResponse<String> notAdmin = plain.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http
                + "/api/users")).header("Authorization", basic("alice", "alicepass1")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(403, notAdmin.statusCode());
        HttpResponse<String> users = plain.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http
                + "/api/users")).header("Authorization", basic("root", "rootpass1")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, users.statusCode());
        assertTrue(users.body().contains("\"alice\""));
        assertTrue(!users.body().contains("$2b$"));

        HttpResponse<String> groups = httpClient(clientContext("alice")).send(HttpRequest.newBuilder(
                URI.create("https://127.0.0.1:" + https + "/Marti/api/groups/all")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, groups.statusCode());
        assertTrue(groups.body().contains("\"Blue\""));

        HttpResponse<byte[]> pkg = plain.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http
                + "/api/packages/cert?user=alice")).header("Authorization", basic("root", "rootpass1")).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, pkg.statusCode());
        List<String> names = zipNames(pkg.body());
        assertTrue(names.contains("MANIFEST/manifest.xml"));
        assertTrue(names.stream().anyMatch(n -> n.endsWith(".pref")));
        assertEquals(4, names.stream().filter(n -> n.endsWith(".p12")).count(), "each of two certificates, for the connection and for the whole app");
    }

    @Test
    void malformedHttpIsRefused() throws Exception {
        try (Socket s = new Socket("127.0.0.1", http)) {
            s.getOutputStream().write("GARBAGE\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            String resp = new String(s.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            assertTrue(resp.startsWith("HTTP/1.1 400"), resp);
        }
        try (Socket s = new Socket("127.0.0.1", http)) {
            String big = "GET / HTTP/1.1\r\n" + ("X-A: " + "a".repeat(1000) + "\r\n").repeat(200) + "\r\n";
            s.getOutputStream().write(big.getBytes(StandardCharsets.US_ASCII));
            String resp = new String(s.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            assertTrue(resp.startsWith("HTTP/1.1 431"), resp);
        }
    }

    @Test
    void deletedMarkerLeavesTheMap() throws Exception {
        String root = basic("root", "rootpass1");
        String now = java.time.Instant.now().toString();
        String later = java.time.Instant.now().plusSeconds(600).toString();
        try (TakClient a = TakClient.tcp()) {
            a.send("<event version=\"2.0\" uid=\"del-marker-1\" type=\"a-h-G\" how=\"h-g-i-g-o\" time=\"" + now + "\" start=\"" + now
                    + "\" stale=\"" + later + "\"><point lat=\"10\" lon=\"20\" hae=\"0\" ce=\"1\" le=\"1\"/><detail><contact callsign=\"DelMe\"/></detail></event>");
            assertTrue(waitFor(() -> call("GET", "/api/map", root, null).body(), "del-marker-1", 5000).contains("del-marker-1"));
            a.send("<event version=\"2.0\" uid=\"del-cmd-1\" type=\"t-x-d-d\" how=\"h-g-i-g-o\" time=\"" + now + "\" start=\"" + now
                    + "\" stale=\"" + later + "\"><point lat=\"0\" lon=\"0\" hae=\"0\" ce=\"9999999\" le=\"9999999\"/><detail><link uid=\"del-marker-1\" relation=\"none\" type=\"none\"/><__forcedelete/></detail></event>");
            assertFalse(waitFor(() -> call("GET", "/api/map", root, null).body().contains("del-marker-1") ? "" : "gone", "gone", 5000).isEmpty());
        }
    }

    static HttpResponse<String> call(String method, String path, String auth, String body) throws Exception {
        HttpRequest.Builder b =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http + path))
                        .method(
                                method,
                                body == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofString(body));
        if (auth != null) {
            b.header("Authorization", auth);
        }
        if (body != null) {
            b.header("Content-Type", "application/json");
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void prometheusMetricsNeedAnAdminOrTheToken() throws Exception {
        assertEquals(401, call("GET", "/metrics", null, null).statusCode());
        assertEquals(403, call("GET", "/metrics", alice(), null).statusCode());
        HttpResponse<String> ok = call("GET", "/metrics", basic("root", "rootpass1"), null);
        assertEquals(200, ok.statusCode());
        assertTrue(ok.headers().firstValue("content-type").orElse("").startsWith("text/plain; version=0.0.4"));
        assertTrue(ok.body().matches("(?s).*# TYPE jtak_users gauge\njtak_users [1-9][0-9]*\n.*"), ok.body());
        assertTrue(ok.body().contains("jtak_info{version=\"test\""), ok.body());
        Config c = new Config();
        c.apply(server.config().toJson());
        c.metricsToken = "scrape-secret";
        server.updateConfig(c);
        try {
            assertEquals(200, call("GET", "/metrics", "Bearer scrape-secret", null).statusCode());
            assertEquals(401, call("GET", "/metrics", "Bearer wrong", null).statusCode());
        } finally {
            c.metricsToken = "";
            server.updateConfig(c);
        }
    }

    @Test
    void backgroundJobsCanBePausedAndRunNow() throws Exception {
        String root = basic("root", "rootpass1");
        assertEquals(403, call("GET", "/api/jobs", alice(), null).statusCode());
        String list = call("GET", "/api/jobs", root, null).body();
        assertTrue(list.contains("\"id\":\"retention\"") && list.contains("\"id\":\"missionarchive\""), list);
        assertEquals(204, call("POST", "/api/jobs/vpnnames/pause", root, "").statusCode());
        assertEquals(204, call("POST", "/api/jobs/vpnnames/run", root, "").statusCode());
        assertEquals(400, call("POST", "/api/jobs/vpnnames/explode", root, "").statusCode());
        assertEquals(404, call("POST", "/api/jobs/nothing/run", root, "").statusCode());
        String runs = waitFor(() -> {
            for (Object o : (List<?>) Json.parse(call("GET", "/api/jobs", root, null).body())) {
                @SuppressWarnings("unchecked")
                Map<String, Object> j = (Map<String, Object>) o;
                if (j.get("id").equals("vpnnames") && Json.num(j, "runs", 0) > 0) {
                    return "paused=" + j.get("paused");
                }
            }
            return "";
        }, "paused=true", 5000);
        assertEquals("paused=true", runs, "run now works on a paused job and leaves it paused");
        assertEquals(204, call("POST", "/api/jobs/vpnnames/resume", root, "").statusCode());
    }

    @Test
    void packageLinksWorkOnceWithoutSignIn() throws Exception {
        HttpResponse<String> r = call("POST", "/api/package/link", alice(), "{\"type\":\"cert\",\"plain\":true,\"host\":\"127.0.0.1\"}");
        assertEquals(200, r.statusCode(), r.body());
        String url = Json.str(Json.parseObject(r.body()), "url", "");
        assertTrue(url.startsWith("http://127.0.0.1:" + http + "/dl/"), url);
        HttpResponse<byte[]> zip = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, zip.statusCode());
        assertTrue(
                zipNames(zip.body()).stream()
                        .anyMatch(n -> n.startsWith("certs/alice-") && n.endsWith(".p12")),
                zipNames(zip.body()).toString());
        assertEquals(404, HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url)).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode(), "links work once");
        assertEquals(403, call("POST", "/api/package/link", alice(), "{\"user\":\"bob\"}").statusCode());

        HttpResponse<byte[]> trust = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + http + "/api/truststore.p12")).build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, trust.statusCode());
        java.security.KeyStore ks = java.security.KeyStore.getInstance("PKCS12");
        ks.load(new java.io.ByteArrayInputStream(trust.body()), server.config().certPassword.toCharArray());
        assertEquals(1, ks.size());
    }

    @Test
    void qrEnrollmentTokenOnlySignsInForEnrollment() throws Exception {
        HttpResponse<String> qr = call("POST", "/api/connect/qr", basic("alice", "alicepass1"),
                "{\"kind\":\"atak\",\"host\":\"tak.example\"}");
        assertEquals(200, qr.statusCode(), qr.body());
        Map<String, Object> m = Json.parseObject(qr.body());
        assertTrue(Json.str(m, "svg", "").startsWith("<svg"));
        String token = between(Json.str(m, "text", "") + "&", "token=", "&");
        assertTrue(token.startsWith("jtak_"), token);
        HttpClient hc = httpClient(trustOnly());
        String base = "https://127.0.0.1:" + enroll;
        HttpResponse<String> cfg = hc.send(HttpRequest.newBuilder(URI.create(base + "/Marti/api/tls/config"))
                .header("Authorization", basic("alice", token)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, cfg.statusCode());
        HttpResponse<String> other = hc.send(HttpRequest.newBuilder(URI.create(base + "/Marti/api/tls/config"))
                .header("Authorization", basic("bob", token)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(401, other.statusCode());
        assertEquals(401, call("GET", "/api/status", basic("alice", token), null).statusCode());
        assertEquals(401, call("GET", "/api/status", "Bearer " + token, null).statusCode());
        assertEquals(403, call("POST", "/api/connect/qr", basic("alice", "alicepass1"),
                "{\"kind\":\"atak\",\"user\":\"bob\"}").statusCode());
    }

    @Test
    void accountCertificatePropertyAndTokenApis() throws Exception {
        String root = basic("root", "rootpass1");
        assertEquals(403, call("GET", "/user-management/api/list-users", basic("alice", "alicepass1"), null).statusCode());
        assertEquals(200, call("POST", "/user-management/api/new-user", root,
                "{\"username\":\"umtest\",\"password\":\"Umtest-pass-123\",\"groupList\":[\"blue\"],\"groupListIN\":[\"intel\"]}").statusCode());
        assertTrue(call("GET", "/user-management/api/list-users", root, null).body().contains("\"umtest\""));
        String groups = call("GET", "/user-management/api/get-groups-for-user/umtest", root, null).body();
        assertTrue(groups.contains("\"groupList\":[\"blue\"]") && groups.contains("\"groupListIN\":[\"intel\"]"), groups);
        assertTrue(call("GET", "/user-management/api/users-in-group/intel", root, null).body().contains("umtest"));
        assertEquals(200, call("POST", "/user-management/api/new-user", root,
                "{\"username\":\"umtest\",\"password\":\"\",\"groupList\":[\"moved\"]}").statusCode());
        groups = call("GET", "/user-management/api/get-groups-for-user/umtest", root, null).body();
        assertTrue(groups.contains("\"groupList\":[\"moved\"]") && groups.contains("\"groupListIN\":[]"), groups);
        assertEquals(200, call("PUT", "/user-management/api/change-user-password", root,
                "{\"username\":\"umtest\",\"password\":\"Umtest-pass-456\"}").statusCode());
        assertEquals(200, call("GET", "/api/status", basic("umtest", "Umtest-pass-456"), null).statusCode());
        HttpResponse<String> bulk = call("POST", "/user-management/api/new-users", root,
                "{\"usernameExpression\":\"bulk[N]\",\"startN\":1,\"endN\":3,\"groupList\":[\"blue\"]}");
        assertEquals(200, bulk.statusCode(), bulk.body());
        assertEquals(3, Json.parse(bulk.body()) instanceof List<?> l ? l.size() : 0);
        assertEquals(200, call("DELETE", "/user-management/api/delete-user/umtest", root, null).statusCode());
        assertEquals(404, call("GET", "/user-management/api/get-groups-for-user/umtest", root, null).statusCode());

        HttpResponse<String> certs = call("GET", "/Marti/api/certadmin/cert", root, null);
        assertEquals(200, certs.statusCode());
        assertTrue(certs.body().contains("\"type\":\"com.bbn.marti.remote.groups.Certificate\""));
        assertEquals(200, call("GET", "/Marti/api/certadmin/cert/active", root, null).statusCode());
        assertEquals(404, call("GET", "/Marti/api/certadmin/cert/nosuchhash", root, null).statusCode());

        assertEquals(200, call("PUT", "/Marti/api/properties/ANDROID-p", alice(), "{\"key\":\"color\",\"value\":\"red\"}").statusCode());
        assertTrue(call("GET", "/Marti/api/properties/ANDROID-p/color", alice(), null).body().contains("red"));
        assertTrue(call("GET", "/Marti/api/properties/uids", alice(), null).body().contains("ANDROID-p"));
        assertEquals(200, call("DELETE", "/Marti/api/properties/ANDROID-p/all", alice(), null).statusCode());
        assertEquals(404, call("GET", "/Marti/api/properties/ANDROID-p/color", alice(), null).statusCode());

        HttpResponse<String> made = call("POST", "/api/tokens", root, "{\"name\":\"probe\",\"days\":1}");
        String id = between(made.body(), "\"id\":\"", "\"");
        assertTrue(call("GET", "/Marti/api/token", root, null).body().contains(id));
        assertEquals(200, call("DELETE", "/Marti/api/token/" + id, root, null).statusCode());
        assertTrue(call("GET", "/Marti/api/subscriptions/all", root, null).body().contains("SubscriptionInfo"));
    }

    @Test
    void videoConnectionsKeepTheirAddressAndTheirGroups() throws Exception {
        String root = basic("root", "rootpass1");
        String owner = basic("vidowner", "Video-pass-2026");
        String other = basic("vidother", "Video-pass-2026");
        for (String[] user : new String[][] {{"vidowner", "VidRed"}, {"vidother", "VidBlue"}}) {
            HttpResponse<String> added = call("POST", "/api/users", root, "{\"name\":\"" + user[0]
                    + "\",\"password\":\"Video-pass-2026\",\"inGroups\":[\"" + user[1] + "\"],\"outGroups\":[\"" + user[1] + "\"]}");
            assertEquals(200, added.statusCode(), added.body());
        }
        String off = "[{\"name\":\"VidRed\",\"direction\":\"IN\",\"active\":false},{\"name\":\"VidRed\",\"direction\":\"OUT\",\"active\":false}]";
        assertEquals(200, call("PUT", "/Marti/api/groups/active?clientUid=VID", owner, off).statusCode());
        assertEquals(200, call("POST", "/Marti/api/video", owner, "{\"uuid\":\"VID-1\",\"alias\":\"Tower\",\"feeds\":["
                + "{\"uuid\":\"VID-1A\",\"alias\":\"North\",\"url\":\"rtsp://viewer:hidden@192.0.2.3/n?ch=1\"},"
                + "{\"uuid\":\"VID-1B\",\"alias\":\"South\",\"url\":\"rtsp://[2001:db8::1]:8554/s\"}]}").statusCode());
        assertEquals(200, call("POST", "/api/video", owner, "{\"alias\":\"VidDash\",\"url\":\"rtsp://192.0.2.4/d\"}").statusCode());
        assertEquals(200, call("POST", "/Marti/vcm", owner, "<videoConnections><feed><uid>VID-2</uid><alias>VidGate</alias>"
                + "<address>viewer:hidden@2001:db8::2</address><port>8554</port><path>gate</path></feed><feed><alias>none</alias></feed></videoConnections>").statusCode());

        String xml = call("GET", "/Marti/vcm", owner, null).body();
        for (String part : List.of("<address>viewer:hidden@192.0.2.3</address>", "<path>/n?ch=1</path>", "<port>554</port>",
                "<uid>VID-1</uid>", "<uid>VID-1B</uid>", "<alias>South</alias>", "<address>[2001:db8::1]</address>")) {
            assertTrue(xml.contains(part), part + " is missing in " + xml);
        }
        assertTrue(call("GET", "/Marti/api/video/VID-2", owner, null).body().contains("rtsp://viewer:hidden@[2001:db8::2]:8554/gate"));
        for (String caller : new String[] {null, other}) {
            for (String page : List.of("/Marti/vcm", "/Marti/api/video", "/api/video")) {
                String seen = call("GET", page, caller, null).body();
                assertFalse(seen.contains("hidden") || seen.contains("Vid") || seen.contains("VID-"), page + " shows " + seen);
            }
        }
        assertEquals(403, call("POST", "/Marti/vcm", other, "<feed><uid>VID-2</uid><address>192.0.2.9</address></feed>").statusCode());
        assertEquals(400, call("POST", "/Marti/vcm", other, "<feed").statusCode());
    }

    @Test
    void qosReadLimitDropsFastPositionReports() throws Exception {
        String root = basic("root", "rootpass1");
        assertEquals(200, call("PUT", "/Marti/api/qos/read/set", root, "[{\"clientThresholdCount\":0,\"reportingRateLimitSeconds\":60}]").statusCode());
        assertEquals(200, call("PUT", "/Marti/api/qos/read/enable", root, "true").statusCode());
        try {
            assertTrue(call("GET", "/Marti/api/qos/ratelimit/read/active", root, null).body().contains("\"data\":60"));
            try (TakClient a = TakClient.tls("alice"); TakClient b = TakClient.tls("bob")) {
                Thread.sleep(300);
                a.send(sa("QOS-UID", "QOS"));
                assertNotNull(b.next("a-f-G-U-C", "QOS-UID", 5000));
                a.send(sa("QOS-UID", "QOS"));
                assertNull(b.next("a-f-G-U-C", "QOS-UID", 1500), "a second report within the limit got through");
            }
        } finally {
            call("PUT", "/Marti/api/qos/read/enable", root, "false");
        }
        assertTrue(call("GET", "/Marti/api/qos/conf", root, null).body().contains("\"readRateLimiter\""));
        assertEquals(400, call("PUT", "/Marti/api/qos/read/set", root, "[{\"clientThresholdCount\":-1,\"reportingRateLimitSeconds\":5}]").statusCode());
        assertTrue(call("GET", "/Marti/api/security/config", root, null).body().contains("validityDays"));
        assertEquals(200, call("GET", "/Marti/api/security/isSecure", null, null).statusCode());
        String cfg = call("GET", "/Marti/api/config", root, null).body();
        assertTrue(cfg.contains("Configuration") && !cfg.contains("atakatak"), "config leaks the certificate password");
        assertEquals("1", call("GET", "/Marti/api/sync/sequence/k1", alice(), null).body());
        assertEquals("2", call("GET", "/Marti/api/sync/sequence/k1", alice(), null).body());
    }

    @Test
    void mapLayersInjectorsIconsetsAndTransfers() throws Exception {
        String root = basic("root", "rootpass1");
        HttpResponse<String> made = call("POST", "/Marti/api/maplayers", root, "{\"name\":\"Topo\",\"url\":\"https://tiles.example/{z}/{x}/{y}.png\",\"defaultLayer\":true}");
        assertEquals(200, made.statusCode(), made.body());
        String uid = between(made.body(), "\"uid\":\"", "\"");
        assertTrue(call("GET", "/Marti/api/maplayers/all", alice(), null).body().contains("Topo"));
        assertEquals(400, call("POST", "/Marti/api/maplayers", root, "{\"name\":\"Bad\",\"url\":\"file:///etc/passwd\"}").statusCode());
        assertEquals(403, call("POST", "/Marti/api/maplayers", alice(), "{\"name\":\"X\"}").statusCode());
        assertEquals(200, call("DELETE", "/Marti/api/maplayers/" + uid, root, null).statusCode());

        assertEquals(200, call("POST", "/Marti/api/injectors/cot/uid", root, "{\"uid\":\"INJ-UID\",\"toInject\":\"<color argb='-1'/>\"}").statusCode());
        try (TakClient a = TakClient.tls("alice"); TakClient b = TakClient.tls("bob")) {
            Thread.sleep(300);
            a.send(sa("INJ-UID", "INJ"));
            CotEvent got = b.next("a-f-G-U-C", "INJ-UID", 5000);
            assertNotNull(got);
            assertNotNull(got.detail.child("color"), "the injected element is missing");
        } finally {
            call("DELETE", "/Marti/api/injectors/cot/uid?uid=INJ-UID", root, null);
        }

        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(buf)) {
            z.putNextEntry(new java.util.zip.ZipEntry("iconset.xml"));
            z.write("<iconset uid='set1' name='Set One' version='1'/>".getBytes(StandardCharsets.UTF_8));
            z.putNextEntry(new java.util.zip.ZipEntry("grp/a.png"));
            z.write(new byte[] {(byte) 0x89, 'P', 'N', 'G'});
            z.putNextEntry(new java.util.zip.ZipEntry("../escape.png"));
            z.write(new byte[] {1});
        }
        HttpResponse<String> up =
                HttpClient.newHttpClient()
                        .send(
                                HttpRequest.newBuilder(
                                                URI.create(
                                                        "http://127.0.0.1:"
                                                                + http
                                                                + "/Marti/api/iconset"))
                                        .header("Authorization", root)
                                        .POST(
                                                HttpRequest.BodyPublishers.ofByteArray(
                                                        buf.toByteArray()))
                                        .build(),
                                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, up.statusCode(), up.body());
        assertEquals(200, call("GET", "/Marti/api/icon/set1/grp/a.png", alice(), null).statusCode());
        assertEquals(200, call("GET", "/Marti/api/iconimage?iconsetpath=set1/grp/a.png", alice(), null).statusCode());
        assertFalse(Files.exists(server.dataDir.resolve("escape.png")));
        assertEquals(400, call("GET", "/Marti/api/icon/set1/%2e%2e/a.png", alice(), null).statusCode());

        assertEquals(200, call("PUT", "/Marti/api/xmpp/transfer/ANDROID-x/note.txt", alice(), "hello").statusCode());
        assertEquals("hello", call("GET", "/Marti/api/xmpp/transfer/ANDROID-x/note.txt", alice(), null).body());
        assertEquals(400, call("PUT", "/Marti/api/xmpp/transfer/%2e%2e/evil.txt", alice(), "x").statusCode());
        assertTrue(call("GET", "/files/api/config", alice(), null).body().contains("uploadSizeLimit"));
    }

    static HttpResponse<String> form(String path, String body) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http + path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void oauthTokensAndVideoConnections() throws Exception {
        assertEquals(401, form("/oauth/token", "grant_type=password&username=alice&password=wrong").statusCode());
        HttpResponse<String> t = form("/oauth/token", "grant_type=password&username=alice&password=alicepass1");
        assertEquals(200, t.statusCode(), t.body());
        Map<String, Object> m = Json.parseObject(t.body());
        String access = Json.str(m, "access_token", "");
        String refresh = Json.str(m, "refresh_token", "");
        assertEquals(200, call("GET", "/api/status", "Bearer " + access, null).statusCode());
        assertEquals(401, call("GET", "/api/status", "Bearer " + refresh, null).statusCode());
        HttpResponse<String> r2 = form("/oauth/token", "grant_type=refresh_token&refresh_token=" + refresh);
        assertEquals(200, r2.statusCode(), r2.body());
        assertEquals(401, form("/oauth/token", "grant_type=refresh_token&refresh_token=" + refresh).statusCode());
        String jti = Json.str(m, "jti", "");
        assertEquals(200, call("DELETE", "/Marti/api/token/" + jti, basic("root", "rootpass1"), null).statusCode());
        assertEquals(401, call("GET", "/api/status", "Bearer " + access, null).statusCode());
        String tampered = access.substring(0, access.length() - 2) + (access.endsWith("AA") ? "BB" : "AA");
        assertEquals(401, call("GET", "/api/status", "Bearer " + tampered, null).statusCode());

        assertEquals(400, call("POST", "/Marti/api/video", alice(), "{\"alias\":\"Cam\",\"feeds\":[{\"url\":\"file:///etc/passwd\"}]}").statusCode());
        assertEquals(200, call("POST", "/Marti/api/video", alice(), "{\"uuid\":\"cam-1\",\"alias\":\"Cam\",\"feeds\":[{\"alias\":\"f\",\"url\":\"rtsp://10.0.0.5:554/s\"}]}").statusCode());
        assertTrue(call("GET", "/Marti/api/video", alice(), null).body().contains("cam-1"));
        int bob = call("DELETE", "/Marti/api/video/cam-1", basic("bob", "bobpass12"), null).statusCode();
        assertTrue(bob == 403 || bob == 404, "bob deleted alice's video connection: " + bob);
        assertEquals(200, call("DELETE", "/Marti/api/video/cam-1", alice(), null).statusCode());
        assertEquals(404, call("GET", "/Marti/api/video/cam-1", alice(), null).statusCode());
    }

    @Test
    void federationManagementApi() throws Exception {
        String root = basic("root", "rootpass1");
        assertEquals(403, call("GET", "/Marti/api/federates", alice(), null).statusCode());
        assertTrue(call("GET", "/Marti/api/federationconfig", root, null).body().contains("\"serverPortv1\":9000"));
        assertEquals(400, call("PUT", "/Marti/api/federationconfig", root, "{\"maxHops\":0}").statusCode());
        assertTrue(call("PUT", "/Marti/api/federationconfig", root, "{\"maxHops\":3}").body().contains("\"maxHops\":3"));

        assertEquals(200, call("POST", "/Marti/api/outgoingconnections", root,
                "{\"displayName\":\"peer1\",\"address\":\"127.0.0.1\",\"port\":1,\"protocolVersion\":1,\"enabled\":false}").statusCode());
        assertEquals(409, call("POST", "/Marti/api/outgoingconnections", root, "{\"displayName\":\"peer1\",\"address\":\"x\"}").statusCode());
        assertEquals(400, call("POST", "/Marti/api/outgoingconnections", root, "{\"displayName\":\"bad/name\",\"address\":\"x\"}").statusCode());
        assertTrue(call("GET", "/Marti/api/outgoingconnections/peer1", root, null).body().contains("\"connectionStatusValue\":\"DISABLED\""));
        assertEquals("DISABLED", Json.parseObject(call("GET", "/Marti/api/outgoingconnectionstatus/peer1", root, null).body()).get("data"));
        assertEquals(200, call("DELETE", "/Marti/api/outgoingconnections/peer1", root, null).statusCode());
        assertEquals(404, call("GET", "/Marti/api/outgoingconnections/peer1", root, null).statusCode());

        assertEquals(200, call("POST", "/Marti/api/federategroups", root, "{\"federateId\":\"AB:CD\",\"group\":\"Blue\",\"direction\":\"BOTH\"}").statusCode());
        assertTrue(call("GET", "/Marti/api/federategroups/AB:CD", root, null).body().contains("OUTBOUND"));
        assertEquals(200, call("POST", "/Marti/api/federategroupsmap/AB:CD?remoteGroup=TheirBlue&localGroup=Blue", root, null).statusCode());
        assertTrue(call("GET", "/Marti/api/federategroupsmap/AB:CD", root, null).body().contains("TheirBlue"));
        assertEquals(200, call("POST", "/Marti/api/federate-outbound-groups-hop-limit/AB:CD", root, "{\"groupName\":\"Blue\",\"hopLimit\":2}").statusCode());
        assertTrue(call("GET", "/Marti/api/federatedetails/AB:CD", root, null).body().contains("\"useGroupHopLimiting\":true"));
        assertEquals(200, call("DELETE", "/Marti/api/federatedetails/AB:CD", root, null).statusCode());
        assertEquals(404, call("GET", "/Marti/api/federatedetails/AB:CD", root, null).statusCode());

        CertAuthority other = CertAuthority.loadOrCreate(Files.createTempDirectory("jtak-other-ca"), "O", "U", 2048);
        HttpResponse<String> up = call("POST", "/Marti/api/federatecertificates", root, Pem.certificate(other.cert()));
        assertEquals(200, up.statusCode(), up.body());
        String fp = CertAuthority.fingerprint(other.cert());
        assertTrue(call("GET", "/Marti/api/federatecertificates", root, null).body().contains(fp.toUpperCase(java.util.Locale.ROOT)));
        assertEquals(200, call("POST", "/Marti/api/federatecagroups", root, "{\"caId\":\"" + fp + "\",\"group\":\"Blue\",\"direction\":\"IN\"}").statusCode());
        assertTrue(call("GET", "/Marti/api/federatecagroups/" + fp, root, null).body().contains("INBOUND"));
        assertEquals(200, call("DELETE", "/Marti/api/federatecertificates/" + fp, root, null).statusCode());
        assertEquals(404, call("DELETE", "/Marti/api/federatecertificates/" + fp, root, null).statusCode());
        assertEquals("0", Json.parseObject(call("GET", "/Marti/api/fednum", root, null).body()).get("data").toString());
    }

    @Test
    void switchedOffGroupsStopDeliveryAtOnce() throws Exception {
        String bobAuth = basic("bob", "bobpass12");
        try (TakClient a = TakClient.tls("alice"); TakClient b = TakClient.tls("bob")) {
            assertNotNull(a.next("t-x-takp-v", 5000));
            assertNotNull(b.next("t-x-takp-v", 5000));
            assertEquals(200, call("PUT", "/Marti/api/groups/active", bobAuth,
                    "[{\"name\":\"Blue\",\"direction\":\"OUT\",\"active\":false}]").statusCode());
            a.send(sa("ACTIVE-A", "ACTIVEA"));
            assertNull(b.next("a-f-G-U-C", "ACTIVE-A", 1500), "bob still received Blue after switching it off");
            assertEquals(403, call("PUT", "/Marti/api/groups/active", bobAuth,
                    "[{\"name\":\"Red\",\"direction\":\"OUT\",\"active\":false}]").statusCode());
            assertEquals(200, call("PUT", "/Marti/api/groups/active", bobAuth,
                    "[{\"name\":\"Blue\",\"direction\":\"OUT\",\"active\":true}]").statusCode());
            a.send(sa("ACTIVE-A", "ACTIVEA"));
            assertNotNull(b.next("a-f-G-U-C", "ACTIVE-A", 5000));
        } finally {
            server.directory.setActive("bob", Map.of("Blue|OUT", true));
        }
    }

    @Test
    void aUserWithEveryGroupOffIsHiddenFromGuests() throws Exception {
        String bobAuth = basic("bob", "bobpass12");
        String groups = call("GET", "/Marti/api/groups/all", bobAuth, null).body();
        List<Map<String, Object>> mine = Json.objects(Json.parseObject(groups), "data");
        mine.forEach(g -> g.put("active", false));
        try (TakClient b = TakClient.tls("bob")) {
            assertNotNull(b.next("t-x-takp-v", 5000));
            assertEquals(200, call("PUT", "/Marti/api/groups/active", bobAuth, Json.write(mine)).statusCode());
            List<Map<String, Object>> after = Json.objects(Json.parseObject(
                    call("GET", "/Marti/api/groups/all", bobAuth, null).body()), "data");
            assertEquals(mine.size(), after.size(), "a group that is off left the list");
            assertTrue(after.stream().noneMatch(g -> Json.bool(g, "active", true)));
            b.send(sa("QUIET-B", "QUIETB"));
            for (int i = 0; i < 50 && server.history.latest("QUIET-B") == null; i++) {
                Thread.sleep(50);
            }
            assertNotNull(server.history.latest("QUIET-B"));
            assertFalse(call("GET", "/Marti/api/cot/xml/QUIET-B", null, null).body().contains("QUIETB"));
            assertFalse(call("GET", "/Marti/api/clientEndPoints", null, null).body().contains("QUIETB"));
            assertEquals(200, call("POST", "/Marti/sync/upload?name=quiet.txt&uid=quiet-file", bobAuth, "quiet").statusCode());
            assertNotEquals(200, call("GET", "/Marti/sync/content?uid=quiet-file", null, null).statusCode());
        } finally {
            server.directory.setActive("bob", mine.stream().collect(java.util.stream.Collectors.toMap(
                    g -> Json.str(g, "name", "") + "|" + Json.str(g, "direction", ""), g -> true)));
        }
    }

    @Test
    void directMessagesStayBetweenTheirPeople() throws Exception {
        List<org.jtak.core.Message> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.function.Consumer<org.jtak.core.Message> tap = seen::add;
        server.directory.putUser("dora", "dorapass12", false, List.of("Blue"), List.of("Blue"));
        try (TakClient a = TakClient.tls("alice"); TakClient b = TakClient.tls("bob")) {
            b.send(sa("DIRECT-B", "DIRECTB"));
            for (int i = 0; i < 100 && server.broker.byUid("DIRECT-B") == null; i++) {
                Thread.sleep(20);
            }
            server.broker.addListener(tap);
            a.send(sa("DIRECT-POINT", "SECRETPOINT").replace("<detail>", "<detail><marti><dest uid=\"DIRECT-B\"/></marti>"));
            for (int i = 0; i < 100 && server.history.latest("DIRECT-POINT") == null; i++) {
                Thread.sleep(20);
            }
            String page = "/Marti/api/cot/xml/DIRECT-POINT";
            assertEquals(200, call("GET", page, basic("bob", "bobpass12"), null).statusCode());
            assertEquals(404, call("GET", page, basic("dora", "dorapass12"), null).statusCode());
            assertFalse(call("GET", "/api/cot/latest", basic("dora", "dorapass12"), null).body().contains("SECRETPOINT"));
            org.jtak.core.Message sent = seen.stream().filter(m -> m.event.uid.equals("DIRECT-POINT")).findFirst().orElseThrow();
            assertFalse(sent.visibleTo(server.directory.signedIn("dora", "password")), "shown on another member's live stream");
            assertTrue(sent.visibleTo(server.directory.signedIn("alice", "password")));
        } finally {
            server.broker.removeListener(tap);
            server.directory.deleteUser("dora");
        }
    }

    @Test
    void badBodiesAreRefusedAsTheCallersMistake() throws Exception {
        String root = basic("root", "rootpass1");
        assertEquals(400, call("POST", "/Marti/api/cot", root, "<a><b></a>").statusCode());
        assertEquals(400, call("POST", "/Marti/DBAdmin?action=other", root, "").statusCode());
        assertEquals(200, call("POST", "/Marti/DBAdmin?action=vacuum", root, "").statusCode());
    }

    @Test
    void outgoingSubscriptionStreamsGroupTraffic() throws Exception {
        String root = basic("root", "rootpass1");
        try (ServerSocket sink = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
             TakClient a = TakClient.tls("alice")) {
            assertNotNull(a.next("t-x-takp-v", 5000));
            String body = "{\"uid\":\"out-sub-1\",\"protocol\":\"tcp\",\"subaddr\":\"127.0.0.1\",\"subport\":\""
                    + sink.getLocalPort() + "\",\"filterGroups\":\"Blue\"}";
            assertEquals(201, call("POST", "/Marti/api/subscriptions/add", root, body).statusCode());
            assertEquals(409, call("POST", "/Marti/api/subscriptions/add", root, body).statusCode());
            sink.setSoTimeout(10_000);
            try (Socket in = sink.accept()) {
                in.setSoTimeout(500);
                StringBuilder got = new StringBuilder();
                byte[] buf = new byte[8192];
                long end = System.currentTimeMillis() + 10_000;
                while (!got.toString().contains("SUB-ALICE") && System.currentTimeMillis() < end) {
                    a.send(sa("SUB-ALICE", "SUBALICE"));
                    try {
                        int n = in.getInputStream().read(buf);
                        if (n > 0) {
                            got.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                        }
                    } catch (java.net.SocketTimeoutException e) {
                        continue;
                    }
                }
                assertTrue(got.toString().contains("SUB-ALICE"), "the subscription did not receive Blue traffic");
            }
            assertEquals(200, call("DELETE", "/Marti/api/subscriptions/delete/out-sub-1", root, null).statusCode());
            assertFalse(server.subscriptions.has("out-sub-1"));
        }
    }

    @Test
    void legacyServletsWork() throws Exception {
        String root = basic("root", "rootpass1");
        HttpResponse<String> made = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + http + "/Marti/vcu"))
                .header("Authorization", root).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("alias=Gate+Cam&protocol=rtsp&address=10.0.0.5&port=554&path=/live"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, made.statusCode(), made.body());
        String uuid = made.body().strip();
        String vcm = call("GET", "/Marti/vcm", root, null).body();
        assertTrue(vcm.contains("<alias>Gate Cam</alias>") && vcm.contains("<port>554</port>"), vcm);
        assertTrue(call("GET", "/Marti/api/video", root, null).body().contains("rtsp://10.0.0.5:554/live"));
        assertEquals(200, call("DELETE", "/Marti/vcm?id=" + uuid, root, null).statusCode());
        assertFalse(call("GET", "/Marti/vcm", root, null).body().contains("Gate Cam"));

        assertTrue(call("GET", "/Marti/GetTime", root, null).body().contains("\"iso\""));
        try (TakClient a = TakClient.tls("alice")) {
            assertNotNull(a.next("t-x-takp-v", 5000));
            a.send(sa("KML-ALICE", "KMLALICE"));
            long end = System.currentTimeMillis() + 5000;
            while (server.broker.latest("KML-ALICE") == null && System.currentTimeMillis() < end) {
                Thread.sleep(50);
            }
            String kml = call("GET", "/Marti/LatestKML?cotType=a-f", root, null).body();
            assertTrue(kml.contains("KMLALICE"), kml);
            assertTrue(call("GET", "/Marti/GetCotData?uid=KML-ALICE", root, null).body().contains("\"uid\":\"KML-ALICE\""));

            assertEquals(200, call("PUT", "/Marti/api/subscriptions/" + server.broker.latest("KML-ALICE").from.uid + "/filter", root,
                    "<filter><geospatialFilter><boundingBox minLatitude=\"0\" minLongitude=\"0\" maxLatitude=\"1\" maxLongitude=\"1\"/></geospatialFilter></filter>").statusCode());
            assertNotNull(server.broker.latest("KML-ALICE").from.geoFilter);
            assertEquals(200, call("DELETE", "/Marti/api/subscriptions/KML-ALICE/filter", root, null).statusCode());
        }

        try (ServerSocket sink = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            HttpResponse<String> q = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + http + "/Marti/CotQueryServlet"))
                    .header("Authorization", root).header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("hostName=127.0.0.1&port=" + sink.getLocalPort() + "&uid=KML-ALICE"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, q.statusCode(), q.body());
            sink.setSoTimeout(10_000);
            try (Socket in = sink.accept()) {
                String sent = new String(in.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(sent.contains("KML-ALICE"), sent);
            }
            assertTrue(call("GET", "/Marti/api/cot/search", root, null).body().contains(q.body().strip()));
        }

        ByteArrayOutputStream zip = new ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(zip)) {
            z.putNextEntry(new java.util.zip.ZipEntry("logs/atak.log"));
            z.write("line one\n".getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
        }
        HttpResponse<String> up =
                HttpClient.newHttpClient()
                        .send(
                                HttpRequest.newBuilder(
                                                URI.create(
                                                        "http://127.0.0.1:"
                                                                + http
                                                                + "/Marti/ErrorLog?uid=ANDROID-1&callsign=ALPHA&platform=ATAK"))
                                        .header("Authorization", alice())
                                        .POST(
                                                HttpRequest.BodyPublishers.ofString(
                                                        Base64.getEncoder()
                                                                .encodeToString(zip.toByteArray())))
                                        .build(),
                                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, up.statusCode(), up.body());
        String logs = call("GET", "/api/client-logs", root, null).body();
        assertTrue(logs.contains("atak.log") && logs.contains("ALPHA"), logs);
        String id = between(logs, "\"id\":", ",");
        assertEquals("line one\n", call("GET", "/api/client-logs/" + id, root, null).body());
        assertEquals(403, call("GET", "/api/client-logs", alice(), null).statusCode());

        String bundle = "{\"deviceId\":1,\"registrationId\":7,\"identityKey\":\"IK\",\"preKeys\":[{\"keyId\":1,\"publicKey\":\"A\"},{\"keyId\":2,\"publicKey\":\"B\"}]}";
        assertEquals(200, call("POST", "/Marti/api/signal/identity?clientUid=SIG-1", alice(), bundle).statusCode());
        assertEquals("2", call("GET", "/Marti/api/signal/identity/preKeyCount?clientUid=SIG-1", alice(), null).body());
        assertTrue(call("GET", "/Marti/api/signal/identity?clientUid=SIG-1", basic("bob", "bobpass12"), null).body().contains("\"keyId\":1"));
        assertEquals("1", call("GET", "/Marti/api/signal/identity/preKeyCount?clientUid=SIG-1", alice(), null).body());
        assertEquals(403, call("POST", "/Marti/api/signal/identity?clientUid=SIG-1", basic("bob", "bobpass12"), bundle).statusCode());
    }

    /** A WebSocket test client that collects text and binary messages. */
    static final class WsClient implements java.net.http.WebSocket.Listener {
        final BlockingQueue<Object> got = new ArrayBlockingQueue<>(1000);
        private final java.io.ByteArrayOutputStream bin = new java.io.ByteArrayOutputStream();
        private final StringBuilder text = new StringBuilder();

        static java.net.http.WebSocket open(String path, String auth, WsClient l) throws Exception {
            return HttpClient.newHttpClient().newWebSocketBuilder().header("Authorization", auth)
                    .buildAsync(URI.create("ws://127.0.0.1:" + http + path), l).get(10, TimeUnit.SECONDS);
        }

        @Override
        public java.util.concurrent.CompletionStage<?> onText(
                java.net.http.WebSocket ws, CharSequence data, boolean last) {
            text.append(data);
            if (last) {
                got.offer(text.toString());
                text.setLength(0);
            }
            ws.request(1);
            return null;
        }

        @Override
        public java.util.concurrent.CompletionStage<?> onBinary(
                java.net.http.WebSocket ws, java.nio.ByteBuffer data, boolean last) {
            byte[] b = new byte[data.remaining()];
            data.get(b);
            bin.write(b, 0, b.length);
            if (last) {
                got.offer(bin.toByteArray());
                bin.reset();
            }
            ws.request(1);
            return null;
        }
    }

    @Test
    void takProtocolOverWebSocket() throws Exception {
        WsClient l = new WsClient();
        java.net.http.WebSocket ws = WsClient.open("/takproto/1", alice(), l);
        WsClient feed = new WsClient();
        java.net.http.WebSocket stream = WsClient.open("/api/stream", basic("root", "rootpass1"), feed);
        try (TakClient b = TakClient.tls("bob")) {
            assertNotNull(b.next("t-x-takp-v", 5000));
            long end = System.currentTimeMillis() + 5000;
            while (server.broker.clients().stream().noneMatch(c -> c.kind.equals("websocket"))
                    && System.currentTimeMillis() < end) {
                Thread.sleep(50);
            }
            CotEvent e = CotEvent.parse(sa("WS-ALICE", "WSALICE"));
            ws.sendBinary(java.nio.ByteBuffer.wrap(TakProto.encodeEvent(e)), true).get(5, TimeUnit.SECONDS);
            CotEvent got = b.next("a-f-G-U-C", "WS-ALICE", 5000);
            assertNotNull(got, "a TLS client did not get the WebSocket client's event");
            assertEquals("WSALICE", got.callsign());

            b.send(sa("WS-BOB", "WSBOB"));
            CotEvent back = null;
            end = System.currentTimeMillis() + 5000;
            while (back == null && System.currentTimeMillis() < end) {
                Object o = l.got.poll(500, TimeUnit.MILLISECONDS);
                if (o instanceof byte[] frame) {
                    for (CotEvent x : org.jtak.api.ApiTestAccess.decode(frame)) {
                        if (x.uid.equals("WS-BOB")) {
                            back = x;
                        }
                    }
                }
            }
            assertNotNull(back, "the WebSocket client did not get the TLS client's event");

            boolean seen = false;
            end = System.currentTimeMillis() + 5000;
            while (!seen && System.currentTimeMillis() < end) {
                Object o = feed.got.poll(500, TimeUnit.MILLISECONDS);
                seen = o instanceof String t && t.contains("\"uid\":\"WS-BOB\"");
            }
            assertTrue(seen, "the live stream did not show the event");
        } finally {
            ws.abort();
            stream.abort();
        }
        try (Socket raw = new Socket("127.0.0.1", http)) {
            raw.getOutputStream().write(("GET /api/stream HTTP/1.1\r\nHost: 127.0.0.1:" + http + "\r\nAuthorization: " + alice()
                    + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nOrigin: https://evil.example\r\n"
                    + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            raw.setSoTimeout(5000);
            byte[] head = new byte[12];
            assertEquals(12, raw.getInputStream().readNBytes(head, 0, 12));
            assertEquals("HTTP/1.1 403", new String(head, StandardCharsets.US_ASCII));
        }
    }

    static String alice() {
        return basic("alice", "alicepass1");
    }

    @Test
    void missionsSyncBetweenSubscribers() throws Exception {
        String alice = basic("alice", "alicepass1");
        String bob = basic("bob", "bobpass12");
        String carol = basic("carol", "carolpass");
        String base = "/Marti/api/missions/Op%20North";
        try (TakClient a = TakClient.tls("alice"); TakClient b = TakClient.tls("bob")) {
            a.send(sa("mis-a", "MIS-A"));
            b.send(sa("mis-b", "MIS-B"));
            assertNotNull(b.next("a-f-G-U-C", "mis-a", 3000));

            HttpResponse<String> made = call("PUT", base + "?creatorUid=mis-a&description=north", alice, null);
            assertEquals(201, made.statusCode(), made.body());
            assertTrue(made.body().contains("\"token\""));
            assertTrue(made.body().contains("MISSION_OWNER"));
            assertEquals(403, call("GET", base, carol, null).statusCode());

            HttpResponse<String> sub = call("PUT", base + "/subscription?uid=mis-b", bob, null);
            assertEquals(201, sub.statusCode(), sub.body());
            assertTrue(sub.body().contains("MISSION_SUBSCRIBER"));

            CotEvent marker = CotEvent.create("mis-marker", "u-d-p", 600);
            marker.lat = 47.2;
            marker.lon = -122.3;
            marker.detail.add("contact").attr("callsign", "Rally");
            marker.detail.add("marti").add("dest").attr("mission", "Op North");
            a.send(marker.toXmlString());
            assertNotNull(b.next("u-d-p", 3000), "subscriber gets mission CoT");
            assertNotNull(b.next("t-x-m-c", 3000), "subscriber gets the change notice");
            HttpResponse<String> got = call("GET", base + "?changes=true", bob, null);
            assertTrue(got.body().contains("\"mis-marker\""), got.body());
            assertTrue(got.body().contains("ADD_CONTENT"));
            assertTrue(call("GET", base + "/cot", bob, null).body().contains("uid=\"mis-marker\""));

            assertEquals(200, call("PUT", base + "/contents?creatorUid=mis-a", alice, "{\"uids\":[\"mis-a\"]}").statusCode());
            assertTrue(call("GET", base, alice, null).body().contains("MIS-A"));

            HttpResponse<String> log = call("POST", "/Marti/api/missions/logs/entries", alice,
                    "{\"missionNames\":[\"Op North\"],\"content\":\"checkpoint reached\",\"creatorUid\":\"mis-a\"}");
            assertEquals(201, log.statusCode(), log.body());
            Map<String, Object> entry = Json.obj(Json.parseObject(log.body()), "data");
            assertEquals("checkpoint reached", entry.get("content"), "a new log entry is not one object");
            assertEquals(List.of("Op North"), entry.get("missionNames"));
            assertTrue(call("GET", base + "/log", bob, null).body().contains("checkpoint reached"));
            assertEquals(200, call("PUT", base + "/keywords?creatorUid=mis-a", alice, "[\"alpha\"]").statusCode());

            assertEquals(403, call("DELETE", base + "?creatorUid=mis-b", bob, null).statusCode());
            assertEquals(200, call("PUT", base + "/role?clientUid=mis-b&role=MISSION_READONLY_SUBSCRIBER", alice, null)
                    .statusCode());
            assertNotNull(b.next("t-x-m-r", 3000), "role change reaches the client");
            assertEquals(403, call("PUT", base + "/contents?creatorUid=mis-b", bob, "{\"uids\":[\"mis-b\"]}").statusCode());
            assertTrue(call("GET", base + "/role?clientUid=mis-b", bob, null).body().contains("MISSION_READONLY_SUBSCRIBER"));

            assertEquals(200, call("PUT", base + "/layers?name=Phase%201&type=GROUP&creatorUid=mis-a", alice, null).statusCode());
            assertTrue(call("GET", base + "/layers", bob, null).body().contains("Phase 1"));
            assertEquals(200, call("PUT", base + "/properties?creatorUid=mis-a", alice,
                    "{\"key\":\"grid\",\"value\":\"MGRS\"}").statusCode());
            assertTrue(call("GET", base + "/properties/grid", bob, null).body().contains("MGRS"));

            HttpResponse<String> copy = call("PUT", base + "/copy?copyName=Op%20South&creatorUid=mis-a", alice, null);
            assertEquals(200, copy.statusCode(), copy.body());
            assertTrue(call("GET", "/Marti/api/missions/Op%20South", alice, null).body().contains("mis-marker"));
            String pagedBody = call("GET", "/Marti/api/pagedmissions?nameFilter=op", alice, null).body();
            assertTrue(pagedBody.contains("\"total\":2"), pagedBody);

            HttpResponse<byte[]> zip = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + http + base + "/archive")).header("Authorization", alice).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            List<String> names = zipNames(zip.body());
            assertTrue(names.contains("MANIFEST/manifest.xml"), names.toString());
            assertTrue(names.contains("cot/mis-marker.cot"), names.toString());

            String token = Json.objects(Json.parseObject(made.body()), "data").getFirst().get("token").toString();
            HttpResponse<String> byToken = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + http + base)).header("Authorization", "Bearer " + token).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertTrue(byToken.statusCode() != 401, "a mission token is not refused as a bad sign-in");

            assertEquals(200, call("DELETE", base + "?creatorUid=mis-a", alice, null).statusCode());
            assertNotNull(b.next("t-x-m-d", 3000), "delete notice reaches group members");
            assertEquals(404, call("GET", base, alice, null).statusCode());
            assertEquals(200, call("DELETE", "/Marti/api/missions/Op%20South?creatorUid=mis-a", alice, null).statusCode());
        }
    }

    static String chatTo(String fromUid, String toUid, String text) {
        CotEvent e = CotEvent.create("GeoChat." + fromUid + "." + toUid + "." + CotEvent.newUid(), "b-t-f", 3600);
        e.detail.add("__chat").attr("chatroom", "DAVE").attr("id", toUid).attr("senderCallsign", "MIS-A");
        e.detail.add("link").attr("uid", fromUid).attr("type", "a-f-G-U-C").attr("relation", "p-p");
        e.detail.add("remarks").text = text;
        e.detail.add("marti").add("dest").attr("uid", toUid);
        return e.toXmlString();
    }

    @Test
    void excheckChecklistRuns() throws Exception {
        String alice = basic("alice", "alicepass1");
        String carol = basic("carol", "carolpass");
        String csv = "Options,Task,Owner,Notes\nformat,type=ShortString|width=200,type=ShortString,\n,Check radios,Team 1,spare batteries\n,Fuel vehicles,\"Team 2, motor pool\",\n";
        HttpResponse<String> tpl = call("POST", "/Marti/api/excheck/template?clientUid=ex-a&name=Convoy%20prep", alice, csv);
        assertEquals(200, tpl.statusCode(), tpl.body());
        String tplUid = tpl.body().strip();
        String tplXml = call("GET", "/Marti/api/excheck/template/" + tplUid, alice, null).body();
        assertTrue(tplXml.contains("<templateName>Convoy prep</templateName>"), tplXml);
        assertTrue(tplXml.contains("Team 2, motor pool"), tplXml);
        assertTrue(tplXml.contains("<notes>spare batteries</notes>"), tplXml);
        assertTrue(call("GET", "/Marti/api/missions/ExCheckTemplates", alice, null).body().contains(tplUid));
        assertFalse(call("GET", "/Marti/api/missions/ExCheckTemplates", carol, null).body().contains(tplUid),
                "the shared template mission lists only the templates the viewer may see");
        for (String list : List.of("/Marti/api/missions", "/Marti/api/pagedmissions", "/api/missions")) {
            assertFalse(call("GET", list, alice, null).body().toLowerCase(java.util.Locale.ROOT)
                    .contains("\"exchecktemplates\""), list + " listed the shared template mission");
        }

        HttpResponse<String> started = call("POST", "/Marti/api/excheck/" + tplUid + "/start?clientUid=ex-a&name=Convoy%201", alice, null);
        assertEquals(200, started.statusCode(), started.body());
        String clUid = between(started.body(), "<checklistDetails><uid>", "</uid>");
        assertNotEquals(tplUid, clUid);
        String taskUid = between(started.body(), "<checklistTask><uid>", "</uid>");
        assertTrue(call("GET", "/Marti/api/excheck/checklist/active", alice, null).body().contains(clUid));
        assertFalse(call("GET", "/Marti/api/excheck/checklist/active", carol, null).body().contains(clUid));
        assertEquals(403, call("GET", "/Marti/api/excheck/checklist/" + clUid, carol, null).statusCode());

        assertEquals(201, call("PUT", "/Marti/api/missions/Convoy%20Ops?creatorUid=ex-a", alice, null).statusCode());
        assertEquals(200, call("PUT", "/Marti/api/excheck/checklist/" + clUid + "/mission/Convoy%20Ops?clientUid=ex-a", alice, null).statusCode());
        assertTrue(call("GET", "/Marti/api/missions/Convoy%20Ops", alice, null).body().contains("/Marti/api/excheck/checklist/" + clUid));

        String task = call("GET", "/Marti/api/excheck/checklist/" + clUid + "/task/" + taskUid, alice, null).body();
        assertTrue(task.contains("<status>Pending</status>"), task);
        String done = task.substring(task.indexOf("<checklistTask")).replace("<status>Pending</status>", "<status>Complete</status>");
        assertEquals(200, call("PUT", "/Marti/api/excheck/checklist/" + clUid + "/task/" + taskUid + "?clientUid=ex-a", alice, done).statusCode());
        assertTrue(call("GET", "/Marti/api/excheck/checklist/" + clUid + "/status", alice, null).body().contains("Progress : 1/2"));
        assertTrue(call("GET", "/Marti/api/missions/Convoy%20Ops", alice, null).body().contains("completed Convoy 1"));
        assertEquals(400, call("PUT", "/Marti/api/excheck/checklist/" + clUid + "/task/other", alice, done).statusCode());

        assertEquals(200, call("POST", "/Marti/api/excheck/" + clUid + "/stop?clientUid=ex-a", alice, null).statusCode());
        assertEquals(404, call("GET", "/Marti/api/excheck/checklist/" + clUid, alice, null).statusCode());
        assertEquals(404, call("GET", "/Marti/api/excheck/template/" + tplUid, carol, null).statusCode(),
                "a template is only visible to its author's groups");
        assertEquals(404, call("DELETE", "/Marti/api/excheck/template/" + tplUid, carol, null).statusCode());
        assertEquals(403, call("DELETE", "/Marti/api/excheck/template/" + tplUid, basic("bob", "bobpass12"), null)
                .statusCode(), "only the author or an administrator can delete a template");
        assertEquals(200, call("DELETE", "/Marti/api/excheck/template/" + tplUid, alice, null).statusCode());
        assertEquals(404, call("GET", "/Marti/api/excheck/template/" + tplUid, alice, null).statusCode());
        call("DELETE", "/Marti/api/missions/Convoy%20Ops", alice, null);
    }

    @Test
    void citrapReportsStoreAndFilter() throws Exception {
        String alice = basic("alice", "alicepass1");
        String carol = basic("carol", "carolpass");
        java.io.ByteArrayOutputStream zb = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(zb)) {
            z.putNextEntry(new java.util.zip.ZipEntry("rep-1/report.xml"));
            z.write(("<report id=\"rep-1\" type=\"SPOT\" title=\"Bridge damage\" userCallsign=\"ALPHA\" "
                    + "dateTime=\"2026-12-01T10:00:00Z\" location=\"POINT (-122.3 47.2)\" importance=\"HIGH\" "
                    + "userDescription=\"east span cracked\"/>").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            z.closeEntry();
        }
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http + "/Marti/api/citrap?clientUid=ct-a"))
                .POST(HttpRequest.BodyPublishers.ofByteArray(zb.toByteArray()))
                .header("Authorization", alice).header("Content-Type", "application/zip").build();
        HttpResponse<String> made = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(201, made.statusCode(), made.body());
        assertTrue(made.body().contains("rep-1"));
        String list = call("GET", "/Marti/api/citrap?type=spot&bbox=-123,47,-122,48", alice, null).body();
        assertTrue(list.contains("Bridge damage"), list);
        assertFalse(call("GET", "/Marti/api/citrap?bbox=0,0,1,1", alice, null).body().contains("rep-1"));
        assertFalse(call("GET", "/Marti/api/citrap", carol, null).body().contains("rep-1"));
        assertEquals(404, call("GET", "/Marti/api/citrap/rep-1", carol, null).statusCode());
        HttpResponse<byte[]> zip = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + http + "/Marti/api/citrap/rep-1")).header("Authorization", alice).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, zip.statusCode());
        assertEquals(zb.size(), zip.body().length);
        assertTrue(call("GET", "/Marti/api/missions/rep-1", alice, null).body().contains("citrap"));
        assertEquals(400, call("POST", "/Marti/api/citrap", alice, "not a zip").statusCode());
        assertEquals(200, call("DELETE", "/Marti/api/citrap/rep-1", alice, null).statusCode());
        assertEquals(404, call("GET", "/Marti/api/missions/rep-1", alice, null).statusCode());
    }

    @Test
    void deviceProfilesReachTheRightDevices() throws Exception {
        String root = basic("root", "rootpass1");
        String alice = basic("alice", "alicepass1");
        String carol = basic("carol", "carolpass");
        String b = "/Marti/api/device/profile/";
        HttpResponse<String> made = call("POST", b + "Blue%20setup?type=connection&group=Blue", root, null);
        assertEquals(200, made.statusCode(), made.body());
        assertTrue(made.body().contains("\"applyOnConnect\":true"), made.body());
        assertEquals(409, call("POST", b + "blue%20setup", root, null).statusCode());
        assertEquals(403, call("GET", "/Marti/api/device/profile", alice, null).statusCode());
        assertEquals(200, call("PUT", b + "Blue%20setup/file?filename=blue.pref", root, "<preferences/>").statusCode());
        String list = call("GET", b + "Blue%20setup/files", root, null).body();
        assertTrue(list.contains("blue.pref"), list);

        HttpResponse<byte[]> got = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + http + "/Marti/api/device/profile/connection")).header("Authorization", alice).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, got.statusCode());
        assertTrue(new String(got.body(), StandardCharsets.ISO_8859_1).contains("blue.pref"));
        assertEquals(204, call("GET", "/Marti/api/device/profile/connection", carol, null).statusCode());
        assertEquals(200, call("GET", "/Marti/api/device/profile/connection?syncSecago=3600", alice, null).statusCode());

        assertEquals(200, call("PUT", b + "Blue%20setup", root, "{\"active\":false}").statusCode());
        assertEquals(204, call("GET", "/Marti/api/device/profile/connection", alice, null).statusCode());
        assertEquals(404, call("PUT", b + "Blue%20setup/directories/..%2Fetc", root, null).statusCode());
        assertEquals(400, call("PUT", b + "Blue%20setup/directories/nosuchdir", root, null).statusCode());
        assertEquals(200, call("GET", b + "Blue%20setup/missionpackage", root, null).statusCode());
        assertEquals(403, call("GET", b + "Blue%20setup/missionpackage", alice, null).statusCode());

        assertEquals(200, call("POST", b + "Gps%20tool?type=TOOL&tool=gps", root, null).statusCode());
        assertEquals(200, call("PUT", b + "Gps%20tool/file?filename=gps.txt", root, "gps").statusCode());
        assertEquals(200, call("GET", "/Marti/api/device/profile/tool/gps", alice, null).statusCode());
        assertEquals(204, call("GET", "/Marti/api/device/profile/tool/other", alice, null).statusCode());

        assertEquals(200, call("DELETE", b + "Blue%20setup/file/1", root, null).statusCode());
        assertEquals(404, call("GET", b + "Blue%20setup/file/1", root, null).statusCode());
        assertEquals(200, call("DELETE", b + "Blue%20setup", root, null).statusCode());
        assertEquals(200, call("DELETE", b + "Gps%20tool", root, null).statusCode());
        assertEquals(404, call("GET", b + "Gps%20tool", root, null).statusCode());
    }

    @Test
    void retentionApiAndMissionArchive() throws Exception {
        String root = basic("root", "rootpass1");
        String alice = basic("alice", "alicepass1");
        String b = "/Marti/api/retention/";
        assertEquals(403, call("GET", b + "policy", alice, null).statusCode());
        HttpResponse<String> put = call("PUT", b + "policy", root, "{\"files\":48,\"geochat\":null,\"missionpackages\":25}");
        assertEquals(200, put.statusCode(), put.body());
        assertTrue(put.body().contains("\"files\":48"), put.body());
        assertTrue(put.body().contains("\"missionpackages\":48"), put.body());
        assertEquals(400, call("PUT", b + "policy", root, "{\"bogus\":1}").statusCode());
        assertEquals(400, call("PUT", b + "service/schedule", root, "\"0 99 * * *\"").statusCode());
        assertTrue(call("PUT", b + "service/schedule", root, "\"0 30 2 * * *\"").body().contains("0 30 2 * * *"));
        assertTrue(call("PUT", b + "missionarchiveconfig", root, "{\"timeToArchiveAfterNoActivityDays\":3}").body()
                .contains("\"timeToArchiveAfterNoActivityDays\":3"));

        assertEquals(201, call("PUT", "/Marti/api/missions/Old%20Op?creatorUid=ret-a", alice, null).statusCode());
        assertEquals(200, call("PUT", b + "mission/Old%20Op/expiry/4102444800", root, null).statusCode());
        assertTrue(call("GET", "/Marti/api/missions/Old%20Op", alice, null).body().contains("4102444800"));
        assertEquals(404, call("PUT", b + "mission/Nope/expiry/1", root, null).statusCode());
        server.missions.archive("Old Op");
        assertEquals(404, call("GET", "/Marti/api/missions/Old%20Op", alice, null).statusCode());
        String list = call("GET", b + "missionarchive", root, null).body();
        assertTrue(list.contains("Old Op"), list);
        String id = between(list, "\\\"id\\\":", ",");
        HttpResponse<String> back = call("POST", b + "restoremission", root, id);
        assertEquals(200, back.statusCode(), back.body());
        assertEquals(200, call("GET", "/Marti/api/missions/Old%20Op", alice, null).statusCode());
        server.missions.update("Old Op", m -> m.put("created", "2001-01-01T00:00:00Z"));
        call("PUT", b + "missionarchiveconfig", root, "{\"archiveMissionByNoSubscriptionActivity\":true}");
        server.runMissionArchive();
        assertEquals(200, call("GET", "/Marti/api/missions/Old%20Op", alice, null).statusCode(), "a restored mission was archived again");
        String huge = call("PUT", b + "policy", root, "{\"files\":1e300}").body();
        assertTrue(huge.contains("\"files\":876000"), huge);
        assertEquals(400, call("PUT", b + "policy", root, "{\"files\":\"NaN\"}").statusCode());
        call("PUT", b + "missionarchiveconfig", root, "{\"timeToArchiveAfterNoActivityDays\":1e300,\"removeFromArchiveAfterDays\":1e300}");
        server.runMissionArchive();
        call("PUT", b + "missionarchiveconfig", root, "{\"archiveMissionByNoSubscriptionActivity\":false,\"removeFromArchiveAfterDays\":0}");
        call("DELETE", "/Marti/api/missions/Old%20Op", root, null);
        call("PUT", b + "policy", root, "{\"files\":null,\"missionpackages\":null}");
        call("PUT", b + "service/schedule", root, "\"-\"");
        call("PUT", b + "missionarchiveconfig", root, "{\"timeToArchiveAfterNoActivityDays\":0}");
    }

    @Test
    void serverControlGoesThroughTheAgent() throws Exception {
        String root = basic("root", "rootpass1");
        String alice = basic("alice", "alicepass1");
        assertEquals(403, call("POST", "/api/control/actions", alice, "{\"action\":\"restart\"}").statusCode());
        assertEquals(400, call("POST", "/api/control/actions", root,
                "{\"action\":\"zerotier-join\",\"args\":{\"network\":\"abc; rm -rf /\"}}").statusCode());
        assertEquals(400, call("POST", "/api/control/actions", root,
                "{\"action\":\"tailscale-up\",\"args\":{\"authKey\":\"$(reboot)\"}}").statusCode());
        assertEquals(400, call("POST", "/api/control/actions", root, "{\"action\":\"rm\"}").statusCode());
        assertEquals(503, call("POST", "/api/control/actions", root, "{\"action\":\"vpn-status\"}").statusCode());

        org.jtak.agent.Agent agent = new org.jtak.agent.Agent(server.dataDir, server.dataDir.resolve("home"));
        Thread t = new Thread(agent);
        t.setDaemon(true);
        t.start();
        try {
            long until = System.currentTimeMillis() + 10_000;
            while (!call("GET", "/api/control", root, null).body().contains("\"alive\"")) {
                assertTrue(System.currentTimeMillis() < until, "the agent never reported in");
                Thread.sleep(200);
            }
            HttpResponse<String> made = call("POST", "/api/control/actions", root, "{\"action\":\"vpn-status\"}");
            assertEquals(202, made.statusCode(), made.body());
            String id = between(made.body(), "\"id\":\"", "\"");
            String res = "";
            until = System.currentTimeMillis() + 15_000;
            while (!res.contains("\"ok\":true")) {
                assertTrue(System.currentTimeMillis() < until, "no result: " + res);
                Thread.sleep(300);
                res = call("GET", "/api/control/actions/" + id, root, null).body();
            }
            HttpResponse<String> bad = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + http + "/api/control/update")).header("Authorization", root)
                    .header("Content-Type", "application/octet-stream")
                    .POST(HttpRequest.BodyPublishers.ofString("not a program")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, bad.statusCode(), bad.body());
            HttpResponse<String> unsigned = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + http + "/api/control/update")).header("Authorization", root)
                    .header("Content-Type", "application/java-archive").header("X-JTAK-Signature", "AAAA")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(UpdatesTest.jar("9.9.9"))).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, unsigned.statusCode(), unsigned.body());
            assertTrue(unsigned.body().contains("not signed"), unsigned.body());
        } finally {
            agent.stop();
            t.join(5000);
        }
    }

    static String between(String s, String a, String b) {
        int i = s.indexOf(a);
        assertTrue(i >= 0, s);
        return s.substring(i + a.length(), s.indexOf(b, i + a.length()));
    }

    @Test
    void inputsFeedsAndStoredChat() throws Exception {
        String root = basic("root", "rootpass1");
        int feedPort = freePort();
        HttpResponse<String> made = call("POST", "/Marti/api/datafeeds", root, "{\"name\":\"Harbor AIS\",\"protocol\":\"tcp\","
                + "\"port\":" + feedPort + ",\"tags\":[\"ais\"],\"filterGroups\":[\"Red\"]}");
        assertEquals(200, made.statusCode(), made.body());
        String uuid = Json.obj(Json.parseObject(made.body()), "data").get("uuid").toString();
        assertEquals(403, call("POST", "/Marti/api/datafeeds", basic("alice", "alicepass1"), "{\"name\":\"x\"}").statusCode());

        try (TakClient a = TakClient.tls("alice"); TakClient b = TakClient.tls("bob")) {
            a.send(sa("feed-a", "FEED-A"));
            b.send(sa("feed-b", "FEED-B"));
            assertNotNull(a.next("a-f-G-U-C", "feed-b", 3000));
            assertEquals(201, call("PUT", "/Marti/api/missions/Sea?creatorUid=feed-b", root, null).statusCode());
            assertEquals(201, call("PUT", "/Marti/api/missions/Sea/subscription?uid=feed-b", basic("bob", "bobpass12"), null)
                    .statusCode());
            HttpResponse<String> link = call("PUT", "/Marti/api/missions/Sea/feed?dataFeedUid=" + uuid
                    + "&filterCotTypes=a-n&creatorUid=feed-b", root, null);
            assertEquals(200, link.statusCode(), link.body());
            assertTrue(link.body().contains("Harbor AIS"));

            try (java.net.Socket feed = new java.net.Socket("127.0.0.1", feedPort)) {
                CotEvent ship = CotEvent.create("ship-1", "a-n-S", 600);
                ship.lat = 47.6;
                ship.lon = -122.4;
                feed.getOutputStream().write(ship.toBytes());
                feed.getOutputStream().flush();
                assertNotNull(b.next("a-n-S", 3000), "mission subscriber gets feed CoT");
                assertNull(a.next("a-n-S", 800), "a Blue user outside the mission does not see a Red feed");
            }
            HttpResponse<String> stats = call("GET", "/Marti/api/datafeeds/stats/" + uuid, root, null);
            assertTrue(stats.body().contains("\"dataFeedMsgCount\":1"), stats.body());
            assertTrue(call("GET", "/Marti/api/datafeeds/" + uuid + "/cots_types", root, null).body().contains("a-n-S"));
            assertTrue(call("GET", "/Marti/api/datafeeds/bounds/48,-123,47,-122", root, null).body().contains(uuid));

            int inPort = freePort();
            HttpResponse<String> input = call("POST", "/Marti/api/inputs", root, "{\"name\":\"extra tcp\",\"protocol\":\"tcp\","
                    + "\"port\":" + inPort + ",\"filtergroup\":[\"Blue\"]}");
            assertEquals(200, input.statusCode(), input.body());
            try (java.net.Socket s = new java.net.Socket("127.0.0.1", inPort)) {
                s.getOutputStream().write(sa("extra-1", "EXTRA").getBytes(StandardCharsets.UTF_8));
                s.getOutputStream().flush();
                assertNotNull(a.next("a-f-G-U-C", "extra-1", 3000), "Blue reader sees what the Blue input sent");
            }
            assertTrue(call("GET", "/Marti/api/inputs", root, null).body().contains("extra tcp"));
            assertEquals(200, call("DELETE", "/Marti/api/inputs/extra%20tcp", root, null).statusCode());
            assertEquals(200, call("DELETE", "/Marti/api/datafeeds/" + uuid, root, null).statusCode());
            assertEquals(200, call("DELETE", "/Marti/api/missions/Sea", root, null).statusCode());

            assertEquals(200, call("PUT", "/Marti/api/inputs/storeForwardChat/enable", root, null).statusCode());
            a.send(chatTo("feed-a", "sf-dave", "meet at the bridge"));
            Thread.sleep(300);
            try (TakClient d = TakClient.tls("bob")) {
                d.send(sa("sf-dave", "DAVE"));
                CotEvent got = d.next("b-t-f", 3000);
                assertNotNull(got, "stored chat is delivered when the recipient connects");
                assertTrue(got.detail.child("remarks").text.contains("bridge"));
            }
            assertEquals(200, call("PUT", "/Marti/api/inputs/storeForwardChat/disable", root, null).statusCode());
        }
    }

    @Test
    void dashboardFeatures() throws Exception {
        String alice = basic("alice", "alicepass1");
        String carol = basic("carol", "carolpass");
        String root = basic("root", "rootpass1");
        try (TakClient a = TakClient.tls("alice"); TakClient b = TakClient.tls("bob");
             TakClient c = TakClient.tls("carol")) {
            a.send(sa("dash-alice", "DASH-A"));
            CotEvent shape = CotEvent.create("dash-shape", "u-d-f", 600);
            shape.lat = 47;
            shape.lon = -122;
            shape.detail.add("link").attr("point", "47.0,-122.0");
            shape.detail.add("link").attr("point", "47.1,-122.1");
            shape.detail.add("strokeColor").attr("value", "-65536");
            a.send(shape.toXmlString());
            assertNotNull(b.next("u-d-f", 3000));

            HttpResponse<String> map = call("GET", "/api/map", alice, null);
            assertEquals(200, map.statusCode());
            assertTrue(map.body().contains("\"dash-alice\""));
            assertTrue(map.body().contains("\"points\":[[47,-122],[47.1,-122.1]]"), map.body());
            assertTrue(map.body().contains("rgba(255,0,0,1.00)"));
            assertTrue(!call("GET", "/api/map", carol, null).body().contains("dash-alice"));

            HttpResponse<String> sent = call("POST", "/api/chat", alice, "{\"text\":\"hello team\"}");
            assertEquals(200, sent.statusCode());
            CotEvent chat = b.next("b-t-f", 3000);
            assertNotNull(chat);
            assertEquals("hello team", chat.detail.child("remarks").text);
            assertEquals("alice", chat.detail.child("__chat").attr("senderCallsign"));
            assertNull(c.next("b-t-f", 500));
            assertTrue(call("GET", "/api/chat", alice, null).body().contains("hello team"));
            assertTrue(!call("GET", "/api/chat", carol, null).body().contains("hello team"));

            HttpResponse<String> found = call("GET", "/api/cot/search?type=a-f&callsign=dash", alice, null);
            assertTrue(found.body().contains("\"dash-alice\""));
            HttpResponse<String> csv = call("GET", "/api/cot/export?format=csv&uid=dash-alice", alice, null);
            assertTrue(csv.body().startsWith("time,uid,callsign,type,lat,lon,hae\n"));
            assertTrue(csv.body().contains("DASH-A"));
            assertTrue(call("GET", "/Marti/KmlMasterSA?secago=300", alice, null).body().contains("<name>DASH-A</name>"));
        }

        HttpResponse<String> made = call("POST", "/api/tokens", root, "{\"name\":\"script\",\"days\":1}");
        assertEquals(200, made.statusCode());
        java.util.Map<String, Object> tok = org.jtak.util.Json.parseObject(made.body());
        String bearer = "Bearer " + tok.get("token");
        assertEquals(200, call("GET", "/api/users", bearer, null).statusCode());
        assertEquals(403, call("POST", "/api/tokens", bearer, "{\"name\":\"x\"}").statusCode());
        assertEquals(204, call("DELETE", "/api/tokens/" + tok.get("id"), root, null).statusCode());
        assertEquals(401, call("GET", "/api/users", bearer, null).statusCode());
        assertEquals(401, call("GET", "/api/users", "Bearer jtak_nope", null).statusCode());

        HttpRequest period = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http + "/Marti/api/repeater/period"))
                .header("Authorization", root).POST(HttpRequest.BodyPublishers.ofString("5")).build();
        assertEquals(200, HttpClient.newHttpClient().send(period, HttpResponse.BodyHandlers.ofString()).statusCode());
        assertTrue(call("GET", "/Marti/api/repeater/period", root, null).body().contains("\"data\":5"));
        assertEquals(5, server.broker.repeaterSeconds());

        assertEquals(200, call("POST", "/api/retention/run", root, null).statusCode());
        assertEquals(200, call("GET", "/api/metrics", root, null).statusCode());
        assertEquals(403, call("GET", "/api/backup", alice, null).statusCode());
        java.nio.file.Files.writeString(org.jtak.AdminRequests.results(server.dataDir).resolve("waiting.json"), "{}");
        HttpResponse<byte[]> backup = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(
                "http://127.0.0.1:" + http + "/api/backup")).header("Authorization", root).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        List<String> entries = zipNames(backup.body());
        assertTrue(entries.contains("config.json"));
        assertTrue(entries.contains("certs/ca-key.pem"));
        assertFalse(entries.contains(org.jtak.store.DataFolderLock.FILE_NAME), "the backup copied the folder lock");
        assertTrue(entries.stream().noneMatch(e -> e.startsWith("admin/")), "the backup copied command line requests");
        assertEquals(400, call("GET", "/api/tiles/google-satellite/30/0/0", alice, null).statusCode());
        assertEquals(404, call("GET", "/api/tiles/elsewhere/1/0/0", alice, null).statusCode());
        assertTrue(call("GET", "/api/basemaps", alice, null).body().contains("\"default\":\"google-satellite\""));
    }

    static String waitFor(java.util.concurrent.Callable<String> probe, String want, long ms) throws Exception {
        long end = System.currentTimeMillis() + ms;
        String last = "";
        while (System.currentTimeMillis() < end) {
            last = probe.call();
            if (last.contains(want)) {
                return last;
            }
            Thread.sleep(200);
        }
        return last;
    }

    @Test
    @Timeout(120)
    void serverPluginRunsBehindTheProxy() throws Exception {
        String root = basic("root", "rootpass1");
        Path dir = server.dataDir.resolve("plugins").resolve("echo");
        Files.createDirectories(dir);
        try (var in = ServerTest.class.getResourceAsStream("/org/jtak/plugin/Echo.java")) {
            Files.write(dir.resolve("Echo.java"), in.readAllBytes());
        }
        Files.writeString(dir.resolve("plugin.json"), """
                {"version": "1.2", "description": "echo test", "http": true, "page": "Echo",
                 "settings": [{"key": "color", "label": "Color", "type": "select", "options": ["red", "blue"], "default": "blue"},
                              {"key": "apiKey", "label": "API key", "type": "secret"}]}
                """);
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        org.jtak.core.ServerPlugins.writeDefs(server.dataDir.resolve("plugins.json"), List.of(new org.jtak.core.ServerPlugins.Def(
                "echo", java, List.of("Echo.java"), "", Map.of(), false, List.of("Blue"), true)));
        server.plugins.reload();
        try {
            String logs = waitFor(() -> call("GET", "/api/server-plugins/echo/logs", root, null).body(), "echo ready", 60_000);
            assertTrue(logs.contains("echo ready"), logs);
            assertEquals(403, call("GET", "/api/server-plugins", alice(), null).statusCode());
            String list = call("GET", "/api/server-plugins", root, null).body();
            assertTrue(list.contains("\"state\":\"running\"") && list.contains("\"version\":\"1.2\""), list);

            HttpResponse<String> r = call("GET", "/plugins/echo/a/b/?x=1", alice(), null);
            assertEquals(200, r.statusCode(), r.body());
            assertTrue(r.body().contains("path=/a/b/?x=1") && r.body().contains("user=alice"), r.body());
            assertTrue(r.body().contains("auth=false") && r.body().contains("token=true") && r.body().contains("alias=true"), r.body());
            assertTrue(r.body().contains("base=/plugins/echo/") && r.body().contains("\"color\":\"blue\""), r.body());
            assertTrue(r.headers().firstValue("set-cookie").isEmpty(), "a plugin must not set the server's cookies");
            HttpResponse<String> anon = call("GET", "/plugins/echo/", null, null);
            assertEquals(401, anon.statusCode());
            assertFalse(anon.body().contains("user="), "an anonymous request reached the plugin");
            assertTrue(call("GET", "/api/plugin-pages", alice(), null).body().contains("\"page\":\"Echo\""));

            String token = Files.readString(dir.resolve(".token")).strip();
            assertEquals("plugin-echo", server.tokens.userFor(token));
            WsClient.open("/api/plugins/intercept", "Bearer " + token, new WsClient()).abort();

            assertEquals(403, call("PUT", "/api/server-plugins/echo", root, "{\"command\":\"/bin/sh\"}").statusCode());
            assertEquals(403, call("DELETE", "/api/server-plugins/echo", root, null).statusCode());
            assertEquals(400, call("PUT", "/api/server-plugins/echo/settings", root, "{\"color\":\"green\"}").statusCode());
            assertEquals(400, call("PUT", "/api/server-plugins/echo/settings", root, "{\"nope\":\"1\"}").statusCode());
            assertEquals(200, call("PUT", "/api/server-plugins/echo/settings", root, "{\"color\":\"red\",\"apiKey\":\"s3cret\"}").statusCode());
            list = call("GET", "/api/server-plugins", root, null).body();
            assertFalse(list.contains("s3cret"), "secret settings must be masked");
            String red =
                    waitFor(
                            () -> {
                                HttpResponse<String> x =
                                        call("GET", "/plugins/echo/", alice(), null);
                                return x.statusCode() + " " + x.body();
                            },
                            "\"color\":\"red\"",
                            60_000);
            assertTrue(red.contains("\"apiKey\":\"s3cret\""), red);

            String marti = call("GET", "/Marti/api/plugins/info/all", alice(), null).body();
            assertTrue(marti.contains("\"name\":\"echo\"") && marti.contains("PluginInfo"), marti);

            assertEquals(200, call("POST", "/api/server-plugins/echo/disable", root, null).statusCode());
            assertEquals(404, call("GET", "/plugins/echo/", alice(), null).statusCode());
            assertTrue(call("GET", "/api/server-plugins", root, null).body().contains("\"state\":\"disabled\""));
            assertEquals(200, call("POST", "/api/server-plugins/echo/enable", root, null).statusCode());
            waitFor(() -> call("GET", "/plugins/echo/", alice(), null).body(), "user=alice", 60_000);
        } finally {
            org.jtak.core.ServerPlugins.writeDefs(server.dataDir.resolve("plugins.json"), List.of());
            server.plugins.reload();
        }
        assertNull(server.directory.user("plugin-echo"), "a removed plugin keeps no account");
        assertEquals(404, call("GET", "/plugins/echo/", alice(), null).statusCode());
    }

    @Test
    void atakPluginRepository() throws Exception {
        String root = basic("root", "rootpass1");
        byte[] apk = "not really an apk".getBytes(StandardCharsets.UTF_8);
        HttpResponse<String> up = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http
                + "/api/plugins?package=com.example.tool&name=Tool,%20Pro&version=2.0&atakVersion=5.4.0&file=tool.apk&connection=true"))
                .header("Authorization", root).header("Content-Type", "application/vnd.android.package-archive")
                .POST(HttpRequest.BodyPublishers.ofByteArray(apk)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, up.statusCode(), up.body());
        String id = (String) Json.parseObject(up.body()).get("id");
        try {
            String inf = call("GET", "/api/packages/product.inf", alice(), null).body();
            assertTrue(inf.startsWith("Android,plugin,com.example.tool,Tool; Pro,2.0,1,tool.apk,"), inf);
            assertEquals(13, inf.strip().split(",", -1).length, "ATAK splits product.inf on every comma");
            assertTrue(call("GET", "/api/packages/5.4.0/product.inf", alice(), null).body().contains("com.example.tool"));
            assertEquals("5.4.0\n", call("GET", "/api/packages/repositories.inf", alice(), null).body());
            HttpResponse<byte[]> z = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http
                    + "/api/packages/product.infz")).header("Authorization", alice()).build(), HttpResponse.BodyHandlers.ofByteArray());
            try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(z.body()))) {
                assertEquals("product.inf", zin.getNextEntry().getName());
                assertTrue(new String(zin.readAllBytes(), StandardCharsets.UTF_8).contains("com.example.tool"));
            }
            assertEquals("not really an apk", call("GET", "/api/packages/tool.apk", alice(), null).body());
            assertEquals("not really an apk", call("GET", "/api/packages/5.4.0/tool.apk", alice(), null).body());
            assertEquals(401, call("GET", "/api/packages/tcp", null, null).statusCode());
            HttpResponse<byte[]> prof = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http
                    + "/Marti/api/device/profile/connection")).header("Authorization", alice()).build(), HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, prof.statusCode());
            boolean hasApk = false;
            try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(prof.body()))) {
                for (var e = zin.getNextEntry(); e != null; e = zin.getNextEntry()) {
                    hasApk |= e.getName().equals("apks/tool.apk");
                }
            }
            assertTrue(hasApk, "the connection profile does not carry the marked plugin");
            assertEquals(403, call("DELETE", "/api/plugins/" + id, alice(), null).statusCode());
        } finally {
            assertEquals(200, call("DELETE", "/api/plugins/" + id, root, null).statusCode());
        }
        assertEquals(404, call("GET", "/api/packages/tool.apk", alice(), null).statusCode());
    }

    @Test
    @Timeout(60)
    void interceptorDropsAndRewritesMessages() throws Exception {
        WsClient l = new WsClient();
        assertThrows(Exception.class, () -> WsClient.open("/api/plugins/intercept", alice(), new WsClient()));
        java.net.http.WebSocket ws = WsClient.open("/api/plugins/intercept?types=a-f-G&timeoutMs=3000", basic("root", "rootpass1"), l);
        Thread answer = Thread.ofVirtual().start(() -> {
            try {
                while (true) {
                    Object o = l.got.take();
                    Map<String, Object> m = Json.parseObject((String) o);
                    String xml = (String) m.get("xml");
                    String reply = xml.contains("INT-DROP") ? Json.write(Json.map("id", m.get("id"), "action", "drop"))
                            : Json.write(Json.map("id", m.get("id"), "action", "replace", "xml", xml.replace("INTKEEP", "CHANGED")));
                    ws.sendText(reply, true).get(5, TimeUnit.SECONDS);
                }
            } catch (Exception e) {
                Thread.currentThread().interrupt();
            }
        });
        try (TakClient a = TakClient.tls("alice"); TakClient b = TakClient.tls("bob")) {
            assertNotNull(a.next("t-x-takp-v", 5000));
            assertNotNull(b.next("t-x-takp-v", 5000));
            b.send(sa("INT-DROP", "INTDROP"));
            b.send(sa("INT-KEEP", "INTKEEP"));
            CotEvent got = null;
            long end = System.currentTimeMillis() + 15000;
            while (got == null && System.currentTimeMillis() < end) {
                CotEvent e = a.next("a-f-G-U-C", 1000);
                assertTrue(e == null || !e.uid.equals("INT-DROP"), "a dropped event was delivered");
                if (e != null && e.uid.equals("INT-KEEP")) {
                    got = e;
                }
            }
            assertNotNull(got, "the rewritten event did not arrive");
            assertEquals("CHANGED", got.callsign());
        } finally {
            ws.abort();
            answer.interrupt();
        }
    }

    @Test
    void restApiForObjectsUsersCertificatesAndFiles() throws Exception {
        String alice = basic("alice", "alicepass1");
        String carol = basic("carol", "carolpass");
        String root = basic("root", "rootpass1");
        String png =
                Base64.getEncoder()
                        .encodeToString(
                                new byte[] {
                                    (byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 0, 0, 0, 13
                                });
        long now = System.currentTimeMillis();
        String t0 = java.time.Instant.ofEpochMilli(now).toString();
        String t1 = java.time.Instant.ofEpochMilli(now + 600_000).toString();
        String body = "<event version=\"2.0\" uid=\"rest-1\" type=\"a-h-G\" how=\"h-g-i-g-o\" time=\"" + t0 + "\" start=\"" + t0
                + "\" stale=\"" + t1 + "\"><point lat=\"1.5\" lon=\"2.5\" hae=\"0\" ce=\"9\" le=\"9\"/><detail>"
                + "<contact callsign=\"Hostile\"/><image>" + png + "</image></detail></event>"
                + "<event version=\"2.0\" uid=\"rest-2\" type=\"a-h-G\" how=\"h-g-i-g-o\" time=\"" + t0 + "\" start=\"" + t0
                + "\" stale=\"" + t1 + "\"><point lat=\"1.6\" lon=\"2.6\" hae=\"0\" ce=\"9\" le=\"9\"/><detail/></event>";
        HttpResponse<String> posted = call("POST", "/api/cot", alice, body);
        assertEquals(200, posted.statusCode(), posted.body());
        assertTrue(posted.body().contains("\"published\":2"), posted.body());
        assertTrue(call("GET", "/api/cot/latest?type=a-h", alice, null).body().contains("\"rest-1\""));
        assertTrue(!call("GET", "/api/cot/latest?type=a-h", carol, null).body().contains("rest-1"), "another group saw the object");
        assertTrue(call("GET", "/api/cot/latest?uid=rest-1", alice, null).body().contains("\"image\":true"));
        HttpResponse<String> img = call("GET", "/api/cot/rest-1/image", alice, null);
        assertEquals(200, img.statusCode());
        assertEquals("image/png", img.headers().firstValue("content-type").orElse(""));
        assertEquals(404, call("GET", "/api/cot/rest-2/image", alice, null).statusCode());
        assertTrue(call("GET", "/api/cot/history?uid=rest-2&secago=600", alice, null).body().contains("\"rest-2\""));
        assertTrue(call("GET", "/api/cot/history?uid=rest-2&secago=600&format=xml", alice, null).body().startsWith("<?xml"));
        assertTrue(call("GET", "/api/kml?uid=rest-1", alice, null).body().contains("<kml"));

        HttpResponse<String> rep = call("POST", "/api/repeated/rest-2", root, null);
        assertEquals(200, rep.statusCode(), rep.body());
        assertTrue(call("GET", "/api/repeated", root, null).body().contains("\"rest-2\""));
        assertEquals(403, call("GET", "/api/repeated", alice, null).statusCode());
        assertEquals(204, call("DELETE", "/api/repeated/rest-2", root, null).statusCode());
        assertEquals(404, call("DELETE", "/api/repeated/rest-2", root, null).statusCode());
        assertEquals(200, call("DELETE", "/api/cot/rest-2", alice, null).statusCode());

        assertTrue(call("GET", "/api/users/bob", root, null).body().contains("\"name\":\"bob\""));
        assertEquals(404, call("GET", "/api/users/nobody", root, null).statusCode());
        assertEquals(200, call("GET", "/api/users/export", root, null).statusCode());
        HttpResponse<String> upd = call("PUT", "/api/users/bob", root, "{\"in\":[\"Blue\",\"Green\"]}");
        assertEquals(200, upd.statusCode(), upd.body());
        assertEquals(List.of("Blue", "Green"), server.directory.user("bob").inGroups());
        assertEquals(400, call("PUT", "/api/users/root", root, "{\"admin\":false}").statusCode());
        assertTrue(call("POST", "/api/users/bob/revoke", root, null).body().contains("\"revoked\""));
        assertEquals(404, call("POST", "/api/users/nobody-here/revoke", root, null).statusCode());
        assertTrue(call("GET", "/api/certs/revocation", root, null).body().contains("\"crls\""));
        assertTrue(call("GET", "/api/settings", root, null).body().contains("\"ports\""));

        java.math.BigInteger before = server.serverCert().getSerialNumber();
        HttpResponse<String> renew = call("POST", "/api/certs/server/renew", root, null);
        assertEquals(200, renew.statusCode(), renew.body());
        assertTrue(!before.equals(server.serverCert().getSerialNumber()), "the server certificate was not replaced");
        javax.net.ssl.SSLContext trust =
                Tls.context(
                        server.ca.issueClient("probe", Duration.ofDays(1)).key(),
                        new X509Certificate[] {
                            server.ca.issueClient("probe", Duration.ofDays(1)).cert()
                        },
                        List.of(server.ca.cert()));
        try (javax.net.ssl.SSLSocket ss = (javax.net.ssl.SSLSocket) trust.getSocketFactory().createSocket("127.0.0.1", https)) {
            ss.startHandshake();
            X509Certificate served = (X509Certificate) ss.getSession().getPeerCertificates()[0];
            assertEquals(server.serverCert().getSerialNumber(), served.getSerialNumber(), "the HTTPS listener kept the old certificate");
        }

        HttpResponse<String> up = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + http + "/api/files?name=orders.zip&keywords=ops"))
                .header("Authorization", alice).header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofString("zipdata")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, up.statusCode(), up.body());
        assertTrue(up.body().contains("missionpackage"), up.body());
        String uid = up.body().replaceFirst(".*\"uid\":\"([^\"]+)\".*", "$1");
        assertEquals(200, call("PUT", "/api/files/" + uid, alice, "{\"keywords\":[\"ops\",\"final\"]}").statusCode());
        assertEquals(404, call("PUT", "/api/files/" + uid, carol, "{\"keywords\":[]}").statusCode());
        assertEquals("zipdata", call("GET", "/api/files/" + uid + "/download", alice, null).body());
        assertEquals(404, call("GET", "/api/files/" + uid + "/download", carol, null).statusCode());
        HttpResponse<String> shared = call("POST", "/api/files/" + uid + "/share", alice, "{\"to\":[\"Someone\"]}");
        assertTrue(shared.body().contains("/Marti/sync/content?hash="), shared.statusCode() + " " + shared.body());
    }

    static HttpResponse<byte[]> bytes(String path, String auth) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http + path))
                .header("Authorization", auth).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    static java.util.Map<String, String> unzip(byte[] zip) throws Exception {
        java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
        try (java.util.zip.ZipInputStream z = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(zip))) {
            for (java.util.zip.ZipEntry e; (e = z.getNextEntry()) != null; ) {
                out.put(e.getName(), new String(z.readAllBytes(), StandardCharsets.ISO_8859_1));
            }
        }
        return out;
    }

    @Test
    void dashboardApiMarkersQrEnrollmentProfilesAndPackages() throws Exception {
        String alice = basic("alice", "alicepass1");
        String root = basic("root", "rootpass1");
        HttpResponse<String> mk = call("POST", "/api/markers", alice, "{\"name\":\"Rally\",\"lat\":10.5,\"lon\":20.25}");
        assertEquals(200, mk.statusCode(), mk.body());
        String uid = mk.body().replaceFirst(".*\"uid\":\"([^\"]+)\".*", "$1");
        assertEquals(400, call("POST", "/api/markers", alice, "{\"lat\":91,\"lon\":0}").statusCode());
        long deadline = System.currentTimeMillis() + 5000;
        while (server.history.latest(uid) == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertEquals("Rally", server.history.latest(uid).event().callsign());

        HttpResponse<byte[]> png = bytes("/api/qr?format=png&data=hello", alice);
        assertEquals(200, png.statusCode());
        java.awt.image.BufferedImage img = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(png.body()));
        assertTrue(img != null && img.getWidth() == img.getHeight() && img.getWidth() > 100, "the QR PNG did not decode");
        assertEquals(-1, img.getRGB(0, 0), "the quiet zone is not white");
        assertTrue(call("GET", "/api/qr?data=hello", alice, null).body().startsWith("<svg"));

        HttpResponse<String> en = call("POST", "/api/connect/enroll", alice, "{}");
        assertEquals(200, en.statusCode(), en.body());
        assertTrue(en.body().contains("tak://com.atakmap.app/enroll") && en.body().contains("atakQR"), en.body());
        assertEquals(403, call("POST", "/api/connect/enroll", alice, "{\"user\":\"bob\"}").statusCode());

        assertEquals(400, call("POST", "/api/profiles", root, "{\"kind\":\"pref\"}").statusCode());
        HttpResponse<String> item = call("POST", "/api/profiles", root,
                "{\"kind\":\"pref\",\"key\":\"locationCallsign\",\"value\":\"BLUE-1\",\"enrollment\":true,\"group\":\"Blue\"}");
        assertEquals(200, item.statusCode(), item.body());
        call("POST", "/api/profiles", root, "{\"kind\":\"pref\",\"key\":\"redOnly\",\"value\":\"x\",\"enrollment\":true,\"group\":\"Red\"}");
        java.util.Map<String, String> prof = unzip(bytes("/Marti/api/tls/profile/enrollment", alice).body());
        String pref = prof.getOrDefault("prefs/server-settings.pref", "");
        assertTrue(pref.contains("locationCallsign") && pref.contains("BLUE-1"), prof.keySet().toString());
        assertTrue(!pref.contains("redOnly"), "a Red group setting reached a Blue user");
        String id = item.body().replaceFirst(".*\"id\":\"([^\"]+)\".*", "$1");
        assertEquals(200, call("DELETE", "/api/profiles/" + id, root, null).statusCode());
        assertTrue(!call("GET", "/api/profiles", root, null).body().contains("BLUE-1"));

        HttpResponse<byte[]> pkg = bytes("/api/package?type=cert", alice);
        assertEquals(200, pkg.statusCode());
        assertTrue(unzip(pkg.body()).keySet().stream().anyMatch(n -> n.endsWith(".p12")));
        assertEquals(403, bytes("/api/package?type=cert&user=bob", alice).statusCode());

        java.util.concurrent.LinkedBlockingQueue<String> logs = new java.util.concurrent.LinkedBlockingQueue<>();
        java.net.http.WebSocket ws =
                HttpClient.newHttpClient()
                        .newWebSocketBuilder()
                        .header("Authorization", root)
                        .buildAsync(
                                URI.create("ws://127.0.0.1:" + http + "/api/logs/stream"),
                                new java.net.http.WebSocket.Listener() {
                                    @Override
                                    public java.util.concurrent.CompletionStage<?> onText(
                                            java.net.http.WebSocket w,
                                            CharSequence data,
                                            boolean last) {
                                        logs.add(data.toString());
                                        w.request(1);
                                        return null;
                                    }
                                })
                        .get(5, java.util.concurrent.TimeUnit.SECONDS);
        Thread.sleep(700);
        bytes("/api/package?type=tcp", alice);
        String line = logs.poll(5, java.util.concurrent.TimeUnit.SECONDS);
        while (line != null && !line.contains("connection package tcp")) {
            line = logs.poll(5, java.util.concurrent.TimeUnit.SECONDS);
        }
        assertTrue(line != null, "the log stream did not deliver the new log line");
        ws.abort();

        assertEquals(200, call("DELETE", "/api/devices/" + uid, root, null).statusCode());
        assertEquals(null, server.history.latest(uid));
        assertTrue(call("GET", "/locate", null, null).body().contains("Send my location"));
        assertTrue(call("GET", "/api/performance", root, null).body().contains("\"system\""));
        assertEquals(200, call("GET", "/Marti/files/api/config", alice, null).statusCode());
        assertEquals(200, call("POST", "/api/login", null, "{\"username\":\"alice\",\"password\":\"alicepass1\"}").statusCode());
        assertEquals(403, call("PUT", "/api/me/password", alice, "{\"current\":\"wrong\",\"password\":\"Newpass123\"}").statusCode());
    }

    @Test
    void dashboardMissionApi() throws Exception {
        String alice = basic("alice", "alicepass1");
        String bob = basic("bob", "bobpass12");
        String carol = basic("carol", "carolpass");
        HttpResponse<String> made = call("POST", "/api/missions", alice,
                "{\"name\":\"Dash Op\",\"description\":\"from the dashboard\",\"groups\":[\"Blue\"],\"inviteOnly\":false}");
        assertEquals(200, made.statusCode(), made.body());
        assertTrue(made.body().contains("from the dashboard"), made.body());
        assertEquals(409, call("POST", "/api/missions", alice, "{\"name\":\"Dash Op\"}").statusCode());
        assertEquals(403, call("POST", "/api/missions", alice, "{\"name\":\"Red Op\",\"groups\":[\"Red\"]}").statusCode());
        assertTrue(call("GET", "/api/missions", alice, null).body().contains("\"subscribers\""));
        assertTrue(!call("GET", "/api/missions", carol, null).body().contains("Dash Op"), "another group saw the mission");
        HttpResponse<String> one = call("GET", "/api/missions/Dash%20Op", alice, null);
        assertTrue(one.body().contains("\"subscriptions\"") && one.body().contains("CREATE_MISSION"), one.body());
        assertEquals(404, call("GET", "/api/missions/Dash%20Op", carol, null).statusCode());
        assertEquals(403, call("DELETE", "/api/missions/Dash%20Op", bob, null).statusCode());
        assertEquals(200, call("DELETE", "/api/missions/Dash%20Op", alice, null).statusCode());
        assertEquals(null, server.missions.get("Dash Op"));
    }

    @Test
    void dashboardVideoFeedsListShareAndDelete() throws Exception {
        String root = basic("root", "rootpass1");
        String carol = basic("carol", "carolpass");
        HttpResponse<String> made = call("POST", "/api/video", root,
                "{\"alias\":\"Gate cam\",\"url\":\"rtsp://10.1.2.3:554/gate\",\"groups\":[\"__ANON__\"],\"latitude\":\"10.5\",\"longitude\":\"20.5\"}");
        assertEquals(200, made.statusCode(), made.body());
        String uid = made.body().replaceFirst("^\\{\"uuid\":\"([^\"]+)\".*", "$1");
        assertTrue(call("GET", "/api/video", root, null).body().contains("rtsp://10.1.2.3:554/gate"));
        assertTrue(!call("GET", "/api/video", carol, null).body().contains("gate"), "another group saw the feed");
        assertEquals(400, call("POST", "/api/video", root, "{\"url\":\"file:///etc/passwd\"}").statusCode());
        try (FederationTest.Tak tak = new FederationTest.Tak(tcp)) {
            Thread.sleep(300);
            assertEquals(200, call("POST", "/api/video/" + uid + "/share", root, null).statusCode());
            org.jtak.cot.CotEvent e = tak.next("b-i-v", uid, 5000);
            assertNotNull(e, "the shared feed never reached a client");
            assertEquals("rtsp://10.1.2.3:554/gate", e.detail.child("__video").attr("url"));
            assertEquals(10.5, e.lat, 1e-9);
        }
        assertEquals(200, call("DELETE", "/api/video/" + uid, root, null).statusCode());
        assertTrue(!call("GET", "/api/video", root, null).body().contains("gate"));
    }
}
