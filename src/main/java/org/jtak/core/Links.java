package org.jtak.core;

import org.jtak.Server;
import org.jtak.auth.Identity;
import org.jtak.cot.CotEvent;
import org.jtak.cot.StreamReader;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.jtak.proto.TakProto;
import org.jtak.store.Collection;
import org.jtak.util.Json;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/** Two-way links to other TAK servers that connect as a client with a certificate from a link code. */
public final class Links {
    private static final int LINK_READ_TIMEOUT_MS = 5 * 60_000;

    private static final int MAX_SLUG_CHARS = 40;
    // Reconnects wait from 5 seconds, doubling up to 5 minutes.
    private static final int MIN_BACKOFF_SECONDS = 5;
    private static final int MAX_BACKOFF_SECONDS = 300;
    // A link sends a ping every 30 seconds, halfway between presence updates.
    private static final int PING_EVERY_SECONDS = 30;
    private static final int PING_OFFSET_SECONDS = 15;
    private static final Logger LOG = Logger.getLogger(Links.class.getName());
    public static final String CODE_PREFIX = "jtak-link:";
    private static final List<String> ACCEPTED_PREFIXES = List.of(CODE_PREFIX, "golangtakserver-link:", "golangtak-link:");

    private final Server server;
    private final Collection links;
    private final Collection invites;
    private final Map<String, Run> running = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    /** One running link and its state. */
    static final class Run {
        final Map<String, Object> cfg;
        final AtomicBoolean stop = new AtomicBoolean();
        volatile Client client;
        volatile Socket socket;
        volatile String state = "connecting";
        volatile String error = "";
        volatile Instant since = Instant.now();
        volatile int attempts;

        Run(Map<String, Object> cfg) {
            this.cfg = cfg;
        }
    }

    public Links(Server server) throws IOException {
        this.server = server;
        this.links = server.store("links.jsonl");
        this.invites = server.store("link-invites.jsonl");
    }

    /** True when this user name belongs to another server that joined with one of our link codes. */
    public boolean isLinkUser(String name) {
        return name != null && invites.has(name.toLowerCase(Locale.ROOT));
    }

    public void start() {
        for (Map<String, Object> m : links.values()) {
            if (Json.bool(m, "enabled", true)) {
                launch(m);
            }
        }
    }

