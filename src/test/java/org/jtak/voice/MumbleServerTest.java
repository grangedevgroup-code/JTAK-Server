package org.jtak.voice;

import org.jtak.Config;
import org.jtak.Server;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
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
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The voice server through a real TLS Mumble client: sign-in, group channels, voice routing, UDP and kicking. */
class MumbleServerTest {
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
        voicePort = org.jtak.TestPorts.freeTcpAndUdpPort();
        http = c.httpPort;
        c.voice = new java.util.LinkedHashMap<>(Json.map("enabled", true, "port", voicePort, "welcome", "Test voice"));
        c.calls = new java.util.LinkedHashMap<>(Json.map("turnPort", -1));
        c.handshakeTimeoutSec = 1;
        c.save(dir.resolve("config.json"));
        System.setProperty("jtak.localAgent", "false");
        server = new Server(dir, "test");
        server.directory.putUser("ann", "Voice-pass-1", false, List.of("Red"), List.of("Red"));
        server.directory.putUser("ben", "Voice-pass-1", false, List.of("Red"), List.of("Red"));
        server.directory.putUser("cat", "Voice-pass-1", false, List.of("Blue"), List.of("Blue"));
        server.directory.putUser("boss", "Voice-pass-1", true, List.of("Ops"), List.of("Ops"));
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
        try (java.net.ServerSocket s = new java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return s.getLocalPort();
        }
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
        byte[] key;
        byte[] serverNonce;
        byte[] clientNonce;
        String rejected;

        Client(String user, String password) throws Exception {
            sock = (SSLSocket) trust.getSocketFactory().createSocket("127.0.0.1", voicePort);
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
                if (t == MumbleProtocol.SERVER_SYNC) {
                    session = (int) msg.uint(1);
                    assertEquals("Test voice", msg.str(3));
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
        try (Client ann = new Client("ann", "Voice-pass-1"); Client ben = new Client("ben", "Voice-pass-1");
             Client cat = new Client("cat", "Voice-pass-1")) {
            assertNull(ann.rejected);
            assertTrue(ann.channels.containsKey("Red") && ann.channels.containsKey("Blue"), "groups are not channels: " + ann.channels);
            assertEquals(16, ann.key.length);

            cat.join("Red");
            byte[] denied = cat.await(MumbleProtocol.PERMISSION_DENIED, 3000);
            assertNotNull(denied, "a Blue member entered the Red channel");

            ann.join("Red");
            ben.join("Red");
            cat.join("Blue");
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
                    .header("Authorization", "Basic " + Base64.getEncoder().encodeToString("boss:Voice-pass-1".getBytes(StandardCharsets.UTF_8))).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, st.statusCode());
            Map<String, Object> status = Json.parseObject(st.body());
            assertEquals(true, status.get("enabled"));
            assertEquals(3, Json.objects(status, "users").size());
        }
    }

    @Test
    void udpVoiceAndPing() throws Exception {
        try (Client ann = new Client("ann", "Voice-pass-1"); Client ben = new Client("ben", "Voice-pass-1");
             DatagramSocket au = new DatagramSocket(0, InetAddress.getLoopbackAddress());
             DatagramSocket bu = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            ann.join("Red");
            ben.join("Red");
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

    /** A client-side crypt state from the keys the server sent. */
    private static OcbCrypt mirror(Client c) {
        OcbCrypt o = new OcbCrypt(c.key);
        System.arraycopy(c.clientNonce, 0, o.encryptIv, 0, 16);
        System.arraycopy(c.serverNonce, 0, o.decryptIv, 0, 16);
        return o;
    }

    @Test
    void deletingAnAccountEndsItsVoiceConnection() throws Exception {
        server.directory.putUser("temp", "Voice-pass-1", false, List.of("Blue"), List.of("Blue"));
        try (Client temp = new Client("temp", "Voice-pass-1")) {
            assertNull(temp.rejected);
            server.directory.deleteUser("temp");
            assertNotNull(temp.await(-1, 5000), "a deleted account stayed in voice");
        }
    }

    @Test
    void adminKicksOverHttp() throws Exception {
        try (Client cat = new Client("cat", "Voice-pass-1")) {
            HttpClient h = HttpClient.newHttpClient();
            String user = "Basic " + Base64.getEncoder().encodeToString("ann:Voice-pass-1".getBytes(StandardCharsets.UTF_8));
            String admin = "Basic " + Base64.getEncoder().encodeToString("boss:Voice-pass-1".getBytes(StandardCharsets.UTF_8));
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
}
