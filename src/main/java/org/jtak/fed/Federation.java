package org.jtak.fed;

import org.jtak.Server;
import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.jtak.store.Collection;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.security.GeneralSecurityException;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Server-to-server federation v1: the TLS listener, outgoing links and one session per connected federate. */
public final class Federation implements AutoCloseable {
    private static final int MAX_SEEN_EVENTS = 20_000;
    private static final int READ_TIMEOUT_MS = 20_000;

    private static final Logger LOG = Logger.getLogger(Federation.class.getName());
    /** Event type of the internal message that announces a local contact to federates. */
    static final String CONTACT = "t-x-jtak-fed-contact";
    private static final int MAX_FRAME_BYTES = 8 << 20;

    final Server server;
    public final FedConfig config;
    private final Collection seen;
    private final Map<Client, Session> sessions = new ConcurrentHashMap<>();
    private final Map<String, Link> links = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile ServerSocket listener;
    private volatile int listenerPort = -1;
    private final FedV2 v2;
    private final FedTokens tokens;
    final Rol rol;
    private final FedHub hub;
    private static final long ECHO_MS = 10 * 60_000L;
    private final Map<String, Long> sent =
            java.util.Collections.synchronizedMap(
                    new java.util.LinkedHashMap<>(1024, 0.75f, false) {
                        @Override
                        protected boolean removeEldestEntry(Map.Entry<String, Long> e) {
                            return size() > MAX_SEEN_EVENTS;
                        }
                    });

    public Federation(Server server) throws IOException {
        this.server = server;
        this.config = new FedConfig(server.dataDir.resolve("federation.json"), FedConfig.DEFAULT_V2_PORT);
        this.seen = server.store("federates-seen.jsonl");
        this.tokens = new FedTokens(server.dataDir.resolve("federation-token.key"));
        this.rol = new Rol(this);
        this.v2 = new FedV2(this, server, tokens);
        this.hub = new FedHub(this);
        server.broker.onIdentified(this::announce);
    }

    /** The group, hop and alert rules that apply to one federate connection. */
    record Policy(String id, String name, String caFingerprint, List<String> in, List<String> out,
            Map<String, List<String>> groupMap, boolean auto, boolean fallback, int maxHops,
            Map<String, Integer> hopLimits, boolean noAlerts, boolean noArchive, boolean disabled) {
        String key() {
            return id.isEmpty() ? "link:" + name : id;
        }
    }

    /** One live federate connection. */
    static final class Session {
        final Client client;
        final String direction;
        final String version;
        final Instant since = Instant.now();
        final Set<String> remoteGroups = ConcurrentHashMap.newKeySet();
        final Out out;
        volatile Policy policy;
        volatile String node = "";
        volatile String tokenGroup = "";
        volatile String tokenId = "";

        Session(Client client, String direction, String version, Policy policy, Out out) {
            this.client = client;
            this.direction = direction;
            this.version = version;
            this.policy = policy;
            this.out = out;
        }
    }

    /** Where a session's outgoing federated events go, as encoded FederatedEvent messages. */
    interface Out {
        void event(byte[] encoded) throws IOException;

        void flush() throws IOException;

        void close();

        /** Sends one encoded ROL message, which only federation v2 carries. */
        default void rol(byte[] encoded) throws IOException {
            LOG.finest("ROL needs federation v2");
        }
    }

    /** An outgoing connection kept open while it is enabled. */
    static final class Link {
        final String name;
        volatile Map<String, Object> cfg;
        volatile String state = "CONNECTING";
        volatile String error = "";
        volatile Session session;
        volatile Socket socket;
        final AtomicBoolean stop = new AtomicBoolean();

        Link(String name, Map<String, Object> cfg) {
            this.name = name;
            this.cfg = cfg;
        }
    }

    // Settings and lifecycle.

