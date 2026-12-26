package org.jtak;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.RED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Creating, listing, changing and deleting missions, and the addresses that lead nowhere. */
class MissionPagesTest {
    private static final String MISSIONS = "/Marti/api/missions";
    private static final String PAGED = "/Marti/api/pagedmissions";
    private LiveServer live;

    @BeforeEach
    void start() throws Exception {
        live = new LiveServer(c -> {
        });
    }

    @AfterEach
    void stop() {
        live.close();
    }

    private Map<String, Object> made(String who, String nameAndQuery) throws Exception {
        String answer = live.expect(201, who, "PUT", MISSIONS + "/" + nameAndQuery, "", "\"token\"");
        return Json.objects(Json.parseObject(answer), "data").getFirst();
    }

    private String upload(String who, String name) throws Exception {
        return Json.str(Json.parseObject(live.expect(200, who, "POST", "/api/files?name=" + name, "content of " + name)), "hash", "");
    }

    @Test
    void addressesThatLeadNowhereSayNotFound() throws Exception {
        made(BLUE, "alpha?creatorUid=B-1");
        for (String call : List.of("POST ", "GET /all/things", "GET /guid", "PATCH /logs/entries", "PATCH /alpha", "GET /alpha/nothing", "PATCH /alpha/subscription",
                "PATCH /alpha/contents", "GET /alpha/password", "GET /alpha/expiration", "GET /alpha/invite", "PUT /alpha/invite", "GET /alpha/copy", "GET /alpha/send",
                "GET /alpha/feed/one", "PATCH /alpha/feed", "GET /alpha/maplayers/one", "PATCH /alpha/maplayers", "GET /alpha/content/x/keywords", "PUT /alpha/uid/x/other",
                "GET /alpha/externaldata/a/b")) {
            String[] parts = call.split(" ", -1);
            live.expect(404, BLUE, parts[0], MISSIONS + parts[1], parts[0].equals("GET") ? null : "", "not found");
        }
        String guid = Json.str(live.server.missions.get("alpha"), "guid", "");
        live.expect(404, BLUE, "PUT", MISSIONS + "/guid/" + guid, "", "not found");
        live.get(BLUE, MISSIONS + "/guid/" + guid, "\"alpha\"");
        live.expect(404, BLUE, "GET", MISSIONS + "/guid/none", null);
    }

    @Test
    void newMissionsTakeTheirSettingsFromTheAddress() throws Exception {
        Map<String, Object> m = made(BLUE, "alpha?creatorUid=B-1&group=Blue&tool=&defaultRole=MISSION_READONLY_SUBSCRIBER&inviteOnly=true&expiration=-1&keywords=a,b&keywords=c&description=First");
        assertEquals(List.of("a", "b", "c"), m.get("keywords"));
        assertEquals(List.of("public", "First", true), List.of(m.get("tool"), m.get("description"), m.get("inviteOnly")));
        assertEquals("MISSION_READONLY_SUBSCRIBER", Json.str(Json.obj(m, "defaultRole"), "type", ""));
        live.expect(400, BLUE, "PUT", MISSIONS + "/beta?expiration=soon", "", "expiration must be seconds since 1970 or -1");
        assertNull(live.server.missions.get("beta"), "a refused mission was kept");
        live.expect(400, BLUE, "PUT", MISSIONS + "/alpha?expiration=soon&description=Second", "", "expiration must be");
        assertEquals("First", live.server.missions.get("alpha").get("description"), "a refused change was kept");
        live.expect(403, BLUE, "PUT", MISSIONS + "/beta?group=Red", "", "not a member of group Red");
        live.expect(404, ADMIN, "PUT", MISSIONS + "/beta?group=Nowhere", "", "group not found: Nowhere");
        live.expect(403, RED, "PUT", MISSIONS + "/alpha?description=Mine", "", "only the mission owner");
        live.addUser("bea", false, "Blue");
        live.expect(403, "bea", "PUT", MISSIONS + "/alpha?description=Mine", "", "only the mission owner");
    }

    private void policy(Object... values) throws Exception {
        live.expect(200, ADMIN, "PUT", "/api/config", LiveServer.json("missionPolicy", Json.map(values)));
    }

