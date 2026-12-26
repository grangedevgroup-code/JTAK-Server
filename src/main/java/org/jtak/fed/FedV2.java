package org.jtak.fed;

import org.jtak.Server;
import org.jtak.http2.Grpc;
import org.jtak.http2.Hpack;
import org.jtak.http2.Http2;
import org.jtak.net.ConnectionThreads;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.jtak.util.Closing;
import org.jtak.util.Failures;
import org.jtak.util.Interruptible;
import org.jtak.util.Json;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Serves federation protocol version 2 over gRPC and runs outgoing v2 links. */
final class FedV2 {
    // An event waits briefly for the federate's stream, and never longer than shortly after the call opened.
    private static final long EVENT_WAIT_MS = 10_000;
    private static final long CALL_SETUP_MS = 30_000;
    private static final int READ_TIMEOUT_MS = 20_000;

    private static final int CALL_TIMEOUT_SECONDS = 20;
    // Seconds between health checks, well under the fifteen seconds a federate waits before it drops the link.
    private static final int HEALTH_CHECK_MS = 3000;
    private static final Logger LOG = Logger.getLogger(FedV2.class.getName());
    static final String SERVICE = "/com.atakmap.FederatedChannel/";
    private static final int MAX_MESSAGE_BYTES = 8 << 20;
    private static final long LINGER_MS = 5_000;
    private static final int ROL_PENDING = 1000;

    private final Federation fed;
    private final Server server;
    private final Map<String, Inbound> inbound = new HashMap<>();
    volatile long lingerMillis = LINGER_MS;
    private final FedTokens tokens;
    private final Listener main = new Listener(false);
    private final Listener tokenPort = new Listener(true);

    FedV2(Federation fed, Server server, FedTokens tokens) {
        this.fed = fed;
        this.server = server;
        this.tokens = tokens;
    }

    /** A listening port for certificate sign-in, or for token sign-in where a client certificate is optional. */
    private final class Listener {
        final boolean token;
        volatile ServerSocket socket;
        volatile int port = -1;

        Listener(boolean token) {
            this.token = token;
        }

        void apply(int want) {
            if (want == port) {
                return;
            }
            close();
            if (want <= 0) {
                return;
            }
            try {
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                org.jtak.net.Ports.bind(ss, new InetSocketAddress(server.config().bind, want), 64, "federation v2");
                socket = ss;
                port = want;
                Thread.ofVirtual().name("federation-v2-accept").start(() -> accept(ss, token));
                LOG.info((token ? "federation token port" : "federation v2") + " listening on port " + ss.getLocalPort());
            } catch (IOException e) {
                LOG.log(Level.WARNING, "could not open federation port " + want, e);
            }
        }

        int bound() {
            ServerSocket l = socket;
            return l == null ? -1 : l.getLocalPort();
        }

        void close() {
            ServerSocket l = socket;
            socket = null;
            port = -1;
            if (l != null) {
                Closing.quietly(() -> server.guard.stop(l));
            }
        }
    }

    /** One inbound federate, shared by all the calls it has open. */
    final class Inbound implements Federation.Out {
        final String key;
        final long created = System.currentTimeMillis();
        long eventWaitMillis = EVENT_WAIT_MS;
        Federation.Session session;
        int refs;
        long generation;
        final CompletableFuture<Void> closed = new CompletableFuture<>();
        private Grpc.ServerCall events;
        private Grpc.ServerCall rolCall;
        private final List<byte[]> rolPending = new ArrayList<>();
        private final Set<Grpc.ServerCall> calls = ConcurrentHashMap.newKeySet();

        Inbound(String key) {
            this.key = key;
        }

        void began(Grpc.ServerCall c) {
            calls.add(c);
            if (closed.isDone()) {
                c.stopReceiving();
            }
        }

        /** Opens the ROL stream to this federate and sends what waited for it. */
        void rolStream(Grpc.ServerCall c) {
            // Held while sending, so that a new message never overtakes one that waited.
            synchronized (rolPending) {
                rolCall = c;
                List<byte[]> waiting = new ArrayList<>(rolPending);
                rolPending.clear();
                waiting.forEach(this::rol);
            }
        }

        void dropRol(Grpc.ServerCall c) {
            synchronized (rolPending) {
                if (rolCall == c) {
                    rolCall = null;
                }
            }
        }