    /** Brings the listener, outgoing links and live sessions in line with the saved settings. */
    public synchronized void apply() {
        if (closed.get()) {
            return;
        }
        Map<String, Object> c = config.snapshot();
        boolean on = Json.bool(c, "enabled", false);
        int port = on ? (int) Json.num(c, "v1Port", FedConfig.DEFAULT_V1_PORT) : -1;
        if (port != listenerPort) {
            closeListener();
            if (port > 0) {
                openListener(port);
            }
        }
        Map<String, Object> tok = Json.obj(c, "tokenAuth");
        v2.apply(
                on,
                (int) Json.num(c, "v2Port", FedConfig.DEFAULT_V2_PORT),
                Json.bool(tok, "enabled", false),
                (int) Json.num(tok, "port", FedConfig.DEFAULT_TOKEN_PORT));
        openFirewall();
        Set<String> wanted = new LinkedHashSet<>();
        for (Map<String, Object> o : Json.objects(c, "outgoing")) {
            String name = Json.str(o, "name", "");
            if (on && Json.bool(o, "enabled", true) && !name.isEmpty()) {
                wanted.add(name);
                Link l = links.get(name);
                if (l == null || !same(l.cfg, o)) {
                    if (l != null) {
                        stopLink(l);
                    }
                    Link nl = new Link(name, o);
                    links.put(name, nl);
                    Thread.ofVirtual().name("federation-link-" + name).start(() -> runLink(nl));
                }
            }
        }
        for (Link l : new ArrayList<>(links.values())) {
            if (!wanted.contains(l.name)) {
                stopLink(l);
                links.remove(l.name, l);
            }
        }
        for (Session s : sessions.values()) {
            Policy old = s.policy;
            Policy p = policy(c, old.id(), old.name(), old.caFingerprint(), linkGroups(s));
            s.policy = p;
            s.client.identity(identity(p));
            if (p.disabled() || !on) {
                s.client.close();
            }
        }
    }

    private List<Integer> firewallPorts = null;

    /** Asks the control service to open newly enabled federation ports, which it can do with administrator rights. */
    private void openFirewall() {
        List<Integer> now = org.jtak.install.Installer.federationPorts(server.dataDir);
        if (firewallPorts == null) {
            firewallPorts = now;
            return;
        }
        if (now.equals(firewallPorts)) {
            return;
        }
        firewallPorts = now;
        if (now.isEmpty() || server.agentFiles.agentStatus() == null) {
            return;
        }
        try {
            server.agentFiles.request("firewall", Map.of(), "federation");
        } catch (IOException e) {
            LOG.log(Level.WARNING, "could not ask the control service to open the federation ports", e);
        }
    }

    private static boolean same(Map<String, Object> a, Map<String, Object> b) {
        return Json.write(a).equals(Json.write(b));
    }

    private List<String> linkGroups(Session s) {
        for (Link l : links.values()) {
            if (l.session == s) {
                return Json.strings(l.cfg, "groups");
            }
        }
        return List.of();
    }

    public int port() {
        ServerSocket l = listener;
        return l == null ? -1 : l.getLocalPort();
    }

    /** The port federation v2 listens on, or -1 when it is off. */
    public int v2Port() {
        return v2.port();
    }

    /** The federation token port, or -1 when it is off. */
    public int tokenPort() {
        return v2.tokenPort();
    }

    public FedTokens tokens() {
        return tokens;
    }

    @Override
    public synchronized void close() {
        closed.set(true);
        closeListener();
        v2.close();
        for (Link l : links.values()) {
            stopLink(l);
        }
        links.clear();
        for (Session s : sessions.values()) {
            s.client.close();
        }
        try {
            seen.close();
        } catch (IOException e) {
            LOG.log(Level.FINE, "closing the federate list failed", e);
        }
    }

    private void closeListener() {
        ServerSocket l = listener;
        listener = null;
        listenerPort = -1;
        if (l != null) {
            try {
                l.close();
            } catch (IOException e) {
                LOG.log(Level.FINE, "closing the federation listener failed", e);
            }
        }
    }

    private void stopLink(Link l) {
        l.stop.set(true);
        Socket s = l.socket;
        if (s != null) {
            try {
                s.close();
            } catch (IOException e) {
                LOG.log(Level.FINE, "closing link " + l.name + " failed", e);
            }
        }
        Session ses = l.session;
        if (ses != null) {
            ses.client.close();
        }
    }

    /** The certificates federates may be signed by, besides this server's own CA. */
    public List<X509Certificate> trustedCas() {
        List<X509Certificate> out = new ArrayList<>();
        for (String pem : Json.strings(config.snapshot(), "trustedCAs")) {
            try {
                out.addAll(Pem.readCertificates(pem));
            } catch (RuntimeException | GeneralSecurityException e) {
                LOG.fine("skipped an unreadable federation CA: " + e.getMessage());
            }
        }
        return out;
    }

