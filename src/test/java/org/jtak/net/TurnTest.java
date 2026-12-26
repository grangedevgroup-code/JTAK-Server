package org.jtak.net;

import org.jtak.TestPorts;
import org.junit.jupiter.api.Test;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The STUN and TURN relay, driven by a hand-built client over loopback. */
class TurnTest {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final byte[] SECRET = "test-secret-0123456789".getBytes(StandardCharsets.UTF_8);

    /** The RFC 5769 sample requests check out with both short-term and long-term keys. */
    @Test
    void rfc5769SampleIntegrity() {
        byte[] shortTerm = HexFormat.of().parseHex("000100582112a442b7e7a701bc34d686fa87dfae802200105354554e20746573742063"
                + "6c69656e74002400046e0001ff80290008932ff9b151263b36000600096576746a3a68367659202020000800149aeaa70cbfd8cb56"
                + "781ef2b5b2d3f249c1b571a280280004e57a3bcf");
        Turn.Msg a = Turn.parse(shortTerm);
        assertNotNull(a);
        assertEquals(Turn.BINDING, a.method);
        assertTrue(Turn.checkIntegrity(a, "VOkJxbRl1RmTxUk/WvJxBt".getBytes(StandardCharsets.UTF_8)));
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        int fp = shortTerm.length - 8;
        byte[] head = Arrays.copyOf(shortTerm, fp);
        crc.update(head);
        assertEquals(0xe57a3bcfL, (crc.getValue() ^ 0x5354554eL) & 0xffffffffL);

        byte[] longTerm = HexFormat.of().parseHex("000100602112a44278ad3433c6ad72c029da412e00060012e3839ee38388e383aae38383"
                + "e382afe382b900000015001c662f2f3439396b39353464364f4c33346f4c39465354767936347341001400"
                + "0b6578616d706c652e6f726700000800" + "14f67024656dd64a3e02b8e0712e85c9a28ca89666");
        Turn.Msg b = Turn.parse(longTerm);
        assertNotNull(b);
        String user = "\u30DE\u30C8\u30EA\u30C3\u30AF\u30B9";
        assertEquals(user, new String(b.get(Turn.A_USERNAME), StandardCharsets.UTF_8));
        assertTrue(Turn.checkIntegrity(b, Turn.longTermKey(user, "example.org", "TheMatrIX")));
        assertTrue(!Turn.checkIntegrity(b, Turn.longTermKey(user, "example.org", "TheMatrix")));
    }

    @Test
    void xorAddressRoundTrips() throws Exception {
        byte[] tx = new byte[12];
        RANDOM.nextBytes(tx);
        for (String ip : new String[] {"192.0.2.1", "2001:db8::1"}) {
            InetSocketAddress a = new InetSocketAddress(InetAddress.getByName(ip), 32853);
            assertEquals(a, Turn.parseXorAddr(Turn.xorAddr(a, tx), tx));
        }
    }

