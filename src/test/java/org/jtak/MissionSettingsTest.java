package org.jtak;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.RED;
import static org.jtak.LiveServer.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;

import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class MissionSettingsTest {
    private static final int WAIT_MILLIS = 5000;
    private static final int QUIET_MILLIS = 500;
    private static final String MISSIONS = "/Marti/api/missions/";
    private static final String SOCKET = "Connection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n";
    private static LiveServer live;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> { });
        live.addUser("casey", false, "Blue");
    }

    @AfterAll
    static void stop() {
        live.close();
    }

    private static String mission(String name) throws Exception {
        live.expect(201, BLUE, "PUT", MISSIONS + name + "?group=Blue", null);
        return MISSIONS + name;
    }

    @Test
    void propertiesAreKeptListedAndRemoved() throws Exception {
        String properties = mission("Properties") + "/properties";
        for (String bad : List.of("x", "{}", json("key", "k".repeat(256), "value", "v"), json("key", "k", "value", "v".repeat((64 << 10) + 1)))) {
            live.expect(400, BLUE, "PUT", properties, bad, "expected a key");
        }
        live.expect(200, BLUE, "PUT", properties, json("key", "color.main", "value", "red"), "color.main", "red");
        live.expect(200, BLUE, "PUT", properties, json("key", "color.edge", "value", "blue"));
        live.expect(200, BLUE, "PUT", properties, json("key", "size", "value", "9"));
        live.get(BLUE, properties + "/size", "\"9\"");
        live.expect(404, BLUE, "GET", properties + "/none", null, "no property");
        live.get(BLUE, properties + "?prefix=color", "color.main", "color.edge", "!size");
        live.expect(200, BLUE, "DELETE", properties + "/color.main", null);
        live.get(BLUE, properties, "!color.main", "color.edge");
        live.expect(200, BLUE, "DELETE", properties, null);
        live.get(BLUE, properties, "!color.edge", "!size");
        live.expect(404, BLUE, "PATCH", properties, "{}");
    }

    @Test
    void aMissionHoldsUpToAThousandProperties() throws Exception {
        String properties = mission("Crowded") + "/properties";
        java.util.Map<String, Object> full = new java.util.LinkedHashMap<>();
        for (int i = 0; i < 1000; i++) {
            full.put("k" + i, "v");
        }
        live.server.missions.update("Crowded", m -> m.put("properties", full));
        live.expect(400, BLUE, "PUT", properties, json("key", "one more", "value", "v"), "up to 1000 properties");
        live.expect(200, BLUE, "PUT", properties, json("key", "k1", "value", "changed"), "changed");
    }

    @Test
    void outsideDataAndSettingsAreChecked() throws Exception {
        String mission = mission("Outside");
        live.expect(400, BLUE, "PUT", mission + "/password", null, "password is required");
        live.expect(400, BLUE, "PUT", mission + "/expiration?expiration=soon", null, "seconds since 1970");
        live.expect(200, BLUE, "PUT", mission + "/expiration?expiration=4102444800", null);
        live.get(BLUE, mission, "4102444800");
        String data = mission + "/externaldata";
        live.expect(400, BLUE, "POST", data, "x", "expected JSON");
        live.expect(201, BLUE, "POST", data, json("id", "X1", "name", "first", "tool", "t", "urlData", "https://192.0.2.1/d"), "first");
        live.expect(201, BLUE, "POST", data, json("id", "X1", "name", "second"), "second", "!first");
        live.get(BLUE, mission, "second", "!first");
        live.expect(404, BLUE, "POST", data + "/none/change?notes=n", null, "external data not found");
        live.expect(404, BLUE, "DELETE", data + "/none", null, "external data not found");
        live.expect(404, BLUE, "DELETE", data, null, "external data not found");
        try (ServerTest.TakClient device = live.device(BLUE, "SETTINGS-B", "SETB")) {
            live.expect(201, BLUE, "PUT", mission + "/subscription?uid=SETTINGS-B", null);
            live.expect(200, BLUE, "POST", data + "/X1/change?notes=moved&creatorUid=SETTINGS-B", null);
            CotEvent told = device.next("t-x-m-c-e", WAIT_MILLIS);
            assertNotNull(told, "the subscriber was not told about the change");
            assertTrue(told.toXmlString().contains("moved") && told.toXmlString().contains("X1"), told.toXmlString());
        }
        live.expect(200, BLUE, "DELETE", data + "/X1", null);
        live.get(BLUE, mission, "!second");
        live.expect(200, BLUE, "PUT", MISSIONS + "Outside/keywords", "[\"a\",\"b\"]");
        live.expect(400, BLUE, "PUT", MISSIONS + "Outside/keywords", "x");
    }

    @Test
    void aMissionWithASlashInItsNameIsOpenedByName() throws Exception {
        String mission = MISSIONS + "North%2FSouth";
        live.expect(201, BLUE, "PUT", mission + "?creatorUid=C&group=Blue", null);
        live.get(BLUE, mission, "North/South");
        live.expect(200, BLUE, "PUT", mission + "/keywords", "[\"both\"]");
        live.get(BLUE, mission + "/keywords", "both");
        live.expect(200, BLUE, "DELETE", mission, null);
    }

    @Test
    void copiesTakeNewSettings() throws Exception {
        String mission = mission("Original");
        live.expect(400, BLUE, "PUT", mission + "/copy?creatorUid=C", null, "copyName is required");
        live.expect(409, BLUE, "PUT", mission + "/copy?creatorUid=C&copyName=Original", null, "already exists");
        String copy = live.expect(200, BLUE, "PUT", mission + "/copy?creatorUid=C&copyName=Second&copyPath=folder&defaultRole=MISSION_READONLY_SUBSCRIBER&password=secret", null, "\"token\"");
        assertTrue(copy.contains("folder") && copy.contains("MISSION_READONLY_SUBSCRIBER") && copy.contains("\"passwordProtected\":true"), copy);
        live.expect(200, BLUE, "PUT", MISSIONS + "Second/parent/Original?password=secret", null);
        for (int reading = 0; reading < 2; reading++) {
            live.get(BLUE, MISSIONS + "Second/parent?password=secret", "\"Original\"");
            live.get(BLUE, MISSIONS + "Second/parent/Nothing?password=secret", "\"Original\"");
        }
        live.get(BLUE, mission + "/children", "Second");
        live.expect(403, RED, "PUT", mission + "/copy?copyName=Stolen", null);
    }

    @Test
    void missionsAreSentOnlyWithinTheSendersGroups() throws Exception {
        String mission = mission("Shared");
        live.expect(400, BLUE, "POST", mission + "/send", null, "empty contacts");
        try (ServerTest.TakClient friend = live.device("casey", "SEND-CASEY", "CASEY"); ServerTest.TakClient stranger = live.device(RED, "SEND-REMY", "REMY")) {
            live.expect(200, BLUE, "POST", mission + "/send?contacts=SEND-CASEY,SEND-REMY,nobody", null);
            CotEvent offer = friend.next("b-f-t-r", WAIT_MILLIS);
            assertNotNull(offer, "the contact in the sender's group was not offered the mission");
            assertEquals("Shared.zip", offer.detail.child("fileshare").attr("filename"));
            assertOffersTheSecurePort(offer);
            assertNull(stranger.next("b-f-t-r", QUIET_MILLIS), "a contact in another group was offered the mission");
            live.expect(200, ADMIN, "POST", mission + "/send?contacts=SEND-REMY", null);
            assertNotNull(stranger.next("b-f-t-r", WAIT_MILLIS), "an administrator could not reach every contact");
        }
    }

    @Test
    void aSentMissionHoldsWhatItsMembersAddedAndCouldSee() throws Exception {
        String mission = mission("Remembered");
        // After a restart the server knows earlier events only from its history.
        for (String group : List.of("Blue", "Red")) {
            live.server.history.record(new Message(CotEvent.create(group + "-MARK", "a-h-G", 60), null, Set.of(group)));
        }
        live.expect(200, BLUE, "PUT", mission + "/contents", json("uids", List.of("Blue-MARK", "Red-MARK")));
        try (ServerTest.TakClient friend = live.device("casey", "KEPT-CASEY", "CASEY")) {
            live.expect(200, ADMIN, "POST", mission + "/send?contacts=KEPT-CASEY", null);
            String url = friend.next("b-f-t-r", WAIT_MILLIS).detail.child("fileshare").attr("senderUrl");
            Set<String> files = live.unzip(BLUE, url.replaceFirst("^https?://[^/]+", "")).keySet();
            assertTrue(files.contains("cot/Blue-MARK.cot"), files.toString());
            assertFalse(files.contains("cot/Red-MARK.cot"), "an administrator's package gave away another group's item");
        }
    }

    // The page that sends a file may be open over plain HTTP, where a device has no certificate to sign in with.
    private static void assertOffersTheSecurePort(CotEvent offer) {
        String url = offer.detail.child("fileshare").attr("senderUrl");
        assertTrue(url.startsWith("https://127.0.0.1:" + live.config.httpsPort + "/"), url);
    }

    @Test
    void otherWebsitesCannotUseASignedInBrowser() throws Exception {
        String users = "/api/users";
        String token = Json.str(Json.parseObject(live.expect(200, ADMIN, "POST", "/api/tokens", json("name", "site-test"))), "token", "");
        String password = ServerTest.basic(ADMIN, LiveServer.PASSWORD);
        String own = "http://127.0.0.1:" + live.config.httpPort;
        for (String[] from : new String[][] {{"", "", "200"}, {own, "", "200"}, {"https://evil.example", "same-origin", "200"}, {"https://evil.example", "", "403"},
                {"null", "", "403"}, {own, "cross-site", "403"}, {"", "same-site", "403"}}) {
            assertEquals(Integer.parseInt(from[2]), change(users, password, from[0], from[1]), "a password from " + List.of(from));
            assertEquals(200, change(users, "Bearer " + token, from[0], from[1]), "a token from " + List.of(from));
        }
        for (String[] from : new String[][] {{own, "", "101"}, {"", "", "101"}, {"null", "", "403"}, {own, "cross-site", "403"}, {"https://evil.example", "", "403"}}) {
            assertEquals(Integer.parseInt(from[2]), request("GET", "/api/stream", password, from[0], from[1], SOCKET), "a socket with a password from " + List.of(from));
        }
        assertEquals(101, request("GET", "/api/stream", "Bearer " + token, "null", "", SOCKET), "an app with a token could not open a socket");
    }

    private static int change(String path, String authorization, String origin, String site) throws Exception {
        String body = json("name", "site-user", "password", "site-user-password", "in", List.of("Blue"), "out", List.of("Blue"));
        return request("POST", path, authorization, origin, site, "Connection: close\r\nContent-Type: application/json\r\nContent-Length: " + body.length() + "\r\n\r\n" + body);
    }

    // Uses a raw connection, because Java's client may not set the headers a browser does.
    private static int request(String method, String path, String authorization, String origin, String site, String rest) throws Exception {
        StringBuilder request = new StringBuilder(method + " " + path + " HTTP/1.1\r\nHost: 127.0.0.1:" + live.config.httpPort + "\r\nAuthorization: " + authorization + "\r\n");
        if (!origin.isEmpty()) {
            request.append("Origin: ").append(origin).append("\r\n");
        }
        if (!site.isEmpty()) {
            request.append("Sec-Fetch-Site: ").append(site).append("\r\n");
        }
        try (java.net.Socket s = new java.net.Socket("127.0.0.1", live.config.httpPort);
                java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(), java.nio.charset.StandardCharsets.US_ASCII))) {
            s.setSoTimeout(WAIT_MILLIS);
            s.getOutputStream().write((request + rest).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            String status = in.readLine();
            return Integer.parseInt(status.split(" ")[1]);
        }
    }

    private static int head(String path) throws Exception {
        return live.send(BLUE, "HEAD", path, null).statusCode();
    }

    @Test
    void mapLayersNeedANameAndAType() throws Exception {
        String layers = mission("Mapped") + "/maplayers";
        for (Object[] wrong : new Object[][] {{"type", "WMS"}, {"name", "n".repeat(2000), "type", "WMS"}, {"name", "Aerial"}, {"name", null, "type", "WMS"}}) {
            live.expect(400, BLUE, "POST", layers, json(wrong), "needs a name and a type");
        }
        live.expect(200, BLUE, "POST", layers, json("uid", "L-1", "name", "Aerial", "type", "WMS"), "L-1");
        live.expect(200, BLUE, "POST", layers, json("name", "Second", "type", "WMS"), "Second");
        live.expect(200, BLUE, "PUT", layers, json("uid", "L-1", "name", "Aerial 2", "type", "WMS"), "Aerial 2");
        live.expect(404, BLUE, "PUT", layers, json("name", "No id", "type", "WMS"));
        live.get(BLUE, layers, "Aerial 2", "Second", "!No id");
        assertEquals(200, head(layers));
    }

    @Test
    void foldersOfAMissionAreMovedAndNamed() throws Exception {
        String layers = mission("Sorted") + "/layers";
        for (String name : List.of("A", "B", "C")) {
            live.expect(200, BLUE, "PUT", layers + "?type=GROUP&name=" + name + "&uid=" + name, null);
        }
        live.expect(200, BLUE, "PUT", layers + "/A/position?afterUid=B", null);
        live.expect(200, BLUE, "PUT", layers + "/C/position?afterUid=", null);
        String order = live.get(BLUE, layers);
        assertTrue(order.indexOf("\"uid\":\"C\"") < order.indexOf("\"uid\":\"B\"") && order.indexOf("\"uid\":\"B\"") < order.indexOf("\"uid\":\"A\""), order);
        assertEquals(200, head(layers));
        assertEquals(200, head(layers + "/A"));
        for (String[] unknown : new String[][] {{"PUT", "/A"}, {"PUT", "/A/color"}, {"PUT", "/A/name/more"}, {"DELETE", "/A"}, {"POST", ""}, {"POST", "/A/position"}, {"POST", "/parent"}, {"POST", "/A/name"}}) {
            live.expect(404, BLUE, unknown[0], layers + unknown[1], null, "not found");
        }
        live.expect(200, BLUE, "DELETE", layers + "?uid=B", null);
        live.get(BLUE, layers, "!\"uid\":\"B\"");
    }

    @Test
    void keywordsPasswordsAndParentsAreChanged() throws Exception {
        String mission = mission("Changed");
        live.expect(200, BLUE, "PUT", mission + "/keywords", "[null, \" \", \"kept\"]", "\"keywords\":[\"kept\"]");
        assertEquals(200, head(mission + "/keywords"));
        live.expect(200, BLUE, "PUT", mission + "/password?password=secret-word", null);
        live.get(BLUE, mission + "?password=secret-word", "\"passwordProtected\":true");
        live.expect(200, BLUE, "DELETE", mission + "/password", null);
        live.get(BLUE, mission, "\"passwordProtected\":false");

        live.expect(404, BLUE, "GET", mission + "/parent", null, "no parent mission");
        live.expect(201, ADMIN, "PUT", MISSIONS + "Hidden?group=Red", null);
        live.expect(404, BLUE, "PUT", mission + "/parent/Hidden", null, "parent mission not found");
        live.expect(200, ADMIN, "PUT", mission + "/parent/Hidden", null);
        live.expect(404, BLUE, "GET", mission + "/parent", null, "no parent mission");
        live.get(ADMIN, mission + "/parent", "Hidden");
        live.expect(200, BLUE, "DELETE", mission + "/parent/Hidden", null);
        live.expect(200, ADMIN, "PUT", mission + "/parent/Hidden", null);
        live.expect(200, BLUE, "DELETE", mission + "/parent", null);
        live.expect(404, ADMIN, "GET", mission + "/parent", null, "no parent mission");
    }

    @Test
    void outsideDataIsReplacedAndItsChangesMayBeSilent() throws Exception {
        String data = mission("Replaced") + "/externaldata";
        live.expect(201, BLUE, "PUT", data, json("id", "X9", "name", "first"), "first");
        live.expect(200, BLUE, "POST", data + "/X9/change", null);
        live.expect(200, BLUE, "DELETE", data + "/X9", null);
    }

    @Test
    void linksToOutsideDataAreHandledAsOnTheOfficialServer() throws Exception {
        String mission = mission("Linking");
        String links = mission + "/externaldata";
        try (ServerTest.TakClient device = live.device(BLUE, "LINK-B", "LINKB")) {
            live.expect(201, BLUE, "PUT", mission + "/subscription?uid=LINK-B", null);
            String plan = json("uid", "L1", "name", "plan", "tool", "planner", "urlData", "https://192.0.2.1/d", "urlView", "https://192.0.2.1/v", "notes", "first");
            live.expect(201, BLUE, "POST", links + "?creatorUid=C", plan, "\"uid\":\"L1\"", "!\"keywords\"");
            assertTold(device, "<type>ADD_CONTENT</type>", "<uid>L1</uid>", "<urlView>https://192.0.2.1/v</urlView>", "<notes>first</notes>");
            live.expect(200, BLUE, "POST", links + "/L1/change?creatorUid=C&notes=moved", "once");
            assertTold(device, "<type>ADD_CONTENT</type>", "<notes>moved</notes>", "<urlData>https://192.0.2.1/d?token=once</urlData>");
            live.get(BLUE, mission, "\"notes\":\"moved\"", "!once");
            live.expect(200, BLUE, "DELETE", links + "/L1?creatorUid=C&notes=done", null);
            assertTold(device, "<type>REMOVE_CONTENT</type>", "<uid>L1</uid>");
        }
        live.get(BLUE, mission, "!L1");
        List<String> kinds = Json.objects(Json.parseObject(live.get(BLUE, mission + "/changes")), "data").stream()
                .map(change -> change.get("type") + " " + Json.obj(change, "externalData").getOrDefault("notes", "")).toList();
        assertEquals(List.of("REMOVE_CONTENT moved", "ADD_CONTENT moved", "ADD_CONTENT first", "CREATE_MISSION "), kinds);
    }

    private static void assertTold(ServerTest.TakClient device, String... parts) throws Exception {
        CotEvent told = device.next("t-x-m-c-e", WAIT_MILLIS);
        assertNotNull(told, "the subscriber was not told about " + String.join(" ", parts));
        for (String part : parts) {
            assertTrue(told.toXmlString().contains(part), part + " is missing in " + told.toXmlString());
        }
    }

    @Test
    void linksSavedByOlderVersionsStillWork() throws Exception {
        String mission = mission("OldLinks");
        live.server.missions.update("OldLinks", m -> org.jtak.core.Missions.list(m, "externalData").add(Json.map("id", "OLD-1", "name", "kept")));
        live.get(BLUE, mission, "\"uid\":\"OLD-1\"", "kept");
        live.expect(200, BLUE, "POST", mission + "/externaldata/OLD-1/change?notes=seen", null);
        live.get(BLUE, mission, "\"uid\":\"OLD-1\"", "kept", "seen");
        live.expect(200, BLUE, "DELETE", mission + "/externaldata/OLD-1", null);
        live.get(BLUE, mission, "!OLD-1");
    }

    @Test
    void aCopyWithoutADeviceHasNoOwner() throws Exception {
        String mission = mission("Copied");
        live.expect(200, BLUE, "POST", "/Marti/api/cot", LiveServer.event("COPY-1", "a-n-G", 1, 1));
        live.expect(200, BLUE, "PUT", mission + "/contents?creatorUid=C", json("uids", List.of("COPY-1", "COPY-NEVER-SEEN")));
        String copy = live.expect(200, BLUE, "PUT", mission + "/copy?copyName=Ownerless&defaultRole=captain", null, "COPY-1", "!\"token\"", "!captain");
        assertTrue(copy.contains("Ownerless"), copy);
        assertEquals(List.of(), org.jtak.core.Missions.list(live.server.missions.get("Ownerless"), "subs"));
        live.expect(201, "", "PUT", MISSIONS + "Open", null);
        live.expect(200, "", "PUT", MISSIONS + "Open/copy?copyName=OpenCopy", null, "OpenCopy");
        assertEquals("", live.server.missions.get("OpenCopy").get("creatorUser"));
    }
}
