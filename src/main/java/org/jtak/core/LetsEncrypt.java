package org.jtak.core;

import org.jtak.Config;
import org.jtak.http.HttpServer;
import org.jtak.http.Response;
import org.jtak.net.Tls;
import org.jtak.pki.Acme;
import org.jtak.pki.Pem;
import org.jtak.util.Json;
import org.jtak.util.PrivateFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.net.ssl.SSLContext;

/** Gets and renews a Let's Encrypt certificate that the enrollment port shows to clients asking for a public name. */
public final class LetsEncrypt {
    private static final String NEXT_KEY = "acme-key-next.pem";
    // Certificates are renewed once they have less than this many days left.
    private static final int RENEW_BEFORE_DAYS = 30;
    // Let's Encrypt checks the challenge over plain HTTP on this port unless settings say otherwise.
    public static final int DEFAULT_CHALLENGE_PORT = 80;

    private static final Logger LOG = Logger.getLogger(LetsEncrypt.class.getName());

    private final Path certDir;
    private final Supplier<Config> config;
    private final org.jtak.net.ConnectionGuard guard;
    private final Tls.Keys keys;
    private final Map<String, String> challenges = new ConcurrentHashMap<>();
    private volatile String lastError = "";
    private volatile Instant lastTry;
    private volatile boolean running;
    private volatile X509Certificate current;

    public LetsEncrypt(Path certDir, Supplier<Config> config, Tls.Keys keys, org.jtak.net.ConnectionGuard guard) {
        this.certDir = certDir;
        this.guard = guard;
        this.config = config;
        this.keys = keys;
        load();
    }

    private Map<String, Object> cfg() {
        return config.get().acme;
    }

    public boolean enabled() {
        return Json.bool(cfg(), "enabled", false);
    }

    /** The DNS names to request, leaving out addresses and duplicates. */
    public List<String> domains() {
        List<String> out = new ArrayList<>();
        for (String d : Json.strings(cfg(), "domains")) {
            String n = d.strip().toLowerCase(Locale.ROOT);
            if (n.matches("(?=.{1,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z][a-z0-9-]{0,62}") && !out.contains(n)) {
                out.add(n);
            }
        }
        return out;
    }

    /** The key authorization for an http-01 token while a request is running, or null. */
    public String challenge(String token) {
        return token == null ? null : challenges.get(token);
    }