    @Test
    void theServerDecidesWhoCreatesAndDeletesMissions() throws Exception {
        policy("createGroupsRegex", "^Blue$", "deleteRequiresOwner", true, "allowGroupChange", true);
        live.expect(403, RED, "PUT", MISSIONS + "/red", "", "not in a group allowed to create missions");
        live.expect(201, ADMIN, "PUT", MISSIONS + "/shared?group=Blue&group=Red&defaultRole=MISSION_OWNER", "");
        made(BLUE, "alpha?creatorUid=B-1");
        live.addUser("bea", false, "Blue", "White");
        live.expect(200, BLUE, "PUT", MISSIONS + "/alpha?creatorUid=B-1&group=Blue", "", "\"groups\":[\"Blue\"]");
        live.expect(403, "bea", "DELETE", MISSIONS + "/alpha?creatorUid=W-1", null);
        policy("createGroupsRegex", "[");
        live.expect(403, BLUE, "PUT", MISSIONS + "/beta", "", "not in a group allowed to create missions");
        live.expect(201, ADMIN, "PUT", MISSIONS + "/beta", "");
        live.expect(200, BLUE, "DELETE", MISSIONS + "/alpha", null, "\"alpha\"");
        assertNull(live.server.missions.get("alpha"));
    }

    @Test
    void missionsAreListedInPages() throws Exception {
        made(BLUE, "Charlie?creatorUid=U-1&keywords=fire");
        made(BLUE, "alpha?creatorUid=U-3&tool=other&password=secret-pass");
        made(BLUE, "bravo?creatorUid=U-2&keywords=water");
        assertEquals("alpha bravo Charlie", names(""));
        assertEquals("Charlie bravo alpha", names("?ascending=false"));
        assertEquals("Charlie alpha bravo", names("?sort=createTime"));
        assertEquals("Charlie bravo alpha", names("?sort=creatorUid"));
        assertEquals("bravo Charlie", names("?passwordProtected=false"));
        assertEquals("alpha", names("?tool=other"));
        assertEquals("bravo", names("?nameFilter=RAV"));
        assertEquals("Charlie", names("?uidFilter=U-1"));
        assertEquals("bravo Charlie", names("?keywordFilter=fire&keywordFilter=water"));
        assertEquals("", names("?groupFilter=Red"));
        assertEquals("bravo", names("?pagesize=1&page=1"));
        assertEquals("", names("?pagesize=0&page=99999999999"));
        live.get(BLUE, PAGED + "?limit=1", "\"total\":3");
        live.get(RED, PAGED, "\"total\":0");
        live.get(BLUE, MISSIONS + "?tool=other&passwordProtected=true", "alpha", "!bravo");
        live.get(BLUE, MISSIONS, "bravo", "!alpha");
    }

    private String names(String query) throws Exception {
        List<String> out = Json.objects(Json.parseObject(live.get(BLUE, PAGED + query)), "data").stream().map(m -> Json.str(m, "name", "")).toList();
        return String.join(" ", out);
    }

    @Test
    void changesCanBeLimitedAndShortened() throws Exception {
        made(BLUE, "alpha?creatorUid=B-1");
        String hash = upload(BLUE, "one.txt");
        String contents = MISSIONS + "/alpha/contents?creatorUid=B-1";
        for (int i = 0; i < 2; i++) {
            live.expect(200, BLUE, "PUT", contents, LiveServer.json("hashes", List.of(hash)));
            live.expect(200, BLUE, "DELETE", contents + "&hash=" + hash, null);
        }
        String feed = Json.str(Json.obj(Json.parseObject(live.expect(200, ADMIN, "POST", "/Marti/api/datafeeds", LiveServer.json("name", "planes", "port", ServerTest.freePort()))), "data"), "uuid", "");
        live.expect(200, BLUE, "POST", MISSIONS + "/alpha/feed?creatorUid=B-1&dataFeedUid=" + feed, "");
        live.expect(200, BLUE, "POST", MISSIONS + "/alpha/maplayers?creatorUid=B-1", "{\"name\":\"streets\",\"type\":\"xyz\",\"url\":\"https://tiles.example/{z}/{x}/{y}.png\"}");
        String changes = MISSIONS + "/alpha/changes";
        String all = live.get(BLUE, changes + "?squashed=false", "CREATE_MISSION", "ADD_CONTENT", "REMOVE_CONTENT", "missionFeed", "mapLayer");
        assertEquals(3, all.split("\"ADD_CONTENT\"", -1).length - 1, "the file twice and the map layer once");
        live.get(BLUE, changes + "?end=2020-01-01T00:00:00Z", "!CREATE_MISSION");
        live.get(BLUE, changes + "?start=2020-01-01T00:00:00Z&end=2099-01-01T00:00:00Z", "CREATE_MISSION");
        live.get(BLUE, changes + "?secago=600", "CREATE_MISSION");
        live.get(BLUE, MISSIONS + "/alpha?changes=true&logs=true", "missionChanges", "\"logs\"");
        String latest = live.get(BLUE, changes + "?squashed=true", "CREATE_MISSION", "missionFeed", "mapLayer");
        assertEquals(1, latest.split("\"ADD_CONTENT\"", -1).length - 1, "only the map layer, as the file was removed last");
        live.get(BLUE, MISSIONS + "/alpha/feeds", "planes");
        live.get(BLUE, MISSIONS + "/alpha/maplayers", "streets");
    }

