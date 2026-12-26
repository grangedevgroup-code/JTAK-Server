package org.jtak.core;

import org.jtak.Server;
import org.jtak.auth.Identity;
import org.jtak.net.ConnectionThreads;
import org.jtak.store.Collection;
import org.jtak.util.Closing;
import org.jtak.util.Failures;
import org.jtak.util.Interruptible;
import org.jtak.util.Json;

import java.time.Duration;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Outgoing streaming subscriptions that send routed CoT to a TCP, TLS or UDP endpoint. */
public final class Subscriptions {
    private static final int MAX_UDP_PAYLOAD_BYTES = 65_000;

    private static final int MAX_UID_CHARS = 200;
    private static final int MAX_HOST_CHARS = 253;
    // Reconnects wait from 5 seconds, doubling up to 5 minutes.
    private static final int MIN_BACKOFF_SECONDS = 5;
    private static final int MAX_BACKOFF_SECONDS = 300;
    private static final int TLS_HANDSHAKE_TIMEOUT_MS = 15_000;
    private static final int COPY_BUFFER_BYTES = 8192;
    private static final Logger LOG = Logger.getLogger(Subscriptions.class.getName());
    public static final List<String> PROTOCOLS = List.of("tcp", "stcp", "tls", "ssl", "udp");

    private final Server server;
    private final Collection store;
    private final Map<String, Link> links = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    /** One running subscription and its connection state. */
    public static final class Link extends org.jtak.net.Stoppable {
        final Map<String, Object> cfg;
        volatile Client client;
        public volatile String state = "CONNECTING";
        public volatile String error = "";

        Link(Map<String, Object> cfg) {
            this.cfg = cfg;
        }
    }

    public Subscriptions(Server server) throws IOException {
        this.server = server;
        this.store = server.store("subscriptions-out.jsonl");
    }

    /** Starts every saved subscription. */
    public void start() {
        for (Map<String, Object> m : store.values()) {
            launch(m);
        }
    }

    /** Validates and saves a subscription, then starts it, returning an error text or null. */
    public String add(String uid, String protocol, String host, int port, List<String> groups) {
        String p = protocol.toLowerCase(Locale.ROOT).strip();
        if (uid.isBlank() || uid.length() > MAX_UID_CHARS) {
            return "a subscription needs a uid up to 200 characters";
        }
        if (!PROTOCOLS.contains(p)) {
            return "protocol must be tcp, stcp, tls or udp";
        }
        if (host.isBlank() || host.length() > MAX_HOST_CHARS || port < 1 || port > org.jtak.net.Ports.MAX_PORT) {
            return "a subscription needs a host and a port from 1 to 65535";
        }
        if (store.has(uid) || server.broker.byUid(uid) != null) {
            return "a subscription or client with that uid already exists";
        }
        Map<String, Object> m = Json.map("uid", uid, "protocol", p, "host", host.strip(), "port", port,
                "groups", new ArrayList<>(groups), "created", java.time.Instant.now().toString());
        store.put(uid, m);
        launch(m);
        LOG.info("outgoing subscription " + uid + " to " + p + "://" + host + ":" + port);
        return null;
    }

    /** Stops and forgets a subscription, returning false when there is none with that uid. */
    public boolean remove(String uid) {
        Link l = links.remove(uid);
        if (l != null) {
            l.stop();
        }
        return store.delete(uid);
    }

    public boolean has(String uid) {
        return store.has(uid);
    }

