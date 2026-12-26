package org.jtak;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.jtak.cot.CotEvent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.event;
import static org.jtak.LiveServer.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Data feeds and messages that reach the subscribers of a mission. */
class MissionFeedsTest {
    private static final String MISSIONS = "/Marti/api/missions/";
    private static final int ARRIVAL_MS = 5000;
    private static final int NOTHING_MORE_MS = 1;
    private static LiveServer live;
    private static String chief;
    private static String blair;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> { });
        live.addUser("casey", false, "Blue");
        chief = live.token(ADMIN);
        blair = live.token(BLUE);
        live.expect(200, chief, "POST", "/Marti/api/datafeeds", json("name", "Radar", "uuid", "RADAR", "type", "API", "filterGroups", List.of("Closed")));
    }

    @AfterAll
    static void stop() {
        live.close();
    }

    private static void mission(String name, String device, String... feeds) throws Exception {
        live.expect(201, blair, "PUT", MISSIONS + name + "?group=Blue&creatorUid=" + device, null);
        live.expect(201, blair, "PUT", MISSIONS + name + "/subscription?uid=" + device, null);
        for (String filter : feeds) {
            live.expect(200, chief, "POST", MISSIONS + name + "/feed?dataFeedUid=RADAR" + filter, null);
        }
    }

    // The closing event is always let through, so once it is here nothing else can follow.
    private static List<String> received(ServerTest.TakClient device, String last) throws Exception {
        List<String> out = new ArrayList<>();
        while (!out.contains(last)) {
            CotEvent e = device.next(x -> x.uid.startsWith("RADAR-"), ARRIVAL_MS);
            assertNotNull(e, last + " never arrived, only " + out);
            out.add(e.uid);
        }
        return out;
    }

    private static void radar(String... events) throws Exception {
        live.expect(200, chief, "POST", "/api/cot?feed=RADAR&groups=Closed", String.join("", events), "\"published\":" + events.length);
    }

    @Test
    void aFeedReachesAMissionThroughItsFilters() throws Exception {
        String area = "&filterPolygon=" + URLEncoder.encode("0,0", StandardCharsets.UTF_8) + "&filterPolygon=10,0&filterPolygon=10,10&filterPolygon=0,10";
        mission("Filtered", "FEED-1", "&filterCotTypes=a-h&filterCallsign=radar-in-call" + area, "&filterCotTypes=a-n");
        try (ServerTest.TakClient bea = live.device(BLUE, "FEED-1", "BEA")) {
            radar(event("RADAR-type", "a-f-G", 5, 5), event("RADAR-name", "a-h-G", 5, 5), event("RADAR-out", "a-h-G", 20, 5).replace("RADAR-out-call", "Radar-In-Call"),
                    event("RADAR-in", "a-h-G", 5, 5), event("RADAR-end", "a-n-G", 50, 50));
            assertEquals(List.of("RADAR-in", "RADAR-end"), received(bea, "RADAR-end"));
        }
    }

    @Test
    void aFeedIsAddedOnceAndOnlyWithSettingsThatWork() throws Exception {
        mission("Careful", "FEED-9");
        String feed = MISSIONS + "Careful/feed?dataFeedUid=";
        live.expect(404, chief, "POST", feed + "Radar", null, "no data feed");
        live.expect(404, chief, "POST", MISSIONS + "Careful/feed", null, "no data feed");
        for (String wrong : List.of("5", "%22a-h%22", "%7B%7D")) {
            live.expect(400, chief, "POST", feed + "RADAR&filterCotTypes=" + wrong, null, "filterCotTypes must be a list");
        }
        live.expect(400, chief, "POST", feed + "RADAR&filterPolygon=0,0&filterPolygon=1,1", null, "at least three points");
        for (int i = 0; i < 2; i++) {
            live.expect(200, chief, "POST", feed + "RADAR&uid=ONCE&filterCotTypes=null&filterPolygon=0,0&filterPolygon=0,1&filterPolygon=1,1&filterPolygon=0,0", null, "0 0,0 1,1 1,0 0");
        }
        assertEquals(1, org.jtak.core.Missions.list(live.server.missions.get("Careful"), "feeds").size());
        live.expect(200, chief, "POST", feed + "RADAR&filterCotTypes=%5B%22a-h%22%5D", null, "a-h");
    }

    @Test
    void twoLinksToOneFeedSendAnEventOnce() throws Exception {
        mission("Twice", "FEED-2", "", "&filterCotTypes=a-h");
        try (ServerTest.TakClient ben = live.device(BLUE, "FEED-2", "BEN")) {
            radar(event("RADAR-one", "a-h-G", 5, 5), event("RADAR-last", "a-h-G", 5, 5));
            assertEquals(List.of("RADAR-one", "RADAR-last"), received(ben, "RADAR-last"));
        }
    }

    @Test
    void theSenderOfAMissionMessageDoesNotGetItBack() throws Exception {
        mission("Echo", "ECHO-1");
        live.expect(201, live.token("casey"), "PUT", MISSIONS + "Echo/subscription?uid=ECHO-2", null);
        try (ServerTest.TakClient bea = live.device(BLUE, "ECHO-1", "BEA"); ServerTest.TakClient cas = live.device("casey", "ECHO-2", "CAS")) {
            String to = "<marti><dest mission=\"Echo\"/></marti></detail>";
            bea.send(event("ECHO-chat", "b-t-f", 5, 5).replace("</detail>", to));
            assertNotNull(cas.next("b-t-f", "ECHO-chat", ARRIVAL_MS), "the other member missed the message");
            bea.send(event("ECHO-note", "t-x-c-t-r", 5, 5).replace("</detail>", to));
            bea.send(event("ECHO-mark", "a-h-G", 5, 5).replace("</detail>", to));
            assertNotNull(cas.next("a-h-G", "ECHO-mark", ARRIVAL_MS));
            live.until(blair, MISSIONS + "Echo", "ECHO-mark");
            bea.send(event("ECHO-gone", "t-x-d-d", 5, 5).replace("</detail>", "<link uid=\"ECHO-mark\" relation=\"p-p\" type=\"a-h-G\"/><link uid=\"ECHO-none\" relation=\"p-p\" type=\"a-h-G\"/>" + to));
            assertNotNull(cas.next("t-x-d-d", "ECHO-gone", ARRIVAL_MS));
            assertNull(bea.next(e -> e.uid.startsWith("ECHO-") && !e.uid.startsWith("ECHO-2"), NOTHING_MORE_MS), "a message came back to its sender");
            live.get(blair, MISSIONS + "Echo/changes", "REMOVE_CONTENT", "ECHO-mark");
        }
    }

    @Test
    void messagesFromPeopleWhoMayNotWriteAreNotKept() throws Exception {
        mission("Closed", "SHUT-1");
        live.expect(200, blair, "PUT", MISSIONS + "Closed/password?password=secret-word&creatorUid=SHUT-1", null);
        mission("Open", "SHUT-1");
        try (ServerTest.TakClient cas = live.device("casey", "SHUT-2", "CAS")) {
            for (String mission : List.of("Closed", "Open", "None")) {
                cas.send(event("SHUT-in-" + mission, "a-h-G", 5, 5).replace("</detail>", "<marti><dest mission=\"" + mission + "\"/></marti></detail>"));
            }
            live.until(blair, MISSIONS + "Open", "SHUT-in-Open");
            String kept = live.get(chief, MISSIONS + "Closed", "!SHUT-in-Closed");
            assertEquals(kept, live.get(chief, MISSIONS + "Closed"));
        }
    }

    @Test
    void anAreaThatCannotBeReadLetsNothingThrough() throws Exception {
        mission("Unreadable", "AREA-1", "");
        live.server.missions.update("Unreadable", m -> org.jtak.core.Missions.list(m, "feeds").getFirst().put("filterPolygon", "north of the river"));
        mission("Everything", "AREA-2", "");
        try (ServerTest.TakClient first = live.device(BLUE, "AREA-1", "AIRA"); ServerTest.TakClient second = live.device(BLUE, "AREA-2", "ALEX")) {
            radar(event("AREA-point", "a-h-G", 5, 5));
            assertNotNull(second.next("a-h-G", "AREA-point", ARRIVAL_MS));
            assertNull(first.next("a-h-G", "AREA-point", NOTHING_MORE_MS), "an event went through an area nobody can read");
        }
    }
}
