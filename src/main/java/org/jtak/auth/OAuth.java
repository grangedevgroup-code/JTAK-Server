package org.jtak.auth;

import org.jtak.store.Collection;
import org.jtak.util.Json;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/** Issues, checks and revokes the signed bearer tokens handed out by the OAuth token endpoint. */
public final class OAuth implements java.io.Closeable {
    private static final int TOKEN_ID_BYTES = 12;
    private static final int MAX_TRACKED_TOKENS = 5000;
    public static final Duration ACCESS_LIFE = Duration.ofHours(12);
    public static final Duration REFRESH_LIFE = Duration.ofDays(30);
    private static final String HEADER = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
    private static final SecureRandom RANDOM = new SecureRandom();

    private final byte[] key;
    private final Collection issued;

    public OAuth(Path certDir, Path dbDir) throws IOException {
        this.key = org.jtak.core.Missions.loadKey(certDir.resolve("oauth-token.key"));
        this.issued = new Collection(dbDir.resolve("oauth-tokens.jsonl"));
    }

    /** A signed token and when it expires. */
    public record Issued(String token, String jti, Instant expires) {
    }

    /** Signs a token of the given use (access or refresh) for a user. */
    public Issued issue(String user, String use, Duration life) {
        byte[] raw = new byte[TOKEN_ID_BYTES];
        RANDOM.nextBytes(raw);
        String jti = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        Instant now = Instant.now();
        Instant exp = now.plus(life);
        Map<String, Object> claims = Json.map("jti", jti, "iat", now.getEpochSecond(), "exp", exp.getEpochSecond(),
                "sub", user, "user_name", user, "iss", "JTAK-Server", "use", use, "scope", List.of("read", "write"));
        String body =
                HEADER
                        + "."
                        + Base64.getUrlEncoder()
                                .withoutPadding()
                                .encodeToString(
                                        Json.write(claims).getBytes(StandardCharsets.UTF_8));
        String token = body + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(hmac(body));
        issued.put(jti, Json.map("jti", jti, "user", user, "use", use, "issued", now.toString(), "expires", exp.toString()));
        prune(now);
        return new Issued(token, jti, exp);
    }

    /** Returns the claims of a valid, unexpired and unrevoked token of this use, or null. */
    public Map<String, Object> check(String token, String use) {
        if (token == null) {
            return null;
        }
        String[] parts = token.strip().split("\\.");
        if (parts.length != 3 || !parts[0].equals(HEADER)) {
            return null;
        }
        try {
            if (!MessageDigest.isEqual(Base64.getUrlDecoder().decode(parts[2]), hmac(parts[0] + "." + parts[1]))) {
                return null;
            }
            Map<String, Object> c =
                    Json.parseObject(
                            new String(
                                    Base64.getUrlDecoder().decode(parts[1]),
                                    StandardCharsets.UTF_8));
            if (!use.equals(Json.str(c, "use", "")) || Json.num(c, "exp", 0) < Instant.now().getEpochSecond()
                    || !issued.has(Json.str(c, "jti", ""))) {
                return null;
            }
            return c;
        } catch (IllegalArgumentException | Json.ParseException e) {
            return null;
        }
    }

    public boolean revoke(String jti) {
        return issued.delete(jti);
    }

    /** Revokes every token a user holds, as when the account is deleted or its password changes. */
    public void revokeUser(String user) {
        for (Map<String, Object> t : issued.values()) {
            if (user.equalsIgnoreCase(Json.str(t, "user", ""))) {
                issued.delete(Json.str(t, "jti", ""));
            }
        }
    }

    public List<Map<String, Object>> list() {
        return new ArrayList<>(issued.values());
    }

    private void prune(Instant now) {
        if (issued.size() < MAX_TRACKED_TOKENS) {
            return;
        }
        for (Map<String, Object> t : issued.values()) {
            if (Instant.parse(Json.str(t, "expires", now.toString())).isBefore(now)) {
                issued.delete(Json.str(t, "jti", ""));
            }
        }
    }

    private byte[] hmac(String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(body.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() throws IOException {
        issued.close();
    }
}