        @Override
        public void rol(byte[] encoded) {
            synchronized (rolPending) {
                if (rolCall != null) {
                    sendRol(rolCall, encoded);
                } else if (rolPending.size() < ROL_PENDING) {
                    rolPending.add(encoded);
                } else {
                    LOG.fine("ROL queue for federate " + key + " is full, message dropped");
                }
            }
        }

        private void sendRol(Grpc.ServerCall c, byte[] m) {
            try {
                c.send(m);
            } catch (IOException e) {
                dropRol(c);
                LOG.log(Level.FINE, "ROL stream to federate " + key + " ended", e);
            }
        }

        synchronized void events(Grpc.ServerCall c) {
            events = c;
            notifyAll();
        }

        synchronized void dropEvents(Grpc.ServerCall c) {
            if (events == c) {
                events = null;
            }
        }

        @Override
        public void event(byte[] encoded) throws IOException {
            Grpc.ServerCall c;
            synchronized (this) {
                long until = Math.min(System.currentTimeMillis() + eventWaitMillis, created + CALL_SETUP_MS);
                while (events == null && !closed.isDone() && System.currentTimeMillis() < until) {
                    Interruptible.call(() -> {
                        wait(1000);
                        return null;
                    });
                }
                c = events;
            }
            if (c == null) {
                LOG.fine("no event stream open to federate " + key + ", message dropped");
                return;
            }
            try {
                c.send(encoded);
            } catch (IOException e) {
                dropEvents(c);
                LOG.log(Level.FINE, "event stream to federate " + key + " ended", e);
            }
        }

        @Override
        public void flush() {
            LOG.finest("v2 events are flushed as they are sent");
        }

        @Override
        public void close() {
            synchronized (FedV2.this.inbound) {
                FedV2.this.inbound.remove(key, this);
            }
            closed.complete(null);
            calls.forEach(Grpc.ServerCall::stopReceiving);
            synchronized (this) {
                notifyAll();
            }
        }
    }

    // Listener.

    synchronized void apply(boolean on, int port, boolean tokenOn, int tokenPortNumber) {
        main.apply(on ? port : -1);
        tokenPort.apply(on && tokenOn ? tokenPortNumber : -1);
    }

    int port() {
        return main.bound();
    }

    int tokenPort() {
        return tokenPort.bound();
    }

    synchronized void close() {
        main.close();
        tokenPort.close();
        List<Inbound> all;
        synchronized (inbound) {
            all = new ArrayList<>(inbound.values());
        }
        for (Inbound in : all) {
            in.session.client.close();
            in.close();
        }
    }

    private void accept(ServerSocket ss, boolean token) {
        server.guard.accept(ss, "federation v2 port " + ss.getLocalPort(), ConnectionThreads.named("federate-v2-in"),
                s -> connection(s, token));
    }

    private static void alpn(SSLSocket s) {
        SSLParameters p = s.getSSLParameters();
        p.setApplicationProtocols(new String[] {"h2"});
        p.setProtocols(org.jtak.net.Tls.PROTOCOLS);
        s.setSSLParameters(p);
    }

    private void connection(Socket s, boolean token) {
        String remote = org.jtak.util.Hosts.remoteOf(s);
        try {
            s.setSoTimeout(READ_TIMEOUT_MS);
            SSLSocket tls =
                    (SSLSocket)
                            fed.context()
                                    .getSocketFactory()
                                    .createSocket(
                                            s,
                                            s.getInetAddress().getHostAddress(),
                                            s.getPort(),
                                            true);
            tls.setUseClientMode(false);
            if (token) {
                tls.setWantClientAuth(true);
            } else {
                tls.setNeedClientAuth(true);
            }
            alpn(tls);
            tls.startHandshake();
            server.guard.ready(s);
            tls.setSoTimeout(0);
            Certificate[] chain = peerChain(tls);
            if (chain != null && !fed.mayFederate((X509Certificate) chain[0], s)) {
                Closing.quietly(tls);
                return;
            }
            if (chain != null) {
                server.guard.signedIn(s);
            }
            Http2.serve(tls, stream -> {
                try (Grpc.ServerCall call = new Grpc.ServerCall(stream, MAX_MESSAGE_BYTES)) {
                    if (chain != null) {
                        call.signedIn();
                    }
                    call(call, chain, remote, token, () -> {
                        server.guard.signedIn(s);
                        call.signedIn();
                    });
                }
            });
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            LOG.log(Level.INFO, "federation v2 connection from " + remote + " failed: " + Failures.reason(e));
            Closing.quietly(s);
        }
    }

