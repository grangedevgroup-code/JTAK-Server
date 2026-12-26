package org.jtak.voice;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import org.jtak.net.ConnectionGuard;
import org.jtak.util.Interruptible;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.jtak.voice.MumbleProtocol.AUTHENTICATE;
import static org.jtak.voice.MumbleProtocol.CHANNEL_REMOVE;
import static org.jtak.voice.MumbleProtocol.CRYPT_SETUP;
import static org.jtak.voice.MumbleProtocol.PERMISSION_DENIED;
import static org.jtak.voice.MumbleProtocol.PERMISSION_QUERY;
import static org.jtak.voice.MumbleProtocol.PING;
import static org.jtak.voice.MumbleProtocol.REQUEST_BLOB;
import static org.jtak.voice.MumbleProtocol.TEXT_MESSAGE;
import static org.jtak.voice.MumbleProtocol.USER_REMOVE;
import static org.jtak.voice.MumbleProtocol.USER_STATE;
import static org.jtak.voice.MumbleProtocol.USER_STATS;
import static org.jtak.voice.MumbleProtocol.VERSION;
import static org.jtak.voice.MumbleProtocol.VOICE_TARGET;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What each message of a voice client may and may not change. */
class VoiceRulesTest {
    private static final byte[] DAMAGED = {(byte) 0xff};
    private static final int NOBODY = 9999;
    private static final int WAIT_MILLIS = 10_000;
    private static Mumble voice;
    private static int port;

    @BeforeAll
    static void start() throws Exception {
        voice = new Mumble("rules", (user, password, remote) -> new Mumble.Identity(user, Set.of("Red"), user.startsWith("boss")), 0, null);
        List<Mumble.Channel> channels = new ArrayList<>(List.of(new Mumble.Channel("Red", "", "Red", 0), new Mumble.Channel("Blue", "", "Blue", 1)));
        IntStream.range(0, 40).forEach(i -> channels.add(new Mumble.Channel("Open " + i, "", "", i)));
        voice.setChannels(channels);
        ServerSocket listener = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
        port = listener.getLocalPort();
        voice.serve(listener);
    }

    @AfterAll
    static void stop() {
        voice.close();
    }

    private static int channel(String name) {
        return voice.channels.values().stream().filter(c -> c.name().equals(name)).findFirst().orElseThrow().id();
    }

    private static void until(BooleanSupplier isSo) throws InterruptedException {
        Interruptible.pauseUntil(java.time.Duration.ofMillis(WAIT_MILLIS), isSo);
        assertTrue(isSo.getAsBoolean(), "it never happened");
    }

    private record Reply(int type, Pb.Msg message) {
    }

    /** A voice client that reads the replies to one message at a time. */
    private static final class Person implements AutoCloseable {
        final Socket socket = new Socket(InetAddress.getLoopbackAddress(), port);
        final DataInputStream in = new DataInputStream(socket.getInputStream());
        final DataOutputStream out = new DataOutputStream(socket.getOutputStream());

        Person() throws IOException {
            socket.setSoTimeout(WAIT_MILLIS);
        }

        Person(String name) throws IOException {
            this();
            send(AUTHENTICATE, new Pb.Buf().str(MumbleProtocol.Authenticate.USERNAME, name).bool(MumbleProtocol.Authenticate.OPUS, true).toBytes());
            replies();
        }

        void send(int type, byte[] payload) throws IOException {
            out.write(Mumble.frame(type, payload));
        }

        Reply next() throws IOException {
            int type = in.readUnsignedShort();
            byte[] payload = in.readNBytes(in.readInt());
            return new Reply(type, type == MumbleProtocol.UDP_TUNNEL ? null : Pb.parse(payload));
        }

        // Everything the server sent before it answers a ping that follows.
        List<Reply> replies() throws IOException {
            send(PING, new Pb.Buf().uint(MumbleProtocol.Ping.TIMESTAMP, NOBODY).toBytes());
            List<Reply> all = new ArrayList<>();
            for (Reply r = next(); r.type != PING; r = next()) {
                all.add(r);
            }
            return all;
        }

        List<Reply> ask(int type, byte[] payload) throws IOException {
            send(type, payload);
            return replies();
        }

        Mumble.User user() {
            return voice.users.values().stream().filter(u -> ((java.net.InetSocketAddress) u.sock.getRemoteSocketAddress()).getPort() == socket.getLocalPort())
                    .findFirst().orElseThrow();
        }

