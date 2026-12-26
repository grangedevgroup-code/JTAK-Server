package org.jtak;

import com.sun.net.httpserver.HttpServer;
import org.jtak.util.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Sign-in and token checks against a fake OpenID Connect provider. */
class OidcTest {
    static Server server;
    static HttpServer idp;
    static String issuer;
    static int http;
    static KeyPair rsa;
    static KeyPair ec;
    static KeyPair stranger;
    static final Map<String, String> challenges = new HashMap<>();

    static String b64(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    static byte[] unsigned(BigInteger v, int len) {
        byte[] b = v.toByteArray();
        if (b.length == len) {
            return b;
        }
        byte[] out = new byte[len];
        int n = Math.min(len, b.length);
        System.arraycopy(b, b.length - n, out, len - n, n);
        return out;
    }

    static String jwt(String alg, String kid, PrivateKey key, Map<String, Object> claims) throws Exception {
        String head = b64(Json.write(Json.map("alg", alg, "kid", kid, "typ", "JWT")).getBytes(StandardCharsets.UTF_8));
        String body = b64(Json.write(claims).getBytes(StandardCharsets.UTF_8));
        Signature s = Signature.getInstance(alg.equals("ES256") ? "SHA256withECDSAinP1363Format" : "SHA256withRSA");
        s.initSign(key);
        s.update((head + "." + body).getBytes(StandardCharsets.US_ASCII));
        return head + "." + body + "." + b64(s.sign());
    }

    static Map<String, Object> claims(String user, List<String> groups) {
        long now = Instant.now().getEpochSecond();
        return Json.map("iss", issuer, "aud", "jtak", "sub", "id-" + user, "preferred_username", user,
                "groups", groups, "iat", now, "exp", now + 300);
    }

    @BeforeAll
    static void start() throws Exception {
        System.setProperty("jtak.localAgent", "false");
        KeyPairGenerator kg = KeyPairGenerator.getInstance("RSA");
        kg.initialize(2048);
        rsa = kg.generateKeyPair();
        stranger = kg.generateKeyPair();
        KeyPairGenerator eg = KeyPairGenerator.getInstance("EC");
        eg.initialize(new ECGenParameterSpec("secp256r1"));
        ec = eg.generateKeyPair();
        idp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        issuer = "http://127.0.0.1:" + idp.getAddress().getPort();
        idp.createContext("/.well-known/openid-configuration", x -> reply(x, Json.write(Json.map("issuer", issuer,
                "authorization_endpoint", issuer + "/auth", "token_endpoint", issuer + "/token", "jwks_uri", issuer + "/jwks"))));
        RSAPublicKey rp = (RSAPublicKey) rsa.getPublic();
        ECPublicKey ep = (ECPublicKey) ec.getPublic();
        String jwks = Json.write(Json.map("keys", List.of(
                Json.map("kty", "RSA", "kid", "k1", "use", "sig", "n", b64(unsigned(rp.getModulus(), 256)),
                        "e", b64(rp.getPublicExponent().toByteArray())),
                Json.map("kty", "EC", "kid", "e1", "crv", "P-256", "x", b64(unsigned(ep.getW().getAffineX(), 32)),
                        "y", b64(unsigned(ep.getW().getAffineY(), 32))))));
        idp.createContext("/jwks", x -> reply(x, jwks));
        idp.createContext(
                "/token",
                x -> {
                    Map<String, String> f = new HashMap<>();
                    for (String kv :
                            new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)
                                    .split("&")) {
                        String[] p = kv.split("=", 2);
                        f.put(
                                URLDecoder.decode(p[0], StandardCharsets.UTF_8),
                                p.length > 1
                                        ? URLDecoder.decode(p[1], StandardCharsets.UTF_8)
                                        : "");
                    }
                    try {
                        String sum =
                                b64(
                                        MessageDigest.getInstance("SHA-256")
                                                .digest(
                                                        f.getOrDefault("code_verifier", "")
                                                                .getBytes(
                                                                        StandardCharsets
                                                                                .US_ASCII)));
                        if (!"good-code".equals(f.get("code"))
                                || !challenges.containsValue(sum)
                                || !"jtak".equals(f.get("client_id"))) {
                            x.sendResponseHeaders(400, -1);
                            x.close();
                            return;
                        }
                        reply(
                                x,
                                Json.write(
                                        Json.map(
                                                "access_token",
                                                "opaque",
                                                "id_token",
                                                jwt(
                                                        "RS256",
                                                        "k1",
                                                        rsa.getPrivate(),
                                                        claims("olivia", List.of("/tak/Blue"))))));
                    } catch (Exception e) {
                        x.sendResponseHeaders(500, -1);
                        x.close();
                    }
                });
        idp.start();

        Path dir = Files.createTempDirectory("jtak-oidc");
        Config c = new Config();
        c.bind = "127.0.0.1";
        c.address = "127.0.0.1";
        c.tcpPort = 0;
        c.udpPort = 0;
        c.tlsPort = 0;
        c.httpPort = FederationTest.freePort();
        c.httpsPort = 0;
        c.enrollPort = 0;
        c.multicastEnabled = false;
        c.oauth = new java.util.LinkedHashMap<>(Json.map("enabled", true, "name", "Test IdP", "issuer", issuer,
                "clientId", "jtak", "audience", "jtak", "adminGroup", "tak-admins"));
        c.save(dir.resolve("config.json"));
        http = c.httpPort;
        server = new Server(dir, "test");
        server.directory.putUser("alice", "alicepass1", false, List.of("Blue"), List.of("Blue"));
        server.start();
    }

