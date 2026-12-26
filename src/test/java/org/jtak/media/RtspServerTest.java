package org.jtak.media;

import java.time.Duration;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.jtak.auth.SignIn;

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
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jtak.util.HeldMemory;

import org.jtak.util.Interruptible;
import org.jtak.util.MemoryBudget;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RtspServerTest {
    private static final int TIMEOUT_MS = 10_000;
    private static final int LARGE_BODY_BYTES = 200 << 10;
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
    void theFirstOfTwoCamerasKeepsThePath() throws Exception {
        try (Client first = new Client(); Client second = new Client()) {
            for (Client camera : List.of(first, second)) {
                camera.expect(200, "ANNOUNCE", "/live/cam", "Content-Type: application/sdp", CAMERA);
                camera.expect(200, "SETUP", "/live/cam/trackID=0", TCP + "0-1", "");
            }
            first.expect(200, "RECORD", "/live/cam", "", "");
            second.expect(453, "RECORD", "/live/cam", "", "");
        }
        assertGone("live/cam");
    }

    @Test
    void aStreamThatEndsWhileAViewerStartsIsNotFound() throws Exception {
        try (Client camera = new Client(); Client viewer = new Client()) {
            camera.publish("/live/cam");
            viewer.expect(200, "SETUP", "/live/cam/trackID=0", TCP + "0-1", "");
            camera.socket.close();
            assertGone("live/cam");
            viewer.expect(404, "PLAY", "/live/cam", "", "");
        }
    }

    @Test
    void aViewerGetsOnlyTheTracksItAskedForAndMayLeaveAtAnyTime() throws Exception {
        try (Client camera = new Client(); Client viewer = new Client()) {
            camera.publish("/live/cam");
            viewer.expect(200, "SETUP", "/live/cam/trackID=0", TCP + "0-1", "");
            viewer.expect(200, "PLAY", "/live/cam", "", "");
            camera.raw(RtspServer.interleaved(2, PACKET));
            camera.raw(RtspServer.interleaved(0, PACKET));
            byte[] framed = RtspServer.interleaved(0, PACKET);
            assertArrayEquals(framed, viewer.in.readNBytes(framed.length), "a track nobody asked for was sent");
            viewer.socket.setSoLinger(true, 0);
            viewer.socket.close();
            Registry.Stream stream = registry.get("live/cam");
            Instant end = Instant.now().plusMillis(TIMEOUT_MS);
            while (stream.readers() > 0 && Instant.now().isBefore(end)) {
                camera.raw(framed);
                Thread.sleep(5);
            }
            assertEquals(0, stream.readers(), "a viewer that left is still sent video");
        }
    }

    /** Sessions that a client opens and never uses must not fill the memory. */
    @Test
    void aConnectionHasALimitedNumberOfSessions() throws Exception {
        try (Client camera = new Client(); Client viewer = new Client()) {
            camera.publish("/live/cam");
            for (int i = 0; i < 100; i++) {
                viewer.session = "";
                viewer.expect(404, "SETUP", "/live/cam/trackID=9/trackID=9", TCP + "0-1", "");
            }
            int opened = 0;
            viewer.session = "";
            while (viewer.ask("SETUP", "/live/cam/trackID=0", TCP + "0-1", "").startsWith("RTSP/1.0 200 ")) {
                opened++;
                viewer.session = "";
                assertTrue(opened < 1000, "one connection may open any number of sessions");
            }
            assertEquals(32, opened);
        }
    }

    /** A camera or player that signed in before its account was shut out must not start afterwards. */
    @Test
    void nobodyStartsAfterLosingAccess() throws Exception {
        AtomicBoolean allowed = new AtomicBoolean(true);
        server.auth = (user, password, publish, path, remote) -> new SignIn(user, allowed::get);
        String anyone = "Authorization: Basic " + Base64.getEncoder().encodeToString("cam:secret".getBytes(StandardCharsets.UTF_8));
        try (Client camera = new Client(); Client late = new Client(); Client viewer = new Client()) {
            camera.expect(200, "ANNOUNCE", "/live/cam", anyone, CAMERA);
            camera.record("/live/cam");
            late.expect(200, "ANNOUNCE", "/live/late", anyone, CAMERA);
            late.expect(200, "SETUP", "/live/late/trackID=0", TCP + "0-1", "");
            allowed.set(false);
            assertEquals("closed", late.ask("RECORD", "/live/late", "", ""));
            assertEquals("closed", viewer.ask("SETUP", "/live/cam/trackID=0", anyone + "\r\n" + TCP + "0-1", ""));
            assertGone("live/late");
            assertEquals(0, registry.get("live/cam").readers());
        }
    }

    @Test
    void closingTheServerEndsItsConnections() throws Exception {
        try (Client viewer = new Client()) {
            viewer.expect(200, "OPTIONS", "*", "", "");
            server.close();
            assertEquals(-1, viewer.in.read());
        }
    }

    @Test
    void aPortForReportsThatIsTakenFreesTheOtherOne() throws Exception {
        int rtp = evenPorts();
        InetSocketAddress first = new InetSocketAddress(InetAddress.getLoopbackAddress(), rtp);
        try (DatagramSocket taken = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), rtp + 1))) {
            assertThrows(IOException.class, () -> server.listenUdp("127.0.0.1", rtp), taken + " was free");
        }
        new DatagramSocket(first).close();
        try (Client camera = new Client()) {
            camera.publish("/live/cam");
            camera.expect(461, "SETUP", "/live/cam/trackID=0", "Transport: RTP/AVP;unicast;client_port=5000-5001", "");
        }
    }

    @Test
    void addressesNameAStream() {
        assertEquals("live/cam", RtspServer.urlPath("rtsp://host:8554/live/cam/"));
        assertEquals("live/cam", RtspServer.urlPath("rtsp:live/cam"));
        assertEquals("", RtspServer.urlPath("rtsp://host:8554"));
        assertNull(RtspServer.urlPath("rtsp://[bad"));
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
            return new SignIn(user, () -> true);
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
        byte[] unfinished = ("ANNOUNCE /live/x RTSP/1.0\r\nContent-Length: " + (LARGE_BODY_BYTES + 1) + "\r\n\r\n" + "x".repeat(LARGE_BODY_BYTES))
                .getBytes(StandardCharsets.US_ASCII);
        try (Client stranger = new Client()) {
            stranger.raw(unfinished);
            HeldMemory.assertHeldByStrangers(LARGE_BODY_BYTES);
        }
        try (Client camera = new Client()) {
            camera.expect(200, "ANNOUNCE", "/live/other", good, CAMERA);
            camera.raw(unfinished);
            HeldMemory.assertHeldBySignedIn(LARGE_BODY_BYTES);
        }
    }

    @Test
    void anUnfinishedRequestHoldsMemoryUntilItsConnectionEnds() throws Exception {
        long before = MemoryBudget.SERVER.used();
        BooleanSupplier isBack = () -> MemoryBudget.SERVER.used() == before;
        try (Client c = new Client()) {
            c.raw(("ANNOUNCE /live/x RTSP/1.0\r\nContent-Length: " + LARGE_BODY_BYTES + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            c.raw(new byte[LARGE_BODY_BYTES - 1]);
            Interruptible.pauseUntil(Duration.ofMillis(TIMEOUT_MS), () -> MemoryBudget.SERVER.used() - before >= LARGE_BODY_BYTES);
            assertTrue(MemoryBudget.SERVER.used() - before >= LARGE_BODY_BYTES, "holds only " + (MemoryBudget.SERVER.used() - before));
            c.raw(new byte[1]);
            Interruptible.pauseUntil(Duration.ofMillis(TIMEOUT_MS), isBack);
            assertEquals(before, MemoryBudget.SERVER.used(), "a request that was answered still holds memory");
        }
        try (Client c = new Client()) {
            c.raw(("ANNOUNCE /live/x RTSP/1.0\r\nContent-Length: " + LARGE_BODY_BYTES + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            c.raw(new byte[LARGE_BODY_BYTES - 1]);
            Interruptible.pauseUntil(Duration.ofMillis(TIMEOUT_MS), () -> MemoryBudget.SERVER.used() - before >= LARGE_BODY_BYTES);
        }
        Interruptible.pauseUntil(Duration.ofMillis(TIMEOUT_MS), isBack);
        assertEquals(before, MemoryBudget.SERVER.used(), "a connection that ended still holds memory");
    }

    @Test
    void brokenRequestsCloseTheConnection() throws Exception {
        String tooManyHeaders = IntStream.rangeClosed(0, 100).mapToObj(number -> "X" + number + ": 1\r\n").collect(Collectors.joining());
        for (String broken : List.of("HELLO\r\n\r\n", "OPTIONS * HTTP/1.1\r\n\r\n", "OPTIONS * RTSP/1.0\r\nContent-Length: x\r\n\r\n", "OPTIONS * RTSP/1.0\r\nContent-Length: -1\r\n\r\n",
                "OPTIONS * RTSP/1.0\r\nContent-Length: 9999999\r\n\r\n", "OPTIONS * RTSP/1.0\r\nX: " + "x".repeat(70_000) + "\r\n\r\n", "OPTIONS * RTSP/1.0\r\n" + tooManyHeaders + "\r\n")) {
            assertThrows(IOException.class, () -> RtspServer.readRequest(new ByteArrayInputStream(broken.getBytes(StandardCharsets.US_ASCII)), MemoryBudget.UNLIMITED), broken);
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
            assertEquals(-1, refused.in.read(), "a connection over the limit was served");
        }
    }

    @Test
    void portRangesAreRead() {
        assertArrayEquals(new int[] {5000, 5001}, RtspServer.parseRange("5000-5001"));
        assertArrayEquals(new int[] {5000, 5001}, RtspServer.parseRange("5000"));
        assertArrayEquals(new int[] {5000, 5001}, RtspServer.parseRange("5000-x"));
        for (String bad : List.of("", "x", "70000", "1-70000", "-1", "5000--3")) {
            assertArrayEquals(new int[] {-1, -1}, RtspServer.parseRange(bad), bad);
        }
    }

    @Test
    void aViewerCutOffInTheMiddleOfAPictureIsLetGo() throws Exception {
        FakeCamera camera = new FakeCamera(registry, "live/big");
        try (Client viewer = new Client()) {
            viewer.expect(200, "SETUP", "/live/big/trackID=0", TCP + "0-1", "");
            viewer.expect(200, "PLAY", "/live/big", "", "");
            for (int i = 0; i < 200; i++) {
                camera.bigFrame(FakeCamera.KEY_FRAME);
                Thread.sleep(1);
            }
            assertEquals(1, camera.stream.readers(), "a slow viewer was cut off");
            viewer.socket.setSoLinger(true, 0);
        }
        long until = System.currentTimeMillis() + TIMEOUT_MS;
        while (camera.stream.readers() > 0 && System.currentTimeMillis() < until) {
            Thread.sleep(10);
        }
        assertEquals(0, camera.stream.readers(), "the viewer that left is still counted");
    }

    @Test
    void noConnectionOutlivesAServerThatStops() throws Exception {
        for (int round = 0; round < 20; round++) {
            RtspServer stopping = new RtspServer(new Registry());
            int its = stopping.listen("127.0.0.1", 0);
            List<Socket> sockets = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
            List<Thread> callers = new java.util.ArrayList<>();
            for (int i = 0; i < 4; i++) {
                callers.add(Thread.ofPlatform().start(() -> {
                    try {
                        while (true) {
                            sockets.add(new Socket(InetAddress.getLoopbackAddress(), its));
                        }
                    } catch (IOException e) {
                        assertNotNull(e, "the port is closed");
                    }
                }));
            }
            while (sockets.size() < 20) {
                Thread.onSpinWait();
            }
            stopping.close();
            for (Thread caller : callers) {
                caller.join();
            }
            for (Socket socket : sockets) {
                try (socket) {
                    socket.setSoTimeout(TIMEOUT_MS);
                    // A caller the system never handed to the server only hears that it is gone after sending something.
                    socket.getOutputStream().write('O');
                    assertEquals(-1, socket.getInputStream().read());
                } catch (java.net.SocketTimeoutException e) {
                    throw new AssertionError("a connection stayed open after the server stopped", e);
                } catch (IOException e) {
                    assertNotNull(e, "the server reset the connection");
                }
            }
        }
    }

    @Test
    void onlyViewersWhoLostAccessAreCutOff() throws Exception {
        server.auth = (user, password, publish, path, remote) -> new SignIn(user, () -> true);
        String user = "Authorization: Basic %s\r\n" + TCP + "0-1";
        try (Client camera = new Client(); Client visitor = new Client(); Client allowed = new Client(); Client refused = new Client()) {
            camera.expect(200, "ANNOUNCE", "/live/cam", "Authorization: Basic " + encoded("refused"), CAMERA);
            camera.record("/live/cam");
            visitor.expect(200, "SETUP", "/live/cam/trackID=0", TCP + "0-1", "");
            allowed.expect(200, "SETUP", "/live/cam/trackID=0", user.formatted(encoded("allowed")), "");
            refused.expect(200, "SETUP", "/live/cam/trackID=0", user.formatted(encoded("refused")), "");
            server.dropViewers((name, path) -> name.equals("allowed") && path.equals("live/cam"));
            assertEquals(-1, refused.in.read());
            for (Client left : List.of(camera, visitor, allowed)) {
                left.expect(200, "OPTIONS", "*", "", "");
            }
        }
    }

    private static String encoded(String user) {
        return Base64.getEncoder().encodeToString((user + ":secret").getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void tracksAreFoundByTheNameEachProgramGivesThem() throws Exception {
        for (String track : List.of("trackID=1", "track1", "streamid=1", "stream=1")) {
            assertArrayEquals(new String[] {"live/cam", track}, RtspServer.splitControl("live/cam/" + track));
        }
        assertArrayEquals(new String[] {"live/cam", ""}, RtspServer.splitControl("live/cam"));
        assertArrayEquals(new String[] {"cam", ""}, RtspServer.splitControl("cam"));
        String named = CAMERA.replace("a=control:trackID=0", "a=control:rtsp://127.0.0.1/live/named/video").replace("a=control:trackID=1", "a=control:audio");
        try (Client camera = new Client(); Client viewer = new Client()) {
            camera.expect(200, "ANNOUNCE", "/live/named", "", named);
            camera.expect(200, "SETUP", "/live/named/audio", TCP + "2-3", "");
            camera.expect(200, "SETUP", "/live/named/video", TCP + "0-1", "");
            camera.expect(200, "RECORD", "/live/named", "", "");
            viewer.expect(200, "SETUP", "/live/named/trackID=1", TCP + "4-5", "");
            viewer.expect(200, "PLAY", "/live/named", "", "");
            camera.raw(RtspServer.interleaved(0, PACKET));
            camera.raw(RtspServer.interleaved(2, PACKET));
            byte[] audio = RtspServer.interleaved(4, PACKET);
            assertArrayEquals(audio, viewer.in.readNBytes(audio.length), "the tracks were mixed up");
        }
    }

    @Test
    void aViewerMayWaitAndUseTheChannelsItAskedFor() throws Exception {
        try (Client camera = new Client(); Client viewer = new Client()) {
            camera.publish("/live/cam");
            viewer.expect(200, "GET_PARAMETER", "/live/cam", "", "");
            assertEquals("", viewer.session, "a session was made up");
            viewer.expect(200, "SETUP", "/live/cam/trackID=0", TCP + "8-9", "");
            viewer.expect(200, "PAUSE", "/live/cam", "", "");
            viewer.expect(454, "RECORD", "/live/cam", "", "");
            for (String channels : List.of("300-301", "4-400")) {
                assertTrue(viewer.ask("SETUP", "/live/cam/trackID=1", TCP + channels, "").contains("interleaved=2-3"), channels);
            }
            viewer.expect(404, "SETUP", "/live/cam/trackID=-1", TCP + "0-1", "");
            viewer.expect(404, "SETUP", "/live/other/trackID=1", TCP + "0-1", "");
            viewer.expect(200, "PLAY", "/live/cam", "", "");
            Thread.sleep(1200);
            byte[] report = {(byte) 0x80, (byte) 200, 0, 1};
            camera.raw(RtspServer.interleaved(1, report));
            byte[] framed = RtspServer.interleaved(9, report);
            assertArrayEquals(framed, viewer.in.readNBytes(framed.length));
        }
    }

    @Test
    void aCameraMayWatchAnotherOne() throws Exception {
        try (Client first = new Client(); Client second = new Client()) {
            first.publish("/live/one");
            second.expect(200, "ANNOUNCE", "/live/two", "", CAMERA);
            second.expect(200, "SETUP", "/live/one/trackID=0", TCP + "0-1", "");
            second.expect(200, "PLAY", "/live/one", "", "");
            assertEquals(1, registry.get("live/one").readers());
            assertNull(registry.get("live/two"));
        }
    }

    @Test
    void aCameraThatStopsLeavesOtherUdpCamerasAlone() throws Exception {
        int rtp = evenPorts();
        server.listenUdp("127.0.0.1", rtp);
        try (Client first = new Client(); Client second = new Client(); Client viewer = new Client(); DatagramSocket firstSender = local(); DatagramSocket secondSender = local()) {
            String transport = "Transport: RTP/AVP;unicast;client_port=";
            for (Object[] each : new Object[][] {{first, "/live/one", firstSender}, {second, "/live/two", secondSender}}) {
                Client camera = (Client) each[0];
                camera.expect(200, "ANNOUNCE", (String) each[1], "", CAMERA);
                camera.expect(200, "SETUP", each[1] + "", transport + ((DatagramSocket) each[2]).getLocalPort(), "");
                camera.expect(200, "RECORD", (String) each[1], "", "");
            }
            first.expect(200, "TEARDOWN", "/live/one", "", "");
            assertGone("live/one");
            viewer.expect(200, "SETUP", "/live/two/trackID=0", TCP + "0-1", "");
            viewer.expect(200, "PLAY", "/live/two", "", "");
            firstSender.send(new DatagramPacket(new byte[] {1}, 1, InetAddress.getLoopbackAddress(), rtp));
            secondSender.send(new DatagramPacket(PACKET, PACKET.length, InetAddress.getLoopbackAddress(), rtp));
            byte[] framed = RtspServer.interleaved(0, PACKET);
            assertArrayEquals(framed, viewer.in.readNBytes(framed.length));
        }
    }

    @Test
    void theUdpPortsAreFreeAtOnceAfterClosing() throws Exception {
        int rtp = evenPorts();
        // The first rounds are slow enough to hide a port that is released late.
        for (int i = 0; i < 300; i++) {
            try (RtspServer again = new RtspServer(registry)) {
                again.listenUdp("127.0.0.1", rtp);
                // The readers have to be waiting for a packet when their ports close.
                org.jtak.util.Interruptible.pause(1);
            }
        }
    }
}
