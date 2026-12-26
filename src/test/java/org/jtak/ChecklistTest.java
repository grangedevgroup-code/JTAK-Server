package org.jtak;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jtak.core.Missions;
import org.jtak.cot.CotEvent;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.RED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    @Test
    void replacedTasksAreKeptForADayAndThenRemoved() throws Exception {
        live.expect(200, BLUE, "POST", CHECKLIST, checklist("BUSY", "Busy", task("BUSY-1", "Pending", "step 0")));
        for (int i = 1; i <= 3; i++) {
            live.expect(200, BLUE, "PUT", CHECKLIST + "/BUSY/task/BUSY-1", task("BUSY-1", "Pending", "step " + i));
        }
        live.server.files.expire(Instant.now());
        assertEquals(5, filesMadeFor("BUSY").size(), "devices that were just told about a change can no longer fetch it");
        live.server.files.expire(Instant.now().plus(Duration.ofDays(2)));
        List<String> kept = filesMadeFor("BUSY");
        assertEquals(List.of("BUSY", "BUSY-1"), kept, "replaced tasks stay on the server for good");
        live.get(BLUE, CHECKLIST + "/BUSY", "step 3", "!step 2");
    }

    private static void changeFile(String uid, Consumer<Map<String, Object>> change) {
        Map<String, Object> file = live.server.files.get(uid);
        change.accept(file);
        live.server.files.update(uid, file);
    }

    private static List<String> filesMadeFor(String checklist) {
        return live.server.files.all().stream().filter(f -> checklist.equals(f.get("checklist"))).map(f -> Json.str(f, "uid", "")).sorted().toList();
    }

    @Test
    void aChecklistNamedLikeAnotherFileLeavesThatFileAlone() throws Exception {
        live.expect(200, BLUE, "POST", "/Marti/sync/upload?name=plan.txt&uid=PLAN-FILE", "the plan");
        String hash = Json.str(live.server.files.get("PLAN-FILE"), "hash", "");
        live.expect(200, BLUE, "POST", CHECKLIST + "?defaultRole=captain", checklist(hash, "Odd name", task("ODD-1", "Pending", "v")));
        assertEquals("the plan", live.get(BLUE, "/Marti/sync/content?uid=PLAN-FILE"));
        live.get(BLUE, CHECKLIST + "/" + hash, "Odd name");
        assertEquals("MISSION_SUBSCRIBER", Json.str(live.server.missions.get(hash), "defaultRole", ""));
    }

    @Test
    void aTaskWhoseContentIsGoneIsLeftOut() throws Exception {
        live.expect(200, BLUE, "POST", CHECKLIST, checklist("HALF", "Half", task("HALF-1", "Pending", "gone"), task("HALF-2", "Pending", "stays")));
        java.nio.file.Files.delete(live.server.files.blob(Json.str(live.server.files.get("HALF-1"), "hash", "")));
        live.get(BLUE, CHECKLIST + "/HALF", "stays", "!gone");
    }

    @Test
    void aTaskChangesOnlyMissionsThatStillLinkItsChecklist() throws Exception {
        for (String name : List.of("GoneLater", "Unlinked", "StillLinked")) {
            live.expect(201, BLUE, "PUT", "/Marti/api/missions/" + name + "?group=Blue", null);
        }
        live.expect(200, BLUE, "POST", CHECKLIST, checklist("REFS", "Refs", task("REFS-1", "Pending", "v")));
        for (String name : List.of("GoneLater", "Unlinked", "StillLinked")) {
            live.expect(200, BLUE, "PUT", CHECKLIST + "/REFS/mission/" + name, null);
        }
        live.expect(200, BLUE, "DELETE", "/Marti/api/missions/GoneLater", null);
        live.server.missions.update("Unlinked", m -> Missions.list(m, "externalData").clear());
        live.expect(200, BLUE, "PUT", CHECKLIST + "/REFS/task/REFS-1?clientUid=TELLER", task("REFS-1", "Complete", "v"));
        live.get(BLUE, "/Marti/api/missions/StillLinked", "TELLER completed Refs");
        live.get(BLUE, "/Marti/api/missions/Unlinked", "!TELLER");
    }

    @Test
    void otherFilesInAChecklistsMissionDoNotChangeIt() throws Exception {
        live.expect(200, BLUE, "POST", CHECKLIST + "?clientUid=HOST", checklist("HOST", "Host", task("HOST-1", "Pending", "own")));
        for (String content : List.of("<checklist/>", "<note/>")) {
            String hash = live.server.files.put(content.getBytes(StandardCharsets.UTF_8)).hash();
            live.server.files.record(Json.map("uid", "GUEST-" + content.length(), "hash", hash, "name", "guest.xml", "groups", List.of("Blue"), "submitter", BLUE));
            live.expect(200, BLUE, "PUT", "/Marti/api/missions/HOST/contents?creatorUid=HOST", LiveServer.json("hashes", List.of(hash)));
        }
        live.get(BLUE, CHECKLIST + "/HOST", "Host", "own", "!<note");
        live.server.files.delete("HOST");
        live.get(BLUE, CHECKLIST + "/HOST/status", "Checklist : <", "Progress : 0/1");
        live.get(BLUE, CHECKLIST + "/active", "!<checklist><checklistColumns/>");
    }

    @Test
    void checklistsWithoutTasksAreAllowed() throws Exception {
        String bare = "<checklist><checklistDetails><uid>%s</uid><name>%s</name></checklistDetails></checklist>";
        live.expect(200, BLUE, "POST", TEMPLATE, bare.formatted("BARE-TPL", "Bare"));
        assertEquals(List.of(), taskUids(live.expect(200, BLUE, "POST", EXCHECK + "BARE-TPL/start", null)));
        live.expect(200, BLUE, "POST", CHECKLIST, bare.formatted("BARE", "Bare run"));
        live.expect(200, BLUE, "POST", CHECKLIST, bare.formatted("BARE", "Bare again"));
        live.get(BLUE, CHECKLIST + "/BARE", "Bare again");
        for (String unsafe : List.of("a/b", "a\\b", "u".repeat(5000))) {
            String uid = live.expect(200, BLUE, "POST", CHECKLIST, bare.formatted(unsafe, "Unsafe"));
            assertEquals(36, uid.length(), "an unsafe uid was kept");
        }
    }

    @Test
    void missionsAndTemplatesAreNotChecklists() throws Exception {
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/Ordinary?group=Blue", null);
        live.expect(403, BLUE, "POST", CHECKLIST, checklist("Ordinary", "Over a mission"), "you may not open this checklist");
        for (String name : List.of("Ordinary", "exchecktemplates")) {
            live.expect(404, ADMIN, "GET", CHECKLIST + "/" + name, null, "checklist not found");
        }
        live.expect(200, BLUE, "POST", CHECKLIST, checklist("REF-ONLY", "Refs", task("REF-ONLY-1", "Pending", "v")));
        live.expect(201, RED, "PUT", "/Marti/api/missions/RedOnly?group=Red", null);
        live.expect(404, BLUE, "PUT", CHECKLIST + "/REF-ONLY/mission/RedOnly", null, "mission not found");
    }

    @Test
    void templatesAreFoundByTheirUidOnly() throws Exception {
        live.expect(200, BLUE, "POST", TEMPLATE, checklist("BY-UID", "By uid", task("BY-UID-1", "Pending", "v")));
        String hash = Json.str(live.server.files.get("BY-UID"), "hash", "");
        live.expect(404, BLUE, "GET", TEMPLATE + "/" + hash, null, "template not found");
        live.expect(404, BLUE, "DELETE", TEMPLATE + "/" + hash, null, "template not found");
        live.expect(404, BLUE, "DELETE", TEMPLATE + "/none", null, "template not found");
        live.expect(404, RED, "DELETE", TEMPLATE + "/BY-UID", null, "template not found");
        live.expect(403, "casey", "DELETE", TEMPLATE + "/BY-UID", null, "only the author");
        live.expect(200, BLUE, "POST", TEMPLATE, checklist(hash, "Named like a hash"));
        live.get(BLUE, TEMPLATE + "/BY-UID", "By uid");
        changeFile("BY-UID", file -> file.put("groups", List.of()));
        live.expect(200, ADMIN, "POST", TEMPLATE, checklist("BY-UID", "Now of the administrator"));
        live.get("casey", TEMPLATE + "/BY-UID", "Now of the administrator");
    }

    @Test
    void tasksOfOneChecklistCannotBeTakenByAnother() throws Exception {
        live.expect(200, BLUE, "POST", CHECKLIST, checklist("MINE", "Mine", task("MINE-1", "Pending", "kept")));
        live.expect(200, BLUE, "POST", TEMPLATE, checklist("MINE-TPL", "Template", task("MINE-TPL-1", "Pending", "v")));
        live.expect(200, BLUE, "POST", "/Marti/sync/upload?name=notes.txt&uid=MINE-NOTES", "notes");
        live.expect(200, "casey", "POST", CHECKLIST + "?clientUid=C", checklist("OTHER", "Other", task("OTHER-1", "Pending", "v")));
        for (String taken : List.of("MINE-1", "MINE-TPL", "MINE-NOTES")) {
            live.expect(409, "casey", "POST", CHECKLIST, checklist("NEW", "New", task(taken, "Pending", "stolen")), "belongs to another file");
            live.expect(409, "casey", "POST", CHECKLIST, checklist(taken, "New", task("NEW-1", "Pending", "stolen")), "belongs to another file");
            live.expect(409, "casey", "PUT", CHECKLIST + "/OTHER/task/" + taken, task(taken, "Pending", "stolen"), "belongs to another file");
            live.expect(409, "casey", "POST", CHECKLIST, checklist("OTHER", "Other", task(taken, "Pending", "stolen")), "belongs to another file");
            live.server.missions.update("OTHER", m -> Missions.list(m, "contents").add(Json.map("uid", taken, "hash", Json.str(live.server.files.get(taken), "hash", ""))));
            live.expect(409, "casey", "PUT", CHECKLIST + "/OTHER/task/" + taken, task(taken, "Pending", "stolen"), "belongs to another file");
        }
        live.expect(400, BLUE, "PUT", CHECKLIST + "/OTHER/task/BY", task("MINE-NOTES", "Pending", "v"), "matching uid");
        live.expect(200, "casey", "DELETE", CHECKLIST + "/OTHER?clientUid=C", null);
        live.get(BLUE, CHECKLIST + "/MINE", "kept");
        live.get(BLUE, TEMPLATE + "/MINE-TPL", "Template");
        assertEquals("notes", live.get(BLUE, "/Marti/sync/content?uid=MINE-NOTES"));
    }

    @Test
    void removingATaskLeavesAFileOfSomeoneElse() throws Exception {
        live.expect(200, BLUE, "POST", CHECKLIST, checklist("MIXED", "Mixed", task("MIXED-1", "Pending", "own"), task("MIXED-2", "Pending", "foreign")));
        changeFile("MIXED-2", file -> {
            file.remove("checklist");
            file.put("submitter", BLUE);
            file.put("tool", "public");
        });
        for (String task : List.of("MIXED-1", "MIXED-2")) {
            live.expect(200, "casey", "DELETE", CHECKLIST + "/MIXED/task/" + task, null);
            live.get("casey", CHECKLIST + "/MIXED", "!" + task);
        }
        assertEquals("null foreign", live.server.files.get("MIXED-1") + " " + (live.server.files.get("MIXED-2") == null ? "lost" : "foreign"));
    }

    @Test
    void tasksSavedBeforeChecklistsWereRecordedStayTheirs() throws Exception {
        live.expect(200, BLUE, "POST", CHECKLIST, checklist("OLD", "Old", task("OLD-1", "Pending", "before")));
        changeFile("OLD-1", file -> file.remove("checklist"));
        live.expect(200, "casey", "PUT", CHECKLIST + "/OLD/task/OLD-1", task("OLD-1", "Pending", "after"));
        live.get(BLUE, CHECKLIST + "/OLD", "after", "!before");
        changeFile("OLD-1", file -> {
            file.remove("checklist");
            file.put("submitter", BLUE);
            file.put("tool", "public");
        });
        live.expect(409, "casey", "PUT", CHECKLIST + "/OLD/task/OLD-1", task("OLD-1", "Pending", "taken"), "belongs to another file");
        changeFile("OLD-1", file -> file.put("tool", "ExCheck"));
        Map<String, Object> templates = live.server.missions.get("exchecktemplates");
        live.server.missions.delete("exchecktemplates");
        live.expect(200, "casey", "PUT", CHECKLIST + "/OLD/task/OLD-1", task("OLD-1", "Pending", "without templates"));
        changeFile("OLD-1", file -> {
            file.remove("checklist");
            file.put("submitter", BLUE);
        });
        org.jtak.core.Missions.list(templates, "contents").add(Json.map("uid", "OLD-1"));
        live.server.missions.put(templates);
        live.expect(409, "casey", "PUT", CHECKLIST + "/OLD/task/OLD-1", task("OLD-1", "Pending", "taken"), "belongs to another file");
        live.server.missions.update("exchecktemplates", m -> org.jtak.core.Missions.list(m, "contents").removeIf(c -> "OLD-1".equals(c.get("uid"))));
        String hash = Json.str(live.server.files.get("OLD-1"), "hash", "");
        live.expect(201, BLUE, "PUT", CHECKLIST + "/OLD/task/" + hash, task(hash, "Pending", "named like a content hash"));
    }

    @Test
    void idsThatAreNoFileNamesAreReplaced() throws Exception {
        for (String odd : List.of("a/b", "a\\b", "a&#0;b", "x".repeat(300))) {
            String uid = live.expect(200, BLUE, "POST", TEMPLATE, checklist(odd, "Odd id", task("", "Pending", "v")));
            assertEquals(36, uid.length(), odd + " became " + uid);
        }
        try (HttpClient http = HttpClient.newHttpClient()) {
            for (String[] sent : new String[][] {{"application/xml", "200", checklist("TYPED", "Typed")}, {"text/xml", "400", "a,b"}}) {
                var answer = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + live.config.httpPort + TEMPLATE)).header("Authorization", ServerTest.basic(BLUE, LiveServer.PASSWORD))
                        .header("Content-Type", sent[0]).POST(HttpRequest.BodyPublishers.ofString(sent[2])).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(Integer.parseInt(sent[1]), answer.statusCode(), answer.body());
            }
        }
    }

    @Test
    void aTaskIsCompletedOnlyFromPending() throws Exception {
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/Progress?group=Blue", null);
        live.server.missions.update("Progress", m -> Missions.list(m, "externalData").add(Json.map("id", "another tool", "notes", "left alone")));
        live.expect(200, BLUE, "POST", CHECKLIST, checklist("STEPS", "Steps", task("STEPS-1", "Pending", "v")));
        live.expect(200, BLUE, "PUT", CHECKLIST + "/STEPS/mission/Progress", null);
        String step = CHECKLIST + "/STEPS/task/STEPS-1?clientUid=NAMELESS-C";
        for (String bad : List.of("x", "<other/>", task("STEPS-9", "Pending", "v"))) {
            live.expect(400, BLUE, "PUT", step, bad, "matching uid");
        }
        try (ServerTest.TakClient nameless = live.connect(BLUE)) {
            nameless.send(LiveServer.event("NAMELESS-C", "a-f-G", 1, 1).replaceAll("<contact[^>]*/>", "<contact endpoint='*:-1:stcp'/>"));
            assertEquals("yes", ServerTest.waitFor(() -> live.server.broker.byUid("NAMELESS-C") == null ? "no" : "yes", "yes", WAIT_MILLIS));
            for (String[] change : new String[][] {{"Pending", "updated"}, {"Late", "completed"}, {"Complete", "updated"}}) {
                live.expect(200, BLUE, "PUT", step, task("STEPS-1", change[0], "v"));
                live.get(BLUE, "/Marti/api/missions/Progress", "NAMELESS-C " + change[1] + " Steps", "left alone");
            }
        }
    }

    @Test
    void aDeletedChecklistLeavesFilesThatOtherMissionsUse() throws Exception {
        live.expect(200, BLUE, "POST", CHECKLIST, checklist("SHARED", "Shared", task("SHARED-1", "Pending", "used"), task("SHARED-2", "Pending", "unused")));
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/Keeper?group=Blue", null);
        live.expect(200, BLUE, "PUT", "/Marti/api/missions/Keeper/contents", LiveServer.json("hashes", List.of(Json.str(live.server.files.get("SHARED-1"), "hash", ""))));
        live.expect(200, BLUE, "POST", EXCHECK + "SHARED/stop", null);
        assertEquals(List.of("SHARED-1"), filesMadeFor("SHARED"));
    }

    @Test
    void anonymousCallersUseChecklistsOfTheirOwnGroup() throws Exception {
        live.expect(200, LiveServer.NOBODY, "POST", TEMPLATE, checklist("OPEN-TPL", "Open", task("OPEN-TPL-1", "Pending", "v")));
        live.expect(200, LiveServer.NOBODY, "POST", CHECKLIST, checklist("OPEN", "Open run", task("OPEN-1", "Pending", "v")));
        assertEquals("anonymous", Json.str(live.server.files.get("OPEN-1"), "submitter", ""));
        assertEquals("", Json.str(live.server.missions.get("OPEN"), "creatorUser", "none"));
        live.expect(403, BLUE, "GET", CHECKLIST + "/OPEN", null, "you may not open this checklist");
    }

    @Test
    void aChecklistSentTwiceAtOnceKeepsEveryTask() throws Exception {
        for (int round = 0; round < 10; round++) {
            String uid = "TWICE-" + round;
            List<CompletableFuture<Integer>> sent = new ArrayList<>();
            for (String part : List.of("A", "B", "C")) {
                byte[] body = checklist(uid, "Twice", task(uid + part, "Pending", part)).getBytes(StandardCharsets.UTF_8);
                sent.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        return live.send(BLUE, "POST", CHECKLIST, body).statusCode();
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }));
            }
            for (var answer : sent) {
                assertEquals(200, answer.get());
            }
            live.get(BLUE, CHECKLIST + "/" + uid, uid + "A", uid + "B", uid + "C");
        }
    }
}
