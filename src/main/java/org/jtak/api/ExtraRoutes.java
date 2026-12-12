package org.jtak.api;

import org.jtak.auth.Identity;
import org.jtak.cot.CotEvent;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.store.Collection;
import org.jtak.store.History;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.jtak.api.Api.ADMIN;
import static org.jtak.api.Api.USER;

/** The official map layer, iconset, injector, file config, VBM, COP, XMPP transfer and CoT search APIs. */
final class ExtraRoutes {
    private static final long MAX_UPLOAD_LIMIT_MB = 100_000;

    private static final int MAX_NAME_CHARS = 200;
    private static final int MAX_XML_CHARS = 8192;
    private static final int MAX_ICONSET_ENTRIES = 5000;
    private static final int MAX_HISTORY_EVENTS = 10000;
    // Searches over history may cover at most a month.
    private static final java.time.Duration MAX_HISTORY_RANGE = java.time.Duration.ofDays(31);

    private static final Pattern SAFE = Pattern.compile("(?!\\.)[A-Za-z0-9._ -]{1,128}");
    private static final long MAX_ICONSET_BYTES = 50L << 20;

    private final Api api;
    private final Collection mapLayers;
    private final Collection injectors;
    private final Collection iconsets;
    private final Collection vbm;
    private final Path iconDir;
    private final Path xmppDir;