    private static Certificate[] peerChain(SSLSocket s) {
        try {
            return s.getSession().getPeerCertificates();
        } catch (javax.net.ssl.SSLPeerUnverifiedException e) {
            return null;
        }
    }

    private FigProto.Identity own(int type) {
        return new FigProto.Identity(server.config().name, server.config().nodeId, "", type, server.config().nodeId);
    }

    private byte[] subscription(int type) {
        return FigProto.encodeSubscription(own(type), server.version);
    }

    private Inbound acquire(Certificate[] chain, String remote) {
        X509Certificate peer = (X509Certificate) chain[0];
        String fp = FedConfig.norm(CertAuthority.fingerprint(peer));
        return acquire(fp, fp, Federation.nameOf(peer), fed.caFingerprint(chain), peer, remote, fed.accessIn(chain));
    }

    private Inbound acquire(String key, String fp, String name, String caFp, X509Certificate peer, String remote,
            Federation.Access access) {
        synchronized (inbound) {
            Inbound in = inbound.get(key);
            if (in != null) {
                in.refs++;
                in.generation++;
                in.session.access = access;
                return in;
            }
            Federation.Policy p = fed.policies.policy(fed.config.snapshot(), fp, name, caFp, List.of());
            if (p.disabled() || !Json.bool(fed.config.snapshot(), "enabled", false)
                    || fed.hub().denies(new FedHub.Peer(name, fp, FedConfig.norm(caFp), access.tokenGroup()))) {
                return null;
            }
            in = new Inbound(key);
            in.refs = 1;
            Federation.Session ses = fed.attach(p, "INBOUND", null, peer, remote, "v2", access, in);
            if (ses == null) {
                return null;
            }
            in.session = ses;
            inbound.put(key, in);
            return in;
        }
    }

    private void release(Inbound in) {
        long gen;
        synchronized (inbound) {
            in.refs--;
            if (in.refs > 0) {
                return;
            }
            gen = in.generation;
        }
        Thread.ofVirtual().start(() -> {
            Interruptible.pause(lingerMillis);
            synchronized (inbound) {
                if (in.generation != gen) {
                    return;
                }
            }
            in.session.client.close();
            LOG.info("federate disconnected name=" + in.session.policy.name() + " version=v2");
        });
    }

    /** Runs one FederatedChannel call from an inbound federate. */
    private void call(Grpc.ServerCall c, Certificate[] chain, String remote, boolean tokenListener, Runnable onSignedIn) throws IOException {
        String path = c.path();
        if (path == null || !path.startsWith(SERVICE)) {
            c.finish(Grpc.UNIMPLEMENTED, "unknown service " + path);
            return;
        }
        String method = path.substring(SERVICE.length());
        switch (method) {
            case "getIdentity" -> {
                c.recv();
                c.send(FigProto.encodeIdentity(own(FigProto.TAK_SERVER)));
                c.finish(Grpc.OK, null);
                return;
            }
            case "Getx509Identity" -> {
                c.recv();
                c.send(FigProto.encodeBlob(new FigProto.Blob(1, Pem.der(server.serverCert()), "")));
                c.finish(Grpc.OK, null);
                return;
            }
            case "GetAuthTokenByX509" -> {
                issueToken(c, chain);
                return;
            }
            default -> {
            }
        }
        String bearer = bearer(c.header("authorization"));
        Inbound in;
        if (tokenListener && !bearer.isEmpty()) {
            Map<String, Object> claims = tokens.verify(bearer);
            if (claims == null) {
                c.finish(Grpc.UNAUTHENTICATED, "the token is not valid");
                return;
            }
            String grp = Json.str(claims, "grp", "");
            if (!isAllowed(claims)) {
                c.finish(Grpc.PERMISSION_DENIED, grp.isEmpty() ? "the token is valid but its federate is not allowed to use tokens"
                        : "this federation hub token has been revoked or has expired");
                return;
            }
            onSignedIn.run();
            String fp = Json.str(claims, "fingerprint", "");
            in = acquire("token:" + (fp.isEmpty() ? Json.str(claims, "jti", "") : fp), fp, Json.str(claims, "name", ""),
                    Json.str(claims, "caFingerprint", ""), null, remote,
                    new Federation.Access(grp, () -> isAllowed(tokens.verify(bearer))));
        } else if (chain == null) {
            c.finish(Grpc.UNAUTHENTICATED, "a client certificate or federation token is required");
            return;
        } else {
            in = acquire(chain, remote);
        }
        if (in == null) {
            c.finish(Grpc.PERMISSION_DENIED, "this federate is disabled or not allowed in");
            return;
        }
        in.began(c);
        try {
            serveMethod(method, c, in);
        } catch (Grpc.Status e) {
            c.finish(e);
        } finally {
            in.calls.remove(c);
            release(in);
        }
    }

