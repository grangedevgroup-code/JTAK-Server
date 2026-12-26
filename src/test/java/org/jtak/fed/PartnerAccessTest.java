package org.jtak.fed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;

import org.jtak.Server;
import org.jtak.TestPorts;
import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.cot.CotEvent;
import org.jtak.http2.Grpc;
import org.jtak.http2.Http2;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.jtak.util.Digests;
import org.jtak.util.Json;
import org.jtak.util.KeptLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Partner servers that connect under difficulties, lose their access while connected, or claim more than they were given. */
class PartnerAccessTest {
    private static final int WAIT_MS = 12_000;
    private static final int MAX_MESSAGE = 1 << 20;
    private static final int KEY_BITS = 2048;
    private static final int TOKEN_SECONDS = 2;
    private static final int MISSION_QUEUE = 1000;
    private static final int FULL_QUEUE = 100;
    // The start of an encrypted TLS record whose last byte is the length of what follows.
    private static final byte[] FORGED_RECORD = {0x17, 3, 3, 0, 32};
    private static final String EVENTS = "/com.atakmap.FederatedChannel/ClientEventStream";

    private Server server;
    private KeptLog log;
    private CertAuthority plain;
    private CertAuthority trusted;
    private int v1;
    private int v2;
    private int tokenPort;

    @BeforeEach
    void start() throws Exception {
        server = FederatePeerTest.quiet("Hotel");
        log = new KeptLog(Federation.class);
        plain = CertAuthority.loadOrCreate(Files.createTempDirectory("jtak-plain"), "Plain CA", "Plain", KEY_BITS);
        trusted = CertAuthority.loadOrCreate(Files.createTempDirectory("jtak-trusted"), "Trusted CA", "Trusted", KEY_BITS);
        v1 = TestPorts.free();
        v2 = TestPorts.free();
        tokenPort = TestPorts.free();
        change(x -> {
            x.put("enabled", true);
            x.put("v1Port", v1);
            x.put("v2Port", v2);
            x.put("tokenAuth", Json.map("enabled", true, "port", tokenPort));
            FedConfig.list(x, "trustedCAs").add(Pem.certificate(plain.cert()));
            FedConfig.list(x, "trustedCAs").add(Pem.certificate(trusted.cert()));
            FedConfig.list(x, "federateCAs").add(Json.map("fingerprint", print(plain.cert()), "inboundGroups", List.of("Plain")));
            FedConfig.list(x, "federateCAs").add(Json.map("fingerprint", print(trusted.cert()), "inboundGroups", List.of("Secret"), "allowTokenAuth", true));
        });
    }

    @AfterEach
    void stop() {
        server.close();
        log.close();
    }

    private void change(java.util.function.Consumer<Map<String, Object>> edit) throws IOException {
        server.federation.config.update(edit);
        server.federation.apply();
    }

    private static String print(X509Certificate cert) {
        return FedConfig.norm(CertAuthority.fingerprint(cert));
    }

    private static void await(BooleanSupplier ok, String what) throws InterruptedException {
        long until = System.currentTimeMillis() + WAIT_MS;
        while (!ok.getAsBoolean()) {
            assertTrue(System.currentTimeMillis() < until, what);
            Thread.sleep(20);
        }
    }

    private SSLSocket connect(int port, CertAuthority.Issued cert, X509Certificate... more) throws Exception {
        List<X509Certificate> chain = new ArrayList<>(List.of(cert.cert()));
        chain.addAll(List.of(more));
        SSLContext context = Tls.context(cert.key(), chain.toArray(X509Certificate[]::new), List.of(server.ca.cert()));
        SSLSocket s = (SSLSocket) context.getSocketFactory().createSocket(InetAddress.getLoopbackAddress(), port);
        SSLParameters p = s.getSSLParameters();
        p.setApplicationProtocols(port == v1 ? new String[0] : new String[] {"h2"});
        s.setSSLParameters(p);
        s.setSoTimeout(WAIT_MS);
        s.startHandshake();
        return s;
    }

    private static CertAuthority.Issued issue(CertAuthority ca, String name) throws Exception {
        return ca.issueServer(name, List.of("127.0.0.1"), Duration.ofDays(1));
    }

