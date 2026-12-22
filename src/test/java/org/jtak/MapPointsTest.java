package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.jtak.cot.CotEvent;
import org.jtak.util.Json;
import org.jtak.util.Utm;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Covers points placed on the dashboard map and the icon sets they use. */
class MapPointsTest {
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static final long WAIT_MS = 5000;
    @TempDir
    static Path dir;
    static Server server;
    static int http;

    @BeforeAll
    static void start() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = ServerTest.freePort();
        c.udpPort = TestPorts.freeTcpAndUdpPort();
        c.tlsPort = ServerTest.freePort();
        http = ServerTest.freePort();
        c.httpPort = http;
        c.httpsPort = ServerTest.freePort();
        c.enrollPort = ServerTest.freePort();
        c.save(dir.resolve("config.json"));
        server = new Server(dir, "test");
        server.directory.putUser("alice", "alicepass1", false, List.of("Blue"), List.of("Blue"));
        server.directory.putUser("root", "rootpass1", true, List.of("Blue"), List.of("Blue"));
        server.start();
    }

    @AfterAll
    static void stop() {
        server.close();
    }

    private static HttpResponse<String> send(String method, String path, String user, byte[] body) throws Exception {
        String login = user + ":" + user + "pass1";
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http + path))
                .header("Authorization", "Basic " + Base64.getEncoder().encodeToString(login.getBytes(StandardCharsets.UTF_8)))
                .method(method, HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> get(String path) throws Exception {
        return send("GET", path, "alice", new byte[0]);
    }

    private static HttpResponse<String> post(String path, String json) throws Exception {
        return send("POST", path, "alice", json.getBytes(StandardCharsets.UTF_8));
    }

    private static CotEvent place(String path, String json) throws Exception {
        HttpResponse<String> r = post(path, json);
        assertEquals(200, r.statusCode(), r.body());
        String uid = Json.str(Json.parseObject(r.body()), "uid", "");
        long deadline = System.currentTimeMillis() + WAIT_MS;
        while (server.history.latest(uid) == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertNotNull(server.history.latest(uid), "the placed point never reached the server's history");
        return server.history.latest(uid).event();
    }

    private static Map<String, Object> onMap(String uid) throws Exception {
        return listOf("/api/map").stream().filter(m -> uid.equals(m.get("uid"))).findFirst().orElseThrow();
    }

    private static List<Map<String, Object>> listOf(String path) throws Exception {
        return Json.objects(Json.parseObject("{\"list\":" + get(path).body() + "}"), "list");
    }

    @Test
    void anIconMarkerKeepsItsIconAndColor() throws Exception {
        CotEvent e = place("/api/markers", "{\"name\":\"R 1\",\"type\":\"b-m-p-s-m\",\"lat\":38.87,\"lon\":-77.03,"
                + "\"icon\":\"COT_MAPPING_SPOTMAP/b-m-p-s-m/-65536\",\"color\":\"-65536\"}");
        assertEquals("COT_MAPPING_SPOTMAP/b-m-p-s-m/-65536", e.detail.child("usericon").attr("iconsetpath"));
        assertEquals("-65536", e.detail.child("color").attr("argb"));
        assertEquals(CotEvent.UNKNOWN, e.hae, "a point placed without a height must not claim to be at sea level");
        Map<String, Object> shown = onMap(e.uid);
        assertEquals("COT_MAPPING_SPOTMAP/b-m-p-s-m/-65536", shown.get("icon"));
        assertEquals("rgba(255,0,0,1.00)", shown.get("color"));
    }

    @Test
    void aVehicleModelIsSentAsAtakSendsIt() throws Exception {
        CotEvent e = place("/api/markers", "{\"name\":\"C-130\",\"lat\":38.87,\"lon\":-77.03,\"color\":\"-65536\",\"course\":90,"
                + "\"model\":{\"name\":\"C-130\",\"category\":\"Aircraft\",\"outline\":true,\"height\":11.6}}");
        assertEquals("u-d-v-m", e.type);
        assertEquals("C-130", e.detail.child("model").attr("name"));
        assertEquals("90.0", e.detail.child("track").attr("course"));
        assertEquals("-65536", e.detail.child("strokeColor").attr("value"));
        assertEquals("16711680", e.detail.child("fillColor").attr("value"), "an outline model has a clear fill");
        assertNull(e.detail.child("color"));
        Map<String, Object> shown = onMap(e.uid);
        assertEquals("C-130", Json.obj(shown, "model").get("name"));
        assertEquals("rgba(255,0,0,0.00)", Json.obj(shown, "model").get("fill"));
        assertFalse(shown.containsKey("shape"));
    }

    @Test
    void aReferencePointKeepsItsBoxColors() throws Exception {
        CotEvent e = place("/api/markers", "{\"name\":\"A 1\",\"type\":\"b-m-p-s-m\",\"lat\":38.87,\"lon\":-77.03,"
                + "\"color\":\"-16776961\",\"box\":{\"background\":-16776961,\"text\":-1}}");
        assertEquals("-16776961", e.detail.child("__refpoint").attr("bgColor"));
        Map<String, Object> shown = onMap(e.uid);
        assertEquals(true, shown.get("hideLabel"));
        assertEquals("rgba(0,0,255,1.00)", Json.obj(shown, "box").get("background"));
        assertEquals("rgba(255,255,255,1.00)", Json.obj(shown, "box").get("text"));
    }

    @Test
    void aBattlePositionIsASquareAlongTheGrid() throws Exception {
        CotEvent e = place("/api/battle-positions", "{\"lat\":38.8624137,\"lon\":-77.0469492}");
        assertEquals("u-d-r", e.type);
        assertEquals("BP HA", e.callsign());
        assertEquals("BPHA", e.detail.child("BPHA").attr("value"));
        Map<String, Object> shape = Json.obj(onMap(e.uid), "shape");
        assertEquals(true, shape.get("closed"));
        assertEquals("rgba(127,0,127,1.00)", shape.get("stroke"));
        List<Utm.GridPoint> corners = e.detail.all("link").stream()
                .filter(l -> !l.attr("point").isEmpty())
                .map(l -> l.attr("point").split(","))
                .map(p -> Utm.fromPosition(Double.parseDouble(p[0]), Double.parseDouble(p[1])))
                .toList();
        assertEquals(4, corners.size());
        for (int i = 0; i < corners.size(); i++) {
            Utm.GridPoint a = corners.get(i);
            Utm.GridPoint b = corners.get((i + 1) % corners.size());
            double east = Math.abs(a.easting() - b.easting());
            double north = Math.abs(a.northing() - b.northing());
            assertEquals(2000, Math.max(east, north), 0.01);
            assertEquals(0, Math.min(east, north), 0.01);
        }
        HttpResponse<String> polar = post("/api/battle-positions", "{\"lat\":88,\"lon\":0}");
        assertEquals(400, polar.statusCode());
        assertTrue(polar.body().contains("-80 to 84"), polar.body());
    }

    @Test
    void badPointsSayWhatToSend() throws Exception {
        Map<String, String> wrong = Map.of(
                "\"color\":\"red\"", "color",
                "\"course\":361", "course",
                "\"icon\":\"set/../a.png\"", "icon",
                "\"icon\":\"a.png\"", "icon",
                "\"model\":{}", "model",
                "\"model\":{\"name\":\"C-130\",\"height\":1001}", "height",
                "\"box\":{\"background\":-1}", "box");
        for (Map.Entry<String, String> field : wrong.entrySet()) {
            HttpResponse<String> r = post("/api/markers", "{\"lat\":1,\"lon\":1," + field.getKey() + "}");
            assertEquals(400, r.statusCode(), field.getKey());
            assertTrue(r.body().contains(field.getValue()), r.body());
        }
    }

    @Test
    void aSensorShowsItsFieldOfView() throws Exception {
        CotEvent e = CotEvent.create("SENSOR-1", "b-m-p-s-p-loc", 600);
        e.lat = 38.87;
        e.lon = -77.03;
        e.detail.add("sensor").attr("azimuth", "-90").attr("fov", "45").attr("range", "500")
                .attr("fovRed", "1").attr("fovGreen", "0").attr("fovBlue", "0").attr("fovAlpha", "0.3");
        org.jtak.core.Message m = new org.jtak.core.Message(e, null, new java.util.LinkedHashSet<>(List.of("Blue")));
        server.broker.publish(m);
        long deadline = System.currentTimeMillis() + WAIT_MS;
        while (server.history.latest("SENSOR-1") == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        Map<String, Object> sensor = Json.obj(onMap("SENSOR-1"), "sensor");
        assertEquals(270.0, Json.dbl(sensor, "azimuth", 0));
        assertEquals("rgba(255,0,0,0.30)", sensor.get("fill"));
    }

    private static byte[] zip(String... namesAndTexts) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(out)) {
            for (int i = 0; i < namesAndTexts.length; i += 2) {
                z.putNextEntry(new ZipEntry(namesAndTexts[i]));
                z.write(namesAndTexts[i + 1].getBytes(StandardCharsets.UTF_8));
            }
        }
        return out.toByteArray();
    }

    @Test
    void anUploadedIconSetIsListedWithItsGroupsAndTypes() throws Exception {
        byte[] set = zip(
                "My Set/iconset.xml", "<iconset uid='fire-1' name='Fire &amp; Rescue' version='1'>"
                        + "<icon name='Engine (Type 1).png' type2525b='a-f-G-E-V'/></iconset>",
                "My Set/Fire & Rescue/Engine (Type 1).png", "engine",
                "My Set/Fire & Rescue/._hidden.png", "hidden",
                "My Set/Fire & Rescue/notes.txt", "notes",
                "loose.png", "loose",
                "../escape.png", "escape");
        assertEquals(403, send("POST", "/Marti/api/iconset", "alice", set).statusCode());
        HttpResponse<String> up = send("POST", "/Marti/api/iconset", "root", set);
        assertEquals(200, up.statusCode(), up.body());
        assertEquals("fire-1", up.body());

        Map<String, Object> listed =
                listOf("/api/iconsets").stream().filter(s -> "fire-1".equals(s.get("uid"))).findFirst().orElseThrow();
        assertEquals("Fire & Rescue", listed.get("name"));
        assertEquals(
                List.of(
                        Json.map("group", "Fire & Rescue", "name", "Engine (Type 1).png", "type", "a-f-G-E-V"),
                        Json.map("group", "_", "name", "loose.png")),
                Json.objects(listed, "icons"));
        assertEquals("engine", get("/Marti/api/icon/fire-1/Fire%20%26%20Rescue/Engine%20(Type%201).png").body());
        assertEquals("loose", get("/Marti/api/iconimage?iconsetpath=fire-1/loose.png").body());
        assertEquals("engine", get("/Marti/api/iconimage?iconsetpath=fire-1/Engine%20(Type%201).png").body());
        assertFalse(Files.exists(dir.resolve("escape.png")));
        assertFalse(Files.exists(dir.resolve("iconsets/escape.png")));
    }

    @Test
    void aBadIconSetLeavesTheOldOneInPlace() throws Exception {
        String manifest = "<iconset uid='keep-1' name='Keep'/>";
        assertEquals(200, send("POST", "/Marti/api/iconset", "root", zip("iconset.xml", manifest, "g/a.png", "a")).statusCode());
        HttpResponse<String> empty = send("POST", "/Marti/api/iconset", "root", zip("iconset.xml", manifest));
        assertEquals(400, empty.statusCode());
        assertTrue(empty.body().contains("no icons"), empty.body());
        assertEquals(400, send("POST", "/Marti/api/iconset", "root", zip("iconset.xml", "<iconset", "g/a.png", "a")).statusCode());
        assertEquals("a", get("/Marti/api/icon/keep-1/g/a.png").body());
    }
}
