package org.jtak.pki;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import javax.security.auth.x500.X500Principal;
import org.jtak.util.Digests;
import org.jtak.util.PrivateFiles;

/** The server's own certificate authority, stored as PEM files in the data folder. */
public final class CertAuthority {
    // The kinds of names a certificate lists, as RFC 5280 numbers them.
    private static final int DNS_NAME = 2;
    private static final int IP_ADDRESS = 7;
    private static final java.util.logging.Logger LOG = java.util.logging.Logger.getLogger(CertAuthority.class.getName());
    private static final int CA_VALIDITY_DAYS = 3650;
    // Serial numbers are random, positive and under 20 bytes.
    private static final int SERIAL_BITS = 127;
    private static final int MIN_RSA_BITS = 2048;
    private static final int MIN_EC_BITS = 256;
    private static final SecureRandom RNG = new SecureRandom();
    private static final String SHA256_RSA = "1.2.840.113549.1.1.11";
    private static final String SHA256_ECDSA = "1.2.840.10045.4.3.2";
    private static final int KU_DIGITAL_SIGNATURE = 1;
    private static final int KU_KEY_ENCIPHERMENT = 1 << 2;
    private static final int KU_KEY_CERT_SIGN = 1 << 5;
    private static final int KU_CRL_SIGN = 1 << 6;

    private final Path dir;
    private final X509Certificate cert;
    private final PrivateKey key;
    private final int keyBits;

    private CertAuthority(Path dir, X509Certificate cert, PrivateKey key, int keyBits) {
        this.dir = dir;
        this.cert = cert;
        this.key = key;
        this.keyBits = keyBits;
    }

    public X509Certificate cert() {
        return cert;
    }

    public PrivateKey key() {
        return key;
    }

    public Path dir() {
        return dir;
    }

    /** Loads the CA from dir or creates a new one there. */
    public static CertAuthority loadOrCreate(Path dir, String org, String unit, int keyBits) throws IOException,
            GeneralSecurityException {
        Files.createDirectories(dir);
        Path certFile = dir.resolve("ca.pem");
        Path keyFile = dir.resolve("ca-key.pem");
        if (Files.exists(certFile) && Files.exists(keyFile)) {
            X509Certificate c = Pem.readCertificates(Files.readString(certFile)).getFirst();
            PrivateKey k = Pem.readPrivateKey(Files.readString(keyFile));
            if (!belongTogether(c, k)) {
                throw new GeneralSecurityException("the key in " + keyFile + " does not belong to the certificate in " + certFile + "; restore both from a backup");
            }
            return new CertAuthority(dir, c, k, keyBits);
        }
        if (Files.exists(certFile) || Files.exists(keyFile)) {
            throw new GeneralSecurityException("the certificate authority in " + dir + " needs both " + certFile.getFileName() + " and " + keyFile.getFileName()
                    + "; restore the missing one from a backup, or remove both to start over with new device certificates");
        }
        KeyPair kp = rsa(keyBits);
        String cn = "JTAK CA " + Long.toHexString(RNG.nextLong() & 0xffffffL).toUpperCase(Locale.ROOT);
        X500Principal subject = name(cn, org, unit);
        Instant now = Instant.now();
        byte[] ski = keyId(kp.getPublic());
        byte[] ext = Der.concat(
                extension("2.5.29.19", true, Der.seq(Der.bool(true))),
                extension("2.5.29.15", true, Der.namedBits(KU_KEY_CERT_SIGN | KU_CRL_SIGN | KU_DIGITAL_SIGNATURE)),
                extension("2.5.29.14", false, Der.octets(ski)));
        X509Certificate c = sign(subject, subject, kp.getPublic(), kp.getPrivate(), now.minus(Duration.ofDays(1)),
                now.plus(Duration.ofDays(CA_VALIDITY_DAYS)), ext);
        replaceFiles(dir, Pem.certificate(c), Pem.privateKey(kp.getPrivate()));
        return new CertAuthority(dir, c, kp.getPrivate(), keyBits);
    }

