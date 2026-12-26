package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.NOBODY;
import static org.jtak.LiveServer.RED;

import java.util.Base64;
import java.util.List;
import java.util.Map;

import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The dashboard's calls for map objects, history, users, certificates and files. */
class DataApiTest {
    private static final long WAIT_MILLIS = 10_000;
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

    private static String withDetail(String uid, String detail) {
        return LiveServer.event(uid, "a-h-G", 1, 2).replace("</detail>", detail + "</detail>");
    }

    @Test
    void postedEventsAreShownWithEverythingTheyCarry() throws Exception {
        String full = withDetail("FULL", "<track course='90' speed='12.5'/><remarks> seen </remarks><__group name='Cyan' role='Medic'/>"
                + "<link relation='p-p' uid='FULL'/><link relation='p-p' uid='PARENT'/>");
        String odd = withDetail("ODD", "<track course='999' speed='fast'/><image>not base64!</image>");
        String flat = "<event version='2.0' uid='FLAT' type='a-n-G' how='m-g' time='2026-01-01T00:00:00Z' start='2026-01-01T00:00:00Z' stale='2099-01-01T00:00:00Z'/>";
        live.expect(200, BLUE, "POST", "/api/cot", "junk" + full + "<event uid='BROKEN'></event>" + odd + flat + "<event uid='CUT'", "FULL", "ODD", "!BROKEN", "!CUT");
        live.expect(400, BLUE, "POST", "/api/cot", "<event uid='CUT'", "no valid CoT events");
        live.expect(403, BLUE, "POST", "/api/cot?groups=Red", full, "you are not in group Red");
        live.expect(403, BLUE, "POST", "/api/cot?feed=planes", full, "only administrators and plugins");
        live.expect(200, ADMIN, "POST", "/api/cot?groups=Red,%20,", withDetail("FORRED", ""), "FORRED");
        live.expect(200, ADMIN, "POST", "/api/cot?groups=all", withDetail("FORALL", ""), "FORALL");
        String history = "/api/cot/history?uid=";
        live.until(BLUE, history + "FULL", "\"course\":90");
        live.get(BLUE, history + "FULL&xml=true&limit=0", "\"speed\":12.5", "\"team\":\"Cyan\"", "\"remarks\":\"seen\"", "\"parent\":\"PARENT\"", "\"xml\":\"");
        live.get(BLUE, history + "ODD", "!course", "!speed", "!\"image\"");
        live.get(BLUE, "/api/cot/history?format=xml&type=a-h", "<events>", "uid=\"FULL\"", "!FORRED");
        live.until(RED, history + "FORRED", "FORRED");
        live.until(RED, history + "FORALL", "FORALL");
        live.get(RED, history + "FULL", "[]");
        live.get(BLUE, "/api/tracks?minutes=0", "FULL");
        live.get(BLUE, "/api/kml?uid=FULL", "<kml");
    }

    @Test
    void imagesAreServedByTheirRealType() throws Exception {
        Map<String, byte[]> images = Map.of("jpeg", new byte[] {(byte) 0xff, (byte) 0xd8, 1, 1}, "png", new byte[] {(byte) 0x89, 'P', 'N', 'G', 1, 1, 1, 1, 1},
                "gif", "GIF89a1".getBytes(), "webp", "RIFF1234WEBPVP8 ".getBytes());
        for (Map.Entry<String, byte[]> e : images.entrySet()) {
            String uid = "PIC-" + e.getKey();
            live.expect(200, BLUE, "POST", "/api/cot", withDetail(uid, "<image>" + Base64.getEncoder().encodeToString(e.getValue()) + "</image>"));
            live.until(BLUE, "/api/cot/history?uid=" + uid, "\"image\":true");
            var answer = live.send(BLUE, "GET", "/api/cot/" + uid + "/image", null);
            assertEquals("image/" + e.getKey(), answer.headers().firstValue("content-type").orElse(""));
            live.expect(404, RED, "GET", "/api/cot/" + uid + "/image", null, "no image for that object");
        }
        live.expect(200, BLUE, "POST", "/api/cot", withDetail("PIC-TEXT", "<image>" + Base64.getEncoder().encodeToString("hello there".getBytes()) + "</image>"));
        live.until(BLUE, "/api/cot/history?uid=PIC-TEXT", "PIC-TEXT");
        live.expect(404, BLUE, "GET", "/api/cot/PIC-TEXT/image", null);
        live.expect(200, BLUE, "POST", "/api/cot", withDetail("PIC-EMPTY", "<image/>"));
        live.until(BLUE, "/api/cot/history?uid=PIC-EMPTY", "PIC-EMPTY");
        live.expect(404, BLUE, "GET", "/api/cot/PIC-EMPTY/image", null);
    }

