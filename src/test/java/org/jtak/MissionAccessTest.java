package org.jtak;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.RED;
import static org.jtak.LiveServer.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.jtak.core.Missions;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** What members, strangers and administrators may do with a mission, its log and its members. */
class MissionAccessTest {
    private static final int WAIT_MS = 10_000;
    private static final int QUIET_MS = 500;
    private static final String MATE = "mate";
    private static final String MISSIONS = "/Marti/api/missions/";
    private static final String LOGS = MISSIONS + "logs/entries";
    private static LiveServer live;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> { });
        live.addUser(MATE, false, "Blue");
    }

    @AfterAll
    static void stop() {
        live.close();
    }

    private static String made(String name, String options) throws Exception {
        live.expect(201, BLUE, "PUT", MISSIONS + name + "?creatorUid=B-1&group=Blue" + options, "");
        return MISSIONS + name;
    }

    @Test
    void theLogIsWrittenByMembersAndReadByTheirGroup() throws Exception {
        made("Logged", "&defaultRole=MISSION_READONLY_SUBSCRIBER");
        live.expect(400, BLUE, "POST", LOGS, "not json", "expected a log entry with missionNames");
        String entry = live.expect(201, BLUE, "POST", LOGS, json("missionNames", List.of("Logged"), "content", "seen at the bridge", "creatorUid", "B-1"));
        String id = ServerTest.between(entry, "\"id\":\"", "\"");
        live.get(MATE, LOGS + "/" + id, "seen at the bridge");
        live.expect(404, RED, "GET", LOGS + "/" + id, null, "log entry not found");
        live.expect(404, BLUE, "PUT", LOGS, json("id", "deleted-long-ago", "missionNames", List.of("Logged"), "content", "an edit", "creatorUid", "B-1"), "log entry not found in Logged");
        live.expect(403, MATE, "POST", LOGS, json("missionNames", List.of("Logged"), "content", "not allowed"), "MISSION_WRITE in Logged");
        live.expect(404, RED, "POST", LOGS, json("missionNames", List.of("Logged"), "content", "not theirs"), "mission not found: Logged");
    }

    @Test
    void onlyChosenGroupsMayCopyMissions() throws Exception {
        String mission = made("Master", "");
        live.server.config().missionCreateGroupsRegex = "Chiefs";
        try {
            live.expect(403, BLUE, "PUT", mission + "/copy?creatorUid=B-1&copyName=Slave", null, "not in a group allowed to create missions");
        } finally {
            live.server.config().missionCreateGroupsRegex = "";
        }
        live.expect(200, BLUE, "PUT", mission + "/copy?creatorUid=B-1&copyName=Second", null);
    }

    @Test
    void onlyTheOwnerDeletesWhenTheServerSaysSo() throws Exception {
        String mission = made("Guarded", "&defaultRole=MISSION_OWNER");
        live.expect(201, MATE, "PUT", mission + "/subscription?uid=M-1&role=MISSION_OWNER", "");
        live.server.config().missionDeleteRequiresOwner = true;
        try {
            live.expect(200, BLUE, "PUT", mission + "/role?creatorUid=B-1&clientUid=M-1&role=MISSION_SUBSCRIBER", "");
            live.expect(403, MATE, "DELETE", mission + "?creatorUid=M-1", null);
            live.expect(200, BLUE, "DELETE", mission + "?creatorUid=B-1", null);
        } finally {
            live.server.config().missionDeleteRequiresOwner = false;
        }
    }

    @Test
    void invitationsReachTheirKindOfPerson() throws Exception {
        String mission = made("Invited", "");
        try (ServerTest.TakClient mat = live.device(MATE, "M-7", "MAT")) {
            for (String kind : List.of("clientUid/M-7", "callsign/mat", "userName/mate", "group/Blue", "team/Cyan")) {
                live.expect(200, BLUE, "PUT", mission + "/invite/" + kind + "?creatorUid=B-1", "");
                assertNotNull(mat.next("t-x-m-i", WAIT_MS), kind + " did not reach the device");
            }
            live.server.missions.update("Invited", m -> Missions.list(m, "invites").add(Json.map("type", "satellite", "invitee", "M-7")));
            live.expect(200, BLUE, "PUT", mission + "/invite/callsign/nobody?creatorUid=B-1", "");
            assertNull(mat.next("t-x-m-i", QUIET_MS), "an invitation of someone else reached the device");
        }
        live.get(MATE, MISSIONS + "invitations", "Invited");
        live.get(RED, MISSIONS + "invitations", "!Invited");
        live.get(MATE, MISSIONS + "invitations?clientUid=M-7", "Invited");
    }

    @Test
    void sharedTemplatesAreChangedByTheirAuthorOnly() throws Exception {
        String templates = MISSIONS + "exchecktemplates";
        String text = "<checklist><checklistDetails><name>Bridge check</name><uid>TPL-1</uid></checklistDetails><checklistTasks/></checklist>";
        live.expect(200, BLUE, "POST", "/Marti/api/excheck/template?clientUid=B-1&name=Bridge&description=d", text);
        live.expect(201, BLUE, "PUT", templates + "/subscription?uid=TEMPLATE-FAN", "");
        live.get(BLUE, MISSIONS + "all/subscriptions", "TEMPLATE-FAN");
        live.get(MATE, MISSIONS + "all/subscriptions", "!TEMPLATE-FAN");
        live.get(LiveServer.ADMIN, MISSIONS + "all/subscriptions", "TEMPLATE-FAN");
        Map<String, Object> entry = Json.objects(live.server.missions.get("exchecktemplates"), "contents").getFirst();
        String file = templates + "/contents?creatorUid=X-1&hash=" + Json.str(entry, "hash", Json.str(live.server.files.get(Json.str(entry, "uid", "")), "hash", ""));
        live.expect(404, RED, "DELETE", file, null, "content not found in mission");
        live.expect(403, MATE, "DELETE", file, null, "only the submitter or an administrator");
        live.expect(200, BLUE, "POST", "/Marti/api/cot", LiveServer.event("NOTE-1", "a-n-G", 1, 2));
        live.until(MATE, "/api/cot/search?uid=NOTE-1", "NOTE-1-call");
        live.expect(200, BLUE, "PUT", templates + "/contents?creatorUid=B-1", json("uids", List.of("NOTE-1")));
        for (String reader : List.of(LiveServer.ADMIN, MATE)) {
            live.get(reader, templates, "NOTE-1");
        }
        live.get(RED, templates, "!NOTE-1");
        live.expect(200, MATE, "DELETE", templates + "/contents?creatorUid=M-1&uid=NOTE-1", null);
        live.expect(200, BLUE, "DELETE", file, null);
    }

    @Test
    void aPasswordHidesLogsAndMembersFromTheRestOfTheGroup() throws Exception {
        String mission = made("Locked", "&password=long-enough-secret");
        String entry = live.expect(201, BLUE, "POST", LOGS, json("missionNames", List.of("Locked"), "content", "behind the password", "creatorUid", "B-1"));
        String id = ServerTest.between(entry, "\"id\":\"", "\"");
        live.expect(200, BLUE, "PUT", mission + "/invite/callsign/nobody?creatorUid=B-1", "");
        live.get(BLUE, LOGS + "/" + id, "behind the password");
        live.get(BLUE, MISSIONS + "all/subscriptions", "\"B-1\"");
        live.expect(404, MATE, "GET", LOGS + "/" + id, null, "log entry not found");
        live.get(MATE, MISSIONS + "all/subscriptions", "!Locked");
        live.get(MATE, LOGS + "/" + id + "?password=long-enough-secret", "behind the password");
    }

    @Test
    void changesWithUnreadableTimesAreShownInEveryPeriod() throws Exception {
        String mission = made("OldClock", "");
        live.server.missions.update("OldClock", m -> {
            Map<String, Object> change = Missions.change("REMOVE_CONTENT", "ODD-CLOCK", null);
            change.put("timestamp", "half past nine");
            Missions.addChange(m, change);
        });
        live.get(BLUE, mission + "?changes=true&start=2001-01-01T00:00:00Z&end=2001-01-02T00:00:00Z", "ODD-CLOCK", "!CREATE_MISSION");
    }

    @Test
    void aMissionDeletedWhileARequestArrivesIsReportedAsGone() throws Exception {
        String body = json("uids", List.of("LATE-1"));
        for (int i = 0; i < 20; i++) {
            String mission = made("Late-" + i, "");
            try (Socket s = new Socket("127.0.0.1", live.config.httpPort)) {
                s.setSoTimeout(WAIT_MS);
                s.getOutputStream().write(("PUT " + mission + "/contents?creatorUid=B-1 HTTP/1.1\r\nHost: x\r\nConnection: close\r\nContent-Length: " + body.length()
                        + "\r\nAuthorization: " + ServerTest.basic(BLUE, LiveServer.PASSWORD) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                live.expect(200, BLUE, "DELETE", mission + "?creatorUid=B-1", null);
                s.getOutputStream().write(body.getBytes(StandardCharsets.US_ASCII));
                String answer = new String(s.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(answer.startsWith("HTTP/1.1 404") && answer.contains("mission not found"), answer);
            }
        }
    }

    @Test
    void aDeviceThatNeverSaidWhoItIsIsListedNowhere() throws Exception {
        String mission = made("UnnamedDevice", "");
        String other = Json.str(live.server.missions.get("UnnamedDevice"), "guid", "");
        try (ServerTest.TakClient silent = live.connect(MATE); ServerTest.TakClient named = live.device(MATE, "M-9", "MAX")) {
            live.expect(200, BLUE, "PUT", mission + "/invite/userName/mate?creatorUid=B-1", "");
            assertNotNull(named.next("t-x-m-i", WAIT_MS), "the invitation did not arrive");
            assertNull(silent.next("t-x-m-i", QUIET_MS), "an unnamed device was invited");
            live.get(BLUE, "/api/chat/contacts", "\"M-9\"", "!\"uid\":\"\"");
            live.get(LiveServer.ADMIN, "/Marti/api/subscriptions/all", "\"M-9\"", "\"clientUid\":\"\"");
            assertTrue(live.server.cloudWatch.samples.get().stream().anyMatch(m -> m.name().equals("jtak_clients") && m.value() >= 2), "the connected devices are not in the metrics");
        }
        made("AnotherGuid", "");
        live.get(BLUE, MISSIONS + "guid/" + other + "/invitations?creatorUid=B-1", "\"mate\"");
    }

    @Test
    void eventsPostedToAMissionNeedItsWritePermission() throws Exception {
        try (LiveServer live = new LiveServer(c -> { })) {
            live.expect(201, LiveServer.BLUE, "PUT", "/Marti/api/missions/closed?creatorUid=B-1&group=Blue", "");
            for (String who : java.util.List.of(LiveServer.RED, LiveServer.NOBODY)) {
                for (String address : java.util.List.of("/Marti/api/cot", "/api/cot")) {
                    String uid = "POSTED-" + who + address.length();
                    String event = LiveServer.event(uid, "a-h-G", 1, 2).replace("</detail>", "<marti><dest mission='closed'/></marti></detail>");
                    live.send(who, "POST", address, event.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    live.get(LiveServer.BLUE, "/Marti/api/missions/closed", "!" + uid);
                }
            }
        }
    }

    @Test
    void ownersChangeTheirMissionFromEveryDevice() throws Exception {
        String mission = made("Owned", "");
        live.expect(201, MATE, "PUT", mission + "/subscription?uid=M-1", "");
        live.expect(403, MATE, "PUT", mission + "?creatorUid=M-1&description=no", "", "only the mission owner");
        live.expect(403, MATE, "PUT", mission + "?creatorUid=M-2&description=no", "", "only the mission owner");
        live.expect(200, BLUE, "PUT", mission + "?creatorUid=B-2&description=elsewhere", "");
        live.expect(200, LiveServer.ADMIN, "PUT", mission + "?creatorUid=A-1&description=chief", "");
        live.expect(200, BLUE, "PUT", mission + "/role?creatorUid=B-1&clientUid=M-1&role=MISSION_OWNER", "");
        live.expect(200, MATE, "PUT", mission + "?creatorUid=M-1&description=owner", "");
        live.get(MATE, mission + "/role?uid=M-2", "MISSION_OWNER");
        live.get(BLUE, mission, "\"description\":\"owner\"");
    }

    @Test
    void groupsOfANewMissionMustExist() throws Exception {
        live.addUser("solo", false);
        live.expect(201, "solo", "PUT", MISSIONS + "Lonely?creatorUid=S-1&group=" + live.config.anonymousGroup, "");
        live.expect(201, LiveServer.ADMIN, "PUT", MISSIONS + "Reds?creatorUid=A-1&group=red", "");
        live.expect(404, LiveServer.ADMIN, "PUT", MISSIONS + "Greens?creatorUid=A-1&group=Green", "", "group not found: Green");
        live.expect(403, BLUE, "PUT", MISSIONS + "Theirs?creatorUid=B-1&group=Red", "", "not a member of group Red");
    }

    @Test
    void aMissionTokenOnlyStandsForItsOwnDevice() throws Exception {
        String mission = made("Tokened", "&defaultRole=MISSION_READONLY_SUBSCRIBER");
        live.server.missions.update("Tokened", m -> {
            m.put("groups", List.of(live.config.anonymousGroup));
            Missions.list(m, "subs").add(Json.map("clientUid", "OLD-1", "role", Missions.OWNER));
        });
        for (String device : List.of("OLD-1", "")) {
            String token = "Bearer " + live.server.missions.signToken(device, "", live.server.missions.get("Tokened"));
            live.expect(200, token, "GET", mission + "/role?uid=OLD-1", null, "READONLY");
        }
        live.expect(200, BLUE, "GET", "/Marti/api/%6Dissions/Tokened", null, "Tokened");
        live.expect(200, BLUE, "GET", "/Marti/api/missions", null, "Tokened");
    }
}