    @Test
    void deletingAMissionWithItsFilesKeepsFilesStillInUse() throws Exception {
        made(BLUE, "alpha?creatorUid=B-1");
        made(BLUE, "beta?creatorUid=B-1");
        String own = upload(BLUE, "own.txt");
        String shared = upload(BLUE, "shared.txt");
        String foreign = upload(ADMIN, "foreign.txt");
        live.expect(200, BLUE, "PUT", MISSIONS + "/alpha/contents?creatorUid=B-1", LiveServer.json("hashes", List.of(own, shared, foreign)));
        live.expect(200, BLUE, "PUT", MISSIONS + "/beta/contents?creatorUid=B-1", LiveServer.json("hashes", List.of(shared)));
        String guid = Json.str(live.server.missions.get("alpha"), "guid", "");
        live.expect(404, BLUE, "DELETE", MISSIONS + "?guid=none", null, "mission not found");
        live.expect(200, BLUE, "DELETE", MISSIONS + "?deepDelete=true&guid=" + guid, null, "\"alpha\"");
        assertNull(live.server.files.get(own), "a file only this mission used was kept");
        assertNotNull(live.server.files.get(shared), "a file another mission uses was deleted");
        assertNotNull(live.server.files.get(foreign), "someone else's file was deleted");
        live.expect(200, BLUE, "DELETE", MISSIONS + "?guid=beta", null, "\"beta\"");
        assertTrue(live.get(BLUE, MISSIONS).contains("\"data\":[]"));
    }

    @Test
    void addressesAreReadInEveryFormThatTakSends() throws Exception {
        made(BLUE, "alpha?creatorUid=B-1");
        String guid = Json.str(live.server.missions.get("alpha"), "guid", "");
        for (String page : List.of("", "/invitations", "/alpha", "/exchecktemplates", "/alpha/subscriptions", "/guid/" + guid)) {
            assertEquals(200, live.send(BLUE, "HEAD", MISSIONS + page, null).statusCode(), page);
        }
        live.get(BLUE, "/Marti/api/%6dissions/alpha", "\"alpha\"");
        live.get(BLUE, "/Marti/api/%6dissions", "\"alpha\"");
        live.get(ADMIN, MISSIONS + "/all/subscriptions/guid", "B-1");
        for (String nowhere : List.of("GET /all/subscriptions/other", "GET /other/subscriptions/guid", "GET /all/other/guid", "PATCH /invitations", "PATCH /exchecktemplates",
                "GET /logs/other", "GET /logs", "PATCH /logs/entries/one", "GET /logs/entries", "PUT /alpha/content/x/other", "PUT /alpha/content/x", "PATCH /alpha/content/x/keywords",
                "GET /alpha/externaldata/a/change", "PUT /alpha/externaldata/a/other")) {
            String[] parts = nowhere.split(" ", 2);
            live.expect(404, BLUE, parts[0], MISSIONS + parts[1], parts[0].equals("GET") ? null : "");
        }
    }