    /** Whether the claims of a token that this server signed still let its holder in. */
    private boolean isAllowed(Map<String, Object> claims) {
        return claims != null && (fed.hub().tokenAllowed(claims)
                || Json.str(claims, "grp", "").isEmpty() && FedTokens.allowed(fed.config.snapshot(), claims));
    }

    private static String bearer(String h) {
        if (h != null && h.length() > 7 && h.regionMatches(true, 0, "bearer ", 0, 7)) {
            return h.substring(7).strip();
        }
        return "";
    }

    /** Answers GetAuthTokenByX509 for a federate whose CA allows token sign-in. */
    private void issueToken(Grpc.ServerCall c, Certificate[] chain) throws IOException {
        byte[] m = c.recv();
        FigProto.Blob blob = m == null ? null : FigProto.decodeBlob(m);
        if (blob == null || blob.data().length == 0) {
            c.finish(Grpc.INVALID_ARGUMENT, "send the federate certificate");
            return;
        }
        byte[] presented = chain == null ? null : Pem.der(chain[0]);
        if (presented == null || !java.util.Arrays.equals(presented, blob.data())) {
            c.finish(Grpc.UNAUTHENTICATED, "present the same certificate on the TLS connection");
            return;
        }
        X509Certificate cert = (X509Certificate) chain[0];
        String caFp = fed.caFingerprint(chain);
        Map<String, Object> cfg = fed.config.snapshot();
        Map<String, Object> ca = FedConfig.federateCa(cfg, caFp);
        if (ca == null || !Json.bool(ca, "allowTokenAuth", false)) {
            c.finish(Grpc.PERMISSION_DENIED, "token authentication is not enabled for this certificate authority");
            return;
        }
        long days = Json.num(ca, "tokenAuthDays", 0);
        long exp =
                days > 0
                        ? java.time.Instant.now().getEpochSecond()
                                + days * java.time.Duration.ofDays(1).toSeconds()
                        : 0;
        String name = Federation.nameOf(cert);
        String token = tokens.sign(name, FedConfig.norm(CertAuthority.fingerprint(cert)), caFp, exp);
        LOG.info("federation token issued to " + name);
        c.send(FigProto.encodeToken(token));
        c.finish(Grpc.OK, null);
    }

    /** Keeps the node id a federate gives in its subscription, so programs are not sent back to it. */
    private static void noteNode(Federation.Session ses, byte[] sub) {
        if (sub == null || sub.length == 0) {
            return;
        }
        try {
            String node = FigProto.decodeSubscription(sub).identity().serverId();
            if (!node.isEmpty()) {
                ses.node = node;
            }
        } catch (RuntimeException e) {
            LOG.finest("subscription without an identity");
        }
    }

    private void waitEnd(Grpc.ServerCall c, Inbound in) {
        CompletableFuture.anyOf(c.canceled(), in.closed).join();
    }

    private static void finish(Grpc.ServerCall c, Inbound in) {
        if (in.closed.isDone()) {
            c.finish(Grpc.UNAVAILABLE, "federate closed");
        } else {
            c.finish(Grpc.OK, null);
        }
    }

    /** Hands over every message of a call and answers it, or stops as soon as the federate loses its access. */
    static void takeAll(Grpc.ServerCall c, Inbound in, Consumer<byte[]> taken, byte[] reply) throws IOException {
        for (byte[] m; (m = c.recv()) != null && !in.closed.isDone(); ) {
            taken.accept(m);
        }
        if (!in.closed.isDone()) {
            c.send(reply);
        }
        finish(c, in);
    }

