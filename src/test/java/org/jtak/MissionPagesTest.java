package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.RED;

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
        String all = live.get(BLUE, changes, "CREATE_MISSION", "ADD_CONTENT", "REMOVE_CONTENT", "missionFeed", "mapLayer");
        assertEquals(3, all.split("\"ADD_CONTENT\"", -1).length - 1, "the file twice and the map layer once");
        live.get(BLUE, changes + "?end=2020-01-01T00:00:00Z", "!CREATE_MISSION");
        live.get(BLUE, changes + "?start=2020-01-01T00:00:00Z&end=2099-01-01T00:00:00Z", "CREATE_MISSION");
        live.get(BLUE, changes + "?secago=600", "CREATE_MISSION");
        live.get(BLUE, MISSIONS + "/alpha?changes=true&logs=true", "missionChanges", "\"logs\"");
        live.get(BLUE, changes + "?squashed=true", "CREATE_MISSION", "missionFeed", "mapLayer");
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
}
