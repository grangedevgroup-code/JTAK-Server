package org.jtak;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.RED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Field reports sent in as zip files, and who may read, change and delete them. */
class ReportsTest {
    private static final String REPORTS = "/Marti/api/citrap";
    private static LiveServer live;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> { });
        live.addUser("casey", false, "Blue");
    }

    @AfterAll
    static void stop() {
        live.close();
    }

    private static byte[] zip(String name, String text) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(out)) {
            z.putNextEntry(new ZipEntry("folder/"));
            z.putNextEntry(new ZipEntry(name));
            z.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return out.toByteArray();
    }

    private static byte[] report(String id, String title, String location) throws Exception {
        return zip("folder/Report.xml", "<report id=\"" + id + "\" title=\"" + title + "\" type=\"spot\" userCallsign=\"ALPHA\" dateTime=\"2026-01-02T03:04:05Z\" location=\"" + location + "\"/>");
    }

    private static String send(int status, String who, String method, String path, byte[] body) throws Exception {
        var r = live.send(who, method, path, body);
        String text = new String(r.body(), StandardCharsets.UTF_8);
        assertEquals(status, r.statusCode(), method + " " + path + " as " + who + " gave " + text);
        return text;
    }

    @Test
    void onlyTheAuthorOrAnAdministratorChangesAReport() throws Exception {
        String page = REPORTS + "/bridge";
        send(201, BLUE, "POST", REPORTS + "?clientUid=B-1", report("bridge", "Bridge out", "POINT(-122.5 47.5)"));
        String first = Json.str(live.server.files.get("citrap-bridge"), "hash", "");
        send(403, "casey", "PUT", page, report("bridge", "Changed", ""));
        send(403, "casey", "DELETE", page, null);
        send(404, RED, "DELETE", page, null);
        send(201, ADMIN, "PUT", page, report("other id", "Bridge repaired", "POINT(-122.5 47.5)"));
        live.get(BLUE, REPORTS, "Bridge repaired", "!Bridge out");
        live.get(RED, REPORTS, "!Bridge");
        assertEquals(BLUE, live.server.store("citrap.jsonl").get("bridge").get("submitter"), "an administrator's change took the report over");
        assertTrue(!live.server.files.exists(first), "the replaced file was left behind");
        send(200, BLUE, "DELETE", page, null);
        send(404, BLUE, "GET", page, null);
        send(404, BLUE, "GET", "/Marti/api/missions/bridge", null);
    }

    @Test
    void slowUploadsDoNotHoldUpOtherReports() throws Exception {
        List<java.net.Socket> slow = new java.util.ArrayList<>();
        try {
            for (int i = 0; i < 3; i++) {
                java.net.Socket upload = new java.net.Socket("127.0.0.1", live.config.httpPort);
                slow.add(upload);
                upload.getOutputStream().write(("POST " + REPORTS + "?clientUid=B-1 HTTP/1.1\r\nHost: a\r\nAuthorization: " + ServerTest.basic(BLUE, LiveServer.PASSWORD)
                        + "\r\nContent-Length: 100000\r\n\r\nPK").getBytes(StandardCharsets.US_ASCII));
            }
            Thread.sleep(300);
            org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(10),
                    () -> send(201, BLUE, "POST", REPORTS + "?clientUid=B-1", report("quick", "Quick", "")));
        } finally {
            for (java.net.Socket upload : slow) {
                upload.close();
            }
        }
        send(200, BLUE, "DELETE", REPORTS + "/quick", null);
    }

    @Test
    void reportsAreFoundByWordsPlaceAndTime() throws Exception {
        send(201, BLUE, "POST", REPORTS, report("flood", "High water", "point (-120 40)"));
        send(201, BLUE, "POST", REPORTS, report("nowhere", "Lost radio", "somewhere"));
        for (String match : new String[] {"keywords=WATER", "type=SPOT&keywords=high", "callsign=alpha&keywords=water", "bbox=-121,39,-119,41",
            "startTime=2026-01-01T00:00:00Z&endTime=2026-01-03T00:00:00Z&keywords=water"}) {
            live.get(BLUE, REPORTS + "?" + match, "flood", "!nowhere");
        }
        for (String miss : new String[] {"keywords=fire", "type=other", "callsign=bravo", "startTime=2026-01-03T00:00:00Z", "endTime=2026-01-01T00:00:00Z"}) {
            live.get(BLUE, REPORTS + "?" + miss, "!flood");
        }
        assertEquals(1, ((List<?>) Json.parse(live.get(BLUE, REPORTS + "?maxReportCount=1"))).size());
        live.expect(400, BLUE, "GET", REPORTS + "?maxReportCount=many", null, "must be a number");
    }

    @Test
    void filesThatAreNotReportsAreRefused() throws Exception {
        assertTrue(send(400, BLUE, "POST", REPORTS, "plain text".getBytes(StandardCharsets.UTF_8)).contains("must be a zip file"));
        for (byte[] body : new byte[][] {zip("notes.txt", "x"), zip("report.xml", "<report"), zip("report.xml", "<other/>")}) {
            assertTrue(send(400, BLUE, "POST", REPORTS, body).contains("report.xml not found"));
        }
        assertTrue(send(413, BLUE, "POST", REPORTS, zip("report.xml", " ".repeat((4 << 20) + 1))).contains("too large"));
    }

    @Test
    void aReportNeverReplacesAMission() throws Exception {
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/rescue?creatorUid=B-1", null);
        assertTrue(send(409, BLUE, "POST", REPORTS, report("rescue", "Rescue", "")).contains("already exists"));
        String made = Json.str(Json.parseObject(send(201, BLUE, "POST", REPORTS, report("a/b", "Odd id", ""))), "id", "");
        assertTrue(!made.contains("/") && !made.isEmpty(), made);
    }

    @Test
    void aReportWhoseFileIsGoneSaysSo() throws Exception {
        send(201, BLUE, "POST", REPORTS, report("lost", "Lost file", ""));
        Files.delete(live.server.files.blob(Json.str(live.server.files.get("citrap-lost"), "hash", "")));
        assertTrue(send(404, BLUE, "GET", REPORTS + "/lost", null).contains("content missing"));
    }

    @Test
    void searchesThatMakeNoSenseAreRefused() throws Exception {
        send(201, BLUE, "POST", REPORTS, report("ridge", "Ridge fire", "POINT(-100 45)"));
        for (String bad : new String[] {"bbox=1,2,3", "bbox=west,2,3,4", "bbox=1,2,3,4,5", "startTime=yesterday", "endTime=soon"}) {
            live.expect(400, BLUE, "GET", REPORTS + "?" + bad, null);
        }
        for (String outside : new String[] {"-99,40,-90,50", "-110,46,-90,50", "-110,40,-101,50", "-110,40,-90,44"}) {
            live.get(BLUE, REPORTS + "?bbox=" + outside, "!ridge");
        }
        live.get(BLUE, REPORTS + "?bbox=-110,40,-90,50&maxReportCount=-1", "ridge");
    }

    @Test
    void aReportWithAnImpossiblePlaceHasNone() throws Exception {
        for (String place : new String[] {"POINT(500 45)", "POINT(NaN NaN)", "POINT(east north)", "POINT(5)"}) {
            send(201, BLUE, "POST", REPORTS, report("odd", "Odd place", place));
            assertEquals(List.of(0.0, 0.0), List.of(Json.dbl(live.server.store("citrap.jsonl").get("odd"), "lat", 1), Json.dbl(live.server.store("citrap.jsonl").get("odd"), "lon", 1)), place);
        }
    }

    @Test
    void incompleteReportsGetWhatTheyMiss() throws Exception {
        String made = Json.str(Json.parseObject(send(201, BLUE, "POST", REPORTS, zip("report.xml", "<report/>"))), "id", "");
        Map<String, Object> kept = live.server.store("citrap.jsonl").get(made);
        assertTrue(Json.str(kept, "dateTime", "").startsWith("20"), kept.toString());
        assertEquals(made + ".zip", Json.str(live.server.files.get("citrap-" + made), "name", ""));
        for (String id : new String[] {"a\\b", "x".repeat(300)}) {
            String given = Json.str(Json.parseObject(send(201, BLUE, "POST", REPORTS, report(id, "???", ""))), "id", "");
            assertTrue(!given.isEmpty() && !given.equals(id) && given.length() < 100, given);
        }
        byte[] broken = report("broken", "Broken", "");
        broken[broken.length / 2 - 10] ^= 0x55;
        broken[60] ^= 0x55;
        assertTrue(send(400, BLUE, "POST", REPORTS, broken).contains("must be a zip file"));
        byte[] whole = report("cut", new java.util.Random(1).ints(5000, 'a', 'z').collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString(), "");
        assertTrue(send(400, BLUE, "POST", REPORTS, java.util.Arrays.copyOf(whole, whole.length / 2)).contains("must be a zip file"));
    }

    @Test
    void aReportStaysWhenItsMissionWasReplaced() throws Exception {
        send(201, BLUE, "POST", REPORTS, report("swap", "Swap", ""));
        live.expect(200, BLUE, "DELETE", "/Marti/api/missions/swap", null);
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/swap?creatorUid=B-1", null);
        send(200, BLUE, "DELETE", REPORTS + "/swap", null);
        live.get(BLUE, "/Marti/api/missions/swap", "\"tool\":\"public\"");
        send(201, BLUE, "POST", REPORTS, report("alone", "Alone", ""));
        live.expect(200, BLUE, "DELETE", "/Marti/api/missions/alone", null);
        send(200, BLUE, "DELETE", REPORTS + "/alone", null);
    }

    @Test
    void aReportOverTheLimitIsRefused() throws Exception {
        assertTrue(send(413, BLUE, "POST", REPORTS, new byte[(64 << 20) + 1]).contains("larger than"));
    }

    @Test
    void aReportWithoutASignInBelongsToNobody() throws Exception {
        assertEquals("open", Json.str(Json.parseObject(send(201, LiveServer.NOBODY, "POST", REPORTS, report("open", "..", ""))), "id", ""));
        assertEquals("anonymous", live.server.store("citrap.jsonl").get("open").get("submitter"));
        assertEquals("", live.server.missions.get("open").get("creatorUser"));
        assertEquals("open.zip", live.server.files.get("citrap-open").get("name"), "a report whose title is no file name has none");
        for (String who : List.of(LiveServer.NOBODY, BLUE)) {
            assertTrue(send(403, who, "PUT", REPORTS + "/open", report("open", "Changed", "")).contains("only the author"));
        }
        send(201, ADMIN, "PUT", REPORTS + "/open", report("open", "Changed", ""));
    }

    @Test
    void aReportMayReturnToItsMission() throws Exception {
        send(201, BLUE, "POST", REPORTS, report("back", "Back", ""));
        live.server.store("citrap.jsonl").delete("back");
        send(201, BLUE, "POST", REPORTS, report("back", "Back again", ""));
        live.get(BLUE, REPORTS + "?maxReportCount=1000", "Back again");
        live.server.files.delete("citrap-back");
        assertTrue(send(404, BLUE, "GET", REPORTS + "/back", null).contains("content missing"));
    }

    @Test
    void attachmentsGoToTheReportNamed() throws Exception {
        send(201, BLUE, "POST", REPORTS, report("camp", "Camp", ""));
        byte[] photo = "photo".getBytes(StandardCharsets.UTF_8);
        String[] to = {"/camp/attachment?", "/attachment?id=camp&", "/attachment?reportId=camp&", "/attachment?missionName=camp&"};
        for (int i = 0; i < to.length; i++) {
            send(200, BLUE, "POST", REPORTS + to[i] + "filename=photo" + i + ".jpg", photo);
            live.get(BLUE, "/Marti/api/missions/camp", "photo" + i + ".jpg");
        }
        for (String none : List.of("/attachment?", "/attachment?id=&")) {
            send(200, BLUE, "POST", REPORTS + none + "filename=alone.jpg", photo);
        }
        live.get(BLUE, "/Marti/api/missions/camp", "!alone.jpg");
        send(404, BLUE, "POST", REPORTS + "/never/attachment?filename=a.jpg", photo);
        send(404, RED, "POST", REPORTS + "/camp/attachment?filename=a.jpg", photo);
    }
}