        void isLetGo() {
            org.junit.jupiter.api.Assertions.assertThrows(IOException.class, () -> {
                while (true) {
                    next();
                }
            });
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private static byte[] state(int field, long value) {
        return new Pb.Buf().uint(field, value).toBytes();
    }

    @Test
    void damagedAndUnknownRequestsChangeNothing() throws Exception {
        try (Person ann = new Person("ann")) {
            for (int type : new int[] {USER_STATE, TEXT_MESSAGE, VOICE_TARGET, REQUEST_BLOB, USER_STATS}) {
                assertEquals(List.of(), ann.ask(type, DAMAGED));
            }
            assertEquals(0, ann.ask(PERMISSION_QUERY, DAMAGED).getFirst().message.uint(MumbleProtocol.PermissionQuery.CHANNEL));
            assertEquals(List.of(), ann.ask(PERMISSION_QUERY, state(MumbleProtocol.PermissionQuery.CHANNEL, NOBODY)));
            byte[] shortNonce = new Pb.Buf().bytes(MumbleProtocol.CryptSetup.CLIENT_NONCE, new byte[15]).toBytes();
            for (byte[] resync : new byte[][] {DAMAGED, shortNonce}) {
                assertEquals(CRYPT_SETUP, ann.ask(CRYPT_SETUP, resync).getFirst().type);
            }
            assertEquals(List.of(), ann.ask(REQUEST_BLOB, new Pb.Buf().uint(MumbleProtocol.RequestBlob.USER_COMMENT, NOBODY)
                    .uint(MumbleProtocol.RequestBlob.CHANNEL_DESCRIPTION, NOBODY).toBytes()));
            assertEquals(List.of(), ann.ask(USER_STATE, new byte[0]));
            assertEquals(List.of(), ann.ask(TEXT_MESSAGE, new Pb.Buf().uint(MumbleProtocol.TextMessage.SESSION, NOBODY)
                    .uint(MumbleProtocol.TextMessage.CHANNEL, NOBODY).uint(MumbleProtocol.TextMessage.CHANNEL, channel("Blue"))
                    .str(MumbleProtocol.TextMessage.MESSAGE, "to nobody").toBytes()));
        }
    }

    @Test
    void messagesOfAWrongLengthEndTheConnection() throws Exception {
        for (int[] announced : new int[][] {{-1, 0}, {MumbleProtocol.MAX_SIGN_IN_MESSAGE_BYTES + 1, 0}}) {
            try (Person stranger = new Person()) {
                stranger.out.writeShort(PING);
                stranger.out.writeInt(announced[0]);
                stranger.isLetGo();
            }
        }
        try (Person ann = new Person("ann")) {
            ann.send(TEXT_MESSAGE, new byte[MumbleProtocol.MAX_SIGN_IN_MESSAGE_BYTES + 1]);
            ann.replies();
            ann.out.writeShort(PING);
            ann.out.writeInt(MumbleProtocol.MAX_MESSAGE_BYTES + 1);
            ann.isLetGo();
        }
        try (Person cut = new Person()) {
            cut.out.writeShort(PING);
            cut.out.writeInt(10);
            cut.out.write(1);
            cut.socket.shutdownOutput();
            cut.isLetGo();
        }
        try (Person damaged = new Person()) {
            damaged.send(VERSION, new byte[0]);
            damaged.send(PING, DAMAGED);
            assertEquals(VERSION, damaged.next().type);
            assertEquals(0, damaged.next().message.uint(MumbleProtocol.Ping.TIMESTAMP));
            damaged.send(AUTHENTICATE, DAMAGED);
            damaged.isLetGo();
        }
    }

    @Test
    void namesAreShortAndPrintable() {
        assertTrue(Mumble.validName("a".repeat(128)));
        for (String bad : List.of("", "a".repeat(129), "a\u0000", "a\u007f")) {
            assertFalse(Mumble.validName(bad), bad);
        }
    }

    @Test
    void peopleChangeOnlyThemselvesAndAdministratorsMoveMuteAndRemoveOthers() throws Exception {
        try (Person ann = new Person("ann"); Person boss = new Person("boss")) {
            Mumble.User a = ann.user();
            for (Object[] each : new Object[][] {{"Blue", false}, {"Red", true}, {"Open 1", true}}) {
                byte[] move = new Pb.Buf().uint(MumbleProtocol.UserState.SESSION, a.session).uint(MumbleProtocol.UserState.CHANNEL, channel((String) each[0])).toBytes();
                assertEquals((boolean) each[1] ? USER_STATE : PERMISSION_DENIED, boss.ask(USER_STATE, move).getLast().type, (String) each[0]);
                assertEquals((boolean) each[1], a.channel == channel((String) each[0]));
            }
            assertEquals(PERMISSION_DENIED, ann.ask(USER_STATE, state(MumbleProtocol.UserState.CHANNEL, NOBODY)).getLast().type);
            assertEquals(USER_STATE, boss.ask(USER_STATE, state(MumbleProtocol.UserState.CHANNEL, channel("Blue"))).getLast().type, "an administrator may enter every channel");
            byte[] own = new Pb.Buf().bool(MumbleProtocol.UserState.MUTE, true).bool(MumbleProtocol.UserState.DEAF, true).toBytes();
            ann.replies();
            assertEquals(List.of(), ann.ask(USER_STATE, own));
            assertFalse(a.mute || a.deaf, "someone set the mark that only administrators set");
            byte[] others = new Pb.Buf().uint(MumbleProtocol.UserState.SESSION, a.session).bool(MumbleProtocol.UserState.SELF_MUTE, true)
                    .bool(MumbleProtocol.UserState.SELF_DEAF, true).str(MumbleProtocol.UserState.COMMENT, "mine")
                    .uint(MumbleProtocol.UserState.LISTEN_ADD, channel("Red")).toBytes();
            assertEquals(List.of(), boss.ask(USER_STATE, others));
            assertFalse(a.selfMute || a.selfDeaf || !a.comment.isEmpty() || !a.listening.isEmpty(), "an administrator spoke for someone else");

            assertFalse(voice.users().getFirst().muted());
            assertFalse(voice.users().getFirst().deafened());
            byte[] muteOnly = new Pb.Buf().uint(MumbleProtocol.UserState.SESSION, a.session).bool(MumbleProtocol.UserState.MUTE, true).toBytes();
            boss.ask(USER_STATE, muteOnly);
            assertTrue(voice.users().getFirst().muted());
            assertFalse(voice.users().getFirst().deafened());
            boss.ask(USER_STATE, new Pb.Buf().uint(MumbleProtocol.UserState.SESSION, a.session).bool(MumbleProtocol.UserState.DEAF, true).toBytes());
            assertTrue(voice.users().getFirst().deafened());

            assertEquals(PERMISSION_DENIED, boss.ask(USER_REMOVE, DAMAGED).getLast().type);
            assertEquals(PERMISSION_DENIED, boss.ask(CHANNEL_REMOVE, new byte[0]).getLast().type);
            boss.send(USER_REMOVE, new Pb.Buf().uint(MumbleProtocol.UserRemove.SESSION, a.session).str(MumbleProtocol.UserRemove.REASON, "off duty").toBytes());
            Reply last = ann.next();
            while (last.type != USER_REMOVE) {
                last = ann.next();
            }
            assertEquals("off duty", last.message.str(MumbleProtocol.UserRemove.REASON));
        }
    }

    @Test
    void mutingYourselfIsShownWithAndWithoutDeafness() throws Exception {
        try (Person ann = new Person("ann")) {
            ann.ask(USER_STATE, state(MumbleProtocol.UserState.SELF_MUTE, 1));
            assertTrue(voice.users().getFirst().muted());
            assertFalse(voice.users().getFirst().deafened());
            ann.ask(USER_STATE, state(MumbleProtocol.UserState.SELF_DEAF, 1));
            assertTrue(voice.users().getFirst().deafened());
            ann.ask(USER_STATE, state(MumbleProtocol.UserState.SELF_MUTE, 0));
            assertFalse(voice.users().getFirst().deafened(), "someone who speaks again is still deaf");
        }
    }

    @Test
    void aPersonListensToAtMostThirtyTwoOtherChannels() throws Exception {
        try (Person ann = new Person("ann")) {
            Pb.Buf all = new Pb.Buf().uint(MumbleProtocol.UserState.LISTEN_ADD, NOBODY).uint(MumbleProtocol.UserState.LISTEN_ADD, channel("Blue"));
            IntStream.range(0, 40).forEach(i -> all.uint(MumbleProtocol.UserState.LISTEN_ADD, channel("Open " + i)));
            ann.ask(USER_STATE, all.toBytes());
            assertEquals(32, ann.user().listening.size());
            assertFalse(ann.user().listening.contains(channel("Blue")));
        }
    }

    private static byte[] target(int id, byte[]... parts) {
        Pb.Buf b = new Pb.Buf().uint(MumbleProtocol.VoiceTarget.ID, id);
        for (byte[] part : parts) {
            b.bytes(MumbleProtocol.VoiceTarget.TARGETS, part);
        }
        return b.toBytes();
    }

    @Test
    void whisperTargetsAreKeptByNumber() throws Exception {
        try (Person ann = new Person("ann")) {
            byte[] room = state(MumbleProtocol.TargetField.CHANNEL, channel("Red"));
            byte[] tree = new Pb.Buf().uint(MumbleProtocol.TargetField.CHANNEL, 0).bool(MumbleProtocol.TargetField.CHILDREN, true).toBytes();
            byte[] person = state(MumbleProtocol.TargetField.SESSION, ann.user().session);
            for (int id = 0; id <= 31; id++) {
                ann.ask(VOICE_TARGET, target(id, DAMAGED, tree, room));
            }
            assertEquals(30, ann.user().targets.size());
            assertTrue(ann.user().targets.get(30).children());
            ann.ask(VOICE_TARGET, target(30, person));
            assertEquals(new Mumble.Target(List.of(ann.user().session), List.of(), false), ann.user().targets.get(30));
            ann.ask(VOICE_TARGET, target(30));
            assertEquals(29, ann.user().targets.size());
        }
    }

    @Test
    void textIsShortUnlessItHoldsAPicture() throws Exception {
        try (Person ann = new Person("ann"); Person ben = new Person("ben")) {
            for (Object[] each : new Object[][] {{"x".repeat(5000), true}, {"x".repeat(5001), false}, {"<img" + "x".repeat(5001), true}, {"<img" + "x".repeat(131_072), false}}) {
                byte[] text = new Pb.Buf().uint(MumbleProtocol.TextMessage.TREE, 0).uint(MumbleProtocol.TextMessage.TREE, 0)
                        .str(MumbleProtocol.TextMessage.MESSAGE, (String) each[0]).toBytes();
                boolean isDenied = ann.ask(TEXT_MESSAGE, text).stream().anyMatch(r -> r.type == PERMISSION_DENIED);
                assertEquals(each[1], !isDenied, "a text of " + ((String) each[0]).length() + " characters");
                assertEquals((boolean) each[1] ? 1 : 0, ben.replies().stream().filter(r -> r.type == TEXT_MESSAGE).count());
            }
        }
    }

    @Test
    void onlyAChangedAccountIsDisconnected() throws Exception {
        Mumble.Identity same = new Mumble.Identity("ann", Set.of("Red"), false);
        for (Mumble.Identity changed : new Mumble.Identity[] {null, new Mumble.Identity("ann", Set.of("Red"), true), new Mumble.Identity("ann", Set.of("Blue"), false)}) {
            try (Person ann = new Person("ann"); Person ben = new Person("ben")) {
                voice.recheck("ann", same);
                assertEquals(List.of(), ann.replies().stream().filter(r -> r.type == USER_REMOVE).toList());
                voice.recheck("ANN", changed);
                until(() -> voice.users().stream().noneMatch(u -> u.name().equals("ann")));
                assertTrue(voice.users().stream().anyMatch(u -> u.name().equals("ben")));
                assertTrue(ben.socket.isConnected());
            }
            until(() -> voice.users().isEmpty());
        }
    }

    @Test
    void theVoicePortOpensOnEveryAddressWhenNoneIsGiven() throws Exception {
        for (String everywhere : new String[] {null, " "}) {
            javax.net.ssl.SSLServerSocket tcp = (javax.net.ssl.SSLServerSocket) javax.net.ssl.SSLServerSocketFactory.getDefault()
                    .createServerSocket(0, 5, InetAddress.getLoopbackAddress());
            try (Mumble small = Mumble.start("small", (user, password, remote) -> null, 5, "Hello", tcp, everywhere, 0, ConnectionGuard.uncapped())) {
                assertTrue(small.udp.getLocalAddress().isAnyLocalAddress());
            }
            assertTrue(tcp.isClosed());
        }
    }
}