    static String slug(String s) {
        String out = s == null ? "" : s.strip().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]+", "-");
        out = org.jtak.util.Trim.ends(out, "-._");
        if (out.length() > MAX_SLUG_CHARS) {
            out = org.jtak.util.Trim.end(out.substring(0, MAX_SLUG_CHARS), "-._");
        }
        return out;
    }

    /** An invite the other server pastes to connect here, backed by a new link user and client certificate. */
    public Map<String, Object> invite(String name, List<String> groups) throws IOException, GeneralSecurityException {
        String slug = slug(name);
        if (slug.isEmpty()) {
            throw new IllegalArgumentException("give the other server a name, for example hq or partner-team");
        }
        org.jtak.Config cfg = server.config();
        if (cfg.tlsPort <= 0) {
            throw new IllegalArgumentException("the TLS CoT port is turned off, so no other server can connect");
        }
        String user = "link-" + slug;
        var existing = server.directory.user(user);
        if (existing != null && !isLinkUser(user)) {
            throw new IllegalArgumentException("a user named " + user + " already exists and is not a server link; choose another name");
        }
        List<String> g;
        if (groups != null && !groups.isEmpty()) {
            g = groups;
        } else if (existing != null) {
            g = existing.inGroups();
        } else {
            g = cfg.defaultGroups;
        }
        server.directory.putUser(user, existing != null ? "" : org.jtak.auth.Accounts.secret(24) + "Aa1", false, g, g);
        invites.put(user, Json.map("user", user, "name", name.strip(), "created", Instant.now().toString()));
        CertAuthority.Issued is = server.ca.issueClient(user, Duration.ofDays(Math.max(1, cfg.clientDays)));
        server.directory.recordCert(is.cert(), user, "", "link");
        String host = server.publicHost();
        String url = "tls://" + org.jtak.util.Hosts.forUrl(host) + ":" + cfg.tlsPort;
        String body = Json.write(Json.map("v", 1, "server", cfg.name, "url", url,
                "cert", Pem.certificate(is.cert()) + Pem.privateKey(is.key()), "ca", Pem.certificate(server.ca.cert())));
        LOG.info("server link code created for " + user + " at " + url);
        return Json.map(
                "code",
                CODE_PREFIX
                        + Base64.getUrlEncoder()
                                .withoutPadding()
                                .encodeToString(body.getBytes(StandardCharsets.UTF_8)),
                "user",
                user,
                "url",
                url,
                "expires",
                is.cert().getNotAfter().toInstant().toString());
    }

    /** Adds a link from a code made by this or another compatible server and starts it. */
    public Map<String, Object> join(String code, String name, List<String> groups) throws IOException {
        String compact = code == null ? "" : code.replaceAll("\\s+", "");
        String body = null;
        for (String p : ACCEPTED_PREFIXES) {
            if (compact.startsWith(p)) {
                body = compact.substring(p.length());
            }
        }
        if (body == null) {
            throw new IllegalArgumentException("this is not a server link code (it should start with " + CODE_PREFIX + ")");
        }
        Map<String, Object> lc;
        try {
            lc = Json.parseObject(new String(Base64.getUrlDecoder().decode(body), StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("the link code is damaged; copy it again in full");
        }
        String url = Json.str(lc, "url", "");
        String certPem = Json.str(lc, "cert", "");
        String caPem = Json.str(lc, "ca", "");
        if (Json.num(lc, "v", 0) != 1 || url.isEmpty() || certPem.isEmpty() || caPem.isEmpty()) {
            throw new IllegalArgumentException("the link code is incomplete or from a newer server version");
        }
        X509Certificate cert;
        try {
            Pem.readCertificates(caPem).getFirst();
            cert = Pem.readCertificates(certPem).getFirst();
            Pem.readPrivateKey(certPem);
            target(url);
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IllegalArgumentException("the link code's certificates or address are not valid");
        }
        if (server.directory.issued(cert)) {
            throw new IllegalArgumentException("this link code was made on this server; use it on the other server");
        }
        String base = slug(name == null || name.isBlank() ? Json.str(lc, "server", "") : name);
        if (base.isEmpty()) {
            base = "link";
        }
        String linkName = base;
        for (int i = 2; links.has(linkName); i++) {
            linkName = base + "-" + i;
        }
        Path dir = server.dataDir.resolve("links");
        Files.createDirectories(dir);
        Path certFile = dir.resolve(linkName + ".pem");
        Path caFile = dir.resolve(linkName + "-ca.pem");
        org.jtak.util.PrivateFiles.write(certFile, certPem);
        Files.writeString(caFile, caPem);
        Map<String, Object> cfg = Json.map("name", linkName, "url", url, "enabled", true, "direction", "both",
                "groups", groups == null ? List.of() : new ArrayList<>(groups), "certFile", certFile.toString(),
                "trustFile", caFile.toString(), "noPresence", false, "created", Instant.now().toString());
        links.put(linkName, cfg);
        launch(cfg);
        LOG.info("server link " + linkName + " added from a link code for " + url);
        return Json.map("name", linkName, "url", url);
    }

    /** Removes a link we joined, or the link user and certificates of a server that joined us. */
    public boolean remove(String name) {
        Map<String, Object> cfg = links.get(name);
        if (cfg != null) {
            links.delete(name);
            Run r = running.remove(name);
            if (r != null) {
                stop(r);
            }
            deleteQuietly(Json.str(cfg, "certFile", ""));
            deleteQuietly(Json.str(cfg, "trustFile", ""));
            return true;
        }
        String user = name.toLowerCase(Locale.ROOT);
        if (!isLinkUser(user)) {
            return false;
        }
        invites.delete(user);
        for (Map<String, Object> c : server.directory.certificates()) {
            if (user.equalsIgnoreCase(Json.str(c, "user", ""))) {
                server.directory.revoke(Json.str(c, "serial", ""));
            }
        }
        for (Client c : server.broker.clients()) {
            if (c.identity() != null && user.equalsIgnoreCase(c.identity().name())) {
                c.close();
            }
        }
        server.directory.deleteUser(user);
        return true;
    }

    private static void deleteQuietly(String path) {
        try {
            if (!path.isEmpty()) {
                Files.deleteIfExists(Path.of(path));
            }
        } catch (IOException e) {
            LOG.log(Level.FINE, "could not delete " + path, e);
        }
    }

    /** Links we joined with their state, then servers that joined us with whether they are connected. */
    public List<Map<String, Object>> status() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> cfg : links.values()) {
            Run r = running.get(Json.str(cfg, "name", ""));
            Client c = r == null ? null : r.client;
            out.add(Json.map("name", Json.str(cfg, "name", ""), "url", Json.str(cfg, "url", ""), "role", "joined",
                    "direction", Json.str(cfg, "direction", "both"), "enabled", Json.bool(cfg, "enabled", true),
                    "state", r == null ? "stopped" : r.state, "error", r == null ? "" : r.error,
                    "since", r == null ? "" : r.since.toString(), "attempts", r == null ? 0 : r.attempts,
                    "sent", c == null ? 0 : c.sent.get(), "received", c == null ? 0 : c.received.get(),
                    "contacts", c == null ? 0 : c.relayed.size()));
        }
        for (Map<String, Object> inv : invites.values()) {
            String user = Json.str(inv, "user", "");
            Client live = null;
            for (Client c : server.broker.clients()) {
                if (c.relay && c.identity() != null && user.equalsIgnoreCase(c.identity().name())) {
                    live = c;
                }
            }
            out.add(Json.map("name", user, "url", live == null ? "" : live.remote, "role", "invited",
                    "direction", "both", "enabled", true, "state", live == null ? "waiting" : "connected", "error", "",
                    "since", live == null ? Json.str(inv, "created", "") : live.connected.toString(), "attempts", 0,
                    "sent", live == null ? 0 : live.sent.get(), "received", live == null ? 0 : live.received.get(),
                    "contacts", live == null ? 0 : live.relayed.size()));
        }
        return out;
    }

    private void launch(Map<String, Object> cfg) {
        Run r = new Run(cfg);
        Run old = running.put(Json.str(cfg, "name", ""), r);
        if (old != null) {
            stop(old);
        }
        Thread.ofVirtual().name("link-" + Json.str(cfg, "name", "")).start(() -> run(r));
    }

    private static void stop(Run r) {
        r.stop.set(true);
        Client c = r.client;
        if (c != null) {
            c.close();
        }
        closeSocket(r);
    }

    private static void closeSocket(Run r) {
        Socket s = r.socket;
        if (s != null) {
            try {
                s.close();
            } catch (IOException e) {
                LOG.log(Level.FINEST, "link socket close failed", e);
            }
        }
    }

    record Target(String scheme, String host, int port) {
    }

    static Target target(String url) {
        URI u = URI.create(url.strip());
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
        if (!List.of("tls", "ssl", "tcp", "stcp").contains(scheme) || u.getHost() == null) {
            throw new IllegalArgumentException("link addresses look like tls://host:8089 or tcp://host:8087");
        }
        boolean tls = scheme.equals("tls") || scheme.equals("ssl");
        int port = u.getPort();
        if (port <= 0) {
            port = tls ? org.jtak.Config.DEFAULT_TLS_PORT : org.jtak.Config.DEFAULT_TCP_PORT;
        }
        String host = u.getHost().startsWith("[") ? u.getHost().substring(1, u.getHost().length() - 1) : u.getHost();
        return new Target(tls ? "tls" : "tcp", host, port);
    }

    private SSLContext context(Map<String, Object> cfg) throws IOException, GeneralSecurityException {
        String certPem = Files.readString(Path.of(Json.str(cfg, "certFile", "")));
        List<X509Certificate> chain = Pem.readCertificates(certPem);
        PrivateKey key = Pem.readPrivateKey(certPem);
        List<X509Certificate> trust = Pem.readCertificates(Files.readString(Path.of(Json.str(cfg, "trustFile", ""))));
        return Tls.context(key, chain.toArray(new X509Certificate[0]), trust);
    }

    private Identity identity(Map<String, Object> cfg) {
        LinkedHashSet<String> g = new LinkedHashSet<>(Json.strings(cfg, "groups"));
        if (g.isEmpty()) {
            g.addAll(server.config().defaultGroups);
        }
        return new Identity("link:" + Json.str(cfg, "name", ""), false, g, g, "link");
    }

    private void run(Run r) {
        long backoff = 0;
        String name = Json.str(r.cfg, "name", "");
        while (!r.stop.get() && !closed.get()) {
            r.attempts++;
            try {
                session(r);
                if (!r.stop.get()) {
                    r.state = "retrying";
                    r.error = "the other server closed the connection";
                }
                backoff = 0;
            } catch (IOException | GeneralSecurityException | RuntimeException e) {
                if (r.state.equals("connected")) {
                    backoff = 0;
                }
                r.state = "retrying";
                r.error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                r.since = Instant.now();
                LOG.log(Level.FINE, "server link " + name + " failed", e);
            }
            closeSocket(r);
            backoff = Math.min(Math.max(MIN_BACKOFF_SECONDS, backoff * 2), MAX_BACKOFF_SECONDS);
            try {
                for (long waited = 0; waited < backoff * 10 && !r.stop.get() && !closed.get(); waited++) {
                    Thread.sleep(100);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        r.state = "stopped";
    }

    private void session(Run r) throws IOException, GeneralSecurityException {
        Target t = target(Json.str(r.cfg, "url", ""));
        Socket s = connect(r, t);
        s.setTcpNoDelay(true);
        s.setSoTimeout(LINK_READ_TIMEOUT_MS);
        OutputStream out = s.getOutputStream();
        Object writeLock = new Object();
        String direction = Json.str(r.cfg, "direction", "both");
        Client c = new Client("link", t.scheme() + "://" + t.host() + ":" + t.port(), identity(r.cfg), sink(s, out, writeLock, direction), server.config().queueLength);
        c.uid = "link:" + Json.str(r.cfg, "name", "");
        c.callsign = Json.str(r.cfg, "name", "");
        c.relay = true;
        c.flowKey = server.broker.flowKey();
        r.client = c;
        if (!server.broker.register(c)) {
            throw new IOException("the server is at its client limit");
        }
        r.state = "connected";
        r.error = "";
        r.since = Instant.now();
        LOG.info("server link " + c.callsign + " connected to " + c.remote);
        boolean presence = !Json.bool(r.cfg, "noPresence", false);
        Thread keepAlive = Thread.ofVirtual().start(() -> keepAlive(c, out, writeLock, presence));
        try {
            readEvents(s, c, direction);
        } finally {
            keepAlive.interrupt();
            c.close();
        }
    }

    private Socket connect(Run r, Target t) throws IOException, GeneralSecurityException {
        if (t.scheme().equals("tls")) {
            SSLSocket ss = (SSLSocket) context(r.cfg).getSocketFactory().createSocket();
            r.socket = ss;
            ss.connect(new InetSocketAddress(t.host(), t.port()), org.jtak.net.Ports.CONNECT_TIMEOUT_MS);
            ss.setEnabledProtocols(Tls.PROTOCOLS);
            javax.net.ssl.SSLParameters p = ss.getSSLParameters();
            p.setEndpointIdentificationAlgorithm("HTTPS");
            ss.setSSLParameters(p);
            ss.setSoTimeout(LINK_READ_TIMEOUT_MS);
            ss.startHandshake();
            return ss;
        }
        Socket s = new Socket();
        r.socket = s;
        s.connect(new InetSocketAddress(t.host(), t.port()), org.jtak.net.Ports.CONNECT_TIMEOUT_MS);
        return s;
    }

    private static Client.Sink sink(Socket s, OutputStream out, Object writeLock, String direction) {
        return new Client.Sink() {
            @Override
            public void write(byte[] data, boolean protobuf) throws IOException {
                if (direction.equals("in")) {
                    return;
                }
                synchronized (writeLock) {
                    out.write(data);
                }
            }

            @Override
            public void flush() throws IOException {
                synchronized (writeLock) {
                    out.flush();
                }
            }

            @Override
            public void close() {
                try {
                    s.close();
                } catch (IOException e) {
                    LOG.log(Level.FINEST, "link socket close failed", e);
                }
            }
        };
    }

    private void keepAlive(Client c, OutputStream out, Object writeLock, boolean presence) {
        try {
            for (long tick = 0; !c.isClosed(); tick++) {
                if (tick % 60 == 0 && presence) {
                    writeRaw(out, writeLock, presence().toXmlString());
                }
                if (tick % PING_EVERY_SECONDS == PING_OFFSET_SECONDS) {
                    CotEvent ping = CotEvent.create(c.uid + "-ping", "t-x-c-t", CotEvent.CONTROL_STALE_SECONDS);
                    ping.how = "h-g-i-g-o";
                    writeRaw(out, writeLock, ping.toXmlString());
                }
                Thread.sleep(1000);
            }
        } catch (IOException e) {
            c.close();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void readEvents(Socket s, Client c, String direction) throws IOException {
        StreamReader reader = new StreamReader(s.getInputStream(), server.config().maxMessageBytes);
        while (!c.isClosed()) {
            StreamReader.Frame f = reader.next();
            if (f == null) {
                return;
            }
            CotEvent e;
            try {
                e = f.protobuf() ? TakProto.decode(f.data()).event() : CotEvent.parse(f.data());
            } catch (RuntimeException ex) {
                // An event that does not parse is skipped and the link stays open.
                continue;
            }
            if (e == null || direction.equals("out") || e.type.startsWith("t-x-")) {
                c.received.incrementAndGet();
                c.lastSeen = Instant.now();
                continue;
            }
            server.broker.receiveFederated(c, e, c.identity().inGroups(), 1, false);
        }
    }

    private static void writeRaw(OutputStream out, Object lock, String xml) throws IOException {
        synchronized (lock) {
            out.write(xml.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    private CotEvent presence() {
        org.jtak.Config cfg = server.config();
        CotEvent e = CotEvent.create("JTAK-" + cfg.nodeId, "a-f-G-U-C", 180);
        e.how = "h-g-i-g-o";
        e.detail.add("takv").attr("device", "server").attr("platform", "JTAK Server").attr("os", "JTAK Server")
                .attr("version", server.version);
        e.detail.add("contact").attr("callsign", cfg.name).attr("endpoint", "*:-1:stcp");
        e.detail.add("__group").attr("name", "White").attr("role", "HQ");
        return e;
    }

    public void close() {
        closed.set(true);
        for (Run r : running.values()) {
            stop(r);
        }
    }
}
