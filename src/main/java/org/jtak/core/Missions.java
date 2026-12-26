package org.jtak.core;

import org.jtak.store.Collection;
import org.jtak.util.Digests;
import org.jtak.util.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Data sync missions, their stored CoT and signed mission tokens. */
public final class Missions implements java.io.Closeable {
    private static final String ACCESS_VERSION = "accessVersion";
    public static final String OWNER = "MISSION_OWNER";
    public static final String SUBSCRIBER = "MISSION_SUBSCRIBER";
    public static final String READONLY = "MISSION_READONLY_SUBSCRIBER";
    public static final int MAX_CHANGES = 5000;
    private static final Map<String, List<String>> PERMISSIONS = Map.of(
            OWNER, List.of("MISSION_MANAGE_FEEDS", "MISSION_SET_PASSWORD", "MISSION_WRITE", "MISSION_MANAGE_LAYERS",
                    "MISSION_UPDATE_GROUPS", "MISSION_DELETE", "MISSION_SET_ROLE", "MISSION_READ"),
            SUBSCRIBER, List.of("MISSION_READ", "MISSION_WRITE"),
            READONLY, List.of("MISSION_READ"));
    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final String JWT_HEADER = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Collection db;
    private final Collection cots;
    private final Collection archive;
    private final byte[] tokenKey;
    private final java.util.concurrent.atomic.AtomicLong version = new java.util.concurrent.atomic.AtomicLong();

    public Missions(Path dbDir, Path certDir) throws IOException {
        this.db = new Collection(dbDir.resolve("missions.jsonl"));
        this.cots = new Collection(dbDir.resolve("mission-cot.jsonl"));
        this.archive = new Collection(dbDir.resolve("mission-archive.jsonl"));
        this.tokenKey = loadKey(certDir.resolve("mission-token.key"));
    }

    /** A mission call that cannot go ahead, with the HTTP status to answer. */
    public static final class MissionException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        public final int status;

        public MissionException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    /** A change to apply to a mission map inside the store lock. */
    public interface Edit {
        void apply(Map<String, Object> m);
    }

    /** Reads a 32-byte secret key, creating it readable by the owner only when missing. */
    public static byte[] loadKey(Path p) throws IOException {
        if (Files.exists(p)) {
            byte[] b = Files.readAllBytes(p);
            if (b.length >= 32) {
                return java.util.Arrays.copyOf(b, 32);
            }
        }
        byte[] k = new byte[32];
        RANDOM.nextBytes(k);
        org.jtak.util.PrivateFiles.write(p, k);
        return k;
    }

    public static String iso(Instant t) {
        return t == null ? "" : ISO.format(t);
    }

    // A stored timestamp in the millisecond form TAK clients parse, or the text unchanged when it is not a time.
    public static String isoOf(String stored) {
        if (stored == null || stored.isEmpty()) {
            return "";
        }
        try {
            return iso(Instant.parse(stored));
        } catch (java.time.format.DateTimeParseException e) {
            return stored;
        }
    }

    public static String normalizeRole(String r) {
        String v = r == null ? "" : r.strip().toUpperCase(Locale.ROOT);
        return switch (v) {
            case OWNER, "OWNER" -> OWNER;
            case READONLY, "MISSION_READ_ONLY", "READ_ONLY", "READONLY", "READONLY_SUBSCRIBER" -> READONLY;
            case SUBSCRIBER, "SUBSCRIBER", "" -> SUBSCRIBER;
            default -> "";
        };
    }

    public static Map<String, Object> roleJson(String r) {
        String role = normalizeRole(r);
        if (role.isEmpty()) {
            role = SUBSCRIBER;
        }
        return Json.map("type", role, "permissions", PERMISSIONS.get(role));
    }

    public static List<String> permissions(String role) {
        return PERMISSIONS.getOrDefault(role, List.of());
    }

    public static boolean allows(String role, String permission) {
        return role != null && permissions(role).contains(permission);
    }

    /** The stored key for a mission name, matched without regard to case. */
    public synchronized String key(String name) {
        if (name == null) {
            return "";
        }
        if (db.has(name)) {
            return name;
        }
        for (String k : db.keys()) {
            if (k.equalsIgnoreCase(name)) {
                return k;
            }
        }
        return name;
    }

    public synchronized Map<String, Object> get(String name) {
        return name == null || name.isEmpty() ? null : db.get(key(name));
    }

