package org.jtak.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.net.BindException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.jtak.ChildJava;
import org.jtak.Config;
import org.jtak.Server;
import org.jtak.core.Broker;
import org.jtak.cot.CotEvent;
import org.jtak.proto.TakProto;
import org.jtak.util.Json;
import org.jtak.util.KeptLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Datagrams that reach the added inputs and data feeds, in every form devices send them. */
class UdpServerTest {
    private static final int WAIT_MS = 10_000;
    private static final int MESH_START = 0xbf;
    private static final String GROUP = "239.7.31.6";
    private Server server;
    private DatagramSocket sender;

    @BeforeEach
    void start() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = 0;
        c.udpPort = 0;
        c.tlsPort = 0;
        c.httpPort = 0;
        c.httpsPort = 0;
        c.enrollPort = 0;
        c.multicastEnabled = false;
        var dir = Files.createTempDirectory("jtak-udp");
        c.save(dir.resolve("config.json"));
        server = new Server(dir, "test");
        server.start();
        sender = new DatagramSocket();
    }

    @AfterEach
    void stop() {
        sender.close();
        server.close();
    }

    private static int freePort() throws IOException {
        try (DatagramSocket s = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            return s.getLocalPort();
        }
    }

    private void send(byte[] data, int port) throws IOException {
        sender.send(new DatagramPacket(data, data.length, InetAddress.getLoopbackAddress(), port));
    }

    private static byte[] xml(String uid) {
        return CotEvent.create(uid, "a-f-G", 60).toXmlString().getBytes(StandardCharsets.UTF_8);
    }

    // The TAK protocol datagram a device sends to its local network.
    private static byte[] mesh(byte[] message) {
        byte[] out = new byte[message.length + 3];
        out[0] = (byte) MESH_START;
        out[1] = 1;
        out[2] = (byte) MESH_START;
        System.arraycopy(message, 0, out, 3, message.length);
        return out;
    }

    private static void await(BooleanSupplier done, String what) throws InterruptedException {
        Instant end = Instant.now().plusMillis(WAIT_MS);
        while (!done.getAsBoolean()) {
            assertTrue(Instant.now().isBefore(end), what);
            Thread.sleep(10);
        }
    }

    private void awaitEvent(String uid) throws InterruptedException {
        await(() -> server.history.latest(uid) != null, uid + " never arrived");
    }

    private Map<String, Object> listener(String kind, String name, String protocol, int port, Object... more) {
        Map<String, Object> def = Json.map("kind", kind, "name", name, "uuid", name + "-id", "type", "Streaming", "protocol", protocol, "port", port, "enabled", true);
        def.putAll(Json.map(more));
        assertNull(server.inputs.validate(def, null));
        return server.inputs.save(def, null);
    }

    @Test
    void anInputCountsWhatItTakesAndSkipsWhatItCannotRead() throws Exception {
        int port = freePort();
        Map<String, Object> input = listener("input", "radio", "udp", port, "filterGroups", List.of("Red"));
        send("not an event".getBytes(StandardCharsets.UTF_8), port);
        send(mesh(TakProto.encodeControl(1, 1)), port);
        send(mesh(new byte[] {(byte) 0xff}), port);
        send(xml("PLAIN"), port);
        send(mesh(TakProto.encodeEvent(CotEvent.create("MESH", "a-f-G", 60))), port);
        awaitEvent("PLAIN");
        awaitEvent("MESH");
        assertEquals(java.util.Set.of("Red"), server.history.latest("MESH").groups());
        assertEquals(2, server.inputs.stats(input).messages.get());
    }

    @Test
    void aFeedTakesDatagramsAsItsOwn() throws Exception {
        int port = freePort();
        Map<String, Object> feed = listener("feed", "weather", "udp", port);
        send(xml("CLOUD"), port);
        awaitEvent("CLOUD");
        assertEquals(1, server.inputs.stats(feed).messages.get());
        assertEquals(List.of("CLOUD"), server.inputs.stats(feed).cached().stream().map(m -> m.event.uid).toList());
    }

    @Test
    void aGroupCanBeJoinedOnOneNetwork() throws Exception {
        int port = freePort();
        String loopback = NetworkInterface.getByInetAddress(InetAddress.getLoopbackAddress()).getName();
        listener("input", "group", "mcast", port, "group", GROUP, "iface", loopback);
        send(xml("NEAR"), port);
        awaitEvent("NEAR");
        Map<String, Object> elsewhere = listener("input", "elsewhere", "mcast", freePort(), "group", GROUP, "iface", "no-such-network");
        assertEquals("no network interface named no-such-network", server.inputs.stats(elsewhere).error());
        try (java.net.MulticastSocket alone = new java.net.MulticastSocket(0)) {
            java.net.InetSocketAddress group = new java.net.InetSocketAddress(InetAddress.getByName(GROUP), alone.getLocalPort());
            UdpServer.joinEvery(alone, group, List.of());
            assertThrows(IOException.class, () -> alone.joinGroup(group, null), "the group was not joined on the system's own choice");
        }
    }

    @Test
    void aPortThatIsTakenIsNamed() throws Exception {
        Broker broker = new Broker(Config::new);
        try (DatagramSocket taken = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            String why = assertThrows(BindException.class, () -> UdpServer.unicast("127.0.0.1", taken.getLocalPort(), broker, Config::new)).getMessage();
            assertTrue(why.contains("(TAK UDP) is already in use"), why);
        } finally {
            broker.shutdown();
        }
        assertThrows(IOException.class, () -> UdpServer.multicast("10.0.0.1", 0, broker, Config::new));
    }

    @Test
    void aPortThatFailsToReceiveTriesAgain() throws Exception {
        Broker broker = new Broker(server::config);
        int port = freePort();
        try (UdpServer udp = UdpServer.unicast("127.0.0.1", port, broker, server::config);
             org.jtak.util.KeptLog log = new org.jtak.util.KeptLog(Datagrams.class)) {
            java.util.Set<String> arrived = java.util.concurrent.ConcurrentHashMap.newKeySet();
            broker.addListener(m -> arrived.add(m.event.uid));
            udp.socket.setSoTimeout(1);
            udp.start();
            await(() -> log.has("tries again"), "the failure was not reported");
            udp.socket.setSoTimeout(0);
            await(() -> {
                try {
                    send(xml("AFTER"), port);
                } catch (IOException e) {
                    return false;
                }
                return arrived.contains("AFTER");
            }, "the port stayed deaf after a failure");
            assertTrue(log.count("tries again") < 100, "the port tried again without a pause");
        } finally {
            broker.shutdown();
        }
    }

    /** Joins a group on a computer whose networks the test makes up. */
    public static final class Networks {
        private Networks() {
        }

        public static void main(String[] args) throws Exception {
            if (args[0].equals("two")) {
                // Bridges stand for real networks, and one socket may join only one group.
                String make = "for n in 1 2; do /usr/bin/ip link add name jtak$n type bridge && /usr/bin/ip addr add 10.9.$n.1/24 dev jtak$n && /usr/bin/ip link set jtak$n up || exit 1; done; echo 1 > /proc/sys/net/ipv4/igmp_max_memberships";
                if (new ProcessBuilder("/bin/sh", "-c", make).inheritIO().start().waitFor() != 0) {
                    System.out.println("no networks");
                    return;
                }
            }
            try (Server server = new Server(Path.of(args[1]), "test"); KeptLog log = new KeptLog(UdpServer.class)) {
                UdpServer joined = UdpServer.multicast(GROUP, 0, server.broker, server::config);
                System.out.println("joined, " + log.count("could not join multicast on") + " refused");
                joined.close();
            } catch (IOException e) {
                System.out.println("refused");
            }
        }
    }

    private static String onNetworks(Path dir, String kind) throws Exception {
        return new ChildJava(dir.resolve("tools")).offline().run(Networks.class, Map.of(), kind, dir.resolve("data").toString());
    }

    @Test
    void aNetworkThatRefusesTheGroupDoesNotStopTheOthers(@TempDir Path dir) throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/ip")), "this system has no ip tool");
        String shown = onNetworks(dir, "two");
        assumeTrue(!shown.contains("no networks"), "this system refuses made-up networks");
        assertTrue(shown.contains("joined, 1 refused"), shown);
    }

    @Test
    void aComputerWithoutANetworkSaysItCannotJoin(@TempDir Path dir) throws Exception {
        String shown = onNetworks(dir, "none");
        assertTrue(shown.contains("refused") && !shown.contains("joined"), shown);
    }
}
