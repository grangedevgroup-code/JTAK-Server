package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.RED;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.jtak.core.Missions;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Who belongs to a mission, and how missions are kept, archived and removed. */
class MissionMembersTest {
    private static final String MATE = "mate";
    private static final String ALPHA = "/Marti/api/missions/alpha";
    private static final int WAIT_MS = 10_000;
    private LiveServer live;

    @BeforeEach
    void start() throws Exception {
        live = new LiveServer(c -> { });
        live.addUser(MATE, false, "Blue");
    }

    @AfterEach
    void stop() {
        live.close();
    }

    @Test
    void ownersSetTheRolesOfMembers() throws Exception {
        live.expect(201, BLUE, "PUT", ALPHA + "?creatorUid=B-1&group=Blue", "");
        live.expect(201, MATE, "PUT", ALPHA + "/subscription?uid=M-1", "", "MISSION_SUBSCRIBER");
        live.get(MATE, ALPHA + "/subscription?uid=M-1", "\"token\":\"ey", "\"username\":\"mate\"", "MISSION_SUBSCRIBER");
        live.expect(404, MATE, "GET", ALPHA + "/subscription?uid=OTHER", null, "not subscribed");
        String role = ALPHA + "/role?creatorUid=B-1";
        live.expect(400, BLUE, "PUT", role, "", "clientUid is required");
        live.expect(400, BLUE, "PUT", role + "&clientUid=M-1&role=KING", "", "invalid role");
        live.expect(403, MATE, "PUT", ALPHA + "/role?creatorUid=M-1&clientUid=M-1&role=MISSION_OWNER", "");
        String roles = ALPHA + "/subscription?creatorUid=B-1";
        live.expect(400, BLUE, "POST", roles, "[1]", "expected a JSON list");
        live.expect(400, BLUE, "POST", roles, "[{\"clientUid\":\"M-1\"}]", "invalid role for M-1");
        live.expect(201, MATE, "PUT", ALPHA + "/subscription?uid=M-2", "", "MISSION_SUBSCRIBER");
        try (ServerTest.TakClient mat = live.device(MATE, "M-1", "MAT")) {
            live.expect(200, BLUE, "POST", roles, "[{\"username\":\"MATE\",\"role\":\"MISSION_READONLY_SUBSCRIBER\"},{\"clientUid\":\"GONE\",\"role\":{\"type\":\"MISSION_OWNER\"}}]");
            assertEquals("MISSION_READONLY_SUBSCRIBER", mat.next("t-x-m-r", WAIT_MS).detail.child("mission").child("role").attr("type"));
            live.get(MATE, ALPHA + "/role?uid=M-1", "MISSION_READONLY_SUBSCRIBER");
            live.get(MATE, ALPHA + "/subscription?uid=M-2", "MISSION_READONLY_SUBSCRIBER");
            live.expect(200, MATE, "DELETE", ALPHA + "/subscription?uid=M-2", null);
            live.expect(200, BLUE, "PUT", role + "&clientUid=M-1&role=MISSION_OWNER", "");
            assertEquals("MISSION_OWNER", mat.next("t-x-m-r", WAIT_MS).detail.child("mission").child("role").attr("type"));
            live.get(MATE, ALPHA + "/contacts", "\"uid\":\"M-1\"", "\"lastStatus\":\"Connected\"");
            live.expect(200, BLUE, "PUT", role + "&clientUid=M-1", "");
            assertNull(mat.next("t-x-m-r", WAIT_MS).detail.child("mission").child("role"), "a removed member was given a role");
        }
        live.expect(404, MATE, "GET", ALPHA + "/subscription?uid=M-1", null, "not subscribed");
        live.expect(200, BLUE, "PUT", role + "&clientUid=NEW-1&role=MISSION_READONLY_SUBSCRIBER", "");
        live.expect(201, MATE, "PUT", ALPHA + "/subscription?uid=NEW-1", "", "MISSION_READONLY_SUBSCRIBER");
        live.get(MATE, "/Marti/api/missions/all/subscriptions", "\"missionName\":\"alpha\"", "NEW-1");
        live.get(RED, "/Marti/api/missions/all/subscriptions", "!alpha");
    }

    private void saved(String name, String created, Object... more) {
        Map<String, Object> m = Json.map("name", name, "guid", name + "-guid", "groups", List.of("Blue"), "created", created, "tool", "public");
        m.putAll(Json.map(more));
        live.server.missions.put(m);
    }