    /** Lists subscriptions with their state. */
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> m : store.values()) {
            Link l = links.get(Json.str(m, "uid", ""));
            m.put("state", l == null ? "STOPPED" : l.state);
            m.put("error", l == null ? "" : l.error);
            Client c = l == null ? null : l.client;
            m.put("sent", c == null ? 0 : c.sent.get());
            out.add(m);
        }
        return out;
    }

    public void close() {
        closed.set(true);
        links.values().forEach(Link::stop);
        links.clear();
    }

    private void launch(Map<String, Object> m) {
        Link l = new Link(m);
        Link old = links.put(Json.str(m, "uid", ""), l);
        if (old != null) {
            old.stop();
        }
        if (closed.get()) {
            l.stop();
        }
        Thread.ofVirtual().name("subscription-" + Json.str(m, "uid", "")).start(Interruptible.loop(() -> run(l)));
    }

    private Identity identity(Map<String, Object> m) {
        LinkedHashSet<String> g = new LinkedHashSet<>(Json.strings(m, "groups"));
        if (g.isEmpty()) {
            g.addAll(server.config().defaultGroups);
        }
        return new Identity("subscription:" + Json.str(m, "uid", ""), false, g, g, "subscription");
    }

    private void run(Link l) throws InterruptedException {
        long backoff = 0;
        String uid = Json.str(l.cfg, "uid", "");
        while (!l.isStopped()) {
            String proto = Json.str(l.cfg, "protocol", "tcp");
            String host = Json.str(l.cfg, "host", "");
            int port = (int) Json.num(l.cfg, "port", 0);
            CountDownLatch over = new CountDownLatch(1);
            try {
                if (!List.of("tls", "ssl").contains(proto)) {
                    server.config().checkPlain("the subscription to " + proto + "://" + host + ":" + port);
                }
                Socket stream = proto.equals("udp") ? null : connect(l, proto, host, port);
                Client.Sink sink = stream == null ? udpSink(l, host, port) : streamSink(stream);
                Client c = new Client("subscription", proto + "://" + host + ":" + port, identity(l.cfg), sink,
                        server.config().queueLength);
                c.uid = uid;
                c.callsign = uid;
                c.onClose(over::countDown);
                l.client = c;
                l.use(c::close);
                if (!server.broker.register(c)) {
                    throw new IOException("the connection ended at once, or the server is at its client limit");
                }
                l.state = "CONNECTED";
                l.error = "";
                backoff = 0;
                if (stream != null) {
                    ConnectionThreads.named("subscription-reader-" + uid).start(() -> {
                        drain(stream);
                        c.close();
                    });
                }
                over.await();
                if (!l.isStopped()) {
                    l.state = "RETRY_SCHEDULED";
                    l.error = "the connection closed";
                }
            } catch (IOException | RuntimeException e) {
                l.state = "RETRY_SCHEDULED";
                l.error = Failures.reason(e);
                LOG.log(Level.FINE, "subscription " + uid + " failed", e);
            } finally {
                l.closeSocket();
            }
            backoff = Math.min(Math.max(MIN_BACKOFF_SECONDS, backoff * 2), MAX_BACKOFF_SECONDS);
            Interruptible.pauseUntil(Duration.ofSeconds(backoff), l::isStopped);
        }
        l.state = "STOPPED";
    }

    private Socket connect(Link l, String proto, String host, int port) throws IOException {
        Socket s;
        if (proto.equals("tls") || proto.equals("ssl")) {
            SSLSocket ss = (SSLSocket) server.sslContext().getSocketFactory().createSocket();
            l.use(ss);
            ss.connect(new InetSocketAddress(host, port), org.jtak.net.Ports.CONNECT_TIMEOUT_MS);
            ss.setEnabledProtocols(org.jtak.net.Tls.PROTOCOLS);
            ss.setSoTimeout(TLS_HANDSHAKE_TIMEOUT_MS);
            ss.startHandshake();
            ss.setSoTimeout(0);
            s = ss;
        } else {
            s = new Socket();
            l.use(s);
            s.connect(new InetSocketAddress(host, port), org.jtak.net.Ports.CONNECT_TIMEOUT_MS);
        }
        s.setTcpNoDelay(true);
        return s;
    }

    private static Client.Sink streamSink(Socket s) throws IOException {
        OutputStream out = s.getOutputStream();
        return new Client.Sink() {
            @Override
            public void write(byte[] data, boolean protobuf) throws IOException {
                out.write(data);
            }

            @Override
            public void flush() throws IOException {
                out.flush();
            }

            @Override
            public void close() {
                Closing.quietly(s);
            }
        };
    }

    private Client.Sink udpSink(Link l, String host, int port) throws IOException {
        DatagramSocket ds = new DatagramSocket();
        l.use(ds);
        InetSocketAddress to = new InetSocketAddress(host, port);
        if (to.isUnresolved()) {
            ds.close();
            throw new IOException("cannot resolve " + host);
        }
        return new Client.Sink() {
            @Override
            public void write(byte[] data, boolean protobuf) throws IOException {
                if (data.length > MAX_UDP_PAYLOAD_BYTES) {
                    l.error = "an event was too large to send over UDP and was left out";
                    return;
                }
                ds.send(new DatagramPacket(data, data.length, to));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
                ds.close();
            }
        };
    }

    /** Reads and discards what the far end sends so the connection notices when it closes. */
    private static void drain(Socket s) {
        byte[] buf = new byte[COPY_BUFFER_BYTES];
        try {
            var in = s.getInputStream();
            while (in.read(buf) >= 0) {
                continue;
            }
        } catch (IOException e) {
            LOG.log(Level.FINEST, "subscription read ended", e);
        }
        Closing.quietly(s);
    }
}
