package org.jtak.fed;

import org.jtak.Server;
import org.jtak.core.Client;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.net.ConnectionThreads;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.jtak.store.Collection;
import org.jtak.util.Closing;
import org.jtak.util.Failures;
import org.jtak.util.Interruptible;
import org.jtak.util.Json;
import org.jtak.util.MemoryBudget;
import org.jtak.util.Xml;

import java.time.Duration;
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
import java.util.function.BooleanSupplier;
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
    final Map<Client, Session> sessions = new ConcurrentHashMap<>();
    final Map<String, Link> links = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile ServerSocket listener;
    private volatile int listenerPort = -1;
    final FedV2 v2;
    private final FedTokens tokens;
    final Rol rol;
    final FedPolicies policies;
    private final FedHub hub;
    private static final long ECHO_MS = 10 * 60_000L;
    final Map<String, Long> sent =
            java.util.Collections.synchronizedMap(
                    new java.util.LinkedHashMap<>(1024, 0.75f, false) {
                        @Override
                        protected boolean removeEldestEntry(Map.Entry<String, Long> e) {
                            return size() > MAX_SEEN_EVENTS;
                        }
                    });

    public Federation(Server server) throws IOException {
        this.server = server;
        this.policies = new FedPolicies(server, this);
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

        Policy named(String other) {
            return new Policy(id, other, caFingerprint, in, out, groupMap, auto, fallback, maxHops, hopLimits, noAlerts, noArchive, disabled);
        }
    }

    /** What let a federate in, and whether it still does. */
    record Access(String tokenGroup, BooleanSupplier isValid) {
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
        volatile Access access;

        Session(Client client, String direction, String version, Policy policy, Access access, Out out) {
            this.client = client;
            this.direction = direction;
            this.version = version;
            this.policy = policy;
            this.access = access;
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
    static final class Link extends org.jtak.net.Stoppable {
        final String name;
        volatile Map<String, Object> cfg;
        volatile String state = "CONNECTING";
        volatile String error = "";
        volatile Session session;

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
                    ConnectionThreads.named("federation-link-" + name).start(Interruptible.loop(() -> runLink(nl)));
                }
            }
        }
        for (Link l : new ArrayList<>(links.values())) {
            if (!wanted.contains(l.name)) {
                stopLink(l);
                links.remove(l.name, l);
            }
        }
        for (Session s : sessionsList()) {
            refresh(s);
        }
        recheck();
    }

    /** Gives a session the rules of the saved settings. */
    private void refresh(Session s) {
        synchronized (s) {
            s.policy = policies.current(config.snapshot(), s);
            s.client.identity(FedPolicies.identity(s.policy));
        }
    }

    /** Disconnects the federates that would not be let in anymore. */
    public void recheck() {
        for (Session s : sessionsList()) {
            if (!isAdmitted(s)) {
                LOG.info("disconnected federate " + s.policy.name() + " because it is no longer allowed in");
                s.client.close();
            }
        }
    }

    private boolean isAdmitted(Session s) {
        if (!Json.bool(config.snapshot(), "enabled", false) || s.policy.disabled() || !s.access.isValid().getAsBoolean()) {
            return false;
        }
        return !s.direction.equals("INBOUND") || !hub.denies(peerOf(s.client));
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
        synchronized (sessions) {
            closed.set(true);
        }
        closeListener();
        v2.close();
        for (Link l : links.values()) {
            stopLink(l);
        }
        links.clear();
        for (Session s : sessions.values()) {
            s.client.close();
        }
        Closing.orWarn(seen::close, "could not save the list of federates while shutting down");
    }

    private void closeListener() {
        ServerSocket l = listener;
        listener = null;
        listenerPort = -1;
        if (l != null) {
            Closing.quietly(() -> server.guard.stop(l));
        }
    }

    private void stopLink(Link l) {
        l.stop();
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
    SSLContext trustContext() throws IOException, GeneralSecurityException {
        return Tls.withoutCertificate(authorities());
    }

    SSLContext context() throws IOException, GeneralSecurityException {
        return server.federationContext(trustedCas());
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
        server.guard.accept(ss, "federation port " + ss.getLocalPort(), ConnectionThreads.named("federate-in"),
                this::inbound);
    }

    private void inbound(Socket s) {
        String remote = org.jtak.util.Hosts.remoteOf(s);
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
            fresh.setEnabledProtocols(Tls.PROTOCOLS);
            fresh.startHandshake();
            server.guard.ready(s);
            fresh.setSoTimeout(0);
            Certificate[] chain = fresh.getSession().getPeerCertificates();
            X509Certificate peer = (X509Certificate) chain[0];
            if (!mayFederate(peer, s)) {
                fresh.close();
                return;
            }
            server.guard.signedIn(s);
            String name = nameOf(peer);
            Policy p =
                    policies.policy(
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
            Session ses = attach(p, "INBOUND", null, peer, remote, "v1", accessIn(chain), outTo(fresh));
            if (ses == null) {
                fresh.close();
                return;
            }
            serve(ses, fresh);
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            LOG.log(Level.INFO, "federate handshake from " + remote + " failed: " + Failures.reason(e));
            Closing.quietly(s);
        }
    }

    private boolean isRevokedByUs(X509Certificate peer) {
        return CertAuthority.signed(peer, server.ca.cert()) && server.directory.isRevoked(peer);
    }

    /** Whether this server signed the certificate for one of its users and it is not a federate that an administrator set up. */
    private boolean isOnlyOurUser(X509Certificate peer) {
        return isRevokedByUs(peer) || CertAuthority.signed(peer, server.ca.cert())
                && FedConfig.federate(config.snapshot(), FedConfig.norm(CertAuthority.fingerprint(peer)), "") == null;
    }

    /** Refuses certificates this server signed for its own users unless an administrator set one up as a federate. */
    boolean mayFederate(X509Certificate peer, Socket s) {
        if (!isOnlyOurUser(peer)) {
            return true;
        }
        String name = CertAuthority.commonName(peer);
        LOG.info("refused the user certificate of " + name + " on a federation port from " + org.jtak.util.Hosts.remoteOf(s));
        org.jtak.core.Audit.context("", s.getInetAddress().getHostAddress());
        server.audit.record("federation.refused", Json.map("federate", name, "reason", "a user certificate of this server"));
        org.jtak.core.Audit.clearContext();
        return false;
    }


    /** The authorities that federate certificates may lead up to. */
    private List<X509Certificate> authorities() {
        List<X509Certificate> all = new ArrayList<>(trustedCas());
        all.add(server.ca.cert());
        return all;
    }

    /** The fingerprint of the authority that vouches for a certificate chain, or an empty text when none does. */
    String caFingerprint(Certificate[] chain) {
        X509Certificate authority = CertAuthority.authorityOf(chain, authorities());
        return authority == null ? "" : FedConfig.norm(CertAuthority.fingerprint(authority));
    }

    /** The access of a federate that connected here with this certificate. */
    Access accessIn(Certificate[] chain) {
        X509Certificate peer = (X509Certificate) chain[0];
        return new Access("", () -> !caFingerprint(chain).isEmpty() && !isOnlyOurUser(peer));
    }

    /** The access of a federate that a link connected to. */
    private Access accessOut(Certificate[] chain) {
        X509Certificate peer = (X509Certificate) chain[0];
        return new Access("", () -> !caFingerprint(chain).isEmpty() && !isRevokedByUs(peer));
    }

    /** The rules for the federate at the other end of a link, or an explanation when it is disabled. */
    Policy linkPolicy(Link l, Certificate[] chain) throws IOException {
        String id = FedConfig.norm(CertAuthority.fingerprint((X509Certificate) chain[0]));
        Policy p = policies.linkPolicy(config.snapshot(), l, id, caFingerprint(chain));
        if (p.disabled()) {
            throw new IOException("this federate is disabled");
        }
        return p;
    }

    /** Attaches the federate at the other end of a link, or explains why it may not be linked to. */
    Session attachLinked(Link l, Certificate[] chain, String remote, String version, Out out) throws IOException {
        Session s = attach(linkPolicy(l, chain), "OUTBOUND", l, (X509Certificate) chain[0], remote, version, accessOut(chain), out);
        if (s == null) {
            throw new IOException("this federate is not allowed in, or the server is full");
        }
        return s;
    }

    private void runLink(Link l) throws InterruptedException {
        long backoff = 0;
        while (!l.isStopped()) {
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
                    l.use(s);
                    s.connect(new InetSocketAddress(host, port), org.jtak.net.Ports.CONNECT_TIMEOUT_MS);
                    s.setSoTimeout(READ_TIMEOUT_MS);
                    s.setEnabledProtocols(Tls.PROTOCOLS);
                    s.startHandshake();
                    s.setSoTimeout(0);
                    Session ses = attachLinked(l, s.getSession().getPeerCertificates(), org.jtak.util.Hosts.remoteOf(s), "v1", outTo(s));
                    l.state = "CONNECTED";
                    l.error = "";
                    backoff = 0;
                    serve(ses, s);
                }
                if (!l.isStopped()) {
                    l.state = "RETRY_SCHEDULED";
                    l.error = "the federate closed the connection";
                }
            } catch (IOException | GeneralSecurityException | RuntimeException e) {
                l.state = "RETRY_SCHEDULED";
                l.error = Failures.reason(e);
                LOG.log(Level.FINE, "federation link " + l.name + " failed", e);
            } finally {
                l.session = null;
                l.closeSocket();
            }
            long interval = Math.max(1, Json.num(o, "reconnectInterval", FedConfig.DEFAULT_RECONNECT_SECONDS));
            backoff = Math.min(Math.max(interval, backoff * 2), Math.max(interval, FedConfig.MAX_RECONNECT_SECONDS));
            Interruptible.pauseUntil(Duration.ofSeconds(backoff), l::isStopped);
        }
        l.state = "DISABLED";
    }

    // Sessions.

    /** Sends events over a connection of the older protocol. */
    static Out outTo(Socket s) throws IOException {
        OutputStream out = new BufferedOutputStream(s.getOutputStream(), 64 << 10);
        return new Out() {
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
                Closing.quietly(s);
            }
        };
    }

    private void serve(Session ses, Socket s) throws IOException {
        try {
            read(ses, new DataInputStream(new java.io.BufferedInputStream(s.getInputStream(), 64 << 10)));
        } finally {
            ses.client.close();
            LOG.info("federate disconnected name=" + ses.policy.name());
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
            Access access,
            Out out) {
        Session[] holder = new Session[1];
        Client.MessageSink sink = new Client.MessageSink() {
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
        Client c = new Client("federate", remote, FedPolicies.identity(p), sink, server.config().queueLength);
        c.callsign = p.name();
        Session ses = new Session(c, direction, version, p, access, out);
        holder[0] = ses;
        // Closing the server ends every session that is listed by then, so none may be listed later.
        synchronized (sessions) {
            if (closed.get()) {
                return null;
            }
            sessions.put(c, ses);
        }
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
        // The settings may have changed since they were read for this connection.
        refresh(ses);
        if (!isAdmitted(ses)) {
            c.close();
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
        return m.event.type.equals("b-f-t-r") && m.event.detail.child("fileshare") != null;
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
            return new FedHub.Peer(p.name(), p.id(), p.caFingerprint(), ses.access.tokenGroup());
        }
        return new FedHub.Peer(c.callsign.isEmpty() ? c.remote : c.callsign, "", "", "");
    }

    /** Whether a federate connection may exchange the mission with this name. */
    public boolean missionAllowed(Client c, String mission) {
        Session ses = sessions.get(c);
        return ses == null || rol().missionAllowed(ses.policy, mission);
    }

    /** The direction of a federate connection, or null for anything else. */
    String directionOf(Client c) {
        Session ses = sessions.get(c);
        return ses == null ? null : ses.direction;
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
        if (ses.client.isClosed()) {
            return;
        }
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
        try (MemoryBudget.Holding memory = MemoryBudget.SERVER.holding(ses.client::close)) {
            // Closing the client closes its socket, which ends this with an exception.
            while (true) {
                memory.holdOne(0);
                int n = in.readInt();
                if (n < 0 || n > MAX_FRAME_BYTES) {
                    LOG.warning("federate " + ses.policy.name() + " sent a message of " + n + " bytes, closing");
                    return;
                }
                byte[] buf = memory.read(in, n);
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

    /** Addresses an event to the missions its sender marked it for, so it does not go to everyone. */
    private void addressToMissions(CotEvent e, List<String> guids) {
        if (guids.isEmpty() || e.destinations().stream().anyMatch(CotEvent.Dest::isMission)) {
            return;
        }
        Xml marti = e.detail.child("marti");
        if (marti == null) {
            marti = e.detail.add("marti");
        }
        for (String guid : guids) {
            Map<String, Object> m = server.missions.byGuid(guid);
            marti.add("dest").attr("mission", m == null ? "" : Json.str(m, "name", "")).attr("mission-guid", guid);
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
        Set<String> groups = policies.inboundGroups(p, f.groups);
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
            addressToMissions(f.event, f.missionGuids);
            server.broker.receiveFederated(ses.client, f.event, groups, Math.max(1, f.currentHops), f.provenance, p.noArchive());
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

    /** The servers a message went through with this one last, which tells each of them that it has seen the message. */
    List<FedProto.Provenance> passedAndHere(Message m) {
        List<FedProto.Provenance> all = new ArrayList<>(m.passed);
        all.add(new FedProto.Provenance(server.config().nodeId, server.config().name));
        return all;
    }

    /** Turns a routed message into what this federate should receive, or null to skip it. */
    FedProto.Event outEvent(Session ses, Message m) {
        Policy p = ses.policy;
        CotEvent e = m.event;
        FedProto.Event f = new FedProto.Event();
        if (e.type.equals(CONTACT)) {
            f.contact = new FedProto.Contact(FedProto.CREATE, e.uid, e.callsign());
            f.groups = FedPolicies.outboundGroups(p, m, 1);
            return f;
        }
        if (e.type.startsWith("t-x-c") || e.type.startsWith("t-x-takp")) {
            return null;
        }
        long hops = m.hops + 1;
        if (hops > p.maxHops()) {
            return null;
        }
        List<String> groups = FedPolicies.outboundGroups(p, m, hops);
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
        f.provenance = passedAndHere(m);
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

    /** The name of a partner server with the authority that signed its certificate. */
    static String nameOf(X509Certificate peer) {
        String issuer = CertAuthority.attribute(peer.getIssuerX500Principal(), "CN");
        return CertAuthority.commonName(peer) + (issuer.isEmpty() ? "" : " (" + issuer + ")");
    }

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
        String fingerprint = FedConfig.norm(idOrName);
        // A partner that signs in with a token has no fingerprint, so only its name leads from its saved settings to its connection.
        Map<String, Object> saved = FedConfig.federate(config.snapshot(), idOrName, idOrName);
        String name = saved == null ? idOrName : Json.str(saved, "name", idOrName);
        for (Session s : sessions.values()) {
            Policy p = s.policy;
            if (!(p.id().equals(fingerprint) || p.name().equalsIgnoreCase(name) || p.key().equals(idOrName))) {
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
