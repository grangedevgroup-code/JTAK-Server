package org.jtak;

import org.jtak.FederationTest.Tak;
import org.jtak.cot.CotEvent;
import org.jtak.fed.FedConfig;
import org.jtak.fed.FigProto;
import org.jtak.http2.Grpc;
import org.jtak.http2.Http2;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import org.jtak.util.HeldMemory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Two servers federated over v2 (gRPC over HTTP/2), each with its own certificate authority. */
class FederationV2Test {
    private static final int LARGE_BYTES = 256 << 10;

    static Server c;
    static Server d;
    static int cTcp;
    static int dTcp;
    static int v2Port;

    @BeforeAll
    static void start() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        cTcp = FederationTest.freePort();
        dTcp = FederationTest.freePort();
        c = FederationTest.server("Charlie", cTcp);
        d = FederationTest.server("Delta", dTcp);
        c.start();
        d.start();
        v2Port = FederationTest.freePort();
        String cCa = Pem.certificate(c.ca.cert());
        String dCa = Pem.certificate(d.ca.cert());
        c.federation.config.update(x -> {
            x.put("enabled", true);
            x.put("v1Port", 0);
            x.put("v2Port", v2Port);
            FedConfig.list(x, "trustedCAs").add(dCa);
        });
        c.federation.apply();
        d.federation.config.update(x -> {
            x.put("enabled", true);
            x.put("v1Port", 0);
            x.put("v2Port", 0);
            FedConfig.list(x, "trustedCAs").add(cCa);
            FedConfig.list(x, "outgoing").add(Json.map("name", "Charlie", "address", "127.0.0.1", "port", v2Port,
                    "protocolVersion", 2, "enabled", true, "reconnectInterval", 1));
        });
        d.federation.apply();
        try {
            FederationTest.await(
                    () -> c.federation.connectedCount() == 1 && d.federation.connectedCount() == 1,
                    15_000);
        } catch (AssertionError e) {
            throw new AssertionError("link " + d.federation.linkStatus("Charlie"), e);
        }
    }

    @AfterAll
    static void stop() {
        d.close();
        c.close();
    }

    @Test
    void positionsCrossBothWaysOverV2() throws Exception {
        assertEquals("v2", c.federation.connections().getFirst().get("version"));
        assertEquals("v2", d.federation.connections().getFirst().get("version"));
        Object since = d.federation.connections().getFirst().get("since");
        Thread.sleep(2500);
        assertEquals(since, d.federation.connections().getFirst().get("since"),
                "the v2 link dropped and reconnected while idle past the handshake allowance");
        assertEquals("CONNECTED", d.federation.linkStatus("Charlie").get("connectionStatusValue"));
        try (Tak tc = new Tak(cTcp); Tak td = new Tak(dTcp)) {
            Thread.sleep(300);
            tc.sa("V2-CHARLIE-1", "CharlieOne");
            CotEvent got = td.next("a-f-G-U-C", "V2-CHARLIE-1", 5000);
            assertNotNull(got, "Delta never saw Charlie's position");
            assertEquals("CharlieOne", got.callsign());
            assertEquals(20.0, got.lon, 1e-9);

            td.sa("V2-DELTA-1", "DeltaOne");
            assertNotNull(tc.next("a-f-G-U-C", "V2-DELTA-1", 5000), "Charlie never saw Delta's position");
            assertNull(td.next("a-f-G-U-C", "V2-DELTA-1", 700), "Delta's own position came back through the federation");

            FederationTest.await(() -> d.federation.contacts("Charlie").stream().anyMatch(m -> "V2-CHARLIE-1".equals(m.get("uid"))), 5000);
            String id = d.federation.connections().getFirst().get("federateId").toString();
            assertEquals(java.util.List.of(true, true, true, false), java.util.stream.Stream.of(id, id.toUpperCase(java.util.Locale.ROOT).replace(':', '-'), "charlie", "Somebody else")
                    .map(who -> d.federation.contacts(who).stream().anyMatch(m -> "V2-CHARLIE-1".equals(m.get("uid")))).toList());
            tc.socket.close();
            assertNotNull(td.next("t-x-d-d", "V2-CHARLIE-1", 5000), "Delta was not told that Charlie's client left");
        }
    }

    @Test
    void untrustedServerGetsNoCalls() throws Exception {
        CertAuthority stranger = CertAuthority.loadOrCreate(Files.createTempDirectory("jtak-stranger2"), "X", "Y", 2048);
        CertAuthority.Issued is = stranger.issueServer("intruder", List.of("127.0.0.1"), Duration.ofDays(1));
        var ctx = Tls.context(is.key(), new X509Certificate[] {is.cert(), stranger.cert()}, List.of(c.ca.cert()));
        SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket("127.0.0.1", c.federation.v2Port());
        SSLParameters p = s.getSSLParameters();
        p.setApplicationProtocols(new String[] {"h2"});
        s.setSSLParameters(p);
        s.setSoTimeout(5000);
        assertThrows(IOException.class, () -> {
            s.startHandshake();
            try (Http2 h = Http2.client(s)) {
                Grpc.unary(h, "x", "/com.atakmap.FederatedChannel/getIdentity", List.of(), new byte[0], 1 << 20, 5);
            }
        });
        s.close();
        assertTrue(c.federation.connections().stream().noneMatch(m -> m.get("name").toString().contains("intruder")));
    }

    /** Official TAK Server clients wait for a SERVING stream update on the groups stream before they send any events. */
    @Test
    void groupStreamStartsWithServing() throws Exception {
        var dctx = d.federationContext(List.of(c.ca.cert()));
        SSLSocket s = (SSLSocket) dctx.getSocketFactory().createSocket("127.0.0.1", c.federation.v2Port());
        SSLParameters p = s.getSSLParameters();
        p.setApplicationProtocols(new String[] {"h2"});
        s.setSSLParameters(p);
        s.setSoTimeout(5000);
        s.startHandshake();
        try (Http2 h = Http2.client(s);
             Grpc.ClientCall call = Grpc.ClientCall.open(h, "x", "/com.atakmap.FederatedChannel/ServerFederateGroupsStream", List.of(), 1 << 20)) {
            call.send(new byte[0]);
            call.closeSend();
            byte[] first = call.recv();
            org.jtak.proto.Wire.Reader r = new org.jtak.proto.Wire.Reader(first);
            assertTrue(r.next(), "the first groups message is empty");
            assertEquals(1, r.field, "the first groups message is not a stream update");
            org.jtak.proto.Wire.Reader health = r.sub();
            assertTrue(health.next());
            assertEquals(FigProto.SERVING, (int) health.varint());
        }
    }

    @Test
    void unknownMethodsAnswerUnimplemented() throws Exception {
        var dctx = d.federationContext(List.of(c.ca.cert()));
        SSLSocket s = (SSLSocket) dctx.getSocketFactory().createSocket("127.0.0.1", c.federation.v2Port());
        SSLParameters p = s.getSSLParameters();
        p.setApplicationProtocols(new String[] {"h2"});
        s.setSSLParameters(p);
        s.startHandshake();
        assertEquals("h2", s.getApplicationProtocol());
        try (Http2 h = Http2.client(s)) {
            Grpc.Status e = assertThrows(Grpc.Status.class,
                    () -> Grpc.unary(h, "x", "/com.atakmap.FederatedChannel/NoSuchCall", List.of(), new byte[0], 1 << 20, 5));
            assertEquals(Grpc.UNIMPLEMENTED, e.code);
            byte[] id = Grpc.unary(h, "x", "/com.atakmap.FederatedChannel/getIdentity", List.of(), new byte[0], 1 << 20, 5);
            assertTrue(new String(id, java.nio.charset.StandardCharsets.UTF_8).contains("Charlie"));
        }
    }

    private static SSLSocket h2(javax.net.ssl.SSLContext ctx, int port) throws IOException {
        SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket("127.0.0.1", port);
        SSLParameters p = s.getSSLParameters();
        p.setApplicationProtocols(new String[] {"h2"});
        s.setSSLParameters(p);
        s.setSoTimeout(10_000);
        s.startHandshake();
        return s;
    }

    private static javax.net.ssl.SSLContext trustOnly(X509Certificate ca) throws Exception {
        java.security.KeyStore ts = java.security.KeyStore.getInstance("PKCS12");
        ts.load(null, null);
        ts.setCertificateEntry("ca", ca);
        javax.net.ssl.TrustManagerFactory tmf =
                javax.net.ssl.TrustManagerFactory.getInstance(
                        javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ts);
        javax.net.ssl.SSLContext ctx = javax.net.ssl.SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    @Test
    void tokensAreIssuedOnlyToAllowedCasAndOpenTheTokenPort() throws Exception {
        int tokenPort = FederationTest.freePort();
        String dCaFp = FedConfig.norm(CertAuthority.fingerprint(d.ca.cert()));
        c.federation.config.update(x -> x.put("tokenAuth", Json.map("enabled", true, "port", tokenPort)));
        c.federation.apply();
        FederationTest.await(() -> c.federation.tokenPort() == tokenPort, 5000);
        byte[] blob = FigProto.encodeBlob(new FigProto.Blob(1, d.serverCert().getEncoded(), ""));
        String svc = "/com.atakmap.FederatedChannel/";
        try (Http2 h = Http2.client(h2(d.federationContext(List.of(c.ca.cert())), c.federation.v2Port()))) {
            Grpc.Status no =
                    assertThrows(
                            Grpc.Status.class,
                            () ->
                                    Grpc.unary(
                                            h,
                                            "x",
                                            svc + "GetAuthTokenByX509",
                                            List.of(),
                                            blob,
                                            1 << 20,
                                            5));
            assertEquals(Grpc.PERMISSION_DENIED, no.code);
            byte[] other = FigProto.encodeBlob(new FigProto.Blob(1, c.serverCert().getEncoded(), ""));
            c.federation.config.update(x -> FedConfig.list(x, "federateCAs").add(Json.map("fingerprint", dCaFp, "allowTokenAuth", true, "tokenAuthDays", 1)));
            Grpc.Status wrong =
                    assertThrows(
                            Grpc.Status.class,
                            () ->
                                    Grpc.unary(
                                            h,
                                            "x",
                                            svc + "GetAuthTokenByX509",
                                            List.of(),
                                            other,
                                            1 << 20,
                                            5));
            assertEquals(Grpc.UNAUTHENTICATED, wrong.code);
            String token = FigProto.decodeToken(Grpc.unary(h, "x", svc + "GetAuthTokenByX509", List.of(), blob, 1 << 20, 5));
            assertEquals(3, token.split("\\.").length);

            try (Http2 t = Http2.client(h2(trustOnly(c.ca.cert()), tokenPort))) {
                byte[] health = FigProto.encodeHealth(FigProto.SERVING);
                Grpc.Status none =
                        assertThrows(
                                Grpc.Status.class,
                                () ->
                                        Grpc.unary(
                                                t,
                                                "x",
                                                svc + "HealthCheck",
                                                List.of(),
                                                health,
                                                1 << 20,
                                                5));
                assertEquals(Grpc.UNAUTHENTICATED, none.code);
                String forged = token.substring(0, token.lastIndexOf('.') + 1) + "AAAA";
                Grpc.Status bad = assertThrows(Grpc.Status.class, () -> Grpc.unary(t, "x", svc + "HealthCheck",
                        Http2.fields("authorization", "Bearer " + forged), health, 1 << 20, 5));
                assertEquals(Grpc.UNAUTHENTICATED, bad.code);
                byte[] ok = Grpc.unary(t, "x", svc + "HealthCheck", Http2.fields("authorization", "Bearer " + token), health, 1 << 20, 5);
                assertEquals(FigProto.SERVING, FigProto.decodeHealth(ok));
            }
            assertUnfinishedCallCountsForPartner(h2(trustOnly(c.ca.cert()), tokenPort), "Bearer " + token);
            assertUnfinishedCallCountsForPartner(h2(d.federationContext(List.of(c.ca.cert())), c.federation.v2Port()), "none");
        } finally {
            c.federation.config.update(x -> FedConfig.list(x, "federateCAs").clear());
        }
    }

    private static void assertUnfinishedCallCountsForPartner(SSLSocket socket, String authorization) throws Exception {
        try (Http2 connection = Http2.client(socket)) {
            Http2.Stream call = connection.open(Http2.fields(":method", "POST", ":scheme", "https", ":authority", "x", ":path",
                    "/com.atakmap.FederatedChannel/HealthCheck", "content-type", "application/grpc", "authorization", authorization), false);
            // A message starts with a byte for its compression and four for its length.
            byte[] unfinished = ByteBuffer.allocate(LARGE_BYTES).put((byte) 0).putInt(LARGE_BYTES).array();
            call.sendData(unfinished, 0, unfinished.length, false);
            HeldMemory.assertHeldBySignedIn(LARGE_BYTES);
            call.reset(Http2.CANCEL);
        }
    }

    @Test
    void aSavedTokenLinksAServerWithoutACertificate() throws Exception {
        int tokenPort = FederationTest.freePort();
        c.federation.config.update(x -> x.put("tokenAuth", Json.map("enabled", true, "port", tokenPort)));
        c.federation.apply();
        int eTcp = FederationTest.freePort();
        Server e = FederationTest.server("Echo", eTcp);
        e.start();
        try {
            String token = c.federation.tokens().sign("Echo", "", "", 0);
            c.federation.config.update(x -> FedConfig.list(x, "federates").add(Json.map("id", "token:Echo", "name", "Echo", "tokenFederate", true)));
            e.federation.config.update(x -> {
                x.put("enabled", true);
                x.put("v1Port", 0);
                x.put("v2Port", 0);
                FedConfig.list(x, "trustedCAs").add(Pem.certificate(c.ca.cert()));
                FedConfig.list(x, "outgoing").add(Json.map("name", "Charlie", "address", "127.0.0.1", "port", tokenPort,
                        "protocolVersion", 2, "enabled", true, "reconnectInterval", 1, "token", token));
            });
            e.federation.apply();
            FederationTest.await(() -> "CONNECTED".equals(e.federation.linkStatus("Charlie").get("connectionStatusValue")), 15_000);
            FederationTest.await(() -> c.federation.connections().stream().anyMatch(m -> "Echo".equals(m.get("name"))), 5000);
            try (Tak te = new Tak(eTcp); Tak tc = new Tak(cTcp)) {
                Thread.sleep(300);
                te.sa("V2-ECHO-1", "EchoOne");
                assertNotNull(tc.next("a-f-G-U-C", "V2-ECHO-1", 5000), "Charlie never saw Echo's position over the token link");
            }
        } finally {
            e.close();
            c.federation.config.update(x -> FedConfig.list(x, "federates").clear());
            c.federation.apply();
        }
    }
}