    /** Replaces the authority's certificate and key in a folder together. */
    public static void replaceFiles(Path dir, String certificatePem, String keyPem) throws IOException {
        PrivateFiles.replace(new PrivateFiles.Content(dir.resolve("ca-key.pem"), keyPem.getBytes(StandardCharsets.US_ASCII), true),
                new PrivateFiles.Content(dir.resolve("ca.pem"), certificatePem.getBytes(StandardCharsets.US_ASCII), false));
    }

    /** True when the private key belongs to the certificate, which a test signature shows. */
    public static boolean belongTogether(X509Certificate cert, PrivateKey key) throws GeneralSecurityException {
        if (!key.getAlgorithm().equals(cert.getPublicKey().getAlgorithm())) {
            return false;
        }
        byte[] text = "certificate and key".getBytes(StandardCharsets.US_ASCII);
        Signature signature = Signature.getInstance(key.getAlgorithm().equals("EC") ? "SHA256withECDSA" : "SHA256withRSA");
        signature.initSign(key);
        signature.update(text);
        byte[] signed = signature.sign();
        signature.initVerify(cert.getPublicKey());
        signature.update(text);
        return signature.verify(signed);
    }

    /** Builds a subject name from parts, skipping blank ones. */
    public static X500Principal name(String cn, String org, String unit) {
        StringBuilder b = new StringBuilder("CN=").append(rdn(cn));
        if (unit != null && !unit.isBlank()) {
            b.append(",OU=").append(rdn(unit));
        }
        if (org != null && !org.isBlank()) {
            b.append(",O=").append(rdn(org));
        }
        return new X500Principal(b.toString());
    }

    private static String rdn(String v) {
        StringBuilder b = new StringBuilder();
        for (int k = 0; k < v.length(); k++) {
            char c = v.charAt(k);
            if (",+\"\\<>;=#".indexOf(c) >= 0 || (c == ' ' && (k == 0 || k == v.length() - 1))) {
                b.append('\\');
            }
            if (c < 0x20) {
                continue;
            }
            b.append(c);
        }
        return b.toString();
    }

    public String org() {
        return attribute(cert.getSubjectX500Principal(), "O");
    }

    public String unit() {
        return attribute(cert.getSubjectX500Principal(), "OU");
    }

    /** Reads one attribute value from a distinguished name, or an empty text when it has none that is a text. */
    public static String attribute(X500Principal p, String type) {
        try {
            javax.naming.ldap.LdapName ln = new javax.naming.ldap.LdapName(p.getName(X500Principal.RFC2253));
            for (javax.naming.ldap.Rdn r : ln.getRdns()) {
                javax.naming.directory.Attribute found = r.toAttributes().get(type);
                if (found != null && found.get() instanceof String text) {
                    return text;
                }
            }
        } catch (javax.naming.NamingException e) {
            LOG.log(java.util.logging.Level.WARNING, "a certificate name could not be read", e);
        }
        return "";
    }

    public static String commonName(X509Certificate c) {
        return attribute(c.getSubjectX500Principal(), "CN");
    }

    public static KeyPair rsa(int bits) throws GeneralSecurityException {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(bits, RNG);
        return g.generateKeyPair();
    }

    /** A key pair with its certificate. */
    public record Issued(X509Certificate cert, PrivateKey key) {
    }

