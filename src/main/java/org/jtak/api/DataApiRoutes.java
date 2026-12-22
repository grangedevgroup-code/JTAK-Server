package org.jtak.api;

import org.jtak.auth.Directory;
import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.core.Message;
import org.jtak.cot.CotEvent;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.store.History;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.jtak.api.Api.ADMIN;
import static org.jtak.api.Api.SIGNED_IN;

/** The REST API that scripts and dashboards use for map objects, history, users, certificates and files. */
final class DataApiRoutes {
    private static final int MAX_QUERY_ROWS = 100_000;
    private static final int MAX_TRACK_POINTS = 200_000;
    private static final double MAX_COURSE_DEGREES = 360;
    private static final double MAX_SPEED_MPS = 100_000;
    private static final int MAX_KML_POINTS = 100_000;

    // A WebP file is a 12-byte RIFF header naming the WEBP format.
    private static final int RIFF_HEADER_BYTES = 12;
    private final Api api;

    DataApiRoutes(Api api) {
        this.api = api;
    }

    void register(Router r) {
        r.add("GET", "/api/cot/latest", SIGNED_IN, this::latest);
        r.add("GET", "/api/cot/history", SIGNED_IN, this::history);
        r.add("POST", "/api/cot", SIGNED_IN, this::post);
        r.add("DELETE", "/api/cot/{uid}", SIGNED_IN, this::delete);
        r.add("GET", "/api/cot/{uid}/image", SIGNED_IN, this::image);
        r.add("GET", "/api/tracks", SIGNED_IN, this::tracks);
        r.add("GET", "/api/kml", SIGNED_IN, this::kml);
        r.add("GET", "/api/repeated", ADMIN, q -> Response.json(withoutXml(api.server.repeated.list())));
        r.add("POST", "/api/repeated/{uid}", ADMIN, this::repeat);
        r.add("DELETE", "/api/repeated/{uid}", ADMIN, q -> api.server.repeated.remove(q.param("uid")) ? Response.empty(204)
                : Response.json(404, Json.map("error", "that object is not being repeated")));
        r.add("GET", "/api/users/{name}", ADMIN, this::user);
        r.add("PUT", "/api/users/{name}", ADMIN, this::updateUser);
        r.add("POST", "/api/users/{name}/revoke", ADMIN, this::revokeUser);
        r.add("POST", "/api/certs/{serial}/revoke", ADMIN, this::revokeCert);
        r.add("GET", "/api/certs/revocation", ADMIN, this::revocation);
        r.add("POST", "/api/certs/server/renew", ADMIN, q -> {
            Map<String, Object> out = new LinkedHashMap<>(api.server.renewServerCert());
            out.put("ok", true);
            return Response.json(out);
        });
        r.add("POST", "/api/files", SIGNED_IN, this::upload);
        r.add("PUT", "/api/files/{uid}", SIGNED_IN, this::updateFile);
        r.add("POST", "/api/files/{uid}/share", SIGNED_IN, this::share);
        r.add("GET", "/api/files/{uid}/download", SIGNED_IN, this::download);
    }