    /** The one partner that is connected, once the server has finished letting it in. */
    private Federation.Session onlySession() throws InterruptedException {
        await(() -> server.federation.sessionsList().size() == 1, "the partner is not connected");
        Federation.Session session = server.federation.sessionsList().getFirst();
        await(() -> log.has("remote=" + session.client.remote), "the partner was not let in");
        return session;
    }

    private void nobodyLeft(String why) throws InterruptedException {
        await(() -> server.federation.sessionsList().isEmpty(), why);
    }

    /** An open event stream of a partner on the newer protocol. */
    private Grpc.ClientCall events(Http2 h, String token) throws IOException {
        Grpc.ClientCall call = Grpc.ClientCall.open(h, "x", EVENTS, token.isEmpty() ? List.of() : Http2.fields("authorization", "Bearer " + token), MAX_MESSAGE);
        call.send(new byte[0]);
        return call;
    }

    /** Certificates that a partner adds to its own prove nothing about who let it in. */
    @Test
    void anAddedCertificateGivesNoOtherAuthority() throws Exception {
        CertAuthority.Issued cert = issue(plain, "unit");
        try (SSLSocket s = connect(v1, cert, trusted.cert())) {
            Federation.Session old = onlySession();
            assertEquals(List.of("Plain"), old.policy.in(), "the older protocol took an added certificate as the authority of " + s);
        }
        nobodyLeft("the partner did not leave");
        try (Http2 h = Http2.client(connect(v2, cert, trusted.cert()))) {
            Grpc.ClientCall events = events(h, "");
            try (events) {
                assertEquals(List.of("Plain"), onlySession().policy.in(), "the newer protocol took an added certificate as the authority");
            }
        }
    }

    @Test
    void aPartnerThatLosesItsAccessIsDisconnected() throws Exception {
        change(x -> FedConfig.list(x, "federates").add(Json.map("id", "token:Unit", "name", "Unit", "tokenFederate", true)));
        CertAuthority.Issued cert = issue(plain, "unit");
        String entry = server.federation.tokens().sign("Unit", "", "", 0);
        try (Http2 h = Http2.client(connect(tokenPort, cert)); Grpc.ClientCall events = events(h, entry)) {
            onlySession();
            change(x -> FedConfig.list(x, "federates").clear());
            nobodyLeft("a token whose entry was deleted kept its connection");
            assertEquals(Grpc.UNAVAILABLE, assertThrows(Grpc.Status.class, events::recv).code);
        }
        String byAuthority = server.federation.tokens().sign("Unit", "ab12", print(trusted.cert()), 0);
        try (Http2 h = Http2.client(connect(tokenPort, cert)); Grpc.ClientCall events = events(h, byAuthority)) {
            onlySession();
            change(x -> Json.objects(x, "federateCAs").forEach(ca -> ca.put("allowTokenAuth", false)));
            nobodyLeft("a token kept its connection after its authority lost the right to use tokens");
            assertEquals(Grpc.UNAVAILABLE, assertThrows(Grpc.Status.class, events::recv).code);
        }
    }

    @Test
    void anExpiredTokenEndsItsConnection() throws Exception {
        CertAuthority.Issued cert = issue(plain, "unit");
        String token = server.federation.tokens().sign("Unit", "ab12", print(trusted.cert()), Instant.now().getEpochSecond() + TOKEN_SECONDS);
        try (Http2 h = Http2.client(connect(tokenPort, cert)); Grpc.ClientCall events = events(h, token)) {
            onlySession();
            nobodyLeft("an expired token kept its connection");
            assertEquals(Grpc.UNAVAILABLE, assertThrows(Grpc.Status.class, events::recv).code);
        }
    }

    private static byte[] position(String uid) {
        FedProto.Event f = new FedProto.Event();
        f.event = CotEvent.create(uid, "a-f-G", 60);
        f.groups.add("Plain");
        return FedProto.encode(f);
    }

