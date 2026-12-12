package org.jtak;

import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HardenedProfileTest {
    private static final String STRONG_PASSWORD = "Unit-Package-2026";

    private static Config hardened() throws IOException {
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.hardened = true;
        c.allowAnonymous = false;
        c.requireClientCert = true;
        c.tcpPort = 0;
        c.udpPort = 0;
        c.httpPort = 0;
        c.tlsPort = ServerTest.freePort();
        c.httpsPort = ServerTest.freePort();
        c.enrollPort = ServerTest.freePort();
        c.certPassword = STRONG_PASSWORD;
        c.video.put("enabled", false);
        return c;
    }

    // A TLS context that trusts the server's authority and has no client certificate to offer.
    private static SSLContext trusting(X509Certificate ca) throws Exception {
        java.security.KeyStore ts = java.security.KeyStore.getInstance("PKCS12");
        ts.load(null, null);
        ts.setCertificateEntry("ca", ca);
        javax.net.ssl.TrustManagerFactory tmf =
                javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ts);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    @Test
    void aContradictingSettingStopsTheServerFromStartingAndNamesEveryProblem(@TempDir Path dir) throws Exception {
        System.setProperty("jtak.localAgent", "false");
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.hardened = true;
        c.tcpPort = ServerTest.freePort();
        c.udpPort = ServerTest.freePort();
        c.httpPort = ServerTest.freePort();
        c.tlsPort = ServerTest.freePort();
        c.httpsPort = ServerTest.freePort();
        c.enrollPort = 0;
        c.save(dir.resolve("config.json"));
        try (Server s = new Server(dir, "test")) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, s::start);
            for (String setting : List.of("auth.allowAnonymous", "auth.requireClientCert", "ports.tcp", "ports.udp",
                    "ports.http", "certificates.password", "video.enabled")) {
                assertTrue(e.getMessage().contains(setting), "the refusal did not name " + setting + ": " + e.getMessage());
            }
            try (Socket plain = new Socket()) {
                assertThrows(IOException.class, () -> plain.connect(new java.net.InetSocketAddress("127.0.0.1", c.tcpPort), 500),
                        "a port opened although the server refused to start");
            }
        }
    }

    @Test
    void aHardenedServerTakesOnlyClientCertificatesAndKeepsItsSettingsHardened(@TempDir Path dir) throws Exception {
        System.setProperty("jtak.localAgent", "false");
        Config c = hardened();
        c.save(dir.resolve("config.json"));
        try (Server s = new Server(dir, "test")) {
            s.directory.putUser("alice", "alicepass1", false, List.of("Blue"), List.of("Blue"));
            s.start();
            URI version = URI.create("https://127.0.0.1:" + c.httpsPort + "/Marti/api/version");
            SSLContext trustOnly = trusting(s.ca.cert());
            HttpClient noCert = HttpClient.newBuilder().sslContext(trustOnly).connectTimeout(Duration.ofSeconds(5)).build();
            HttpRequest withPassword = HttpRequest.newBuilder(version).header("Authorization", "Basic "
                    + java.util.Base64.getEncoder().encodeToString("alice:alicepass1".getBytes())).build();
            assertThrows(IOException.class, () -> noCert.send(withPassword, HttpResponse.BodyHandlers.ofString()),
                    "the HTTPS port answered a caller without a client certificate");

            CertAuthority.Issued is = s.ca.issueClient("alice", Duration.ofDays(1));
            SSLContext alice = Tls.context(is.key(), new X509Certificate[] {is.cert()}, List.of(s.ca.cert()));
            HttpClient withCert = HttpClient.newBuilder().sslContext(alice).connectTimeout(Duration.ofSeconds(5)).build();
            assertEquals(200, withCert.send(HttpRequest.newBuilder(version).build(), HttpResponse.BodyHandlers.ofString())
                    .statusCode());

            Config weaker = Config.load(dir.resolve("config.json"));
            weaker.allowAnonymous = true;
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> s.updateConfig(weaker));
            assertTrue(refused.getMessage().contains("auth.allowAnonymous"), refused.getMessage());
            assertTrue(!Config.load(dir.resolve("config.json")).allowAnonymous, "the refused settings were saved");
            assertTrue(!s.config().allowAnonymous, "the refused settings took effect");

            int plainPort = ServerTest.freePort();
            Map<String, Object> input = Json.map("name", "plainfeed", "protocol", "tcp", "port", plainPort);
            s.inputs.save(input, null);
            assertTrue(s.inputs.stats(input).error().contains("hardened"), "a plain input opened: " + s.inputs.stats(input).error());
            try (Socket plain = new Socket()) {
                assertThrows(IOException.class, () -> plain.connect(new java.net.InetSocketAddress("127.0.0.1", plainPort), 500));
            }
        }
        assertTrue(Files.exists(dir.resolve("config.json")));
    }
}
