package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/** Tries to read and change protected missions, other people's files and other groups' alerts. */
@Timeout(120)
class MissionProtectionTest {
    private static final String OWNER = ServerTest.basic("olga", "olgapass12");
    private static final String MATE = ServerTest.basic("milo", "milopass12");
    private static final String SECRET = "SECRETMARK";
    private static final List<String> READS = List.of("", "/changes", "/contents", "/cot", "/kml", "/log", "/archive",
            "/contacts", "/subscriptions", "/subscriptions/roles", "/feeds", "/maplayers", "/layers", "/properties");

    private static Server server;
    private static int http;

    @BeforeAll
    static void start() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        Path dir = Files.createTempDirectory("jtak-mission-protection");
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = ServerTest.freePort();
        c.udpPort = TestPorts.free();
        c.tlsPort = ServerTest.freePort();
        http = ServerTest.freePort();
        c.httpPort = http;
        c.httpsPort = ServerTest.freePort();
        c.enrollPort = ServerTest.freePort();
        c.save(dir.resolve("config.json"));
        server = new Server(dir, "test");
        List<String> blue = List.of("Blue");
        server.directory.putUser("olga", "olgapass12", false, blue, blue);
        server.directory.putUser("milo", "milopass12", false, blue, blue);
        server.start();
        makeMission("LOCKED", "&password=Locked-2026");
        makeMission("INVITED", "&inviteOnly=true");
        makeMission("OPEN", "");
    }

    @AfterAll
    static void stop() throws Exception {
        server.close();
    }

    private static void makeMission(String name, String options) throws Exception {
        ok(call("PUT", "/Marti/api/missions/" + name + "?creatorUid=OLGA-DEVICE" + options, OWNER, null));
        ok(call("POST", "/Marti/api/missions/logs/entries", OWNER,
                "{\"missionNames\":[\"" + name + "\"],\"content\":\"" + SECRET + "-" + name + "\"}"));
        ok(call("PUT", "/Marti/api/missions/" + name + "/contents", OWNER, "{\"uids\":[\"" + SECRET + "-" + name + "\"]}"));
    }

    @TestFactory
    Stream<DynamicTest> aProtectedMissionHidesItsContentFromOthers() {
        return Stream.of("LOCKED", "INVITED").flatMap(mission -> READS.stream()
                .map(part -> DynamicTest.dynamicTest(mission + part, () -> {
                    HttpResponse<String> r = call("GET", "/Marti/api/missions/" + mission + part, MATE, null);
                    assertTrue(r.statusCode() == 401 || r.statusCode() == 403, r.statusCode() + " " + r.body());
                    ok(call("GET", "/Marti/api/missions/" + mission + part, OWNER, null));
                    ok(call("GET", "/Marti/api/missions/OPEN" + part, MATE, null));
                })));
    }

    @TestFactory
    Stream<DynamicTest> listsShowProtectedMissionsWithoutTheirContent() {
        return Stream.of("/Marti/api/missions?passwordProtected=true", "/Marti/api/pagedmissions", "/api/missions",
                "/Marti/api/missions/all/logs").map(path -> DynamicTest.dynamicTest(path, () -> {
                    String seen = call("GET", path, MATE, null).body();
                    assertFalse(seen.contains(SECRET + "-LOCKED") || seen.contains(SECRET + "-INVITED"), seen);
                    assertTrue(call("GET", path, OWNER, null).body().contains(SECRET), "the owner sees the content");
                }));
    }

    @Test
    void theDashboardAsksForAnInvitation() throws Exception {
        assertEquals(403, call("GET", "/api/missions/LOCKED", MATE, null).statusCode());
        ok(call("GET", "/api/missions/LOCKED", OWNER, null));
    }

    @Test
    void thePasswordStillOpensAMission() throws Exception {
        ok(call("GET", "/Marti/api/missions/LOCKED?password=Locked-2026", MATE, null));
        makeMission("JOINED", "&password=Joined-2026");
        assertEquals(401, call("PUT", "/Marti/api/missions/JOINED/subscription?uid=MILO-DEVICE&password=no", MATE, null)
                .statusCode());
        ok(call("PUT", "/Marti/api/missions/JOINED/subscription?uid=MILO-DEVICE&password=Joined-2026", MATE, null));
        assertTrue(ok(call("GET", "/Marti/api/missions/JOINED/log", MATE, null)).contains(SECRET),
                "a member reads the mission");
    }

    @Test
    void anInvitationOnlyLetsInTheInvitedUser() throws Exception {
        makeMission("PARTY", "&inviteOnly=true");
        assertEquals(403, call("GET", "/Marti/api/missions/PARTY/token", MATE, null).statusCode(),
                "the token route skipped the invitation");
        ok(call("PUT", "/Marti/api/missions/PARTY/invite/username/someone?creatorUid=OLGA-DEVICE", OWNER, null));
        String listed = ok(call("GET", "/Marti/api/missions/PARTY/invitations", MATE, null));
        assertFalse(listed.contains("\"token\":\"ey"), "someone else's invitation came with its token: " + listed);

        ok(call("PUT", "/Marti/api/missions/PARTY/invite/username/milo?creatorUid=OLGA-DEVICE", OWNER, null));
        ok(call("GET", "/Marti/api/missions/PARTY", MATE, null));
        ok(call("PUT", "/Marti/api/missions/PARTY/subscription?uid=MILO-DEVICE", MATE, null));
    }

    @Test
    void aChecklistCannotReplaceOrDeleteAnotherFile() throws Exception {
        Map<String, Object> file = Json.parseObject(ok(call("POST", "/api/files?name=plan.txt", OWNER, "the plan")));
        String uid = Json.str(file, "uid", "");
        String hash = Json.str(file, "hash", "");
        assertFalse(uid.isEmpty() || hash.isEmpty(), file.toString());

        HttpResponse<String> replaced = call("POST", "/Marti/api/excheck/checklist?clientUid=MILO-DEVICE", MATE,
                checklist("CL-REPLACE", uid));
        assertEquals(409, replaced.statusCode(), replaced.body());
        assertFileKept(uid, hash);

        ok(call("POST", "/Marti/api/excheck/checklist?clientUid=MILO-DEVICE", MATE, checklist("CL-DELETE", "TASK-1")));
        ok(call("PUT", "/Marti/api/missions/CL-DELETE/contents", MATE, "{\"hashes\":[\"" + hash + "\"]}"));
        call("PUT", "/Marti/api/excheck/checklist/CL-DELETE/task/" + uid, MATE,
                "<checklistTask><uid>" + uid + "</uid></checklistTask>");
        assertFileKept(uid, hash);
        ok(call("DELETE", "/Marti/api/excheck/checklist/CL-DELETE?clientUid=MILO-DEVICE", MATE, null));
        assertFileKept(uid, hash);
        assertEquals(null, server.files.get("TASK-1"), "the checklist's own task went with it");
    }

    @Test
    void listingAnotherChecklistsTaskGivesNoControlOverIt() throws Exception {
        ok(call("POST", "/Marti/api/excheck/checklist?clientUid=OLGA-DEVICE", OWNER, checklist("CL-OWNED", "TASK-OWNED")));
        String hash = Json.str(server.files.get("TASK-OWNED"), "hash", "");
        ok(call("POST", "/Marti/api/excheck/checklist?clientUid=MILO-DEVICE", MATE, checklist("CL-TRAP", "TASK-TRAP")));
        ok(call("PUT", "/Marti/api/missions/CL-TRAP/contents", MATE, "{\"hashes\":[\"" + hash + "\"]}"));
        String listed = "/Marti/api/excheck/checklist/CL-TRAP/task/TASK-OWNED";
        assertEquals(409, call("PUT", listed, MATE, "<checklistTask><uid>TASK-OWNED</uid></checklistTask>").statusCode());
        ok(call("DELETE", listed, MATE, null));
        assertFileKept("TASK-OWNED", hash);
        ok(call("PUT", "/Marti/api/excheck/checklist/CL-OWNED/task/TASK-OWNED", MATE,
                "<checklistTask><uid>TASK-OWNED</uid><status>Complete</status></checklistTask>"));
    }

    @Test
    void aChecklistCannotBeOverwrittenThroughItsTasks() throws Exception {
        ok(call("POST", "/Marti/api/excheck/checklist?clientUid=OLGA-DEVICE", OWNER, checklist("CL-SELF", "TASK-SELF")));
        String path = "/Marti/api/excheck/checklist/CL-SELF/task/CL-SELF";
        assertEquals(404, call("PUT", path, OWNER, "<checklistTask><uid>CL-SELF</uid></checklistTask>").statusCode());
        assertEquals(404, call("DELETE", path, OWNER, null).statusCode());
        assertTrue(ok(call("GET", "/Marti/api/excheck/checklist/CL-SELF", OWNER, null)).contains("TASK-SELF"));
    }

    @Test
    void aChecklistKeepsItsPassword() throws Exception {
        ok(call("POST", "/Marti/api/excheck/checklist?clientUid=OLGA-DEVICE", OWNER, checklist("CL-LOCKED", "TASK-LOCKED")));
        ok(call("PUT", "/Marti/api/missions/CL-LOCKED/password?password=Locked-2026&creatorUid=OLGA-DEVICE", OWNER, null));
        String base = "/Marti/api/excheck/checklist/";
        for (String path : List.of("CL-LOCKED", "CL-LOCKED/status", "CL-LOCKED/task/TASK-LOCKED")) {
            assertEquals(403, call("GET", base + path, MATE, null).statusCode(), path);
            ok(call("GET", base + path, OWNER, null));
        }
        assertEquals(403, call("POST", base.substring(0, base.length() - 1), MATE, checklist("CL-LOCKED", "TASK-LOCKED")).statusCode());
        assertFalse(ok(call("GET", base + "active", MATE, null)).contains("CL-LOCKED"));
        assertTrue(ok(call("GET", base + "active", OWNER, null)).contains("CL-LOCKED"));
    }

    private static String checklist(String uid, String task) {
        return "<checklist><checklistDetails><uid>" + uid + "</uid><name>" + uid + "</name></checklistDetails>"
                + "<checklistTasks><checklistTask><uid>" + task + "</uid></checklistTask></checklistTasks></checklist>";
    }

    private static void assertFileKept(String uid, String hash) {
        Map<String, Object> now = server.files.get(uid);
        assertNotNull(now, "the file is gone");
        assertEquals(hash, Json.str(now, "hash", ""));
        assertEquals("olga", Json.str(now, "submitter", ""));
    }

    @Test
    void anotherGroupCannotSilenceAnEmergency() throws Exception {
        raise("RED-ALERT", "b-a-o-tbl", "Red");
        assertTrue(repeats("RED-ALERT"), "the alert repeats until someone cancels it");
        call("GET", "/Marti/api/repeater/remove/RED-ALERT", MATE, null);
        assertTrue(repeats("RED-ALERT"), "the repeat call silenced another group's alert");
        raise("RED-ALERT", "b-a-o-can", "Blue");
        assertTrue(repeats("RED-ALERT"), "a cancel event silenced another group's alert");
        raise("RED-ALERT", "b-a-o-can", "Red");
        assertFalse(repeats("RED-ALERT"), "a teammate can cancel the alert");

        raise("BLUE-ALERT", "b-a-o-tbl", "Blue");
        ok(call("GET", "/Marti/api/repeater/remove/BLUE-ALERT", MATE, null));
        assertFalse(repeats("BLUE-ALERT"));
    }

    private static String missionField(String mission, String field) {
        return Json.str(server.missions.get(mission), field, "");
    }

    @Test
    void aMemberCannotInviteAnyoneAsOwner() throws Exception {
        makeMission("RANKS", "");
        ok(call("PUT", "/Marti/api/missions/RANKS/subscription?uid=MILO-DEVICE", MATE, null));
        String as = "/Marti/api/missions/RANKS/invite/clientuid/MILO-DEVICE?creatorUid=MILO-DEVICE&role=";
        assertEquals(403, call("PUT", as + "MISSION_OWNER", MATE, null).statusCode());
        ok(call("PUT", as + "MISSION_SUBSCRIBER", MATE, null));
        ok(call("PUT", as + "MISSION_OWNER", OWNER, null));
    }

    @Test
    void changingThePasswordEndsOldMissionTokens() throws Exception {
        List<String> everyone = List.of(server.config().anonymousGroup);
        server.directory.putUser("rory", "rorypass12", false, everyone, everyone);
        String rory = ServerTest.basic("rory", "rorypass12");
        String mission = "/Marti/api/missions/ROTATE";
        ok(call("PUT", mission + "?creatorUid=RORY-DEVICE&password=First-2026", rory, null));
        String joined = ok(call("PUT", mission + "/subscription?uid=GUEST-DEVICE&password=First-2026", null, null));
        String token = "Bearer " + Json.str(Json.obj(Json.parseObject(joined), "data"), "token", "");
        ok(call("GET", mission, token, null));
        ok(call("PUT", mission + "/password?password=Second-2026", rory, null));
        assertEquals(401, call("GET", mission, token, null).statusCode(), "the old token still opens the mission");
    }

    @Test
    void removingASubscriberEndsItsMissionToken() throws Exception {
        List<String> everyone = List.of(server.config().anonymousGroup);
        server.directory.putUser("rory", "rorypass12", false, everyone, everyone);
        String rory = ServerTest.basic("rory", "rorypass12");
        String mission = "/Marti/api/missions/REMOVE";
        ok(call("PUT", mission + "?creatorUid=RORY-DEVICE&password=First-2026", rory, null));
        String joined = ok(call("PUT", mission + "/subscription?uid=GUEST-DEVICE&password=First-2026", null, null));
        String token = "Bearer " + Json.str(Json.obj(Json.parseObject(joined), "data"), "token", "");
        ok(call("PUT", mission + "/role?clientUid=GUEST-DEVICE&creatorUid=RORY-DEVICE", rory, null));
        assertEquals(401, call("GET", mission, token, null).statusCode(), "a removed device still opens the mission");
    }

    @Test
    void leavingEndsATokenThatWasMadeForSomeoneElse() throws Exception {
        List<String> everyone = List.of(server.config().anonymousGroup);
        for (String name : List.of("rory", "gwen")) {
            server.directory.putUser(name, name + "pass12", false, everyone, everyone);
        }
        String mission = "/Marti/api/missions/LEAVE";
        ok(call("PUT", mission + "?creatorUid=RORY-DEVICE&password=First-2026&defaultRole=MISSION_READONLY_SUBSCRIBER", ServerTest.basic("rory", "rorypass12"), null));
        String joining = mission + "/subscription?uid=%s&password=First-2026";
        String gwen = ok(call("PUT", joining.formatted("GWEN-DEVICE"), ServerTest.basic("gwen", "gwenpass12"), null));
        String guest = ok(call("PUT", joining.formatted("GUEST-DEVICE"), null, null));
        String ofGwen = "Bearer " + Json.str(Json.obj(Json.parseObject(gwen), "data"), "token", "");
        String ofGuest = "Bearer " + Json.str(Json.obj(Json.parseObject(guest), "data"), "token", "");
        ok(call("DELETE", mission + "/subscription?uid=GUEST-DEVICE", ofGuest, null));
        ok(call("GET", mission, ofGuest, null));
        assertEquals(403, call("PUT", mission + "/keywords", ofGuest, "[\"new\"]").statusCode(), "a token gave more than the usual role");
        ok(call("DELETE", mission + "/subscription?uid=GWEN-DEVICE", ofGwen, null));
        assertEquals(401, call("GET", mission, ofGwen, null).statusCode(), "the token of a removed member still opens the mission");
    }

    @Test
    void readingASettingLeavesItAlone() throws Exception {
        makeMission("SETTINGS", "&password=Keep-2026");
        ok(call("PUT", "/Marti/api/missions/SETTINGS/keywords", OWNER, "[\"alpha\"]"));
        String hash = missionField("SETTINGS", "passwordHash");
        assertTrue(ok(call("GET", "/Marti/api/missions/SETTINGS/keywords", OWNER, null)).contains("alpha"));
        call("GET", "/Marti/api/missions/SETTINGS/password", OWNER, null);
        assertEquals(List.of("alpha"), Json.strings(server.missions.get("SETTINGS"), "keywords"));
        assertEquals(hash, missionField("SETTINGS", "passwordHash"));
    }

    @Test
    void aGroupInvitationLetsInEveryMember() throws Exception {
        makeMission("GROUPED", "&inviteOnly=true");
        ok(call("PUT", "/Marti/api/missions/GROUPED/invite/group/Blue?creatorUid=OLGA-DEVICE", OWNER, null));
        server.directory.putUser("pete", "petepass12", false, List.of("Blue"), List.of("Blue"));
        ok(call("PUT", "/Marti/api/missions/GROUPED/subscription?uid=MILO-DEVICE", MATE, null));
        ok(call("PUT", "/Marti/api/missions/GROUPED/subscription?uid=PETE-DEVICE", ServerTest.basic("pete", "petepass12"), null));
    }

    @Test
    void aRoleChangeReachesEveryDeviceOfTheUser() throws Exception {
        makeMission("DEVICES", "");
        ok(call("PUT", "/Marti/api/missions/DEVICES/subscription?uid=MILO-PHONE", MATE, null));
        ok(call("PUT", "/Marti/api/missions/DEVICES/subscription?uid=MILO-TABLET", MATE, null));
        ok(call("POST", "/Marti/api/missions/DEVICES/subscription", OWNER,
                "[{\"username\":\"milo\",\"role\":{\"type\":\"MISSION_READONLY_SUBSCRIBER\"}}]"));
        List<String> roles = org.jtak.core.Missions.list(server.missions.get("DEVICES"), "subs").stream()
                .filter(x -> Json.str(x, "username", "").equals("milo")).map(x -> Json.str(x, "role", "")).toList();
        assertEquals(List.of("MISSION_READONLY_SUBSCRIBER", "MISSION_READONLY_SUBSCRIBER"), roles);
    }

    @Test
    void editingADeletedLogEntryIsRefused() throws Exception {
        assertEquals(404, call("PUT", "/Marti/api/missions/logs/entries", OWNER,
                "{\"id\":\"gone\",\"missionNames\":[\"OPEN\"],\"content\":\"late edit\"}").statusCode());
    }

    @Test
    void readingNeverInvitesOrUnlinks() throws Exception {
        makeMission("READER", "");
        ok(call("PUT", "/Marti/api/missions/READER/parent/OPEN", OWNER, null));
        assertEquals(201, call("POST", "/Marti/api/missions/READER/externaldata", OWNER, "{\"id\":\"x\"}").statusCode());
        String before = Json.write(server.missions.get("READER"));
        for (String page : List.of("/invite/group/Blue", "/parent/OPEN", "/externaldata", "/externaldata/x", "/expiration?expiration=5",
                "/keywords/x", "/password?password=x", "/role?clientUid=X", "/contents")) {
            call("GET", "/Marti/api/missions/READER" + page, OWNER, null);
        }
        assertEquals(before, Json.write(server.missions.get("READER")));
    }

    @Test
    void aLogEntryIsSavedInEveryMissionOrInNone() throws Exception {
        makeMission("LOGGED", "");
        String entries = "/Marti/api/missions/logs/entries";
        int saved = org.jtak.core.Missions.list(server.missions.get("LOGGED"), "logs").size();
        assertEquals(404, call("POST", entries, OWNER, "{\"missionNames\":[\"LOGGED\",\"NOWHERE\"],\"content\":\"half\"}").statusCode());
        assertEquals(saved, org.jtak.core.Missions.list(server.missions.get("LOGGED"), "logs").size());
        ok(call("POST", entries, OWNER, "{\"id\":\"timed\",\"missionNames\":[\"LOGGED\"],\"content\":\"new\"}"));
        assertTrue(ok(call("PUT", entries, OWNER, "{\"id\":\"timed\",\"missionNames\":[\"LOGGED\"],\"content\":\"new\","
                + "\"dtg\":\"2026-01-02T03:04:05Z\"}")).contains("2026-01-02T03:04:05"));
    }

    @Test
    void someoneElsesCopyOfALogIdDoesNotBlockDeletingIt() throws Exception {
        ok(call("PUT", "/Marti/api/missions/A-READONLY?creatorUid=OLGA-DEVICE&defaultRole=MISSION_READONLY_SUBSCRIBER", OWNER, null));
        ok(call("PUT", "/Marti/api/missions/MILO-OWN?creatorUid=MILO-DEVICE", MATE, null));
        String entries = "/Marti/api/missions/logs/entries";
        ok(call("POST", entries, OWNER, "{\"id\":\"twin\",\"missionNames\":[\"A-READONLY\"],\"content\":\"hers\"}"));
        ok(call("POST", entries, MATE, "{\"id\":\"twin\",\"missionNames\":[\"MILO-OWN\"],\"content\":\"his\"}"));
        ok(call("DELETE", entries + "/twin", MATE, null));
        assertEquals(403, call("DELETE", entries + "/twin", MATE, null).statusCode());
        assertEquals(1, org.jtak.core.Missions.list(server.missions.get("A-READONLY"), "logs").size());
    }

    @Test
    void aMissionNameMayHoldASlash() throws Exception {
        ok(call("PUT", "/Marti/api/missions/North%2FSouth?creatorUid=OLGA-DEVICE", OWNER, null));
        assertTrue(ok(call("GET", "/Marti/api/missions/North%2FSouth", OWNER, null)).contains("North/South"));
    }

    @Test
    void linkingAChecklistKeepsItsColumns() throws Exception {
        String xml = checklist("CL-COLUMNS", "TASK-C").replace("<checklistTasks>",
                "<checklistColumns><checklistColumn><columnName>Item</columnName></checklistColumn></checklistColumns><checklistTasks>");
        ok(call("POST", "/Marti/api/excheck/checklist?clientUid=OLGA-DEVICE", OWNER, xml));
        ok(call("PUT", "/Marti/api/excheck/checklist/CL-COLUMNS/mission/OPEN?clientUid=OLGA-DEVICE", OWNER, null));
        assertTrue(ok(call("GET", "/Marti/api/excheck/checklist/CL-COLUMNS", OWNER, null)).contains("columnName"));
    }

    @Test
    void nobodyCanPublishKeysForAnotherUsersDevice() throws Exception {
        String path = "/Marti/api/signal/identity?clientUid=OLGA-DEVICE";
        java.util.function.IntFunction<String> bundle = id -> "{\"deviceId\":" + id + ",\"identityKey\":\"key\"}";
        ok(call("POST", path, OWNER, bundle.apply(1)));
        assertEquals(403, call("POST", path, MATE, bundle.apply(-1)).statusCode());
    }

    @Test
    void replacingAFileDeletesItsOldContent() throws Exception {
        String path = "/Marti/sync/upload?name=map.txt&uid=HOURLY-MAP";
        ok(call("POST", path, OWNER, "first map"));
        String old = Json.str(server.files.get("HOURLY-MAP"), "hash", "");
        ok(call("POST", path, OWNER, "second map"));
        assertFalse(server.files.exists(old), "the replaced content is still on disk");
        assertTrue(server.files.exists(Json.str(server.files.get("HOURLY-MAP"), "hash", "")));
    }

    @Test
    void aTimeThatIsNotATimeIsRefused() throws Exception {
        assertEquals(400, call("GET", "/Marti/ExportMissionKML?startTime=yesterday", OWNER, null).statusCode());
    }

    @Test
    void ordinaryUsersDoNotSeeAddresses() throws Exception {
        try (java.net.Socket device = new java.net.Socket("127.0.0.1", server.config().tcpPort)) {
            CotEvent sa = CotEvent.create("SEEN-DEVICE", "a-f-G-U-C", 60);
            sa.detail.add("contact").attr("callsign", "Seen").attr("endpoint", "*:-1:stcp");
            device.getOutputStream().write(sa.toXmlString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            device.getOutputStream().flush();
            java.time.Instant end = java.time.Instant.now().plusSeconds(5);
            while (server.broker.byUid("SEEN-DEVICE") == null && java.time.Instant.now().isBefore(end)) {
                Thread.onSpinWait();
            }
            server.directory.putUser("lena", "lenapass12", false, List.of("__ANON__"), List.of("__ANON__"));
            String seen = ok(call("GET", "/Marti/api/users/all", ServerTest.basic("lena", "lenapass12"), null));
            assertTrue(seen.contains("SEEN-DEVICE"), seen);
            assertFalse(seen.contains("127.0.0.1"), seen);
        }
    }

    private static void raise(String uid, String type, String group) {
        CotEvent alert = CotEvent.create(uid, type, 60);
        alert.detail.add("emergency").attr("type", "911 Alert");
        server.broker.publish(new Message(alert, null, Set.of(group)));
    }

    private static boolean repeats(String uid) {
        return server.broker.repeating().stream().anyMatch(m -> m.event.uid.equals(uid));
    }

    private static String ok(HttpResponse<String> r) {
        assertTrue(r.statusCode() >= 200 && r.statusCode() < 300, r.request().uri() + " " + r.statusCode() + " " + r.body());
        return r.body();
    }

    private static HttpResponse<String> call(String method, String path, String auth, String body) throws Exception {
        HttpRequest.BodyPublisher sent = body == null
                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http + path))
                .header("Content-Type", "application/json").method(method, sent);
        if (auth != null) {
            b.header("Authorization", auth);
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Such an entry was saved as if it had happened in 1970. */
    @Test
    void aLogEntryWithoutAReadableTimeGetsTheTimeItArrived() throws Exception {
        String entries = "/Marti/api/missions/logs/entries";
        for (String name : List.of("TIMED-A", "TIMED-B")) {
            assertEquals(201, call("PUT", "/Marti/api/missions/" + name + "?creatorUid=o-1", OWNER, null).statusCode());
        }
        String both = "\"missionNames\":[\"TIMED-A\",\"TIMED-B\"],\"creatorUid\":\"o-1\"";
        String before = java.time.Instant.now().minusSeconds(1).toString();
        assertEquals(201, call("PUT", entries, OWNER, "{" + both + ",\"content\":\"odd\",\"dtg\":\"yesterday noon\"}").statusCode());
        Map<String, Object> odd = org.jtak.core.Missions.list(server.missions.get("TIMED-B"), "logs").getFirst();
        assertTrue(Json.str(odd, "dtg", "").compareTo(before) > 0, odd.toString());
        String id = Json.str(odd, "id", "");
        assertEquals(200, call("PUT", entries, OWNER, "{" + both + ",\"id\":\"" + id + "\",\"content\":\"moved\",\"dtg\":\"2026-12-24T10:00:00Z\"}").statusCode());
        assertEquals(200, call("PUT", entries, OWNER, "{" + both + ",\"id\":\"" + id + "\",\"content\":\"again\",\"dtg\":\"soon\"}").statusCode());
        for (String name : List.of("TIMED-A", "TIMED-B")) {
            Map<String, Object> log = org.jtak.core.Missions.list(server.missions.get(name), "logs").getFirst();
            assertEquals("again 2026-12-24T10:00:00Z", log.get("content") + " " + log.get("dtg"));
        }
    }
}