    public synchronized Map<String, Object> byGuid(String guid) {
        if (guid == null || guid.isEmpty()) {
            return null;
        }
        for (Map<String, Object> m : db.values()) {
            if (guid.equals(Json.str(m, "guid", ""))) {
                return m;
            }
        }
        return null;
    }

    public synchronized List<Map<String, Object>> all() {
        List<Map<String, Object>> out = db.values();
        out.sort((a, b) -> Json.str(a, "name", "").compareToIgnoreCase(Json.str(b, "name", "")));
        return out;
    }

    /** Applies an edit to an existing mission and returns the saved copy. */
    public synchronized Map<String, Object> update(String name, Edit fn) {
        String k = key(name);
        Map<String, Object> m = db.get(k);
        if (m == null) {
            throw new MissionException(404, "mission not found");
        }
        fn.apply(m);
        db.put(k, m);
        version.incrementAndGet();
        return db.get(k);
    }

    /** Puts a mission below another one, or below none when the parent name is empty, and refuses a circle of missions. */
    public synchronized Map<String, Object> setParent(String name, String parentName) {
        Set<String> passed = new HashSet<>(Set.of(key(name)));
        for (String above = parentName; !above.isEmpty(); above = parentOf(above)) {
            if (!passed.add(key(above))) {
                throw new MissionException(400, "that would make a loop of parent missions");
            }
        }
        return update(name, m -> m.put("parent", parentName));
    }

    private String parentOf(String name) {
        Map<String, Object> m = get(name);
        return m == null ? "" : Json.str(m, "parent", "");
    }

    /** Saves a mission map under its own name, replacing any mission with the same key. */
    public synchronized Map<String, Object> put(Map<String, Object> m) {
        String k = key(Json.str(m, "name", ""));
        db.put(k, m);
        version.incrementAndGet();
        return db.get(k);
    }

    /** Saves a new mission, or returns false and changes nothing when the name is taken. */
    public synchronized boolean putIfNew(Map<String, Object> m) {
        if (exists(Json.str(m, "name", ""))) {
            return false;
        }
        put(m);
        return true;
    }

    /** A counter that changes whenever any mission is saved or deleted. */
    public long version() {
        return version.get();
    }

    public synchronized boolean exists(String name) {
        return get(name) != null;
    }

    public synchronized boolean delete(String name) {
        String k = key(name);
        boolean gone = db.delete(k);
        deleteAllCot(k);
        version.incrementAndGet();
        return gone;
    }

    /** When a mission last saw activity, counting content changes, new subscriptions or both. */
    public static Instant lastActivity(Map<String, Object> m, boolean contentOnly, boolean subscriptionsOnly) {
        Instant last = parseTime(Json.str(m, "created", ""));
        Instant restored = parseTime(Json.str(m, "restored", ""));
        last = restored.isAfter(last) ? restored : last;
        if (!subscriptionsOnly) {
            List<Map<String, Object>> ch = list(m, "changes");
            if (!ch.isEmpty()) {
                Instant t = parseTime(Json.str(ch.getLast(), "timestamp", ""));
                last = t.isAfter(last) ? t : last;
            }
        }
        if (!contentOnly) {
            for (Map<String, Object> s : list(m, "subs")) {
                Instant t = parseTime(Json.str(s, "created", ""));
                last = t.isAfter(last) ? t : last;
            }
        }
        return last;
    }

    private static Instant parseTime(String s) {
        try {
            return Instant.parse(s);
        } catch (java.time.format.DateTimeParseException e) {
            return Instant.EPOCH;
        }
    }

    /** Moves a mission and its map items into the archive and returns the archive id. */
    public synchronized long archive(String name) {
        Map<String, Object> m = get(name);
        if (m == null) {
            throw new MissionException(404, "mission not found");
        }
        String prefix = key(name) + "\u0000";
        Map<String, Object> items = new java.util.LinkedHashMap<>();
        for (String k : cots.keys()) {
            if (k.startsWith(prefix)) {
                Map<String, Object> v = cots.get(k);
                items.put(k.substring(prefix.length()), Json.str(v, "xml", ""));
            }
        }
        long id = 1;
        for (Map<String, Object> a : archive.values()) {
            id = Math.max(id, Json.num(a, "id", 0) + 1);
        }
        archive.put(Long.toString(id), Json.map("id", id, "name", Json.str(m, "name", ""), "guid", Json.str(m, "guid", ""),
                "created", Json.str(m, "created", ""), "archived", Instant.now().toString(), "mission", m, "cot", items));
        delete(name);
        return id;
    }

