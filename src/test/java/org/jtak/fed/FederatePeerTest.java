package org.jtak.fed;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import org.jtak.Config;
import org.jtak.Server;
import org.jtak.TestPorts;
import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.core.Message;
import org.jtak.core.Missions;
import org.jtak.cot.CotEvent;
import org.jtak.http2.Grpc;
import org.jtak.http2.Http2;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One server against a federate that says whatever a test wants, on incoming and outgoing links. */
class FederatePeerTest {
    private static final int TIMEOUT_MS = 10_000;
    private static final int CALL_SECONDS = 10;
    private static final int MAX_MESSAGE = 1 << 20;
    private static final int QUEUE = 100;
    private static final int OVERSIZED = 1 << 30;
    private static final String SERVICE = "/com.atakmap.FederatedChannel/";
    private static final byte[] EMPTY = new byte[0];

    private static Server server;
    private static CertAuthority ca;
    private static CertAuthority.Issued cert;
    private static SSLContext peer;
    private static int v1;
    private static int v2;
    private static int tokens;

    /** A started server that only listens where a test tells it to. */
    static Server quiet(String name) throws Exception {
        System.setProperty("jtak.localAgent", "false");
        Path dir = Files.createTempDirectory("jtak-peer");
        Config c = new Config();
        c.name = name;
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = 0;
        c.udpPort = 0;
        c.tlsPort = 0;
        c.httpPort = 0;
        c.httpsPort = 0;
        c.enrollPort = 0;
        c.multicastEnabled = false;
        c.save(dir.resolve("config.json"));
        Server made = new Server(dir, "test");
        made.start();
        return made;
    }

    @BeforeAll
    static void start() throws Exception {
        server = quiet("Hotel");
        ca = CertAuthority.loadOrCreate(Files.createTempDirectory("jtak-peer-ca"), "Peer CA", "Peers", 2048);
        cert = ca.issueServer("peer", List.of("127.0.0.1"), Duration.ofDays(1));
        peer = Tls.context(cert.key(), new X509Certificate[] {cert.cert()}, List.of(server.ca.cert()));
        v1 = freePort();
        v2 = freePort();
        tokens = freePort();
        server.federation.config.update(x -> {
            x.put("enabled", true);
            x.put("v1Port", v1);
            x.put("v2Port", v2);
            x.put("tokenAuth", Json.map("enabled", true, "port", tokens));
            FedConfig.list(x, "trustedCAs").add(Pem.certificate(ca.cert()));
            FedConfig.list(x, "trustedCAs").add("not a certificate");
        });
        server.federation.apply();
    }

    @AfterAll
    static void stop() {
        server.close();
    }

    private static int freePort() throws IOException {
        return TestPorts.free();
    }

    private static void await(BooleanSupplier ok, String what) throws InterruptedException {
        await(ok, () -> what);
    }

    private static void await(BooleanSupplier ok, Supplier<String> what) throws InterruptedException {
        long until = System.currentTimeMillis() + TIMEOUT_MS;
        while (!ok.getAsBoolean()) {
            assertTrue(System.currentTimeMillis() < until, what);
            Thread.sleep(20);
        }
    }

    private static SSLSocket connect(int port, String... protocols) throws IOException {
        SSLSocket s = (SSLSocket) peer.getSocketFactory().createSocket(InetAddress.getLoopbackAddress(), port);
        SSLParameters p = s.getSSLParameters();
        p.setApplicationProtocols(protocols);
        s.setSSLParameters(p);
        s.setSoTimeout(TIMEOUT_MS);
        s.startHandshake();
        return s;
    }

    private static Http2 calls(int port) throws IOException {
        return Http2.client(connect(port, "h2"));
    }

    private static byte[] call(Http2 h, String method, byte[] body, String... headers) throws IOException {
        return Grpc.unary(h, "x", SERVICE + method, Http2.fields(headers), body, MAX_MESSAGE, CALL_SECONDS);
    }

    private static void refused(int code, Http2 h, String method, byte[] body, String... headers) {
        assertEquals(code, assertThrows(Grpc.Status.class, () -> call(h, method, body, headers), method).code, method);
    }

    private static byte[] event(String uid) {
        FedProto.Event f = new FedProto.Event();
        f.event = CotEvent.create(uid, "a-f-G", 60);
        f.groups.add("__ANON__");
        f.groups.add("Partners");
        return FedProto.encode(f);
    }

    private static boolean isStored(String uid) {
        return server.history.latest(uid) != null;
    }

