package org.jtak.net;

import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import javax.net.ssl.SNIHostName;

import org.jtak.pki.CertAuthority;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/** Which certificate the server shows for the name a client asks for. */
class ServerNamesTest {
    private static boolean covers(X509Certificate cert, String host) {
        return Tls.Keys.covers(cert, List.of(new SNIHostName(host)));
    }

    @Test
    void aPublicCertificateIsShownForItsOwnNames(@TempDir Path dir) throws Exception {
        CertAuthority ca = CertAuthority.loadOrCreate(dir, "Org", "Unit", 2048);
        CertAuthority.Issued own = ca.issueServer("own", List.of("127.0.0.1"), Duration.ofDays(1));
        CertAuthority.Issued open = ca.issueServer("open", List.of("tak.example.com", "*.maps.example.com"), Duration.ofDays(1));
        Map<String, Boolean> names = Map.of("tak.example.com", true, "TAK.example.com", true, "a.maps.example.com", true,
                "maps.example.com", false, "a.b.maps.example.com", false, "other.example.org", false);
        names.forEach((name, covered) -> assertEquals(covered, covers(open.cert(), name), name));
        assertFalse(Tls.Keys.covers(open.cert(), List.of()));
        assertFalse(covers(ca.issueClient("no-names", Duration.ofDays(1)).cert(), "no-names.example"));
        assertFalse(covers(ca.issueServer("late", List.of("tak.example.com"), Duration.ofDays(-1)).cert(), "tak.example.com"));

        Tls.Keys keys = new Tls.Keys(own.key(), new X509Certificate[] {own.cert()});
        assertNull(keys.getCertificateChain("public"));
        keys.setPublic(open.key(), new X509Certificate[] {open.cert()});
        assertSame(own.key(), keys.getPrivateKey("server"));
        assertSame(open.key(), keys.getPrivateKey("public"));
        assertNull(keys.getPrivateKey("none"));
        assertNull(keys.getCertificateChain("none"));
        assertArrayEquals(new X509Certificate[] {open.cert()}, keys.getCertificateChain("public"));
        assertArrayEquals(new String[] {"server"}, keys.getServerAliases("RSA", null));
        assertArrayEquals(new String[] {"server"}, keys.getClientAliases("RSA", null));
        assertEquals("server", keys.chooseServerAlias("RSA", null, null));
        assertNull(keys.chooseServerAlias("EC", null, null));
        assertEquals("server", keys.chooseEngineServerAlias("RSA", null, Tls.context(keys, List.of(ca.cert())).createSSLEngine()));
        javax.net.ssl.SNIServerName unknownKind = new javax.net.ssl.SNIServerName(9, new byte[] {1}) { };
        assertFalse(Tls.Keys.covers(open.cert(), List.of(unknownKind)));
        assertFalse(Tls.Keys.wildcardCovers("*.maps.example.com", ".maps.example.com"));
        java.security.cert.X509Certificate mixed = ca.issueServer("mixed", List.of("tak.example", "192.0.2.7"), java.time.Duration.ofDays(1)).cert();
        assertEquals(List.of(List.of("tak.example"), 2), List.of(org.jtak.pki.CertAuthority.dnsNamesOf(mixed), org.jtak.pki.CertAuthority.hostsOf(mixed).size()));
        keys.setPublic(null, null);
        assertNull(keys.getPrivateKey("public"));
        assertNull(keys.getCertificateChain("public"));
    }

    private static String shown(CertAuthority ca, CertAuthority.Issued client, int port, String name) throws Exception {
        // A context of its own keeps a session of an earlier connection from being taken up again.
        javax.net.ssl.SSLContext context = Tls.context(client.key(), new X509Certificate[] {client.cert()}, List.of(ca.cert()));
        try (javax.net.ssl.SSLSocket s = (javax.net.ssl.SSLSocket) context.getSocketFactory().createSocket("127.0.0.1", port)) {
            javax.net.ssl.SSLParameters asked = s.getSSLParameters();
            asked.setServerNames(List.of(new SNIHostName(name)));
            s.setSSLParameters(asked);
            s.startHandshake();
            return CertAuthority.commonName((X509Certificate) s.getSession().getPeerCertificates()[0]);
        }
    }

    @Test
    void aConnectionGetsTheCertificateForTheNameItAsksFor(@TempDir Path dir) throws Exception {
        CertAuthority ca = CertAuthority.loadOrCreate(dir, "Org", "Unit", 2048);
        CertAuthority.Issued own = ca.issueServer("own", List.of("127.0.0.1"), Duration.ofDays(1));
        CertAuthority.Issued open = ca.issueServer("open", List.of("tak.example.com"), Duration.ofDays(1));
        Tls.Keys keys = new Tls.Keys(own.key(), new X509Certificate[] {own.cert()});
        keys.setPublic(open.key(), new X509Certificate[] {open.cert()});
        CertAuthority.Issued client = ca.issueClient("client", Duration.ofDays(1));
        try (javax.net.ssl.SSLServerSocket listener = (javax.net.ssl.SSLServerSocket) Tls.context(keys, List.of(ca.cert())).getServerSocketFactory()
                .createServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> {
                while (!listener.isClosed()) {
                    try (javax.net.ssl.SSLSocket s = (javax.net.ssl.SSLSocket) listener.accept()) {
                        s.startHandshake();
                        s.getInputStream().read();
                    } catch (java.io.IOException e) {
                        System.getLogger("names").log(System.Logger.Level.DEBUG, "a connection ended", e);
                    }
                }
            });
            assertEquals("open", shown(ca, client, listener.getLocalPort(), "tak.example.com"));
            assertEquals("own", shown(ca, client, listener.getLocalPort(), "other.example.com"));
        }
    }
}
