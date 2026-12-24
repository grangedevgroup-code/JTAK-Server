package org.jtak.net;

import org.jtak.Config;
import org.jtak.auth.Identity;
import org.jtak.core.Broker;
import org.jtak.core.Client;
import org.jtak.cot.CotEvent;
import org.jtak.proto.TakProto;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.util.Arrays;
import java.util.Collections;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Receives CoT datagrams in XML or TAK protocol mesh form, on unicast UDP or a multicast group. */
public final class UdpServer implements AutoCloseable {
    private static final int UDP_PACKET_BYTES = 65536;
    private static final Logger LOG = Logger.getLogger(UdpServer.class.getName());

    private final DatagramSocket socket;
    private final Broker broker;
    private final Client client;
    private final org.jtak.core.Inputs.Run input;
    private volatile boolean running = true;

    private UdpServer(DatagramSocket socket, Broker broker, Supplier<Config> config, String kind,
                      org.jtak.core.Inputs.Run input) {
        this.input = input;
        this.socket = socket;
        this.broker = broker;
        Config c = config.get();
        Client.Sink none = new Client.Sink() {
            @Override
            public void write(byte[] data, boolean protobuf) {
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        this.client = new Client(kind, "udp:" + socket.getLocalPort(),
                input != null ? input.anonymousIdentity() : Identity.anonymous(c.anonymousGroup), none, 16);
    }

    public static UdpServer unicast(String bind, int port, Broker broker, Supplier<Config> config)
            throws IOException {
        DatagramSocket s = new DatagramSocket(null);
        s.setReuseAddress(true);
        Ports.bind(s, new InetSocketAddress(bind, port), "TAK UDP");
        return new UdpServer(s, broker, config, "udp", null);
    }

    /** Opens a UDP or multicast listener for an added input. */
    public static UdpServer input(String bind, int port, String group, String iface, Broker broker,
                                  Supplier<Config> config, org.jtak.core.Inputs.Run run) throws IOException {
        if (group == null || group.isEmpty()) {
            DatagramSocket s = new DatagramSocket(null);
            s.setReuseAddress(true);
            Ports.bind(s, new InetSocketAddress(bind, port), "input " + run.name());
            return new UdpServer(s, broker, config, run.feed() ? "feed" : "input", run);
        }
        MulticastSocket s = joined(group, port, iface);
        return new UdpServer(s, broker, config, run.feed() ? "feed" : "input", run);
    }

    public static UdpServer multicast(String group, int port, Broker broker, Supplier<Config> config)
            throws IOException {
        return new UdpServer(joined(group, port, null), broker, config, "multicast", null);
    }

    private static MulticastSocket joined(String group, int port, String iface) throws IOException {
        InetAddress g = InetAddress.getByName(group);
        if (!g.isMulticastAddress()) {
            throw new IOException(group + " is not a multicast address");
        }
        MulticastSocket s = new MulticastSocket(null);
        try {
            s.setReuseAddress(true);
            Ports.bind(s, new InetSocketAddress(port), "multicast " + group);
            join(s, new InetSocketAddress(g, port), iface);
            return s;
        } catch (IOException e) {
            s.close();
            throw e;
        }
    }

    // Joins the group on the named network interface, or on every usable one when no name is given.
    private static void join(MulticastSocket s, InetSocketAddress group, String iface) throws IOException {
        if (iface != null && !iface.isEmpty()) {
            NetworkInterface ni = NetworkInterface.getByName(iface);
            if (ni == null) {
                throw new IOException("no network interface named " + iface);
            }
            s.joinGroup(group, ni);
            return;
        }
        int joined = 0;
        for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            try {
                if (ni.isUp() && ni.supportsMulticast() && !ni.isLoopback()) {
                    s.joinGroup(group, ni);
                    joined++;
                }
            } catch (IOException e) {
                LOG.log(Level.FINE, "could not join multicast on " + ni.getName(), e);
            }
        }
        if (joined == 0) {
            s.joinGroup(group, null);
        }
    }

    public int port() {
        return socket.getLocalPort();
    }

    public void start() {
        Thread.ofVirtual().name("udp-" + port()).start(this::loop);
    }

    private void loop() {
        byte[] buf = new byte[UDP_PACKET_BYTES];
        DatagramPacket p = new DatagramPacket(buf, buf.length);
        while (running) {
            try {
                p.setLength(buf.length);
                socket.receive(p);
                CotEvent e = decode(buf, p.getLength());
                if (e != null && input != null && input.feed()) {
                    input.ingest(e, p.getLength());
                } else if (e != null) {
                    if (input != null) {
                        input.counted(p.getLength());
                    }
                    broker.receive(client, e);
                }
            } catch (IOException e) {
                if (running) {
                    LOG.log(Level.WARNING, "UDP receive failed", e);
                }
            } catch (RuntimeException e) {
                LOG.fine("dropped malformed datagram: " + e.getMessage());
            }
        }
    }

    static CotEvent decode(byte[] buf, int len) {
        byte[] mesh = TakProto.meshPayload(buf, len);
        if (mesh != null) {
            return TakProto.decode(mesh).event();
        }
        return CotEvent.parse(Arrays.copyOf(buf, len));
    }

    @Override
    public void close() {
        running = false;
        socket.close();
    }
}
