package org.jtak.api;

import org.jtak.Config;
import org.jtak.auth.Directory;
import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.pki.CertAuthority;
import org.jtak.pki.Pem;
import org.jtak.util.Json;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.jtak.api.Api.ADMIN;
import static org.jtak.api.Api.FULL_SIGN_IN;
import static org.jtak.api.Api.PUBLIC;
import static org.jtak.api.Api.SIGNED_IN;
import static org.jtak.api.Api.USER;

/** The JSON API behind the web dashboard, plus sign-in and sign-out. */
final class AdminRoutes {
    private static final int MAX_LOG_LINES = 500;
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
            boolean repo = !List.of("tcp", "enroll", "cert").contains(q.param("kind"));
            Response denied = api.guard(q, repo ? USER : FULL_SIGN_IN);
            if (denied != null) {
                return denied;
            }
            return repo ? api.pluginRoutes.repoFile("", q.param("kind")) : connectionPackage(q);
        });
        r.add("POST", "/api/package/link", FULL_SIGN_IN, this::packageLink);
        r.add("GET", "/api/package", FULL_SIGN_IN, this::packageDownload);
        r.add("GET", "/dl/{token}", PUBLIC, this::downloadByLink);
        r.add("GET", "/api/truststore.p12", PUBLIC, q -> Response.bytes(200, "application/x-pkcs12",
                CertAuthority.trustStore(api.config().certPassword.toCharArray(), api.server.ca.cert()))
                .attachment("jtak-truststore.p12"));
        r.add("GET", "/api/config", ADMIN, q -> Response.json(api.config().publicJson()));
        r.add("PUT", "/api/config", ADMIN, this::putConfig);
        r.add("GET", "/api/settings", ADMIN, q -> Response.json(api.config().publicJson()));
        r.add("PUT", "/api/settings", ADMIN, this::putConfig);
        r.add("GET", "/api/logs", ADMIN, q -> Response.json(org.jtak.util.LogBuffer.get().since(
                MartiRoutes.parseLong(q.query("after"), 0), MAX_LOG_LINES)));
        r.add("GET", "/api/devices", SIGNED_IN, this::devices);
        r.add("GET", "/api/emergencies", SIGNED_IN, this::emergencies);
        r.add("DELETE", "/api/emergencies/{uid}", ADMIN, q -> api.server.broker.cancelRepeat(q.param("uid"))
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
        Identity id = api.server.directory.authenticate(user, pass);
        if (id == null) {
            return Response.json(401, Json.map("error", "wrong user name or password"));
        }
        Response second = api.registration.startSecondStep(id);
        if (second != null) {
            return second;
        }
        String sid = api.newSession(id);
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
        for (org.jtak.store.History.Entry e : api.server.history.latestAll()) {
            if (!org.jtak.core.Broker.isSa(e.event()) || !Api.visible(id, List.copyOf(e.groups()), null)) {
                continue;
            }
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
            if (id.admin() || m.readableBy(id)) {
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
        return Response.json(Json.map("kind", kind, "text", text, "expires", expires, "svg", org.jtak.util.Qr.encode(text).svg()));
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
        Directory.User old = api.server.directory.user(Json.str(m, "name", ""));
        List<String> in = groupsFrom(m, "inGroups", old == null ? List.of() : old.inGroups());
        List<String> out = groupsFrom(m, "outGroups", old == null ? List.of() : old.outGroups());
        Directory.User u = api.server.directory.putUser(Json.str(m, "name", ""), Json.str(m, "password", ""),
                Json.bool(m, "admin", false), in, out);
        return Response.json(u.toJson(false));
    }

    private Response deleteUser(Request q) {
        if (Api.who(q).name().equalsIgnoreCase(q.param("name"))) {
            return Response.text(400, "you cannot delete your own account");
        }
        return api.server.directory.deleteUser(q.param("name")) ? Response.empty(204)
                : Response.text(404, "no such user");
    }

    private Response disableUser(Request q) throws Exception {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        api.server.directory.setDisabled(q.param("name"), Json.bool(m, "disabled", true));
        return Response.empty(204);
    }

    private Response changePassword(Request q) throws Exception {
        Identity id = Api.who(q);
        Map<String, Object> m = Json.parseObject(q.bodyText());
        if (api.server.directory.authenticate(id.name(), Json.str(m, "current", "")) == null) {
            return Response.text(403, "the current password is wrong");
        }
        Directory.User u = api.server.directory.user(id.name());
        if (u == null) {
            return Response.text(400, "this account is not stored on this server");
        }
        String password = Json.str(m, "password", "");
        Directory.checkPassword(password);
        api.server.directory.putUser(u.name(), password, u.admin(), u.inGroups(), u.outGroups());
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
        for (Client c : api.server.broker.clients()) {
            if (c.certSerial.equalsIgnoreCase(q.param("serial"))) {
                c.close();
            }
        }
        return Response.empty(204);
    }

    private Response connectionPackage(Request q) throws Exception {
        Identity id = Api.who(q);
        String kind = q.param("kind");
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
    private Response buildPackage(String kind, String user, String host) throws Exception {
        Config c = api.config();
        byte[] trust = CertAuthority.trustStore(c.certPassword.toCharArray(), api.server.ca.cert());
        byte[] zip;
        String file = c.name.replaceAll("[^A-Za-z0-9._-]", "-");
        switch (kind) {
            case "tcp" -> {
                zip = Packages.connection(c, Packages.Kind.TCP, host, "", trust, null);
                file += "-tcp";
            }
            case "enroll" -> {
                zip = Packages.connection(c, Packages.Kind.ENROLL, host, user, trust, null);
                file += "-" + user + "-enroll";
            }
            case "cert" -> {
                if (api.server.directory.user(user) == null) {
                    return Response.text(404, "no such user");
                }
                CertAuthority.Issued is = api.server.ca.issueClient(user, Duration.ofDays(c.clientDays));
                api.server.directory.recordCert(is.cert(), user, "", "package");
                byte[] p12 = CertAuthority.keyStore(user, is.key(), c.certPassword.toCharArray(), is.cert(),
                        api.server.ca.cert());
                zip = Packages.connection(c, Packages.Kind.CERT, host, user, trust, p12);
                file += "-" + user;
            }
            default -> {
                return Response.text(404, "package kinds are tcp, enroll and cert");
            }
        }
        return Response.bytes(200, "application/zip", zip).attachment(file + ".zip");
    }

    /** A single-use download of a connection package that needs no sign-in. */
    private record Link(String kind, String user, String host, Instant expires) {
    }

    private final Map<String, Link> links = new java.util.concurrent.ConcurrentHashMap<>();

    private Response packageLink(Request q) throws Exception {
        Identity id = Api.who(q);
        Config c = api.config();
        Map<String, Object> m = Json.parseObject(q.bodyText());
        String kind = Json.str(m, "type", "cert");
        String user = Json.str(m, "user", "").isBlank() ? id.name() : Json.str(m, "user", "").strip();
        String host = Json.str(m, "host", "").isBlank() ? api.hostOf(q) : Json.str(m, "host", "").strip();
        long minutes = Json.num(m, "minutes", DEFAULT_LINK_MINUTES);
        boolean plain = Json.bool(m, "plain", false);
        if (!List.of("tcp", "enroll", "cert").contains(kind)) {
            return Response.json(400, Json.map("error", "type must be tcp, enroll or cert"));
        }
        if (!user.equalsIgnoreCase(id.name()) && !id.admin()) {
            return Response.json(403, Json.map("error", "you can only create links for yourself"));
        }
        if (kind.equals("cert") && api.server.directory.user(user) == null) {
            return Response.json(404, Json.map("error", "no such user"));
        }
        if (!org.jtak.util.Hosts.isDnsName(host)) {
            return Response.json(400, Json.map("error", org.jtak.util.Hosts.INVALID_DNS));
        }
        if (minutes <= 0 || minutes > 7 * 24 * 60) {
            minutes = 30;
        }
        Instant expires = Instant.now().plus(Duration.ofMinutes(minutes));
        links.values().removeIf(l -> l.expires.isBefore(Instant.now()));
        String token = org.jtak.auth.Accounts.secret(24);
        links.put(token, new Link(kind, user, host, expires));
        String url = plain || c.enrollPort <= 0 ? "http://" + host + ":" + c.httpPort + "/dl/" + token
                : "https://" + host + ":" + c.enrollPort + "/dl/" + token;
        return Response.json(Json.map("url", url, "qr", org.jtak.util.Qr.encode(url).svg(), "expires", expires.toString()));
    }

    private Response packageDownload(Request q) throws Exception {
        Identity id = Api.who(q);
        String kind = q.query("type", "cert");
        String user = q.query("user", "").isBlank() ? id.name() : q.query("user").strip();
        String host = q.query("host", "").isBlank() ? api.hostOf(q) : q.query("host").strip();
        if (!List.of("tcp", "enroll", "cert").contains(kind)) {
            return Response.json(400, Json.map("error", "type must be tcp, enroll or cert"));
        }
        if (!kind.equals("tcp") && !user.equalsIgnoreCase(id.name()) && !id.admin()) {
            return Response.json(403, Json.map("error", "you can only download your own connection package"));
        }
        if (kind.equals("cert") && api.server.directory.user(user) == null) {
            return Response.json(404, Json.map("error", "no such user"));
        }
        if (!org.jtak.util.Hosts.isDnsName(host)) {
            return Response.json(400, Json.map("error", org.jtak.util.Hosts.INVALID_DNS));
        }
        LOG.info("connection package " + kind + " for " + user + " downloaded by " + id.name() + " from " + q.remote);
        return buildPackage(kind, user, host);
    }

    private Response downloadByLink(Request q) throws Exception {
        // Link previews and download managers ask with HEAD first, which must not use the link up.
        boolean onlyAsking = q.method.equals("HEAD");
        Link l = onlyAsking ? links.get(q.param("token")) : links.remove(q.param("token"));
        if (l == null || l.expires.isBefore(Instant.now())) {
            return Response.text(404, "this download link has expired or was already used");
        }
        if (onlyAsking) {
            return Response.empty(200);
        }
        LOG.info("connection package for " + l.user + " downloaded by link from " + q.remote);
        return buildPackage(l.kind, l.user, l.host);
    }

    private Response putConfig(Request q) throws Exception {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        Config c = Config.load(api.server.dataDir.resolve("config.json"));
        Map<String, Object> certs = Json.obj(m, "certificates");
        if (!certs.containsKey("password")) {
            certs.put("password", c.certPassword);
            m.put("certificates", certs);
        }
        Map<String, Object> ldap = Json.obj(Json.obj(m, "auth"), "ldap");
        if (!ldap.containsKey("bindPassword") && m.containsKey("auth")) {
            ldap.put("bindPassword", c.ldapBindPassword);
            Json.obj(m, "auth").put("ldap", ldap);
        }
        if (m.get("oauth") instanceof Map<?, ?> && !Json.obj(m, "oauth").containsKey("clientSecret")
                && c.oauth.containsKey("clientSecret")) {
            Json.obj(m, "oauth").put("clientSecret", c.oauth.get("clientSecret"));
        }
        if (m.get("cloudwatch") instanceof Map<?, ?> && !Json.obj(m, "cloudwatch").containsKey("secretAccessKey")
                && c.cloudwatch.containsKey("secretAccessKey")) {
            Json.obj(m, "cloudwatch").put("secretAccessKey", c.cloudwatch.get("secretAccessKey"));
        }
        if (m.get("cluster") instanceof Map<?, ?> && !Json.obj(m, "cluster").containsKey("secret")
                && c.cluster.containsKey("secret")) {
            Json.obj(m, "cluster").put("secret", c.cluster.get("secret"));
        }
        if (m.get("telegram") instanceof Map<?, ?> && !Json.obj(m, "telegram").containsKey("token")
                && c.telegram.containsKey("token")) {
            Json.obj(m, "telegram").put("token", c.telegram.get("token"));
        }
        c.apply(m);
        api.server.updateConfig(c);
        return Response.json(Json.map("saved", true, "restartNeeded", true));
    }

    /** The size of each record store and data folder, for the database page. */
    private Map<String, Object> storage() throws java.io.IOException {
        java.nio.file.Path dir = api.server.dataDir;
        java.nio.file.Path db = dir.resolve("db");
        List<Map<String, Object>> stores = new ArrayList<>();
        if (java.nio.file.Files.isDirectory(db)) {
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
        }
        List<Map<String, Object>> folders = new ArrayList<>();
        if (java.nio.file.Files.isDirectory(dir)) {
            try (var s = java.nio.file.Files.list(dir)) {
                for (java.nio.file.Path f : s.sorted().toList()) {
                    if (java.nio.file.Files.isDirectory(f) && !java.nio.file.Files.isSymbolicLink(f)) {
                        long[] t = folderSize(f);
                        folders.add(Json.map("name", f.getFileName().toString(), "bytes", t[0], "files", t[1]));
                    }
                }
            }
        }
        java.nio.file.FileStore fs = java.nio.file.Files.getFileStore(dir);
        return Json.map("dataDir", dir.toAbsolutePath().toString(), "stores", stores, "folders", folders,
                "cotEvents", api.server.history.latestAll().size(), "diskFree", fs.getUsableSpace(), "diskTotal", fs.getTotalSpace());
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
        if (java.nio.file.Files.isDirectory(db)) {
            try (var s = java.nio.file.Files.list(db)) {
                for (java.nio.file.Path f : s.toList()) {
                    String name = f.getFileName().toString();
                    org.jtak.store.Collection c = name.endsWith(".jsonl") ? org.jtak.store.Collection.find(db, name) : null;
                    if (c != null) {
                        c.compact();
                        n++;
                    }
                }
            }
        }
        return n;
    }
}
