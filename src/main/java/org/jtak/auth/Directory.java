package org.jtak.auth;

import org.jtak.Config;
import org.jtak.store.Collection;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import java.io.IOException;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** Users, groups and issued certificates. */
public final class Directory implements java.io.Closeable {
    private static final java.util.logging.Logger LOG = java.util.logging.Logger.getLogger(Directory.class.getName());
    private static final int MAX_TRACKED_LOCKOUTS = 100_000;

    private static final int MAX_NAME_CHARS = 128;
    private static final int MAX_DIRECTORY_NAME_CHARS = 256;
    // Each failed sign-in past the free ones locks the account a minute longer, up to 15 minutes.
    private static final long LOCKOUT_STEP_MS = 60_000L;
    private static final int MAX_LOCKOUT_STEPS = 15;
    private static final String DUMMY_HASH = Bcrypt.hash("not a real password", 10);
    private static final int FREE_ATTEMPTS = 5;

    private final Collection users;
    private final Collection groups;
    private final Collection certs;
    private final List<java.util.function.Consumer<String>> userListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private final Collection inactive;
    private final Supplier<Config> config;
    private final List<java.util.function.Consumer<String>> passwordListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private final List<java.util.function.Consumer<String>> outsideSwitchListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    // Tells whether an account uses two-step sign-in, so its password alone gives no administrator rights.
    public volatile java.util.function.Predicate<String> usesSecondStep = name -> false;
    // The security event log, or null when this directory keeps none.
    public volatile org.jtak.core.Audit audit;
    private final Ldap ldap;
    private final Map<String, Lockout> lockouts = new ConcurrentHashMap<>();

    private record Lockout(int failures, long until) {
    }

    public Directory(Path dir, Supplier<Config> config) throws IOException {
        this.users = new Collection(dir.resolve("users.jsonl"));
        this.groups = new Collection(dir.resolve("groups.jsonl"));
        this.certs = new Collection(dir.resolve("certificates.jsonl"));
        this.inactive = new Collection(dir.resolve("inactive-groups.jsonl"));
        this.config = config;
        this.ldap = new Ldap(config);
    }

    /** Closes the user, group and certificate stores. */
    @Override
    public void close() throws IOException {
        users.close();
        groups.close();
        certs.close();
        inactive.close();
    }

    /** A stored user. */
    public record User(String name, String hash, boolean admin, List<String> inGroups, List<String> outGroups,
                       boolean disabled, String created) {
        public Map<String, Object> toJson(boolean withHash) {
            Map<String, Object> m = Json.map("name", name, "admin", admin, "inGroups", inGroups,
                    "outGroups", outGroups, "disabled", disabled, "created", created);
            if (withHash) {
                m.put("hash", hash);
            }
            return m;
        }

        static User from(Map<String, Object> m) {
            return new User(Json.str(m, "name", ""), Json.str(m, "hash", ""), Json.bool(m, "admin", false),
                    Json.strings(m, "inGroups"), Json.strings(m, "outGroups"), Json.bool(m, "disabled", false),
                    Json.str(m, "created", ""));
        }
    }

    static String key(String name) {
        return name.trim().toLowerCase(Locale.ROOT);
    }

    public static boolean validName(String name) {
        return name != null && name.matches("[A-Za-z0-9._@\\-]{1,64}");
    }

    public static boolean validGroup(String name) {
        return name != null
                && !name.isBlank()
                && name.length() <= MAX_NAME_CHARS
                && name.chars().noneMatch(c -> c < 0x20);
    }

    public User user(String name) {
        if (name == null) {
            return null;
        }
        Map<String, Object> m = users.get(key(name));
        return m == null ? null : User.from(m);
    }

    public List<User> users() {
        List<User> out = new ArrayList<>();
        for (Map<String, Object> m : users.values()) {
            out.add(User.from(m));
        }
        out.sort((a, b) -> a.name.compareToIgnoreCase(b.name));
        return out;
    }

    public int userCount() {
        return users.size();
    }

