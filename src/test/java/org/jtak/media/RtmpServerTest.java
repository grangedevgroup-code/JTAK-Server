package org.jtak.media;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jtak.Config;
import org.jtak.TestPorts;
import org.jtak.auth.Directory;
import org.jtak.auth.SignIn;
import org.jtak.core.LiveVideo;
import org.jtak.net.ConnectionGuard;
import org.jtak.store.Collection;
import org.jtak.util.HeldMemory;
import org.jtak.util.Interruptible;
import org.jtak.util.Json;
import org.jtak.util.MemoryBudget;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The RTMP video port, with a publisher that writes its own chunks. */
class RtmpServerTest {
    private static final int TIMEOUT_MS = 10_000;
    private static final int HANDSHAKE_BYTES = 1536;
    private static final int SET_CHUNK_SIZE = 1;
    private static final int ACKNOWLEDGEMENT = 3;
    private static final int AUDIO = 8;
    private static final int VIDEO = 9;
    private static final int AMF3 = 17;
    private static final int AMF0 = 20;
    private static final int MAX_PENDING = 200;
    private static final int LARGE_PICTURE_BYTES = 300_000;
    // The time a stream waits for sound before it starts without it.
    private static final int AUDIO_WAIT_MS = 2100;
    private static final byte[] SPS = {0x67, 0x42, (byte) 0xc0, 0x1e, 1};
    private static final byte[] PPS = {0x68, 2};
    private static final byte[] AAC_SETUP = {(byte) 0xaf, 0, 0x11, (byte) 0x90};

    private Registry registry;
    private RtmpServer server;
    private int port;

    @BeforeEach
    void start() throws IOException {
        registry = new Registry();
        server = new RtmpServer(registry);
        port = server.listen("127.0.0.1", 0);
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private static byte[] join(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.writeBytes(p);
        }
        return out.toByteArray();
    }

