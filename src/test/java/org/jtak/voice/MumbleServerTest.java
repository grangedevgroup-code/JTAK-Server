package org.jtak.voice;

import org.jtak.Config;
import org.jtak.Server;
import org.jtak.TestPorts;
import org.jtak.net.Tls;
import org.jtak.util.Interruptible;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The voice server through a real TLS Mumble client: sign-in, group channels, voice routing, UDP and kicking. */
class MumbleServerTest {
    private static final String PASSWORD = "Voice-pass-1";
    private static final long REPLY_MILLIS = 5000;
    private static final long SILENCE_MILLIS = 400;
    private static final int NO_SESSION = 9999;
    private static String welcome = "Test voice";
    static Path dir;
    static Server server;
    static int voicePort;
    static int http;
    static SSLContext trust;

    @BeforeAll
    static void start() throws Exception {
        dir = Files.createTempDirectory("jtak-voice");
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = 0;
        c.udpPort = 0;
        c.tlsPort = 0;
        c.httpPort = freePort();
        c.httpsPort = 0;
        c.enrollPort = 0;
        c.multicastEnabled = false;
        voicePort = TestPorts.free();
        http = c.httpPort;
        c.voice = new java.util.LinkedHashMap<>(Json.map("enabled", true, "port", voicePort, "welcome", "Test voice"));
        c.calls = new java.util.LinkedHashMap<>(Json.map("turnPort", -1));
        c.handshakeTimeoutSec = 1;
        c.save(dir.resolve("config.json"));
        System.setProperty("jtak.localAgent", "false");
        server = new Server(dir, "test");
        server.directory.putUser("ann", PASSWORD, false, List.of("Red"), List.of("Red"));
        server.directory.putUser("ben", PASSWORD, false, List.of("Red"), List.of("Red"));
        server.directory.putUser("cat", PASSWORD, false, List.of("Blue"), List.of("Blue"));
        server.directory.putUser("boss", PASSWORD, true, List.of("Ops"), List.of("Ops"));
        server.start();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setCertificateEntry("ca", server.ca.cert());
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        trust = SSLContext.getInstance("TLS");
        trust.init(null, tmf.getTrustManagers(), null);
    }

    static int freePort() throws IOException {
        return TestPorts.free();
    }

    @AfterAll
    static void stop() {
        server.close();
    }

    /** A Mumble client that records every control message by type. */
    static final class Client implements AutoCloseable {
        final SSLSocket sock;
        final DataOutputStream out;
        final LinkedBlockingQueue<Object[]> in = new LinkedBlockingQueue<>();
        int session;
        Map<String, Integer> channels = new HashMap<>();
        /** The sessions the server showed during sign-in and did not take back. */
        final Set<Integer> shown = new HashSet<>();
        byte[] key;
        byte[] serverNonce;
        byte[] clientNonce;
        String rejected;

        Client(String user, String password) throws Exception {
            this(user, password, voicePort);
        }

