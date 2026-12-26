package org.jtak.mqtt;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jtak.auth.SignIn;
import org.jtak.util.Closing;
import org.jtak.util.Interruptible;
import org.jtak.util.MemoryBudget;
import org.jtak.util.Outbox;

import static org.jtak.mqtt.Packets.encode;
import static org.jtak.mqtt.Packets.u16;

/** A small MQTT broker with QoS 0 delivery, enough for Meshtastic gateways and similar devices. */
public final class Broker implements AutoCloseable {
    private static final int CONNECT_WAIT_MS = 20_000;

    private static final int OUTBOX_PACKETS = 512;
    private static final Duration ROOM_WAIT = Duration.ofSeconds(5);
    private static final Duration LONGEST_QUIET = Duration.ofSeconds(1);
    static final int MAX_SUBSCRIPTIONS = 256;
    // MQTT lets a client go silent for one and a half keep-alive periods, or 30 minutes when it sets none.
    private static final double KEEP_ALIVE_GRACE = 1.5;
    private static final int NO_KEEP_ALIVE_TIMEOUT_MS = 30 * 60_000;
    private static final Logger LOG = Logger.getLogger(Broker.class.getName());

    /** Signs a client in, or gives null to refuse it. */
    public interface Auth {
        SignIn signIn(String clientId, String user, String pass, String remote);
    }

    public volatile Auth auth;
    public volatile Consumer<Packets.Message> onPublish;
    public volatile int maxPacket = 256 << 10;
    // Caps connections and closes those that stall before they are ready.
    public volatile org.jtak.net.ConnectionGuard guard = org.jtak.net.ConnectionGuard.uncapped();
    private final Set<Session> sessions = ConcurrentHashMap.newKeySet();
    private ServerSocket server;
    private volatile boolean closed;

    static final class Session {
        final Socket socket;
        final String id;
        final String user;
        final SignIn signIn;
        final List<String> subs = new CopyOnWriteArrayList<>();
        final Outbox<Outbox.Sized<byte[]>> out = new Outbox<>(OUTBOX_PACKETS);
        volatile boolean done;
        // Set when a message was dropped, until the client has read another one.
        private volatile boolean isBehind;

        Session(Socket socket, String id, String user, SignIn signIn) {
            this.signIn = signIn;
            this.socket = socket;
            this.id = id;
            this.user = user;
        }

        boolean subscribed(String topic) {
            for (String f : subs) {
                if (Packets.match(f, topic)) {
                    return true;
                }
            }
            return false;
        }

        /** Sends an answer, or lets go of a client that does not read. */
        void send(byte[] p) {
            if (!done && !Interruptible.succeeded(() -> isReading() && out.offer(sized(p), ROOM_WAIT))) {
                close();
            }
        }

        private boolean isReading() throws InterruptedException {
            Interruptible.pauseUntil(ROOM_WAIT, () -> done || !isBehind);
            return !isBehind;
        }

        /** Sends a message, or drops it when the client is too slow. */
        void pass(Outbox.Sized<byte[]> packet) {
            if (!out.offer(packet)) {
                isBehind = true;
                LOG.fine("mqtt client " + id + " is too slow; dropped a message");
            }
        }

        void close() {
            done = true;
            Closing.quietly(socket);
            out.close();
        }

        void writer() {
            try (OutputStream os = socket.getOutputStream()) {
                while (!done) {
                    Outbox.Sized<byte[]> p = out.poll(LONGEST_QUIET);
                    if (p != null) {
                        os.write(p.value);
                        os.flush();
                        isBehind = false;
                    }
                }
            } catch (IOException | InterruptedException e) {
                close();
            }
        }
    }

    /** Listens on a port and returns the port it got. */
    public int listen(String host, int port) throws IOException {
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        org.jtak.net.Ports.bind(ss, org.jtak.net.Ports.address(host, port), 0, "MQTT");
        server = ss;
        Thread.ofPlatform().daemon().name("mqtt-accept").start(() -> guard.accept(ss, "MQTT port " + ss.getLocalPort(),
                Thread.ofPlatform().daemon().name("mqtt-conn"), this::handle));
        return ss.getLocalPort();
    }

