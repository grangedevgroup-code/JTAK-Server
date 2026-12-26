package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.RED;

import java.util.List;
import java.util.Map;

import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Inviting devices and people to missions, and the files and map items a mission holds. */
class MissionInvitesTest {
    private static final String ALPHA = "/Marti/api/missions/alpha";
    private static final String MINE = "?creatorUid=B-1";
    private static final String INVITATIONS = "/Marti/api/missions/all/invitations";
    private static final long WAIT_MILLIS = 10_000;
    private static final long QUIET_MILLIS = 500;
    private LiveServer live;

    @BeforeEach
    void start() throws Exception {
        live = new LiveServer(c -> {
        });
        live.addUser("bea", false, "Blue");
        live.expect(201, BLUE, "PUT", ALPHA + MINE + "&inviteOnly=true", "");
    }

    @AfterEach
    void stop() {
        live.close();
    }

    @Test
    void everyKindOfInvitationReachesItsDevice() throws Exception {
        try (ServerTest.TakClient bea = live.device("bea", "D-1", "BEA")) {
            bea.send(ServerTest.sa("D-1", "BEA").replace("</detail>", "<__group name='Cyan' role='Medic'/></detail>"));
            assertEquals("Cyan", ServerTest.waitFor(() -> live.server.broker.byUid("D-1").team, "Cyan", WAIT_MILLIS));
            for (Map.Entry<String, String> to : Map.of("clientUid", "D-1", "callsign", "bea", "userName", "BEA", "group", "Blue", "team", "cyan").entrySet()) {
                String invite = ALPHA + "/invite/" + to.getKey() + "/" + to.getValue();
                live.expect(200, BLUE, "PUT", invite + MINE + "&role=MISSION_READONLY_SUBSCRIBER", "");
                String event = bea.next("t-x-m-i", WAIT_MILLIS).toXmlString();
                assertTrue(event.contains("token=") && event.contains("MISSION_READONLY_SUBSCRIBER"), to + " " + event);
                String seen = live.get("bea", INVITATIONS + "?clientUid=D-1", "\"alpha\"", "MISSION_READONLY_SUBSCRIBER");
                assertFalse(seen.contains("\"token\":\"\""), seen);
                live.expect(200, BLUE, "DELETE", invite + MINE, null);
                live.get("bea", INVITATIONS + "?clientUid=D-1", "!alpha");
            }
            live.expect(200, BLUE, "PUT", ALPHA + "/invite/callsign/NOBODY" + MINE, "");
            assertEquals(null, bea.next("t-x-m-i", QUIET_MILLIS), "someone else's invitation arrived");
        }
    }

    @Test
    void listsOfInvitationsAreChecked() throws Exception {
        String invite = ALPHA + "/invite" + MINE;
        live.expect(400, BLUE, "POST", invite, "{}", "expected a JSON list of invitations");
        live.expect(400, BLUE, "POST", invite, "nonsense", "expected a JSON list of invitations");
        live.expect(400, BLUE, "POST", invite, "[{\"type\":\"pigeon\",\"invitee\":\"x\"}]", "invalid invitation type pigeon");
        live.expect(200, BLUE, "POST", invite, "[1,{\"type\":\"userName\",\"invitee\":\"bea\",\"role\":{\"type\":\"MISSION_OWNER\"}},{\"type\":\"group\",\"invitee\":\"White\",\"role\":\"x\"}]");
        for (String list : List.of(ALPHA + "/invitations" + MINE, INVITATIONS)) {
            String seen = live.get(BLUE, list, "\"bea\"", "MISSION_OWNER", "\"White\"");
            assertFalse(java.util.regex.Pattern.compile("\"token\":\"[^\"]").matcher(seen).find(), "the key of someone else's invitation is shown in " + seen);
        }
        String guid = Json.str(live.server.missions.get("alpha"), "guid", "");
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/second" + MINE, "");
        for (String address : List.of("/Marti/api/missions/guid/" + guid, "/Marti/api/missions/" + guid)) {
            live.get(BLUE, address + "/invitations", "\"bea\"");
        }
        for (String other : List.of("second", "nothing", "guid/nothing")) {
            live.get(BLUE, "/Marti/api/missions/" + other + "/invitations", "!\"bea\"");
        }
        live.expect(201, "bea", "PUT", ALPHA + "/subscription?uid=D-1", "");
        live.get("bea", ALPHA + "/role?clientUid=D-1", "MISSION_OWNER");
        live.get(BLUE, ALPHA + "/invitations" + MINE, "!\"bea\"", "\"White\"");
    }