    static void reply(com.sun.net.httpserver.HttpExchange x, String body) throws java.io.IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().add("Content-Type", "application/json");
        x.sendResponseHeaders(200, b.length);
        x.getResponseBody().write(b);
        x.close();
    }

    @AfterAll
    static void stop() {
        server.close();
        idp.stop(0);
    }

    static HttpResponse<String> get(String path, String header, String value) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http + path)).GET();
        if (header != null) {
            b.header(header, value);
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    static int me(String token) throws Exception {
        return get("/api/me", "Authorization", "Bearer " + token).statusCode();
    }

    @Test
    void providerTokensSignInAndBadOnesAreRefused() throws Exception {
        String good = jwt("RS256", "k1", rsa.getPrivate(), claims("olivia", List.of("/tak/Blue")));
        HttpResponse<String> me = get("/api/me", "Authorization", "Bearer " + good);
        assertEquals(200, me.statusCode(), me.body());
        assertTrue(me.body().contains("olivia") && me.body().contains("Blue"), me.body());
        assertEquals(200, me(jwt("ES256", "e1", ec.getPrivate(), claims("eve", List.of("Blue")))));

        assertEquals(401, me(jwt("RS256", "k1", stranger.getPrivate(), claims("olivia", List.of("Blue")))), "a foreign key was accepted");
        String[] p = good.split("\\.");
        Map<String, Object> forged = claims("olivia", List.of("tak-admins"));
        assertEquals(401, me(p[0] + "." + b64(Json.write(forged).getBytes(StandardCharsets.UTF_8)) + "." + p[2]), "edited claims were accepted");
        Map<String, Object> old = claims("olivia", List.of("Blue"));
        old.put("exp", Instant.now().getEpochSecond() - 600);
        assertEquals(401, me(jwt("RS256", "k1", rsa.getPrivate(), old)), "an expired token was accepted");
        Map<String, Object> aud = claims("olivia", List.of("Blue"));
        aud.put("aud", "someone-else");
        assertEquals(401, me(jwt("RS256", "k1", rsa.getPrivate(), aud)), "a token for another audience was accepted");
        Map<String, Object> iss = claims("olivia", List.of("Blue"));
        iss.put("iss", "http://evil.example");
        assertEquals(401, me(jwt("RS256", "k1", rsa.getPrivate(), iss)), "a token from another issuer was accepted");
        String none = b64("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8)) + "." + p[1] + ".";
        assertEquals(401, me(none + "x"), "an unsigned token was accepted");
        assertEquals(401, me(jwt("RS256", "k1", rsa.getPrivate(), claims("alice", List.of("Blue")))), "a provider token took over a local account");

        String user = jwt("RS256", "k1", rsa.getPrivate(), claims("olivia", List.of("Blue")));
        assertEquals(403, get("/api/users", "Authorization", "Bearer " + user).statusCode());
        String admin = jwt("RS256", "k1", rsa.getPrivate(), claims("oscar", List.of("tak-admins")));
        assertEquals(200, get("/api/users", "Authorization", "Bearer " + admin).statusCode());
    }

    @Test
    void aTokenForAnotherAppIsRefusedWhenNoAudienceIsSet() throws Exception {
        Object audience = server.config().oauth.remove("audience");
        try {
            Map<String, Object> other = claims("olivia", List.of("Blue"));
            other.put("aud", "someone-else");
            assertEquals(401, me(jwt("RS256", "k1", rsa.getPrivate(), other)));
            assertEquals(200, me(jwt("RS256", "k1", rsa.getPrivate(), claims("olivia", List.of("Blue")))));
        } finally {
            server.config().oauth.put("audience", audience);
        }
    }

    private static org.jtak.auth.Oidc withPinnedKey(Config c, KeyPair key) {
        c.oauth.put("enabled", true);
        c.oauth.put("publicKeys", List.of(pem(key)));
        return new org.jtak.auth.Oidc(() -> c, null);
    }

    private static String pem(KeyPair key) {
        return "-----BEGIN PUBLIC KEY-----\n" + Base64.getEncoder().encodeToString(key.getPublic().getEncoded()) + "\n-----END PUBLIC KEY-----";
    }

    @Test
    void aRemovedKeyStopsWorkingAtOnce() throws Exception {
        Config c = new Config();
        org.jtak.auth.Oidc oidc = withPinnedKey(c, rsa);
        String token = jwt("RS256", "", rsa.getPrivate(), claims("pat", List.of()));
        assertEquals("pat", oidc.verify(token).get("preferred_username"));
        c.oauth.put("publicKeys", List.of(pem(stranger)));
        org.junit.jupiter.api.Assertions.assertThrows(java.security.GeneralSecurityException.class, () -> oidc.verify(token));
    }

    @Test
    void aBrokenGroupPatternLetsNobodyIn() {
        Config c = new Config();
        org.jtak.auth.Oidc oidc = withPinnedKey(c, rsa);
        c.oauth.put("groupNameRegex", "tak_(");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> oidc.claims(claims("pat", List.of("Payroll"))));
    }

    @Test
    void dashboardSignInRunsThroughTheProvider() throws Exception {
        assertTrue(get("/api/auth/options", null, null).body().contains("\"external\":\"Test IdP\""));
        assertTrue(get("/.well-known/openid-configuration", null, null).body().contains(issuer + "/token"));
        HttpResponse<String> go = get("/login/auth?next=" + java.net.URLEncoder.encode("/#/map", StandardCharsets.UTF_8), null, null);
        assertEquals(302, go.statusCode());
        URI to = URI.create(go.headers().firstValue("location").orElse(""));
        assertEquals(issuer + "/auth", to.getScheme() + "://" + to.getAuthority() + to.getPath());
        Map<String, String> q = new HashMap<>();
        for (String kv : to.getRawQuery().split("&")) {
            String[] p = kv.split("=", 2);
            q.put(p[0], URLDecoder.decode(p[1], StandardCharsets.UTF_8));
        }
        assertEquals("S256", q.get("code_challenge_method"));
        challenges.put(q.get("state"), q.get("code_challenge"));
        String cookie = go.headers().allValues("set-cookie").stream().filter(s -> s.startsWith("jtak_oidc=")).findFirst().orElse("");
        assertTrue(cookie.contains("SameSite=Lax") && cookie.contains("HttpOnly"), cookie);
        String state = cookie.substring("jtak_oidc=".length(), cookie.indexOf(';'));
        assertEquals(q.get("state"), state);

        assertEquals(400, get("/login/redirect?code=good-code&state=" + state, "Cookie", "jtak_oidc=other").statusCode(),
                "a callback without the browser's state cookie was accepted");
        HttpResponse<String> back = get("/login/redirect?code=good-code&state=" + state, "Cookie", "jtak_oidc=" + state);
        assertEquals(200, back.statusCode(), back.body());
        assertTrue(back.body().contains("url=/#/map"), back.body());
        String session = back.headers().allValues("set-cookie").stream().filter(s -> !s.startsWith("jtak_oidc=")).findFirst().orElse("");
        HttpResponse<String> me = get("/api/me", "Cookie", session.substring(0, session.indexOf(';')));
        assertEquals(200, me.statusCode());
        assertTrue(me.body().contains("olivia"), me.body());
        assertEquals(400, get("/login/redirect?code=good-code&state=" + state, "Cookie", "jtak_oidc=" + state).statusCode(),
                "a sign-in state was used twice");

        HttpResponse<String> evil = get("/login/auth?next=" + java.net.URLEncoder.encode("//evil.example/x", StandardCharsets.UTF_8), null, null);
        String st2 = evil.headers().allValues("set-cookie").get(0).replaceFirst("jtak_oidc=([^;]+);.*", "$1");
        URI to2 = URI.create(evil.headers().firstValue("location").orElse(""));
        String ch2 =
                Arrays.stream(to2.getRawQuery().split("&"))
                        .filter(s -> s.startsWith("code_challenge="))
                        .findFirst()
                        .orElse("=")
                        .split("=")[1];
        challenges.put(st2, URLDecoder.decode(ch2, StandardCharsets.UTF_8));
        HttpResponse<String> back2 = get("/login/redirect?code=good-code&state=" + st2, "Cookie", "jtak_oidc=" + st2);
        assertTrue(back2.body().contains("url=/\"") && !back2.body().contains("evil"), back2.body());
    }

    private static Map<String, Object> webKey(String kid, KeyPair key, Object... more) {
        RSAPublicKey pub = (RSAPublicKey) key.getPublic();
        Map<String, Object> jwk = Json.map("kty", "RSA", "n", b64(unsigned(pub.getModulus(), 256)), "e", b64(pub.getPublicExponent().toByteArray()));
        if (!kid.isEmpty()) {
            jwk.put("kid", kid);
        }
        jwk.putAll(Json.map(more));
        return jwk;
    }

    @Test
    void onlyUsableSigningKeysOfTheProviderCount() throws Exception {
        String keys = Json.write(Json.map("keys", List.of(webKey("enc", stranger, "use", "enc"), Json.map("kty", "oct", "kid", "shared", "k", "AAAA"),
                Json.map("kty", "EC", "crv", "P-256", "kid", "bent", "x", "AQ", "y", "AQ"), Json.map("kty", "RSA", "n", "***", "e", "AQAB"), webKey("", rsa))));
        idp.createContext("/odd-jwks", x -> reply(x, keys));
        Config c = new Config();
        c.oauth.putAll(Json.map("enabled", true, "issuer", issuer, "jwksUrl", issuer + "/odd-jwks", "clientId", "jtak"));
        org.jtak.auth.Oidc oidc = new org.jtak.auth.Oidc(() -> c, null);
        for (String kid : List.of("", "a key it never named")) {
            assertEquals("pat", oidc.verify(jwt("RS256", kid, rsa.getPrivate(), claims("pat", List.of()))).get("preferred_username"));
        }
        for (String kid : List.of("enc", "")) {
            String forged = jwt("RS256", kid, stranger.getPrivate(), claims("pat", List.of()));
            org.junit.jupiter.api.Assertions.assertThrows(java.security.GeneralSecurityException.class, () -> oidc.verify(forged), "a key for encryption signed someone in");
        }
        String token = jwt("RS256", "", rsa.getPrivate(), claims("pat", List.of()));
        String cut = token.substring(0, token.lastIndexOf('.') + 1) + "AAAA";
        org.junit.jupiter.api.Assertions.assertThrows(java.security.GeneralSecurityException.class, () -> oidc.verify(cut));
        c.oauth.put("jwksUrl", issuer + "/jwks");
        assertEquals("pat", oidc.verify(token).get("preferred_username"), "a token that names no key was not checked against the named ones");
    }

    @Test
    void aProviderWithoutItsAddressesIsReported() throws Exception {
        Config c = new Config();
        c.oauth.putAll(Json.map("enabled", true, "publicKeys", List.of(pem(rsa)), "clientId", "jtak"));
        org.jtak.auth.Oidc oidc = new org.jtak.auth.Oidc(() -> c, null);
        assertEquals("the identity provider has no sign-in address",
                org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class, () -> oidc.start("https://here/", "/")).getMessage());
        assertEquals("the identity provider has no token address",
                org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class, () -> oidc.exchange("code", "verifier", "https://here/")).getMessage());
        assertEquals(null, oidc.finish(null));
        assertEquals(null, oidc.finish("never started"));
    }
}