    @Test
    void oneUnreadableDateDoesNotStopTheCleanup() {
        Missions missions = live.server.missions;
        String longAgo = Instant.now().minus(Duration.ofDays(30)).toString();
        String now = Instant.now().toString();
        saved("a-unreadable", "last week");
        saved("b-old", longAgo);
        saved("c-changed", longAgo, "changes", new ArrayList<>(List.of(Json.map("type", "CHANGE", "timestamp", now))));
        saved("d-restored", longAgo, "restored", now);
        saved("e-expired", now, "expiration", 1);
        saved("f-reports", longAgo, "tool", "citrap");
        assertEquals(List.of("e-expired"), missions.expire(0));
        assertEquals(List.of("b-old"), missions.expire(7));
        assertTrue(missions.exists("a-unreadable") && missions.exists("c-changed") && missions.exists("d-restored") && missions.exists("f-reports"));
        assertEquals(Instant.EPOCH, Missions.lastActivity(missions.get("a-unreadable"), false, false));
        Map<String, Object> joined = Json.map("created", longAgo, "subs", new ArrayList<>(List.of(Json.map("created", now))));
        assertEquals(List.of(Instant.parse(longAgo), Instant.parse(now)), List.of(Missions.lastActivity(joined, true, false), Missions.lastActivity(joined, false, true)));
    }

    @Test
    void archivedMissionsComeBackWhole() throws Exception {
        Missions missions = live.server.missions;
        saved("alpha", Instant.now().toString(), "items", new ArrayList<>(List.of(Json.map("uid", "ITEM-1", "type", "a-f-G"))));
        missions.setCot("alpha", "ITEM-1", LiveServer.event("ITEM-1", "a-f-G", 1, 2));
        assertEquals(404, assertThrows(Missions.MissionException.class, () -> missions.archive("none")).status);
        long first = missions.archive("alpha");
        assertNull(missions.get("alpha"));
        saved("alpha", Instant.now().toString());
        assertEquals(first + 1, missions.archive("alpha"));
        saved("alpha", Instant.now().toString());
        String restore = "/Marti/api/retention/restoremission";
        live.expect(400, ADMIN, "POST", restore, Long.toString(first), "already exists");
        missions.delete("ALPHA");
        live.expect(200, ADMIN, "POST", restore, Long.toString(first), "restored alpha");
        live.get(BLUE, ALPHA + "/cot", "ITEM-1");
        assertEquals(0, missions.dropArchivedBefore(Instant.now().minus(Duration.ofDays(1))));
        assertEquals(1, missions.dropArchivedBefore(Instant.now().plusSeconds(1)));
        assertNotNull(missions.byGuid("alpha-guid"));
        assertNull(missions.byGuid("other-guid"));
        assertNull(missions.get(null));
    }

    @Test
    void onlyWholeTokensOpenAMission() {
        Missions missions = live.server.missions;
        saved("alpha", Instant.now().toString());
        Map<String, Object> alpha = missions.get("alpha");
        String token = missions.signToken("B-1", BLUE, alpha);
        assertTrue(Missions.opens(missions.parseToken(token), alpha));
        int end = token.lastIndexOf('.');
        String otherHeader = "e30" + token.substring(token.indexOf('.'));
        for (String bad : new String[] {null, "", "a.b", token.substring(0, end), token.substring(0, end) + ".AAAA", token.substring(0, end) + ".***", otherHeader}) {
            assertNull(missions.parseToken(bad), bad + " was accepted");
        }
        Missions.endTokens(alpha);
        assertTrue(!Missions.opens(missions.parseToken(token), alpha) && !Missions.opens(null, alpha), "an ended token still opens the mission");
    }

    @Test
    void longMissionHistoriesAreCut() {
        Map<String, Object> m = Json.map("name", "busy");
        for (int i = 0; i < 20_000; i++) {
            Missions.addChange(m, Missions.change("CHANGE", "B-1", "uid-" + i));
        }
        List<Map<String, Object>> changes = Missions.list(m, "changes");
        assertTrue(changes.size() < 20_000, "the history was never cut");
        assertEquals("uid-19999", Json.str(changes.getLast(), "contentUid", ""));
        assertEquals(List.of(Missions.SUBSCRIBER, "", Missions.OWNER), List.of(Missions.normalizeRole(null), Missions.normalizeRole("king"), Missions.normalizeRole(" owner ")));
        assertEquals(Missions.SUBSCRIBER, Json.str(Missions.roleJson(""), "type", ""));
        assertEquals(List.of(), Missions.strings(m, "keywords"));
    }