    @Test
    void anInvitationStaysWithTheDevicesUserWhileItIsOffline() throws Exception {
        try (ServerTest.TakClient bea = live.device("bea", "D-1", "BEA")) {
            live.until("bea", "/api/cot/history?uid=D-1", "D-1");
            bea.send(ServerTest.sa("D-1", "BEA"));
        }
        live.gone("D-1");
        live.addUser("bob", false, "Blue");
        for (String to : List.of("clientUid/D-1", "callsign/BEA")) {
            live.expect(200, BLUE, "PUT", ALPHA + "/invite/" + to + MINE, "");
            for (String other : List.of(RED, "bob")) {
                live.get(other, INVITATIONS + "?clientUid=D-1", "!alpha");
            }
            live.expect(403, "bob", "PUT", ALPHA + "/subscription?uid=D-1", "");
            live.get("bea", INVITATIONS + "?clientUid=D-1", "\"alpha\"");
            live.expect(200, BLUE, "DELETE", ALPHA + "/invite/" + to + MINE, null);
        }
    }

    @Test
    void contentsAreAddedDescribedAndRemoved() throws Exception {
        String contents = ALPHA + "/contents" + MINE;
        String hash = Json.str(Json.parseObject(live.expect(200, BLUE, "POST", "/api/files?name=map.txt", "a map")), "hash", "");
        live.expect(200, BLUE, "POST", "/api/cot", LiveServer.event("MARK", "a-h-G", 1, 2)
                .replace("</detail>", "<usericon iconsetPath='set/red.png'/><color value='-65536'/></detail>"));
        live.until(BLUE, "/api/cot/history?uid=MARK", "MARK");
        live.expect(400, BLUE, "PUT", contents, "nonsense", "expected JSON with hashes and/or uids");
        live.expect(404, BLUE, "PUT", contents, LiveServer.json("hashes", List.of("00")), "no file with hash 00");
        live.expect(200, BLUE, "PUT", contents, LiveServer.json("hashes", List.of(hash), "uids", List.of("MARK", "UNSEEN")), "set/red.png", "-65536", "UNSEEN");
        live.expect(200, BLUE, "PUT", contents, LiveServer.json("hashes", List.of(hash), "uids", List.of("MARK")));
        assertEquals(1, Json.objects(live.server.missions.get("alpha"), "contents").size(), "a file was added twice");
        live.get(BLUE, contents, "map.txt");
        live.get(BLUE, ALPHA + "/cot" + MINE, "uid=\"MARK\"", "!UNSEEN");
        Map<String, String> archive = live.unzip(BLUE, ALPHA + "/archive" + MINE);
        assertTrue(archive.containsValue("a map"), archive.toString());
        assertTrue(archive.getOrDefault("cot/MARK.cot", "").contains("uid=\"MARK\""), archive.toString());
        live.expect(400, BLUE, "PUT", ALPHA + "/content/" + hash + "/keywords" + MINE, "[]", "empty keywords array");
        live.expect(404, BLUE, "PUT", ALPHA + "/uid/GONE/keywords" + MINE, "[\"x\"]", "not in this mission");
        live.expect(200, BLUE, "PUT", ALPHA + "/content/" + hash + "/keywords" + MINE, "[\"roads\"]");
        live.expect(200, BLUE, "PUT", ALPHA + "/uid/MARK/keywords" + MINE, "[\"seen\"]");
        live.get(BLUE, contents, "\"roads\"");
        live.expect(200, BLUE, "DELETE", ALPHA + "/content/" + hash + "/keywords" + MINE, null);
        live.get(BLUE, contents, "!\"roads\"");
        String uid = Json.str(live.server.files.get(hash), "uid", "");
        live.expect(404, BLUE, "DELETE", contents + "&uid=GONE", null, "content not found in mission");
        live.expect(404, BLUE, "DELETE", contents + "&hash=00", null, "content not found in mission");
        live.expect(200, BLUE, "DELETE", contents + "&hash=" + uid + "&uid=MARK", null, "!MARK", "UNSEEN");
        live.get(BLUE, contents, "!map.txt");
        live.expect(200, BLUE, "PUT", ALPHA + "/contents/missionpackage" + MINE, "zip data", "alpha.zip");
        live.expect(403, "bea", "PUT", contents, LiveServer.json("hashes", List.of(hash)));
    }

    @Test
    void aMissionNamedByItsIdListsOnlyItsOwnInvitations() throws Exception {
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/bravo" + MINE, "");
        for (String mission : List.of(ALPHA, "/Marti/api/missions/bravo")) {
            live.expect(200, BLUE, "PUT", mission + "/invite/userName/bea" + MINE, "");
        }
        String guid = Json.str(live.server.missions.get("alpha"), "guid", "");
        live.get(BLUE, "/Marti/api/missions/guid/" + guid + "/invitations", "alpha", "!bravo");
    }

