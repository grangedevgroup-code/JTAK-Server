package org.jtak.pki;

import org.jtak.util.Digests;
import org.jtak.util.Interruptible;
import org.jtak.util.Json;
import org.jtak.util.WebCalls;

import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import javax.net.ssl.SSLContext;
import javax.security.auth.x500.X500Principal;

/** A small ACME (RFC 8555) client that gets certificates from Let's Encrypt with the http-01 challenge. */
public final class Acme {
    private static final int MAX_POLL_DELAY_MS = 10_000;

    private static final int CONNECT_TIMEOUT_SECONDS = 15;
    private static final int REQUEST_TIMEOUT_SECONDS = 30;
    private static final int FIRST_POLL_DELAY_MS = 1000;
    private static final Duration PATIENCE = Duration.ofMinutes(3);
    public static final String LETS_ENCRYPT = "https://acme-v02.api.letsencrypt.org/directory";

    private final String directoryUrl;
    private final KeyPair account;
    private final String email;
    private final HttpClient http;
    private final Duration patience;
    private Map<String, Object> directory;
    private String kid = "";
    private String nonce = "";

    /** An error document from the certificate authority. */
    public static final class Problem extends IOException {
        public final int status;
        public final String type;

        Problem(int status, String type, String detail) {
            super("acme: " + detail + " (" + type + ")");
            this.status = status;
            this.type = type;
        }
    }

    public Acme(String directoryUrl, KeyPair account, String email, SSLContext tls) {
        this(directoryUrl, account, email, tls, PATIENCE);
    }