    /** Issues a server certificate for the given host names and addresses. */
    public Issued issueServer(String cn, List<String> hosts, Duration validity) throws GeneralSecurityException {
        KeyPair kp = rsa(keyBits);
        List<byte[]> alt = new ArrayList<>();
        for (String h : hosts) {
            if (h == null || h.isBlank()) {
                continue;
            }
            if (isIpLiteral(h)) {
                try {
                    alt.add(Der.implicitPrimitive(7, InetAddress.getByName(h).getAddress()));
                } catch (java.net.UnknownHostException e) {
                    continue;
                }
            } else {
                alt.add(Der.implicitPrimitive(2, h.getBytes(StandardCharsets.US_ASCII)));
            }
        }
        byte[] ext = Der.concat(
                extension("2.5.29.19", true, Der.seq()),
                extension("2.5.29.15", true, Der.namedBits(KU_DIGITAL_SIGNATURE | KU_KEY_ENCIPHERMENT)),
                extension("2.5.29.37", false, Der.seq(Der.oid("1.3.6.1.5.5.7.3.1"), Der.oid("1.3.6.1.5.5.7.3.2"))),
                extension("2.5.29.14", false, Der.octets(keyId(kp.getPublic()))),
                extension("2.5.29.35", false, Der.seq(Der.implicitPrimitive(0, keyId(cert.getPublicKey())))),
                alt.isEmpty() ? null : extension("2.5.29.17", false, Der.seq(alt.toArray(new byte[0][]))));
        Instant now = Instant.now();
        X509Certificate c = sign(name(cn, org(), unit()), cert.getSubjectX500Principal(), kp.getPublic(), key,
                now.minus(Duration.ofHours(1)), now.plus(validity), ext);
        return new Issued(c, kp.getPrivate());
    }

    /** Issues a client certificate with a new key. */
    public Issued issueClient(String cn, Duration validity) throws GeneralSecurityException {
        KeyPair kp = rsa(keyBits);
        return new Issued(signClient(cn, kp.getPublic(), validity), kp.getPrivate());
    }

    /** Signs a client certificate for an existing public key, as enrollment does. */
    public X509Certificate signClient(String cn, PublicKey pub, Duration validity) throws GeneralSecurityException {
        byte[] ext = Der.concat(
                extension("2.5.29.19", true, Der.seq()),
                extension("2.5.29.15", true, Der.namedBits(KU_DIGITAL_SIGNATURE | KU_KEY_ENCIPHERMENT)),
                extension("2.5.29.37", false, Der.seq(Der.oid("1.3.6.1.5.5.7.3.2"))),
                extension("2.5.29.14", false, Der.octets(keyId(pub))),
                extension("2.5.29.35", false, Der.seq(Der.implicitPrimitive(0, keyId(cert.getPublicKey())))));
        Instant now = Instant.now();
        return sign(name(cn, org(), unit()), cert.getSubjectX500Principal(), pub, key,
                now.minus(Duration.ofHours(1)), now.plus(validity), ext);
    }

    static boolean isIpLiteral(String h) {
        return h.matches("[0-9.]+") || h.contains(":");
    }

    private static byte[] extension(String oid, boolean critical, byte[] value) {
        return critical ? Der.seq(Der.oid(oid), Der.bool(true), Der.octets(value))
                : Der.seq(Der.oid(oid), Der.octets(value));
    }

    static byte[] keyId(PublicKey pub) throws GeneralSecurityException {
        Der.Node spki = Der.read(pub.getEncoded());
        byte[] bits = spki.child(1).value();
        byte[] raw = java.util.Arrays.copyOfRange(bits, 1, bits.length);
        return Digests.digest("SHA-1").digest(raw);
    }

    private static X509Certificate sign(X500Principal subject, X500Principal issuer, PublicKey pub,
                                        PrivateKey signer, Instant notBefore, Instant notAfter, byte[] extensions)
            throws GeneralSecurityException {
        boolean ec = signer.getAlgorithm().equals("EC");
        byte[] alg = ec ? Der.seq(Der.oid(SHA256_ECDSA)) : Der.seq(Der.oid(SHA256_RSA), Der.nul());
        BigInteger serial = new BigInteger(SERIAL_BITS, RNG).add(BigInteger.ONE);
        byte[] tbs = Der.seq(
                Der.explicit(0, Der.integer(2)),
                Der.integer(serial),
                alg,
                issuer.getEncoded(),
                Der.seq(Der.time(notBefore), Der.time(notAfter)),
                subject.getEncoded(),
                pub.getEncoded(),
                Der.explicit(3, Der.seq(extensions)));
        Signature s = Signature.getInstance(ec ? "SHA256withECDSA" : "SHA256withRSA");
        s.initSign(signer);
        s.update(tbs);
        byte[] der = Der.seq(tbs, alg, Der.bits(s.sign()));
        return parse(der);
    }