    /** A client context that trusts the federation CAs and presents no certificate, for token links. */
    SSLContext trustContext() throws IOException {
        try {
            List<X509Certificate> trust = new ArrayList<>(trustedCas());
            trust.add(server.ca.cert());
            java.security.KeyStore ts = java.security.KeyStore.getInstance("PKCS12");
            ts.load(null, null);
            int n = 0;
            for (X509Certificate ca : trust) {
                ts.setCertificateEntry("ca" + n++, ca);
            }
            javax.net.ssl.TrustManagerFactory tmf =
                    javax.net.ssl.TrustManagerFactory.getInstance(
                            javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ts);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, tmf.getTrustManagers(), null);
            return ctx;
        } catch (GeneralSecurityException e) {
            throw new IOException("could not build the federation trust context", e);
        }
    }

    SSLContext context() throws IOException {
        try {
            return server.federationContext(trustedCas());
        } catch (GeneralSecurityException e) {
            throw new IOException("could not build the federation TLS context", e);
        }
    }

    private void openListener(int port) {
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            org.jtak.net.Ports.bind(ss, new InetSocketAddress(server.config().bind, port), 64, "federation v1");
            listener = ss;
            listenerPort = port;
            Thread.ofVirtual().name("federation-accept").start(() -> accept(ss));
            LOG.info("federation v1 listening on port " + ss.getLocalPort());
        } catch (IOException e) {
            LOG.log(Level.WARNING, "could not open the federation port " + port, e);
        }
    }

    private void accept(ServerSocket ss) {
        server.guard.accept(ss, "federation port " + ss.getLocalPort(), Thread.ofVirtual().name("federate-in"),
                this::inbound);
    }

    private void inbound(Socket s) {
        String remote = s.getRemoteSocketAddress().toString();
        try {
            s.setSoTimeout(READ_TIMEOUT_MS);
            // Each handshake uses the newest trust list, so a CA added through the API works without a restart.
            SSLContext ctx = context();
            SSLSocket fresh =
                    (SSLSocket)
                            ctx.getSocketFactory()
                                    .createSocket(
                                            s,
                                            s.getInetAddress().getHostAddress(),
                                            s.getPort(),
                                            true);
            fresh.setUseClientMode(false);
            fresh.setNeedClientAuth(true);
            fresh.setEnabledProtocols(org.jtak.net.Tls.PROTOCOLS);
            fresh.startHandshake();
            server.guard.ready(s);
            fresh.setSoTimeout(0);
            Certificate[] chain = fresh.getSession().getPeerCertificates();
            X509Certificate peer = (X509Certificate) chain[0];
            String name = CertAuthority.commonName(peer);
            String issuer = CertAuthority.attribute(peer.getIssuerX500Principal(), "CN");
            if (!issuer.isEmpty()) {
                name += " (" + issuer + ")";
            }
            Policy p =
                    policy(
                            config.snapshot(),
                            FedConfig.norm(CertAuthority.fingerprint(peer)),
                            name,
                            caFingerprint(chain),
                            List.of());
            if (p.disabled() || hub.denies(new FedHub.Peer(name, p.id(), p.caFingerprint(), ""))) {
                LOG.info("refused disabled federate " + name + " from " + remote);
                org.jtak.core.Audit.context("", s.getInetAddress().getHostAddress());
                server.audit.record("federation.refused", Json.map("federate", name, "reason", "disabled or denied"));
                org.jtak.core.Audit.clearContext();
                fresh.close();
                return;
            }
            serve(fresh, p, "INBOUND", null, peer);
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.INFO, "federate handshake from " + remote + " failed: " + e.getMessage());
            closeQuietly(s);
        }
    }

    String caFingerprint(Certificate[] chain) {
        if (chain.length > 1) {
            return FedConfig.norm(CertAuthority.fingerprint((X509Certificate) chain[chain.length - 1]));
        }
        X509Certificate peer = (X509Certificate) chain[0];
        List<X509Certificate> all = new ArrayList<>(trustedCas());
        all.add(server.ca.cert());
        for (X509Certificate ca : all) {
            if (ca.getSubjectX500Principal().equals(peer.getIssuerX500Principal())) {
                return FedConfig.norm(CertAuthority.fingerprint(ca));
            }
        }
        return "";
    }

    private void runLink(Link l) {
        long backoff = 0;
        while (!l.stop.get() && !closed.get()) {
            Map<String, Object> o = l.cfg;
            String host = Json.str(o, "address", "");
            int port = (int) Json.num(o, "port", FedConfig.DEFAULT_V1_PORT);
            try {
                l.state = "CONNECTING";
                if (Json.num(o, "protocolVersion", 1) == 2) {
                    try {
                        v2.connect(l, o);
                    } finally {
                        if ("CONNECTED".equals(l.state)) {
                            backoff = 0;
                        }
                    }
                } else {
                    SSLSocket s = (SSLSocket) context().getSocketFactory().createSocket();
                    l.socket = s;
                    s.connect(new InetSocketAddress(host, port), org.jtak.net.Ports.CONNECT_TIMEOUT_MS);
                    s.setSoTimeout(READ_TIMEOUT_MS);
                    s.setEnabledProtocols(org.jtak.net.Tls.PROTOCOLS);
                    s.startHandshake();
                    s.setSoTimeout(0);
                    X509Certificate peer = (X509Certificate) s.getSession().getPeerCertificates()[0];
                    Certificate[] chain = s.getSession().getPeerCertificates();
                    Policy p = policy(config.snapshot(), FedConfig.norm(CertAuthority.fingerprint(peer)), l.name,
                            caFingerprint(chain), Json.strings(o, "groups"));
                    p =
                            new Policy(
                                    p.id(),
                                    l.name,
                                    p.caFingerprint(),
                                    p.in(),
                                    p.out(),
                                    p.groupMap(),
                                    p.auto(),
                                    p.fallback(),
                                    p.maxHops(),
                                    p.hopLimits(),
                                    p.noAlerts(),
                                    p.noArchive(),
                                    p.disabled());
                    l.state = "CONNECTED";
                    l.error = "";
                    backoff = 0;
                    serve(s, p, "OUTBOUND", l, peer);
                }
                if (!l.stop.get()) {
                    l.state = "RETRY_SCHEDULED";
                    l.error = "the federate closed the connection";
                }
            } catch (IOException | RuntimeException e) {
                l.state = "RETRY_SCHEDULED";
                l.error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                LOG.log(Level.FINE, "federation link " + l.name + " failed", e);
            } finally {
                l.session = null;
                closeQuietly(l.socket);
            }
            long interval = Math.max(1, Json.num(o, "reconnectInterval", FedConfig.DEFAULT_RECONNECT_SECONDS));
            backoff = Math.min(Math.max(interval, backoff * 2), Math.max(interval, FedConfig.MAX_RECONNECT_SECONDS));
            try {
                for (long waited = 0; waited < backoff * 10 && !l.stop.get(); waited++) {
                    Thread.sleep(100);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        l.state = "DISABLED";
    }

    static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (IOException e) {
                LOG.log(Level.FINEST, "socket close failed", e);
            }
        }
    }

    // Policy.

    Policy policy(Map<String, Object> c, String id, String name, String caFp, List<String> linkGroups) {
        List<String> in = Json.strings(c, "groups");
        List<String> out = Json.strings(c, "groups");
        if (!linkGroups.isEmpty()) {
            in = linkGroups;
            out = linkGroups;
        }
        int maxHops = (int) Json.num(c, "maxHops", 4);
        Map<String, Object> ca = FedConfig.federateCa(c, caFp);
        if (ca != null) {
            if (!Json.strings(ca, "inboundGroups").isEmpty()) {
                in = Json.strings(ca, "inboundGroups");
            }
            if (!Json.strings(ca, "outboundGroups").isEmpty()) {
                out = Json.strings(ca, "outboundGroups");
            }
            if (Json.num(ca, "maxHops", 0) > 0) {
                maxHops = (int) Json.num(ca, "maxHops", 0);
            }
        }
        Map<String, List<String>> groupMap = Map.of();
        Map<String, Integer> hopLimits = Map.of();
        boolean auto = false;
        boolean fallback = false;
        boolean noAlerts = false;
        boolean noArchive = false;
        boolean disabled = false;
        Map<String, Object> f = FedConfig.federate(c, id, name);
        if (f != null) {
            if (!Json.strings(f, "inboundGroups").isEmpty()) {
                in = Json.strings(f, "inboundGroups");
            }
            if (!Json.strings(f, "outboundGroups").isEmpty()) {
                out = Json.strings(f, "outboundGroups");
            }
            Map<String, List<String>> gm = new java.util.LinkedHashMap<>();
            Map<String, Object> raw = Json.obj(f, "groupMap");
            for (String k : raw.keySet()) {
                gm.put(k, Json.strings(raw, k));
            }
            groupMap = gm;
            auto = Json.bool(f, "automaticGroupMapping", false);
            fallback = Json.bool(f, "fallbackWhenNoGroupMappings", false);
            if (Json.num(f, "maxHops", 0) > 0) {
                maxHops = (int) Json.num(f, "maxHops", 0);
            }
            if (Json.bool(f, "useGroupHopLimiting", false)) {
                Map<String, Integer> hl = new java.util.LinkedHashMap<>();
                Map<String, Object> rawHl = Json.obj(f, "groupHopLimits");
                for (String k : rawHl.keySet()) {
                    hl.put(k, (int) Json.num(rawHl, k, 0));
                }
                hopLimits = hl;
            }
            noAlerts = Json.bool(f, "noAlerts", false);
            noArchive = Json.bool(f, "noArchive", false);
            disabled = Json.bool(f, "disabled", false);
            if (!Json.str(f, "name", "").isEmpty() && linkGroups.isEmpty()) {
                name = Json.str(f, "name", "");
            }
        }
        for (String g : in) {
            server.directory.ensureGroup(g);
        }
        for (String g : out) {
            server.directory.ensureGroup(g);
        }
        return new Policy(id, name, caFp, List.copyOf(in), List.copyOf(out), groupMap, auto, fallback,
                Math.max(1, maxHops), hopLimits, noAlerts, noArchive, disabled);
    }

    private static Identity identity(Policy p) {
        return new Identity("federate:" + p.name(), false, new LinkedHashSet<>(p.in()), new LinkedHashSet<>(p.out()), "federation");
    }

    /** Local groups for an event that arrived with the remote server's group names, or null to drop it. */
    Set<String> inboundGroups(Policy p, List<String> remote) {
        if (remote.isEmpty()) {
            return new LinkedHashSet<>(p.in());
        }
        Set<String> mapped = new LinkedHashSet<>();
        for (String g : remote) {
            List<String> locals = p.groupMap().get(g);
            if (locals != null) {
                mapped.addAll(locals);
            } else if (p.auto() || p.in().contains(g)) {
                mapped.add(g);
            }
        }
        if (!mapped.isEmpty()) {
            return mapped;
        }
        if (!p.groupMap().isEmpty() && !p.fallback() && !p.auto()) {
            return null;
        }
        return new LinkedHashSet<>(p.in());
    }

    /** Remote group names to send a message with, or null when hop limits stop it. */
    static List<String> outboundGroups(Policy p, Message m, long hops) {
        List<String> groups = new ArrayList<>();
        for (String g : p.out()) {
            if (m.everyone || m.groups.contains(g)) {
                groups.add(g);
            }
        }
        if (p.hopLimits().isEmpty()) {
            return groups;
        }
        List<String> kept = new ArrayList<>();
        for (String g : groups) {
            Integer lim = p.hopLimits().get(g);
            if (lim == null || lim <= 0 || hops <= lim) {
                kept.add(g);
            }
        }
        return kept.isEmpty() && !groups.isEmpty() ? null : kept;
    }

    // Sessions.

    private void serve(Socket s, Policy p, String direction, Link link, X509Certificate peer) throws IOException {
        OutputStream out = new BufferedOutputStream(s.getOutputStream(), 64 << 10);
        Out o = new Out() {
            @Override
            public void event(byte[] encoded) throws IOException {
                out.write(FedProto.frame(encoded));
            }

            @Override
            public void flush() throws IOException {
                out.flush();
            }

            @Override
            public void close() {
                closeQuietly(s);
            }
        };
        Session ses = attach(p, direction, link, peer, s.getRemoteSocketAddress().toString(), "v1", o);
        if (ses == null) {
            return;
        }
        try {
            read(ses, new DataInputStream(new java.io.BufferedInputStream(s.getInputStream(), 64 << 10)));
        } finally {
            ses.client.close();
            LOG.info("federate disconnected name=" + p.name());
        }
    }

    /** Registers a federate connection with the broker and sends it the local contacts, or returns null. */
    Session attach(
            Policy p,
            String direction,
            Link link,
            X509Certificate peer,
            String remote,
            String version,
            Out out) {
        Session[] holder = new Session[1];
        Client.Sink sink = new Client.Sink() {
            @Override
            public void write(byte[] data, boolean protobuf) {
                LOG.finest("raw write to a federate skipped");
            }

            @Override
            public void write(Message m, boolean protobuf) throws IOException {
                if (version.equals("v2") && isFileShare(m) && rol.announce(holder[0], m)) {
                    return;
                }
                FedProto.Event f = outEvent(holder[0], m);
                if (f != null) {
                    if (f.event != null) {
                        sent.put(echoKey(f.event), System.currentTimeMillis());
                    }
                    out.event(FedProto.encode(f));
                }
            }

            @Override
            public void flush() throws IOException {
                out.flush();
            }

            @Override
            public void close() {
                out.close();
            }
        };
        Client c = new Client("federate", remote, identity(p), sink, server.config().queueLength);
        c.callsign = p.name();
        Session ses = new Session(c, direction, version, p, out);
        holder[0] = ses;
        sessions.put(c, ses);
        if (link != null) {
            link.session = ses;
        }
        note(p, remote, direction, version, peer, true);
        c.onClose(() -> {
            sessions.remove(c);
            note(ses.policy, remote, direction, version, peer, false);
        });
        if (!server.broker.register(c)) {
            return null;
        }
        LOG.info("federate connected name=" + p.name() + " direction=" + direction + " version=" + version + " remote=" + remote);
        for (Client lc : server.broker.clients()) {
            if (!lc.kind.equals("federate") && !lc.uid.isEmpty()) {
                contactTo(ses, lc);
            }
        }
        return ses;
    }

    private static boolean isFileShare(Message m) {
        return m.event.type.equals("b-f-t-r") && m.event.detail.child("fileshare") != null
                && (m.from == null || !m.from.kind.equals("federate"));
    }

    /** The federation hub policy. */
    public FedHub hub() {
        return hub;
    }

    /** Who a federate or link connection is, for the hub policy. */
    FedHub.Peer peerOf(Client c) {
        Session ses = sessions.get(c);
        if (ses != null) {
            Policy p = ses.policy;
            return new FedHub.Peer(p.name(), p.id(), p.caFingerprint(), ses.tokenGroup);
        }
        return new FedHub.Peer(c.callsign.isEmpty() ? c.remote : c.callsign, "", "", "");
    }

    /** The direction of a federate connection, or null for anything else. */
    String directionOf(Client c) {
        Session ses = sessions.get(c);
        return ses == null ? null : ses.direction;
    }

    /** Closes inbound federates that the hub policy no longer admits. */
    void enforceHubAdmission() {
        for (Session ses : sessionsList()) {
            if (ses.direction.equalsIgnoreCase("INBOUND")
                    && hub.denies(
                            new FedHub.Peer(
                                    ses.policy.name(),
                                    ses.policy.id(),
                                    ses.policy.caFingerprint(),
                                    ses.tokenGroup))) {
                ses.client.close();
            }
        }
    }

    /** Disconnects federates that signed in with a revoked hub token. */
    void dropToken(String group, String jti) {
        for (Session ses : sessionsList()) {
            if (ses.tokenGroup.equals(group) && ses.tokenId.equals(jti)) {
                ses.client.close();
            }
        }
    }

    /** Group names that federates have said they share. */
    List<String> remoteGroupNames() {
        java.util.Set<String> out = new java.util.TreeSet<>();
        for (Map<String, Object> r : seen.values()) {
            out.addAll(Json.strings(r, "remoteGroups"));
        }
        for (Session ses : sessionsList()) {
            out.addAll(ses.remoteGroups);
        }
        return new ArrayList<>(out);
    }

    /** The live federate sessions. */
    List<Session> sessionsList() {
        return new ArrayList<>(sessions.values());
    }

    /** The ROL router that missions and files use to reach v2 federates. */
    public Rol rol() {
        return rol;
    }

    /** Handles one encoded FederatedEvent from a federate. */
    void receive(Session ses, byte[] buf) {
        FedProto.Event f;
        try {
            f = FedProto.decode(buf);
        } catch (RuntimeException e) {
            LOG.fine("bad federated message from " + ses.policy.name() + ": " + e.getMessage());
            return;
        }
        incoming(ses, f, server.config().nodeId);
    }

    /** Records the group names a federate says it shares. */
    void remoteGroups(Session ses, List<String> groups) {
        if (!groups.isEmpty() && ses.remoteGroups.addAll(groups)) {
            seen.update(ses.policy.key(), r -> {
                r.put("remoteGroups", new ArrayList<>(ses.remoteGroups));
                return r;
            });
        }
    }

    private void read(Session ses, DataInputStream in) {
        try {
            while (!ses.client.isClosed()) {
                int n = in.readInt();
                if (n < 0 || n > MAX_FRAME_BYTES) {
                    LOG.warning("federate " + ses.policy.name() + " sent a message of " + n + " bytes, closing");
                    return;
                }
                byte[] buf = in.readNBytes(n);
                if (buf.length < n) {
                    return;
                }
                receive(ses, buf);
            }
        } catch (EOFException | SocketException e) {
            LOG.log(Level.FINE, "federate " + ses.policy.name() + " closed", e);
        } catch (IOException e) {
            LOG.log(Level.INFO, "reading from federate " + ses.policy.name() + " failed", e);
        }
    }

    private void incoming(Session ses, FedProto.Event f, String own) {
        for (FedProto.Provenance pv : f.provenance) {
            if (own.equals(pv.serverId())) {
                return;
            }
        }
        Policy p = ses.policy;
        remoteGroups(ses, f.groups);
        Set<String> groups = inboundGroups(p, f.groups);
        if (groups == null) {
            return;
        }
        if (f.contact != null && !f.contact.uid().isEmpty()) {
            if (f.contact.operation() == FedProto.DELETE) {
                server.broker.removeRemote(ses.client, f.contact.uid(), groups);
            } else {
                server.broker.addRemote(ses.client, f.contact.uid(), f.contact.callsign());
            }
        }
        if (f.event != null) {
            if (isEcho(f.event)) {
                ses.client.dropped.incrementAndGet();
                return;
            }
            server.broker.receiveFederated(ses.client, f.event, groups, Math.max(1, f.currentHops), p.noArchive());
        }
    }

    /** The uid, type and whole-second time of an event, which survive servers that drop provenance and flow tags. */
    static String echoKey(CotEvent e) {
        return e.uid + "|" + e.type + "|" + e.time.getEpochSecond();
    }

    /** True when a federate echoes an event from this server or speaks for a device connected here. */
    boolean isEcho(CotEvent e) {
        Long at = sent.get(echoKey(e));
        if (at != null && System.currentTimeMillis() - at < ECHO_MS) {
            return true;
        }
        Client local = server.broker.byUid(e.uid);
        return local != null && !local.kind.equals("federate") && !local.kind.equals("link") && local.uid.equals(e.uid);
    }

    /** Turns a routed message into what this federate should receive, or null to skip it. */
    FedProto.Event outEvent(Session ses, Message m) {
        Policy p = ses.policy;
        CotEvent e = m.event;
        FedProto.Event f = new FedProto.Event();
        if (e.type.equals(CONTACT)) {
            f.contact = new FedProto.Contact(FedProto.CREATE, e.uid, e.callsign());
            f.groups = outboundGroups(p, m, 1);
            return f.groups == null ? null : f;
        }
        if (e.type.startsWith("t-x-c") || e.type.startsWith("t-x-takp")) {
            return null;
        }
        long hops = m.hops + 1;
        if (hops > p.maxHops()) {
            return null;
        }
        List<String> groups = outboundGroups(p, m, hops);
        if (groups == null) {
            return null;
        }
        if (e.type.equals("t-x-d-d")) {
            Xml link = e.detail.child("link");
            if (link == null || link.attr("uid").isEmpty() || m.from != null && m.from.kind.equals("federate")) {
                return null;
            }
            f.contact = new FedProto.Contact(FedProto.DELETE, link.attr("uid"), link.attr("type"));
            f.groups = groups;
            return f;
        }
        if (p.noAlerts() && e.type.startsWith("b-a-")) {
            return null;
        }
        Map<String, Object> c = config.snapshot();
        f.event = e;
        f.groups = groups;
        f.provenance.add(new FedProto.Provenance(server.config().nodeId, server.config().name));
        f.maxHops = p.maxHops();
        f.currentHops = hops;
        if (!m.feed.isEmpty() && Json.bool(c, "allowDataFeedFederation", true)) {
            f.feedUid = m.feed;
        }
        return f;
    }

    private void contactTo(Session ses, Client local) {
        CotEvent e = CotEvent.create(local.uid, CONTACT, 60);
        e.detail.add("contact").attr("callsign", local.callsign);
        Message m = new Message(e, local, local.identity().inGroups());
        m.noCache = true;
        if (m.readableBy(ses.client.identity())) {
            ses.client.send(m);
        }
    }

    private void announce(Client local) {
        if (local.kind.equals("federate")) {
            return;
        }
        for (Session s : sessions.values()) {
            contactTo(s, local);
        }
    }

    private void note(
            Policy p,
            String remote,
            String direction,
            String version,
            X509Certificate peer,
            boolean connected) {
        seen.update(p.key(), r -> {
            r.put("id", p.key());
            r.put("name", p.name());
            r.put("remote", remote);
            r.put("version", version);
            r.put("direction", direction);
            if (!p.caFingerprint().isEmpty()) {
                r.put("caFingerprint", p.caFingerprint());
            }
            if (peer != null) {
                r.put("subject", peer.getSubjectX500Principal().getName());
                r.put("issuer", peer.getIssuerX500Principal().getName());
            }
            r.put(connected ? "lastConnected" : "lastDisconnected", Instant.now().toString());
            return r;
        });
    }

    // Views for the API.

    public List<Map<String, Object>> seenFederates() {
        return seen.values();
    }

    public void forgetSeen(String key) {
        seen.delete(key);
    }

    public int connectedCount() {
        return sessions.size();
    }

    /** Live connections with their direction, counters and contacts. */
    public List<Map<String, Object>> connections() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Session s : sessions.values()) {
            Policy p = s.policy;
            out.add(Json.map("federateId", p.id().isEmpty() ? p.name() : FedConfig.colon(p.id()), "name", p.name(),
                    "connectionId", s.client.remote, "remoteAddress", s.client.remote, "direction", s.direction,
                    "connectionStatusValue", "CONNECTED", "since", s.since.toString(), "version", s.version,
                    "messagesReceived", s.client.received.get(), "messagesSent", s.client.sent.get(),
                    "contacts", s.client.relayed.size()));
        }
        return out;
    }

    /** Contacts reachable through the federate with this id or name. */
    public List<Map<String, Object>> contacts(String idOrName) {
        List<Map<String, Object>> out = new ArrayList<>();
        String n = FedConfig.norm(idOrName);
        for (Session s : sessions.values()) {
            Policy p = s.policy;
            if (!(p.id().equals(n) || p.name().equalsIgnoreCase(idOrName) || p.key().equals(idOrName))) {
                continue;
            }
            for (Map.Entry<String, String> e : s.client.relayed.entrySet()) {
                out.add(Json.map("uid", e.getKey(), "callsign", e.getValue(), "federateId", idOrName));
            }
        }
        return out;
    }

    /** State of the outgoing link with this name: CONNECTED, CONNECTING, RETRY_SCHEDULED or DISABLED. */
    public Map<String, Object> linkStatus(String name) {
        Link l = links.get(name);
        if (l == null) {
            return Json.map("connectionStatusValue", "DISABLED");
        }
        Session s = l.session;
        return Json.map("connectionStatusValue", l.state, "lastError", l.error,
                "messagesReceived", s == null ? 0 : s.client.received.get(), "messagesSent", s == null ? 0 : s.client.sent.get());
    }
}