    @Test
    void objectsAreRepeatedAndRemoved() throws Exception {
        live.expect(404, ADMIN, "POST", "/api/repeated/GONE", "", "it must be on the map to repeat it");
        live.expect(200, BLUE, "POST", "/api/cot", LiveServer.event("MARK", "a-h-G", 1, 2));
        live.until(BLUE, "/api/cot/history?uid=MARK", "MARK");
        live.expect(200, ADMIN, "POST", "/api/repeated/MARK", "", "MARK", "!\"xml\"");
        live.expect(200, ADMIN, "GET", "/api/repeated", null, "MARK", "!\"xml\"");
        live.expect(204, ADMIN, "DELETE", "/api/repeated/MARK", null);
        live.expect(404, ADMIN, "DELETE", "/api/repeated/MARK", null);
        try (ServerTest.TakClient bea = live.device(BLUE, "D-1", "BEA")) {
            assertEquals("D-1", ServerTest.waitFor(() -> live.server.broker.latest("D-1") == null ? "" : "D-1", "D-1", WAIT_MILLIS));
            live.expect(200, ADMIN, "POST", "/api/repeated/D-1", "", "D-1");
            live.expect(204, ADMIN, "DELETE", "/api/repeated/D-1", null);
            assertTrue(bea.next("t-x-d-d", WAIT_MILLIS).toXmlString().contains("uid=\"D-1\""));
            live.expect(200, BLUE, "DELETE", "/api/cot/MARK", null, "true");
            assertTrue(bea.next("t-x-d-d", WAIT_MILLIS).toXmlString().contains("uid=\"MARK\""));
            live.expect(200, BLUE, "DELETE", "/api/cot/NEVER", null, "true");
            assertTrue(bea.next("t-x-d-d", WAIT_MILLIS).toXmlString().contains("type=\"a-u-G\""));
        }
    }

    @Test
    void usersAndTheirCertificatesAreManaged() throws Exception {
        live.expect(404, ADMIN, "GET", "/api/users/nobody", null, "no such user");
        live.expect(404, ADMIN, "PUT", "/api/users/nobody", "{}", "no such user");
        live.expect(404, ADMIN, "POST", "/api/users/nobody/revoke", "", "no such user");
        live.expect(404, ADMIN, "POST", "/api/certs/00ff/revoke", "", "no such certificate");
        live.expect(400, ADMIN, "PUT", "/api/users/chief", "{\"admin\":false}", "you cannot remove your own administrator access");
        live.expect(400, ADMIN, "PUT", "/api/users/CHIEF%20", "{\"admin\":false}", "you cannot remove your own administrator access");
        live.expect(400, ADMIN, "PUT", "/api/users/chief", "{\"disabled\":true}", "you cannot disable your own account");
        live.expect(400, ADMIN, "PUT", "/api/users/blair", "{\"password\":\"short\"}", "error");
        live.expect(200, ADMIN, "PUT", "/api/users/blair", "{\"inGroups\":[\"Blue\"],\"out\":[\"Blue\",\"Red\"]}", "\"in\":[\"Blue\"]", "\"out\":[\"Blue\",\"Red\"]");
        live.expect(200, ADMIN, "PUT", "/api/users/blair", "{\"groups\":[\"Blue\"]}", "\"out\":[\"Blue\"]");
        try (ServerTest.TakClient one = live.device(BLUE, "D-1", "ONE"); ServerTest.TakClient two = live.device(RED, "D-2", "TWO")) {
            one.send(ServerTest.sa("D-1", "ONE"));
            two.send(ServerTest.sa("D-2", "TWO"));
            live.expect(200, ADMIN, "POST", "/api/users/BLAIR/revoke", "", "\"revoked\":1");
            live.gone("D-1");
            String serial = live.server.broker.byUid("D-2").certSerial;
            live.expect(200, ADMIN, "POST", "/api/certs/" + serial.toUpperCase(java.util.Locale.ROOT) + "/revoke", "", "true");
            live.gone("D-2");
            live.get(ADMIN, "/api/certs/revocation", serial, "\"user\":\"blair\"", "\"user\":\"remy\"");
        }
        live.expect(200, ADMIN, "PUT", "/api/users/remy", "{\"disabled\":true}", "remy");
        live.expect(401, RED, "GET", "/api/files", null);
    }

    private String fileUid(String who, String query) throws Exception {
        return Json.str(Json.parseObject(live.expect(200, who, "POST", "/api/files?" + query, "hello")), "uid", "");
    }

