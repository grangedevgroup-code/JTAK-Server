package org.jtak;

import org.jtak.cot.CotEvent;
import org.jtak.http.Router;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

// Fills a server with one group's data and checks that no route or stream shows it to, or lets it be changed by,
// a user of another group or an anonymous caller.
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class GroupIsolationTest {
    private static final String SECRET = "QZSECRET";
    private static final String SA_UID = "QZID-SA";
    private static final String CALLSIGN = "QZIDCALL";
    private static final String POINT_UID = "QZID-POINT";
    private static final String MISSION = "QZIDMISSION";
    private static final String VIDEO_UID = "QZID-VIDEO";
    private static final String FILE_NAME = "QZIDFILE";
    private static final String BLUE_LAT = "12.3456789";
    private static final String SHARED_TEMPLATES = "exchecktemplates";
    private static final String SHARED_REPORTS = "citrap";
    private static final String BLUE = "qzidblue";
    private static final String BLUE_PASSWORD = "Blue-pass-2026";
    private static final String RED = "redone";
    private static final String RED_PASSWORD = "Red-pass-2026";
    private static final long READ_MILLIS = 1200;
    private static final long STREAM_WAIT_MILLIS = 3000;
    private static final int PARALLEL_REQUESTS = 32;
    private static final int MAX_URLS_PER_ROUTE = 24;
    private static final int MAX_REPLY_BYTES = 4 << 20;
    private static final List<String> OWN_ACCOUNT_PATHS = List.of("/api/me", "/api/account", "/api/login",
            "/api/logout", "/login", "/logout", "/api/register", "/register", "/api/password", "/oauth");
    private static final String KITCHEN_SINK = "uid=" + SA_UID + "&name=" + MISSION + "&missionName=" + MISSION
            + "&clientUid=" + SA_UID + "&callsign=" + CALLSIGN + "&keywords=QZ&keyword=QZ&search=QZ&q=QZ"
            + "&secago=864000&start=2000-01-01T00:00:00Z&end=2100-01-01T00:00:00Z&bbox=-180,-90,180,90"
            + "&type=a-f-G-U-C&group=Blue&groups=Blue&id=" + SA_UID;

    private static Path dir;
    private static Server server;
    private static int tcp;
    private static int tls;
    private static int http;
    private static int https;
    private static String redToken;
    private static ServerTest.TakClient blueStream;
    private static ServerTest.TakClient redStream;
    private static ServerTest.TakClient anonymousStream;
    private static final Map<String, ServerTest.WsClient> SOCKETS = new java.util.LinkedHashMap<>();
    private static final List<java.net.http.WebSocket> OPEN_SOCKETS = new ArrayList<>();
    private static String fileHash;
    private static String missionGuid;
    private static String templateUid;
    private static String templateHash;
    private static String checklistUid;
    private static String markerUid;
    private static final Set<String> identifiers = new LinkedHashSet<>();

    private record Reply(int status, String text) {
    }

    @BeforeAll
    static void start() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        dir = Files.createTempDirectory("jtak-isolation");
        tcp = ServerTest.freePort();
        tls = ServerTest.freePort();
        http = ServerTest.freePort();
        https = ServerTest.freePort();
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = tcp;
        c.udpPort = 0;
        c.tlsPort = tls;
        c.httpPort = http;
        c.httpsPort = https;
        c.enrollPort = 0;
        c.save(dir.resolve("config.json"));
        server = new Server(dir, "test");
        server.directory.putUser(BLUE, BLUE_PASSWORD, false, List.of("Blue"), List.of("Blue"));
        server.directory.putUser(RED, RED_PASSWORD, false, List.of("Red"), List.of("Red"));
        server.start();
        redToken = server.tokens.create(RED, "isolation", 1).token();
        redStream = tlsClient(RED);
        anonymousStream = new ServerTest.TakClient(new Socket("127.0.0.1", tcp));
        blueStream = tlsClient(BLUE);
        webSocket("red /takproto/1", "/takproto/1", red());
        webSocket("anonymous /takproto/1", "/takproto/1", null);
        webSocket("red /api/stream", "/api/stream", red());
        assertNotNull(redStream.next("t-x-takp-v", STREAM_WAIT_MILLIS));
        assertNotNull(blueStream.next("t-x-takp-v", STREAM_WAIT_MILLIS));
        seed();
    }

    // Opens a WebSocket stream on the plain HTTP port that collects every frame it receives.
    private static void webSocket(String label, String path, String authorization) throws Exception {
        ServerTest.WsClient l = new ServerTest.WsClient();
        java.net.http.WebSocket.Builder b = java.net.http.HttpClient.newHttpClient().newWebSocketBuilder();
        if (authorization != null) {
            b.header("Authorization", authorization);
        }
        OPEN_SOCKETS.add(b.buildAsync(java.net.URI.create("ws://127.0.0.1:" + http + path), l)
                .get(10, java.util.concurrent.TimeUnit.SECONDS));
        SOCKETS.put(label, l);
    }

    @AfterAll
    static void stop() throws IOException {
        for (java.net.http.WebSocket w : OPEN_SOCKETS) {
            w.abort();
        }
        for (ServerTest.TakClient t : new ServerTest.TakClient[] {blueStream, redStream, anonymousStream}) {
            if (t != null) {
                t.close();
            }
        }
        server.close();
    }

    private static ServerTest.TakClient tlsClient(String user) throws Exception {
        CertAuthority.Issued is = server.ca.issueClient(user, Duration.ofDays(1));
        SSLContext ctx = Tls.context(is.key(), new X509Certificate[] {is.cert()}, List.of(server.ca.cert()));
        SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket("127.0.0.1", tls);
        s.startHandshake();
        return new ServerTest.TakClient(s);
    }

    private static String auth(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    private static String blue() {
        return auth(BLUE, BLUE_PASSWORD);
    }

    // A token spares the thousands of requests made as this user a password check each.
    private static String red() {
        return "Bearer " + redToken;
    }

    @AfterEach
    void theTokenStillSignsIn() throws Exception {
        Reply me = send("GET", "/api/me", red(), null);
        assertTrue(me.text().contains(RED), "requests were no longer made as " + RED + " but got " + me.text());
    }

    // Puts one of each kind of Blue record on the server, each carrying marker text.
    private static void seed() throws Exception {
        CotEvent sa = CotEvent.create(SA_UID, "a-f-G-U-C", 3600);
        sa.lat = Double.parseDouble(BLUE_LAT);
        sa.lon = -65.4321;
        sa.detail.add("contact").attr("callsign", CALLSIGN).attr("endpoint", "*:-1:stcp");
        sa.detail.add("__group").attr("name", "Cyan").attr("role", "Team Member");
        sa.detail.add("remarks").text = SECRET + "-SA";
        blueStream.send(sa.toXmlString());
        CotEvent point = CotEvent.create(POINT_UID, "b-m-p-s-m", 3600);
        point.lat = 10;
        point.lon = 20;
        point.detail.add("contact").attr("callsign", SECRET + "-POINTNAME");
        point.detail.add("remarks").text = SECRET + "-POINT";
        blueStream.send(point.toXmlString());
        CotEvent chat = CotEvent.create("GeoChat." + SA_UID + ".All Chat Rooms.QZID-CHAT", "b-t-f", 3600);
        chat.detail.add("__chat").attr("chatroom", "All Chat Rooms").attr("id", "All Chat Rooms")
                .attr("senderCallsign", CALLSIGN);
        chat.detail.add("link").attr("uid", SA_UID).attr("type", "a-f-G-U-C").attr("relation", "p-p");
        chat.detail.add("remarks").text = SECRET + "-ALLCHAT";
        blueStream.send(chat.toXmlString());
        waitUntil(() -> server.history.latest(SA_UID) != null && server.history.latest(POINT_UID) != null,
                "Blue's position and point were not stored");

        expectOk(send("PUT", "/Marti/api/missions/" + MISSION + "?creatorUid=" + SA_UID + "&description=" + SECRET
                + "-DESC", blue(), null));
        Map<String, Object> mission = firstData(send("GET", "/Marti/api/missions/" + MISSION, blue(), null));
        missionGuid = Json.str(mission, "guid", "");
        assertTrue(!missionGuid.isEmpty(), "the mission has no guid");
        expectOk(send("POST", "/Marti/api/missions/logs/entries", blue(), "{\"missionNames\":[\"" + MISSION
                + "\"],\"content\":\"" + SECRET + "-LOG\",\"creatorUid\":\"" + SA_UID + "\"}"));
        fileHash = upload(SECRET + "-FILE contents");
        expectOk(send("PUT", "/Marti/api/missions/" + MISSION + "/contents?creatorUid=" + SA_UID, blue(),
                "{\"hashes\":[\"" + fileHash + "\"],\"uids\":[\"" + POINT_UID + "\"]}"));
        expectOk(send("POST", "/Marti/api/video", blue(), "{\"uuid\":\"" + VIDEO_UID + "\",\"alias\":\"" + SECRET
                + "-VIDEO\",\"feeds\":[{\"alias\":\"" + SECRET
                + "-FEED\",\"url\":\"rtsp://10.9.8.7:554/qzsecret\"}]}"));
        Reply marker = send("POST", "/api/markers", blue(),
                "{\"name\":\"" + SECRET + "-PIN\",\"lat\":11.5,\"lon\":21.5}");
        expectOk(marker);
        markerUid = marker.text().replaceFirst("(?s).*\"uid\":\"([^\"]+)\".*", "$1");
        expectOk(send("POST", "/api/chat", blue(), "{\"text\":\"" + SECRET + "-DASHCHAT\"}"));
        String csv = "Options,Task,Owner,Notes\nformat,type=ShortString|width=200,type=ShortString,\n,"
                + SECRET + "-TASK,Team 1,notes\n";
        Reply template = send("POST", "/Marti/api/excheck/template?clientUid=" + SA_UID + "&name=" + SECRET
                + "-TEMPLATE", blue(), csv);
        expectOk(template);
        templateUid = template.text().strip();
        templateHash = Json.str(server.files.get(templateUid), "hash", "");
        expectOk(send("PUT", "/Marti/api/missions/" + SHARED_TEMPLATES + "/subscription?uid=" + SA_UID, blue(), null));
        expectOk(send("PUT", "/Marti/api/missions/" + SHARED_TEMPLATES + "/contents?creatorUid=" + SA_UID, blue(),
                "{\"uids\":[\"" + SA_UID + "\"]}"));
        expectOk(send("PUT", "/Marti/api/missions/" + SHARED_REPORTS + "/subscription?uid=" + SA_UID, blue(), null));
        Reply started = send("POST", "/Marti/api/excheck/" + templateUid + "/start?clientUid=" + SA_UID + "&name="
                + SECRET + "-CHECKLIST", blue(), null);
        expectOk(started);
        checklistUid = ServerTest.between(started.text(), "<checklistDetails><uid>", "</uid>");
        expectOk(citrap());
        identifiers.addAll(List.of(SA_UID, CALLSIGN, POINT_UID, MISSION, VIDEO_UID, FILE_NAME, BLUE_LAT, BLUE,
                fileHash, missionGuid, templateUid, templateHash, checklistUid, markerUid));
    }

    private static Reply citrap() throws Exception {
        ByteArrayOutputStream zip = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(zip)) {
            z.putNextEntry(new ZipEntry("qz/report.xml"));
            z.write(("<report id=\"QZID-REPORT\" type=\"SPOT\" title=\"" + SECRET + "-REPORT\" userCallsign=\""
                    + CALLSIGN + "\" dateTime=\"2026-12-01T10:00:00Z\" location=\"POINT (-65.4 12.3)\" "
                    + "importance=\"HIGH\" userDescription=\"" + SECRET + "-REPORTTEXT\"/>")
                    .getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
        }
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http + "/Marti/api/citrap?clientUid="
                        + SA_UID)).POST(HttpRequest.BodyPublishers.ofByteArray(zip.toByteArray()))
                .header("Authorization", blue()).header("Content-Type", "application/zip").build();
        HttpResponse<String> r = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
        return new Reply(r.statusCode(), r.body());
    }

    // Uploads a file as Blue over mutual TLS and returns its hash.
    private static String upload(String text) throws Exception {
        byte[] content = text.getBytes(StandardCharsets.UTF_8);
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        CertAuthority.Issued is = server.ca.issueClient(BLUE, Duration.ofDays(1));
        SSLContext ctx = Tls.context(is.key(), new X509Certificate[] {is.cert()}, List.of(server.ca.cert()));
        HttpClient client = HttpClient.newBuilder().sslContext(ctx).build();
        String boundary = "QzBoundary";
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"assetfile\"; filename=\""
                + FILE_NAME + ".txt\"\r\nContent-Type: text/plain\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.writeBytes(content);
        body.writeBytes(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        HttpResponse<String> r = client.send(HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + https
                        + "/Marti/sync/missionupload?hash=" + hash + "&filename=" + FILE_NAME
                        + "&creatorUid=" + SA_UID))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        return hash;
    }

    private static Map<String, Object> firstData(Reply r) {
        expectOk(r);
        Object data = Json.parseObject(r.text()).get("data");
        Object first = data instanceof List<?> l && !l.isEmpty() ? l.getFirst() : data;
        assertTrue(first instanceof Map, "no data in " + r.text());
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) first;
        return m;
    }

    private static void expectOk(Reply r) {
        assertTrue(r.status() >= 200 && r.status() < 300, r.status() + " " + r.text());
    }

    private interface Check {
        boolean done() throws Exception;
    }

    private static void waitUntil(Check c, String failure) throws Exception {
        long end = System.currentTimeMillis() + STREAM_WAIT_MILLIS;
        while (!c.done()) {
            assertTrue(System.currentTimeMillis() < end, failure);
            Thread.sleep(50);
        }
    }

    // Sends one request on the plain HTTP port and reads the reply for a bounded time, so streams end too.
    private static Reply send(String method, String target, String authorization, String body) throws IOException {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", http), (int) READ_MILLIS);
            s.setTcpNoDelay(true);
            s.setSoTimeout(100);
            // Closing with a reset frees the port at once, since Windows runs out of ports during thousands of requests.
            s.setSoLinger(true, 0);
            byte[] payload = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            StringBuilder head = new StringBuilder(method + " " + target + " HTTP/1.1\r\nHost: 127.0.0.1:" + http
                    + "\r\nConnection: close\r\n");
            if (authorization != null) {
                head.append("Authorization: ").append(authorization).append("\r\n");
            }
            if (body != null || !method.equals("GET")) {
                head.append("Content-Type: application/json\r\nContent-Length: ").append(payload.length).append("\r\n");
            }
            head.append("\r\n");
            ByteArrayOutputStream request = new ByteArrayOutputStream();
            request.writeBytes(head.toString().getBytes(StandardCharsets.UTF_8));
            request.writeBytes(payload);
            OutputStream out = s.getOutputStream();
            out.write(request.toByteArray());
            out.flush();
            ByteArrayOutputStream got = new ByteArrayOutputStream();
            InputStream in = s.getInputStream();
            long end = System.nanoTime() + Duration.ofMillis(READ_MILLIS).toNanos();
            byte[] buf = new byte[16384];
            while (System.nanoTime() < end && got.size() < MAX_REPLY_BYTES) {
                try {
                    int n = in.read(buf);
                    if (n < 0) {
                        break;
                    }
                    got.write(buf, 0, n);
                    if (complete(got.toByteArray())) {
                        break;
                    }
                } catch (SocketTimeoutException e) {
                    continue;
                }
            }
            return parse(got.toByteArray());
        }
    }

    // True once a reply holds its whole body, as its length header or final chunk says.
    private static boolean complete(byte[] raw) {
        String all = new String(raw, StandardCharsets.ISO_8859_1);
        int split = all.indexOf("\r\n\r\n");
        if (split < 0) {
            return false;
        }
        String head = all.substring(0, split).toLowerCase(java.util.Locale.ROOT);
        java.util.regex.Matcher length = java.util.regex.Pattern.compile("\r\ncontent-length: *(\\d+)").matcher(head);
        if (length.find()) {
            return raw.length - split - 4 >= number(length.group(1), Long.MAX_VALUE);
        }
        return head.contains("\r\ntransfer-encoding: chunked") && all.endsWith("\r\n0\r\n\r\n");
    }

    // The number this text holds, or the fallback when it holds no number that fits in a long.
    private static long number(String text, long fallback) {
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static Reply parse(byte[] raw) {
        String all = new String(raw, StandardCharsets.ISO_8859_1);
        int status = all.startsWith("HTTP/1.1 ") && all.length() >= 12 ? (int) number(all.substring(9, 12), 0) : 0;
        int split = all.indexOf("\r\n\r\n");
        byte[] body = split < 0 ? new byte[0] : java.util.Arrays.copyOfRange(raw, split + 4, raw.length);
        return new Reply(status, new String(body, StandardCharsets.UTF_8) + unzipped(body));
    }

    // The text of every entry when a reply body holds a zip archive, so markers inside archives are seen too.
    private static String unzipped(byte[] body) {
        int start = indexOf(body, new byte[] {'P', 'K', 3, 4});
        if (start < 0) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(body, start, body.length - start))) {
            for (ZipEntry e = z.getNextEntry(); e != null; e = z.getNextEntry()) {
                text.append('\n').append(e.getName()).append('\n')
                        .append(new String(z.readAllBytes(), StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            text.append("\nunreadable zip: ").append(e.getMessage());
        }
        return text.toString();
    }

    private static int indexOf(byte[] data, byte[] want) {
        for (int k = 0; k + want.length <= data.length; k++) {
            if (java.util.Arrays.equals(data, k, k + want.length, want, 0, want.length)) {
                return k;
            }
        }
        return -1;
    }

    // What Blue's records reveal in a reply that the request itself did not name, or null when nothing.
    private static String exposure(String target, String text) {
        if (text.contains(SECRET)) {
            int at = text.indexOf(SECRET);
            return "marker text " + text.substring(at, Math.min(text.length(), at + 24));
        }
        for (String id : identifiers) {
            if (text.contains(id) && !target.contains(id)) {
                return "identifier " + id;
            }
        }
        return null;
    }

    // Path values to try for a route parameter, chosen by its name.
    private static List<String> values(String param) {
        String p = param.replace("{", "").replace("}", "").replace("*", "").toLowerCase(java.util.Locale.ROOT);
        if (p.contains("guid")) {
            return List.of(missionGuid);
        }
        if (p.contains("hash")) {
            return List.of(fileHash, templateHash);
        }
        if (p.contains("template")) {
            return List.of(templateUid);
        }
        if (p.contains("checklist") || p.contains("task")) {
            return List.of(checklistUid);
        }
        if (p.contains("mission") || p.equals("name") || p.equals("childname") || p.equals("parentname")
                || p.equals("path")) {
            return List.of(MISSION, FILE_NAME, VIDEO_UID, SHARED_TEMPLATES, SHARED_REPORTS);
        }
        if (p.equals("username") || p.equals("invitee")) {
            return List.of(BLUE);
        }
        if (p.contains("group")) {
            return List.of("Blue");
        }
        if (p.contains("file")) {
            return List.of(FILE_NAME, fileHash);
        }
        if (p.contains("uid") || p.contains("id") || p.equals("key") || p.equals("rest")) {
            return List.of(SA_UID, POINT_UID, VIDEO_UID, markerUid, checklistUid, "QZID-REPORT");
        }
        if (p.contains("type")) {
            return List.of("a-f-G-U-C");
        }
        return List.of("x");
    }

    private static List<String> expand(String pattern) {
        List<String> urls = new ArrayList<>(List.of(""));
        for (String seg : pattern.substring(1).split("/", -1)) {
            List<String> choices = seg.startsWith("{") ? values(seg) : List.of(seg);
            List<String> next = new ArrayList<>();
            for (String u : urls) {
                for (String c : choices) {
                    if (next.size() < MAX_URLS_PER_ROUTE) {
                        next.add(u + "/" + c);
                    }
                }
            }
            urls = next;
        }
        return urls;
    }

    // Every method and path pattern to try: JTAK's own routes and the official TAK Server operations.
    private static List<String[]> operations() throws IOException {
        Set<String> seen = new TreeSet<>();
        for (Router.Route r : server.api().router().routes()) {
            seen.add(r.method() + " " + r.pattern() + " " + r.access());
        }
        try (InputStream in = GroupIsolationTest.class.getResourceAsStream("/official-operations.txt")) {
            assertNotNull(in, "the official operation list is missing");
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (!line.isBlank()) {
                    seen.add(line.strip() + " official");
                }
            }
        }
        List<String[]> out = new ArrayList<>();
        for (String s : seen) {
            out.add(s.split(" ", 3));
        }
        return out;
    }

    private static Map<String, String> callers() {
        Map<String, String> callers = new LinkedHashMap<>();
        callers.put("red user", red());
        callers.put("anonymous", null);
        return callers;
    }

    @Test
    @Order(1)
    void noRouteShowsBlueRecordsToAnotherGroupOrAnonymousCallers() throws Exception {
        List<String> targets = new ArrayList<>();
        for (String[] op : operations()) {
            boolean read = op[0].equals("GET") || op[0].equals("*");
            if (!read || op[2].equals(org.jtak.api.Api.ADMIN)) {
                continue;
            }
            for (String url : expand(op[1])) {
                targets.add(url);
                targets.add(url + (url.contains("?") ? "&" : "?") + KITCHEN_SINK);
            }
        }
        List<String> findings = new java.util.concurrent.CopyOnWriteArrayList<>();
        Semaphore slots = new Semaphore(PARALLEL_REQUESTS);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> jobs = new ArrayList<>();
            for (String target : new LinkedHashSet<>(targets)) {
                for (Map.Entry<String, String> caller : callers().entrySet()) {
                    jobs.add(pool.submit(() -> {
                        slots.acquire();
                        try {
                            Reply r = send("GET", target, caller.getValue(), null);
                            String seen = r.status() < 300 || r.status() >= 400 ? exposure(target, r.text()) : null;
                            if (seen != null) {
                                findings.add(caller.getKey() + " GET " + target + " -> " + r.status() + " " + seen);
                            }
                        } finally {
                            slots.release();
                        }
                        return null;
                    }));
                }
            }
            for (Future<?> f : jobs) {
                f.get();
            }
        }
        assertEquals(List.of(), new TreeSet<>(findings).stream().toList());
    }

    @Test
    @Order(2)
    void streamsDoNotDeliverBlueTrafficToOthers() throws Exception {
        List<String> seen = new ArrayList<>();
        for (Map.Entry<String, ServerTest.TakClient> c : Map.of("red", redStream, "anonymous", anonymousStream)
                .entrySet()) {
            long end = System.currentTimeMillis() + STREAM_WAIT_MILLIS;
            while (System.currentTimeMillis() < end) {
                CotEvent e = c.getValue().events.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (e != null && e.toXmlString().contains("QZ")) {
                    seen.add(c.getKey() + " got " + e.type + " " + e.uid);
                }
            }
        }
        redStream.send(CotEvent.create("CONTROL-RED", "a-f-G-U-C", 60).toXmlString());
        anonymousStream.send(CotEvent.create("CONTROL-ANON", "a-f-G-U-C", 60).toXmlString());
        for (Map.Entry<String, ServerTest.WsClient> w : SOCKETS.entrySet()) {
            String control = w.getKey().startsWith("red") ? "CONTROL-RED" : "CONTROL-ANON";
            boolean live = false;
            Object f;
            while ((f = w.getValue().got.poll(1000, java.util.concurrent.TimeUnit.MILLISECONDS)) != null) {
                String text = f instanceof byte[] b ? new String(b, StandardCharsets.ISO_8859_1) : f.toString();
                live |= text.contains(control);
                if (text.contains(SECRET) || text.contains("QZID")) {
                    seen.add(w.getKey() + " got " + text.substring(0, Math.min(200, text.length())));
                }
            }
            assertTrue(live, w.getKey() + " never received " + control + ", so it proves nothing about isolation");
        }
        assertEquals(List.of(), seen);
    }

    @Test
    @Order(3)
    void administratorRoutesRefuseOtherUsersAndAnonymousCallers() throws Exception {
        List<String> findings = new ArrayList<>();
        for (Router.Route r : server.api().router().routes()) {
            if (!r.access().equals(org.jtak.api.Api.ADMIN)) {
                continue;
            }
            String method = r.method().equals("*") ? "GET" : r.method();
            String target = expand(r.pattern()).getFirst();
            int asRed = send(method, target, red(), method.equals("GET") ? null : "{}").status();
            int asAnonymous = send(method, target, null, method.equals("GET") ? null : "{}").status();
            if (asRed != 403 || asAnonymous != 401) {
                findings.add(method + " " + r.pattern() + " red " + asRed + " anonymous " + asAnonymous);
            }
        }
        assertEquals(List.of(), findings);
    }

    // Everything Blue owns, read straight from the server's stores, to compare before and after other callers act.
    private static String blueState() throws Exception {
        StringBuilder s = new StringBuilder();
        s.append("mission ").append(Json.write(server.missions.get(MISSION))).append('\n');
        s.append("checklist ").append(Json.write(server.missions.get(checklistUid))).append('\n');
        for (String key : List.of(fileHash, templateUid, checklistUid)) {
            s.append("file ").append(key).append(' ').append(Json.write(server.files.get(key))).append('\n');
        }
        s.append("file bytes ").append(server.files.exists(fileHash)).append('\n');
        Map<String, Object> shared = server.missions.get(SHARED_TEMPLATES);
        s.append("shared template ").append(sharedEntry(shared, "contents", templateUid)).append('\n');
        s.append("shared subscription ").append(shared != null && Json.write(shared.get("subs")).contains(SA_UID))
                .append('\n');
        s.append("shared item ").append(sharedEntry(shared, "items", SA_UID)).append('\n');
        s.append("video ").append(Json.write(server.videoConnections.get(VIDEO_UID))).append('\n');
        s.append("report ").append(Json.write(server.store("citrap.jsonl").get("QZID-REPORT"))).append('\n');
        for (String uid : List.of(SA_UID, POINT_UID, markerUid)) {
            org.jtak.store.History.Entry e = server.history.latest(uid);
            s.append(uid).append(' ').append(e == null ? "gone" : e.groups() + " " + e.event().toXmlString())
                    .append('\n');
        }
        org.jtak.auth.Directory.User u = server.directory.user(BLUE);
        s.append("user ").append(u == null ? "gone" : u.inGroups() + " " + u.outGroups() + " " + u.disabled()
                + " " + u.hash()).append('\n');
        return s.toString();
    }

    private static boolean ownAccount(String pattern) {
        return OWN_ACCOUNT_PATHS.stream().anyMatch(pattern::startsWith);
    }

    @Test
    @Order(4)
    @org.junit.jupiter.api.Timeout(value = 10, unit = java.util.concurrent.TimeUnit.MINUTES)
    void noRouteLetsAnotherGroupOrAnonymousCallersChangeBlueRecords() throws Exception {
        String before = blueState();
        List<String> findings = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (String[] op : operations()) {
                boolean write = op[0].equals("PUT") || op[0].equals("POST") || op[0].equals("DELETE")
                        || op[0].equals("PATCH") || op[0].equals("*");
                if (!write || op[2].equals(org.jtak.api.Api.ADMIN) || ownAccount(op[1])) {
                    continue;
                }
                List<String> methods = op[0].equals("*") ? List.of("PUT", "POST", "DELETE") : List.of(op[0]);
                Semaphore slots = new Semaphore(PARALLEL_REQUESTS);
                List<Future<?>> jobs = new ArrayList<>();
                for (String url : expand(op[1])) {
                    for (String target : List.of(url, url + (url.contains("?") ? "&" : "?") + KITCHEN_SINK
                            + "&creatorUid=" + SA_UID + "&hash=" + fileHash)) {
                        for (String caller : callers().values()) {
                            for (String method : methods) {
                                jobs.add(pool.submit(() -> {
                                    slots.acquire();
                                    try {
                                        return send(method, target, caller, "{}");
                                    } finally {
                                        slots.release();
                                    }
                                }));
                            }
                        }
                    }
                }
                for (Future<?> j : jobs) {
                    j.get();
                }
                String after = blueState();
                if (!after.equals(before)) {
                    findings.add(op[0] + " " + op[1] + "\n" + difference(before, after));
                    before = after;
                }
            }
        }
        assertEquals(List.of(), findings);
    }

    @Test
    @Order(5)
    void uploadsNeverReplaceAnotherUsersFileOrClaimAnotherGroup() throws Exception {
        String blueRecord = Json.write(server.files.get(fileHash));
        Reply sameBytes = send("POST", "/Marti/sync/missionupload?hash=" + fileHash + "&filename=red", red(),
                SECRET + "-FILE contents");
        assertEquals(200, sameBytes.status(), sameBytes.text());
        String redUid = sameBytes.text().substring(sameBytes.text().indexOf("hash=") + "hash=".length()).strip();
        assertNotEquals(fileHash, redUid, "red's upload took the uid of Blue's file");
        assertEquals(blueRecord, Json.write(server.files.get(fileHash)), "red's upload replaced Blue's file record");
        assertEquals(RED, Json.str(server.files.get(redUid), "submitter", ""));
        assertEquals(List.of("Red"), Json.strings(server.files.get(redUid), "groups"));

        Reply found = send("GET", "/Marti/sync/missionquery?hash=" + fileHash, red(), null);
        assertEquals(200, found.status(), found.text());
        assertTrue(found.text().strip().endsWith("hash=" + redUid), "red's query found " + found.text());
        assertEquals(200, send("GET", "/Marti/sync/content?hash=" + fileHash, blue(), null).status());

        Reply sameUid = send("POST", "/Marti/sync/upload?uid=" + fileHash + "&name=red2", red(), "red bytes");
        assertEquals(200, sameUid.status(), sameUid.text());
        assertEquals(blueRecord, Json.write(server.files.get(fileHash)), "red's upload replaced Blue's file by uid");

        Reply claimed = send("POST", "/Marti/sync/missionupload?filename=red3&groups=Blue", red(), "red bytes 3");
        assertEquals(403, claimed.status(), claimed.text());
        Reply own = send("POST", "/Marti/sync/missionupload?filename=red4&groups=Red", red(), "red bytes 4");
        assertEquals(200, own.status(), own.text());
    }

    // Sends a request over mutual TLS as this user, with an optional extra authorization header.
    private static HttpResponse<String> mtls(String user, String method, String path, String authorization)
            throws Exception {
        CertAuthority.Issued is = server.ca.issueClient(user, Duration.ofDays(1));
        SSLContext ctx = Tls.context(is.key(), new X509Certificate[] {is.cert()}, List.of(server.ca.cert()));
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + https + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (authorization != null) {
            b.header("Authorization", authorization);
        }
        return HttpClient.newBuilder().sslContext(ctx).build().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    @Order(6)
    void aMissionTokenCountsOnlyInItsOwnMissionAndOnlyForItsOwnSubscriber() throws Exception {
        String teammate = "qzidbluetwo";
        server.directory.putUser(teammate, "Blue-two-2026", false, List.of("Blue"), List.of("Blue"));
        String teammateAuth = auth(teammate, "Blue-two-2026");
        assertEquals(200, send("GET", "/Marti/api/missions/" + MISSION, teammateAuth, null).status(),
                "a Blue teammate should see Blue's mission");
        assertEquals(404, send("GET", "/Marti/api/missions/" + MISSION + "/subscription?uid=" + SA_UID, teammateAuth,
                null).status(), "a teammate read the owner's subscription and its token");
        assertEquals(404, send("DELETE", "/Marti/api/missions/" + MISSION + "/subscription?uid=" + SA_UID, teammateAuth,
                null).status(), "a teammate removed the owner's subscription");
        assertTrue(Json.write(server.missions.get(MISSION).get("subs")).contains(SA_UID));

        expectOk(send("PUT", "/Marti/api/missions/QZTWO?creatorUid=QZID-TWO", teammateAuth, null));
        Reply own = send("PUT", "/Marti/api/missions/QZTWO/subscription?uid=" + SA_UID, teammateAuth, null);
        expectOk(own);
        String token = Json.str(Json.obj(Json.parseObject(own.text()), "data"), "token", "");
        assertTrue(!token.isEmpty(), own.text());
        HttpResponse<String> role = mtls(teammate, "GET", "/Marti/api/missions/" + MISSION + "/role",
                "Bearer " + token);
        assertEquals(200, role.statusCode(), role.body());
        assertTrue(!role.body().contains("MISSION_OWNER"), "a token made for another mission gave owner rights: "
                + role.body());
        HttpResponse<String> ownRole = mtls(BLUE, "GET", "/Marti/api/missions/" + MISSION + "/role?clientUid="
                + SA_UID, null);
        assertTrue(ownRole.body().contains("MISSION_OWNER"), "the owner lost owner rights: " + ownRole.body());

        String device = "QZ-ANON-DEVICE";
        expectOk(send("PUT", "/Marti/api/missions/" + SHARED_TEMPLATES + "/subscription?uid=" + device, null, null));
        assertEquals(200, send("DELETE", "/Marti/api/missions/" + SHARED_TEMPLATES + "/subscription?uid=" + device
                + "&disconnectOnly=false", null, null).status(), "an anonymous device could not end its subscription");
        assertTrue(!Json.write(server.missions.get(SHARED_TEMPLATES).get("subs")).contains(device));
    }

    @Test
    @Order(7)
    void contactListsShowOnlyContactsWhoseReportsReachTheViewer() throws Exception {
        server.directory.putUser("qzsendsonly", "Sends-only-2026", false, List.of("Blue"), List.of("Other"));
        server.directory.putUser("qzreadsonly", "Reads-only-2026", false, List.of("Other"), List.of("Blue"));
        for (String path : List.of("/Marti/api/clientEndPoints", "/Marti/api/contacts/all")) {
            Reply sender = send("GET", path, auth("qzsendsonly", "Sends-only-2026"), null);
            assertEquals(200, sender.status(), sender.text());
            assertTrue(!sender.text().contains(SA_UID),
                    path + " showed Blue's contact to a user who only sends to Blue");
            Reply reader = send("GET", path, auth("qzreadsonly", "Reads-only-2026"), null);
            assertTrue(reader.text().contains(SA_UID), path + " hid Blue's contact from a user who reads Blue");
        }
    }

    private static String roleOf(String user, String password, String uid) throws Exception {
        Reply r = send("GET", "/Marti/api/missions/" + MISSION + "/role?clientUid=" + uid, auth(user, password), null);
        return r.status() + " " + r.text();
    }

    @Test
    @Order(8)
    void namingAnotherUsersDeviceGrantsNoneOfItsRights() throws Exception {
        String mate = "qzidmate";
        String matePass = "Blue-mate-2026";
        String other = "qzidother";
        String otherPass = "Blue-other-2026";
        server.directory.putUser(mate, matePass, false, List.of("Blue"), List.of("Blue"));
        server.directory.putUser(other, otherPass, false, List.of("Blue"), List.of("Blue"));
        String description = Json.str(server.missions.get(MISSION), "description", "");

        Reply edit = send("PUT", "/Marti/api/missions/" + MISSION + "?creatorUid=" + SA_UID + "&description=changed",
                auth(mate, matePass), null);
        assertEquals(403, edit.status(), "a teammate edited the mission by naming the owner's device: " + edit.text());
        assertEquals(description, Json.str(server.missions.get(MISSION), "description", ""));

        Reply joined = send("PUT", "/Marti/api/missions/" + MISSION + "/subscription?uid=" + SA_UID,
                auth(mate, matePass), null);
        expectOk(joined);
        assertTrue(!joined.text().contains("MISSION_OWNER"), "subscribing the owner's device gave owner rights");
        String token = Json.str(Json.obj(Json.parseObject(joined.text()), "data"), "token", "");
        HttpResponse<String> withToken = mtls(mate, "GET", "/Marti/api/missions/" + MISSION + "/role?clientUid="
                + SA_UID, "Bearer " + token);
        assertTrue(!withToken.body().contains("MISSION_OWNER"), "the teammate's token counted as the owner's");
        assertTrue(mtls(BLUE, "GET", "/Marti/api/missions/" + MISSION + "/role?clientUid=" + SA_UID, null).body()
                .contains("MISSION_OWNER"), "the owner lost owner rights when a teammate named the same device");

        expectOk(send("PUT", "/Marti/api/missions/QZLOCKED?creatorUid=" + SA_UID + "&password=Locked-2026", blue(),
                null));
        assertEquals(401, send("PUT", "/Marti/api/missions/QZLOCKED/subscription?uid=" + SA_UID, auth(mate, matePass),
                null).status(), "naming a subscribed device skipped the mission password");

        ServerTest.TakClient mateDevice = tlsClient(mate);
        assertNotNull(mateDevice.next("t-x-takp-v", STREAM_WAIT_MILLIS));
        CotEvent sa = CotEvent.create("QZ-MATE-DEVICE", "a-f-G-U-C", 3600);
        sa.detail.add("contact").attr("callsign", "QZMATE").attr("endpoint", "*:-1:stcp");
        mateDevice.send(sa.toXmlString());
        waitUntil(() -> server.broker.byUid("QZ-MATE-DEVICE") != null, "the teammate's device did not connect");
        expectOk(send("PUT", "/Marti/api/missions/" + MISSION + "/role?clientUid=QZ-MATE-DEVICE&role=MISSION_OWNER"
                + "&creatorUid=" + SA_UID, blue(), null));
        Reply taken = send("PUT", "/Marti/api/missions/" + MISSION + "/subscription?uid=QZ-MATE-DEVICE",
                auth(other, otherPass), null);
        expectOk(taken);
        assertTrue(!taken.text().contains("MISSION_OWNER"), "another user took the role given to the mate's device");
        Reply given = send("PUT", "/Marti/api/missions/" + MISSION + "/subscription?uid=QZ-MATE-DEVICE",
                auth(mate, matePass), null);
        assertTrue(given.text().contains("MISSION_OWNER"),
                "the device's own user did not get its role: " + given.text());
        String listed = send("GET", "/Marti/api/missions/" + MISSION + "/subscriptions", blue(), null).text();
        assertEquals(1, listed.split("QZ-MATE-DEVICE", -1).length - 1, "a device with two users was listed twice");
        String contacts = send("GET", "/Marti/api/missions/" + MISSION + "/contacts", blue(), null).text();
        assertEquals(1, contacts.split("\"uid\":\"QZ-MATE-DEVICE\"", -1).length - 1,
                "a device with two users was listed twice among contacts: " + contacts);
        mateDevice.close();

        server.missions.update(MISSION, x -> org.jtak.core.Missions.list(x, "subs").add(Json.map("clientUid",
                "QZ-LEGACY", "username", "", "role", "MISSION_OWNER", "created", "2026-01-01T00:00:00Z")));
        assertTrue(!roleOf(other, otherPass, "QZ-LEGACY").contains("MISSION_OWNER"),
                "naming an unclaimed device gave its role");

        Reply made = send("PUT", "/Marti/api/missions/QZANONLOCKED?creatorUid=QZ-ANON-A&password=Anon-2026",
                null, null);
        expectOk(made);
        assertEquals(401, send("PUT", "/Marti/api/missions/QZANONLOCKED/subscription?uid=QZ-ANON-A", null, null)
                .status(), "an anonymous caller skipped the password by naming an anonymous subscriber's device");
        java.util.regex.Matcher creatorToken =
                java.util.regex.Pattern.compile("\"token\":\"([^\"]+)\"").matcher(made.text());
        assertTrue(creatorToken.find(), "creating the mission returned no token: " + made.text());
        expectOk(send("PUT", "/Marti/api/missions/QZANONLOCKED/subscription?uid=QZ-ANON-A",
                "Bearer " + creatorToken.group(1), null));

        assertEquals(403, send("PUT", "/Marti/api/missions/QZNOSUCH?creatorUid=" + SA_UID + "&group=QzNoSuchGroup",
                blue(), null).status(), "a mission was made in a group its maker is not in");
        server.directory.putUser("qzadmin", "Admin-qz-2026", true, List.of("Blue"), List.of("Blue"));
        assertEquals(404, send("PUT", "/Marti/api/missions/QZNOSUCH?creatorUid=" + SA_UID + "&group=QzNoSuchGroup",
                auth("qzadmin", "Admin-qz-2026"), null).status(),
                "an admin made a mission in a group that does not exist");
        server.directory.deleteUser("qzadmin");
    }

    @Test
    @Order(9)
    void sharedContainersKeepOtherGroupsEntries() throws Exception {
        server.missions.update(SHARED_REPORTS, x -> {
            x.put("tool", "public");
            x.put("groups", new ArrayList<>(List.of("Blue")));
        });
        for (Map.Entry<String, String> caller : callers().entrySet()) {
            Reply joined = send("PUT", "/Marti/api/missions/" + SHARED_REPORTS + "/subscription?uid=QZ-JOIN-"
                    + caller.getKey().replace(' ', '-'), caller.getValue(), null);
            assertTrue(joined.status() / 100 == 2, caller.getKey() + " could not join the shared report container: "
                    + joined.status() + " " + joined.text());
        }
        assertEquals("citrap", server.missions.get(SHARED_REPORTS).get("tool"),
                "the shared report container would federate");
        String before = blueState();
        List<String> changed = new ArrayList<>();
        for (Map.Entry<String, String> caller : callers().entrySet()) {
            String who = caller.getKey().equals("anonymous") ? "QZ-ANON-DEVICE" : "QZ-RED-DEVICE";
            for (String container : List.of(SHARED_TEMPLATES, SHARED_REPORTS)) {
                send("PUT", "/Marti/api/missions/" + container + "/subscription?uid=" + who, caller.getValue(), null);
                for (String query : List.of("hash=" + templateHash, "hash=" + templateUid, "uid=" + templateUid,
                        "uid=QZID-REPORT", "uid=" + SA_UID)) {
                    String target = "/Marti/api/missions/" + container + "/contents?" + query + "&creatorUid=" + who;
                    send("DELETE", target, caller.getValue(), null);
                    String after = blueState();
                    if (!after.equals(before)) {
                        changed.add(caller.getKey() + " DELETE " + target + "\n" + difference(before, after));
                        before = after;
                    }
                }
            }
        }
        server.directory.putUser("qzmate", "Mate-qz-2026", false, List.of("Blue"), List.of("Blue"));
        try {
            String mate = auth("qzmate", "Mate-qz-2026");
            send("PUT", "/Marti/api/missions/" + SHARED_TEMPLATES + "/subscription?uid=QZ-MATE-DEVICE", mate, null);
            Reply removal = send("DELETE", "/Marti/api/missions/" + SHARED_TEMPLATES + "/contents?hash=" + templateHash
                    + "&creatorUid=QZ-MATE-DEVICE", mate, null);
            assertEquals(403, removal.status(), "a teammate removed a template it did not submit: " + removal.text());
            Reply tagged = send("PUT", "/Marti/api/missions/" + SHARED_TEMPLATES + "/content/" + templateHash
                    + "/keywords?creatorUid=QZ-MATE-DEVICE", mate, "[\"QZMATE\"]");
            assertEquals(403, tagged.status(), "a teammate changed a template it did not submit: " + tagged.text());
            assertEquals(before, blueState());
        } finally {
            server.directory.deleteUser("qzmate");
        }
        assertEquals(List.of(), changed);
    }

    // One entry of a shared container as stored, keywords included, or "none" when it is gone.
    private static String sharedEntry(Map<String, Object> container, String list, String uid) {
        if (container == null) {
            return "none";
        }
        Map<String, Object> e = org.jtak.core.Missions.find(org.jtak.core.Missions.list(container, list), "uid", uid);
        return e == null ? "none" : Json.write(e);
    }

    private static String difference(String before, String after) {
        List<String> was = List.of(before.split("\n"));
        List<String> now = List.of(after.split("\n"));
        StringBuilder d = new StringBuilder();
        for (int k = 0; k < Math.max(was.size(), now.size()); k++) {
            String a = k < was.size() ? was.get(k) : "";
            String b = k < now.size() ? now.get(k) : "";
            if (!a.equals(b)) {
                d.append("   was ").append(a).append("\n   now ").append(b).append('\n');
            }
        }
        return d.toString();
    }
}
