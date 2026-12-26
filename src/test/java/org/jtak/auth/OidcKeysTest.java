package org.jtak.auth;

import java.io.IOException;
import java.time.Duration;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import org.jtak.pki.CertAuthority;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PSSParameterSpec;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jtak.Config;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;

/** The signature kinds, keys and claim rules an outside identity provider may use. */
class OidcKeysTest {
    private final Config config = new Config();
    private final Oidc oidc = new Oidc(() -> config, null);

    private static KeyPair keys(String algorithm, String curve) throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance(algorithm);
        if (curve.isEmpty()) {
            g.initialize(2048);
        } else if (algorithm.equals("EC")) {
            g.initialize(new ECGenParameterSpec(curve));
        }
        return g.generateKeyPair();
    }

    private static String b64(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static String pem(KeyPair k) {
        return "-----BEGIN PUBLIC KEY-----\n" + Base64.getEncoder().encodeToString(k.getPublic().getEncoded()) + "\n-----END PUBLIC KEY-----";
    }

    private static Signature signature(String alg) throws GeneralSecurityException {
        String bits = alg.substring(2);
        return switch (alg.substring(0, 2)) {
            case "RS" -> Signature.getInstance("SHA" + bits + "withRSA");
            case "ES" -> Signature.getInstance("SHA" + bits + "withECDSAinP1363Format");
            case "PS" -> {
                Signature s = Signature.getInstance("RSASSA-PSS");
                int saltBytes = MessageDigest.getInstance("SHA-" + bits).getDigestLength();
                s.setParameter(new PSSParameterSpec("SHA-" + bits, "MGF1", new MGF1ParameterSpec("SHA-" + bits), saltBytes, 1));
                yield s;
            }
            default -> Signature.getInstance("Ed25519");
        };
    }

    private static String token(String alg, PrivateKey key, Map<String, Object> claims) throws Exception {
        String text = b64(Json.write(Json.map("alg", alg)).getBytes(StandardCharsets.UTF_8)) + "." + b64(Json.write(claims).getBytes(StandardCharsets.UTF_8));
        Signature s = signature(alg);
        s.initSign(key);
        s.update(text.getBytes(StandardCharsets.US_ASCII));
        return text + "." + b64(s.sign());
    }

    private static Map<String, Object> claims(Object... more) {
        Map<String, Object> m = Json.map("preferred_username", "pat", "exp", Instant.now().plusSeconds(300).getEpochSecond());
        m.putAll(Json.map(more));
        return m;
    }

    private String problem(String token) {
        return assertThrows(GeneralSecurityException.class, () -> oidc.verify(token)).getMessage();
    }

    @Test
    void everySignatureKindIsCheckedWithTheRightKey() throws Exception {
        KeyPair rsa = keys("RSA", "");
        KeyPair ec = keys("EC", "secp384r1");
        KeyPair wide = keys("EC", "secp521r1");
        KeyPair ed = keys("Ed25519", "Ed25519");
        config.oauth.put("enabled", true);
        config.oauth.put("publicKeys", List.of(pem(rsa), pem(ec), pem(wide), pem(ed)));
        for (Map.Entry<String, KeyPair> e : Map.of("RS384", rsa, "RS512", rsa, "PS256", rsa, "PS384", rsa, "PS512", rsa, "ES384", ec, "ES512", wide, "EdDSA", ed).entrySet()) {
            String good = token(e.getKey(), e.getValue().getPrivate(), claims());
            assertEquals("pat", oidc.verify(good).get("preferred_username"), e.getKey());
            assertTrue(problem(good.substring(0, good.length() - 6) + "AAAAAA").contains("signature"), e.getKey());
        }
        assertFalse(Oidc.verifySignature("XX256", rsa.getPublic(), new byte[1], new byte[1]));
        assertFalse(Oidc.verifySignature("ES256", rsa.getPublic(), new byte[1], new byte[1]));
        assertEquals("the token is not valid yet", problem(token("RS256", rsa.getPrivate(), claims("nbf", Instant.now().plusSeconds(600).getEpochSecond()))));
        assertEquals("malformed token", problem("one.two"));
        config.oauth.put("publicKeys", List.of("-----BEGIN PUBLIC KEY-----\nAAAA\n-----END PUBLIC KEY-----"));
        assertEquals("unsupported public key", problem(token("RS256", rsa.getPrivate(), claims())));
        config.oauth.put("enabled", false);
        assertEquals("outside sign-in is off", problem(token("RS256", rsa.getPrivate(), claims())));
    }

    @Test
    void keysFromAKeyListKeepTheirCurve() throws Exception {
        for (Map.Entry<String, String> e : Map.of("P-256", "secp256r1", "P-384", "secp384r1", "P-521", "secp521r1").entrySet()) {
            ECPublicKey made = (ECPublicKey) keys("EC", e.getValue()).getPublic();
            ECPublicKey read = (ECPublicKey) Oidc.jwk(Json.map("kty", "EC", "crv", e.getKey(), "x", number(made.getW().getAffineX()), "y", number(made.getW().getAffineY())));
            assertEquals(made.getW(), read.getW(), e.getKey());
        }
        assertThrows(GeneralSecurityException.class, () -> Oidc.jwk(Json.map("kty", "EC", "crv", "P-1", "x", "AQ", "y", "AQ")));
        assertThrows(GeneralSecurityException.class, () -> Oidc.jwk(Json.map("kty", "oct", "k", "AQ")));
    }

    private static String number(BigInteger n) {
        return b64(n.toByteArray());
    }

    @Test
    void claimsFollowTheConfiguredRules() {
        config.oauth.putAll(Json.map("usernameClaim", "profile.login", "groupsClaim", "realm.roles", "groupNameRegex", "^tak-(\\w+)$", "adminClaimName", "tak_admin", "callsignClaim", "call"));
        Map<String, Object> from = Json.map("profile", Json.map("login", "sam"), "realm", Json.map("roles", List.of("tak-Blue", "/org/tak-Red", "payroll", 7)), "tak_admin", true, "call", "SAM-1");
        assertEquals(new Oidc.Claims("sam", true, Set.of("Blue", "Red"), "SAM-1"), oidc.claims(from));
        config.oauth.putAll(Json.map("adminClaimValue", "chief", "groupPrefix", "B", "addAnonymous", true));
        assertEquals(new Oidc.Claims("sam", false, Set.of("Blue", config.anonymousGroup), "SAM-1"), oidc.claims(from));
        from.put("tak_admin", "chief");
        from.remove("call");
        assertEquals(new Oidc.Claims("sam", true, Set.of("Blue", config.anonymousGroup), ""), oidc.claims(from));
        assertThrows(IllegalArgumentException.class, () -> oidc.claims(Json.map("sub", "no/slashes\nhere")));
    }

    @Test
    void theSignInButtonNamesTheProvider() {
        assertEquals("", oidc.buttonName());
        config.oauth.putAll(Json.map("enabled", true, "issuer", "https://id.example.org", "clientId", "jtak"));
        assertEquals("your organization", oidc.buttonName());
        config.oauth.put("loginButton", false);
        assertEquals("", oidc.buttonName());
    }

    @Test
    void aKeyMayComeFromACertificate(@TempDir Path dir) throws Exception {
        CertAuthority.Issued signer = CertAuthority.loadOrCreate(dir, "Org", "Unit", 2048).issueClient("signer", Duration.ofDays(1));
        config.oauth.put("enabled", true);
        config.oauth.put("publicKeys", List.of(org.jtak.pki.Pem.certificate(signer.cert())));
        assertEquals("pat", oidc.verify(token("RS256", signer.key(), claims())).get("preferred_username"));
        config.oauth.put("publicKeys", List.of("-----BEGIN PUBLIC KEY-----\nAAAA\n-----END PUBLIC KEY-----"));
        assertTrue(problem(token("RS256", signer.key(), claims())).contains("unsupported public key"));
    }

    @Test
    void waitingSignInsAreLimited() throws Exception {
        config.oauth.put("enabled", true);
        config.oauth.put("clientId", "jtak");
        config.oauth.put("discoveryUrl", "ftp://provider.example/config");
        assertTrue(assertThrows(IOException.class, () -> oidc.start("http://here/login", "/")).getMessage().contains("must start with https://"));
        config.oauth.put("authEndpoint", "https://provider.example/authorize");
        String problem = assertThrows(IOException.class, () -> {
            while (true) {
                oidc.start("http://here/login", "/");
            }
        }).getMessage();
        assertTrue(problem.contains("too many sign-ins are waiting"), problem);
    }

    @Test
    void anyWayToFindTheKeysIsEnough() {
        assertFalse(oidc.usable());
        config.oauth.put("enabled", true);
        assertFalse(oidc.usable());
        for (Map.Entry<String, Object> way : Map.<String, Object>of("issuer", "https://id.example.org", "discoveryUrl", "https://id.example.org/d", "jwksUrl",
                "https://id.example.org/k", "publicKeys", List.of("key")).entrySet()) {
            config.oauth.put(way.getKey(), way.getValue());
            assertTrue(oidc.usable(), way.getKey());
            assertFalse(oidc.loginReady(), "sign-in was offered without a client id");
            config.oauth.remove(way.getKey());
        }
    }

    @Test
    void tokensThatCannotBeCheckedAreRefused() throws Exception {
        KeyPair rsa = keys("RSA", "");
        config.oauth.putAll(Json.map("enabled", true, "publicKeys", List.of(pem(rsa))));
        String body = "." + b64(Json.write(claims()).getBytes(StandardCharsets.UTF_8)) + ".AAAA";
        for (String header : List.of("{}", "{\"alg\":\"none\"}", "{\"alg\":\"HS256\"}")) {
            assertEquals("unsupported token algorithm", problem(b64(header.getBytes(StandardCharsets.UTF_8)) + body));
        }
        assertEquals("malformed token", problem("a".repeat(20_000) + body));
        String good = token("RS256", rsa.getPrivate(), claims());
        assertThrows(IllegalArgumentException.class, () -> oidc.verify(good.substring(0, good.lastIndexOf('.')) + ".A"));
        long now = Instant.now().getEpochSecond();
        for (Object expires : new Object[] {null, "tomorrow", now - 90}) {
            assertEquals("the token has expired", problem(token("RS256", rsa.getPrivate(), claims("exp", expires))));
        }
        for (long expires : new long[] {now - 30, Long.MAX_VALUE}) {
            assertEquals("pat", oidc.verify(token("RS256", rsa.getPrivate(), claims("exp", expires, "nbf", now + 30))).get("preferred_username"));
        }
        assertEquals("pat", oidc.verify(token("RS256", rsa.getPrivate(), claims("nbf", "soon"))).get("preferred_username"));
        config.oauth.put("audience", "jtak");
        assertEquals("the token audience does not match", problem(token("RS256", rsa.getPrivate(), claims("aud", "other"))));
        assertEquals("pat", oidc.verify(token("RS256", rsa.getPrivate(), claims("aud", List.of("other"), "azp", "jtak"))).get("preferred_username"));
    }

    @Test
    void providerKeysAreFetchedAgainOnlyWhenNeeded() throws Exception {
        KeyPair older = keys("RSA", "");
        KeyPair newer = keys("RSA", "");
        java.util.concurrent.atomic.AtomicReference<KeyPair> current = new java.util.concurrent.atomic.AtomicReference<>(older);
        java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
        com.sun.net.httpserver.HttpServer provider = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        String base = "http://127.0.0.1:" + provider.getAddress().getPort();
        provider.createContext("/", x -> {
            asked.incrementAndGet();
            java.security.interfaces.RSAPublicKey key = (java.security.interfaces.RSAPublicKey) current.get().getPublic();
            String answer = Json.write(Json.map("jwks_uri", base + "/keys", "keys", List.of(Json.map("kty", "RSA", "n", number(key.getModulus()), "e", number(key.getPublicExponent())))));
            x.sendResponseHeaders(200, answer.length());
            x.getResponseBody().write(answer.getBytes(StandardCharsets.UTF_8));
            x.close();
        });
        provider.start();
        try {
            config.oauth.putAll(Json.map("enabled", true, "discoveryUrl", base + "/one"));
            oidc.verify(token("RS256", older.getPrivate(), claims()));
            oidc.verify(token("RS256", older.getPrivate(), claims()));
            assertEquals(2, asked.get(), "the description and the keys were not kept");
            current.set(newer);
            assertTrue(problem(token("RS256", newer.getPrivate(), claims())).contains("signature"));
            assertEquals(2, asked.get(), "an unknown key made the server ask again at once");
            oidc.keys = new Oidc.Keys(oidc.keys.source(), oidc.keys.byKid(), oidc.keys.unnamed(), Instant.now().minusSeconds(60));
            oidc.verify(token("RS256", newer.getPrivate(), claims()));
            assertEquals(3, asked.get());
            oidc.keys = new Oidc.Keys(oidc.keys.source(), oidc.keys.byKid(), oidc.keys.unnamed(), Instant.now().minusSeconds(3600));
            oidc.discovery = new Oidc.Discovery(oidc.discovery.source(), oidc.discovery.doc(), Instant.now().minusSeconds(3600));
            oidc.verify(token("RS256", newer.getPrivate(), claims()));
            assertEquals(5, asked.get(), "an old description and old keys were kept");
            config.oauth.put("discoveryUrl", base + "/two");
            assertEquals(base + "/keys", oidc.discover().get("jwks_uri"));
            assertEquals(6, asked.get(), "the description of another address was used");
        } finally {
            provider.stop(0);
        }
    }

    @Test
    void unusualClaimsAreHandled() {
        config.oauth.putAll(Json.map("usernameClaim", "login", "groupNameRegex", "tak(-\\w+)?"));
        Map<String, Object> from = Json.map("login", 7, "preferred_username", " ", "email", "pat@example.org", "groups", java.util.Arrays.asList(null, "", " tak ", "tak-Blue", "/tak/", "a/"));
        assertEquals(new Oidc.Claims("pat@example.org", false, Set.of("tak", "-Blue"), ""), oidc.claims(from));
        config.oauth.put("groupNameRegex", "^[a-z]+");
        from.put("groups", "ops,,  crew /");
        assertEquals(Set.of("ops", "crew"), oidc.claims(from).groups());
        config.oauth.remove("groupNameRegex");
        assertEquals(Set.of("ops", "crew"), oidc.claims(from).groups());
        assertThrows(IllegalArgumentException.class, () -> oidc.claims(Json.map("groups", "ops")));
    }

    @Test
    void someoneWithoutGroupsJoinsTheOneForVisitors(@TempDir Path dir) throws Exception {
        KeyPair rsa = keys("RSA", "");
        config.oauth.putAll(Json.map("enabled", true, "publicKeys", List.of(pem(rsa))));
        try (Directory directory = new Directory(dir, () -> config)) {
            Oidc outside = new Oidc(() -> config, directory);
            assertEquals(Set.of(config.anonymousGroup), outside.identity(token("RS256", rsa.getPrivate(), claims())).inGroups());
            assertEquals(Set.of("Blue"), outside.identity(token("RS256", rsa.getPrivate(), claims("groups", "Blue"))).inGroups());
            assertTrue(outside.openIdConfiguration("http://here").contains("http://here/oauth/token"));
        }
    }

    @Test
    void aSignInIsTakenBackOnceAndInTime() throws Exception {
        config.oauth.putAll(Json.map("authEndpoint", "https://provider.example/authorize?tenant=1", "clientId", "jtak", "scope", "openid groups"));
        String[] started = oidc.start("http://here/login", "/map");
        assertTrue(started[1].startsWith("https://provider.example/authorize?tenant=1&response_type=code") && started[1].contains("scope=openid+groups"), started[1]);
        assertEquals("/map", oidc.finish(started[0]).next());
        assertEquals(java.util.Arrays.asList(null, null), java.util.Arrays.asList(oidc.finish(started[0]), oidc.finish(null)));
        oidc.pending.put("late", new Oidc.Pending("verifier", "/", Instant.now().minusSeconds(1)));
        assertEquals(null, oidc.finish("late"));
        oidc.pending.put("late", new Oidc.Pending("verifier", "/", Instant.now().minusSeconds(1)));
        oidc.start("http://here/login", "/");
        assertFalse(oidc.pending.containsKey("late"), "a sign-in that ran out was kept");
    }

    @Test
    void theProviderIsAskedOnlyAtAddressesThatAreAllowed() {
        config.oauth.put("enabled", true);
        for (String[] each : new String[][] {{"false", "ftp://127.0.0.1:1", "true"}, {"false", "http://127.0.0.1:1", "false"}, {"false", "https://127.0.0.1:1", "false"},
                {"true", "http://127.0.0.1:1", "true"}, {"true", "https://127.0.0.1:1", "false"}}) {
            config.hardened = Boolean.parseBoolean(each[0]);
            config.oauth.put("discoveryUrl", each[1]);
            config.oauth.put("tokenEndpoint", each[1]);
            for (org.junit.jupiter.api.function.Executable call : List.<org.junit.jupiter.api.function.Executable>of(oidc::discover, () -> oidc.exchange("code", "verifier", "https://here"))) {
                String said = String.valueOf(assertThrows(java.io.IOException.class, call).getMessage());
                assertEquals(Boolean.parseBoolean(each[2]), said.contains("must start with https://"), each[1] + ": " + said);
            }
        }
    }
}
