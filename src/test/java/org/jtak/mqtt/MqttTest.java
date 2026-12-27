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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import org.jtak.TestHosts;
import org.jtak.auth.SignIn;
import org.jtak.net.ConnectionGuard;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.jtak.util.Closing;
import org.jtak.util.HeldMemory;
import org.jtak.util.Interruptible;
import org.jtak.util.MemoryBudget;
import org.jtak.util.Outbox;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The MQTT broker and client, with each other and with programs that answer badly. */
@Timeout(60)
class MqttTest {
    private static final int STUCK_CLIENTS = 40;
    private static final int WAIT_MS = 10_000;
    private static final int PACKET_LIMIT = 1 << 20;
    private static final int LARGE_MESSAGE_BYTES = 200 << 10;
    private static final int CLEAN_SESSION = 0x02;
    private static final int REFUSED_FILTER = 0x80;
    private static final int KEEP_ALIVE_SECONDS = 60;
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
            Packets.Packet p = Packets.read(in, PACKET_LIMIT, MemoryBudget.UNLIMITED);
            assertEquals(kind, p.kind());
            assertArrayEquals(body, p.body());
        }

        void expectEnd() {
            assertThrows(IOException.class, () -> Packets.read(in, PACKET_LIMIT, MemoryBudget.UNLIMITED), "the connection should have ended");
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
    void anUnfinishedFirstMessageHoldsMemoryUntilItsConnectionEnds() throws Exception {
        long before = MemoryBudget.SERVER.used();
        byte[] whole = encode(Packets.CONNECT, 0, new byte[LARGE_MESSAGE_BYTES]);
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.getOutputStream().write(whole, 0, whole.length - 1);
            Interruptible.pauseUntil(Duration.ofMillis(WAIT_MS), () -> MemoryBudget.SERVER.used() - before >= LARGE_MESSAGE_BYTES);
            assertTrue(MemoryBudget.SERVER.used() - before >= LARGE_MESSAGE_BYTES, "holds only " + (MemoryBudget.SERVER.used() - before));
            HeldMemory.assertHeldByStrangers(LARGE_MESSAGE_BYTES);
        }
        try (Line radio = connected("radio")) {
            radio.socket.getOutputStream().write(whole, 0, whole.length - 1);
            HeldMemory.assertHeldBySignedIn(LARGE_MESSAGE_BYTES);
        }
        Interruptible.pauseUntil(Duration.ofMillis(WAIT_MS), () -> MemoryBudget.SERVER.used() == before);
        assertEquals(before, MemoryBudget.SERVER.used(), "a connection that ended still holds memory");
    }

    /** Half of the places are for clients that have not signed in yet. */
    @Test
    void clientsThatSignedInMayTakeEveryPlace() throws Exception {
        Broker small = new Broker();
        small.guard = new ConnectionGuard(() -> 0, () -> 4, () -> 60);
        int smallPort = small.listen("127.0.0.1", 0);
        List<Line> clients = new ArrayList<>();
        try {
            for (int number = 0; number < 4; number++) {
                Line client = new Line(new Socket(InetAddress.getLoopbackAddress(), smallPort));
                clients.add(client);
                client.send(hello("MQTT", 4, CLEAN_SESSION, 60, str("client " + number))).expect(Packets.CONNACK, new byte[] {0, 0});
                client.send(encode(Packets.PINGREQ, 0)).expect(Packets.PINGRESP, new byte[0]);
            }
            for (Line client : clients) {
                client.send(encode(Packets.PINGREQ, 0)).expect(Packets.PINGRESP, new byte[0]);
            }
        } finally {
            for (Line client : clients) {
                client.close();
            }
            small.close();
        }
    }

    /** The client promised to send something every second. */
    @Test
    void aClientThatFallsSilentIsLetGoAfterItsOwnTime() throws Exception {
        long start = System.nanoTime();
        try (Line quick = device().send(hello("MQTT", 4, CLEAN_SESSION, 1, str("quick"))); Line patient = device().send(hello("MQTT", 4, CLEAN_SESSION, 0, str("patient")))) {
            quick.expect(Packets.CONNACK, new byte[] {0, 0});
            patient.expect(Packets.CONNACK, new byte[] {0, 0});
            quick.expectEnd();
            Duration silent = Duration.ofNanos(System.nanoTime() - start);
            assertTrue(silent.toMillis() >= 1000 && silent.toMillis() < WAIT_MS / 2, "it was let go after " + silent);
            patient.send(encode(Packets.PINGREQ, 0)).expect(Packets.PINGRESP, new byte[0]);
        }
    }

    @Test
    void packetsThatAreCutOffOrTooLargeAreRefused() {
        byte[] whole = encode(Packets.PUBLISH, 0, str("topic"), new byte[300]);
        for (int length : new int[] {0, 1, 2, 10}) {
            assertThrows(IOException.class, () -> Packets.read(new ByteArrayInputStream(whole, 0, length), PACKET_LIMIT, MemoryBudget.UNLIMITED));
        }
        IOException e = assertThrows(IOException.class, () -> Packets.read(new ByteArrayInputStream(whole), 100, MemoryBudget.UNLIMITED));
        assertEquals("mqtt: packet too large", e.getMessage());
    }

    @Test
    void topicsAndFiltersFollowTheRules() {
        assertTrue(Packets.validFilter("a/+/c/#") && Packets.validFilter("+") && Packets.validFilter("#"));
        for (String bad : new String[] {"", "a/#/b", "a+", "a\0b", "a".repeat(70_000)}) {
            assertTrue(!Packets.validFilter(bad), bad);
        }
        assertTrue(!Packets.validTopic("é".repeat(40_000)), "a topic's length counts in bytes");
        assertTrue(!Packets.match("#", "$SYS/load") && !Packets.match("+/load", "$SYS/load") && Packets.match("$SYS/#", "$SYS/load"), "the broker's own topics are only for those who name them");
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
        broker.auth = (user, pass) -> user.equals("mesh user") && pass.equals("p@ss") ? SignIn.NOBODY : null;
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
    void aClientWhoseAccountChangedDuringItsSignInIsNotLetIn() throws Exception {
        broker.auth = (user, pass) -> new SignIn(user, () -> false);
        assertThrows(IOException.class, () -> client(port));
        Interruptible.pauseUntil(Duration.ofMillis(WAIT_MS), () -> broker.clients() == 0);
        assertEquals(0, broker.clients());
    }

    @Test
    void addressesThatCannotWorkAreExplained() {
        for (String url : new String[] {"mqtt://bad host", "mqtt:nohost"}) {
            assertEquals("mqtt: invalid broker URL", assertThrows(IOException.class, () -> MqttClient.connect(url, "x", "", "")).getMessage());
        }
        IOException e = assertThrows(IOException.class, () -> MqttClient.connect("http://127.0.0.1", "x", "", ""));
        assertTrue(e.getMessage().contains("unsupported scheme http"), e.getMessage());
        IOException noScheme = assertThrows(IOException.class, () -> MqttClient.connect("//127.0.0.1", "x", "", ""));
        assertEquals("mqtt: unsupported scheme  (use mqtt:// or mqtts://)", noScheme.getMessage());
    }

    @Test
    void theClientAnswersEveryDeliveryLevel() throws Exception {
        try (ServerSocket ss = listener()) {
            CompletableFuture<Void> server = serve(ss, l -> {
                assertEquals(Packets.CONNECT, Packets.read(l.in, PACKET_LIMIT, MemoryBudget.UNLIMITED).kind());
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
                Packets.read(l.in, PACKET_LIMIT, MemoryBudget.UNLIMITED);
                l.send(ACCEPTED);
                byte[] request = Packets.read(l.in, PACKET_LIMIT, MemoryBudget.UNLIMITED).body();
                l.send(encode(Packets.SUBACK, 0, new byte[] {request[0], request[1], (byte) REFUSED_FILTER}));
                Packets.read(l.in, PACKET_LIMIT, MemoryBudget.UNLIMITED);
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
                Packets.read(l.in, PACKET_LIMIT, MemoryBudget.UNLIMITED);
                l.send(ACCEPTED).in.readAllBytes();
            });
            MqttClient.connect("mqtts://localhost:" + ss.getLocalPort(), "x", "", "", trusting, WAIT_MS, KEEP_ALIVE_SECONDS).close();
            CompletableFuture<Void> refused = serve(ss, l -> l.in.readAllBytes());
            assertThrows(IOException.class, () -> MqttClient.connect("mqtts://127.0.0.1:" + ss.getLocalPort(), "x", "", "", trusting, WAIT_MS, KEEP_ALIVE_SECONDS));
            refused.handle((ok, e) -> null).get(WAIT_MS / 2, TimeUnit.MILLISECONDS);
        }
    }

    @Test
    void aBrokerThatNeverFinishesEncryptionIsGivenUp() throws Exception {
        int shortWaitMs = 300;
        try (ServerSocket ss = listener()) {
            CompletableFuture<Void> closed = serve(ss, l -> l.in.readAllBytes());
            SSLSocketFactory usual = (SSLSocketFactory) SSLSocketFactory.getDefault();
            assertThrows(IOException.class, () -> MqttClient.connect("mqtts://127.0.0.1:" + ss.getLocalPort(), "x", "", "", usual, shortWaitMs, KEEP_ALIVE_SECONDS));
            closed.get(WAIT_MS / 2, TimeUnit.MILLISECONDS);
        }
    }

    private static MqttClient hurried(int port, int answerTimeoutMs, int keepAliveSeconds) throws IOException {
        return MqttClient.connect("mqtt://127.0.0.1:" + port, "test", "", "", (javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault(), answerTimeoutMs, keepAliveSeconds);
    }

    @Test
    void aQuietClientShowsThatItIsStillThere() throws Exception {
        try (ServerSocket ss = listener()) {
            CompletableFuture<Void> served = serve(ss, l -> {
                Packets.read(l.in, PACKET_LIMIT, MemoryBudget.UNLIMITED);
                l.send(ACCEPTED).expect(Packets.PINGREQ, new byte[0]);
            });
            try (MqttClient c = hurried(ss.getLocalPort(), WAIT_MS, 1)) {
                served.get(WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
                assertFalse(c.isClosed() && c.error().isEmpty());
            }
        }
    }

    @Test
    void aSubscriptionNobodyAnswersIsGivenUp() throws Exception {
        try (ServerSocket ss = listener()) {
            serve(ss, l -> {
                Packets.read(l.in, PACKET_LIMIT, MemoryBudget.UNLIMITED);
                l.send(ACCEPTED);
                assertEquals(Packets.SUBSCRIBE, Packets.read(l.in, PACKET_LIMIT, MemoryBudget.UNLIMITED).kind());
                l.expectEnd();
            });
            int shortWaitMs = 300;
            try (MqttClient c = hurried(ss.getLocalPort(), shortWaitMs, KEEP_ALIVE_SECONDS)) {
                assertEquals("mqtt: no acknowledgement from the broker", assertThrows(IOException.class, () -> c.subscribe("a")).getMessage());
            }
        }
    }

    @Test
    void anAddressWithoutAPortUsesTheUsualOne() {
        assertThrows(IOException.class, () -> MqttClient.connect("mqtt://" + TestHosts.UNKNOWN, "x", "", ""));
        assertThrows(IOException.class, () -> MqttClient.connect("mqtts://" + TestHosts.UNKNOWN, "x", "", ""));
    }

    /** One client that never reads must not hold what everybody else is sent, nor its own thread for ever. */
    @Test
    void aClientThatNeverReadsIsLetGo() throws Exception {
        try (Line stuck = connected("stuck"); org.jtak.util.KeptLog log = new org.jtak.util.KeptLog(Broker.class)) {
            stuck.send(encode(Packets.SUBSCRIBE, 2, u16(1), str("big"), new byte[] {0})).expect(Packets.SUBACK, new byte[] {0, 1, 0});
            byte[] large = new byte[PACKET_LIMIT / 2];
            for (int i = 0; i < 2000 && !log.has("too slow"); i++) {
                broker.publish("big", large);
            }
            assertTrue(log.has("too slow"), "every message was kept for a client that never reads");
            long end = System.currentTimeMillis() + 2 * WAIT_MS;
            // macOS still takes a few messages into its own buffers after the first one was dropped, so both sides go on until they are full.
            while (broker.clients() > 0 && System.currentTimeMillis() < end) {
                broker.publish("big", large);
                Closing.quietly(() -> stuck.send(encode(Packets.PINGREQ, 0)));
                Thread.sleep(20);
            }
            assertEquals(0, broker.clients(), "a client that never reads was kept");
        }
    }

    @Test
    void anAnswerNobodyWaitsForIsIgnored() throws Exception {
        try (ServerSocket ss = listener()) {
            serve(ss, l -> {
                Packets.read(l.in, PACKET_LIMIT, MemoryBudget.UNLIMITED);
                l.send(ACCEPTED, encode(Packets.PUBACK, 0, u16(9)), encode(Packets.PINGRESP, 0), encode(Packets.PUBLISH, 0, str("t"), new byte[] {3})).expectEnd();
            });
            try (MqttClient c = client(ss.getLocalPort())) {
                assertArrayEquals(new byte[] {3}, c.messages.poll(WAIT_MS, TimeUnit.MILLISECONDS).payload());
            }
        }
    }

    @Test
    void givenSignInDetailsWinOverThoseInTheAddress() throws Exception {
        List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        broker.auth = (user, pass) -> {
            seen.add(user + "/" + pass);
            return SignIn.NOBODY;
        };
        for (String address : List.of("mqtt://sam:secret@127.0.0.1:", "mqtt://sam@127.0.0.1:")) {
            MqttClient.connect(address + port, "one", "", "").close();
            MqttClient.connect(address + port, "two", "bo", "given").close();
        }
        assertEquals(List.of("sam/secret", "bo/given", "sam/", "bo/given"), seen);
    }

    @Test
    void oneAccountIsDisconnectedAndOthersStay() throws Exception {
        broker.auth = (user, pass) -> new SignIn(user, () -> true);
        try (MqttClient ann = MqttClient.connect("mqtt://Ann:x@127.0.0.1:" + port, "a", "", ""); MqttClient bo = MqttClient.connect("mqtt://bo:x@127.0.0.1:" + port, "b", "", "")) {
            Interruptible.pauseUntil(Duration.ofMillis(WAIT_MS), () -> broker.clients() == 2);
            broker.disconnect("ann");
            Interruptible.pauseUntil(Duration.ofMillis(WAIT_MS), () -> broker.clients() == 1);
            assertEquals(1, broker.clients());
            assertFalse(ann == bo);
        }
        new Broker().close();
    }

    @Test
    void aClientThatSignsInWhileTheBrokerClosesIsLetGo() throws Exception {
        broker.auth = (user, password) -> {
            broker.close();
            return SignIn.NOBODY;
        };
        try (Line d = device().send(hello("MQTT", 4, CLEAN_SESSION, 60, str("late")))) {
            assertThrows(IOException.class, () -> {
                d.expect(Packets.CONNACK, new byte[] {0, 0});
                Packets.read(d.in, PACKET_LIMIT, MemoryBudget.UNLIMITED);
            }, "the client is still connected");
        }
    }

    /** The same packet is sent again and again, so that the test itself needs little memory. */
    @Test
    void manyClientsThatNeverReadDoNotUseUpTheMemory() throws Exception {
        byte[] large = new byte[broker.maxPacket];
        long queued = 0;
        List<Broker.Session> sessions = new ArrayList<>();
        try (ServerSocket far = new ServerSocket(0, STUCK_CLIENTS, InetAddress.getLoopbackAddress())) {
            for (int i = 0; i < STUCK_CLIENTS; i++) {
                Broker.Session stuck = new Broker.Session(new Socket(far.getInetAddress(), far.getLocalPort()), "stuck", "", SignIn.NOBODY);
                while (stuck.out.offer(new Outbox.Sized<>(large, large.length))) {
                    queued += large.length;
                }
                sessions.add(stuck);
            }
        }
        sessions.forEach(Broker.Session::close);
        assertTrue(queued > 0 && queued < Runtime.getRuntime().maxMemory() / 2, queued + " bytes wait for clients that never read");
    }

    /** A message waits for room in the queue of a slow client, which never comes once the client is gone. */
    @Test
    void nothingWaitsForAClientThatIsGone() throws Exception {
        try (ServerSocket far = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Broker.Session gone = new Broker.Session(new Socket(far.getInetAddress(), far.getLocalPort()), "gone", "", SignIn.NOBODY);
            while (gone.out.offer(new Outbox.Sized<>(ACCEPTED, ACCEPTED.length))) {
                continue;
            }
            gone.close();
            java.time.Instant began = java.time.Instant.now();
            gone.send(ACCEPTED);
            assertTrue(java.time.Duration.between(began, java.time.Instant.now()).toMillis() < 1000, "sending to a client that is gone takes long");
            assertEquals(0, gone.out.size());
        }
    }
}
