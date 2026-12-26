package org.jtak;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.NOBODY;
import static org.jtak.LiveServer.RED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The addresses that older TAK programs still use. */
class OldAddressesTest {
    private static final int WAIT_MILLIS = 10_000;
    private static LiveServer live;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> { });
    }

    @AfterAll
    static void stop() {
        live.close();
    }

    private static void publish(String uid, String type, double lat, double lon, Instant time) {
        CotEvent e = CotEvent.create(uid, type, 600);
        e.time = time;
        e.lat = lat;
        e.lon = lon;
        e.detail.add("contact").attr("endpoint", "*:-1:stcp");
        live.server.broker.publish(new Message(e, null, Set.of("Blue")));
    }

    @Test
    void theLatestPositionsAreColoredBySide() throws Exception {
        Instant now = Instant.now();
        for (String side : List.of("f", "a", "h", "s", "j", "k", "n", "u")) {
            publish("KML-" + side, "a-" + side + "-G", 10, 20, now);
        }
        publish("KML-OLD", "a-f-G", 10, 20, now.minusSeconds(3600));
        publish("KML-EQUATOR", "a-f-A", 0, 20, now);
        publish("KML-GREENWICH", "a-f-A", 10, 0, now);
        publish("KML-NOWHERE", "a-f-A", 0, 0, now);
        CotEvent high = CotEvent.create("KML-HIGH", "a-f-S", 600);
        high.lat = 5;
        high.lon = 6;
        high.hae = 1234;
        high.detail.add("contact").attr("endpoint", "*:-1:stcp");
        live.server.broker.publish(new Message(high, null, Set.of("Blue")));
        String all = live.get(BLUE, "/Marti/LatestKML", "KML-OLD", "KML-EQUATOR", "KML-GREENWICH", "!KML-NOWHERE", "6.0,5.0,1234.0", "20.0,10.0,0");
        for (String[] each : new String[][] {{"f", "ffffff00"}, {"a", "ffffff00"}, {"h", "ff0000ff"}, {"s", "ff0000ff"}, {"j", "ff0000ff"}, {"k", "ff0000ff"}, {"n", "ff00ff00"}, {"u", "ff00ffff"}}) {
            String shown = all.substring(all.indexOf("<name>KML-" + each[0] + "<"));
            assertTrue(shown.indexOf("<color>" + each[1]) == shown.indexOf("<color>"), each[0] + " has the wrong color in " + shown.substring(0, 300));
        }
        live.get(BLUE, "/Marti/LatestKML?secago=600", "KML-f", "!KML-OLD");
        live.get(BLUE, "/Marti/LatestKML?cotType=a-h*,a-n", "KML-h", "KML-n", "!KML-f");
        live.get(RED, "/Marti/LatestKML", "!KML-");
        for (String bad : List.of("-1", "soon")) {
            live.expect(400, BLUE, "GET", "/Marti/LatestKML?secago=" + bad, null, "secago");
        }
    }

    // The uids that a search sends to a listener of the test.
    private static Set<String> found(String query) throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            listener.setSoTimeout(WAIT_MILLIS);
            live.expect(200, ADMIN, "GET", "/Marti/CotQueryServlet?hostName=127.0.0.1&port=" + listener.getLocalPort() + query, null);
            try (Socket s = listener.accept(); BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))) {
                String sent = in.lines().collect(Collectors.joining());
                return List.of("AREA-WEST", "AREA-MIDDLE", "AREA-EAST", "AREA-NORTH").stream().filter(uid -> sent.contains("uid=\"" + uid + "\"") || sent.contains("uid='" + uid + "'")).collect(Collectors.toSet());
            }
        }
    }

    @Test
    void historyIsSearchedByAreaAndType() throws Exception {
        Instant now = Instant.now();
        publish("AREA-WEST", "a-f-G", 10, -175, now);
        publish("AREA-MIDDLE", "a-h-G", 10, 0, now);
        publish("AREA-EAST", "a-f-G", 10, 175, now);
        publish("AREA-NORTH", "a-f-G", 60, 0, now);
        live.until(ADMIN, "/api/cot/history?uid=AREA-NORTH&xml=true", "AREA-NORTH");
        String box = "&searchArea=rectangle&rectangleTop=20&rectangleBottom=0";
        assertEquals(Set.of("AREA-MIDDLE"), found(box + "&rectangleLeft=-10&rectangleRight=10"));
        assertEquals(Set.of("AREA-WEST", "AREA-EAST"), found(box + "&rectangleLeft=170&rectangleRight=-170"), "a box across the date line");
        assertEquals(Set.of("AREA-NORTH"), found("&searchArea=rectangle&rectangleTop=70&rectangleBottom=50&rectangleLeft=-10&rectangleRight=10"));
        assertEquals(Set.of("AREA-MIDDLE"), found("&searchArea=circle&centerLatitude=10&centerLongitude=1&radius=200000"));
        assertEquals(Set.of("AREA-MIDDLE"), found("&uid=AREA-MIDDLE&maximumResults=-5"));
        assertEquals(Set.of(), found("&uid=AREA-MIDDLE&cotType=a-n"));
        assertTrue(found("&cotType=a-h&maximumResults=99999999").contains("AREA-MIDDLE"));
        for (String bad : List.of("hostName=&port=1", "hostName=127.0.0.1", "hostName=127.0.0.1&port=0", "hostName=127.0.0.1&port=70000")) {
            live.expect(400, ADMIN, "GET", "/Marti/CotQueryServlet?" + bad, null, "Invalid port number");
        }
        live.expect(400, ADMIN, "GET", "/Marti/CotQueryServlet?hostName=127.0.0.1&port=9&searchArea=rectangle&rectangleTop=high", null, "rectangleTop must be a number");
    }

    @Test
    void oneItemIsReadOnlyByThoseWhoMaySeeIt() throws Exception {
        publish("ITEM-1", "a-f-G", 10, 20, Instant.now());
        live.until(BLUE, "/Marti/GetCotData?uid=ITEM-1", "ITEM-1");
        live.until(ADMIN, "/api/cot/history?uid=ITEM-1&xml=true", "ITEM-1");
        live.expect(404, RED, "GET", "/Marti/GetCotData?cotId=ITEM-1", null);
        live.expect(404, BLUE, "GET", "/Marti/GetCotData?uid=NONE", null);
        live.expect(400, BLUE, "GET", "/Marti/GetCotData", null, "either uid or cotId");
        live.expect(200, ADMIN, "POST", "/Marti/DBAdmin?op=REINDEX", null, "Success");
        live.get(ADMIN, "/Marti/api/util/isLdapAdmin", "false");
        live.get(BLUE, "/Marti/api/util/isLdapAdmin", "false");
    }

    private static byte[] zip(String... namesAndTexts) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(out)) {
            for (int i = 0; i < namesAndTexts.length; i += 2) {
                z.putNextEntry(new ZipEntry(namesAndTexts[i]));
                z.write(namesAndTexts[i + 1].getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
        }
        return out.toByteArray();
    }

    /** A search returns at most 10,000 events, which must all be ones the caller may see. */
    @Test
    void busyGroupsDoNotHideTheEventsOfOthers() throws Exception {
        try (LiveServer busy = new LiveServer(c -> {
        })) {
            busy.server.history.record(new org.jtak.core.Message(org.jtak.cot.CotEvent.create("QUIET-1", "a-f-G", 60), null, java.util.Set.of("Red")));
            for (int i = 0; i < 10_001; i++) {
                busy.server.history.record(new org.jtak.core.Message(org.jtak.cot.CotEvent.create("BUSY-1", "a-f-G", 60), null, java.util.Set.of("Blue")));
            }
            busy.get(RED, "/Marti/api/cot/search/date", "QUIET-1", "!BUSY-1");
        }
    }

    @Test
    void logsSentAtTheSameTimeAreAllKept() throws Exception {
        int devices = 8;
        int each = 25;
        try (java.util.concurrent.ExecutorService uploads = java.util.concurrent.Executors.newFixedThreadPool(devices)) {
            List<java.util.concurrent.Callable<Void>> all = new java.util.ArrayList<>();
            for (int d = 0; d < devices; d++) {
                String uid = "CROWD-" + d;
                String[] namesAndTexts = new String[2 * each];
                for (int i = 0; i < each; i++) {
                    namesAndTexts[2 * i] = uid + "-" + i + ".log";
                    namesAndTexts[2 * i + 1] = "text";
                }
                all.add(() -> {
                    upload("uid=" + uid, zip(namesAndTexts));
                    return null;
                });
            }
            for (java.util.concurrent.Future<Void> done : uploads.invokeAll(all)) {
                done.get();
            }
        }
        for (int d = 0; d < devices; d++) {
            assertEquals(each, Json.objects(Json.parseObject("{\"logs\":" + live.get(ADMIN, "/Marti/ErrorLog?uid=CROWD-" + d) + "}"), "logs").size());
        }
    }

    /** Each log is below the limit, but together they are not. */
    @Test
    void logsThatUnpackToTooMuchAreRefused() throws Exception {
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(packed)) {
            byte[] megabyte = new byte[1 << 20];
            for (int log = 0; log < 5; log++) {
                zip.putNextEntry(new ZipEntry(log + ".log"));
                for (int i = 0; i < 14; i++) {
                    zip.write(megabyte);
                }
            }
        }
        java.net.http.HttpResponse<byte[]> answer = live.send(BLUE, "POST", "/Marti/ErrorLog?uid=BOMB", packed.toByteArray());
        assertEquals(413, answer.statusCode());
        live.get(ADMIN, "/Marti/ErrorLog?uid=BOMB", "!BOMB");
    }

    private static void upload(String query, byte[] log) throws Exception {
        assertEquals(200, live.send(BLUE, "POST", "/Marti/ErrorLog?" + query, log).statusCode());
    }

    // The text of the only log that a device sent.
    private static String onlyLog(String uid) throws Exception {
        long id = Json.num(Json.objects(Json.parseObject("{\"logs\":" + live.get(ADMIN, "/Marti/ErrorLog?uid=" + uid) + "}"), "logs").getFirst(), "id", 0);
        return live.get(ADMIN, "/api/client-logs/" + id);
    }

    @Test
    void logsAreKeptAsTheDeviceSentThem() throws Exception {
        for (String text : List.of("PK", "Paper", "app stopped at start", "the map crashed", "Fatal: no such file.", "Zm9v YmFy")) {
            String uid = "LOG-" + text.length();
            upload("uid=" + uid, text.getBytes(StandardCharsets.UTF_8));
            assertEquals(text, onlyLog(uid));
        }
        upload("uid=LOG-B64&callsign", Base64.getMimeEncoder().encode(zip("atak.log", "inside")));
        assertEquals("inside", onlyLog("LOG-B64"));
        upload("uid=LOG-URL", Base64.getUrlEncoder().encode(zip("atak.log", "inside too")));
        assertEquals("inside too", onlyLog("LOG-URL"));
        live.expect(400, BLUE, "POST", "/Marti/ErrorLog?uid=LOG-NONE", "", "contained no logs");
        live.expect(400, BLUE, "POST", "/Marti/ErrorLog", "text", "uid is required");
    }

    @Test
    void aZipOfLogsBecomesOneLogForEachFile() throws Exception {
        upload("uid=ZIP-1&callsign=Ann", zip("folder/", "", "MANIFEST/manifest.xml", "<x/>", "..\\up\\.hidden", "dots", "a/b c?.log", "spaced", "end/", ""));
        live.get(ADMIN, "/Marti/ErrorLog?uid=ZIP-1", "\"log.txt\"", "\"b_c_.log\"", "!manifest");
        byte[] all = live.send(ADMIN, "GET", "/Marti/ErrorLog?uid=ZIP-1&id=ALL", null).body();
        assertEquals(2, ServerTest.unzip(all).size());
        upload("uid=ZIP-ONE", zip("one.log", "one"));
        assertEquals(1, ServerTest.unzip(live.send(ADMIN, "GET", "/Marti/ErrorLog?uid=ZIP-ONE&id=ALL", null).body()).size(), "all logs come as a zip even when there is one");
        upload("uid=ZIP-EMPTY", zip("folder/", ""));
        live.get(ADMIN, "/Marti/ErrorLog?uid=ZIP-EMPTY", "\"log-");
        Path kept = live.dir.resolve("client-logs");
        try (var files = Files.list(kept)) {
            for (Path f : files.toList()) {
                Files.delete(f);
            }
        }
        long id = Json.num(Json.objects(Json.parseObject("{\"logs\":" + live.get(ADMIN, "/Marti/ErrorLog?uid=ZIP-ONE") + "}"), "logs").getFirst(), "id", 0);
        live.expect(404, ADMIN, "GET", "/api/client-logs/" + id, null, "log content missing");
        live.expect(404, ADMIN, "GET", "/api/client-logs/999999", null, "no such log");
    }

    private static String keys(int device) {
        return LiveServer.json("identityKey", "key-" + device, "deviceId", device);
    }

    @Test
    void keysOfADeviceAreKeptForItsAccount() throws Exception {
        String keys = "/Marti/api/signal/identity";
        for (int device : List.of(3, 1, 2)) {
            live.expect(200, BLUE, "POST", keys + "?clientUid=KEYS-1", keys(device));
        }
        live.get(BLUE, keys + "/metadata?clientUid=KEYS-1", "\"deviceId\":1");
        live.expect(403, RED, "POST", keys + "?clientUid=KEYS-1", keys(9));
        live.expect(403, NOBODY, "POST", keys + "?clientUid=KEYS-1", keys(9));
        live.expect(200, ADMIN, "POST", keys + "?clientUid=KEYS-1", keys(4));
        try (ServerTest.TakClient device = live.device(BLUE, "KEYS-2", "Keys")) {
            live.expect(403, RED, "POST", keys + "?clientUid=KEYS-2", keys(1));
            live.expect(200, BLUE, "POST", keys + "?clientUid=KEYS-2", keys(1));
            assertTrue(device.socket.isConnected());
        }
        live.expect(200, NOBODY, "POST", keys + "?clientUid=KEYS-3", keys(1));
        live.expect(200, RED, "POST", keys + "?clientUid=KEYS-3", keys(2));
        for (String bad : List.of("no json", "{}")) {
            live.expect(400, BLUE, "POST", keys + "?clientUid=KEYS-4", bad);
        }
        try (java.net.Socket open = new java.net.Socket("127.0.0.1", live.config.tcpPort)) {
            open.getOutputStream().write(ServerTest.sa("KEYS-5", "Open").replaceAll("<takv[^>]*/>", "").getBytes(StandardCharsets.UTF_8));
            live.until(ADMIN, "/Marti/api/subscription/KEYS-5", "\"takClient\":false");
            live.expect(200, RED, "POST", keys + "?clientUid=KEYS-5", keys(1));
        }
        live.expect(400, BLUE, "POST", keys, keys(1));
    }

    @Test
    void aConnectionIsShownToItsOwnGroupAndCanBeLimited() throws Exception {
        String one = "/Marti/api/subscription/";
        String filter = "<geospatialFilter><boundingBox minLatitude='1' minLongitude='1' maxLatitude='2' maxLongitude='2'/></geospatialFilter>";
        try (ServerTest.TakClient device = live.device(BLUE, "SUB-1", "Subbed")) {
            live.get(BLUE, one + "SUB-1", "\"takClient\":true", "\"ipAddress\":\"\"");
            live.get(ADMIN, one + "SUB-1", "127.0.0.1");
            live.expect(404, RED, "GET", one + "SUB-1", null);
            live.expect(404, ADMIN, "GET", one + "SUB-NONE", null);
            live.server.directory.putUser(BLUE, LiveServer.PASSWORD, false, List.of(), List.of("Blue"));
            live.get(BLUE, one + "SUB-1", "Subbed");
            String limits = "/Marti/api/subscriptions/SUB-1/filter";
            for (String good : List.of(filter, "<filter>" + filter + "</filter>")) {
                live.expect(200, ADMIN, "PUT", limits, good);
            }
            live.expect(400, ADMIN, "PUT", limits, "<filter/>", "no geospatialFilter");
            live.expect(200, ADMIN, "DELETE", limits, null);
            assertEquals(null, live.server.broker.byUid("SUB-1").geoFilter);
            assertTrue(device.socket.isConnected());
        } finally {
            live.server.directory.putUser(BLUE, LiveServer.PASSWORD, false, List.of("Blue"), List.of("Blue"));
        }
        live.expect(400, ADMIN, "POST", "/Marti/api/subscriptions/add", LiveServer.json("uid", "S", "xpath", "//event"), "xpath subscriptions are not supported");
        live.expect(400, ADMIN, "POST", "/Marti/api/subscriptions/add", LiveServer.json("uid", "S", "xpath", "*", "subport", "none"));
    }

    @Test
    void administratorsAreToldWhetherADirectoryIsUsed() throws Exception {
        String page = "/Marti/api/util/isLdapAdmin";
        live.get(ADMIN, page, "false");
        List<String> before = live.server.config().ldapUrls;
        live.server.config().ldapUrls = List.of("ldap://127.0.0.1:1");
        live.server.config().ldapUserBase = "dc=example";
        try {
            live.get(ADMIN, page, "true");
            live.get(BLUE, page, "false");
        } finally {
            live.server.config().ldapUrls = before;
            live.server.config().ldapUserBase = "";
        }
    }
}