    public int clients() {
        return sessions.size();
    }

    /** Sends a message to every subscribed client. */
    public void publish(String topic, byte[] payload) {
        deliver(new Packets.Message(topic, payload, ""), null);
    }

    private static Outbox.Sized<byte[]> sized(byte[] packet) {
        return new Outbox.Sized<>(packet, packet.length);
    }

    private void deliver(Packets.Message m, Session from) {
        Outbox.Sized<byte[]> pkt = sized(Packets.publish(m.topic(), m.payload()));
        for (Session s : sessions) {
            if (s != from && s.subscribed(m.topic())) {
                s.pass(pkt);
            }
        }
    }

    private void handle(Socket c) {
        org.jtak.core.Audit.context("", c.getInetAddress().getHostAddress());
        try (c; MemoryBudget.Holding memory = MemoryBudget.SERVER.holdingOfStranger(() -> Closing.quietly(c));
                InputStream in = new BufferedInputStream(c.getInputStream())) {
            c.setSoTimeout(CONNECT_WAIT_MS);
            Connect connect = connect(c, in, memory);
            if (connect != null) {
                serve(c, in, connect, memory);
            }
        } catch (IOException e) {
            LOG.log(Level.FINEST, "mqtt client dropped", e);
        }
    }

    /** Answers an accepted client until its connection ends. */
    private void serve(Socket c, InputStream in, Connect connect, MemoryBudget.Holding memory) throws IOException {
        String clientId = connect.clientId();
        int keepAlive = connect.keepAliveSeconds();
        Session s = new Session(c, clientId, connect.user(), connect.signIn());
        sessions.add(s);
        try {
            // The account may have changed after the password was checked and before the broker knew the client.
            if (!connect.signIn().isCurrent()) {
                return;
            }
            Thread.ofPlatform().daemon().name("mqtt-out").start(s::writer);
            s.send(encode(Packets.CONNACK, 0, new byte[] {0, 0}));
            LOG.info("mqtt client connected client=" + clientId + " remote=" + org.jtak.util.Hosts.remoteOf(c));
            guard.signedIn(c);
            memory.signedIn();
            c.setSoTimeout(
                    keepAlive == 0
                            ? NO_KEEP_ALIVE_TIMEOUT_MS
                            : (int) (keepAlive * KEEP_ALIVE_GRACE * 1000));
            while (!s.done && !closed) {
                if (!answer(s, Packets.read(in, maxPacket, memory))) {
                    return;
                }
            }
        } finally {
            sessions.remove(s);
            s.close();
        }
    }

    /** What an accepted client asked for when it connected. */
    private record Connect(String clientId, String user, int keepAliveSeconds, SignIn signIn) {
    }

    /** Reads the first packet, and gives null for a client that is refused. */
    private Connect connect(Socket c, InputStream in, MemoryBudget.Room memory) throws IOException {
        Packets.Packet p = Packets.read(in, maxPacket, memory);
        if (p.kind() != Packets.CONNECT) {
            return null;
        }
        Packets.Reader rd = new Packets.Reader(p.body());
        String proto = rd.string();
        int level = rd.u8();
        int flags = rd.u8();
        int keepAlive = rd.u16();
        String clientId = rd.string();
        if ((flags & 0x04) != 0) {
            rd.string();
            rd.bytes();
        }
        String user = (flags & 0x80) != 0 ? rd.string() : "";
        String pass = (flags & 0x40) != 0 ? new String(rd.bytes(), java.nio.charset.StandardCharsets.UTF_8) : "";
        if (!proto.equals("MQTT") && !proto.equals("MQIsdp")) {
            return null;
        }
        OutputStream raw = c.getOutputStream();
        if (level != 3 && level != 4) {
            raw.write(encode(Packets.CONNACK, 0, new byte[] {0, 1}));
            return null;
        }
        Auth a = auth;
        SignIn who = a == null ? SignIn.NOBODY : a.signIn(clientId, user, pass, org.jtak.util.Hosts.remoteOf(c));
        if (who == null) {
            raw.write(encode(Packets.CONNACK, 0, new byte[] {0, 5}));
            LOG.warning("mqtt client refused client=" + clientId + " user=" + user + " remote=" + org.jtak.util.Hosts.remoteOf(c));
            return null;
        }
        return new Connect(clientId, user, keepAlive, who);
    }

