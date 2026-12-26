package org.jtak;

import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.RED;
import static org.jtak.LiveServer.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Saving, changing and sharing video feeds through the new and the older pages. */
class VideoPagesTest {
    private static final String PAGE = "/Marti/api/video";
    private static LiveServer live;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> { });
    }

    @AfterAll
    static void stop() {
        live.close();
    }

    private static Map<String, Object> video(String uuid, String alias, String url) {
        return Json.map("uuid", uuid, "alias", alias, "feeds", List.of(Json.map("url", url)));
    }

    private static int form(String who, String path, String body) throws Exception {
        HttpRequest r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + live.config.httpPort + path)).header("Authorization", ServerTest.basic(who, LiveServer.PASSWORD))
                .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return HttpClient.newHttpClient().send(r, HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    @Test
    void onlyTheOwnerChangesAVideo() throws Exception {
        live.addUser("bea", false, "Blue");
        String two = json("videoConnections", List.of(video("cam-1", "Gate", "rtsp://10.0.0.1/gate"), video("", "Roof", "https://10.0.0.1/roof.m3u8")));
        live.expect(200, BLUE, "POST", PAGE, two);
        live.get("bea", PAGE, "\"alias\":\"Gate\"", "\"alias\":\"Roof\"", "\"owner\":\"blair\"");
        live.get(RED, PAGE, "!Gate");
        String changed = Json.write(video("other-id", "Front gate", "rtsp://10.0.0.1/front"));
        live.expect(403, "bea", "PUT", PAGE + "/cam-1", changed);
        live.expect(403, "bea", "POST", PAGE, Json.write(video("cam-1", "Mine now", "rtsp://10.0.0.9/x")));
        live.expect(404, RED, "PUT", PAGE + "/cam-1", changed);
        live.expect(400, BLUE, "PUT", PAGE + "/cam-1", Json.write(video("", "Gate", "gopher://x")));
        live.expect(200, BLUE, "PUT", PAGE + "/cam-1", changed);
        live.get("bea", PAGE + "/cam-1", "Front gate", "\"uuid\":\"cam-1\"", "\"owner\":\"blair\"", "\"Blue\"");
        live.expect(403, "bea", "DELETE", "/Marti/vcm?id=cam-1", null);
        live.expect(200, BLUE, "DELETE", "/Marti/vcm?id=cam-1", null);
        live.expect(404, BLUE, "GET", PAGE + "/cam-1", null);
    }

    @Test
    void unusableVideosAreExplained() throws Exception {
        live.expect(400, BLUE, "POST", PAGE, "[]", "expected a video connection");
        live.expect(400, BLUE, "POST", PAGE, json("alias", ""), "alias");
        live.expect(400, BLUE, "POST", PAGE, json("alias", "Many", "feeds", Collections.nCopies(101, Json.map("url", "rtsp://x/y"))), "at most 100 feeds");
        live.expect(400, BLUE, "POST", "/Marti/vcm", "<feed", "invalid XML");
        live.expect(200, BLUE, "POST", "/Marti/vcm", "<nothing/>");
        live.expect(400, BLUE, "POST", "/api/video", json("alias", "No address"), "a stream URL is required");
        live.expect(400, BLUE, "POST", "/api/video", json("url", "gopher://x"), "each feed needs a url");
        live.expect(403, BLUE, "POST", "/api/video", json("url", "rtsp://x/y", "groups", List.of("Red")), "your own groups");
        live.expect(404, BLUE, "POST", "/api/video/none/share", "{}");
    }

    @Test
    void theDashboardNamesAVideoFromItsAddress() throws Exception {
        live.expect(200, BLUE, "POST", "/api/video", json("url", "rtsp://cam.example.org/yard/1"), "\"alias\":\"yard/1\"");
        live.expect(200, BLUE, "POST", "/api/video", json("url", "rtsp://cam.example.org", "groups", List.of("Blue")), "\"alias\":\"cam.example.org\"");
        live.expect(200, ADMIN, "POST", "/api/video", json("url", "rtsp://cam.example.org/red", "groups", List.of("Red")));
        live.get(RED, "/api/video", "cam.example.org/red", "!yard/1");
    }

    @Test
    void olderAppsSaveAndShareFeeds() throws Exception {
        String xml = "<videoConnections><feed><alias>Old cam</alias><protocol>rtsp</protocol><address>10.0.0.4</address><port>PORT</port><path>/live</path></feed></videoConnections>";
        live.expect(200, BLUE, "POST", "/Marti/vcm", xml.replace("PORT", "nonsense"));
        live.expect(200, BLUE, "POST", "/Marti/vcm", xml.replace("PORT", "8554"));
        live.expect(400, BLUE, "POST", "/Marti/vcm", xml.replace("Old cam", "x".repeat(201)), "alias up to 200 characters");
        live.expect(400, BLUE, "POST", "/Marti/vcm", xml.replace(">rtsp<", ">gopher<"), "each feed needs a url");
        List<Map<String, Object>> saved = Json.objects(Json.parseObject(live.get(BLUE, PAGE)), "videoConnections").stream().filter(v -> "Old cam".equals(v.get("alias"))).toList();
        assertEquals(1, saved.size(), "saving the same name twice made two videos");
        String id = Json.str(saved.getFirst(), "uuid", "");
        assertEquals(400, form(BLUE, "/Marti/vcs", "feedId=" + id));
        assertEquals(404, form(RED, "/Marti/vcs", "feedId=" + id + "&contacts=x"));
        live.expect(200, BLUE, "POST", PAGE, json("uuid", "empty", "alias", "Empty"));
        assertEquals(400, form(BLUE, "/Marti/vcs", "feedId=empty&contacts=x"));
        try (ServerTest.TakClient device = live.device(BLUE, "VIDEO-DEVICE", "Watcher"); ServerTest.TakClient stranger = live.device(RED, "VIDEO-STRANGER", "Stranger")) {
            assertEquals(200, form(BLUE, "/Marti/vcs", "feedId=" + id + "&contacts=VIDEO-DEVICE,VIDEO-STRANGER,%7CSomeone+else"));
            assertNotNull(device.next("b-i-v", 5_000), "the shared video never arrived");
            assertEquals(null, stranger.next("b-i-v", 500), "a video was sent to someone who shares no group");
        }
    }

    @Test
    void aSharedVideoOnlyCarriesAPlaceThatExists() throws Exception {
        try (ServerTest.TakClient device = live.device(BLUE, "PLACE-DEVICE", "Placed")) {
            String[][] places = {{"47.5", "-122.5"}, {"NaN", "12"}, {"500", "12"}, {"47", "east"}, {"", ""}};
            for (String[] place : places) {
                String feed = json("uuid", "placed", "alias", "Placed", "feeds",
                        List.of(Json.map("url", "rtsp://10.0.0.1:99999999/a b", "latitude", place[0], "longitude", place[1])));
                live.expect(200, BLUE, "POST", PAGE, feed);
                live.get(BLUE, "/Marti/vcm", "<uid>placed</uid><address/><port>0</port>");
                assertEquals(200, form(BLUE, "/Marti/vcs", "feedId=placed&contacts=PLACE-DEVICE"));
                org.jtak.cot.CotEvent shared = device.next("b-i-v", 5_000);
                boolean isReal = place[0].equals("47.5");
                assertEquals(isReal ? 47.5 : 0, shared.lat, place[0]);
                assertEquals(isReal ? -122.5 : 0, shared.lon, place[1]);
            }
        }
    }

    @Test
    void theTokenPageOnlyKnowsPasswordsAndRefreshTokens() throws Exception {
        live.expect(400, LiveServer.NOBODY, "POST", "/oauth/token?grant_type=magic", "", "unsupported_grant_type");
    }

    @Test
    void anEmptyVideoIsNotSharedWithEveryone() throws Exception {
        live.expect(200, BLUE, "POST", PAGE, json("uuid", "nothing", "alias", "Nothing"));
        live.expect(400, BLUE, "POST", "/api/video/nothing/share", "{}", "the video connection has no feed");
        live.get(BLUE, "/api/video", "\"url\":\"\"");
        live.expect(200, BLUE, "DELETE", "/Marti/vcm?uid=nothing", null);
    }

    private static int legacy(String who, Object... fields) throws Exception {
        StringBuilder form = new StringBuilder();
        for (int i = 0; i < fields.length; i += 2) {
            form.append(i == 0 ? "" : "&").append(fields[i]).append('=').append(java.net.URLEncoder.encode(fields[i + 1].toString(), java.nio.charset.StandardCharsets.UTF_8));
        }
        return form(who, "/Marti/vcu", form.toString());
    }

    private static Map<String, Object> stored(String uuid) {
        return live.server.videoConnections.get(uuid);
    }

    private static String url(String uuid) {
        return Json.str(Json.objects(stored(uuid), "feeds").getFirst(), "url", "");
    }

    @Test
    void olderFormsKeepOwnersNamesAndAddresses() throws Exception {
        assertEquals(200, legacy(BLUE, "uuid", "old-1", "address", "user:pw@2001:db8::1", "port", 554));
        assertEquals("rtsp://user:pw@[2001:db8::1]:554", url("old-1"));
        assertEquals("old-1", stored("old-1").get("alias"), "a feed without a name is called by its id");
        assertEquals(200, legacy(BLUE, "uuid", "old-2", "protocol", "RTP", "path", "/only/path", "alias", "Shared name"));
        assertEquals(400, legacy(BLUE, "uuid", "old-3", "alias", "Nothing to show"));
        assertEquals(403, legacy(RED, "uuid", "old-1", "address", "10.0.0.6"));
        assertEquals(200, legacy(ADMIN, "uuid", "old-1", "address", "10.0.0.7", "path", "live"));
        assertEquals("rtsp://10.0.0.7/live", url("old-1"));
        assertEquals(BLUE, stored("old-1").get("owner"), "an administrator who corrects a video became its owner");
        assertEquals(200, legacy(RED, "address", "10.0.0.8", "alias", "Shared name"));
        assertEquals("rtp:///only/path", url("old-2"), "someone else's video with the same name was replaced");
        String xml = "<feed><address>10.0.0.9</address><port> </port></feed>";
        live.expect(200, BLUE, "POST", "/Marti/vcm", xml);
        assertEquals(1, live.server.videoConnections.values().stream().filter(v -> Json.str(Json.objects(v, "feeds").getFirst(), "address", "").equals("10.0.0.9")).count());
        live.get(BLUE, "/Marti/vcm", "<address>10.0.0.7</address>", "<port>554</port>", "<protocol>rtsp</protocol>");
        live.expect(404, RED, "DELETE", "/Marti/vcm?id=old-1", null);
        live.expect(404, RED, "DELETE", "/Marti/vcm?id=none", null);
        live.expect(200, ADMIN, "DELETE", "/Marti/vcm?id=old-1", null);
    }

    @Test
    void whoeverIsNotSignedInOwnsNothing() throws Exception {
        live.server.videoConnections.put("open", Json.map("uuid", "open", "alias", "Open", "owner", "", "groups", List.of(), "feeds", List.of(Json.map("url", "udp://239.1.1.1"))));
        live.get(LiveServer.NOBODY, "/Marti/vcm", "<uid>open</uid>", "<address>239.1.1.1</address>", "<path/>");
        live.expect(403, LiveServer.NOBODY, "DELETE", "/Marti/vcm?id=open", null, "only the creator");
        live.server.videoConnections.delete("open");
    }

    @Test
    void theDashboardNamesAVideoWithoutAPath() throws Exception {
        live.expect(200, BLUE, "POST", "/api/video", json("url", "rtsp://cam.example.org/"), "\"alias\":\"cam.example.org\"");
        live.expect(200, BLUE, "POST", "/api/video", json("url", "rtsp://not an address"), "\"alias\":\"rtsp://not an address\"");
        live.expect(200, BLUE, "POST", "/api/video", json("url", "udp://_odd_:1"), "\"alias\":\"udp://_odd_:1\"");
        live.expect(200, BLUE, "POST", "/api/video", json("url", "rtsp://cam.example.org/x", "alias", "Named"), "\"alias\":\"Named\"");
        live.expect(404, BLUE, "POST", "/Marti/vcs?feedId=x", "text", "no such video feed");
    }

    @Test
    void anAddressThatIsNoVideoIsRefused() throws Exception {
        live.expect(400, BLUE, "POST", "/api/video", json("url", "mailto:cam@example.org"), "each feed needs a url");
    }

    @Test
    void aVideoIsShownToTheHolderOfACertificate() throws Exception {
        live.expect(200, BLUE, "POST", PAGE, json("uuid", "secured", "alias", "Secured", "feeds", List.of(Json.map("url", "rtsp://10.0.0.1/x"))));
        org.jtak.pki.CertAuthority.Issued own = live.server.ca.issueClient(BLUE, java.time.Duration.ofDays(1));
        live.server.directory.recordCert(own.cert(), BLUE, "", "test");
        javax.net.ssl.SSLContext tls = org.jtak.net.Tls.context(own.key(), new java.security.cert.X509Certificate[] {own.cert()}, List.of(live.server.ca.cert()));
        try (java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder().sslContext(tls).build()) {
            var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create("https://127.0.0.1:" + live.config.httpsPort + PAGE + "/secured")).build();
            var answer = http.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, answer.statusCode(), answer.body());
            assertEquals("Secured", Json.parseObject(answer.body()).get("alias"));
        }
    }

    /** Whoever is not signed in counts as anonymous on the open port, and gets no token either. */
    @Test
    void aSessionThatEndsWhileItAsksForATokenGetsNone() throws Exception {
        var in = live.send(LiveServer.NOBODY, "POST", "/api/login", json("username", BLUE, "password", LiveServer.PASSWORD).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String cookie = in.headers().firstValue("set-cookie").orElse("").split(";")[0];
        java.time.Instant[] times = {java.time.Instant.now(), java.time.Instant.now().plus(java.time.Duration.ofDays(1))};
        java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
        org.jtak.api.ApiTestAccess.clock(live.server.api(), () -> times[Math.min(asked.getAndIncrement(), 1)]);
        try (java.net.http.HttpClient http = java.net.http.HttpClient.newHttpClient()) {
            var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + live.config.httpPort + "/token/access")).header("Cookie", cookie).build();
            var answer = http.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals("401 sign in first", answer.statusCode() + " " + answer.body());
            assertEquals(2, asked.get());
        } finally {
            org.jtak.api.ApiTestAccess.clock(live.server.api(), java.time.InstantSource.system());
        }
    }
}
