package org.jtak;

import org.jtak.pki.CertAuthority;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.List;
import java.util.Map;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Let's Encrypt requests, checked against a local Pebble test authority when one is running. */
class AcmeTest {
    @Test
    void certificateRequestsAreSignedAndNameTheFirstDomain() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair k = g.generateKeyPair();
        java.lang.reflect.Method csr = org.jtak.pki.Acme.class.getDeclaredMethod("csr", List.class, KeyPair.class);
        csr.setAccessible(true);
        byte[] der = (byte[]) csr.invoke(null, List.of("tak.example.org", "www.example.org"), k);
        CertAuthority.Csr parsed = CertAuthority.parseCsr(der);
        assertEquals("tak.example.org", parsed.commonName());
        assertEquals(k.getPublic(), parsed.publicKey());
        String text = new String(der, java.nio.charset.StandardCharsets.ISO_8859_1);
        assertTrue(text.contains("www.example.org"), "the second name is missing from the request");
    }

    static X509Certificate served(int port, String sni) throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, new TrustManager[] {new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] c, String a) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] c, String a) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }}, null);
        try (SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket("127.0.0.1", port)) {
            SSLParameters p = s.getSSLParameters();
            p.setServerNames(sni == null ? List.of() : List.of(new SNIHostName(sni)));
            s.setSSLParameters(p);
            s.startHandshake();
            return (X509Certificate) s.getSession().getPeerCertificates()[0];
        }
    }

    @Test
    void pebbleIssuesACertificateThatTheEnrollmentPortShowsByName() throws Exception {
        String pebble = System.getenv("PEBBLE_DIR");
        assumeTrue(pebble != null && !pebble.isBlank(), "set PEBBLE_DIR to a running Pebble directory to run this test");
        System.setProperty("jtak.localAgent", "false");
        Path dir = Files.createTempDirectory("jtak-acme");
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = 0;
        c.udpPort = 0;
        c.tlsPort = 0;
        c.httpPort = FederationTest.freePort();
        c.httpsPort = 0;
        c.enrollPort = FederationTest.freePort();
        c.multicastEnabled = false;
        c.acme = new java.util.LinkedHashMap<>(Json.map("enabled", true, "email", "ops@example.org", "domains", List.of("jtak.test"),
                "directory", pebble, "challengePort", 5002, "trustFile", System.getenv("PEBBLE_TRUST")));
        c.save(dir.resolve("config.json"));
        Server s = new Server(dir, "test");
        X509Certificate byName;
        try {
            s.start();
            assertEquals("", s.letsEncrypt.renew(true));
            Map<String, Object> st = s.letsEncrypt.status();
            assertEquals(List.of("jtak.test"), st.get("names"), st.toString());
            byName = served(c.enrollPort, "jtak.test");
            assertTrue(byName.getSubjectAlternativeNames().toString().contains("jtak.test"), byName.toString());
            X509Certificate plain = served(c.enrollPort, null);
            assertEquals(s.ca.cert().getSubjectX500Principal(), plain.getIssuerX500Principal(), "clients without the name lost the CA certificate");
            assertTrue(Files.exists(dir.resolve("certs").resolve("acme.pem")));
        } finally {
            s.close();
        }
        Server again = new Server(dir, "test");
        try {
            again.start();
            assertEquals(byName.getSerialNumber(), served(c.enrollPort, "jtak.test").getSerialNumber(), "the certificate was not reloaded");
            assertEquals("", again.letsEncrypt.renew(false));
        } finally {
            again.close();
        }
    }
}
