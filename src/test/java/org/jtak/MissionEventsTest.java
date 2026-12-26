package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.RED;

import java.util.List;

import org.jtak.core.Missions;
import org.jtak.cot.CotEvent;
import org.jtak.cot.GeoChat;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Events that devices send straight to a mission. */
class MissionEventsTest {
    private static final int WAIT_MS = 10_000;
    private static final String MATE = "mate";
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

    private static String mission(String name, String options) throws Exception {
        String made = live.expect(201, BLUE, "PUT", "/Marti/api/missions/" + name + "?creatorUid=B-1&group=Blue" + options, "");
        return ServerTest.between(made, "\"guid\":\"", "\"");
    }

    private static CotEvent to(String uid, String type, String attribute, String mission) {
        CotEvent e = CotEvent.create(uid, type, 600);
        e.lat = 5;
        e.lon = 7;
        e.detail.add("contact").attr("callsign", uid + "-call");
        e.detail.add("marti").add("dest").attr(attribute, mission);
        return e;
    }

    @Test
    void itemsAreAddedChangedAndRemovedByName() throws Exception {
        String guid = mission("open", "&defaultRole=MISSION_SUBSCRIBER");
        try (ServerTest.TakClient bea = live.device(BLUE, "B-1", "BEA"); ServerTest.TakClient mat = live.device(MATE, "M-1", "MAT")) {
            live.expect(201, MATE, "PUT", "/Marti/api/missions/open/subscription?uid=M-1", "");
            bea.send(to("ITEM-1", "a-f-G", "mission", "open").toXmlString());
            live.until(MATE, "/Marti/api/missions/open", "ITEM-1");
            assertNotNull(mat.next("t-x-m-c", WAIT_MS), "a subscriber was not told about the new item");
            CotEvent moved = to("ITEM-1", "a-h-G", "mission-guid", guid);
            bea.send(moved.toXmlString());
            live.until(MATE, "/Marti/api/missions/open", "a-h-G");
            live.get(MATE, "/Marti/api/missions/open/cot", "ITEM-1", "a-h-G", "!a-f-G");
            assertEquals(1, Missions.list(live.server.missions.get("open"), "items").size(), "a changed item was added twice");

            CotEvent chat = GeoChat.message("BEA", "B-1", GeoChat.ALL, "open", "to the team");
            chat.detail.add("marti").add("dest").attr("mission", "open");
            bea.send(chat.toXmlString());
            assertNotNull(mat.next("b-t-f", WAIT_MS), "a subscriber did not get the mission's chat");

            bea.send(to("NOTE-1", "t-x-q", "mission", "open").toXmlString());
            assertNotNull(mat.next("t-x-q", WAIT_MS), "a subscriber did not get a message for the mission");
            live.get(MATE, "/Marti/api/missions/open", "!NOTE-1");
            live.get(MATE, "/api/missions/open", "\"callsign\":\"MAT\"");

            CotEvent gone = to("DEL-1", "t-x-d-d", "mission-guid", guid);
            gone.detail.add("link").attr("uid", "ITEM-1");
            gone.detail.add("link").attr("uid", "NEVER-THERE");
            bea.send(gone.toXmlString());
            assertNotNull(mat.next("t-x-d-d", WAIT_MS), "a subscriber was not told about the removed item");
            live.get(MATE, "/Marti/api/missions/open", "!ITEM-1");
            live.get(MATE, "/Marti/api/missions/open/changes?squashed=false", "REMOVE_CONTENT", "ADD_CONTENT");
            bea.send(to("ITEM-2", "a-f-G", "mission-guid", "no-such-guid").toXmlString());
            bea.send(to("ITEM-3", "a-f-G", "mission", "no-such-mission").toXmlString());
            live.until(BLUE, "/api/cot/search?uid=ITEM-3", "ITEM-3");
            assertNull(live.server.missions.get("no-such-mission"), "an event made a mission");
            live.get(MATE, "/Marti/api/missions/open", "!ITEM-");
        }
    }

