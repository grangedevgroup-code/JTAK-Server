package org.jtak.mqtt;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.jtak.mqtt.Packets.encode;
import static org.jtak.mqtt.Packets.str;
import static org.jtak.mqtt.Packets.u16;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The MQTT broker and client, with each other and with programs that answer badly. */
@Timeout(60)
class MqttTest {
    private static final int WAIT_MS = 10_000;
    private static final int PACKET_LIMIT = 1 << 20;
    private static final int CLEAN_SESSION = 0x02;
    private static final int REFUSED_FILTER = 0x80;
    private static final byte[] ACCEPTED = encode(Packets.CONNACK, 0, new byte[] {0, 0});
    @TempDir
    Path dir;
    private final Broker broker = new Broker();
    private int port;

    @BeforeEach
    void start() throws Exception {
        port = broker.listen("127.0.0.1", 0);
    }

    @AfterEach
    void stop() {
        broker.close();
    }

    /** One end of a connection that sends and reads single packets. */
    private static final class Line implements AutoCloseable {
        final Socket socket;
        final InputStream in;

        Line(Socket socket) throws IOException {
            this.socket = socket;
            socket.setSoTimeout(WAIT_MS);
            in = new BufferedInputStream(socket.getInputStream());
        }

        Line send(byte[]... packets) throws IOException {
            for (byte[] p : packets) {
                socket.getOutputStream().write(p);
            }
            return this;
        }

        void expect(int kind, byte[] body) throws IOException {
            Packets.Packet p = Packets.read(in, PACKET_LIMIT);
            assertEquals(kind, p.kind());
            assertArrayEquals(body, p.body());
        }

