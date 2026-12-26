package org.jtak.auth;

import org.jtak.store.Collection;
import org.jtak.util.Digests;
import org.jtak.util.Hosts;
import org.jtak.util.Json;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.InstantSource;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

/** Email addresses, two-factor settings, one-time links and sign-in challenges for local users. */
public final class Accounts {
    // One-time codes are six digits.
    private static final int SIX_DIGIT_RANGE = 1_000_000;
    private static final int MAX_TRACKED_FAILURES = 100_000;

    // Sign-in codes change every 30 seconds, and new secrets are 20 random bytes.
    private static final int TOTP_STEP_SECONDS = 30;
    private static final int TOTP_SECRET_BYTES = 20;
    // Base32 writes each 5 bits of data as one character.
    private static final int BASE32_BITS = 5;
    private static final int BASE32_MASK = (1 << BASE32_BITS) - 1;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    private static final int LIMIT = 20;
    private static final long LIMIT_WINDOW_MS = 15 * 60_000L;

    private final Collection extras;
    private final Collection links;
    private final Map<String, Challenge> challenges = new ConcurrentHashMap<>();
    private final Map<String, String> pending = new ConcurrentHashMap<>();
    private final Map<String, Long> lastStep = new ConcurrentHashMap<>();
    private final Map<String, long[]> failures = new ConcurrentHashMap<>();

    /** The account settings stored beside a user. */
    public record Account(String email, String pending, String twoFactor, String totp, List<String> recovery) {
        static final Account NONE = new Account("", "", "", "", List.of());

        static Account from(Map<String, Object> m) {
            return m == null ? NONE : new Account(Json.str(m, "email", ""), Json.str(m, "pending", ""),
                    Json.str(m, "twoFactor", ""), Json.str(m, "totp", ""), Json.strings(m, "recovery"));
        }
    }

    /** A sign-in waiting for its second step. */
    public static final class Challenge {
        public final String user;
        public final String method;
        public final String code;
        public final String passwordMark;
        final long expires;
        int tries;

        Challenge(String user, String method, String code, String passwordMark, long expires) {
            this.passwordMark = passwordMark;
            this.user = user;
            this.method = method;
            this.code = code;
            this.expires = expires;
        }
    }

    static final int MAX_CODE_TRIES = 5;
    private static final Duration CHALLENGE_LIFE = Duration.ofMinutes(5);

    // Tests set this ahead to see what happens when time has passed.
    InstantSource clock = InstantSource.system();

    public Accounts(Collection extras, Collection links) {
        this.extras = extras;
        this.links = links;
    }

    public Account get(String user) {
        return Account.from(extras.get(Directory.key(user)));
    }

    /** True when signing in to this account takes a code after the password. */
    public boolean usesSecondStep(String user) {
        return !get(user).twoFactor().isEmpty();
    }

    public synchronized void update(String user, UnaryOperator<Map<String, Object>> change) {
        Map<String, Object> m = extras.get(Directory.key(user));
        Map<String, Object> next = change.apply(m == null ? new LinkedHashMap<>() : new LinkedHashMap<>(m));
        if (next.values().stream()
                .allMatch(v ->
                        v == null || "".equals(v) || (v instanceof List<?> l && l.isEmpty()))) {
            extras.delete(Directory.key(user));
        } else {
            extras.put(Directory.key(user), next);
        }
    }

    public void delete(String user) {
        extras.delete(Directory.key(user));
        clearPending(user);
        endLinks(user, List.of("reset", "verify"));
    }

    /** Ends the password resets that were asked for before an account got another password. */
    public void endResets(String user) {
        endLinks(user, List.of("reset"));
    }

    private void endLinks(String user, List<String> kinds) {
        links.entries().forEach((k, l) -> {
            if (kinds.contains(Json.str(l, "kind", "")) && user.equalsIgnoreCase(Json.str(l, "data", ""))) {
                links.delete(k);
            }
        });
    }

    /** The user that owns an email address, or null. */
    public String userByEmail(String email) {
        return extras.entries().entrySet().stream().filter(e -> Json.str(e.getValue(), "email", "").equalsIgnoreCase(email.strip()))
                .map(Map.Entry::getKey).findFirst().orElse(null);
    }

