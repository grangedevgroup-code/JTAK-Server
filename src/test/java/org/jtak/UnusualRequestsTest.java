package org.jtak;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.RED;
import static org.jtak.LiveServer.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Requests an app or person can send that are unusual, incomplete or wrong, and what the server makes of them. */
class UnusualRequestsTest {
    private static final String FEEDS = "/Marti/api/datafeeds";
    private static final String INPUTS = "/Marti/api/inputs";
    private static final String PROFILES = "/Marti/api/device/profile";
    private static final int ARRIVAL_MS = 5000;
    private static final int ONE_MEGABYTE = 1 << 20;
    private static LiveServer live;
    private static String chief;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> {
            c.maxUploadMB = 1;
            c.voice = Json.map("enabled", false);
        });
        chief = live.token(ADMIN);
    }

    @AfterAll
    static void stop() {
        live.close();
    }

    @Test
    void callsAndVoiceSayWhenTheyAreOff() throws Exception {
        live.expect(404, chief, "DELETE", "/api/voice/users/abc", null, "No voice user has that session");
        live.expect(404, chief, "DELETE", "/api/voice/users/5", null, "voice server is off");
        live.server.changeConfig(c -> c.calls.put("disabled", true));
        live.expect(404, BLUE, "GET", "/api/calls/ws", null, "Calls are turned off");
        live.server.changeConfig(c -> c.calls.remove("disabled"));
    }

    @Test
    void aNewFeedNeverReplacesAnother() throws Exception {
        String first = json("name", "Radar", "uuid", "feed-1", "type", "API", "filterGroups", List.of("Blue"));
        live.expect(200, chief, "POST", FEEDS, first);
        for (String type : List.of("API", "Plugin", "Federation", "Predicate")) {
            live.expect(400, chief, "POST", FEEDS, json("name", "Copy", "uuid", "feed-1", "type", type), "already uses that name or id");
            live.expect(400, chief, "POST", FEEDS, json("name", "radar", "type", type), "already exists");
            live.expect(400, chief, "POST", FEEDS, json("name", "Bad group", "type", type, "filterGroups", List.of("a\u0001b")), "invalid group name");
        }
        live.expect(400, chief, "POST", FEEDS + "/predicate", json("name", "Radar"), "already uses that name or id");
        live.expect(400, chief, "POST", FEEDS + "/predicate", json("name", " "), "with a name");
        live.expect(200, chief, "PUT", FEEDS + "/Radar", json("tags", List.of("air", "air")), "\"tags\":[\"air\"]");
        live.get(BLUE, FEEDS + "/feed-1", "Radar", "!Copy");
        live.get(RED, FEEDS, "!Radar");
    }

    @Test
    void theDashboardShowsWhichFeedsAreSwitchedOff() throws Exception {
        for (boolean on : List.of(true, false)) {
            live.expect(200, chief, "POST", FEEDS, json("name", "Switch " + on, "type", "API", "enabled", on));
            live.get(chief, "/api/feeds", "\"name\":\"Switch " + on + "\",\"type\":\"API\",\"enabled\":" + on);
        }
    }

    @Test
    void aPredicateFeedIsKeptAndChanged() throws Exception {
        String made = live.expect(200, chief, "POST", FEEDS + "/predicate",
                json("name", "Only air", "uuid", "pred-1", "predicateLang", "xpath", "predicate", "/event", "authType", "x_509"), "\"auth\":\"X_509\"", "\"authRequired\":true");
        assertFalse(made.contains("\"port\""), made);
        live.expect(200, chief, "PUT", FEEDS + "/predicate", json("name", "Only air", "uuid", "pred-1", "predicate", "/other"), "/other", "xpath");
        live.get(BLUE, FEEDS + "/predicate/pred-1", "/other");
        live.get(chief, INPUTS, "!Only air");
        live.expect(404, chief, "GET", FEEDS + "/predicate/feed-none", null, "no such predicate feed");
        live.expect(200, chief, "POST", FEEDS, json("name", "Plain", "uuid", "plain-1", "type", "API"));
        live.expect(404, chief, "GET", FEEDS + "/predicate/plain-1", null, "no such predicate feed");
        live.expect(200, chief, "DELETE", FEEDS + "/predicate/pred-1", null);
        live.expect(404, chief, "DELETE", FEEDS + "/predicate/pred-1", null);
    }

    @Test
    void inputsShowTheirKindAndWhyTheyFail() throws Exception {
        // macOS only refuses a port that is taken at the very address the server wants.
        InetAddress local = InetAddress.getLoopbackAddress();
        try (ServerSocket taken = new ServerSocket(0, 1, local); ServerSocket other = new ServerSocket(0, 1, local)) {
            live.expect(200, chief, "POST", INPUTS, json("name", "busy", "port", taken.getLocalPort()));
            live.until(chief, INPUTS + "/busy", "\"error\"");
            live.expect(200, chief, "POST", FEEDS, json("name", "busy feed", "port", ServerTest.freePort(), "auth", "X509"), "\"auth\":\"X_509\"", "\"protocol\":\"tls\"");
            for (String secure : List.of("ssl", "tls")) {
                live.expect(200, chief, "PUT", FEEDS + "/busy%20feed", json("protocol", secure, "auth", "x_509"), "\"protocol\":\"" + secure + "\"", "\"auth\":\"X_509\"");
            }
            live.expect(200, chief, "POST", FEEDS, json("name", "blocked", "protocol", "tcp", "port", other.getLocalPort()));
            live.until(chief, FEEDS + "/blocked", "\"error\"");
        }
        live.get(chief, INPUTS, "busy feed", "\"dataFeedUuid\"");
        live.get(chief, INPUTS + "?excludeDataFeeds=true", "!busy feed", "\"id\":\"busy\"");
        live.server.config().allowAnonymous = false;
        live.get(chief, INPUTS + "/stdtcp", "\"auth\":\"FILE\"");
        int before = live.server.config().tcpPort;
        live.server.config().tcpPort = 0;
        live.server.config().allowAnonymous = true;
        live.expect(404, chief, "GET", INPUTS + "/stdtcp", null, "no such input");
        live.server.config().tcpPort = before;
        live.get(chief, INPUTS + "/stdtcp", "\"auth\":\"ANONYMOUS\"");
        live.expect(400, chief, "POST", INPUTS, "[]", "expected an input");
        for (String name : List.of("busy", "busy feed", "blocked")) {
            live.expect(200, chief, "DELETE", (name.equals("busy") ? INPUTS : FEEDS) + "/" + name.replace(" ", "%20"), null);
        }
    }

    private static byte[] get(String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + live.config.httpPort + path)).header("Authorization", "Bearer " + chief);
        if (headers.length > 0) {
            b.headers(headers);
        }
        HttpResponse<byte[]> r = HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, r.statusCode(), path);
        return r.body();
    }

    // A position report, which is what the map pages keep for each device.
    private static String position(String uid, String type, double lat, double lon) {
        return LiveServer.event(uid, type, lat, lon).replace("<contact ", "<contact endpoint=\"*:-1:stcp\" ");
    }

    @Test
    void positionsOffTheGlobeStayOutOfMapFiles() throws Exception {
        try (ServerTest.TakClient device = live.device(BLUE, "KML-DEVICE", "Mapper")) {
            device.send(position("KML-NAMELESS", "a-h-G", 11, 12).replace("callsign=\"KML-NAMELESS-call\"", ""));
            device.send(position("KML-FAR", "a-f-G-U-C", 11, 500));
            device.send(position("KML-HIGH", "a-f-G-U-C", 95, 12));
            device.send(position("KML-ZERO", "a-n-G", 0, 0));
            device.send(position("KML-ON-EQUATOR", "a-n-G", 0, 12));
            device.send(position("KML-ABOVE", "a-n-G", 13, 14).replace("hae=\"9999999.0\"", "hae=\"250.5\""));
            device.send(position("KML-LAST", "a-s-G", 11, 12));
            for (String page : List.of("/Marti/LatestKML", "/Marti/TracksKML", "/Marti/KmlMasterSA?secago=600")) {
                String kml = live.until(chief, page, "KML-LAST");
                assertFalse(kml.contains("KML-FAR") || kml.contains("KML-HIGH") || kml.contains("500.0"), page + " shows a place that does not exist: " + kml);
            }
            live.get(chief, "/Marti/LatestKML", "<name>KML-NAMELESS</name>", "12.0,11.0,0", "ff0000ff", "ff00ff00", "!KML-ZERO", "KML-ON-EQUATOR",
                    "http://127.0.0.1:" + live.config.httpPort + "/Marti/api/iconimage");
            live.get(chief, "/Marti/KmlMasterSA?secago=600", "<coordinates>14.0,13.0,250.5</coordinates>", "<coordinates>12.0,11.0,0");
            live.get(chief, "/Marti/LatestKML?secago=1&cotType=a-h*", "!KML-LAST");
            live.expect(400, chief, "GET", "/Marti/LatestKML?secago=soon", null, "secago");
        }
    }

    @Test
    void oneEventComesAsXmlOrJson() throws Exception {
        try (ServerTest.TakClient device = live.device(BLUE, "COT-DEVICE", "Reader")) {
            device.send(LiveServer.event("COT-1", "a-n-G", 5, 6).replace("</detail>", "<remarks>seen</remarks></detail>"));
            live.until(chief, "/Marti/GetCotData?uid=COT-DEVICE", "\"remarks\":\"\"");
            live.until(chief, "/Marti/GetCotData?cotId=COT-1&xml", "<event");
            live.get(chief, "/Marti/GetCotData?uid=COT-1", "\"remarks\":\"seen\"");
            assertTrue(new String(get("/Marti/GetCotData?uid=COT-1", "Accept", "application/xml")).startsWith("<"));
            assertTrue(new String(get("/Marti/GetCotData?uid=COT-1", "Accept", "application/json, application/xml")).startsWith("{"));
        }
        live.expect(400, chief, "GET", "/Marti/GetCotData", null, "must be specified");
        live.expect(404, RED, "GET", "/Marti/GetCotData?uid=COT-1", null, "no event");
    }

    @Test
    void deviceLogsAreFoundByWhoSentThem() throws Exception {
        String log = "/Marti/ErrorLog";
        live.expect(400, BLUE, "POST", log, "text", "uid is required");
        live.expect(400, BLUE, "POST", log + "?uid=L-1", "", "no logs");
        live.expect(200, BLUE, "POST", log + "?uid=L-1&callsign=Ann&platform=ATAK", "first crash!");
        live.expect(200, BLUE, "POST", log + "?uid=L-2&platform=WinTAK", "second crash!");
        live.get(chief, log + "?platform=atak", "\"uid\":\"L-1\"", "!L-2");
        live.get(chief, log + "?callsign=ann", "\"uid\":\"L-1\"", "!L-2");
        live.get(chief, log + "?uid=L-2", "\"uid\":\"L-2\"", "!L-1");
        Map<String, String> all = live.unzip(chief, log + "?id=ALL");
        assertTrue(all.keySet().stream().anyMatch(n -> n.contains("_Ann_")) && all.keySet().stream().anyMatch(n -> n.contains("_L-2_")), all.keySet().toString());
        try (var stored = Files.list(live.dir.resolve("client-logs"))) {
            for (Path f : stored.toList()) {
                Files.delete(f);
            }
        }
        live.expect(404, chief, "GET", log + "?id=1", null, "content missing");
        assertEquals(Map.of(), live.unzip(chief, log + "?id=ALL"));
        live.expect(400, chief, "DELETE", log, null, "give the id");
        live.expect(200, chief, "DELETE", log + "?id=ALL", null, "\"deleted\":2");
        live.expect(404, chief, "GET", log + "?id=1", null, "no such log");
    }

    @Test
    void profilesLeaveOutWhatIsMissingOrOutside() throws Exception {
        live.expect(400, chief, "POST", PROFILES + "/" + "n".repeat(201), "", "invalid profile name");
        live.expect(200, chief, "POST", PROFILES + "/Field?type=&group=Blue", "", "\"type\":\"CONNECTION\"");
        live.expect(200, chief, "POST", PROFILES + "/Other?type=tool&tool=plugin-x", "", "\"type\":\"TOOL\"");
        live.expect(409, chief, "PUT", PROFILES + "/Other", json("name", "field"), "already exists");
        live.expect(400, chief, "PUT", PROFILES + "/Other", json("name", "n".repeat(201)), "invalid profile name");
        live.expect(200, chief, "PUT", PROFILES + "/Other", json("name", "Other", "type", " ", "active", true), "\"type\":\"TOOL\"");
        live.expect(400, chief, "PUT", PROFILES + "/Other", json("type", "magic"), "type must be");
        live.expect(413, chief, "PUT", PROFILES + "/Field/file?filename=big.bin", "b".repeat(ONE_MEGABYTE + 1));
        live.expect(200, chief, "PUT", PROFILES + "/Field/file?filename=a.pref", "one");
        live.expect(200, chief, "PUT", PROFILES + "/Field/file?filename=a.pref", "one", "\"name\":\"a.pref\"");
        String second = live.expect(200, chief, "PUT", PROFILES + "/Field/file?filename=a.pref", "two");
        live.expect(200, chief, "PUT", PROFILES + "/Other/file?filename=a.pref", "for the plugin");
        Path folders = Files.createDirectories(live.dir.resolve("profiles"));
        Files.writeString(Files.createDirectories(folders.resolve("maps/inner")).resolve("in.txt"), "inside");
        Files.createDirectories(folders.resolve("later"));
        Files.writeString(live.dir.resolve("secret.txt"), "outside");
        Files.createSymbolicLink(folders.resolve("maps/link.txt"), live.dir.resolve("secret.txt"));
        Files.createSymbolicLink(folders.resolve("away"), live.dir.resolve("certs"));
        for (String bad : List.of("away", "none", ".", "x%5C..")) {
            live.expect(400, chief, "PUT", PROFILES + "/Field/directories/" + bad, "", "not a profile directory");
        }
        live.expect(200, chief, "PUT", PROFILES + "/Field/directories/maps,later", "", "maps");
        Files.delete(folders.resolve("later"));
        Map<String, String> given = live.unzip(BLUE, PROFILES + "/connection?clientUid=x");
        assertEquals("inside", given.get("maps/inner/in.txt"), given.toString());
        assertEquals("two", given.get("a.pref"));
        assertFalse(given.toString().contains("outside"), "a link led out of the profile folder");
        String id = second.replaceAll(".*?\"id\":(\\d+).*", "$1");
        live.expect(200, chief, "GET", PROFILES + "/Field/file/" + id, null, "two");
    }

    @Test
    void onlyDashboardFilesAreServed() throws Exception {
        live.get(LiveServer.NOBODY, "/web/app.css", "{");
        for (String path : List.of("/web/", "/web//app.css", "/web/a%5Capp.css", "/web/%2e%2e/web/app.css", "/web/none.js")) {
            assertEquals(404, live.send(LiveServer.NOBODY, "GET", path, null).statusCode(), path);
        }
    }
}