    /** Creates or replaces a user, hashing the password unless it is already a bcrypt hash. */
    public User putUser(String name, String password, boolean admin, List<String> in, List<String> out) {
        if (!validName(name)) {
            throw new IllegalArgumentException("user names use letters, digits and . _ @ - only (1 to 64)");
        }
        User old = user(name);
        String hash;
        if (password == null || password.isEmpty()) {
            if (old == null) {
                throw new IllegalArgumentException("a new user needs a password");
            }
            hash = old.hash;
        } else if (Bcrypt.isHash(password)) {
            hash = password;
        } else {
            checkPassword(password);
            hash = Bcrypt.hash(password);
        }
        List<String> ins = clean(in);
        List<String> outs = clean(out);
        if (old == null && ins.isEmpty() && outs.isEmpty()) {
            ins = new ArrayList<>(config.get().defaultGroups);
            outs = new ArrayList<>(config.get().defaultGroups);
        }
        for (String g : ins) {
            ensureGroup(g);
        }
        for (String g : outs) {
            ensureGroup(g);
        }
        User u = new User(old != null ? old.name : name, hash, admin, ins, outs, old != null && old.disabled,
                old != null ? old.created : Instant.now().toString());
        users.put(key(name), u.toJson(true));
        changed(u.name);
        if (old != null && !hash.equals(old.hash)) {
            passwordListeners.forEach(l -> l.accept(u.name));
        }
        audit(old == null ? "user.created" : "user.changed", Json.map("user", u.name, "admin", admin, "inGroups", ins,
                "outGroups", outs, "passwordChanged", old == null || !hash.equals(old.hash)));
        return u;
    }

    public void setDisabled(String name, boolean disabled) {
        User u = user(name);
        if (u == null) {
            throw new IllegalArgumentException("no such user");
        }
        users.put(key(name), new User(u.name, u.hash, u.admin, u.inGroups, u.outGroups, disabled, u.created)
                .toJson(true));
        changed(u.name);
        audit(disabled ? "user.disabled" : "user.enabled", Json.map("user", u.name));
    }

    public boolean deleteUser(String name) {
        inactive.delete(key(name));
        boolean had = users.delete(key(name));
        if (had) {
            revokeAll(name);
            changed(name);
            audit("user.deleted", Json.map("user", name));
        }
        return had;
    }

    /** Adds a callback that runs with the user name after a user is changed, disabled or deleted. */
    public void onUserChanged(java.util.function.Consumer<String> l) {
        userListeners.add(l);
    }

    /** Adds a callback that runs with the user name after an existing user gets a new password. */
    public void onPasswordChanged(java.util.function.Consumer<String> l) {
        passwordListeners.add(l);
    }

    private void changed(String name) {
        for (java.util.function.Consumer<String> l : userListeners) {
            l.accept(name);
        }
    }

    /** Refuses a text that may not be chosen as a password, a password hash included. */
    public static void checkPassword(String password) {
        if (Bcrypt.isHash(password)) {
            throw new IllegalArgumentException("choose a password, not a password hash");
        }
        if (password.length() < 8) {
            throw new IllegalArgumentException("passwords need at least 8 characters");
        }
        if (password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > Bcrypt.MAX_PASSWORD_BYTES) {
            throw new IllegalArgumentException("passwords can be at most 72 bytes");
        }
    }

    // A log entry on one line, because a line break in a name could fake another entry.
    private static String oneLine(String entry) {
        return entry.replace('\n', ' ').replace('\r', ' ');
    }

    private static List<String> clean(List<String> l) {
        Set<String> s = new LinkedHashSet<>();
        if (l != null) {
            for (String g : l) {
                if (validGroup(g)) {
                    s.add(g.trim());
                }
            }
        }
        return new ArrayList<>(s);
    }

    public void ensureGroup(String name) {
        if (validGroup(name) && !groups.has(name)) {
            groups.put(name, Json.map("name", name, "description", "", "created", Instant.now().toString()));
            audit("group.created", Json.map("group", name));
        }
    }

    public boolean deleteGroup(String name) {
        boolean had = groups.delete(name);
        if (had) {
            audit("group.deleted", Json.map("group", name));
        }
        return had;
    }

    // Records a security event when this directory keeps a log.
    public void audit(String event, Map<String, Object> detail) {
        org.jtak.core.Audit a = audit;
        if (a != null) {
            a.record(event, detail);
        }
    }