    /** Waits this long for the authority to finish checking a name or issuing a certificate. */
    Acme(String directoryUrl, KeyPair account, String email, SSLContext tls, Duration patience) {
        this.patience = patience;
        this.directoryUrl = directoryUrl;
        this.account = account;
        this.email = email == null ? "" : email.strip();
        HttpClient.Builder b = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS));
        if (tls != null) {
            b.sslContext(tls);
        }
        this.http = b.build();
    }

    static String b64(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    static byte[] pad32(BigInteger n) {
        byte[] b = n.toByteArray();
        byte[] out = new byte[32];
        int len = Math.min(32, b.length);
        System.arraycopy(b, b.length - len, out, 32 - len, len);
        return out;
    }

    private Map<String, Object> jwk() {
        ECPublicKey k = (ECPublicKey) account.getPublic();
        return Json.map("crv", "P-256", "kty", "EC", "x", b64(pad32(k.getW().getAffineX())), "y", b64(pad32(k.getW().getAffineY())));
    }

    /** The account key thumbprint (RFC 7638) that every challenge response ends with. */
    public String thumbprint() {
        Map<String, Object> k = jwk();
        String canon = "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\"" + k.get("x") + "\",\"y\":\"" + k.get("y") + "\"}";
        return b64(Digests.sha256().digest(canon.getBytes(StandardCharsets.UTF_8)));
    }

    private HttpResponse<String> send(HttpRequest r) throws IOException {
        return WebCalls.text(http, r);
    }

    private void init() throws IOException {
        if (directory != null) {
            return;
        }
        HttpResponse<String> r =
                send(
                        HttpRequest.newBuilder(URI.create(directoryUrl))
                                .timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS))
                                .GET()
                                .build());
        if (r.statusCode() != 200) {
            throw new IOException("acme directory answered " + r.statusCode());
        }
        directory = Json.parseObject(r.body());
    }

    private void fetchNonce() throws IOException {
        HttpResponse<String> r =
                send(
                        HttpRequest.newBuilder(URI.create(Json.str(directory, "newNonce", "")))
                                .timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS))
                                .method("HEAD", HttpRequest.BodyPublishers.noBody())
                                .build());
        nonce = r.headers().firstValue("Replay-Nonce").orElse("");
        if (nonce.isEmpty()) {
            throw new IOException("acme: the server gave no nonce");
        }
    }

    /** Sends a signed request, retrying when the server rejects a nonce, and returns the response. */
    private HttpResponse<String> post(String url, Object payload) throws IOException {
        for (int attempt = 0; attempt < 5; attempt++) {
            if (nonce.isEmpty()) {
                fetchNonce();
            }
            Map<String, Object> prot = Json.map("alg", "ES256", "nonce", nonce, "url", url);
            if (kid.isEmpty()) {
                prot.put("jwk", jwk());
            } else {
                prot.put("kid", kid);
            }
            String head = b64(Json.write(prot).getBytes(StandardCharsets.UTF_8));
            String body = payload == null ? "" : b64(Json.write(payload).getBytes(StandardCharsets.UTF_8));
            String sig;
            try {
                Signature s = Signature.getInstance("SHA256withECDSAinP1363Format");
                s.initSign(account.getPrivate());
                s.update((head + "." + body).getBytes(StandardCharsets.US_ASCII));
                sig = b64(s.sign());
            } catch (GeneralSecurityException e) {
                throw new IOException("acme: could not sign the request", e);
            }
            String jws = Json.write(Json.map("protected", head, "payload", body, "signature", sig));
            HttpResponse<String> r =
                    send(
                            HttpRequest.newBuilder(URI.create(url))
                                    .timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS))
                                    .header("Content-Type", "application/jose+json")
                                    .POST(HttpRequest.BodyPublishers.ofString(jws))
                                    .build());
            nonce = r.headers().firstValue("Replay-Nonce").orElse("");
            if (r.statusCode() >= 400) {
                Map<String, Object> p;
                try {
                    p = Json.parseObject(r.body());
                } catch (RuntimeException e) {
                    p = Map.of();
                }
                String type = Json.str(p, "type", "");
                if (type.equals("urn:ietf:params:acme:error:badNonce")) {
                    nonce = "";
                    continue;
                }
                throw new Problem(r.statusCode(), type, Json.str(p, "detail", "HTTP " + r.statusCode()));
            }
            return r;
        }
        throw new IOException("acme: the server kept rejecting nonces");
    }

    private Map<String, Object> postJson(String url, Object payload) throws IOException {
        String body = post(url, payload).body();
        return body.isBlank() ? Map.of() : Json.parseObject(body);
    }

    /** Creates or finds the account for this key, agreeing to the authority's terms. */
    public void register() throws IOException {
        init();
        if (!kid.isEmpty()) {
            return;
        }
        Map<String, Object> acct = Json.map("termsOfServiceAgreed", true);
        if (!email.isEmpty()) {
            acct.put("contact", List.of("mailto:" + email));
        }
        kid = post(Json.str(directory, "newAccount", ""), acct).headers().firstValue("Location").orElse("");
        if (kid.isEmpty()) {
            throw new IOException("acme: the account has no location");
        }
    }

    interface Done {
        boolean test(Map<String, Object> doc) throws IOException;
    }

    Map<String, Object> poll(String url, Done done) throws IOException {
        long delay = FIRST_POLL_DELAY_MS;
        Instant deadline = Instant.now().plus(patience);
        while (true) {
            Map<String, Object> doc = postJson(url, null);
            if (done.test(doc)) {
                return doc;
            }
            if (Instant.now().isAfter(deadline)) {
                throw new IOException("acme: timed out waiting for the certificate authority");
            }
            Duration wait = Duration.ofMillis(delay);
            Interruptible.call(() -> {
                Thread.sleep(wait);
                return null;
            });
            delay = Math.min(delay * 2, MAX_POLL_DELAY_MS);
        }
    }

    /** A PKCS#10 request for these DNS names signed with the certificate key. */
    static byte[] csr(List<String> domains, KeyPair key) throws GeneralSecurityException {
        List<byte[]> names = new ArrayList<>();
        for (String d : domains) {
            names.add(Der.implicitPrimitive(2, d.getBytes(StandardCharsets.US_ASCII)));
        }
        byte[] san = Der.seq(Der.oid("2.5.29.17"), Der.octets(Der.seq(names.toArray(new byte[0][]))));
        byte[] extReq = Der.seq(Der.oid("1.2.840.113549.1.9.14"), Der.set(Der.seq(san)));
        byte[] info = Der.seq(Der.integer(0), new X500Principal("CN=" + domains.getFirst()).getEncoded(),
                key.getPublic().getEncoded(), Der.tlv(0xA0, extReq));
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(key.getPrivate());
        s.update(info);
        return Der.seq(info, Der.seq(Der.oid("1.2.840.10045.4.3.2")), Der.bits(s.sign()));
    }

    /** Orders a certificate for the names through http-01 challenges and returns the PEM chain. */
    public String obtain(
            List<String> domains, KeyPair certKey, BiFunction<String, String, Runnable> solver)
            throws IOException, GeneralSecurityException {
        register();
        List<Map<String, Object>> ids = new ArrayList<>();
        for (String d : domains) {
            ids.add(Json.map("type", "dns", "value", d));
        }
        HttpResponse<String> made = post(Json.str(directory, "newOrder", ""), Json.map("identifiers", ids));
        String orderUrl = made.headers().firstValue("Location").orElse("");
        Map<String, Object> order = Json.parseObject(made.body());
        for (String az : Json.strings(order, "authorizations")) {
            Map<String, Object> a = postJson(az, null);
            if ("valid".equals(Json.str(a, "status", ""))) {
                continue;
            }
            String url = "";
            String token = "";
            for (Map<String, Object> ch : Json.objects(a, "challenges")) {
                if ("http-01".equals(Json.str(ch, "type", ""))) {
                    url = Json.str(ch, "url", "");
                    token = Json.str(ch, "token", "");
                }
            }
            String who = Json.str(Json.obj(a, "identifier"), "value", "");
            if (url.isEmpty() || !token.matches("[A-Za-z0-9_-]{1,256}")) {
                throw new IOException("acme: no usable http-01 challenge for " + who);
            }
            Runnable cleanup = solver.apply(token, token + "." + thumbprint());
            try {
                postJson(url, Map.of());
                poll(az, doc -> switch (Json.str(doc, "status", "")) {
                    case "valid" -> true;
                    case "invalid" -> {
                        String why = "";
                        for (Map<String, Object> ch : Json.objects(doc, "challenges")) {
                            String d = Json.str(Json.obj(ch, "error"), "detail", "");
                            if (!d.isEmpty()) {
                                why = ": " + d;
                            }
                        }
                        throw new IOException("acme: " + who + " failed validation" + why);
                    }
                    default -> false;
                });
            } finally {
                cleanup.run();
            }
        }
        postJson(Json.str(order, "finalize", ""), Json.map("csr", b64(csr(domains, certKey))));
        order = poll(orderUrl, doc -> switch (Json.str(doc, "status", "")) {
            case "valid" -> true;
            case "invalid" -> throw new IOException("acme: the order became invalid");
            default -> false;
        });
        String pem = post(Json.str(order, "certificate", ""), null).body();
        if (!pem.contains("BEGIN CERTIFICATE")) {
            throw new IOException("acme: the certificate download was not PEM");
        }
        return pem;
    }
}
