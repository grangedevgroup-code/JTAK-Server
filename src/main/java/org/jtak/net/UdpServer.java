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
import java.util.List;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Receives CoT datagrams in XML or TAK protocol mesh form, on unicast UDP or a multicast group. */
public final class UdpServer implements AutoCloseable {
    private static final int UDP_PACKET_BYTES = 65536;
    private static final Logger LOG = Logger.getLogger(UdpServer.class.getName());

    final DatagramSocket socket;
    private final Broker broker;
    private final Client client;
    private final org.jtak.core.Inputs.Run input;
    private volatile Thread reader;

    private UdpServer(DatagramSocket socket, Broker broker, Supplier<Config> config, String kind,
                      org.jtak.core.Inputs.Run input) {
        this.input = input;
        this.socket = socket;
        this.broker = broker;
        Config c = config.get();
        this.client = new Client(kind, "udp:" + socket.getLocalPort(),
                input != null ? input.anonymousIdentity() : Identity.anonymous(c.anonymousGroup), Client.NOWHERE, 16);
    }

    public static UdpServer unicast(String bind, int port, Broker broker, Supplier<Config> config)
            throws IOException {
        return new UdpServer(bound(new DatagramSocket(null), new InetSocketAddress(bind, port), "TAK UDP"), broker, config, "udp", null);
    }

    private static <S extends DatagramSocket> S bound(S socket, InetSocketAddress at, String what) throws IOException {
        try {
            socket.setReuseAddress(true);
            Ports.bind(socket, at, what);
            return socket;
        } catch (IOException e) {
            socket.close();
            throw e;
        }
    }

    /** Opens a listener for an added input, on a multicast group or on plain UDP when the group is null. */
    public static UdpServer input(String bind, int port, String group, String iface, Broker broker,
                                  Supplier<Config> config, org.jtak.core.Inputs.Run run) throws IOException {
        DatagramSocket s = group == null ? bound(new DatagramSocket(null), new InetSocketAddress(bind, port), "input " + run.name())
                : joined(group, port, iface);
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
        MulticastSocket s = bound(new MulticastSocket(null), new InetSocketAddress(port), "multicast " + group);
        try {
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
        joinEvery(s, group, Collections.list(NetworkInterface.getNetworkInterfaces()));
    }

    // Without any usable network the system chooses one, or says that there is none.
    static void joinEvery(MulticastSocket s, InetSocketAddress group, List<NetworkInterface> networks) throws IOException {
        int joined = 0;
        for (NetworkInterface ni : networks) {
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
        reader = Thread.ofVirtual().name("udp-" + port()).start(this::loop);
    }

    private void loop() {
        Datagrams.serve(socket, UDP_PACKET_BYTES, "UDP port " + port(), this::handle);
    }

    private void handle(DatagramPacket p) {
        CotEvent e = decode(p.getData(), p.getLength());
        if (e != null && input != null && input.feed()) {
            input.ingest(e, p.getLength());
        } else if (e != null) {
            if (input != null) {
                input.counted(p.getLength());
            }
            broker.receive(client, e);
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
        Datagrams.stop(socket, reader);
        client.close();
    }
}
