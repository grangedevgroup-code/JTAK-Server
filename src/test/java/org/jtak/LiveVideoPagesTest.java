package org.jtak;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jtak.media.FakeCamera;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.PASSWORD;
import static org.jtak.LiveServer.RED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Live streams and recordings as the dashboard and other users see them. */
class LiveVideoPagesTest {
    private static final String OFF = "[{\"name\":\"Blue\",\"direction\":\"IN\",\"active\":false},{\"name\":\"Blue\",\"direction\":\"OUT\",\"active\":false}]";
    private static LiveServer live;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> {
            try {
                c.video.putAll(Json.map("enabled", true, "rtspPort", ServerTest.freePort(), "rtpPort", 0, "rtmpPort", 0));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    @AfterAll
    static void stop() {
        live.close();
    }

    @Test
    void aStreamFromSomeoneWithChannelsOffStaysInTheirGroup() throws Exception {
        live.addUser("quiet", false, "Blue");
        live.expect(200, "quiet", "PUT", "/Marti/api/groups/active?clientUid=Q-1", OFF);
        try (TestCamera camera = new TestCamera(live, "quiet", "quiet/cam", "H264")) {
            camera.film();
            live.until(BLUE, "/api/video/streams", "quiet/cam");
            for (String page : List.of("/api/video/streams", "/Marti/vcm", "/Marti/api/video", "/api/video")) {
                live.get(BLUE, page, "quiet/cam");
                live.get(RED, page, "!quiet/cam");
            }
            live.expect(404, RED, "GET", "/api/video/live/quiet/cam/index.m3u8", null, "no live stream");
        }
    }

    @Test
    void browsersPlayAndAdministratorsRecordAStream() throws Exception {
        String page = "/api/video/live/yard/cam/";
        try (TestCamera camera = new TestCamera(live, BLUE, "yard/cam", "H264")) {
            camera.film();
            live.until(BLUE, "/api/video/streams", "yard/cam");
            String playlist = live.expect(200, BLUE, "GET", page + "index.m3u8", null, "#EXTM3U", "init.mp4");
            Matcher segment = Pattern.compile("seg\\d+\\.m4s").matcher(playlist);
            assertTrue(segment.find(), playlist);
            assertEquals("ftyp", new String(live.send(BLUE, "GET", page + "init.mp4", null).body(), 4, 4, StandardCharsets.US_ASCII));
            assertEquals(200, live.send(BLUE, "GET", page + segment.group(), null).statusCode());
            live.expect(404, BLUE, "GET", page + "seg999999999.m4s", null, "segment expired");
            live.expect(404, BLUE, "GET", page + "notes.txt", null, "not found");
            live.expect(403, BLUE, "POST", "/api/video-record/yard/cam", "");
            live.expect(200, ADMIN, "POST", "/api/video-record/yard/cam", "", "\"recording\":true");
            live.expect(409, ADMIN, "POST", "/api/video-record/yard/cam", "", "already recording");
            Thread.sleep(500);
            live.expect(200, ADMIN, "DELETE", "/api/video-record/yard/cam", null, "\"recording\":false");
            live.until(BLUE, "/api/video/recordings", "yard/cam");
            live.get(RED, "/api/video/recordings", "!yard/cam");
            String file = "/api/video/recordings/yard/cam/" + Json.str(live.server.liveVideo.recordings().getFirst(), "file", "");
            live.expect(404, RED, "GET", file, null, "recording not found");
            var saved = live.send(BLUE, "GET", file + "?download=1", null);
            assertEquals(200, saved.statusCode());
            assertTrue(saved.headers().firstValue("Content-Disposition").orElse("").contains("yard-cam-"));
            live.expect(204, ADMIN, "DELETE", file, null);
            live.expect(204, ADMIN, "DELETE", "/api/video/streams/yard/cam", null);
            live.until(ADMIN, "/api/video/streams", "\"streams\":[");
            live.expect(404, ADMIN, "DELETE", "/api/video/streams/yard/cam", null, "no live stream");
        }
    }

    /** A player that, like ATAK, uses a stream address as it is and signs in only with what the address holds. */
    private static final class Player implements AutoCloseable {
        private final Socket socket = new Socket(InetAddress.getLoopbackAddress(), live.server.liveVideo.rtspPort());
        private final String login;
        private final String url;

        Player(String address) throws IOException {
            URI u = URI.create(address);
            login = u.getUserInfo() == null ? "" : "Authorization: Basic " + Base64.getEncoder().encodeToString(u.getUserInfo().getBytes(StandardCharsets.UTF_8)) + "\r\n";
            url = "rtsp://127.0.0.1:" + u.getPort() + u.getPath();
            assertTrue(u.getUserInfo() == null || u.getUserInfo().length() <= 127, "ATAK's player cuts off the sign-in in " + address);
        }

        int ask(String method, String address, String headers) throws IOException {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write((method + " " + address + " RTSP/1.0\r\nCSeq: 1\r\n" + login + headers + "\r\n").getBytes(StandardCharsets.UTF_8));
            StringBuilder head = new StringBuilder();
            while (!head.toString().endsWith("\r\n\r\n")) {
                head.append((char) socket.getInputStream().read());
            }
            Matcher size = Pattern.compile("Content-Length: (\\d+)").matcher(head);
            if (size.find()) {
                socket.getInputStream().readNBytes(Integer.parseInt(size.group(1)));
            }
            return Integer.parseInt(head.substring(9, 12));
        }

        int open() throws IOException {
            return ask("DESCRIBE", url, "");
        }

        Player watch() throws IOException {
            assertEquals(200, ask("SETUP", url + "/trackID=0", "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n"));
            return this;
        }

        boolean ended() throws IOException {
            socket.setSoTimeout(700);
            try {
                return socket.getInputStream().read() < 0;
            } catch (java.net.SocketTimeoutException e) {
                return false;
            }
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private static int open(String address) throws IOException {
        try (Player p = new Player(address)) {
            return p.open();
        }
    }

    private static String address(String who, String stream) throws Exception {
        String page = live.expect(200, who, "GET", "/Marti/api/video", null);
        for (var v : Json.objects(Json.parseObject(page), "videoConnections")) {
            if (stream.equals(Json.str(v, "alias", ""))) {
                return Json.str(Json.objects(v, "feeds").getFirst(), "url", "");
            }
        }
        throw new AssertionError(stream + " is not in " + page);
    }

    private static void change(String user, Object... fields) throws Exception {
        live.expect(200, ADMIN, "PUT", "/api/users/" + user, Json.write(Json.map(fields)));
    }

    /** ATAK never asks for a sign-in, so without one in the address it could list a live stream but not play it. */
    @Test
    void theAddressADeviceIsGivenPlays() throws Exception {
        live.addUser("viewer", false, "Blue");
        try (TestCamera camera = new TestCamera(live, BLUE, "pass/cam", "H264"); TestCamera second = new TestCamera(live, BLUE, "pass/other", "H264")) {
            camera.film();
            second.film();
            live.until("viewer", "/api/video/streams", "pass/cam");
            live.until("viewer", "/api/video/streams", "pass/other");
            String given = address("viewer", "pass/cam");
            assertEquals(200, open(given));
            assertTrue(!given.contains(PASSWORD), given);
            assertEquals(401, open(given.replaceFirst("//.*@", "//")), "the stream plays without a sign-in");
            assertEquals(403, open(given.replace("pass/cam", "pass/other")), "the pass opened another stream");
            char last = given.charAt(given.indexOf('@') - 5);
            assertEquals(403, open(given.substring(0, given.indexOf('@') - 5) + (last == 'A' ? 'B' : 'A') + given.substring(given.indexOf('@') - 4)), "a changed pass was accepted");
            assertEquals(403, open("rtsp://videopass:nonsense@127.0.0.1:" + live.server.liveVideo.rtspPort() + "/pass/cam"));
            try (Player thief = new Player(given)) {
                assertEquals(403, thief.ask("ANNOUNCE", thief.url + "-mine", "Content-Type: application/sdp\r\n"), "a pass to watch let its holder publish");
            }
            String older = live.expect(200, "viewer", "GET", "/Marti/vcm", null);
            Matcher field = Pattern.compile("<alias>pass/cam</alias>.*?<address>([^<]+)</address><port>(\\d+)</port>.*?<path>([^<]+)</path>").matcher(older);
            assertTrue(field.find(), older);
            assertEquals(200, open("rtsp://" + field.group(1) + ":" + field.group(2) + field.group(3)));
            live.get(BLUE, "/api/video/streams", "!videopass");

            live.expect(200, "viewer", "POST", "/Marti/api/video", Json.write(Json.map("uuid", "sent-back", "alias", "Sent back", "feeds", List.of(Json.map("url", given)))));
            live.expect(200, "viewer", "POST", "/Marti/vcm", "<feed><alias>Sent back old</alias><address>" + field.group(1) + "</address><port>" + field.group(2) + "</port><path>/pass/cam</path></feed>");
            for (var saved : live.server.videoConnections.values()) {
                assertTrue(!saved.toString().contains("videopass"), "a pass was saved for others: " + saved);
            }
            assertEquals(200, open(address(BLUE, "Sent back")));
            assertEquals(200, open(address(BLUE, "Sent back old")));
            live.expect(200, BLUE, "POST", "/Marti/api/video", Json.write(Json.map("uuid", "elsewhere", "alias", "Elsewhere", "live", true, "feeds", List.of(Json.map("url", "rtsp://10.9.9.9:8554/pass/cam")))));
            assertEquals("rtsp://10.9.9.9:8554/pass/cam", address("viewer", "Elsewhere"), "another server was given a pass");

            live.server.config().video.put("anonymousRead", true);
            try {
                assertEquals(-1, address("viewer", "pass/cam").indexOf('@'));
            } finally {
                live.server.config().video.remove("anonymousRead");
            }
        }
    }

    @Test
    void aSharedStreamPlaysForThePeopleWhoGetIt() throws Exception {
        try (TestCamera camera = new TestCamera(live, BLUE, "share/cam", "H264"); ServerTest.TakClient device = live.device(BLUE, "SHARE-1", "Watcher")) {
            camera.film();
            live.until(BLUE, "/api/video", "share/cam");
            live.expect(200, BLUE, "POST", "/api/video/jtak-live-share_scam/share", "");
            var entry = device.next("b-i-v", 5000).detail.child("__video");
            assertEquals(200, open(entry.attr("url")));
            var parts = entry.child("ConnectionEntry");
            assertEquals(200, open("rtsp://" + parts.attr("address") + ":" + parts.attr("port") + parts.attr("path")));
        }
    }

    @Test
    void peopleWhoLoseAccessLoseTheOpenVideo() throws Exception {
        for (String name : List.of("shut", "moved", "lost", "stays", "source")) {
            live.addUser(name, false, "Blue");
        }
        org.jtak.auth.VideoPass passes = new org.jtak.auth.VideoPass(live.server.dataDir.resolve("certs/oauth-token.key"), live.server.directory::passwordMark);
        live.device("lost", "LOST-1", "Lost").close();
        try (TestCamera camera = new TestCamera(live, "source", "open/cam", "H264")) {
            camera.film();
            live.until("stays", "/api/video", "open/cam");
            String serial = live.server.directory.certificates().stream().filter(c -> "lost".equals(c.get("user"))).findFirst().orElseThrow().get("serial").toString();
            String plain = address("stays", "open/cam").replaceFirst("//.*@", "//");
            String byCertificate = plain.replace("//", "//videopass:" + passes.issue(new org.jtak.auth.VideoPass.Holder("", serial), "open/cam", java.time.Duration.ofHours(1)) + "@");
            String expired = plain.replace("//", "//videopass:" + passes.issue(new org.jtak.auth.VideoPass.Holder("stays", ""), "open/cam", java.time.Duration.ofSeconds(-1)) + "@");
            assertEquals(403, open(expired));
            String shut = address("shut", "open/cam");
            String moved = address("moved", "open/cam");
            try (Player a = new Player(shut).watch(); Player b = new Player(moved).watch(); Player c = new Player(byCertificate).watch(); Player d = new Player(address("stays", "open/cam")).watch();
                    Player typed = new Player(plain.replace("//", "//stays:" + PASSWORD + "@")).watch()) {
                change("shut", "disabled", true);
                assertTrue(a.ended(), "a disabled account kept watching");
                assertEquals(403, open(shut));
                change("moved", "inGroups", List.of("Red"), "outGroups", List.of("Red"));
                assertTrue(b.ended(), "someone moved to another group kept watching");
                assertEquals(403, open(moved));
                assertTrue(live.server.directory.revoke(serial));
                assertTrue(c.ended(), "a revoked certificate kept watching");
                assertEquals(403, open(byCertificate));
                assertTrue(!d.ended() && !typed.ended(), "someone who may watch was cut off");

                change("source", "inGroups", List.of("Red"), "outGroups", List.of("Red"));
                assertTrue(d.ended() && typed.ended(), "a stream stayed open to the group its sender left");
                live.until(RED, "/api/video", "open/cam");
                live.get("stays", "/api/video", "!open/cam");
                change("source", "disabled", true);
                long end = System.currentTimeMillis() + 5000;
                while (live.server.liveVideo.registry.get("open/cam") != null && System.currentTimeMillis() < end) {
                    Thread.sleep(20);
                }
                assertEquals(null, live.server.liveVideo.registry.get("open/cam"), "a disabled account kept sending video");
            }
        }
    }

    /** Whoever only knows the old password must neither go on watching nor go on sending. */
    @Test
    void aNewPasswordEndsTheOpenVideoOfThatAccount() throws Exception {
        live.addUser("renewed", false, "Blue");
        live.addUser("steady", false, "Blue");
        try (TestCamera camera = new TestCamera(live, "steady", "renew/cam", "H264"); TestCamera own = new TestCamera(live, "renewed", "renew/own", "H264")) {
            camera.film();
            own.film();
            live.until("steady", "/api/video/streams", "renew/cam");
            live.until("steady", "/api/video/streams", "renew/own");
            String plain = address("steady", "renew/cam").replaceFirst("//.*@", "//");
            String oldPass = address("renewed", "renew/cam");
            String otherPass = address("steady", "renew/cam");
            try (Player old = new Player(plain.replace("//", "//renewed:" + PASSWORD + "@")).watch(); Player other = new Player(plain.replace("//", "//steady:" + PASSWORD + "@")).watch();
                    Player withPass = new Player(oldPass).watch()) {
                assertTrue(live.server.directory.setPassword("renewed", PASSWORD + "2"));
                assertTrue(old.ended(), "a viewer with the old password kept watching");
                assertTrue(withPass.ended(), "a viewer with an address from before the new password kept watching");
                assertTrue(!other.ended(), "another account was cut off");
            }
            assertEquals(403, open(oldPass), "an address from before the new password still opens the video");
            assertEquals(200, open(otherPass));
            assertEquals("ended", ServerTest.waitFor(() -> live.server.liveVideo.registry.get("renew/own") == null ? "ended" : "live", "ended", 5000), "a camera with the old password kept sending");
        }
    }

    @Test
    void streamsABrowserCannotPlaySaySo() throws Exception {
        try (TestCamera camera = new TestCamera(live, BLUE, "odd/cam", "H265")) {
            camera.packet(new byte[] {0x40, 1, 2, 3}, 0, true);
            live.until(BLUE, "/api/video/streams", "odd/cam");
            live.expect(415, BLUE, "GET", "/api/video/live/odd/cam/index.m3u8", null, "no H.264 video");
        }
    }

    @Test
    void anEndlessVideoStopsWithItsCamera() throws Exception {
        try (TestCamera camera = new TestCamera(live, BLUE, "yard/endless", "H264"); HttpClient http = HttpClient.newHttpClient()) {
            camera.film();
            live.until(BLUE, "/api/video/streams", "yard/endless");
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + live.config.httpPort + "/api/video/live/yard/endless/live.mp4"))
                    .header("Authorization", ServerTest.basic(BLUE, PASSWORD)).build();
            HttpResponse<InputStream> video = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, video.statusCode());
            assertTrue(video.headers().firstValue("Content-Type").orElse("").startsWith("video/mp4; codecs=\"avc1."), video.headers().toString());
            try (InputStream in = video.body()) {
                assertEquals("ftyp", new String(in.readNBytes(8), 4, 4, StandardCharsets.US_ASCII));
                assertEquals(100_000, in.readNBytes(100_000).length, "the video stopped while its camera was filming");
                live.expect(204, ADMIN, "DELETE", "/api/video/streams/yard/endless", null);
                in.readAllBytes();
            }
            assertEquals(null, live.server.liveVideo.registry.get("yard/endless"));
        }
    }

    @Test
    void aStreamThatIsNotReadySaysWhatIsMissing() throws Exception {
        org.jtak.media.Registry registry = live.server.liveVideo.registry;
        FakeCamera dark = new FakeCamera(registry, "yard/dark");
        FakeCamera frozen = new FakeCamera(registry, "yard/frozen");
        FutureTask<String> noPicture = new FutureTask<>(() -> live.expect(503, ADMIN, "GET", "/api/video/live/yard/dark/index.m3u8", null, "no video arrived from the stream yet"));
        FutureTask<String> noSegment = new FutureTask<>(() -> live.expect(503, ADMIN, "GET", "/api/video/live/yard/frozen/index.m3u8", null, "the first segment is not ready yet"));
        Thread.ofVirtual().start(noPicture);
        Thread.ofVirtual().start(noSegment);
        // These frames last far less than the two seconds a segment needs.
        while (!noSegment.isDone()) {
            frozen.frame(FakeCamera.KEY_FRAME);
            Thread.sleep(200);
        }
        noSegment.get();
        noPicture.get();
        registry.unpublish(dark.stream);
        registry.unpublish(frozen.stream);
    }
}
