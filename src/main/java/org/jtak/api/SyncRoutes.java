package org.jtak.api;

import org.jtak.auth.Identity;
import org.jtak.core.Missions;
import org.jtak.cot.CotEvent;
import org.jtak.http.HttpException;
import org.jtak.http.Multipart;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.store.Files;
import org.jtak.util.Json;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLConnection;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.jtak.api.Api.USER;

/** Enterprise sync: data package and file upload, search, download and delete. */
final class SyncRoutes {
    private static final int MAX_FILE_NAME_CHARS = 200;
    private final Api api;

    SyncRoutes(Api api) {
        this.api = api;
    }

    void register(Router r) {
        r.add("POST", "/Marti/sync/missionupload", USER, this::missionUpload);
        r.add("PUT", "/Marti/sync/missionupload", USER, this::missionUpload);
        r.add("GET", "/Marti/sync/missionquery", USER, this::missionQuery);
        r.add("POST", "/Marti/sync/upload", USER, this::upload);
        r.add("PUT", "/Marti/sync/upload", USER, this::upload);
        r.add("GET", "/Marti/sync/content", USER, this::content);
        r.add("PUT", "/Marti/sync/content", USER, this::upload);
        r.add("POST", "/Marti/sync/content", USER, this::upload);
        r.add("GET", "/Marti/sync/search", USER, this::legacySearch);
        r.add("GET", "/Marti/sync/{hash}/metadata", USER, this::metadata);
        r.add("DELETE", "/Marti/sync/delete", USER, this::delete);
        r.add("GET", "/Marti/sync/delete", USER, this::delete);
        r.add("POST", "/Marti/sync/delete", USER, Api.formAsQuery(this::delete));
        r.add("POST", "/Marti/sync/search", USER, Api.formAsQuery(this::legacySearch));
        r.add("POST", "/Marti/sync/missionquery", USER, Api.formAsQuery(this::missionQuery));
        r.add("GET", "/Marti/api/sync/search", USER, this::apiSearch);
        r.add("GET", "/Marti/api/sync/metadata/{hash}/tool", USER, this::getTool);
        r.add("PUT", "/Marti/api/sync/metadata/{hash}/tool", USER, this::setTool);
        r.add("PUT", "/Marti/api/sync/metadata/{hash}/keywords", USER, this::setKeywords);
        r.add("PUT", "/Marti/api/sync/metadata/{hash}/expiration", USER, this::setExpiration);
        r.add("GET", "/Marti/api/files/metadata", USER, this::filesMetadata);
        r.add("GET", "/Marti/api/files/metadata/count", USER, this::filesCount);
        r.add("GET", "/Marti/api/files/{hash}", USER, q -> serve(q, q.param("hash")));
        r.add("DELETE", "/Marti/api/files/{hash}", USER, this::deleteByPath);
        r.add("PUT", "/Marti/api/files/{hash}/metadata", USER, this::setFileMetadata);
    }

    private Files files() {
        return api.server.files;
    }

    /** An uploaded file's stream with the name and type the client sent. */
    record Upload(InputStream in, String filename, String contentType) {
    }

    static Upload openUpload(Request q) throws IOException {
        String boundary = Multipart.boundary(q.contentType());
        if (boundary != null) {
            Multipart mp = new Multipart(q.bodyStream(), boundary);
            Multipart.Part p;
            while ((p = mp.next()) != null) {
                if ("assetfile".equals(p.name) || "resource".equals(p.name) || p.filename != null) {
                    String fn = p.filename == null ? "" : p.filename.replace('\\', '/');
                    fn = fn.substring(fn.lastIndexOf('/') + 1);
                    return new Upload(p, fn, p.contentType());
                }
            }
            throw new HttpException(400, "no file found in the upload");
        }
        if (q.contentType().toLowerCase(Locale.ROOT).startsWith("application/x-www-form-urlencoded")) {
            throw new HttpException(400, "no file found in the upload");
        }
        String ct = q.contentType();
        int semi = ct.indexOf(';');
        return new Upload(q.bodyStream(), "", semi < 0 ? ct : ct.substring(0, semi));
    }

    static String safeName(String n) {
        String s = n.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_").trim();
        if (s.isEmpty() || s.equals(".") || s.equals("..")) {
            return "";
        }
        return s.length() > MAX_FILE_NAME_CHARS ? s.substring(0, MAX_FILE_NAME_CHARS) : s;
    }

