package org.jtak.auth;

import org.jtak.Config;
import org.jtak.pki.Pem;
import org.jtak.store.Collection;
import org.jtak.util.Digests;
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
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/** Users, groups and issued certificates. */
public final class Directory implements java.io.Closeable {
    private static final java.util.logging.Logger LOG = java.util.logging.Logger.getLogger(Directory.class.getName());

    private static final int MAX_USER_NAME_CHARS = 64;
    private static final int MAX_NAME_CHARS = 128;
    private static final int MAX_DIRECTORY_NAME_CHARS = 256;
    // Checked when there is no such account, so that the answer takes as long as for a wrong password.
    private static final String DUMMY_HASH = Bcrypt.hash("not a real password", 10);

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
    // How often each user was changed since the server started.
    private final Map<String, Long> changes = new ConcurrentHashMap<>();
    private final List<java.util.function.Consumer<String>> ownUserListeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final List<java.util.function.Consumer<String>> ownPasswordListeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final List<java.util.function.Consumer<String>> revocationListeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    // Tells whether an account uses two-step sign-in, so its password alone gives no administrator rights.
    public volatile java.util.function.Predicate<String> usesSecondStep = name -> false;
    // The security event log, or null when this directory keeps none.
    public volatile org.jtak.core.Audit audit;
    private final Ldap ldap;
    /** Marks a record made from a certificate in use, which the real record of any other node replaces. */
    public static final String RECORD_WAS_LOST = "recordWasLost";
    private final Lockouts lockouts = new Lockouts();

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

        public User withAdmin(boolean isAdmin) {
            return new User(name, hash, isAdmin, inGroups, outGroups, disabled, created);
        }

        public User withGroups(List<String> in, List<String> out) {
            return new User(name, hash, admin, clean(in), clean(out), disabled, created);
        }

        private User withHash(String newHash) {
            return new User(name, newHash, admin, inGroups, outGroups, disabled, created);
        }