    /** The stream a partner sends on must end with its access, not only the one it listens to. */
    @Test
    void nothingMoreIsTakenFromAPartnerWithoutAccess() throws Exception {
        CertAuthority.Issued cert = issue(plain, "unit");
        try (Http2 h = Http2.client(connect(v2, cert));
                Grpc.ClientCall sending = Grpc.ClientCall.open(h, "x", "/com.atakmap.FederatedChannel/ServerEventStream", List.of(), MAX_MESSAGE)) {
            sending.send(position("BEFORE"));
            await(() -> server.history.latest("BEFORE") != null, "a position from a partner did not arrive");
            change(x -> FedConfig.list(x, "federates").add(Json.map("id", print(cert.cert()), "name", "unit", "disabled", true)));
            nobodyLeft("a disabled partner kept its connection");
            sending.send(position("AFTER"));
            assertEquals(Grpc.UNAVAILABLE, assertThrows(Grpc.Status.class, sending::recv).code);
            assertEquals(Grpc.PERMISSION_DENIED, assertThrows(Grpc.Status.class, () -> events(h, "").recv()).code);
            assertNull(server.history.latest("AFTER"), "a position arrived from a partner without access");
        }
    }

    @Test
    void aDeletedAuthorityDisconnectsItsPartners() throws Exception {
        CertAuthority.Issued cert = issue(plain, "unit");
        try (SSLSocket s = connect(v1, cert)) {
            onlySession();
            change(x -> FedConfig.list(x, "trustedCAs").removeFirst());
            nobodyLeft("a partner of a deleted authority kept its connection to " + s);
        }
    }

    /** A certificate of this server that an administrator set up as a partner. */
    @Test
    void aPartnerWithOurOwnCertificateLosesAccessWithIt() throws Exception {
        CertAuthority.Issued cert = server.ca.issueClient("ally", Duration.ofDays(1));
        server.directory.recordCert(cert.cert(), "ally", "", "test");
        Map<String, Object> setUp = Json.map("id", print(cert.cert()), "name", "ally");
        change(x -> FedConfig.list(x, "federates").add(setUp));
        try (SSLSocket s = connect(v1, cert)) {
            onlySession();
            change(x -> FedConfig.list(x, "federates").clear());
            nobodyLeft("our own certificate kept its connection to " + s + " after its entry was deleted");
        }
        change(x -> FedConfig.list(x, "federates").add(setUp));
        try (SSLSocket s = connect(v1, cert)) {
            onlySession();
            assertTrue(server.directory.revoke(cert.cert().getSerialNumber().toString(16)));
            nobodyLeft("a revoked certificate kept its connection to " + s);
        }
    }

