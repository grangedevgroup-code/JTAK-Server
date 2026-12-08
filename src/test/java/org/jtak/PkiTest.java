package org.jtak;

import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertPathValidator;
import java.security.cert.CertificateFactory;
import java.security.cert.PKIXParameters;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PkiTest {
    static void validate(X509Certificate leaf, X509Certificate ca) throws Exception {
        CertificateFactory f = CertificateFactory.getInstance("X.509");
        PKIXParameters p = new PKIXParameters(Set.of(new TrustAnchor(ca, null)));
        p.setRevocationEnabled(false);
        CertPathValidator.getInstance("PKIX").validate(f.generateCertPath(List.of(leaf)), p);
    }

    @Test
    void caIssuesValidCertificates(@TempDir Path dir) throws Exception {
        CertAuthority ca = CertAuthority.loadOrCreate(dir, "Org, Inc", "Unit", 2048);
        assertEquals("Org, Inc", ca.org());
        assertTrue(ca.cert().getBasicConstraints() >= 0);
        CertAuthority again = CertAuthority.loadOrCreate(dir, "x", "y", 2048);
        assertArrayEquals(ca.cert().getEncoded(), again.cert().getEncoded());

        CertAuthority.Issued server = ca.issueServer("takserver", List.of("tak.example.com", "10.0.0.5", "::1"),
                Duration.ofDays(365));
        validate(server.cert(), ca.cert());
        assertEquals(3, server.cert().getSubjectAlternativeNames().size());
        assertEquals("takserver", CertAuthority.commonName(server.cert()));
        assertTrue(server.cert().getExtendedKeyUsage().contains("1.3.6.1.5.5.7.3.1"));

        CertAuthority.Issued client = ca.issueClient("alice", Duration.ofDays(30));
        validate(client.cert(), ca.cert());
        assertEquals(-1, client.cert().getBasicConstraints());
        boolean[] ku = client.cert().getKeyUsage();
        assertTrue(ku[0] && ku[2] && !ku[5]);

        byte[] p12 = CertAuthority.keyStore("alice", client.key(), "atakatak".toCharArray(), client.cert(), ca.cert());
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(new ByteArrayInputStream(p12), "atakatak".toCharArray());
        assertTrue(ks.isKeyEntry("alice"));
    }

    @Test
    void signsKeytoolCsr(@TempDir Path dir) throws Exception {
        CertAuthority ca = CertAuthority.loadOrCreate(dir.resolve("ca"), "O", "OU", 2048);
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Path ks = dir.resolve("c.p12");
        run(keytool, "-genkeypair", "-alias", "c", "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=bob",
                "-keystore", ks.toString(), "-storepass", "changeit", "-storetype", "PKCS12");
        Path csr = dir.resolve("c.csr");
        run(keytool, "-certreq", "-alias", "c", "-keystore", ks.toString(), "-storepass", "changeit", "-file",
                csr.toString());
        CertAuthority.Csr req = CertAuthority.parseCsr(Files.readAllBytes(csr));
        assertEquals("bob", req.commonName());
        X509Certificate signed = ca.signClient(req.commonName(), req.publicKey(), Duration.ofDays(10));
        validate(signed, ca.cert());
        String body = Files.readString(csr).replaceAll("-----[^-]+-----", "").replaceAll("\\s", "");
        assertEquals("bob", CertAuthority.parseCsr(body.getBytes()).commonName());

        byte[] tampered = Files.readAllBytes(csr);
        String t = new String(tampered).replace("A", "B");
        assertThrows(GeneralSecurityException.class, () -> CertAuthority.parseCsr(t.getBytes()));
        assertEquals(1, Pem.readCertificates(Pem.certificate(signed)).size());
    }

    static void run(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertEquals(0, p.waitFor(), out);
    }
}
