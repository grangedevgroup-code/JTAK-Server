package org.jtak.net;

import org.jtak.Config;
import org.jtak.auth.Directory;
import org.jtak.auth.Identity;
import org.jtak.core.Broker;
import org.jtak.core.Client;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.cot.StreamReader;
import org.jtak.pki.CertAuthority;
import org.jtak.proto.TakProto;
import org.jtak.util.Closing;
import org.jtak.util.MemoryBudget;
import org.jtak.util.Xml;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.security.cert.X509Certificate;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/** Accepts streaming CoT clients over plain TCP or mutual TLS. */
public final class StreamServer implements AutoCloseable {
    private static final int TLS_HANDSHAKE_TIMEOUT_MS = 30_000;

    private static final Logger LOG = Logger.getLogger(StreamServer.class.getName());

    private final String kind;
    private final ServerSocket server;
    private final Broker broker;
    private final Directory directory;
    private final Supplier<Config> config;
    private final String version;
    private final org.jtak.core.Inputs.Run input;
    private final ConnectionGuard guard;
    private volatile boolean running = true;

    private StreamServer(String kind, ServerSocket server, Broker broker, Directory directory,
                         Supplier<Config> config, String version, org.jtak.core.Inputs.Run input, ConnectionGuard guard) {
        this.input = input;
        this.guard = guard;
        this.kind = kind;
        this.server = server;
        this.broker = broker;
        this.directory = directory;
        this.config = config;
        this.version = version;
    }

    public static StreamServer tcp(String bind, int port, Broker broker, Directory dir, Supplier<Config> config,
                                   String version, ConnectionGuard guard) throws IOException {
        ServerSocket s = new ServerSocket();
        s.setReuseAddress(true);
        Ports.bind(s, new InetSocketAddress(bind, port), Ports.BACKLOG, "TAK TCP");
        return new StreamServer("tcp", s, broker, dir, config, version, null, guard);
    }

    public static StreamServer tls(String bind, int port, SSLContext ctx, Broker broker, Directory dir,
                                   Supplier<Config> config, String version, ConnectionGuard guard) throws IOException {
        SSLServerSocket s = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket();
        s.setReuseAddress(true);
        s.setNeedClientAuth(true);
        s.setEnabledProtocols(Tls.PROTOCOLS);
        Ports.bind(s, new InetSocketAddress(bind, port), Ports.BACKLOG, "TAK TLS");
        return new StreamServer("tls", s, broker, dir, config, version, null, guard);
    }

    /** Opens a listener for an added input, using TLS when a context is given. */
    public static StreamServer input(String bind, int port, SSLContext ctx, Broker broker, Directory dir,
                                     Supplier<Config> config, String version, org.jtak.core.Inputs.Run run,
                                     ConnectionGuard guard) throws IOException {
        ServerSocket s;
        if (ctx != null) {
            SSLServerSocket ss = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket();
            ss.setNeedClientAuth(true);
            ss.setEnabledProtocols(Tls.PROTOCOLS);
            s = ss;
        } else {
            s = new ServerSocket();
        }
        s.setReuseAddress(true);
        Ports.bind(s, new InetSocketAddress(bind, port), Ports.BACKLOG, "input " + run.name());
        return new StreamServer(run.feed() ? "feed" : "input", s, broker, dir, config, version, run, guard);
    }

    public int port() {
        return server.getLocalPort();
    }

    public void start() {
        Thread.ofVirtual().name(kind + "-accept-" + port()).start(this::acceptLoop);
    }

    private void acceptLoop() {
        guard.accept(server, kind + " port " + server.getLocalPort(), ConnectionThreads.named(kind + "-conn"), this::serve);
    }