    @Test
    void aDisabledPartnerIsNotLinkedTo() throws Exception {
        CertAuthority.Issued cert = issue(plain, "far");
        SSLContext context = Tls.context(cert.key(), new X509Certificate[] {cert.cert()}, List.of(server.ca.cert()));
        try (java.net.ServerSocket far = context.getServerSocketFactory().createServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> {
                while (!far.isClosed()) {
                    try (Socket s = far.accept()) {
                        s.getInputStream().read();
                    } catch (IOException e) {
                        System.getLogger("partner").log(System.Logger.Level.DEBUG, "a link ended", e);
                    }
                }
            });
            change(x -> {
                FedConfig.list(x, "federates").add(Json.map("id", print(cert.cert()), "name", "far", "disabled", true));
                FedConfig.list(x, "outgoing").add(Json.map("name", "Far", "address", "127.0.0.1", "port", far.getLocalPort(), "protocolVersion", 1, "enabled", true));
            });
            await(() -> "this federate is disabled".equals(server.federation.linkStatus("Far").get("lastError")),
                    "a link to a disabled partner says " + server.federation.linkStatus("Far"));
        }
    }

    @Test
    void aRevokedHubTokenEndsItsConnection() throws Exception {
        FedHub hub = server.federation.hub();
        hub.setPolicy(Json.map("enabled", true, "nodes", List.of(Json.map("id", "allies", "name", "Allies", "type", "token"))));
        Map<String, Object> made = hub.createToken("allies", "one", 0);
        try (Http2 h = Http2.client(connect(tokenPort, issue(plain, "unit"))); Grpc.ClientCall events = events(h, String.valueOf(made.get("token")))) {
            assertEquals("allies", onlySession().access.tokenGroup());
            assertTrue(hub.deleteToken("allies", String.valueOf(made.get("id"))));
            assertEquals(List.of(), server.federation.sessionsList(), "a revoked token kept its connection");
            assertEquals(Grpc.UNAVAILABLE, assertThrows(Grpc.Status.class, events::recv).code);
            assertEquals(Grpc.PERMISSION_DENIED, assertThrows(Grpc.Status.class, () -> events(h, String.valueOf(made.get("token"))).recv()).code);
        }
    }

    private String signed(Map<String, Object> claims) throws IOException {
        String header = server.federation.tokens().sign("x", "", "", 0).split("\\.")[0];
        String body = header + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(Json.write(claims).getBytes(StandardCharsets.UTF_8));
        byte[] key = Files.readAllBytes(server.dataDir.resolve("federation-token.key"));
        return body + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(Digests.hmacSha256(key, body.getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    void onlyWholeCurrentTokensOfThisServerCount() throws Exception {
        FedTokens tokens = server.federation.tokens();
        long now = Instant.now().getEpochSecond();
        assertEquals("Unit", tokens.verify(signed(Json.map("aud", FedTokens.AUDIENCE, "name", "Unit"))).get("name"));
        for (Map<String, Object> claims : List.of(Json.map("aud", "someone-else", "name", "Unit"), Json.map("name", "Unit"), Json.map("aud", FedTokens.AUDIENCE),
                Json.map("aud", FedTokens.AUDIENCE, "name", "Unit", "exp", now))) {
            assertNull(tokens.verify(signed(claims)), claims.toString());
        }
        String good = tokens.sign("Unit", "", "", now + WAIT_MS);
        String[] parts = good.split("\\.");
        for (String broken : List.of("", "a.b", good + ".more", "other." + parts[1] + "." + parts[2], parts[0] + ".!!." + parts[2], parts[0] + "." + parts[1] + ".!!",
                parts[0] + ".e30x." + parts[2], parts[0] + "." + parts[1] + ".")) {
            assertNull(tokens.verify(broken), broken);
        }
        Path cut = Files.writeString(Files.createTempFile("jtak-fed", ".key"), "short");
        assertTrue(assertThrows(IOException.class, () -> new FedTokens(cut)).getMessage().contains("is too short"));
    }

    @Test
    void aFullServerTurnsPartnersAway() throws Exception {
        CertAuthority.Issued cert = issue(plain, "unit");
        server.config().maxClients = 0;
        try (SSLSocket s = connect(v1, cert); Http2 h = Http2.client(connect(v2, cert))) {
            assertEquals(-1, s.getInputStream().read());
            assertEquals(Grpc.PERMISSION_DENIED, assertThrows(Grpc.Status.class, () -> events(h, "").recv()).code);
        }
        assertEquals(List.of(), server.federation.sessionsList());
    }

    private static Client.Sink nowhere() {
        return new Client.Sink() {
            @Override
            public void write(byte[] data) {
                // Nothing reads this client.
            }

            @Override
            public void flush() {
                // Nothing is buffered.
            }

            @Override
            public void close() {
                // Nothing is open.
            }
        };
    }

    private Client device(String uid) {
        Client c = new Client("tcp", "test", Identity.anonymous("__ANON__"), nowhere(), FULL_QUEUE);
        c.uid = uid;
        c.callsign = uid;
        server.broker.register(c);
        return c;
    }

    @Test
    void aPartnerHearsWhoIsHereAndADamagedConnectionEnds() throws Exception {
        device("HERE-1");
        CertAuthority.Issued cert = issue(plain, "unit");
        try (Socket raw = new Socket(InetAddress.getLoopbackAddress(), v1)) {
            SSLContext context = Tls.context(cert.key(), new X509Certificate[] {cert.cert()}, List.of(server.ca.cert()));
            SSLSocket s = (SSLSocket) context.getSocketFactory().createSocket(raw, "127.0.0.1", v1, false);
            s.setSoTimeout(WAIT_MS);
            s.startHandshake();
            DataInputStream in = new DataInputStream(s.getInputStream());
            FedProto.Event first = FedProto.decode(in.readNBytes(in.readInt()));
            assertEquals("HERE-1", first.contact.uid());
            byte[] forged = new byte[FORGED_RECORD.length + FORGED_RECORD[FORGED_RECORD.length - 1]];
            System.arraycopy(FORGED_RECORD, 0, forged, 0, FORGED_RECORD.length);
            raw.getOutputStream().write(forged);
            raw.getOutputStream().flush();
            nobodyLeft("a damaged connection stayed open");
        }
    }

    @Test
    void aPartnerThatNeverListensLosesOnlyWhatDoesNotFit() throws Exception {
        try (Http2 h = Http2.client(connect(v2, issue(plain, "unit")));
                Grpc.ClientCall sending = Grpc.ClientCall.open(h, "x", "/com.atakmap.FederatedChannel/ServerEventStream", List.of(), MAX_MESSAGE)) {
            sending.send(position("FIRST"));
            Federation.Session s = onlySession();
            for (int i = 0; i <= MISSION_QUEUE; i++) {
                s.out.rol(FigProto.encodeRol(new FigProto.Rol("create mission\n{\"name\":\"M" + i + "\"}", List.of(), List.of(), List.of(), 3, 1)));
            }
            try (Grpc.ClientCall missions = Grpc.ClientCall.open(h, "x", "/com.atakmap.FederatedChannel/ClientROLStream", List.of(), MAX_MESSAGE)) {
                missions.send(new byte[0]);
                for (int i = 0; i < MISSION_QUEUE; i++) {
                    assertTrue(FigProto.decodeRol(missions.recv()).program().contains("\"M" + i + "\""), "message " + i);
                }
                s.out.rol(FigProto.encodeRol(new FigProto.Rol("create mission\n{\"name\":\"Later\"}", List.of(), List.of(), List.of(), 3, 1)));
                assertTrue(FigProto.decodeRol(missions.recv()).program().contains("Later"), "a message past the limit was kept");
            }
        }
    }

    @Test
    void aChangedLinkConnectsAgainWithItsNewSettings() throws Exception {
        change(x -> FedConfig.list(x, "outgoing").add(Json.map("name", "Far", "address", "127.0.0.1", "port", 1, "protocolVersion", 1, "enabled", true)));
        await(() -> "RETRY_SCHEDULED".equals(server.federation.linkStatus("Far").get("connectionStatusValue")), "the link did not try to connect");
        Federation.Link first = server.federation.links.get("Far");
        server.federation.apply();
        assertSame(first, server.federation.links.get("Far"), "the same settings opened a new link");
        change(x -> Json.objects(x, "outgoing").getFirst().put("port", 2));
        assertTrue(first.isStopped() && server.federation.links.get("Far") != first);
        change(x -> x.put("enabled", false));
        assertEquals(Map.of(), server.federation.links);
        server.close();
        server.federation.apply();
        assertEquals(Map.of(), server.federation.links);
    }

    @Test
    void newPartnerPortsAreOpenedInTheFirewall() throws Exception {
        Path requests = server.agentFiles.requests();
        int before = requestsIn(requests);
        int first = TestPorts.free();
        change(x -> x.put("v1Port", first));
        assertEquals(before, requestsIn(requests), "a request was written without a control service");
        Files.createDirectories(server.agentFiles.results());
        Files.createDirectories(server.agentFiles.requests());
        Files.writeString(server.agentFiles.results().resolve("agent.json"), Json.write(Json.map("alive", Instant.now().toString())));
        int second = TestPorts.free();
        change(x -> x.put("v1Port", second));
        assertEquals(before + 1, requestsIn(requests));
        server.federation.apply();
        assertEquals(before + 1, requestsIn(requests), "nothing changed but another request was written");
    }

    private static int requestsIn(Path folder) throws IOException {
        if (!Files.isDirectory(folder)) {
            return 0;
        }
        try (Stream<Path> files = Files.list(folder)) {
            return (int) files.filter(f -> f.toString().endsWith(".json")).count();
        }
    }

    @Test
    void onlyTheNodeThatIssuedATokenRevokesIt() throws Exception {
        FedHub hub = server.federation.hub();
        hub.setPolicy(Json.map("enabled", true, "nodes", List.of(Json.map("id", "ours", "name", "Ours", "type", "federate", "federate", "ab:12"), Json.map("id", "allies", "name", "Allies", "type", "token"))));
        String made = String.valueOf(hub.createToken("allies", "one", 0).get("id"));
        assertTrue(!hub.deleteToken("ours", made) && !hub.deleteToken("nobody", made), "a token was revoked through another node");
        assertTrue(hub.deleteToken("allies", made));
    }

    @Test
    void theOlderProtocolCarriesNoMissionPrograms() throws Exception {
        try (java.net.ServerSocket door = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress());
                java.net.Socket near = new java.net.Socket(door.getInetAddress(), door.getLocalPort()); java.net.Socket far = door.accept()) {
            Federation.Out out = Federation.outTo(near);
            out.rol(new byte[] {1, 2, 3});
            out.flush();
            near.shutdownOutput();
            assertEquals(0, far.getInputStream().readAllBytes().length, "a mission program went to a server that cannot read it");
        }
    }

    // A partner's own port that keeps every connection open.
    private java.net.ServerSocket partner(CertAuthority.Issued cert) throws Exception {
        SSLContext context = Tls.context(cert.key(), new X509Certificate[] {cert.cert()}, List.of(server.ca.cert()));
        java.net.ServerSocket far = context.getServerSocketFactory().createServerSocket(0, 5, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(() -> {
            while (!far.isClosed()) {
                try (Socket s = far.accept()) {
                    while (s.getInputStream().read() >= 0) {
                        assertTrue(s.isConnected());
                    }
                } catch (IOException e) {
                    System.getLogger("partner").log(System.Logger.Level.DEBUG, "a link ended", e);
                }
            }
        });
        return far;
    }

    private static Map<String, Object> to(java.net.ServerSocket far) {
        return Json.map("name", "Far", "address", "127.0.0.1", "port", far.getLocalPort(), "protocolVersion", 1, "enabled", true, "reconnectInterval", 1);
    }

    @Test
    void aLinkEndsWhenItsPartnerIsNoLongerTrusted() throws Exception {
        try (java.net.ServerSocket far = partner(issue(plain, "far"))) {
            change(x -> {
                FedConfig.list(x, "outgoing").add(Json.map("address", "127.0.0.1", "port", far.getLocalPort(), "enabled", true));
                FedConfig.list(x, "outgoing").add(Json.map("name", "Off", "address", "127.0.0.1", "port", far.getLocalPort(), "enabled", false));
                FedConfig.list(x, "outgoing").add(to(far));
            });
            assertEquals("OUTBOUND", onlySession().direction);
            assertEquals(java.util.Set.of("Far"), server.federation.links.keySet());
            assertEquals("outbound", server.federation.hub().connections().getFirst().get("direction"));
            change(x -> FedConfig.list(x, "trustedCAs").removeFirst());
            nobodyLeft("a link to a partner of a deleted authority stayed open");
        }
        CertAuthority.Issued own = server.ca.issueServer("far", List.of("127.0.0.1"), Duration.ofDays(1));
        server.directory.recordCert(own.cert(), "far", "", "test");
        try (java.net.ServerSocket far = partner(own)) {
            change(x -> {
                FedConfig.list(x, "outgoing").clear();
                FedConfig.list(x, "outgoing").add(to(far));
            });
            onlySession();
            assertTrue(server.directory.revoke(own.cert().getSerialNumber().toString(16)));
            nobodyLeft("a link to a partner with a revoked certificate stayed open");
        }
    }

    @Test
    void turningFederationOffDisconnectsEveryone() throws Exception {
        CertAuthority.Issued cert = issue(plain, "unit");
        try (SSLSocket s = connect(v1, cert)) {
            Federation.Session session = onlySession();
            server.federation.config.update(x -> x.put("enabled", false));
            server.federation.recheck();
            nobodyLeft("a partner stayed connected to " + s + " after federation was turned off");
            assertTrue(session.client.isClosed());
        }
    }

    @Test
    void thePolicyOfTheHubTurnsPartnersAwayAtTheDoor() throws Exception {
        CertAuthority.Issued cert = issue(plain, "unit");
        server.federation.hub().setPolicy(Json.map("enabled", true, "denyUnlisted", true, "nodes", List.of(Json.map("id", "a", "type", "federate", "federate", "someone else"))));
        try (SSLSocket s = connect(v1, cert)) {
            assertEquals(-1, s.getInputStream().read());
        }
        assertEquals(List.of(), server.federation.sessionsList());
    }

    @Test
    void messagesOfAnImpossibleSizeEndTheConnection() throws Exception {
        CertAuthority.Issued cert = issue(plain, "unit");
        try (SSLSocket s = connect(v1, cert)) {
            onlySession();
            s.getOutputStream().write(new byte[] {-1, -1, -1, -1});
            nobodyLeft("a message with a negative size was accepted");
        }
    }

    @Test
    void aServerThatClosesTakesNoNewPartner() throws Exception {
        CertAuthority.Issued cert = issue(plain, "far");
        Federation.Link link = new Federation.Link("Far", Json.map("name", "Far"));
        server.federation.close();
        Federation.Out out = new Federation.Out() {
            @Override
            public void event(byte[] encoded) {
                throw new AssertionError("a closed server sent something");
            }

            @Override
            public void flush() {
                // Nothing is buffered.
            }

            @Override
            public void close() {
                // Nothing is open.
            }
        };
        assertThrows(IOException.class, () -> server.federation.attachLinked(link, new X509Certificate[] {cert.cert(), plain.cert()}, "far:1", "v1", out));
        assertEquals(List.of(), server.federation.sessionsList());
    }

    @Test
    void contactsAndMissionEventsOfAPartner() throws Exception {
        CertAuthority.Issued cert = issue(plain, "unit");
        server.missions.put(Json.map("name", "Watch", "guid", "watch-guid", "tool", "public", "created", Instant.now().toString(),
                "groups", new ArrayList<>(List.of("Plain")), "keywords", new ArrayList<>(), "expiration", -1L));
        try (SSLSocket s = connect(v1, cert)) {
            Federation.Session session = onlySession();
            FedProto.Event contact = new FedProto.Event();
            contact.contact = new FedProto.Contact(FedProto.CREATE, "", "Nameless");
            FedProto.Event marked = new FedProto.Event();
            marked.event = CotEvent.create("MARKED", "a-f-G", 60);
            marked.event.detail.add("marti").attr("note", "kept");
            marked.groups.add("Plain");
            marked.missionGuids.add("watch-guid");
            FedProto.Event share = new FedProto.Event();
            share.event = CotEvent.create("SHARE", "b-f-t-r", 60);
            share.groups.add("Plain");
            for (FedProto.Event e : List.of(contact, marked, share)) {
                s.getOutputStream().write(FedProto.frame(FedProto.encode(e)));
            }
            await(() -> server.history.latest("SHARE") != null, "an event of a partner did not arrive");
            assertTrue(session.client.relayed.values().stream().noneMatch("Nameless"::equals), session.client.relayed.toString());
            assertTrue(String.valueOf(server.missions.get("Watch").get("items")).contains("MARKED"), "an event did not reach the mission it was marked for");
            for (String known : List.of(session.policy.key(), session.policy.name(), session.policy.id())) {
                assertEquals(session.client.relayed.size(), server.federation.contacts(known).size(), known);
            }
        }
    }

    @Test
    void aTokenCountsOnlyWhileItsPartnerMayUseIt() {
        long now = Instant.now().getEpochSecond();
        Map<String, Object> claims = Json.map("name", "far", "caFingerprint", "aabb");
        Map<String, Object> authority = Json.map("fingerprint", "aabb", "allowTokenAuth", true);
        for (Map<String, Object> partner : List.of(Json.map("name", "far", "tokenFederate", true), Json.map("name", "far", "tokenFederate", true, "tokenExpiration", now + WAIT_MS))) {
            assertTrue(FedTokens.allowed(Json.map("federates", List.of(partner)), claims), partner.toString());
        }
        for (Map<String, Object> partner : List.of(Json.map("name", "far"), Json.map("name", "far", "tokenFederate", true, "tokenExpiration", now - 1),
                Json.map("name", "far", "tokenFederate", true, "disabled", true))) {
            assertFalse(FedTokens.allowed(Json.map("federates", List.of(partner)), claims), partner.toString());
        }
        assertTrue(FedTokens.allowed(Json.map("federateCAs", List.of(authority)), claims));
        assertFalse(FedTokens.allowed(Json.map("federateCAs", List.of(authority), "federates", List.of(Json.map("name", "far", "disabled", true))), claims),
                "a partner that was switched off got in through its authority");
        assertFalse(FedTokens.allowed(Json.map("federateCAs", List.of(Json.map("fingerprint", "aabb"))), claims));
        assertFalse(FedTokens.allowed(Json.map(), claims));
    }
}
