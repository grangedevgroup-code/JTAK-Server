package org.jtak;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Der;
import org.jtak.pki.Pem;
import org.jtak.util.Json;

import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** A local certificate authority that follows RFC 8555 and checks each signature, nonce and challenge. */
final class FakeCertificateAuthority implements AutoCloseable {
    private static final int OK = 200;
    private static final int CREATED = 201;
    private static final int BAD_REQUEST = 400;

    final CertAuthority authority;
    final Path trustFile;
    final int challengePort;
    final AtomicInteger issued = new AtomicInteger();
    final List<String> contacts = new ArrayList<>();
    // The path that answers with the text in brokenBody instead of its usual document.
    volatile String brokenPath = "";
    volatile String brokenBody = "";
    volatile int brokenStatus = OK;
    volatile int noncesToRefuse;
    volatile Duration validity = Duration.ofDays(90);
    // Runs while an order is made.
    volatile Runnable whenAsked = () -> { };
    // Whether every result is first shown as unfinished.
    volatile boolean isSlow;
    private final Set<String> shown = ConcurrentHashMap.newKeySet();
    private final HttpsServer server;
    private final Set<String> nonces = ConcurrentHashMap.newKeySet();
    private final Map<String, String> status = new ConcurrentHashMap<>();
    private volatile List<String> names = List.of();
    private volatile PublicKey account;
    private volatile String accountPoint = "";
    private volatile String certificate = "";
    private volatile String failure = "";

