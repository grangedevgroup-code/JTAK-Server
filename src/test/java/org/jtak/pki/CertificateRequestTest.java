package org.jtak.pki;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.EllipticCurve;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import javax.security.auth.x500.X500Principal;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Certificate requests from devices, with each signature kind and each way a request can be wrong. */
class CertificateRequestTest {
    private static final String SHA256_WITH_RSA = "1.2.840.113549.1.1.11";
    private static final String SHA256_WITH_ECDSA = "1.2.840.10045.4.3.2";
    private static final int RSA_BITS = 2048;
    private static final int EC_BITS = 256;

    private static KeyPair key(String kind, int bits) throws GeneralSecurityException {
        KeyPairGenerator g = KeyPairGenerator.getInstance(kind);
        g.initialize(bits);
        return g.generateKeyPair();
    }

    private static byte[] request(KeyPair key, String algorithm, String oid) throws GeneralSecurityException {
        return CertificateRequests.request("CN=bob,O=Team", key, algorithm, oid);
    }

    private static void refused(String why, byte[] request) {
        String said = assertThrows(GeneralSecurityException.class, () -> CertAuthority.parseCsr(request), why).getMessage();
        assertTrue(said.contains(why), said);
    }

    @Test
    void everySupportedSignatureIsChecked() throws Exception {
        KeyPair rsa = key("RSA", RSA_BITS);
        KeyPair ec = key("EC", EC_BITS);
        Map<String, String> kinds = Map.of("SHA1withRSA", "1.2.840.113549.1.1.5", "SHA256withRSA", SHA256_WITH_RSA,
            "SHA384withRSA", "1.2.840.113549.1.1.12", "SHA512withRSA", "1.2.840.113549.1.1.13", "SHA256withECDSA", SHA256_WITH_ECDSA,
            "SHA384withECDSA", "1.2.840.10045.4.3.3", "SHA512withECDSA", "1.2.840.10045.4.3.4");
        for (Map.Entry<String, String> kind : kinds.entrySet()) {
            KeyPair key = kind.getKey().endsWith("RSA") ? rsa : ec;
            CertAuthority.Csr read = CertAuthority.parseCsr(request(key, kind.getKey(), kind.getValue()));
            assertEquals(List.of("bob", key.getPublic()), List.of(read.commonName(), read.publicKey()), kind.getKey());
        }
        refused("does not verify", request(rsa, "SHA512withRSA", SHA256_WITH_RSA));
    }

    // A key on a curve of this many bits, which Java itself no longer reads.
    private static ECPublicKey curveKey(int bits) {
        BigInteger prime = BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE);
        ECPoint point = new ECPoint(BigInteger.ONE, BigInteger.ONE);
        ECParameterSpec curve = new ECParameterSpec(new EllipticCurve(new ECFieldFp(prime), BigInteger.ONE, BigInteger.ONE), point, BigInteger.TEN, 1);
        return new ECPublicKey() {
            private static final long serialVersionUID = 1L;

            @Override
            public ECPoint getW() {
                return point;
            }

            @Override
            public ECParameterSpec getParams() {
                return curve;
            }

            @Override
            public String getAlgorithm() {
                return "EC";
            }

            @Override
            public String getFormat() {
                return "X.509";
            }

            @Override
            public byte[] getEncoded() {
                return new byte[0];
            }
        };
    }

    @Test
    void smallCurvesAreRefused() throws Exception {
        CertAuthority.checkStrength(curveKey(EC_BITS));
        assertEquals("EC keys must be at least 256 bits", assertThrows(GeneralSecurityException.class, () -> CertAuthority.checkStrength(curveKey(224))).getMessage());
    }

    @Test
    void weakAndUnknownKeysAreRefused() throws Exception {
        refused("at least 2048 bits", request(key("RSA", RSA_BITS / 2), "SHA256withRSA", SHA256_WITH_RSA));
        refused("unsupported key type", request(KeyPairGenerator.getInstance("Ed25519").generateKeyPair(), "Ed25519", SHA256_WITH_RSA));
        refused("unsupported signature algorithm 1.2.3.4", request(key("EC", EC_BITS), "SHA256withECDSA", "1.2.3.4"));
    }

    @Test
    void damagedRequestsSayWhatIsWrong() throws Exception {
        refused("not valid base64", "AAAA=A".getBytes(StandardCharsets.US_ASCII));
        byte[] part = Der.octets(new byte[] {-1});
        refused("not a certificate request", Der.seq(part));
        refused("not a certificate request", Der.set(part, part, part));
        byte[] withoutKeyType = Der.seq(Der.integer(0), Der.seq(), Der.seq(Der.seq(), Der.bits(new byte[1])));
        refused("a part is missing", Der.seq(withoutKeyType, Der.seq(Der.oid(SHA256_WITH_RSA)), Der.bits(new byte[1])));
        refused("info is incomplete", Der.seq(Der.seq(Der.integer(0)), Der.seq(Der.oid(SHA256_WITH_RSA)), Der.bits(new byte[1])));
        byte[] whole = request(key("EC", EC_BITS), "SHA256withECDSA", SHA256_WITH_ECDSA);
        for (int length = 0; length < whole.length; length++) {
            byte[] cut = Arrays.copyOf(whole, length);
            assertThrows(GeneralSecurityException.class, () -> CertAuthority.parseCsr(cut), cut.length + " bytes of " + whole.length);
        }
        String text = Base64.getMimeEncoder().encodeToString(whole);
        assertEquals("bob", CertAuthority.parseCsr(text.getBytes(StandardCharsets.US_ASCII)).commonName());
    }

    @Test
    void namesAreReadFromTheSubject() {
        X500Principal subject = new X500Principal("CN=bob\\, the builder,O=Team,C=US");
        assertEquals("bob, the builder", CertAuthority.attribute(subject, "cn"));
        assertEquals("", CertAuthority.attribute(subject, "OU"));
    }
}
