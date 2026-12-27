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
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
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
        return Turn.listen("127.0.0.1", 0, new Turn.Settings("test", user -> SECRET, HERE, 0, 0, maxPerUser, allowed));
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
            try (Turn relay = Turn.listen("", 0, new Turn.Settings(" ", user -> SECRET, HERE, port, port, 0, null))) {
                assertTrue(relay.port() > 0);
            }
            try (Turn relay = Turn.listen("127.0.0.1", 0, new Turn.Settings("test", user -> SECRET, HERE, port, port, 0, null)); Client c = new Client(relay)) {
                assertEquals(508, c.ask(Turn.ALLOCATE, OVER_UDP));
                assertEquals(508, c.ask(Turn.ALLOCATE, OVER_UDP));
            }
            assertThrows(IOException.class, () -> Turn.listen("0.0.0.0", port, new Turn.Settings("test", user -> SECRET, HERE, 0, 0, 0, null)).close());
        }
    }

    @Test
    void callsWorkWhenTheUsualRelayPortsAreTaken() throws Exception {
        int usualPorts = Turn.DEFAULT_RELAY_PORT_MAX - Turn.DEFAULT_RELAY_PORT_MIN + 1;
        List<AutoCloseable> open = new ArrayList<>();
        try (Turn relay = relay(2 * usualPorts, null)) {
            for (int port = Turn.DEFAULT_RELAY_PORT_MIN; port <= Turn.DEFAULT_RELAY_PORT_MAX; port++) {
                try {
                    open.add(new DatagramSocket(port));
                } catch (SocketException e) {
                    // A port that cannot be opened is taken already.
                    continue;
                }
            }
            for (int i = 0; i < usualPorts; i++) {
                Client c = new Client(relay);
                open.add(c);
                assertEquals(0, c.ask(Turn.ALLOCATE, OVER_UDP), "relay " + i);
            }
            Client oneTooMany = new Client(relay);
            open.add(oneTooMany);
            assertEquals(508, oneTooMany.ask(Turn.ALLOCATE, OVER_UDP));
        } finally {
            for (AutoCloseable one : open) {
                one.close();
            }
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

    /** Someone who may use the relay must not be able to fill the memory of the server. */
    @Test
    void aClientLetsOnlySoManyPeersThrough() throws Exception {
        try (Turn relay = relay(0, ip -> true); Client c = new Client(relay)) {
            assertEquals(0, c.ask(Turn.ALLOCATE, OVER_UDP));
            for (int i = 0; i < Turn.MAX_PERMISSIONS; i++) {
                assertEquals(0, c.ask(Turn.CREATE_PERMISSION, c.peer("10.0." + (i >> 8) + "." + (i & 0xff), 9)), "peer " + i);
            }
            assertEquals(508, c.ask(Turn.CREATE_PERMISSION, c.peer("10.9.9.9", 9)));
            assertEquals(508, c.ask(Turn.CHANNEL_BIND, channel(CHANNEL), c.peer("10.9.9.9", 9)));
            assertEquals(0, c.ask(Turn.CREATE_PERMISSION, c.peer("10.0.0.1", 9)), "a known peer could not be renewed");
            Turn.Allocation allocation = relay.allocationOf("alice");
            synchronized (allocation) {
                allocation.perms.put(InetAddress.getByName("10.0.0.2"), Instant.now().minusSeconds(1));
            }
            assertEquals(0, c.ask(Turn.CREATE_PERMISSION, c.peer("10.9.9.9", 9)), "a permission that ran out still took up room");
            assertEquals(0, c.ask(Turn.CHANNEL_BIND, channel(CHANNEL), c.peer("10.0.0.1", 9)));
        }
    }

    @Test
    void permissionsAndChannelsRunOut() throws Exception {
        try (Turn relay = relay(0, ip -> true); Client c = new Client(relay); DatagramSocket peer = new DatagramSocket(0, HERE)) {
            Turn.Attr to = c.peer("127.0.0.1", peer.getLocalPort());
            Turn.Msg made = c.send(Turn.ALLOCATE, OVER_UDP);
            DatagramPacket hello = new DatagramPacket(new byte[] {1}, 1, Turn.parseXorAddr(made.get(Turn.A_RELAYED), made.txid));
            assertEquals(0, c.ask(Turn.CHANNEL_BIND, channel(CHANNEL), to));
            byte[] onChannel = {0x40, 0x01, 0, 2, 'h', 'i'};
            c.raw(onChannel);
            assertArrayEquals(new byte[] {'h', 'i'}, receive(peer, WAIT_MILLIS));
            peer.send(hello);
            assertEquals(5, c.next(WAIT_MILLIS).length, "a message on a channel has a 4 byte header");
            Turn.Allocation allocation = relay.allocationOf("alice");
            Instant past = Instant.now().minusSeconds(1);
            synchronized (allocation) {
                allocation.channels.computeIfPresent(CHANNEL, (number, open) -> new Turn.Channel(open.peer(), past));
            }
            c.raw(onChannel);
            assertNull(receive(peer, QUIET_MILLIS), "a channel that ran out still sends");
            c.raw(new byte[] {0x40, 0x02, 0, 2, 'n', 'o'});
            assertNull(receive(peer, QUIET_MILLIS), "a channel nobody opened sends");
            synchronized (allocation) {
                allocation.channels.put(CHANNEL + 1, new Turn.Channel((InetSocketAddress) peer.getLocalSocketAddress(), Instant.now().plusSeconds(9)));
                allocation.perms.clear();
            }
            c.raw(new byte[] {0x40, 0x02, 0, 2, 'n', 'o'});
            assertNull(receive(peer, QUIET_MILLIS), "a channel sends to a peer that is not let through");
            assertEquals(0, c.ask(Turn.CREATE_PERMISSION, to));
            peer.send(hello);
            assertEquals(Turn.DATA, Turn.parse(c.next(WAIT_MILLIS)).method, "a peer without a channel arrives as a plain message");
            synchronized (allocation) {
                allocation.perms.replaceAll((ip, until) -> past);
            }
            peer.send(hello);
            assertNull(c.next(QUIET_MILLIS), "a permission that ran out still lets a peer through");
        }
    }

    @Test
    void unusualRequestsAreAnsweredOrIgnored() throws Exception {
        try (Turn relay = relay(0, ip -> true); Client c = new Client(relay)) {
            for (byte[] odd : new byte[][] {{}, {0x40}, {0x40, 1, 0, 0}, {0, 1, 0, 4}}) {
                c.raw(odd);
            }
            byte[] unsigned = new Turn.Builder(Turn.REFRESH, Turn.REQUEST, c.txid).add(Turn.A_USERNAME, c.login[0].getBytes(StandardCharsets.UTF_8)).fingerprint();
            c.raw(unsigned);
            assertEquals(4, Turn.parse(c.next(WAIT_MILLIS)).get(Turn.A_ERROR)[2]);
            byte[] noIntegrity = new Turn.Builder(Turn.REFRESH, Turn.REQUEST, c.txid).add(Turn.A_USERNAME, c.login[0].getBytes(StandardCharsets.UTF_8)).add(Turn.A_NONCE, c.nonce).fingerprint();
            c.raw(noIntegrity);
            assertEquals(1, Turn.parse(c.next(WAIT_MILLIS)).get(Turn.A_ERROR)[3]);
            assertEquals(442, c.ask(Turn.ALLOCATE, new Turn.Attr(Turn.A_TRANSPORT, new byte[0])));
            assertEquals(0, c.ask(Turn.ALLOCATE, OVER_UDP, new Turn.Attr(Turn.A_LIFETIME, new byte[2])), "a cut lifetime counts as none");
            assertEquals(400, c.ask(Turn.CHANNEL_BIND, new Turn.Attr(Turn.A_CHANNEL, new byte[1]), c.peer("127.0.0.1", 9)));
            assertEquals(400, c.ask(Turn.CHANNEL_BIND, channel(CHANNEL)));
            assertEquals(400, c.ask(Turn.CHANNEL_BIND, channel(0x3fff), c.peer("127.0.0.1", 9)));
            assertEquals(400, c.ask(Turn.CHANNEL_BIND, channel(0x8000), c.peer("127.0.0.1", 9)));
        }
        try (Turn plain = relay(0, null)) {
            for (String refused : List.of("0.0.0.0", "224.0.0.1", "127.0.0.1", "169.254.1.1", "::", "ff02::1", "::1", "fe80::1")) {
                assertFalse(plain.peerAllowed(InetAddress.getByName(refused)), refused);
            }
            assertTrue(plain.peerAllowed(InetAddress.getByName("192.0.2.7")));
        }
    }

    @Test
    void theRelayGoesOnAfterFaults() throws Exception {
        Turn.Settings faulty = new Turn.Settings("test", user -> {
            if (user.equals("broken")) {
                throw new IllegalStateException("the accounts cannot be read");
            }
            return SECRET;
        }, HERE, 0, 0, 1, address -> true);
        try (Turn relay = Turn.listen("127.0.0.1", 0, faulty); Client alice = new Client(relay)) {
            alice.login = Turn.credentials(SECRET, "broken", Duration.ofHours(1));
            Turn.Builder b = new Turn.Builder(Turn.ALLOCATE, Turn.REQUEST, alice.txid).add(Turn.A_USERNAME, alice.login[0].getBytes(StandardCharsets.UTF_8)).add(Turn.A_NONCE, alice.nonce);
            alice.raw(b.integrity(Turn.longTermKey(alice.login[0], "test", alice.login[1])).fingerprint());
            assertEquals(null, alice.next(QUIET_MILLIS));
            relay.socket.setSoTimeout(1);
            alice.login = Turn.credentials(SECRET, "alice", Duration.ofHours(1));
            assertEquals(0, alice.ask(Turn.ALLOCATE, OVER_UDP));
            assertEquals(null, alice.next(QUIET_MILLIS));
            relay.socket.setSoTimeout(0);
            assertEquals(0, alice.ask(Turn.CREATE_PERMISSION, alice.peer("127.0.0.1", 9)));
            alice.indicate(alice.peer("127.0.0.1", 0), new Turn.Attr(Turn.A_DATA, new byte[] {1}));
            assertEquals(0, alice.ask(Turn.REFRESH, lifetime(60)), "a peer nobody can reach ended the relay");
            relay.socket.close();
            relay.send(alice.server, new byte[] {1});
        }
    }

    @Test
    void settingsThatCannotWorkAreReplaced() throws Exception {
        for (int[] ports : new int[][] {{0, 0}, {50_000, 40_000}}) {
            try (Turn relay = Turn.listen("127.0.0.1", 0, new Turn.Settings("test", user -> SECRET, null, ports[0], ports[1], 0, null)); Client c = new Client(relay)) {
                Turn.Msg made = c.send(Turn.ALLOCATE, OVER_UDP);
                InetSocketAddress relayed = Turn.parseXorAddr(made.get(Turn.A_RELAYED), made.txid);
                assertEquals(HERE, relayed.getAddress(), "without an address of its own the relay gives the one it listens on");
                assertTrue(relayed.getPort() >= Turn.DEFAULT_RELAY_PORT_MIN && relayed.getPort() <= Turn.DEFAULT_RELAY_PORT_MAX, relayed.toString());
            }
        }
    }

    @Test
    void aSignatureThatIsCutOffIsWrong() {
        byte[] whole = new Turn.Builder(Turn.BINDING, Turn.REQUEST, new byte[Turn.TXID_BYTES]).integrity(new byte[1]).bytes();
        Turn.Msg cut = Turn.parse(whole);
        assertTrue(Turn.checkIntegrity(cut, new byte[1]));
        cut.raw = Arrays.copyOf(whole, whole.length - 1);
        assertFalse(Turn.checkIntegrity(cut, new byte[1]));
    }
}
