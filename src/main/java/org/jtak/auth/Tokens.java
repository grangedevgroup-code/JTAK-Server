package org.jtak.auth;

import org.jtak.store.Collection;
import org.jtak.util.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** API tokens that act as a user, stored only as SHA-256 hashes. */
public final class Tokens {
    public static final String PREFIX = "jtak_";
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Collection store;

    public Tokens(Path dir) throws IOException {
        this.store = new Collection(dir.resolve("tokens.jsonl"));
    }

    public record Created(String token, Map<String, Object> info) {
    }

    public Created create(String user, String name, int days) {
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String token = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        String id = UUID.randomUUID().toString();
        Instant now = Instant.now();
        Map<String, Object> rec = Json.map("id", id, "user", user, "name", name, "hash", hash(token),
                "created", now.toString(), "expires", days > 0 ? now.plus(Duration.ofDays(days)).toString() : "",
                "lastUsed", "");
        store.put(id, rec);
        return new Created(token, view(rec));
    }

    public List<Map<String, Object>> list(String user) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> rec : store.values()) {
            if (user == null || user.equalsIgnoreCase(Json.str(rec, "user", ""))) {
                out.add(view(rec));
            }
        }
        return out;
    }

    public Map<String, Object> get(String id) {
        Map<String, Object> rec = store.get(id);
        return rec == null ? null : view(rec);
    }

    public boolean delete(String id) {
        return store.delete(id);
    }

    /** Returns the user a token belongs to, or null if it is unknown or expired. */
    public String userFor(String token) {
        if (token == null || !token.startsWith(PREFIX)) {
            return null;
        }
        String h = hash(token);
        Instant now = Instant.now();
        for (Map<String, Object> rec : store.values()) {
            if (!MessageDigest.isEqual(h.getBytes(StandardCharsets.US_ASCII),
                    Json.str(rec, "hash", "").getBytes(StandardCharsets.US_ASCII))) {
                continue;
            }
            String exp = Json.str(rec, "expires", "");
            if (!exp.isEmpty() && Instant.parse(exp).isBefore(now)) {
                return null;
            }
            String last = Json.str(rec, "lastUsed", "");
            if (last.isEmpty() || Instant.parse(last).isBefore(now.minus(Duration.ofMinutes(5)))) {
                rec.put("lastUsed", now.toString());
                store.put(Json.str(rec, "id", ""), rec);
            }
            return Json.str(rec, "user", "");
        }
        return null;
    }

    private static Map<String, Object> view(Map<String, Object> rec) {
        Map<String, Object> m = new java.util.LinkedHashMap<>(rec);
        m.remove("hash");
        return m;
    }

    private static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public void close() throws IOException {
        store.close();
    }
}