    /** Stores an uploaded file with the given metadata defaults and returns its record. */
    static Map<String, Object> store(Files files, Request q, Map<String, Object> defaults) throws IOException {
        Upload up = openUpload(q);
        Files.Stored st;
        try {
            st = files.put(up.in(), q.maxBody());
        } catch (Files.TooLargeException e) {
            throw new HttpException(413, "upload larger than the server limit");
        }
        Map<String, Object> m = defaults;
        String name = safeName(Json.str(m, "name", ""));
        if (name.isEmpty()) {
            name = safeName(up.filename());
        }
        if (name.isEmpty()) {
            name = st.hash().substring(0, 12);
        }
        m.put("name", name);
        m.put("hash", st.hash());
        m.put("size", st.size());
        if (Json.str(m, "mimeType", "").isEmpty()) {
            String guess = URLConnection.guessContentTypeFromName(name);
            String ct = up.contentType();
            String mime = "application/octet-stream";
            if (!ct.isEmpty() && !ct.startsWith("multipart/")) {
                mime = ct;
            } else if (guess != null) {
                mime = guess;
            }
            m.put("mimeType", mime);
        }
        if (Json.str(m, "uid", "").isEmpty()) {
            m.put("uid", st.hash());
        }
        Identity id = Api.who(q);
        return files.recordUnlessTaken(m, old -> Api.mayChangeFile(id, old));
    }

    private static List<String> list(String v) {
        List<String> out = new ArrayList<>();
        if (v != null) {
            for (String p : v.split(",")) {
                if (!p.isBlank()) {
                    out.add(p.trim());
                }
            }
        }
        return out;
    }

    private static String first(String... v) {
        for (String s : v) {
            if (s != null && !s.isEmpty()) {
                return s;
            }
        }
        return "";
    }

    private Response missionUpload(Request q) throws IOException {
        Identity id = Api.who(q);
        String name = q.query("filename", "");
        if (!name.isEmpty() && !name.contains(".")) {
            name += ".zip";
        }
        Map<String, Object> def = Json.map(
                "name", name,
                "mimeType", q.query("mimetype", "application/x-zip-compressed"),
                "keywords", list(first(q.query("keyword"), q.query("keywords"), "missionpackage")),
                "tool", q.query("tool", "public"),
                "creatorUid", first(q.queryAny("creatorUid")),
                "submitter", id.name(),
                "groups", api.writeGroups(id),
                "package", true);
        List<String> groups = new ArrayList<>();
        for (String g : q.query.getOrDefault("groups", List.of())) {
            if (!g.isBlank()) {
                groups.add(g.strip());
            }
        }
        for (String g : groups) {
            if (!api.mayStoreIn(id, g)) {
                return Response.text(403, "you are not a member of group " + g);
            }
        }
        if (!groups.isEmpty()) {
            def.put("groups", groups);
        }
        Map<String, Object> rec = store(files(), q, def);
        return Response.ok(api.baseUrl(q) + "/Marti/sync/content?hash=" + Json.str(rec, "uid", ""));
    }

    private Response missionQuery(Request q) {
        Map<String, Object> rec = api.visibleFile(Api.who(q), q.query("hash"));
        if (rec == null || !files().exists(Json.str(rec, "hash", ""))) {
            return Response.text(404, "File not found");
        }
        return Response.ok(api.baseUrl(q) + "/Marti/sync/content?hash=" + Json.str(rec, "uid", ""));
    }

    private Response upload(Request q) throws IOException {
        Identity id = Api.who(q);
        List<String> kw = list(q.query("keywords"));
        if (q.query.containsKey("keyword")) {
            kw.addAll(q.query.get("keyword"));
        }
        Map<String, Object> def = Json.map(
                "name", q.query("name", ""),
                "keywords", kw,
                "tool", q.query("tool", "public"),
                "creatorUid", first(q.queryAny("creatorUid")),
                "submitter", id.name(),
                "groups", api.writeGroups(id),
                "uid", first(q.query("uid"), CotEvent.newUid()),
                "lat", MartiRoutes.parseDouble(q.query("latitude"), 0),
                "lon", MartiRoutes.parseDouble(q.query("longitude"), 0),
                "alt", MartiRoutes.parseDouble(q.query("altitude"), 0));
        return Response.json(legacy(store(files(), q, def)));
    }

    private boolean visible(Identity id, Map<String, Object> rec) {
        return Api.visible(id, Json.strings(rec, "groups"), Json.str(rec, "submitter", ""));
    }

