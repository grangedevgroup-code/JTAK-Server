package org.jtak;

import org.jtak.cot.CotEvent;
import org.jtak.util.Json;

import java.util.Base64;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.NOBODY;
import static org.jtak.LiveServer.RED;
import static org.jtak.LiveServer.json;

/** Chat contacts, map markers, tracks and the smaller dashboard pages. */
class ContactsAndMapTest {
    private static final int WAIT_MS = 10_000;
    private static final int QUIET_MS = 500;
    private static final String CLUSTER_SECRET = "contacts-cluster-secret";
    private static LiveServer live;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> c.cluster = Json.map("enabled", true, "secret", CLUSTER_SECRET, "dial", List.of()));
    }

    @AfterAll
    static void stop() {
        live.close();
    }

    @Test
    void messagesGoOnlyToContactsInReach() throws Exception {
        try (ServerTest.TakClient alpha = live.device(BLUE, "CHAT-A", "Alpha"); ServerTest.TakClient bravo = live.device(RED, "CHAT-B", "Bravo")) {
            live.get(BLUE, "/api/chat/contacts", "\"callsign\":\"Alpha\"", "!Bravo");
            live.get(ADMIN, "/api/chat/contacts", "Alpha", "Bravo");
            live.expect(400, BLUE, "POST", "/api/chat", json("text", " "), "write a message");
            live.expect(400, BLUE, "POST", "/api/chat", json("text", "x".repeat(4001)), "write a message");
            live.expect(404, BLUE, "POST", "/api/chat", json("text", "hi", "toUid", "none"), "not connected");
            live.expect(403, BLUE, "POST", "/api/chat", json("text", "hi", "toUid", "CHAT-B"), "outside your groups");
            live.expect(200, BLUE, "POST", "/api/chat", json("text", "just you", "toUid", "CHAT-A"), "\"to\":\"Alpha\"", "\"toUid\":\"CHAT-A\"");
            assertEquals("just you", alpha.next("b-t-f", WAIT_MS).detail.child("remarks").text);
            live.expect(200, ADMIN, "POST", "/api/chat", json("text", "from the office", "toUid", "CHAT-B"), "\"to\":\"Bravo\"");
            assertEquals("from the office", bravo.next("b-t-f", WAIT_MS).detail.child("remarks").text);
            live.get(BLUE, "/api/chat", "!from the office");
            live.expect(200, ADMIN, "POST", "/api/chat", json("text", "to every group"), "All Chat Rooms");
            assertEquals("to every group", bravo.next("b-t-f", WAIT_MS).detail.child("remarks").text);

            CotEvent chat = CotEvent.create("GeoChat.CHAT-A.1", "b-t-f", 60);
            var room = chat.detail.add("__chat").attr("chatroom", "").attr("senderCallsign", "Alpha");
            room.add("chatgrp").attr("uid0", "CHAT-A");
            chat.detail.add("remarks").text = "sent without a link";
            alpha.send(chat.toXmlString());
            live.until(BLUE, "/api/chat", "sent without a link");
            live.get(BLUE, "/api/chat", "\"senderUid\":\"CHAT-A\"");
        }
    }

    /** ATAK drops its answer to a sender it was not told how to reach, so a person on the web is announced before writing. */
    @Test
    void devicesCanAnswerAPersonOnTheWeb() throws Exception {
        live.addUser("webber", false, "Blue");
        live.addUser("reader", false, "Blue");
        try (ServerTest.TakClient alpha = live.device(BLUE, "WEB-A", "Answers"); ServerTest.TakClient other = live.device(BLUE, "WEB-B", "Hears")) {
            live.expect(200, "webber", "POST", "/api/chat", json("text", "can you hear me", "toUid", "WEB-A"));
            List<CotEvent> got = new java.util.ArrayList<>();
            while (got.isEmpty() || !got.getLast().type.equals("b-t-f")) {
                CotEvent e = alpha.events.poll(WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
                assertNotNull(e, "the message never came, only " + got);
                got.add(e);
            }
            String sender = got.getLast().detail.child("link").attr("uid");
            CotEvent contact = got.stream().filter(e -> e.uid.equals(sender)).findFirst().orElseThrow();
            assertEquals("webber", contact.detail.child("contact").attr("callsign"));
            assertEquals("*:-1:stcp", contact.detail.child("contact").attr("endpoint"));

            alpha.send(org.jtak.cot.GeoChat.message("Answers", "WEB-A", "webber", sender, "loud and clear").toXmlString());
            live.until("webber", "/api/chat", "loud and clear");
            live.get("reader", "/api/chat", "!loud and clear", "!can you hear me");

            alpha.socket.close();
            live.gone("WEB-A");
            try (ServerTest.TakClient back = live.device(BLUE, "WEB-A", "Answers")) {
                CotEvent again = back.next(e -> e.uid.equals(sender), WAIT_MS);
                assertNotNull(again, "the device lost the person it was talking to when it connected again");
                assertEquals("webber", again.detail.child("contact").attr("callsign"));
            }
            assertNull(other.next(e -> e.uid.equals(sender), QUIET_MS), "a private chat partner was shown to somebody else");

            live.expect(200, "webber", "POST", "/api/chat", json("text", "hello all"));
            List<CotEvent> heard = new java.util.ArrayList<>();
            while (heard.isEmpty() || !heard.getLast().type.equals("b-t-f")) {
                heard.add(other.events.poll(WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS));
            }
            assertEquals("hello all", heard.getLast().detail.child("remarks").text);
            assertEquals(1, heard.stream().filter(e -> e.uid.equals(sender)).count(), "a contact made for one device reached another");
        }
        try (ServerTest.TakClient late = live.device(BLUE, "WEB-C", "Late"); ServerTest.TakClient red = live.device(RED, "WEB-D", "Red")) {
            assertEquals("webber", late.next("a-f-G-U-C", WAIT_MS).detail.child("contact").attr("callsign"));
            assertEquals(null, red.next("a-f-G-U-C", 500));
        }
    }

    @Test
    void aDeviceThatChangesItsCallsignIsFoundByTheNewOne() throws Exception {
        try (ServerTest.TakClient c = live.device(BLUE, "NAMED-1", "First")) {
            CotEvent again = CotEvent.parse(ServerTest.sa("NAMED-1", "Second").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            again.detail.add("status").attr("battery", "41");
            c.send(again.toXmlString());
            live.until(BLUE, "/api/chat/contacts", "Second");
            assertEquals("41", live.server.broker.byUid("NAMED-1").battery);
        }
        live.gone("NAMED-1");
    }

    @Test
    void markersShowTheirRemarksPictureAndTrack() throws Exception {
        try (ServerTest.TakClient c = live.device(BLUE, "MAP-1", "Mapper")) {
            byte[] jpeg = {(byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xe0, 0, 0};
            for (double lat : new double[] {10, 11}) {
                CotEvent e = CotEvent.create("MARK-1", "a-f-G", 600);
                e.lat = lat;
                e.lon = 20;
                e.hae = 55;
                e.detail.add("contact").attr("callsign", "Picture point");
                e.detail.add("track").attr("course", "90").attr("speed", "fast");
                e.detail.add("remarks").text = " seen at dawn ";
                e.detail.add("image").attr("mime", "image/jpeg").text = Base64.getEncoder().encodeToString(jpeg);
                c.send(e.toXmlString());
            }
            for (double lat : new double[] {12, 200, 13}) {
                CotEvent e = CotEvent.create("MARK-2", "a-f-G", 600);
                e.lat = lat;
                c.send(e.toXmlString());
            }
            live.until(BLUE, "/api/tracks/MARK-2", "[13");
        }
        String map = live.get(BLUE, "/api/map", "\"remarks\":\"seen at dawn\"", "\"image\":true", "\"course\":90", "!\"speed\":");
        assertTrue(map.contains("MARK-1"), map);
        live.get(BLUE, "/api/tracks/MARK-1?hours=1", "[10", "[11");
        live.get(BLUE, "/api/tracks/MARK-2", "[12", "![200");
        live.get(RED, "/api/tracks/MARK-1", "\"points\":[]");
    }

    @Test
    void aCancelledAlertLeavesTheMapAndItsSenderStays() throws Exception {
        try (ServerTest.TakClient caller = live.device(BLUE, "SOS-1", "Caller");
                ServerTest.TakClient outsider = live.device(RED, "SOS-2", "Outsider")) {
            caller.send(alert("SOS-1-9-1-1", "b-a-o-tbl", "SOS-1"));
            caller.send(alert("SOS-1-LINKED", "b-a-o-tbl", "SOS-1"));
            live.until(BLUE, "/api/map", "SOS-1-LINKED");
            live.get(BLUE, "/api/map", "!\"stale\":true");

            CotEvent brief = CotEvent.create("SOS-1-BRIEF", "b-a-o-tbl", 1);
            brief.detail.add("emergency").attr("type", "911 Alert");
            brief.lat = 10;
            brief.lon = 20;
            CotEvent passing = CotEvent.create("PASSING", "a-n-G", 1);
            passing.lat = 10;
            passing.lon = 20;
            caller.send(brief.toXmlString());
            caller.send(passing.toXmlString());
            live.until(BLUE, "/api/map", "SOS-1-BRIEF");
            live.until(BLUE, "/api/map", "\"stale\":true");
            List<Map<String, Object>> shown = Json.objects(Json.map("all", Json.parse(live.get(BLUE, "/api/map"))), "all");
            assertEquals(List.of("PASSING"), shown.stream().filter(m -> Boolean.TRUE.equals(m.get("stale"))).map(m -> m.get("uid")).toList(), "an alert counts until it is cancelled");

            outsider.send(alert("SOS-1-9-1-1", "b-a-o-can", "SOS-1"));
            outsider.send(LiveServer.event("OUTSIDER-DONE", "a-n-G", 10, 20));
            live.until(RED, "/api/map", "OUTSIDER-DONE");
            live.get(BLUE, "/api/map", "SOS-1-9-1-1");

            caller.send(alert("SOS-1-9-1-1", "b-a-o-can", "SOS-1"));
            caller.send(alert("SOS-1-CANCEL", "b-a-o-can", "SOS-1-LINKED"));
            caller.send(LiveServer.event("CALLER-DONE", "a-n-G", 10, 20));
            live.until(BLUE, "/api/map", "CALLER-DONE");
            live.get(BLUE, "/api/map", "\"uid\":\"SOS-1\"", "!SOS-1-9-1-1", "!SOS-1-LINKED", "!SOS-1-CANCEL");
        }
    }

    private static String alert(String uid, String type, String linkedUid) {
        CotEvent e = CotEvent.create(uid, type, -1);
        e.lat = 10;
        e.lon = 20;
        e.detail.add("link").attr("uid", linkedUid).attr("relation", "p-p");
        boolean isCancel = type.equals("b-a-o-can");
        e.detail.add("emergency").attr(isCancel ? "cancel" : "type", isCancel ? "true" : "911 Alert");
        return e.toXmlString();
    }

    @Test
    void missionCountsAndMemberListsKeepToWhatTheCallerMaySee() throws Exception {
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/counted?creatorUid=B-1&group=Blue&tool=survey", "");
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/locked?creatorUid=B-1&group=Blue&tool=survey&password=Locked-2026", "");
        live.get(BLUE, "/Marti/api/missioncount?tool=survey", "\"data\":2");
        live.get(BLUE, "/Marti/api/missioncount?tool=survey&passwordProtected=false", "\"data\":1");
        live.get(RED, "/Marti/api/missioncount?tool=survey", "\"data\":0");
        String all = "/Marti/api/missions/all/subscriptions/guid";
        live.expect(403, BLUE, "GET", all, null, "administrators only");
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/counted/subscription?uid=B-1", "");
        live.get(ADMIN, all, "\"missionName\":\"counted\"", "\"clientUid\":\"B-1\"", "\"username\":\"blair\"");
    }

    @Test
    void aSubscriptionWithoutAUserIsClaimedWithItsRole() throws Exception {
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/older?creatorUid=B-1&group=Blue", "");
        live.server.missions.update("older", m -> org.jtak.core.Missions.list(m, "subs").add(Json.map("clientUid", "WAITING", "username", "", "role", "MISSION_OWNER")));
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/older/subscription?uid=WAITING", "", "MISSION_OWNER", "\"username\":\"blair\"");
        List<Map<String, Object>> subs = org.jtak.core.Missions.list(live.server.missions.get("older"), "subs");
        assertEquals(1, subs.stream().filter(s -> "WAITING".equals(s.get("clientUid"))).count());
        live.addUser("mate2", false, "Blue");
        live.expect(200, BLUE, "PUT", "/Marti/api/missions/older/role?creatorUid=WAITING&clientUid=NEW-9&role=MISSION_OWNER", "");
        live.expect(200, BLUE, "PUT", "/Marti/api/missions/older/role?creatorUid=WAITING&clientUid=NEW-9", "");
        live.expect(201, "mate2", "PUT", "/Marti/api/missions/older/subscription?uid=NEW-9", "", "!MISSION_OWNER");
    }

    @Test
    void contactsOfAMissionHideDevicesOfOtherGroups() throws Exception {
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/shared?creatorUid=B-1&group=Blue", "");
        live.server.missions.update("shared", m -> m.put("groups", List.of("Blue", "Red")));
        try (ServerTest.TakClient bravo = live.device(RED, "HIDDEN-1", "Quiet")) {
            assertNotNull(bravo);
            live.expect(201, RED, "PUT", "/Marti/api/missions/shared/subscription?uid=HIDDEN-1", "");
            live.until(ADMIN, "/Marti/api/missions/shared/contacts", "\"callsign\":\"Quiet\"");
            live.get(BLUE, "/Marti/api/missions/shared/contacts", "!Quiet", "!Connected");
        }
    }

    @Test
    void smallPagesExplainWhatTheyCannotDo() throws Exception {
        live.expect(400, BLUE, "GET", "/api/qr", null, "data parameter is required");
        live.expect(400, BLUE, "GET", "/api/qr?data=" + "%E2%82%AC".repeat(1500), null, "error");
        live.expect(400, ADMIN, "POST", "/api/letsencrypt", "", "turn on Let's Encrypt first");
        live.expect(409, ADMIN, "POST", "/api/update/install", "", "error");
        live.expect(404, BLUE, "GET", "/api/video/live/none", null, "not found");
        live.expect(404, BLUE, "GET", "/api/video/live/none/index.m3u8", null, "no live stream at that path");
        live.expect(403, NOBODY, "GET", "/api/cluster/blob/abc", null);
        live.expect(403, NOBODY, "GET", "/api/cluster/blob/files/abc", null);
    }

    @Test
    void otherNodesFetchFilesWithTheClusterKey() throws Exception {
        String hash = live.server.files.put("for the other node".getBytes(java.nio.charset.StandardCharsets.UTF_8)).hash();
        try (java.net.http.HttpClient http = java.net.http.HttpClient.newHttpClient()) {
            for (Map.Entry<String, Integer> path : Map.of(hash, 200, "files/" + hash, 200, "0".repeat(64), 404, "files/" + "0".repeat(64), 404).entrySet()) {
                var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + live.config.httpPort + "/api/cluster/blob/" + path.getKey()))
                        .header("Authorization", "Cluster " + CLUSTER_SECRET).build();
                var reply = http.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
                assertEquals(path.getValue(), reply.statusCode(), path.getKey());
                assertTrue(path.getValue() != 200 || reply.body().equals("for the other node"), reply.body());
            }
        }
    }

    @Test
    void aDeviceThatHasNotSaidWhoItIsIsNoContact() throws Exception {
        try (LiveServer own = new LiveServer(c -> { }); ServerTest.TakClient silent = own.connect(BLUE)) {
            assertEquals("1", ServerTest.waitFor(() -> String.valueOf(own.server.broker.clients().size()), "1", 10_000));
            own.get(ADMIN, "/api/chat/contacts", "!" + BLUE);
            assertTrue(silent.reading.isAlive());
        }
    }

    // A position report that says nothing about a team or role.
    private static CotEvent position(String uid) {
        CotEvent e = CotEvent.create(uid, "a-f-G-U-C", 600);
        e.detail.add("contact").attr("callsign", uid + "-call").attr("endpoint", "*:-1:stcp");
        return e;
    }

    // The entry of one device in a list of contacts, or an empty one.
    private static Map<String, Object> entry(String who, String path, String uid) throws Exception {
        Object all = org.jtak.util.Json.parse(live.get(who, path));
        List<?> entries = all instanceof Map<?, ?> m ? (List<?>) m.get("data") : (List<?>) all;
        return entries.stream().map(e -> org.jtak.util.Json.obj(org.jtak.util.Json.map("e", e), "e")).filter(e -> uid.equals(e.get("uid"))).findFirst().orElse(Map.of());
    }

    @Test
    void contactsAreListedWithWhatTheySaidAboutThemselves() throws Exception {
        String all = "/Marti/api/clientEndPoints";
        try (ServerTest.TakClient plain = live.connect(BLUE); ServerTest.TakClient named = live.device(BLUE, "SAID-2", "Said")) {
            plain.send(position("SAID-1").toXmlString());
            live.until(BLUE, all, "SAID-1");
            assertFalse(entry(BLUE, all, "SAID-1").containsKey("team") || entry(BLUE, all, "SAID-1").containsKey("role"));
            assertTrue(entry(BLUE, all, "SAID-2").containsKey("team") && entry(BLUE, all, "SAID-2").containsKey("role"));
            assertEquals(List.of("Cyan", "Team Member"), List.of(entry(BLUE, "/Marti/api/contacts/all", "SAID-1").get("team"), entry(BLUE, "/Marti/api/contacts/all", "SAID-1").get("role")));
            assertEquals("", entry(BLUE, "/Marti/api/users/all", "SAID-1").get("address"), "a user saw the address of someone's device");
            assertTrue(entry(ADMIN, "/Marti/api/users/all", "SAID-1").get("address").toString().contains("127.0.0.1"));
            assertEquals(Map.of(), entry(RED, all, "SAID-1"));
            assertNotNull(named);
        }
        live.gone("SAID-1");
        live.gone("SAID-2");
        for (String uid : List.of("SAID-1", "SAID-2")) {
            Map<String, Object> left = entry(BLUE, all, uid);
            assertEquals("Disconnected", left.get("lastStatus"), uid);
            assertEquals(uid.equals("SAID-2"), left.containsKey("team"), uid);
            assertEquals("Disconnected", entry(ADMIN, all, uid).get("lastStatus"), uid);
            assertEquals(Map.of(), entry(RED, all, uid));
        }
        live.get(BLUE, all + "?showCurrentlyConnectedClients=true", "!SAID-1");
        CotEvent old = position("SAID-OLD");
        live.server.history.record(new org.jtak.core.Message(old, null, java.util.Set.of("Blue")));
        CotEvent direct = position("SAID-DIRECT");
        direct.detail.add("marti").add("dest").attr("callsign", "Someone else");
        live.server.history.record(new org.jtak.core.Message(direct, null, java.util.Set.of("Blue")));
        CotEvent everyone = position("SAID-ALL");
        org.jtak.core.Message toAll = new org.jtak.core.Message(everyone, null, java.util.Set.of());
        toAll.everyone = true;
        live.server.history.record(toAll);
        live.server.history.record(new org.jtak.core.Message(position("SAID-NOBODY"), null, java.util.Set.of()));
        live.until(RED, all, "SAID-ALL");
        live.get(BLUE, all, "SAID-ALL", "SAID-OLD", "!SAID-DIRECT", "!SAID-NOBODY");
        live.get(ADMIN, all, "SAID-DIRECT", "SAID-NOBODY");
        Thread.sleep(1100);
        live.get(BLUE, all + "?secAgo=1", "!SAID-OLD");
        live.get(BLUE, all + "?secAgo=600", "SAID-OLD");
    }

    @Test
    void theMapIsReadByItsFourSides() throws Exception {
        CotEvent here = position("SIDES-1");
        here.lat = 10;
        here.lon = 20;
        live.expect(200, BLUE, "POST", "/Marti/api/cot", here.toXmlString());
        live.until(BLUE, "/Marti/api/cot/sa", "SIDES-1");
        live.get(BLUE, "/Marti/api/cot/sa?left=19&right=21&bottom=9&top=11", "SIDES-1");
        for (String side : List.of("left=21", "right=19", "bottom=11", "top=9")) {
            live.get(BLUE, "/Marti/api/cot/sa?" + side, "!SIDES-1");
        }
        live.get(RED, "/Marti/api/cot/sa", "!SIDES-1");
        live.get(BLUE, "/Marti/api/uidsearch", "SIDES-1");
        live.get(BLUE, "/Marti/api/uidsearch?endDate=2020-01-01T00:00:00Z", "!SIDES-1");
        live.get(BLUE, "/Marti/api/uidsearch?startDate=2099-01-01T00:00:00Z", "!SIDES-1");
    }

    @Test
    void alertsRepeatUntilAnAdministratorEndsThem() throws Exception {
        try (ServerTest.TakClient alpha = live.device(BLUE, "ALERT-A", "Alerted")) {
            CotEvent alert = CotEvent.create("ALERT-1", "b-a-o-tbl", 600);
            alert.detail.add("contact").attr("callsign", "Alerted-Alert");
            alert.detail.add("emergency").attr("type", "911 Alert").text = "Alerted";
            alpha.send(alert.toXmlString());
            live.until(BLUE, "/Marti/api/repeater/list", "ALERT-1");
            live.expect(200, RED, "GET", "/Marti/api/repeater/remove/ALERT-1", null, "false");
            live.get(BLUE, "/Marti/api/repeater/list", "ALERT-1");
            live.expect(200, ADMIN, "DELETE", "/Marti/api/repeater/remove/ALERT-1", null);
            live.expect(404, ADMIN, "DELETE", "/Marti/api/repeater/remove/ALERT-1", null, "not repeating");
        }
        live.expect(400, ADMIN, "POST", "/Marti/api/repeater/period", "often", "expected a number");
        for (String wrong : List.of("0", "3601")) {
            live.expect(400, ADMIN, "POST", "/Marti/api/repeater/period", wrong, "1 to 3600 seconds");
        }
        live.expect(200, ADMIN, "POST", "/Marti/api/repeater/period", "3600", "3600");
    }

    @Test
    void aSentPositionReachesOnlyTheGroupsOfItsSender() throws Exception {
        try (ServerTest.TakClient friend = live.device(BLUE, "LOCATE-B", "Friend"); ServerTest.TakClient stranger = live.device(RED, "LOCATE-R", "Stranger")) {
            live.expect(200, BLUE, "POST", "/locate/api?latitude=47&longitude=-122&name=Lost", "");
            assertEquals("Lost", friend.next("b-m-p-s-p-loc", 10_000).callsign());
            assertEquals(null, stranger.next("b-m-p-s-p-loc", 500), "another group was told where someone is");
        }
        live.get(RED, "/api/map", "!Lost");
    }

    @Test
    void aGroupIsShownPerDirectionWithTheDayItWasMade() throws Exception {
        live.get(ADMIN, "/Marti/api/groups/Blue/in", "\"direction\":\"IN\"", java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString());
        live.get(ADMIN, "/Marti/api/groups/Blue/out", "\"direction\":\"OUT\"");
        org.jtak.store.Collection groups = org.jtak.store.Collection.find(live.server.dataDir.resolve("db"), "groups.jsonl");
        assertTrue(groups.updateIfPresent("Red", g -> {
            g.remove("created");
            return g;
        }) || groups.updateIfPresent("red", g -> {
            g.remove("created");
            return g;
        }));
        live.get(ADMIN, "/Marti/api/groups/Red/IN", "\"created\":\"\"");
    }
}
