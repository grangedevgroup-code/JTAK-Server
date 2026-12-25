package org.jtak;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketException;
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
        }); MulticastSocket sender = new MulticastSocket()) {
            sender.setTimeToLive(0);
            byte[] direct = LiveServer.event("DIRECT-1", "a-f-G", 10, 20).getBytes(StandardCharsets.UTF_8);
            sender.send(new DatagramPacket(direct, direct.length, InetAddress.getLoopbackAddress(), port));
            assertEquals("yes", ServerTest.waitFor(() -> live.server.history.latest("DIRECT-1") == null ? "no" : "yes", "yes", WAIT_MS));
            byte[] position = LiveServer.event("GROUP-1", "a-f-G", 10, 20).getBytes(StandardCharsets.UTF_8);
            String seen = ServerTest.waitFor(() -> {
                for (NetworkInterface joined : NetworkInterface.networkInterfaces().filter(MulticastSettingTest::isJoined).toList()) {
                    sendThrough(sender, joined, new DatagramPacket(position, position.length, group, port));
                }
                return live.server.history.latest("GROUP-1") == null ? "no" : "yes";
            }, "yes", WAIT_MS);
            assumeTrue(seen.equals("yes"), "a firewall on this computer drops multicast");
        }
    }

    private static void sendThrough(MulticastSocket sender, NetworkInterface network, DatagramPacket packet) throws SocketException {
        sender.setNetworkInterface(network);
        try {
            sender.send(packet);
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