        Client(String user, String password, int port) throws Exception {
            sock = (SSLSocket) trust.getSocketFactory().createSocket("127.0.0.1", port);
            sock.setSoTimeout(10_000);
            out = new DataOutputStream(sock.getOutputStream());
            DataInputStream din = new DataInputStream(sock.getInputStream());
            Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        int t = din.readUnsignedShort();
                        byte[] p = new byte[din.readInt()];
                        din.readFully(p);
                        in.add(new Object[] {t, p});
                    }
                } catch (IOException e) {
                    in.add(new Object[] {-1, new byte[0]});
                }
            });
            send(MumbleProtocol.VERSION, new Pb.Buf().uint(1, 1 << 16 | 5 << 8).str(2, "test").toBytes());
            send(MumbleProtocol.AUTHENTICATE, new Pb.Buf().str(1, user).str(2, password).bool(5, true).toBytes());
            while (true) {
                Object[] m = next(5000);
                assertNotNull(m, "no reply to sign-in");
                int t = (int) m[0];
                Pb.Msg msg = Pb.parse((byte[]) m[1]);
                if (t == MumbleProtocol.REJECT) {
                    rejected = msg.str(2);
                    return;
                }
                if (t == -1) {
                    rejected = "closed";
                    return;
                }
                if (t == MumbleProtocol.CRYPT_SETUP) {
                    key = msg.bytes(1);
                    clientNonce = msg.bytes(2);
                    serverNonce = msg.bytes(3);
                }
                if (t == MumbleProtocol.CHANNEL_STATE) {
                    channels.put(msg.str(3), (int) msg.uint(1));
                }
                if (t == MumbleProtocol.USER_STATE) {
                    shown.add((int) msg.uint(MumbleProtocol.UserState.SESSION));
                }
                if (t == MumbleProtocol.USER_REMOVE) {
                    shown.remove((int) msg.uint(MumbleProtocol.UserRemove.SESSION));
                }
                if (t == MumbleProtocol.SERVER_SYNC) {
                    session = (int) msg.uint(1);
                    assertEquals(welcome, msg.str(3));
                    return;
                }
            }
        }

        void send(int type, byte[] payload) throws IOException {
            synchronized (out) {
                out.writeShort(type);
                out.writeInt(payload.length);
                out.write(payload);
                out.flush();
            }
        }

        Object[] next(long ms) throws InterruptedException {
            return in.poll(ms, TimeUnit.MILLISECONDS);
        }

        /** Waits for a message of the given type and returns its payload, or null. */
        byte[] await(int type, long ms) throws InterruptedException {
            long end = System.currentTimeMillis() + ms;
            while (System.currentTimeMillis() < end) {
                Object[] m = next(Math.max(1, end - System.currentTimeMillis()));
                if (m != null && (int) m[0] == type) {
                    return (byte[]) m[1];
                }
            }
            return null;
        }

        void join(String channel) throws IOException {
            send(MumbleProtocol.USER_STATE, new Pb.Buf().uint(5, channels.get(channel)).toBytes());
        }

        /** Joins a channel and waits until the server says so, because voice does not wait for it. */
        void enter(String channel) throws Exception {
            join(channel);
            stateOf(this, session, MumbleProtocol.UserState.CHANNEL);
        }

        @Override
        public void close() throws IOException {
            sock.close();
        }
    }

    private static byte[] opus(int seq, String body) {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        b.write(4 << 5);
        MumbleVoice.appendVarint(b, seq);
        b.writeBytes(body.getBytes(StandardCharsets.UTF_8));
        return b.toByteArray();
    }

    @Test
    void signInChannelsAndVoiceRouting() throws Exception {
        try (Client bad = new Client("ann", "wrong-password")) {
            assertNotNull(bad.rejected, "a wrong password was accepted");
        }
        try (Client ann = new Client("ann", PASSWORD); Client ben = new Client("ben", PASSWORD);
             Client cat = new Client("cat", PASSWORD)) {
            assertNull(ann.rejected);
            assertTrue(ann.channels.containsKey("Red") && ann.channels.containsKey("Blue"), "groups are not channels: " + ann.channels);
            assertEquals(16, ann.key.length);

            cat.join("Red");
            byte[] denied = cat.await(MumbleProtocol.PERMISSION_DENIED, 3000);
            assertNotNull(denied, "a Blue member entered the Red channel");

            ann.enter("Red");
            ben.enter("Red");
            cat.enter("Blue");
            Thread.sleep(300);
            ann.in.clear();
            ben.in.clear();
            cat.in.clear();

            ann.send(MumbleProtocol.UDP_TUNNEL, opus(1, "hello red"));
            byte[] heard = ben.await(MumbleProtocol.UDP_TUNNEL, 3000);
            assertNotNull(heard, "ben did not hear ann in the same channel");
            assertEquals(4 << 5, heard[0] & 0xff);
            assertEquals(ann.session, heard[1]);
            assertTrue(new String(heard, StandardCharsets.UTF_8).endsWith("hello red"));
            assertNull(cat.await(MumbleProtocol.UDP_TUNNEL, 500), "cat heard a channel she is not in");

            ann.send(MumbleProtocol.USER_STATE, new Pb.Buf().bool(9, true).toBytes());
            Thread.sleep(200);
            ben.in.clear();
            ann.send(MumbleProtocol.UDP_TUNNEL, opus(2, "muted"));
            assertNull(ben.await(MumbleProtocol.UDP_TUNNEL, 500), "a self-muted user was heard");

            HttpResponse<String> st = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http + "/api/voice"))
                    .header("Authorization", "Basic " + Base64.getEncoder().encodeToString(("boss:" + PASSWORD).getBytes(StandardCharsets.UTF_8))).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, st.statusCode());
            Map<String, Object> status = Json.parseObject(st.body());
            assertEquals(true, status.get("enabled"));
            assertEquals(3, Json.objects(status, "users").size());
        }
    }

    @Test
    void udpVoiceAndPing() throws Exception {
        try (Client ann = new Client("ann", PASSWORD); Client ben = new Client("ben", PASSWORD);
             DatagramSocket au = new DatagramSocket(0, InetAddress.getLoopbackAddress());
             DatagramSocket bu = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            ann.enter("Red");
            ben.enter("Red");
            Thread.sleep(300);
            InetSocketAddress srv = new InetSocketAddress("127.0.0.1", voicePort);
            au.setSoTimeout(3000);
            bu.setSoTimeout(3000);
            byte[] ping = {0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8};
            au.send(new DatagramPacket(ping, 12, srv));
            DatagramPacket pr = new DatagramPacket(new byte[64], 64);
            au.receive(pr);
            assertEquals(24, pr.getLength());
            assertArrayEquals(Arrays.copyOfRange(ping, 4, 12), Arrays.copyOfRange(pr.getData(), 4, 12));

            OcbCrypt ac = mirror(ann);
            OcbCrypt bc = mirror(ben);
            byte[] hello = ac.encrypt(new byte[] {0x20, 0, 0});
            au.send(new DatagramPacket(hello, hello.length, srv));
            byte[] hb = bc.encrypt(new byte[] {0x20, 0, 0});
            bu.send(new DatagramPacket(hb, hb.length, srv));
            DatagramPacket echo = new DatagramPacket(new byte[2048], 2048);
            au.receive(echo);
            assertNotNull(ac.decrypt(Arrays.copyOf(echo.getData(), echo.getLength())), "the UDP ping echo did not decrypt");
            bu.receive(new DatagramPacket(new byte[2048], 2048));

            byte[] v = ac.encrypt(opus(1, "over udp"));
            au.send(new DatagramPacket(v, v.length, srv));
            DatagramPacket got = new DatagramPacket(new byte[2048], 2048);
            bu.receive(got);
            byte[] plain = bc.decrypt(Arrays.copyOf(got.getData(), got.getLength()));
            assertNotNull(plain, "ben could not decrypt the relayed voice");
            assertEquals(ann.session, plain[1]);
            assertTrue(new String(plain, StandardCharsets.UTF_8).endsWith("over udp"));

            byte[] forged = v.clone();
            forged[forged.length - 1] ^= 1;
            au.send(new DatagramPacket(forged, forged.length, srv));
            try {
                DatagramPacket x = new DatagramPacket(new byte[2048], 2048);
                bu.setSoTimeout(500);
                bu.receive(x);
                assertNull(bc.decrypt(Arrays.copyOf(x.getData(), x.getLength())), "a forged packet was relayed");
            } catch (SocketTimeoutException e) {
                assertTrue(true);
            }
        }
    }

    /** A client that sends voice over TCP can no longer be reached over UDP, until it sends a UDP packet again. */
    @Test
    void voiceFollowsTheWayAClientLastUsed() throws Exception {
        try (Client ann = new Client("ann", PASSWORD); Client ben = new Client("ben", PASSWORD); DatagramSocket udp = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            ann.enter("Red");
            ben.enter("Red");
            udp.setSoTimeout(3000);
            OcbCrypt crypt = mirror(ben);
            for (int round = 0; round < 2; round++) {
                byte[] ping = crypt.encrypt(new byte[] {0x20, 0, 0});
                udp.send(new DatagramPacket(ping, ping.length, new InetSocketAddress("127.0.0.1", voicePort)));
                DatagramPacket echo = new DatagramPacket(new byte[2048], 2048);
                udp.receive(echo);
                assertNotNull(crypt.decrypt(Arrays.copyOf(echo.getData(), echo.getLength())));
                ann.send(MumbleProtocol.UDP_TUNNEL, opus(1, "for udp"));
                DatagramPacket voice = new DatagramPacket(new byte[2048], 2048);
                udp.receive(voice);
                assertTrue(new String(crypt.decrypt(Arrays.copyOf(voice.getData(), voice.getLength())), StandardCharsets.UTF_8).endsWith("for udp"), "round " + round);
                ben.send(MumbleProtocol.UDP_TUNNEL, opus(1, "over tcp"));
                assertNotNull(ann.await(MumbleProtocol.UDP_TUNNEL, 3000));
                ann.send(MumbleProtocol.UDP_TUNNEL, opus(2, "for tcp"));
                byte[] tunnel = ben.await(MumbleProtocol.UDP_TUNNEL, 3000);
                assertNotNull(tunnel, "voice still goes to the lost address in round " + round);
                assertTrue(new String(tunnel, StandardCharsets.UTF_8).endsWith("for tcp"));
            }
        }
    }

    /** A client-side crypt state from the keys the server sent. */
    private static OcbCrypt mirror(Client c) {
        OcbCrypt o = new OcbCrypt(c.key);
        System.arraycopy(c.clientNonce, 0, o.encryptIv, 0, 16);
        System.arraycopy(c.serverNonce, 0, o.decryptIv, 0, 16);
        return o;
    }

    @Test
    void deletingAnAccountEndsItsVoiceConnection() throws Exception {
        server.directory.putUser("temp", PASSWORD, false, List.of("Blue"), List.of("Blue"));
        try (Client temp = new Client("temp", PASSWORD)) {
            assertNull(temp.rejected);
            server.directory.deleteUser("temp");
            assertNotNull(temp.await(-1, 5000), "a deleted account stayed in voice");
        }
    }

    @Test
    void aNewPasswordEndsTheVoiceConnection() throws Exception {
        server.directory.putUser("newpass", PASSWORD, false, List.of("Blue"), List.of("Blue"));
        try (Client old = new Client("newpass", PASSWORD)) {
            assertNull(old.rejected);
            server.directory.setPassword("newpass", PASSWORD + "2");
            assertNotNull(old.await(-1, REPLY_MILLIS), "someone who only knows the old password stayed in voice");
        }
    }

    // Waits for a message of a type whose content passes the check.
    private static Pb.Msg awaitThat(Client c, int type, java.util.function.Predicate<Pb.Msg> check) throws Exception {
        for (byte[] raw = c.await(type, REPLY_MILLIS); raw != null; raw = c.await(type, REPLY_MILLIS)) {
            Pb.Msg m = Pb.parse(raw);
            if (check.test(m)) {
                return m;
            }
        }
        throw new AssertionError("no message of type " + type + " that fits");
    }

    private static Pb.Msg stateOf(Client seenBy, int session, int field) throws Exception {
        return awaitThat(seenBy, MumbleProtocol.USER_STATE, m -> m.uint(MumbleProtocol.UserState.SESSION) == session && m.has(field));
    }

    @Test
    void statesReachEveryoneAndAdminsManageOthers() throws Exception {
        try (Client ann = new Client("ann", PASSWORD); Client ben = new Client("ben", PASSWORD); Client boss = new Client("boss", PASSWORD)) {
            ann.send(MumbleProtocol.USER_STATE, new Pb.Buf().bool(MumbleProtocol.UserState.SELF_DEAF, true).toBytes());
            assertTrue(stateOf(ben, ann.session, MumbleProtocol.UserState.SELF_DEAF).bool(MumbleProtocol.UserState.SELF_MUTE), "deafened users must be muted too");
            ann.send(MumbleProtocol.USER_STATE, new Pb.Buf().bool(MumbleProtocol.UserState.SELF_MUTE, false).toBytes());
            stateOf(ben, ann.session, MumbleProtocol.UserState.SELF_MUTE);
            ann.send(MumbleProtocol.USER_STATE, new Pb.Buf().bool(MumbleProtocol.UserState.SELF_DEAF, false).toBytes());
            stateOf(ben, ann.session, MumbleProtocol.UserState.SELF_DEAF);
            ann.send(MumbleProtocol.USER_STATE, new Pb.Buf().str(MumbleProtocol.UserState.COMMENT, "c".repeat(200_000)).toBytes());
            assertTrue(stateOf(ben, ann.session, MumbleProtocol.UserState.COMMENT).str(MumbleProtocol.UserState.COMMENT).length() < 200_000);
            ann.send(MumbleProtocol.USER_STATE, new Pb.Buf().uint(MumbleProtocol.UserState.LISTEN_ADD, ann.channels.get("Red"))
                    .uint(MumbleProtocol.UserState.LISTEN_ADD, ann.channels.get("Blue")).toBytes());
            assertEquals(List.of((long) ann.channels.get("Red")),
                    stateOf(ben, ann.session, MumbleProtocol.UserState.LISTEN_ADD).uints(MumbleProtocol.UserState.LISTEN_ADD));
            ben.enter("Red");
            stateOf(ann, ben.session, MumbleProtocol.UserState.CHANNEL);
            ben.send(MumbleProtocol.UDP_TUNNEL, opus(1, "listen"));
            assertNotNull(ann.await(MumbleProtocol.UDP_TUNNEL, REPLY_MILLIS), "a listener outside the channel heard nothing");

            try (Client late = new Client("cat", PASSWORD)) {
                assertNull(late.rejected);
            }
            ann.send(MumbleProtocol.USER_STATE, new Pb.Buf().uint(MumbleProtocol.UserState.LISTEN_REMOVE, ann.channels.get("Red")).toBytes());
            stateOf(ben, ann.session, MumbleProtocol.UserState.LISTEN_REMOVE);

            byte[] silence = new Pb.Buf().uint(MumbleProtocol.UserState.SESSION, ann.session).bool(MumbleProtocol.UserState.MUTE, true)
                    .bool(MumbleProtocol.UserState.DEAF, true).toBytes();
            ben.send(MumbleProtocol.USER_STATE, silence);
            assertNotNull(ben.await(MumbleProtocol.PERMISSION_DENIED, REPLY_MILLIS), "a member muted someone else");
            boss.send(MumbleProtocol.USER_STATE, silence);
            assertTrue(stateOf(ben, ann.session, MumbleProtocol.UserState.DEAF).bool(MumbleProtocol.UserState.MUTE));
            try (Client late = new Client("cat", PASSWORD)) {
                assertNull(late.rejected);
                late.send(MumbleProtocol.USER_STATE, new Pb.Buf().uint(MumbleProtocol.UserState.SESSION, NO_SESSION).toBytes());
            }
            ben.send(MumbleProtocol.USER_REMOVE, new Pb.Buf().uint(MumbleProtocol.UserRemove.SESSION, ann.session).toBytes());
            assertNotNull(ben.await(MumbleProtocol.PERMISSION_DENIED, REPLY_MILLIS), "a member removed someone else");
            boss.send(MumbleProtocol.USER_REMOVE, new Pb.Buf().uint(MumbleProtocol.UserRemove.SESSION, ann.session).toBytes());
            assertEquals("removed by boss", awaitThat(ann, MumbleProtocol.USER_REMOVE,
                    m -> m.uint(MumbleProtocol.UserRemove.SESSION) == ann.session).str(MumbleProtocol.UserRemove.REASON));
        }
    }

    @Test
    void numbersInVoicePacketsUseTheShortestForm() {
        Map<Long, String> forms = Map.of(127L, "7f", 128L, "8080", 16383L, "bfff", 16384L, "c04000", 2097151L, "dfffff",
                2097152L, "e0200000", 268435455L, "efffffff", 268435456L, "f010000000");
        forms.forEach((number, form) -> {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            MumbleVoice.appendVarint(b, number);
            assertEquals(form, java.util.HexFormat.of().formatHex(b.toByteArray()), number.toString());
        });
    }

    @Test
    void aPingIsAnsweredBeforeSignIn() throws Exception {
        try (SSLSocket s = (SSLSocket) trust.getSocketFactory().createSocket("127.0.0.1", voicePort);
             DataOutputStream out = new DataOutputStream(s.getOutputStream());
             DataInputStream in = new DataInputStream(s.getInputStream())) {
            s.setSoTimeout((int) REPLY_MILLIS);
            byte[] ping = new Pb.Buf().uint(MumbleProtocol.Ping.TIMESTAMP, 77).toBytes();
            out.writeShort(MumbleProtocol.PING);
            out.writeInt(ping.length);
            out.write(ping);
            assertEquals(MumbleProtocol.VERSION, in.readUnsignedShort());
            in.skipNBytes(in.readInt());
            assertEquals(MumbleProtocol.PING, in.readUnsignedShort());
            assertEquals(77, Pb.parse(in.readNBytes(in.readInt())).uint(MumbleProtocol.Ping.TIMESTAMP));
            out.writeShort(MumbleProtocol.TEXT_MESSAGE);
            out.writeInt(0);
            assertEquals(-1, in.read(), "someone who did not sign in stayed connected");
        }
    }

    @Test
    void requestsAreAnswered() throws Exception {
        server.directory.putGroup("Red", "Fire crews");
        server.voice.refreshChannels();
        try (Client ann = new Client("ann", PASSWORD); Client ben = new Client("ben", PASSWORD)) {
            int red = ann.channels.get("Red");
            for (byte[] ping : new byte[][] {new Pb.Buf().uint(MumbleProtocol.Ping.TIMESTAMP, 77).toBytes(), {(byte) 0xff}}) {
                ann.send(MumbleProtocol.PING, ping);
                assertEquals(ping.length > 1 ? 77 : 0, Pb.parse(ann.await(MumbleProtocol.PING, REPLY_MILLIS)).uint(MumbleProtocol.Ping.TIMESTAMP));
            }
            long[] rights = new long[2];
            for (int i = 0; i < 2; i++) {
                int channel = i == 0 ? red : ann.channels.get("Blue");
                ann.send(MumbleProtocol.PERMISSION_QUERY, new Pb.Buf().uint(MumbleProtocol.PermissionQuery.CHANNEL, channel).toBytes());
                rights[i] = awaitThat(ann, MumbleProtocol.PERMISSION_QUERY, m -> m.uint(MumbleProtocol.PermissionQuery.CHANNEL) == channel)
                        .uint(MumbleProtocol.PermissionQuery.PERMISSIONS);
            }
            assertTrue(rights[0] > rights[1], "a closed channel gives as many rights as an open one");
            ann.send(MumbleProtocol.CRYPT_SETUP, new byte[0]);
            assertEquals(16, Pb.parse(ann.await(MumbleProtocol.CRYPT_SETUP, REPLY_MILLIS)).bytes(MumbleProtocol.CryptSetup.SERVER_NONCE).length);
            ann.send(MumbleProtocol.CRYPT_SETUP, new Pb.Buf().bytes(MumbleProtocol.CryptSetup.CLIENT_NONCE, new byte[16]).toBytes());
            ann.send(MumbleProtocol.USER_STATS, new Pb.Buf().uint(MumbleProtocol.UserStats.SESSION, NO_SESSION).toBytes());
            ann.send(MumbleProtocol.USER_STATS, new Pb.Buf().uint(MumbleProtocol.UserStats.SESSION, ben.session).toBytes());
            assertTrue(Pb.parse(ann.await(MumbleProtocol.USER_STATS, REPLY_MILLIS)).bool(MumbleProtocol.UserStats.OPUS));
            ben.send(MumbleProtocol.USER_STATE, new Pb.Buf().str(MumbleProtocol.UserState.COMMENT, "on call").toBytes());
            stateOf(ann, ben.session, MumbleProtocol.UserState.COMMENT);
            ann.send(MumbleProtocol.REQUEST_BLOB, new Pb.Buf().uint(MumbleProtocol.RequestBlob.USER_COMMENT, ben.session)
                    .uint(MumbleProtocol.RequestBlob.CHANNEL_DESCRIPTION, red).toBytes());
            assertEquals("on call", stateOf(ann, ben.session, MumbleProtocol.UserState.COMMENT).str(MumbleProtocol.UserState.COMMENT));
            assertEquals("Fire crews", Pb.parse(ann.await(MumbleProtocol.CHANNEL_STATE, REPLY_MILLIS)).str(MumbleProtocol.ChannelState.DESCRIPTION));
            for (int type : new int[] {MumbleProtocol.USER_STATE, MumbleProtocol.TEXT_MESSAGE, MumbleProtocol.VOICE_TARGET, MumbleProtocol.REQUEST_BLOB, 99}) {
                ann.send(type, new byte[] {(byte) 0xff});
            }
            ann.send(MumbleProtocol.PING, new byte[0]);
            assertNotNull(ann.await(MumbleProtocol.PING, REPLY_MILLIS), "a damaged message ended the connection");
        }
    }

    @Test
    void textAndWhispersStayInOpenChannels() throws Exception {
        try (Client ann = new Client("ann", PASSWORD); Client ben = new Client("ben", PASSWORD); Client cat = new Client("cat", PASSWORD)) {
            ann.enter("Red");
            ben.enter("Red");
            cat.enter("Blue");
            awaitThat(ann, MumbleProtocol.USER_STATE, m -> m.uint(MumbleProtocol.UserState.SESSION) == cat.session
                    && m.uint(MumbleProtocol.UserState.CHANNEL) == ann.channels.get("Blue"));
            Pb.Buf everywhere = new Pb.Buf().uint(MumbleProtocol.TextMessage.TREE, 0).str(MumbleProtocol.TextMessage.MESSAGE, "to all");
            ann.send(MumbleProtocol.TEXT_MESSAGE, everywhere.toBytes());
            assertEquals("to all", Pb.parse(ben.await(MumbleProtocol.TEXT_MESSAGE, REPLY_MILLIS)).str(MumbleProtocol.TextMessage.MESSAGE));
            assertNull(cat.await(MumbleProtocol.TEXT_MESSAGE, SILENCE_MILLIS), "a closed channel got the message");
            ann.send(MumbleProtocol.TEXT_MESSAGE, new Pb.Buf().uint(MumbleProtocol.TextMessage.CHANNEL, ann.channels.get("Red"))
                    .str(MumbleProtocol.TextMessage.MESSAGE, "to red").toBytes());
            assertNotNull(ben.await(MumbleProtocol.TEXT_MESSAGE, REPLY_MILLIS));
            ann.send(MumbleProtocol.TEXT_MESSAGE, new Pb.Buf().uint(MumbleProtocol.TextMessage.SESSION, ben.session)
                    .str(MumbleProtocol.TextMessage.MESSAGE, "to ben").toBytes());
            assertNotNull(ben.await(MumbleProtocol.TEXT_MESSAGE, REPLY_MILLIS));
            ann.send(MumbleProtocol.TEXT_MESSAGE, new Pb.Buf().uint(MumbleProtocol.TextMessage.SESSION, ben.session).toBytes());
            ann.send(MumbleProtocol.TEXT_MESSAGE, new Pb.Buf().str(MumbleProtocol.TextMessage.MESSAGE, "x".repeat(100_000)).toBytes());
            assertEquals(MumbleProtocol.DenyType.TEXT_TOO_LONG,
                    Pb.parse(ann.await(MumbleProtocol.PERMISSION_DENIED, REPLY_MILLIS)).uint(MumbleProtocol.PermissionDenied.TYPE));
            assertNull(ben.await(MumbleProtocol.TEXT_MESSAGE, SILENCE_MILLIS), "an empty message was passed on");

            byte[] tree = new Pb.Buf().uint(MumbleProtocol.TargetField.CHANNEL, 0).bool(MumbleProtocol.TargetField.CHILDREN, true).toBytes();
            byte[] person = new Pb.Buf().uint(MumbleProtocol.TargetField.SESSION, ben.session).toBytes();
            byte[] room = new Pb.Buf().uint(MumbleProtocol.TargetField.CHANNEL, ann.channels.get("Red")).toBytes();
            int id = 1;
            for (byte[] target : new byte[][] {tree, person, room}) {
                ann.send(MumbleProtocol.VOICE_TARGET, new Pb.Buf().uint(MumbleProtocol.VoiceTarget.ID, id)
                        .bytes(MumbleProtocol.VoiceTarget.TARGETS, target).toBytes());
                byte[] whisper = opus(id, "whisper");
                whisper[0] |= (byte) id;
                ann.send(MumbleProtocol.UDP_TUNNEL, whisper);
                assertNotNull(ben.await(MumbleProtocol.UDP_TUNNEL, REPLY_MILLIS), "voice target " + id + " reached nobody");
                id++;
            }
            assertNull(cat.await(MumbleProtocol.UDP_TUNNEL, SILENCE_MILLIS), "a whisper reached a closed channel");
            ann.send(MumbleProtocol.VOICE_TARGET, new Pb.Buf().uint(MumbleProtocol.VoiceTarget.ID, 1).toBytes());
            ann.send(MumbleProtocol.VOICE_TARGET, new Pb.Buf().uint(MumbleProtocol.VoiceTarget.ID, 99).toBytes());
            byte[] gone = opus(9, "gone");
            gone[0] |= 1;
            ann.send(MumbleProtocol.UDP_TUNNEL, gone);
            ann.send(MumbleProtocol.UDP_TUNNEL, new byte[1]);
            assertNull(ben.await(MumbleProtocol.UDP_TUNNEL, SILENCE_MILLIS), "a removed voice target still works");
            byte[] loop = opus(10, "loop");
            loop[0] |= 31;
            ann.send(MumbleProtocol.UDP_TUNNEL, loop);
            assertNotNull(ann.await(MumbleProtocol.UDP_TUNNEL, REPLY_MILLIS), "the loopback test is silent");
        }
    }

    @Test
    void changedGroupsChangeTheChannels() throws Exception {
        server.directory.putGroup("Short", "");
        server.directory.putUser("ann", PASSWORD, false, List.of("Red", "Short"), List.of("Red", "Short"));
        server.voice.refreshChannels();
        try (Client ann = new Client("ann", PASSWORD); Client ben = new Client("ben", PASSWORD)) {
            ann.join("Short");
            stateOf(ben, ann.session, MumbleProtocol.UserState.CHANNEL);
            server.directory.putGroup("Short", "Now described");
            server.voice.refreshChannels();
            assertEquals("Now described", awaitThat(ben, MumbleProtocol.CHANNEL_STATE, m -> m.str(MumbleProtocol.ChannelState.NAME).equals("Short"))
                    .str(MumbleProtocol.ChannelState.DESCRIPTION));
            server.directory.putGroup("Fresh", "");
            server.voice.refreshChannels();
            awaitThat(ben, MumbleProtocol.CHANNEL_STATE, m -> m.str(MumbleProtocol.ChannelState.NAME).equals("Fresh"));
        }
    }

    @Test
    void channelsAndSignInsHaveLimits() throws Exception {
        try (Client bad = new Client("a\u0001b", PASSWORD); Client empty = new Client(" ", PASSWORD)) {
            assertEquals("invalid user name", bad.rejected);
            assertEquals("invalid user name", empty.rejected);
        }
        try (Client first = new Client("ben", PASSWORD); Client second = new Client("ben", PASSWORD)) {
            assertNull(second.rejected);
            assertEquals("signed in from another device",
                    Pb.parse(first.await(MumbleProtocol.USER_REMOVE, REPLY_MILLIS)).str(MumbleProtocol.UserRemove.REASON));
            assertNotNull(first.await(-1, REPLY_MILLIS));
        }
        Mumble small = new Mumble("small", (user, password, remote) -> new Mumble.Identity(user, java.util.Set.of("A"), false, () -> !user.equals("late")), 1, "");
        int port = voicePort;
        try {
            small.setChannels(List.of(new Mumble.Channel("A", "", "A", 0), new Mumble.Channel("B", "", "B", 1)));
            javax.net.ssl.SSLServerSocket listener = (javax.net.ssl.SSLServerSocket) org.jtak.net.Tls.context(server.ca.key(),
                    new java.security.cert.X509Certificate[] {server.ca.cert()}, List.of(server.ca.cert()))
                    .getServerSocketFactory().createServerSocket(0, 5, InetAddress.getLoopbackAddress());
            small.serve(listener);
            voicePort = listener.getLocalPort();
            welcome = "Welcome to small voice.";
            try (Client late = new Client("late", "")) {
                assertEquals("closed", late.rejected, "someone whose account changed during the sign-in was let in");
            }
            try (Client one = new Client("one", ""); Client two = new Client("two", "")) {
                assertNull(one.rejected);
                assertEquals("the voice server is full", two.rejected);
                one.join("A");
                assertNotNull(one.await(MumbleProtocol.USER_STATE, REPLY_MILLIS));
                assertEquals("A", small.users().getFirst().channel());
                assertEquals("one", small.users().getFirst().toJson().get("name"));
                small.setChannels(List.of(new Mumble.Channel("B", "", "B", 1)));
                assertEquals(0, stateOf(one, one.session, MumbleProtocol.UserState.CHANNEL).uint(MumbleProtocol.UserState.CHANNEL));
                assertNotNull(one.await(MumbleProtocol.CHANNEL_REMOVE, REPLY_MILLIS));
                small.close();
                assertNotNull(one.await(-1, REPLY_MILLIS));
            }
            java.net.ServerSocket late = new java.net.ServerSocket(0);
            small.serve(late);
            assertTrue(late.isClosed(), "a closed voice server still listens");
        } finally {
            voicePort = port;
            welcome = "Test voice";
            small.close();
        }
    }

    /** A client that signs in and then reads nothing must still lose its place when its account does. */
    @Test
    void aClientThatStoppedReadingIsStillDisconnected() throws Exception {
        try (Mumble small = new Mumble("small", (user, password, remote) -> new Mumble.Identity(user, java.util.Set.of(), false), 5, "")) {
            javax.net.ssl.SSLServerSocket listener = (javax.net.ssl.SSLServerSocket) org.jtak.net.Tls.context(server.ca.key(),
                    new java.security.cert.X509Certificate[] {server.ca.cert()}, List.of(server.ca.cert()))
                    .getServerSocketFactory().createServerSocket(0, 5, InetAddress.getLoopbackAddress());
            small.serve(listener);
            try (SSLSocket stuck = (SSLSocket) trust.getSocketFactory().createSocket(listener.getInetAddress(), listener.getLocalPort())) {
                stuck.getOutputStream().write(Mumble.frame(MumbleProtocol.AUTHENTICATE, new Pb.Buf().str(1, "mallory").toBytes()));
                org.jtak.util.Interruptible.pauseUntil(java.time.Duration.ofMillis(REPLY_MILLIS), () -> !small.users().isEmpty());
                Mumble.User user = small.users.values().iterator().next();
                int waiting = -1;
                while (waiting != user.out.size() || waiting == 0) {
                    waiting = user.out.size();
                    for (int i = 0; i < 20; i++) {
                        user.send(MumbleProtocol.TEXT_MESSAGE, new byte[64 << 10]);
                    }
                    Thread.sleep(200);
                    waiting += 20;
                }
                org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(3), () -> small.recheck("mallory", null));
                org.jtak.util.Interruptible.pauseUntil(java.time.Duration.ofMillis(REPLY_MILLIS), () -> small.users().isEmpty());
                assertEquals(List.of(), small.users(), "a client that reads nothing kept its place");
            }
        }
    }

    private static SSLServerSocket listener() throws Exception {
        return (SSLServerSocket) Tls.context(server.ca.key(), new X509Certificate[] {server.ca.cert()}, List.of(server.ca.cert()))
                .getServerSocketFactory().createServerSocket(0, 5, InetAddress.getLoopbackAddress());
    }

    private static boolean isKnown(Mumble voice, int session) {
        synchronized (voice) {
            return voice.users.containsKey(session);
        }
    }

    @Test
    void whoIsDisconnectedLeavesTheListAtOnce() throws Exception {
        try (Mumble small = new Mumble("small", (user, password, remote) -> new Mumble.Identity(user, Set.of(), false), 5, welcome); SSLServerSocket listener = listener()) {
            small.serve(listener);
            try (Client ann = new Client("ann", PASSWORD, listener.getLocalPort())) {
                // Nobody can be removed while this holds the lock.
                synchronized (small) {
                    assertTrue(small.kick(ann.session, "test"));
                    assertEquals(List.of(), small.users());
                }
            }
        }
    }

    @Test
    void aNewcomerIsNotShownWhoLeftMeanwhile() throws Exception {
        AtomicInteger leaving = new AtomicInteger();
        Mumble[] small = new Mumble[1];
        BooleanSupplier annLeaves = () -> {
            small[0].kick(leaving.get(), "test");
            try {
                Interruptible.pauseUntil(Duration.ofMillis(REPLY_MILLIS), () -> !isKnown(small[0], leaving.get()));
            } catch (InterruptedException e) {
                throw new IllegalStateException("interrupted while waiting for a user to leave", e);
            }
            return true;
        };
        small[0] = new Mumble("small", (user, password, remote) -> new Mumble.Identity(user, Set.of(), false, user.equals("ben") ? annLeaves : () -> true), 5, welcome);
        try (Mumble closing = small[0]; SSLServerSocket listener = listener()) {
            closing.serve(listener);
            try (Client ann = new Client("ann", PASSWORD, listener.getLocalPort())) {
                leaving.set(ann.session);
                try (Client ben = new Client("ben", PASSWORD, listener.getLocalPort())) {
                    assertFalse(ben.shown.contains(ann.session), "someone who left during the sign-in is shown as connected");
                }
            }
        }
    }

    @Test
    void aReplacedConnectionIsNotShownToTheNewOne() throws Exception {
        try (Client first = new Client("ann", PASSWORD); Client second = new Client("ann", PASSWORD)) {
            assertFalse(second.shown.contains(first.session), "the replaced connection is shown to the new one");
        }
    }

    @Test
    void adminKicksOverHttp() throws Exception {
        try (Client cat = new Client("cat", PASSWORD)) {
            HttpClient h = HttpClient.newHttpClient();
            String user = "Basic " + Base64.getEncoder().encodeToString(("ann:" + PASSWORD).getBytes(StandardCharsets.UTF_8));
            String admin = "Basic " + Base64.getEncoder().encodeToString(("boss:" + PASSWORD).getBytes(StandardCharsets.UTF_8));
            URI uri = URI.create("http://127.0.0.1:" + http + "/api/voice/users/" + cat.session);
            assertEquals(
                    403,
                    h.send(
                                    HttpRequest.newBuilder(uri)
                                            .DELETE()
                                            .header("Authorization", user)
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString())
                            .statusCode());
            assertEquals(
                    204,
                    h.send(
                                    HttpRequest.newBuilder(uri)
                                            .DELETE()
                                            .header("Authorization", admin)
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString())
                            .statusCode());
            assertNotNull(cat.await(MumbleProtocol.USER_REMOVE, 3000), "the kicked user was not told");
            assertEquals(404, h.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http + "/api/voice/users/9999")).DELETE()
                    .header("Authorization", admin).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
        }
    }

    @Test
    void whoeverDoesNotSpeakTlsIsLetGo() throws Exception {
        try (java.net.Socket plain = new java.net.Socket("127.0.0.1", voicePort)) {
            plain.setSoTimeout(10_000);
            plain.getOutputStream().write("GET / HTTP/1.1\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            try {
                plain.getInputStream().readAllBytes();
            } catch (java.net.SocketException e) {
                assertTrue(e.getMessage().contains("reset"), e.getMessage());
            }
        }
    }

    @Test
    void aBusyUdpPortLeavesVoiceOverTcp() throws Exception {
        int port = TestPorts.free();
        try (java.net.DatagramSocket taken = new java.net.DatagramSocket(new java.net.InetSocketAddress("127.0.0.1", port));
             org.jtak.util.KeptLog log = new org.jtak.util.KeptLog(Mumble.class)) {
            javax.net.ssl.SSLServerSocket tcp = (javax.net.ssl.SSLServerSocket) trust.getServerSocketFactory().createServerSocket(port, 5, java.net.InetAddress.getByName("127.0.0.1"));
            Mumble small = Mumble.start("Small", (user, pass, remote) -> null, 5, "", tcp, "127.0.0.1", port, org.jtak.net.ConnectionGuard.uncapped());
            try (java.net.Socket client = new java.net.Socket("127.0.0.1", port)) {
                assertTrue(client.isConnected() && taken.isBound());
                assertTrue(log.has("voice UDP unavailable on " + port + ", clients use TCP"), log.lines.toString());
            } finally {
                small.close();
            }
        }
    }
}
