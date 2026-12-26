package org.jtak.pki;

import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import javax.security.auth.x500.X500Principal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Names, host lists and signatures of the certificates this server issues. */
class CertificatesTest {
    private static final Duration DAY = Duration.ofDays(1);
    @TempDir
    Path dir;

    private CertAuthority authority(String folder) throws Exception {
        return CertAuthority.loadOrCreate(dir.resolve(folder), "Field", "Test", 2048);
    }

    @Test
    void specialCharactersInNamesAreKept() {
        for (String name : List.of("Smith, Ann", "a+b=c", "\"quoted\"", "back\\slash", "<x>;#1", " spaces ", "Zo\u00eb")) {
            X500Principal p = CertAuthority.name(name, "Org, Inc", "Unit #2");
            assertEquals(name, CertAuthority.attribute(p, "CN"));
            assertEquals("Org, Inc", CertAuthority.attribute(p, "O"));
            assertEquals("Unit #2", CertAuthority.attribute(p, "OU"));
        }
        assertEquals("ab", CertAuthority.attribute(CertAuthority.name("a\r\nb\u0000", null, " "), "CN"));
        assertEquals("", CertAuthority.attribute(CertAuthority.name("a", null, null), "O"));
    }

    @Test
    void onlyUsableHostsAreNamed() throws Exception {
        X509Certificate cert = authority("ca").issueServer("tak", Arrays.asList(null, " ", "999.1.1.1", "tak.example", "10.0.0.5", "::1"), DAY).cert();
        assertEquals(List.of(List.of(2, "tak.example"), List.of(7, "10.0.0.5"), List.of(7, "0:0:0:0:0:0:0:1")), List.copyOf(cert.getSubjectAlternativeNames()));
    }

    @Test
    void anAuthorityWithTheSameNameIsNotTheSameAuthority() throws Exception {
        CertAuthority authority = authority("ca");
        X509Certificate device = authority.issueClient("ann", DAY).cert();
        X509Certificate sameName = authority.issueClient(CertAuthority.commonName(authority.cert()), DAY).cert();
        assertEquals(authority.cert().getSubjectX500Principal(), sameName.getSubjectX500Principal());
        assertTrue(CertAuthority.signed(device, authority.cert()));
        assertFalse(CertAuthority.signed(device, sameName));
        assertFalse(CertAuthority.signed(device, device));
    }

    @Test
    void certificatesAreWrittenTheSameWayEverywhere() throws Exception {
        X509Certificate cert = authority("ca").cert();
        assertArrayEquals(cert.getEncoded(), Pem.der(cert));
        assertEquals(List.of(cert), Pem.readCertificates(Pem.certificate(cert)));
        assertEquals(List.of(cert), Pem.readCertificates("-----BEGIN CERTIFICATE-----\n" + Pem.body(cert) + "\n-----END CERTIFICATE-----"));
        assertTrue(CertAuthority.fingerprint(cert).matches("([0-9A-F]{2}:){31}[0-9A-F]{2}"));
        assertEquals("no PKCS#8 private key found", assertThrows(GeneralSecurityException.class, () -> Pem.readPrivateKey(Pem.certificate(cert))).getMessage());
        assertEquals("no certificate found", assertThrows(GeneralSecurityException.class, () -> Pem.readCertificates("")).getMessage());
    }

    @Test
    void aCertificateThatCannotBeWrittenIsReported() {
        Certificate broken = new Certificate("X.509") {
            private static final long serialVersionUID = 1L;

            @Override
            public byte[] getEncoded() throws CertificateEncodingException {
                throw new CertificateEncodingException("broken");
            }

            @Override
            public void verify(PublicKey key) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void verify(PublicKey key, String provider) {
                throw new UnsupportedOperationException();
            }

            @Override
            public String toString() {
                return "broken";
            }

            @Override
            public PublicKey getPublicKey() {
                throw new UnsupportedOperationException();
            }
        };
        assertEquals("the certificate cannot be written", assertThrows(IllegalStateException.class, () -> Pem.der(broken)).getMessage());
    }

    private static X500Principal encoded(String hex) {
        return new X500Principal(java.util.HexFormat.of().parseHex(hex));
    }

    @Test
    void namesInAnOddEncodingAreRead() {
        assertEquals("", CertAuthority.attribute(encoded("300c310a30080603550403040178"), "CN"), "a name that is not a text has no stable form");
        X500Principal withSerial = encoded("30173115300806035504031301783009060355040513023132");
        assertEquals("x", CertAuthority.attribute(withSerial, "CN"), "a name beside a serial number was missed");
        assertEquals("", CertAuthority.attribute(new X500Principal(""), "CN"));
    }

    @Test
    void theAuthorityIsFoundThroughTheCertificatesInBetween() throws Exception {
        CertAuthority root = authority("root");
        CertAuthority other = CertAuthority.loadOrCreate(dir.resolve("other"), "Other", "Test", 2048);
        X509Certificate device = root.issueClient("ann", DAY).cert();
        X509Certificate[] alone = {device};
        assertEquals(root.cert(), CertAuthority.authorityOf(alone, List.of(other.cert(), root.cert())));
        assertEquals(null, CertAuthority.authorityOf(alone, List.of(other.cert())));
        X509Certificate[] chain = {device, root.cert()};
        assertEquals(null, CertAuthority.authorityOf(chain, List.of(other.cert())));
        X509Certificate[] self = {root.cert()};
        assertEquals(root.cert(), CertAuthority.authorityOf(self, List.of(root.cert())));
    }

