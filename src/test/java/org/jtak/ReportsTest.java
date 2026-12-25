package org.jtak;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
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
}
