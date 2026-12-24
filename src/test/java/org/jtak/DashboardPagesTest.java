package org.jtak;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.RED;
import static org.jtak.LiveServer.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.sun.net.httpserver.HttpServer;

import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class DashboardPagesTest {
    private static final String LINKS = "/api/links";
    private static LiveServer live;
    private static HttpServer releases;

    @BeforeAll
    static void start() throws Exception {
        releases = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        releases.createContext("/", x -> {
            byte[] none = "[]".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, none.length);
            x.getResponseBody().write(none);
            x.close();
        });
        releases.start();
        live = new LiveServer(c -> c.updates = new LinkedHashMap<>(Json.map("url", "http://127.0.0.1:" + releases.getAddress().getPort() + "/")));
    }

    @AfterAll
    static void stop() {
        live.close();
        releases.stop(0);
    }

    private static String code(String answer) {
        return Json.str(Json.parseObject(answer), "code", "");
    }

    @Test
    void statusPagesAreForAdministrators() throws Exception {
        Map<String, String> pages = new LinkedHashMap<>(Map.of("/api/datafeeds", "[", "/api/federation", "\"connections\"", "/api/peers", "[", "/api/feeds", "[",
                "/api/performance", "\"history\"", "/api/letsencrypt", "{", "/api/update", "\"current\":\"test\"", "/api/telegram", "\"running\":false",
                "/api/cluster", "\"enabled\":false", "/api/metrics/cloudwatch", "{"));
        pages.put("/api/meshtastic", "\"enabled\":false");
        for (Map.Entry<String, String> page : pages.entrySet()) {
            live.get(ADMIN, page.getKey(), page.getValue());
            live.expect(403, BLUE, "GET", page.getKey(), null);
        }
        live.expect(404, "", "GET", "/.well-known/acme-challenge/none", null, "no such challenge");
        live.expect(200, ADMIN, "DELETE", "/api/devices/NEVER-SEEN", null, "\"ok\":true");
    }

    @Test
    void serversAreLinkedAndUnlinkedWithCodes() throws Exception {
        live.expect(400, ADMIN, "POST", LINKS + "/invite", json("name", " "), "give the other server a name");
        live.expect(400, ADMIN, "POST", LINKS + "/invite", "x");
        String own = code(live.expect(200, ADMIN, "POST", LINKS + "/invite", json("name", "Partner Team", "groups", List.of("Blue")), "link-partner-team"));
        live.expect(400, ADMIN, "POST", LINKS + "/join", json("code", own), "made on this server");
        for (String bad : List.of("hello", own.substring(0, own.length() / 2), own.substring(0, own.indexOf('.') + 1) + "e30")) {
            live.expect(400, ADMIN, "POST", LINKS + "/join", json("code", bad), "code");
        }
        live.get(ADMIN, LINKS, "link-partner-team");
        try (LiveServer other = new LiveServer(c -> { })) {
            String theirs = code(other.expect(200, ADMIN, "POST", LINKS + "/invite", json("name", "us")));
            live.expect(200, ADMIN, "POST", LINKS + "/join", json("code", theirs, "name", "Far HQ", "groups", List.of("Blue")), "far-hq");
            live.expect(200, ADMIN, "POST", LINKS + "/join", json("code", theirs, "name", "Far HQ"), "far-hq-2");
            live.until(ADMIN, LINKS, "\"connected\"");
            live.expect(200, ADMIN, "DELETE", LINKS + "/far-hq", null, "\"ok\":true");
            live.expect(200, ADMIN, "DELETE", LINKS + "/far-hq-2", null);
        }
        live.expect(200, ADMIN, "DELETE", LINKS + "/link-partner-team", null);
        live.expect(404, ADMIN, "DELETE", LINKS + "/far-hq", null, "no link with that name");
        live.expect(403, BLUE, "POST", LINKS + "/invite", json("name", "mine"));
    }

    @Test
    void servicesThatAreOffSayHowToTurnThemOn() throws Exception {
        live.expect(502, ADMIN, "POST", "/api/telegram", "{}", "turn on the Telegram bridge");
        live.expect(200, ADMIN, "POST", "/api/update/check", "{}", "\"available\":false");
        live.expect(409, ADMIN, "POST", "/api/update/install", "{}", "\"error\"");
        live.expect(400, ADMIN, "POST", "/api/letsencrypt", "{}", "turn on Let's Encrypt first");
        for (String method : List.of("POST", "DELETE")) {
            live.expect(404, ADMIN, method, "/api/video-record/live/none", null, "\"error\"");
        }
        live.expect(404, ADMIN, "DELETE", "/api/video/streams/live/none", null, "no live stream");
        live.expect(404, ADMIN, "DELETE", "/api/video/recordings/live/none.mp4", null, "recording not found");
        live.expect(404, BLUE, "GET", "/api/video/recordings/live/none.mp4", null, "recording not found");
        live.expect(404, BLUE, "GET", "/api/video/live/none", null, "not found");
        live.expect(404, BLUE, "GET", "/api/video/live/live/none/index.m3u8", null, "no live stream");
        live.get(BLUE, "/api/video/recordings", "[]");
    }

    @Test
    void aServerJoinsAndLeavesACluster() throws Exception {
        live.expect(403, "", "GET", "/api/cluster/blob/" + "0".repeat(64), null, "cluster");
        live.expect(403, "", "GET", "/api/cluster/ws", null, "cluster");
        try (LiveServer first = new LiveServer(c -> { }); LiveServer second = new LiveServer(c -> { })) {
            String code = code(first.expect(200, ADMIN, "POST", "/api/cluster/invite", "{}"));
            first.expect(400, ADMIN, "POST", "/api/cluster/join", json("code", code), "made on this server");
            second.expect(400, ADMIN, "POST", "/api/cluster/join", json("code", "hello"), "not a cluster code");
            second.expect(200, ADMIN, "POST", "/api/cluster/join", json("code", code), "Restart JTAK Server to finish", "\"restarting\":false");
            second.get(ADMIN, "/api/cluster", "\"enabled\":true");
            second.expect(200, ADMIN, "POST", "/api/cluster/leave", "{}", "\"ok\":true");
            second.get(ADMIN, "/api/cluster", "\"enabled\":false");
        }
    }

    @Test
    void enrollmentCodesAndQrPicturesAreChecked() throws Exception {
        String enroll = "/api/connect/enroll";
        live.expect(200, BLUE, "POST", enroll, "", "\"user\":\"blair\"", "atakQR", "itakQR");
        live.expect(403, BLUE, "POST", enroll, json("user", RED), "only create enrollment codes for yourself");
        live.expect(404, ADMIN, "POST", enroll, json("user", "nobody"), "no such user");
        live.expect(400, ADMIN, "POST", enroll, json("user", RED, "host", "bad host/"), "\"error\"");
        for (int hours : new int[] {-1, 1_000_000}) {
            String expires = Json.str(Json.parseObject(live.expect(200, ADMIN, "POST", enroll, json("user", RED, "hours", hours))), "expires", "");
            java.time.Duration left = java.time.Duration.between(java.time.Instant.now(), java.time.Instant.parse(expires));
            assertTrue(left.toHours() >= 23 && left.toHours() <= 24, left.toString());
        }
        live.expect(400, BLUE, "GET", "/api/qr", null, "data parameter is required");
        live.expect(400, BLUE, "GET", "/api/qr?data=" + "x".repeat(2001), null);
        live.get(BLUE, "/api/qr?data=hello", "<svg");
        assertEquals('P', live.send(BLUE, "GET", "/api/qr?data=hello&format=png", null).body()[1]);
    }
}