    @Test
    void bindingAllocateAndRelay() throws Exception {
        int relayPort = TestPorts.free();
        try (Turn t =
                        Turn.listen(
                                "127.0.0.1",
                                0,
                                new Turn.Settings(
                                        "jtak",
                                        user -> SECRET,
                                        InetAddress.getLoopbackAddress(),
                                        relayPort,
                                        relayPort,
                                        2,
                                        ip -> true),
                                Duration.ofMillis(50));
                DatagramSocket client = new DatagramSocket(0, InetAddress.getLoopbackAddress());
                DatagramSocket peer = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            client.setSoTimeout(3000);
            peer.setSoTimeout(3000);
            InetSocketAddress server = new InetSocketAddress(InetAddress.getLoopbackAddress(), t.port());

            Turn.Msg bound = call(client, server, new Turn.Builder(Turn.BINDING, Turn.REQUEST, tx()).fingerprint());
            assertEquals(Turn.SUCCESS, bound.cls);
            assertEquals(client.getLocalPort(), Turn.parseXorAddr(bound.get(Turn.A_XOR_MAPPED), bound.txid).getPort());

            Turn.Msg challenge = call(client, server, new Turn.Builder(Turn.ALLOCATE, Turn.REQUEST, tx())
                    .add(Turn.A_TRANSPORT, new byte[] {17, 0, 0, 0}).fingerprint());
            assertEquals(Turn.ERROR, challenge.cls);
            assertEquals(4, challenge.get(Turn.A_ERROR)[2]);
            byte[] nonce = challenge.get(Turn.A_NONCE);
            assertNotNull(nonce);

            String[] wrong = Turn.credentials("other-secret".getBytes(StandardCharsets.UTF_8), "alice", Duration.ofHours(1));
            Turn.Msg refused =
                    call(
                            client,
                            server,
                            authed(Turn.ALLOCATE, wrong, nonce)
                                    .add(Turn.A_TRANSPORT, new byte[] {17, 0, 0, 0}),
                            wrong);
            assertEquals(Turn.ERROR, refused.cls, "a password signed with another secret was accepted");

            String[] expired = Turn.credentials(SECRET, "alice", Duration.ofHours(-1));
            assertEquals(
                    Turn.ERROR,
                    call(
                                    client,
                                    server,
                                    authed(Turn.ALLOCATE, expired, nonce)
                                            .add(Turn.A_TRANSPORT, new byte[] {17, 0, 0, 0}),
                                    expired)
                            .cls,
                    "expired credentials were accepted");

            String[] cred = Turn.credentials(SECRET, "alice", Duration.ofHours(1));
            Turn.Msg alloc =
                    call(
                            client,
                            server,
                            authed(Turn.ALLOCATE, cred, nonce)
                                    .add(Turn.A_TRANSPORT, new byte[] {17, 0, 0, 0}),
                            cred);
            assertEquals(Turn.SUCCESS, alloc.cls, () -> "allocation refused with error " + errorCode(alloc));
            byte[] key = Turn.longTermKey(cred[0], "jtak", cred[1]);
            assertTrue(Turn.checkIntegrity(alloc, key), "the server's reply is not signed with the long-term key");
            InetSocketAddress relayed = Turn.parseXorAddr(alloc.get(Turn.A_RELAYED), alloc.txid);
            assertEquals(1, t.allocations());

            InetSocketAddress peerAddr = (InetSocketAddress) peer.getLocalSocketAddress();
            byte[] stx = tx();
            client.send(
                    packet(
                            new Turn.Builder(Turn.SEND, Turn.INDICATION, stx)
                                    .add(Turn.A_PEER, Turn.xorAddr(peerAddr, stx))
                                    .add(Turn.A_DATA, "blocked".getBytes(StandardCharsets.UTF_8))
                                    .fingerprint(),
                            server));
            assertNull(receive(peer, 500), "data went to a peer without a permission");

            Turn.Msg perm =
                    call(
                            client,
                            server,
                            authed(Turn.CREATE_PERMISSION, cred, nonce)
                                    .add(Turn.A_PEER, Turn.xorAddr(peerAddr, lastTx)),
                            cred);
            assertEquals(Turn.SUCCESS, perm.cls);
            stx = tx();
            client.send(
                    packet(
                            new Turn.Builder(Turn.SEND, Turn.INDICATION, stx)
                                    .add(Turn.A_PEER, Turn.xorAddr(peerAddr, stx))
                                    .add(Turn.A_DATA, "hello peer".getBytes(StandardCharsets.UTF_8))
                                    .fingerprint(),
                            server));
            DatagramPacket got = receive(peer, 3000);
            assertNotNull(got, "the send indication was not relayed");
            assertEquals("hello peer", new String(got.getData(), 0, got.getLength(), StandardCharsets.UTF_8));
            assertEquals(relayed.getPort(), got.getPort());

            peer.send(new DatagramPacket("hello client".getBytes(StandardCharsets.UTF_8), 12, relayed));
            Turn.Msg data = Turn.parse(Arrays.copyOf(receive(client, 3000).getData(), 2000));
            assertEquals(Turn.DATA, data.method);
            assertEquals("hello client", new String(data.get(Turn.A_DATA), StandardCharsets.UTF_8));

            Turn.Msg bind =
                    call(
                            client,
                            server,
                            authed(Turn.CHANNEL_BIND, cred, nonce)
                                    .add(Turn.A_CHANNEL, new byte[] {0x40, 0x01, 0, 0})
                                    .add(Turn.A_PEER, Turn.xorAddr(peerAddr, lastTx)),
                            cred);
            assertEquals(Turn.SUCCESS, bind.cls);
            client.send(packet(new byte[] {0x40, 0x01, 0, 3, 'a', 'b', 'c'}, server));
            got = receive(peer, 3000);
            assertEquals("abc", new String(got.getData(), 0, got.getLength(), StandardCharsets.UTF_8));
            peer.send(new DatagramPacket(new byte[] {'x', 'y'}, 2, relayed));
            DatagramPacket cd = receive(client, 3000);
            assertArrayEquals(new byte[] {0x40, 0x01, 0, 2, 'x', 'y'}, Arrays.copyOf(cd.getData(), cd.getLength()));

            Turn.Msg again =
                    call(
                            client,
                            server,
                            authed(Turn.ALLOCATE, cred, nonce)
                                    .add(Turn.A_TRANSPORT, new byte[] {17, 0, 0, 0}),
                            cred);
            assertEquals(Turn.ERROR, again.cls, "a second allocation from the same address was accepted");

            Turn.Msg gone =
                    call(
                            client,
                            server,
                            authed(Turn.REFRESH, cred, nonce).add(Turn.A_LIFETIME, new byte[4]),
                            cred);
            assertEquals(Turn.SUCCESS, gone.cls);
            assertEquals(0, t.allocations());

            Turn.Msg second = call(client, server, authed(Turn.ALLOCATE, cred, nonce).add(Turn.A_TRANSPORT, new byte[] {17, 0, 0, 0}), cred);
            assertEquals(Turn.SUCCESS, second.cls);
            t.allocationOf("alice").expires = java.time.Instant.EPOCH;
            long end = System.currentTimeMillis() + 5000;
            while (t.allocations() > 0 && System.currentTimeMillis() < end) {
                Thread.onSpinWait();
            }
            assertEquals(0, t.allocations(), "a relay whose time was over stayed open");
        }
    }

