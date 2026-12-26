package org.jtak;

import org.jtak.cot.CotEvent;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.NOBODY;
import static org.jtak.LiveServer.RED;
import static org.jtak.LiveServer.event;
import static org.jtak.LiveServer.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(120)
class PagesTest {
    private static final int WAIT_MILLIS = 10_000;
    private static LiveServer live;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> { });
        live.addUser("chum", false, "Blue");
    }

    @AfterAll
    static void stop() {
        live.close();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    @Test
    void inputsAreCreatedChangedAndDeleted() throws Exception {
        String inputs = "/Marti/api/inputs";
        int port = ServerTest.freePort();
        for (String bad : List.of("not json", json("name", "bad/name", "port", port), json("name", "p", "port", 0),
                json("name", "stdtcp", "port", port), json("name", "p", "port", port, "protocol", "smoke"),
                json("name", "p", "port", live.config.tcpPort), json("name", "p", "port", port, "filtergroup", List.of("bad\u0007")),
                json("name", "p", "port", port, "protocol", "multicast", "group", "192.0.2.1"))) {
            live.expect(400, ADMIN, "POST", inputs, bad);
        }
        live.expect(200, ADMIN, "POST", inputs, json("name", "gate", "port", port, "filtergroup", List.of("Blue")), "\"name\":\"gate\"");
        live.expect(400, ADMIN, "POST", inputs, json("name", "gate", "port", port), "already exists");
        live.expect(400, ADMIN, "POST", inputs, json("name", "gate2", "port", port), "already used");
        live.get(ADMIN, inputs + "/gate", "\"running\":true", "\"port\":" + port);
        live.expect(404, ADMIN, "GET", inputs + "/none", null);
        live.expect(200, ADMIN, "PUT", inputs + "/gate", json("auth", "X_509", "coreVersion", 1, "group", "", "archive", false),
                "\"protocol\":\"tls\"", "\"coreVersion\":1", "\"archive\":false");
        live.expect(404, ADMIN, "PUT", inputs + "/none", "{}");
        live.expect(400, ADMIN, "PUT", inputs + "/gate", "[");
        live.expect(403, BLUE, "DELETE", inputs + "/gate", null);
        live.expect(200, ADMIN, "DELETE", inputs + "/gate", null);
        live.expect(404, ADMIN, "DELETE", inputs + "/gate", null);
        live.get(ADMIN, "/Marti/api/database/cotCount", "cotEvents");
        live.get(ADMIN, inputs + "/config", "\"latestSA\":true", "\"archive\":true");
        live.expect(200, ADMIN, "PUT", inputs + "/config", json("latestSA", false, "archive", false), "\"latestSA\":false", "\"archive\":false");
        live.expect(200, ADMIN, "PUT", inputs + "/config", json("latestSA", true, "archive", true), "\"archive\":true");
        live.expect(400, ADMIN, "PUT", inputs + "/config", "x");
        assertTrue(live.server.config().sendLatestSa && live.server.config().saveHistory);
    }

    @Test
    void dataFeedsShowTheirEventsToTheirGroupsOnly() throws Exception {
        String feeds = "/Marti/api/datafeeds";
        int port = ServerTest.freePort();
        live.expect(400, ADMIN, "POST", feeds, "x");
        live.expect(400, ADMIN, "POST", feeds, "{}", "with a name");
        live.expect(400, ADMIN, "POST", feeds, json("name", "Boats", "port", 0));
        live.expect(200, ADMIN, "POST", feeds, json("name", "Boats", "uuid", "FEED-1", "port", port, "type", "streaming",
                "filterGroups", List.of("Red"), "tags", List.of("sea")), "\"tags\":[\"sea\"]", "\"type\":\"Streaming\"");
        live.expect(400, ADMIN, "POST", feeds, json("name", "Boats", "port", port), "already exists");
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.getOutputStream().write((event("BOAT-1", "a-f-S-X", 10, 20) + event("BOAT-2", "a-h-S", 50, 60)).getBytes(StandardCharsets.UTF_8));
            live.until(RED, feeds + "/FEED-1/cots_types", "a-h-S");
        }
        live.get(RED, feeds + "/FEED-1/cots/all", "BOAT-1", "BOAT-2");
        live.get(RED, feeds + "/FEED-1/cots/a-f", "BOAT-1", "!BOAT-2");
        live.get(RED, feeds + "/Boats", "lastSeen", "\"messages\":2");
        live.get(RED, feeds + "/stats", "FEED-1");
        live.get(RED, feeds + "/stats/FEED-1", "FEED-1");
        live.get(RED, feeds + "/bounds/11,19,9,21", "FEED-1");
        for (String away : List.of("1,19,0,21", "11,19,10.5,21", "11,20.5,9,21", "11,19,9,19.5")) {
            live.get(RED, feeds + "/bounds/" + away, "!FEED-1");
        }
        live.expect(400, RED, "GET", feeds + "/bounds/a,b,c,d", null);
        live.expect(400, RED, "GET", feeds + "/bounds/1,2", null);
        String around = "19,9;21,9;21,11;19,11";
        live.get(RED, feeds + "/bounds/polygon?polygon=" + enc(around), "FEED-1");
        live.expect(200, RED, "POST", feeds + "/bounds/polygon", around, "FEED-1");
        live.expect(200, RED, "POST", feeds + "/bounds/polygon", "0,0;1,0;1,1", "!FEED-1");
        for (String bad : List.of("1,2", "a,b;c,d;e,f", "1,2,3;4,5,6;7,8,9", "")) {
            live.expect(400, RED, "POST", feeds + "/bounds/polygon", bad, "lon,lat");
        }
        for (String page : List.of("/Boats", "/FEED-1/cots_types", "/FEED-1/cots/all", "/stats/FEED-1")) {
            live.expect(404, BLUE, "GET", feeds + page, null);
        }
        for (String page : List.of("", "/stats", "/bounds/11,19,9,21")) {
            live.get(BLUE, feeds + page, "!FEED-1");
        }
        live.expect(200, ADMIN, "PUT", feeds + "/Boats", json("name", "Ships", "federated", true), "\"name\":\"Ships\"", "FEED-1");
        live.expect(404, ADMIN, "PUT", feeds + "/Boats", "{}");
        live.expect(200, ADMIN, "DELETE", feeds + "/Ships", null);
        live.expect(404, ADMIN, "DELETE", feeds + "/Ships", null);
    }

    @Test
    void predicateFeedsAreKeptWithTheirRule() throws Exception {
        String page = "/Marti/api/datafeeds/predicate";
        live.expect(400, ADMIN, "POST", page, "x");
        live.expect(400, ADMIN, "POST", page, json("name", "a/b"));
        live.expect(200, ADMIN, "POST", page, json("name", "Fires", "uuid", "PRED-1", "predicateLang", "CEL",
                "predicate", "type == 'a'", "dataSourceEndpoint", "tcp://192.0.2.1:9", "authType", "x_509", "filterGroups", List.of("Red")),
                "\"predicateLang\":\"CEL\"", "\"type\":\"Predicate\"", "\"auth\":\"X_509\"");
        live.expect(200, ADMIN, "PUT", page, json("name", "Fires", "uuid", "PRED-1", "predicate", "changed"), "changed", "CEL");
        live.get(RED, page + "/PRED-1", "changed");
        live.expect(404, BLUE, "GET", page + "/PRED-1", null);
        live.expect(404, ADMIN, "DELETE", page + "/NONE", null);
        live.expect(200, ADMIN, "DELETE", page + "/PRED-1", null);
        live.expect(404, ADMIN, "GET", page + "/PRED-1", null);
    }

    @Test
    void usersAreManagedThroughTheOldPages() throws Exception {
        String users = "/user-management/api";
        live.expect(400, ADMIN, "POST", users + "/new-user", json("username", "u1", "password", "short"));
        live.expect(200, ADMIN, "POST", users + "/new-user", json("username", "u1", "password", LiveServer.PASSWORD,
                "groupList", List.of("Blue"), "groupListIN", List.of("OnlyIn"), "groupListOUT", List.of("OnlyOut")));
        live.get(ADMIN, users + "/get-groups-for-user/u1", "\"groupList\":[\"Blue\"]", "\"groupListIN\":[\"OnlyIn\"]", "\"groupListOUT\":[\"OnlyOut\"]");
        live.expect(404, ADMIN, "GET", users + "/get-groups-for-user/none", null);
        live.get(ADMIN, users + "/list-users", "u1");
        live.get(ADMIN, users + "/users-in-group/OnlyOut", "u1", "!" + BLUE);
        for (String bad : List.of(json("usernameExpression", "x", "startN", 1, "endN", 2), json("usernameExpression", "x[N]", "startN", 2, "endN", 1),
                json("usernameExpression", "x[N]", "startN", 1, "endN", 5000), json("usernameExpression", "/[N]", "startN", 1, "endN", 2))) {
            live.expect(400, ADMIN, "POST", users + "/new-users", bad);
        }
        live.expect(200, ADMIN, "POST", users + "/new-users", json("usernameExpression", "u[N]", "startN", 1, "endN", 3), "!\"u1\"", "u2", "u3", "password");
        try (ServerTest.TakClient device = live.device("u1", "U1-UID", "U1")) {
            live.expect(200, ADMIN, "PUT", users + "/update-groups", json("username", "u1", "groupList", List.of("Red")));
            live.gone("U1-UID");
            assertFalse(device.socket.isClosed());
        }
        assertEquals(List.of("Red"), live.server.directory.user("u1").inGroups());
        live.get("u1", "/api/me", "Red", "!OnlyIn");
        live.expect(404, ADMIN, "PUT", users + "/update-groups", json("username", "none"));
        live.expect(200, ADMIN, "PUT", users + "/update-group-users", json("groupname", "Crew", "usersInGroup", List.of("u1"),
                "usersInGroupIN", List.of("u2"), "usersInGroupOUT", List.of("u3")));
        live.get(ADMIN, users + "/get-groups-for-user/u2", "\"groupListIN\":[\"Crew\"]");
        live.get(ADMIN, users + "/get-groups-for-user/u3", "\"groupListOUT\":[\"Crew\"]");
        live.expect(200, ADMIN, "PUT", users + "/update-group-users", json("groupname", "Crew", "usersInGroup", List.of("u3")));
        live.get(ADMIN, users + "/users-in-group/Crew", "u3", "!u1", "!u2");
        live.expect(400, ADMIN, "PUT", users + "/update-group-users", json("groupname", ""));
        live.expect(404, ADMIN, "PUT", users + "/change-user-password", json("username", "none", "password", LiveServer.PASSWORD));
        live.expect(400, ADMIN, "PUT", users + "/change-user-password", json("username", "u1", "password", "short"));
        live.expect(200, ADMIN, "PUT", users + "/change-user-password", json("username", "u1", "password", "Other-pass-2026"));
        live.expect(401, "u1", "GET", "/api/me", null);
        live.get(ADMIN, "/Marti/api/groups/update/u1");
        live.expect(404, ADMIN, "GET", "/Marti/api/groups/update/none", null);
        live.expect(200, ADMIN, "POST", "/Marti/api/groups/update", "[\"u1\",\"none\"]", "true");
        live.expect(400, ADMIN, "DELETE", users + "/delete-user/" + ADMIN, null);
        live.expect(404, ADMIN, "DELETE", users + "/delete-user/none", null);
        for (String name : List.of("u1", "u2", "u3")) {
            live.expect(200, ADMIN, "DELETE", users + "/delete-user/" + name, null);
        }
    }

    @Test
    void certificatesAreListedDownloadedAndRevoked() throws Exception {
        String certs = "/Marti/api/certadmin/cert";
        live.addUser("certy", false, "Blue");
        for (String kind : List.of("cert", "cert", "enroll", "tcp")) {
            assertEquals(200, live.send(ADMIN, "GET", "/api/packages/" + kind + "?user=certy&host=192.0.2.7", null).statusCode());
        }
        List<Map<String, Object>> mine = live.server.directory.certificates().stream().filter(c -> "certy".equals(Json.str(c, "user", ""))).toList();
        assertEquals(2, mine.size());
        String first = Json.str(mine.get(0), "serial", "");
        String second = Json.str(mine.get(1), "serial", "");
        live.get(ADMIN, certs + "?username=CERTY", first, second);
        live.get(ADMIN, certs + "?username=none", "!" + first);
        live.get(ADMIN, certs + "/" + first, "certy");
        live.get(ADMIN, certs + "/" + first + "/download", "BEGIN CERTIFICATE");
        assertEquals(2, live.unzip(ADMIN, certs + "/download/" + first + "," + second).size());
        live.expect(404, ADMIN, "GET", certs + "/none/download", null);
        live.expect(404, ADMIN, "GET", certs + "/none", null);
        live.expect(404, ADMIN, "DELETE", certs + "/none", null);
        live.expect(200, ADMIN, "DELETE", certs + "/" + first, null);
        live.get(ADMIN, certs + "/revoked", first, "revocationDate", "!" + second);
        live.get(ADMIN, certs + "/active", second, "!" + first);
        live.expect(200, ADMIN, "DELETE", certs + "/revoke/" + second, null);
        live.expect(200, ADMIN, "DELETE", certs + "/delete/" + first + "," + second, null);
        live.get(ADMIN, certs, "!" + first, "!" + second);
        live.expect(404, ADMIN, "POST", "/api/certificates/none/revoke", null);
    }

    @Test
    void aRevokedCertificateDisconnectsItsDevice() throws Exception {
        for (String page : List.of("DELETE /Marti/api/certadmin/cert/%s", "POST /api/certificates/%s/revoke")) {
            try (ServerTest.TakClient device = live.device(BLUE, "REVOKE-UID", "REVOKE")) {
                String serial = live.server.broker.byUid("REVOKE-UID").certSerial;
                String[] call = page.formatted(serial).split(" ");
                assertTrue(live.send(ADMIN, call[0], call[1], null).statusCode() < 300, page);
                live.gone("REVOKE-UID");
                assertFalse(device.socket.isClosed());
            }
        }
    }

    @Test
    void connectedDevicesAreShownFilteredAndDropped() throws Exception {
        try (ServerTest.TakClient device = live.device(BLUE, "SUB-UID", "SUB"); ServerTest.TakClient other = live.device(RED, "SUB-RED", "SUBRED");
             ServerTest.TakClient near = live.device(BLUE, "SUB-NEAR", "NEAR")) {
            String one = "/Marti/api/subscription/SUB-UID";
            live.get(BLUE, one, "\"callsign\":\"SUB\"", "\"ipAddress\":\"\"");
            live.get(ADMIN, one, "\"ipAddress\":\"127.0.0.1");
            live.expect(404, RED, "GET", one, null);
            live.get(RED, "/Marti/api/subscriptions/all", "SUB-RED", "!SUB-UID");
            String hide = "/Marti/api/subscriptions/incognito/SUB-UID";
            live.expect(403, RED, "POST", hide, null);
            live.expect(200, BLUE, "POST", hide, null);
            live.get(BLUE, one, "\"incognito\":true");
            live.expect(200, BLUE, "POST", hide, null);
            live.expect(404, BLUE, "POST", "/Marti/api/subscriptions/incognito/none", null);

            String filter = "/Marti/api/subscriptions/SUB-UID/filter";
            live.expect(404, ADMIN, "PUT", "/Marti/api/subscriptions/none/filter", "<a/>");
            live.expect(404, ADMIN, "DELETE", "/Marti/api/subscriptions/none/filter", null);
            for (String bad : List.of("<a", "<a/>", "<filter><geospatialFilter/></filter>",
                    "<filter><geospatialFilter><boundingBox minLatitude='x'/></geospatialFilter></filter>",
                    "<filter><geospatialFilter><boundingBox minLatitude='NaN' minLongitude='0' maxLatitude='5' maxLongitude='5'/></geospatialFilter></filter>")) {
                live.expect(400, ADMIN, "PUT", filter, bad);
            }
            live.expect(200, ADMIN, "PUT", filter, "<filter><geospatialFilter><boundingBox minLatitude='0' minLongitude='0' maxLatitude='5' maxLongitude='5'/>"
                    + "</geospatialFilter></filter>");
            near.send(event("FAR-AWAY", "a-n-A", 40, 40) + event("CLOSE-BY", "a-n-A", 2, 2));
            assertEquals("CLOSE-BY", device.next("a-n-A", WAIT_MILLIS).uid, "the area filter let another place through");
            live.expect(200, ADMIN, "DELETE", filter, null);
            near.send(event("FAR-AWAY", "a-n-A", 40, 40));
            assertEquals("FAR-AWAY", device.next("a-n-A", WAIT_MILLIS).uid);
            live.expect(200, BLUE, "POST", "/locate/api?latitude=2&longitude=2&name=Spot&remarks=near", null);
            assertEquals("near", device.next("b-m-p-s-p-loc", WAIT_MILLIS).detail.child("remarks").text);
            live.expect(200, BLUE, "POST", "/locate/api?latitude=40&longitude=40&name=", null);
            assertEquals("Locate", device.next("b-m-p-s-p-loc", WAIT_MILLIS).callsign());
            live.expect(400, BLUE, "POST", "/locate/api?latitude=x&longitude=2", null);
            live.expect(400, BLUE, "POST", "/locate/api?latitude=200&longitude=2", null);

            live.get(ADMIN, "/api/clients", "SUB-UID");
            live.expect(404, ADMIN, "DELETE", "/api/clients/none", null);
            live.expect(200, ADMIN, "DELETE", "/Marti/api/subscriptions/delete/SUB-UID", null);
            live.gone("SUB-UID");
            live.expect(404, ADMIN, "DELETE", "/Marti/api/subscriptions/delete/none", null);
            live.expect(204, ADMIN, "DELETE", "/api/clients/" + live.server.broker.byUid("SUB-RED").id, null);
            live.gone("SUB-RED");
            assertFalse(other.socket.isClosed());
        }
    }

    @Test
    void staticSubscriptionsAreAddedAndRemoved() throws Exception {
        String add = "/Marti/api/subscriptions/add";
        try (ServerSocket target = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
            int port = target.getLocalPort();
            live.expect(400, ADMIN, "POST", add, json("uid", "S1", "subaddr", "127.0.0.1", "subport", "x"));
            live.expect(400, ADMIN, "POST", add, json("uid", "S1", "subaddr", "127.0.0.1", "subport", port, "xpath", "//event"));
            String good = json("uid", "S1", "protocol", "tcp", "subaddr", "127.0.0.1", "subport", String.valueOf(port), "filterGroups", "Blue");
            live.expect(201, ADMIN, "POST", add, good, "\"to\":\"tcp:127.0.0.1:" + port);
            live.expect(409, ADMIN, "POST", add, good);
            live.get(ADMIN, "/api/subscriptions/static", "S1");
            live.expect(200, ADMIN, "DELETE", "/Marti/api/subscriptions/delete/S1", null);
            live.get(ADMIN, "/api/subscriptions/static", "!S1");
        }
    }

    @Test
    void groupsAreSwitchedForUsersAndByPosition() throws Exception {
        live.addUser("switchy", false, "SwA", "SwB");
        String forced = "/Marti/api/groups/activeForce?username=";
        String off = "[{\"name\":\"SwA\",\"direction\":\"IN\",\"active\":false}]";
        live.expect(404, ADMIN, "PUT", forced + "none", off);
        live.expect(403, BLUE, "PUT", forced + "switchy", off);
        live.expect(200, ADMIN, "PUT", forced + "switchy", off);
        live.expect(400, ADMIN, "PUT", forced + "switchy", "[{\"name\":\"SwA\",\"direction\":\"UP\"}]");
        live.expect(403, ADMIN, "PUT", forced + "switchy", "[{\"name\":\"Red\",\"direction\":\"IN\"}]");
        live.expect(400, ADMIN, "PUT", forced + "switchy", "{}");
        int bit = live.server.directory.groupNames().indexOf("SwA");
        live.expect(400, "switchy", "PUT", "/Marti/api/groups/activebits", "{}");
        live.expect(200, "switchy", "PUT", "/Marti/api/groups/activebits", "[" + bit + ",\"x\"]");
        live.get("switchy", "/api/me", "SwA", "!SwB");
        live.expect(200, NOBODY, "GET", "/Marti/api/cadownload", null, "disabled");
        live.get(ADMIN, "/Marti/api/util/isLdapAdmin", "false");
    }

    @Test
    void storedEventsAreSentToAnotherAddress() throws Exception {
        try (ServerTest.TakClient device = live.device(BLUE, "QUERY-UID", "QUERY")) {
            for (int step = 0; step < 3; step++) {
                device.send(event("QUERY-" + (step % 2), "a-n-G", 10 + step, 20));
            }
            device.send(event("QUERY-H", "a-h-G", 10, 20));
            live.until(BLUE, "/Marti/GetCotData?uid=QUERY-H", "QUERY-H");
            live.until(BLUE, "/Marti/GetCotData?uid=QUERY-0", "\"lat\":12");
            for (String[] shown : new String[][] {{"a-h-G", "ff0000ff"}, {"a-n-G", "ff00ff00"}, {"a-u-G", "ff00ffff"}}) {
                device.send(ServerTest.sa("QUERY-UID", "QUERY").replace("a-f-G-U-C", shown[0]));
                live.until(BLUE, "/Marti/LatestKML?secago=600&cotType=a-x," + shown[0].substring(0, 4) + "*", shown[1]);
            }
            live.get(BLUE, "/Marti/LatestKML?cotType=a-f", "!QUERY");
            live.get(RED, "/Marti/LatestKML", "!QUERY");
        }
        live.get(BLUE, "/Marti/GetCotData?cotId=QUERY-H&xml=1", "<event", "QUERY-H-call");
        live.expect(404, RED, "GET", "/Marti/GetCotData?uid=QUERY-H", null);
        live.expect(400, BLUE, "GET", "/Marti/GetCotData", null);
        live.get(BLUE, "/Marti/api/cot?uids=QUERY-H,,none", "QUERY-H");
        live.get(RED, "/Marti/api/cot?uids=QUERY-H", "!QUERY-H");
        live.get(BLUE, "/Marti/api/cot/search/QUERY-H", "QUERY-H");
        live.get(BLUE, "/Marti/api/cot/search/date", "QUERY-H");
        live.expect(400, BLUE, "GET", "/Marti/api/cot/search/date?start=bad", null, "a time must look like");
        live.expect(400, BLUE, "GET", "/Marti/api/cot/search/date?start=2026-01-01T00:00:00Z&end=2025-01-01T00:00:00Z", null);
        for (String bad : List.of("x", "-5")) {
            live.expect(400, BLUE, "GET", "/Marti/LatestKML?secago=" + bad, null);
        }

        String query = "/Marti/CotQueryServlet?hostName=127.0.0.1&uid=QUERY-0";
        live.expect(400, ADMIN, "GET", query + "&port=x", null);
        live.expect(400, ADMIN, "GET", query + "&port=9&minimumStartTime=yesterday", null, "a time must look like");
        live.server.config().hardened = true;
        try {
            live.expect(400, ADMIN, "GET", query + "&port=9", null, "only TLS connections, so the connection to tcp://127.0.0.1:9 stays closed");
        } finally {
            live.server.config().hardened = false;
        }
        try (ServerSocket target = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
            String to = query + "&port=" + target.getLocalPort();
            assertEquals(2, sentEvents(target, to + "&replayMode=true&replaySpeed=100"));
            assertEquals(1, sentEvents(target, to + "&latestByUid=true"));
            assertEquals(2, sentEvents(target, to + "&maximumResults=many&replaySpeed=fast"));
            assertEquals(1, sentEvents(target, to + "&searchArea=rectangle&rectangleTop=10.5&rectangleBottom=9&rectangleLeft=19&rectangleRight=21"));
            assertEquals(1, sentEvents(target, to + "&searchArea=circle&centerLatitude=12&centerLongitude=20&radius=100"));
            assertEquals(1, sentEvents(target, to + "&maximumResults=1&searchArea=circle&centerLatitude=10&centerLongitude=20&radius=100"),
                    "the limit was applied before the area");
            assertEquals(0, sentEvents(target, to + "&searchArea=rectangle&rectangleTop=90&rectangleBottom=-90&rectangleLeft=170&rectangleRight=-170"));
            assertEquals(2, sentEvents(target, to + "&searchArea=rectangle&rectangleTop=90&rectangleBottom=-90&rectangleLeft=19&rectangleRight=-170"));
            for (String bad : List.of("x", "", "NaN")) {
                live.expect(400, ADMIN, "GET", to + "&searchArea=circle&centerLongitude=20&radius=100&centerLatitude=" + bad, null,
                        "centerLatitude must be a number");
            }
            assertEquals(0, sentEvents(target, to + "&cotType=a-u"));
        }
        try (DatagramSocket target = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"))) {
            target.setSoTimeout(WAIT_MILLIS);
            live.get(ADMIN, query + "&protocol=udp&latestByUid=true&port=" + target.getLocalPort());
            DatagramPacket p = new DatagramPacket(new byte[65_536], 65_536);
            target.receive(p);
            assertTrue(new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8).contains("QUERY-0"));
        }
        live.get(ADMIN, query + "&port=" + ServerTest.freePort());
        live.until(ADMIN, "/Marti/api/cot/search", "ERROR");
        live.expect(400, ADMIN, "POST", "/Marti/DBAdmin", "{}");
        live.expect(200, ADMIN, "POST", "/Marti/DBAdmin?action=vacuum", null, "Success");
    }

    @Test
    void onlyTheNewestQueriesAreListed() throws Exception {
        int closed = ServerTest.freePort();
        String token = live.token(ADMIN);
        for (int i = 0; i < 205; i++) {
            live.get(token, "/Marti/CotQueryServlet?hostName=127.0.0.1&uid=none&port=" + closed);
        }
        live.until(ADMIN, "/Marti/api/cot/search", "ERROR");
        live.get(ADMIN, "/Marti/CotQueryServlet?hostName=127.0.0.1&uid=none&port=" + closed);
        int listed = live.get(ADMIN, "/Marti/api/cot/search").split("\"target\"", -1).length - 1;
        assertTrue(listed > 150 && listed <= 205, listed + " queries are listed");
    }

    @Test
    void theAuthorityCertificateIsHandedOutWhenAllowed() throws Exception {
        live.server.federation.config.update(c -> c.put("caDownload", true));
        try {
            live.get(NOBODY, "/Marti/api/cadownload", "-----BEGIN CERTIFICATE-----");
        } finally {
            live.server.federation.config.update(c -> c.put("caDownload", false));
        }
    }

    private static byte[] zipOf(int files, int bytesEach) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(out)) {
            for (int i = 0; i < files; i++) {
                z.putNextEntry(new java.util.zip.ZipEntry("log" + i + ".txt"));
                z.write(new byte[bytesEach]);
            }
        }
        return out.toByteArray();
    }

    @Test
    void deviceLogsCannotFillTheServer() throws Exception {
        String logs = "/Marti/ErrorLog?uid=";
        assertEquals(413, live.send(BLUE, "POST", logs + "LARGE", zipOf(5, 14 << 20)).statusCode());
        live.expect(200, BLUE, "POST", logs + "FIRST", "the oldest log, soon removed");
        assertEquals(200, live.send(BLUE, "POST", logs + "MANY", zipOf(5000, 1)).statusCode());
        live.get(ADMIN, logs + "FIRST", "!FIRST");
        live.expect(200, ADMIN, "DELETE", "/Marti/ErrorLog?id=ALL&uid=MANY", null, "\"deleted\":5000");
    }

    private static long sentEvents(ServerSocket target, String query) throws Exception {
        live.get(ADMIN, query);
        try (Socket s = target.accept()) {
            s.setSoTimeout(WAIT_MILLIS);
            return new String(s.getInputStream().readAllBytes(), StandardCharsets.UTF_8).split("<event ", -1).length - 1L;
        }
    }

    @Test
    void deviceLogsWithTheSameNameAreAllKept() throws Exception {
        byte[] zip = MapPointsTest.zip(Map.of("monday/atak.log", "first day", "tuesday/atak.log", "second day"));
        assertEquals(200, live.send(BLUE, "POST", "/Marti/ErrorLog?uid=TWICE", zip).statusCode());
        live.get(ADMIN, "/Marti/ErrorLog?uid=TWICE", "\"atak.log\"", "\"atak-2.log\"");
        live.expect(200, ADMIN, "DELETE", "/Marti/ErrorLog?id=ALL&uid=TWICE", null, "\"deleted\":2");
    }

    @Test
    void deviceLogsAreUnpackedListedAndDeleted() throws Exception {
        String logs = "/Marti/ErrorLog";
        String sent = "?uid=LOG-UID&callsign=LOGGER&platform=ATAK&majorVersion=5";
        live.expect(400, BLUE, "POST", logs, "text");
        live.expect(400, BLUE, "POST", logs + "?uid=X", "");
        live.expect(200, BLUE, "POST", logs + sent, "plain text, with punctuation!");
        byte[] zip = MapPointsTest.zip(Map.of("MANIFEST/m.xml", "skip", "../../a/crash report.txt", "crashed"));
        assertEquals(200, live.send(BLUE, "POST", logs + sent, zip).statusCode());
        live.expect(200, BLUE, "POST", logs + sent, Base64.getEncoder().encodeToString(zip));
        live.expect(200, BLUE, "POST", logs + sent, "=abc=");
        String list = live.get(ADMIN, logs + "?uid=LOG-UID&callsign=logger&platform=atak", "crash_report.txt", "\"user\":\"" + BLUE + "\"");
        List<Map<String, Object>> stored = Json.objects(Json.map("l", Json.parse(list)), "l");
        assertEquals(4, stored.size());
        live.get(ADMIN, logs + "?uid=none", "!LOG-UID");
        String plain = Json.str(stored.getLast(), "id", String.valueOf(Json.num(stored.getLast(), "id", 0)));
        live.get(ADMIN, "/api/client-logs/" + plain, "with punctuation!");
        live.expect(404, ADMIN, "GET", logs + "?id=99999", null);
        Map<String, String> all = live.unzip(ADMIN, logs + "?id=ALL&uid=LOG-UID");
        assertEquals(4, all.size());
        assertEquals(2, all.values().stream().filter("crashed"::equals).count());
        try (var files = Files.walk(live.dir)) {
            for (Path f : files.filter(p -> p.getFileName().toString().equals(plain + ".log")).toList()) {
                Files.delete(f);
            }
        }
        live.expect(404, ADMIN, "GET", logs + "?id=" + plain, null, "missing");
        live.expect(400, ADMIN, "DELETE", logs, null);
        live.expect(200, ADMIN, "DELETE", "/api/client-logs/" + plain, null, "\"deleted\":1");
        live.expect(200, ADMIN, "DELETE", logs + "?id=ALL&uid=LOG-UID", null, "\"deleted\":3");
    }

    @Test
    void encryptionKeysAreHandedOutOnce() throws Exception {
        String keys = "/Marti/api/signal/identity";
        String bundle = json("deviceId", 1, "registrationId", 7, "identityKey", "ID", "preKeys", List.of(Json.map("id", 1)),
                "kyberPreKeys", List.of(Json.map("id", 11), Json.map("id", 12, "lastResort", true)));
        for (String bad : List.of("x", "{}")) {
            live.expect(400, BLUE, "POST", keys + "?clientUid=KEY-1", bad);
        }
        live.expect(200, BLUE, "POST", keys + "?clientUid=KEY-1", bundle);
        live.expect(403, RED, "POST", keys + "?clientUid=KEY-1", bundle);
        live.get(RED, keys + "/metadata?clientUid=KEY-1", "\"registrationId\":7", "\"preKeyCount\":1", "\"kyberPreKeyCount\":2");
        live.get(RED, keys + "/preKeyCount?clientUid=KEY-1", "1");
        live.get(RED, keys + "?clientUid=KEY-1", "\"id\":1", "\"id\":11", "!\"id\":12", "!" + BLUE);
        live.get(RED, keys + "?clientUid=KEY-1", "\"preKeys\":[]", "\"id\":12");
        for (String page : List.of("", "/metadata", "/preKeyCount")) {
            live.expect(404, RED, "GET", keys + page + "?clientUid=none", null);
        }
        try (ServerTest.TakClient device = live.device(BLUE, "KEY-2", "KEYDEVICE")) {
            live.expect(403, RED, "POST", keys + "?clientUid=KEY-2", bundle);
            assertFalse(device.socket.isClosed());
        }
    }

    @Test
    void aDeletedGroupLosesItsMembers() throws Exception {
        live.expect(204, ADMIN, "POST", "/api/groups", json("name", "Night", "description", "Late shift"));
        live.server.directory.putUser("owl", LiveServer.PASSWORD, false, List.of("Night", "Blue"), List.of("Night"));
        try (ServerTest.TakClient owl = live.device("owl", "OWL-1", "OWL")) {
            live.expect(204, ADMIN, "DELETE", "/api/groups/Night", null);
            live.get(ADMIN, "/api/groups", "!Night");
            assertEquals(List.of("Blue"), live.server.directory.user("owl").inGroups());
            assertEquals(List.of(), live.server.directory.user("owl").outGroups());
            String left = ServerTest.waitFor(() -> "in Night: " + live.server.broker.clients().stream()
                    .filter(c -> c.identity().inGroups().contains("Night")).count(), "in Night: 0", WAIT_MILLIS);
            assertEquals("in Night: 0", left);
            assertFalse(owl.socket.isClosed());
        }
        String everyone = live.server.config().anonymousGroup;
        live.expect(400, ADMIN, "DELETE", "/api/groups/" + everyone, null, "cannot be deleted");
    }

    @Test
    void adminPagesReportAndChangeTheServer() throws Exception {
        live.expect(204, ADMIN, "POST", "/api/groups", json("name", "Temp", "description", "Short lived"));
        live.get(ADMIN, "/api/groups", "Short lived");
        live.expect(204, ADMIN, "DELETE", "/api/groups/Temp", null);
        live.expect(404, ADMIN, "DELETE", "/api/groups/Temp", null);
        live.get(ADMIN, "/api/logs?after=0");
        live.get(ADMIN, "/api/system");
        live.get(ADMIN, "/api/storage", "\"name\":\"users\"", "diskFree");
        live.expect(200, ADMIN, "POST", "/api/storage/compact", null, "compacted");
        live.expect(404, ADMIN, "DELETE", "/api/emergencies/none", null);
        live.expect(404, ADMIN, "DELETE", "/api/files/none", null);
        live.get(ADMIN, "/api/files");
        String exported = live.get(ADMIN, "/api/users/export", BLUE);
        live.expect(200, ADMIN, "POST", "/api/users/import", exported, "imported");
        live.expect(400, ADMIN, "DELETE", "/api/users/" + ADMIN, null);
        live.expect(404, ADMIN, "DELETE", "/api/users/none", null);
        live.addUser("sleepy", false, "Blue");
        live.expect(204, ADMIN, "POST", "/api/users/sleepy/disabled", json("disabled", true));
        live.expect(401, "sleepy", "GET", "/api/me", null);
        live.expect(204, ADMIN, "POST", "/api/users/sleepy/disabled", json("disabled", false));
        live.get("sleepy", "/api/me", "sleepy");
        live.expect(403, "sleepy", "POST", "/api/me/password", json("current", "wrong", "password", "Next-pass-2026"));
        live.expect(204, "sleepy", "POST", "/api/me/password", json("current", LiveServer.PASSWORD, "password", "Next-pass-2026"));
        live.expect(401, "sleepy", "GET", "/api/me", null);
        live.expect(204, ADMIN, "DELETE", "/api/users/sleepy", null);
    }

    @Test
    void connectionCodesPackagesAndLinksAreForTheirOwner() throws Exception {
        String code = "/api/connect/qr";
        live.expect(200, BLUE, "POST", code, json("kind", "atak", "host", "tak.example.org"), "tak.example.org", "svg xmlns", BLUE,
                "\"trusted\":false");
        for (String kind : List.of("itak", "itak-tcp", "dashboard")) {
            live.expect(200, BLUE, "POST", code, json("kind", kind, "host", "2001:db8::1"), "2001:db8::1");
        }
        live.expect(400, BLUE, "POST", code, json("kind", "smoke"));
        live.expect(400, BLUE, "POST", code, json("host", "a b"));
        live.expect(403, BLUE, "POST", code, json("user", RED));
        live.expect(404, ADMIN, "POST", code, json("user", "none"));
        live.get(BLUE, "/api/connect", "itakTls", "caFingerprint");

        live.expect(403, BLUE, "GET", "/api/packages/cert?user=" + RED, null);
        live.expect(400, BLUE, "GET", "/api/packages/cert?host=a%20b", null);
        live.expect(404, ADMIN, "GET", "/api/packages/cert?user=none", null);
        live.expect(401, NOBODY, "GET", "/api/packages/cert", null);
        for (String kind : List.of("tcp", "enroll", "cert")) {
            assertTrue(live.unzip(BLUE, "/api/package?host=tak.example.org&type=" + kind).values().stream().anyMatch(f -> f.contains("tak.example.org")), kind);
        }
        live.expect(400, BLUE, "GET", "/api/package?type=smoke", null);
        live.expect(403, BLUE, "GET", "/api/package?user=" + RED, null);
        live.expect(404, ADMIN, "GET", "/api/package?user=none", null);
        live.expect(400, BLUE, "GET", "/api/package?host=a%20b", null);

        String link = "/api/package/link";
        live.expect(400, BLUE, "POST", link, json("type", "smoke"));
        live.expect(403, BLUE, "POST", link, json("user", RED));
        live.expect(404, ADMIN, "POST", link, json("user", "none"));
        live.expect(400, BLUE, "POST", link, json("host", "a b"));
        String made = live.expect(200, BLUE, "POST", link, json("type", "cert", "minutes", 99_999, "plain", true), "http://", "svg xmlns");
        String path = Json.str(Json.parseObject(made), "url", "").replaceFirst("^http://[^/]+", "");
        assertEquals(200, live.send(NOBODY, "HEAD", path, null).statusCode());
        assertFalse(live.unzip(NOBODY, path).isEmpty());
        live.expect(404, NOBODY, "GET", path, null);
        assertEquals(404, live.send(NOBODY, "HEAD", path, null).statusCode());
        live.expect(200, BLUE, "POST", link, json("host", "tak.example.org"), "https://tak.example.org:" + live.config.enrollPort);
        live.get(NOBODY, "/Marti/api/ver", "test");
        live.get(BLUE, "/api/ca.pem", "BEGIN CERTIFICATE");
    }

    @Test
    void officialSettingsPagesReadBackWhatTheySave() throws Exception {
        for (String which : List.of("delivery", "read", "dos")) {
            live.expect(400, ADMIN, "PUT", "/Marti/api/qos/" + which + "/enable", "\"x\"");
            live.expect(400, ADMIN, "PUT", "/Marti/api/qos/" + which + "/enable", "");
            live.expect(200, ADMIN, "PUT", "/Marti/api/qos/" + which + "/enable", "true", "true");
            live.get(ADMIN, "/Marti/api/qos/ratelimit/" + which + "/active", "\"data\":");
            live.expect(200, ADMIN, "PUT", "/Marti/api/qos/" + which + "/enable", "false", "false");
            live.get(ADMIN, "/Marti/api/qos/ratelimit/" + which + "/active", "-1");
        }
        live.expect(400, ADMIN, "PUT", "/Marti/api/qos/delivery/set", "{}");
        live.expect(200, ADMIN, "PUT", "/Marti/api/qos/delivery/set", "[{\"clientThresholdCount\":0,\"reportingRateLimitSeconds\":7}]", "7");
        live.expect(200, ADMIN, "PUT", "/Marti/api/qos/delivery/enable", "true");
        live.get(ADMIN, "/Marti/api/qos/ratelimit/delivery/active", "\"data\":7");
        live.expect(200, ADMIN, "PUT", "/Marti/api/qos/delivery/enable", "false");

        live.expect(200, ADMIN, "PUT", "/Marti/api/qos/read/set", "[{\"clientThresholdCount\":500,\"reportingRateLimitSeconds\":7}]", "7");
        live.expect(200, ADMIN, "PUT", "/Marti/api/qos/read/enable", "true");
        live.get(ADMIN, "/Marti/api/qos/ratelimit/read/active", "\"data\":-1");
        live.expect(200, ADMIN, "PUT", "/Marti/api/qos/read/enable", "false");

        String security = "/Marti/api/security/config";
        live.expect(400, ADMIN, "PUT", security, json("validityDays", 0));
        live.expect(200, ADMIN, "PUT", security, json("validityDays", 90, "x509addAnon", false), "90", "\"x509addAnon\":false");
        live.get(ADMIN, "/Marti/api/security/verifyConfig", "Successfully");
        live.get(ADMIN, "/Marti/api/cachedInputConfig", "stdssl", "stdtcp", "stdudp");
        live.get(NOBODY, "/Marti/api/security/isSecure", "true");
        org.jtak.Config ports = live.server.config();
        int[] kept = {ports.tlsPort, ports.httpsPort, ports.enrollPort};
        try {
            ports.enrollPort = 0;
            live.get(ADMIN, security, "\"enableEnrollment\":false");
            ports.httpsPort = 0;
            live.get(NOBODY, "/Marti/api/security/isSecure", "false");
            ports.tlsPort = 0;
            live.get(NOBODY, "/Marti/api/security/isSecure", "false");
        } finally {
            ports.tlsPort = kept[0];
            ports.httpsPort = kept[1];
            ports.enrollPort = kept[2];
        }
        live.get(ADMIN, security, "\"enableEnrollment\":true");

        String sign = "/Marti/api/authentication/config";
        live.expect(200, ADMIN, "POST", sign, null, "No LDAP server");
        live.expect(400, ADMIN, "PUT", sign, json("url", "http://192.0.2.1"));
        String address = "ldap://127.0.0.1:" + ServerTest.freePort();
        live.expect(200, ADMIN, "PUT", sign, json("url", address, "groupPrefix", "TAK_",
                "serviceAccountDN", "cn=a", "serviceAccountCredential", "Hidden-2026", "groupBaseRDN", "dc=b"), "********", "!Hidden-2026");
        live.expect(200, ADMIN, "PUT", sign, json("url", address, "serviceAccountCredential", "********"));
        assertEquals("Hidden-2026", live.server.config().ldapBindPassword);
        String moved = "ldap://127.0.0.1:" + ServerTest.freePort();
        live.expect(400, ADMIN, "PUT", sign, json("url", moved, "serviceAccountCredential", "********"), "enter the bind password again");
        assertEquals(List.of(address), live.server.config().ldapUrls);
        live.expect(200, ADMIN, "PUT", sign, json("url", moved, "serviceAccountCredential", "Moved-2026"), "!Moved-2026");
        assertEquals("Moved-2026", live.server.config().ldapBindPassword);
        live.get(BLUE, "/Marti/api/groupprefix", "TAK_");
        live.expect(200, ADMIN, "POST", sign, null, "Could not use the LDAP server");
        live.expect(200, ADMIN, "PUT", sign, json("url", ""));
        live.get(ADMIN, sign, "!ldap://");

        for (String page : List.of("/files/api/config", "/Marti/files/api/config")) {
            live.expect(400, ADMIN, "POST", page, json("uploadSizeLimit", 0));
            live.expect(200, ADMIN, "POST", page, json("uploadSizeLimit", 321));
            live.get(BLUE, page, "321");
        }
        for (String page : List.of("/vbm/api", "/Marti/vbm/api")) {
            live.expect(200, ADMIN, "POST", page + "/config", json("vbmEnabled", true, "sipShVbmEnabled", true, "classifications", List.of("SECRET")));
            live.get(BLUE, page + "/config", "\"vbmEnabled\":true", "\"sipShVbmEnabled\":true");
            live.get(BLUE, page + "/classification", "SECRET");
        }
    }

    @Test
    void mapLayersInjectorsAndFileDetailsAreChanged() throws Exception {
        String layers = "/Marti/api/maplayers";
        for (String bad : List.of("{}", json("name", "x".repeat(201)), json("name", "a", "url", "ftp://b"), json("name", "a", "uid", "../b"))) {
            live.expect(400, ADMIN, "POST", layers, bad);
        }
        live.expect(200, ADMIN, "POST", layers, json("name", "One", "uid", "L1", "defaultLayer", true, "url", "https://192.0.2.1/{z}"));
        live.expect(409, ADMIN, "POST", layers, json("name", "One", "uid", "L1"));
        live.expect(200, ADMIN, "POST", layers, json("name", "Two", "uid", "L2", "defaultLayer", true));
        live.get(BLUE, layers + "/L1", "\"defaultLayer\":false");
        live.expect(200, ADMIN, "PUT", layers, json("name", "Renamed", "uid", "L1"), "createTime");
        live.expect(404, ADMIN, "PUT", layers, json("name", "None", "uid", "L9"));
        live.get(BLUE, layers + "/all", "Renamed", "Two");
        live.expect(200, ADMIN, "DELETE", layers + "/L1", null);
        live.expect(404, ADMIN, "DELETE", layers + "/L1", null);
        live.expect(404, BLUE, "GET", layers + "/L1", null);

        String inject = "/Marti/api/injectors/cot/uid";
        live.expect(400, ADMIN, "POST", inject, json("uid", "INJ-1"));
        live.expect(400, ADMIN, "POST", inject, json("uid", "INJ-1", "toInject", "<a"));
        live.expect(200, ADMIN, "POST", inject, json("uid", "INJ-1", "toInject", "<extra note='added'/>"), "added");
        live.get(BLUE, inject, "INJ-1");
        try (ServerTest.TakClient a = live.device(BLUE, "INJ-A", "INJA"); ServerTest.TakClient b = live.device(BLUE, "INJ-B", "INJB")) {
            a.send(event("INJ-1", "a-n-G", 1, 1));
            assertEquals("added", b.next("a-n-G", WAIT_MILLIS).detail.child("extra").attr("note"));
        }
        live.expect(200, ADMIN, "DELETE", inject + "/INJ-1", null);
        live.expect(404, ADMIN, "DELETE", inject + "?uid=INJ-1", null);

        String hash = live.expect(200, BLUE, "POST", "/Marti/sync/upload?name=note.txt", "file text");
        hash = Json.str(Json.parseObject(hash), "Hash", Json.str(Json.parseObject(hash), "hash", ""));
        String meta = "/Marti/api/sync/metadata/" + hash + "/";
        for (String[] change : new String[][] {{"name", "\"a/b.txt\""}, {"mimetype", "text/x-note"}, {"creatorUid", "ME"},
                {"latitude", "12.5"}, {"longitude", "-3"}, {"altitude", "8"}}) {
            live.expect(200, BLUE, "PUT", meta + change[0], change[1]);
        }
        live.get(BLUE, "/Marti/api/resources/" + hash, "a_b.txt", "text/x-note");
        live.expect(400, BLUE, "PUT", meta + "latitude", "north");
        live.expect(400, BLUE, "PUT", meta + "latitude", "91");
        live.expect(400, BLUE, "PUT", meta + "altitude", "NaN");
        live.expect(400, BLUE, "PUT", meta + "color", "red");
        live.expect(404, BLUE, "PUT", "/Marti/api/sync/metadata/none/name", "x");
        live.expect(404, RED, "PUT", meta + "name", "x");
        live.expect(403, "chum", "PUT", meta + "name", "x");
        live.expect(404, BLUE, "GET", "/Marti/api/resources/none", null);

        String transfer = "/Marti/api/xmpp/transfer/X-1/";
        live.expect(200, BLUE, "PUT", transfer + "photo.jpg", "bytes");
        live.get(RED, transfer + "photo.jpg", "bytes");
        live.expect(403, RED, "PUT", transfer + "photo.jpg", "other");
        live.expect(400, BLUE, "PUT", transfer + ".hidden", "x");
        live.expect(400, BLUE, "GET", transfer + ".hidden", null);
        live.expect(404, BLUE, "GET", transfer + "none", null);
        for (int i = 0; i < 2; i++) {
            live.expect(200, BLUE, "PUT", "/Marti/api/properties/PROP-1", json("key", "color", "value", i == 0 ? "red" : List.of("green", "blue")));
        }
        live.get(BLUE, "/Marti/api/properties/PROP-1/all", "[\"red\",\"green\",\"blue\"]");
    }

    @Test
    void sharedPicturesFormAFolderTree() throws Exception {
        String mission = "/Marti/api/missions/";
        for (String[] m : new String[][] {{"CopNorth", "Alpha"}, {"Alpha", ""}, {"CopSouth", "Alpha/East/Deep"}, {"East", "Alpha"}}) {
            live.expect(201, BLUE, "PUT", mission + m[0] + "?group=Blue&tool=cop&path=" + enc(m[1]), null);
        }
        live.expect(200, BLUE, "GET", "/Marti/api/cops", null, "CopNorth", "CopSouth");
        live.get(BLUE, "/Marti/api/cops?path=Alpha%2FEast&size=1", "CopSouth", "!CopNorth");
        assertEquals(1, Json.objects(Json.parseObject(live.get(BLUE, "/Marti/api/cops?size=x&offset=x")), "data").size());
        live.get(RED, "/Marti/api/cops", "!CopNorth");
        live.get(BLUE, "/Marti/api/cops/hierarchy", "CopHierarchyNode",
                "[{\"name\":\"Alpha\",\"children\":[{\"name\":\"East\",\"children\":[{\"name\":\"Deep\",\"children\":[]}]}]}]");
    }

    @Test
    void missionFeedsAndLayersAreAddedMovedAndRemoved() throws Exception {
        String mission = "/Marti/api/missions/Layered";
        live.expect(201, BLUE, "PUT", mission + "?group=Blue", null);
        live.expect(200, ADMIN, "POST", "/Marti/api/datafeeds", json("name", "Closed", "uuid", "ML-RED", "type", "API", "filterGroups", List.of("Red")));
        live.expect(200, ADMIN, "POST", "/Marti/api/datafeeds", json("name", "Open", "uuid", "ML-OPEN", "type", "API"));
        live.expect(404, BLUE, "POST", mission + "/feed?dataFeedUid=none", null);
        live.expect(403, BLUE, "POST", mission + "/feed?dataFeedUid=ML-RED", null);
        String shape = "&filterPolygon=0,0&filterPolygon=1,0&filterPolygon=1,1&filterCallsign=Bravo";
        live.expect(200, BLUE, "POST", mission + "/feed?uid=MF-1&dataFeedUid=ML-OPEN&filterCotTypes=" + enc("[\"a-f\",\"a-h\"]") + shape, null,
                "0 0,1 0,1 1,0 0", "Bravo", "a-h", "\"name\":\"Open\"");
        live.expect(200, BLUE, "POST", mission + "/feed?uid=MF-2&dataFeedUid=ML-OPEN&filterCotTypes=a-f,a-n", null, "a-n", "!filterPolygon");
        for (String area : List.of("1,2;x,y;3,4", "1,2;3,4", "1,2;3;4,5")) {
            live.expect(400, BLUE, "POST", mission + "/feed?dataFeedUid=ML-OPEN&filterPolygon=" + area, null, "at least three points");
        }
        live.expect(200, BLUE, "DELETE", mission + "/feed/MF-1", null);
        live.expect(404, BLUE, "DELETE", mission + "/feed/MF-1", null);

        String maps = mission + "/maplayers";
        for (String bad : List.of("x", "{}", json("name", "a", "type", "t", "url", "ftp://b"))) {
            live.expect(400, BLUE, "POST", maps, bad);
        }
        String made = live.expect(200, BLUE, "POST", maps, json("name", "Roads", "type", "XYZ", "url", "https://192.0.2.1/{z}"), "createTime");
        String uid = Json.str(Json.obj(Json.parseObject(made), "data"), "uid", "");
        live.expect(200, BLUE, "PUT", maps, json("name", "Trails", "type", "XYZ", "uid", uid), "Trails");
        live.expect(404, BLUE, "PUT", maps, json("name", "None", "type", "XYZ"));
        live.get(BLUE, mission, "Trails", "MF-2");
        live.expect(403, RED, "GET", mission, null);
        live.expect(200, BLUE, "DELETE", maps + "/" + uid, null);
        live.expect(404, BLUE, "DELETE", maps + "/" + uid, null);

        String layers = mission + "/layers";
        live.expect(400, BLUE, "PUT", layers + "?name=A&type=smoke", null);
        live.expect(200, BLUE, "PUT", layers + "?name=A&type=group&uid=A", null, "\"uid\":\"A\"");
        live.expect(400, BLUE, "PUT", layers + "?name=A&type=group&uid=A", null, "already exists");
        live.expect(400, BLUE, "PUT", layers + "?name=B&type=group&uid=B&parentUid=none", null);
        live.expect(200, BLUE, "PUT", layers + "?name=B&type=group&uid=B&parentUid=A", null, "\"parentUid\":\"A\"");
        live.expect(200, BLUE, "PUT", layers + "?name=C&type=item&uid=C&afterUid=A", null);
        live.expect(200, BLUE, "PUT", layers + "?name=D&type=item&uid=D", null);
        assertEquals("DAC", layerOrder(live.get(BLUE, layers, "mission_layers")));
        live.expect(200, BLUE, "PUT", layers + "/D/position?afterUid=C", null);
        assertEquals("ACD", layerOrder(live.get(BLUE, layers)));
        live.expect(400, BLUE, "PUT", layers + "/none/position", null);
        live.expect(200, BLUE, "PUT", layers + "/D/name?name=Renamed", null);
        live.expect(400, BLUE, "PUT", layers + "/D/name?name=", null);
        live.get(BLUE, layers + "/D", "Renamed");
        live.expect(404, BLUE, "GET", layers + "/none", null);
        live.expect(200, BLUE, "PUT", layers + "/parent?parentUid=B&layerUid=C&layerUid=D", null);
        live.expect(400, BLUE, "PUT", layers + "/parent?parentUid=B&layerUid=A", null, "under itself");
        live.expect(400, BLUE, "PUT", layers + "/parent?parentUid=none&layerUid=A", null);
        live.expect(400, BLUE, "PUT", layers + "/parent?layerUid=none", null);
        live.expect(404, BLUE, "PUT", layers + "/a/b/c", null);
        live.expect(200, BLUE, "DELETE", layers + "?uid=B", null);
        assertEquals("A", layerOrder(live.get(BLUE, layers, "!Renamed")));
    }

    // The uids of the top layers, in order.
    private static String layerOrder(String answer) {
        return String.join("", Json.objects(Json.parseObject(answer), "data").stream().map(l -> Json.str(l, "uid", "")).toList());
    }

    @Test
    void deviceProfilesAreBuiltAndSent() throws Exception {
        String profiles = "/Marti/api/device/profile";
        live.expect(200, ADMIN, "POST", profiles + "/Base?type=connection&group=Blue", null, "\"applyOnConnect\":true");
        live.expect(409, ADMIN, "POST", profiles + "/base", null);
        live.expect(400, ADMIN, "POST", profiles + "/Other?type=smoke", null);
        live.expect(400, ADMIN, "POST", profiles + "/" + "x".repeat(129), null);
        live.expect(200, ADMIN, "POST", profiles + "/Tools?type=tool&tool=wx", null);
        live.get(ADMIN, profiles, "Base", "Tools");
        live.expect(400, ADMIN, "PUT", profiles + "/Base", "x");
        live.expect(409, ADMIN, "PUT", profiles + "/Base", json("name", "Tools"));
        live.expect(400, ADMIN, "PUT", profiles + "/Base", json("name", "x".repeat(129)));
        live.expect(200, ADMIN, "PUT", profiles + "/Base", json("name", "Field", "active", true, "type", "connection", "tool", "", "groups", List.of("Red")), "\"groupNames\":[\"Red\"]");
        live.expect(200, ADMIN, "PUT", profiles + "/Field", json("groupNames", List.of("Blue")), "Blue");
        live.expect(404, ADMIN, "GET", profiles + "/Base", null);

        live.expect(404, ADMIN, "GET", profiles + "/Field/missionpackage", null);
        live.expect(400, ADMIN, "PUT", profiles + "/Field/file", "x");
        String file = live.expect(200, ADMIN, "PUT", profiles + "/Field/file?filename=map.xml", "first");
        String id = String.valueOf(Json.num(Json.obj(Json.parseObject(file), "data"), "id", 0));
        live.expect(200, ADMIN, "PUT", profiles + "/Field/file?filename=map.xml", "second", "\"id\":" + id);
        live.get(ADMIN, profiles + "/Field/file/" + id, "second");
        live.get(ADMIN, profiles + "/Field/files", "map.xml");
        live.expect(404, ADMIN, "GET", profiles + "/Tools/file/" + id, null);
        Path folder = Files.createDirectories(live.dir.resolve("profiles").resolve("maps").resolve("deep"));
        Files.writeString(folder.resolve("tiles.txt"), "tiles");
        live.get(ADMIN, profiles + "/directories", "maps/deep");
        live.expect(400, ADMIN, "PUT", profiles + "/Field/directories/none", null);
        live.expect(200, ADMIN, "PUT", profiles + "/Field/directories/maps", null, "maps");
        assertEquals("tiles", live.unzip(ADMIN, profiles + "/Field/missionpackage").get("maps/deep/tiles.txt"));

        live.expect(200, ADMIN, "PUT", profiles + "/Tools/file?filename=wx.txt", "weather");
        live.expect(200, ADMIN, "PUT", profiles + "/Tools/directories/maps", null);
        assertEquals("weather", live.unzip(BLUE, profiles + "/tool/wx").get("wx.txt"));
        assertNull(live.unzip(BLUE, profiles + "/tool/wx/file?relativePath=maps/deep/tiles.txt,/&syncSecago=600").get("wx.txt"));
        live.expect(204, BLUE, "GET", profiles + "/tool/none?syncSecago=x", null);

        live.expect(400, ADMIN, "POST", profiles + "/Field/send", "x");
        live.expect(400, ADMIN, "POST", profiles + "/Field/send", "[1]");
        try (ServerTest.TakClient device = live.device(BLUE, "PROFILE-UID", "PROFILED")) {
            for (String to : List.of("PROFILE-UID", "PROFILED")) {
                live.expect(200, ADMIN, "POST", profiles + "/Field/send", "[\"" + to + "\",\"none\"]");
                CotEvent offer = device.next("b-f-t-r", WAIT_MILLIS);
                assertNotNull(offer, to + " got no offer");
                String url = offer.detail.child("fileshare").attr("senderUrl");
                assertTrue(url.startsWith("https://127.0.0.1:" + live.config.httpsPort + "/"), url);
                assertEquals("second", live.unzip(BLUE, url.replaceFirst("^https?://[^/]+", "")).get("map.xml"));
            }
        }
        live.expect(200, ADMIN, "DELETE", profiles + "/Field/directories", null);
        live.get(ADMIN, profiles + "/Field/directories", "!maps");
        live.expect(200, ADMIN, "DELETE", profiles + "/Field/file/" + id, null);
        live.expect(404, ADMIN, "GET", profiles + "/Field/file/" + id, null);
        live.expect(200, ADMIN, "DELETE", profiles + "/Field", null);
        live.expect(404, ADMIN, "DELETE", profiles + "/Field", null);
    }

    @Test
    void aDamagedLogArchiveIsKeptAsItCame() throws Exception {
        byte[] whole = zipOf(3, 5000);
        assertEquals(200, live.send(BLUE, "POST", "/Marti/ErrorLog?uid=CUT", java.util.Arrays.copyOf(whole, whole.length / 2)).statusCode());
        live.get(ADMIN, "/Marti/ErrorLog?uid=CUT", "\"log-", "!log0.txt");
        live.expect(200, ADMIN, "DELETE", "/Marti/ErrorLog?id=ALL&uid=CUT", null, "\"deleted\":1");
    }

    @Test
    void injectorsAreFoundByUidAndText() throws Exception {
        String inject = "/Marti/api/injectors/cot/uid";
        for (String bad : List.of(json("toInject", "<a/>"), json("uid", "TWO", "toInject", "<a>" + "x".repeat(9000) + "</a>"))) {
            live.expect(400, ADMIN, "POST", inject, bad, "expected uid and toInject");
        }
        live.expect(200, ADMIN, "POST", inject, json("uid", "TWO", "toInject", "<contact note='kept'/>"));
        live.expect(200, ADMIN, "POST", inject, json("uid", "TWO", "toInject", "<second/>"));
        live.expect(200, ADMIN, "POST", inject, json("uid", "OTHER", "toInject", "<third/>"));
        live.get(BLUE, inject + "/TWO", "second", "!third");
        try (ServerTest.TakClient sender = live.device(BLUE, "INJ-C", "INJC")) {
            sender.send(event("TWO", "a-n-G", 1, 1));
            live.until(BLUE, "/api/cot/history?uid=TWO&xml=true", "second");
        }
        live.get(BLUE, "/api/cot/history?uid=TWO&xml=true", "TWO-call", "!note");
        live.expect(404, ADMIN, "DELETE", inject + "?uid=TWO&toInject=none", null, "no injector matched");
        live.expect(200, ADMIN, "DELETE", inject + "?uid=TWO&toInject=" + enc("<second/>"), null);
        live.get(BLUE, inject, "!second", "kept", "third");
        live.expect(200, ADMIN, "DELETE", inject + "?uid=TWO", null);
        live.expect(200, ADMIN, "DELETE", inject + "/OTHER", null);
    }

    @Test
    void namesAndTransfersKeepToTheirRules() throws Exception {
        String hash = Json.str(Json.parseObject(live.expect(200, BLUE, "POST", "/Marti/sync/upload?name=quotes.txt", "quoted text")), "Hash", "");
        String name = "/Marti/api/sync/metadata/" + hash + "/name";
        for (String[] each : new String[][] {{"\"", "_"}, {"\"half", "_half"}, {"half\"", "half_"}, {"\"whole\"", "whole"}, {"\"\"", "whole"}}) {
            live.expect(200, BLUE, "PUT", name, each[0]);
            assertEquals(each[1], live.server.files.get(hash).get("name"), each[0]);
        }
        String transfer = "/Marti/api/xmpp/transfer/";
        for (String bad : List.of("bad%24uid/a.txt", "X-9/bad%24name", "X-9/.hidden")) {
            live.expect(400, BLUE, "PUT", transfer + bad, "x", "cannot start with a dot");
        }
        live.expect(200, NOBODY, "PUT", transfer + "X-9/open.txt", "first");
        live.expect(200, RED, "PUT", transfer + "X-9/open.txt", "second");
        live.expect(200, RED, "PUT", transfer + "X-9/open.txt", "third");
        live.expect(403, BLUE, "PUT", transfer + "X-9/open.txt", "fourth", "another user");
        live.expect(200, ADMIN, "PUT", transfer + "X-9/open.txt", "fifth");
        live.get(BLUE, transfer + "X-9/open.txt", "fifth");
        String layers = "/Marti/api/maplayers";
        live.expect(200, ADMIN, "POST", layers, json("name", "Plain", "uid", "P1", "url", "https://192.0.2.1/{z}"));
        live.expect(200, ADMIN, "POST", layers, json("name", "Shown", "uid", "P2", "defaultLayer", true, "url", "https://192.0.2.1/{z}"));
        live.expect(200, ADMIN, "PUT", layers, json("name", "Shown", "uid", "P2", "defaultLayer", true, "url", "https://192.0.2.1/{z}"));
        live.get(BLUE, layers + "/P2", "\"defaultLayer\":true");
        for (String uid : List.of("P1", "P2")) {
            live.expect(200, ADMIN, "DELETE", layers + "/" + uid, null);
        }
    }

    @Test
    void aDownloadLinkEndsInTime() throws Exception {
        org.jtak.api.Api api = live.server.api();
        String made = live.expect(200, LiveServer.ADMIN, "POST", "/api/package/link", LiveServer.json("type", "tcp", "minutes", 5, "plain", true));
        String late = ServerTest.between(made, "/dl/", "\"");
        org.jtak.api.ApiTestAccess.clock(api, java.time.InstantSource.offset(java.time.InstantSource.system(), java.time.Duration.ofMinutes(6)));
        try {
            live.expect(404, LiveServer.NOBODY, "GET", "/dl/" + late, null, "has expired or was already used");
        } finally {
            org.jtak.api.ApiTestAccess.clock(api, java.time.InstantSource.system());
        }
    }

    @Test
    void theStorageListTellsWhatIsNotInUse() throws Exception {
        Files.writeString(live.dir.resolve("db/left-over.jsonl"), "{}\n");
        Files.writeString(live.dir.resolve("db/note.txt"), "not a store");
        Files.writeString(live.dir.resolve("loose.txt"), "not a folder");
        live.get(LiveServer.ADMIN, "/api/storage", "{\"name\":\"left-over\",\"bytes\":3,\"records\":-1}", "!note", "!loose.txt");
        live.expect(200, LiveServer.ADMIN, "POST", "/api/storage/compact", "{}", "\"compacted\":");
        assertEquals("{}\n", Files.readString(live.dir.resolve("db/left-over.jsonl")));
    }

    @Test
    void aGroupCountsEveryoneWhoReadsOrWritesInIt() throws Exception {
        live.expect(200, LiveServer.ADMIN, "POST", "/api/users", LiveServer.json("name", "reader", "password", LiveServer.PASSWORD, "inGroups", List.of(), "outGroups", List.of("Readers")));
        live.expect(200, LiveServer.ADMIN, "POST", "/api/users", LiveServer.json("name", "writer", "password", LiveServer.PASSWORD, "inGroups", List.of("Readers"), "outGroups", List.of()));
        live.get(LiveServer.ADMIN, "/api/groups", "\"name\":\"Readers\"", "\"members\":2");
    }
}