    public static X509Certificate parse(byte[] der) throws GeneralSecurityException {
        CertificateFactory f = CertificateFactory.getInstance("X.509");
        return (X509Certificate) f.generateCertificate(new ByteArrayInputStream(der));
    }

    /** A parsed and verified PKCS#10 certificate request. */
    public record Csr(X500Principal subject, PublicKey publicKey) {
        public String commonName() {
            return attribute(subject, "CN");
        }
    }

    static void checkStrength(PublicKey key) throws GeneralSecurityException {
        if (key instanceof RSAPublicKey rsa && rsa.getModulus().bitLength() < MIN_RSA_BITS) {
            throw new GeneralSecurityException("RSA keys must be at least 2048 bits");
        }
        if (key instanceof ECPublicKey ec && ec.getParams().getCurve().getField().getFieldSize() < MIN_EC_BITS) {
            throw new GeneralSecurityException("EC keys must be at least 256 bits");
        }
    }

    /** Parses a PEM or bare base64 or DER certificate request and checks its signature. */
    public static Csr parseCsr(byte[] body) throws GeneralSecurityException {
        byte[] der = body;
        String text = new String(body, StandardCharsets.US_ASCII).trim();
        if (text.startsWith("-----BEGIN") || text.matches("[A-Za-z0-9+/=\\s]+")) {
            String b64 = text.replaceAll("-----[^-]+-----", "").replaceAll("\\s", "");
            try {
                der = Base64.getDecoder().decode(b64);
            } catch (IllegalArgumentException e) {
                throw new GeneralSecurityException("certificate request is not valid base64");
            }
        }
        try {
            Der.Node req = Der.read(der);
            List<Der.Node> top = req.children();
            if (req.tag() != Der.SEQUENCE || top.size() != 3) {
                throw new GeneralSecurityException("not a certificate request");
            }
            Der.Node info = top.get(0);
            List<Der.Node> parts = info.children();
            if (parts.size() < 3) {
                throw new GeneralSecurityException("certificate request info is incomplete");
            }
            X500Principal subject = new X500Principal(parts.get(1).encoded());
            byte[] spki = parts.get(2).encoded();
            String algOid = parts.get(2).child(0).child(0).oidString();
            String kalg = switch (algOid) {
                case "1.2.840.113549.1.1.1" -> "RSA";
                case "1.2.840.10045.2.1" -> "EC";
                default -> throw new GeneralSecurityException("unsupported key type " + algOid);
            };
            PublicKey pub = KeyFactory.getInstance(kalg).generatePublic(new X509EncodedKeySpec(spki));
            checkStrength(pub);
            String sigOid = top.get(1).child(0).oidString();
            String salg = switch (sigOid) {
                case "1.2.840.113549.1.1.11" -> "SHA256withRSA";
                case "1.2.840.113549.1.1.12" -> "SHA384withRSA";
                case "1.2.840.113549.1.1.13" -> "SHA512withRSA";
                case "1.2.840.113549.1.1.5" -> "SHA1withRSA";
                case "1.2.840.10045.4.3.2" -> "SHA256withECDSA";
                case "1.2.840.10045.4.3.3" -> "SHA384withECDSA";
                case "1.2.840.10045.4.3.4" -> "SHA512withECDSA";
                default -> throw new GeneralSecurityException("unsupported signature algorithm " + sigOid);
            };
            byte[] sig = top.get(2).value();
            Signature v = Signature.getInstance(salg);
            v.initVerify(pub);
            v.update(info.encoded());
            if (!v.verify(java.util.Arrays.copyOfRange(sig, 1, sig.length))) {
                throw new GeneralSecurityException("certificate request signature does not verify");
            }
            return new Csr(subject, pub);
        } catch (Der.DerException | IllegalArgumentException e) {
            throw new GeneralSecurityException("malformed certificate request: " + e.getMessage());
        }
    }