    @Test
    void anArchivedMissionKeepsItsFilesWhenTheyAreReplaced() throws Exception {
        String upload = "/Marti/sync/upload?name=plan.txt&uid=SHARED-PLAN";
        live.expect(200, BLUE, "POST", upload, "first plan");
        String hash = Json.str(live.server.files.get("SHARED-PLAN"), "hash", "");
        saved("planned", Instant.now().toString(), "contents", new ArrayList<>(List.of(Json.map("uid", "SHARED-PLAN", "hash", hash))));
        long id = live.server.missions.archive("planned");
        live.expect(200, BLUE, "POST", upload, "second plan");
        live.server.files.expire(Instant.now().plus(Duration.ofDays(2)));
        live.expect(200, ADMIN, "POST", "/Marti/api/retention/restoremission", Long.toString(id), "restored planned");
        assertEquals("first plan", live.get(BLUE, "/Marti/sync/content?hash=" + hash));
        live.server.missions.delete("planned");
        live.server.files.expire(Instant.now().plus(Duration.ofDays(2)));
        live.expect(404, BLUE, "GET", "/Marti/sync/content?hash=" + hash, null);
        assertEquals("second plan", live.get(BLUE, "/Marti/sync/content?uid=SHARED-PLAN"));
    }

    private String anonymousMission(String name) throws Exception {
        String mission = "/Marti/api/missions/" + name;
        live.expect(201, LiveServer.ADMIN, "PUT", mission + "?creatorUid=C-1&password=long-enough-secret&group=" + live.server.config().anonymousGroup, "");
        return mission;
    }

    @Test
    void aTokenIsOnlyGivenToWhoMayRead() throws Exception {
        String mission = anonymousMission("quiet");
        live.expect(401, LiveServer.NOBODY, "PUT", mission + "/subscription?uid=N-1", "");
        String joined = live.expect(201, LiveServer.NOBODY, "PUT", mission + "/subscription?uid=N-1&password=long-enough-secret", "");
        String token = ServerTest.between(joined, "\"token\":\"", "\"");
        live.get(LiveServer.NOBODY, mission + "/subscription?uid=N-1", "\"token\":\"\"");
        live.expect(201, "Bearer " + token, "PUT", mission + "/subscription?uid=N-2", "");
        live.get(LiveServer.NOBODY, mission + "/role?uid=N-3", "MISSION_READONLY_SUBSCRIBER");
        live.expect(201, BLUE, "PUT", ALPHA + "?creatorUid=B-1&group=Blue", "");
        live.expect(201, MATE, "PUT", ALPHA + "/subscription?uid=M-1", "");
        live.expect(200, BLUE, "PUT", ALPHA + "/password?password=long-enough-secret&creatorUid=B-1", "");
        live.expect(201, MATE, "PUT", ALPHA + "/subscription?uid=M-1", "");
        live.expect(401, MATE, "PUT", ALPHA + "/subscription?uid=M-2", "");
        live.expect(201, LiveServer.ADMIN, "PUT", ALPHA + "/subscription?uid=C-2", "");
    }

    @Test
    void leavingEndsOnlyTheNamedSubscription() throws Exception {
        live.expect(201, BLUE, "PUT", ALPHA + "?creatorUid=B-1&group=Blue", "");
        live.expect(201, BLUE, "PUT", ALPHA + "/subscription?uid=SHARED", "");
        live.expect(201, MATE, "PUT", ALPHA + "/subscription?uid=SHARED", "");
        live.expect(200, MATE, "DELETE", ALPHA + "/subscription?uid=SHARED&disconnectOnly=true", null);
        live.get(MATE, ALPHA + "/subscription?uid=SHARED", "\"username\":\"mate\"");
        live.expect(200, MATE, "DELETE", ALPHA + "/subscription?uid=SHARED", null);
        live.expect(404, MATE, "GET", ALPHA + "/subscription?uid=SHARED", null, "not subscribed");
        live.get(BLUE, ALPHA + "/subscription?uid=SHARED", "\"username\":\"blair\"");
    }

    @Test
    void aNewRoleReplacesOnlyTheInvitationOfThatDevice() throws Exception {
        live.expect(201, BLUE, "PUT", ALPHA + "?creatorUid=B-1&group=Blue", "");
        for (String kind : List.of("clientUid/NEW-1", "clientUid/NEW-2", "team/Cyan", "group/Blue", "userName/mate")) {
            live.expect(200, BLUE, "PUT", ALPHA + "/invite/" + kind + "?creatorUid=B-1", "");
        }
        live.expect(200, BLUE, "PUT", ALPHA + "/role?creatorUid=B-1&clientUid=NEW-1&role=MISSION_OWNER", "");
        live.expect(200, BLUE, "POST", ALPHA + "/subscription?creatorUid=B-1", "[{\"role\":\"MISSION_OWNER\"}]");
        live.expect(201, MATE, "PUT", ALPHA + "/subscription?uid=NEW-1", "", "MISSION_OWNER");
        List<String> left = Missions.list(live.server.missions.get("alpha"), "invites").stream().map(i -> i.get("type") + "/" + i.get("invitee")).sorted().toList();
        assertEquals(List.of("clientUid/NEW-2", "group/Blue", "team/Cyan"), left);
    }
}