    private static List<Map<String, Object>> withoutXml(List<Map<String, Object>> list) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> m : list) {
            Map<String, Object> c = new LinkedHashMap<>(m);
            c.remove("xml");
            out.add(c);
        }
        return out;
    }

    // Map objects and history.

    static Map<String, Object> view(CotEvent e, boolean withXml) {
        Map<String, Object> v = Json.map("uid", e.uid, "type", e.type, "callsign", e.callsign(), "lat", e.lat, "lon", e.lon,
                "hae", e.hae, "time", e.time.toString(), "stale", e.stale.toString());
        Xml track = e.detail.child("track");
        if (track != null) {
            number(v, "course", track.attr("course"), 0, 360);
            number(v, "speed", track.attr("speed"), 0, 1e5);
        }
        if (!e.groupName().isEmpty()) {
            v.put("team", e.groupName());
        }
        Xml remarks = e.detail.child("remarks");
        if (remarks != null && !remarks.text.isBlank()) {
            v.put("remarks", remarks.text.strip());
        }
        for (Xml l : e.detail.all("link")) {
            if ("p-p".equals(l.attr("relation")) && !l.attr("uid").isEmpty() && !l.attr("uid").equals(e.uid)) {
                v.put("parent", l.attr("uid"));
                break;
            }
        }
        if (imageOf(e) != null) {
            v.put("image", true);
        }
        if (withXml) {
            v.put("xml", e.toXmlString());
        }
        return v;
    }

    private static void number(Map<String, Object> v, String key, String raw, double min, double max) {
        try {
            double d = Double.parseDouble(raw.strip());
            if (d >= min && d <= max) {
                v.put(key, d);
            }
        } catch (NumberFormatException e) {
            v.remove(key);
        }
    }

    private Response latest(Request q) {
        Identity id = Api.who(q);
        String prefix = q.query("type", "");
        String uid = q.query("uid", "");
        boolean xml = bool(q, "xml");
        List<Map<String, Object>> out = new ArrayList<>();
        for (History.Entry h : api.server.history.latestAll()) {
            CotEvent e = h.event();
            if (!Api.visible(id, List.copyOf(h.groups()), null) || !e.type.startsWith(prefix)
                    || !uid.isEmpty() && !uid.equals(e.uid)) {
                continue;
            }
            out.add(view(e, xml));
        }
        return Response.json(out);
    }

    private static boolean bool(Request q, String k) {
        String v = q.query(k, "");
        return v.equals("1") || v.equalsIgnoreCase("true");
    }

    /** The start and end of a time window from secago, start and end parameters. */
    private static Instant[] window(Request q, Duration fallback) {
        Instant end = Instant.now();
        Instant start = end.minus(fallback);
        long ago = MartiRoutes.parseLong(q.query("secago"), 0);
        if (ago > 0) {
            start = end.minusSeconds(ago);
        }
        Instant s = q.query("start", "").isBlank() ? null : CotEvent.time(q.query("start").strip());
        Instant e = q.query("end", "").isBlank() ? null : CotEvent.time(q.query("end").strip());
        return new Instant[] {s != null ? s : start, e != null ? e : end};
    }

    private Response history(Request q) throws IOException {
        Identity id = Api.who(q);
        Instant[] w = window(q, Duration.ofDays(1));
        long limit = MartiRoutes.parseLong(q.query("limit"), 1000);
        if (limit <= 0 || limit > MAX_QUERY_ROWS) {
            limit = 1000;
        }
        String uid = q.query("uid", "");
        String type = q.query("type", "");
        List<History.Entry> hits = api.server.history.search(w[0], w[1],
                rec -> (uid.isEmpty() || uid.equals(Json.str(rec, "uid", "")))
                        && Json.str(rec, "type", "").startsWith(type)
                        && Api.visible(id, Json.strings(rec, "groups"), null), (int) limit);
        if ("xml".equals(q.query("format", ""))) {
            StringBuilder b = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><events>");
            for (History.Entry h : hits) {
                b.append(h.event().toXmlString().replaceFirst("^<\\?xml[^>]*\\?>", ""));
            }
            return Response.xml(b.append("</events>").toString());
        }
        boolean xml = bool(q, "xml");
        List<Map<String, Object>> out = new ArrayList<>();
        for (History.Entry h : hits) {
            out.add(view(h.event(), xml));
        }
        return Response.json(out);
    }

    private Response post(Request q) throws IOException {
        Identity id = Api.who(q);
        String raw = new String(q.body(api.config().maxMessageBytes), StandardCharsets.UTF_8);
        boolean everyone = id.admin() && "all".equals(q.query("groups", ""));
        Set<String> groups = new LinkedHashSet<>(api.writeGroups(id));
        List<String> asked = splitList(q.query("groups", ""));
        if (!asked.isEmpty() && !everyone) {
            for (String g : asked) {
                if (!id.admin() && !id.inGroups().contains(g)) {
                    return Response.json(403, Json.map("error", "you are not in group " + g));
                }
            }
            groups = new LinkedHashSet<>(asked);
        }
        String feed = q.query("feed", "").strip();
        if (!feed.isEmpty() && !id.admin()) {
            return Response.json(403, Json.map("error", "only administrators and plugins can publish into a data feed"));
        }
        List<String> uids = new ArrayList<>();
        for (String xml : events(raw)) {
            CotEvent e;
            try {
                e = CotEvent.parse(xml);
            } catch (RuntimeException ex) {
                // An event that does not parse is skipped and the rest of the batch is kept.
                continue;
            }
            Message m = new Message(e, null, groups);
            m.everyone = everyone;
            m.feed = feed;
            api.server.broker.publish(m);
            uids.add(e.uid);
        }
        if (uids.isEmpty()) {
            return Response.json(400, Json.map("error", "no valid CoT events in the request body"));
        }
        return Response.json(Json.map("published", uids.size(), "uids", uids));
    }

    /** Splits a body holding one or more CoT events into their XML. */
    static List<String> events(String raw) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while (true) {
            int start = raw.indexOf("<event", i);
            if (start < 0) {
                break;
            }
            int end = raw.indexOf("</event>", start);
            int selfClose = raw.indexOf("/>", start);
            int open = raw.indexOf('>', start);
            if (open > 0 && selfClose == open - 1 && (end < 0 || selfClose < end)) {
                out.add(raw.substring(start, open + 1));
                i = open + 1;
                continue;
            }
            if (end < 0) {
                break;
            }
            out.add(raw.substring(start, end + 8));
            i = end + 8;
        }
        return out;
    }

    private static List<String> splitList(String v) {
        List<String> out = new ArrayList<>();
        for (String p : v.split(",")) {
            if (!p.isBlank()) {
                out.add(p.strip());
            }
        }
        return out;
    }

    private Response delete(Request q) {
        Identity id = Api.who(q);
        String uid = q.param("uid");
        History.Entry last = api.server.history.latest(uid);
        String type = last == null ? "a-u-G" : last.event().type;
        CotEvent e = CotEvent.create(CotEvent.newUid(), "t-x-d-d", CotEvent.CONTROL_STALE_SECONDS);
        e.detail.add("link").attr("uid", uid).attr("relation", "none").attr("type", type);
        e.detail.add("__forcedelete");
        Message m = new Message(e, null, new LinkedHashSet<>(api.writeGroups(id)));
        m.everyone = id.admin();
        m.noCache = true;
        api.server.broker.publish(m);
        return Response.json(Json.map("ok", true));
    }

    /** The decoded image an object carries, or null when it has none. */
    static byte[] imageOf(CotEvent e) {
        Xml n = e.detail.child("image");
        if (n == null || n.text == null || n.text.isBlank()) {
            return null;
        }
        try {
            byte[] data = Base64.getMimeDecoder().decode(n.text.strip());
            return mime(data) == null ? null : data;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    static String mime(byte[] d) {
        if (d.length > 3 && (d[0] & 0xff) == 0xff && (d[1] & 0xff) == 0xd8) {
            return "image/jpeg";
        }
        if (d.length > 8 && (d[0] & 0xff) == 0x89 && d[1] == 'P' && d[2] == 'N' && d[3] == 'G') {
            return "image/png";
        }
        if (d.length > 6 && d[0] == 'G' && d[1] == 'I' && d[2] == 'F') {
            return "image/gif";
        }
        if (d.length > RIFF_HEADER_BYTES
                && d[0] == 'R'
                && d[1] == 'I'
                && d[2] == 'F'
                && d[3] == 'F'
                && d[8] == 'W'
                && d[9] == 'E') {
            return "image/webp";
        }
        return null;
    }

    private Response image(Request q) {
        History.Entry h = api.server.history.latest(q.param("uid"));
        byte[] data = h == null || !Api.visible(Api.who(q), List.copyOf(h.groups()), null) ? null : imageOf(h.event());
        if (data == null) {
            return Response.json(404, Json.map("error", "no image for that object"));
        }
        return Response.bytes(200, mime(data), data).header("Content-Security-Policy", "sandbox")
                .header("X-Content-Type-Options", "nosniff").header("Cache-Control", "private, max-age=60");
    }

    private Response tracks(Request q) throws IOException {
        Identity id = Api.who(q);
        long minutes = MartiRoutes.parseLong(q.query("minutes"), 60);
        if (minutes <= 0) {
            minutes = 60;
        }
        Instant to = Instant.now();
        Instant from = to.minus(Duration.ofMinutes(minutes));
        List<String> uids = splitList(q.query("uid", ""));
        if (uids.isEmpty()) {
            for (History.Entry shown : api.server.history.latestAll()) {
                uids.add(shown.event().uid);
            }
        }
        Set<String> want = new LinkedHashSet<>(uids);
        List<History.Entry> hits =
                api.server.history.search(
                        from,
                        to,
                        rec ->
                                want.contains(Json.str(rec, "uid", ""))
                                        && Api.visible(id, Json.strings(rec, "groups"), null),
                        MAX_TRACK_POINTS);
        Map<String, String> callsigns = new HashMap<>();
        Map<String, List<Map<String, Object>>> points = new LinkedHashMap<>();
        for (History.Entry h : hits) {
            CotEvent e = h.event();
            if (!org.jtak.util.Geo.isOnGlobe(e.lat, e.lon)) {
                continue;
            }
            if (!e.callsign().isEmpty()) {
                callsigns.put(e.uid, e.callsign());
            }
            points.computeIfAbsent(e.uid, uid -> new ArrayList<>()).add(trackPoint(e));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        points.forEach((uid, track) -> out.put(uid, Json.map("callsign", callsigns.getOrDefault(uid, ""), "points", track)));
        return Response.json(out);
    }

    private static Map<String, Object> trackPoint(CotEvent e) {
        Map<String, Object> point = Json.map("lat", e.lat, "lon", e.lon, "hae", e.hae, "time", e.time.toString());
        Xml track = e.detail.child("track");
        if (track != null) {
            number(point, "course", track.attr("course"), 0, MAX_COURSE_DEGREES);
            number(point, "speed", track.attr("speed"), 0, MAX_SPEED_MPS);
        }
        return point;
    }

    private Response kml(Request q) throws IOException {
        Identity id = Api.who(q);
        Instant[] w = window(q, Duration.ofDays(1));
        List<String> uids = splitList(q.query("uid", ""));
        List<History.Entry> hits = api.server.history.search(w[0], w[1],
                rec -> (uids.isEmpty() || uids.contains(Json.str(rec, "uid", "")))
                        && Api.visible(id, Json.strings(rec, "groups"), null), MAX_KML_POINTS);
        return Response.bytes(200, "application/vnd.google-earth.kml+xml",
                OpsRoutes.tracksKml(hits).getBytes(StandardCharsets.UTF_8)).attachment("tracks.kml");
    }

    private Response repeat(Request q) {
        Message m = api.server.broker.latest(q.param("uid"));
        if (m == null) {
            History.Entry h = api.server.history.latest(q.param("uid"));
            if (h != null && h.event().stale.isAfter(Instant.now())) {
                m = new Message(h.event(), null, h.groups());
                m.everyone = h.groups().isEmpty();
            }
        }
        if (m == null) {
            return Response.json(404, Json.map("error", "no current object with that UID; it must be on the map to repeat it"));
        }
        Map<String, Object> rec = new LinkedHashMap<>(api.server.repeated.add(m, Api.who(q).name()));
        rec.remove("xml");
        return Response.json(rec);
    }

    // Users and certificates.

    private Map<String, Object> userJson(Directory.User u) {
        Map<String, Object> m = u.toJson(false);
        org.jtak.auth.Accounts.Account a = api.server.accounts.get(u.name());
        m.put("email", a.email());
        m.put("pending", a.pending());
        m.put("twoFactor", a.twoFactor());
        m.put("in", u.inGroups());
        m.put("out", u.outGroups());
        return m;
    }

    private Response user(Request q) {
        Directory.User u = api.server.directory.user(q.param("name"));
        return u == null ? Response.json(404, Json.map("error", "no such user")) : Response.json(userJson(u));
    }

    private Response updateUser(Request q) throws IOException {
        String name = q.param("name");
        Directory.User u = api.server.directory.user(name);
        if (u == null) {
            return Response.json(404, Json.map("error", "no such user"));
        }
        Map<String, Object> b = Json.parseObject(q.bodyText());
        boolean admin = b.containsKey("admin") ? Json.bool(b, "admin", u.admin()) : u.admin();
        if (!admin && u.admin() && name.equalsIgnoreCase(Api.who(q).name())) {
            return Response.json(400, Json.map("error", "you cannot remove your own administrator access"));
        }
        List<String> groups = Json.strings(b, "groups");
        List<String> in = groupList(b, "in", "inGroups", groups, u.inGroups());
        List<String> out = groupList(b, "out", "outGroups", groups, u.outGroups());
        try {
            api.server.directory.putUser(name, Json.str(b, "password", ""), admin, in, out);
        } catch (IllegalArgumentException e) {
            return Response.json(400, Json.map("error", e.getMessage()));
        }
        if (b.containsKey("disabled")) {
            api.server.directory.setDisabled(name, Json.bool(b, "disabled", false));
        }
        return Response.json(userJson(api.server.directory.user(name)));
    }

    private Response revokeUser(Request q) {
        String name = q.param("name");
        int n = 0;
        for (Map<String, Object> c : api.server.directory.certificates()) {
            if (name.equalsIgnoreCase(Json.str(c, "user", "")) && !Json.bool(c, "revoked", false)
                    && api.server.directory.revoke(Json.str(c, "serial", ""))) {
                n++;
            }
        }
        for (Client c : api.server.broker.clients()) {
            if (name.equalsIgnoreCase(c.identity().name()) && !c.certSerial.isEmpty()) {
                c.close();
            }
        }
        return Response.json(Json.map("ok", true, "revoked", n));
    }

    private Response revokeCert(Request q) {
        String serial = q.param("serial").toLowerCase(java.util.Locale.ROOT);
        if (!api.server.directory.revoke(serial)) {
            return Response.json(404, Json.map("error", "no such certificate"));
        }
        for (Client c : api.server.broker.clients()) {
            if (c.certSerial.equalsIgnoreCase(serial)) {
                c.close();
            }
        }
        return Response.json(Json.map("ok", true));
    }

    private Response revocation(Request q) {
        List<Map<String, Object>> revoked = new ArrayList<>();
        for (Map<String, Object> c : api.server.directory.certificates()) {
            if (Json.bool(c, "revoked", false)) {
                revoked.add(Json.map("serial", Json.str(c, "serial", ""), "user", Json.str(c, "user", ""),
                        "revokedAt", Json.str(c, "revokedAt", "")));
            }
        }
        return Response.json(Json.map("crlFiles", List.of(), "ocsp", false, "ocspResponder", "", "strict", true,
                "crls", List.of(), "revoked", revoked));
    }

    // Files.

    private Response upload(Request q) throws IOException {
        Identity id = Api.who(q);
        List<String> groups = splitList(q.query("groups", ""));
        if (groups.isEmpty()) {
            groups = api.writeGroups(id);
        } else if (!id.admin()) {
            for (String g : groups) {
                if (!id.inGroups().contains(g)) {
                    return Response.json(403, Json.map("error", "you are not in group " + g));
                }
            }
        }
        List<String> keywords = new ArrayList<>(splitList(q.query("keywords", "")));
        Map<String, Object> def = Json.map("name", q.query("name", ""), "keywords", keywords,
                "tool", q.query("tool", "").isBlank() ? "public" : q.query("tool"), "submitter", id.name(),
                "creatorUid", "", "groups", new ArrayList<>(groups), "uid", CotEvent.newUid());
        Map<String, Object> rec = SyncRoutes.store(api.server.files, q, def);
        if (Json.str(rec, "name", "").toLowerCase(java.util.Locale.ROOT).endsWith(".zip")) {
            Map<String, Object> upd = new LinkedHashMap<>(rec);
            List<String> kw = new ArrayList<>(Json.strings(upd, "keywords"));
            if (!kw.contains("missionpackage")) {
                kw.add("missionpackage");
            }
            upd.put("keywords", kw);
            if ("application/octet-stream".equals(Json.str(upd, "mimeType", ""))) {
                upd.put("mimeType", "application/x-zip-compressed");
            }
            api.server.files.update(Json.str(rec, "uid", ""), upd);
            rec = api.server.files.get(Json.str(rec, "uid", ""));
        }
        return Response.json(rec);
    }

    private Response updateFile(Request q) throws IOException {
        Identity id = Api.who(q);
        Map<String, Object> rec = api.server.files.get(q.param("uid"));
        if (rec == null || !Api.mayChangeFile(id, rec)) {
            return Response.json(404, Json.map("error", "file not found"));
        }
        Map<String, Object> b = Json.parseObject(q.bodyText());
        Map<String, Object> upd = new LinkedHashMap<>(rec);
        if (!Json.str(b, "name", "").isBlank()) {
            upd.put("name", SyncRoutes.safeName(Json.str(b, "name", "")));
        }
        if (b.containsKey("tool")) {
            upd.put("tool", Json.str(b, "tool", ""));
        }
        if (b.containsKey("keywords")) {
            upd.put("keywords", Json.strings(b, "keywords"));
        }
        if (b.containsKey("groups")) {
            List<String> groups = Json.strings(b, "groups");
            if (!id.admin() && !groups.stream().allMatch(id.inGroups()::contains)) {
                return Response.json(403, Json.map("error", "you can only share files with your own groups"));
            }
            upd.put("groups", groups);
        }
        if (b.containsKey("expiration")) {
            upd.put("expiration", Json.num(b, "expiration", -1));
        }
        api.server.files.update(Json.str(rec, "uid", ""), upd);
        return Response.json(api.server.files.get(Json.str(rec, "uid", "")));
    }

    private Response share(Request q) throws IOException {
        Identity id = Api.who(q);
        Map<String, Object> rec = api.server.files.get(q.param("uid"));
        if (rec == null || !Api.visible(id, Json.strings(rec, "groups"), Json.str(rec, "submitter", ""))) {
            return Response.json(404, Json.map("error", "file not found"));
        }
        String text = q.bodyText();
        Map<String, Object> b = text.isBlank() ? Map.of() : Json.parseObject(text);
        String host = Json.str(b, "host", "");
        if (!org.jtak.util.Hosts.isNameOrAddress(host)) {
            host = api.server.publicHost();
        }
        host = org.jtak.util.Hosts.forUrl(host);
        String name = Json.str(rec, "name", "");
        String url = "https://" + host + ":" + api.config().httpsPort + "/Marti/sync/content?hash=" + Json.str(rec, "uid", "");
        CotEvent e = CotEvent.create(CotEvent.newUid(), "b-f-t-r", CotEvent.FILE_SHARE_STALE_SECONDS);
        e.how = "h-e";
        int dot = name.lastIndexOf('.');
        e.detail.add("fileshare").attr("filename", name).attr("senderUrl", url)
                .attr("sizeInBytes", Long.toString(Json.num(rec, "size", 0))).attr("sha256", Json.str(rec, "hash", ""))
                .attr("senderUid", "JTAK-" + api.config().nodeId).attr("senderCallsign", api.config().name)
                .attr("name", dot > 0 ? name.substring(0, dot) : name);
        e.detail.add("ackrequest").attr("uid", CotEvent.newUid()).attr("ackrequested", "true").attr("tag", name);
        List<String> to = Json.strings(b, "to");
        if (!to.isEmpty()) {
            Xml marti = e.detail.add("marti");
            for (String t : to) {
                if (api.server.broker.byUid(t) != null) {
                    marti.add("dest").attr("uid", t);
                } else if (!t.isBlank()) {
                    marti.add("dest").attr("callsign", t);
                }
            }
        }
        List<String> groups = Json.strings(rec, "groups");
        Message m = new Message(e, null, new LinkedHashSet<>(groups));
        m.everyone = groups.isEmpty();
        m.noCache = true;
        api.server.broker.publish(m);
        return Response.json(Json.map("ok", true, "url", url));
    }

    private Response download(Request q) {
        Map<String, Object> rec = api.server.files.get(q.param("uid"));
        String hash = rec == null ? "" : Json.str(rec, "hash", "");
        if (rec == null || !api.server.files.exists(hash)
                || !Api.visible(Api.who(q), Json.strings(rec, "groups"), Json.str(rec, "submitter", ""))) {
            return Response.json(404, Json.map("error", "file not found"));
        }
        String mime = Json.str(rec, "mimeType", "");
        return Response.file(api.server.files.blob(hash), mime.isEmpty() ? "application/octet-stream" : mime)
                .attachment(Json.str(rec, "name", hash));
    }

    // The groups under the short or long key, else the shared groups list, else the user's current groups.
    private static List<String> groupList(Map<String, Object> b, String key, String longKey, List<String> groups,
                                          List<String> current) {
        if (b.containsKey(key)) {
            return Json.strings(b, key);
        }
        if (b.containsKey(longKey)) {
            return Json.strings(b, longKey);
        }
        if (!groups.isEmpty()) {
            return groups;
        }
        return current;
    }
}
