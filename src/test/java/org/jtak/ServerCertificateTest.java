package org.jtak;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The server's certificates when their files are damaged, missing or do not belong together. */
class ServerCertificateTest {
    private static final Duration ONE_DAY = Duration.ofDays(1);

    @TempDir
    private Path dir;
    private Path certs;

    @BeforeEach
    void settings() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        certs = dir.resolve("certs");
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.save(dir.resolve("config.json"));
        open();
    }

    // Opens and closes the server without its ports, and returns the certificate it left behind.
    private X509Certificate open() throws Exception {
        new Server(dir, "test").close();
        X509Certificate cert = Pem.readCertificates(Files.readString(certs.resolve("server.pem"))).getFirst();
        assertTrue(CertAuthority.belongTogether(cert, Pem.readPrivateKey(Files.readString(certs.resolve("server-key.pem")))),
            "the server's key does not belong to its certificate");
        return cert;
    }

    @Test
    void aGoodCertificateIsKeptAndABrokenOneIsReplaced() throws Exception {
        X509Certificate first = open();
        assertEquals(first, open());
        CertAuthority other = CertAuthority.loadOrCreate(dir.resolve("other"), "O", "OU", 2048);
        Files.writeString(certs.resolve("server-key.pem"), Pem.privateKey(other.issueClient("x", ONE_DAY).key()));
        X509Certificate second = open();
        assertNotEquals(first, second, "a certificate was used with a key that is not its own");
        Files.writeString(certs.resolve("server.pem"), "");
        X509Certificate third = open();
        assertNotEquals(second, third);
        Files.writeString(certs.resolve("server.pem"), Pem.certificate(other.issueServer("takserver", List.of("127.0.0.1"), ONE_DAY).cert()));
        assertNotEquals(third, open(), "another authority's certificate was used");
    }

    @Test
    void anIncompleteAuthorityIsNeverReplacedByANewOne() throws Exception {
        Path key = certs.resolve("ca-key.pem");
        Path cert = certs.resolve("ca.pem");
        String good = Files.readString(key);
        Files.delete(cert);
        assertTrue(assertThrows(GeneralSecurityException.class, () -> new Server(dir, "test")).getMessage().contains("restore the missing one"));
        assertEquals(good, Files.readString(key), "the key of the old authority was overwritten");
        CertAuthority other = CertAuthority.loadOrCreate(dir.resolve("other"), "O", "OU", 2048);
        Files.writeString(cert, Pem.certificate(other.cert()));
        assertTrue(assertThrows(GeneralSecurityException.class, () -> new Server(dir, "test")).getMessage().contains("does not belong to"));
        assertEquals(good, Files.readString(key));
    }

    @Test
    void keysOfAnotherKindDoNotBelongToACertificate() throws Exception {
        CertAuthority ca = CertAuthority.loadOrCreate(certs, "O", "OU", 2048);
        java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("EC");
        assertEquals(false, CertAuthority.belongTogether(ca.cert(), g.generateKeyPair().getPrivate()));
    }
}