    private void serve(Socket s) {
        String remote = org.jtak.util.Hosts.remoteOf(s);
        Client client = null;
        try {
            s.setTcpNoDelay(true);
            s.setKeepAlive(true);
            Identity id;
            X509Certificate peer = null;
            BooleanSupplier isStillAllowed = () -> true;
            if (s instanceof SSLSocket ssl) {
                ssl.setSoTimeout(TLS_HANDSHAKE_TIMEOUT_MS);
                ssl.startHandshake();
                ssl.setSoTimeout(0);
                X509Certificate shown = (X509Certificate) ssl.getSession().getPeerCertificates()[0];
                BooleanSupplier unchanged = directory.unchanged(CertAuthority.commonName(shown));
                isStillAllowed = () -> unchanged.getAsBoolean() && !directory.isShutOut(shown);
                peer = shown;
                id = directory.identityFor(peer);
                if (id == null) {
                    LOG.info("refused TLS client without a valid certificate from " + remote);
                    org.jtak.core.Audit.context("", s.getInetAddress().getHostAddress());
                    directory.audit("stream.refused", org.jtak.util.Json.map("serial", serialOf(peer), "port", s.getLocalPort()));
                    org.jtak.core.Audit.clearContext();
                    s.close();
                    return;
                }
                guard.signedIn(s);
            } else if (input != null) {
                id = input.anonymousIdentity();
            } else {
                Config c = config.get();
                if (!c.allowAnonymous) {
                    s.close();
                    return;
                }
                id = Identity.anonymous(c.anonymousGroup);
            }
            guard.ready(s);
            OutputStream out = new BufferedOutputStream(s.getOutputStream(), 16 * 1024);
            Client.Sink sink = new Client.Sink() {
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
            Config cfg = config.get();
            client = new Client(kind, remote, id, sink, cfg.queueLength);
            client.certSerial = serialOf(peer);
            if (input != null && input.feed()) {
                input.stats.clients.incrementAndGet();
                client.start();
                try {
                    readLoop(s, client, peer, cfg.maxMessageBytes);
                } finally {
                    input.stats.clients.decrementAndGet();
                }
                return;
            }
            if (!broker.register(client)) {
                return;
            }
            // The account may have changed after its groups were read and before the broker knew the connection.
            if (!isStillAllowed.getAsBoolean()) {
                return;
            }
            if (input != null) {
                input.stats.clients.incrementAndGet();
                client.onClose(input.stats.clients::decrementAndGet);
            }
            if (cfg.protobuf) {
                client.send(Message.server(announcement(version)));
            }
            readLoop(s, client, peer, cfg.maxMessageBytes);
        } catch (SocketException e) {
            LOG.log(Level.FINE, "connection ended: " + describe(client, remote), e);
        } catch (IOException e) {
            LOG.log(Level.FINE, "connection failed: " + describe(client, remote), e);
        } finally {
            if (client != null) {
                client.close();
            } else {
                Closing.quietly(s);
            }
        }
    }

    private static String serialOf(X509Certificate cert) {
        return cert == null ? "" : cert.getSerialNumber().toString(16);
    }

    // Describes the connection by its client once one exists, otherwise by its address.
    private static String describe(Client client, String remote) {
        if (client == null) {
            return "remote=" + remote;
        }
        return client.describe();
    }

    private void readLoop(Socket s, Client client, X509Certificate cert, int max) throws IOException {
        Runnable cutOff = () -> cutOff(s, client);
        try (MemoryBudget.Holding memory = cert == null ? MemoryBudget.SERVER.holdingOfStranger(cutOff) : MemoryBudget.SERVER.holding(cutOff)) {
            readEvents(s, new StreamReader(s.getInputStream(), max, memory), client, cert);
        } catch (MemoryBudget.ShortException e) {
            LOG.warning("closing a connection because " + e.getMessage() + ": " + client.describe());
        }
    }

    private static void cutOff(Socket s, Client client) {
        LOG.warning("closing a connection because it needs too long for a large event while memory is short: " + client.describe());
        Closing.quietly(s);
    }

    private void readEvents(Socket s, StreamReader reader, Client client, X509Certificate cert) throws IOException {
        while (!client.isClosed()) {
            StreamReader.Frame f = reader.next();
            if (f == null) {
                broker.heardFrom(client);
                return;
            }
            guard.heardFrom(s);
            CotEvent e;
            try {
                if (f.protobuf()) {
                    TakProto.Message m = TakProto.decode(f.data());
                    e = m.event();
                    if (e == null) {
                        continue;
                    }
                } else {
                    e = CotEvent.parse(f.data());
                }
            } catch (RuntimeException ex) {
                LOG.fine("dropped malformed message from " + client.remote + ": " + ex.getMessage());
                continue;
            }
            if (e.type.equals("t-x-takp-q") && !reader.isProtobuf()) {
                Xml tc = e.detail.child("TakControl");
                Xml req = tc == null ? null : tc.child("TakRequest");
                boolean ok = config.get().protobuf && req != null && req.attr("version").equals("1");
                client.send(Message.server(response(e.uid, ok)));
                if (ok) {
                    client.switchToProtobuf();
                    reader.useProtobuf();
                }
                continue;
            }
            if (input != null && input.feed()) {
                // The broker does not know feed connections, so nothing else ends one when its sender is shut out.
                if (cert != null && directory.isShutOut(cert)) {
                    LOG.info("closing a data feed connection because its certificate was revoked or its account disabled: " + client.describe());
                    return;
                }
                input.ingest(e, f.data().length);
                continue;
            }
            if (input != null) {
                input.counted(f.data().length);
            }
            broker.receive(client, e);
        }
    }

    static CotEvent announcement(String version) {
        CotEvent e = CotEvent.create(CotEvent.newUid(), "t-x-takp-v", 60);
        e.how = "m-g";
        e.hae = 0;
        e.ce = 999999;
        e.le = 999999;
        Xml tc = e.detail.add("TakControl");
        tc.add("TakProtocolSupport").attr("version", "1");
        tc.add("TakServerVersionInfo").attr("serverVersion", "JTAK Server " + version).attr("apiVersion", "3");
        return e;
    }

    static CotEvent response(String uid, boolean ok) {
        CotEvent e = CotEvent.create(uid, "t-x-takp-r", 60);
        e.how = "m-g";
        e.hae = 0;
        e.ce = 999999;
        e.le = 999999;
        e.detail.add("TakControl").add("TakResponse").attr("status", Boolean.toString(ok));
        return e;
    }

    @Override
    public void close() throws IOException {
        running = false;
        guard.stop(server);
    }
}