    @Test
    void loopbackPeersAreRefusedByDefault() throws Exception {
        try (Turn t = Turn.listen("127.0.0.1", 0, new Turn.Settings("jtak", user -> SECRET, null, 0, 0, 0, null))) {
            assertTrue(!t.peerAllowed(InetAddress.getLoopbackAddress()));
            assertTrue(!t.peerAllowed(InetAddress.getByName("169.254.1.1")));
            assertTrue(t.peerAllowed(InetAddress.getByName("192.0.2.7")));
        }
    }

    private byte[] lastTx;

    private byte[] tx() {
        lastTx = new byte[12];
        RANDOM.nextBytes(lastTx);
        return lastTx;
    }

    private Turn.Builder authed(int method, String[] cred, byte[] nonce) {
        return new Turn.Builder(method, Turn.REQUEST, tx())
                .add(Turn.A_USERNAME, cred[0].getBytes(StandardCharsets.UTF_8))
                .add(Turn.A_REALM, "jtak".getBytes(StandardCharsets.UTF_8))
                .add(Turn.A_NONCE, nonce);
    }

    private static Turn.Msg call(DatagramSocket s, InetSocketAddress to, Turn.Builder b, String[] cred)
            throws Exception {
        return call(s, to, b.integrity(Turn.longTermKey(cred[0], "jtak", cred[1])).fingerprint());
    }

    private static Turn.Msg call(DatagramSocket s, InetSocketAddress to, byte[] req) throws Exception {
        s.send(packet(req, to));
        DatagramPacket p = receive(s, 3000);
        assertNotNull(p, "no reply from the relay");
        Turn.Msg m = Turn.parse(Arrays.copyOf(p.getData(), p.getLength()));
        assertNotNull(m);
        assertArrayEquals(Arrays.copyOfRange(req, 8, 20), m.txid);
        return m;
    }

    private static int errorCode(Turn.Msg m) {
        byte[] e = m.get(Turn.A_ERROR);
        return e == null || e.length < 4 ? 0 : (e[2] & 7) * 100 + (e[3] & 0xff);
    }

    private static DatagramPacket packet(byte[] b, InetSocketAddress to) {
        return new DatagramPacket(b, b.length, to);
    }

    private static DatagramPacket receive(DatagramSocket s, int ms) throws Exception {
        s.setSoTimeout(ms);
        DatagramPacket p = new DatagramPacket(new byte[65536], 65536);
        try {
            s.receive(p);
            return p;
        } catch (SocketTimeoutException e) {
            return null;
        }
    }
}