    /** All group names known from the group list and user memberships. */
    public List<String> groupNames() {
        Set<String> s = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        s.addAll(groups.keys());
        for (User u : users()) {
            s.addAll(u.inGroups);
            s.addAll(u.outGroups);
        }
        s.addAll(config.get().defaultGroups);
        s.add(config.get().anonymousGroup);
        return new ArrayList<>(s);
    }

    public Map<String, Object> group(String name) {
        return groups.get(name);
    }

    public void putGroup(String name, String description) {
        if (!validGroup(name)) {
            throw new IllegalArgumentException("bad group name");
        }
        Map<String, Object> g = groups.get(name);
        if (g == null) {
            g = Json.map("name", name, "created", Instant.now().toString());
        }
        g.put("description", description == null ? "" : description);
        groups.put(name, g);
    }

    public Identity identity(User u, String via) {
        return effective(new Identity(u.name, u.admin, new LinkedHashSet<>(u.inGroups),
                new LinkedHashSet<>(u.outGroups), via));
    }

    /** Removes the groups a user switched off from an identity. */
    public Identity effective(Identity id) {
        if (id == null) {
            return null;
        }
        Map<String, Object> rec = inactive.get(key(id.name()));
        List<String> off = rec == null ? List.of() : Json.strings(rec, "off");
        if (off.isEmpty()) {
            return id;
        }
        LinkedHashSet<String> in = new LinkedHashSet<>(id.inGroups());
        LinkedHashSet<String> out = new LinkedHashSet<>(id.outGroups());
        LinkedHashSet<String> removed = new LinkedHashSet<>(id.switchedOff());
        for (String k : off) {
            int bar = k.lastIndexOf('|');
            if (bar > 0 && (k.endsWith("|IN") ? in : out).remove(k.substring(0, bar))) {
                removed.add(k);
            }
        }
        return new Identity(id.name(), id.admin(), in, out, id.via(), removed);
    }

    /** The same person with the groups that are switched on now. */
    public Identity switched(Identity id) {
        return effective(new Identity(id.name(), id.admin(), id.memberships("IN"), id.memberships("OUT"), id.via()));
    }

    /** Switches a person's groups on or off; keys are name|IN or name|OUT. */
    public void setActive(String user, Map<String, Boolean> changes) {
        inactive.update(key(user), m -> {
            java.util.TreeSet<String> off = new java.util.TreeSet<>(Json.strings(m, "off"));
            changes.forEach((k, on) -> {
                if (on) {
                    off.remove(k);
                } else {
                    off.add(k);
                }
            });
            m.put("off", new java.util.ArrayList<>(off));
            return m;
        });
        if (user(user) != null) {
            changed(user);
        } else {
            outsideSwitchListeners.forEach(l -> l.accept(user));
        }
    }

    /** Adds a callback that runs with the name of a person without a local account after their groups are switched. */
    public void onOutsideUserSwitched(java.util.function.Consumer<String> l) {
        outsideSwitchListeners.add(l);
    }

    /**
     * Checks a user name and password against local users and then LDAP, returning null on failure.
     * An account with two-step sign-in comes back without administrator rights.
     */
    public Identity authenticate(String name, String password) {
        if (name == null
                || password == null
                || name.isEmpty()
                || password.isEmpty()
                || name.length() > MAX_DIRECTORY_NAME_CHARS) {
            return null;
        }
        String k = key(name);
        Lockout lock = lockouts.get(k);
        if (lock != null && lock.until > System.currentTimeMillis()) {
            Bcrypt.verify(password, DUMMY_HASH);
            return null;
        }
        User u = user(name);
        Identity id = null;
        if (u != null) {
            if (Bcrypt.verify(password, u.hash) && !u.disabled) {
                id = identity(u, "password");
                if (usesSecondStep.test(u.name)) {
                    id = id.withoutAdmin();
                }
            }
        } else {
            id = effective(ldap.authenticate(name, password));
            if (id == null) {
                Bcrypt.verify(password, DUMMY_HASH);
            }
        }
        if (id != null) {
            lockouts.remove(k);
            return id;
        }
        audit("signin.failed", Json.map("user", name));
        Lockout counted = lockouts.compute(
                k,
                (key, old) -> {
                    int n = old == null ? 1 : old.failures + 1;
                    long until =
                            n >= FREE_ATTEMPTS
                                    ? System.currentTimeMillis()
                                            + LOCKOUT_STEP_MS
                                                    * Math.min(
                                                            MAX_LOCKOUT_STEPS,
                                                            n - FREE_ATTEMPTS + 1)
                                    : 0;
                    return new Lockout(n, until);
                });
        if (counted.until > 0) {
            audit("signin.locked", Json.map("user", name, "failures", counted.failures,
                    "until", Instant.ofEpochMilli(counted.until).toString()));
        }
        if (lockouts.size() > MAX_TRACKED_LOCKOUTS) {
            lockouts.values().removeIf(l -> l.until < System.currentTimeMillis());
        }
        return null;
    }

