package org.jtak;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.RED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jtak.cot.CotEvent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ChecklistTest {
    private static final int WAIT_MILLIS = 5000;
    private static final String EXCHECK = "/Marti/api/excheck/";
    private static final String TEMPLATE = EXCHECK + "template";
    private static final String CHECKLIST = EXCHECK + "checklist";
    private static final Pattern TASK_UID = Pattern.compile("<checklistTask>.*?<uid>([^<]+)</uid>", Pattern.DOTALL);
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

    private static String task(String uid, String status, String value) {
        return "<checklistTask>" + (uid.isEmpty() ? "" : "<uid>" + uid + "</uid>") + "<status>" + status + "</status><value>" + value + "</value></checklistTask>";
    }

    private static String checklist(String uid, String name, String... tasks) {
        return "<checklist><checklistDetails><uid>" + uid + "</uid><name>" + name + "</name></checklistDetails><checklistColumns><checklistColumn/></checklistColumns><checklistTasks>"
                + String.join("", tasks) + "</checklistTasks></checklist>";
    }

    private static List<String> taskUids(String xml) {
        return TASK_UID.matcher(xml).results().map(m -> m.group(1)).toList();
    }

    @Test
    void spreadsheetTemplatesKeepTheirFormatting() throws Exception {
        for (String bad : List.of("one row", "a,b\nc,d", "<checklist", "<other/>")) {
            live.expect(400, BLUE, "POST", TEMPLATE, bad, "invalid checklist template");
        }
        String csv = "#,Item,Notes,Extra,Late\nformat,type=LongString|width=40|bgColor=red|textColor=white|editable=false|other=1|none,type=x,type=DateTime\n"
                + "bgColor=blue|ignored|other=2,Fuel,check twice,today\n\nbreak=TRUE,Section\n,Water,,\n";
        String uid = live.expect(200, BLUE, "POST", TEMPLATE + "?name=Formats&description=d&callsign=BLAIR&clientUid=C1", csv);
        String xml = live.get(BLUE, TEMPLATE + "/" + uid, "<columnType>LongString</columnType>", "<columnWidth>40</columnWidth>", "<columnBgColor>red</columnBgColor>",
                "<columnTextColor>white</columnTextColor>", "<columnEditable>false</columnEditable>", "<columnType>DateTime</columnType>", "<columnType>ShortString</columnType>",
                "<bgColor>blue</bgColor>", "<lineBreak>true</lineBreak>", "<notes>check twice</notes>", "!<columnName>Notes", "<creatorCallsign>BLAIR</creatorCallsign>");
        assertEquals(3, taskUids(xml).size(), xml);
        String started = live.expect(200, BLUE, "POST", EXCHECK + uid + "/start?name=Run", null);
        String run = started.substring(started.indexOf("<uid>") + 5, started.indexOf("</uid>"));
        live.get(BLUE, CHECKLIST + "/" + run + "/status", "Progress : 0/2");
    }

    @Test
    void uploadedTemplatesAreCheckedAndReplacedOnlyByTheirAuthor() throws Exception {
        for (String content : List.of("a,b\nc,d\ne,f\n", " " + checklist("", "From a file", task("", "Pending", "v")))) {
            assertEquals(200, upload(content), content);
        }
        assertEquals(413, upload("x".repeat((32 << 20) + 1)));
        String uid = live.expect(200, BLUE, "POST", TEMPLATE, checklist("a/b", "Slash", task("", "Pending", "v")));
        assertTrue(!uid.contains("/"), uid);
        live.expect(200, BLUE, "POST", TEMPLATE, checklist("TPL-1", "First", task("T1", "Pending", "v")));
        live.expect(403, "casey", "POST", TEMPLATE, checklist("TPL-1", "Taken"), "only the author");
        live.expect(200, BLUE, "POST", TEMPLATE, checklist("TPL-1", "Second", task("T1", "Pending", "v")));
        live.get("casey", TEMPLATE + "/TPL-1", "Second", "!First");
        live.expect(404, RED, "GET", TEMPLATE + "/TPL-1", null);
        live.expect(404, BLUE, "GET", TEMPLATE + "/none", null);
        live.expect(404, RED, "POST", EXCHECK + "TPL-1/start", null, "template not found");
    }

    private static int upload(String content) throws Exception {
        String body = "--b\r\nContent-Disposition: form-data; name=\"assetfile\"; filename=\"t.csv\"\r\n\r\n" + content + "\r\n--b--\r\n";
        try (HttpClient http = HttpClient.newHttpClient()) {
            return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + live.config.httpPort + TEMPLATE)).header("Authorization", ServerTest.basic(BLUE, LiveServer.PASSWORD))
                    .header("Content-Type", "multipart/form-data; boundary=b").POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString()).statusCode();
        }
    }

    @Test
    void templateTasksAreReadAddedChangedAndRemoved() throws Exception {
        live.expect(200, BLUE, "POST", TEMPLATE, checklist("TPL-TASKS", "Tasks", task("TT-1", "Pending", "one")));
        String tasks = TEMPLATE + "/TPL-TASKS/task/";
        live.get("casey", tasks + "TT-1", "one");
        live.expect(404, BLUE, "GET", tasks + "none", null, "task not found");
        live.expect(404, RED, "GET", tasks + "TT-1", null, "template not found");
        live.expect(403, "casey", "PUT", tasks + "TT-1", task("TT-1", "Pending", "stolen"), "only the author");
        for (String bad : List.of("x", "<other/>", task("TT-9", "Pending", "wrong uid"))) {
            live.expect(400, BLUE, "PUT", tasks + "TT-1", bad, "matching uid");
        }
        live.expect(200, BLUE, "PUT", tasks + "TT-1", task("TT-1", "Pending", "changed"));
        live.expect(201, BLUE, "PUT", tasks + "TT-2", task("TT-2", "Pending", "two"));
        live.get(BLUE, TEMPLATE + "/TPL-TASKS", "changed", "two", "!<value>one");
        live.expect(200, BLUE, "DELETE", tasks + "TT-1", null);
        live.expect(404, BLUE, "DELETE", tasks + "TT-1", null);
        live.get(ADMIN, TEMPLATE + "/TPL-TASKS", "!changed", "two");
        live.expect(200, BLUE, "DELETE", TEMPLATE + "/TPL-TASKS", null);
        live.expect(404, BLUE, "GET", tasks + "TT-2", null);
    }

    @Test
    void runningChecklistsAreReplacedLinkedAndTold() throws Exception {
        for (String bad : List.of("x", "<other/>")) {
            live.expect(400, BLUE, "POST", CHECKLIST, bad, "body must be a <checklist>");
        }
        assertTrue(!live.expect(200, BLUE, "POST", CHECKLIST, "<checklist/>").isEmpty());
        live.expect(200, BLUE, "POST", CHECKLIST + "?clientUid=CL-B&defaultRole=MISSION_SUBSCRIBER", checklist("RUN-1", "Convoy", task("RT-1", "Pending", "fuel"), task("", "Pending", "water")));
        live.expect(200, BLUE, "POST", CHECKLIST + "?clientUid=CL-B", checklist("RUN-1", "Convoy two", task("RT-1", "Pending", "diesel"), task("", "Late", "ice")));
        String all = live.get("casey", CHECKLIST + "/RUN-1", "Convoy two", "diesel", "water", "ice", "!fuel");
        assertEquals(3, taskUids(all).size(), all);
        live.get(BLUE, CHECKLIST + "/RUN-1/status", "Progress : 1/3");
        live.get(BLUE, CHECKLIST + "/active", "Convoy two", "!diesel");
        live.expect(403, RED, "POST", CHECKLIST, checklist("RUN-1", "Stolen"), "you may not open this checklist");
        live.expect(404, BLUE, "GET", CHECKLIST + "/none", null, "checklist not found");

        String mission = "/Marti/api/missions/Linked";
        live.expect(201, BLUE, "PUT", mission + "?group=Blue", null);
        live.expect(404, BLUE, "PUT", CHECKLIST + "/RUN-1/mission/none", null, "mission not found");
        try (ServerTest.TakClient device = live.device(BLUE, "CHECK-B", "CHECKB")) {
            live.expect(201, BLUE, "PUT", mission + "/subscription?uid=CHECK-B", null);
            for (int twice = 0; twice < 2; twice++) {
                live.expect(200, BLUE, "PUT", CHECKLIST + "/RUN-1/mission/linked?clientUid=CHECK-B", null);
            }
            assertNotNull(device.next("t-x-m-c-e", WAIT_MILLIS), "the linked mission's subscriber was not told");
            String shown = live.get(BLUE, CHECKLIST + "/RUN-1", "diesel");
            assertEquals(2, shown.split("<mission>", -1).length, "the mission was listed twice in " + shown);
            live.get(BLUE, mission, "\"RUN-1\"");

            live.expect(200, BLUE, "PUT", CHECKLIST + "/RUN-1/task/RT-1?clientUid=CHECK-B", task("RT-1", "Complete", "diesel"));
            live.get(BLUE, mission, "CHECKB completed Convoy two; diesel");
            live.expect(200, BLUE, "PUT", CHECKLIST + "/RUN-1/task/RT-1?clientUid=somebody", task("RT-1", "Complete", "more"));
            live.get(BLUE, mission, "somebody updated Convoy two; more");
            live.expect(201, BLUE, "PUT", CHECKLIST + "/RUN-1/task/RT-NEW", "<checklistTask><uid>RT-NEW</uid></checklistTask>");
            live.get(BLUE, mission, " added Convoy two");
            live.expect(200, BLUE, "DELETE", CHECKLIST + "/RUN-1/mission/Linked", null);
            live.get(BLUE, mission, "!\"RUN-1\"");
            live.get(BLUE, CHECKLIST + "/RUN-1", "!<mission>");
        }
        live.expect(404, BLUE, "GET", CHECKLIST + "/RUN-1/task/none", null, "task not found");
        live.expect(404, BLUE, "DELETE", CHECKLIST + "/RUN-1/task/none", null, "task not found");
        live.expect(200, BLUE, "DELETE", CHECKLIST + "/RUN-1/task/RT-NEW", null);
        live.expect(404, BLUE, "GET", CHECKLIST + "/RUN-1/task/RT-NEW", null);
        live.expect(200, BLUE, "DELETE", CHECKLIST + "/RUN-1", null);
        live.expect(404, BLUE, "GET", CHECKLIST + "/RUN-1", null);
    }

    @Test
    void lostContentIsReportedInsteadOfFailing() throws Exception {
        live.expect(200, BLUE, "POST", CHECKLIST, checklist("LOST", "Lost", task("LOST-1", "Pending", "v")));
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/Holder?group=Blue", null);
        live.server.files.delete("LOST");
        for (String page : List.of("", "/status")) {
            live.expect(404, BLUE, "GET", CHECKLIST + "/LOST" + page, null, "checklist content missing");
        }
        live.expect(404, BLUE, "PUT", CHECKLIST + "/LOST/mission/Holder", null, "checklist content missing");
        live.get(BLUE, CHECKLIST + "/active", "!Lost");
        live.expect(200, BLUE, "PUT", CHECKLIST + "/LOST/task/LOST-1", task("LOST-1", "Complete", "v"));
    }

    @Test
    void newChecklistsAreAnnounced() throws Exception {
        try (ServerTest.TakClient device = live.device("casey", "CHECK-C", "CHECKC")) {
            live.expect(200, BLUE, "POST", CHECKLIST + "?clientUid=X", checklist("TOLD", "Told"));
            CotEvent told = device.next("t-x-m-n", WAIT_MILLIS);
            assertNotNull(told, "a new checklist was not announced");
            Matcher name = Pattern.compile("name=\"TOLD\"").matcher(told.toXmlString());
            assertTrue(name.find(), told.toXmlString());
        }
    }
}