    /** A partner may send its certificates in any order, and each step must be signed by the next. */
    @Test
    void aDeviceOfAnAuthorityInBetweenBelongsToTheTrustedOne() throws Exception {
        CertAuthority root = authority("root");
        CertAuthority upper = authority("upper");
        CertAuthority lower = authority("lower");
        X509Certificate device = lower.issueClient("ann", DAY).cert();
        X509Certificate upperByRoot = root.signClient(CertAuthority.commonName(upper.cert()), upper.cert().getPublicKey(), DAY);
        X509Certificate lowerByUpper = upper.signClient(CertAuthority.commonName(lower.cert()), lower.cert().getPublicKey(), DAY);
        List<X509Certificate> trusted = List.of(root.cert());
        assertEquals(root.cert(), CertAuthority.authorityOf(new X509Certificate[] {device, lowerByUpper, upperByRoot}, trusted));
        assertEquals(root.cert(), CertAuthority.authorityOf(new X509Certificate[] {device, upperByRoot, lowerByUpper}, trusted));
        assertEquals(null, CertAuthority.authorityOf(new X509Certificate[] {device, upperByRoot}, trusted), "a missing step was accepted");
    }

    @Test
    void aChainThatLeadsNowhereOrInACircleEnds() throws Exception {
        CertAuthority one = authority("one");
        CertAuthority two = authority("two");
        X509Certificate device = one.issueClient("ann", DAY).cert();
        List<X509Certificate> trusted = List.of(authority("three").cert());
        assertEquals(null, CertAuthority.authorityOf(new X509Certificate[] {device, two.cert()}, trusted));
        X509Certificate oneByTwo = two.signClient(CertAuthority.commonName(one.cert()), one.cert().getPublicKey(), DAY);
        X509Certificate twoByOne = one.signClient(CertAuthority.commonName(two.cert()), two.cert().getPublicKey(), DAY);
        assertTrue(CertAuthority.signed(oneByTwo, twoByOne) && CertAuthority.signed(twoByOne, oneByTwo));
        assertEquals(null, CertAuthority.authorityOf(new X509Certificate[] {oneByTwo, twoByOne}, trusted));
        assertEquals("", CertAuthority.attribute(CertAuthority.name("a", " ", null), "O"));
    }

    @Test
    void anAuthorityWithHalfItsFilesIsRefused() throws Exception {
        for (String lost : List.of("ca.pem", "ca-key.pem")) {
            authority(lost);
            java.nio.file.Files.delete(dir.resolve(lost).resolve(lost));
            assertTrue(assertThrows(GeneralSecurityException.class, () -> authority(lost)).getMessage().contains("needs both ca.pem and ca-key.pem"));
        }
    }

    @Test
    void anAuthorityWithACurveKeyIssuesCertificates() throws Exception {
        Path store = dir.resolve("curve.p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Process made = new ProcessBuilder(keytool, "-genkeypair", "-alias", "ca", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=Curve CA", "-ext", "bc=ca:true",
                "-keystore", store.toString(), "-storepass", "changeit", "-storetype", "PKCS12").redirectErrorStream(true).start();
        String said = new String(made.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0, made.waitFor(), said);
        java.security.KeyStore keys = java.security.KeyStore.getInstance(store.toFile(), "changeit".toCharArray());
        Path folder = java.nio.file.Files.createDirectories(dir.resolve("curve"));
        java.nio.file.Files.writeString(folder.resolve("ca.pem"), Pem.certificate((X509Certificate) keys.getCertificate("ca")));
        java.nio.file.Files.writeString(folder.resolve("ca-key.pem"), Pem.privateKey((java.security.PrivateKey) keys.getKey("ca", "changeit".toCharArray())));
        CertAuthority curve = authority("curve");
        X509Certificate device = curve.issueClient("ann", DAY).cert();
        device.verify(curve.cert().getPublicKey());
        assertEquals("SHA256withECDSA", device.getSigAlgName());
        assertTrue(CertAuthority.signed(device, curve.cert()));
    }

    @Test
    void keyFilesUseTheChosenEncryption() throws Exception {
        CertAuthority.Issued ann = authority("ca").issueClient("ann", DAY);
        java.util.HexFormat hex = java.util.HexFormat.of();
        String tripleDes = hex.formatHex(Der.oid("1.2.840.113549.1.12.1.3"));
        String aes256 = hex.formatHex(Der.oid("2.16.840.1.101.3.4.1.42"));
        try {
            for (boolean compatible : new boolean[] {true, false}) {
                CertAuthority.useCompatiblePkcs12(compatible);
                byte[] file = CertAuthority.keyStore("ann", ann.key(), "secret".toCharArray(), ann.cert());
                assertEquals(List.of(compatible, !compatible), List.of(hex.formatHex(file).contains(tripleDes), hex.formatHex(file).contains(aes256)));
                java.security.KeyStore read = java.security.KeyStore.getInstance("PKCS12");
                read.load(new java.io.ByteArrayInputStream(file), "secret".toCharArray());
                assertEquals(ann.key(), read.getKey("ann", "secret".toCharArray()));
            }
        } finally {
            // These are also the settings of a Java that nobody changed.
            CertAuthority.useCompatiblePkcs12(false);
        }
    }
}
