package org.jtak.pki;

import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** PEM encoding of certificates and keys. */
public final class Pem {
    private static final Pattern BLOCK = Pattern.compile(
            "-----BEGIN ([A-Z0-9 ]+)-----([A-Za-z0-9+/=\\s]+)-----END \\1-----");

    private Pem() {
    }

    public static String encode(String label, byte[] der) {
        String b64 = Base64.getMimeEncoder(64, "\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                .encodeToString(der);
        return "-----BEGIN " + label + "-----\n" + b64 + "\n-----END " + label + "-----\n";
    }

    public static String certificate(X509Certificate c) {
        return encode("CERTIFICATE", der(c));
    }

    /** The bytes of a certificate, which one that was read or issued always has. */
    public static byte[] der(Certificate c) {
        try {
            return c.getEncoded();
        } catch (CertificateEncodingException e) {
            throw new IllegalStateException("the certificate cannot be written", e);
        }
    }

    /** The base64 body of a certificate without PEM armor, as TAK enrollment returns it. */
    public static String body(X509Certificate c) {
        return Base64.getEncoder().encodeToString(der(c));
    }

    public static String privateKey(PrivateKey k) {
        return encode("PRIVATE KEY", k.getEncoded());
    }

    /** Returns the decoded blocks with the given label. */
    public static List<byte[]> blocks(String pem, String label) {
        List<byte[]> out = new ArrayList<>();
        Matcher m = BLOCK.matcher(pem);
        while (m.find()) {
            if (m.group(1).equals(label)) {
                out.add(Base64.getMimeDecoder().decode(m.group(2)));
            }
        }
        return out;
    }

    public static List<X509Certificate> readCertificates(String pem) throws GeneralSecurityException {
        List<X509Certificate> out = new ArrayList<>();
        for (byte[] der : blocks(pem, "CERTIFICATE")) {
            out.add(CertAuthority.parse(der));
        }
        if (out.isEmpty()) {
            throw new GeneralSecurityException("no certificate found");
        }
        return out;
    }

    public static PrivateKey readPrivateKey(String pem) throws GeneralSecurityException {
        List<byte[]> b = blocks(pem, "PRIVATE KEY");
        if (b.isEmpty()) {
            throw new GeneralSecurityException("no PKCS#8 private key found");
        }
        return CertAuthority.decodePrivate(b.getFirst());
    }
}
