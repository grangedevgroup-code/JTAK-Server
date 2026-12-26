package org.jtak;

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
import java.util.stream.Stream;

import static org.jtak.LiveServer.PASSWORD;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A camera that signs in and sends H.264 frames until it is closed. */
final class TestCamera implements AutoCloseable {
    private static final Pattern SESSION = Pattern.compile("Session: ([0-9a-f]+)");
    private static final byte[] SPS = HexFormat.of().parseHex("6764001eacd940a02ff97011000003000100000300320f162d96");
    private static final byte[] PPS = HexFormat.of().parseHex("68ebe3cb22c0");
    private static final byte[] WALL_SPS = HexFormat.of().parseHex("6764100aacb884d80880000003008000001902");
    private static final byte[] WALL_PPS = HexFormat.of().parseHex("68ee0f2c8b");
    private static final List<byte[]> WALL_PICTURES = Stream.of("65888404bffee8c9fccb2d79e6751a89965a0f95a71cc23d1d23feb907664bc821c159078b89c1",
            "658882015ffeeccf7e0537203c8bf5940874b56e75e398d3a68574e874861215b1402dea924cc2").map(HexFormat.of()::parseHex).toList();
    private static final int REAL_FRAME_PAUSE_MS = 40;
    private static final int FRAME_TICKS = 3600;
    private static final int FRAMES_BETWEEN_KEYS = 25;
    private static final int FRAME_PAUSE_MS = 4;
    private final Socket socket;
    private final String url;
    private String session = "";
    private short sequence;

    TestCamera(LiveServer live, String user, String path, String codec) throws IOException {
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

    void packet(byte[] unit, int frame, boolean last) throws IOException {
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

    /** Films a blue wall at the speed of a real camera, in pictures that any player can show. */
    void filmWall() {
        Thread.ofVirtual().start(() -> {
            try {
                for (int frame = 0; !socket.isClosed(); frame++) {
                    packet(WALL_SPS, frame, false);
                    packet(WALL_PPS, frame, false);
                    packet(WALL_PICTURES.get(frame % WALL_PICTURES.size()), frame, true);
                    Thread.sleep(REAL_FRAME_PAUSE_MS);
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