    private void serveMethod(String method, Grpc.ServerCall c, Inbound in) throws IOException {
        Federation.Session ses = in.session;
        switch (method) {
            case "HealthCheck" -> {
                c.recv();
                c.send(FigProto.encodeHealth(FigProto.SERVING));
                c.finish(Grpc.OK, null);
            }
            case "SendOneEvent" -> {
                byte[] m = c.recv();
                if (m != null) {
                    fed.receive(ses, m);
                }
                c.send(new byte[0]);
                c.finish(Grpc.OK, null);
            }
            case "ServerEventStream" -> {
                takeAll(c, in, m -> fed.receive(ses, m), subscription(FigProto.TAK_SERVER));
            }
            case "ClientEventStream" -> {
                noteNode(ses, c.recv());
                in.events(c);
                waitEnd(c, in);
                in.dropEvents(c);
                finish(c, in);
            }
            case "ServerFederateGroupsStream" -> {
                c.recv();
                c.send(FigProto.encodeGroupsServing());
                c.send(FigProto.encodeGroups(ses.policy.out()));
                waitEnd(c, in);
                finish(c, in);
            }
            case "ClientFederateGroupsStream" -> {
                takeAll(c, in, m -> fed.remoteGroups(ses, FigProto.decodeGroups(m)), subscription(FigProto.TAK_SERVER));
            }
            case "ClientROLStream" -> {
                noteNode(ses, c.recv());
                in.rolStream(c);
                fed.rol.snapshot(ses);
                waitEnd(c, in);
                in.dropRol(c);
                finish(c, in);
            }
            case "ServerROLStream" -> {
                takeAll(c, in, m -> fed.rol.receive(ses, m), subscription(FigProto.TAK_SERVER));
            }
            case "BinaryMessageStream" -> {
                takeAll(c, in, m -> LOG.finest("binary message from a federate ignored"), new byte[0]);
            }
            case "SendOneBlob" -> {
                c.recv();
                c.send(new byte[0]);
                c.finish(Grpc.OK, null);
            }
            default -> c.finish(Grpc.UNIMPLEMENTED, "unknown method " + method);
        }
    }

    // Outgoing links.

    /** Connects an outgoing link over federation v2 and returns when the connection ends. */
    void connect(Federation.Link l, Map<String, Object> o) throws IOException, GeneralSecurityException {
        String host = Json.str(o, "address", "");
        int port = (int) Json.num(o, "port", FedConfig.DEFAULT_V2_PORT);
        String token = Json.str(o, "token", "");
        javax.net.ssl.SSLContext ctx = token.isEmpty() || token.equals("auto") ? fed.context() : fed.trustContext();
        SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket();
        l.use(s);
        s.connect(new InetSocketAddress(host, port), org.jtak.net.Ports.CONNECT_TIMEOUT_MS);
        s.setSoTimeout(READ_TIMEOUT_MS);
        alpn(s);
        s.startHandshake();
        if (!"h2".equals(s.getApplicationProtocol())) {
            throw new IOException("the federate did not offer HTTP/2, so it is not a federation v2 port");
        }
        s.setSoTimeout(0);
        Certificate[] chain = s.getSession().getPeerCertificates();
        String authority = org.jtak.util.Hosts.forUrl(host) + ":" + port;
        Http2 conn = Http2.client(s);
        try {
            run(l, o, conn, authority, chain);
        } finally {
            conn.close();
        }
    }

