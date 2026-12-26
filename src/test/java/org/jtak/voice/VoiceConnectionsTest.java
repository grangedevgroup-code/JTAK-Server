package org.jtak.voice;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.jtak.util.HeldMemory;

import org.jtak.util.Interruptible;
import org.jtak.util.MemoryBudget;
import org.jtak.util.KeptLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Voice clients that break the protocol, stop reading, or lose their UDP path. */
@Timeout(60)
class VoiceConnectionsTest {
    private static final int WAIT_MS = 5000;
    private static final int QUIET_MS = 300;
    private static final int MAX_USERS = 4;
    private static final int LARGE_BYTES = 64 << 10;
    private static final int VOICE = 0x80;
    private Mumble server;
    private int port;

    @BeforeEach
    void start() throws IOException {
        server = new Mumble("Test", VoiceConnectionsTest::identity, MAX_USERS, null);
        server.setChannels(List.of(new Mumble.Channel("Blue", "", "Blue", 0), new Mumble.Channel("Red", "", "Red", 1)));
        port = serve(server);
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private static Mumble.Identity identity(String user, String password, String remote) {
        if (user.equals("broken")) {
            throw new IllegalStateException("the directory is broken");
        }
        return new Mumble.Identity(user, Set.of("Blue"), user.equals("boss"));
    }

    private static int serve(Mumble m) throws IOException {
        ServerSocket listener = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
        m.serve(listener);
        return listener.getLocalPort();
    }

    private static void until(BooleanSupplier done, String otherwise) {
        Interruptible.finished(() -> Interruptible.pauseUntil(Duration.ofMillis(WAIT_MS), done));
        assertTrue(done.getAsBoolean(), otherwise);
    }

    /** One client whose messages a test writes byte by byte. */
    private final class Peer implements AutoCloseable {
        final Socket socket;
        final DataOutputStream out;
        final DataInputStream in;
        int session;
        OcbCrypt crypt;

        Peer() throws IOException {
            socket = new Socket(InetAddress.getLoopbackAddress(), port);
            socket.setSoTimeout(WAIT_MS);
            out = new DataOutputStream(socket.getOutputStream());
            in = new DataInputStream(socket.getInputStream());
        }

        Peer(String user) throws IOException {
            this();
            send(MumbleProtocol.AUTHENTICATE, new Pb.Buf().str(1, user).toBytes());
            Pb.Msg keys = Pb.parse(next(MumbleProtocol.CRYPT_SETUP));
            crypt = new OcbCrypt(keys.bytes(1));
            System.arraycopy(keys.bytes(2), 0, crypt.encryptIv, 0, crypt.encryptIv.length);
            System.arraycopy(keys.bytes(3), 0, crypt.decryptIv, 0, crypt.decryptIv.length);
            session = (int) Pb.parse(next(MumbleProtocol.SERVER_SYNC)).uint(1);
        }

        void send(int type, byte[] payload) throws IOException {
            out.write(Mumble.frame(type, payload));
        }

        void announce(int type, int length) throws IOException {
            out.writeShort(type);
            out.writeInt(length);
        }

        byte[] next(int type) throws IOException {
            while (true) {
                int kind = in.readUnsignedShort();
                byte[] payload = in.readNBytes(in.readInt());
                if (kind == type) {
                    return payload;
                }
            }
        }

        void join(String channel) throws IOException {
            int id = server.channels.values().stream().filter(c -> c.name().equals(channel)).findFirst().orElseThrow().id();
            send(MumbleProtocol.USER_STATE, new Pb.Buf().uint(MumbleProtocol.UserState.CHANNEL, id).toBytes());
            until(() -> server.users.get(session).channel == id, "could not join " + channel);
        }

        boolean isEnded() throws IOException {
            try {
                in.readAllBytes();
                return true;
            } catch (SocketTimeoutException e) {
                return false;
            } catch (SocketException e) {
                return true;
            }
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    @Test
    void whoeverBreaksTheProtocolIsDisconnected() throws Exception {
        for (Map.Entry<String, int[]> e : Map.of("a negative length", new int[] {MumbleProtocol.VERSION, -1},
                "a message too long for someone who did not sign in", new int[] {MumbleProtocol.VERSION, MumbleProtocol.MAX_SIGN_IN_MESSAGE_BYTES + 1},
                "a message before the sign-in", new int[] {MumbleProtocol.USER_STATE, 0}).entrySet()) {
            try (Peer p = new Peer()) {
                p.announce(e.getValue()[0], e.getValue()[1]);
                assertTrue(p.isEnded(), e.getKey() + " was accepted");
            }
        }
        try (Peer p = new Peer()) {
            p.send(MumbleProtocol.PING, new byte[] {-1});
            assertEquals(0, Pb.parse(p.next(MumbleProtocol.PING)).uint(1));
            p.send(MumbleProtocol.AUTHENTICATE, new byte[] {-1});
            assertTrue(p.isEnded(), "a sign-in that cannot be read was accepted");
        }
        try (Peer p = new Peer("ann"); Peer cut = new Peer("ben")) {
            p.announce(MumbleProtocol.TEXT_MESSAGE, MumbleProtocol.MAX_MESSAGE_BYTES + 1);
            assertTrue(p.isEnded(), "an endless message was accepted");
            cut.announce(MumbleProtocol.TEXT_MESSAGE, 100);
            cut.socket.shutdownOutput();
            assertTrue(cut.isEnded());
        }
        until(() -> server.users().isEmpty(), "someone is still listed");
    }

    /** Six bytes that announce a long message must not cost the server megabytes. */
    @Test
    void anAnnouncedLengthTakesNoMemory() throws Exception {
        Runtime memory = Runtime.getRuntime();
        List<Peer> peers = new ArrayList<>();
        try {
            for (int i = 0; i < MAX_USERS; i++) {
                peers.add(new Peer("user" + i));
            }
            System.gc();
            long before = memory.totalMemory() - memory.freeMemory();
            for (Peer p : peers) {
                p.announce(MumbleProtocol.TEXT_MESSAGE, MumbleProtocol.MAX_MESSAGE_BYTES);
            }
            Thread.sleep(QUIET_MS);
            System.gc();
            long grown = memory.totalMemory() - memory.freeMemory() - before;
            assertTrue(grown < MAX_USERS * MumbleProtocol.MAX_MESSAGE_BYTES / 2, MAX_USERS + " announcements took " + grown + " bytes");
        } finally {
            closeAll(peers);
        }
    }

    @Test
    void anUnfinishedMessageHoldsMemoryUntilItsConnectionEnds() throws Exception {
        long before = MemoryBudget.SERVER.used();
        try (Peer p = new Peer("half")) {
            p.announce(MumbleProtocol.TEXT_MESSAGE, MumbleProtocol.MAX_MESSAGE_BYTES);
            p.out.write(new byte[MumbleProtocol.MAX_MESSAGE_BYTES - 1]);
            until(() -> MemoryBudget.SERVER.used() - before > MumbleProtocol.MAX_MESSAGE_BYTES, "the message holds only " + (MemoryBudget.SERVER.used() - before));
            HeldMemory.assertHeldBySignedIn(MumbleProtocol.MAX_MESSAGE_BYTES);
        }
        until(() -> MemoryBudget.SERVER.used() == before, "a connection that ended still holds memory");
        try (Peer whole = new Peer("whole"); Peer other = new Peer("other")) {
            String text = "<img" + "x".repeat(LARGE_BYTES + 1);
            whole.send(MumbleProtocol.TEXT_MESSAGE, new Pb.Buf().uint(MumbleProtocol.TextMessage.SESSION, other.session).str(MumbleProtocol.TextMessage.MESSAGE, text).toBytes());
            assertEquals(text, Pb.parse(other.next(MumbleProtocol.TEXT_MESSAGE)).str(MumbleProtocol.TextMessage.MESSAGE));
            until(() -> MemoryBudget.SERVER.used() == before, "a message that was handled still holds memory");
        }
    }

    private static void closeAll(List<Peer> peers) throws IOException {
        for (Peer p : peers) {
            p.close();
        }
    }

    @Test
    void aFailureWhileSigningInIsLoggedAndEndsTheConnection() throws Exception {
        try (KeptLog log = new KeptLog(Mumble.class); Peer p = new Peer()) {
            p.send(MumbleProtocol.AUTHENTICATE, new Pb.Buf().str(1, "broken").toBytes());
            assertTrue(p.isEnded());
            until(() -> log.lines.stream().anyMatch(l -> l.startsWith("WARNING voice connection from ") && l.endsWith("the directory is broken")), log.lines.toString());
        }
    }

    @Test
    void nobodyGetsInWhileTheServerCloses() throws Exception {
        Mumble[] closing = new Mumble[1];
        closing[0] = new Mumble("Closing", (user, password, remote) -> {
            closing[0].close();
            return identity(user, password, remote);
        }, 0, " ");
        assertEquals(Mumble.DEFAULT_MAX_USERS, closing[0].maxUsers);
        port = serve(closing[0]);
        try (Peer p = new Peer()) {
            p.send(MumbleProtocol.AUTHENTICATE, new Pb.Buf().str(1, "ann").toBytes());
            assertTrue(p.isEnded());
            assertEquals(List.of(), closing[0].users());
        }
    }

    @Test
    void whoeverFallsTooFarBehindIsDropped() throws Exception {
        try (Peer slow = new Peer("slow"); Peer many = new Peer("many")) {
            Mumble.User behind = server.users.get(slow.session);
            byte[] large = new byte[LARGE_BYTES];
            int sent = 0;
            while (!behind.closed.get()) {
                behind.send(MumbleProtocol.TEXT_MESSAGE, large);
                sent++;
                assertTrue(sent < 1000, "the server kept " + sent * (long) LARGE_BYTES + " bytes for one client");
            }
            assertTrue(sent > 100, "a client was dropped after " + sent + " messages");
            behind.send(MumbleProtocol.TEXT_MESSAGE, large);
            until(() -> server.users().size() == 1, "a client that was dropped is still listed");

            Mumble.User small = server.users.get(many.session);
            synchronized (small) {
                for (int i = 0; i < 2000 && !small.closed.get(); i++) {
                    small.send(MumbleProtocol.UDP_TUNNEL, new byte[2]);
                }
                assertTrue(!small.closed.get(), "voice that nobody can hear in time ended a connection");
                small.send(MumbleProtocol.TEXT_MESSAGE, new byte[2]);
            }
            assertTrue(small.closed.get(), "a client that missed a message stayed");
        }
    }

    /** A listener whose connections cannot be written to until a test allows it. */
    private static final class StuckListener extends ServerSocket {
        final CountDownLatch writable = new CountDownLatch(1);

        StuckListener() throws IOException {
            super(0, 5, InetAddress.getLoopbackAddress());
        }

        @Override
        public Socket accept() throws IOException {
            Socket stuck = new Socket() {
                @Override
                public OutputStream getOutputStream() throws IOException {
                    Interruptible.succeeded(() -> writable.await(WAIT_MS, TimeUnit.MILLISECONDS));
                    return super.getOutputStream();
                }
            };
            implAccept(stuck);
            return stuck;
        }
    }

    /** The reply to someone who cannot come in must not stop everyone else. */
    @Test
    void aFullServerGoesOnWhileItRefusesSomeone() throws Exception {
        List<Peer> in = new ArrayList<>();
        try (StuckListener stuck = new StuckListener()) {
            for (int i = 0; i < MAX_USERS; i++) {
                in.add(new Peer("user" + i));
            }
            server.serve(stuck);
            port = stuck.getLocalPort();
            try (Peer late = new Peer()) {
                late.send(MumbleProtocol.AUTHENTICATE, new Pb.Buf().str(1, "late").toBytes());
                Thread.sleep(QUIET_MS);
                assertTimeoutPreemptively(Duration.ofMillis(WAIT_MS / 2), () -> server.users(), "refusing one client stopped the server");
                stuck.writable.countDown();
                assertEquals("the voice server is full", Pb.parse(late.next(MumbleProtocol.REJECT)).str(MumbleProtocol.Reject.REASON));
            }
        } finally {
            closeAll(in);
        }
    }

    private static byte[] voice(int target, String sound) {
        byte[] text = sound.getBytes(StandardCharsets.US_ASCII);
        byte[] packet = new byte[2 + text.length];
        packet[0] = (byte) (VOICE | target);
        System.arraycopy(text, 0, packet, 2, text.length);
        return packet;
    }

    private static String heard(byte[] packet) {
        return new String(packet, 3, packet.length - 3, StandardCharsets.US_ASCII);
    }

    /** Sends a voice packet and then a mark, and returns what the listener heard before the mark. */
    private String sound(Peer speaker, Peer listener, byte[] packet) throws IOException {
        speaker.send(MumbleProtocol.UDP_TUNNEL, packet);
        speaker.send(MumbleProtocol.TEXT_MESSAGE, new Pb.Buf().uint(MumbleProtocol.TextMessage.SESSION, listener.session).str(MumbleProtocol.TextMessage.MESSAGE, "mark").toBytes());
        String heard = "";
        while (true) {
            int kind = listener.in.readUnsignedShort();
            byte[] payload = listener.in.readNBytes(listener.in.readInt());
            if (kind == MumbleProtocol.UDP_TUNNEL) {
                heard += heard(payload);
            }
            if (kind == MumbleProtocol.TEXT_MESSAGE) {
                return heard;
            }
        }
    }

    @Test
    void onlyTheRightPeopleHearSomeone() throws Exception {
        try (Peer ann = new Peer("ann"); Peer ben = new Peer("ben"); Peer boss = new Peer("boss")) {
            ann.join("Blue");
            ben.join("Blue");
            assertEquals("hello", sound(ann, ben, voice(0, "hello")));
            assertEquals("", sound(ann, ben, voice(0, "x".repeat(MumbleProtocol.MAX_VOICE_BYTES))), "a packet far longer than voice was passed on");
            assertEquals("", sound(ann, ben, new byte[1]));
            Mumble.User speaker = server.users.get(ann.session);
            Mumble.User listener = server.users.get(ben.session);
            for (Runnable[] change : new Runnable[][] {{() -> speaker.mute = true, () -> speaker.mute = false}, {() -> listener.deaf = true, () -> listener.deaf = false},
                    {() -> listener.selfDeaf = true, () -> listener.selfDeaf = false}, {() -> speaker.channel = 99, () -> speaker.channel = listener.channel},
                    {() -> speaker.groups = Set.of(), () -> speaker.groups = Set.of("Blue")}}) {
                change[0].run();
                assertEquals("", sound(ann, ben, voice(0, "secret")));
                change[1].run();
                assertEquals("again", sound(ann, ben, voice(0, "again")));
            }
            Pb.Buf target = new Pb.Buf().uint(MumbleProtocol.TargetField.SESSION, ben.session).uint(MumbleProtocol.TargetField.SESSION, 999);
            Pb.Buf nowhere = new Pb.Buf().uint(MumbleProtocol.TargetField.CHANNEL, 999);
            ann.send(MumbleProtocol.VOICE_TARGET, new Pb.Buf().uint(MumbleProtocol.VoiceTarget.ID, 1).bytes(MumbleProtocol.VoiceTarget.TARGETS, target.toBytes())
                    .bytes(MumbleProtocol.VoiceTarget.TARGETS, nowhere.toBytes()).bytes(MumbleProtocol.VoiceTarget.TARGETS, new byte[] {-1}).toBytes());
            assertEquals("whisper", sound(ann, ben, voice(1, "whisper")));
            assertEquals("", sound(ann, boss, voice(1, "whisper")), "a whisper reached someone else");
            Mumble.UserInfo shown = server.users().getFirst();
            assertEquals("ann Blue false false", shown.name() + " " + shown.channel() + " " + shown.muted() + " " + shown.deafened());
        }
    }

    /** A UDP socket that fails where a test asks for it. */
    private static final class FailingSocket extends DatagramSocket {
        final AtomicInteger failedReads = new AtomicInteger();
        volatile boolean isSendingBroken;
        volatile boolean isFromElsewhere;

        FailingSocket() throws SocketException {
            super(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        }

        @Override
        public void receive(DatagramPacket p) throws IOException {
            if (failedReads.getAndIncrement() == 0) {
                throw new SocketException("connection reset, as Windows says after a send that nobody took");
            }
            super.receive(p);
            if (isFromElsewhere) {
                p.setAddress(InetAddress.getByName("192.0.2.7"));
            }
        }

        @Override
        public void send(DatagramPacket p) throws IOException {
            if (isSendingBroken) {
                throw new SocketException("network is unreachable");
            }
            super.send(p);
        }
    }

    private static byte[] reply(DatagramSocket socket) throws IOException {
        DatagramPacket p = new DatagramPacket(new byte[2048], 2048);
        try {
            socket.receive(p);
            return Arrays.copyOf(p.getData(), p.getLength());
        } catch (SocketTimeoutException e) {
            return null;
        }
    }

    @Test
    void voiceGoesOnWhenUdpFails() throws Exception {
        FailingSocket udp = new FailingSocket();
        new MumbleVoice(server).listenUdp(udp);
        try (Peer ann = new Peer("ann"); Peer ben = new Peer("ben"); DatagramSocket out = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            out.connect(udp.getLocalSocketAddress());
            out.setSoTimeout(QUIET_MS);
            ann.join("Blue");
            ben.join("Blue");
            byte[] ping = {0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8};
            for (byte[] odd : List.of(new byte[] {1, 2, 3}, new byte[] {9, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8}, new byte[] {0, 9, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8},
                    new byte[] {0, 0, 9, 0, 1, 2, 3, 4, 5, 6, 7, 8}, new byte[] {0, 0, 0, 9, 1, 2, 3, 4, 5, 6, 7, 8})) {
                out.send(new DatagramPacket(odd, odd.length));
                assertNull(reply(out), Arrays.toString(odd) + " was answered");
            }
            out.send(new DatagramPacket(ping, ping.length));
            assertArrayEquals(Arrays.copyOfRange(ping, 4, 12), Arrays.copyOfRange(reply(out), 4, 12));

            udp.isFromElsewhere = true;
            byte[] strange = ben.crypt.encrypt(new byte[0]);
            out.send(new DatagramPacket(strange, strange.length));
            assertNull(reply(out));
            assertNull(server.users.get(ben.session).udpAddr, "sound from another address was taken for ben's");
            udp.isFromElsewhere = false;

            byte[] first = ben.crypt.encrypt(new byte[0]);
            out.send(new DatagramPacket(first, first.length));
            until(() -> server.users.get(ben.session).udpAddr != null, "the UDP path was not found");
            ann.send(MumbleProtocol.UDP_TUNNEL, voice(0, "over udp"));
            assertEquals("over udp", heard(ben.crypt.decrypt(reply(out))));
            udp.isSendingBroken = true;
            out.send(new DatagramPacket(ping, ping.length));
            assertNull(reply(out));
            assertEquals("over tcp", sound(ann, ben, voice(0, "over tcp")));
            udp.isSendingBroken = false;

            int left = ben.session;
            ben.socket.close();
            until(() -> !server.users.containsKey(left), "ben is still listed");
            byte[] late = ben.crypt.encrypt(voice(0, "late"));
            out.send(new DatagramPacket(late, late.length));
            assertNull(reply(out));
            byte[] own = ann.crypt.encrypt(voice(MumbleVoice.SERVER_LOOPBACK_TARGET, "echo"));
            out.send(new DatagramPacket(own, own.length));
            assertEquals("echo", heard(ann.crypt.decrypt(reply(out))));
        } finally {
            udp.close();
        }
    }
}