    /** True when a local or LDAP account has this name, or when LDAP cannot be asked. */
    public boolean isTaken(String name) {
        try {
            return user(name) != null || ldap.lookup(name) != null;
        } catch (Ldap.UnavailableException e) {
            LOG.warning(oneLine("treated the name " + name + " as taken; " + e.getMessage()));
            return true;
        }
    }

    /** The identity of a local or LDAP account that already signed in, or null when it is gone or disabled. */
    public Identity signedIn(String name, String via) {
        User u = user(name);
        if (u != null) {
            return u.disabled ? null : identity(u, via);
        }
        try {
            Identity id = effective(ldap.lookup(name));
            return id == null ? null : new Identity(id.name(), id.admin(), id.inGroups(), id.outGroups(), via, id.switchedOff());
        } catch (Ldap.UnavailableException e) {
            LOG.warning(oneLine("refused the sign-in of " + name + " because its groups are unknown; " + e.getMessage()));
            return null;
        }
    }

    /** What someone who signed in earlier may do now, or null when the account is gone or disabled. */
    public Identity refreshed(Identity before) {
        Identity now = signedIn(before.name(), before.via());
        boolean passwordOnly = !before.admin() && usesSecondStep.test(before.name());
        return now != null && passwordOnly ? now.withoutAdmin() : now;
    }

    /** The identity a certificate gives a user, without administrator rights when a password alone obtained it. */
    public Identity certificateIdentity(User u, String serial) {
        Identity id = identity(u, "certificate");
        Map<String, Object> rec = certs.get(serial);
        return rec != null && Json.bool(rec, "passwordOnly", false) ? id.withoutAdmin() : id;
    }

    /** Resolves the identity of a client certificate by its common name. */
    public Identity identityFor(X509Certificate cert) {
        if (isRevoked(cert)) {
            return null;
        }
        String cn = org.jtak.pki.CertAuthority.commonName(cert);
        User u = user(cn);
        if (u != null) {
            return u.disabled ? null : certificateIdentity(u, cert.getSerialNumber().toString(16));
        }
        Identity viaLdap;
        try {
            viaLdap = effective(ldap.lookup(cn));
        } catch (Ldap.UnavailableException e) {
            LOG.warning(oneLine("refused the certificate of " + cn + " because its groups are unknown; " + e.getMessage()));
            return null;
        }
        if (viaLdap != null) {
            return viaLdap;
        }
        Config c = config.get();
        return effective(new Identity(cn.isEmpty() ? "unknown" : cn, false, new LinkedHashSet<>(c.defaultGroups),
                new LinkedHashSet<>(c.defaultGroups), "certificate"));
    }

