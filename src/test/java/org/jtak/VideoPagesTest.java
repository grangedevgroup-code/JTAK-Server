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
        List<Map<String, Object>> saved = Json.objects(Json.parseObject(live.get(BLUE, PAGE)), "videoConnections").stream().filter(v -> "Old cam".equals(v.get("alias"))).toList();
        assertEquals(1, saved.size(), "saving the same name twice made two videos");
        String id = Json.str(saved.getFirst(), "uuid", "");
        assertEquals(400, form(BLUE, "/Marti/vcs", "feedId=" + id));
        assertEquals(404, form(RED, "/Marti/vcs", "feedId=" + id + "&contacts=x"));
        live.expect(200, BLUE, "POST", PAGE, json("uuid", "empty", "alias", "Empty"));
        assertEquals(400, form(BLUE, "/Marti/vcs", "feedId=empty&contacts=x"));
        try (ServerTest.TakClient device = live.device(BLUE, "VIDEO-DEVICE", "Watcher")) {
            assertEquals(200, form(BLUE, "/Marti/vcs", "feedId=" + id + "&contacts=VIDEO-DEVICE,%7CSomeone+else"));
            assertNotNull(device.next("b-i-v", 5_000), "the shared video never arrived");
        }
    }

    @Test
    void theTokenPageOnlyKnowsPasswordsAndRefreshTokens() throws Exception {
        live.expect(400, LiveServer.NOBODY, "POST", "/oauth/token?grant_type=magic", "", "unsupported_grant_type");
    }
}