    private void run(Federation.Link l, Map<String, Object> o, Http2 conn, String authority, Certificate[] chain) throws IOException {
        List<Hpack.Field> auth = new ArrayList<>();
        String token = Json.str(o, "token", "");
        if (token.equals("auto")) {
            byte[] r = Grpc.unary(conn, authority, SERVICE + "GetAuthTokenByX509", List.of(),
                    FigProto.encodeBlob(new FigProto.Blob(1, Pem.der(server.serverCert()), "")), MAX_MESSAGE_BYTES, CALL_TIMEOUT_SECONDS);
            token = FigProto.decodeToken(r);
            if (token.isEmpty()) {
                throw new IOException("the federate returned an empty token");
            }
        }
        if (!token.isEmpty()) {
            auth.add(new Hpack.Field("authorization", "Bearer " + token));
        }
        List<String> shared = fed.linkPolicy(l, chain).out();
        byte[] sub = subscription(FigProto.TAK_CLIENT);
        CompletableFuture<String> failed = new CompletableFuture<>();
        List<Grpc.ClientCall> calls = new ArrayList<>();
        try {
            Grpc.ClientCall groupsIn = subscribe(conn, authority, "ServerFederateGroupsStream", auth, sub, calls);
            Grpc.ClientCall groupsOut = open(conn, authority, "ClientFederateGroupsStream", auth, calls);
            groupsOut.send(FigProto.encodeGroups(shared));
            Grpc.ClientCall eventsIn = subscribe(conn, authority, "ClientEventStream", auth, sub, calls);
            Grpc.ClientCall rolIn = subscribe(conn, authority, "ClientROLStream", auth, sub, calls);
            Grpc.ClientCall eventsOut = open(conn, authority, "ServerEventStream", auth, calls);
            Grpc.ClientCall rolOut = open(conn, authority, "ServerROLStream", auth, calls);
            Federation.Out out = new Federation.Out() {
                @Override
                public void event(byte[] encoded) throws IOException {
                    eventsOut.send(encoded);
                }

                @Override
                public void flush() {
                    LOG.finest("v2 events are flushed as they are sent");
                }

                @Override
                public void close() {
                    conn.close();
                }

                @Override
                public void rol(byte[] encoded) throws IOException {
                    synchronized (rolOut) {
                        rolOut.send(encoded);
                    }
                }
            };
            Federation.Session ses = fed.attachLinked(l, chain, authority, "v2", out);
            l.state = "CONNECTED";
            l.error = "";
            try {
                reader(groupsIn, "ServerFederateGroupsStream", failed, m -> fed.remoteGroups(ses, FigProto.decodeGroups(m)));
                reader(eventsIn, "ClientEventStream", failed, m -> fed.receive(ses, m));
                reader(rolIn, "ClientROLStream", failed, m -> fed.rol.receive(ses, m));
                fed.rol.snapshot(ses);
                Thread.ofVirtual().name("federation-v2-health-" + l.name).start(() -> healthLoop(conn, authority, auth, failed));
                conn.closedFuture().thenRun(() -> failed.complete("the federate closed the connection"));
                ses.client.onClose(() -> failed.complete("the link closed"));
                String why = failed.join();
                if (!l.isStopped()) {
                    throw new IOException(why);
                }
            } finally {
                ses.client.close();
            }
        } finally {
            for (Grpc.ClientCall c : calls) {
                c.close();
            }
        }
    }

    private static Grpc.ClientCall open(Http2 conn, String authority, String method, List<Hpack.Field> auth,
            List<Grpc.ClientCall> calls) throws IOException {
        Grpc.ClientCall c = Grpc.ClientCall.open(conn, authority, SERVICE + method, auth, MAX_MESSAGE_BYTES);
        calls.add(c);
        return c;
    }

    private static Grpc.ClientCall subscribe(
            Http2 conn,
            String authority,
            String method,
            List<Hpack.Field> auth,
            byte[] sub,
            List<Grpc.ClientCall> calls)
            throws IOException {
        Grpc.ClientCall c = open(conn, authority, method, auth, calls);
        c.send(sub);
        c.closeSend();
        return c;
    }

    private interface Handler {
        void accept(byte[] m) throws IOException;
    }

    private static void reader(Grpc.ClientCall c, String method, CompletableFuture<String> failed, Handler h) {
        Thread.ofVirtual().name("federation-v2-" + method).start(() -> {
            try {
                for (byte[] m; (m = c.recv()) != null; ) {
                    h.accept(m);
                }
                failed.complete(method + " ended");
            } catch (IOException | RuntimeException e) {
                failed.complete(method + " failed: " + Failures.reason(e));
            }
        });
    }

    static void healthLoop(
            Http2 conn,
            String authority,
            List<Hpack.Field> auth,
            CompletableFuture<String> failed) {
        while (Interruptible.pause(HEALTH_CHECK_MS) && !failed.isDone()) {
            try {
                byte[] r =
                        Grpc.firstResponse(
                                conn,
                                authority,
                                SERVICE + "HealthCheck",
                                auth,
                                FigProto.encodeHealth(FigProto.SERVING),
                                MAX_MESSAGE_BYTES,
                                CALL_TIMEOUT_SECONDS);
                if (FigProto.decodeHealth(r) != FigProto.SERVING) {
                    failed.complete("the federate reports it is not serving");
                }
            } catch (IOException | RuntimeException e) {
                failed.complete("health check failed: " + Failures.reason(e));
            }
        }
    }

}