    static Map<String, Object> legacy(Map<String, Object> r) {
        return Json.map(
                "UID", Json.str(r, "uid", ""),
                "Name", Json.str(r, "name", ""),
                "Hash", Json.str(r, "hash", ""),
                "CreatorUid", Json.str(r, "creatorUid", ""),
                "SubmissionDateTime", Missions.isoOf(Json.str(r, "submitted", "")),
                "SubmissionUser", Json.str(r, "submitter", ""),
                "EXPIRATION", Long.toString(Json.num(r, "expiration", -1)),
                "Keywords", Json.strings(r, "keywords"),
                "MIMEType", Json.str(r, "mimeType", ""),
                "Size", Long.toString(Json.num(r, "size", 0)),
                "PrimaryKey", Long.toString(Json.num(r, "primaryKey", 0)),
                "Tool", Json.str(r, "tool", "public"),
                "Latitude", Double.toString(Json.dbl(r, "lat", 0)),
                "Longitude", Double.toString(Json.dbl(r, "lon", 0)),
                "Altitude", Double.toString(Json.dbl(r, "alt", 0)),
                "Groups", Json.strings(r, "groups"));
    }

    static Map<String, Object> resource(Map<String, Object> r) {
        return Json.map(
                "filename", Json.str(r, "name", ""),
                "keywords", Json.strings(r, "keywords"),
                "mimeType", Json.str(r, "mimeType", ""),
                "name", Json.str(r, "name", ""),
                "submissionTime", Missions.isoOf(Json.str(r, "submitted", "")),
                "submitter", Json.str(r, "submitter", ""),
                "uid", Json.str(r, "uid", ""),
                "creatorUid", Json.str(r, "creatorUid", ""),
                "hash", Json.str(r, "hash", ""),
                "size", Json.num(r, "size", 0),
                "tool", Json.str(r, "tool", "public"),
                "groups", Json.strings(r, "groups"),
                "expiration", Json.num(r, "expiration", -1),
                "latitude", Json.dbl(r, "lat", 0),
                "longitude", Json.dbl(r, "lon", 0),
                "altitude", Json.dbl(r, "alt", 0));
    }

