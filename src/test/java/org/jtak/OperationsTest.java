package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.PASSWORD;
import static org.jtak.LiveServer.RED;
import static org.jtak.LiveServer.json;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.jtak.cot.CotEvent;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The pages an operator uses to search, export, retain, back up and sign in. */
class OperationsTest {
    private static LiveServer live;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> c.metricsEnabled = false);
    }

    @AfterAll
    static void stop() {
        live.close();
    }

    private static void post(String who, String uid, String type, String callsign, double lat) throws Exception {
        CotEvent e = CotEvent.create(uid, type, 600);
        e.lat = lat;
        e.lon = 7;
        e.detail.add("contact").attr("callsign", callsign).attr("endpoint", "*:-1:stcp");
        live.expect(200, who, "POST", "/Marti/api/cot", e.toXmlString());
        live.until(ADMIN, "/api/cot/search?uid=" + uid, uid);
    }

    @Test
    void eventsAreExportedInEveryFormat() throws Exception {
        post(BLUE, "EX-1", "a-f-G", "=cmd,\"one\"", 5);
        post(RED, "EX-2", "a-h-G", "Hidden", 6);
        live.get(BLUE, "/api/cot/export?format=csv", "EX-1,\"'=cmd,\"\"one\"\"\",a-f-G,5.0,7.0,", "!EX-2");
        live.get(BLUE, "/api/cot/export?format=xml&callsign=CMD", "<events>", "uid=\"EX-1\"", "!EX-2");
        live.get(ADMIN, "/api/cot/export?format=XML&type=a-h", "EX-2", "!EX-1");
        live.get(BLUE, "/api/cot/export", "<kml", "<name>=cmd,", "!Hidden");
        live.expect(400, BLUE, "GET", "/api/cot/export?format=pdf", null, "formats are kml, xml and csv");
        live.get(BLUE, "/api/cot/search?from=2000-01-01T00:00:00Z&limit=0", "EX-1");
        live.expect(400, BLUE, "GET", "/api/cot/search?from=yesterday", null, "a time must look like");
        live.expect(400, BLUE, "GET", "/api/cot/search?limit=many", null, "expected a number");
    }

    @Test
    void takPagesShowOnlyWhatThePersonMaySee() throws Exception {
        post(BLUE, "TAK-1", "a-f-G", "TakOne", 5);
        post(RED, "TAK-2", "a-f-G", "TakTwo", 5);
        live.get(BLUE, "/Marti/api/cot/sa?left=0&right=10&bottom=0&top=10", "TAK-1", "!TAK-2");
        live.get(BLUE, "/Marti/api/cot/sa?left=20", "!TAK-1");
        live.expect(400, BLUE, "GET", "/Marti/api/cot/sa?left=west", null, "expected a number");
        live.get(BLUE, "/Marti/api/cot/matchUid?search=tak-", "TAK-1", "!TAK-2");
        live.get(BLUE, "/Marti/api/uidsearch", "TAK-1", "!TAK-2");
        live.get(BLUE, "/Marti/api/uidsearch?startDate=2100-01-01T00:00:00Z", "!TAK-1");
        live.get(BLUE, "/Marti/api/cot/xml/TAK-1/all?secago=600", "TAK-1");
        live.get(BLUE, "/Marti/api/cot/xml/TAK-2/all", "!TAK-2");
        live.expect(404, BLUE, "GET", "/Marti/api/cot/xml/TAK-2", null, "no event with that uid");
        live.expect(400, BLUE, "POST", "/Marti/api/cot", "<event");
        live.get(BLUE, "/Marti/api/groups/Blue/in", "\"direction\":\"IN\"");
        live.expect(404, BLUE, "GET", "/Marti/api/groups/None/in", null, "no such group");
        live.get(BLUE, "/Marti/api/groups/members?groupNameFilter=Blu", BLUE, "!" + RED);
        live.get(ADMIN, "/Marti/api/groups/members", BLUE, RED);
        live.expect(400, ADMIN, "POST", "/Marti/api/repeater/period", "0", "1 to 3600");
        live.expect(200, ADMIN, "POST", "/Marti/api/repeater/period", "30", "30");
        live.get(BLUE, "/Marti/api/repeater/period", "30");
        live.expect(404, ADMIN, "DELETE", "/Marti/api/repeater/remove/none", null, "not repeating");
    }

    @Test
    void alertsRepeatUntilAnAdministratorStopsThem() throws Exception {
        try (ServerTest.TakClient bea = live.device(BLUE, "SOS-1", "BEA")) {
            CotEvent sos = CotEvent.create("SOS-1-9-1-1", "b-a-o-tbl", 600);
            sos.lat = 5;
            sos.lon = 7;
            sos.detail.add("contact").attr("callsign", "BEA-Alert");
            sos.detail.add("emergency").attr("type", "911 Alert").text = "BEA";
            bea.send(sos.toXmlString());
            live.until(BLUE, "/api/emergencies", "BEA-Alert");
            live.get(RED, "/api/emergencies", "!BEA-Alert");
            live.get(BLUE, "/Marti/api/repeater/list", "\"repeatType\":\"EMERGENCY\"", "BEA-Alert");
            live.get(RED, "/Marti/api/repeater/list", "!BEA-Alert");
            live.get(BLUE, "/api/devices", "\"uid\":\"SOS-1\"", "\"online\":true", "\"takv\":");
            live.get(RED, "/api/devices", "!SOS-1");
            String id = live.server.broker.byUid("SOS-1").id;
            live.get(ADMIN, "/Marti/api/users/" + id, BLUE, "Blue");
            live.expect(404, ADMIN, "GET", "/Marti/api/users/none", null, "no such connection");
            live.expect(204, ADMIN, "DELETE", "/api/emergencies/SOS-1-9-1-1", null);
            live.expect(404, ADMIN, "DELETE", "/api/emergencies/SOS-1-9-1-1", null, "not active");
            live.get(BLUE, "/api/map", "\"uid\":\"SOS-1\"", "!SOS-1-9-1-1");
        }
    }

    @Test
    void retentionPagesCheckWhatTheyAreGiven() throws Exception {
        String page = "/Marti/api/retention";
        for (String bad : List.of("[1]", "{\"cot\":\"soon\"}", "{\"cot\":true}", "{\"cot\":\"NaN\"}", "{\"boats\":4}")) {
            live.expect(400, ADMIN, "PUT", page + "/policy", bad, "error");
        }
        assertEquals(1, live.server.config().historyDays, "a refused policy changed something");
        live.expect(200, ADMIN, "PUT", page + "/policy", "{\"cot\":48,\"files\":\"72\",\"missionpackages\":25,\"missions\":\"null\",\"geochat\":\"\"}");
        assertEquals(List.of(2, 3, 2, 0, 0), List.of(live.server.config().historyDays, live.server.config().fileDays, live.server.config().packageDays,
                live.server.config().missionDays, live.server.config().geochatDays));
        for (String bad : List.of("every day", "\"", "\"0 30 2 * * *", "0 30 2 * * *\"")) {
            live.expect(400, ADMIN, "PUT", page + "/service/schedule", bad);
        }
        live.expect(200, ADMIN, "PUT", page + "/service/schedule", "\"0 30 2 * * *\"", "0 30 2 * * *");
        live.expect(400, ADMIN, "PUT", page + "/missionarchiveconfig", "[]", "expected a mission archive configuration");
        live.expect(400, ADMIN, "PUT", page + "/missionarchiveconfig", "{\"cronExpression\":\"x\"}");
        live.expect(200, ADMIN, "PUT", page + "/missionarchiveconfig", "{\"cronExpression\":\" 0 0 3 * * * \",\"archiveMissionByNoContentActivity\":true,"
                + "\"archiveMissionByNoSubscriptionActivity\":true,\"timeToArchiveAfterNoActivityDays\":3,\"removeFromArchiveAfterDays\":9}",
                "\"cronExpression\":\"0 0 3 * * *\"", "\"timeToArchiveAfterNoActivityDays\":3");
        live.server.files.record(Json.map("uid", "KEEP-1", "hash", "abc", "name", "keep.txt", "groups", List.of("Blue")));
        live.expect(400, ADMIN, "PUT", page + "/resource/KEEP-1/expiry/soon", null, "seconds since 1970");
        long end = 4102444800L;
        for (String name : List.of("keep.txt", "KEEP-1", "abc")) {
            end++;
            live.expect(200, ADMIN, "PUT", page + "/resource/" + name + "/expiry/" + end, null);
            assertEquals(end, Json.num(live.server.files.get("KEEP-1", r -> true), "expiration", 0), name);
        }
        live.expect(404, ADMIN, "PUT", page + "/resource/none/expiry/1", null, "no such file");
        live.expect(400, ADMIN, "PUT", page + "/mission/none/expiry/soon", null, "seconds since 1970");
        live.expect(404, ADMIN, "PUT", page + "/mission/none/expiry/1", null, "mission not found");
        live.expect(400, ADMIN, "POST", page + "/restoremission", "x", "send the archive id");
        live.expect(400, ADMIN, "POST", page + "/restoremission", "99", "MissionArchiveRestore");
    }

    @Test
    void oldRecordsAreRemovedAndMissionsArchived() throws Exception {
        try (LiveServer old = new LiveServer(c -> {
            c.missionDays = 1;
            c.packageDays = 1;
            c.fileDays = 1;
            c.archiveSchedule = "0 0 3 * * *";
            c.archiveAfterDays = 1;
            c.archiveByContent = true;
        })) {
            String longAgo = Instant.now().minus(java.time.Duration.ofDays(9)).toString();
            for (String name : List.of("quiet", "kept")) {
                old.server.missions.put(Json.map("name", name, "guid", name, "groups", List.of("Blue"), "created", longAgo, "tool", "public"));
            }
            Map<String, Object> archived = old.server.runMissionArchive();
            assertTrue(archived.toString().contains("quiet"), archived.toString());
            old.server.files.record(Json.map("uid", "OLD-1", "hash", "abc", "name", "old.txt", "groups", List.of("Blue"), "submitted", longAgo));
            old.expect(200, ADMIN, "POST", "/api/retention/run", "");
            old.get(ADMIN, "/Marti/api/retention/missionarchive", "quiet");
            old.expect(200, ADMIN, "POST", "/api/retention/archive/run", "");
        }
    }

    @Test
    void backupsHoldFilesOnlyWhenAsked() throws Exception {
        Files.createDirectories(live.dir.resolve("files/blobs"));
        Files.writeString(live.dir.resolve("files/blobs/one"), "content");
        Files.createDirectories(live.dir.resolve("tiles"));
        Files.writeString(live.dir.resolve("tiles/t.png"), "tile");
        Map<String, String> small = live.unzip(ADMIN, "/api/backup");
        assertTrue(small.containsKey("config.json") && !small.containsKey("files/blobs/one") && !small.containsKey("tiles/t.png"), small.keySet().toString());
        assertEquals("content", live.unzip(ADMIN, "/api/backup?files=1").get("files/blobs/one"));
        live.expect(403, BLUE, "GET", "/api/backup", null);
    }

    /** A disk of its own holds a lost+found folder that only the system may open. */
    @Test
    void aFolderThatCannotBeOpenedDoesNotStopTheBackup() throws Exception {
        Path closed = Files.createDirectories(live.dir.resolve("lost+found"));
        assertTrue(closed.toFile().setReadable(false) || Files.isReadable(closed));
        try {
            Map<String, String> saved = live.unzip(ADMIN, "/api/backup");
            assertTrue(saved.containsKey("config.json") && saved.containsKey("db/users.jsonl"), saved.keySet().toString());
        } finally {
            assertTrue(closed.toFile().setReadable(true));
        }
    }

    private static HttpResponse<String> form(String path, String body, String cookie) throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + live.config.httpPort + path)).header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Cookie", cookie).POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void theSignInFormStartsAndEndsASession() throws Exception {
        assertEquals(401, form("/login", "username=" + BLUE, "").statusCode());
        HttpResponse<String> in = form("/login", "username=" + BLUE + "&password=" + PASSWORD, "");
        assertEquals(200, in.statusCode(), in.body());
        String cookie = in.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
        HttpResponse<String> out = form("/logout", "", cookie);
        assertEquals(204, out.statusCode());
        assertTrue(out.headers().firstValue("Set-Cookie").orElse("").contains("Max-Age=0"));
    }

    @Test
    void passwordsTokensAndPackagesAreChecked() throws Exception {
        live.addUser("casey", false, "Blue");
        String wrong = LiveServer.json("current", "nope", "password", "Another-pass-2026");
        live.expect(403, "casey", "POST", "/api/me/password", wrong, "the current password is wrong");
        live.expect(204, "casey", "POST", "/api/me/password", LiveServer.json("current", PASSWORD, "password", PASSWORD + "x"));
        live.expect(401, "casey", "GET", "/api/me", null);
        live.expect(400, BLUE, "POST", "/api/tokens", "{}", "give the token a name");
        String token = Json.str(Json.parseObject(live.expect(200, BLUE, "POST", "/api/tokens", "{\"name\":\"script\",\"days\":1}", "\"token\"")), "id", "");
        live.expect(404, RED, "DELETE", "/api/tokens/" + token, null, "no such token");
        live.expect(204, BLUE, "DELETE", "/api/tokens/" + token, null);
        live.expect(400, ADMIN, "DELETE", "/api/users/" + ADMIN, null, "you cannot delete your own account");
        live.expect(400, ADMIN, "DELETE", "/api/users/" + ADMIN + "%20", null, "you cannot delete your own account");
        live.expect(400, ADMIN, "POST", "/api/users/" + ADMIN + "/disabled", "{}", "you cannot disable your own account");
        live.expect(400, ADMIN, "POST", "/api/users/" + ADMIN + "/disabled", "{\"disabled\":true}", "you cannot disable your own account");
        live.expect(204, ADMIN, "POST", "/api/users/" + ADMIN + "/disabled", "{\"disabled\":false}");
        live.expect(400, ADMIN, "POST", "/api/users", LiveServer.json("name", ADMIN, "admin", false), "you cannot remove your own administrator access");
        live.expect(200, ADMIN, "POST", "/api/users", LiveServer.json("name", ADMIN, "admin", true), "\"admin\":true");
        live.expect(404, ADMIN, "DELETE", "/api/users/none", null, "no such user");
        live.expect(204, ADMIN, "POST", "/api/users/casey/disabled", "{}");
        live.get(ADMIN, "/api/groups", "\"name\":\"Blue\"", "\"members\":");
        live.expect(204, ADMIN, "POST", "/api/groups", "{\"name\":\"Fresh\",\"description\":\"new group\"}");
        live.get(ADMIN, "/api/groups", "new group");
        live.expect(403, BLUE, "GET", "/api/packages/cert?user=" + RED, null, "your own package");
        live.expect(404, ADMIN, "GET", "/api/packages/cert?user=none", null, "no such user");
        live.expect(404, ADMIN, "GET", "/api/packages/paper", null, "no package with that name");
        live.expect(400, ADMIN, "GET", "/api/packages/tcp?host=bad%20host", null);
        live.expect(404, ADMIN, "POST", "/api/certificates/none/revoke", "");
        live.expect(200, ADMIN, "POST", "/api/ldap/test", "{}", "LDAP is not set up");
        live.expect(404, BLUE, "GET", "/metrics", null, "not found");
    }

    @Test
    void dashboardServicesSayWhenTheyAreOff() throws Exception {
        live.expect(400, ADMIN, "POST", "/api/letsencrypt", "", "turn on Let's Encrypt first");
        live.expect(404, "", "GET", "/.well-known/acme-challenge/none", null, "no such challenge");
        live.expect(502, ADMIN, "POST", "/api/telegram", "", "error");
        live.expect(409, ADMIN, "POST", "/api/update/install", "", "error");
        live.get(ADMIN, "/api/feeds", "[");
        live.get(BLUE, "/api/qr?data=hello", "<svg");
        assertEquals("PNG", new String(live.send(BLUE, "GET", "/api/qr?data=hello&format=png", null).body(), 1, 3, StandardCharsets.US_ASCII));
        live.expect(400, BLUE, "GET", "/api/qr", null, "data parameter is required");
        live.expect(404, BLUE, "GET", "/api/video/live/none", null, "not found");
        live.expect(404, BLUE, "GET", "/api/video/live/none/index.m3u8", null, "no live stream");
        for (String page : List.of("/api/video/recordings/none", "/api/video-record/none", "/api/video/streams/none")) {
            live.expect(404, ADMIN, "DELETE", page, null, "error");
        }
        live.expect(404, ADMIN, "POST", "/api/video-record/none", "", "no live stream at that path");
        live.expect(404, ADMIN, "POST", "/api/jobs/none/run", "", "no such job");
    }

    @Test
    void chatIsNotDrawnOnTheMap() throws Exception {
        post(BLUE, "MAP-MARK", "a-f-G", "mark", 5);
        post(BLUE, "MAP-CHAT", "b-t-f", "talk", 5);
        post(BLUE, "MAP-FILE", "b-f-t-r", "file", 5);
        live.get(BLUE, "/api/map", "MAP-MARK", "!MAP-CHAT", "!MAP-FILE");
    }

    @Test
    void heightsAreExportedWhenTheyAreKnown() throws Exception {
        CotEvent high = CotEvent.create("HIGH-1", "a-f-G", 600);
        high.lat = 5;
        high.lon = 7;
        high.hae = 321.5;
        high.detail.add("contact").attr("endpoint", "*:-1:stcp");
        live.expect(200, BLUE, "POST", "/Marti/api/cot", high.toXmlString());
        live.until(BLUE, "/api/cot/search?uid=HIGH-1", "HIGH-1");
        live.get(BLUE, "/api/cot/export?format=csv&uid=HIGH-1", "HIGH-1,,a-f-G,5.0,7.0,321.5");
        live.get(BLUE, "/api/cot/export?format=kml&uid=HIGH-1", "<name>HIGH-1</name>", "7.0 5.0 321.5");
    }

    @Test
    void theMeasurementsAreForAdministratorsAndTheToken() throws Exception {
        live.expect(404, ADMIN, "GET", "/metrics", null, "not found");
        for (String name : List.of("", "x".repeat(81))) {
            live.expect(400, BLUE, "POST", "/api/tokens", json("name", name), "up to 80 characters");
        }
        live.expect(200, BLUE, "POST", "/api/tokens", json("name", "x".repeat(80)));
        live.server.config().metricsEnabled = true;
        try (ServerTest.TakClient a = live.device(BLUE, "KIND-1", "Kind")) {
            org.jtak.core.Client other = new org.jtak.core.Client("made-up", "test", org.jtak.auth.Identity.anonymous("Blue"), org.jtak.core.Client.NOWHERE, 1);
            assertTrue(live.server.broker.register(other));
            String text = live.get(ADMIN, "/metrics", "jtak_clients{kind=\"made-up\"} 1");
            assertTrue(a.socket.isConnected());
            assertEquals(text.indexOf("# TYPE jtak_clients "), text.lastIndexOf("# TYPE jtak_clients "), "a measurement was described twice");
            other.close();
            live.server.config().metricsToken = "scrape";
            for (String[] each : new String[][] {{"Bearer scrape", "200"}, {"bearer scrape ", "200"}, {"Bearer no", "401"}, {"Basic scrape", "401"}, {null, "401"}}) {
                java.net.http.HttpRequest.Builder r = java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + live.config.httpPort + "/metrics"));
                if (each[0] != null) {
                    r.header("Authorization", each[0]);
                }
                try (java.net.http.HttpClient http = java.net.http.HttpClient.newHttpClient()) {
                    assertEquals(each[1], String.valueOf(http.send(r.build(), HttpResponse.BodyHandlers.ofString()).statusCode()), each[0]);
                }
            }
        } finally {
            live.server.config().metricsEnabled = false;
            live.server.config().metricsToken = "";
        }
    }
}