        void expectEnd() {
            assertThrows(IOException.class, () -> Packets.read(in, PACKET_LIMIT), "the connection should have ended");
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private static byte[] hello(String protocol, int level, int flags, int keepAliveSeconds, byte[]... fields) {
        byte[][] parts = new byte[fields.length + 3][];
        parts[0] = str(protocol);
        parts[1] = new byte[] {(byte) level, (byte) flags};
        parts[2] = u16(keepAliveSeconds);
        System.arraycopy(fields, 0, parts, 3, fields.length);
        return encode(Packets.CONNECT, 0, parts);
    }

    private Line device() throws IOException {
        return new Line(new Socket(InetAddress.getLoopbackAddress(), port));
    }

    private Line connected(String id) throws IOException {
        Line d = device().send(hello("MQTT", 4, CLEAN_SESSION, 60, str(id)));
        d.expect(Packets.CONNACK, new byte[] {0, 0});
        return d;
    }

    @Test
    void everyDeliveryLevelIsAcknowledged() throws Exception {
        CompletableFuture<Packets.Message> heard = new CompletableFuture<>();
        broker.onPublish = heard::complete;
        byte[] payload = "hi".getBytes(StandardCharsets.UTF_8);
        try (Line d = connected("radio")) {
            d.send(encode(Packets.PUBLISH, 1 << 1, str("a/b"), u16(7), payload)).expect(Packets.PUBACK, u16(7));
            assertEquals("a/b", heard.get(WAIT_MS, TimeUnit.MILLISECONDS).topic());
            assertArrayEquals(payload, heard.join().payload());
            d.send(encode(Packets.PUBLISH, 2 << 1, str("a/b"), u16(8), payload)).expect(Packets.PUBREC, u16(8));
            d.send(encode(Packets.PUBREL, 2, u16(8))).expect(Packets.PUBCOMP, u16(8));
            d.send(encode(Packets.PUBACK, 0, u16(9)), encode(Packets.PINGREQ, 0)).expect(Packets.PINGRESP, new byte[0]);
        }
    }

    @Test
    void subscriptionsStartAndStop() throws Exception {
        try (Line d = connected("radio")) {
            d.send(encode(Packets.SUBSCRIBE, 2, u16(3), str("a/+"), new byte[] {0}, str("a#"), new byte[] {0}, str("a/+"), new byte[] {0}))
                    .expect(Packets.SUBACK, new byte[] {0, 3, 0, (byte) REFUSED_FILTER, 0});
            broker.publish("b/c", new byte[] {1});
            broker.publish("a/b", new byte[] {2});
            d.expect(Packets.PUBLISH, new byte[] {0, 3, 'a', '/', 'b', 2});
            d.send(encode(Packets.UNSUBSCRIBE, 2, u16(4), str("a/+"))).expect(Packets.UNSUBACK, u16(4));
            broker.publish("a/b", new byte[] {3});
            d.send(encode(Packets.PINGREQ, 0)).expect(Packets.PINGRESP, new byte[0]);
        }
    }

    @Test
    void aClientHoldsOnlySoManySubscriptions() throws Exception {
        try (Line d = connected("radio")) {
            for (int i = 0; i < Broker.MAX_SUBSCRIPTIONS; i++) {
                d.send(encode(Packets.SUBSCRIBE, 2, u16(1), str("t/" + i), new byte[] {0})).expect(Packets.SUBACK, new byte[] {0, 1, 0});
            }
            d.send(encode(Packets.SUBSCRIBE, 2, u16(1), str("t/0"), new byte[] {0}, str("one/more"), new byte[] {0}))
                    .expect(Packets.SUBACK, new byte[] {0, 1, 0, (byte) REFUSED_FILTER});
        }
    }

    @Test
    void olderClientsAndLastWillsAreAccepted() throws Exception {
        int will = 0x04;
        try (Line d = device()) {
            d.send(hello("MQIsdp", 3, CLEAN_SESSION | will, 0, str("old"), str("gone"), str("bye"))).expect(Packets.CONNACK, new byte[] {0, 0});
            d.send(encode(Packets.PINGREQ, 0)).expect(Packets.PINGRESP, new byte[0]);
        }
    }

    @Test
    void anUnsupportedVersionIsToldSo() throws Exception {
        try (Line d = device()) {
            d.send(hello("MQTT", 5, CLEAN_SESSION, 60, str("new"))).expect(Packets.CONNACK, new byte[] {0, 1});
            d.expectEnd();
        }
    }

    @Test
    void brokenFirstPacketsEndTheConnection() throws Exception {
        List<byte[]> broken = List.of(
                encode(Packets.PINGREQ, 0),
                hello("HTTP", 4, CLEAN_SESSION, 60, str("x")),
                encode(Packets.CONNECT, 0, str("MQTT")),
                encode(Packets.CONNECT, 0, str("MQTT"), new byte[] {4, CLEAN_SESSION, 0}),
                encode(Packets.CONNECT, 0, new byte[] {0, 9, 'M'}),
                new byte[] {Packets.CONNECT << 4, -1, -1, -1, -1, 1});
        for (byte[] packet : broken) {
            try (Line d = device()) {
                d.send(packet).expectEnd();
            }
        }
    }

    @Test
    void brokenLaterPacketsEndTheConnection() throws Exception {
        List<byte[]> broken = List.of(
                hello("MQTT", 4, CLEAN_SESSION, 60, str("again")),
                encode(Packets.PUBLISH, 0, str("a/#"), new byte[1]),
                encode(Packets.PUBLISH, 3 << 1, str("a"), u16(1)),
                encode(Packets.SUBSCRIBE, 2, u16(1)),
                encode(Packets.DISCONNECT, 0));
        for (byte[] packet : broken) {
            try (Line d = connected("radio")) {
                d.send(packet).expectEnd();
            }
        }
    }

    @Test
    void aClientThatStopsReadingDoesNotHoldUpTheRest() throws Exception {
        byte[] large = new byte[PACKET_LIMIT / 2];
        try (Line stuck = connected("stuck"); Line reader = connected("reader")) {
            stuck.send(encode(Packets.SUBSCRIBE, 2, u16(1), str("big"), new byte[] {0})).expect(Packets.SUBACK, new byte[] {0, 1, 0});
            reader.send(encode(Packets.SUBSCRIBE, 2, u16(1), str("small"), new byte[] {0})).expect(Packets.SUBACK, new byte[] {0, 1, 0});
            byte[] packet = Packets.publish("big", large);
            for (int i = 0; i < 100; i++) {
                broker.publish("big", large);
            }
            assertTrue(packet.length > large.length);
            broker.publish("small", new byte[] {1});
            reader.expect(Packets.PUBLISH, new byte[] {0, 5, 's', 'm', 'a', 'l', 'l', 1});
        }
    }

    @Test
    void packetsThatAreCutOffOrTooLargeAreRefused() {
        byte[] whole = encode(Packets.PUBLISH, 0, str("topic"), new byte[300]);
        for (int length : new int[] {0, 1, 2, 10}) {
            assertThrows(IOException.class, () -> Packets.read(new ByteArrayInputStream(whole, 0, length), PACKET_LIMIT));
        }
        IOException e = assertThrows(IOException.class, () -> Packets.read(new ByteArrayInputStream(whole), 100));
        assertEquals("mqtt: packet too large", e.getMessage());
    }

    @Test
    void topicsAndFiltersFollowTheRules() {
        assertTrue(Packets.validFilter("a/+/c/#") && Packets.validFilter("+") && Packets.validFilter("#"));
        for (String bad : new String[] {"", "a/#/b", "a+", "a\0b"}) {
            assertTrue(!Packets.validFilter(bad), bad);
        }
        assertTrue(!Packets.validTopic("é".repeat(40_000)), "a topic's length counts in bytes");
        assertTrue(!Packets.match("a/b/c", "a/b") && !Packets.match("a/b", "a/b/c") && Packets.match("a/#", "a"));
    }

    private static CompletableFuture<Void> serve(ServerSocket ss, Script script) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try (Line l = new Line(ss.accept())) {
                script.run(l);
                done.complete(null);
            } catch (Exception | AssertionError e) {
                done.completeExceptionally(e);
            }
        });
        return done;
    }

    /** What a broker written for one test does with its connection. */
    private interface Script {
        void run(Line client) throws Exception;
    }

    private static ServerSocket listener() throws IOException {
        return new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    }

    private static MqttClient client(int port) throws IOException {
        return MqttClient.connect("mqtt://127.0.0.1:" + port, "test", "", "");
    }

    @Test
    void signInDetailsComeFromTheAddress() throws Exception {
        broker.auth = (id, user, pass, remote) -> user.equals("mesh user") && pass.equals("p@ss");
        try (MqttClient c = MqttClient.connect("tcp://mesh%20user:p%40ss@127.0.0.1:" + port, "one", "", "")) {
            c.subscribe("a/#");
            broker.publish("a/b", new byte[] {5});
            assertEquals("a/b", c.messages.poll(WAIT_MS, TimeUnit.MILLISECONDS).topic());
            assertThrows(IOException.class, () -> c.publish("a/+", new byte[0]));
            broker.disconnect("MESH USER");
            for (int i = 0; i < WAIT_MS / 10 && !c.isClosed(); i++) {
                TimeUnit.MILLISECONDS.sleep(10);
            }
            assertTrue(c.isClosed() && !c.error().isEmpty());
        }
        IOException e = assertThrows(IOException.class, () -> client(port));
        assertEquals("mqtt: connection refused: not authorized", e.getMessage());
    }

    @Test
    void addressesThatCannotWorkAreExplained() {
        for (String url : new String[] {"mqtt://bad host", "mqtt:nohost"}) {
            assertEquals("mqtt: invalid broker URL", assertThrows(IOException.class, () -> MqttClient.connect(url, "x", "", "")).getMessage());
        }
        IOException e = assertThrows(IOException.class, () -> MqttClient.connect("http://127.0.0.1", "x", "", ""));
        assertTrue(e.getMessage().contains("unsupported scheme http"), e.getMessage());
    }

    @Test
    void theClientAnswersEveryDeliveryLevel() throws Exception {
        try (ServerSocket ss = listener()) {
            CompletableFuture<Void> server = serve(ss, l -> {
                assertEquals(Packets.CONNECT, Packets.read(l.in, PACKET_LIMIT).kind());
                l.send(ACCEPTED, encode(Packets.PUBLISH, 1 << 1, str("t"), u16(1), new byte[] {1})).expect(Packets.PUBACK, u16(1));
                l.send(encode(Packets.PUBLISH, 2 << 1, str("t"), u16(2), new byte[] {2})).expect(Packets.PUBREC, u16(2));
                l.send(encode(Packets.PUBREL, 2, u16(2))).expect(Packets.PUBCOMP, u16(2));
            });
            try (MqttClient c = client(ss.getLocalPort())) {
                assertArrayEquals(new byte[] {1}, c.messages.poll(WAIT_MS, TimeUnit.MILLISECONDS).payload());
                assertArrayEquals(new byte[] {2}, c.messages.poll(WAIT_MS, TimeUnit.MILLISECONDS).payload());
                server.get(WAIT_MS, TimeUnit.MILLISECONDS);
            }
        }
    }

    @Test
    void aBrokerThatAnswersBadlyIsReported() throws Exception {
        List<byte[]> answers = List.of(encode(Packets.PINGRESP, 0), encode(Packets.CONNACK, 0, new byte[1]), encode(Packets.CONNACK, 0, new byte[] {0, 9}));
        List<String> reasons = List.of("mqtt: malformed packet", "mqtt: malformed packet", "mqtt: connection refused: code 9");
        for (int i = 0; i < answers.size(); i++) {
            byte[] answer = answers.get(i);
            try (ServerSocket ss = listener()) {
                serve(ss, l -> l.send(answer).in.readAllBytes());
                assertEquals(reasons.get(i), assertThrows(IOException.class, () -> client(ss.getLocalPort())).getMessage());
            }
        }
    }

    @Test
    void aRefusedOrInterruptedSubscriptionIsReported() throws Exception {
        try (ServerSocket ss = listener()) {
            serve(ss, l -> {
                Packets.read(l.in, PACKET_LIMIT);
                l.send(ACCEPTED);
                byte[] request = Packets.read(l.in, PACKET_LIMIT).body();
                l.send(encode(Packets.SUBACK, 0, new byte[] {request[0], request[1], (byte) REFUSED_FILTER}));
                Packets.read(l.in, PACKET_LIMIT);
            });
            try (MqttClient c = client(ss.getLocalPort())) {
                assertEquals("mqtt: subscription to secret refused", assertThrows(IOException.class, () -> c.subscribe("secret")).getMessage());
                long start = System.nanoTime();
                String why = assertThrows(IOException.class, () -> c.subscribe("next")).getMessage();
                assertTrue(why.contains("the connection ended before the broker answered"), why);
                assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < WAIT_MS, "a closed connection should be noticed at once");
            }
        }
    }

    @Test
    void anEncryptedBrokerMustProveItsName() throws Exception {
        CertAuthority ca = CertAuthority.loadOrCreate(dir, "Broker", "Test", 2048);
        CertAuthority.Issued own = ca.issueServer("localhost", List.of("localhost"), Duration.ofDays(1));
        SSLContext tls = Tls.context(own.key(), new X509Certificate[] {own.cert(), ca.cert()}, List.of(ca.cert()));
        SSLSocketFactory trusting = tls.getSocketFactory();
        try (ServerSocket ss = tls.getServerSocketFactory().createServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
            serve(ss, l -> {
                Packets.read(l.in, PACKET_LIMIT);
                l.send(ACCEPTED).in.readAllBytes();
            });
            MqttClient.connect("mqtts://localhost:" + ss.getLocalPort(), "x", "", "", trusting, WAIT_MS).close();
            CompletableFuture<Void> refused = serve(ss, l -> l.in.readAllBytes());
            assertThrows(IOException.class, () -> MqttClient.connect("mqtts://127.0.0.1:" + ss.getLocalPort(), "x", "", "", trusting, WAIT_MS));
            refused.handle((ok, e) -> null).get(WAIT_MS / 2, TimeUnit.MILLISECONDS);
        }
    }

    @Test
    void aBrokerThatNeverFinishesEncryptionIsGivenUp() throws Exception {
        int shortWaitMs = 300;
        try (ServerSocket ss = listener()) {
            CompletableFuture<Void> closed = serve(ss, l -> l.in.readAllBytes());
            SSLSocketFactory usual = (SSLSocketFactory) SSLSocketFactory.getDefault();
            assertThrows(IOException.class, () -> MqttClient.connect("mqtts://127.0.0.1:" + ss.getLocalPort(), "x", "", "", usual, shortWaitMs));
            closed.get(WAIT_MS / 2, TimeUnit.MILLISECONDS);
        }
    }
}