    /** Puts an archived mission back and returns it. */
    public synchronized Map<String, Object> restore(long id) {
        Map<String, Object> a = archive.get(Long.toString(id));
        if (a == null) {
            throw new MissionException(404, "no archived mission with that id");
        }
        Map<String, Object> m = Json.obj(a, "mission");
        if (exists(Json.str(m, "name", ""))) {
            throw new MissionException(409, "a mission named " + Json.str(m, "name", "") + " already exists");
        }
        for (Map.Entry<String, Object> e : Json.obj(a, "cot").entrySet()) {
            setCot(key(Json.str(m, "name", "")), e.getKey(), String.valueOf(e.getValue()));
        }
        m.put("restored", Instant.now().toString());
        addChange(m, change("CHANGE", "JTAK-Server", null));
        m = put(m);
        archive.delete(Long.toString(id));
        return m;
    }

    public synchronized List<Map<String, Object>> archived() {
        return archive.values();
    }

    /** Deletes archived missions archived before the cutoff and returns how many went. */
    public synchronized int dropArchivedBefore(Instant cutoff) {
        int n = 0;
        for (Map<String, Object> a : archive.values()) {
            if (parseTime(Json.str(a, "archived", "")).isBefore(cutoff)) {
                archive.delete(Long.toString(Json.num(a, "id", 0)));
                n++;
            }
        }
        return n;
    }

    private static String cotKey(String mission, String uid) {
        return mission + "\u0000" + uid;
    }

    public void setCot(String mission, String uid, String xml) {
        cots.put(cotKey(mission, uid), Json.map("xml", xml));
    }

    public String cot(String mission, String uid) {
        Map<String, Object> m = cots.get(cotKey(mission, uid));
        return m == null ? null : Json.str(m, "xml", null);
    }

    public void deleteCot(String mission, String uid) {
        cots.delete(cotKey(mission, uid));
    }

    public void deleteAllCot(String mission) {
        String prefix = mission + "\u0000";
        for (String k : cots.keys()) {
            if (k.startsWith(prefix)) {
                cots.delete(k);
            }
        }
    }

    /** Returns a mutable list stored under a key, creating it when missing. */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> list(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (!(v instanceof List)) {
            v = new ArrayList<>();
            m.put(k, v);
        }
        return (List<Map<String, Object>>) v;
    }

    /** Returns a mutable list of strings stored under a key, creating it when missing. */
    @SuppressWarnings("unchecked")
    public static List<String> strings(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (!(v instanceof List)) {
            v = new ArrayList<>();
            m.put(k, v);
        }
        return (List<String>) v;
    }

    /** Returns a mutable string map stored under a key, creating it when missing. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> object(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (!(v instanceof Map)) {
            v = new LinkedHashMap<>();
            m.put(k, v);
        }
        return (Map<String, Object>) v;
    }

    public static Map<String, Object> find(List<Map<String, Object>> list, String field, String value) {
        for (Map<String, Object> e : list) {
            if (value != null && value.equals(Json.str(e, field, null))) {
                return e;
            }
        }
        return null;
    }

    public static Map<String, Object> item(Map<String, Object> m, String uid) {
        return find(list(m, "items"), "uid", uid);
    }

    /** The mission's link to outside data with this uid. */
    public static Map<String, Object> link(Map<String, Object> m, String uid) {
        for (Map<String, Object> link : list(m, "externalData")) {
            if (linkUid(link).equals(uid)) {
                return link;
            }
        }
        return null;
    }

    /** The uid of a link to outside data, which older versions saved as its id. */
    public static String linkUid(Map<String, Object> link) {
        return Json.str(link, "uid", Json.str(link, "id", ""));
    }

    /** Records a change with the next sequence number, keeping the newest changes only. */
    public static void addChange(Map<String, Object> m, Map<String, Object> change) {
        long seq = Json.num(m, "nextSeq", 0) + 1;
        m.put("nextSeq", seq);
        change.put("seq", seq);
        change.putIfAbsent("timestamp", Instant.now().toString());
        List<Map<String, Object>> changes = list(m, "changes");
        changes.add(change);
        if (changes.size() > MAX_CHANGES) {
            changes.subList(0, changes.size() - MAX_CHANGES).clear();
        }
    }

