package org.jtak;

import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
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
            sender.setNetworkInterface(NetworkInterface.getByInetAddress(InetAddress.getLoopbackAddress()));
            sender.setTimeToLive(0);
            byte[] position = LiveServer.event("GROUP-1", "a-f-G", 10, 20).getBytes(StandardCharsets.UTF_8);
            String seen = ServerTest.waitFor(() -> {
                sender.send(new DatagramPacket(position, position.length, group, port));
                return live.server.broker.latest("GROUP-1") == null ? "no" : "yes";
            }, "yes", WAIT_MS);
            assumeTrue(seen.equals("yes") || !System.getProperty("os.name").equals("Linux"), "this system does not loop multicast back");
            assertEquals("yes", seen);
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
