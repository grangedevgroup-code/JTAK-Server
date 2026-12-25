package org.jtak.api;

import org.jtak.auth.Directory;
import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.core.Missions;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.store.Collection;
import org.jtak.util.Json;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.jtak.api.Api.ADMIN;
import static org.jtak.api.Api.USER;

/** The official certificate admin, file user account, property, token and subscription APIs. */
final class AccountRoutes {
    private static final int MAX_KEY_CHARS = 256;
    private static final Logger LOG = Logger.getLogger(AccountRoutes.class.getName());
    private static final String CERT_TYPE = "com.bbn.marti.remote.groups.Certificate";

    private final Api api;
    private final Collection properties;

    AccountRoutes(Api api) {
        this.api = api;
        try {
            this.properties = api.server.store("properties.jsonl");
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    void register(Router r) {
        r.add("GET", "/Marti/api/certadmin/cert", ADMIN, this::certList);
        r.add("GET", "/Marti/api/certadmin/cert/active", ADMIN, q -> certs(c -> !revoked(c) && !expired(c) && !replaced(c)));
        r.add("GET", "/Marti/api/certadmin/cert/revoked", ADMIN, q -> certs(this::revoked));
        r.add("GET", "/Marti/api/certadmin/cert/expired", ADMIN, q -> certs(this::expired));
        r.add("GET", "/Marti/api/certadmin/cert/replaced", ADMIN, q -> certs(this::replaced));
        r.add("GET", "/Marti/api/certadmin/cert/{hash}", ADMIN, this::certOne);
        r.add("GET", "/Marti/api/certadmin/cert/{hash}/download", ADMIN, q -> download(List.of(q.param("hash"))));
        r.add("GET", "/Marti/api/certadmin/cert/download/{ids}", ADMIN, q -> download(List.of(q.param("ids").split(","))));
        r.add("DELETE", "/Marti/api/certadmin/cert/{hash}", ADMIN, q -> revoke(List.of(q.param("hash")), false));
        r.add("DELETE", "/Marti/api/certadmin/cert/revoke/{ids}", ADMIN, q -> revoke(List.of(q.param("ids").split(",")), false));
        r.add("DELETE", "/Marti/api/certadmin/cert/delete/{ids}", ADMIN, q -> revoke(List.of(q.param("ids").split(",")), true));

        for (String base : List.of("/user-management/api", "/Marti/api/user-management/api")) {
            r.add("GET", base + "/list-users", ADMIN, q -> listUsers());
            r.add("GET", base + "/list-groupnames", ADMIN, q -> Response.json(api.server.directory.groupNames()));
            r.add("GET", base + "/users-in-group/{group}", ADMIN, this::usersInGroup);
            r.add("GET", base + "/get-groups-for-user/{username}", ADMIN, this::groupsForUser);
            r.add("POST", base + "/new-user", ADMIN, this::newUser);
            r.add("POST", base + "/new-users", ADMIN, this::newUsers);
            r.add("PUT", base + "/update-groups", ADMIN, this::updateGroups);
            r.add("PUT", base + "/update-group-users", ADMIN, this::updateGroupUsers);
            r.add("PUT", base + "/change-user-password", ADMIN, this::changePassword);
            r.add("DELETE", base + "/delete-user/{username}", ADMIN, this::deleteUser);
        }

        r.add("GET", "/Marti/api/properties/uids", USER, q -> Response.apiResult("String", propertyUids()));
        r.add("GET", "/Marti/api/properties/{uid}/all", USER, q -> Response.apiResult("Map", propsOf(q.param("uid"))));
        r.add("DELETE", "/Marti/api/properties/{uid}/all", USER, this::clearAllProps);
        r.add("GET", "/Marti/api/properties/{uid}/{key}", USER, this::getProp);
        r.add("DELETE", "/Marti/api/properties/{uid}/{key}", USER, this::clearProp);
        r.add("PUT", "/Marti/api/properties/{uid}", USER, this::putProp);

        r.add("GET", "/Marti/api/token", ADMIN, this::tokens);
        r.add("DELETE", "/Marti/api/token/{token}", ADMIN, q -> revokeTokens(List.of(q.param("token"))));
        r.add("DELETE", "/Marti/api/token/revoke/{tokens}", ADMIN, q -> revokeTokens(List.of(q.param("tokens").split(","))));

        r.add("GET", "/Marti/api/subscriptions/all", USER, this::subscriptions);
        r.add("DELETE", "/Marti/api/subscriptions/delete/{uid}", ADMIN, this::dropSubscription);
        r.add("POST", "/Marti/api/subscriptions/incognito/{uid}", USER, this::incognito);
        r.add("GET", "/Marti/api/groups/update/{username}", ADMIN, this::groupsUpdated);
        r.add("POST", "/Marti/api/groups/update", ADMIN, q -> {
            for (String name : Json.strings(Json.map("u", Json.parse(q.bodyText())), "u")) {
                api.server.refreshUser(name);
            }
            return Response.apiResult("java.lang.Boolean", true);
        });
    }

    private boolean revoked(Map<String, Object> c) {
        return Json.bool(c, "revoked", false);
    }

    private boolean expired(Map<String, Object> c) {
        String e = Json.str(c, "expires", "");
        return !e.isEmpty() && Instant.parse(e).isBefore(Instant.now());
    }

    /** A certificate is replaced when the same user and device got a newer one later. */
    private boolean replaced(Map<String, Object> c) {
        String user = Json.str(c, "user", "");
        String uid = Json.str(c, "clientUid", "");
        String issued = Json.str(c, "issued", "");
        if (uid.isEmpty()) {
            return false;
        }
        for (Map<String, Object> o : api.server.directory.certificates()) {
            if (o != c && user.equalsIgnoreCase(Json.str(o, "user", "")) && uid.equals(Json.str(o, "clientUid", ""))
                    && Json.str(o, "issued", "").compareTo(issued) > 0) {
                return true;
            }
        }
        return false;
    }

    private Map<String, Object> certJson(Map<String, Object> c) {
        Map<String, Object> m = new LinkedHashMap<>();
        String serial = Json.str(c, "serial", "");
        m.put("id", certId(serial));
        m.put("creatorDn", Json.str(c, "issuer", ""));
        m.put("subjectDn", Json.str(c, "subject", ""));
        m.put("userDn", Json.str(c, "user", ""));
        m.put("hash", Json.str(c, "hash", ""));
        m.put("clientUid", Json.str(c, "clientUid", ""));
        m.put("issuanceDate", Json.str(c, "issued", ""));
        m.put("effectiveDate", Json.str(c, "issued", ""));
        m.put("expirationDate", Json.str(c, "expires", ""));
        m.put("token", "");
        m.put("serialNumber", serial);
        m.put("certificate", pem(c));
        if (revoked(c)) {
            m.put("revocationDate", Json.str(c, "revokedAt", ""));
        }
        return m;
    }

    /** A stable numeric id for a certificate, taken from the low bits of its serial number. */
    static long certId(String serial) {
        try {
            return new java.math.BigInteger(serial, 16).longValue() & Long.MAX_VALUE;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String pem(Map<String, Object> c) {
        String der = Json.str(c, "der", "");
        if (der.isEmpty()) {
            return "";
        }
        return "-----BEGIN CERTIFICATE-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(Base64.getDecoder().decode(der)) + "\n-----END CERTIFICATE-----\n";
    }

    private Response certs(java.util.function.Predicate<Map<String, Object>> keep) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> c : api.server.directory.certificates()) {
            if (keep.test(c)) {
                out.add(certJson(c));
            }
        }
        return Response.apiResult(CERT_TYPE, out);
    }

    private Response certList(Request q) {
        String user = q.query("username", "");
        return certs(c -> user.isEmpty() || user.equalsIgnoreCase(Json.str(c, "user", "")));
    }

    /** Finds certificates by hash, serial number or numeric id. */
    private List<Map<String, Object>> find(List<String> keys) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> c : api.server.directory.certificates()) {
            String serial = Json.str(c, "serial", "");
            for (String raw : keys) {
                String k = raw.strip();
                if (!k.isEmpty() && (k.equalsIgnoreCase(Json.str(c, "hash", "")) || k.equalsIgnoreCase(serial)
                        || k.equals(Long.toString(certId(serial))))) {
                    out.add(c);
                    break;
                }
            }
        }
        return out;
    }

