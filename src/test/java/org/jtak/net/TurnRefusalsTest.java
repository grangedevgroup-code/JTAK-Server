package org.jtak.net;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;

class TurnRefusalsTest {
    private static final byte[] SECRET = "turn-secret".getBytes(StandardCharsets.UTF_8);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final InetAddress HERE = InetAddress.getLoopbackAddress();
    private static final int CHANNEL = 0x4001;
    private static final int WAIT_MILLIS = 5000;
    private static final int QUIET_MILLIS = 300;
    private static final Turn.Attr OVER_UDP = new Turn.Attr(Turn.A_TRANSPORT, new byte[] {17, 0, 0, 0});

    private static Turn relay(int maxPerUser, Predicate<InetAddress> allowed) throws IOException {
        return Turn.listen("127.0.0.1", 0, new Turn.Settings("test", SECRET, HERE, 0, 0, maxPerUser, allowed));
    }

    private static byte[] number(int size, int value) {
        return ByteBuffer.allocate(size).putShort((short) value).array();
    }

    private static Turn.Attr channel(int n) {
        return new Turn.Attr(Turn.A_CHANNEL, number(4, n));
    }

    private static Turn.Attr lifetime(int seconds) {
        return new Turn.Attr(Turn.A_LIFETIME, ByteBuffer.allocate(4).putInt(seconds).array());
    }

    /** A signed-in client of one relay. */
    private static final class Client implements AutoCloseable {
        final DatagramSocket socket = new DatagramSocket(0, HERE);
        final InetSocketAddress server;
        final byte[] txid = new byte[Turn.TXID_BYTES];
        String[] login = Turn.credentials(SECRET, "alice", Duration.ofHours(1));
        byte[] nonce;

        Client(Turn relay) throws IOException {
            server = new InetSocketAddress(HERE, relay.port());
            RANDOM.nextBytes(txid);
            nonce = new byte[0];
            assertEquals(438, ask(Turn.REFRESH));
        }

        Turn.Attr peer(String address, int port) throws IOException {
            return new Turn.Attr(Turn.A_PEER, Turn.xorAddr(new InetSocketAddress(InetAddress.getByName(address), port), txid));
        }

        Turn.Msg send(int method, Turn.Attr... attrs) throws IOException {
            Turn.Builder b = new Turn.Builder(method, Turn.REQUEST, txid).add(Turn.A_USERNAME, login[0].getBytes(StandardCharsets.UTF_8)).add(Turn.A_NONCE, nonce);
            for (Turn.Attr a : attrs) {
                b.add(a.type(), a.value());
            }
            raw(b.integrity(Turn.longTermKey(login[0], "test", login[1])).fingerprint());
            byte[] answer = next(WAIT_MILLIS);
            assertNotNull(answer, "the relay did not answer");
            return Turn.parse(answer);
        }

        /** Sends a signed request and returns the error code, or 0 for success. */
        int ask(int method, Turn.Attr... attrs) throws IOException {
            Turn.Msg m = send(method, attrs);
            if (m.get(Turn.A_NONCE) != null) {
                nonce = m.get(Turn.A_NONCE);
            }
            byte[] error = m.get(Turn.A_ERROR);
            return error == null ? 0 : error[2] * 100 + error[3];
        }

        void raw(byte[] data) throws IOException {
            socket.send(new DatagramPacket(data, data.length, server));
        }

        void indicate(Turn.Attr... attrs) throws IOException {
            Turn.Builder b = new Turn.Builder(Turn.SEND, Turn.INDICATION, txid);
            for (Turn.Attr a : attrs) {
                b.add(a.type(), a.value());
            }
            raw(b.fingerprint());
        }

        byte[] next(int millis) throws IOException {
            return receive(socket, millis);
        }

        @Override
        public void close() {
            socket.close();
        }
    }

    private static byte[] receive(DatagramSocket s, int millis) throws IOException {
        s.setSoTimeout(millis);
        DatagramPacket p = new DatagramPacket(new byte[65536], 65536);
        try {
            s.receive(p);
        } catch (SocketTimeoutException e) {
            return null;
        }
        return Arrays.copyOf(p.getData(), p.getLength());
    }

