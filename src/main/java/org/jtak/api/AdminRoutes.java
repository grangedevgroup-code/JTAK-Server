package org.jtak.api;

import org.jtak.Config;
import org.jtak.SettingsSecrets;
import org.jtak.auth.Directory;
import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.jtak.util.Json;
import org.jtak.util.Oldest;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BinaryOperator;

import static org.jtak.api.Api.ADMIN;
import static org.jtak.api.Api.FULL_SIGN_IN;
import static org.jtak.api.Api.PUBLIC;
import static org.jtak.api.Api.SIGNED_IN;
import static org.jtak.api.Api.USER;

/** The JSON API behind the web dashboard, plus sign-in and sign-out. */
final class AdminRoutes {
    private static final int MAX_LOG_LINES = 500;
    static final int MAX_LINKS_PER_USER = 100;
    private static final int DEFAULT_LINK_MINUTES = 30;
    private static final java.util.logging.Logger LOG = java.util.logging.Logger.getLogger(AdminRoutes.class.getName());
    private final Api api;

    AdminRoutes(Api api) {
        this.api = api;
    }

    void register(Router r) {
        r.add("POST", "/login", PUBLIC, this::login);
        r.add("POST", "/api/login", PUBLIC, this::login);
        r.add("POST", "/logout", PUBLIC, this::logout);
        r.add("GET", "/api/me", SIGNED_IN, this::me);
        r.add("GET", "/api/status", SIGNED_IN, this::status);
        r.add("GET", "/api/clients", ADMIN, this::clients);
        r.add("DELETE", "/api/clients/{id}", ADMIN, this::kick);
        r.add("GET", "/api/users", ADMIN, this::users);
        r.add("POST", "/api/users", ADMIN, this::putUser);
        r.add("DELETE", "/api/users/{name}", ADMIN, this::deleteUser);
        r.add("POST", "/api/users/{name}/disabled", ADMIN, this::disableUser);
        r.add("POST", "/api/me/password", FULL_SIGN_IN, this::changePassword);
        r.add("PUT", "/api/me/password", FULL_SIGN_IN, this::changePassword);
        r.add("GET", "/api/users/export", ADMIN, q -> Response.xml(api.server.directory.exportUserFile())
                .attachment("UserAuthenticationFile.xml"));
        r.add("POST", "/api/users/import", ADMIN, q -> Response.json(Json.map("imported",
                api.server.directory.importUserFile(q.bodyText()))));
        r.add("GET", "/api/system", ADMIN, q -> Response.json(api.server.system.snapshot()));
        r.add("GET", "/api/storage", ADMIN, q -> Response.json(storage()));
        r.add("POST", "/api/storage/compact", ADMIN, q -> Response.json(Json.map("compacted", compactStores())));
        r.add("GET", "/api/subscriptions/static", ADMIN, q -> Response.json(api.server.subscriptions.list()));
        r.add("GET", "/api/groups", ADMIN, this::groups);
        r.add("POST", "/api/groups", ADMIN, this::putGroup);
        r.add("DELETE", "/api/groups/{name}", ADMIN, q -> api.server.directory.deleteGroup(q.param("name"))
                ? Response.empty(204) : Response.text(404, "no such group"));
        r.add("GET", "/api/certificates", ADMIN, q -> Response.json(api.server.directory.certificates()));
        r.add("POST", "/api/certificates/{serial}/revoke", ADMIN, this::revoke);
        r.add("GET", "/api/ca.pem", SIGNED_IN, q -> Response.bytes(200, "application/x-pem-file",
                Pem.certificate(api.server.ca.cert()).getBytes(StandardCharsets.US_ASCII)).attachment("ca.pem"));
        r.add("GET", "/api/packages/{kind}", PUBLIC, q -> {
            Packages.Kind kind = Packages.Kind.of(q.param("kind"));
            Response denied = api.guard(q, kind == null ? USER : FULL_SIGN_IN);
            if (denied != null) {
                return denied;
            }
            return kind == null ? api.pluginRoutes.repoFile("", q.param("kind")) : connectionPackage(q, kind);
        });
        r.add("POST", "/api/package/link", FULL_SIGN_IN, this::packageLink);
        r.add("GET", "/api/package", FULL_SIGN_IN, this::packageDownload);
        r.add("GET", "/dl/{token}", PUBLIC, this::downloadByLink);
        r.add("GET", "/api/truststore.p12", PUBLIC, q -> Response.bytes(200, "application/x-pkcs12",
                CertAuthority.trustStore(api.config().certPassword.toCharArray(), api.server.ca.cert()))
                .attachment("jtak-truststore.p12"));
        r.add("GET", "/api/config", ADMIN, q -> Response.json(api.config().publicJson()));
        r.add("PUT", "/api/config", ADMIN, this::putConfig);
        r.add("PATCH", "/api/config", ADMIN, q -> saveConfig(q, Json::merged));
        r.add("GET", "/api/settings", ADMIN, q -> Response.json(api.config().publicJson()));
        r.add("PUT", "/api/settings", ADMIN, this::putConfig);
        r.add("GET", "/api/logs", ADMIN, q -> Response.json(org.jtak.util.LogBuffer.get().since(
                MartiRoutes.parseLong(q.query("after"), 0), MAX_LOG_LINES)));
        r.add("GET", "/api/devices", SIGNED_IN, this::devices);
        r.add("GET", "/api/emergencies", SIGNED_IN, this::emergencies);
        r.add("DELETE", "/api/emergencies/{uid}", ADMIN, q -> api.endAlert(q)
                ? Response.empty(204) : Response.text(404, "not active"));
        r.add("GET", "/api/connect", SIGNED_IN, this::connectInfo);
        r.add("POST", "/api/connect/qr", FULL_SIGN_IN, this::connectQr);
        r.add("GET", "/api/files", ADMIN, q -> {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> f : api.server.files.all()) {
                out.add(SyncRoutes.resource(f));
            }
            return Response.json(out);
        });
        r.add("DELETE", "/api/files/{uid}", ADMIN, q -> api.server.files.delete(q.param("uid"))
                ? Response.empty(204) : Response.text(404, "no such file"));
    }

    private Response login(Request q) throws Exception {
        String user;
        String pass;
        if (q.contentType().startsWith("application/json")) {
            Map<String, Object> m = Json.parseObject(q.bodyText());
            user = Json.str(m, "username", "");
            pass = Json.str(m, "password", "");
        } else {
            Map<String, List<String>> f = q.form();
            user = f.getOrDefault("username", List.of("")).getFirst();
            pass = f.getOrDefault("password", List.of("")).getFirst();
        }
        String passwordMark = api.server.directory.passwordMark(user);
        Identity id = api.server.directory.authenticate(user, pass);
        Response second = id == null ? null : api.registration.startSecondStep(id, passwordMark);
        if (second != null) {
            return second;
        }
        String sid = id == null ? null : api.newSession(id, passwordMark);
        if (sid == null) {
            return Response.json(401, Json.map("error", "wrong user name or password"));
        }
        return Response.json(Json.map("name", id.name(), "admin", id.admin()))
                .cookie(api.sessionCookie(q, sid, Api.SESSION_SECONDS));
    }

    private Response logout(Request q) {
        api.endSession(q);
        return Response.empty(204).cookie(api.sessionCookie(q, "", 0));
    }

    private Response me(Request q) {
        Identity id = Api.who(q);
        return Response.json(Json.map("name", id.name(), "admin", id.admin(), "via", id.via(),
                "inGroups", new ArrayList<>(id.inGroups()), "outGroups", new ArrayList<>(id.outGroups())));
    }

    private Response status(Request q) {
        Config c = api.config();
        int connected = 0;
        for (Client cl : api.server.broker.clients()) {
            if (!cl.uid.isEmpty()) {
                connected++;
            }
        }
        return Response.json(Json.map(
                "name", c.name, "version", api.server.version, "nodeId", c.nodeId,
                "started", api.server.started().toString(),
                "uptimeSeconds", Duration.between(api.server.started(), Instant.now()).toSeconds(),
                "connections", api.server.broker.clients().size(), "clients", connected,
                "routed", api.server.broker.routedCount(), "users", api.server.directory.userCount(),
                "files", api.server.files.all().size(), "host", api.server.publicHost(),
                "caFingerprint", CertAuthority.fingerprint(api.server.ca.cert()),
                "caExpires", api.server.ca.cert().getNotAfter().toInstant().toString(),
                "ports", Json.map("tcp", c.tcpPort, "udp", c.udpPort, "tls", c.tlsPort, "http", c.httpPort,
                        "https", c.httpsPort, "enroll", c.enrollPort),
                "java", Runtime.version().toString(),
                "memoryMB", (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) >> 20));
    }

    private Response clients(Request q) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Client c : api.server.broker.clients()) {
            out.add(Json.map("id", c.id, "kind", c.kind, "remote", c.remote, "user", c.identity().name(),
                    "uid", c.uid, "callsign", c.callsign, "team", c.team, "role", c.role, "takv", c.takv,
                    "battery", c.battery, "protobuf", c.isProtobuf(), "connected", c.connected.toString(),
                    "lastSeen", c.lastSeen.toString(), "received", c.received.get(), "sent", c.sent.get(),
                    "dropped", c.dropped.get(), "groups", new ArrayList<>(c.identity().allGroups())));
        }
        return Response.json(out);
    }

    private Response devices(Request q) {
        Identity id = Api.who(q);
        java.util.Set<String> online = new java.util.HashSet<>();
        for (Client c : api.server.broker.clients()) {
            online.add(c.uid);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (org.jtak.store.History.Entry e : api.server.history.latestAll(q.memory(),
                stored -> org.jtak.core.Broker.isSa(stored.event()) && Api.mayRead(id, stored))) {
            org.jtak.util.Xml takv = e.event().detail.child("takv");
            out.add(Json.map("uid", e.event().uid, "callsign", e.event().callsign(), "type", e.event().type,
                    "team", e.event().groupName(), "lastSeen", e.received().toString(),
                    "lat", e.event().lat, "lon", e.event().lon,
                    "takv", takv == null ? "" : (takv.attr("platform") + " " + takv.attr("version")).trim(),
                    "online", online.contains(e.event().uid)));
        }
        out.sort((a, b) -> Json.str(b, "lastSeen", "").compareTo(Json.str(a, "lastSeen", "")));
        return Response.json(out);
    }

    private Response emergencies(Request q) {
        Identity id = Api.who(q);
        List<Map<String, Object>> out = new ArrayList<>();
        for (org.jtak.core.Message m : api.server.broker.repeating()) {
            if (m.visibleTo(id)) {
                out.add(Json.map("uid", m.event.uid, "type", m.event.type, "callsign", m.event.callsign(),
                        "time", m.event.time.toString(), "lat", m.event.lat, "lon", m.event.lon));
            }
        }
        return Response.json(out);
    }

    private Response connectInfo(Request q) {
        Config c = api.config();
        String host = api.hostOf(q);
        Identity id = Api.who(q);
        return Response.json(Json.map("host", host, "name", c.name, "tlsPort", c.tlsPort, "tcpPort", c.tcpPort,
                "enrollPort", c.enrollPort, "httpsPort", c.httpsPort, "user", id.name(),
                "itakTls", Packages.itakString(c, host, false), "itakTcp", Packages.itakString(c, host, true),
                "atakEnroll", Packages.enrollLink(c, host, id.name(), ""),
                "caFingerprint", CertAuthority.fingerprint(api.server.ca.cert())));
    }

    private Response connectQr(Request q) throws Exception {
        Identity id = Api.who(q);
        Map<String, Object> m = Json.parseObject(q.bodyText());
        String user = Json.str(m, "user", id.name());
        String host = Json.str(m, "host", api.hostOf(q)).strip();
        String kind = Json.str(m, "kind", "atak");
        if (!org.jtak.util.Hosts.isNameOrAddress(host)) {
            return Response.text(400, org.jtak.util.Hosts.INVALID);
        }
        Config c = api.config();
        String text;
        String expires = "";
        switch (kind) {
            case "atak" -> {
                if (!user.equalsIgnoreCase(id.name()) && !id.admin()) {
                    return Response.text(403, "you may only make a code for your own account");
                }
                if (api.server.directory.user(user) == null) {
                    return Response.text(404, "no such user");
                }
                org.jtak.auth.Tokens.Created t =
                        api.server.tokens.createEnrollment(user, java.time.Duration.ofHours(24));
                text = Packages.enrollLink(c, host, user, t.token());
                expires = Json.str(t.info(), "expires", "");
            }
            case "itak" -> text = Packages.itakString(c, host, false);
            case "itak-tcp" -> text = Packages.itakString(c, host, true);
            case "dashboard" -> text = "https://" + org.jtak.util.Hosts.forUrl(host) + ":" + c.httpsPort + "/";
            default -> {
                return Response.text(400, "kind must be atak, itak, itak-tcp or dashboard");
            }
        }
        return Response.json(Json.map("kind", kind, "text", text, "expires", expires, "trusted", api.server.letsEncrypt.covers(host),
                "svg", org.jtak.util.Qr.encode(text).svg()));
    }

    private Response kick(Request q) {
        Client c = api.server.broker.byId(q.param("id"));
        if (c == null) {
            return Response.text(404, "no such connection");
        }
        c.close();
        return Response.empty(204);
    }

    private Response users(Request q) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Directory.User u : api.server.directory.users()) {
            Map<String, Object> m = u.toJson(false);
            org.jtak.auth.Accounts.Account a = api.server.accounts.get(u.name());
            m.put("email", a.email());
            m.put("pending", a.pending());
            m.put("twoFactor", a.twoFactor());
            out.add(m);
        }
        return Response.json(out);
    }

    // The groups for one direction, from its own list, the shared list or what the account already has.
    private static List<String> groupsFrom(Map<String, Object> m, String direction, List<String> current) {
        if (m.containsKey(direction)) {
            return Json.strings(m, direction);
        }
        return m.containsKey("groups") ? Json.strings(m, "groups") : current;
    }

    private Response putUser(Request q) throws Exception {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        Directory directory = api.server.directory;
        String name = Json.str(m, "name", "");
        String password = Json.str(m, "password", "");
        Api.keepsOwnAccess(q, name, Json.bool(m, "admin", true), false);
        Directory.User changed = directory.change(name, password, old -> old.withAdmin(Json.bool(m, "admin", old.admin()))
                .withGroups(groupsFrom(m, "inGroups", old.inGroups()), groupsFrom(m, "outGroups", old.outGroups())));
        Directory.User user = changed != null ? changed
                : directory.putUser(name, password, Json.bool(m, "admin", false), groupsFrom(m, "inGroups", List.of()), groupsFrom(m, "outGroups", List.of()));
        return Response.json(user.toJson(false));
    }

    private Response deleteUser(Request q) {
        if (Api.isOwnAccount(q, q.param("name"))) {
            return Response.text(400, "you cannot delete your own account");
        }
        return api.server.directory.deleteUser(q.param("name")) ? Response.empty(204)
                : Response.text(404, "no such user");
    }

    private Response disableUser(Request q) throws Exception {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        boolean disabled = Json.bool(m, "disabled", true);
        Api.keepsOwnAccess(q, q.param("name"), true, disabled);
        api.server.directory.setDisabled(q.param("name"), disabled);
        return Response.empty(204);
    }

    private Response changePassword(Request q) throws Exception {
        Identity id = Api.who(q);
        Map<String, Object> m = Json.parseObject(q.bodyText());
        if (api.server.directory.authenticate(id.name(), Json.str(m, "current", "")) == null) {
            return Response.text(403, "the current password is wrong");
        }
        String password = Json.str(m, "password", "");
        Directory.checkPassword(password);
        if (!api.server.directory.setPassword(id.name(), password)) {
            return Response.text(400, "this account is not stored on this server");
        }
        if (!"session".equals(q.attrs.get("via"))) {
            return Response.empty(204);
        }
        String sid = api.newSession(id);
        return Response.empty(204).cookie(api.sessionCookie(q, sid, Api.SESSION_SECONDS));
    }

    private Response groups(Request q) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String g : api.server.directory.groupNames()) {
            Map<String, Object> rec = api.server.directory.group(g);
            int members = 0;
            for (Directory.User u : api.server.directory.users()) {
                if (u.inGroups().contains(g) || u.outGroups().contains(g)) {
                    members++;
                }
            }
            out.add(Json.map("name", g, "description", rec == null ? "" : Json.str(rec, "description", ""),
                    "members", members));
        }
        return Response.json(out);
    }

    private Response putGroup(Request q) throws Exception {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        api.server.directory.putGroup(Json.str(m, "name", ""), Json.str(m, "description", ""));
        return Response.empty(204);
    }

    private Response revoke(Request q) {
        if (!api.server.directory.revoke(q.param("serial"))) {
            return Response.text(404, "no such certificate");
        }
        return Response.empty(204);
    }

    private Response connectionPackage(Request q, Packages.Kind kind) throws Exception {
        Identity id = Api.who(q);
        String user = q.query("user", id.name());
        if (!user.equalsIgnoreCase(id.name()) && !id.admin()) {
            return Response.text(403, "you may only download your own package");
        }
        String host = q.query("host", api.hostOf(q));
        if (!org.jtak.util.Hosts.isNameOrAddress(host)) {
            return Response.text(400, org.jtak.util.Hosts.INVALID);
        }
        return buildPackage(kind, user, host);
    }

    /** Builds a connection package of a kind for a user, issuing a certificate for the cert kind. */
    private Response buildPackage(Packages.Kind kind, String user, String host) throws Exception {
        if (kind == Packages.Kind.CERT && api.server.directory.user(user) == null) {
            return Response.text(404, "no such user");
        }
        Config c = api.config();
        byte[] trust = CertAuthority.trustStore(c.certPassword.toCharArray(), api.server.ca.cert());
        byte[] zip = switch (kind) {
            case TCP -> Packages.connection(c, kind, host, "", trust, null);
            case ENROLL -> Packages.connection(c, kind, host, user, trust, null);
            case CERT -> Packages.connection(c, kind, host, user, trust, newKeyStore(user));
        };
        String file = c.name.replaceAll("[^A-Za-z0-9._-]", "-") + switch (kind) {
            case TCP -> "-tcp";
            case ENROLL -> "-" + user + "-enroll";
            case CERT -> "-" + user;
        };
        return Response.bytes(200, "application/zip", zip).attachment(file + ".zip");
    }

    /** A new certificate of a user with its key, in a file that opens with the certificate password. */
    private byte[] newKeyStore(String user) throws Exception {
        Config c = api.config();
        CertAuthority.Issued made = api.server.ca.issueClient(user, Duration.ofDays(c.clientDays));
        api.server.directory.recordCert(made.cert(), user, "", "package");
        return CertAuthority.keyStore(user, made.key(), c.certPassword.toCharArray(), made.cert(), api.server.ca.cert());
    }

    /** A single-use download of a connection package that needs no sign-in. */
    private record Link(Packages.Kind kind, String user, String host, Instant expires) {
    }

    private final Map<String, Link> links = new java.util.concurrent.ConcurrentHashMap<>();

    private Response packageLink(Request q) throws Exception {
        Identity id = Api.who(q);
        Config c = api.config();
        Map<String, Object> m = Json.parseObject(q.bodyText());
        Packages.Kind kind = Packages.Kind.of(Json.str(m, "type", "cert"));
        String user = Json.str(m, "user", "").isBlank() ? id.name() : Json.str(m, "user", "").strip();
        String host = Json.str(m, "host", "").isBlank() ? api.hostOf(q) : Json.str(m, "host", "").strip();
        long minutes = Json.num(m, "minutes", DEFAULT_LINK_MINUTES);
        boolean plain = Json.bool(m, "plain", false);
        if (kind == null) {
            return Response.json(400, Json.map("error", "type must be tcp, enroll or cert"));
        }
        if (!user.equalsIgnoreCase(id.name()) && !id.admin()) {
            return Response.json(403, Json.map("error", "you can only create links for yourself"));
        }
        if (kind == Packages.Kind.CERT && api.server.directory.user(user) == null) {
            return Response.json(404, Json.map("error", "no such user"));
        }
        if (!org.jtak.util.Hosts.isDnsName(host)) {
            return Response.json(400, Json.map("error", org.jtak.util.Hosts.INVALID_DNS));
        }
        if (minutes <= 0 || minutes > 7 * 24 * 60) {
            minutes = 30;
        }
        Instant now = api.clock.instant();
        Instant expires = now.plus(Duration.ofMinutes(minutes));
        links.values().removeIf(l -> l.expires.isBefore(now));
        String token = org.jtak.auth.Accounts.secret(24);
        Oldest.removeAbove(MAX_LINKS_PER_USER - 1, links, l -> l.user.equalsIgnoreCase(user), Link::expires);
        links.put(token, new Link(kind, user, host, expires));
        String url = plain || c.enrollPort <= 0 ? "http://" + host + ":" + c.httpPort + "/dl/" + token
                : "https://" + host + ":" + c.enrollPort + "/dl/" + token;
        return Response.json(Json.map("url", url, "qr", org.jtak.util.Qr.encode(url).svg(), "expires", expires.toString()));
    }

    private Response packageDownload(Request q) throws Exception {
        Identity id = Api.who(q);
        Packages.Kind kind = Packages.Kind.of(q.query("type", "cert"));
        String user = q.query("user", "").isBlank() ? id.name() : q.query("user").strip();
        String host = q.query("host", "").isBlank() ? api.hostOf(q) : q.query("host").strip();
        if (kind == null) {
            return Response.json(400, Json.map("error", "type must be tcp, enroll or cert"));
        }
        if (kind != Packages.Kind.TCP && !user.equalsIgnoreCase(id.name()) && !id.admin()) {
            return Response.json(403, Json.map("error", "you can only download your own connection package"));
        }
        if (kind == Packages.Kind.CERT && api.server.directory.user(user) == null) {
            return Response.json(404, Json.map("error", "no such user"));
        }
        if (!org.jtak.util.Hosts.isDnsName(host)) {
            return Response.json(400, Json.map("error", org.jtak.util.Hosts.INVALID_DNS));
        }
        LOG.info("connection package " + kind.id() + " for " + user + " downloaded by " + id.name() + " from " + q.remote);
        return buildPackage(kind, user, host);
    }

    private Response downloadByLink(Request q) throws Exception {
        // Link previews and download managers ask with HEAD first, which must not use the link up.
        boolean onlyAsking = q.method.equals("HEAD");
        Link l = onlyAsking ? links.get(q.param("token")) : links.remove(q.param("token"));
        if (l == null || l.expires.isBefore(api.clock.instant())) {
            return Response.text(404, "this download link has expired or was already used");
        }
        if (onlyAsking) {
            return Response.empty(200);
        }
        LOG.info("connection package for " + l.user + " downloaded by link from " + q.remote);
        return buildPackage(l.kind, l.user, l.host);
    }

    // A section is replaced whole, so a secret the page was not shown is put back when the page leaves it out.
    private Response putConfig(Request q) throws Exception {
        return saveConfig(q, (saved, sent) -> sent);
    }

    // Saves what comes out of the saved settings, without their secrets, and those that were sent.
    private Response saveConfig(Request q, BinaryOperator<Map<String, Object>> combine) throws Exception {
        Map<String, Object> sent = Json.parseObject(q.bodyText());
        api.server.changeConfig(c -> {
            Map<String, Object> m = combine.apply(c.publicJson(), sent);
            SettingsSecrets.restore(m, c.toJson());
            List<String> ldapUrls = c.ldapUrls;
            c.apply(m);
            Api.checkLdapAddress(ldapUrls, c, Json.obj(Json.obj(m, "auth"), "ldap").containsKey("bindPassword"));
        });
        return Response.json(Json.map("saved", true, "restartNeeded", true, "config", api.config().publicJson()));
    }

    /** The size of each record store and data folder, for the database page. */
    private Map<String, Object> storage() throws java.io.IOException {
        java.nio.file.Path dir = api.server.dataDir;
        java.nio.file.Path db = dir.resolve("db");
        List<Map<String, Object>> stores = new ArrayList<>();
        try (var s = java.nio.file.Files.list(db)) {
            for (java.nio.file.Path f : s.sorted().toList()) {
                String n = f.getFileName().toString();
                if (!n.endsWith(".jsonl")) {
                    continue;
                }
                String name = n.substring(0, n.length() - 6);
                org.jtak.store.Collection c = org.jtak.store.Collection.find(db, n);
                stores.add(Json.map("name", name, "bytes", java.nio.file.Files.size(f), "records", c == null ? -1 : c.size()));
            }
        }
        List<Map<String, Object>> folders = new ArrayList<>();
        try (var s = java.nio.file.Files.list(dir)) {
            for (java.nio.file.Path f : s.sorted().toList()) {
                if (java.nio.file.Files.isDirectory(f, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    long[] t = folderSize(f);
                    folders.add(Json.map("name", f.getFileName().toString(), "bytes", t[0], "files", t[1]));
                }
            }
        }
        java.nio.file.FileStore fs = java.nio.file.Files.getFileStore(dir);
        return Json.map("dataDir", dir.toAbsolutePath().toString(), "stores", stores, "folders", folders,
                "cotEvents", api.server.history.latestCount(), "diskFree", fs.getUsableSpace(), "diskTotal", fs.getTotalSpace());
    }

    private static long[] folderSize(java.nio.file.Path root) throws java.io.IOException {
        long[] t = new long[2];
        java.nio.file.Files.walkFileTree(
                root,
                new java.nio.file.SimpleFileVisitor<>() {
                    @Override
                    public java.nio.file.FileVisitResult visitFile(
                            java.nio.file.Path f, java.nio.file.attribute.BasicFileAttributes a) {
                        t[0] += a.size();
                        t[1]++;
                        return java.nio.file.FileVisitResult.CONTINUE;
                    }

                    @Override
                    public java.nio.file.FileVisitResult visitFileFailed(
                            java.nio.file.Path f, java.io.IOException e) {
                        return java.nio.file.FileVisitResult.CONTINUE;
                    }
                });
        return t;
    }

    /** Rewrites every open record store without its deleted and replaced lines. */
    private int compactStores() throws java.io.IOException {
        java.nio.file.Path db = api.server.dataDir.resolve("db");
        int n = 0;
        try (var s = java.nio.file.Files.list(db)) {
            for (java.nio.file.Path f : s.toList()) {
                org.jtak.store.Collection c = org.jtak.store.Collection.find(db, f.getFileName().toString());
                if (c != null) {
                    c.compact();
                    n++;
                }
            }
        }
        return n;
    }
}