    @Test
    void aParentIsNamedByNameOrId() throws Exception {
        for (String name : List.of("alpha", "beta")) {
            made(BLUE, name + "?creatorUid=B-1");
        }
        String beta = Json.str(live.server.missions.get("beta"), "guid", "");
        String parent = MISSIONS + "/alpha/parent";
        live.expect(200, BLUE, "PUT", parent + "/guid/" + beta + "?creatorUid=B-1", "");
        live.get(BLUE, parent, "\"beta\"");
        live.expect(200, BLUE, "DELETE", parent + "?creatorUid=B-1", null);
        live.expect(404, BLUE, "PUT", parent + "/guid/none?creatorUid=B-1", "", "mission not found");
        live.expect(200, BLUE, "PUT", parent + "/beta?creatorUid=B-1", "");
        live.get(BLUE, parent + "/guid/" + beta, "\"beta\"");
        live.get(BLUE, parent + "/other/" + beta, "\"beta\"");
    }

    @Test
    void namesAreShortTextOnOneLine() throws Exception {
        for (String bad : List.of("%20", "a%0Ab", "a%0Db", "a%00b", "n".repeat(2000))) {
            live.expect(400, BLUE, "PUT", MISSIONS + "/" + bad, "", "invalid mission name");
        }
        live.expect(201, BLUE, "PUT", MISSIONS + "/%20spaced%20?keywords=,a,,b%20,", "", "\"spaced\"");
        assertEquals(List.of("a", "b"), live.server.missions.get("spaced").get("keywords"));
        live.expect(201, BLUE, "PUT", MISSIONS + "/odd-role?defaultRole=captain", "", "\"type\":\"MISSION_SUBSCRIBER\"");
    }

    @Test
    void anOwnerByRoleMayChangeTheMissionOfSomeoneElse() throws Exception {
        made(BLUE, "alpha?creatorUid=B-1");
        live.addUser("bea", false, "Blue", "White");
        live.expect(201, "bea", "PUT", MISSIONS + "/alpha/subscription?uid=W-1", "");
        live.expect(403, "bea", "PUT", MISSIONS + "/alpha?creatorUid=W-1&description=Mine", "", "only the mission owner");
        live.expect(200, BLUE, "PUT", MISSIONS + "/alpha/role?creatorUid=B-1&clientUid=W-1&username=bea&role=MISSION_OWNER", "");
        live.expect(200, "bea", "PUT", MISSIONS + "/alpha?creatorUid=W-1&description=Shared&group=White", "", "Shared");
        assertEquals(List.of("Blue"), live.server.missions.get("alpha").get("groups"), "groups changed although the server does not allow it");
        policy("allowGroupChange", true);
        live.expect(200, "bea", "PUT", MISSIONS + "/alpha?creatorUid=W-1&description=Again", "", "\"groups\":[\"Blue\"]");
        live.expect(200, "bea", "PUT", MISSIONS + "/alpha?creatorUid=W-1&groups=Blue&groups=White", "", "\"groups\":[\"Blue\",\"White\"]");
    }

    @Test
    void missionsAreFoundByIdCreatorAndGroup() throws Exception {
        made(BLUE, "alpha?creatorUid=U-1");
        made(BLUE, "beta?creatorUid=U-2");
        assertEquals("beta", names("?uidFilter=" + Json.str(live.server.missions.get("beta"), "guid", "")));
        assertEquals("alpha", names("?uidFilter=U-1"));
        assertEquals("alpha beta", names("?groupFilter=Blue"));
    }

    @Test
    void changesAreListedAsTheOfficialServerListsThem() throws Exception {
        made(BLUE, "alpha?creatorUid=B-1");
        String mission = MISSIONS + "/alpha";
        live.expect(200, BLUE, "POST", "/Marti/api/cot", LiveServer.event("LISTED-MARK", "a-n-G", 1, 1));
        live.expect(200, BLUE, "PUT", mission + "/contents?creatorUid=B-1", LiveServer.json("uids", List.of("LISTED-MARK")));
        String hash = upload(BLUE, "listed.txt");
        live.expect(200, BLUE, "PUT", mission + "/contents?creatorUid=B-1", LiveServer.json("hashes", List.of(hash)));
        live.expect(200, BLUE, "DELETE", mission + "/contents?creatorUid=B-1&hash=" + hash, null);
        live.expect(200, BLUE, "PUT", mission + "/keywords", "[\"one\"]");

        String removedFile = "REMOVE_CONTENT listed.txt";
        String mark = "ADD_CONTENT LISTED-MARK";
        List<String> everyStep = List.of(removedFile, "ADD_CONTENT listed.txt", mark, "CREATE_MISSION");
        assertEquals(List.of(removedFile, mark, "CREATE_MISSION"), listed(live.get(BLUE, mission + "/changes"), "data"));
        assertEquals(everyStep, listed(live.get(BLUE, mission + "/changes?squashed=false"), "data"));
        Map<String, Object> whole = Json.objects(Json.parseObject(live.get(BLUE, mission + "?changes=true")), "data").getFirst();
        assertEquals(everyStep.reversed(), listed(Json.write(whole), "missionChanges"));
    }