    /** Picks PKCS#12 algorithms that older TAK clients and OpenSSL 3 both read, or the JDK defaults. */
    public static void useCompatiblePkcs12(boolean compatible) {
        String alg = compatible ? "PBEWithSHA1AndDESede" : "PBEWithHmacSHA256AndAES_256";
        java.security.Security.setProperty("keystore.pkcs12.certProtectionAlgorithm", alg);
        java.security.Security.setProperty("keystore.pkcs12.keyProtectionAlgorithm", alg);
        java.security.Security.setProperty("keystore.pkcs12.macAlgorithm", compatible ? "HmacPBESHA1" : "HmacPBESHA256");
    }

    /** Builds a password-protected PKCS#12 holding a key and its chain. */
    public static byte[] keyStore(String alias, PrivateKey key, char[] password, X509Certificate... chain)
            throws GeneralSecurityException, IOException {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setKeyEntry(alias, key, password, chain);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        ks.store(o, password);
        return o.toByteArray();
    }

    /** Builds a PKCS#12 trust store with the given certificates. */
    public static byte[] trustStore(char[] password, X509Certificate... certs) throws GeneralSecurityException,
            IOException {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        for (int k = 0; k < certs.length; k++) {
            ks.setCertificateEntry(k == 0 ? "ca" : "ca" + k, certs[k]);
        }
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        ks.store(o, password);
        return o.toByteArray();
    }

    public static PrivateKey decodePrivate(byte[] pkcs8) throws GeneralSecurityException {
        try {
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
        } catch (GeneralSecurityException e) {
            return KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
        }
    }

    /** The names and addresses a certificate is made for. */
    public static List<String> hostsOf(X509Certificate cert) {
        return alternativeNames(cert, Set.of(DNS_NAME, IP_ADDRESS));
    }

    /** The names a certificate is made for, without addresses. */
    public static List<String> dnsNamesOf(X509Certificate cert) {
        return alternativeNames(cert, Set.of(DNS_NAME));
    }

    private static List<String> alternativeNames(X509Certificate cert, Set<Integer> kinds) {
        List<String> found = new ArrayList<>();
        try {
            java.util.Collection<List<?>> all = cert.getSubjectAlternativeNames();
            for (List<?> name : all == null ? List.<List<?>>of() : all) {
                if (kinds.contains(name.getFirst())) {
                    found.add(name.get(1).toString());
                }
            }
        } catch (java.security.cert.CertificateParsingException e) {
            LOG.log(java.util.logging.Level.WARNING, "the names in a certificate could not be read", e);
        }
        return found;
    }

    public static String fingerprint(X509Certificate c) {
        return HexFormat.ofDelimiter(":").withUpperCase().formatHex(Digests.sha256().digest(Pem.der(c)));
    }

    /** The nearest of these authorities whose signatures lead to a verified certificate, or null when none do. */
    public static X509Certificate authorityOf(java.security.cert.Certificate[] chain, List<X509Certificate> authorities) {
        X509Certificate current = (X509Certificate) chain[0];
        for (int step = 0; step < chain.length && current != null; step++) {
            X509Certificate below = current;
            if (authorities.contains(below)) {
                return below;
            }
            for (X509Certificate authority : authorities) {
                if (signed(below, authority)) {
                    return authority;
                }
            }
            current = null;
            for (java.security.cert.Certificate sent : chain) {
                if (!sent.equals(below) && signed(below, (X509Certificate) sent)) {
                    current = (X509Certificate) sent;
                }
            }
        }
        return null;
    }

    /** True when the authority's key signed this certificate, not only an authority of the same name. */
    public static boolean signed(X509Certificate cert, X509Certificate authority) {
        if (!authority.getSubjectX500Principal().equals(cert.getIssuerX500Principal())) {
            return false;
        }
        try {
            cert.verify(authority.getPublicKey());
            return true;
        } catch (GeneralSecurityException e) {
            // Another authority with the same name signed the certificate.
            return false;
        }
    }
}