    ExtraRoutes(Api api) {
        this.api = api;
        try {
            mapLayers = api.server.store("map-layers.jsonl");
            injectors = api.server.store("injectors.jsonl");
            iconsets = api.server.store("iconsets.jsonl");
            vbm = api.server.store("vbm.jsonl");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        iconDir = api.server.dataDir.resolve("iconsets");
        xmppDir = api.server.dataDir.resolve("xmpp-transfer");
        api.server.broker.addPreprocessor(this::inject);
    }

    void register(Router r) {
        r.add("GET", "/Marti/api/maplayers/all", USER, q -> Response.apiResult("com.bbn.marti.maplayer.model.MapLayer", mapLayers.values()));
        r.add("GET", "/Marti/api/maplayers/{uid}", USER, this::mapLayer);
        r.add("POST", "/Marti/api/maplayers", ADMIN, q -> saveMapLayer(q, false));
        r.add("PUT", "/Marti/api/maplayers", ADMIN, q -> saveMapLayer(q, true));
        r.add("DELETE", "/Marti/api/maplayers/{uid}", ADMIN, q -> mapLayers.delete(q.param("uid"))
                ? Response.empty(200) : Response.text(404, "no map layer with that uid"));

        r.add("GET", "/Marti/api/injectors/cot/uid", USER, q -> injectorList(""));
        r.add("GET", "/Marti/api/injectors/cot/uid/{uid}", USER, q -> injectorList(q.param("uid")));
        r.add("POST", "/Marti/api/injectors/cot/uid", ADMIN, this::addInjector);
        r.add("DELETE", "/Marti/api/injectors/cot/uid", ADMIN, this::deleteInjector);
        r.add("PUT", "/Marti/api/injectors/cot/uid", ADMIN, this::addInjector);
        r.add("DELETE", "/Marti/api/injectors/cot/uid/{uid}", ADMIN, this::deleteInjector);

        r.add("POST", "/Marti/api/iconset", ADMIN, this::uploadIconset);
        r.add("GET", "/Marti/api/iconset/all/uid", USER,
                q -> Response.apiResult("java.lang.String", iconsets.keys()));
        r.add("GET", "/Marti/api/iconseturl/{uid}", USER, q -> iconsets.has(q.param("uid"))
                ? Response.ok("/Marti/api/icon/" + q.param("uid")) : Response.text(404, "no such iconset"));
        r.add("GET", "/Marti/api/icon/{uid}/{group}/{name}", USER, q -> icon(q.param("uid"), q.param("group"), q.param("name")));
        r.add("GET", "/Marti/api/iconurl", USER, this::iconUrl);
        r.add("GET", "/Marti/api/iconimage", USER, this::iconImage);

        r.add("GET", "/files/api/config", USER, q -> Response.json(Json.map("uploadSizeLimit", api.config().maxUploadMB)));
        r.add("POST", "/files/api/config", ADMIN, this::setFileConfig);
        r.add("GET", "/Marti/files/api/config", USER, q -> Response.json(Json.map("uploadSizeLimit", api.config().maxUploadMB)));
        r.add("POST", "/Marti/files/api/config", ADMIN, this::setFileConfig);
        r.add("PUT", "/Marti/api/sync/metadata/{hash}/{metadata}", USER, this::setMetadata);
        r.add("GET", "/Marti/api/resources/{hash}", USER, this::resource);
        r.add("GET", "/Marti/api/missioncount", USER, q -> Response.apiResult("java.lang.Integer", api.server.missions.all().size()));

        r.add("GET", "/vbm/api/config", USER, q -> Response.json(vbmConfig()));
        r.add("GET", "/Marti/vbm/api/config", USER, q -> Response.json(vbmConfig()));
        r.add("POST", "/vbm/api/config", ADMIN, this::setVbm);
        r.add("POST", "/Marti/vbm/api/config", ADMIN, this::setVbm);
        r.add("GET", "/vbm/api/classification", USER, q -> Response.json(Json.strings(vbmConfig(), "classifications")));
        r.add("GET", "/Marti/vbm/api/classification", USER, q -> Response.json(Json.strings(vbmConfig(), "classifications")));

        r.add("GET", "/Marti/api/cops", USER, this::cops);
        r.add("GET", "/Marti/api/cops/hierarchy", USER, this::copHierarchy);

        r.add("GET", "/Marti/api/xmpp/transfer/{uid}/{filename}", USER, this::xmppGet);
        r.add("PUT", "/Marti/api/xmpp/transfer/{uid}/{filename}", USER, this::xmppPut);

        r.add("GET", "/Marti/api/cot/search/date", USER, this::searchDate);
        r.add("GET", "/Marti/api/cot/search/{id}", USER, this::searchUid);
    }

    private Response mapLayer(Request q) {
        Map<String, Object> l = mapLayers.get(q.param("uid"));
        return l == null ? Response.text(404, "no map layer with that uid") : Response.apiResult("MapLayer", l);
    }

    private Response saveMapLayer(Request q, boolean update) throws IOException {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        String name = Json.str(m, "name", "").strip();
        String url = Json.str(m, "url", "").strip();
        if (name.isEmpty() || name.length() > MAX_NAME_CHARS) {
            return Response.text(400, "a map layer needs a name up to 200 characters");
        }
        if (!url.isEmpty() && !url.matches("(?i)https?://.{1,2000}")) {
            return Response.text(400, "the url must start with http:// or https://");
        }
        String uid = Json.str(m, "uid", "");
        String now = org.jtak.core.Missions.iso(Instant.now());
        Map<String, Object> old = uid.isEmpty() ? null : mapLayers.get(uid);
        if (update) {
            if (old == null) {
                return Response.text(404, "no map layer with that uid");
            }
            m.put("createTime", old.get("createTime"));
        } else {
            if (uid.isEmpty()) {
                uid = UUID.randomUUID().toString();
            } else if (old != null) {
                return Response.text(409, "a map layer with that uid already exists");
            } else if (!SAFE.matcher(uid).matches()) {
                return Response.text(400, "bad uid");
            }
            m.put("createTime", now);
            m.put("creatorUid", Json.str(m, "creatorUid", Api.who(q).name()));
        }
        m.put("uid", uid);
        m.put("modifiedTime", now);
        if (Json.bool(m, "defaultLayer", false)) {
            for (Map<String, Object> other : mapLayers.values()) {
                if (!uid.equals(Json.str(other, "uid", "")) && Json.bool(other, "defaultLayer", false)) {
                    other.put("defaultLayer", false);
                    mapLayers.put(Json.str(other, "uid", ""), other);
                }
            }
        }
        mapLayers.put(uid, m);
        return Response.apiResult("MapLayer", m);
    }

    private void inject(CotEvent e) {
        if (injectors.size() == 0 || e.uid.isEmpty()) {
            return;
        }
        for (Map<String, Object> in : injectors.values()) {
            if (!e.uid.equals(Json.str(in, "uid", ""))) {
                continue;
            }
            try {
                Xml frag = Xml.parse(Json.str(in, "toInject", ""));
                if (e.detail.child(frag.name) == null) {
                    e.detail.add(frag);
                }
            } catch (RuntimeException ex) {
                java.util.logging.Logger.getLogger(ExtraRoutes.class.getName()).fine("skipped a bad injector: " + ex.getMessage());
            }
        }
    }

    private Response injectorList(String uid) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> in : injectors.values()) {
            if (uid.isEmpty() || uid.equals(Json.str(in, "uid", ""))) {
                out.add(Json.map("uid", Json.str(in, "uid", ""), "toInject", Json.str(in, "toInject", "")));
            }
        }
        return Response.apiResult("com.bbn.marti.remote.injector.InjectorConfig", out);
    }

    private Response addInjector(Request q) throws IOException {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        String uid = Json.str(m, "uid", "");
        String x = Json.str(m, "toInject", "");
        if (uid.isEmpty() || x.isEmpty() || x.length() > MAX_XML_CHARS) {
            return Response.text(400, "expected uid and toInject up to 8 KB");
        }
        try {
            Xml.parse(x);
        } catch (RuntimeException e) {
            return Response.text(400, "toInject must be one well-formed XML element");
        }
        injectors.put(uid + "\u0000" + x, Json.map("uid", uid, "toInject", x));
        return injectorList(uid);
    }

    private Response deleteInjector(Request q) {
        String uid = q.params.containsKey("uid") ? q.param("uid") : q.query("uid", "");
        String x = q.query("toInject", "");
        int n = 0;
        for (Map<String, Object> in : injectors.values()) {
            if (uid.equals(Json.str(in, "uid", "")) && (x.isEmpty() || x.equals(Json.str(in, "toInject", "")))) {
                injectors.delete(uid + "\u0000" + Json.str(in, "toInject", ""));
                n++;
            }
        }
        return n == 0 ? Response.text(404, "no injector matched") : Response.empty(200);
    }

    private Response uploadIconset(Request q) throws IOException {
        byte[] body = q.body(MAX_ICONSET_BYTES);
        Map<String, byte[]> entries = new LinkedHashMap<>();
        long total = 0;
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(body))) {
            ZipEntry ze;
            while ((ze = zin.getNextEntry()) != null) {
                if (ze.isDirectory()) {
                    continue;
                }
                byte[] data = zin.readNBytes((int) Math.min(MAX_ICONSET_BYTES, 10L << 20));
                total += data.length;
                if (total > 2 * MAX_ICONSET_BYTES || entries.size() > MAX_ICONSET_ENTRIES) {
                    return Response.text(413, "the iconset is too large");
                }
                entries.put(ze.getName().replace('\\', '/'), data);
            }
        }
        byte[] manifest = entries.get("iconset.xml");
        if (manifest == null) {
            return Response.text(400, "the zip has no iconset.xml");
        }
        Xml set = Xml.parse(manifest);
        String uid = set.attr("uid");
        String name = set.attr("name");
        if (!SAFE.matcher(uid).matches()) {
            return Response.text(400, "iconset.xml needs a uid of letters, digits, dot, dash or underscore");
        }
        Path dir = iconDir.resolve(uid);
        deleteTree(dir);
        int icons = 0;
        for (Map.Entry<String, byte[]> en : entries.entrySet()) {
            String[] parts = en.getKey().split("/");
            if (parts.length != 2 || !SAFE.matcher(parts[0]).matches() || !SAFE.matcher(parts[1]).matches()
                    || !parts[1].toLowerCase(Locale.ROOT).matches(".*\\.(png|jpg|jpeg|gif|svg|bmp)")) {
                continue;
            }
            Path f = dir.resolve(parts[0]).resolve(parts[1]);
            Files.createDirectories(f.getParent());
            Files.write(f, en.getValue());
            icons++;
        }
        iconsets.put(uid, Json.map("uid", uid, "name", name, "version", set.attr("version"),
                "defaultGroup", set.attr("defaultGroup"), "icons", icons, "uploaded", Instant.now().toString()));
        return Response.ok(uid);
    }

    private Response icon(String uid, String group, String name) throws IOException {
        if (!SAFE.matcher(uid).matches() || !SAFE.matcher(group).matches() || !SAFE.matcher(name).matches()) {
            return Response.text(400, "bad icon path");
        }
        Path f = iconDir.resolve(uid).resolve(group).resolve(name);
        if (!Files.isRegularFile(f)) {
            return Response.text(404, "no such icon");
        }
        String n = name.toLowerCase(Locale.ROOT);
        String type = "image/jpeg";
        if (n.endsWith(".png")) {
            type = "image/png";
        } else if (n.endsWith(".svg")) {
            type = "image/svg+xml";
        } else if (n.endsWith(".gif")) {
            type = "image/gif";
        } else if (n.endsWith(".bmp")) {
            type = "image/bmp";
        }
        return Response.bytes(200, type, Files.readAllBytes(f)).header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'");
    }

    private String[] iconPath(Request q) {
        String[] p = q.query("iconsetpath", "").split("/");
        return p.length == 3 ? p : null;
    }

    private Response iconUrl(Request q) {
        String[] p = iconPath(q);
        if (p == null) {
            return Response.text(404, "only iconsetpath icons (uid/group/name) are served");
        }
        return Response.ok("/Marti/api/icon/" + p[0] + "/" + p[1] + "/" + p[2]);
    }

    private Response iconImage(Request q) throws IOException {
        String[] p = iconPath(q);
        return p == null ? Response.text(404, "only iconsetpath icons (uid/group/name) are served") : icon(p[0], p[1], p[2]);
    }

    private Response setFileConfig(Request q) throws Exception {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        long mb = Json.num(m, "uploadSizeLimit", -1);
        if (mb < 1 || mb > MAX_UPLOAD_LIMIT_MB) {
            return Response.text(400, "uploadSizeLimit must be 1 to 100000 (MB)");
        }
        org.jtak.Config c = api.editableConfig();
        c.maxUploadMB = (int) mb;
        api.server.updateConfig(c);
        return Response.json(Json.map("uploadSizeLimit", c.maxUploadMB));
    }

    private Response setMetadata(Request q) throws IOException {
        Map<String, Object> rec = api.server.files.get(q.param("hash"));
        Identity id = Api.who(q);
        if (rec == null || !Api.visible(id, Json.strings(rec, "groups"), Json.str(rec, "submitter", ""))) {
            return Response.text(404, "File not found");
        }
        if (!id.admin() && (id.anonymous() || !id.name().equals(Json.str(rec, "submitter", "")))) {
            return Response.text(403, "only the submitter or an administrator can change this file");
        }
        String value = q.bodyText().strip();
        if (value.startsWith("\"") && value.endsWith("\"") && value.length() >= 2) {
            value = value.substring(1, value.length() - 1);
        }
        String field = q.param("metadata").toLowerCase(Locale.ROOT);
        try {
            switch (field) {
                case "name", "filename" -> {
                    if (!value.isEmpty()) {
                        rec.put("name", value.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_"));
                    }
                }
                case "mimetype" -> rec.put("mimeType", value);
                case "creatoruid" -> rec.put("creatorUid", value);
                case "latitude" -> rec.put("lat", Double.parseDouble(value));
                case "longitude" -> rec.put("lon", Double.parseDouble(value));
                case "altitude" -> rec.put("alt", Double.parseDouble(value));
                default -> {
                    return Response.text(400, "unknown metadata field " + q.param("metadata"));
                }
            }
        } catch (NumberFormatException e) {
            return Response.text(400, field + " must be a number");
        }
        api.server.files.update(Json.str(rec, "uid", ""), rec);
        return Response.empty(200);
    }

    private Response resource(Request q) {
        Map<String, Object> rec = api.server.files.get(q.param("hash"));
        if (rec == null || !Api.visible(Api.who(q), Json.strings(rec, "groups"), Json.str(rec, "submitter", ""))) {
            return Response.text(404, "resource not found");
        }
        return Response.apiResult("Resource", SyncRoutes.legacy(rec));
    }

    private Map<String, Object> vbmConfig() {
        Map<String, Object> m = vbm.get("config");
        return m != null ? m : Json.map("vbmEnabled", false, "sipShVbmEnabled", false, "classifications", List.of("UNCLASSIFIED"));
    }

    private Response setVbm(Request q) throws IOException {
        Map<String, Object> m = Json.parseObject(q.bodyText());
        Map<String, Object> cur = new LinkedHashMap<>(vbmConfig());
        if (m.containsKey("vbmEnabled")) {
            cur.put("vbmEnabled", Json.bool(m, "vbmEnabled", false));
        }
        if (m.containsKey("sipShVbmEnabled")) {
            cur.put("sipShVbmEnabled", Json.bool(m, "sipShVbmEnabled", false));
        }
        if (m.containsKey("classifications")) {
            cur.put("classifications", Json.strings(m, "classifications"));
        }
        vbm.put("config", cur);
        return Response.json(cur);
    }

    private List<Map<String, Object>> copMissions(Identity id) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> m : api.server.missions.all()) {
            if ("cop".equalsIgnoreCase(Json.str(m, "tool", "")) && Api.visible(id, Json.strings(m, "groups"), Json.str(m, "creatorUser", ""))) {
                out.add(m);
            }
        }
        return out;
    }

    private Response cops(Request q) {
        String path = q.query("path", "");
        int offset = (int) Math.max(0, parse(q.query("offset", "0")));
        int size = (int) Math.max(1, Math.min(1000, parse(q.query("size", "100"))));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> m : copMissions(Api.who(q))) {
            if (path.isEmpty() || Json.str(m, "path", "").startsWith(path)) {
                out.add(Json.map("name", Json.str(m, "name", ""), "guid", Json.str(m, "guid", ""),
                        "path", Json.str(m, "path", ""), "description", Json.str(m, "description", ""),
                        "createTime", Json.str(m, "created", "")));
            }
        }
        List<Map<String, Object>> page = out.subList(Math.min(offset, out.size()), Math.min(out.size(), offset + size));
        return Response.apiResult("Mission", new ArrayList<>(page));
    }

    private Response copHierarchy(Request q) {
        Map<String, Object> root = new LinkedHashMap<>();
        for (Map<String, Object> m : copMissions(Api.who(q))) {
            Map<String, Object> node = root;
            for (String part : Json.str(m, "path", "").split("/")) {
                if (part.isBlank()) {
                    continue;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> next =
                        (Map<String, Object>)
                                node.computeIfAbsent(
                                        part, k -> new LinkedHashMap<String, Object>());
                node = next;
            }
            node.put(Json.str(m, "name", ""), Json.str(m, "guid", ""));
        }
        return Response.apiResult("java.util.Map", root);
    }

    private static long parse(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private Path xmppFile(Request q) {
        String uid = q.param("uid");
        String name = q.param("filename");
        if (!SAFE.matcher(uid).matches() || !SAFE.matcher(name).matches() || name.startsWith(".")) {
            return null;
        }
        return xmppDir.resolve(uid).resolve(name);
    }

    private Response xmppGet(Request q) throws IOException {
        Path f = xmppFile(q);
        if (f == null) {
            return Response.text(400, "the uid and file name must be 1 to 128 letters, digits, dots, dashes, underscores"
                    + " or spaces, and the file name cannot start with a dot");
        }
        if (!Files.isRegularFile(f)) {
            return Response.text(404, "no such file");
        }
        return Response.bytes(200, "application/octet-stream", Files.readAllBytes(f))
                .header("Content-Disposition", "attachment; filename=\"" + f.getFileName() + "\"");
    }

    private Response xmppPut(Request q) throws IOException {
        Path f = xmppFile(q);
        if (f == null) {
            return Response.text(400, "the uid and file name must be 1 to 128 letters, digits, dots, dashes, underscores"
                    + " or spaces, and the file name cannot start with a dot");
        }
        Files.createDirectories(f.getParent());
        try (InputStream in = new ByteArrayInputStream(q.body((long) api.config().maxUploadMB << 20))) {
            Files.copy(in, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        return Response.empty(200);
    }

    private Response events(Request q, Instant from, Instant to, String uid) throws IOException {
        Identity id = Api.who(q);
        List<History.Entry> list = api.server.history.search(from, to,
                rec -> uid.isEmpty() || uid.equals(Json.str(rec, "uid", "")), MAX_HISTORY_EVENTS);
        StringBuilder b = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><events>");
        for (History.Entry e : list) {
            if (Api.visible(id, List.copyOf(e.groups()), null)) {
                b.append(e.event().toXmlString());
            }
        }
        return Response.xml(b.append("</events>").toString()).header("Content-Type", "application/xml; charset=utf-8");
    }

    private Response searchUid(Request q) throws IOException {
        Instant now = Instant.now();
        return events(q, now.minusSeconds(86400L * Math.max(1, api.config().historyDays)), now, q.param("id"));
    }

    private Response searchDate(Request q) throws IOException {
        Instant now = Instant.now();
        Instant from = parseTime(q.query("start", ""), now.minusSeconds(3600));
        Instant to = parseTime(q.query("end", ""), now);
        if (to.isBefore(from) || Duration.between(from, to).compareTo(MAX_HISTORY_RANGE) > 0) {
            return Response.text(400, "start must come before end, at most 31 days apart");
        }
        return events(q, from, to, "");
    }

    private static Instant parseTime(String s, Instant def) {
        try {
            return s.isEmpty() ? def : Instant.parse(s);
        } catch (java.time.format.DateTimeParseException e) {
            return def;
        }
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (var walk = Files.walk(dir)) {
            for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }
}