    /** The kind of each change with the map item or file that it names. */
    private static List<String> listed(String answer, String field) throws Exception {
        List<String> out = new java.util.ArrayList<>();
        for (Map<String, Object> change : Json.objects(Json.parseObject(answer), field)) {
            Object item = change.getOrDefault("contentUid", Json.obj(change, "contentResource").getOrDefault("name", ""));
            out.add((change.get("type") + " " + item).strip());
        }
        return out;
    }

    @Test
    void changesOfAnOpenPeriodAreShown() throws Exception {
        made(BLUE, "alpha?creatorUid=B-1");
        String changes = MISSIONS + "/alpha/changes";
        live.get(BLUE, changes + "?end=2099-01-01T00:00:00Z", "CREATE_MISSION");
        live.get(BLUE, changes + "?start=2099-01-01T00:00:00Z", "!CREATE_MISSION");
        live.get(BLUE, changes + "?start=2020-01-01T00:00:00Z&end=2021-01-01T00:00:00Z", "!CREATE_MISSION");
    }

    @Test
    void aMissionIsDeletedWithFilesThatAreAlreadyGone() throws Exception {
        made(BLUE, "alpha?creatorUid=B-1");
        String hash = upload(BLUE, "lost.txt");
        live.expect(200, BLUE, "PUT", MISSIONS + "/alpha/contents?creatorUid=B-1", LiveServer.json("hashes", List.of(hash)));
        live.server.files.delete(Json.str(live.server.files.get(hash), "uid", ""));
        live.expect(200, BLUE, "DELETE", MISSIONS + "/alpha?deepDelete=true", null, "\"alpha\"");
        assertNull(live.server.missions.get("alpha"));
    }

    @Test
    void theReportContainerStaysOpenToEveryGroup() throws Exception {
        String reports = MISSIONS + "/citrap";
        live.get(BLUE, reports, "\"citrap\"");
        live.server.missions.update("citrap", m -> m.put("groups", List.of("Red")));
        live.get(BLUE, reports, "\"groups\":[]");
        live.server.missions.update("citrap", m -> m.put("tool", "public"));
        live.get(BLUE, reports, "\"tool\":\"citrap\"");
    }

    @Test
    void itemsAndFilesThatAreNotThereAreLeftOut() throws Exception {
        made(BLUE, "sparse?creatorUid=B-1&group=Blue");
        String hash = upload(BLUE, "gone.txt");
        live.expect(200, BLUE, "PUT", MISSIONS + "/sparse/contents?creatorUid=B-1", LiveServer.json("hashes", List.of(hash), "uids", List.of("LATER-1", "NEVER-1")));
        live.get(BLUE, MISSIONS + "/sparse/cot", "<events></events>");
        live.expect(200, BLUE, "POST", "/api/cot", LiveServer.event("LATER-1", "a-n-G", 1, 2));
        String shown = live.until(BLUE, MISSIONS + "/sparse/cot", "LATER-1");
        assertEquals(1, shown.split("<\\?xml", -1).length - 1, "an event kept its own first line: " + shown);
        java.nio.file.Files.delete(live.server.files.blob(hash));
        java.util.Map<String, String> archive = live.unzip(BLUE, MISSIONS + "/sparse/archive");
        assertTrue(archive.keySet().stream().noneMatch(name -> name.contains("gone.txt")), archive.keySet().toString());
        assertTrue(archive.values().stream().anyMatch(text -> text.contains("LATER-1")), archive.keySet().toString());
    }
}