    @Test
    void everyCallOfThePartnerIsAnswered() throws Exception {
        try (Http2 h = calls(v2)) {
            assertEquals(Grpc.UNIMPLEMENTED, assertThrows(Grpc.Status.class,
                    () -> Grpc.unary(h, "x", "/other.Service/getIdentity", List.of(), EMPTY, MAX_MESSAGE, CALL_SECONDS)).code);
            FigProto.Blob own = FigProto.decodeBlob(call(h, "Getx509Identity", EMPTY));
            assertArrayEquals(server.serverCert().getEncoded(), own.data());
            refused(Grpc.INVALID_ARGUMENT, h, "GetAuthTokenByX509", EMPTY);
            assertEquals(0, call(h, "SendOneEvent", event("ONE-1")).length);
            assertTrue(isStored("ONE-1"), "a single event was not taken");
            call(h, "SendOneEvent", new byte[] {(byte) 0xff, 1, 2});
            for (String method : List.of("ServerEventStream", "ClientFederateGroupsStream", "ServerROLStream")) {
                byte[] body = method.equals("ServerEventStream") ? event("STREAM-1") : method.startsWith("Client") ? FigProto.encodeGroups(List.of("Shared")) : EMPTY;
                assertEquals("Hotel", FigProto.decodeSubscription(call(h, method, body)).identity().name(), method);
            }
            assertTrue(isStored("STREAM-1"));
            assertTrue(server.federation.remoteGroupNames().containsAll(List.of("Partners", "Shared")));
            assertEquals(0, call(h, "BinaryMessageStream", EMPTY).length);
            assertEquals(0, call(h, "SendOneBlob", EMPTY).length);
        }
    }

    @Test
    void waitingMissionMessagesAreSentWhenTheStreamOpens() throws Exception {
        try (Http2 h = calls(v2)) {
            call(h, "HealthCheck", FigProto.encodeHealth(FigProto.SERVING));
            await(() -> server.federation.connectedCount() > 0, "the partner is not connected");
            server.federation.rol().broadcast(new Rol.Program("create", "mission", Json.map("name", "Waiting"), List.of()));
            try (Grpc.ClientCall missions = Grpc.ClientCall.open(h, "x", SERVICE + "ClientROLStream", List.of(), MAX_MESSAGE)) {
                missions.send(new byte[] {(byte) 0xff});
                missions.closeSend();
                assertTrue(FigProto.decodeRol(missions.recv()).program().contains("Waiting"));
            }
        }
    }

    @Test
    void missionMessagesThatMakeNoSenseChangeNothing() throws Exception {
        List<FedProto.Provenance> ourselves = List.of(new FedProto.Provenance(server.config().nodeId, "Hotel"));
        List<byte[]> messages = new ArrayList<>(List.of(new byte[] {(byte) 0xff, 1}));
        for (String program : List.of("create mission {broken", "create", "", "dance mission\n{\"name\":\"Odd\"}", "dance resource\n{}", "dance package\n{}",
                "create spaceship\n{\"name\":\"Odd\"}", "update mission\n{\"missionName\":\"Two\\nlines\",\"changeType\":\"ADD_CONTENT\"}", "create mission\n{\"name\":\"Two\\nlines\"}", "dance data_feed\n{}",
                "delete mission\n{}", "assign mission\n{\"name\":\"Nowhere\"}", "update mission\n{\"changeType\":\"ODD\"}", "create mission\n{}")) {
            messages.add(FigProto.encodeRol(new FigProto.Rol(program, List.of(), List.of("Partners"), List.of(), 3, 1)));
        }
        messages.add(FigProto.encodeRol(new FigProto.Rol("create mission\n{\"name\":\"Odd\"}", List.of(), List.of("Partners"), ourselves, 3, 1)));
        messages.add(FigProto.encodeRol(new FigProto.Rol("create mission;", List.of(), List.of("Partners"), List.of(), 3, 1)));
        int before = server.missions.all().size();
        try (Http2 h = calls(v2)) {
            for (byte[] message : messages) {
                call(h, "ServerROLStream", message);
            }
        }
        assertNull(server.missions.get("Odd"));
        assertEquals(before, server.missions.all().size(), () -> server.missions.all().toString());
    }

    private static void mission(String name, String tool) {
        server.missions.put(Json.map("name", name, "guid", name + "-guid", "tool", tool, "created", Instant.now().toString(),
                "groups", new ArrayList<>(List.of("__ANON__")), "keywords", new ArrayList<>(), "expiration", -1L));
    }