    @Test
    void onlyPeopleWhoMayWriteChangeAMission() throws Exception {
        mission("viewing", "&defaultRole=MISSION_READONLY_SUBSCRIBER");
        mission("invited", "&inviteOnly=true");
        mission("locked", "&password=Mission-pass-1");
        List<String> all = List.of("viewing", "invited", "locked");
        try (ServerTest.TakClient mat = live.device(MATE, "M-2", "MAT"); ServerTest.TakClient ray = live.device(RED, "R-2", "RAY"); ServerTest.TakClient boss = live.device(ADMIN, "C-2", "BOSS")) {
            for (String name : all) {
                mat.send(to("BAD-1", "a-f-G", "mission", name).toXmlString());
                ray.send(to("BAD-2", "a-f-G", "mission", name).toXmlString());
                boss.send(to("GOOD-" + name, "a-f-G", "mission", name).toXmlString());
                live.until(ADMIN, "/Marti/api/missions/" + name, "GOOD-" + name);
            }
            mat.send(to("LAST-M", "a-f-G", "callsign", "nobody").toXmlString());
            ray.send(to("LAST-R", "a-f-G", "callsign", "nobody").toXmlString());
            live.until(ADMIN, "/api/cot/search?uid=LAST-M", "LAST-M");
            live.until(ADMIN, "/api/cot/search?uid=LAST-R", "LAST-R");
            for (String name : all) {
                live.get(ADMIN, "/Marti/api/missions/" + name, "!BAD-");
            }
        }
    }

    @Test
    void membershipRulesHoldForEverySender() throws Exception {
        mission("strict", "&defaultRole=MISSION_SUBSCRIBER");
        live.expect(201, MATE, "PUT", "/Marti/api/missions/strict/subscription?uid=S-1", "");
        live.server.config().missionStrictUidMembership = true;
        try (ServerTest.TakClient mat = live.device(MATE, "S-1", "MAT"); ServerTest.TakClient bea = live.device(BLUE, "S-2", "BEA")) {
            bea.send(to("S-foreign", "a-f-G", "mission", "strict").toXmlString());
            live.until(BLUE, "/api/cot/search?uid=S-foreign", "S-foreign");
            mat.send(to("S-member", "a-f-G", "mission", "strict").toXmlString());
            live.until(MATE, "/Marti/api/missions/strict", "S-member");
            live.expect(200, MATE, "POST", "/Marti/api/cot", to("S-web", "a-f-G", "mission", "strict").toXmlString());
            live.expect(200, LiveServer.NOBODY, "POST", "/Marti/api/cot", to("S-nobody", "a-f-G", "mission", "strict").toXmlString());
            org.jtak.core.Message unsigned = new org.jtak.core.Message(to("S-unsigned", "a-f-G", "mission", "strict"), null, java.util.Set.of("Blue"));
            live.server.broker.publish(unsigned);
            live.get(MATE, "/Marti/api/missions/strict", "S-member", "S-web", "!S-foreign", "!S-nobody", "!S-unsigned");
            bea.send(to("S-note", "t-x-note", "mission", "strict").toXmlString());
            live.expect(200, BLUE, "POST", "/Marti/api/cot", to("S-owner", "a-f-G", "mission", "strict").toXmlString());
            live.get(MATE, "/Marti/api/missions/strict", "S-owner", "!S-note");
        } finally {
            live.server.config().missionStrictUidMembership = false;
        }
    }

    @Test
    void anotherPersonsDeviceIdGivesNoRights() throws Exception {
        mission("borrowed", "&password=Mission-pass-1");
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/borrowed/subscription?uid=LENT-1&password=Mission-pass-1", "");
        try (ServerTest.TakClient mat = live.device(MATE, "LENT-1", "MAT")) {
            mat.send(to("LENT-point", "a-f-G", "mission", "borrowed").toXmlString());
            live.until(MATE, "/api/cot/search?uid=LENT-point", "LENT-point");
        }
        live.get(BLUE, "/Marti/api/missions/borrowed", "!LENT-point");
    }
}