    /** Gives a user an email address, or returns false when it belongs to someone else. */
    public synchronized boolean claimEmail(String user, String email) {
        String owner = userByEmail(email);
        if (owner != null && !owner.equals(Directory.key(user))) {
            return false;
        }
        update(user, a -> {
            a.put("email", email.strip());
            return a;
        });
        return true;
    }

    /** Creates a single-use link token of a kind, replacing older ones with the same data. */
    public String issue(String kind, String data, Duration life) {
        long now = clock.millis();
        links.entries().forEach((k, l) -> {
            boolean isReplaced = kind.equals(Json.str(l, "kind", "")) && data.equals(Json.str(l, "data", ""));
            if (Json.num(l, "expires", 0) < now || isReplaced) {
                links.delete(k);
            }
        });
        String token = secret(32);
        links.put(hash(token), Json.map("kind", kind, "data", data, "expires", now + life.toMillis()));
        return token;
    }

    /** Uses up a link token and returns its data, or null when it is unknown, used or expired. */
    public String redeem(String kind, String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        String id = hash(token.strip());
        Map<String, Object> l = links.get(id);
        if (l == null || !kind.equals(Json.str(l, "kind", "")) || Json.num(l, "expires", 0) < clock.millis()) {
            return null;
        }
        return links.delete(id) ? Json.str(l, "data", "") : null;
    }

    /** Remembers a sign-in with a correct password until its second step, with the mark of that password. */
    public String startChallenge(String user, String method, String code, String passwordMark) {
        return startChallenge(user, method, code, passwordMark, CHALLENGE_LIFE);
    }

    String startChallenge(String user, String method, String code, String passwordMark, Duration life) {
        long now = clock.millis();
        challenges.values().removeIf(c -> c.expires < now);
        String id = secret(24);
        challenges.put(id, new Challenge(user, method, code, passwordMark, now + life.toMillis()));
        return id;
    }

    /** The live challenge with this id, or null. */
    public Challenge challenge(String id) {
        Challenge c = id == null ? null : challenges.get(id);
        if (c != null && c.expires < clock.millis()) {
            challenges.remove(id);
            return null;
        }
        return c;
    }

    public void endChallenge(String id) {
        challenges.remove(id);
    }

    /** Counts a try at a code before it is checked, returning null when the challenge is gone or out of tries. */
    public Challenge tryChallenge(String id) {
        Challenge c = challenge(id);
        if (c == null) {
            return null;
        }
        synchronized (c) {
            c.tries++;
            if (c.tries >= MAX_CODE_TRIES) {
                challenges.remove(id);
            }
            return c.tries > MAX_CODE_TRIES ? null : c;
        }
    }

    public void setPending(String key, String value) {
        pending.put(key, value);
    }

    public String pending(String key) {
        return pending.getOrDefault(key, "");
    }

    public void clearPending(String user) {
        pending.remove(user);
        pending.remove("email:" + user);
    }

    /** True when an address made too many failed or unauthenticated attempts lately. */
    public boolean blocked(String ip) {
        return isOverLimit(Hosts.networkOf(ip));
    }

    public void fail(String ip) {
        countFailure(Hosts.networkOf(ip));
    }

    /** True when too many wrong sign-in codes were tried for an account lately, no matter from where. */
    public boolean codesBlocked(String user) {
        return isOverLimit(codesOf(user));
    }

    public void wrongCode(String user) {
        countFailure(codesOf(user));
    }

    private static String codesOf(String user) {
        return "codes of " + Directory.key(user);
    }

    private boolean isOverLimit(String source) {
        long[] f = failures.get(source);
        return f != null && f[1] > clock.millis() && f[0] >= LIMIT;
    }

    private void countFailure(String source) {
        long now = clock.millis();
        failures.compute(source, (k, f) -> f == null || f[1] < now ? new long[] {1, now + LIMIT_WINDOW_MS}
                : new long[] {f[0] + 1, f[1]});
        if (failures.size() > MAX_TRACKED_FAILURES) {
            failures.values().removeIf(f -> f[1] < now);
        }
        if (failures.size() > MAX_TRACKED_FAILURES) {
            failures.entrySet().removeIf(e -> e.getValue()[0] < LIMIT && !e.getKey().equals(source));
        }
    }