    static Client.Sink recorder(List<String> shown) {
        return new Client.Sink() {
            @Override
            public void write(byte[] data, boolean protobuf) {
                shown.add(new String(data, StandardCharsets.UTF_8));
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

    private static byte[] missionEvent(String uid, String attribute, String mission, String... marks) {
        FedProto.Event f = new FedProto.Event();
        f.event = CotEvent.create(uid, "a-h-G", 60);
        if (!attribute.isEmpty()) {
            f.event.detail.add("marti").add("dest").attr(attribute, mission);
        }
        f.groups.add("__ANON__");
        f.missionGuids.addAll(List.of(marks));
        return FedProto.encode(f);
    }

    @Test
    void plainEventsFollowThePartnersMissionRules() throws Exception {
        String id = FedConfig.norm(CertAuthority.fingerprint(cert.cert()));
        server.federation.config.update(x -> FedConfig.list(x, "federates")
                .add(Json.map("id", id, "name", "peer", "missions", Json.map("Closed", false))));
        server.federation.apply();
        mission("Open", "public");
        mission("Closed", "public");
        mission("Checklist", "ExCheck");
        List<String> shown = new CopyOnWriteArrayList<>();
        Client bystander = new Client("tcp", "test", Identity.anonymous("__ANON__"), recorder(shown), QUEUE);
        server.broker.register(bystander);
        try (Http2 h = calls(v2)) {
            call(h, "SendOneEvent", missionEvent("BY-NAME", "mission", "Open"));
            call(h, "SendOneEvent", missionEvent("BY-ID", "mission-guid", "Open-guid"));
            call(h, "SendOneEvent", missionEvent("BY-MARK", "", "", "Open-guid"));
            call(h, "SendOneEvent", missionEvent("NAMED-AND-MARK", "mission", "Open", "Closed-guid"));
            call(h, "SendOneEvent", missionEvent("NO-NAME", "mission", "Closed"));
            call(h, "SendOneEvent", missionEvent("NO-ID", "mission-guid", "Closed-guid"));
            call(h, "SendOneEvent", missionEvent("NO-MARK", "", "", "Closed-guid", "no-such-guid"));
            call(h, "SendOneEvent", missionEvent("NO-TOOL", "mission", "Checklist"));
            call(h, "SendOneEvent", missionEvent("PLAIN", "", ""));
            await(() -> shown.stream().anyMatch(x -> x.contains("PLAIN")), "an event without a mission did not arrive");
            assertEquals(List.of("BY-NAME", "BY-ID", "BY-MARK", "NAMED-AND-MARK"),
                    Missions.list(server.missions.get("Open"), "items").stream().map(i -> i.get("uid")).toList());
            assertEquals(List.of(), Missions.list(server.missions.get("Closed"), "items"));
            assertEquals(List.of(), Missions.list(server.missions.get("Checklist"), "items"));
            assertEquals(1, shown.stream().filter(x -> x.contains("a-h-G")).count(), "a mission event was shown to everyone in " + shown);
        } finally {
            bystander.close();
            disabled(false);
        }
    }

    private static Federation.Policy policy(Map<String, Object> config, String id, String caFingerprint, String... linkGroups) {
        return new FedPolicies(server, server.federation).policy(config, id, id, caFingerprint, List.of(linkGroups));
    }

    @Test
    void theClosestSettingsDecideWhatAPartnerSees() {
        Map<String, Object> config = Json.map("groups", List.of("Main"), "federateCAs",
                List.of(Json.map("fingerprint", "AA:BB", "inboundGroups", List.of("From CA"), "outboundGroups", List.of("To CA"), "maxHops", 2)), "federates",
                List.of(Json.map("id", "known", "name", "Known partner", "inboundGroups", List.of("In"), "outboundGroups", List.of("Near", "Far", "Free"), "maxHops", 3,
                        "groupMap", Json.map("Theirs", List.of("Ours", "Shared")), "useGroupHopLimiting", true, "groupHopLimits", Json.map("Near", 1, "Far", 2, "Free", 0),
                        "noAlerts", true, "noArchive", true)));
        Federation.Policy stranger = policy(config, "stranger", "");
        assertEquals(List.of(List.of("Main"), List.of("Main"), 4), List.of(stranger.in(), stranger.out(), stranger.maxHops()));
        assertEquals(List.of("Link"), policy(config, "stranger", "", "Link").out());
        Federation.Policy ofAuthority = policy(config, "stranger", "aabb", "Link");
        assertEquals(List.of(List.of("From CA"), List.of("To CA"), 2), List.of(ofAuthority.in(), ofAuthority.out(), ofAuthority.maxHops()));
        Federation.Policy known = policy(config, "known", "aabb");
        assertEquals(List.of("Known partner", List.of("In"), 3), List.of(known.name(), known.in(), known.maxHops()));
        assertTrue(known.noAlerts() && known.noArchive() && !known.disabled());
        assertTrue(server.directory.groupNames().containsAll(List.of("From CA", "To CA", "In", "Near")), "a partner's group was not created");

        Message m = new Message(of("a-f-G"), null, Set.of("Near", "Far", "Free", "Main"));
        assertEquals(List.of("Near", "Far", "Free"), FedPolicies.outboundGroups(known, m, 1));
        assertEquals(List.of("Far", "Free"), FedPolicies.outboundGroups(known, m, 2));
        assertEquals(List.of("Free"), FedPolicies.outboundGroups(known, m, 3));
        assertNull(FedPolicies.outboundGroups(known, new Message(of("a-f-G"), null, Set.of("Near")), 2));
        assertEquals(List.of(), FedPolicies.outboundGroups(known, new Message(of("a-f-G"), null, Set.of("Main")), 1));
    }

    @Test
    void theGroupsOfAPartnerAreMappedToOurs() {
        Map<String, Object> partner = Json.map("id", "known", "inboundGroups", List.of("In"), "groupMap", Json.map("Theirs", List.of("Ours", "Shared")));
        Map<String, Object> config = Json.map("federates", List.of(partner));
        FedPolicies policies = new FedPolicies(server, server.federation);
        assertEquals(Set.of("In"), policies.inboundGroups(policy(config, "known", ""), List.of()));
        assertEquals(Set.of("Ours", "Shared", "In"), policies.inboundGroups(policy(config, "known", ""), List.of("Theirs", "In", "Unknown")));
        assertNull(policies.inboundGroups(policy(config, "known", ""), List.of("Unknown")), "an event from an unknown group was let in");
        partner.put("fallbackWhenNoGroupMappings", true);
        assertEquals(Set.of("In"), policies.inboundGroups(policy(config, "known", ""), List.of("Unknown")));
        partner.put("automaticGroupMapping", true);
        assertEquals(Set.of("Unknown"), policies.inboundGroups(policy(config, "known", ""), List.of("Unknown")));
        partner.put("groupMap", Json.map("Theirs", List.of()));
        partner.put("fallbackWhenNoGroupMappings", false);
        assertEquals(Set.of("In"), policies.inboundGroups(policy(config, "known", ""), List.of("Theirs")));
        partner.put("name", "Chosen");
        assertEquals(List.of("Chosen", "known"), List.of(policy(config, "known", "").name(), policy(config, "known", "", "Link").name()));
    }

    // What a partner that takes Blue for one hop, Red for three and no alerts gets of an event.
    private static FedProto.Event sent(CotEvent e, Client from, int hops, String feed, String... groups) {
        Federation.Policy policy = new Federation.Policy("id", "peer", "", List.of(), List.of("Blue", "Red"), Map.of(), false, false, 3, Map.of("Blue", 1), true, false, false);
        Client link = new Client("federate", "test", Identity.anonymous("Blue"), recorder(new ArrayList<>()), QUEUE);
        Message m = new Message(e, from, Set.of(groups));
        m.hops = hops;
        m.feed = feed;
        return server.federation.outEvent(new Federation.Session(link, "incoming", "v2", policy, new Federation.Access("", () -> true), null), m);
    }

    private static CotEvent of(String type) {
        return CotEvent.create("OUT-1", type, 60);
    }

    @Test
    void onlyEventsThePartnerMaySeeAreSent() throws Exception {
        for (String type : List.of("t-x-c-t", "t-x-takp-v", "b-a-o-tbl", "t-x-d-d")) {
            assertNull(sent(of(type), null, 0, "", "Blue"), type);
        }
        assertEquals(List.of("Blue", "Red"), sent(of("a-f-G"), null, 0, "", "Red", "Blue", "Green").groups);
        assertEquals(List.of("Red"), sent(of("a-f-G"), null, 1, "", "Red", "Blue").groups, "Blue went further than one hop");
        assertNull(sent(of("a-f-G"), null, 1, "", "Blue"));
        assertNull(sent(of("a-f-G"), null, 3, "", "Red"), "an event went further than the partner's limit");

        CotEvent gone = of("t-x-d-d");
        gone.detail.add("link").attr("uid", "GONE-1").attr("type", "a-f-G");
        FedProto.Event deletion = sent(gone, null, 0, "", "Blue");
        assertEquals(List.of("GONE-1", FedProto.DELETE), List.of(deletion.contact.uid(), deletion.contact.operation()));
        Client partner = new Client("federate", "test", Identity.anonymous("Blue"), recorder(new ArrayList<>()), QUEUE);
        assertNull(sent(gone, partner, 0, "", "Blue"), "a partner removed a contact at another partner");

        assertEquals("feed-1", sent(of("a-f-G"), null, 0, "feed-1", "Blue").feedUid);
        server.federation.config.update(x -> x.put("allowDataFeedFederation", false));
        try {
            assertEquals("", sent(of("a-f-G"), null, 0, "feed-1", "Blue").feedUid);
        } finally {
            server.federation.config.update(x -> x.put("allowDataFeedFederation", true));
        }
    }

    @Test
    void contactsAreAnnouncedAndRemovedByTheirId() {
        assertEquals("OUT-1", sent(of(Federation.CONTACT), null, 0, "", "Blue").contact.uid());
        CotEvent nameless = of("t-x-d-d");
        nameless.detail.add("link").attr("type", "a-f-G");
        assertNull(sent(nameless, null, 0, "", "Blue"), "a contact without an id was removed");
        CotEvent gone = of("t-x-d-d");
        gone.detail.add("link").attr("uid", "GONE-2").attr("type", "a-f-G");
        Client device = new Client("tcp", "test", Identity.anonymous("Blue"), recorder(new ArrayList<>()), QUEUE);
        assertEquals("GONE-2", sent(gone, device, 0, "", "Blue").contact.uid());
    }

    @Test
    void onlyRecentEventsAndDevicesConnectedHereAreEchoes() {
        CotEvent e = CotEvent.create("ECHO-1", "a-f-G", 60);
        Map<String, Long> remembered = server.federation.sent;
        assertFalse(server.federation.isEcho(e));
        remembered.put(Federation.echoKey(e), System.currentTimeMillis());
        assertTrue(server.federation.isEcho(e));
        remembered.put(Federation.echoKey(e), System.currentTimeMillis() - Duration.ofMinutes(11).toMillis());
        assertFalse(server.federation.isEcho(e), "an event counted as an echo after ten minutes");
        for (String kind : List.of("federate", "link", "tcp")) {
            Client c = new Client(kind, "test", Identity.anonymous("Blue"), recorder(new ArrayList<>()), QUEUE);
            c.uid = kind + "-1";
            server.broker.register(c);
            server.broker.addRemote(c, c.uid, "own");
            server.broker.addRemote(c, "ECHO-1", "relayed");
            assertFalse(server.federation.isEcho(e), "a contact behind a " + kind + " connection counted as this server's own");
            assertEquals(kind.equals("tcp"), server.federation.isEcho(CotEvent.create(c.uid, "a-f-G", 60)), kind);
            c.close();
        }
        for (int i = 0; i < 20_010; i++) {
            remembered.put("filler-" + i, 0L);
        }
        assertEquals(20_000, remembered.size(), "the list of sent events keeps growing");
        remembered.clear();
    }

    // Ends a call without sending a message and returns what it answers.
    private static byte[] silent(Http2 h, String method) throws IOException {
        try (Grpc.ClientCall call = Grpc.ClientCall.open(h, "x", SERVICE + method, List.of(), MAX_MESSAGE)) {
            call.closeSend();
            return call.recv();
        }
    }

    @Test
    void callsWithoutTheirMessageAreAnswered() throws Exception {
        try (Http2 h = calls(v2)) {
            assertEquals(0, silent(h, "SendOneEvent").length);
            assertEquals(Grpc.INVALID_ARGUMENT, assertThrows(Grpc.Status.class, () -> silent(h, "GetAuthTokenByX509")).code);
            Http2.Stream nowhere = h.open(Http2.fields(":method", "POST", ":scheme", "https", ":authority", "x"), true);
            assertEquals(String.valueOf(Grpc.UNIMPLEMENTED), Http2.header(nowhere.responseHeaders(), "grpc-status"));
        }
    }

    private static void authority(Map<String, Object> settings) throws IOException {
        server.federation.config.update(x -> {
            FedConfig.list(x, "federateCAs").clear();
            settings.put("fingerprint", CertAuthority.fingerprint(ca.cert()));
            FedConfig.list(x, "federateCAs").add(settings);
        });
    }

    @Test
    void tokensAreOnlyIssuedForTheCertificateOfTheConnection() throws Exception {
        byte[] own = FigProto.encodeBlob(new FigProto.Blob(1, cert.cert().getEncoded(), ""));
        byte[] other = FigProto.encodeBlob(new FigProto.Blob(1, ca.cert().getEncoded(), ""));
        SSLSocket nobody = (SSLSocket) Tls.withoutCertificate(List.of(server.ca.cert())).getSocketFactory().createSocket(InetAddress.getLoopbackAddress(), tokens);
        SSLParameters p = nobody.getSSLParameters();
        p.setApplicationProtocols(new String[] {"h2"});
        nobody.setSSLParameters(p);
        try (Http2 h = calls(v2); Http2 without = Http2.client(nobody)) {
            refused(Grpc.INVALID_ARGUMENT, h, "GetAuthTokenByX509", FigProto.encodeBlob(new FigProto.Blob(1, EMPTY, "")));
            refused(Grpc.UNAUTHENTICATED, h, "GetAuthTokenByX509", other);
            refused(Grpc.UNAUTHENTICATED, without, "GetAuthTokenByX509", own);
            for (String header : List.of("Bearer", "Bearer  ", "Basic Zm9vOmJhcg==")) {
                refused(Grpc.UNAUTHENTICATED, without, "HealthCheck", EMPTY, "authorization", header);
            }
            refused(Grpc.PERMISSION_DENIED, h, "GetAuthTokenByX509", own);
            authority(Json.map("allowTokenAuth", false));
            refused(Grpc.PERMISSION_DENIED, h, "GetAuthTokenByX509", own);
            for (long days : new long[] {0, 3}) {
                authority(Json.map("allowTokenAuth", true, "tokenAuthDays", days));
                Map<String, Object> claims = server.federation.tokens().verify(FigProto.decodeToken(call(h, "GetAuthTokenByX509", own)));
                assertEquals("peer (" + CertAuthority.commonName(ca.cert()) + ")", claims.get("name"));
                assertEquals(days > 0, claims.containsKey("exp"), claims.toString());
            }
        } finally {
            server.federation.config.update(x -> FedConfig.list(x, "federateCAs").clear());
        }
    }

    // Ends every connection that an earlier test left behind.
    private static void letGo() throws InterruptedException {
        server.federation.sessionsList().forEach(s -> s.client.close());
        await(() -> server.federation.sessionsList().isEmpty(), "a partner stayed connected");
    }

    @Test
    void federationThatWasTurnedOffTakesNoNewPartners() throws Exception {
        letGo();
        try (Http2 h = calls(v2)) {
            server.federation.config.update(x -> x.put("enabled", false));
            refused(Grpc.PERMISSION_DENIED, h, "HealthCheck", FigProto.encodeHealth(FigProto.SERVING));
            server.federation.config.update(x -> x.put("enabled", true));
            server.federation.hub().setPolicy(Json.map("enabled", true, "denyUnlisted", true, "nodes", List.of(Json.map("id", "n1", "type", "federate", "federate", "0".repeat(40))), "edges", List.of()));
            refused(Grpc.PERMISSION_DENIED, h, "HealthCheck", FigProto.encodeHealth(FigProto.SERVING));
        } finally {
            server.federation.config.update(x -> x.put("enabled", true));
            server.federation.hub().setPolicy(Json.map("enabled", false));
        }
    }

    @Test
    void aPartnerThatKeepsCallingStaysConnected() throws Exception {
        letGo();
        server.federation.v2.lingerMillis = 1000;
        try (Http2 h = calls(v2)) {
            call(h, "HealthCheck", FigProto.encodeHealth(FigProto.SERVING));
            Federation.Session session = server.federation.sessionsList().getFirst();
            Thread.sleep(600);
            call(h, "HealthCheck", FigProto.encodeHealth(FigProto.SERVING));
            Thread.sleep(600);
            assertFalse(session.client.isClosed(), "the partner was let go although it called again");
            await(session.client::isClosed, "a partner that calls no more is still connected");
        }
    }

    @Test
    void theServerIdOfAPartnerIsNoted() throws Exception {
        byte[] withoutIdentity = {0x12, 1, 'x'};
        byte[] withoutServer = FigProto.encodeSubscription(new FigProto.Identity("peer", "u", "", 1, ""), "");
        byte[] complete = FigProto.encodeSubscription(new FigProto.Identity("peer", "u", "", 1, "peer-node"), "");
        for (byte[] subscription : java.util.Arrays.asList(null, EMPTY, withoutIdentity, withoutServer, complete)) {
            letGo();
            try (Http2 h = calls(v2); Grpc.ClientCall events = Grpc.ClientCall.open(h, "x", SERVICE + "ClientEventStream", List.of(), MAX_MESSAGE)) {
                if (subscription != null) {
                    events.send(subscription);
                }
                events.closeSend();
                await(() -> !server.federation.sessionsList().isEmpty(), "the partner is not connected");
                Federation.Session session = server.federation.sessionsList().getFirst();
                String expected = subscription == complete ? "peer-node" : "";
                await(() -> expected.equals(java.util.Objects.toString(session.node, "")), "the server id became " + session.node);
            }
        }
    }

    private static String token(String name, String fingerprint) {
        return "Bearer " + server.federation.tokens().sign(name, fingerprint, "", 0);
    }

    @Test
    void tokensOfPartnersThatAreNotAllowedAreRefused() throws Exception {
        byte[] health = FigProto.encodeHealth(FigProto.SERVING);
        try (Http2 h = calls(tokens)) {
            refused(Grpc.PERMISSION_DENIED, h, "HealthCheck", health, "authorization", token("Stranger", ""));
            server.federation.config.update(x -> FedConfig.list(x, "federates")
                    .add(Json.map("id", "token:Known", "name", "Known", "tokenFederate", true)));
            assertEquals(FigProto.SERVING, FigProto.decodeHealth(call(h, "HealthCheck", health, "authorization", token("Known", ""))));
            call(h, "HealthCheck", health, "authorization", "Basic abc");
            Federation.Session known = server.federation.sessionsList().stream().filter(s -> s.policy.name().equals("Known")).findFirst().orElseThrow();
            known.client.relayed.put("FAR-9", "FarNine");
            for (String shownAs : List.of("Known", "known", "token:Known", "link:Known")) {
                assertTrue(server.federation.contacts(shownAs).toString().contains("FarNine"), "no contacts of the partner shown as " + shownAs);
            }
            assertEquals(List.of(), server.federation.contacts("Stranger"));
        } finally {
            server.federation.config.update(x -> FedConfig.list(x, "federates").clear());
            server.federation.apply();
        }
    }

    private static void disabled(boolean isDisabled) throws IOException {
        String id = FedConfig.norm(CertAuthority.fingerprint(cert.cert()));
        server.federation.config.update(x -> {
            FedConfig.list(x, "federates").clear();
            if (isDisabled) {
                FedConfig.list(x, "federates").add(Json.map("id", id, "name", "peer", "disabled", true, "enabled", false));
            }
        });
        server.federation.apply();
    }

    @Test
    void aDisabledPartnerIsTurnedAway() throws Exception {
        disabled(true);
        try (Http2 h = calls(v2); SSLSocket old = connect(v1)) {
            refused(Grpc.PERMISSION_DENIED, h, "HealthCheck", FigProto.encodeHealth(FigProto.SERVING));
            assertEquals(-1, old.getInputStream().read());
        } finally {
            disabled(false);
        }
    }

    @Test
    void brokenMessagesOnTheOldPortAreDropped() throws Exception {
        try (SSLSocket s = connect(v1)) {
            s.getOutputStream().write(FedProto.frame(new byte[] {(byte) 0xff, 1}));
            FedProto.Event own = new FedProto.Event();
            own.event = CotEvent.create("LOOP-1", "a-f-G", 60);
            own.provenance.add(new FedProto.Provenance(server.config().nodeId, "Hotel"));
            s.getOutputStream().write(FedProto.frame(FedProto.encode(own)));
            FedProto.Event contact = new FedProto.Event();
            contact.contact = new FedProto.Contact(FedProto.CREATE, "FAR-1", "FarOne");
            s.getOutputStream().write(FedProto.frame(FedProto.encode(contact)));
            s.getOutputStream().write(FedProto.frame(event("GOOD-1")));
            await(() -> isStored("GOOD-1"), "a good event after a broken one was lost");
            assertFalse(isStored("LOOP-1"), "an event that started on this server came back in");
            String name = server.federation.connections().stream().filter(m -> "v1".equals(m.get("version"))).findFirst().orElseThrow().get("name").toString();
            assertTrue(server.federation.contacts(name).toString().contains("FarOne"));
            contact.contact = new FedProto.Contact(FedProto.DELETE, "FAR-1", "FarOne");
            s.getOutputStream().write(FedProto.frame(FedProto.encode(contact)));
            await(() -> !server.federation.contacts(name).toString().contains("FarOne"), "a contact that left is still listed");
            s.getOutputStream().write(ByteBuffer.allocate(Integer.BYTES).putInt(OVERSIZED).array());
            await(() -> server.federation.contacts(name).isEmpty() && server.federation.connections().stream().noneMatch(m -> "v1".equals(m.get("version"))),
                    "a partner that sent an oversized message stayed connected");
        }
        try (SSLSocket cut = connect(v1)) {
            await(() -> server.federation.connections().stream().anyMatch(m -> "v1".equals(m.get("version"))), "the second link is missing");
            cut.getOutputStream().write(new byte[] {0, 0, 0, 9, 1, 2});
        }
        await(() -> server.federation.connections().stream().noneMatch(m -> "v1".equals(m.get("version"))), "a cut-off message kept its link open");
    }

    /** A partner's own port that this server links to. */
    private static final class Partner implements AutoCloseable {
        final SSLServerSocket socket;

        Partner(Http2.Handler handler, String... protocols) throws Exception {
            SSLContext ctx = Tls.context(cert.key(), new X509Certificate[] {cert.cert()}, List.of(server.ca.cert()));
            socket = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket(0, 5, InetAddress.getLoopbackAddress());
            SSLParameters p = socket.getSSLParameters();
            p.setApplicationProtocols(protocols);
            socket.setSSLParameters(p);
            Thread.ofVirtual().start(() -> {
                while (!socket.isClosed()) {
                    try (SSLSocket s = (SSLSocket) socket.accept()) {
                        s.startHandshake();
                        if (handler != null) {
                            Http2.serve(s, handler);
                        }
                    } catch (IOException e) {
                        System.getLogger("partner").log(System.Logger.Level.DEBUG, "a link ended", e);
                    }
                }
            });
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private static void link(int port, Map<String, Object> more) throws IOException {
        server.federation.config.update(x -> {
            FedConfig.list(x, "outgoing").clear();
            if (port > 0) {
                Map<String, Object> o = Json.map("name", "Partner", "address", "127.0.0.1", "port", port, "protocolVersion", 2, "enabled", true, "reconnectInterval", 1);
                o.putAll(more);
                FedConfig.list(x, "outgoing").add(o);
            }
        });
        server.federation.apply();
    }

    private static void linkFails(Partner p, Map<String, Object> more, String reason) throws Exception {
        try {
            link(p.socket.getLocalPort(), more);
            await(() -> String.valueOf(server.federation.linkStatus("Partner").get("lastError")).contains(reason),
                    () -> "the link never said " + reason + " but " + server.federation.linkStatus("Partner"));
        } finally {
            link(0, Map.of());
        }
        assertEquals("DISABLED", server.federation.linkStatus("Partner").get("connectionStatusValue"));
    }

    @Test
    void aLinkSaysWhyItCannotOpen() throws Exception {
        try (Partner old = new Partner(null, "http/1.1")) {
            linkFails(old, Map.of(), "no_application_protocol");
        }
        try (Partner plain = new Partner(null)) {
            linkFails(plain, Map.of(), "the federate did not offer HTTP/2");
            linkFails(plain, Map.of("protocolVersion", 1), "the federate closed the connection");
        }
        try (Partner noToken = new Partner(st -> {
            Grpc.ServerCall c = new Grpc.ServerCall(st, MAX_MESSAGE);
            c.recv();
            c.send(FigProto.encodeToken(""));
            c.finish(Grpc.OK, null);
        }, "h2")) {
            linkFails(noToken, Map.of("token", "auto"), "the federate returned an empty token");
        }
        try (Partner ends = new Partner(st -> new Grpc.ServerCall(st, MAX_MESSAGE).finish(Grpc.OK, null), "h2")) {
            linkFails(ends, Map.of(), "Stream ended");
        }
        try (Partner refuses = new Partner(st -> new Grpc.ServerCall(st, MAX_MESSAGE).finish(Grpc.PERMISSION_DENIED, "go away"), "h2")) {
            linkFails(refuses, Map.of(), "go away");
        }
    }

    private static Partner answeringHealthChecksWith(byte[] answer) throws Exception {
        return new Partner(st -> {
            Grpc.ServerCall c = new Grpc.ServerCall(st, MAX_MESSAGE);
            if (c.path().endsWith("HealthCheck")) {
                c.send(answer);
                c.finish(Grpc.OK, null);
                return;
            }
            c.canceled().join();
        }, "h2");
    }

    @Test
    void aLinkEndsWhenThePartnerIsNotWell() throws Exception {
        try (Partner busy = answeringHealthChecksWith(FigProto.encodeHealth(FigProto.SERVING + 1))) {
            linkFails(busy, Map.of(), "the federate reports it is not serving");
        }
        try (Partner broken = answeringHealthChecksWith(new byte[] {(byte) 0xff})) {
            linkFails(broken, Map.of(), "health check failed: truncated varint");
        }
    }

    @Test
    void anAutomaticTokenIsAskedForAndSent() throws Exception {
        List<String> sent = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (Partner asks = new Partner(st -> {
            Grpc.ServerCall c = new Grpc.ServerCall(st, MAX_MESSAGE);
            if (c.path().endsWith("GetAuthTokenByX509")) {
                c.send(FigProto.encodeToken("fresh-token"));
                c.finish(Grpc.OK, null);
                return;
            }
            sent.add(String.valueOf(c.header("authorization")));
            c.canceled().join();
        }, "h2")) {
            link(asks.socket.getLocalPort(), Map.of("token", "auto"));
            await(() -> sent.contains("Bearer fresh-token"), "the token was not sent with the calls");
            await(() -> "CONNECTED".equals(server.federation.linkStatus("Partner").get("connectionStatusValue")), "the link did not open");
        } finally {
            link(0, Map.of());
        }
    }

    @Test
    void aPortInUseIsReportedAndRetriedLater() throws Exception {
        try (java.net.ServerSocket taken = new java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            server.federation.config.update(x -> {
                x.put("v1Port", taken.getLocalPort());
                x.put("v2Port", taken.getLocalPort());
            });
            server.federation.apply();
            assertTrue(server.federation.port() <= 0 && server.federation.v2Port() <= 0);
        } finally {
            server.federation.config.update(x -> {
                x.put("v1Port", v1);
                x.put("v2Port", v2);
            });
            server.federation.apply();
        }
        assertEquals(v1, server.federation.port());
        assertEquals(v2, server.federation.v2Port());
    }

    @Test
    void aFullServerTakesNoFederates() throws Exception {
        int before = server.config().maxClients;
        try (Partner partner = new Partner(null)) {
            server.config().maxClients = 0;
            linkFails(partner, Map.of("protocolVersion", 1), "this federate is not allowed in, or the server is full");
            assertEquals(List.of(), server.federation.sessionsList().stream().filter(s -> s.direction.equals("OUTBOUND")).toList(), "a refused federate is still listed");
        } finally {
            server.config().maxClients = before;
        }
    }

    @Test
    void aFederateThatLeftIsNotHeardAnymore() throws Exception {
        try (Http2 h = calls(v2)) {
            call(h, "HealthCheck", FigProto.encodeHealth(FigProto.SERVING));
            await(() -> !server.federation.sessionsList().isEmpty(), "the partner is not connected");
            assertEquals(List.of(), server.federation.contacts("somebody else"));
            Federation.Session session = server.federation.sessionsList().getFirst();
            session.client.close();
            server.federation.receive(session, event("TOO-LATE"));
            assertFalse(isStored("TOO-LATE"), "an event of a closed connection was taken");
        }
    }

    @Test
    void portsAreOpenedByHandWhenTheControlServiceCannotBeAsked() throws Exception {
        Path status = Files.createDirectories(server.agentFiles.results()).resolve("agent.json");
        Path requests = server.agentFiles.requests();
        Files.writeString(status, Json.write(Json.map("alive", Instant.now().toString())));
        Files.deleteIfExists(requests);
        Files.createDirectories(requests.getParent());
        Files.writeString(requests, "in the way");
        int other = freePort();
        try {
            server.federation.config.update(x -> x.put("v1Port", other));
            server.federation.apply();
            await(() -> isOpen(other), "the new port did not open");
        } finally {
            Files.delete(status);
            Files.delete(requests);
            server.federation.config.update(x -> x.put("v1Port", v1));
            server.federation.apply();
        }
    }

    private static boolean isOpen(int port) {
        try (java.net.Socket s = new java.net.Socket(InetAddress.getLoopbackAddress(), port)) {
            return s.isConnected();
        } catch (IOException e) {
            return false;
        }
    }

    @Test
    void aMessageInAnUnknownCompressionIsRefused() throws Exception {
        try (Http2 h = calls(v2)) {
            Http2.Stream call = h.open(Http2.fields(":method", "POST", ":scheme", "https", ":authority", "x", ":path", "/" + SERVICE.replaceFirst("^/", "") + "SendOneEvent",
                    "content-type", "application/grpc+proto", "te", "trailers", "grpc-encoding", "br"), false);
            byte[] squeezed = {1, 0, 0, 0, 1, 7};
            call.sendData(squeezed, 0, squeezed.length, true);
            assertEquals(0, call.input().readAllBytes().length);
            List<org.jtak.http2.Hpack.Field> end = call.trailers() == null || call.trailers().isEmpty() ? call.responseHeaders() : call.trailers();
            assertEquals(String.valueOf(Grpc.UNIMPLEMENTED), Http2.header(end, "grpc-status"));
        }
    }

    /** The settings change between the check of the certificate and the first message. */
    @Test
    void aPartnerDisabledWhileItConnectsIsLetGo() throws Exception {
        AtomicBoolean isWatched = new AtomicBoolean(true);
        server.broker.onConnect(client -> {
            if (client.kind.equals("federate") && isWatched.getAndSet(false)) {
                String id = FedConfig.norm(CertAuthority.fingerprint(cert.cert()));
                try {
                    server.federation.config.update(x -> FedConfig.list(x, "federates").add(Json.map("id", id, "name", "peer", "disabled", true, "enabled", false)));
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
        });
        try (SSLSocket old = connect(v1)) {
            assertEquals(-1, old.getInputStream().read(), "a disabled partner stayed connected");
            assertFalse(isWatched.get(), "the partner never got in");
        } finally {
            isWatched.set(false);
            disabled(false);
        }
    }
}
