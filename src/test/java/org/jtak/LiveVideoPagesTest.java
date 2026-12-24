package org.jtak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.PASSWORD;
import static org.jtak.LiveServer.RED;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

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

    /** A camera that signs in and sends H.264 frames until it is closed. */
    private static final class Camera implements AutoCloseable {
        private static final Pattern SESSION = Pattern.compile("Session: ([0-9a-f]+)");
        private static final byte[] SPS = HexFormat.of().parseHex("6764001eacd940a02ff97011000003000100000300320f162d96");
        private static final byte[] PPS = HexFormat.of().parseHex("68ebe3cb22c0");
        private static final int FRAME_TICKS = 3600;
        private static final int FRAMES_BETWEEN_KEYS = 25;
        private static final int FRAME_PAUSE_MS = 4;
        private final Socket socket;
        private final String url;
        private String session = "";
        private short sequence;

        Camera(String user, String path, String codec) throws IOException {
            int port = live.server.liveVideo.rtspPort();
            socket = new Socket(InetAddress.getLoopbackAddress(), port);
            url = "rtsp://127.0.0.1:" + port + "/" + path;
            ask("ANNOUNCE", url, user, "Content-Type: application/sdp\r\n", "v=0\r\no=- 0 0 IN IP4 127.0.0.1\r\ns=cam\r\nt=0 0\r\nm=video 0 RTP/AVP 96\r\na=rtpmap:96 "
                    + codec + "/90000\r\na=control:trackID=0\r\n");
            ask("SETUP", url + "/trackID=0", user, "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n", "");
            ask("RECORD", url, user, "", "");
        }

        private void ask(String method, String address, String user, String headers, String body) throws IOException {
            String login = Base64.getEncoder().encodeToString((user + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
            String request = method + " " + address + " RTSP/1.0\r\nCSeq: 1\r\nAuthorization: Basic " + login + "\r\n" + (session.isEmpty() ? "" : "Session: " + session + "\r\n")
                    + headers + (body.isEmpty() ? "" : "Content-Length: " + body.length() + "\r\n") + "\r\n" + body;
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            StringBuilder head = new StringBuilder();
            InputStream in = socket.getInputStream();
            while (!head.toString().endsWith("\r\n\r\n")) {
                int next = in.read();
                assertTrue(next >= 0, method + " ended the connection after " + head);
                head.append((char) next);
            }
            assertTrue(head.toString().startsWith("RTSP/1.0 200 "), method + " gave " + head);
            Matcher id = SESSION.matcher(head);
            if (id.find()) {
                session = id.group(1);
            }
        }

        private void packet(byte[] unit, int frame, boolean last) throws IOException {
            int rtpBytes = 12 + unit.length;
            ByteBuffer out = ByteBuffer.allocate(4 + rtpBytes).put((byte) '$').put((byte) 0).putShort((short) rtpBytes);
            out.put((byte) 0x80).put((byte) (last ? 96 | 0x80 : 96)).putShort(sequence++).putInt(frame * FRAME_TICKS).putInt(9).put(unit);
            socket.getOutputStream().write(out.array());
        }

        void film() {
            Thread.ofVirtual().start(() -> {
                try {
                    for (int frame = 0; !socket.isClosed(); frame++) {
                        byte[] slice = new byte[400];
                        Arrays.fill(slice, (byte) (frame | 1));
                        boolean key = frame % FRAMES_BETWEEN_KEYS == 0;
                        slice[0] = (byte) (key ? 0x65 : 0x41);
                        if (key) {
                            packet(SPS, frame, false);
                            packet(PPS, frame, false);
                        }
                        packet(slice, frame, true);
                        Thread.sleep(FRAME_PAUSE_MS);
                    }
                } catch (IOException e) {
                    // The camera stops when the test or the server ends its connection.
                    return;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    @Test
    void aStreamFromSomeoneWithChannelsOffStaysInTheirGroup() throws Exception {
        live.addUser("quiet", false, "Blue");
        live.expect(200, "quiet", "PUT", "/Marti/api/groups/active?clientUid=Q-1", OFF);
        try (Camera camera = new Camera("quiet", "quiet/cam", "H264")) {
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
        try (Camera camera = new Camera(BLUE, "yard/cam", "H264")) {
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

    @Test
    void streamsABrowserCannotPlaySaySo() throws Exception {
        try (Camera camera = new Camera(BLUE, "odd/cam", "H265")) {
            camera.packet(new byte[] {0x40, 1, 2, 3}, 0, true);
            live.until(BLUE, "/api/video/streams", "odd/cam");
            live.expect(415, BLUE, "GET", "/api/video/live/odd/cam/index.m3u8", null, "no H.264 video");
        }
    }
}