    public void recordCert(X509Certificate cert, String user, String clientUid, String how) {
        String der;
        String hash;
        try {
            byte[] enc = cert.getEncoded();
            der = java.util.Base64.getEncoder().encodeToString(enc);
            hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(enc));
        } catch (java.security.cert.CertificateEncodingException | java.security.NoSuchAlgorithmException e) {
            der = "";
            hash = "";
        }
        certs.put(cert.getSerialNumber().toString(16), Json.map(
                "der", der,
                "hash", hash,
                "issuer", cert.getIssuerX500Principal().getName(),
                "serial", cert.getSerialNumber().toString(16),
                "user", user,
                "subject", cert.getSubjectX500Principal().getName(),
                "fingerprint", org.jtak.pki.CertAuthority.fingerprint(cert),
                "issued", cert.getNotBefore().toInstant().toString(),
                "expires", cert.getNotAfter().toInstant().toString(),
                "clientUid", clientUid == null ? "" : clientUid,
                "how", how,
                "revoked", false));
        audit("cert.issued", Json.map("user", user, "serial", cert.getSerialNumber().toString(16), "how", how,
                "expires", cert.getNotAfter().toInstant().toString()));
    }

    /** True when this server issued the certificate. */
    public boolean issued(X509Certificate cert) {
        Map<String, Object> rec = certs.get(cert.getSerialNumber().toString(16));
        return rec != null && org.jtak.pki.CertAuthority.fingerprint(cert).equals(Json.str(rec, "fingerprint", ""));
    }

    /** Marks a certificate that was issued to a password without the account's second sign-in step. */
    public void markPasswordOnly(X509Certificate cert) {
        certs.update(cert.getSerialNumber().toString(16), rec -> {
            rec.put("passwordOnly", true);
            return rec;
        });
    }

    public List<Map<String, Object>> certificates() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> rec : certs.values()) {
            if (!Json.bool(rec, "deleted", false)) {
                out.add(rec);
            }
        }
        return out;
    }

    /** Revokes every certificate issued to a user and returns how many were still valid. */
    public int revokeAll(String user) {
        int revoked = 0;
        for (Map<String, Object> rec : certs.values()) {
            if (user.equalsIgnoreCase(Json.str(rec, "user", "")) && !Json.bool(rec, "revoked", false)
                    && revoke(Json.str(rec, "serial", ""))) {
                revoked++;
            }
        }
        return revoked;
    }

    public boolean revoke(String serial) {
        Map<String, Object> rec = certs.get(serial);
        if (rec == null) {
            return false;
        }
        rec.put("revoked", true);
        rec.put("revokedAt", Instant.now().toString());
        certs.put(serial, rec);
        audit("cert.revoked", Json.map("user", Json.str(rec, "user", ""), "serial", serial));
        return true;
    }

    /** Revokes a certificate and hides it from lists while keeping the revocation on record. */
    public boolean deleteCert(String serial) {
        if (!revoke(serial)) {
            return false;
        }
        Map<String, Object> rec = certs.get(serial);
        rec.put("deleted", true);
        certs.put(serial, rec);
        return true;
    }

    public boolean isRevoked(X509Certificate cert) {
        Map<String, Object> rec = certs.get(cert.getSerialNumber().toString(16));
        return rec != null && Json.bool(rec, "revoked", false);
    }

    /** Imports the usable users of an official UserAuthenticationFile.xml and returns how many there were. */
    public int importUserFile(String xml) {
        Xml root = Xml.parse(xml);
        int n = 0;
        for (Xml u : root.all("User")) {
            String name = u.attr("identifier");
            String pw = u.attr("password");
            List<String> in = new ArrayList<>();
            List<String> out = new ArrayList<>();
            for (Xml g : u.children) {
                String local = Xml.localName(g.name);
                switch (local) {
                    case "groupList" -> {
                        in.add(g.text.trim());
                        out.add(g.text.trim());
                    }
                    case "groupListIN" -> in.add(g.text.trim());
                    case "groupListOUT" -> out.add(g.text.trim());
                    default -> {
                    }
                }
            }
            boolean admin = u.attr("role").equals("ROLE_ADMIN");
            if (pw.isEmpty()) {
                pw = user(name) != null ? null : Bcrypt.hash(java.util.UUID.randomUUID().toString());
            }
            try {
                putUser(name, pw, admin, in, out);
                n++;
            } catch (IllegalArgumentException e) {
                LOG.warning(oneLine("did not import user " + name + " because " + e.getMessage()));
            }
        }
        return n;
    }

    /** Writes users in the official UserAuthenticationFile.xml layout. */
    public String exportUserFile() {
        Xml root = new Xml("UserAuthenticationFile").attr("xmlns", "http://bbn.com/marti/xml/bindings");
        for (User u : users()) {
            Xml x = root.add("User").attr("identifier", u.name).attr("password", u.hash)
                    .attr("passwordHashed", "true").attr("role", u.admin ? "ROLE_ADMIN" : "ROLE_ANONYMOUS");
            for (String g : u.inGroups) {
                x.add(u.outGroups.contains(g) ? "groupList" : "groupListIN").text = g;
            }
            for (String g : u.outGroups) {
                if (!u.inGroups.contains(g)) {
                    x.add("groupListOUT").text = g;
                }
            }
        }
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n" + root;
    }

    public Ldap ldap() {
        return ldap;
    }
}
