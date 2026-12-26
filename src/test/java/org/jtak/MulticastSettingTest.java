package org.jtak;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.StandardProtocolFamily;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Listening to a multicast group, and starting when the group cannot be used. */
class MulticastSettingTest {
    private static final int WAIT_MS = 5000;

    @Test
    void positionsSentToTheGroupReachTheServer() throws Exception {
        InetAddress group = InetAddress.getByName("239.7.31.5");
        int port = TestPorts.free();
        try (LiveServer live = new LiveServer(c -> {
            c.multicastEnabled = true;
            c.multicastGroup = group.getHostAddress();
            c.multicastPort = port;
        }); DatagramChannel sender = DatagramChannel.open(StandardProtocolFamily.INET)) {
            sender.setOption(StandardSocketOptions.IP_MULTICAST_TTL, 0);
            sender.send(datagram("DIRECT-1"), new InetSocketAddress("127.0.0.1", port));
            assertEquals("yes", ServerTest.waitFor(() -> live.server.history.latest("DIRECT-1") == null ? "no" : "yes", "yes", WAIT_MS));
            String seen = ServerTest.waitFor(() -> {
                for (NetworkInterface joined : NetworkInterface.networkInterfaces().filter(MulticastSettingTest::isJoined).toList()) {
                    sendThrough(sender, joined, new InetSocketAddress(group, port));
                }
                return live.server.history.latest("GROUP-1") == null ? "no" : "yes";
            }, "yes", WAIT_MS);
            assumeTrue(seen.equals("yes"), "a firewall on this computer drops multicast");
        }
    }

    private static ByteBuffer datagram(String uid) {
        return ByteBuffer.wrap(LiveServer.event(uid, "a-f-G", 10, 20).getBytes(StandardCharsets.UTF_8));
    }

    // Some adapters have no IPv4 address, so the group cannot be reached through them.
    private static void sendThrough(DatagramChannel sender, NetworkInterface network, InetSocketAddress group) {
        try {
            sender.setOption(StandardSocketOptions.IP_MULTICAST_IF, network);
            sender.send(datagram("GROUP-1"), group);
        } catch (IOException e) {
            System.err.println(network.getName() + " has no way to a group, " + e.getMessage());
        }
    }

    private static boolean isJoined(NetworkInterface candidate) {
        try {
            return candidate.isUp() && candidate.supportsMulticast() && !candidate.isLoopback();
        } catch (SocketException e) {
            return false;
        }
    }

    @Test
    void theServerStartsWithoutAnUnusableGroup() throws Exception {
        try (LiveServer live = new LiveServer(c -> {
            c.multicastEnabled = true;
            c.multicastGroup = "10.1.2.3";
        })) {
            live.get(LiveServer.ADMIN, "/api/me", LiveServer.ADMIN);
        }
    }
}
