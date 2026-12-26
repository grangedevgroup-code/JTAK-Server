package org.jtak.auth;

import org.jtak.store.Collection;
import org.jtak.util.Digests;
import org.jtak.util.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** Issues, checks and revokes the signed bearer tokens handed out by the OAuth token endpoint. */
public final class OAuth implements java.io.Closeable {
    private static final int TOKEN_ID_BYTES = 12;
    private static final int MAX_TRACKED_TOKENS = 5000;
    private static final int MAX_TOKENS_PER_USER_WHEN_FULL = 200;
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
        prune(now, user);
        return new Issued(token, jti, exp);
    }

    /** An access token and the refresh token that replaces it later. */
    public record Pair(Issued access, Issued refresh) {
    }

    public Pair issuePair(String user) {
        return new Pair(issue(user, "access", ACCESS_LIFE), issue(user, "refresh", REFRESH_LIFE));
    }

    /** Trades a refresh token for new tokens once, or returns null when it is no longer valid. */
    public synchronized Pair refresh(String token) {
        Map<String, Object> claims = check(token, "refresh");
        if (claims == null) {
            return null;
        }
        revoke(Json.str(claims, "jti", ""));
        return issuePair(Json.str(claims, "sub", ""));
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
    public synchronized void revokeUser(String user) {
        for (Map<String, Object> t : issued.values()) {
            if (user.equalsIgnoreCase(Json.str(t, "user", ""))) {
                issued.delete(Json.str(t, "jti", ""));
            }
        }
    }

    public List<Map<String, Object>> list() {
        return new ArrayList<>(issued.values());
    }

    // Forgets expired tokens once many are stored, and then the oldest ones of a user who holds too many.
    private void prune(Instant now, String user) {
        if (issued.size() < MAX_TRACKED_TOKENS) {
            return;
        }
        for (Map<String, Object> t : issued.values()) {
            if (Instant.parse(Json.str(t, "expires", now.toString())).isBefore(now)) {
                issued.delete(Json.str(t, "jti", ""));
            }
        }
        if (issued.size() < MAX_TRACKED_TOKENS) {
            return;
        }
        List<Map<String, Object>> held = issued.values().stream().filter(t -> user.equalsIgnoreCase(Json.str(t, "user", "")))
                .sorted(Comparator.comparing(t -> Instant.parse(Json.str(t, "issued", now.toString())))).toList();
        for (Map<String, Object> oldest : held.subList(0, Math.max(0, held.size() - MAX_TOKENS_PER_USER_WHEN_FULL))) {
            issued.delete(Json.str(oldest, "jti", ""));
        }
    }

    private byte[] hmac(String body) {
        return Digests.hmacSha256(key, body.getBytes(StandardCharsets.US_ASCII));
    }

    @Override
    public void close() throws IOException {
        issued.close();
    }
}
