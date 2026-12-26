package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.util.LinkedHashSet;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.store.History;
import org.jtak.util.Json;
import org.jtak.util.Utm;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Covers points placed on the dashboard map and the icon sets they use. */
public class MapPointsTest {
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static final long WAIT_MS = 5000;
    private static final long POLL_MS = 20;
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
        c.udpPort = TestPorts.free();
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
        waitForHistory(() -> server.history.latest(uid) != null);
        return server.history.latest(uid).event();
    }

    /** Sends an event the way a device does and waits until the server has stored it. */
    private static void publish(CotEvent e) throws Exception {
        server.broker.publish(new Message(e, null, new LinkedHashSet<>(List.of("Blue"))));
        waitForHistory(() -> {
            History.Entry latest = server.history.latest(e.uid);
            return latest != null && latest.event().lat == e.lat;
        });
    }

    private static void waitForHistory(BooleanSupplier isStored) throws Exception {
        long deadline = System.currentTimeMillis() + WAIT_MS;
        while (!isStored.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(POLL_MS);
        }
        assertTrue(isStored.getAsBoolean(), "the event never reached the server's history");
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
        CotEvent solid = place("/api/markers", "{\"name\":\"C-131\",\"lat\":38.87,\"lon\":-77.03,\"color\":\"-65536\","
                + "\"model\":{\"name\":\"C-130\",\"category\":\"Aircraft\",\"height\":11.6}}");
        assertEquals("-65536", solid.detail.child("fillColor").attr("value"));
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
        CotEvent e = place("/api/drawings", "{\"kind\":\"bpha\",\"points\":[[38.8624137,-77.0469492]]}");
        assertEquals("u-d-r", e.type);
        assertEquals("BP HA", e.callsign());
        assertEquals("BPHA", e.detail.child("BPHA").attr("value"));
        Map<String, Object> shape = Json.obj(onMap(e.uid), "shape");
        assertEquals(true, shape.get("closed"));
        assertEquals("rgba(127,0,127,1.00)", shape.get("stroke"));
        List<Utm.GridPoint> corners = ((List<?>) shape.get("points")).stream()
                .map(p -> (List<?>) p)
                .map(p -> Utm.fromPosition(((Number) p.get(0)).doubleValue(), ((Number) p.get(1)).doubleValue()))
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
        HttpResponse<String> polar = post("/api/drawings", "{\"kind\":\"bpha\",\"points\":[[88,0]]}");
        assertEquals(400, polar.statusCode());
        assertTrue(polar.body().contains("-80 to 84"), polar.body());
    }

    @Test
    void aRouteIsShownFromItsFirstPoint() throws Exception {
        CotEvent e = place("/api/drawings", "{\"kind\":\"route\",\"name\":\"Route 1\",\"method\":\"Walking\","
                + "\"points\":[[38.86,-77.04],[38.87,-77.03]]}");
        assertEquals("b-m-r", e.type);
        assertEquals(0, e.lat, "ATAK sends a route without a position");
        Map<String, Object> shown = onMap(e.uid);
        assertEquals(38.86, Json.dbl(shown, "lat", 0));
        assertEquals(List.of("Route 1 SP", "CP1"), Json.obj(shown, "shape").get("names"));
        assertEquals("Walking", Json.obj(shown, "shape").get("method"));
    }

    @Test
    void tracksListEveryPlaceADeviceHasBeen() throws Exception {
        CotEvent before = CotEvent.create("walker-1", "a-f-G-U-C", 600);
        before.lat = 38.88;
        before.lon = -77.05;
        before.detail.add("contact").attr("callsign", "WALKER");
        CotEvent after = CotEvent.create("walker-1", "a-f-G-U-C", 600);
        after.lat = 38.89;
        after.lon = -77.05;
        after.detail.add("track").attr("course", "10").attr("speed", "1.5");
        publish(before);
        publish(after);
        Map<String, Object> track = Json.obj(Json.parseObject(get("/api/tracks?minutes=60").body()), "walker-1");
        assertEquals("WALKER", track.get("callsign"));
        List<Map<String, Object>> points = Json.objects(track, "points");
        assertEquals(List.of(38.88, 38.89), points.stream().map(point -> point.get("lat")).toList());
        assertEquals(1.5, points.getLast().get("speed"));
    }

    @Test
    void aCasualtyReportShowsItsFieldsAndPatients() throws Exception {
        CotEvent e = CotEvent.create("casevac-1", "b-r-f-h-c", 600);
        e.lat = 38.91;
        e.lon = -77.01;
        org.jtak.util.Xml report = e.detail.add("_medevac_").attr("urgent", "2").attr("freq", "38.90").attr("title", " ");
        report.add("zMistsMap").add("zMist").attr("m", "gunshot");
        publish(e);
        assertEquals(Map.of("urgent", "2", "freq", "38.90", "zmist1_m", "gunshot"), onMap(e.uid).get("medevac"));
    }

    @Test
    void goToAndDeclinationAnswerForAPlace() throws Exception {
        HttpResponse<String> found = get("/api/goto?q=18S+UJ+23478+06483");
        assertEquals(200, found.statusCode(), found.body());
        assertEquals("18S UJ 23478 06483", Json.parseObject(found.body()).get("mgrs"));
        HttpResponse<String> unknown = get("/api/goto?q=somewhere");
        assertEquals(400, unknown.statusCode());
        assertTrue(unknown.body().contains("enter MGRS"), unknown.body());
        Map<String, Object> north = Json.parseObject(get("/api/declination?lat=38.889&lon=-77.037").body());
        assertEquals(-11, Math.round(Json.dbl(north, "magnetic", 0)));
        assertEquals(-1.28, Json.dbl(north, "grid", 0), 0.01);
        assertEquals(400, get("/api/declination?lat=north&lon=0").statusCode());
        assertEquals(400, get("/api/declination?lat=91&lon=0").statusCode());
    }

    @Test
    void enabledServerLayersAreOfferedAsBaseMaps() throws Exception {
        String layer = "{\"uid\":\"%s\",\"name\":\"%s\",\"url\":\"https://tiles.example.com/%s\",\"enabled\":%s}";
        for (String body : List.of(
                String.format(layer, "topo", "Topo", "{z}/{x}/{y}.png", true),
                String.format(layer, "off", "Off", "{z}/{x}/{y}.png", false),
                String.format(layer, "wms", "WMS", "wms?layers=a", true))) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            assertEquals(200, send("POST", "/Marti/api/maplayers", "root", bytes).statusCode());
        }
        List<Object> ids = Json.objects(Json.parseObject(get("/api/basemaps").body()), "basemaps").stream()
                .map(b -> b.get("id"))
                .toList();
        assertTrue(ids.contains("layer-topo"), ids.toString());
        assertFalse(ids.contains("layer-off") || ids.contains("layer-wms"), ids.toString());
    }

    @Test
    void badPointsSayWhatToSend() throws Exception {
        Map<String, String> wrong = Map.ofEntries(
                Map.entry("\"color\":\"red\"", "color"),
                Map.entry("\"course\":361", "course"),
                Map.entry("\"icon\":\"set/../a.png\"", "icon"),
                Map.entry("\"icon\":\"a.png\"", "icon"),
                Map.entry("\"model\":{}", "model"),
                Map.entry("\"model\":{\"name\":\"C-130\",\"height\":1001}", "height"),
                Map.entry("\"box\":{\"background\":-1}", "box"),
                Map.entry("\"course\":-1", "course"),
                Map.entry("\"model\":{\"name\":\"" + "n".repeat(201) + "\"}", "model"),
                Map.entry("\"model\":{\"name\":\"C\",\"category\":\"" + "n".repeat(201) + "\"}", "model"),
                Map.entry("\"model\":{\"name\":\"C\",\"height\":-1}", "height"),
                Map.entry("\"box\":{\"text\":-1}", "box"),
                Map.entry("\"icon\":\"a/b/" + "c".repeat(513) + "\"", "icon"));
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

    public static byte[] zip(Map<String, String> textByName) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(out)) {
            for (Map.Entry<String, String> file : textByName.entrySet()) {
                z.putNextEntry(new ZipEntry(file.getKey()));
                z.write(file.getValue().getBytes(StandardCharsets.UTF_8));
            }
        }
        return out.toByteArray();
    }

    @Test
    void anUploadedIconSetIsListedWithItsGroupsAndTypes() throws Exception {
        byte[] set = zip(Map.of(
                "My Set/iconset.xml", "<iconset uid='fire-1' name='Fire &amp; Rescue' version='1'>"
                        + "<icon name='Engine (Type 1).png' type2525b='a-f-G-E-V'/></iconset>",
                "My Set/Fire & Rescue/Engine (Type 1).png", "engine",
                "My Set/Fire & Rescue/._hidden.png", "hidden",
                "My Set/Fire & Rescue/notes.txt", "notes",
                "loose.png", "loose",
                "../escape.png", "escape"));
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
        assertEquals(200, send("POST", "/Marti/api/iconset", "root", zip(Map.of("iconset.xml", manifest, "g/a.png", "a"))).statusCode());
        HttpResponse<String> empty = send("POST", "/Marti/api/iconset", "root", zip(Map.of("iconset.xml", manifest)));
        assertEquals(400, empty.statusCode());
        assertTrue(empty.body().contains("no icons"), empty.body());
        assertEquals(400, send("POST", "/Marti/api/iconset", "root", zip(Map.of("iconset.xml", "<iconset", "g/a.png", "a"))).statusCode());
        java.util.Map<String, String> many = new java.util.HashMap<>(Map.of("iconset.xml", manifest));
        for (int i = 0; i < 5000; i++) {
            many.put("g/" + i + ".png", "x");
        }
        String large = "0".repeat(10 << 20);
        java.util.Map<String, String> heavy = new java.util.HashMap<>(Map.of("iconset.xml", manifest));
        for (int i = 0; i < 13; i++) {
            heavy.put("g/" + i + ".png", large);
        }
        for (Map<String, String> tooMuch : List.of(many, heavy, Map.of("iconset.xml", manifest, "g/a.png", large + "0"))) {
            assertEquals(413, send("POST", "/Marti/api/iconset", "root", zip(tooMuch)).statusCode());
        }
        assertEquals("a", get("/Marti/api/icon/keep-1/g/a.png").body());
        assertEquals(200, send("POST", "/Marti/api/iconset", "root", zip(Map.of("iconset.xml", "<iconset uid='plain-1'/>", "g/a.png", "a"))).statusCode());
        assertEquals("plain-1", listOf("/api/iconsets").stream().filter(s -> "plain-1".equals(s.get("uid"))).findFirst().orElseThrow().get("name"));
    }

    @Test
    void anUploadThatCannotBeSavedLeavesTheOldSet() throws Exception {
        String manifest = "<iconset uid='safe-1' name='Safe'/>";
        assertEquals(200, send("POST", "/Marti/api/iconset", "root", zip(Map.of("iconset.xml", manifest, "g/a.png", "old"))).statusCode());
        try (LockedFolder full = LockedFolder.readOnly(dir.resolve("iconsets"))) {
            assertTrue(full != null);
            assertEquals(500, send("POST", "/Marti/api/iconset", "root", zip(Map.of("iconset.xml", manifest, "g/a.png", "new"))).statusCode());
        }
        assertEquals("old", get("/Marti/api/icon/safe-1/g/a.png").body());
    }

    @Test
    void aNewUploadReplacesTheWholeSet() throws Exception {
        String manifest = "<iconset uid='again-1' name='Again'><icon name='a.png' type2525b='not a type'/></iconset>";
        assertEquals(200, send("POST", "/Marti/api/iconset", "root", zip(Map.of("iconset.xml", manifest, "g/a.png", "old", "g/b.png", "b"))).statusCode());
        assertEquals(200, send("POST", "/Marti/api/iconset", "root", zip(Map.of("folder/", "", "iconset.xml", manifest, "g/a.png", "new"))).statusCode());
        assertEquals("new", get("/Marti/api/icon/again-1/g/a.png").body());
        assertEquals(404, get("/Marti/api/icon/again-1/g/b.png").statusCode());
        Map<String, Object> listed = listOf("/api/iconsets").stream().filter(s -> "again-1".equals(s.get("uid"))).findFirst().orElseThrow();
        assertEquals(List.of(Json.map("group", "g", "name", "a.png")), Json.objects(listed, "icons"), "a type that is not a CoT type was kept");
        try (var left = Files.list(dir.resolve("iconsets"))) {
            assertTrue(left.noneMatch(f -> f.getFileName().toString().startsWith(".upload-")), "a half-finished upload was left behind");
        }
    }

    @Test
    void aDamagedIconSetIsRefused() throws Exception {
        byte[] set = zip(Map.of("iconset.xml", "<iconset uid='torn-1' name='Torn'/>".repeat(50)));
        set[45] ^= 0x55;
        set[46] ^= 0x55;
        HttpResponse<String> answer = send("POST", "/Marti/api/iconset", "root", set);
        assertEquals(400, answer.statusCode(), answer.body());
    }

    @Test
    void iconSetsThatCannotBeUsedSayWhy() throws Exception {
        for (Map.Entry<String, byte[]> bad : Map.of(
                "the zip has no iconset.xml", zip(Map.of("g/a.png", "a")),
                "iconset.xml needs a uid", zip(Map.of("iconset.xml", "<iconset uid='../up'/>", "g/a.png", "a")),
                "the zip has no iconset.xml ", "not a zip".getBytes(StandardCharsets.UTF_8)).entrySet()) {
            HttpResponse<String> answer = send("POST", "/Marti/api/iconset", "root", bad.getValue());
            assertEquals(400, answer.statusCode(), answer.body());
            assertTrue(answer.body().contains(bad.getKey().strip()), answer.body());
        }
        Map<String, String> tooMany = new java.util.HashMap<>(Map.of("iconset.xml", "<iconset uid='big-1' name='Big'/>"));
        for (int i = 0; i < 5000; i++) {
            tooMany.put("g/" + i + ".png", "");
        }
        assertEquals(413, send("POST", "/Marti/api/iconset", "root", zip(tooMany)).statusCode());
        assertFalse(Files.exists(dir.resolve("iconsets/big-1")));
    }

    @Test
    void iconsAreFoundByTheirAddress() throws Exception {
        String manifest = "<iconset uid='find-1' name=' '/>";
        assertEquals(200, send("POST", "/Marti/api/iconset", "root", zip(Map.of("iconset.xml", manifest, "g/a.svg", "<svg/>"))).statusCode());
        assertTrue(listOf("/api/iconsets").stream().anyMatch(s -> "find-1".equals(s.get("name"))), "a set without a name shows its uid");
        assertTrue(get("/Marti/api/iconset/all/uid").body().contains("find-1"));
        assertEquals("/Marti/api/icon/find-1", get("/Marti/api/iconseturl/find-1").body());
        assertEquals(404, get("/Marti/api/iconseturl/none-1").statusCode());
        assertEquals("/Marti/api/icon/find-1/g/a.svg", get("/Marti/api/iconurl?iconsetpath=find-1/g/a.svg").body());
        assertEquals("/Marti/api/icon/find-1/_/a.svg", get("/Marti/api/iconurl?iconsetpath=find-1/a.svg").body());
        assertEquals("image/svg+xml", get("/Marti/api/icon/find-1/g/a.svg").headers().firstValue("content-type").orElse(""));
        for (String missing : List.of("/Marti/api/icon/find-1/other/a.svg", "/Marti/api/icon/find-1/_/b.svg", "/Marti/api/icon/none-1/_/a.svg",
                "/Marti/api/iconurl?iconsetpath=a", "/Marti/api/iconimage?iconsetpath=a/b/c/d", "/Marti/api/iconimage")) {
            assertEquals(404, get(missing).statusCode(), missing);
        }
        assertEquals(400, get("/Marti/api/icon/find-1/g/a%3Fb.png").statusCode());
        assertEquals(400, get("/Marti/api/iconimage?iconsetpath=find-1/../config.json").statusCode());
    }

    @Test
    void aMarkerKeepsItsRemarksAndRefusesAnEndlessName() throws Exception {
        CotEvent e = place("/api/markers", "{\"name\":\"Bridge\",\"lat\":38.87,\"lon\":-77.03,\"remarks\":\"out of use\"}");
        assertEquals("out of use", e.detail.child("remarks").text);
        HttpResponse<String> refused = post("/api/markers", "{\"name\":\"" + "n".repeat(201) + "\",\"lat\":38.87,\"lon\":-77.03}");
        assertEquals(400, refused.statusCode());
        assertTrue(refused.body().contains("name must be at most 200 characters"), refused.body());
    }

    @Test
    void theMapLeavesOutWhatIsEmptyOrImpossible() throws Exception {
        CotEvent blank = CotEvent.create("casevac-2", "b-r-f-h-c", 600);
        blank.lat = 38.91;
        blank.detail.add("_medevac_").attr("title", " ");
        blank.detail.add("track").attr("course", "Infinity").attr("speed", " ");
        publish(blank);
        assertEquals(List.of(false, false, false), List.of(onMap(blank.uid).containsKey("medevac"), onMap(blank.uid).containsKey("course"), onMap(blank.uid).containsKey("speed")));
        CotEvent many = CotEvent.create("casevac-3", "b-r-f-h-c", 600);
        many.lon = -77.01;
        org.jtak.util.Xml report = many.detail.add("_medevac_");
        for (int i = 0; i < 100; i++) {
            report.attr("field" + i, "x");
        }
        publish(many);
        assertEquals(64, ((Map<?, ?>) onMap(many.uid).get("medevac")).size());
        CotEvent nowhere = CotEvent.create("nowhere-1", "a-n-G", 600);
        publish(nowhere);
        assertFalse(listOf("/api/map").stream().anyMatch(m -> "nowhere-1".equals(m.get("uid"))), "something without a position was drawn at 0, 0");
    }

    @Test
    void aMarkerKeepsTheUidItIsGivenAndDropsValuesThatMakeNoSense() throws Exception {
        CotEvent own = place("/api/markers", "{\"uid\":\"MY-PLACE\",\"lat\":1,\"lon\":2,\"hae\":1e999,\"minutes\":5}");
        assertEquals("MY-PLACE", own.uid);
        assertEquals(CotEvent.UNKNOWN, own.hae);
        assertEquals(Duration.ofMinutes(5), Duration.between(own.start, own.stale));
        for (String minutes : List.of("0", "-3", "99999999")) {
            CotEvent usual = place("/api/markers", "{\"uid\":\"no spaces allowed\",\"lat\":1,\"lon\":2,\"minutes\":" + minutes + "}");
            assertEquals(Duration.ofDays(1), Duration.between(usual.start, usual.stale), minutes);
            assertFalse(usual.uid.contains(" "));
        }
        CotEvent outline = place("/api/markers", "{\"lat\":1,\"lon\":2,\"color\":\"-65536\",\"model\":{\"name\":\"C-130\",\"outline\":true}}");
        assertEquals("true", outline.detail.child("model").attr("outline"));
        assertEquals(String.valueOf(-65536 & 0xffffff), outline.detail.child("fillColor").attr("value"), "ATAK draws only the outline when the fill is clear");
    }
}