    private void useNextKey() throws IOException {
        Files.move(certDir.resolve(NEXT_KEY), certDir.resolve("acme-key.pem"),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static boolean belongs(PrivateKey key, X509Certificate cert) throws GeneralSecurityException {
        byte[] sample = {1, 2, 3};
        String algorithm = key.getAlgorithm().equals("EC") ? "SHA256withECDSA" : "SHA256withRSA";
        if (!key.getAlgorithm().equals(cert.getPublicKey().getAlgorithm())) {
            return false;
        }
        java.security.Signature s = java.security.Signature.getInstance(algorithm);
        s.initSign(key);
        s.update(sample);
        byte[] signed = s.sign();
        s.initVerify(cert.getPublicKey());
        s.update(sample);
        return s.verify(signed);
    }

    private void load() {
        Path cert = certDir.resolve("acme.pem");
        Path key = certDir.resolve("acme-key.pem");
        if (!Files.exists(cert) || !Files.exists(key)) {
            return;
        }
        try {
            List<X509Certificate> chain = Pem.readCertificates(Files.readString(cert));
            Path next = certDir.resolve(NEXT_KEY);
            if (Files.exists(next) && belongs(Pem.readPrivateKey(Files.readString(next)), chain.getFirst())) {
                useNextKey();
            }
            PrivateKey pk = Pem.readPrivateKey(Files.readString(key));
            if (!belongs(pk, chain.getFirst())) {
                LOG.warning("the Let's Encrypt key does not match its certificate; a new certificate will be requested");
                return;
            }
            current = chain.getFirst();
            keys.setPublic(pk, chain.toArray(new X509Certificate[0]));
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            LOG.log(Level.WARNING, "could not load the Let's Encrypt certificate", e);
        }
    }

    private boolean needed() {
        X509Certificate c = current;
        if (c == null || c.getNotAfter().toInstant().isBefore(Instant.now().plus(Duration.ofDays(RENEW_BEFORE_DAYS)))) {
            return true;
        }
        for (String d : domains()) {
            try {
                if (!Tls.Keys.covers(c, List.of(new javax.net.ssl.SNIHostName(d)))) {
                    return true;
                }
            } catch (IllegalArgumentException e) {
                return true;
            }
        }
        return false;
    }

    private static KeyPair ecKey() throws GeneralSecurityException {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        return g.generateKeyPair();
    }

    private KeyPair accountKey() throws IOException, GeneralSecurityException {
        Path p = certDir.resolve("acme-account.key");
        Path pubFile = certDir.resolve("acme-account.pub");
        if (Files.exists(p) && Files.exists(pubFile)) {
            PrivateKey priv = Pem.readPrivateKey(Files.readString(p));
            PublicKey pub = java.security.KeyFactory.getInstance("EC").generatePublic(
                    new java.security.spec.X509EncodedKeySpec(Pem.blocks(Files.readString(pubFile), "PUBLIC KEY").getFirst()));
            return new KeyPair(pub, priv);
        }
        KeyPair k = ecKey();
        PrivateFiles.replace(new PrivateFiles.Content(p, Pem.privateKey(k.getPrivate()).getBytes(StandardCharsets.US_ASCII), true),
                new PrivateFiles.Content(pubFile, Pem.encode("PUBLIC KEY", k.getPublic().getEncoded()).getBytes(StandardCharsets.US_ASCII), false));
        return k;
    }

    private static void writePrivate(Path p, PrivateKey k) throws IOException {
        PrivateFiles.write(p, Pem.privateKey(k));
    }

    private SSLContext trust() throws IOException, GeneralSecurityException {
        String file = Json.str(cfg(), "trustFile", "").strip();
        if (file.isEmpty()) {
            return null;
        }
        List<X509Certificate> roots = Pem.readCertificates(Files.readString(Path.of(file)));
        java.security.KeyStore ts = java.security.KeyStore.getInstance("PKCS12");
        ts.load(null, null);
        int n = 0;
        for (X509Certificate c : roots) {
            ts.setCertificateEntry("ca" + n++, c);
        }
        javax.net.ssl.TrustManagerFactory tmf = javax.net.ssl.TrustManagerFactory.getInstance(
                javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ts);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    /** Requests a certificate when one is due, or always when forced, returning an error message or empty. */
    public String renew(boolean force) {
        if (!enabled()) {
            return "Let's Encrypt is turned off";
        }
        List<String> names = domains();
        if (names.isEmpty()) {
            return fail("add at least one DNS name that points at this server");
        }
        synchronized (this) {
            if (running || !force && !needed()) {
                return "";
            }
            running = true;
            lastTry = Instant.now();
        }
        HttpServer helper = null;
        try {
            Config c = config.get();
            int port = (int) Json.num(cfg(), "challengePort", DEFAULT_CHALLENGE_PORT);
            if (port != c.httpPort) {
                try {
                    helper = HttpServer.plain(c.bind, port, q -> {
                        String path = q.path;
                        String prefix = "/.well-known/acme-challenge/";
                        String v = path.startsWith(prefix) ? challenge(path.substring(prefix.length())) : null;
                        return v == null ? Response.text(404, "not found") : Response.text(200, v);
                    }, () -> 0, guard);
                    helper.start();
                } catch (IOException e) {
                    return fail("port " + port + " is needed for Let's Encrypt validation: " + e.getMessage());
                }
            }
            String dir = Json.str(cfg(), "directory", "").strip();
            Acme acme =
                    new Acme(
                            dir.isEmpty() ? Acme.LETS_ENCRYPT : dir,
                            accountKey(),
                            Json.str(cfg(), "email", ""),
                            trust());
            KeyPair certKey = ecKey();
            LOG.info("requesting a certificate from Let's Encrypt for " + names);
            String pem = acme.obtain(names, certKey, (token, auth) -> {
                challenges.put(token, auth);
                return () -> challenges.remove(token);
            });
            List<X509Certificate> chain = Pem.readCertificates(pem);
            // The new key waits beside the old one until its certificate is in place.
            writePrivate(certDir.resolve(NEXT_KEY), certKey.getPrivate());
            Path tmp = certDir.resolve("acme.pem.tmp");
            Files.writeString(tmp, pem, StandardCharsets.US_ASCII);
            Files.move(tmp, certDir.resolve("acme.pem"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            useNextKey();
            current = chain.getFirst();
            keys.setPublic(certKey.getPrivate(), chain.toArray(new X509Certificate[0]));
            lastError = "";
            LOG.info("Let's Encrypt certificate installed for " + names + ", expires " + current.getNotAfter().toInstant());
            return "";
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            return fail(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        } finally {
            if (helper != null) {
                try {
                    helper.close();
                } catch (Exception e) {
                    LOG.log(Level.FINE, "challenge listener close failed", e);
                }
            }
            running = false;
        }
    }

    private String fail(String why) {
        lastError = why;
        LOG.warning("Let's Encrypt certificate request failed: " + why);
        return why;
    }

    /** What the dashboard shows about the certificate and the last attempt. */
    public Map<String, Object> status() {
        Map<String, Object> out = Json.map("enabled", enabled(), "domains", domains(), "running", running, "error", lastError,
                "lastTry", lastTry == null ? "" : lastTry.toString());
        X509Certificate c = current;
        if (c != null) {
            List<String> names = new ArrayList<>();
            try {
                if (c.getSubjectAlternativeNames() != null) {
                    for (List<?> san : c.getSubjectAlternativeNames()) {
                        if (san.size() > 1 && Integer.valueOf(2).equals(san.get(0))) {
                            names.add(String.valueOf(san.get(1)));
                        }
                    }
                }
            } catch (java.security.cert.CertificateParsingException e) {
                LOG.fine("could not read certificate names");
            }
            out.put("expires", c.getNotAfter().toInstant().toString());
            out.put("names", names);
            out.put("issuer", c.getIssuerX500Principal().getName());
        }
        return out;
    }
}