        private User withDisabled(boolean isDisabled) {
            return new User(name, hash, admin, inGroups, outGroups, isDisabled, created);
        }
    }

    static String key(String name) {
        return name.trim().toLowerCase(Locale.ROOT);
    }

    /** Whether two spellings name the same account. */
    public static boolean isSameName(String one, String other) {
        return key(one).equals(key(other));
    }

    public static boolean validName(String name) {
        return name != null && name.length() <= MAX_USER_NAME_CHARS && name.matches("[A-Za-z0-9._@\\-]+");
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

    private static void checkName(String name) {
        if (!validName(name)) {
            throw new IllegalArgumentException("user names use letters, digits and . _ @ - only (1 to " + MAX_USER_NAME_CHARS + ")");
        }
    }

    // Hashing takes long enough for the account to change meanwhile, so it always comes before the account is read.
    private static String hashed(String password) {
        if (Bcrypt.isHash(password)) {
            return password;
        }
        checkPassword(password);
        return Bcrypt.hash(password);
    }

    /** Creates or replaces a user, hashing the password unless it is already a bcrypt hash; an empty password keeps the current one. */
    public User putUser(String name, String password, boolean admin, List<String> in, List<String> out) {
        checkName(name);
        String hash = password == null || password.isEmpty() ? null : hashed(password);
        User made = hash == null ? null : create(name, hash, admin, in, out, false);
        if (made != null) {
            return made;
        }
        User changed = change(name, hash, u -> u.withAdmin(admin).withGroups(in, out));
        if (changed == null) {
            throw new IllegalArgumentException("a new user needs a password");
        }
        return changed;
    }

    /** Creates a user, or returns null when the name is taken. */
    public User createUser(String name, String password, List<String> groups, boolean disabled) {
        checkName(name);
        return create(name, hashed(password), false, groups, groups, disabled);
    }

    private User create(String name, String hash, boolean admin, List<String> in, List<String> out, boolean disabled) {
        List<String> standard = clean(in).isEmpty() && clean(out).isEmpty() ? config.get().defaultGroups : List.of();
        User u = new User(name, hash, admin, List.of(), List.of(), disabled, Instant.now().toString())
                .withGroups(standard.isEmpty() ? in : standard, standard.isEmpty() ? out : standard);
        if (!users.putIfAbsent(key(name), u.toJson(true))) {
            return null;
        }
        saved(null, u);
        return u;
    }

    /** Changes a user in one step, starting from the account as it is at that moment, or returns null when there is no such user. */
    public User change(String name, UnaryOperator<User> change) {
        User[] states = replace(name, change);
        if (states == null) {
            return null;
        }
        saved(states[0], states[1]);
        return states[1];
    }

    /** Changes a user together with the password, which stays as it is when the new one is null or empty. */
    public User change(String name, String password, UnaryOperator<User> change) {
        String hash = password == null || password.isEmpty() ? null : hashed(password);
        return change(name, hash == null ? change : u -> change.apply(u.withHash(hash)));
    }

    /** Gives a user a new password and nothing else, or returns false when there is no such user. */
    public boolean setPassword(String name, String password) {
        String hash = hashed(password);
        return change(name, u -> u.withHash(hash)) != null;
    }

    // The account before and after a change, or null when there is no such user.
    private User[] replace(String name, UnaryOperator<User> change) {
        User[] states = new User[2];
        boolean isThere = name != null && users.updateIfPresent(key(name), stored -> {
            states[0] = User.from(stored);
            states[1] = change.apply(states[0]);
            return states[1].toJson(true);
        });
        return isThere ? states : null;
    }

    private void saved(User before, User now) {
        now.inGroups.forEach(this::ensureGroup);
        now.outGroups.forEach(this::ensureGroup);
        changed(now.name);
        boolean hasNewPassword = before != null && !now.hash.equals(before.hash);
        if (hasNewPassword) {
            passwordListeners.forEach(l -> l.accept(now.name));
            ownPasswordListeners.forEach(l -> l.accept(now.name));
        }
        audit(before == null ? "user.created" : "user.changed", Json.map("user", now.name, "admin", now.admin, "inGroups", now.inGroups,
                "outGroups", now.outGroups, "passwordChanged", before == null || hasNewPassword));
    }

    public void setDisabled(String name, boolean disabled) {
        User[] states = replace(name, u -> u.withDisabled(disabled));
        if (states == null) {
            throw new IllegalArgumentException("no such user");
        }
        String stored = states[1].name;
        changed(stored);
        audit(disabled ? "user.disabled" : "user.enabled", Json.map("user", stored));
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

    /** Like onUserChanged, but only for changes made on this node, for work whose result reaches the other cluster nodes by itself. */
    public void onUserChangedHere(java.util.function.Consumer<String> l) {
        ownUserListeners.add(l);
    }

    /** Like onPasswordChanged, but only for changes made on this node. */
    public void onPasswordChangedHere(java.util.function.Consumer<String> l) {
        ownPasswordListeners.add(l);
    }

    /** Adds a callback that runs with the serial number of a certificate after it is revoked. */
    public void onCertificateRevoked(java.util.function.Consumer<String> l) {
        revocationListeners.add(l);
    }

    private void changed(String name) {
        countChange(name);
        userListeners.forEach(l -> l.accept(name));
        ownUserListeners.forEach(l -> l.accept(name));
    }

    private void countChange(String name) {
        changes.merge(key(name), 1L, Long::sum);
    }

    /** Tells, each time it is asked, whether nothing about a user has changed since this call. */
    public BooleanSupplier unchanged(String name) {
        String k = key(name);
        Long before = changes.get(k);
        return () -> Objects.equals(before, changes.get(k));
    }

    /** Applies a change another cluster node made to this node's open connections, given the record before the change or null. */
    public void changedElsewhere(String store, String key, Map<String, Object> before) {
        if (!store.equals("certificates.jsonl")) {
            countChange(key);
        }
        switch (store) {
            case "users.jsonl" -> {
                User old = before == null ? null : User.from(before);
                User now = user(key);
                User known = now == null ? old : now;
                String name = known == null ? key : known.name;
                userListeners.forEach(l -> l.accept(name));
                if (old != null && now != null && !old.hash.equals(now.hash)) {
                    passwordListeners.forEach(l -> l.accept(name));
                }
            }
            case "inactive-groups.jsonl" -> (user(key) != null ? userListeners : outsideSwitchListeners).forEach(l -> l.accept(key));
            case "certificates.jsonl" -> {
                Map<String, Object> rec = certs.get(key);
                if (rec != null && Json.bool(rec, "revoked", false)) {
                    revocationListeners.forEach(l -> l.accept(key));
                }
            }
            default -> {
            }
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

    /** Deletes a group and takes its members out of it. */
    public boolean deleteGroup(String name) {
        if (name.equals(config.get().anonymousGroup)) {
            throw new IllegalArgumentException("the group for people without an account cannot be deleted");
        }
        boolean had = false;
        for (User u : users()) {
            if (u.inGroups.contains(name) || u.outGroups.contains(name)) {
                replace(u.name, now -> now.withGroups(without(now.inGroups, name), without(now.outGroups, name)));
                changed(u.name);
                had = true;
            }
        }
        had |= groups.delete(name);
        if (had) {
            audit("group.deleted", Json.map("group", name));
        }
        return had;
    }

    private static List<String> without(List<String> names, String removed) {
        return names.stream().filter(n -> !n.equals(removed)).toList();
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
        groups.update(name, group -> {
            group.putIfAbsent("name", name);
            group.putIfAbsent("created", Instant.now().toString());
            group.put("description", description);
            return group;
        });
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
            countChange(user);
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
        if (lockouts.isLocked(k)) {
            Bcrypt.verify(password, DUMMY_HASH);
            return null;
        }
        User u = user(name);
        Identity id = null;
        if (u != null) {
            boolean matches = Bcrypt.verify(password, u.hash);
            // The account may have been disabled or given another password during the check.
            User now = user(name);
            if (matches && now != null && !now.disabled && now.hash.equals(u.hash)) {
                id = identity(now, "password");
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
            lockouts.clear(k);
            return id;
        }
        audit("signin.failed", Json.map("user", name));
        Lockouts.Lockout counted = lockouts.failed(k);
        if (counted.until() > 0) {
            audit("signin.locked", Json.map("user", name, "failures", counted.failures(),
                    "until", Instant.ofEpochMilli(counted.until()).toString()));
        }
        return null;
    }

    /** A text that is another one after a user's password changed, and empty for people without a local account. */
    public String passwordMark(String name) {
        User u = user(name);
        return u == null ? "" : u.hash;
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

    /** What the user of a connection may do now, where the serial number is empty for a connection without a certificate. */
    public Identity refreshed(Identity before, String certSerial) {
        User u = certSerial.isEmpty() ? null : user(before.name());
        if (u == null) {
            return refreshed(before);
        }
        return u.disabled ? null : certificateIdentity(u, certSerial);
    }

    /** The identity a certificate gives a user, without administrator rights when a password alone obtained it. */
    public Identity certificateIdentity(User u, String serial) {
        Identity id = identity(u, "certificate");
        Map<String, Object> rec = certs.get(serial);
        return rec != null && Json.bool(rec, "passwordOnly", false) ? id.withoutAdmin() : id;
    }

    /** Resolves the identity of a client certificate by its common name. */
    public Identity identityFor(X509Certificate cert) {
        if (isShutOut(cert)) {
            return null;
        }
        keepOnRecord(cert);
        String cn = org.jtak.pki.CertAuthority.commonName(cert);
        User u = user(cn);
        if (u != null) {
            return certificateIdentity(u, cert.getSerialNumber().toString(16));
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

    // Puts a certificate this server signed back on record when its record was lost, so that it can be listed and revoked.
    private void keepOnRecord(X509Certificate cert) {
        String serial = cert.getSerialNumber().toString(16);
        if (certs.has(serial)) {
            return;
        }
        String user = org.jtak.pki.CertAuthority.commonName(cert);
        Map<String, Object> rec = certificateRecord(cert, user, "", "unknown");
        rec.put(RECORD_WAS_LOST, true);
        rec.put("passwordOnly", usesSecondStep.test(user));
        if (certs.putIfAbsent(serial, rec)) {
            LOG.warning(oneLine("a certificate of " + user + " that this server signed was not on record and is listed again; serial " + serial));
            audit("cert.found", Json.map("user", user, "serial", serial));
        }
    }

    public void recordCert(X509Certificate cert, String user, String clientUid, String how) {
        certs.put(cert.getSerialNumber().toString(16), certificateRecord(cert, user, clientUid, how));
        audit("cert.issued", Json.map("user", user, "serial", cert.getSerialNumber().toString(16), "how", how,
                "expires", cert.getNotAfter().toInstant().toString()));
    }

    private static Map<String, Object> certificateRecord(X509Certificate cert, String user, String clientUid, String how) {
        return Json.map(
                "der", Pem.body(cert),
                "hash", Digests.sha256Hex(Pem.der(cert)),
                "issuer", cert.getIssuerX500Principal().getName(),
                "serial", cert.getSerialNumber().toString(16),
                "user", user,
                "subject", cert.getSubjectX500Principal().getName(),
                "fingerprint", org.jtak.pki.CertAuthority.fingerprint(cert),
                "issued", cert.getNotBefore().toInstant().toString(),
                "expires", cert.getNotAfter().toInstant().toString(),
                "clientUid", clientUid == null ? "" : clientUid,
                "how", how,
                "revoked", false);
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
        List<Map<String, Object>> valid = certs.values().stream()
                .filter(rec -> user.equalsIgnoreCase(Json.str(rec, "user", "")) && !Json.bool(rec, "revoked", false)).toList();
        return (int) valid.stream().filter(rec -> revoke(Json.str(rec, "serial", ""))).count();
    }

    public boolean revoke(String serial) {
        boolean isKnown = certs.updateIfPresent(serial, rec -> {
            rec.remove(RECORD_WAS_LOST);
            rec.put("revoked", true);
            rec.put("revokedAt", Instant.now().toString());
            return rec;
        });
        if (!isKnown) {
            return false;
        }
        audit("cert.revoked", Json.map("user", certificateUser(serial), "serial", serial));
        revocationListeners.forEach(l -> l.accept(serial));
        return true;
    }

    /** Revokes a certificate and hides it from lists while keeping the revocation on record. */
    public boolean deleteCert(String serial) {
        if (!revoke(serial)) {
            return false;
        }
        return certs.updateIfPresent(serial, rec -> {
            rec.put("deleted", true);
            return rec;
        });
    }

    /** Whether a certificate is revoked or belongs to a disabled account. */
    public boolean isShutOut(X509Certificate cert) {
        User u = user(org.jtak.pki.CertAuthority.commonName(cert));
        return isRevoked(cert) || u != null && u.disabled;
    }

    public boolean isRevoked(X509Certificate cert) {
        return isRevoked(cert.getSerialNumber().toString(16));
    }

    public boolean isRevoked(String serial) {
        Map<String, Object> rec = certs.get(serial);
        return rec != null && Json.bool(rec, "revoked", false);
    }

    /** The name of the user a certificate was issued to, or an empty text when it is unknown. */
    public String certificateUser(String serial) {
        Map<String, Object> rec = certs.get(serial);
        return rec == null ? "" : Json.str(rec, "user", "");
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