    private List<Map<String, Object>> search(Request q) {
        Identity id = Api.who(q);
        List<String> keywords = list(q.query("keywords"));
        if (q.query.containsKey("keyword")) {
            keywords.addAll(q.query.get("keyword"));
        }
        String tool = q.query("tool");
        String name = first(q.query("name"), q.query("filename")).toLowerCase(Locale.ROOT);
        String uid = q.query("uid");
        String hash = q.query("hash");
        String mime = q.query("mimetype");
        String creator = q.queryAny("creatorUid");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : files().all()) {
            if (!visible(id, r)
                    || tool != null && !tool.equalsIgnoreCase(Json.str(r, "tool", "public"))
                    || uid != null && !uid.equals(Json.str(r, "uid", ""))
                    || hash != null && !hash.equalsIgnoreCase(Json.str(r, "hash", ""))
                    || !name.isEmpty() && !Json.str(r, "name", "").toLowerCase(Locale.ROOT).contains(name)
                    || mime != null && !mime.equals(Json.str(r, "mimeType", ""))
                    || creator != null && !creator.equals(Json.str(r, "creatorUid", ""))) {
                continue;
            }
            if (!keywords.isEmpty()) {
                List<String> have = Json.strings(r, "keywords");
                boolean match = keywords.stream().anyMatch(k -> have.stream().anyMatch(h -> h.equalsIgnoreCase(k)));
                if (!match) {
                    continue;
                }
            }
            out.add(r);
        }
        return out;
    }

    private Response legacySearch(Request q) {
        List<Map<String, Object>> results = new ArrayList<>();
        for (Map<String, Object> r : search(q)) {
            results.add(legacy(r));
        }
        return Response.json(Json.map("resultCount", results.size(), "results", results));
    }

    private Response apiSearch(Request q) {
        List<Map<String, Object>> results = new ArrayList<>();
        for (Map<String, Object> r : search(q)) {
            results.add(resource(r));
        }
        return Response.apiResult("Resource", results);
    }

    private Response content(Request q) {
        String key = first(q.query("hash"), q.query("uid"));
        if (key.isEmpty()) {
            return Response.text(400, "hash or uid is required");
        }
        return serve(q, key);
    }

    private Response serve(Request q, String key) {
        Map<String, Object> rec = api.visibleFile(Api.who(q), key);
        if (rec == null) {
            return Response.text(404, "File not found");
        }
        String hash = Json.str(rec, "hash", "");
        if (!files().exists(hash)) {
            return Response.text(404, "File content missing");
        }
        String etag = "\"" + hash + "\"";
        if (etag.equals(q.header("if-none-match"))) {
            return Response.empty(304).header("ETag", etag);
        }
        return Response.file(files().blob(hash), Json.str(rec, "mimeType", "application/octet-stream"))
                .attachment(Json.str(rec, "name", hash))
                .header("Content-Security-Policy", "sandbox; default-src 'none'")
                .header("ETag", etag);
    }

    private Response metadata(Request q) {
        Map<String, Object> rec = api.visibleFile(Api.who(q), q.param("hash"));
        if (rec == null) {
            return Response.text(404, "File not found");
        }
        return Response.json(legacy(rec));
    }

    private Map<String, Object> editable(Request q, String key) {
        Identity id = Api.who(q);
        Map<String, Object> rec = files().get(key, r -> Api.mayChangeFile(id, r));
        if (rec == null) {
            rec = api.visibleFile(id, key);
        }
        if (rec == null) {
            throw new HttpException(404, "File not found");
        }
        if (!Api.mayChangeFile(id, rec)) {
            throw new HttpException(403, "only the submitter or an administrator may change this file");
        }
        return rec;
    }

    private Response delete(Request q) throws IOException {
        Map<String, Object> rec = editable(q, first(q.query("hash"), q.query("uid")));
        files().delete(Json.str(rec, "uid", ""));
        return Response.empty(200);
    }

    private Response deleteByPath(Request q) throws IOException {
        Map<String, Object> rec = editable(q, q.param("hash"));
        files().delete(Json.str(rec, "uid", ""));
        return Response.empty(200);
    }

    private Response getTool(Request q) {
        Map<String, Object> rec = api.visibleFile(Api.who(q), q.param("hash"));
        if (rec == null) {
            return Response.text(404, "File not found");
        }
        return Response.ok(Json.str(rec, "tool", "public"));
    }

    private Response setTool(Request q) throws IOException {
        Map<String, Object> rec = editable(q, q.param("hash"));
        String tool = first(q.query("value"), q.bodyText().trim());
        if (tool.isEmpty() || tool.length() > 64) {
            return Response.text(400, "tool name is required");
        }
        rec.put("tool", tool);
        files().update(Json.str(rec, "uid", ""), rec);
        return Response.empty(200);
    }

    private Response setKeywords(Request q) throws IOException {
        Map<String, Object> rec = editable(q, q.param("hash"));
        String body = q.bodyText().trim();
        List<String> kw = body.startsWith("[") ? Json.strings(Json.map("k", Json.parse(body)), "k") : list(body);
        rec.put("keywords", kw);
        files().update(Json.str(rec, "uid", ""), rec);
        return Response.empty(200);
    }

    private Response setExpiration(Request q) {
        Map<String, Object> rec = editable(q, q.param("hash"));
        rec.put("expiration", MartiRoutes.parseLong(q.query("expiration"), -1));
        files().update(Json.str(rec, "uid", ""), rec);
        return Response.empty(200);
    }

    private Response setFileMetadata(Request q) {
        Map<String, Object> rec = editable(q, q.param("hash"));
        if (q.query("expiration") != null) {
            rec.put("expiration", MartiRoutes.parseLong(q.query("expiration"), -1));
        }
        if (q.query.containsKey("keywords")) {
            rec.put("keywords", q.query.get("keywords"));
        }
        files().update(Json.str(rec, "uid", ""), rec);
        return Response.apiResult("Resource", resource(rec));
    }

    private Response filesMetadata(Request q) {
        Identity id = Api.who(q);
        boolean onlyPackages = Boolean.parseBoolean(q.query("missionPackage", "false"));
        String name = q.query("name", "").toLowerCase(Locale.ROOT);
        List<Map<String, Object>> all = new ArrayList<>();
        for (Map<String, Object> r : files().all()) {
            if (visible(id, r) && (!onlyPackages || Json.bool(r, "package", false))
                    && (name.isEmpty() || Json.str(r, "name", "").toLowerCase(Locale.ROOT).contains(name))) {
                all.add(r);
            }
        }
        String sort = q.query("sort", "submitted");
        boolean asc = Boolean.parseBoolean(q.query("ascending", "false"));
        Comparator<Map<String, Object>> cmp = all.stream().allMatch(r -> r.get(sort) instanceof Number)
                ? Comparator.comparingDouble(r -> Json.dbl(r, sort, 0)) : Comparator.comparing(r -> Json.str(r, sort, ""));
        all.sort(asc ? cmp : cmp.reversed());
        int limit = (int) Math.min(1000, Math.max(1, MartiRoutes.parseLong(q.query("limit"), 100)));
        long page = Math.clamp(MartiRoutes.parseLong(q.query("page"), 0), 0, all.size());
        List<Map<String, Object>> out = new ArrayList<>();
        all.stream().skip(page * limit).limit(limit).forEach(r -> out.add(resource(r)));
        return Response.apiResult("Resource", out);
    }

    private Response filesCount(Request q) {
        Identity id = Api.who(q);
        boolean onlyPackages = Boolean.parseBoolean(q.query("missionPackage", "false"));
        long n = files().all().stream()
                .filter(r -> visible(id, r) && (!onlyPackages || Json.bool(r, "package", false))).count();
        return Response.apiResult("java.lang.Integer", n);
    }
}