    @Test
    void badRequestsAreRefusedWithTheirReason() throws Exception {
        try (Turn relay = relay(1, null); Client c = new Client(relay); Client second = new Client(relay)) {
            Turn.Attr outside = c.peer("203.0.113.9", 5000);
            Turn.Attr local = c.peer("127.0.0.1", 5000);
            assertEquals(437, c.ask(Turn.REFRESH));
            assertEquals(437, c.ask(Turn.CREATE_PERMISSION, outside));
            assertEquals(437, c.ask(Turn.CHANNEL_BIND, channel(CHANNEL), outside));
            assertEquals(442, c.ask(Turn.ALLOCATE, new Turn.Attr(Turn.A_TRANSPORT, new byte[] {6, 0, 0, 0})));
            assertEquals(442, c.ask(Turn.ALLOCATE));
            assertEquals(400, c.ask(0x00B));
            assertEquals(0, c.ask(Turn.ALLOCATE, OVER_UDP, lifetime(0)));
            assertEquals(437, c.ask(Turn.ALLOCATE, OVER_UDP));
            assertEquals(486, second.ask(Turn.ALLOCATE, OVER_UDP));
            assertEquals(400, c.ask(Turn.CREATE_PERMISSION));
            for (byte[] broken : List.of(new byte[] {1}, new byte[8], new byte[] {0, 2, 0, 0, 1, 2, 3, 4})) {
                assertEquals(400, c.ask(Turn.CREATE_PERMISSION, new Turn.Attr(Turn.A_PEER, broken)));
            }
            assertEquals(403, c.ask(Turn.CREATE_PERMISSION, local));
            assertEquals(0, c.ask(Turn.CREATE_PERMISSION, outside));
            assertEquals(400, c.ask(Turn.CHANNEL_BIND, channel(CHANNEL)));
            assertEquals(400, c.ask(Turn.CHANNEL_BIND, outside));
            assertEquals(400, c.ask(Turn.CHANNEL_BIND, channel(1), outside));
            assertEquals(400, c.ask(Turn.CHANNEL_BIND, channel(CHANNEL), local));
            assertEquals(0, c.ask(Turn.CHANNEL_BIND, channel(CHANNEL), outside));
            assertEquals(0, c.ask(Turn.CHANNEL_BIND, channel(CHANNEL), outside), "the same channel could not be renewed");
            assertEquals(400, c.ask(Turn.CHANNEL_BIND, channel(CHANNEL), c.peer("203.0.113.10", 5000)));
            assertEquals(400, c.ask(Turn.CHANNEL_BIND, channel(CHANNEL + 1), outside));
        }
    }

    @Test
    void signInsAreCheckedAndAllocationsEnd() throws Exception {
        try (Turn relay = relay(0, null); Client c = new Client(relay)) {
            assertEquals(0, c.ask(Turn.ALLOCATE, OVER_UDP));
            byte[] good = c.nonce;
            for (String bad : List.of("1", "5f000000" + "0123456789abcdef")) {
                c.nonce = bad.getBytes(StandardCharsets.UTF_8);
                assertEquals(438, c.ask(Turn.REFRESH), bad);
            }
            c.nonce = good;
            String[] login = c.login;
            for (String name : List.of("alice", "soon:alice", "1:alice")) {
                c.login = new String[] {name, login[1]};
                assertEquals(401, c.ask(Turn.REFRESH), name);
            }
            c.login = login;
            c.nonce = good;
            c.raw(new Turn.Builder(Turn.REFRESH, Turn.REQUEST, c.txid).fingerprint());
            assertEquals(1, Turn.parse(c.next(WAIT_MILLIS)).get(Turn.A_ERROR)[3], "an unsigned request was accepted");
            byte[] life = c.send(Turn.REFRESH, lifetime(-1)).get(Turn.A_LIFETIME);
            assertEquals(Duration.ofHours(1).toSeconds(), ByteBuffer.wrap(life).getInt());
            relay.dropExpired(Instant.now());
            assertEquals(1, relay.allocations(), "an allocation in use was dropped");
            relay.dropExpired(Instant.now().plus(Duration.ofHours(2)));
            assertEquals(0, relay.allocations(), "an old allocation was kept");
        }
    }