    /** Checks a six-digit code against a TOTP secret, refusing a code from a step already used. */
    public boolean checkTotp(String user, String secret, String code) {
        String c = code == null ? "" : code.replace(" ", "").strip();
        if (c.length() != 6 || secret == null || secret.isEmpty()) {
            return false;
        }
        long now = Instant.now().getEpochSecond() / TOTP_STEP_SECONDS;
        for (long d = -1; d <= 1; d++) {
            if (MessageDigest.isEqual(totp(secret, now + d).getBytes(StandardCharsets.US_ASCII),
                    c.getBytes(StandardCharsets.US_ASCII))) {
                long step = now + d;
                boolean[] fresh = {false};
                lastStep.compute(user, (k, last) -> {
                    if (last != null && last >= step) {
                        return last;
                    }
                    fresh[0] = true;
                    return step;
                });
                return fresh[0];
            }
        }
        return false;
    }

    /** The RFC 6238 code for a base32 secret at a 30-second step. */
    public static String totp(String secret, long step) {
        try {
            byte[] sum = Digests.hmac("HmacSHA1", base32Decode(secret), ByteBuffer.allocate(Long.BYTES).putLong(step).array());
            int off = sum[sum.length - 1] & 0x0f;
            int v = ByteBuffer.wrap(sum, off, 4).getInt() & 0x7fffffff;
            return String.format(Locale.ROOT, "%06d", v % SIX_DIGIT_RANGE);
        } catch (IllegalArgumentException e) {
            return "invalid";
        }
    }

    public static String newTotpSecret() {
        byte[] b = new byte[TOTP_SECRET_BYTES];
        RANDOM.nextBytes(b);
        return base32Encode(b);
    }

    public static String sixDigits() {
        return String.format(Locale.ROOT, "%06d", RANDOM.nextInt(SIX_DIGIT_RANGE));
    }

    /** Ten recovery codes such as abcde-fghij, returned with their hashes. */
    public static List<String[]> recoveryCodes() {
        String letters = "abcdefghjkmnpqrstuvwxyz23456789";
        List<String[]> out = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            StringBuilder sb = new StringBuilder();
            for (int j = 0; j < 10; j++) {
                if (j == 5) {
                    sb.append('-');
                }
                sb.append(letters.charAt(RANDOM.nextInt(letters.length())));
            }
            out.add(new String[] {sb.toString(), hash(sb.toString())});
        }
        return out;
    }

    /** Uses up a recovery code, returning true when it matched one. */
    public boolean useRecoveryCode(String user, String code) {
        String h = hash(code.strip().toLowerCase(Locale.ROOT));
        boolean[] used = {false};
        update(user, m -> {
            List<String> left = new ArrayList<>(Json.strings(m, "recovery"));
            for (int i = 0; i < left.size(); i++) {
                if (MessageDigest.isEqual(left.get(i).getBytes(StandardCharsets.US_ASCII),
                        h.getBytes(StandardCharsets.US_ASCII))) {
                    left.remove(i);
                    used[0] = true;
                    break;
                }
            }
            m.put("recovery", left);
            return m;
        });
        return used[0];
    }

    public static String hash(String s) {
        return Digests.sha256Hex(s);
    }

    /** A random URL-safe string of the given number of bytes. */
    public static String secret(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    static String base32Encode(byte[] data) {
        StringBuilder sb = new StringBuilder();
        int buf = 0;
        int bits = 0;
        for (byte b : data) {
            buf = (buf << 8) | (b & 0xff);
            bits += 8;
            while (bits >= BASE32_BITS) {
                sb.append(BASE32.charAt((buf >> (bits - BASE32_BITS)) & BASE32_MASK));
                bits -= BASE32_BITS;
            }
        }
        if (bits > 0) {
            sb.append(BASE32.charAt((buf << (BASE32_BITS - bits)) & BASE32_MASK));
        }
        return sb.toString();
    }

    static byte[] base32Decode(String s) {
        String t = s.replace(" ", "").replace("=", "").toUpperCase(Locale.ROOT);
        byte[] out = new byte[t.length() * 5 / 8];
        int buf = 0;
        int bits = 0;
        int n = 0;
        for (char c : t.toCharArray()) {
            int v = BASE32.indexOf(c);
            if (v < 0) {
                throw new IllegalArgumentException("not base32");
            }
            buf = (buf << 5) | v;
            bits += 5;
            if (bits >= 8) {
                out[n++] = (byte) (buf >> (bits - 8));
                bits -= 8;
            }
        }
        return out;
    }
}