    private Response certOne(Request q) {
        List<Map<String, Object>> found = find(List.of(q.param("hash")));
        return found.isEmpty() ? Response.text(404, "certificate not found") : Response.apiResult(CERT_TYPE, certJson(found.getFirst()));
    }

    private Response download(List<String> keys) throws IOException {
        List<Map<String, Object>> found = new ArrayList<>();
        for (Map<String, Object> c : find(keys)) {
            if (!pem(c).isEmpty()) {
                found.add(c);
            }
        }
        if (found.isEmpty()) {
            return Response.text(404, "certificate not found, or issued before certificates were kept");
        }
        if (found.size() == 1) {
            return Response.bytes(200, "application/x-pem-file", pem(found.getFirst()).getBytes(StandardCharsets.US_ASCII))
                    .header("Content-Disposition", "attachment; filename=\"" + safe(Json.str(found.getFirst(), "user", "cert")) + ".pem\"");
        }
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(buf)) {
            for (Map<String, Object> c : found) {
                zip.putNextEntry(new ZipEntry(safe(Json.str(c, "user", "cert")) + "-" + Json.str(c, "serial", "") + ".pem"));
                zip.write(pem(c).getBytes(StandardCharsets.US_ASCII));
                zip.closeEntry();
            }
        }
        return Response.bytes(200, "application/zip", buf.toByteArray())
                .header("Content-Disposition", "attachment; filename=\"certificates.zip\"");
    }

    private static String safe(String name) {
        return name.replaceAll("[^A-Za-z0-9._@-]", "_");
    }

    private Response revoke(List<String> keys, boolean delete) {
        List<Map<String, Object>> found = find(keys);
        if (found.isEmpty()) {
            return Response.text(404, "certificate not found");
        }
        for (Map<String, Object> c : found) {
            String serial = Json.str(c, "serial", "");
            if (delete) {
                api.server.directory.deleteCert(serial);
            } else {
                api.server.directory.revoke(serial);
            }
            for (Client cl : api.server.broker.clients()) {
                if (cl.certSerial.equalsIgnoreCase(serial)) {
                    cl.close();
                }
            }
            LOG.info("certificate " + serial + " of " + Json.str(c, "user", "") + (delete ? " deleted" : " revoked"));
        }
        return Response.empty(200);
    }

    private Response listUsers() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Directory.User u : api.server.directory.users()) {
            out.add(Json.map("username", u.name()));
        }
        out.sort(Comparator.comparing(m -> Json.str(m, "username", "")));
        return Response.json(out);
    }

    private Response usersInGroup(Request q) {
        String g = q.param("group");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Directory.User u : api.server.directory.users()) {
            if (u.inGroups().contains(g) || u.outGroups().contains(g)) {
                out.add(Json.map("username", u.name()));
            }
        }
        return Response.json(out);
    }

    /** Splits a user's groups into the official both, in-only and out-only lists. */
    static Map<String, Object> userModel(Directory.User u) {
        List<String> both = new ArrayList<>();
        List<String> in = new ArrayList<>();
        List<String> out = new ArrayList<>();
        for (String g : u.inGroups()) {
            (u.outGroups().contains(g) ? both : in).add(g);
        }
        for (String g : u.outGroups()) {
            if (!u.inGroups().contains(g)) {
                out.add(g);
            }
        }
        return Json.map("username", u.name(), "groupList", both, "groupListIN", in, "groupListOUT", out);
    }

    private Response groupsForUser(Request q) {
        Directory.User u = api.server.directory.user(q.param("username"));
        return u == null ? Response.text(404, "user not found") : Response.json(userModel(u));
    }

    private static List<String> union(List<String> a, List<String> b) {
        Set<String> s = new LinkedHashSet<>(a);
        s.addAll(b);
        return new ArrayList<>(s);
    }

    private Directory.User save(Map<String, Object> m, String password) {
        String name = Json.str(m, "username", "");
        Directory.User old = api.server.directory.user(name);
        List<String> both = Json.strings(m, "groupList");
        List<String> in = union(both, Json.strings(m, "groupListIN"));
        List<String> out = union(both, Json.strings(m, "groupListOUT"));
        return api.server.directory.putUser(name, password, old != null && old.admin(), in, out);
    }

    private Response newUser(Request q) throws IOException {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        try {
            save(m, Json.str(m, "password", ""));
        } catch (IllegalArgumentException e) {
            return Response.text(400, e.getMessage());
        }
        LOG.info(Api.who(q).name() + " saved user " + Json.str(m, "username", "") + " through the user management API");
        return Response.empty(200);
    }

    private Response newUsers(Request q) throws IOException {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        String expr = Json.str(m, "usernameExpression", "");
        long start = Json.num(m, "startN", 0);
        long end = Json.num(m, "endN", -1);
        if (!expr.contains("[N]")) {
            return Response.text(400, "usernameExpression must contain [N]");
        }
        if (end < start || end - start >= 1000) {
            return Response.text(400, "startN to endN must cover 1 to 1000 users");
        }
        List<Map<String, Object>> made = new ArrayList<>();
        for (long n = start; n <= end; n++) {
            String name = expr.replace("[N]", Long.toString(n));
            if (api.server.directory.user(name) != null) {
                continue;
            }
            String pw = org.jtak.Main.randomPassword();
            Map<String, Object> one = new LinkedHashMap<>(m);
            one.put("username", name);
            try {
                save(one, pw);
                made.add(Json.map("username", name, "password", pw));
            } catch (IllegalArgumentException e) {
                LOG.fine("skipped bulk user " + name + ": " + e.getMessage());
            }
        }
        if (made.isEmpty()) {
            return Response.text(400, "no new user was created; check that the names are valid and not already in use");
        }
        return Response.json(made);
    }

    private Response updateGroups(Request q) throws IOException {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        if (api.server.directory.user(Json.str(m, "username", "")) == null) {
            return Response.text(404, "user not found");
        }
        save(m, null);
        kickUser(Json.str(m, "username", ""));
        return Response.empty(200);
    }

    private Response changePassword(Request q) throws IOException {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        Directory.User u = api.server.directory.user(Json.str(m, "username", ""));
        if (u == null) {
            return Response.text(404, "user not found");
        }
        try {
            api.server.directory.putUser(u.name(), Json.str(m, "password", ""), u.admin(), u.inGroups(), u.outGroups());
        } catch (IllegalArgumentException e) {
            return Response.text(400, e.getMessage());
        }
        return Response.empty(200);
    }

    private Response deleteUser(Request q) {
        String name = q.param("username");
        if (name.equalsIgnoreCase(Api.who(q).name())) {
            return Response.text(400, "you cannot delete your own account");
        }
        if (!api.server.directory.deleteUser(name)) {
            return Response.text(404, "user not found");
        }
        kickUser(name);
        return Response.empty(200);
    }

    private void kickUser(String name) {
        for (Client c : api.server.broker.clients()) {
            if (c.identity() != null && c.identity().name().equalsIgnoreCase(name)) {
                c.close();
            }
        }
    }

    private List<String> propertyUids() {
        Set<String> out = new java.util.TreeSet<>();
        for (Map<String, Object> rec : properties.values()) {
            out.add(Json.str(rec, "uid", ""));
        }
        return new ArrayList<>(out);
    }

    private Map<String, Object> propsOf(String uid) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map<String, Object> rec : properties.values()) {
            if (uid.equals(Json.str(rec, "uid", ""))) {
                out.put(Json.str(rec, "key", ""), rec.get("values"));
            }
        }
        return out;
    }

    private static String propKey(String uid, String key) {
        return uid + "\u0000" + key;
    }

    private Response getProp(Request q) {
        Map<String, Object> rec = properties.get(propKey(q.param("uid"), q.param("key")));
        return rec == null ? Response.text(404, "no such property") : Response.apiResult("String", rec.get("values"));
    }

    private Response putProp(Request q) throws IOException {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        String key = Json.str(m, "key", "");
        if (key.isEmpty() || key.length() > MAX_KEY_CHARS) {
            return Response.text(400, "a property needs a key of 1 to 256 characters");
        }
        Object value = m.get("value");
        String uid = q.param("uid");
        Map<String, Object> rec = properties.get(propKey(uid, key));
        List<Object> values = new ArrayList<>();
        if (rec != null && rec.get("values") instanceof List<?> l) {
            values.addAll(l);
        }
        if (value instanceof List<?> l) {
            values.addAll(l);
        } else if (value != null) {
            values.add(value);
        }
        properties.put(propKey(uid, key), Json.map("uid", uid, "key", key, "values", values,
                "updated", Missions.iso(Instant.now())));
        return Response.empty(200);
    }

    private Response clearProp(Request q) {
        properties.delete(propKey(q.param("uid"), q.param("key")));
        return Response.empty(200);
    }

    private Response clearAllProps(Request q) {
        String uid = q.param("uid");
        for (Map<String, Object> rec : properties.values()) {
            if (uid.equals(Json.str(rec, "uid", ""))) {
                properties.delete(propKey(uid, Json.str(rec, "key", "")));
            }
        }
        return Response.empty(200);
    }

    private Response tokens(Request q) {
        boolean expired = "true".equalsIgnoreCase(q.query("expired", "false"));
        List<Map<String, Object>> out = new ArrayList<>();
        Instant now = Instant.now();
        for (Map<String, Object> t : api.server.tokens.list(null)) {
            String exp = Json.str(t, "expires", "");
            boolean isExpired = !exp.isEmpty() && Instant.parse(exp).isBefore(now);
            if (expired || !isExpired) {
                out.add(Json.map("token", Json.str(t, "id", ""), "username", Json.str(t, "user", ""),
                        "name", Json.str(t, "name", ""), "issuedAt", Json.str(t, "created", ""),
                        "expiresAt", exp, "scope", Json.str(t, "scope", "api"), "expired", isExpired));
            }
        }
        for (Map<String, Object> t : api.server.oauth.list()) {
            String exp = Json.str(t, "expires", "");
            boolean isExpired = !exp.isEmpty() && Instant.parse(exp).isBefore(now);
            if (expired || !isExpired) {
                out.add(Json.map("token", Json.str(t, "jti", ""), "username", Json.str(t, "user", ""),
                        "name", "OAuth " + Json.str(t, "use", ""), "issuedAt", Json.str(t, "issued", ""),
                        "expiresAt", exp, "scope", "oauth", "expired", isExpired));
            }
        }
        return Response.apiResult("TokenResult", out);
    }

    private Response revokeTokens(List<String> ids) {
        int n = 0;
        for (String id : ids) {
            Map<String, Object> token = api.server.tokens.get(id.strip());
            boolean deleted = api.server.tokens.delete(id.strip());
            if (deleted && token != null) {
                api.sockets.endTokenSignIns(Json.str(token, "user", ""));
            }
            boolean revoked = api.server.oauth.revoke(id.strip());
            if (deleted || revoked) {
                n++;
            }
        }
        return n == 0 ? Response.text(404, "no such token") : Response.empty(200);
    }

    private boolean visible(Identity id, Client c) {
        if (id.admin() || c.identity() == null) {
            return id.admin();
        }
        for (String g : c.identity().outGroups()) {
            if (id.inGroups().contains(g)) {
                return true;
            }
        }
        return false;
    }

    private Response subscriptions(Request q) {
        Identity id = Api.who(q);
        List<Map<String, Object>> out = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (Client c : api.server.broker.clients()) {
            if (!visible(id, c)) {
                continue;
            }
            long ago = now - c.lastSeen.toEpochMilli();
            out.add(Json.map("dn", "", "callsign", c.callsign, "clientUid", c.uid, "lastReportMillisecondsAgo", ago,
                    "takClient", !c.takv.isEmpty(), "lastReportDiffMillis", ago,
                    "username", c.identity() == null ? "" : c.identity().name(), "protocol", c.kind, "xpath", "",
                    "subscriptionUid", c.id, "team", c.team, "role", c.role, "takv", c.takv,
                    "groups", c.identity() == null ? List.of() : new ArrayList<>(c.identity().outGroups()),
                    "incognito", c.incognito, "handlerType", c.kind, "ipAddress", c.remote));
        }
        return Response.apiResult("SubscriptionInfo", out);
    }

    private Client byUidOrId(String uid) {
        Client c = api.server.broker.byUid(uid);
        return c != null ? c : api.server.broker.byId(uid);
    }

    private Response dropSubscription(Request q) {
        if (api.server.subscriptions.remove(q.param("uid"))) {
            return Response.empty(200);
        }
        Client c = byUidOrId(q.param("uid"));
        if (c == null) {
            return Response.text(404, "no such subscription");
        }
        c.close();
        return Response.empty(200);
    }

    private Response incognito(Request q) {
        Client c = byUidOrId(q.param("uid"));
        Identity id = Api.who(q);
        if (c == null) {
            return Response.text(404, "no such subscription");
        }
        if (!id.admin() && (c.identity() == null || !c.identity().name().equalsIgnoreCase(id.name()))) {
            return Response.text(403, "you may only change your own devices");
        }
        c.incognito = !c.incognito;
        return Response.empty(200);
    }

    /** Sets which users belong to one group, in both directions or only IN or OUT. */
    private Response updateGroupUsers(Request q) throws IOException {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        String group = Json.str(m, "groupname", "");
        if (!Directory.validGroup(group)) {
            return Response.text(400, "expected groupname and user lists");
        }
        List<String> both = Json.strings(m, "usersInGroup");
        List<String> ins = Json.strings(m, "usersInGroupIN");
        List<String> outs = Json.strings(m, "usersInGroupOUT");
        api.server.directory.ensureGroup(group);
        for (Directory.User u : api.server.directory.users()) {
            boolean wantIn = both.contains(u.name()) || ins.contains(u.name());
            boolean wantOut = both.contains(u.name()) || outs.contains(u.name());
            if (wantIn == u.inGroups().contains(group) && wantOut == u.outGroups().contains(group)) {
                continue;
            }
            List<String> in = new ArrayList<>(u.inGroups());
            List<String> out = new ArrayList<>(u.outGroups());
            in.remove(group);
            out.remove(group);
            if (wantIn) {
                in.add(group);
            }
            if (wantOut) {
                out.add(group);
            }
            api.server.directory.putUser(u.name(), "", u.admin(), in, out);
        }
        return Response.empty(200);
    }

    private Response groupsUpdated(Request q) {
        Directory.User u = api.server.directory.user(q.param("username"));
        if (u == null) {
            return Response.text(404, "user not found");
        }
        api.server.refreshUser(u.name());
        return Response.empty(200);
    }
}