    @Test
    void filesStayWithTheGroupsTheyAreSharedWith() throws Exception {
        live.expect(403, BLUE, "POST", "/api/files?name=a.txt&groups=Red", "hello", "you are not in group Red");
        live.expect(200, BLUE, "POST", "/api/files?name=kit.ZIP&groups=Blue", "hello", "missionpackage");
        String file = "/api/files/" + fileUid(BLUE, "name=a.txt&keywords=x,,y");
        live.expect(404, RED, "PUT", file, "{}", "file not found");
        live.expect(404, RED, "GET", file + "/download", null, "file not found");
        live.expect(404, RED, "POST", file + "/share", "", "file not found");
        live.expect(200, BLUE, "PUT", file, "{\"name\":\"../b.txt\",\"tool\":\"private\",\"keywords\":[\"z\"],\"expiration\":99}", "\"tool\":\"private\"", "[\"z\"]", "\"expiration\":99", "!../");
        live.expect(403, BLUE, "PUT", file, "{\"groups\":[\"Blue\",\"Red\"]}", "you can only share files with your own groups");
        live.expect(200, BLUE, "PUT", file, "{\"groups\":[]}", "\"groups\":[\"Blue\"]");
        live.expect(404, RED, "GET", file + "/download", null, "file not found");
        assertFalse(live.server.files.all().stream().anyMatch(f -> Json.strings(f, "groups").isEmpty()), "a member's file became visible to everyone");
        live.expect(200, ADMIN, "PUT", file, "{\"groups\":[]}", "\"groups\":[]");
        live.expect(200, RED, "GET", file + "/download", null, "hello");
        live.expect(200, ADMIN, "PUT", file, "{\"groups\":[\"Red\"]}", "\"groups\":[\"Red\"]");
    }

    @Test
    void filesAreSentToTheDevicesNamed() throws Exception {
        String file = "/api/files/" + fileUid(BLUE, "name=plan.zip");
        live.addUser("bea", false, "Blue");
        try (ServerTest.TakClient one = live.device(BLUE, "D-1", "ONE"); ServerTest.TakClient two = live.device("bea", "D-2", "TWO")) {
            live.expect(200, BLUE, "POST", file + "/share", LiveServer.json("to", List.of("D-1", " ", "TWO"), "host", "tak.example"), "https://tak.example:");
            for (ServerTest.TakClient device : List.of(one, two)) {
                assertTrue(device.next("b-f-t-r", WAIT_MILLIS).toXmlString().contains("filename=\"plan.zip\""));
            }
            live.expect(200, BLUE, "POST", file + "/share", "{\"host\":\"bad host\"}", "https://127.0.0.1:");
            assertTrue(one.next("b-f-t-r", WAIT_MILLIS).toXmlString().contains("name=\"plan\""));
        }
        live.expect(401, NOBODY, "GET", file + "/download", null);
    }

    @Test
    void severalEventsInOneElementAreAllPublished() throws Exception {
        String wrapped = "<?xml version='1.0'?><events>" + withDetail("WRAP-1", "").replaceFirst("<\\?xml[^>]*>", "") + withDetail("WRAP-2", "").replaceFirst("<\\?xml[^>]*>", "") + "</events>";
        live.expect(200, BLUE, "POST", "/api/cot", wrapped, "\"published\":2", "WRAP-1", "WRAP-2");
        String odd = withDetail("ODDER", "<track course='-1' speed='1000000'/><remarks> </remarks><link relation='p-p' uid=''/><link relation='x' uid='Y'/>");
        live.expect(200, BLUE, "POST", "/api/cot", odd, "ODDER");
        live.until(BLUE, "/api/cot/history?uid=ODDER", "ODDER");
        live.get(BLUE, "/api/cot/history?uid=ODDER&xml=yes", "!course", "!speed", "!remarks", "!parent", "!xml");
        live.get(BLUE, "/api/cot/history?uid=ODDER&xml=1", "\"xml\"");
        live.expect(200, ADMIN, "POST", "/api/cot?groups=Blue", withDetail("INGROUP", ""), "INGROUP");
        live.expect(200, BLUE, "POST", "/api/cot?groups=Blue", withDetail("OWNGROUP", ""), "OWNGROUP");
    }

    @Test
    void onlyCurrentObjectsAreRepeated() throws Exception {
        org.jtak.cot.CotEvent over = org.jtak.cot.CotEvent.create("OVER-1", "a-n-G", 600);
        over.stale = java.time.Instant.parse("2020-01-01T00:00:00Z");
        live.server.history.record(new org.jtak.core.Message(over, null, java.util.Set.of("Blue")));
        live.until(BLUE, "/api/cot/history?uid=OVER-1&start=2019-01-01T00:00:00Z", "OVER-1");
        for (String uid : List.of("OVER-1", "NEVER-SEEN")) {
            live.expect(404, ADMIN, "POST", "/api/repeated/" + uid, "", "no current object");
        }
        live.expect(404, ADMIN, "GET", "/api/users/nobody-here", null, "no such user");
        live.expect(200, BLUE, "POST", "/api/files?name=ready.zip&keywords=missionpackage", "zip", "[\"missionpackage\"]");
        live.expect(404, BLUE, "GET", "/api/files/none/download", null, "file not found");
        String uid = fileUid(BLUE, "name=lost.txt");
        java.nio.file.Files.delete(live.server.files.blob(Json.str(live.server.files.get(uid), "hash", "")));
        live.expect(404, BLUE, "GET", "/api/files/" + uid + "/download", null, "file not found");
    }
}