    FakeCertificateAuthority(Path dir, int challengePort) throws Exception {
        this.challengePort = challengePort;
        authority = CertAuthority.loadOrCreate(Files.createDirectories(dir), "Test", "Web", 2048);
        trustFile = dir.resolve("trust.pem");
        Files.writeString(trustFile, Pem.certificate(authority.cert()));
        CertAuthority.Issued own = authority.issueServer("127.0.0.1", List.of("127.0.0.1"), Duration.ofDays(1));
        server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(
                Tls.context(own.key(), new X509Certificate[] {own.cert()}, List.of(authority.cert()))));
        server.createContext("/", this::handle);
        server.start();
    }

    String url(String path) {
        return "https://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    Map<String, Object> settings(String... domains) {
        return new java.util.LinkedHashMap<>(Json.map("enabled", true, "email", "ops@example.org", "domains", List.of(domains),
                "directory", url("/directory"), "challengePort", challengePort, "trustFile", trustFile.toString()));
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange x) throws IOException {
        try (x) {
            String path = x.getRequestURI().getPath();
            String nonce = "n" + java.util.UUID.randomUUID();
            nonces.add(nonce);
            if (!path.equals("/nonce") || !brokenPath.equals(path)) {
                x.getResponseHeaders().set("Replay-Nonce", nonce);
            }
            if (path.equals(brokenPath)) {
                answer(x, brokenStatus, brokenBody);
            } else if (path.equals("/directory")) {
                answer(x, OK, Json.write(Json.map("newNonce", url("/nonce"), "newAccount", url("/account"), "newOrder", url("/order"))));
            } else if (path.equals("/nonce")) {
                x.sendResponseHeaders(OK, -1);
            } else {
                signed(x, path);
            }
        } catch (GeneralSecurityException | InterruptedException e) {
            throw new IOException(e);
        }
    }

    private void signed(HttpExchange x, String path) throws IOException, GeneralSecurityException, InterruptedException {
        Map<String, Object> jws = Json.parseObject(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        Map<String, Object> head = Json.parseObject(text(Json.str(jws, "protected", "")));
        if (!nonces.remove(Json.str(head, "nonce", "")) || noncesToRefuse > 0) {
            noncesToRefuse--;
            problem(x, "badNonce", "use a new nonce");
            return;
        }
        PublicKey key = path.equals("/account") ? accountKey(Json.obj(head, "jwk")) : account;
        Signature check = Signature.getInstance("SHA256withECDSAinP1363Format");
        check.initVerify(key);
        check.update((Json.str(jws, "protected", "") + "." + Json.str(jws, "payload", "")).getBytes(StandardCharsets.US_ASCII));
        boolean genuine = check.verify(Base64.getUrlDecoder().decode(Json.str(jws, "signature", "")));
        boolean named = path.equals("/account") || Json.str(head, "kid", "").equals(url("/account/1"));
        if (!genuine || !named || !Json.str(head, "url", "").equals(url(path))) {
            problem(x, "malformed", "the request is not signed for this address");
            return;
        }
        String payload = text(Json.str(jws, "payload", ""));
        Map<String, Object> body = payload.isEmpty() ? Map.of() : Json.parseObject(payload);
        switch (path) {
            case "/account" -> {
                account = key;
                contacts.addAll(Json.strings(body, "contact"));
                x.getResponseHeaders().set("Location", url("/account/1"));
                answer(x, CREATED, "{}");
            }
            case "/order" -> {
                whenAsked.run();
                names = Json.objects(body, "identifiers").stream().map(i -> Json.str(i, "value", "")).toList();
                certificate = "";
                failure = "";
                x.getResponseHeaders().set("Location", url("/order/1"));
                answer(x, CREATED, order(path));
            }
            case "/order/1" -> answer(x, OK, order(path));
            case "/finalize" -> {
                CertAuthority.Csr csr = CertAuthority.parseCsr(Base64.getUrlDecoder().decode(Json.str(body, "csr", "")));
                if (names.stream().allMatch(n -> "valid".equals(status.get(n)))) {
                    certificate = Pem.certificate(sign(csr.publicKey())) + Pem.certificate(authority.cert());
                    issued.incrementAndGet();
                }
                answer(x, OK, order(path));
            }
            case "/certificate" -> answer(x, OK, certificate);
            default -> authorization(x, path);
        }
    }

    // Answers for one name's authorization, or fetches its challenge when asked to.
    private void authorization(HttpExchange x, String path) throws IOException, InterruptedException {
        String name = path.substring(path.lastIndexOf('/') + 1);
        String token = "token-" + name.replace('.', '-');
        if (path.startsWith("/challenge/")) {
            HttpResponse<String> seen;
            try (HttpClient web = HttpClient.newHttpClient()) {
                String base = "http://127.0.0.1:" + challengePort + "/.well-known/acme-challenge/";
                seen = web.send(HttpRequest.newBuilder(URI.create(base + token)).build(), HttpResponse.BodyHandlers.ofString());
                int unknown = web.send(HttpRequest.newBuilder(URI.create(base + "other")).build(),
                        HttpResponse.BodyHandlers.ofString()).statusCode();
                boolean right = seen.body().equals(token + "." + accountPoint) && unknown == 404;
                status.put(name, right ? "valid" : "invalid");
                failure = right ? "" : "the challenge answered " + seen.statusCode() + " " + seen.body();
            }
        }
        answer(x, OK, Json.write(Json.map("status", stateAt(path, status.getOrDefault(name, "pending")), "identifier", Json.map("type", "dns", "value", name),
                "challenges", List.of(Json.map("type", "dns-01", "url", url("/dns"), "token", "unused"),
                        Json.map("type", "http-01", "url", url("/challenge/" + name), "token", token,
                                "error", Json.map("detail", failure))))));
    }

    // The state to show at this address, which a slow authority calls unfinished the first time.
    private String stateAt(String path, String state) {
        return isSlow && !state.equals("pending") && shown.add(path) ? "processing" : state;
    }

    private String order(String path) {
        List<String> waiting = names.stream().map(n -> url("/authorization/" + n)).toList();
        return Json.write(Json.map("status", stateAt(path, certificate.isEmpty() ? "pending" : "valid"), "authorizations", waiting,
                "finalize", url("/finalize"), "certificate", url("/certificate")));
    }

    private X509Certificate sign(PublicKey key) throws GeneralSecurityException {
        byte[][] alt = names.stream().map(n -> Der.implicitPrimitive(2, n.getBytes(StandardCharsets.US_ASCII))).toArray(byte[][]::new);
        byte[] algorithm = Der.seq(Der.oid("1.2.840.113549.1.1.11"), Der.nul());
        Instant now = Instant.now();
        byte[] body = Der.seq(Der.explicit(0, Der.integer(2)), Der.integer(BigInteger.valueOf(System.nanoTime())), algorithm,
                authority.cert().getSubjectX500Principal().getEncoded(),
                Der.seq(Der.time(now.minus(Duration.ofHours(1))), Der.time(now.plus(validity))),
                new javax.security.auth.x500.X500Principal("CN=" + names.getFirst()).getEncoded(), key.getEncoded(),
                Der.explicit(3, Der.seq(Der.seq(Der.oid("2.5.29.17"), Der.octets(Der.seq(alt))))));
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(authority.key());
        s.update(body);
        return CertAuthority.parse(Der.seq(body, algorithm, Der.bits(s.sign())));
    }

    private PublicKey accountKey(Map<String, Object> jwk) throws GeneralSecurityException {
        String x = Json.str(jwk, "x", "");
        String y = Json.str(jwk, "y", "");
        String canonical = "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\"" + x + "\",\"y\":\"" + y + "\"}";
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
        accountPoint = Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        AlgorithmParameters curve = AlgorithmParameters.getInstance("EC");
        curve.init(new ECGenParameterSpec("secp256r1"));
        ECPoint point = new ECPoint(new BigInteger(1, Base64.getUrlDecoder().decode(x)), new BigInteger(1, Base64.getUrlDecoder().decode(y)));
        return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(point, curve.getParameterSpec(ECParameterSpec.class)));
    }

    private static String text(String encoded) {
        return new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
    }

    private static void problem(HttpExchange x, String type, String detail) throws IOException {
        answer(x, BAD_REQUEST, Json.write(Json.map("type", "urn:ietf:params:acme:error:" + type, "detail", detail)));
    }

    private static void answer(HttpExchange x, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
        x.getResponseBody().write(b);
    }
}