    @Test
    void anInvitationIsOnlyForTheOneItNames() throws Exception {
        live.addUser("ann", false, "Blue");
        Json.parse(live.expect(201, BLUE, "PUT", "/Marti/api/missions/bravo" + MINE, ""));
        live.expect(200, BLUE, "PUT", "/Marti/api/missions/bravo/invite/userName/ann" + MINE, "");
        for (String to : List.of("clientUid/D-9", "userName/bea", "group/Red", "team/Cyan", "callsign/BEA")) {
            live.expect(200, BLUE, "PUT", ALPHA + "/invite/" + to + MINE, "");
        }
        live.get("ann", INVITATIONS + "?clientUid=D-7", "bravo", "!alpha");
        live.get(LiveServer.NOBODY, INVITATIONS + "?clientUid=D-7", "!bravo", "!alpha");
        live.get(LiveServer.NOBODY, INVITATIONS + "?clientUid=D-9", "alpha");
        live.get(LiveServer.RED, INVITATIONS + "?clientUid=D-7", "alpha", "\"group\"", "!\"userName\"");
        try (ServerTest.TakClient ann = live.device("ann", "D-9", "ANN")) {
            ann.send(ServerTest.sa("D-9", "ANN").replace("\"Cyan\"", "\"Red\""));
            live.until(BLUE, "/api/map", "D-9");
            live.get("bea", INVITATIONS + "?clientUid=D-9", "[]");
            live.get("ann", INVITATIONS + "?clientUid=D-9", "\"clientUid\"", "!\"team\"", "!\"callsign\"");
        }
        live.get(BLUE, "/Marti/api/missions/bravo/invitations" + MINE, "bravo", "!alpha");
        live.get(BLUE, "/Marti/api/missions/BRAVO/invitations" + MINE, "bravo", "!alpha");
        String guid = Json.str(live.server.missions.get("bravo"), "guid", "");
        live.get(BLUE, "/Marti/api/missions/guid/" + guid + "/invitations", "bravo", "!alpha");
        live.expect(200, BLUE, "DELETE", ALPHA + "/invite/userName/none" + MINE, null);
        live.expect(200, BLUE, "DELETE", ALPHA + "/invite/group/bea" + MINE, null);
        assertEquals(5, org.jtak.core.Missions.list(live.server.missions.get("alpha"), "invites").size());
        live.expect(200, BLUE, "POST", ALPHA + "/invite" + MINE, "[{\"type\":\"userName\",\"invitee\":\"ann\",\"role\":{}}]");
        live.get("ann", INVITATIONS + "?clientUid=D-7", "alpha", "bravo");
    }

    @Test
    void someoneWithoutGroupsIsInvitedThroughTheOpenOne() throws Exception {
        live.addUser("solo", false);
        live.expect(200, BLUE, "PUT", ALPHA + "/invite/group/" + live.config.anonymousGroup + MINE, "");
        live.get("solo", INVITATIONS + "?clientUid=S-1", "alpha");
        live.get("bea", INVITATIONS + "?clientUid=D-1", "!alpha");
    }

    @Test
    void anInvitationMadeForOneUserIsForNobodyElse() throws Exception {
        live.addUser("ann", false, "Blue");
        live.addUser("bea", false, "Blue");
        live.server.missions.update("alpha", m -> {
            List<Map<String, Object>> invites = org.jtak.core.Missions.list(m, "invites");
            invites.clear();
            invites.add(Json.map("type", "clientUid", "invitee", "GHOST", "username", "ann"));
            invites.add(Json.map("type", "clientUid", "invitee", "FREE"));
        });
        live.get("ann", INVITATIONS + "?clientUid=GHOST", "GHOST");
        live.get("ann", INVITATIONS + "?clientUid=OTHER", "!GHOST");
        for (String other : List.of("bea", LiveServer.RED, LiveServer.NOBODY)) {
            live.get(other, INVITATIONS + "?clientUid=GHOST", "!GHOST");
            live.get(other, INVITATIONS + "?clientUid=FREE", "FREE");
        }
    }

    /** Someone without a group shares what the server keeps for people who are not signed in. */
    @Test
    void peopleWithoutAGroupMakeMissionsAndAreInvited() throws Exception {
        live.addUser("loner", false);
        String shared = live.config.anonymousGroup;
        live.expect(200, BLUE, "PUT", ALPHA + "/invite/group/" + shared + MINE, "");
        live.get("loner", INVITATIONS + "?clientUid=L-1", "\"alpha\"");
        live.get("bea", INVITATIONS + "?clientUid=D-1", "!\"alpha\"");
        live.expect(201, "loner", "PUT", "/Marti/api/missions/own?creatorUid=L-1", "");
        assertEquals(List.of(shared), Json.strings(live.server.missions.get("own"), "groups"));
    }
}