    private static byte[] bytes(int... values) {
        byte[] out = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            out[i] = (byte) values[i];
        }
        return out;
    }

    private static byte[] videoSetup() {
        return join(bytes(0x17, 0, 0, 0, 0, 1, 0x42, 0xc0, 0x1e, 0xff, 0xe1, 0, SPS.length), SPS, bytes(1, 0, PPS.length), PPS);
    }

    private static byte[] largeFrame() {
        return join(bytes(0x17, 1, 0, 0, 0, 0, LARGE_PICTURE_BYTES >> 16, LARGE_PICTURE_BYTES >> 8, LARGE_PICTURE_BYTES, 0x65), new byte[LARGE_PICTURE_BYTES - 1]);
    }

    private static byte[] frame(boolean isKey, int... nal) {
        return join(bytes(isKey ? 0x17 : 0x27, 1, 0, 0, 0, 0, 0, 0, nal.length), bytes(nal));
    }

    /** A publisher that has finished the handshake. */
    private static final class Publisher implements AutoCloseable {
        final Socket socket;
        final DataInputStream in;

        Publisher(int port) throws IOException {
            socket = new Socket(InetAddress.getLoopbackAddress(), port);
            socket.setSoTimeout(TIMEOUT_MS);
            in = new DataInputStream(socket.getInputStream());
            write(join(bytes(3), new byte[HANDSHAKE_BYTES]));
            assertEquals(3, in.read());
            in.readFully(new byte[2 * HANDSHAKE_BYTES]);
            write(new byte[HANDSHAKE_BYTES]);
        }

        void write(byte[] data) throws IOException {
            socket.getOutputStream().write(data);
        }

        void send(int type, int time, byte[] body) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.writeBytes(bytes(3, time >> 16, time >> 8, time, body.length >> 16, body.length >> 8, body.length, type, 1, 0, 0, 0));
            for (int at = 0; at < body.length; at += 128) {
                if (at > 0) {
                    out.write(0xc3);
                }
                out.write(body, at, Math.min(128, body.length - at));
            }
            write(out.toByteArray());
        }

        /** Reads answers until a status arrives and returns its code. */
        String status() throws IOException {
            while (true) {
                byte[] head = new byte[12];
                in.readFully(head);
                byte[] body = new byte[RtmpServer.be24(head, 4)];
                in.readFully(body);
                List<Object> values = head[7] == AMF0 ? Amf.decode(body) : List.of();
                if (!values.isEmpty() && "onStatus".equals(values.getFirst())) {
                    return String.valueOf(((Map<?, ?>) values.get(3)).get("code"));
                }
            }
        }

        String publish(String app, String key) throws IOException {
            send(AMF0, 0, Amf.encode("connect", 1.0, Map.of("app", app, "tcUrl", "rtmp://host/" + app)));
            send(AMF0, 0, Amf.encode("releaseStream", 2.0, null, key));
            send(AMF0, 0, Amf.encode("createStream", 3.0, null));
            send(AMF0, 0, Amf.encode("publish", 4.0, null, key, "live"));
            return status();
        }

        boolean isEnded() throws IOException {
            try {
                while (in.read() >= 0) {
                    continue;
                }
                return true;
            } catch (SocketTimeoutException e) {
                return false;
            } catch (IOException e) {
                return true;
            }
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private Registry.Stream stream(String path, boolean isLive) throws InterruptedException {
        long until = System.currentTimeMillis() + TIMEOUT_MS;
        while ((registry.get(path) != null) != isLive && System.currentTimeMillis() < until) {
            Thread.sleep(10);
        }
        return registry.get(path);
    }

    @Test
    void aStreamWithSoundIsPublishedUntilItStops() throws Exception {
        server.auth = (user, pass, publish, path, remote) -> {
            if (!publish || !user.equals("cam") || !pass.equals("a b")) {
                throw new RtspServer.Unauthorized();
            }
            return new SignIn(user, () -> true);
        };
        try (Publisher p = new Publisher(port)) {
            assertEquals("NetStream.Publish.Start", p.publish("live?user=cam&pass=a%20b", "uav"));
            p.send(AUDIO, 0, AAC_SETUP);
            p.send(VIDEO, 0, videoSetup());
            p.send(VIDEO, 1, frame(true, 0x65, 1, 2));
            Registry.Stream s = stream("live/uav", true);
            assertNotNull(s, "the stream never started");
            assertEquals("cam", s.publisher);
            assertEquals(List.of("H264", "MPEG4-GENERIC"), s.desc.tracks.stream().map(t -> t.codec).toList());
            p.send(VIDEO, 2, bytes(0x17, 0, 0, 0, 0, 9));
            p.send(VIDEO, 2, videoSetup());
            p.send(VIDEO, 3, bytes(0x27, 1, 0, 0, 0, 0, 0, 0, 99, 1));
            p.send(AUDIO, 3, join(bytes(0xaf, 1), new byte[9000]));
            p.send(AUDIO, 4, bytes(0xaf, 1, 7, 7));
            long before = s.packetsIn.get();
            p.send(VIDEO, 5, frame(false, 0x41, 3));
            long until = System.currentTimeMillis() + TIMEOUT_MS;
            while (s.packetsIn.get() <= before && System.currentTimeMillis() < until) {
                Thread.sleep(10);
            }
            assertTrue(s.packetsIn.get() > before, "a bad codec update ended the stream");
            p.send(AMF0, 6, Amf.encode("deleteStream", 5.0, null, 1.0));
            assertTrue(p.isEnded());
        }
        assertNull(stream("live/uav", false));
    }

    @Test
    void refusedPublishersAreToldWhy() throws Exception {
        server.auth = (user, pass, publish, path, remote) -> {
            throw new RtspServer.Forbidden();
        };
        for (Map.Entry<String, String> e : Map.of("cam?user=x&password=y", "NetStream.Publish.Unauthorized", "../../etc", "NetStream.Publish.BadName").entrySet()) {
            try (Publisher p = new Publisher(port)) {
                assertEquals(e.getValue(), p.publish("live", e.getKey()));
                assertTrue(p.isEnded(), "the connection stayed open after refusing " + e.getKey());
            }
        }
        try (Publisher p = new Publisher(port)) {
            p.send(AMF3, 0, join(bytes(0), Amf.encode("play", 1.0, null, "cam")));
            assertEquals("NetStream.Play.Failed", p.status());
        }
    }

    /** The stream starts with the first picture, which can be long after the sign-in. */
    @Test
    void aCameraThatLostAccessBeforeItsFirstPictureIsTurnedAway() throws Exception {
        AtomicBoolean allowed = new AtomicBoolean(true);
        server.auth = (user, pass, publish, path, remote) -> new SignIn(user, allowed::get);
        try (Publisher p = new Publisher(port)) {
            assertEquals("NetStream.Publish.Start", p.publish("live", "late?user=cam&pass=x"));
            allowed.set(false);
            p.send(AUDIO, 0, AAC_SETUP);
            p.send(VIDEO, 0, videoSetup());
            p.send(VIDEO, 1, frame(true, 0x65, 1));
            assertTrue(p.isEnded(), "a camera without access started a stream");
        }
        assertNull(stream("live/late", false));
    }

    @Test
    void onePathHasOnePublisher() throws Exception {
        try (Publisher first = new Publisher(port); Publisher second = new Publisher(port)) {
            assertEquals("NetStream.Publish.Start", first.publish("live", "shared"));
            first.send(AUDIO, 0, AAC_SETUP);
            first.send(VIDEO, 0, videoSetup());
            first.send(VIDEO, 1, frame(true, 0x65, 1));
            assertNotNull(stream("live/shared", true));
            assertEquals("NetStream.Publish.BadName", second.publish("live", "shared"));
            assertTrue(second.isEnded());
        }
    }

    @Test
    void brokenConnectionsEnd() throws Exception {
        Map<String, byte[]> broken = Map.of("no first header", bytes(0xc4), "a zero chunk size", bytes(2, 0, 0, 0, 0, 0, 4, SET_CHUNK_SIZE, 0, 0, 0, 0, 0, 0, 0, 0),
                "a huge sign-in", bytes(3, 0, 0, 0, 2, 0, 0, AMF0, 0, 0, 0, 0), "a long chunk stream id without a header", bytes(0x41, 1, 1));
        for (Map.Entry<String, byte[]> e : broken.entrySet()) {
            try (Publisher p = new Publisher(port)) {
                p.write(e.getValue());
                assertTrue(p.isEnded(), e.getKey() + " was accepted");
            }
        }
        try (Publisher many = new Publisher(port)) {
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            for (int id = 0; id < 70; id++) {
                all.writeBytes(bytes(0, id, 0, 0, 0, 0, 0, 0, ACKNOWLEDGEMENT, 0, 0, 0, 0));
            }
            many.write(all.toByteArray());
            assertTrue(many.isEnded(), "any number of chunk streams was accepted");
        }
        try (Socket old = new Socket(InetAddress.getLoopbackAddress(), port)) {
            old.setSoTimeout(TIMEOUT_MS);
            old.getOutputStream().write(join(bytes(6), new byte[HANDSHAKE_BYTES]));
            assertEquals(-1, old.getInputStream().read());
        }
    }

    @Test
    void mediaThatCannotBePlayedEndsTheConnection() throws Exception {
        Map<String, byte[]> broken = Map.of("another codec", bytes(0x12, 0, 0, 0, 0), "a broken setup", bytes(0x17, 0, 0, 0, 0, 9),
                "a cut setup", java.util.Arrays.copyOf(videoSetup(), videoSetup().length - 3), "a setup without sets", bytes(0x17, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0));
        for (Map.Entry<String, byte[]> e : broken.entrySet()) {
            try (Publisher p = new Publisher(port)) {
                assertEquals("NetStream.Publish.Start", p.publish("live", "cam"));
                p.send(VIDEO, 0, e.getValue());
                assertTrue(p.isEnded(), e.getKey() + " did not end the connection");
            }
        }
        try (Publisher p = new Publisher(port)) {
            p.publish("live", "cam");
            for (int i = 0; i <= MAX_PENDING; i++) {
                p.send(AUDIO, i, bytes(0xaf, 1, 5));
            }
            assertTrue(p.isEnded(), "sound without a picture was kept");
        }
    }

    /** A socket whose input is fixed and whose output is kept. */
    private static final class FixedSocket extends Socket {
        final ByteArrayOutputStream sent = new ByteArrayOutputStream();
        private final InputStream in;

        FixedSocket(byte[] input) {
            in = new ByteArrayInputStream(input);
        }

        @Override
        public InputStream getInputStream() {
            return in;
        }

        @Override
        public OutputStream getOutputStream() {
            return sent;
        }
    }

    private RtmpServer.Conn reading(byte[] input) throws IOException {
        RtmpServer.Conn c = server.new Conn(new FixedSocket(input));
        c.inChunk = 4;
        return c;
    }

    @Test
    void everyKindOfChunkHeaderIsRead() throws Exception {
        RtmpServer.Conn c = reading(join(bytes(1, 0, 1, 0, 0, 10, 0, 0, 2, 8, 0, 0, 0, 0, 'a', 'b'), bytes(0x41, 0, 1, 0, 0, 5, 0, 0, 1, 8, 'c'),
                bytes(0x81, 0, 1, 0, 0, 7, 'd'), bytes(0xc1, 0, 1, 'e'), bytes(0x81, 0, 1, 0xff, 0xff, 0xff, 1, 0, 0, 0, 'f')));
        for (Map.Entry<String, Long> want : List.of(Map.entry("ab", 10L), Map.entry("c", 15L), Map.entry("d", 22L), Map.entry("e", 29L), Map.entry("f", 29L + (1 << 24)))) {
            RtmpServer.Message m = c.readMessage();
            assertEquals(want.getKey(), new String(m.data(), StandardCharsets.UTF_8));
            assertEquals(want.getValue(), m.ts());
        }
        byte[] whole = bytes(1, 0, 1, 0xff, 0xff, 0xff, 0, 0, 6, 8, 0, 0, 0, 0, 0, 0, 0, 9, 'a', 'b', 'c', 'd', 0xc1, 0, 1, 0, 0, 0, 9, 'e', 'f');
        RtmpServer.Message split = reading(whole).readMessage();
        assertEquals("abcdef", new String(split.data(), StandardCharsets.UTF_8));
        assertEquals(9, split.ts());
        for (int cut = 0; cut < whole.length; cut++) {
            RtmpServer.Conn short1 = reading(java.util.Arrays.copyOf(whole, cut));
            assertThrows(EOFException.class, short1::readMessage, "a message cut after " + cut + " bytes was accepted");
        }
    }

    @Test
    void longMessagesAreSplitAndReceivedBytesAcknowledged() throws Exception {
        byte[] text = "x".repeat(10_000).getBytes(StandardCharsets.UTF_8);
        FixedSocket out = new FixedSocket(new byte[0]);
        server.new Conn(out).send(3, AMF0, 0, 0, text);
        RtmpServer.Conn back = reading(out.sent.toByteArray());
        back.inChunk = 4096;
        assertArrayEquals(text, back.readMessage().data());
        FixedSocket counted = new FixedSocket(bytes(3, 0, 0, 0, 0, 0, 1, 8, 0, 0, 0, 0, 'x'));
        RtmpServer.Conn c = server.new Conn(counted);
        c.received = 3_000_000;
        c.readMessage();
        assertEquals(ACKNOWLEDGEMENT, counted.sent.toByteArray()[7]);
        assertEquals(c.received, ByteBuffer.wrap(counted.sent.toByteArray(), 12, 4).getInt());
    }

    @Test
    void unfinishedMessagesHoldMemoryAndHaveALimit() throws Exception {
        long before = MemoryBudget.SERVER.used();
        int almostAll = (16 << 20) - 1;
        server.auth = (user, pass, publish, path, remote) -> new SignIn(user, () -> true);
        try (Publisher camera = new Publisher(port)) {
            assertEquals("NetStream.Publish.Start", camera.publish("live", "large"));
            camera.write(bytes(2, 0, 0, 0, 0, 0, 4, SET_CHUNK_SIZE, 0, 0, 0, 0, 0, almostAll >> 16, almostAll >> 8, almostAll));
            byte[] unfinished = join(bytes(4, 0, 0, 0, 0xff, 0xff, 0xff, VIDEO, 1, 0, 0, 0), new byte[almostAll - 1]);
            camera.write(unfinished);
            long until = System.currentTimeMillis() + TIMEOUT_MS;
            while (MemoryBudget.SERVER.used() - before < almostAll && System.currentTimeMillis() < until) {
                Thread.sleep(10);
            }
            assertTrue(MemoryBudget.SERVER.used() - before >= almostAll, "an unfinished message counts for " + (MemoryBudget.SERVER.used() - before));
            HeldMemory.assertHeldBySignedIn(almostAll);
            assertThrows(IOException.class, () -> {
                for (int stream = 5; stream < 60; stream++) {
                    unfinished[0] = (byte) stream;
                    camera.write(unfinished);
                }
            }, "any number of unfinished messages was kept");
        }
        assertNull(stream("live/large", false));
        assertEquals(before, MemoryBudget.SERVER.used());
    }

    @Test
    void picturesThatWaitForSoundHoldMemoryUntilTheStreamStarts() throws Exception {
        long before = MemoryBudget.SERVER.used();
        server.auth = (user, pass, publish, path, remote) -> new SignIn(user, () -> true);
        try (Publisher camera = new Publisher(port)) {
            assertEquals("NetStream.Publish.Start", camera.publish("live", "waiting"));
            camera.send(VIDEO, 0, videoSetup());
            camera.send(VIDEO, 1, largeFrame());
            HeldMemory.assertHeldBySignedIn(LARGE_PICTURE_BYTES);
            camera.send(AUDIO, 2, AAC_SETUP);
            camera.send(VIDEO, 3, frame(true, 0x65, 1));
            Interruptible.pauseUntil(Duration.ofMillis(TIMEOUT_MS), () -> MemoryBudget.SERVER.used() == before);
            assertEquals(before, MemoryBudget.SERVER.used(), "a stream that started still holds its first pictures");
            assertNotNull(stream("live/waiting", true));
        }
    }

    @Test
    void framesWaitingForASetupHaveALimit() throws Exception {
        RtmpServer.Conn c = reading(new byte[0]);
        c.hold(new RtmpServer.Message(VIDEO, 0, 1, new byte[32 << 20]));
        assertThrows(IOException.class, () -> c.hold(new RtmpServer.Message(VIDEO, 0, 1, new byte[1])));
        assertEquals(1, c.pending.size());
        assertFalse(c.hasAudio);
        c.memory.close();
    }

    @Test
    void aCameraWhoseAccountChangedIsDisconnected() throws Exception {
        AtomicBoolean allowed = new AtomicBoolean(true);
        server.auth = (user, pass, publish, path, remote) -> new SignIn(user, user.equals("cam") ? allowed::get : () -> true);
        try (Publisher changed = new Publisher(port); Publisher other = new Publisher(port)) {
            assertEquals("NetStream.Publish.Start", changed.publish("live", "one?user=cam&pass=x"));
            assertEquals("NetStream.Publish.Start", other.publish("live", "two?user=other&pass=x"));
            other.send(AUDIO, 0, AAC_SETUP);
            other.send(VIDEO, 0, videoSetup());
            server.dropOutdated("cam");
            allowed.set(false);
            changed.send(AUDIO, 0, AAC_SETUP);
            server.dropOutdated("CAM");
            assertTrue(changed.isEnded(), "the camera of the changed account stayed connected");
            other.send(VIDEO, 1, frame(true, 0x65, 1));
            assertNotNull(stream("live/two", true), "another camera was disconnected as well");
        }
    }

    @Test
    void soundWithoutAChannelCountIsStereoAndAnUnknownRateIsLeftOut() throws Exception {
        try (Publisher stereo = new Publisher(port); Publisher odd = new Publisher(port)) {
            stereo.publish("live", "stereo");
            stereo.send(AUDIO, 0, bytes(0xaf, 0, 0x11, 0x80));
            stereo.send(VIDEO, 0, videoSetup());
            stereo.send(VIDEO, 1, frame(true, 0x65, 1));
            assertTrue(stream("live/stereo", true).desc.tracks.get(1).lines.stream().anyMatch(line -> line.startsWith("a=rtpmap:") && line.endsWith("/2")));
            odd.publish("live", "odd");
            odd.send(AUDIO, 0, bytes(0xaf, 0, 0x17, 0x90));
            odd.send(VIDEO, 0, videoSetup());
            Thread.sleep(AUDIO_WAIT_MS);
            odd.send(VIDEO, AUDIO_WAIT_MS, frame(true, 0x65, 1));
            assertEquals(1, stream("live/odd", true).desc.tracks.size(), "sound with an unknown rate was offered");
        }
    }

    @Test
    void commandsWithMissingOrOddValuesAreAnswered() throws Exception {
        RtmpServer.Conn c = reading(new byte[0]);
        c.media(new RtmpServer.Message(VIDEO, 0, 1, frame(true, 0x65, 1)));
        assertTrue(c.pending.isEmpty(), "a picture was kept before the camera named its stream");
        for (List<Object> odd : List.of(List.<Object>of(), List.<Object>of(5.0), List.<Object>of("connect"), List.<Object>of("connect", "one", "app"),
                List.<Object>of("connect", 1.0, Map.of("app", 7.0)), List.<Object>of("connect", 1.0, Map.of("app", "live", "tcUrl", "rtmp://a b/live")),
                List.<Object>of("connect", 1.0, Map.of("app", "/live/", "tcUrl", "rtmp://host/live?&user&pass=x=y")))) {
            assertTrue(c.command(1, odd), odd + " ended the connection");
        }
        assertEquals("live", c.app);
        assertEquals(Map.of("user", "", "pass", "x=y"), c.query);
        assertFalse(c.command(1, java.util.Arrays.asList("publish", 2.0, null, 9.0)) && c.path.isEmpty(), "a stream without a name was not refused or named after its folder");
        c.media(new RtmpServer.Message(VIDEO, 0, 1, new byte[0]));
        assertTrue(c.pending.isEmpty(), "an empty message was kept");
        assertTrue(c.handle(new RtmpServer.Message(SET_CHUNK_SIZE, 0, 0, new byte[2])));
        assertEquals(4, c.inChunk, "a cut chunk size was used");
        for (int size : new int[] {0, Integer.MAX_VALUE}) {
            byte[] body = ByteBuffer.allocate(4).putInt(size).array();
            assertThrows(IOException.class, () -> c.handle(new RtmpServer.Message(SET_CHUNK_SIZE, 0, 0, body)), "a chunk size of " + size + " was accepted");
        }
        assertTrue(c.handle(new RtmpServer.Message(AMF3, 0, 0, new byte[0])));
    }

    @Test
    void aNewPasswordEndsWhatACameraSendsWithTheOldOne(@TempDir Path dir) throws Exception {
        Config config = new Config();
        config.bind = "127.0.0.1";
        config.video.putAll(Json.map("rtspPort", TestPorts.free(), "rtpPort", 0, "rtmpPort", TestPorts.free()));
        try (Directory users = new Directory(dir, () -> config)) {
            users.putUser("cam", "first-pass", false, List.of("Blue"), List.of("Blue"));
            LiveVideo video = new LiveVideo(() -> config, users, null, new Collection(dir.resolve("videos.jsonl")), () -> "127.0.0.1", dir.resolve("recordings"), ConnectionGuard.uncapped());
            video.start();
            try (Publisher camera = new Publisher(video.rtmpPort())) {
                assertEquals("NetStream.Publish.Start", camera.publish("live", "one?user=cam&pass=first-pass"));
                video.dropOutdated("cam");
                camera.send(AUDIO, 0, AAC_SETUP);
                camera.send(VIDEO, 0, videoSetup());
                camera.send(VIDEO, 1, frame(true, 0x65, 1));
                long until = System.currentTimeMillis() + TIMEOUT_MS;
                while (video.registry.get("live/one") == null && System.currentTimeMillis() < until) {
                    Thread.sleep(10);
                }
                assertNotNull(video.registry.get("live/one"), "a camera with the right password was cut off");
                assertTrue(users.setPassword("cam", "second-pass"));
                video.dropOutdated("cam");
                assertTrue(camera.isEnded(), "a camera with the old password kept sending");
            } finally {
                video.close();
            }
        }
    }

    private RtmpServer.Conn started(String path, boolean hasSound) throws IOException {
        RtmpServer.Conn c = reading(new byte[0]);
        assertTrue(c.command(1, java.util.Arrays.asList("publish", 2.0, null, path)));
        if (hasSound) {
            c.media(new RtmpServer.Message(AUDIO, 0, 1, AAC_SETUP));
        }
        c.media(new RtmpServer.Message(VIDEO, 0, 1, videoSetup()));
        return c;
    }

    @Test
    void manyPicturesDoNotWaitForSound() throws Exception {
        RtmpServer.Conn c = started("quick", false);
        for (int i = 0; i < MAX_PENDING; i++) {
            assertNull(registry.get("quick"), "the stream started after " + i + " pictures without waiting for its sound");
            c.media(new RtmpServer.Message(VIDEO, i, 1, frame(i == 0, 0x65, 1)));
        }
        assertNotNull(registry.get("quick"));
    }

    @Test
    void messagesWithoutMediaAreLeftOut() throws Exception {
        RtmpServer.Conn c = started("odd-parts", true);
        c.media(new RtmpServer.Message(VIDEO, 1, 1, frame(true, 0x65, 1)));
        Registry.Stream s = registry.get("odd-parts");
        long before = s.packetsIn.get();
        for (byte[] video : new byte[][] {bytes(0x27, 1, 0, 0), bytes(0x17, 2, 0, 0, 0)}) {
            c.media(new RtmpServer.Message(VIDEO, 2, 1, video));
        }
        for (byte[] sound : new byte[][] {bytes(0xaf, 1), bytes(0x2f, 1, 7), AAC_SETUP}) {
            c.media(new RtmpServer.Message(AUDIO, 2, 1, sound));
        }
        assertEquals(before, s.packetsIn.get());
        c.media(new RtmpServer.Message(VIDEO, 3, 1, join(bytes(0x17, 1, 0, 0, 0, 0, 0, 0, SPS.length), SPS, bytes(0, 0, 0, 2, 0x65, 1))));
        assertEquals(before + 2, s.packetsIn.get(), "a key frame with its own settings got them twice");
        c.media(new RtmpServer.Message(AUDIO, 3, 1, bytes(0xaf, 1, 7)));
        assertEquals(before + 3, s.packetsIn.get());
        RtmpServer.Conn silent = started("silent", false);
        for (int i = 0; i <= MAX_PENDING; i++) {
            silent.media(new RtmpServer.Message(VIDEO, i, 1, frame(i == 0, 0x65, 1)));
        }
        long seen = registry.get("silent").packetsIn.get();
        silent.media(new RtmpServer.Message(AUDIO, 3, 1, bytes(0xaf, 1, 7)));
        assertEquals(seen, registry.get("silent").packetsIn.get(), "sound was sent on a stream that has none");
    }
}