    public static Map<String, Object> change(String type, String creator, String contentUid) {
        Map<String, Object> c = Json.map("type", type, "creatorUid", creator == null ? "" : creator);
        if (contentUid != null && !contentUid.isEmpty()) {
            c.put("contentUid", contentUid);
        }
        return c;
    }

    /** Signs a mission token for a client uid, which stops working when the mission's access changes. */
    public String signToken(String sub, String user, Map<String, Object> m) {
        byte[] jti = new byte[9];
        RANDOM.nextBytes(jti);
        Map<String, Object> claims = Json.map("jti", Base64.getUrlEncoder().withoutPadding().encodeToString(jti),
                "iat", Instant.now().getEpochSecond(), "sub", sub == null ? "" : sub, "iss", "JTAK-Server",
                "SUB_USER", user == null ? "" : user, "MISSION_NAME", Json.str(m, "name", ""), "MISSION_GUID", Json.str(m, "guid", ""),
                ACCESS_VERSION, Json.num(m, ACCESS_VERSION, 0));
        String body = JWT_HEADER + "." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(Json.write(claims).getBytes(StandardCharsets.UTF_8));
        return body + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(hmac(body));
    }

    /** Ends every token issued for a mission so far. */
    public static void endTokens(Map<String, Object> m) {
        m.put(ACCESS_VERSION, Json.num(m, ACCESS_VERSION, 0) + 1);
    }

    /** True when the token's claims still open this mission. */
    public static boolean opens(Map<String, Object> claims, Map<String, Object> m) {
        return claims != null && Json.str(claims, "MISSION_GUID", "").equals(Json.str(m, "guid", ""))
                && Json.num(claims, ACCESS_VERSION, 0) == Json.num(m, ACCESS_VERSION, 0);
    }

    /** Returns the claims of a valid mission token, or null. */
    public Map<String, Object> parseToken(String token) {
        if (token == null) {
            return null;
        }
        String[] parts = token.strip().split("\\.");
        if (parts.length != 3 || !parts[0].equals(JWT_HEADER)) {
            return null;
        }
        try {
            byte[] sig = Base64.getUrlDecoder().decode(parts[2]);
            if (!MessageDigest.isEqual(sig, hmac(parts[0] + "." + parts[1]))) {
                return null;
            }
            return Json.parseObject(new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
        } catch (IllegalArgumentException | Json.ParseException e) {
            return null;
        }
    }

    private byte[] hmac(String body) {
        return Digests.hmacSha256(tokenKey, body.getBytes(StandardCharsets.UTF_8));
    }

    /** True for reports and for the checklist template container, which stay however long nobody edits them. */
    public static boolean isBuiltIn(Map<String, Object> m) {
        return Json.str(m, "tool", "").equalsIgnoreCase("citrap")
                || Json.str(m, "name", "").equalsIgnoreCase("exchecktemplates");
    }

    /** True when a mission lists content with this hash. */
    public boolean listsContent(String hash) {
        return listedContent().contains(hash);
    }

    /** The hashes of all files that missions list, with those of archived missions that can still be restored. */
    public synchronized Set<String> listedContent() {
        Stream<Map<String, Object>> all = Stream.concat(db.values().stream(), archive.values().stream().map(a -> Json.obj(a, "mission")));
        return all.flatMap(m -> list(m, "contents").stream()).map(c -> Json.str(c, "hash", "")).collect(Collectors.toSet());
    }

    /** Deletes missions past their expiration time or idle longer than the given days, keeping those without a readable date. */
    public synchronized List<String> expire(int idleDays) {
        List<String> gone = new ArrayList<>();
        long now = Instant.now().getEpochSecond();
        for (Map<String, Object> m : db.values()) {
            long exp = Json.num(m, "expiration", -1);
            boolean expired = exp > 0 && exp < now;
            if (!expired && idleDays > 0 && !isBuiltIn(m)) {
                Instant last = lastActivity(m, true, false);
                boolean isKnown = !last.equals(Instant.EPOCH);
                expired = isKnown && last.isBefore(Instant.now().minus(Duration.ofDays(idleDays)));
            }
            if (expired) {
                String name = Json.str(m, "name", "");
                delete(name);
                gone.add(name);
            }
        }
        return gone;
    }

    @Override
    public void close() throws IOException {
        try {
            db.close();
            cots.close();
        } finally {
            archive.close();
        }
    }
}
