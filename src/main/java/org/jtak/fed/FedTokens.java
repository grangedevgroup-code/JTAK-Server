package org.jtak.fed;

import org.jtak.util.Json;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/** Signs and checks the JWTs that let a federate connect with a token instead of a client certificate. */
public final class FedTokens {
    private static final int TOKEN_ID_BYTES = 12;
    static final String AUDIENCE = "jtak-federation";
    private static final String HEADER = b64("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
    private static final SecureRandom RANDOM = new SecureRandom();
    private final byte[] key;

    public FedTokens(Path keyFile) throws IOException {
        if (Files.exists(keyFile)) {
            key = Files.readAllBytes(keyFile);
        } else {
            key = new byte[32];
            RANDOM.nextBytes(key);
            Files.createDirectories(keyFile.getParent());
            Files.write(keyFile, key);
            try {
                Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException e) {
                keyFile.toFile().setReadable(false, false);
                keyFile.toFile().setReadable(true, true);
            }
        }
        if (key.length < 32) {
            throw new IOException("the federation token key in " + keyFile + " is too short");
        }
    }

    private static String b64(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private byte[] mac(String body) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key, "HmacSHA256"));
            return m.doFinal(body.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Signs a token for this federate name, fingerprint and CA, expiring at the given epoch second or never when 0. */
    public String sign(String name, String fingerprint, String caFingerprint, long expires) {
        byte[] jti = new byte[TOKEN_ID_BYTES];
        RANDOM.nextBytes(jti);
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("name", name);
        if (!fingerprint.isEmpty()) {
            c.put("fingerprint", fingerprint);
        }
        if (!caFingerprint.isEmpty()) {
            c.put("caFingerprint", caFingerprint);
        }
        c.put("aud", AUDIENCE);
        c.put("iat", Instant.now().getEpochSecond());
        if (expires > 0) {
            c.put("exp", expires);
        }
        c.put("jti", b64(jti));
        String body = HEADER + "." + b64(Json.write(c).getBytes(StandardCharsets.UTF_8));
        return body + "." + b64(mac(body));
    }

    /** Signs a federation hub token for a token group, expiring at the given epoch second or never when 0. */
    public String signGroup(String name, String group, String jti, long expires) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("name", name);
        c.put("aud", AUDIENCE);
        c.put("iat", Instant.now().getEpochSecond());
        if (expires > 0) {
            c.put("exp", expires);
        }
        c.put("jti", jti);
        c.put("grp", group);
        String body = HEADER + "." + b64(Json.write(c).getBytes(StandardCharsets.UTF_8));
        return body + "." + b64(mac(body));
    }

    /** The claims of a token this server signed, or null when it is forged, malformed or expired. */
    public Map<String, Object> verify(String token) {
        String[] p = token.split("\\.", -1);
        if (p.length != 3 || !p[0].equals(HEADER)) {
            return null;
        }
        byte[] sig;
        Map<String, Object> c;
        try {
            sig = Base64.getUrlDecoder().decode(p[2]);
            c = Json.parseObject(new String(Base64.getUrlDecoder().decode(p[1]), StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            return null;
        }
        if (!MessageDigest.isEqual(sig, mac(p[0] + "." + p[1]))) {
            return null;
        }
        if (!AUDIENCE.equals(Json.str(c, "aud", "")) || Json.str(c, "name", "").isEmpty()) {
            return null;
        }
        long exp = Json.num(c, "exp", 0);
        if (exp > 0 && Instant.now().getEpochSecond() >= exp) {
            return null;
        }
        return c;
    }

    /** True when the token belongs to a token federate or to a CA that allows token sign-in. */
    public static boolean allowed(Map<String, Object> cfg, Map<String, Object> claims) {
        Map<String, Object> f = FedConfig.federate(cfg, Json.str(claims, "fingerprint", ""), Json.str(claims, "name", ""));
        if (f != null && Json.bool(f, "tokenFederate", false) && !Json.bool(f, "disabled", false)) {
            long exp = Json.num(f, "tokenExpiration", 0);
            return exp <= 0 || Instant.now().getEpochSecond() < exp;
        }
        Map<String, Object> ca = FedConfig.federateCa(cfg, Json.str(claims, "caFingerprint", ""));
        return ca != null && Json.bool(ca, "allowTokenAuth", false);
    }
}
