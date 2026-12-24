package org.jtak.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

import org.jtak.Config;
import org.jtak.core.Broker;
import org.jtak.cot.CotEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Positions that arrive as single datagrams, also on a multicast group. */
class UdpServerTest {
    private static final String GROUP = "239.2.3.9";
    private final Broker broker = new Broker(Config::new);

    @AfterEach
    void stop() {
        broker.shutdown();
    }

    private void arrives(UdpServer server, String uid) throws Exception {
        CotEvent position = CotEvent.create(uid, "a-f-G", 60);
        position.detail.add("contact").attr("callsign", uid).attr("endpoint", "*:-1:stcp");
        try (server; DatagramSocket s = new DatagramSocket()) {
            server.start();
            for (byte[] packet : new byte[][] {"<broken".getBytes(StandardCharsets.UTF_8), {(byte) 0xbf, 1, (byte) 0xbf, 9, 9}, position.toXmlString().getBytes(StandardCharsets.UTF_8)}) {
                s.send(new DatagramPacket(packet, packet.length, InetAddress.getLoopbackAddress(), server.port()));
            }
            Instant end = Instant.now().plusSeconds(10);
            while (broker.latest(uid) == null && Instant.now().isBefore(end)) {
                Thread.sleep(10);
            }
            assertNotNull(broker.latest(uid), uid + " never arrived");
        }
    }

    @Test
    void datagramsAreReadAndBrokenOnesSkipped() throws Exception {
        arrives(UdpServer.unicast("127.0.0.1", 0, broker, Config::new), "UDP-1");
        arrives(UdpServer.multicast(GROUP, 0, broker, Config::new), "UDP-2");
        assertNull(broker.latest("none"));
    }

    @Test
    void aGroupThatCannotBeJoinedIsExplainedAndFreesItsPort() throws Exception {
        int port;
        try (DatagramSocket free = new DatagramSocket(new InetSocketAddress(0))) {
            port = free.getLocalPort();
        }
        for (String[] bad : new String[][] {{"10.1.2.3", "", "10.1.2.3 is not a multicast address"}, {GROUP, "no-such-card", "no network interface named no-such-card"}}) {
            String why = assertThrows(IOException.class, () -> UdpServer.input("127.0.0.1", port, bad[0], bad[1], broker, Config::new, null)).getMessage();
            assertEquals(bad[2], why);
            try (DatagramSocket again = new DatagramSocket(new InetSocketAddress(port))) {
                assertTrue(again.isBound());
            }
        }
    }
}