    @Test
    void onlyPermittedPeersReachAClient() throws Exception {
        try (Turn relay = relay(0, ip -> true); Client c = new Client(relay); DatagramSocket peer = new DatagramSocket(0, HERE)) {
            Turn.Attr to = c.peer("127.0.0.1", peer.getLocalPort());
            Turn.Attr lost = new Turn.Attr(Turn.A_DATA, "lost".getBytes(StandardCharsets.US_ASCII));
            byte[] onChannel = {0x40, 0x01, 0, 4, 'l', 'o', 's', 't'};
            c.indicate(to, lost);
            c.raw(onChannel);
            c.raw("not a relay message, only text".getBytes(StandardCharsets.US_ASCII));
            c.raw(new Turn.Builder(Turn.BINDING, Turn.SUCCESS, c.txid).fingerprint());
            c.raw(new Turn.Builder(Turn.BINDING, Turn.INDICATION, c.txid).fingerprint());
            Turn.Msg made = c.send(Turn.ALLOCATE, OVER_UDP);
            InetSocketAddress relayed = Turn.parseXorAddr(made.get(Turn.A_RELAYED), made.txid);
            peer.send(new DatagramPacket(new byte[] {1}, 1, relayed));
            c.raw(onChannel);
            assertNull(receive(peer, QUIET_MILLIS), "a peer without a permission was reached");
            assertNull(c.next(QUIET_MILLIS), "a peer without a permission reached the client");
            assertEquals(0, c.ask(Turn.CREATE_PERMISSION, to));
            c.indicate(to);
            c.indicate(lost);
            c.raw(Arrays.copyOf(onChannel, 6));
            byte[] large = "large".repeat(1000).getBytes(StandardCharsets.US_ASCII);
            c.indicate(to, new Turn.Attr(Turn.A_DATA, large));
            assertArrayEquals(large, receive(peer, WAIT_MILLIS));
        }
    }

    @Test
    void aRelayWithoutFreePortsSaysSo() throws Exception {
        try (DatagramSocket busy = new DatagramSocket()) {
            int port = busy.getLocalPort();
            try (Turn relay = Turn.listen("", 0, new Turn.Settings(" ", SECRET, HERE, port, port, 0, null))) {
                assertTrue(relay.port() > 0);
            }
            try (Turn relay = Turn.listen("127.0.0.1", 0, new Turn.Settings("test", SECRET, HERE, port, port, 0, null)); Client c = new Client(relay)) {
                assertEquals(508, c.ask(Turn.ALLOCATE, OVER_UDP));
                assertEquals(508, c.ask(Turn.ALLOCATE, OVER_UDP));
            }
            assertThrows(IOException.class, () -> Turn.listen("0.0.0.0", port, new Turn.Settings("test", SECRET, HERE, 0, 0, 0, null)).close());
        }
    }

    @Test
    void cutMessagesAreNotParsed() {
        byte[] whole = new Turn.Builder(Turn.BINDING, Turn.REQUEST, new byte[Turn.TXID_BYTES]).add(Turn.A_DATA, new byte[] {1, 2, 3}).bytes();
        assertNotNull(Turn.parse(whole));
        assertNull(Turn.parse(Arrays.copyOf(whole, whole.length - 1)));
        byte[] odd = whole.clone();
        odd[3] = 7;
        assertNull(Turn.parse(odd));
        byte[] tooLong = whole.clone();
        tooLong[Turn.HEADER + 3] = 9;
        assertNull(Turn.parse(tooLong));
        Turn.Msg unsigned = Turn.parse(whole);
        assertFalse(Turn.checkIntegrity(unsigned, new byte[1]));
        assertFalse(Turn.checkIntegrity(Turn.parse(new Turn.Builder(Turn.BINDING, Turn.REQUEST, new byte[Turn.TXID_BYTES]).add(Turn.A_INTEGRITY, new byte[4]).bytes()), new byte[1]));
    }
}