    /** Handles one packet, and gives false when the connection should end. */
    private boolean answer(Session s, Packets.Packet p) throws IOException {
        switch (p.kind()) {
            case Packets.PUBLISH -> {
                return publish(s, p);
            }
            case Packets.SUBSCRIBE -> {
                return subscribe(s, p);
            }
            case Packets.PUBREL -> s.send(encode(Packets.PUBCOMP, 0, u16(new Packets.Reader(p.body()).u16())));
            case Packets.UNSUBSCRIBE -> unsubscribe(s, p);
            case Packets.PINGREQ -> s.send(encode(Packets.PINGRESP, 0));
            case Packets.PUBACK, Packets.PUBREC, Packets.PUBCOMP -> {
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    private boolean publish(Session s, Packets.Packet p) throws IOException {
        int qos = p.flags() >> 1 & 3;
        Packets.Reader r = new Packets.Reader(p.body());
        String topic = r.string();
        int id = qos > 0 ? r.u16() : 0;
        if (qos > 2 || !Packets.validTopic(topic)) {
            return false;
        }
        byte[] payload = r.rest();
        if (qos == 1) {
            s.send(encode(Packets.PUBACK, 0, u16(id)));
        } else if (qos == 2) {
            s.send(encode(Packets.PUBREC, 0, u16(id)));
        }
        Packets.Message m = new Packets.Message(topic, payload, s.id);
        deliver(m, s);
        Consumer<Packets.Message> cb = onPublish;
        if (cb != null) {
            cb.accept(m);
        }
        return true;
    }

    private static boolean subscribe(Session s, Packets.Packet p) throws IOException {
        Packets.Reader r = new Packets.Reader(p.body());
        int id = r.u16();
        java.io.ByteArrayOutputStream codes = new java.io.ByteArrayOutputStream();
        while (r.more()) {
            String f = r.string();
            r.u8();
            boolean isNew = !s.subs.contains(f);
            if (!Packets.validFilter(f) || isNew && s.subs.size() >= MAX_SUBSCRIPTIONS) {
                codes.write(0x80);
                continue;
            }
            if (isNew) {
                s.subs.add(f);
            }
            codes.write(0);
        }
        if (codes.size() == 0) {
            return false;
        }
        s.send(encode(Packets.SUBACK, 0, u16(id), codes.toByteArray()));
        return true;
    }

    private static void unsubscribe(Session s, Packets.Packet p) throws IOException {
        Packets.Reader r = new Packets.Reader(p.body());
        int id = r.u16();
        while (r.more()) {
            s.subs.remove(r.string());
        }
        s.send(encode(Packets.UNSUBACK, 0, u16(id)));
    }

    /** Drops every client signed in with this user name. */
    public void disconnect(String user) {
        for (Session s : sessions) {
            if (s.user.equalsIgnoreCase(user)) {
                s.close();
            }
        }
    }

    /** Drops the clients of a user who signed in before the last change to the account. */
    public void dropOutdated(String user) {
        sessions.stream().filter(s -> s.signIn.isOutdated(user)).forEach(Session::close);
    }

    @Override
    public void close() {
        closed = true;
        ServerSocket listener = server;
        if (listener != null) {
            Closing.quietly(() -> guard.stop(listener));
        }
        for (Session s : sessions) {
            s.close();
        }
    }
}
