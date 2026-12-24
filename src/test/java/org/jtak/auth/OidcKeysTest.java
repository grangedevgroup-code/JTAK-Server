package org.jtak.auth;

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
}
