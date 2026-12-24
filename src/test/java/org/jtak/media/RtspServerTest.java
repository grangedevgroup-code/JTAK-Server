package org.jtak.media;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RtspServerTest {
    private static final int TIMEOUT_MS = 10_000;
    private static final Pattern SESSION = Pattern.compile("Session: ([0-9a-f]+)");
    private static final Pattern LENGTH = Pattern.compile("Content-Length: ([0-9]+)");
    private static final String CAMERA = "v=0\r\no=- 0 0 IN IP4 127.0.0.1\r\ns=cam\r\nt=0 0\r\nm=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\na=control:trackID=0\r\n"
            + "m=audio 0 RTP/AVP 97\r\na=rtpmap:97 opus/48000/2\r\na=control:trackID=1\r\n";
    private static final String TCP = "Transport: RTP/AVP/TCP;unicast;interleaved=";
    private static final byte[] PACKET = {(byte) 0x80, 96, 0, 1, 0, 0, 0, 1, 0, 0, 0, 9, 0x65, 1, 2, 3};

    private Registry registry;
    private RtspServer server;
    private int port;

    @BeforeEach
    void start() throws IOException {
        registry = new Registry();
        server = new RtspServer(registry);
        port = server.listen("127.0.0.1", 0);
    }

    @AfterEach
    void stop() {
        server.close();
    }

    /** One raw connection to the server. */
    private final class Client implements AutoCloseable {
        final Socket socket = new Socket(InetAddress.getLoopbackAddress(), port);
        final InputStream in;
        String session = "";

        Client() throws IOException {
            socket.setSoTimeout(TIMEOUT_MS);
            in = socket.getInputStream();
        }

        void raw(byte[] data) throws IOException {
            socket.getOutputStream().write(data);
        }

        String ask(String method, String path, String headers, String body) throws IOException {
            String own = session.isEmpty() || headers.contains("Session:") ? "" : "Session: " + session + "\r\n";
            raw((method + " " + (path.startsWith("/") ? "rtsp://127.0.0.1:" + port + path : path) + " RTSP/1.0\r\nCSeq: 7\r\n" + own + (headers.isEmpty() ? "" : headers + "\r\n")
                    + (body.isEmpty() ? "" : "Content-Length: " + body.length() + "\r\n") + "\r\n" + body).getBytes(StandardCharsets.UTF_8));
            StringBuilder head = new StringBuilder();
            while (!head.toString().endsWith("\r\n\r\n")) {
                int c = in.read();
                if (c < 0) {
                    return "closed";
                }
                head.append((char) c);
            }
            Matcher id = SESSION.matcher(head);
            if (id.find()) {
                session = id.group(1);
            }
            Matcher length = LENGTH.matcher(head);
            return head + (length.find() ? body(length.group(1)) : "");
        }

        private String body(String length) throws IOException {
            try {
                return new String(in.readNBytes(Integer.parseInt(length)), StandardCharsets.UTF_8);
            } catch (NumberFormatException e) {
                throw new IOException("the server sent the length " + length, e);
            }
        }

        void expect(int status, String method, String path, String headers, String body) throws IOException {
            String answer = ask(method, path, headers, body);
            assertTrue(answer.startsWith("RTSP/1.0 " + status + " ") && answer.contains("CSeq: 7"), method + " " + path + " " + headers + " gave " + answer);
        }

        /** Publishes a camera with a video and an audio track. */
        void publish(String path) throws IOException {
            expect(200, "ANNOUNCE", path, "Content-Type: application/sdp", CAMERA);
            record(path);
        }

        void record(String path) throws IOException {
            expect(200, "SETUP", path + "/trackID=0", TCP + "0-1", "");
            expect(200, "SETUP", path + "/trackID=1", TCP + "2-3", "");
            expect(200, "RECORD", path, "", "");
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    @Test
    void requestsOutOfOrderAreRefused() throws Exception {
        try (Client camera = new Client(); Client viewer = new Client(); Client other = new Client()) {
            camera.expect(454, "RECORD", "/live/cam", "", "");
            for (String broken : List.of("", "hello", "v=0\r\n")) {
                camera.expect(400, "ANNOUNCE", "/live/cam", "", broken);
            }
            camera.expect(400, "ANNOUNCE", "rtsp://[bad/live", "", CAMERA);
            camera.expect(400, "ANNOUNCE", "/a/../b", "", CAMERA);
            camera.publish("/live/cam");
            camera.expect(455, "SETUP", "/live/cam/trackID=0", TCP + "0-1", "");
            camera.expect(454, "PLAY", "/live/cam", "", "");
            other.expect(453, "ANNOUNCE", "/live/cam", "", CAMERA);

            viewer.expect(400, "DESCRIBE", "rtsp://[bad/live", "", "");
            viewer.expect(404, "DESCRIBE", "/live/none", "", "");
            String described = viewer.ask("DESCRIBE", "/live/cam/", "", "");
            assertTrue(described.contains("H264/90000") && described.contains("/live/cam/\r\n"), described);
            viewer.expect(400, "SETUP", "rtsp://[bad/live", TCP + "0-1", "");
            viewer.expect(404, "SETUP", "/live/none/trackID=0", TCP + "0-1", "");
            for (String transport : List.of("Transport: RTP/AVP;unicast;client_port=5000-5001", "Transport: RTP/AVP/TCP;multicast", "Transport: MP2T", "X: 1")) {
                viewer.expect(461, "SETUP", "/live/cam/trackID=0", transport, "");
            }
            viewer.expect(454, "SETUP", "/live/cam/trackID=0", TCP + "0-1\r\nSession: 1234", "");
            viewer.expect(454, "PAUSE", "/live/cam", "", "");
            viewer.expect(454, "PLAY", "/live/cam", "", "");
            viewer.expect(405, "REDIRECT", "/live/cam", "", "");
            viewer.expect(200, "OPTIONS", "*", "", "");
            viewer.expect(200, "TEARDOWN", "/live/cam", "", "");
        }
        assertGone("live/cam");
    }

    private void assertGone(String path) throws InterruptedException {
        for (int waited = 0; registry.get(path) != null && waited < TIMEOUT_MS; waited += 20) {
            Thread.sleep(20);
        }
        assertNull(registry.get(path), "the stream stayed after its camera left");
    }

    @Test
    void viewersGetWhatTheCameraSendsUntilTheyPause() throws Exception {
        try (Client camera = new Client(); Client viewer = new Client()) {
            camera.publish("/live/cam");
            String offered = viewer.ask("SETUP", "/live/cam/trackID=0", TCP + "0-300", "");
            assertTrue(offered.contains("interleaved=0-1"), "a channel that does not fit in one byte was accepted in " + offered);
            viewer.expect(200, "SETUP", "/live/cam/trackID=x", TCP + "x", "");
            viewer.expect(404, "SETUP", "/live/cam/trackID=9", TCP + "4-5", "");
            viewer.expect(200, "GET_PARAMETER", "/live/cam", "", "");
            viewer.expect(200, "PLAY", "/live/cam", "", "");
            viewer.expect(200, "PLAY", "/live/cam", "", "");
            viewer.expect(455, "SETUP", "/live/cam/trackID=0", TCP + "0-1", "");
            byte[] framed = RtspServer.interleaved(0, PACKET);
            camera.raw(RtspServer.interleaved(9, PACKET));
            camera.raw(framed);
            assertArrayEquals(framed, viewer.in.readNBytes(framed.length));
            viewer.expect(200, "PAUSE", "/live/cam", "", "");
            assertEquals(0, registry.get("live/cam").readers());
            viewer.expect(200, "PLAY", "/live/cam", "", "");
            assertEquals(1, registry.get("live/cam").readers());
            camera.expect(200, "TEARDOWN", "/live/cam", "", "");
            assertEquals(-1, viewer.in.read(), "a viewer stayed connected after the camera left");
        }
    }

    @Test
    void udpViewersAndCamerasUseTheirPorts() throws Exception {
        assertThrows(IOException.class, () -> server.listenUdp("127.0.0.1", 5001));
        server.listenUdp("", 0);
        int rtp = evenPorts();
        server.listenUdp("127.0.0.1", rtp);
        try (Client camera = new Client(); Client viewer = new Client(); DatagramSocket sender = local(); DatagramSocket senderControl = local();
                DatagramSocket receiver = local(); DatagramSocket receiverControl = local()) {
            camera.expect(200, "ANNOUNCE", "/live/udp", "", CAMERA);
            camera.expect(461, "SETUP", "/live/udp/trackID=0", "Transport: RTP/AVP;unicast", "");
            camera.expect(200, "SETUP", "/live/udp/trackID=0", "Transport: RTP/AVP;unicast;client_port=" + sender.getLocalPort() + "-" + senderControl.getLocalPort(), "");
            camera.expect(200, "RECORD", "/live/udp", "", "");
            viewer.expect(200, "SETUP", "/live/udp/trackID=0", "Transport: RTP/AVP;unicast;client_port=" + receiver.getLocalPort() + "-" + receiverControl.getLocalPort(), "");
            viewer.expect(200, "PLAY", "/live/udp", "", "");
            sender.send(new DatagramPacket(PACKET, PACKET.length, InetAddress.getLoopbackAddress(), rtp));
            assertArrayEquals(PACKET, next(receiver));
            byte[] report = {(byte) 0x80, (byte) 200, 0, 1};
            senderControl.send(new DatagramPacket(report, report.length, InetAddress.getLoopbackAddress(), rtp + 1));
            assertArrayEquals(report, next(receiverControl));
        }
        assertGone("live/udp");
    }

    private static DatagramSocket local() throws IOException {
        DatagramSocket s = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        s.setSoTimeout(TIMEOUT_MS);
        return s;
    }

    private static byte[] next(DatagramSocket s) throws IOException {
        DatagramPacket p = new DatagramPacket(new byte[1500], 1500);
        s.receive(p);
        return java.util.Arrays.copyOf(p.getData(), p.getLength());
    }

    // An even port whose next port is free as well.
    private static int evenPorts() throws IOException {
        while (true) {
            try (DatagramSocket first = local()) {
                int even = first.getLocalPort() & ~1;
                try (DatagramSocket next = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), even == first.getLocalPort() ? even + 1 : even))) {
                    assertNotNull(next);
                    return even;
                } catch (java.net.SocketException e) {
                    continue;
                }
            }
        }
    }

    @Test
    void signInsAreAskedForAndRemembered() throws Exception {
        server.auth = (user, password, publish, path, remote) -> {
            if (user.isEmpty()) {
                throw new RtspServer.Unauthorized();
            }
            if (publish && !password.equals("secret")) {
                throw new RtspServer.Forbidden();
            }
            return user;
        };
        String good = "Authorization: Basic " + Base64.getEncoder().encodeToString("cam:secret".getBytes(StandardCharsets.UTF_8));
        String wrong = "Authorization: Basic " + Base64.getEncoder().encodeToString("cam:other".getBytes(StandardCharsets.UTF_8));
        try (Client camera = new Client()) {
            for (String none : List.of("", "Authorization: Basic ***", "Authorization: Digest x", "Authorization: Basic " + Base64.getEncoder().encodeToString(new byte[] {'x'}))) {
                assertTrue(camera.ask("ANNOUNCE", "/live/cam", none, CAMERA).contains("WWW-Authenticate: Basic"), none);
            }
            camera.expect(403, "ANNOUNCE", "/live/cam", wrong, CAMERA);
            camera.expect(401, "DESCRIBE", "/live/cam", "", "");
            camera.expect(401, "SETUP", "/live/cam", TCP + "0-1", "");
            camera.expect(200, "ANNOUNCE", "/live/cam", good, CAMERA);
            camera.record("/live/cam");
            assertEquals("cam", registry.get("live/cam").publisher);
        }
    }

    @Test
    void brokenRequestsCloseTheConnection() throws Exception {
        for (String broken : List.of("HELLO\r\n\r\n", "OPTIONS * HTTP/1.1\r\n\r\n", "OPTIONS * RTSP/1.0\r\nContent-Length: x\r\n\r\n", "OPTIONS * RTSP/1.0\r\nContent-Length: -1\r\n\r\n",
                "OPTIONS * RTSP/1.0\r\nContent-Length: 9999999\r\n\r\n", "OPTIONS * RTSP/1.0\r\nX: " + "x".repeat(70_000) + "\r\n\r\n")) {
            assertThrows(IOException.class, () -> RtspServer.readRequest(new ByteArrayInputStream(broken.getBytes(StandardCharsets.US_ASCII))), broken);
        }
        for (String cut : List.of("OPTIONS", "OPTIONS * RTSP/1.0\r\nContent-Length: 9\r\n\r\nabc", "$", "HELLO\r\n\r\n")) {
            try (Client c = new Client()) {
                c.raw(cut.getBytes(StandardCharsets.US_ASCII));
                c.socket.shutdownOutput();
                assertEquals(-1, c.in.read(), cut);
            }
        }
        server.maxConns = 0;
        try (Client refused = new Client()) {
            assertEquals("closed", refused.ask("OPTIONS", "*", "", ""), "a connection over the limit was served");
        }
    }

    @Test
    void portRangesAreRead() {
        assertArrayEquals(new int[] {5000, 5001}, RtspServer.parseRange("5000-5001"));
        assertArrayEquals(new int[] {5000, 5001}, RtspServer.parseRange("5000"));
        assertArrayEquals(new int[] {5000, 5001}, RtspServer.parseRange("5000-x"));
        for (String bad : List.of("", "x", "70000", "1-70000", "-1")) {
            assertArrayEquals(new int[] {-1, -1}, RtspServer.parseRange(bad), bad);
        }
    }
}
